;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.external-test
  "External tasks over both APIs on H2 and, with Docker, PostgreSQL. Expected statuses and
   messages are those recorded from Camunda 7.24."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.authz.context :as authz]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.external :as external]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private client (HttpClient/newHttpClient))

(def ^:private model
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <error id=\"err\" name=\"Boom\" errorCode=\"BOOM\"/>
  <process id=\"ext\" name=\"Ext\" isExecutable=\"true\" camunda:versionTag=\"v1\" camunda:historyTimeToLive=\"30\" camunda:taskPriority=\"7\">
    <startEvent id=\"s\"/>
    <serviceTask id=\"work\" camunda:type=\"external\" camunda:topic=\"t1\">
      <extensionElements>
        <camunda:properties><camunda:property name=\"p1\" value=\"v1\"/></camunda:properties>
        <camunda:inputOutput><camunda:inputParameter name=\"loc\">L</camunda:inputParameter></camunda:inputOutput>
        <camunda:errorEventDefinition id=\"ed\" errorRef=\"err\" expression=\"${flag == 'yes'}\"/>
      </extensionElements>
    </serviceTask>
    <boundaryEvent id=\"b\" attachedToRef=\"work\">
      <errorEventDefinition errorRef=\"err\" camunda:errorCodeVariable=\"ec\"/>
    </boundaryEvent>
    <userTask id=\"caught\"/><userTask id=\"after\"/>
    <sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"work\"/>
    <sequenceFlow id=\"f2\" sourceRef=\"work\" targetRef=\"after\"/>
    <sequenceFlow id=\"f3\" sourceRef=\"b\" targetRef=\"caught\"/>
  </process>
</definitions>")

(defn- send!
  [port method path {:keys [body content-type]}]
  (let [req (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                (.method (str/upper-case (name method))
                         (if body
                           (HttpRequest$BodyPublishers/ofString body)
                           (HttpRequest$BodyPublishers/noBody)))
                (cond-> content-type (.header "Content-Type" content-type))
                .build)
        resp (.send ^HttpClient client req (HttpResponse$BodyHandlers/ofString))
        b (.body resp)
        ct (.orElse (.firstValue (.headers resp) "content-type") "")]
    [(.statusCode resp) (if (and (str/includes? ct "json") (seq b)) (json/read-json b) b)]))

(defn- call
  ([env method path] (send! (:port env) method (str "/engine-rest" path) {}))
  ([env method path body]
   (send! (:port env) method (str "/engine-rest" path)
          {:body (json/write-json-str body) :content-type "application/json"})))

(defn- deploy!
  [env]
  (let [b "xxBOUNDARYxx"
        part (str "--" b "\r\nContent-Disposition: form-data; name=\"a\"; filename=\"ext.bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" model "\r\n--" b "--\r\n")
        [st body] (send! (:port env) :post "/engine-rest/deployment/create"
                         {:body part :content-type (str "multipart/form-data; boundary=" b)})]
    (assert (= 200 st) (pr-str body))))

(defn- with-server
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (let [ds (if (= :postgres kind)
                   (doto (com.zaxxer.hikari.HikariDataSource.)
                     (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg))
                     (.setPassword (:db/password cfg)) (.setMaximumPoolSize 8)
                     (.setConnectionInitSql "SET ROLE wf_service"))
                   (datasource/open (assoc cfg :db/pool {:max-size 8})))
              command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)})
              svc (deploy/service {:ds ds :kind kind :command command})
              ;; a long poll interval: only notifications can wake a fetch in time
              poller (external/poller :listen (select-keys cfg [:db/kind :db/url :db/user :db/password])
                                      :poll-ms 60000)
              stop-http (adapter/start (routes/handler {:compat? true :deploy svc :external poller})
                                       {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
          (try
            (let [env {:port (:port (meta stop-http)) :poller poller
                       :service (external/service command poller)
                       :identity (identity/service {:ds ds :kind kind})}]
              (deploy! env)
              (f env))
            (finally (external/close! poller) (stop-http) (.close ^java.io.Closeable ds)))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-server kind f))))

