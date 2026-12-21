;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.dto
  "Request handling shared by the definition, instance, execution and variable resources, and the
   mappings from wf.query rows to Camunda 7.24 DTOs."
  (:require [wf.authz.context :as authz]
            [wf.http.errors :as errors]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.query :as q]
            [wf.service.definition :as definition]
            [wf.service.instance :as instance]))

;;; Errors and responses

(defn fail
  "Throws a Camunda error; unlike wf.http.errors/http-error, a nil code stays null."
  ([status type message] (fail status type message nil))
  ([status type message code]
   (fail status type message code nil))
  ([status type message code extra]
   (throw (ex-info message {::status status ::type type ::code code ::extra extra}))))

(def engine-incident-types
  "Incident types the engine raises; Camunda leaves failedActivityId unset on any other."
  #{"failedJob" "failedExternalTask" "unhandledError" "expression"})

(defn bad-request
  [message]
  (fail 400 "InvalidRequestException" message))

(defn wrap-errors
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (let [{::keys [status type code extra] :as d} (ex-data e)]
          (cond
            status (cond-> (errors/error-response status type (ex-message e) code)
                     extra (update :body merge extra))
            (= :wf.query/invalid (:type d)) (errors/error-response 400 "InvalidRequestException" (ex-message e) nil)
            (= :deploy/duplicate-start (:type d)) (errors/error-response 500 "ProcessEngineException" (ex-message e) 0)
            (= :http/variable (:type d)) (errors/error-response 400 (:error-type d) (ex-message e) nil)
            :else (throw e)))))))

(defn ok
  [body]
  {:status 200 :body body})
(def no-content {:status 204})

(defn path
  [req k]
  (get-in req [:path-params k]))
(defn path-uuid
  [req k]
  (id/text->uuid (path req k)))
(defn actor
  [req]
  (get-in req [:wf/principal :user-id]))
(defn body
  [req]
  (or (:body-params req) {}))
(defn query
  [req k]
  (get-in req [:query-params k]))
(defn flag
  [req k]
  (vars/flag (query req k)))

(defn base-url
  [req prefix]
  (str (some-> (:scheme req) name) "://"
       (or (get-in req [:headers "host"]) (str (:server-name req) ":" (:server-port req)))
       prefix))

(defn refuse-tenant
  [_req]
  (bad-request "Tenants are not supported: tenantId"))

;;; Lists

