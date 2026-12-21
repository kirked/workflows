;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.history-schema-test
  "Every implemented history, metrics, cleanup and history-time-to-live operation of the compatible
   API, called in-process on H2 and, with Docker, PostgreSQL, with each status and body checked
   against the schema generated from the OpenAPI document. Requests come from the differential
   history scenarios (which run against Camunda) plus the extra scenario below. Operations with no
   route are listed in `expected-missing`."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [differential.history-test :as hist]
            [malli.core :as m]
            [malli.error :as me]
            [malli.transform :as mt]
            [reitit.core :as r]
            [wf.http.routes :as routes]
            [wf.openapi :as openapi]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream InputStream)
           (java.util Base64)))

(def ^:private schemas (delay (openapi/load-schemas)))
(def ^:private doc (delay (openapi/read-doc)))

(defn- in-scope?
  [path]
  (boolean (re-find (re-pattern (str "^/(history|metrics)|/history-time-to-live$|^/job/\\{id\\}$"
                                     "|/duedate/recalculate$|^/process-definition/statistics$"
                                     "|static-called-process-definitions$|^/task/report/candidate-group-count$"
                                     "|/redeploy$|^/deployment/registered$|^/schema/log$|/messageSubscriptions"
                                     "|^/execution/\\{id\\}/(signal|create-incident)$"))
                    path)))

(def ^:private scope
  (delay (into (sorted-map) (filter (fn [[_ {:keys [path]}]] (in-scope? path)))
               (:operations @schemas))))

