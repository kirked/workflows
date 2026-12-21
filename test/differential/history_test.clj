;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.history-test
  "/history (process, activity, task, variable, incident and decision instances, details and the
   job, external task, identity link and user operation logs) and /metrics against Camunda 7.24
   and an in-process target on H2. Camunda's job executor must be off; CAMUNDA_USER and
   CAMUNDA_PASSWORD give its login (default demo). Lists are scoped to this run's instances. By
   design these differ from Camunda and are not asserted: execution ids, durations, hostnames,
   process definition versions, and the user operation log entries Camunda records for operations
   this engine has no event for (see wf.history.log)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [differential.events-test :as events]
            [differential.harness :as h])
  (:import (java.net URLEncoder)))

(def ^:private model "test/differential/models/hist-life.bpmn")

(def ^:private noisy
  ["executionId" "durationInMillis" "duration" "processDefinitionVersion" "hostname"
   "taskState" "jobDefinitionId" "deploymentId" "removalTime" "startUserId" "completeScope" "userId" "assignerId" "incidentMessage" "jobExceptionMessage" "workerId"
   "historyConfiguration" "configuration"])

(defn- observe
  [url {:keys [steps] :as scenario} auth]
  (let [raw (mapv (fn [step r]
                    (walk/postwalk #(cond (map? %) (apply dissoc % (into noisy (:drop step)))
                                          (string? %) (str/replace % #"\bhl:\d+:" "hl:v:")
                                          :else %)
                                   r))
                  steps (h/run-scenario url scenario auth))]
    (h/normalize steps raw)))

(defn- req
  ([method path] (req method path nil))
  ([method path body] (cond-> {:method method :path (str "/engine-rest" path)}
                        body (assoc :body body))))

(defn- enc
  [v]
  (URLEncoder/encode (str v) "UTF-8"))