(defn- paging
  [req k]
  (when-let [v (query req k)]
    (or (when (re-matches #"-?\d{1,9}" v) (parse-long v))
        (fail 404 "QueryParamException" "HTTP 404 Not Found"))))

(defn- sorting
  [items allowed]
  (mapv (fn [{:keys [sortBy sortOrder]}]
          (doseq [[k v ok] [["sortBy" sortBy allowed] ["sortOrder" sortOrder #{"asc" "desc"}]]]
            (when (and v (not (ok v)))
              (bad-request (str "Cannot set query parameter '" k "' to value '" v "'"))))
          (when-not (and sortBy sortOrder)
            (bad-request "Only a single sorting parameter specified. sortBy and sortOrder required"))
          {:by sortBy :order sortOrder})
        items))

(defn- request-params
  "[filter-params sorting] of a GET query string or a POST query body."
  [{:keys [request-method query-params] :as req}]
  (if (= :post request-method)
    [(update-keys (body req) name) (:sorting (body req))]
    [query-params
     (when (or (get query-params "sortBy") (get query-params "sortOrder"))
       [{:sortBy (get query-params "sortBy") :sortOrder (get query-params "sortOrder")}])]))

(defn- query-spec
  [{:keys [engine]} entity sorts req]
  (let [[params sort-items] (request-params req)
        names (set (q/filter-names engine entity :compat))]
    (authz/scoped {:entity entity
                   :filter (into {} (filter (fn [[k _]] (names k))) params)
                   :sort (not-empty (sorting sort-items sorts))})))

(defn scoped-spec
  "The authorized query of a list request, to fetch without paging."
  [svc entity sorts req]
  (query-spec svc entity sorts req))

(defn fetch
  [{:keys [ds engine]} spec]
  (:items (q/fetch! ds engine spec)))

(defn page-rows
  "Rows of `spec` (already authorized) paged by the request's firstResult and maxResults."
  [svc spec req]
  (let [first-result (paging req "firstResult")
        max-results (paging req "maxResults")]
    (if (and max-results (neg? max-results))
      []
      (fetch svc (assoc spec
                        :first-result (some-> first-result (max 0))
                        :max-results max-results)))))

(defn count-spec
  [{:keys [ds engine]} spec]
  {:count (q/count! ds engine (dissoc spec :sort))})

(defn list-rows
  "Rows for a list request (GET parameters or POST body)."
  [svc entity sorts req]
  (page-rows svc (query-spec svc entity sorts req) req))

(defn count-rows
  [svc entity sorts req]
  (count-spec svc (query-spec svc entity sorts req)))

;;; Definitions

(defn ttl-request-days
  "The days of a history-time-to-live request body, or a 400 as Camunda answers."
  [req]
  (let [v (:historyTimeToLive (body req))
        days (cond (nil? v) nil
                   (int? v) v
                   (number? v) (long v)
                   (string? v) (parse-long v))]
    (cond
      (and (some? v) (nil? days))
      (fail 400 "InvalidRequestException" "" nil)
      (nil? days)
      (fail 400 "NotAllowedException" "Null historyTimeToLive values are not allowed" 0)
      (neg? days)
      (fail 400 "BadUserRequestException" "historyTimeToLive is not greater than or equal to 0" 0)
      (> days Integer/MAX_VALUE)
      (fail 400 "InvalidRequestException" "" nil)
      :else days)))

(defn- ttl-days
  [s]
  (when s
    (or (some-> (re-matches #"\d+" s) parse-long)
        (some-> (re-matches #"P(\d+)D" s) second parse-long))))

(defn definitions
  "Process definition DTOs from :process-definition rows."
  [{:keys [definitions]} rows]
  (let [files (definition/diagram-names
               definitions
               (map (fn [r] {:definition-id (id/text->uuid (:id r))
                             :deployment-id (id/text->uuid (:deploymentId r))
                             :resource (:resource r)
                             :model-key (:key r)})
                    rows))]
    (mapv (fn [r]
            (let [u (id/text->uuid (:id r))]
              {:id (id/definition-text (:key r) (:version r) u) :key (:key r)
               :category (:category r) :description nil :name (:name r) :version (:version r)
               :resource (:resource r) :deploymentId (:deploymentId r) :diagram (get files u)
               :suspended (:suspended r) :tenantId nil :versionTag (:versionTag r)
               :historyTimeToLive (ttl-days (:historyTimeToLive r))
               :startableInTasklist (:startableInTasklist r)}))
          rows)))

;;; Instances and executions

(defn- infos
  [{:keys [instances]} rows]
  (instance/definition-info instances (map #(some-> (:definitionId %) id/text->uuid) rows)))

(defn process-instances
  "Process instance DTOs from :process-instance rows."
  [svc rows]
  (let [info (infos svc rows)]
    (mapv (fn [r]
            (let [d (get info (id/text->uuid (:definitionId r)))]
              {:links [] :id (:id r) :definitionId (:text d) :businessKey (:businessKey r)
               :caseInstanceId nil :ended (:ended r) :suspended (:suspended r) :tenantId nil
               :definitionKey (:key d)}))
          rows)))

(defn execution
  [{:keys [id processInstanceId ended]}]
  {:id id :processInstanceId processInstanceId :ended (boolean ended) :tenantId nil})

;;; Variables

(defn typed
  "Typed value of a variable row in :compat or wf.service.instance shape."
  [r]
  (instance/row->value {:type (:type r)
                        :text-value (get r :textValue (:text-value r))
                        :num-value (get r :numValue (:num-value r))
                        :meta (:meta r)
                        :file-id (get r :fileId (:file-id r))}))

(defn variable
  [r]
  (vars/encode-value (typed r)))

(defn variable-map
  [rows]
  (into {} (map (fn [r] [(:name r) (variable r)])) rows))

(defn variable-instances
  "VariableInstance DTOs from :variable-instance rows."
  [{:keys [instances] :as svc} rows]
  (let [rows (map (fn [r] ; a task-local variable belongs to the task's execution
                    (cond-> r (:taskId r) (assoc :executionId (:activityInstanceId r))))
                  rows)
        info (infos svc rows)
        local? #(not= (:executionId %) (:processInstanceId %))
        steps (instance/step-process-steps
               instances (map #(id/text->uuid (:executionId %)) (filter local? rows)))]
    (mapv (fn [r]
            (merge (variable r)
                   {:id (:id r) :name (:name r)
                    :processDefinitionId (:text (get info (some-> (:definitionId r) id/text->uuid)))
                    :processInstanceId (:processInstanceId r)
                    :executionId (:executionId r)
                    :caseInstanceId nil :caseExecutionId nil :taskId (:taskId r) :batchId nil
                    :activityInstanceId
                    (if (local? r)
                      (let [u (id/text->uuid (:executionId r))]
                        (if-let [a (get steps u)] (id/activity-text a u) (:executionId r)))
                      (:processInstanceId r))
                    :errorMessage nil :tenantId nil}))
          rows)))

;;; Activity instances

(defn activity-tree
  [{:keys [run-id definition-text] :as tree}]
  (let [pi (id/uuid->text run-id)
        incidents (fn [n activity]
                    (mapv (fn [i] {:id (id/uuid->text (:incident-id i))
                                   :activityId (or (:process-step-id i) activity)})
                          (:incidents n)))
        transition (fn [parent {:keys [step-id process-step] :as t}]
                     (let [is (incidents t process-step)]
                       {:id (id/uuid->text step-id) :parentActivityInstanceId parent
                        :processInstanceId pi :processDefinitionId definition-text
                        :activityId process-step :activityName (:name t) :activityType (:type t)
                        :executionId (id/uuid->text step-id)
                        :incidentIds (mapv :id is) :incidents is :targetActivityId process-step}))
        node (fn node [parent {:keys [step-id process-step] :as n}]
               (let [this (id/activity-text process-step step-id)
                     is (incidents n process-step)]
                 {:id this :parentActivityInstanceId parent :activityId process-step
                  :activityType (:type n) :processInstanceId pi
                  :processDefinitionId definition-text
                  :childActivityInstances (mapv #(node this %) (:children n))
                  :childTransitionInstances (mapv #(transition this %) (:transitions n))
                  :executionIds [(id/uuid->text step-id)]
                  :activityName (:name n) :incidentIds (mapv :id is) :incidents is
                  :name (:name n)}))
        is (incidents tree definition-text)]
    {:id pi :parentActivityInstanceId nil :activityId definition-text
     :activityType "processDefinition" :processInstanceId pi
     :processDefinitionId definition-text
     :childActivityInstances (mapv #(node pi %) (:children tree))
     :childTransitionInstances (mapv #(transition pi %) (:transitions tree))
     :executionIds [pi] :activityName (:name tree)
     :incidentIds (mapv :id is) :incidents is :name (:name tree)}))
