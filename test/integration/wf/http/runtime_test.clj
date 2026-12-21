;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.runtime-test
  "Process definition, process instance, execution and variable resources through the Jetty
   adapter, on H2 and, with Docker, PostgreSQL."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.net URI URLEncoder)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private client (HttpClient/newHttpClient))

(def ^:private model
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"urn:test\">
  <bpmn:process id=\"inst\" name=\"Inst\" isExecutable=\"true\" camunda:historyTimeToLive=\"P30D\">
    <bpmn:startEvent id=\"s\"/>
    <bpmn:userTask id=\"approve\" name=\"Approve\"/>
    <bpmn:endEvent id=\"e\"/>
    <bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"approve\"/>
    <bpmn:sequenceFlow id=\"f2\" sourceRef=\"approve\" targetRef=\"e\"/>
  </bpmn:process>
</bpmn:definitions>")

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
        b (.body resp)
        ct (.orElse (.firstValue (.headers resp) "content-type") "")]
    [(.statusCode resp) (if (and (str/includes? ct "json") (seq b)) (json/read-json b) b)]))

(defn- call
  ([env method path] (send! (:port env) method path {}))
  ([env method path body]
   (send! (:port env) method path {:body (json/write-json-str body) :content-type "application/json"})))

(defn- deploy!
  [env]
  (let [b "xxBOUNDARYxx"
        part (str "--" b "\r\nContent-Disposition: form-data; name=\"a\"; filename=\"inst.bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" model "\r\n--" b "--\r\n")
        [st body] (send! (:port env) :post "/deployment/create"
                         {:body part :content-type (str "multipart/form-data; boundary=" b)})]
    (assert (= 200 st) (pr-str body))
    (key (first (get body "deployedProcessDefinitions")))))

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
            (f {:port (:port (meta stop-http))})
            (finally (stop-http) (.close ^java.io.Closeable ds)))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-server kind f))))

(defn- enc
  [s]
  (URLEncoder/encode (str s) "UTF-8"))

(defn- error
  [[st b]]
  [st (get b "type") (get b "message")])

