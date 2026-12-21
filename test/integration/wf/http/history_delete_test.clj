;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.history-delete-test
  "History deletion in :hide mode, removal times, time to live endpoints, cleanable reports and
   history cleanup, on H2 and, with Docker, PostgreSQL."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.audit.keys :as keys]
            [wf.audit.verify :as verify]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.cleanup :as cleanup]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.history :as history]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)
           (java.time Duration Instant)))

(defn- model
  [id body]
  (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"d-" id "\" targetNamespace=\"n\">"
       "<process id=\"" id "\" isExecutable=\"true\" camunda:historyTimeToLive=\"1\">" body
       "</process></definitions>"))

(def ^:private quick (model "quick" "<startEvent id=\"s\"/><sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/><receiveTask id=\"w\"/>"))

(def ^:private waiting (model "waiting" "<startEvent id=\"s\"/><sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/><receiveTask id=\"w\"/>"))

(defn- with-env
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
                clock (atom (Instant/now))]
            (f {:handler (routes/handler {:compat? true :deploy svc}) :admin admin :ds ds :kind kind :clock clock
                :command command :deploy svc}))))
      (finally (stop)))))

(defn- send!
  [{:keys [handler]} method uri & [body content-type]]
  (let [[uri query] (str/split uri #"\?" 2)
        text (cond (string? body) body body (json/write-json-str body))
        resp (handler {:request-method method :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80
                       :headers (if text {"content-type" (or content-type "application/json")} {})
                       :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
        b (:body resp)
        b (if (instance? java.io.InputStream b) (slurp b) b)]
    [(:status resp) (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b :key-fn keyword) b)]))

(defn- deploy!
  [env files]
  (let [b "xxBOUNDARYxx"
        body (str (str/join (for [[n content] files]
                              (str "--" b "\r\nContent-Disposition: form-data; name=\"" n
                                   "\"; filename=\"" n ".bpmn\"\r\n\r\n" content "\r\n")))
                  "--" b "--\r\n")
        [status r] (send! env :post "/engine-rest/deployment/create" body
                          (str "multipart/form-data; boundary=" b))]
    (assert (= 200 status) (pr-str r))
    r))

(defn- start!
  [env key variables]
  (let [[status r] (send! env :post (str "/engine-rest/process-definition/key/" key "/start")
                          {:variables variables})]
    (assert (= 200 status) (pr-str r))
    (:id r)))

(defn- ended!
  "Starts a run of `quick` and cancels it, which ends it."
  [env variables]
  (let [id (start! env "quick" variables)]
    (assert (= 204 (first (send! env :delete (str "/engine-rest/process-instance/" id)))))
    id))

(defn- history-of
  [env id]
  (send! env :get (str "/engine-rest/history/process-instance/" id)))

(defn- variables-of
  [env id]
  (second (send! env :get (str "/engine-rest/history/variable-instance?processInstanceId=" id))))

(defn- ring
  []
  (keys/from-pair "k1" (keys/generate)))

(defn- verified?
  [{:keys [admin kind]}]
  (let [r (verify/verify {:ds admin :kind kind :ring (ring)} {})]
    (when-not (:ok r) (println (pr-str (:findings r))))
    (:ok r)))

(defn- rebuild!
  [{:keys [admin]}]
  (proj/rebuild! admin {}))

(deftest deletion
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy! env {"quick" quick "waiting" waiting})
          (let [a (ended! env {:who {:value "ann"} :n {:value 1 :type "Integer"}})
                b (ended! env {:who {:value "bob"}})
                open (start! env "waiting" {:x {:value 1 :type "Integer"}})]
            (testing "removal time is the end plus the time to live"
              (let [[_ h] (history-of env a)
                    end (Instant/parse (str/replace (:endTime h) #"\+0000$" "Z"))
                    removal (Instant/parse (str/replace (:removalTime h) #"\+0000$" "Z"))]
                (is (= (Duration/ofDays 1) (Duration/between end removal)))))
            (testing "a run that is open is not found, and nor is a missing one"
              (is (= 404 (first (send! env :delete (str "/engine-rest/history/process-instance/" open)))))
              (let [[s r] (send! env :delete "/engine-rest/history/process-instance/nope")]
                (is (= 404 s))
                (is (= "Historic process instance with id nope does not exist" (:message r)))))
            (testing "variables of a run"
              (is (= 2 (count (variables-of env a))))
              (is (= 204 (first (send! env :delete (str "/engine-rest/history/process-instance/" a
                                                        "/variable-instances")))))
              (is (= [] (variables-of env a)))
              (is (= 200 (first (history-of env a))))
              (is (= 204 (first (send! env :delete (str "/engine-rest/history/process-instance/" open
                                                        "/variable-instances"))))))
            (testing "one variable"
              (let [v (first (variables-of env b))
                    uri (str "/engine-rest/history/variable-instance/" (:id v))]
                (is (= 204 (first (send! env :delete uri))))
                (is (= 404 (first (send! env :get uri))))
                (let [[s r] (send! env :delete uri)]
                  (is (= 404 s))
                  (is (str/includes? (:message r) "No historic variable instance found with id")))))
            (testing "a run"
              (is (= 204 (first (send! env :delete (str "/engine-rest/history/process-instance/" b)))))
              (is (= 404 (first (history-of env b))))
              (is (= 404 (first (send! env :delete (str "/engine-rest/history/process-instance/" b))))))
            (testing "rebuild does not bring it back, and the log verifies"
              (rebuild! env)
              (is (= 404 (first (history-of env b))))
              (is (= [] (variables-of env a)))
              (is (= 200 (first (history-of env a))))
              (is (= 200 (first (history-of env open))))
              (is (verified? env)))))))))

(deftest time-to-live
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy! env {"quick" quick})
          (let [put! (fn [uri body] (send! env :put (str "/engine-rest/process-definition/" uri
                                                         "/history-time-to-live")
                                           body))
                before (ended! env {})]
            (is (= 204 (first (put! "key/quick" {:historyTimeToLive 5}))))
            (is (= 400 (first (put! "key/quick" {:historyTimeToLive -1}))))
            (is (= 400 (first (put! "key/quick" {}))))
            (is (= 404 (first (put! "key/nope" {:historyTimeToLive 5}))))
            (let [after (ended! env {})
                  day (fn [id] (let [[_ h] (history-of env id)]
                                 (.toDays (Duration/between
                                           (Instant/parse (str/replace (:endTime h) #"\+0000$" "Z"))
                                           (Instant/parse (str/replace (:removalTime h) #"\+0000$" "Z"))))))]
              (testing "a change applies to runs that end later"
                (is (= 1 (day before)))
                (is (= 5 (day after))))
              (testing "survives a rebuild"
                (rebuild! env)
                (is (= 1 (day before)))
                (is (= 5 (day after)))))
            (testing "the report"
              (let [[s r] (send! env :get "/engine-rest/history/process-definition/cleanable-process-instance-report")]
                (is (= 200 s))
                (is (= [{:processDefinitionKey "quick" :historyTimeToLive 5
                         :finishedProcessInstanceCount 2 :cleanableProcessInstanceCount 0}]
                       (mapv #(select-keys % [:processDefinitionKey :historyTimeToLive
                                              :finishedProcessInstanceCount
                                              :cleanableProcessInstanceCount])
                             r)))))))))))

(defn- cleanup-service
  [env ttl]
  (cleanup/service {:history (history/service {:ds (:ds env) :kind (:kind env)})
                    :ttl ttl
                    :clock #(deref (:clock env))}))

(deftest cleanup
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy! env {"quick" quick "waiting" waiting})
          (let [a (ended! env {:v {:value 1 :type "Integer"}})
                open (start! env "waiting" {})
                later! #(reset! (:clock env) (.plus (Instant/now) (Duration/ofDays %)))]
            (testing "nothing is due, or enforced"
              (is (= {:runs 0 :decisions 0} (cleanup/clean! (cleanup-service env {:enforce? true :mode :hide}))))
              (later! 2)
              (is (= {:runs 0 :decisions 0} (cleanup/clean! (cleanup-service env {:enforce? false}))))
              (is (= 200 (first (history-of env a)))))
            (testing "a definition that is not enforced is left alone"
              (is (= {:runs 0 :decisions 0}
                     (cleanup/clean! (cleanup-service env {:enforce? true :mode :hide
                                                           :definitions {"quick" {:enforce? false}}})))))
            (testing "an enforced one is removed, and a run that is open is not"
              (is (= {:runs 1 :decisions 0} (cleanup/clean! (cleanup-service env {:enforce? true :mode :hide}))))
              (is (= 404 (first (history-of env a))))
              (is (= 200 (first (history-of env open)))))
            (testing "rebuild keeps it removed and the log verifies"
              (rebuild! env)
              (is (= 404 (first (history-of env a))))
              (is (verified? env)))
            (testing "POST /history/cleanup without enforcement finds no work"
              (let [[s r] (send! env :post "/engine-rest/history/cleanup")]
                (is (= 200 s))
                (is (= 3 (:retries r)))
                (is (= {:enabled false} (select-keys (second (send! env :get "/engine-rest/history/cleanup/configuration"))
                                                     [:enabled])))))))))))
