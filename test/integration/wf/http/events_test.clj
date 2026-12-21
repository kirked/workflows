;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.events-test
  "Message, signal, condition and event subscription endpoints through the Jetty adapter, on H2
   and, with Docker, PostgreSQL."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.id :as id]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.net URI URLEncoder)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private client (HttpClient/newHttpClient))

(defn- call
  "[status body], the body parsed when JSON."
  [{:keys [port]} method path & [body]]
  (let [req (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                (.method (str/upper-case (name method))
                         (if body
                           (HttpRequest$BodyPublishers/ofString (json/write-json-str body))
                           (HttpRequest$BodyPublishers/noBody)))
                (cond-> body (.header "Content-Type" "application/json"))
                .build)
        resp (.send ^HttpClient client req (HttpResponse$BodyHandlers/ofString))
        b (.body resp)]
    [(.statusCode resp) (when-not (str/blank? b) (json/read-json b))]))

(defn- post
  [env path body]
  (call env :post (str "/engine-rest" path) body))

(defn- get*
  [env path & [query]]
  (call env :get (str "/engine-rest" path
                      (when query
                        (str "?" (str/join "&" (map (fn [[k v]] (str k "=" (URLEncoder/encode (str v) "UTF-8")))
                                                    query)))))))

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
              stop-http (adapter/start (routes/handler {:compat? true :deploy svc})
                                       {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
          (try
            (f {:port (:port (meta stop-http)) :svc svc :command command})
            (finally (stop-http) (.close ^java.io.Closeable ds)))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-server kind f))))

(defn- deploy!
  [{:keys [svc]} & models]
  (let [r (deploy/deploy! svc {:name "events"
                               :resources (for [m models]
                                            {:name (str m ".bpmn")
                                             :bytes (java.nio.file.Files/readAllBytes
                                                     (.toPath (io/file "test/models/engine" (str m ".bpmn"))))})})]
    (into {} (map (juxt :model-key :definition-id)) (:definitions r))))

(defn- start!
  "Run id text."
  [{:keys [command]} definition-id & [business-key vars]]
  (id/uuid->text
   (:run-id (cmd/execute! command nil (cond-> {:type :run/start :definition-id definition-id}
                                        business-key (assoc :business-key business-key)
                                        vars (assoc :variables vars))))))

(defn- subs-of
  [env query]
  (second (get* env "/event-subscription" query)))

