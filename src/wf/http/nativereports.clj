;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.nativereports
  "Native reports below /api/reports and GET /api/status/cleanup (DESIGN 8.4): the history reports,
   statistics, cleanable reports and metrics of the compatible API, in kebab-case with plain UUIDs.
   Each answers {:items [...]}; a report is a query, so it is read only."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.authz.context :as authz]
            [wf.http.cleanup :as cleanup-http]
            [wf.http.dto :as dto]
            [wf.http.format :as fmt]
            [wf.http.metrics :as metrics]
            [wf.http.reports :as reports]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.service.cleanup :as cleanup]
            [wf.service.definition :as definition]
            [wf.service.instance :as instance]
            [wf.service.report :as report])
  (:import (java.time Duration Instant)))

(defn- invalid
  [message]
  (fmt/fail 400 :query/invalid message))

(defn- param
  [req k]
  (get (:query-params req) k))

(defn- csv
  [req k]
  (some->> (param req k) (#(str/split % #",")) (map str/trim) (remove str/blank?) vec not-empty))

(defn- flag
  [req k]
  (case (param req k)
    nil false
    "true" true
    "false" false
    (invalid (str k " must be true or false"))))

(defn- instant
  [req k]
  (when-let [v (param req k)]
    (or (some-> (coerce/->instant v) str) (invalid (str k " must be a time")))))

(defn- uuid
  [req k]
  (or (some-> (param req k) parse-uuid) (invalid (str k " must be a UUID"))))

(defn- uuids
  [req k]
  (some->> (csv req k) (mapv #(or (parse-uuid %) (invalid (str k " must be UUIDs"))))))

(defn- unit
  [req]
  (case (param req "period-unit")
    "month" :month
    "quarter" :quarter
    (invalid "period-unit must be month or quarter")))

(defn- durations
  [u rows]
  (mapv (fn [r] (-> r (dissoc :periodUnit) (assoc :period-unit (name u))))
        (reports/durations u rows)))

(defn- items
  [xs]
  {:items (vec xs)})

;;; Durations and counts

(defn- run-durations
  [svc req]
  (let [after (instant req "started-after")
        before (instant req "started-before")
        ks (csv req "definition-keys")
        ids (uuids req "definition-ids")
        rows (dto/fetch svc (authz/scoped
                             {:entity :history-process-instance :open :any
                              :filter (cond-> {"finished" true}
                                        after (assoc "startedAfter" after)
                                        before (assoc "startedBefore" before)
                                        ks (assoc "processDefinitionKeyIn" ks)
                                        ids (assoc "processDefinitionIdIn" ids))}))]
    (items (durations (unit req) (map (juxt :startTime :endTime :startTime) rows)))))

(defn- completed-tasks
  [svc req extra]
  (let [after (instant req "completed-after")
        before (instant req "completed-before")]
    (dto/fetch svc (authz/scoped
                    {:entity :history-task :open :any
                     :filter (cond-> (merge {"finished" true} extra)
                               after (assoc "finishedAfter" after)
                               before (assoc "finishedBefore" before))}))))

(defn- task-durations
  [svc req]
  (let [u (unit req)]
    (items (durations u (map (juxt :startTime :endTime :endTime) (completed-tasks svc req nil))))))

(defn- task-counts
  [svc req]
  (let [group (param req "group-by")]
    (when-not (#{"task-name" "definition"} group)
      (invalid "group-by must be task-name or definition"))
    (items (map (fn [r]
                  {:count (:count r)
                   :definition-id (:id (id/parse-definition (:processDefinitionId r)))
                   :definition-key (:processDefinitionKey r)
                   :definition-name (:processDefinitionName r)
                   :task-name (:taskName r)})
                (reports/task-counts svc (completed-tasks svc req {"taskDeleteReason" "completed"})
                                     (= "task-name" group))))))

(defn- candidate-group-task-counts
  [{:keys [instances] :as svc} _]
  (let [ids (keep (comp id/text->uuid :id)
                  (dto/fetch svc (authz/scoped {:entity :task :filter {"unassigned" true}})))]
    (items (map (fn [{:keys [group-name task-count]}] {:group-id group-name :count task-count})
                (instance/candidate-group-counts instances ids)))))

(defn- decision-statistics
  "Evaluations of each decision of a decision requirements definition."
  [svc req]
  (let [drd (uuid req "definition-id")
        one (some-> (param req "decision-instance-id") parse-uuid)
        rows (dto/fetch svc (authz/scoped
                             {:entity :history-decision-instance :open :any
                              :filter (cond-> {"decisionRequirementsDefinitionId" drd}
                                        one (assoc "decisionInstanceId" one))}))]
    (items (->> rows
                (group-by :decisionDefinitionKey)
                (sort-by key)
                (map (fn [[k xs]] {:decision-key k :evaluations (count xs)}))))))

;;; Definition statistics

(defn- definition-statistics
  [{:keys [definitions] :as svc} req]
  (let [incidents (case (param req "incidents")
                    nil nil
                    "all" :all
                    "root" :root
                    (invalid "incidents must be all or root"))
        t (param req "incident-type")
        rows (->> (dto/fetch svc (authz/scoped {:entity :definition :style :native
                                                :filter {"kind" "process"}}))
                  (sort-by (juxt :model-key :version)))
        counts (definition/process-statistics definitions (map :definition-id rows)
                                              {:failed-jobs? (flag req "failed-jobs") :incidents (or incidents (when t :all)) :type t})]
    (items (map (fn [d]
                  (let [c (get counts (:definition-id d))]
                    {:definition-id (:definition-id d) :key (:model-key d) :version (:version d)
                     :name (:name d) :instances (:instances c) :suspended (:suspended c)
                     :failed-jobs (:failed-jobs c)
                     :incidents (:incidents c)}))
                rows))))

(defn- definition-row
  [{:keys [ds]} u]
  (jdbc/execute-one! ds ["SELECT model_key FROM wf.definitions WHERE definition_id = ?" u]
                     {:builder-fn rs/as-unqualified-lower-maps}))

(defn- step-statistics
  [{:keys [definitions] :as svc} req]
  (let [u (uuid req "definition-id")
        k (:model_key (definition-row svc u))]
    (authz/check! :run/read {:run-id "*" :definition-key (or k "*")})
    (items
     (when k
       (let [open (into {} (map (juxt :id :instances)) (definition/activity-statistics definitions [u]))
             incidents (definition/step-incident-counts definitions [u])]
         (for [id (sort (distinct (remove nil? (concat (keys open) (keys incidents)))))]
           {:process-step-id id :instances (get open id 0) :incidents (get incidents id 0)}))))))

(def ^:private history-step-keys
  {:id :process-step-id :completeScope :complete-scope :openIncidents :open-incidents
   :resolvedIncidents :resolved-incidents :deletedIncidents :deleted-incidents})

(defn- history-step-statistics
  [svc req]
  (let [u (uuid req "definition-id")
        k (:model_key (definition-row svc u))
        on (fn [name] (flag req name))]
    (authz/check! :history/read {:definition-key (or k "*")})
    (items (map #(update-keys % (fn [x] (history-step-keys x x)))
                (metrics/statistics svc u #(on (str/replace % "completeScope" "complete-scope")))))))

;;; Aggregates and previews

(defn- bounded
  "Integer param k in [low, high], `default` when absent."
  [req k default low high]
  (if-let [v (param req k)]
    (let [n (parse-long v)]
      (if (and n (<= low n high))
        n
        (invalid (str k " must be between " low " and " high))))
    default))

(defn- incident-groups
  [reports req]
  (report/incident-groups reports {:authz authz/*authz*
                                   :limit (bounded req "limit" 100 1 1000)
                                   :offset (bounded req "after" 0 0 Long/MAX_VALUE)}))

(defn- time-unit
  [v]
  (case v
    "hour" :hour
    "day" :day
    (invalid "unit must be hour or day")))

(defn- trends
  [reports req]
  (let [u (time-unit (param req "unit"))
        to (or (some-> (instant req "to") Instant/parse) (Instant/now))
        from (or (some-> (instant req "from") Instant/parse)
                 (.minus ^Instant to (if (= :hour u) (Duration/ofDays 1) (Duration/ofDays 30))))]
    (when-not (report/buckets u from to)
      (invalid (str "from and to span more than " report/max-buckets " periods")))
    (report/trends reports {:authz authz/*authz* :unit u :from from :to to})))

(defn- range-of
  [req]
  (let [v (or (param req "range") "7d")]
    (if (report/ranges v)
      v
      (invalid "range must be 24h, 7d or 30d"))))

(defn- definition-params
  [req]
  {:definition-id (when (param req "definition-id") (uuid req "definition-id"))
   :definition-key (param req "definition-key")})

(defn- run-percentiles
  [reports req]
  (report/run-percentiles reports (assoc (definition-params req)
                                         :authz authz/*authz* :range (range-of req))))

(defn- step-percentiles
  [reports req]
  (report/step-percentiles reports {:authz authz/*authz* :range (range-of req)
                                    :definition-id (uuid req "definition-id")}))

(defn- step-heat
  [reports req]
  (report/step-heat reports {:authz authz/*authz* :range (range-of req)
                             :definition-id (uuid req "definition-id")}))

(defn- backlog
  [reports req]
  (report/backlog reports (assoc (definition-params req) :authz authz/*authz*)))

(defn- decision-outcomes
  [reports req]
  (report/decision-outcomes reports {:authz authz/*authz* :range (range-of req)
                                     :definition-id (uuid req "definition-id")}))

(defn- job-throughput
  [reports req]
  (let [r (range-of req)]
    (report/job-throughput reports (assoc (definition-params req)
                                          :authz authz/*authz* :range r
                                          :unit (time-unit (or (param req "unit")
                                                               (if (= "24h" r) "hour" "day")))))))

(defn- readable-definition
  [svc req k]
  (let [u (uuid req k)]
    (or (first (dto/fetch svc (authz/scoped {:entity :definition :style :native :limit 1
                                             :filter {"definition-id" u "kind" "process"}})))
        (fmt/fail 404 :definition/not-found (str "Not found: " u)))))

(defn- instruction
  [s]
  (if-let [[_ source target update?] (re-matches #"([^:]+):([^:]+)(:update)?" s)]
    (cond-> {:source source :target target}
      update? (assoc :update-event-trigger? true))
    (invalid "instruction must be source:target or source:target:update")))

(def ^:private max-preview-runs 100)

(defn- migration-plan
  [svc req]
  (let [source (readable-definition svc req "source-definition-id")
        target (readable-definition svc req "target-definition-id")
        ids (vec (distinct (uuids req "run-ids")))
        _ (when (< max-preview-runs (count ids))
            (invalid (str "run-ids takes at most " max-preview-runs " ids")))
        open (when (seq ids)
               (into #{}
                     (map :run-id)
                     (dto/fetch svc (authz/scoped
                                     {:entity :process-instance :style :native :open true
                                      :filter {"definition-id" (:definition-id source)
                                               "run-id-in" ids}}))))
        given (get (:query-params req) "instruction")]
    (report/migration-preview
     svc {:source source
          :target target
          :update-triggers? (flag req "update-event-triggers")
          :instructions (mapv instruction (if (string? given) [given] given))
          :runs (mapv (fn [u] {:run-id u :open? (contains? open u)}) ids)})))

;;; Cleanup

(defn- kind-of
  [req]
  (case (param req "kind")
    "run" :process
    "decision" :decision
    "batch" :batch
    (invalid "kind must be run, decision or batch")))

(defn- cleanable
  [{:keys [cleanup]} req]
  (let [kind (kind-of req)
        by-id (some-> (uuids req "definition-ids") set)
        by-key (some-> (csv req "definition-keys") set)
        types (some-> (csv req "batch-types") set)
        compact? (flag req "compact")]
    (items
     (if (= :batch kind)
       (cond->> (cleanup/report cleanup :batch)
         types (filter #(types (:type %)))
         compact? (filter #(pos? (:finished %)))
         true (map (fn [r] (select-keys r [:type :ttl :finished :cleanable]))))
       (cond->> (cleanup/report cleanup kind)
         by-id (filter #(by-id (:id (id/parse-definition (:definition-id %)))))
         by-key (filter #(by-key (:key %)))
         compact? (filter #(pos? (:finished %)))
         true (filter #(cleanup-http/visible? kind %))
         true (map (fn [r] (-> (select-keys r [:key :name :version :ttl :finished :cleanable])
                               (assoc :definition-id (:id (id/parse-definition (:definition-id r))))))))))))

(defn status
  "GET /api/status/cleanup: whether cleanup is on, its window and the last run."
  [{:keys [cleanup]}]
  (let [{:keys [enabled? window]} (cleanup/configuration cleanup)
        j (cleanup/job cleanup)
        t (fn [^Instant x] (some-> x str))]
    (cond-> {:enabled? enabled?
             :window (when window {:start (t (:start window)) :end (t (:end window))})}
      j (assoc :last-run {:job-id (:id j) :created-at (t (:created j)) :due-at (t (:due j))}))))

;;; Metrics

(defn- metric-date
  [req k]
  (when-let [v (param req k)]
    (or (coerce/->instant v) (invalid (str k " must be a time")))))

(defn- metric-rows
  [svc req]
  (authz/check! :system/read {:any "*"})
  (let [name (param req "name")
        interval (or (some-> (param req "interval") parse-long) 900)
        from (metric-date req "from")
        to (metric-date req "to")]
    (->> (for [n (if name [name] (sort metrics/known))
               [sec c] (->> (metrics/times svc n from to)
                            (map #(metrics/bucket % interval))
                            frequencies)]
           {:at (str (Instant/ofEpochSecond sec)) :name n :value c})
         (sort-by :at #(compare %2 %1))
         items)))

(defn- metric-sum
  [svc req]
  (authz/check! :system/read {:any "*"})
  (let [n (get-in req [:path-params :name])]
    {:name n :value (count (metrics/times svc n (metric-date req "from") (metric-date req "to")))}))

(def catalog
  "[path summary {param type}] of each report, for the schema document; types are :text :int
   :bool :uuid and :instant, and a param ending in * is required."
  [["/api/reports/run-durations" "Duration of finished runs by month or quarter of their start"
    {"period-unit*" :text "started-after" :instant "started-before" :instant
     "definition-keys" :text "definition-ids" :text}]
   ["/api/reports/task-durations" "Duration of completed tasks by month or quarter of completion"
    {"period-unit*" :text "completed-after" :instant "completed-before" :instant}]
   ["/api/reports/task-counts" "Completed tasks by task name or definition"
    {"group-by*" :text "completed-after" :instant "completed-before" :instant}]
   ["/api/reports/candidate-group-task-counts" "Unassigned tasks by candidate group" {}]
   ["/api/reports/decision-statistics" "Evaluations of each decision of a requirements definition"
    {"definition-id*" :uuid "decision-instance-id" :uuid}]
   ["/api/reports/definition-statistics" "Open runs, failed jobs and incidents of each process definition"
    {"failed-jobs" :bool "incidents" :text "incident-type" :text}]
   ["/api/reports/step-statistics" "Open runs and incidents at each step of a process definition"
    {"definition-id*" :uuid}]
   ["/api/reports/history-step-statistics" "Historic counts of each step of a process definition"
    {"definition-id*" :uuid "incidents" :bool "canceled" :bool "finished" :bool "complete-scope" :bool}]
   ["/api/reports/incident-groups" "Open incidents by definition, process step, type and message"
    {"limit" :int "after" :text}]
   ["/api/reports/trends" "Completed runs and new incidents per hour or day"
    {"unit*" :text "from" :instant "to" :instant}]
   ["/api/reports/run-percentiles"
    "p50, p90 and p95 in ms of completed runs by definition, with a daily trend"
    {"range" :text "definition-id" :uuid "definition-key" :text}]
   ["/api/reports/step-percentiles" "p50, p90 and p95 in ms of the completed steps of a definition"
    {"definition-id*" :uuid "range" :text}]
   ["/api/reports/step-heat" "Visits, open steps, incidents and median ms of each step of a definition"
    {"definition-id*" :uuid "range" :text}]
   ["/api/reports/backlog" "Open runs, tasks, jobs and external tasks by age"
    {"definition-id" :uuid "definition-key" :text}]
   ["/api/reports/decision-outcomes"
    "Evaluations per day, hits per rule and output values of one decision"
    {"definition-id*" :uuid "range" :text}]
   ["/api/reports/job-throughput"
    "Jobs completed and failed per hour or day, with p50 and p95 ms from due to completion"
    {"range" :text "unit" :text "definition-id" :uuid "definition-key" :text}]
   ["/api/reports/migration-plan" "Suggested instructions between two definitions and why runs would not migrate"
    {"source-definition-id*" :uuid "target-definition-id*" :uuid "update-event-triggers" :bool
     "instruction" :text "run-ids" :text}]
   ["/api/reports/cleanable" "Finished items and those whose time to live has passed"
    {"kind*" :text "definition-ids" :text "definition-keys" :text "batch-types" :text "compact" :bool}]
   ["/api/reports/metrics" "Counts of engine activity per interval"
    {"name" :text "interval" :int "from" :instant "to" :instant}]
   ["/api/reports/metrics/{name}/sum" "Total of one metric" {"from" :instant "to" :instant}]
   ["/api/status/cleanup" "Whether history cleanup is on, its window and its last run" {}]])

(defn routes
  "Route data below /api; `ok` is (fn [req body]) answering 200."
  [svc ok]
  (let [get* (fn [f] {:get {:handler (fn [req] (ok req (f svc req)))}})
        reports (report/service svc)
        aggregate (fn [f] {:get {:handler (fn [req] (ok req (f reports req)))}})]
    [["/status/cleanup" {:get {:handler (fn [req] (ok req (status svc)))}}]
     ["/reports"
      ["/run-durations" (get* run-durations)]
      ["/task-durations" (get* task-durations)]
      ["/task-counts" (get* task-counts)]
      ["/candidate-group-task-counts" (get* candidate-group-task-counts)]
      ["/decision-statistics" (get* decision-statistics)]
      ["/definition-statistics" (get* definition-statistics)]
      ["/step-statistics" (get* step-statistics)]
      ["/history-step-statistics" (get* history-step-statistics)]
      ["/incident-groups" (aggregate incident-groups)]
      ["/trends" (aggregate trends)]
      ["/run-percentiles" (aggregate run-percentiles)]
      ["/step-percentiles" (aggregate step-percentiles)]
      ["/step-heat" (aggregate step-heat)]
      ["/backlog" (aggregate backlog)]
      ["/decision-outcomes" (aggregate decision-outcomes)]
      ["/job-throughput" (aggregate job-throughput)]
      ["/migration-plan" (get* migration-plan)]
      ["/cleanable" (get* cleanable)]
      ["/metrics" (get* metric-rows)]
      ["/metrics/{name}/sum" (get* metric-sum)]]]))
