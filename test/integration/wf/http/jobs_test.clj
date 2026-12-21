;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.jobs-test
  "Jobs, job definitions and incidents over /engine-rest on H2 and, with Docker, PostgreSQL.
   Expected behaviour is that recorded from Camunda 7.24."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private client (HttpClient/newHttpClient))

(defn- bpmn
  [id body]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
<process id=\"" id "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">" body "</process></definitions>"))

(def ^:private models
  {"async" (bpmn "async" "<startEvent id=\"s\"/><userTask id=\"w\" camunda:asyncBefore=\"true\"/>
                          <sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/>")
   "timed" (bpmn "timed" "<startEvent id=\"s\"><timerEventDefinition><timeCycle>R/PT1H</timeCycle>
                          </timerEventDefinition></startEvent><userTask id=\"w\"/>
                          <sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/>")
   "broken" (bpmn "broken" "<startEvent id=\"s\"/><exclusiveGateway id=\"g\"/><userTask id=\"w\"/>
                            <sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"g\"/>
                            <sequenceFlow id=\"h\" sourceRef=\"g\" targetRef=\"w\">
                            <conditionExpression xsi:type=\"tFormalExpression\">${nope > 1}</conditionExpression>
                            </sequenceFlow>")})

(defn- send!
  [port method path {:keys [body content-type]}]
  (let [req (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/engine-rest" path)))
                (.method (str/upper-case (name method))
                         (if body
                           (HttpRequest$BodyPublishers/ofString body)
                           (HttpRequest$BodyPublishers/noBody)))
                (cond-> content-type (.header "Content-Type" content-type))
                .build)
        resp (.send ^HttpClient client req (HttpResponse$BodyHandlers/ofString))
        b (.body resp)]
    [(.statusCode resp) (if (and (seq b) (#{\{ \[} (first b))) (json/read-json b) b)]))

(defn- call
  ([env method path] (send! (:port env) method path {}))
  ([env method path body]
   (send! (:port env) method path
          {:body (json/write-json-str body) :content-type "application/json"})))

(defn- ok
  "The body of a successful call."
  [& args]
  (let [[st b] (apply call args)]
    (assert (< st 300) (pr-str (rest args) st b))
    b))

(defn- deploy!
  [env]
  (let [b "xxBOUNDARYxx"
        body (str (str/join (for [[n xml] models]
                              (str "--" b "\r\nContent-Disposition: form-data; name=\"" n
                                   "\"; filename=\"" n ".bpmn\"\r\n"
                                   "Content-Type: application/octet-stream\r\n\r\n" xml "\r\n")))
                  "--" b "--\r\n")
        [st resp] (send! (:port env) :post "/deployment/create"
                         {:body body :content-type (str "multipart/form-data; boundary=" b)})]
    (assert (= 200 st) (pr-str resp))))

(defn- with-server
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (if (= :postgres kind)
                         (doto (com.zaxxer.hikari.HikariDataSource.)
                           (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg))
                           (.setPassword (:db/password cfg)) (.setMaximumPoolSize 8)
                           (.setConnectionInitSql "SET ROLE wf_service"))
                         (datasource/open (assoc cfg :db/pool {:max-size 8})))]
          (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)})
                svc (deploy/service {:ds ds :kind kind :command command})
                stop-http (adapter/start (routes/handler {:compat? true :deploy svc})
                                         {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
            (try
              (let [env {:port (:port (meta stop-http)) :ds ds :admin admin}]
                (deploy! env)
                (f env))
              (finally (stop-http))))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-server kind f))))

(defn- start!
  [env k]
  (get (ok env :post (str "/process-definition/key/" k "/start") {}) "id"))

(defn- jobs-of
  [env pi]
  (ok env :get (str "/job?processInstanceId=" pi)))

(defn- job-of
  [env pi]
  (first (jobs-of env pi)))

(defn- definition-of
  [env k]
  (first (ok env :get (str "/job-definition?processDefinitionKey=" k))))

(defn- suspended?
  [env job-id]
  (get (ok env :get (str "/job/" job-id)) "suspended"))

(defn- suspend-process!
  [env k suspended include?]
  (ok env :put (str "/process-definition/key/" k "/suspended")
      {:suspended suspended :includeProcessInstances include?}))

(deftest job-definitions-and-jobs
  (run-kinds
   (fn
     [env]
     (let [pi (start! env "async")
           jd (definition-of env "async")
           job (job-of env pi)]
       (is (= ["async-continuation" "async-before" "w" false]
              (map jd ["jobType" "jobConfiguration" "activityId" "suspended"])))
       (is (= (get jd "id") (get job "jobDefinitionId")))
       (is (= "timer-start-event" (get (definition-of env "timed") "jobType")))
       (is (= {"count" 1} (ok env :get (str "/job/count?jobDefinitionId=" (get jd "id")))))
       (is (= 404 (first (call env :get (str "/job-definition/" (random-uuid))))))
       (testing "priority applies to existing and later jobs"
         (ok env :put (str "/job-definition/" (get jd "id") "/jobPriority") {:priority 9})
         (is (= 9 (get (job-of env pi) "priority")))
         (is (= 9 (get (job-of env (start! env "async")) "priority")))
         (is (= 400 (first (call env :put (str "/job-definition/" (get jd "id") "/jobPriority")
                                 {:priority nil :includeJobs true})))))
       (testing "retries, only of failed jobs"
         (ok env :put (str "/job/" (get job "id") "/retries") {:retries 0})
         (ok env :put (str "/job-definition/" (get jd "id") "/retries") {:retries 2})
         (is (= 2 (get (job-of env pi) "retries"))))
       (testing "execute"
         (ok env :post (str "/job/" (get job "id") "/execute"))
         (is (empty? (jobs-of env pi))))))))

(deftest suspension
  (run-kinds
   (fn
     [env]
     (let [pi (start! env "async")
           id (get (job-of env pi) "id")
           jd (get (definition-of env "async") "id")]
       (testing "job definition without and with its jobs"
         (ok env :put (str "/job-definition/" jd "/suspended") {:suspended true})
         (is (get (definition-of env "async") "suspended"))
         (is (not (suspended? env id)))
         (is (get (job-of env (start! env "async")) "suspended"))
         (ok env :put (str "/job-definition/" jd "/suspended") {:suspended true :includeJobs true})
         (is (suspended? env id))
         (ok env :put (str "/job-definition/" jd "/suspended") {:suspended false :includeJobs true})
         (is (not (suspended? env id))))
       (testing "instance"
         (ok env :put (str "/process-instance/" pi "/suspended") {:suspended true})
         (is (suspended? env id))
         (is (= 404 (first (call env :post (str "/job/" id "/execute")))))
         (ok env :put (str "/process-instance/" pi "/suspended") {:suspended false})
         (is (not (suspended? env id))))
       (testing "process definition without its instances"
         (suspend-process! env "async" true false)
         (is (get (definition-of env "async") "suspended"))
         (is (not (suspended? env id)))
         (suspend-process! env "async" false false)
         (is (not (get (definition-of env "async") "suspended"))))
       (testing "process definition with its instances"
         (suspend-process! env "async" true true)
         (is (suspended? env id))
         (suspend-process! env "async" false false)
         (is (suspended? env id))
         (suspend-process! env "async" true false)
         (suspend-process! env "async" false true)
         (is (not (suspended? env id))))
       (testing "start timer"
         (let [timer #(first (ok env :get "/job?processDefinitionKey=timed"))]
           (suspend-process! env "timed" true false)
           (is (get (timer) "suspended"))
           (suspend-process! env "timed" false false)
           (is (not (get (timer) "suspended")))))))))

(deftest incidents
  (run-kinds
   (fn
     [env]
     (let [pi (start! env "broken")
           [i] (ok env :get (str "/incident?processInstanceId=" pi))
           path (str "/incident/" (get i "id"))]
       (is (= {"count" 1} (ok env :get "/incident/count")))
       (testing "annotation"
         (ok env :put (str path "/annotation") {:annotation "seen"})
         (is (= "seen" (get (ok env :get path) "annotation")))
         (ok env :delete (str path "/annotation"))
         (is (nil? (get (ok env :get path) "annotation"))))
       (testing "resolve"
         (ok env :delete path)
         (is (= 404 (first (call env :get path))))
         (is (= 404 (first (call env :delete path))))))
     (testing "a failed job's incident cannot be resolved"
       (let [pi (start! env "async")]
         (ok env :put (str "/job/" (get (job-of env pi) "id") "/retries") {:retries 0})
         (let [[i] (ok env :get (str "/incident?processInstanceId=" pi))
               [st b] (call env :delete (str "/incident/" (get i "id")))]
           (is (= 400 st))
           (is (= "Cannot resolve an incident of type failedJob" (get b "message")))))))))

(defn- dump
  "Rows by [table id], JSON columns as text."
  [ds]
  (into {}
        (for [[t k] [["job_definitions" :job_definition_id] ["jobs" :job_id]
                     ["incidents" :incident_id]]
              row (jdbc/execute! ds [(str "SELECT * FROM wf." t)]
                                 {:builder-fn rs/as-unqualified-lower-maps})]
          [[t (k row)] (update-vals row #(if (= "org.postgresql.util.PGobject" (some-> % class .getName))
                                           (str (.getValue ^org.postgresql.util.PGobject %))
                                           %))])))

(deftest rebuild-agrees
  (run-kinds
   (fn
     [{:keys [admin] :as env}]
     (let [pi (start! env "async")
           broken (start! env "broken")
           jd (get (definition-of env "async") "id")
           [i] (ok env :get (str "/incident?processInstanceId=" broken))]
       (ok env :put (str "/job-definition/" jd "/suspended") {:suspended true :includeJobs true})
       (ok env :put (str "/job-definition/" jd "/jobPriority") {:priority 3})
       (ok env :put (str "/incident/" (get i "id") "/annotation") {:annotation "a"})
       (suspend-process! env "timed" true false)
       (is (some? (job-of env pi)))
       (let [before (dump admin)]
         (proj/rebuild! admin {})
         (let [after (dump admin)]
           (is (= (set (keys before)) (set (keys after))))
           (doseq [[k row] before]
             (is (= row (after k)) (first k)))))))))