(defn- waiting-signals
  [env]
  (filterv #(get % "processInstanceId") (subs-of env {"eventType" "signal"})))

(defn- str-var
  [s]
  {:type :string :value s})

(def ^:private no-match
  (str "org.camunda.bpm.engine.MismatchingMessageCorrelationException: Cannot correlate message "
       "'%s': No process definition or execution matches the parameters"))

(deftest correlate-to-waiting-runs
  (run-kinds
   (fn [env]
     (let [{d "msg-catch"} (deploy! env "msg-catch")
           r1 (start! env d "k1" {"cust" (str-var "A") "n" {:type :integer :value 7}})
           r2 (start! env d "k2" {"cust" (str-var "B")})
           r3 (start! env d "k3" {"cust" (str-var "B")})]
       (testing "errors"
         (is (= [400 {"type" "RestException" "message" (format no-match "nope") "code" 0}]
                (post env "/message" {:messageName "nope"})))
         (let [[st b] (post env "/message" {:messageName "wfx-msg"})]
           (is (= 400 st))
           (is (str/includes? (get b "message") "ENGINE-13031"))
           (is (str/includes? (get b "message") "3 executions match the correlation keys: CorrelationSet [businessKey=null,")))
         (is (= 400 (first (post env "/message" {:messageName "wfx-msg" :correlationKeys {:cust {:value "Z"}}}))))
         (is (= [400 {"type" "InvalidRequestException" "message" "No message name supplied" "code" nil}]
                (post env "/message" {})))
         (is (= "Parameter 'variablesInResultEnabled' cannot be used without 'resultEnabled' set to true."
                (get (second (post env "/message" {:messageName "wfx-msg" :variablesInResultEnabled true}))
                     "message")))
         (is (= 400 (first (post env "/message" {:messageName "wfx-msg" :tenantId "t"}))))
         (is (= [400 {"type" "InvalidRequestException" "code" nil
                      "message" "Cannot deliver message: Cannot convert value 'x' of type 'Integer' to java type java.lang.Integer"}]
                (post env "/message" {:messageName "wfx-msg"
                                      :processVariables {:v {:value "x" :type "Integer"}}})))
         (is (= 3 (count (subs-of env {"eventName" "wfx-msg"})))))
       (testing "by business key, with result and variables"
         (let [[st [r :as rs]] (post env "/message" {:messageName "wfx-msg" :businessKey "k1"
                                                     :resultEnabled true :variablesInResultEnabled true
                                                     :processVariables {:w {:value 3}}})]
           (is (= 200 st))
           (is (= 1 (count rs)))
           (is (= "Execution" (get r "resultType")))
           (is (nil? (get r "processInstance")))
           (is (= r1 (get-in r ["execution" "processInstanceId"])))
           (is (= {"type" "Integer" "value" 3 "valueInfo" {}} (get-in r ["variables" "w"])))
           (is (= {"type" "Integer" "value" 7 "valueInfo" {}} (get-in r ["variables" "n"])))))
       (testing "correlation keys and instance id"
         (is (= 400 (first (post env "/message" {:messageName "wfx-msg" :correlationKeys {:cust {:value "B"}}}))))
         (is (= 400 (first (post env "/message" {:messageName "wfx-msg" :processInstanceId r2
                                                 :correlationKeys {:cust {:value "A"}}}))))
         (is (= [204 nil] (post env "/message" {:messageName "wfx-msg" :processInstanceId r2}))))
       (testing "all"
         (let [[st rs] (post env "/engine/default/message" {:messageName "wfx-msg" :all true :resultEnabled true
                                                            :correlationKeys {:cust {:value "B" :type "String"}}})]
           (is (= 200 st))
           (is (= [r3] (map #(get-in % ["execution" "processInstanceId"]) rs))))
         (is (= [204 nil] (post env "/message" {:messageName "wfx-msg" :all true})))
         (is (= [200 []] (post env "/message" {:messageName "nope" :all true :resultEnabled true}))))))))

(deftest correlate-twice-in-one-run
  (run-kinds
   (fn [env]
     (let [{d "msg-two"} (deploy! env "msg-two")
           run (start! env d)]
       (is (str/includes? (get (second (post env "/message" {:messageName "wfx-two"})) "message")
                          "2 executions match"))
       (let [[st rs] (post env "/message" {:messageName "wfx-two" :all true :resultEnabled true
                                           :processVariables {:z {:value "q"}}
                                           :variablesInResultEnabled true})]
         (is (= 200 st))
         (is (= 2 (count (set (map #(get-in % ["execution" "id"]) rs)))))
         (is (every? #(= run (get-in % ["execution" "processInstanceId"])) rs))
         (is (every? #(= "q" (get-in % ["variables" "z" "value"])) rs)))
       (is (= [] (subs-of env {"processInstanceId" run})))))))

(deftest message-start
  (run-kinds
   (fn [env]
     (deploy! env "msg-start")
     (is (= [204 nil] (post env "/message" {:messageName "wfx-start"})))
     (let [[st [r]] (post env "/message" {:messageName "wfx-start" :businessKey "b1" :resultEnabled true
                                          :variablesInResultEnabled true
                                          :correlationKeys {:ignored {:value 1}}
                                          :processVariables {:a {:value 1}}})
           pi (get r "processInstance")]
       (is (= 200 st))
       (is (= "ProcessDefinition" (get r "resultType")))
       (is (= "b1" (get pi "businessKey")))
       (is (= "msg-start" (get pi "definitionKey")))
       (is (str/starts-with? (get pi "definitionId") "msg-start:1:"))
       (is (false? (get pi "ended")))
       (is (= 1 (get-in r ["variables" "a" "value"])))))))

(deftest signals
  (run-kinds
   (fn [env]
     (let [{d "sig-catch"} (deploy! env "sig-catch" "sig-start")
           r1 (start! env d)
           r2 (start! env d)
           [s1] (subs-of env {"processInstanceId" r1})]
       (testing "errors"
         (is (= [400 {"type" "InvalidRequestException" "message" "No signal name given" "code" nil}]
                (post env "/signal" {})))
         (is (= [500 {"type" "NullValueException" "code" 0
                      "message" "Cannot find execution with id 'abc': execution is null"}]
                (post env "/signal" {:name "wfx-sig" :executionId "abc"})))
         (is (= [500 {"type" "RestException" "code" 0
                      "message" (str "Execution '" (get s1 "executionId") "' has not subscribed to a signal "
                                     "event with name 'other'. is empty")}]
                (post env "/signal" {:name "other" :executionId (get s1 "executionId")})))
         (is (= "BadUserRequestException"
                (get (second (post env "/signal" {:name "x" :executionId "y" :tenantId "t"})) "type")))
         (is (= 400 (first (post env "/signal" {:name "x" :tenantId "t"}))))
         (is (= "RestException"
                (get (second (post env "/signal" {:name "x" :variables {:v {:value 1 :type "Bogus"}}})) "type"))))
       (testing "one execution, then by run id"
         (is (= [204 nil] (post env "/signal" {:name "wfx-sig" :executionId (get s1 "executionId")})))
         (is (= [] (subs-of env {"processInstanceId" r1})))
         (is (= [204 nil] (post env "/signal" {:name "wfx-sig" :executionId r2})))
         (is (= [] (waiting-signals env))))
       (testing "broadcast reaches catches and start events"
         (start! env d)
         (start! env d)
         (is (= [204 nil] (post env "/signal" {:name "wfx-sig" :variables {:q {:value 1}}})))
         (is (= [] (waiting-signals env)))
         (is (= [204 nil] (post env "/signal" {:name "wfx-sig-start"})))
         (is (= [204 nil] (post env "/signal" {:name "nothing"}))))))))

(deftest conditions
  (run-kinds
   (fn [env]
     (testing "no conditional start event"
       (is (= [500 {"type" "ProcessEngineException" "code" 0
                    "message" "ENGINE-13043 No subscriptions were found during evaluation of the conditional start events."}]
              (post env "/condition" {:variables {:wfxAmount {:value 50}}}))))
     (deploy! env "cond-start")
     (is (= [200 []] (post env "/condition" {})))
     (is (= [200 []] (post env "/condition" {:variables {:wfxAmount {:value 5}}})))
     (is (= [200 []] (post env "/condition" {:variables {:other {:value 50}}})))
     (let [[st [pi]] (post env "/condition" {:variables {:wfxAmount {:value 50}} :businessKey "ck"})]
       (is (= 200 st))
       (is (= "ck" (get pi "businessKey")))
       (is (= "cond-start" (get pi "definitionKey")))
       (is (= 1 (count (second (post env "/condition" {:variables {:wfxAmount {:value 50}}
                                                       :processDefinitionId (get pi "definitionId")}))))))
     (is (= "ProcessEngineException"
            (get (second (post env "/condition" {:variables {:wfxAmount {:value "abc"}}})) "type")))
     (is (= [400 {"type" "NotFoundException" "code" 0
                  "message" "no deployed process definition found with id 'nope': processDefinition is null"}]
            (post env "/condition" {:processDefinitionId "nope"})))
     (is (= 400 (first (post env "/condition" {:tenantId "t" :withoutTenantId true})))))))

(deftest event-subscriptions
  (run-kinds
   (fn [env]
     (let [ids (deploy! env "msg-catch" "sig-catch" "cond-catch")
           m (start! env (ids "msg-catch"))
           _ (Thread/sleep 5)
           s (start! env (ids "sig-catch"))
           _ (Thread/sleep 5)
           _ (start! env (ids "cond-catch") nil {"go" {:type :boolean :value false}})
           all (subs-of env {"sortBy" "created" "sortOrder" "asc"})
           [a b c] all]
       (is (= ["message" "signal" "conditional"] (map #(get % "eventType") all)))
       (is (= #{"id" "eventType" "eventName" "executionId" "processInstanceId" "activityId"
                "createdDate" "tenantId"}
              (set (keys a))))
       (is (= ["wfx-msg" "wfx-sig" nil] (map #(get % "eventName") all)))
       (is (= (reverse all) (subs-of env {"sortBy" "created" "sortOrder" "desc"})))
       (is (= [a] (subs-of env {"eventName" "wfx-msg"})))
       (is (= [a] (subs-of env {"eventSubscriptionId" (get a "id")})))
       (is (= [b] (subs-of env {"executionId" (get b "executionId")})))
       (is (= [b] (subs-of env {"processInstanceId" s})))
       (is (= [a] (subs-of env {"activityId" "wait" "processInstanceId" m})))
       (is (= [c] (subs-of env {"eventType" "conditional"})))
       (is (= [] (subs-of env {"eventType" "condition"})))
       (is (= [] (subs-of env {"eventType" "compensate"})))
       (is (= [] (subs-of env {"tenantIdIn" "a"})))
       (is (= 3 (count (subs-of env {"tenantIdIn" "a" "includeEventSubscriptionsWithoutTenantId" "true"}))))
       (is (= 3 (count (subs-of env {"withoutTenantId" "true" "createdAfter" "2999-01-01T00:00:00.000+0000"}))))
       (is (= [b] (subs-of env {"sortBy" "created" "sortOrder" "asc" "firstResult" "1" "maxResults" "1"})))
       (is (= [] (subs-of env {"maxResults" "-1"})))
       (is (= [200 {"count" 3}] (get* env "/event-subscription/count")))
       (is (= [200 {"count" 1}] (get* env "/event-subscription/count" {"eventType" "signal"})))
       (is (= [400 {"type" "InvalidRequestException" "code" nil
                    "message" "Cannot set query parameter 'sortBy' to value 'foo'"}]
              (get* env "/event-subscription" {"sortBy" "foo" "sortOrder" "asc"})))
       (is (= "Only a single sorting parameter specified. sortBy and sortOrder required"
              (get (second (get* env "/event-subscription/count" {"sortBy" "created"})) "message")))
       (is (= [404 "QueryParamException"]
              (let [[st b] (get* env "/event-subscription" {"firstResult" "x"})] [st (get b "type")])))
       (is (= 400 (first (get* env "/event-subscription" {"withoutTenantId" "abc"}))))))))

(defn- deploy-text!
  [{:keys [svc]} resource-name text]
  (deploy/deploy! svc {:name "starts" :resources [{:name resource-name :bytes (.getBytes ^String text "UTF-8")}]}))

(defn- put*
  [env path body]
  (call env :put (str "/engine-rest" path) body))

(defn- subscription-rows
  [{:keys [svc]}]
  (set (jdbc/execute! (:ds svc) ["SELECT * FROM wf.subscriptions"])))

(deftest start-subscriptions
  (run-kinds
   (fn [{:keys [svc] :as env}]
     (let [msg (slurp "test/models/engine/msg-start.bpmn")
           sig (slurp "test/models/engine/sig-start.bpmn")
           starts #(set (map (fn [s] [(get s "eventType") (get s "eventName")]) (subs-of env {})))
           both #{["message" "wfx-start"] ["signal" "wfx-sig-start"]}
           runs #(get (second (get* env "/process-instance/count")) "count")
           dep #(get-in % [:deployment :deployment-id])
           def-id #(:definition-id (first (:definitions %)))
           msg1 (deploy-text! env "msg-start.bpmn" msg)
           sig1 (deploy-text! env "sig-start.bpmn" sig)]
       (is (= both (starts)))
       (is (every? #(and (nil? (get % "executionId")) (nil? (get % "processInstanceId")) (get % "activityId"))
                   (subs-of env {})))
       (testing "a new version supersedes, deleting it restores"
         (let [msg2 (deploy-text! env "msg-start.bpmn" (str/replace msg "wfx-start" "wfx-start2"))
               msg3 (deploy-text! env "msg-start.bpmn" (str/replace msg #"<(\w+:)?messageEventDefinition[^>]*/>" ""))]
           (is (= #{["signal" "wfx-sig-start"]} (starts)))
           (deploy/delete! svc (dep msg2) {})
           (is (= #{["signal" "wfx-sig-start"]} (starts)) "not the latest")
           (deploy/delete! svc (dep msg3) {})
           (is (= both (starts)))
           (is (= [204 nil] (post env "/message" {:messageName "wfx-start"})))))
       (testing "suspended definitions are not started"
         (let [n (runs)
               suspend (fn [d v] (first (put* env (str "/process-definition/" (id/uuid->text d) "/suspended")
                                              {:suspended v})))]
           (is (= 204 (suspend (def-id msg1) true)))
           (is (= 204 (suspend (def-id sig1) true)))
           (is (= both (starts)) "subscriptions stay")
           (is (= [400 (format no-match "wfx-start")]
                  (let [[st b] (post env "/message" {:messageName "wfx-start"})] [st (get b "message")])))
           (is (= [204 nil] (post env "/message" {:messageName "wfx-start" :all true})))
           (is (= [204 nil] (post env "/signal" {:name "wfx-sig-start"})))
           (is (= n (runs)))
           (is (= 204 (suspend (def-id msg1) false)))
           (is (= 204 (suspend (def-id sig1) false)))
           (is (= [204 nil] (post env "/signal" {:name "wfx-sig-start"})))
           (is (= [204 nil] (post env "/message" {:messageName "wfx-start"})))))
       (testing "deleting a definition restores the previous one"
         (let [sig2 (deploy-text! env "sig-start.bpmn" (str/replace sig "wfx-sig-start" "wfx-sig-start2"))]
           (is (= 200 (first (call env :delete (str "/engine-rest/process-definition/"
                                                    (id/uuid->text (def-id sig2)) "?cascade=true")))))
           (is (= both (starts)))))
       (testing "rebuild"
         (let [before (subscription-rows env)]
           (is (= 2 (count before)))
           (proj/rebuild! (:ds svc) {})
           (is (= before (subscription-rows env)))
           (proj/rebuild! (:ds svc) {:stream-id (def-id sig1)})
           (is (= before (subscription-rows env)))))))))