(defn- start!
  ([env] (start! env {"flag" {"value" "no"}}))
  ([env variables]
   (let [[st b] (call env :post "/process-definition/key/ext/start" {:businessKey "bk" :variables variables})]
     (assert (= 200 st) (pr-str b))
     (get b "id"))))

(defn- fetch
  ([env] (fetch env {}))
  ([env {:keys [worker topic] :or {worker "w1"} :as opts}]
   (call env :post "/external-task/fetchAndLock"
         (merge {:workerId worker :maxTasks 10
                 :topics [(merge {:topicName "t1" :lockDuration 100000} topic)]}
                (dissoc opts :worker :topic)))))

(defn- one!
  [env & [variables]]
  (let [pi (if variables (start! env variables) (start! env))
        [_ [t]] (fetch env)]
    [pi (get t "id")]))

(defn- op
  [env id op body]
  (call env :post (str "/external-task/" id "/" op) body))

(defn- task-count
  [env query]
  (get (second (call env :get (str "/external-task/count" query))) "count"))

(defn- activities
  [env pi]
  (mapv #(get % "activityId")
        (get (second (call env :get (str "/process-instance/" pi "/activity-instances")))
             "childActivityInstances")))

(defn- error
  [[st b]]
  [st (get b "type") (get b "message")])

