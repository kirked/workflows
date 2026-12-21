;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.jobs
  "/job, /job-definition and /incident (Camunda 7.24) over wf.service.job. Mounted under an engine
   prefix with `routes`. Batch jobs show their `batchId`; the batch form of retries is in wf.http.batch. Not provided:
   delayed suspension (executionDate), tenants. A start timer's due date cannot be recalculated
   (400) nor a batch job deleted (400)."
  (:require [clojure.string :as str]
            [ring.middleware.params :as params]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.http.errors :as errors]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.coerce :as coerce]
            [wf.service.definition :as definition]
            [wf.service.job :as job])
  (:import (java.time Instant)))

(def ^:private job-sorts
  #{"jobId" "executionId" "processInstanceId" "processDefinitionId" "processDefinitionKey"
    "jobPriority" "jobRetries" "jobDueDate" "tenantId"})

(def ^:private definition-sorts
  #{"jobDefinitionId" "activityId" "jobType" "jobConfiguration" "processDefinitionId"
    "processDefinitionKey" "tenantId"})

(def ^:private incident-sorts
  #{"incidentId" "incidentMessage" "incidentTimestamp" "incidentType" "executionId" "activityId"
    "processInstanceId" "processDefinitionId" "causeIncidentId" "rootCauseIncidentId"
    "configuration" "tenantId"})

;; an id that cannot be read names nothing
(defn- path-id
  [req]
  (or (dto/path-uuid req :id) (java.util.UUID. 0 0)))

(defn- opts
  [req]
  {:actor (dto/actor req)})

(defn- definition-uuid
  [x]
  (some-> x id/parse-definition :id))

(defn- instant
  [x]
  (or (coerce/->instant x) (dto/bad-request (str "Cannot read date " x))))

;;; DTOs

(defn- definition-text
  [{:keys [processDefinitionId processDefinitionKey definitionVersion]}]
  (some->> processDefinitionId id/text->uuid
           (id/definition-text processDefinitionKey definitionVersion)))

(defn- job->dto
  [r]
  (assoc (select-keys r [:id :jobDefinitionId :processInstanceId :executionId :processDefinitionKey
                         :dueDate :createTime :exceptionMessage :retries :suspended :priority
                         :batchId])
         :processDefinitionId (definition-text r)
         :failedActivityId (when (:exceptionMessage r) (:failedActivityId r))
         :tenantId nil))

(defn- job-definition->dto
  [r]
  (assoc (select-keys r [:id :processDefinitionKey :activityId :jobType :jobConfiguration
                         :suspended :overridingJobPriority])
         :processDefinitionId (definition-text r)
         :tenantId nil :deploymentId nil))

(defn- incident->dto
  [{:keys [id]
    :as r}]
  (assoc (select-keys r [:id :processInstanceId :executionId :incidentTimestamp :incidentType
                         :activityId :configuration :jobDefinitionId :incidentMessage :annotation])
         :processDefinitionId (definition-text r)
         ;; Camunda leaves it unset for an external task's own incident
         :failedActivityId (when-not (or (not (dto/engine-incident-types (:incidentType r)))
                                         (and (= "failedExternalTask" (:incidentType r))
                                              (= id (:causeIncidentId r))))
                             (:activityId r))
         :causeIncidentId (:causeIncidentId r) :rootCauseIncidentId (:rootCauseIncidentId r)
         :tenantId nil))

;;; Lists

(def ^:private date-filters
  {"dueDates" {"lt" "dueBefore" "gt" "dueAfter"}
   "createTimes" {"lt" "createdBefore" "gt" "createdAfter"}})

