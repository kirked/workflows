;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.metrics
  "/metrics and /history/process-definition/{id}/statistics of Camunda 7.24, computed from the
   step, run and decision rows (no metric tables).
   Differences from Camunda: job and acquisition metrics are always empty; the reporter is null;
   statistics ignore the date and process instance filters; task worker and user counts are not
   supported."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.id :as id]
            [wf.query.coerce :as coerce])
  (:import (java.time Instant)))

(def ^:private sources
  {"activity-instance-start" ["wf.steps" "started_at"]
   "flow-node-instances" ["wf.steps" "started_at"]
   "activity-instance-end" ["wf.steps" "ended_at"]
   "process-instances" ["wf.runs" "started_at"]
   "decision-instances" ["wf.decisions" "evaluated_at"]
   "executed-decision-elements" ["wf.decisions" "evaluated_at"]})

(def known
  #{"activity-instance-start" "activity-instance-end" "decision-instances" "flow-node-instances"
    "job-acquisition-attempt" "job-acquired-success" "job-acquired-failure"
    "job-execution-rejected" "job-successful" "job-failed" "job-locked-exclusive"
    "executed-decision-elements" "process-instances"
    "history-cleanup-removed-process-instances" "history-cleanup-removed-case-instances"
    "history-cleanup-removed-decision-instances" "history-cleanup-removed-batch-operations"
    "history-cleanup-removed-task-metrics"})

(defn- date
  [req k]
  (when-let [v (dto/query req k)]
    (or (coerce/->instant v) (dto/bad-request (str "Cannot set query parameter '" k "' to value '" v "'")))))

(defn times
  "Instants of the metric `name` between `from` (inclusive) and `to` (exclusive)."
  [{:keys [ds]} name from to]
  (if-let [[table col] (sources name)]
    (->> (jdbc/execute! ds
                        (into [(str "SELECT " col " AS t FROM " table " WHERE " col " IS NOT NULL"
                                    (when from (str " AND " col " >= ?"))
                                    (when to (str " AND " col " < ?")))]
                              (remove nil?)
                              [(some-> from java.sql.Timestamp/from) (some-> to java.sql.Timestamp/from)])
                        {:builder-fn rs/as-unqualified-lower-maps})
         (mapv (comp coerce/->instant :t)))
    []))

(defn bucket
  [^Instant t interval]
  (* interval (quot (.getEpochSecond t) interval)))

(defn- list-handler
  [svc]
  (fn [req]
    (authz/check! :system/read {:any "*"})
    (let [name (dto/query req "name")
          interval (or (some-> (dto/query req "interval") parse-long) 900)
          from (date req "startDate")
          to (date req "endDate")
          first-result (or (some-> (dto/query req "firstResult") parse-long) 0)
          max-results (or (some-> (dto/query req "maxResults") parse-long) 200)]
      (dto/ok (->> (for [n (if name [name] (sort known))
                         [sec c] (->> (times svc n from to)
                                      (map #(bucket % interval))
                                      frequencies)]
                     {:timestamp (coerce/format-date (Instant/ofEpochSecond sec))
                      :name n :reporter "wf" :value c})
                   (sort-by :timestamp #(compare %2 %1))
                   (drop first-result)
                   (take max-results)
                   vec)))))

(defn- sum-handler
  [svc]
  (fn [req]
    (authz/check! :system/read {:any "*"})
    (let [name (dto/path req :name)]
      (dto/ok {:result (count (times svc name (date req "startDate") (date req "endDate")))}))))

;;; History statistics

(defn statistics
  "Rows of a definition's steps over the history; `on` says which of the optional counts to give."
  [{:keys [ds]} def-id on]
  (let [rows (jdbc/execute! ds
                            [(str "SELECT s.process_step_id AS id,"
                                  " SUM(CASE WHEN s.status = 'active' THEN 1 ELSE 0 END) AS instances,"
                                  " SUM(CASE WHEN s.status = 'cancelled' THEN 1 ELSE 0 END) AS canceled,"
                                  " SUM(CASE WHEN s.status <> 'active' THEN 1 ELSE 0 END) AS finished,"
                                  " SUM(CASE WHEN s.status = 'completed' AND s.completes_scope THEN 1 ELSE 0 END) AS complete_scope"
                                  " FROM wf.steps s WHERE s.definition_id = ?"
                                  " GROUP BY s.process_step_id ORDER BY s.process_step_id")
                             def-id]
                            {:builder-fn rs/as-unqualified-lower-maps})
        incidents (when (on "incidents")
                    (into {}
                          (map (fn [r] [[(:id r) (:status r)] (long (:n r))]))
                          (jdbc/execute! ds
                                         [(str "SELECT COALESCE(i.failed_process_step_id, i.process_step_id) AS id,"
                                               " i.status, COUNT(*) AS n FROM wf.incidents i"
                                               " WHERE i.definition_id = ? GROUP BY 1, 2")
                                          def-id]
                                         {:builder-fn rs/as-unqualified-lower-maps})))
        n (fn [v] (long (or v 0)))]
    (into []
          (comp (map (fn [r]
                       (let [inc (fn [s] (get incidents [(:id r) s] 0))]
                         {:id (:id r)
                          :instances (n (:instances r))
                          :canceled (if (on "canceled") (n (:canceled r)) 0)
                          :finished (if (on "finished") (n (:finished r)) 0)
                          :completeScope (if (on "completeScope") (n (:complete_scope r)) 0)
                          :openIncidents (inc "open")
                          :resolvedIncidents (inc "resolved")
                          :deletedIncidents (inc "deleted")})))
                (remove (fn [r] (every? zero? (vals (dissoc r :id))))))
          rows)))

(defn- statistics-handler
  [svc]
  (fn [req]
    (let [def-id (:id (id/parse-definition (dto/path req :id)))]
      (let [k (:model_key (jdbc/execute-one! (:ds svc)
                                             ["SELECT model_key FROM wf.definitions WHERE definition_id = ?" def-id]
                                             {:builder-fn rs/as-unqualified-lower-maps}))]
        (authz/check! :history/read {:definition-key (or k "*")}))
      (dto/ok (statistics svc def-id #(dto/flag req %))))))

(def ^:private metric-date (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSSZ"))

;; task metrics are not stored; the date is validated as Camunda does
(defn- delete-task-metrics
  [_]
  (fn [req]
    (authz/check! :system/delete {:any "*"})
    (when-let [v (dto/query req "date")]
      (try (java.time.OffsetDateTime/parse v metric-date)
           (catch java.time.format.DateTimeParseException _
             (dto/bad-request (str "Cannot convert value \"" v "\" to java type java.util.Date")))))
    dto/no-content))

(defn routes
  "Route data for /metrics (mounted beside /history)."
  [svc]
  [["/metrics"
    ["" {:get {:handler (list-handler svc)}}]
    ["/task-worker" {:delete {:handler (delete-task-metrics svc)}}]
    ["/{name}/sum" {:get {:handler (sum-handler svc)}}]]])

(defn history-routes
  "Route data below /history."
  [svc]
  [["/process-definition/{id}/statistics" {:get {:handler (statistics-handler svc)}}]])