(deftest definitions
  (run-kinds
   (fn [env]
     (let [id (deploy! env)]
       (testing "read"
         (let [[st d] (call env :get (str "/process-definition/" id))]
           (is (= 200 st))
           (is (= {"id" id "key" "inst" "name" "Inst" "version" 1 "resource" "inst.bpmn" "diagram" nil
                   "suspended" false "historyTimeToLive" 30 "category" "urn:test" "tenantId" nil}
                  (select-keys d ["id" "key" "name" "version" "resource" "diagram" "suspended"
                                  "historyTimeToLive" "category" "tenantId"])))
           (is (= [200 d] (call env :get "/process-definition/key/inst")))
           (is (= [200 [d]] (call env :get "/process-definition?key=inst&latestVersion=true")))
           (is (= [200 {"count" 1}] (call env :get "/process-definition/count"))))
         (is (= model (get (second (call env :get (str "/process-definition/" id "/xml"))) "bpmn20Xml")))
         (is (= 204 (first (call env :get (str "/process-definition/" id "/diagram")))))
         (is (= 404 (first (call env :get (str "/process-definition/" id "/startForm")))))
         (is (= [200 []] (call env :get "/process-definition/key/inst/statistics"))))
       (testing "missing and tenants"
         (is (= [404 "RestException" "No matching process definition with key: nope and no tenant-id"]
                (error (call env :get "/process-definition/key/nope"))))
         (is (= [404 "InvalidRequestException" "No matching definition with id nope"]
                (error (call env :get "/process-definition/nope/xml"))))
         (is (= [404 "RestException" "No matching process definition with key: inst and tenant-id: t"]
                (error (call env :get "/process-definition/key/inst/tenant-id/t"))))
         (is (= 400 (first (call env :post "/process-definition/key/inst/tenant-id/t/start" {})))))
       (testing "suspension"
         (is (= 204 (first (call env :put "/process-definition/key/inst/suspended" {"suspended" true}))))
         (is (true? (get (second (call env :get "/process-definition/key/inst")) "suspended")))
         (is (= [500 "RestException"
                 (str "Cannot instantiate process definition " id ": ENGINE-03043 Process Definition with id '"
                      id "' is suspended.")]
                (error (call env :post (str "/process-definition/" id "/start") {}))))
         (is (= 204 (first (call env :put "/process-definition/suspended"
                                 {"suspended" false "processDefinitionKey" "inst"}))))
         (is (= 400 (first (call env :put "/process-definition/suspended" {"suspended" true}))))
         (is (= 200 (first (call env :post "/process-definition/key/inst/start" {})))))
       (testing "statistics and delete"
         (is (= [["approve" 1]]
                (map (juxt #(get % "id") #(get % "instances"))
                     (second (call env :get (str "/process-definition/" id "/statistics"))))))
         (is (= [500 "ProcessEngineException"] (take 2 (error (call env :delete (str "/process-definition/" id))))))
         (is (= [200 ""] (call env :delete (str "/process-definition/" id "?cascade=true"))))
         (is (= [200 {"count" 0}] (call env :get "/process-definition/count")))
         (is (= [200 {"count" 0}] (call env :get "/process-instance/count"))))))))

(deftest instances-and-variables
  (run-kinds
   (fn [env]
     (let [def-id (deploy! env)
           [st started] (call env :post "/process-definition/key/inst/start"
                              {"businessKey" "B-1" "withVariablesInReturn" true
                               "variables" {"n" {"value" 5 "type" "Integer"}
                                            "s" {"value" "x"}
                                            "b" {"value" "aGk=" "type" "Bytes"}}})
           pid (get started "id")
           base (str "/process-instance/" pid)]
       (testing "start"
         (is (= 200 st) (pr-str started))
         (is (= {"definitionId" def-id "businessKey" "B-1" "ended" false "suspended" false
                 "definitionKey" "inst"}
                (select-keys started ["definitionId" "businessKey" "ended" "suspended" "definitionKey"])))
         (is (= {"type" "Integer" "value" 5 "valueInfo" {}} (get-in started ["variables" "n"])))
         (is (= [400 "InvalidRequestException"]
                (take 2 (error (call env :post "/process-definition/key/inst/start"
                                     {"variables" {"x" {"value" "abc" "type" "Integer"}}}))))))
       (testing "instance reads"
         (let [[st i] (call env :get base)]
           (is (= 200 st))
           (is (= {"links" [] "id" pid "definitionId" def-id "businessKey" "B-1" "ended" false
                   "suspended" false "caseInstanceId" nil "tenantId" nil "definitionKey" "inst"}
                  i))
           (is (= [200 [i]] (call env :get "/process-instance?processDefinitionKey=inst")))
           (is (= [200 [i]] (call env :post "/process-instance"
                                  {"businessKey" "B-1"
                                   "variables" [{"name" "n" "operator" "eq" "value" 5}]
                                   "sorting" [{"sortBy" "instanceId" "sortOrder" "asc"}]}))))
         (is (= [200 {"count" 0}] (call env :get "/process-instance/count?variables=n_eq_6")))
         (is (= [400 "InvalidRequestException" "Cannot set query parameter 'sortBy' to value 'foo'"]
                (error (call env :get "/process-instance?sortBy=foo&sortOrder=asc"))))
         (is (= [404 "InvalidRequestException" "Process instance with id nope does not exist"]
                (error (call env :get "/process-instance/nope")))))
       (testing "variables"
         (is (= {"type" "String" "value" "x" "valueInfo" {}}
                (second (call env :get (str base "/variables/s")))))
         (is (= #{"n" "s" "b"} (set (keys (second (call env :get (str base "/variables")))))))
         (is (= [200 "hi"] (call env :get (str base "/variables/b/data"))))
         (is (= 400 (first (call env :get (str base "/variables/n/data")))))
         (is (= [404 "InvalidRequestException" "process instance variable with name nope does not exist"]
                (error (call env :get (str base "/variables/nope")))))
         (is (= [500 "NullValueException" "execution nope doesn't exist: execution is null"]
                (error (call env :get "/process-instance/nope/variables"))))
         (is (= 204 (first (call env :put (str base "/variables/j") {"value" "{\"a\":1}" "type" "Json"}))))
         (is (= "Json" (get (second (call env :get (str base "/variables/j"))) "type")))
         (is (= [400 "InvalidRequestException" "Cannot put process instance variable x: Unsupported value type 'Foo'"]
                (error (call env :put (str base "/variables/x") {"value" 1 "type" "Foo"}))))
         (is (= 204 (first (call env :post (str base "/variables")
                                 {"modifications" {"d" {"value" 1.5}} "deletions" ["s"]}))))
         (is (= 204 (first (call env :delete (str base "/variables/j")))))
         (is (= 204 (first (call env :delete (str base "/variables/nope")))))
         (is (= #{"n" "b" "d"} (set (keys (second (call env :get (str base "/variables"))))))))
       (testing "executions and variable instances"
         (let [[_ [x :as xs]] (call env :get (str "/execution?processInstanceId=" pid))
               xid (get x "id")]
           (is (= 1 (count xs)))
           (is (= {"processInstanceId" pid "ended" false "tenantId" nil} (dissoc x "id")))
           (is (= [200 x] (call env :get (str "/execution/" xid))))
           (is (= pid (get (second (call env :get (str "/execution/" pid))) "id")))
           (is (= [200 {"count" 1}] (call env :post "/execution/count" {"activityId" "approve"})))
           (is (= 404 (first (call env :get "/execution/nope"))))
           ;; a task outside any sub-process shares the instance's scope
           (is (= #{"n" "b" "d"}
                  (set (keys (second (call env :get (str "/execution/" xid "/localVariables")))))))
           (is (= #{"n" "b" "d"}
                  (set (keys (second (call env :get (str "/execution/" pid "/localVariables"))))))))
         (let [[_ vs] (call env :get (str "/variable-instance?processInstanceIdIn=" pid
                                          "&sortBy=variableName&sortOrder=asc"))
               v (first vs)]
           (is (= ["b" "d" "n"] (map #(get % "name") vs)))
           (is (= {"processDefinitionId" def-id "processInstanceId" pid "executionId" pid
                   "activityInstanceId" pid}
                  (select-keys v ["processDefinitionId" "processInstanceId" "executionId" "activityInstanceId"])))
           (is (= [200 v] (call env :get (str "/variable-instance/" (get v "id")))))
           (is (= [200 "hi"] (call env :get (str "/variable-instance/" (get v "id") "/data"))))
           (is (= [200 {"count" 1}]
                  (call env :post "/variable-instance/count"
                        {"variableValues" [{"name" "n" "operator" "gt" "value" 4}]})))
           (is (= [404 "InvalidRequestException" "Variable instance with Id 'nope' does not exist."]
                  (error (call env :get "/variable-instance/nope"))))))
       (testing "activity instances"
         (let [[st t] (call env :get (str base "/activity-instances"))
               child (first (get t "childActivityInstances"))]
           (is (= 200 st))
           (is (= [pid def-id "processDefinition" "Inst"]
                  (map t ["id" "activityId" "activityType" "activityName"])))
           (is (= ["approve" "userTask" "Approve" pid]
                  (map child ["activityId" "activityType" "activityName" "parentActivityInstanceId"])))
           (is (str/starts-with? (get child "id") "approve:"))
           (is (= 1 (count (get child "executionIds"))))))
       (testing "suspend and delete"
         (is (= 204 (first (call env :put (str base "/suspended") {"suspended" true}))))
         (is (true? (get (second (call env :get base)) "suspended")))
         (is (= 204 (first (call env :put (str base "/variables/while") {"value" "suspended"}))))
         (is (= 204 (first (call env :put "/process-instance/suspended"
                                 {"suspended" false "processDefinitionKey" "inst"}))))
         (is (false? (get (second (call env :get base)) "suspended")))
         (is (= 204 (first (call env :put "/process-instance/nope/suspended" {"suspended" true}))))
         (is (= 204 (first (call env :delete (str base "?skipCustomListeners=true")))))
         (is (= [404 "InvalidRequestException"
                 (str "No process instance found for id '" pid "': processInstance is null")]
                (error (call env :delete base))))
         (is (= 204 (first (call env :delete (str base "?failIfNotExists=false")))))
         (is (= [200 {"count" 0}] (call env :get "/process-instance/count")))
         (is (= 500 (first (call env :get (str base "/variables")))))
         (is (= 200 (first (call env :get (str "/process-definition/" (enc def-id)))))))))))