(deftest fetch-lock-and-list
  (run-kinds
   (fn [env]
     (let [pi (start! env)
           [st [t :as tasks]] (fetch env {:topic {:includeExtensionProperties true}})
           id (get t "id")]
       (is (= [200 1] [st (count tasks)]))
       (is (= {"activityId" "work" "processInstanceId" pi "workerId" "w1" "topicName" "t1"
               "priority" 7 "retries" nil "businessKey" "bk" "processDefinitionKey" "ext"
               "processDefinitionVersionTag" "v1" "suspended" false "errorMessage" nil}
              (select-keys t ["activityId" "processInstanceId" "workerId" "topicName" "priority"
                              "retries" "businessKey" "processDefinitionKey"
                              "processDefinitionVersionTag" "suspended" "errorMessage"])))
       (is (= #{"flag" "loc"} (set (keys (get t "variables")))))
       (is (= {"p1" "v1"} (get t "extensionProperties")))
       (is (= [200 []] (fetch env {:worker "w2"})))
       (is (= "w1" (get (second (call env :get (str "/external-task/" id))) "workerId")))
       (is (= [1 1 0] (mapv #(task-count env %) ["" "?locked=true" "?notLocked=true"])))
       (is (= [1 1 0] (mapv #(task-count env %)
                            ["?activityIdIn=work,x" "?processVariables=flag_eq_no" "?topicName=zz"])))
       (is (= 1 (count (second (call env :post "/external-task"
                                     {:processDefinitionId (get t "processDefinitionId")
                                      :sorting [{:sortBy "createTime" :sortOrder "asc"}]})))))
       (is (= [200 ["t1"]] (call env :get "/external-task/topic-names")))
       (testing "locks"
         (is (= [400 "RestException"
                 (str "External Task " id " cannot be completed by worker 'zz'. It is locked by worker 'w1'.")]
                (error (op env id "complete" {:workerId "zz"}))))
         (is (= 400 (first (op env id "lock" {:workerId "w2" :lockDuration 1000}))))
         (is (= 204 (first (op env id "extendLock" {:workerId "w1" :newDuration 1000}))))
         (is (= 204 (first (op env id "unlock" nil))))
         (is (= [400 "RestException"
                 (str "The lock of the External Task " id " cannot be extended by worker 'w1''. It is locked by worker 'null'.")]
                (error (op env id "extendLock" {:workerId "w1" :newDuration 1000}))))
         (is (= 204 (first (op env id "lock" {:workerId "w2" :lockDuration 1})))))
       (testing "an expired lock is free, and still its owner's to complete"
         (Thread/sleep 20)
         (is (= 400 (first (op env id "extendLock" {:workerId "w2" :newDuration 1000}))))
         (is (= 204 (first (op env id "complete" {:workerId "w2"})))))
       (is (= ["after"] (activities env pi)))
       (is (= [404 "RestException" (str "External task with id " id " does not exist")]
              (error (op env id "complete" {:workerId "w2"}))))
       (is (= 500 (first (op env id "complete" {}))))))))

(deftest fetch-options
  (run-kinds
   (fn [env]
     (start! env {"flag" {"value" "no"}})
     (let [fetched (fn [topic]
                     (let [[_ ts] (fetch env {:topic (assoc topic :lockDuration 1)})]
                       (Thread/sleep 10)
                       (mapv #(set (keys (get % "variables"))) ts)))]
       (is (= [#{}] (fetched {:variables []})))
       (is (= [#{"loc"}] (fetched {:localVariables true})))
       (is (= [#{"flag"}] (fetched {:variables ["flag" "zz"]})))
       (is (= [] (fetched {:businessKey "other"})))
       (is (= [] (fetched {:processDefinitionKey "other"})))
       (is (= [] (fetched {:processVariables {:flag "yes"}})))
       (is (= 1 (count (fetched {:processVariables {:flag "no"} :processDefinitionVersionTag "v1"})))))
     (is (= [400 "InvalidRequestException" "Cannot set query sortBy parameter to value x"]
            (error (fetch env {:sorting [{:sortBy "x" :sortOrder "asc"}]}))))
     (is (= [500 "ProcessEngineException" "lockTime is not greater than 0"]
            (error (fetch env {:topic {:lockDuration 0}}))))
     (is (= 400 (first (fetch env {:asyncResponseTimeout 1800001})))))))

(deftest complete-failure-and-errors
  (run-kinds
   (fn [env]
     (testing "bpmnError caught by the boundary"
       (let [[pi id] (one! env)]
         (is (= 204 (first (op env id "bpmnError" {:workerId "w1" :errorCode "BOOM"}))))
         (is (= ["caught"] (activities env pi)))))
     (testing "errorEventDefinition on complete and failure"
       (doseq [path ["complete" "failure"]]
         (let [[pi id] (one! env)]
           (is (= 204 (first (op env id path {:workerId "w1" :variables {:flag {:value "yes"}}}))))
           (is (= ["caught"] (activities env pi))))))
     (testing "failure keeps the lock for retryTimeout, then retries 0 raises an incident"
       (let [[_ id] (one! env)
             incidents (fn []
                         (->> (second (send! (:port env) :get "/api/incidents" {}))
                              (#(get % "items"))
                              (filter #(and (= id (get % "job-id")) (= "open" (get % "status"))))))]
         (is (= 204 (first (op env id "failure" {:workerId "w1" :errorMessage "m" :errorDetails "trace"
                                                 :retries 2 :retryTimeout 100000}))))
         (is (= [200 []] (fetch env {:worker "w2"})))
         (is (= [200 "trace"] (call env :get (str "/external-task/" id "/errorDetails"))))
         (is (= 204 (first (op env id "failure" {:workerId "w1"}))))
         (let [t (second (call env :get (str "/external-task/" id)))]
           (is (= [0 nil "w1"] (mapv t ["retries" "errorMessage" "workerId"]))))
         (is (= ["failedExternalTask"] (mapv #(get % "type") (incidents))))
         (is (= [200 "trace"] (call env :get (str "/external-task/" id "/errorDetails"))))
         (is (= [200 []] (fetch env)))
         (is (= 204 (first (call env :put (str "/external-task/" id "/retries") {:retries 1}))))
         (is (empty? (incidents)))
         (is (= 204 (first (call env :put (str "/external-task/" id "/priority") {:priority 9}))))
         (let [[_ [t]] (fetch env)]
           (is (= [id 9 "trace"] (mapv t ["id" "priority" "errorDetails"]))))
         (is (= 204 (first (call env :put "/external-task/retries"
                                 {:retries 0 :externalTaskIds [id]}))))
         (is (= 1 (count (incidents))))
         (is (= 204 (first (call env :put "/external-task/retries"
                                 {:retries 1 :externalTaskQuery {:noRetriesLeft true}}))))
         (is (empty? (incidents)))))
     (testing "suspended"
       (let [[pi id] (one! env)]
         (call env :put (str "/process-instance/" pi "/suspended") {:suspended true})
         (is (= [400 "RestException" (str "ENGINE-03043 ExternalTask with id '" id "' is suspended.")]
                (error (op env id "complete" {:workerId "w1"}))))
         (is (= 1 (task-count env (str "?suspended=true&processInstanceId=" pi))))
         (is (= 204 (first (op env id "unlock" nil))))
         (is (not (some #{id} (map #(get % "id") (second (fetch env)))))))))))

(defn- waiting
  [env opts]
  (let [started (System/nanoTime)
        f (future (fetch env (merge {:asyncResponseTimeout 30000} opts)))]
    (Thread/sleep 500)
    (assert (not (realized? f)))
    (fn []
      (let [[_ tasks] (deref f 10000 nil)]
        [(count tasks) (< (/ (- (System/nanoTime) started) 1e9) 9)]))))

(deftest long-polling
  (run-kinds
   (fn [env]
     (testing "woken by a new task"
       (let [done (waiting env {})]
         (start! env)
         (is (= [1 true] (done)))))
     (testing "woken by unlock"
       (let [done (waiting env {:worker "w2"})
             id (get (first (second (call env :get "/external-task"))) "id")]
         (op env id "unlock" nil)
         (is (= [1 true] (done)))))
     (testing "a client that has gone locks nothing"
       (start! env)
       (is (= [] (external/fetch-and-lock (:service env)
                                          {:worker-id "gone" :max-tasks 1 :wait-ms 5000
                                           :topics [{:topic "t1" :lock-ms 1000}]}
                                          {:client-gone? (constantly true)})))
       (is (= 1 (task-count env "?notLocked=true"))))
     (testing "a client that leaves as its tasks are claimed gives them back"
       (let [calls (atom 0)
             before (task-count env "?notLocked=true")]
         (is (= [] (external/fetch-and-lock (:service env)
                                            {:worker-id "leaving" :max-tasks 1 :wait-ms 5000
                                             :topics [{:topic "t1" :lock-ms 60000}]}
                                            {:client-gone? #(> (swap! calls inc) 1)})))
         (is (= 2 @calls))
         (is (= before (task-count env "?notLocked=true")))))
     (testing "shutdown answers waiting requests"
       (let [done (waiting env {:topic {:topicName "none"}})]
         (external/close! (:poller env))
         (is (= [0 true] (done)))
         (is (= [200 []] (fetch env {:asyncResponseTimeout 30000}))))))))

(deftest native-claim
  (run-kinds
   (fn [env]
     (start! env)
     (let [claim (fn [body]
                   (send! (:port env) :post "/api/jobs/claim"
                          {:body (json/write-json-str body) :content-type "application/json"}))
           [st b] (claim {"worker-id" "n" "max-tasks" 5 "topics" [{"topic" "t1" "lock-ms" 1000}]})
           [t] (get b "tasks")]
       (is (= [200 "n" "work"] [st (get t "worker-id") (get t "process-step")]))
       (is (= {"type" "string" "value" "no"} (get-in t ["variables" "flag"])))
       (is (= 400 (first (claim {"worker-id" "n"}))))))))

(deftest worker-permission
  (run-kinds
   (fn [{:keys [service identity] :as env}]
     (identity/seed! identity)
     (start! env)
     (let [as (fn [groups f]
                (binding [authz/*authz* {:principal {:user-id "u" :groups groups}
                                         :rules (identity/rules identity "u" groups)}]
                  (f)))
           fetch! #(external/fetch-and-lock service {:worker-id "u" :max-tasks 1
                                                     :topics [{:topic "t1" :lock-ms 100000}]}
                                            {})]
       (is (= [] (as [] fetch!)))
       (let [[{:keys [job-id]}] (as ["wf-worker"] fetch!)]
         (is (some? job-id))
         (is (= :authz/denied
                (try (as [] #(external/complete! service job-id {:worker-id "u"} {}))
                     (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
         (is (nil? (as ["wf-worker"] #(external/complete! service job-id {:worker-id "u"} {}))))
         (is (= 0 (task-count env ""))))))))
