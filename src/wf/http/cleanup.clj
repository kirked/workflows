;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.cleanup
  "/history/cleanup and the cleanable reports of Camunda 7.24 (under /history). Cleanup is
   admin only. Differences: the cleanup job is only a record of the last run (it ran at once), and
   the batch report lists the types of ended batches, with no time to live; tenants are not supported."
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.service.cleanup :as cleanup])
  (:import (java.time Instant)))

(defn- iso
  [^Instant t]
  (some-> t str))

(defn- job-dto
  [{:keys [id created due]}]
  {:id id :jobDefinitionId nil :processInstanceId nil :processDefinitionId nil
   :processDefinitionKey nil :executionId nil :exceptionMessage nil :failedActivityId nil
   :retries 3 :dueDate (iso due) :suspended false :priority 0 :tenantId nil
   :createTime (iso created) :batchId nil})

(defn- run-handler
  [{:keys [cleanup]} _req]
  (authz/require-admin!)
  (dto/ok (job-dto (cleanup/run-job! cleanup))))

(defn- job-handler
  [{:keys [cleanup]} _req]
  (if-let [j (cleanup/job cleanup)]
    (dto/ok (job-dto j))
    (dto/fail 404 "RestException" "History cleanup job does not exist")))

(defn- jobs-handler
  [{:keys [cleanup]} _req]
  (if-let [j (cleanup/job cleanup)]
    (dto/ok [(job-dto j)])
    (dto/fail 404 "RestException" "History cleanup jobs are empty")))

(defn- configuration-handler
  [{:keys [cleanup]} _req]
  (let [{:keys [enabled? window]} (cleanup/configuration cleanup)]
    (dto/ok {:batchWindowStartTime (iso (:start window))
             :batchWindowEndTime (iso (:end window))
             :enabled enabled?})))

;;; Reports

(defn- csv
  [req k]
  (some->> (dto/query req k) (#(str/split % #",")) (map str/trim) (remove str/blank?) set))

(defn visible?
  "Camunda lists a definition to a caller who may read it and its history."
  [kind row]
  (let [ids {:definition-key (:key row)}
        [read history] (if (= kind :process)
                         [:process-definition/read :history/read]
                         [:decision-definition/read :history/read-decision])]
    (and (authz/permitted? read ids) (authz/permitted? history ids))))

(defn- rows
  "Report rows of `kind` for the request, sorted and paged as Camunda does."
  [{:keys [cleanup]} kind req]
  (let [by-id (csv req (if (= kind :process) "processDefinitionIdIn" "decisionDefinitionIdIn"))
        by-key (csv req (if (= kind :process) "processDefinitionKeyIn" "decisionDefinitionKeyIn"))
        sort-key (dto/query req "sortBy") order (dto/query req "sortOrder")]
    (when (or sort-key order)
      (when (and sort-key (not= "finished" sort-key))
        (dto/bad-request (str "Cannot set query parameter 'sortBy' to value '" sort-key "'")))
      (when (and order (not (#{"asc" "desc"} order)))
        (dto/bad-request (str "Cannot set query parameter 'sortOrder' to value '" order "'")))
      (when-not (and sort-key order)
        (dto/bad-request "Only a single sorting parameter specified. sortBy and sortOrder required")))
    (let [all (cond->> (if (dto/query req "tenantIdIn") [] (cleanup/report cleanup kind))
                by-id (filter #(by-id (:definition-id %)))
                by-key (filter #(by-key (:key %)))
                (= "true" (dto/query req "compact")) (filter #(pos? (:finished %)))
                true (filter #(visible? kind %)))]
      (cond->> all
        sort-key (sort-by :finished (if (= "desc" order) #(compare %2 %1) compare))))))

(defn- paged
  [req xs]
  (let [n (fn [k] (some-> (dto/query req k) parse-long))
        from (max 0 (or (n "firstResult") 0))
        xs (drop from xs)]
    (vec (if-let [m (n "maxResults")] (take (max 0 m) xs) xs))))

(defn- dto-of
  [kind r]
  (let [p? (= kind :process)]
    {(if p? :processDefinitionId :decisionDefinitionId) (:definition-id r)
     (if p? :processDefinitionKey :decisionDefinitionKey) (:key r)
     (if p? :processDefinitionName :decisionDefinitionName) (:name r)
     (if p? :processDefinitionVersion :decisionDefinitionVersion) (:version r)
     :historyTimeToLive (:ttl r)
     (if p? :finishedProcessInstanceCount :finishedDecisionInstanceCount) (:finished r)
     (if p? :cleanableProcessInstanceCount :cleanableDecisionInstanceCount) (:cleanable r)
     :tenantId nil}))

(defn- batch-rows
  [{:keys [cleanup]} req]
  (let [types (csv req "batchTypeIn")]
    (cond->> (if (dto/query req "tenantIdIn") [] (cleanup/report cleanup :batch))
      types (filter #(types (:type %)))
      (= "true" (dto/query req "compact")) (filter #(pos? (:finished %)))
      (and (= "finished" (dto/query req "sortBy")) (dto/query req "sortOrder"))
      (sort-by :finished (if (= "desc" (dto/query req "sortOrder")) #(compare %2 %1) compare)))))

(defn- batch-dto
  [r]
  {:batchType (:type r) :historyTimeToLive (:ttl r) :finishedBatchesCount (:finished r)
   :cleanableBatchesCount (:cleanable r) :tenantId nil})

(defn- report-routes
  [svc path kind]
  [path
   ["" {:get {:handler (fn [req] (dto/ok (mapv #(dto-of kind %) (paged req (rows svc kind req)))))}}]
   ["/count" {:get {:handler (fn [req] (dto/ok {:count (count (rows svc kind req))}))}}]])

(defn routes
  "Route data below /history; `svc` needs :cleanup."
  [svc]
  [["/cleanup" {:post {:handler (partial run-handler svc)}}]
   ["/cleanup/job" {:get {:handler (partial job-handler svc)}}]
   ["/cleanup/jobs" {:get {:handler (partial jobs-handler svc)}}]
   ["/cleanup/configuration" {:get {:handler (partial configuration-handler svc)}}]
   (report-routes svc "/process-definition/cleanable-process-instance-report" :process)
   (report-routes svc "/decision-definition/cleanable-decision-instance-report" :decision)
   ["/batch/cleanable-batch-report"
    {:get {:handler (fn [req] (dto/ok (mapv batch-dto (paged req (batch-rows svc req)))))}}]
   ["/batch/cleanable-batch-report/count"
    {:get {:handler (fn [req] (dto/ok {:count (count (batch-rows svc req))}))}}]])
