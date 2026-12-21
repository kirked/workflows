;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.operations-test
  "Phase 10 audit operations against Camunda 7.24 and an in-process target on H2: job deletion
   and due date recalculation, execution signal, trigger and create-incident, message
   subscriptions, process definition statistics and static called definitions, redeploy,
   history reports, annotations, candidate group counts and the engine-level resources. Needs
   CAMUNDA_URL (Run auth on, job executor off, no deployments). Not compared (see README): ids,
   timestamps, the schema log entries and the registered deployments."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [differential.events-test :as events]
            [differential.harness :as h]))

(def ^:private dir "test/differential/models/")

(defn- req
  ([method path] (req method path nil))
  ([method path body] (cond-> {:method method :path (str "/engine-rest" path)}
                        body (assoc :body body))))

(defn- ignoring
  [step & paths]
  (assoc step :ignore (vec paths)))

(defn- save
  [step k path]
  (assoc step :save {k path}))

(defn- start
  [key save-as & [vars]]
  (-> (req :post (str "/process-definition/key/" key "/start") {:variables (or vars {})})
      (ignoring [:body "links"] [:body "id"] [:body "definitionId"])
      (save save-as [:body "id"])))

(def ^:private deploy
  {:method :post :path "/engine-rest/deployment/create"
   :multipart {:fields {:deployment-name "diff-ops"}
               :files [["a" "ops-main.bpmn" (str dir "ops-main.bpmn")]
                       ["b" "ops-wait.bpmn" (str dir "ops-wait.bpmn")]
                       ["c" "ops-call.bpmn" (str dir "ops-call.bpmn")]
                       ["d" "ops-drd.dmn" (str dir "ops-drd.dmn")]]}
   :ignore [[:body]]
   :save {:dep [:body "id"]}})

(defn- definition
  [key save-as]
  (-> (req :get (str "/process-definition?key=" key))
      (ignoring [:body])
      (save save-as [:body 0 "id"])))

(def ^:private noisy
  [[:body 0 "id"] [:body "id"] [:body 0 "processDefinitionId"] [:body "processDefinitionId"]
   [:body 0 "definitionId"] [:body 0 "deploymentId"] [:body 0 "executionId"]
   [:body 0 "processInstanceId"] [:body 0 "rootProcessInstanceId"] [:body 0 "createTime"]
   [:body 0 "created"] [:body 0 "due"] [:body 0 "dueDate"] [:body 0 "taskId"]
   [:body 0 "activityInstanceId"] [:body 0 "timestamp"] [:body 0 "operationId"]
   [:body 0 "removalTime"] [:body 0 "causeIncidentId"] [:body 0 "rootCauseIncidentId"]
   [:body 0 "jobId"] [:body 0 "jobDefinitionId"] [:body 0 "incidentTimestamp"]
   [:body 0 "caseExecutionId"] [:body 0 "caseInstanceId"] [:body 0 "startTime"] [:body 0 "endTime"]
   [:body 0 "durationInMillis"] [:body 0 "taskId"]])