;; Operations with no route yet.
(def ^:private expected-missing #{})

;;; Operations

(defn- path-regex
  [path]
  (re-pattern (str "^" (str/replace path #"\{[^}]+\}" "[^/]+") "$")))

(def ^:private matchers
  (delay (for [[id {:keys [method path]}] (:operations @schemas)]
           {:id id :method method :path path :re (path-regex path)
            :weight (count (re-seq #"\{" path))})))

(defn- operation-of
  [method uri]
  (->> @matchers
       (filter #(and (= method (:method %)) (re-matches (:re %) uri)))
       (sort-by :weight)
       first))

(defn- documented-statuses
  [{:keys [path method]}]
  (set (keys (get-in @doc ["paths" path (name method) "responses"]))))

(defn- implemented?
  "A route of the same shape handles the operation (a path parameter does not stand for a literal)."
  [router {:keys [method path]}]
  (let [shape (fn [p] (str/replace p #"\{[^}]+\}" "{}"))
        uri (str "/engine-rest" (str/replace path #"\{[^}]+\}" "x"))
        match (r/match-by-path router uri)]
    (boolean (and (some-> match :result (get method))
                  (= (shape (str "/engine-rest" path)) (shape (:template match)))))))

;;; Environment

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
                deps {:compat? true :deploy svc}]
            (f {:handler (routes/handler deps) :router (routes/router deps)}))))
      (finally (stop)))))

(defn- bytes-of
  [b]
  (cond (instance? InputStream b) (.readAllBytes ^InputStream b)
        (string? b) (.getBytes ^String b "UTF-8")
        (bytes? b) b
        :else nil))

(defn- send!
  [{:keys [handler]} method uri query-string body content-type]
  (let [resp (handler {:request-method method :uri uri :query-string query-string :scheme :http
                       :server-name "localhost" :server-port 80
                       :headers (if body {"content-type" content-type} {})
                       :body (when body (ByteArrayInputStream. ^bytes body))})
        raw (bytes-of (:body resp))
        ct (or (get-in resp [:headers "Content-Type"]) (get-in resp [:headers "content-type"]) "")]
    {:status (:status resp) :content-type ct :raw raw
     :body (when (and raw (str/includes? ct "json") (pos? (alength ^bytes raw)))
             (json/read-json (String. ^bytes raw "UTF-8")))}))

(defn- multipart
  [{:keys [fields files]}]
  (let [b "xxBOUNDARYxx"
        out (java.io.ByteArrayOutputStream.)
        w (fn [s] (.write out (.getBytes ^String s "UTF-8")))]
    (doseq [[k v] fields]
      (w (str "--" b "\r\nContent-Disposition: form-data; name=\"" (name k) "\"\r\n\r\n" v "\r\n")))
    (doseq [[field fname content] files]
      (w (str "--" b "\r\nContent-Disposition: form-data; name=\"" field "\"; filename=\"" fname "\"\r\n\r\n"))
      (.write out ^bytes (bytes-of content))
      (w "\r\n"))
    (w (str "--" b "--\r\n"))
    [(.toByteArray out) (str "multipart/form-data; boundary=" b)]))

(defn- subst
  [s vars]
  (str/replace s #"\$\{([^}]+)\}" (fn [[m k]] (str (get vars (keyword k) m)))))

(defn- file-content
  [x]
  (if (and (string? x) (.exists (io/file x))) (io/file x) x))

(defn- run-step
  [transport vars {:keys [method path query body] :as step}]
  (let [mp (:multipart step)
        path (subst path vars)
        [uri qs] (str/split (str/replace-first path #"^/engine-rest" "") #"\?" 2)
        qs (str/join "&" (remove str/blank? [qs (when query
                                                  (str/join "&" (map (fn [[k v]] (str (name k) "=" v)) query)))]))
        [bytes ct] (cond
                     mp (multipart {:fields (:fields mp)
                                    :files (for [[f n content] (:files mp)]
                                             [f n (let [c (file-content content)]
                                                    (if (instance? java.io.File c) (java.nio.file.Files/readAllBytes (.toPath ^java.io.File c)) c))])})
                     body [(.getBytes ^String (json/write-json-str
                                               (walk/postwalk #(cond-> % (string? %) (subst vars)) body))
                                      "UTF-8")
                           "application/json"]
                     :else [nil nil])]
    (assoc (transport method (str "/engine-rest" uri) (not-empty qs) bytes ct) :uri uri)))

;;; Validation

(defn- explain
  [schema value]
  (some-> (m/explain schema value) me/humanize))

(defn- check
  "Problems of one response against the document: nil when it conforms."
  [{:keys [uri method]} {:keys [status body content-type raw]}]
  (if-let [op (operation-of method uri)]
    (let [code (str status)
          documented (documented-statuses op)]
      (cond
        (not (contains? documented code))
        {:op (:id op) :problem (str "status " code " not documented " (sort documented))
         :body (some-> raw (#(String. ^bytes % "UTF-8")) (as-> t (subs t 0 (min 300 (count t)))))}

        :else
        (when-let [schema (openapi/operation-schema @schemas (:id op) code)]
          (when (and (some? body) (str/includes? content-type "json"))
            (let [keyed (m/decode schema body (mt/key-transformer {:decode keyword}))]
              (when-let [e (explain schema keyed)]
                {:op (:id op) :problem "body" :errors e}))))))
    {:problem (str "no operation for " method " " uri)}))

;;; Scenarios

(defn- q
  [& kvs]
  (apply array-map kvs))

(defn- req
  ([method path] {:method method :path (str "/engine-rest" path)})
  ([method path body] (cond-> (req method path) body (assoc :body body))))

(defn- save
  [step m]
  (assoc step :save m))

(def ^:private decisions
  (str "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/dmn\" id=\"g\" name=\"Graph\" namespace=\"urn:g\">"
       "<decision id=\"base\" name=\"D base\" camunda:historyTimeToLive=\"5\">"
       "<variable name=\"base\"/><literalExpression><text>x + 1</text></literalExpression></decision>"
       "<decision id=\"top\" name=\"D top\" camunda:historyTimeToLive=\"5\">"
       "<informationRequirement><requiredDecision href=\"#base\"/></informationRequirement>"
       "<decisionTable><input id=\"i\" label=\"In\"><inputExpression><text>base</text></inputExpression></input>"
       "<output id=\"o\" name=\"o\" typeRef=\"string\"/>"
       "<rule id=\"r1\"><inputEntry><text>&gt; 1</text></inputEntry>"
       "<outputEntry><text>\"big\"</text></outputEntry></rule></decisionTable></decision></definitions>"))

(def ^:private rule-process
  (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"d\" targetNamespace=\"n\">"
       "<process id=\"dp\" isExecutable=\"true\" camunda:historyTimeToLive=\"5\">"
       "<startEvent id=\"s\"/><sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"rule\"/>"
       "<businessRuleTask id=\"rule\" camunda:decisionRef=\"top\" camunda:resultVariable=\"r\"/>"
       "<sequenceFlow id=\"f2\" sourceRef=\"rule\" targetRef=\"wait\"/>"
       "<receiveTask id=\"wait\"/></process></definitions>"))

(defn- list-count
  "A list request with its count and a sorted, paged and POST variant."
  [path filters sort-by-key]
  (let [query (fn [m] (str path (when (seq m) "?")
                           (str/join "&" (map (fn [[k v]] (str (name k) "=" v)) m))))]
    (cond-> [(req :get (query filters))
             (req :get (query (assoc filters :firstResult 0 :maxResults 1)))
             (req :get (str path "/count" (when (seq filters) "?")
                            (str/join "&" (map (fn [[k v]] (str (name k) "=" v)) filters))))
             (req :post path (merge filters {}))
             (req :post (str path "/count") (merge filters {}))]
      sort-by-key (into [(req :get (query (assoc filters :sortBy sort-by-key :sortOrder "desc")))
                         (req :post path (assoc filters :sorting [{:sortBy sort-by-key :sortOrder "asc"}]))]))))

(def ^:private file-b64 (.encodeToString (Base64/getEncoder) (.getBytes "file body" "UTF-8")))

(def ^:private extra-steps
  (vec
   (concat
    [(save (req :get "/process-definition?deploymentId=${dep}") {:pd [:body 0 "id"]})
     (assoc (req :post "/deployment/create")
            :multipart {:fields {:deployment-name "decisions"}
                        :files [["a" "g.dmn" decisions] ["b" "dp.bpmn" rule-process]]}
            :save {:ddep [:body "id"]})
     (save (req :get "/decision-definition/key/top") {:dd [:body "id"] :drd [:body "decisionRequirementsDefinitionId"]})
     (save (req :get "/process-definition/key/dp") {:dpd [:body "id"]})
     (req :post "/decision-definition/key/top/evaluate" {:variables {:x {:value 1}}})
     (req :post "/decision-definition/key/top/evaluate" {:variables {:x {:value 0}}})
     (req :post "/process-definition/key/dp/start" {:variables {:x {:value 3 :type "Integer"}}})
     (req :put "/process-instance/${b}/variables/f"
          {:type "File" :value file-b64 :valueInfo {:filename "f.txt" :mimeType "text/plain"}})
     (req :put "/process-instance/${b}/variables/f"
          {:type "File" :value file-b64 :valueInfo {:filename "g.txt" :mimeType "text/plain"}})
     (req :put "/process-instance/${b}/variables/obj"
          {:type "Object" :value "{\"k\":1}" :valueInfo {:objectTypeName "java.util.HashMap"
                                                         :serializationDataFormat "application/json"}})
     (req :put "/process-instance/${b}/variables/js" {:type "Json" :value "{\"a\":[1,2]}"})
     (req :put "/process-instance/${b}/variables/dbl" {:type "Double" :value 1.5})
     (req :put "/process-instance/${b}/variables/flag" {:type "Boolean" :value true})
     (req :put "/process-instance/${b}/variables/nul" {:type "String" :value nil})]
    ;; ids of rows to fetch one by one
    [(save (req :get "/history/variable-instance?processInstanceId=${b}&variableName=f")
           {:fv [:body 0 "id"]})
     (save (req :get "/history/variable-instance?processInstanceId=${a}&variableName=who")
           {:wv [:body 0 "id"]})
     (save (req :get "/history/detail?processInstanceId=${b}&variableNameLike=f&sortBy=time&sortOrder=asc")
           {:fd [:body 0 "id"]})
     (save (req :get "/history/detail?processInstanceId=${a}&variableName=who")
           {:wd [:body 0 "id"]})
     (save (req :get "/history/job-log?processInstanceId=${a}&failureLog=true") {:jl [:body 0 "id"]})
     (save (req :get "/history/job-log?processInstanceId=${a}&creationLog=true") {:jlc [:body 0 "id"]})
     (save (req :get "/history/external-task-log?processInstanceId=${a}&failureLog=true") {:el [:body 0 "id"]})
     (save (req :get "/history/external-task-log?processInstanceId=${a}&successLog=true") {:els [:body 0 "id"]})
     (save (req :get "/history/user-operation?processInstanceId=${a}") {:uo [:body 0 "operationId"]})
     (save (req :get "/history/incident?processInstanceId=${a}") {:inc [:body 0 "id"]})
     (save (req :get "/history/activity-instance?processInstanceId=${a}") {:ai [:body 0 "id"]})
     (save (req :get "/history/task?processInstanceId=${a}") {:ht [:body 0 "id"]})
     (save (req :get "/history/decision-instance?decisionDefinitionKey=top") {:di [:body 0 "id"]})]
    [(req :get "/history/variable-instance/${fv}") (req :get "/history/variable-instance/${fv}/data")
     (req :get "/history/variable-instance/${wv}") (req :get "/history/variable-instance/${wv}/data")
     (req :get "/history/variable-instance/nope/data")
     (req :get "/history/variable-instance?processInstanceId=${b}&deserializeValues=false")
     (req :get "/history/variable-instance?processInstanceId=${b}&sortBy=variableName&sortOrder=asc&maxResults=2")
     (req :post "/history/detail" {:processInstanceId "${b}" :variableUpdates true
                                   :sorting [{:sortBy "variableName" :sortOrder "asc"}]})
     (req :post "/history/detail" {:processInstanceIdIn ["${a}" "${b}"] :occurredAfter "2000-01-01T00:00:00.000+0000"})
     (req :post "/history/detail/count" {:processInstanceId "${b}"})
     (req :get "/history/detail?processInstanceId=${b}&deserializeValues=false&sortBy=time&sortOrder=desc&firstResult=1&maxResults=3")
     (req :get "/history/detail/count?processInstanceId=${b}&variableUpdates=true")
     (req :post "/history/external-task-log" {:processInstanceId "${a}" :failureLog true
                                              :sorting [{:sortBy "timestamp" :sortOrder "desc"}]})
     (req :post "/history/external-task-log/count" {:processInstanceId "${a}"})
     (req :get "/history/detail/${fd}") (req :get "/history/detail/${fd}/data")
     (req :get "/history/detail/${wd}") (req :get "/history/detail/${wd}/data")
     (req :get "/history/detail/nope/data")
     (req :get "/history/job-log/${jl}") (req :get "/history/job-log/${jl}/stacktrace")
     (req :get "/history/job-log/${jlc}") (req :get "/history/job-log/${jlc}/stacktrace")
     (req :get "/history/external-task-log/${el}") (req :get "/history/external-task-log/${el}/error-details")
     (req :get "/history/external-task-log/${els}") (req :get "/history/external-task-log/${els}/error-details")
     (req :get "/history/incident?incidentId=${inc}") (req :get "/history/incident/count?incidentId=${inc}")
     (req :get "/history/activity-instance/${ai}") (req :get "/history/activity-instance/nope")
     (req :get "/history/task?taskId=${ht}") (req :get "/history/process-instance/${a}")
     (req :get "/history/process-instance/${b}") (req :get "/history/process-instance/${c}")
     (req :get "/history/process-instance?processInstanceId=${b}")
     (req :get "/history/process-instance?finished=true&sortBy=endTime&sortOrder=desc&maxResults=2")
     (req :post "/history/process-instance" {:processInstanceIds ["${a}" "${b}"]
                                             :sorting [{:sortBy "startTime" :sortOrder "desc"}]})
     (req :post "/history/process-instance/count" {:unfinished true})]
    ;; decisions
    (list-count "/history/decision-instance" {} "evaluationTime")
    (list-count "/history/decision-instance" {:decisionDefinitionKey "top"} "evaluationTime")
    (list-count "/history/decision-instance" {:decisionDefinitionKey "base" :includeInputs true
                                              :includeOutputs true} "evaluationTime")
    [(req :get "/history/decision-instance/${di}")
     (req :get "/history/decision-instance/${di}?includeInputs=true&includeOutputs=true&disableBinaryFetching=true")
     (req :get "/history/decision-instance/nope")
     (req :get "/history/decision-instance?decisionDefinitionId=${dd}&processInstanceId=nope")
     (req :get "/history/decision-instance?decisionRequirementsDefinitionId=${drd}")
     (req :get "/history/decision-instance?rootDecisionInstancesOnly=true&maxResults=1&firstResult=1")
     (req :get "/history/decision-instance?evaluatedBefore=2000-01-01T00:00:00.000%2B0000")
     (req :get "/history/decision-instance?sortBy=nope&sortOrder=asc")
     (req :post "/history/decision-instance" {:decisionDefinitionKeyIn ["top" "base"] :includeInputs true
                                              :sorting [{:sortBy "evaluationTime" :sortOrder "asc"}]})
     (req :get "/history/decision-requirements-definition/${drd}/statistics")]
    ;; time to live
    [(req :put "/process-definition/${pd}/history-time-to-live" {:historyTimeToLive 3})
     (req :put "/process-definition/${pd}/history-time-to-live" {:historyTimeToLive nil})
     (req :put "/process-definition/${pd}/history-time-to-live" {:historyTimeToLive -1})
     (req :put "/process-definition/nope/history-time-to-live" {:historyTimeToLive 1})
     (req :put "/process-definition/key/hl/history-time-to-live" {:historyTimeToLive 2})
     (req :put "/process-definition/key/nope/history-time-to-live" {:historyTimeToLive 2})
     (req :put "/process-definition/key/hl/tenant-id/t1/history-time-to-live" {:historyTimeToLive 2})
     (req :put "/decision-definition/${dd}/history-time-to-live" {:historyTimeToLive 4})
     (req :put "/decision-definition/${dd}/history-time-to-live" {:historyTimeToLive -4})
     (req :put "/decision-definition/nope/history-time-to-live" {:historyTimeToLive 4})
     (req :put "/decision-definition/key/top/history-time-to-live" {:historyTimeToLive 4})
     (req :put "/decision-definition/key/nope/history-time-to-live" {:historyTimeToLive 4})
     (req :put "/decision-definition/key/top/tenant-id/t1/history-time-to-live" {:historyTimeToLive 4})]
    ;; cleanable reports and cleanup
    (concat
     (list-count "/history/process-definition/cleanable-process-instance-report" {} nil)
     (list-count "/history/decision-definition/cleanable-decision-instance-report" {} nil)
     [(req :get "/history/process-definition/cleanable-process-instance-report?sortBy=finished&sortOrder=desc&maxResults=1")
      (req :get "/history/process-definition/cleanable-process-instance-report?processDefinitionIdIn=${pd}&compact=true")
      (req :get "/history/process-definition/cleanable-process-instance-report?processDefinitionKeyIn=hl")
      (req :get "/history/process-definition/cleanable-process-instance-report?sortBy=nope&sortOrder=asc")
      (req :get "/history/decision-definition/cleanable-decision-instance-report?sortBy=finished&sortOrder=asc")
      (req :get "/history/decision-definition/cleanable-decision-instance-report?decisionDefinitionKeyIn=top&compact=true")
      (req :get "/history/decision-definition/cleanable-decision-instance-report/count?compact=true")
      (req :get "/history/batch/cleanable-batch-report") (req :get "/history/batch/cleanable-batch-report/count")
      (req :get "/history/cleanup/configuration") (req :get "/history/cleanup/job")
      (req :get "/history/cleanup/jobs") (req :post "/history/cleanup")
      (assoc (req :post "/history/cleanup") :query (q :immediatelyDue "true"))
      (req :get "/history/cleanup/job") (req :get "/history/cleanup/jobs")])
    ;; operations of the Phase 10 audit, on models of their own
    [(assoc (req :post "/deployment/create")
            :multipart {:fields {:deployment-name "ops"}
                        :files [["a" "ops-main.bpmn" "test/differential/models/ops-main.bpmn"]
                                ["b" "ops-wait.bpmn" "test/differential/models/ops-wait.bpmn"]
                                ["c" "ops-call.bpmn" "test/differential/models/ops-call.bpmn"]]}
            :save {:odep [:body "id"]})
     (save (req :get "/process-definition/key/opsCall") {:opc [:body "id"]})
     (save (req :post "/process-definition/key/opsMain/start" {}) {:om1 [:body "id"]})
     (save (req :post "/process-definition/key/opsMain/start" {}) {:om2 [:body "id"]})
     (save (req :get "/job?processInstanceId=${om1}") {:oj1 [:body 0 "id"]})
     (save (req :get "/job?processInstanceId=${om2}") {:oj2 [:body 0 "id"]})
     (req :get "/job/${oj1}")
     (req :delete "/job/${oj1}")
     (req :post "/job/${oj2}/execute")
     (save (req :get "/job?processInstanceId=${om2}") {:otj [:body 0 "id"]})
     (req :post "/job/${otj}/duedate/recalculate")
     (assoc (req :post "/job/${otj}/duedate/recalculate") :query (q :creationDateBased "false"))
     (req :post "/execution/${om2}/create-incident" {:incidentType "ops" :configuration "c" :message "m"})
     (save (req :post "/process-definition/key/opsWait/start" {}) {:ow [:body "id"]})
     (save (req :get "/event-subscription?processInstanceId=${ow}") {:ox [:body 0 "executionId"]})
     (req :get "/execution/${ox}/messageSubscriptions/opsMsg")
     (req :post "/execution/${ox}/messageSubscriptions/opsMsg/trigger" {})
     (save (req :get "/process-instance/${ow}/activity-instances")
           {:ox2 [:body "childActivityInstances" 0 "executionIds" 0]})
     (req :post "/execution/${ox2}/signal" {})
     (req :get "/process-definition/${opc}/static-called-process-definitions")
     (req :get "/process-definition/statistics?failedJobs=true&incidents=true")
     (req :get "/task/report/candidate-group-count")
     (req :post "/deployment/${odep}/redeploy" {})
     (req :get "/deployment/registered")
     (req :get "/schema/log") (req :post "/schema/log" {})]
    ;; metrics and statistics
    [(req :get "/metrics") (req :get "/metrics?name=process-instances")
     (req :get "/metrics?name=activity-instance-start&interval=3600&maxResults=2&aggregateByReporter=true")
     (req :get "/metrics?name=decision-instances&startDate=2000-01-01T00:00:00.000%2B0000&endDate=2100-01-01T00:00:00.000%2B0000")
     (req :get "/metrics?name=nope") (req :get "/metrics?interval=x")
     (req :get "/metrics/process-instances/sum") (req :get "/metrics/decision-instances/sum")
     (req :get "/metrics/activity-instance-end/sum?startDate=2000-01-01T00:00:00.000%2B0000")
     (req :get "/metrics/executed-decision-elements/sum") (req :get "/metrics/job-failed/sum")
     (req :get "/metrics/nope/sum")
     (req :get "/history/process-definition/${pd}/statistics")
     (req :get "/history/process-definition/${pd}/statistics?canceled=true&finished=true&completeScope=true&incidents=true")
     (req :get "/history/process-definition/${dpd}/statistics?incidents=true")
     (req :get "/history/process-definition/nope/statistics")
     (req :get "/history/process-instance/report?reportType=duration&periodUnit=month")
     (req :get "/history/task/report?reportType=count&groupBy=taskName")
     (req :get "/history/batch") (req :get "/history/batch/count") (req :get "/history/batch/nope")
     (save (req :post "/job/retries" {:jobIds ["x"] :retries 1}) {:bat [:body "id"]})
     (req :get "/history/batch/${bat}")
     (req :post "/history/batch/set-removal-time" {:historicBatchIds ["${bat}"] :clearedRemovalTime true})
     (req :delete "/history/batch/${bat}")
     (req :put "/history/user-operation/${uo}/set-annotation" {:annotation "note"})
     (req :put "/history/user-operation/${uo}/clear-annotation")
     (req :delete "/metrics/task-worker")
     (req :post "/history/process-instance/delete" {:historicProcessInstanceIds ["${c}"]})
     (req :post "/history/decision-instance/delete" {:historicDecisionInstanceIds ["${di}"]})
     (req :post "/history/process-instance/set-removal-time" {:historicProcessInstanceIds ["${c}"] :absoluteRemovalTime "2100-01-01T00:00:00.000+0000"})
     (req :post "/history/decision-instance/set-removal-time" {:historicDecisionInstanceIds ["${di}"] :clearedRemovalTime true})]
    ;; deletions last
    [(req :delete "/history/variable-instance/${wv}") (req :delete "/history/variable-instance/${wv}")
     (req :delete "/history/process-instance/${a}/variable-instances")
     (req :delete "/history/process-instance/${b}/variable-instances")
     (req :delete "/history/process-instance/nope/variable-instances")
     (req :delete "/history/process-instance/${c}") (req :delete "/history/process-instance/${c}")
     (req :delete "/history/process-instance/${b}")])))

(def ^:private extra
  {:id :extra
   :steps (vec (concat [@#'hist/deploy] @#'hist/setup extra-steps))})

(defn- scenarios
  []
  (conj (vec @#'hist/scenarios) extra))

;;; Run

(defn- run-scenario
  "Runs the steps of `scenario`; returns {:calls [[op status]...] :problems [...]}."
  [transport implemented {:keys [id steps]}]
  (loop [[step & more] steps, vars {}, calls [], problems []]
    (if-not step
      {:calls calls :problems problems}
      (let [resp (run-step transport vars step)
            vars (merge vars (update-vals (:save step) (fn [p] (get-in resp (into [:body] (rest p))))))
            op (operation-of (:method step) (:uri resp))
            in? (and op (in-scope? (:path op)) (or (nil? implemented) (contains? implemented (:id op))))
            problem (when in? (check {:uri (:uri resp) :method (:method step)} resp))]
        (recur more vars
               (cond-> calls in? (conj [(:id op) (:status resp)]))
               (cond-> problems problem
                       (conj (assoc problem :scenario id :step (str (name (:method step)) " " (:uri resp)
                                                                    (when-let [b (:body step)] (str " " (pr-str b))))
                                    :status (:status resp)))))))))

(defn- run-all
  "Runs every scenario; only operations in `implemented` (all when nil) are checked."
  [transport implemented]
  (let [rs (mapv #(run-scenario transport implemented %) (scenarios))]
    {:calls (mapcat :calls rs) :problems (mapcat :problems rs)}))

;; Answer 400 (tenants are not supported) where Camunda answers 404.
(def ^:private refused
  #{"updateHistoryTimeToLiveByProcessDefinitionKeyAndTenantId"
    "updateHistoryTimeToLiveByDecisionDefinitionKeyAndTenant"})

(deftest history-responses-conform
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (let [implemented (into #{} (comp (filter (fn [[_ op]] (implemented? (:router env) op)))
                                            (map key))
                                  @scope)
                {:keys [calls problems]}
                (run-all (fn [method uri qs body ct] (send! env method uri qs body ct)) implemented)
                ok (set (map first (filter #(< (second %) 400) calls)))
                answered (set (map first calls))]
            (testing "responses conform"
              (is (empty? problems) (str/join "\n" (map pr-str (distinct problems)))))
            (testing "operations without a route"
              (is (= expected-missing (set/difference (set (keys @scope)) implemented))))
            (testing "every implemented operation answered with success"
              (is (= #{} (set/difference implemented ok refused)))
              (is (= #{} (set/difference refused answered))))))))))