(defn- query
  [path q]
  (req :get (str path (when (seq q) "?")
                 (str/join "&" (map (fn [[k v]] (str (name k) "=" (str/replace (enc v) #"%24%7B(\w+)%7D" "\\${$1}")))
                                    q)))))

(def ^:private run-id (subs (str (random-uuid)) 0 8))
(def ^:private sfx (str "-" run-id))

(def ^:private deploy
  {:method :post :path "/engine-rest/deployment/create"
   :multipart {:fields {:deployment-name "diff-history"}
               :files [["a" "hist-life.bpmn" model]]}
   :ignore [[:body "links"] [:body "deploymentTime"] [:body "deployedProcessDefinitions"]]
   :save {:dep [:body "id"] :pd [:body "deployedProcessDefinitions" "hl" "id"]}})

(defn- start
  [bk who save]
  (assoc (req :post "/process-definition/key/hl/start"
              {:businessKey (str bk sfx)
               :variables {:who {:value who} :n {:value 1 :type "Integer"}}})
         :ignore [[:body "links"]]
         :save {save [:body "id"]}))

(defn- fetch
  [bk]
  (assoc (req :post "/external-task/fetchAndLock"
              {:workerId "w1" :maxTasks 1
               :topics [{:topicName "hl-topic" :lockDuration 100000 :businessKey (str bk sfx)}]})
         :save {:et [:body 0 "id"]}))

(defn- on-task
  [method suffix & [body]]
  (req method (str "/task/${t}" suffix) body))

(def ^:private failing-execute
  (assoc (req :post "/job/${j}/execute") :ignore [[:body "message"]]))

(def ^:private setup
  [(start "A" "ann" :a)
   (start "B" "bob" :b)
   (start "C" "cy" :c)
   (fetch "A")
   (req :post "/external-task/${et}/failure"
        {:workerId "w1" :errorMessage "boom" :errorDetails "det" :retries 2 :retryTimeout 0})
   (fetch "A")
   (req :post "/external-task/${et}/complete"
        {:workerId "w1" :variables {:v1 {:value 5 :type "Integer"}}})
   (assoc (req :get "/task?processInstanceId=${a}") :save {:t [:body 0 "id"]})
   (on-task :post "/identity-links" {:groupId "g2" :type "candidate"})
   (on-task :post "/assignee" {:userId "dan"})
   (on-task :put "/localVariables/tv" {:value "x" :type "String"})
   (req :put "/process-instance/${a}/variables/v1" {:value 6 :type "Integer"})
   (on-task :post "/complete" {})
   (assoc (req :get "/job?processInstanceId=${a}") :save {:j [:body 0 "id"]})
   failing-execute failing-execute failing-execute
   (req :put "/process-instance/${a}/variables/log" {:value "L" :type "String"})
   (req :put "/job/${j}/retries" {:retries 1})
   (req :post "/job/${j}/execute")
   (fetch "B")
   (req :post "/external-task/${et}/complete" {:workerId "w1"})
   (req :delete "/process-instance/${c}" )])

(defn- lst
  ([path q] (lst path q nil))
  ([path q by]
   [(query path (cond-> q by (assoc :sortBy by :sortOrder "asc")))
    (query (str path "/count") q)]))

(defn- post
  ([path body] (post path body nil))
  ([path body by]
   [(req :post path (cond-> body by (assoc :sorting [{:sortBy by :sortOrder "asc"}])))
    (req :post (str path "/count") body)]))

(def ^:private scope {:processInstanceBusinessKeyLike (str "%" sfx)})

(def ^:private process-instances
  (let [p "/history/process-instance"
        s (fn [m] (merge scope m))]
    (concat
     (lst p (s {}) "businessKey") (lst p (s {}) "startTime") (lst p (s {}) "endTime")
     (lst p (s {}) "instanceId") (lst p (s {}) "definitionKey")
     (lst p (s {:finished "true"}) "businessKey") (lst p (s {:unfinished "true"}) "businessKey")
     (lst p (s {:completed "true"}) "businessKey") (lst p (s {:active "true"}) "businessKey")
     (lst p (s {:externallyTerminated "true"}) "businessKey")
     (lst p (s {:internallyTerminated "true"}) "businessKey")
     (lst p (s {:suspended "true"}) "businessKey")
     (lst p {:processInstanceId "${a}"}) (lst p {:processInstanceIds "${a},${b}"} "businessKey")
     (lst p {:processInstanceId "nope"})
     (lst p (s {:processInstanceBusinessKey (str "A" sfx)}))
     (lst p (s {:processInstanceBusinessKeyIn (str "A" sfx "," "B" sfx)}) "businessKey")
     (lst p (s {:processInstanceBusinessKeyLike (str "B%" sfx)}))
     (lst p {:processDefinitionId "${pd}" :unfinished "true"} "businessKey")
     (lst p (s {:processDefinitionKey "hl"}) "businessKey") (lst p (s {:processDefinitionKey "zz"}))
     (lst p (s {:processDefinitionKeyIn "hl,zz"}) "businessKey")
     (lst p (s {:processDefinitionKeyNotIn "hl"}))
     (lst p (s {:processDefinitionName "History life"}) "businessKey")
     (lst p (s {:processDefinitionNameLike "Hist%"}) "businessKey")
     (lst p (s {:processInstanceIdNotIn "${a}"}) "businessKey")
     (lst p (s {:rootProcessInstances "true"}) "businessKey")
     (lst p (s {:rootProcessInstanceId "${a}"}))
     (lst p (s {:superProcessInstanceId "${a}"})) (lst p (s {:subProcessInstanceId "${a}"}))
     (lst p (s {:startedBefore "2000-01-01T00:00:00.000+0000"}))
     (lst p (s {:startedAfter "2000-01-01T00:00:00.000+0000"}) "businessKey")
     (lst p (s {:finishedBefore "2000-01-01T00:00:00.000+0000"}))
     (lst p (s {:finishedAfter "2000-01-01T00:00:00.000+0000"}) "businessKey")
     (lst p (s {:withIncidents "true"}) "businessKey")
     (lst p (s {:withRootIncidents "true"}) "businessKey")
     (lst p (s {:incidentStatus "open"})) (lst p (s {:incidentStatus "resolved"}) "businessKey")
     (lst p (s {:incidentType "failedJob"}) "businessKey") (lst p (s {:incidentType "x"}))
     (lst p (s {:incidentMessageLike "%log%"}) "businessKey")
     (lst p (s {:withJobsRetrying "true"}))
     (lst p (s {:activeActivityIdIn "ext"}) "businessKey")
     (lst p (s {:activityIdIn "ut,ext"}) "businessKey")
     (lst p (s {:executedActivityIdIn "ut"}) "businessKey")
     (lst p (s {:executedActivityAfter "2000-01-01T00:00:00.000+0000"}) "businessKey")
     (lst p (s {:executedActivityAfter "2100-01-01T00:00:00.000+0000"}))
     (lst p (s {:variables "who_eq_ann"}) "businessKey") (lst p (s {:variables "who_neq_ann"}) "businessKey")
     (lst p (s {:variables "who_like_a%"}) "businessKey")
     (lst p (s {:caseInstanceId "1"})) (lst p (s {:tenantIdIn "x"})) (lst p (s {:withoutTenantId "true"}) "businessKey")
     (lst p (s {:finished "true"}) "businessKey")
     [(query p (assoc (s {}) :sortBy "businessKey" :sortOrder "asc" :firstResult 1 :maxResults 1))
      (query p (assoc (s {}) :sortBy "businessKey" :sortOrder "desc" :firstResult 5))
      (query p (assoc (s {}) :sortBy "businessKey" :sortOrder "asc" :maxResults 0))
      (query p (assoc (s {}) :sortBy "nope" :sortOrder "asc"))
      (query p (assoc (s {}) :sortBy "businessKey"))
      (query p (assoc (s {}) :sortBy "businessKey" :sortOrder "up"))
      (query p (assoc (s {}) :unknown "x"))
      (query p (assoc (s {}) :firstResult "x"))
      (req :get "/history/process-instance/${a}") (req :get "/history/process-instance/${c}")
      (req :get "/history/process-instance/nope")]
     (post p (s {}) "businessKey")
     (post p (s {:finished true}) "businessKey")
     (post p (s {:variables [{:name "who" :operator "eq" :value "ann"}]}) "businessKey")
     (post p (s {:variables [{:name "n" :operator "gt" :value 0}]}) "businessKey")
     (post p (s {:orQueries [{:processInstanceBusinessKey (str "A" sfx)}
                             {:processInstanceBusinessKey (str "B" sfx)}]})
           "businessKey")
     (post p {:orQueries [{:processInstanceBusinessKey (str "A" sfx) :finished true}
                          {:processInstanceBusinessKey (str "B" sfx) :unfinished true}]}
           "businessKey")
     (post p (s {:orQueries [{:finished true}]}) "businessKey")
     (post p (s {:orQueries [{:variables [{:name "who" :operator "eq" :value "bob"}]}
                             {:externallyTerminated true}]})
           "businessKey")
     [(req :post p (assoc (s {}) :sorting [{:sortBy "businessKey" :sortOrder "desc"}
                                           {:sortBy "startTime" :sortOrder "asc"}]))
      ])))

(def ^:private activity-instances
  (let [p "/history/activity-instance"]
    (concat
     (lst p {:processInstanceId "${a}"} "activityId") (lst p {:processInstanceId "${b}"} "activityId")
     (lst p {:processInstanceId "${c}"} "activityId")
(lst p {:processInstanceId "${a}"} "activityId")
     (lst p {:processInstanceId "${a}" :finished "true"} "activityId")
     (lst p {:processInstanceId "${b}" :unfinished "true"} "activityId")
     (lst p {:processInstanceId "${c}" :canceled "true"} "activityId")
     (lst p {:processInstanceId "${a}" :activityId "ut"})
     (lst p {:processInstanceId "${a}" :taskAssignee "dan"})
     (lst p {:processDefinitionId "${pd}" :processInstanceId "${b}"} "activityId")
     (lst p {:processInstanceId "${a}" :startedBefore "2000-01-01T00:00:00.000+0000"})
     (lst p {:processInstanceId "${a}" :startedAfter "2000-01-01T00:00:00.000+0000"} "activityId")
     (lst p {:processInstanceId "${a}" :finishedBefore "2000-01-01T00:00:00.000+0000"})
     (lst p {:processInstanceId "${a}" :finishedAfter "2000-01-01T00:00:00.000+0000"} "activityId")
     (lst p {:processInstanceId "${a}" :tenantIdIn "x"})
     (lst p {:processInstanceId "${a}" :activityInstanceId "nope"})
     [(query p {:processInstanceId "${a}" :sortBy "activityId" :sortOrder "asc" :firstResult 1 :maxResults 2})
      (query p {:processInstanceId "${a}" :sortBy "nope" :sortOrder "asc"})
      (query p {:processInstanceId "${a}" :unknown "x" :sortBy "activityId" :sortOrder "asc"})
      (req :post p {:processInstanceId "${a}" :sorting [{:sortBy "activityId" :sortOrder "asc"}]})
      (req :post (str p "/count") {:processInstanceId "${a}"})])))

(def ^:private tasks
  (let [p "/history/task"
        s (fn [m] (merge {:processInstanceBusinessKeyLike (str "%" sfx)} m))]
    (concat
     (lst p (s {}) "taskName") (lst p (s {}) "startTime") (lst p (s {}) "endTime")
     (lst p (s {}) "assignee") (lst p (s {}) "taskDefinitionKey") 
     (lst p (s {}) "priority") (lst p (s {}) "dueDate") (lst p (s {}) "taskId")
     (lst p (s {}) "processInstanceId") (lst p (s {}) "taskDescription")
     (lst p (s {}) "owner") (lst p (s {}) "followUpDate") (lst p (s {}) "activityInstanceId")
     (lst p (s {:finished "true"}) "taskName") (lst p (s {:unfinished "true"}) "taskName")
     (lst p (s {:processFinished "true"}) "taskName") (lst p (s {:processUnfinished "true"}) "taskName")
     (lst p (s {:taskAssignee "dan"})) (lst p (s {:taskAssigneeLike "d%"})) (lst p (s {:taskAssignee "x"}))
     (lst p (s {:taskOwner "x"})) (lst p (s {:assigned "true"}) "taskName") (lst p (s {:unassigned "true"}))
     (lst p (s {:taskName "Review"}) "taskName") (lst p (s {:taskNameLike "Rev%"}) "taskName")
     (lst p (s {:taskDefinitionKey "ut"}) "taskName") (lst p (s {:taskDefinitionKeyIn "ut,x"}) "taskName")
     (lst p (s {:taskDeleteReason "completed"})) (lst p (s {:taskDeleteReason "deleted"}))
     (lst p (s {:taskDeleteReasonLike "comp%"}))
     (lst p (s {:processInstanceId "${a}"})) (lst p {:processInstanceId "${b}"})
     (lst p {:processDefinitionId "${pd}" :processInstanceId "${a}"})
     (lst p (s {:processDefinitionKey "hl"}) "taskName") (lst p (s {:processDefinitionName "History life"}) "taskName")
     (lst p (s {:taskInvolvedUser "dan"})) (lst p (s {:taskInvolvedUser "ann"}))
     (lst p (s {:taskInvolvedUser "bob"})) (lst p (s {:taskHadCandidateGroup "g1"}))
     (lst p (s {:taskHadCandidateGroup "g2"})) (lst p (s {:taskInvolvedGroup "g2"}))
     (lst p (s {:withCandidateGroups "true"}) "taskName") (lst p (s {:withoutCandidateGroups "true"}))
     (lst p (s {:taskPriority 50}) "taskName") (lst p (s {:taskPriority 1}))
     (lst p (s {:withoutTaskDueDate "true"}) "taskName")
     (lst p (s {:startedBefore "2000-01-01T00:00:00.000+0000"}))
     (lst p (s {:startedAfter "2000-01-01T00:00:00.000+0000"}) "taskName")
     (lst p (s {:finishedAfter "2000-01-01T00:00:00.000+0000"}) "taskName")
     (lst p (s {:taskVariables "tv_eq_x"})) (lst p (s {:processVariables "who_eq_ann"}) "taskName")
     (lst p (s {:processVariables "who_eq_zed"}))
     (lst p (s {:caseInstanceId "1"})) (lst p (s {:tenantIdIn "x"}))
     [(query p (assoc (s {}) :sortBy "assignee" :sortOrder "asc" :firstResult 1 :maxResults 1))
      (query p (assoc (s {}) :sortBy "nope" :sortOrder "asc"))
      ]
     (post p (s {}) "taskName")
     (post p (s {:orQueries [{:taskAssignee "dan"} {:taskAssignee "bob"}]}) "taskName")
     (post p (s {:orQueries [{:finished true :taskAssignee "bob"}]}) "taskName")
     (post p (s {:taskVariables [{:name "tv" :operator "eq" :value "x"}]}) "taskName")
     (post p (s {:processVariables [{:name "who" :operator "neq" :value "zed"}]}) "taskName")
     (post p (s {:orQueries [{:processVariables [{:name "who" :operator "eq" :value "bob"}]}
                             {:taskDefinitionKey "nope"}]})
           "taskName"))))

(def ^:private variables
  (let [p "/history/variable-instance"]
    (concat
     (lst p {:processInstanceId "${a}"} "variableName") (lst p {:processInstanceId "${b}"} "variableName")
     (lst p {:processInstanceId "${c}"} "variableName")
          (lst p {:processInstanceId "${a}" :variableName "log"})
     (lst p {:processInstanceId "${a}" :variableNameLike "%o%"} "variableName")
     (lst p {:processInstanceId "${a}" :variableTypeIn "String"} "variableName")
     (lst p {:processInstanceId "${a}" :taskIdIn "${t}"})
     (lst p {:processInstanceId "${a}" :processDefinitionId "${pd}"} "variableName")
     (lst p {:processInstanceId "${a}" :processDefinitionKey "hl"} "variableName")
     (lst p {:processInstanceId "${a}" :activityInstanceIdIn "nope"})
     (lst p {:processInstanceId "${a}" :includeDeleted "true"} "variableName")
     (lst p {:processInstanceId "${a}" :caseInstanceId "1"})
     (lst p {:processInstanceId "${a}" :tenantIdIn "x"})
     (lst p {:processInstanceId "${a}" :deserializeValues "false"} "variableName")
     [(query p {:processInstanceId "${a}" :sortBy "variableName" :sortOrder "desc" :firstResult 1 :maxResults 2})
      (query p {:processInstanceId "${a}" :sortBy "nope" :sortOrder "asc"})
      (req :get "/history/variable-instance/nope")]
     (post p {:processInstanceId "${a}"} "variableName")
     (post p {:processInstanceId "${a}" :variableName "n" :variableNamesIgnoreCase true} "variableName")
     )))

(def ^:private incidents
  (let [p "/history/incident"]
    (concat
     (lst p {:processInstanceId "${a}"} "createTime") (lst p {:processInstanceId "${b}"})
     (lst p {:processInstanceId "${a}" :open "true"}) (lst p {:processInstanceId "${a}" :resolved "true"})
     (lst p {:processInstanceId "${a}" :deleted "true"})
     (lst p {:processInstanceId "${a}" :incidentType "failedJob"})
     (lst p {:processInstanceId "${a}" :incidentType "x"})
     (lst p {:processInstanceId "${a}" :incidentMessageLike "%log%"})
     (lst p {:processInstanceId "${a}" :incidentMessage "x"})
     (lst p {:processInstanceId "${a}" :processDefinitionId "${pd}"})
     (lst p {:processInstanceId "${a}" :processDefinitionKey "hl"})
     (lst p {:processInstanceId "${a}" :processDefinitionKeyIn "hl,zz"})
     (lst p {:processInstanceId "${a}" :activityId "fj"}) (lst p {:processInstanceId "${a}" :failedActivityId "fj"})
     (lst p {:processInstanceId "${a}" :createTimeAfter "2000-01-01T00:00:00.000+0000"} "endTime")
     (lst p {:processInstanceId "${a}" :createTimeBefore "2000-01-01T00:00:00.000+0000"})
     (lst p {:processInstanceId "${a}" :endTimeAfter "2000-01-01T00:00:00.000+0000"})
     (lst p {:processInstanceId "${a}" :tenantIdIn "x"})
     [(query p {:processInstanceId "${a}" :sortBy "incidentType" :sortOrder "asc"})
      (query p {:processInstanceId "${a}" :sortBy "nope" :sortOrder "asc"})
      ])))


(def ^:private job-logs
  (let [p "/history/job-log"
        a (fn [m] (merge {:processInstanceId "${a}"} m))]
    (concat
     (lst p (a {}) "timestamp") (lst p {:processInstanceId "${b}"})
     (lst p (a {:creationLog "true"})) (lst p (a {:failureLog "true"}) "timestamp")
     (lst p (a {:successLog "true"})) (lst p (a {:deletionLog "true"}))
     (lst p (a {:activityIdIn "fj,x"}) "timestamp") (lst p (a {:activityIdIn "ext"}))
     (lst p (a {:failedActivityIdIn "fj"}) "timestamp")
     (lst p (a {:jobDefinitionType "async-continuation"}) "timestamp")
     (lst p (a {:jobDefinitionType "timer-start-event"}))
     (lst p (a {:jobDefinitionConfiguration "async-before"}) "timestamp")
     (lst p (a {:jobPriorityHigherThanOrEquals 1})) (lst p (a {:jobPriorityLowerThanOrEquals 0}) "timestamp")
     (lst p (a {:jobExceptionMessage "x"}))
     (lst p {:processDefinitionId "${pd}" :processInstanceId "${a}"} "timestamp")
     (lst p (a {:processDefinitionKey "hl" :processDefinitionId "${pd}"}) "timestamp")
     (lst p (a {:tenantIdIn "x"})) (lst p (a {:withoutTenantId "true"}) "timestamp")
     (lst p (a {}) "jobRetries") (lst p (a {}) "jobPriority") (lst p (a {}) "activityId")
     (lst p (a {}) "processInstanceId")
     [(query p (assoc (a {}) :sortBy "timestamp" :sortOrder "asc" :firstResult 1 :maxResults 2))
      (query p (assoc (a {}) :sortBy "nope" :sortOrder "asc"))
      (query p (assoc (a {}) :sortBy "timestamp"))
      (query p (assoc (a {}) :firstResult "x"))
      (req :get "/history/job-log/nope") (req :get "/history/job-log/nope/stacktrace")
      (req :post p (assoc (a {}) :sorting [{:sortBy "timestamp" :sortOrder "desc"}]))
      (req :post (str p "/count") (a {:failureLog true}))])))

(def ^:private external-task-logs
  (let [p "/history/external-task-log"
        a (fn [m] (merge {:processInstanceId "${a}"} m))]
    (concat
     (lst p (a {}) "timestamp") (lst p {:processInstanceId "${b}"} "timestamp")
     (lst p (a {:creationLog "true"})) (lst p (a {:failureLog "true"})) (lst p (a {:successLog "true"}))
     (lst p (a {:deletionLog "true"})) (lst p {:processInstanceId "${c}" :deletionLog "true"})
     (lst p (a {:topicName "hl-topic"}) "timestamp") (lst p (a {:topicName "x"}))
     (lst p (a {:errorMessage "boom"}))
     (lst p (a {:activityIdIn "ext"}) "timestamp") (lst p (a {:activityIdIn "fj"}))
     (lst p (a {:priorityHigherThanOrEquals 1})) (lst p (a {:priorityLowerThanOrEquals 0}) "timestamp")
     (lst p {:processDefinitionId "${pd}" :processInstanceId "${a}"} "timestamp")
     (lst p (a {:processDefinitionKey "hl"}) "timestamp") (lst p (a {:tenantIdIn "x"}))
     (lst p (a {}) "retries") (lst p (a {}) "topicName") (lst p (a {}) "activityId")
     [(query p (assoc (a {}) :sortBy "timestamp" :sortOrder "desc" :firstResult 1 :maxResults 1))
      (query p (assoc (a {}) :sortBy "nope" :sortOrder "asc"))
      (req :get "/history/external-task-log/nope")
      (req :get "/history/external-task-log/nope/error-details")
      (req :post p (assoc (a {}) :sorting [{:sortBy "timestamp" :sortOrder "asc"}]))])))

(def ^:private identity-link-logs
  (let [p "/history/identity-link-log"
        d (fn [m] (merge {:processDefinitionId "${pd}"} m))]
    (concat
     (lst p (d {}) "time") (lst p (d {:taskId "${t}"}) "time")
     (lst p (d {:type "assignee"}) "time") (lst p (d {:type "candidate"}) "time")
     (lst p (d {:operationType "add"}) "time") (lst p (d {:operationType "delete"}))
     (lst p (d {:userId "dan"})) (lst p (d {:groupId "g2"})) (lst p (d {:groupId "g1"}) "time")
     (lst p (d {:processDefinitionKey "hl"}) "time")
     (lst p (d {:dateBefore "2000-01-01T00:00:00.000+0000"}))
     (lst p (d {:dateAfter "2000-01-01T00:00:00.000+0000"}) "time")
     (lst p (d {:tenantIdIn "x"}))
     (lst p (d {}) "type") (lst p (d {}) "userId") (lst p (d {}) "groupId") (lst p (d {}) "operationType")
     [(query p (assoc (d {}) :sortBy "time" :sortOrder "asc" :firstResult 2 :maxResults 3))
      (query p (assoc (d {}) :sortBy "nope" :sortOrder "asc"))])))

(def ^:private user-operations
  (let [p "/history/user-operation"
        a (fn [m] (merge {:processInstanceId "${a}" :entityTypeIn "Task,IdentityLink,Variable,ProcessInstance"} m))]
    (concat
     (lst p (a {}) "timestamp") (lst p (a {:category "TaskWorker"}) "timestamp")
     (lst p (a {:categoryIn "Operator,Admin"}) "timestamp")
     (lst p (a {:operationType "Assign"})) (lst p (a {:operationType "Complete"}))
     (lst p (a {:entityType "IdentityLink"})) (lst p (a {:property "assignee"}))
     (lst p (a {:taskId "${t}"}) "timestamp") (lst p (a {:operationType "SetVariable"}) "timestamp")
     (lst p {:processInstanceId "${a}" :entityType "Job" :operationType "SetJobRetries"})
     (lst p {:processInstanceId "${a}" :jobId "${j}" :entityType "Job" :operationType "SetJobRetries"})
     (lst p {:processInstanceId "${c}"} "timestamp")
     (lst p (a {:processDefinitionKey "hl"}) "timestamp")
     (lst p (a {:afterTimestamp "2000-01-01T00:00:00.000+0000"}) "timestamp")
     (lst p (a {:beforeTimestamp "2000-01-01T00:00:00.000+0000"}))
     (lst p (a {:userId "nobody"}))
     [(query p (assoc (a {}) :sortBy "timestamp" :sortOrder "desc" :firstResult 1 :maxResults 2))
      (query p (assoc (a {}) :sortBy "nope" :sortOrder "asc"))])))

(def ^:private details
  (let [p "/history/detail"
        a (fn [m] (merge {:processInstanceId "${a}"} m))]
    (concat
     (lst p (a {}) "time") (lst p {:processInstanceId "${b}"} "time") (lst p {:processInstanceId "${c}"} "time")
     (lst p (a {:variableUpdates "true"}) "time") (lst p (a {:formFields "true"}))
     (lst p (a {:initial "true"}) "variableName") (lst p (a {:excludeTaskDetails "true"}) "time")
     (lst p (a {:taskId "${t}"})) (lst p (a {:variableNameLike "v%"}) "variableName")
     (lst p (a {:variableTypeIn "Integer"}) "time") (lst p (a {:variableTypeIn "String,Integer"}) "variableName")
     (lst p {:processInstanceIdIn "${a},${b}"} "variableName")
     (lst p (a {}) "variableName") (lst p (a {}) "variableRevision")
     (lst p (a {:tenantIdIn "x"}))
     (lst p (a {:occurredAfter "2000-01-01T00:00:00.000+0000"}) "time")
     (lst p (a {:occurredBefore "2000-01-01T00:00:00.000+0000"}))
     [(query p (assoc (a {}) :sortBy "variableName" :sortOrder "asc" :firstResult 1 :maxResults 2))
      (query p (assoc (a {}) :sortBy "nope" :sortOrder "asc"))
      (req :get "/history/detail/nope")])))

(def ^:private statistics
  (vec (concat setup
               [(assoc (req :get "/process-definition?deploymentId=${dep}") :save {:pd [:body 0 "id"]}
                       :ignore [[:body]])
                (req :get "/history/process-definition/${pd}/statistics")
                (req :get "/history/process-definition/${pd}/statistics?canceled=true&finished=true&completeScope=true&incidents=true")
                (assoc (req :get "/metrics?name=process-instances")
                       :ignore [[:body 0 "timestamp"] [:body 0 "value"] [:body 0 "reporter"]])
                (assoc (req :get "/metrics/process-instances/sum") :ignore [[:body "result"]])
                (assoc (req :get "/metrics/activity-instance-start/sum") :ignore [[:body "result"]])
                (assoc (req :get "/metrics/job-successful/sum") :ignore [[:body "result"]])
                (req :get "/metrics/nope/sum")
                (req :get "/metrics?name=nope")
                (assoc (req :get "/metrics")
                       :ignore [[:body]])])))

(def ^:private scenarios
  (vec (for [[id steps] {:process-instances process-instances
                         :activity-instances activity-instances
                         :tasks tasks
                         :variables variables
                         :incidents incidents
                         :job-logs job-logs
                         :external-task-logs external-task-logs
                         :identity-link-logs identity-link-logs
                         :user-operations user-operations
                         :details details
                         :statistics statistics}]
         {:id id
          :steps (vec (concat [deploy] setup steps
                              [(assoc (req :delete "/deployment/${dep}") :query {:cascade "true"})]))})))

(defn- camunda-auth
  []
  {:user (or (System/getenv "CAMUNDA_USER") "demo")
   :pass (or (System/getenv "CAMUNDA_PASSWORD") "demo")})

;; Needs Docker (or CAMUNDA_URL).
(deftest ^:differential history-scenarios
  (let [cfg (h/config)]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (@#'events/start-target)]
        (try
          (doseq [{:keys [id steps] :as scenario} scenarios
                  :let [a (observe (:url camunda) scenario (camunda-auth))
                        b (observe (:url target) scenario (:auth target))]]
            (testing (name id)
              (let [diffs (for [d (h/diff-results a b)]
                            (assoc d :request (select-keys (nth steps (:step d))
                                                           [:method :path :body])))]
                (is (empty? diffs) (str/join "\n" (map pr-str diffs))))))
          (finally ((:stop target)) ((:stop camunda))))))))
