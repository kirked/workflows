;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.reports
  "History reports of Camunda 7.24 over the history tables: /history/process-instance/report,
   /history/task/report and /history/decision-requirements-definition/{id}/statistics.
   Differences: a duration report groups by the month or quarter of the start (processes) or the
   completion (tasks) of finished items, over every year, as Camunda; processDefinitionIdIn is
   not applied to task reports, which Camunda ignores too."
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.id :as id]
            [wf.query.coerce :as coerce])
  (:import (java.time Duration ZoneOffset)))

(defn- fail
  ([message] (dto/fail 400 "InvalidRequestException" message))
  ([message code] (dto/fail 400 "InvalidRequestException" message code)))

(defn- check-date
  [req k]
  (when-let [v (dto/query req k)]
    (when-not (coerce/->instant v)
      (fail (str "Cannot set query parameter '" k "' to value '" v
                 "': Cannot convert value \"" v "\" to java type java.util.Date")))
    v))

(defn- period-unit
  [req]
  (let [v (dto/query req "periodUnit")]
    (when-not v (fail "periodUnit is null" 0))
    (case (some-> v str/upper-case)
      "MONTH" :month
      "QUARTER" :quarter
      (fail (str "Cannot set query parameter 'periodUnit' to value '" v
                 "': Cannot convert value " v " to java enum type org.camunda.bpm.engine.query.PeriodUnit")))))

(defn- period
  [unit t]
  (let [m (.getMonthValue (.atZone (coerce/->instant t) ZoneOffset/UTC))]
    (case unit :month m :quarter (inc (quot (dec m) 3)))))

(defn durations
  "Duration report rows of [start end period-time] triples."
  [unit items]
  (->> items
       (group-by #(period unit (nth % 2)))
       (sort-by key)
       (mapv (fn [[p xs]]
               (let [ds (map (fn [[s e _]]
                               (.toMillis (Duration/between (coerce/->instant s) (coerce/->instant e))))
                             xs)]
                 {:period p :periodUnit (case unit :month "MONTH" :quarter "QUARTER")
                  :minimum (apply min ds) :maximum (apply max ds)
                  :average (Math/round (/ (double (reduce + ds)) (count ds)))})))))

(defn- list-of
  [v]
  (when v (into [] (remove empty?) (str/split v #","))))

(defn- process-instances
  [svc]
  (fn [req]
    (let [report (dto/query req "reportType")
          _ (when-not report (fail "Unknown report type null"))
          _ (when-not (= "duration" report)
              (fail (str "Cannot set query parameter 'reportType' to value '" report "'")))
          unit (period-unit req)
          after (check-date req "startedAfter")
          before (check-date req "startedBefore")
          keys* (list-of (dto/query req "processDefinitionKeyIn"))
          ids (list-of (dto/query req "processDefinitionIdIn"))
          rows (dto/fetch svc (authz/scoped
                               {:entity :history-process-instance :open :any
                                :filter (cond-> {"finished" true}
                                          after (assoc "startedAfter" after)
                                          before (assoc "startedBefore" before)
                                          keys* (assoc "processDefinitionKeyIn" keys*)
                                          ids (assoc "processDefinitionIdIn"
                                                     (mapv (comp :id id/parse-definition) ids)))}))]
      (dto/ok (durations unit (map (juxt :startTime :endTime :startTime) rows))))))

(defn task-counts
  [svc rows group-by-name?]
  (let [names (into {} (map (juxt :id :name))
                    (dto/fetch svc {:entity :process-definition :filter {}}))]
    (->> rows
         (filter :processDefinitionId)
         (group-by (juxt :processDefinitionId (when group-by-name? :name)))
         (sort-by (fn [[[d n] _]] [(str d) (str n)]))
         (mapv (fn [[[d n] xs]]
                 (let [{:keys [key version]} (id/parse-definition d)]
                   {:count (count xs)
                    :processDefinitionKey (:processDefinitionKey (first xs))
                    :processDefinitionId d
                    :processDefinitionName (get names d (get names (id/definition-text
                                                                    (:processDefinitionKey (first xs))
                                                                    version (:id (id/parse-definition d)))))
                    :taskName n
                    :tenantId nil}))))))

(defn- tasks
  [svc]
  (fn [req]
    (let [report (dto/query req "reportType")
          _ (when-not report (fail "Parameter reportType is not set."))
          after (check-date req "completedAfter")
          before (check-date req "completedBefore")
          window (cond-> {"finished" true}
                   after (assoc "finishedAfter" after)
                   before (assoc "finishedBefore" before))
          fetch (fn [filter] (dto/fetch svc (authz/scoped {:entity :history-task :open :any
                                                                      :filter filter})))]
      (case report
        "count" (let [group (dto/query req "groupBy")]
                  (when-not (#{"taskName" "processDefinition"} group)
                    (fail (str "groupBy parameter has invalid value: " (or group "null"))))
                  (dto/ok (task-counts svc (fetch (assoc window "taskDeleteReason" "completed"))
                                       (= "taskName" group))))
        "duration" (let [unit (do (when-not (dto/query req "periodUnit") (fail "periodUnit is null"))
                                  (period-unit req))]
                     (dto/ok (durations unit (map (juxt :startTime :endTime :endTime) (fetch window)))))
        (fail (str "Cannot set query parameter 'reportType' to value '" report "'"))))))

(defn- requirements-statistics
  [svc]
  (fn [req]
    (let [drd (:id (id/parse-definition (dto/path req :id)))
          instance (dto/query req "decisionInstanceId")
          _ (when-not (and drd (seq (dto/fetch svc {:entity :decision-requirements-definition
                                                    :filter {"decisionRequirementsDefinitionId" drd}})))
              (dto/fail 500 "NullValueException"
                        (str "no deployed decision requirements definition found with id '"
                             (dto/path req :id) "': decisionRequirementsDefinition is null")
                        0))
          rows (when drd
                 (dto/fetch svc (authz/scoped
                                 {:entity :history-decision-instance :open :any
                                  :filter (cond-> {"decisionRequirementsDefinitionId" drd}
                                            instance (assoc "decisionInstanceId" (id/text->uuid instance)))})))]
      (dto/ok (->> rows
                   (group-by :decisionDefinitionKey)
                   (sort-by key)
                   (mapv (fn [[k xs]] {:decisionDefinitionKey k :evaluations (count xs)})))))))

(defn routes
  "Route data below /history."
  [svc]
  [["/process-instance/report" {:get {:handler (process-instances svc)}}]
   ["/task/report" {:get {:handler (tasks svc)}}]
   ["/decision-requirements-definition/{id}/statistics" {:get {:handler (requirements-statistics svc)}}]])