(def ^:private steps
  [deploy
   (definition "opsMain" :pdm)
   (definition "opsCall" :pdc)
   (definition "opsWait" :pdw)
   ;; static called definitions
   (ignoring (req :get "/process-definition/${pdc}/static-called-process-definitions")
             [:body 0 "id"] [:body 0 "deploymentId"] [:body 0 "callingProcessDefinitionId"]
             [:body 0 "version"])
   (req :get "/process-definition/${pdw}/static-called-process-definitions")
   (req :get "/process-definition/nope/static-called-process-definitions")
   ;; jobs
   (start "opsMain" :m1)
   (start "opsMain" :m2)
   (-> (req :get "/job?processInstanceId=${m1}") (ignoring [:body]) (save :j1 [:body 0 "id"]))
   (-> (req :get "/job?processInstanceId=${m2}") (ignoring [:body]) (save :j2 [:body 0 "id"]))
   (ignoring (req :post "/job/${j1}/duedate/recalculate") [:body "message"])
   (req :post "/job/nope/duedate/recalculate")
   (ignoring (req :delete "/job/${j1}") [:body "message"])
   (ignoring (req :delete "/job/${j1}") [:body "message"])
   (req :delete "/job/nope")
   (req :post "/job/${j2}/execute")
   (-> (req :get "/job?processInstanceId=${m2}") (ignoring [:body]) (save :t2 [:body 0 "id"]))
   (-> (req :post "/job/${t2}/duedate/recalculate") (assoc :query {:creationDateBased "false"}))
   (req :post "/job/${t2}/duedate/recalculate")
   (req :delete "/job/${t2}")
   (req :get "/job?processInstanceId=${m2}")
   ;; executions
   (start "opsWait" :w1)
   (-> (req :get "/event-subscription?processInstanceId=${w1}") (ignoring [:body]) (save :x1 [:body 0 "executionId"]))
   (ignoring (req :get "/execution/${x1}/messageSubscriptions/opsMsg")
             [:body "id"] [:body "createdDate"] [:body "executionId"] [:body "processInstanceId"]
             [:body "processDefinitionId"])
   (ignoring (req :get "/execution/${x1}/messageSubscriptions/nope") [:body "message"])
   (req :get "/execution/nope/messageSubscriptions/opsMsg")
   (ignoring (req :post "/execution/${x1}/messageSubscriptions/nope/trigger" {}) [:body "message"])
   (req :post "/execution/${x1}/messageSubscriptions/opsMsg/trigger" {:variables {:v {:value 1}}})
   (ignoring (req :post "/execution/${x1}/messageSubscriptions/opsMsg/trigger" {}) [:body "message"])
   (req :post "/execution/nope/signal" {})
   (-> (req :get "/process-instance/${w1}/activity-instances") (ignoring [:body])
       (save :x2 [:body "childActivityInstances" 0 "executionIds" 0]))
   (req :post "/execution/${x2}/signal" {:variables {:s {:value "x"}}})
   (ignoring (req :post "/execution/${x2}/signal" {}) [:body "message"])
   (assoc (req :get "/history/variable-instance?processInstanceId=${w1}&sortBy=variableName&sortOrder=asc")
          :ignore (into noisy (for [k ["id" "processInstanceId" "rootProcessInstanceId" "executionId"
                                       "activityInstanceId" "processDefinitionId" "createTime"]]
                                [:body 1 k])))
   ;; incidents
   (start "opsMain" :m3)
   (-> (req :get "/job?processInstanceId=${m3}") (ignoring [:body]) (save :j3 [:body 0 "id"]))
   (req :post "/job/${j3}/execute")
   (-> (req :get "/task?processInstanceId=${m3}") (ignoring [:body]) (save :x3 [:body 0 "executionId"]))
   (req :post "/execution/${x3}/create-incident" {})
   (ignoring (req :post "/execution/${x3}/create-incident"
                  {:incidentType "ops" :configuration "cfg" :message "msg"})
             [:body "id"] [:body "processDefinitionId"] [:body "processInstanceId"]
             [:body "executionId"] [:body "incidentTimestamp"] [:body "rootCauseIncidentId"]
             [:body "causeIncidentId"] [:body "jobDefinitionId"])
   (req :post "/execution/nope/create-incident" {:incidentType "ops"})
   (ignoring (req :get "/incident?processInstanceId=${m3}")
             [:body 0 "id"] [:body 0 "processDefinitionId"] [:body 0 "processInstanceId"]
             [:body 0 "executionId"] [:body 0 "incidentTimestamp"] [:body 0 "rootCauseIncidentId"]
             [:body 0 "causeIncidentId"] [:body 0 "jobDefinitionId"])
   ;; statistics, candidate group count
   (ignoring (req :get "/process-definition/statistics?failedJobs=true&incidents=true")
             [:body] )
   (req :get "/process-definition/statistics?incidents=true&rootIncidents=true")
   (req :get "/task/report/candidate-group-count")
   ;; decisions and reports
   (-> (req :get "/decision-requirements-definition?key=opsDrd") (ignoring [:body]) (save :drd [:body 0 "id"]))
   (ignoring (req :post "/decision-definition/key/opsA/evaluate" {}) [:body])
   (req :get "/history/decision-requirements-definition/${drd}/statistics")
   (req :get "/history/decision-requirements-definition/nope/statistics")
   (req :get "/history/process-instance/report")
   (req :get "/history/process-instance/report?reportType=x")
   (req :get "/history/process-instance/report?reportType=duration")
   (req :get "/history/process-instance/report?reportType=duration&periodUnit=week")
   (req :get "/history/process-instance/report?reportType=duration&periodUnit=month&startedAfter=bad")
   (req :get "/history/process-instance/report?reportType=duration&periodUnit=month&processDefinitionKeyIn=opsMain")
   (req :get "/history/task/report")
   (req :get "/history/task/report?reportType=count")
   (req :get "/history/task/report?reportType=count&groupBy=zz")
   (req :get "/history/task/report?reportType=duration")
   (req :get "/history/task/report?reportType=count&groupBy=taskName")
   ;; annotations
   (req :delete "/process-instance/${m3}")
   (-> (req :get "/history/user-operation?processInstanceId=${m3}&operationType=Delete") (ignoring [:body])
       (save :op [:body 0 "operationId"]))
   (req :put "/history/user-operation/${op}/set-annotation" {:annotation "note"})
   (assoc (req :get "/history/user-operation?processInstanceId=${m3}&operationType=Delete")
          :ignore [[:body]])
   (req :put "/history/user-operation/${op}/set-annotation" {})
   (req :put "/history/user-operation/nope/set-annotation" {:annotation "x"})
   (req :put "/history/user-operation/${op}/clear-annotation")
   (req :put "/history/user-operation/nope/clear-annotation")
   (assoc (req :get "/history/user-operation?processInstanceId=${m3}&operationType=Delete")
          :ignore [[:body]])
   ;; redeploy
   (ignoring (req :post "/deployment/${dep}/redeploy" {:resourceNames ["ops-wait.bpmn"]})
             [:body "id"] [:body "deploymentTime"] [:body "links"] [:body "deployedProcessDefinitions"]
             [:body "deployedDecisionDefinitions"] [:body "deployedDecisionRequirementsDefinitions"]
             [:body "deployedCaseDefinitions"])
   (req :post "/deployment/${dep}/redeploy" {:resourceNames ["nope.bpmn"]})
   (req :post "/deployment/nope/redeploy" {})
   ;; engine level
   (ignoring (req :get "/identity/password-policy") [:body])
   (ignoring (req :get "/schema/log") [:body])
   (req :delete "/metrics/task-worker?date=bad")
   (req :delete "/metrics/task-worker?date=2020-01-01T00:00:00.000%2B0000")
   (-> (req :delete "/metrics/task-worker") (assoc :query {:date "2020-01-01T00:00:00.000+0000"}))
   (assoc (req :delete "/deployment/${dep}") :query {:cascade "true"})])

(defn- observe
  [url scenario auth]
  (h/normalize (:steps scenario) (h/run-scenario url scenario auth)))

(defn- camunda-auth
  []
  {:user (or (System/getenv "CAMUNDA_USER") "demo")
   :pass (or (System/getenv "CAMUNDA_PASSWORD") "demo")})

(deftest ^:differential operations-scenarios
  (let [cfg (h/config)]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (@#'events/start-target)
            scenario {:id :operations :steps steps}]
        (try
          (let [a (observe (:url camunda) scenario (camunda-auth))
                b (observe (:url target) scenario (:auth target))
                diffs (for [d (h/diff-results a b)]
                        (assoc d :request (select-keys (nth steps (:step d)) [:method :path :body])))]
            (is (empty? diffs) (str/join "\n" (map pr-str diffs))))
          (finally ((:stop target)) ((:stop camunda))))))))