(defn- conditions
  "[operator value] pairs of a date condition parameter, from GET text or a POST list."
  [param x]
  (let [bad #(dto/bad-request (str "Cannot set query parameter '" param "' to value '" x "': " %))]
    (for [c (if (string? x) (str/split x #",") x)
          :let [[op v] (if (map? c)
                         [(:operator c) (:value c)]
                         (str/split (str c) #"_" 2))]]
      (do (when-not v (bad "condition query parameter has to have format OPERATOR_VALUE."))
          (when-not (#{"lt" "gt"} op) (bad (str "Invalid operator " op)))
          [op v]))))

(defn- dated
  "Date condition parameters as the registry's filters; `key-fn` makes a parameter name."
  [params key-fn]
  (reduce-kv (fn
               [m param names]
               (if-let [x (get m (key-fn param))]
                 (into (dissoc m (key-fn param))
                       (map (fn [[op v]] [(key-fn (names op)) v]))
                       (conditions param x))
                 m))
             params
             date-filters))

(defn- prepared
  "The request with definition ids in API form turned into stored ones."
  [req]
  (cond-> req
    (get-in req [:query-params "processDefinitionId"])
    (update-in [:query-params "processDefinitionId"] definition-uuid)
    (:processDefinitionId (:body-params req))
    (update-in [:body-params :processDefinitionId] definition-uuid)))

(defn- prepared-jobs
  [req]
  (let [req (prepared req)]
    (if (= :post (:request-method req))
      (assoc req :body-params (assoc (dated (dto/body req) keyword) :engineJobs true))
      (assoc req :query-params (assoc (dated (:query-params req) identity) "engineJobs" "true")))))

(defn- list-handler
  [svc entity sorts prepare ->dto]
  (fn [req] (dto/ok (mapv ->dto (dto/list-rows svc entity sorts (prepare req))))))

(defn- count-handler
  [svc entity sorts prepare]
  (fn [req] (dto/ok (dto/count-rows svc entity sorts (prepare req)))))

(defn- row
  "The readable row matching the filters, or nil."
  [{:keys [ds engine]} entity filters]
  (first (:items (q/fetch! ds engine (authz/scoped {:entity entity :filter filters
                                                    :style :compat})))))

(defn incident-body
  "The incident DTO of an incident id the caller may read, or nil."
  [svc incident-id]
  (some-> (row svc :incident {"incidentId" incident-id}) incident->dto))

;;; Jobs

(defn- no-job
  ([status message] (dto/fail status "InvalidRequestException" message))
  ([req status prefix suffix] (no-job status (str prefix (dto/path req :id) suffix))))

(defn- engine-job?
  "External tasks are not jobs here."
  [{:keys [ds engine]} job-id]
  (boolean (seq (:items (q/fetch! ds engine {:entity :job :style :compat
                                             :filter {"jobId" job-id "engineJobs" true}})))))

(defn- get-job
  [svc]
  (fn
    [req]
    (dto/ok (job->dto (or (row svc :job {"jobId" (path-id req) "engineJobs" true})
                          (no-job req 404 "Job with id " " does not exist"))))))

(defn- on-job
  "A handler answering 204; (missing req) when there is no such job."
  [svc missing f]
  (fn
    [req]
    (let [job-id (path-id req)]
      (if (engine-job? svc job-id)
        (f job-id (dto/body req) (opts req))
        (missing req))
      dto/no-content)))

(defn- delete-job
  [{:keys [jobs] :as svc}]
  (fn
    [req]
    (let [job-id (path-id req)]
      (when-not (engine-job? svc job-id)
        (dto/fail 404 "InvalidRequestException"
                  (str "No job found with id '" (dto/path req :id) "': job is null") nil))
      (try
        (job/delete-job! jobs job-id (opts req))
        (catch clojure.lang.ExceptionInfo e
          (if (= :job/not-deletable (:type (ex-data e)))
            (dto/bad-request (ex-message e))
            (throw e))))
      dto/no-content)))

(defn- recalculate
  [{:keys [jobs] :as svc}]
  (fn
    [req]
    (let [job-id (path-id req)]
      (when-not (engine-job? svc job-id)
        (dto/fail 404 "InvalidRequestException"
                  (str "No job found with id '" (dto/path req :id) "': job is null") 0))
      (try
        (job/recalculate-due-date! jobs job-id
                                   (assoc (opts req)
                                          :creation-based? (not= "false" (dto/query req "creationDateBased"))))
        (catch clojure.lang.ExceptionInfo e
          (if (= :job/not-timer (:type (ex-data e)))
            (no-job 500 (str "Only timer jobs can be recalculated, but the job with id '"
                             (dto/path req :id) "' is of type 'async-continuation'."))
            (throw e))))
      dto/no-content)))

(defn- check-retries
  [retries]
  (cond
    (not (int? retries)) (dto/bad-request "retries is required")
    (neg? retries) (dto/fail 500 "InvalidRequestException"
                             (str "ENGINE-13054 The number of job retries must be a non-negative"
                                  " Integer, but '" retries "' has been provided."))
    (< 100 retries) (dto/bad-request "retries must be at most 100")))

(defn- set-retries
  [{:keys [jobs]
    :as svc}]
  (on-job svc #(no-job % 500 "ENGINE-13053 No job found with id '" "'.'")
          (fn
            [job-id {:keys [retries dueDate]} o]
            (check-retries retries)
            (when dueDate (job/set-due-date! jobs job-id (instant dueDate) o))
            (job/set-retries! jobs job-id retries o))))

(defn- set-due-date
  [{:keys [jobs]
    :as svc}]
  (on-job svc #(no-job % 500 "No job found with id '" "'.")
          (fn
            [job-id {:keys [duedate]} o]
            (job/set-due-date! jobs job-id (if duedate (instant duedate) (Instant/now)) o))))

(defn- set-priority
  [{:keys [jobs]
    :as svc}]
  (on-job svc #(no-job % 404 "No job found with id '" "': job is null")
          (fn
            [job-id {:keys [priority]} o]
            (when-not (int? priority)
              (dto/fail 400 "RestException"
                        (str "Priority for job '" (id/uuid->text job-id) "' cannot be null.")))
            (job/set-priority! jobs job-id priority o))))

(defn- set-suspended
  [{:keys [jobs]
    :as svc}]
  (on-job svc (constantly nil)
          (fn [job-id b o] (job/set-suspended! jobs job-id (:suspended b) o))))

(defn- execute
  [{:keys [jobs]
    :as svc}]
  (on-job svc #(no-job % 404 "ENGINE-14026 No job found with id '" "'")
          (fn
            [job-id _ _]
            (try
              (job/execute-now! jobs job-id)
              (catch clojure.lang.ExceptionInfo e
                (case (:type (ex-data e))
                  :authz/denied (throw e)
                  :engine/suspended
                  (no-job 404 (str "ENGINE-03043 Execution with id '"
                                   (some-> (:run-id (ex-data e)) id/uuid->text) "' is suspended."))
                  (no-job 404 (ex-message e))))))))

(defn- stacktrace
  [{:keys [jobs]
    :as svc}]
  (fn
    [req]
    (let [job-id (path-id req)]
      (when-not (engine-job? svc job-id)
        (no-job req 404 "No job found with id " ": job is null"))
      (if-let [trace (job/stacktrace jobs job-id)]
        {:status 200 :headers {"Content-Type" "text/plain;charset=utf-8"} :body trace}
        dto/no-content))))

;;; Suspension by criteria

(defn- definition-ids
  "Of the versions named by processDefinitionId or processDefinitionKey."
  [{:keys [definitions]} {:keys [processDefinitionId processDefinitionKey]}]
  (mapv :definition-id
        (if processDefinitionId
          (some-> (definition/get-definition definitions processDefinitionId) vector)
          (definition/versions definitions processDefinitionKey))))

(defn- criteria!
  "The body, which must name something by one of `ks` and not ask for a delay."
  [req ks]
  (let [b (dto/body req)]
    (when-not (some b ks)
      (dto/bad-request (str "Either " (str/join ", " (map name (butlast ks))) " or "
                            (name (last ks)) " should be set to update the suspension state.")))
    (when (:executionDate b) (dto/bad-request "executionDate is not supported"))
    b))

(defn- suspend-jobs
  [{:keys [jobs]
    :as svc}]
  (fn
    [req]
    (let [{:keys [jobId jobDefinitionId processInstanceId suspended] :as b}
          (criteria! req [:jobId :jobDefinitionId :processInstanceId :processDefinitionId
                          :processDefinitionKey])]
      (cond
        jobId (let [u (id/text->uuid jobId)]
                (when (and u (engine-job? svc u))
                  (job/set-suspended! jobs u suspended (opts req))))
        jobDefinitionId (job/set-jobs-suspended! jobs {:job-definition-id (id/text->uuid jobDefinitionId)}
                                                 suspended (opts req))
        processInstanceId (job/set-jobs-suspended! jobs {:run-id (id/text->uuid processInstanceId)}
                                                   suspended (opts req))
        :else (job/set-jobs-suspended! jobs {:definition-ids (definition-ids svc b)}
                                       suspended (opts req)))
      dto/no-content)))

;;; Job definitions

(defn- get-job-definition
  [svc]
  (fn
    [req]
    (dto/ok (job-definition->dto
             (or (row svc :job-definition {"jobDefinitionId" (path-id req)})
                 (dto/fail 404 "InvalidRequestException"
                           (str "Job Definition with id " (dto/path req :id) " does not exist")))))))

(defn- ignoring-unknown
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (when-not (= :job-definition/not-found (:type (ex-data e)))
           (throw e)))))

(defn- suspend-definition!
  [{:keys [jobs]} job-definition-id {:keys [suspended includeJobs]} req]
  (ignoring-unknown
   #(job/set-job-definition-suspended! jobs job-definition-id suspended
                                       (assoc (opts req) :include-jobs? (true? includeJobs)))))

(defn- suspend-job-definition
  [svc]
  (fn
    [req]
    (let [b (dto/body req)]
      (when (:executionDate b) (dto/bad-request "executionDate is not supported"))
      (suspend-definition! svc (path-id req) b req)
      dto/no-content)))

(defn- suspend-job-definitions
  [{:keys [jobs]
    :as svc}]
  (fn
    [req]
    (let [{:keys [jobDefinitionId] :as b}
          (criteria! req [:jobDefinitionId :processDefinitionId :processDefinitionKey])]
      (doseq [u (if jobDefinitionId
                  (keep id/text->uuid [jobDefinitionId])
                  (mapcat #(job/job-definition-ids jobs %) (definition-ids svc b)))]
        (suspend-definition! svc u b req))
      dto/no-content)))

(defn- job-definition-retries
  [{:keys [jobs]}]
  (fn
    [req]
    (let [{:keys [retries]} (dto/body req)]
      (check-retries retries)
      (job/set-job-definition-retries! jobs (path-id req) retries (opts req))
      dto/no-content)))

(defn- job-definition-priority
  [{:keys [jobs]}]
  (fn
    [req]
    (let [{:keys [priority includeJobs]} (dto/body req)]
      (when-not (or (nil? priority) (int? priority))
        (dto/bad-request "priority must be a number"))
      (try
        (job/set-job-definition-priority! jobs (path-id req) priority
                                          (assoc (opts req) :include-jobs? (true? includeJobs)))
        (catch clojure.lang.ExceptionInfo e
          (case (:type (ex-data e))
            :job-definition/not-found
            (dto/fail 404 "InvalidRequestException"
                      (str "Job definition with id '" (dto/path req :id)
                           "' does not exist: jobDefinition is null"))
            :job-definition/reset-with-jobs
            (dto/bad-request (str "Cannot reset priority for job definition " (dto/path req :id)
                                  " with includeJobs=true"))
            (throw e))))
      dto/no-content)))

;;; Incidents

(defn- get-incident
  [svc]
  (fn
    [req]
    (dto/ok (incident->dto
             (or (row svc :incident {"incidentId" (path-id req)})
                 (dto/fail 404 "InvalidRequestException"
                           (str "No matching incident with id " (dto/path req :id))))))))

(defn- resolve-incident
  [{:keys [jobs]}]
  (fn
    [req]
    (try
      (job/resolve-incident! jobs (path-id req) (opts req))
      (catch clojure.lang.ExceptionInfo e
        (case (:type (ex-data e))
          :incident/not-found
          (dto/fail 404 "InvalidRequestException"
                    (str "Cannot find an incident with id '" (dto/path req :id)
                         "': incident is null"))
          :incident/not-resolvable
          (dto/bad-request (str "Cannot resolve an incident of type " (:incident-type (ex-data e))))
          (throw e))))
    dto/no-content))

(defn- annotate
  [{:keys [jobs]} text]
  (fn
    [req]
    (try
      (job/annotate-incident! jobs (path-id req) (text req) (opts req))
      (catch clojure.lang.ExceptionInfo e
        (if (= :incident/not-found (:type (ex-data e)))
          (errors/error-response 400 "BadUserRequestException" "incident is null" 0)
          (throw e))))
    dto/no-content))

(defn routes
  "Reitit route data below `prefix`; `svc` needs :ds :kind :command."
  [{:keys [ds kind command]} prefix]
  (let [svc {:ds ds
             :engine (q/engine kind)
             :jobs {:command command}
             :definitions (definition/service {:ds ds :kind kind :command command})}
        lists (fn
                [entity sorts prepare ->dto]
                (let [h (list-handler svc entity sorts prepare ->dto)]
                  {:get {:handler h} :post {:handler h}}))
        counts (fn
                 [entity sorts prepare]
                 (let [h (count-handler svc entity sorts prepare)]
                   {:get {:handler h} :post {:handler h}}))]
    [prefix {:middleware [dto/wrap-errors params/wrap-params]}
     ["/job" (lists :job job-sorts prepared-jobs job->dto)]
     ["/job/count" (counts :job job-sorts prepared-jobs)]
     ["/job/suspended" {:put {:handler (suspend-jobs svc)}}]
     ["/job/{id}" {:get {:handler (get-job svc)} :delete {:handler (delete-job svc)}}]
     ["/job/{id}/duedate/recalculate" {:post {:handler (recalculate svc)}}]
     ["/job/{id}/stacktrace" {:get {:handler (stacktrace svc)}}]
     ["/job/{id}/execute" {:post {:handler (execute svc)}}]
     ["/job/{id}/retries" {:put {:handler (set-retries svc)}}]
     ["/job/{id}/duedate" {:put {:handler (set-due-date svc)}}]
     ["/job/{id}/priority" {:put {:handler (set-priority svc)}}]
     ["/job/{id}/suspended" {:put {:handler (set-suspended svc)}}]
     ["/job-definition" (lists :job-definition definition-sorts prepared job-definition->dto)]
     ["/job-definition/count" (counts :job-definition definition-sorts prepared)]
     ["/job-definition/suspended" {:put {:handler (suspend-job-definitions svc)}}]
     ["/job-definition/{id}" {:get {:handler (get-job-definition svc)}}]
     ["/job-definition/{id}/suspended" {:put {:handler (suspend-job-definition svc)}}]
     ["/job-definition/{id}/retries" {:put {:handler (job-definition-retries svc)}}]
     ["/job-definition/{id}/jobPriority" {:put {:handler (job-definition-priority svc)}}]
     ["/incident" {:get {:handler (list-handler svc :incident incident-sorts prepared incident->dto)}}]
     ["/incident/count" {:get {:handler (count-handler svc :incident incident-sorts prepared)}}]
     ["/incident/{id}" {:get {:handler (get-incident svc)}
                        :delete {:handler (resolve-incident svc)}}]
     ["/incident/{id}/annotation"
      {:put {:handler (annotate svc #(:annotation (dto/body %)))}
       :delete {:handler (annotate svc (constantly nil))}}]]))
