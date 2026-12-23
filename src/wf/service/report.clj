;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.report
  "Aggregates and previews behind the native /api/reports: open incident groups, trends over
   time, run and step durations, step heat figures, backlog by age, decision outcomes, job
   throughput and the preview of a migration. Restrictions are applied in SQL."
  (:require [charred.api :as json]
            [wf.authz.sql :as authz-sql]
            [wf.engine.migrate :as migrate]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.service.command :as command]
            [wf.service.instance :as instance]
            [wf.store.sql :as sql])
  (:import (java.time Duration Instant ZoneOffset)
           (java.time.temporal ChronoUnit)))

(defn service
  [{:keys [ds kind]}]
  {:ds ds :kind kind :stmts (sql/load-statements kind)})

(defn- restriction
  "Sqlvec keeping the rows of `entity` the caller may see."
  [authz entity open]
  (or (when authz (authz-sql/predicate authz entity open))
      ["1 = 1"]))

(defn incident-groups
  "Open incidents grouped by definition, process step, type and message, the largest first:
   {:items [...] :next? offset}."
  [{:keys [ds stmts]} {:keys [authz limit offset]}]
  (let [rows (sql/call stmts :incident-groups ds
                       {:authz (restriction authz :incident true)
                        :limit (inc limit) :offset offset})]
    (cond-> {:items (mapv (fn [r]
                            {:definition-id (:definition_id r)
                             :definition-key (:model_key r)
                             :version (:version r)
                             :name (:name r)
                             :process-step-id (:process_step_id r)
                             :type (:type r)
                             :message (:message r)
                             :count (:total r)
                             :first-seen (str (coerce/->instant (:first_seen r)))
                             :last-seen (str (coerce/->instant (:last_seen r)))})
                          (take limit rows))}
      (< limit (count rows)) (assoc :next (str (+ offset limit))))))

(def max-buckets 1000)

(def ^:private units {:hour ChronoUnit/HOURS :day ChronoUnit/DAYS})

(defn buckets
  "The start of each hour or day touching [from, to), nil when there are more than max-buckets."
  [unit ^Instant from ^Instant to]
  (let [^ChronoUnit u (units unit)
        start (.truncatedTo from u)
        xs (into [] (comp (take-while #(.isBefore ^Instant % to)) (take (inc max-buckets)))
                 (iterate #(.plus ^Instant % 1 u) start))]
    (when (<= (count xs) max-buckets)
      xs)))

(defn trends
  "Completed runs and new incidents of each hour or day, empty ones included."
  [{:keys [ds kind stmts]} {:keys [authz unit ^Instant from ^Instant to]}]
  (let [params {:unit (if (= :h2 kind) (.toUpperCase (name unit)) (name unit))
                :from (.atOffset from ZoneOffset/UTC)
                :to (.atOffset to ZoneOffset/UTC)}
        by-bucket (fn [statement entity open]
                    (into {} (map (juxt (comp coerce/->instant :bucket) :total))
                          (sql/call stmts statement ds
                                    (assoc params :authz (restriction authz entity open)))))
        runs (by-bucket :trend-completed-runs :process-instance false)
        incidents (by-bucket :trend-new-incidents :incident :any)]
    {:unit (name unit)
     :items (mapv (fn [t] {:time (str t) :completed (runs t 0) :incidents (incidents t 0)})
                  (buckets unit from to))}))

(def ranges
  {"24h" (Duration/ofHours 24) "7d" (Duration/ofDays 7) "30d" (Duration/ofDays 30)})

(defn- utc
  [^Instant t]
  (.atOffset t ZoneOffset/UTC))

(defn- window
  [range]
  (let [to (.truncatedTo (Instant/now) ChronoUnit/MICROS)]
    [(.minus to ^Duration (ranges range)) to]))

(defn- definition-filter
  "Sqlvec keeping the rows of `column` of a definition id, a process definition key, or all."
  [column {:keys [definition-id definition-key]}]
  (let [by-id (when definition-id [(str column " = ?") definition-id])
        by-key (when definition-key
                 [(str column " IN (SELECT definition_id FROM wf.definitions"
                       " WHERE kind = 'process' AND model_key = ?)")
                  definition-key])]
    (if (and by-id by-key)
      (into [(str (first by-id) " AND " (first by-key))] (concat (rest by-id) (rest by-key)))
      (or by-id by-key ["1 = 1"]))))

(defn- millis
  "Whole milliseconds of a microsecond figure."
  [us]
  (Math/round (/ (double us) 1000.0)))

(defn- percentiles
  [{:keys [p50 p90 p95]}]
  (if p50
    {:p50 (millis p50) :p90 (millis p90) :p95 (millis p95)}
    {}))

(defn- definition
  [r]
  {:definition-id (:definition_id r)
   :definition-key (:model_key r)
   :version (:version r)
   :name (:name r)})

(defn run-percentiles
  "Durations in ms of the runs completed in the range, by definition and by day of their end."
  [{:keys [ds stmts]} {:keys [authz range] :as opts}]
  (let [[from to] (window range)
        params {:from (utc from) :to (utc to)
                :definition (definition-filter "r.definition_id" opts)
                :authz (restriction authz :process-instance false)}
        days (into {} (map (juxt (comp coerce/->instant :bucket) identity))
                   (sql/call stmts :run-percentile-trend ds params))]
    {:range range :from (str from) :to (str to)
     :items (->> (sql/call stmts :run-percentiles ds params)
                 (map (fn [r] (merge (definition r) {:count (:total r)} (percentiles r))))
                 (sort-by (juxt :definition-key :version (comp str :definition-id)))
                 vec)
     :trend (mapv (fn [t]
                    (let [r (days t)]
                      (merge {:time (str t) :count (:total r 0)} (percentiles r))))
                  (buckets :day from to))}))

(defn step-percentiles
  "Durations in ms of the steps of a definition completed in the range, the slowest first."
  [{:keys [ds stmts]} {:keys [authz range definition-id]}]
  (let [[from to] (window range)
        rows (sql/call stmts :step-percentiles ds
                       {:from (utc from) :to (utc to) :definition-id definition-id
                        :authz (restriction authz :execution false)})]
    {:range range :from (str from) :to (str to)
     :items (->> rows
                 (map (fn [r] (merge {:process-step-id (:process_step_id r)
                                      :name (:step_name r)
                                      :step-type (:step_type r)
                                      :count (:total r)}
                                     (percentiles r))))
                 (sort-by (juxt (comp - :p50) (comp - :p95) :process-step-id))
                 vec)}))

(defn step-heat
  "Per step of a definition: visits, incidents and median duration within the range, and the
   steps open now."
  [{:keys [ds stmts]} {:keys [authz range definition-id]}]
  (let [[from to] (window range)
        params {:from (utc from) :to (utc to) :definition-id definition-id}
        call (fn [statement entity open]
               (into {} (map (juxt :process_step_id identity))
                     (sql/call stmts statement ds
                               (assoc params :authz (restriction authz entity open)))))
        open (call :open-steps :execution true)
        closed (call :closed-step-heat :execution false)
        incidents (call :step-incidents :incident :any)]
    {:range range :from (str from) :to (str to)
     :items (mapv (fn [step]
                    (let [o (open step)
                          c (closed step)]
                      (cond-> {:process-step-id step
                               :visits (+ (:visits o 0) (:visits c 0))
                               :open (:open_now o 0)
                               :incidents (:total (incidents step) 0)}
                        (:p50 c) (assoc :median (millis (:p50 c))))))
                  (sort (distinct (remove nil? (concat (keys open) (keys closed) (keys incidents))))))}))

(defn backlog
  "Open runs, tasks, jobs and external tasks by age, by definition and process step. Ages are
   of creation (runs: start); each boundary is the oldest time of the younger bucket."
  [{:keys [ds stmts]} {:keys [authz] :as opts}]
  (let [now (.truncatedTo (Instant/now) ChronoUnit/MICROS)
        hour (.minus now (Duration/ofHours 1))
        day (.minus now (Duration/ofDays 1))
        week (.minus now (Duration/ofDays 7))
        rows (fn [statement kind column entity open extra]
               (->> (sql/call stmts statement ds
                              (merge {:hour (utc hour) :day (utc day) :week (utc week)
                                      :definition (definition-filter column opts)
                                      :authz (restriction authz entity open)}
                                     extra))
                    (map (fn [{:keys [under_1h under_24h under_7d total] :as r}]
                           (cond-> (merge {:kind kind} (definition r)
                                          {:process-step-id (:process_step_id r)
                                           :under-1h under_1h :from-1h under_24h :from-24h under_7d
                                           :over-7d (- total under_1h under_24h under_7d)
                                           :total total})
                             (= "job" kind) (assoc :job-kind (:kind r)))))
                    (sort-by (juxt :definition-key :version (comp str :definition-id)
                                   :process-step-id :job-kind))))]
    {:as-of (str now)
     :boundaries {:hour (str hour) :day (str day) :week (str week)}
     :items (vec (concat
                  (rows :backlog-runs "run" "r.definition_id" :process-instance true nil)
                  (rows :backlog-tasks "task" "t.definition_id" :task true nil)
                  (rows :backlog-jobs "job" "j.definition_id" :job true
                        {:kinds ["j.kind <> 'external'"]})
                  (rows :backlog-jobs "external-task" "j.definition_id" :external-task true
                        {:kinds ["j.kind = 'external'"]})))}))

(def max-evaluations 50000)

(def max-output-values 100)

(defn- ranked
  "[[k count] ...], the most frequent first."
  [counts]
  (sort-by (juxt (comp - val) (comp str key)) counts))

(defn- output-values
  "One entry per output, with its most frequent values; `other` counts the rest."
  [outputs]
  (->> (group-by #(or (get % "id") (get % "name")) outputs)
       (sort-by (comp str key))
       (mapv (fn [[_ xs]]
               (let [o (first xs)
                     counts (ranked (frequencies (map #(get % "value") xs)))]
                 (cond-> {:values (mapv (fn [[v n]]
                                          {:type (get v "type")
                                           :value (get v "value" (get v "raw"))
                                           :count n})
                                        (take max-output-values counts))
                          :other (reduce + 0 (map val (drop max-output-values counts)))}
                   (get o "id") (assoc :id (get o "id"))
                   (get o "name") (assoc :name (get o "name"))
                   (get o "label") (assoc :label (get o "label"))))))))

(defn decision-outcomes
  "Evaluations of one decision per day, and the hits per rule and output values of the newest
   max-evaluations of them."
  [{:keys [ds stmts]} {:keys [authz range definition-id]}]
  (let [[from to] (window range)
        params {:from (utc from) :to (utc to) :definition-id definition-id
                :authz (restriction authz :history-decision-instance false)}
        days (into {} (map (juxt (comp coerce/->instant :bucket) :total))
                   (sql/call stmts :decision-days ds params))
        total (reduce + 0 (vals days))
        rows (sql/call stmts :decision-evaluations ds (assoc params :limit max-evaluations))
        ;; erased events have no data
        outputs (mapv #(some-> (:data %) json/read-json (get "outputs")) rows)
        hits (frequencies (mapcat (fn [os] (distinct (keep #(get % "rule-id") os))) outputs))]
    {:range range :from (str from) :to (str to)
     :evaluations total
     :read (count rows)
     :truncated (< max-evaluations total)
     :days (mapv (fn [t] {:time (str t) :count (days t 0)}) (buckets :day from to))
     :rules (mapv (fn [[rule n]] {:rule-id rule :count n}) (ranked hits))
     :outputs (output-values (into [] cat outputs))}))

(defn job-throughput
  "Jobs completed and failed in each hour or day of the range, with the time from due to
   completion of those completed."
  [{:keys [ds kind stmts]} {:keys [authz range unit] :as opts}]
  (let [[from to] (window range)
        restricted (restriction authz :history-process-instance false)
        definition (definition-filter "r.definition_id" opts)
        join? (not= ["1 = 1"] restricted definition)
        rows (into {} (map (juxt (comp coerce/->instant :bucket) identity))
                   (sql/call stmts :job-statistics ds
                             {:unit (if (= :h2 kind) (.toUpperCase (name unit)) (name unit))
                              :from (utc from) :to (utc to)
                              :join [(if join? "1 = 1" "1 = 0")]
                              :definition definition
                              :authz restricted}))]
    {:range range :from (str from) :to (str to) :unit (name unit)
     :items (mapv (fn [t]
                    (let [{:keys [p50 p95] :as r} (rows t)]
                      (cond-> {:time (str t) :completed (:completed r 0) :failed (:failed r 0)}
                        p50 (assoc :p50 (millis p50) :p95 (millis p95)))))
                  (buckets unit from to))}))

(defn migration-preview
  "Suggested instructions from definition row source to target, the findings of the plan in
   force (`instructions`, else the suggested ones), and why each of `runs` could not be
   migrated by it. runs are [{:run-id :open?}]; open? is whether it is an open run of source
   that the caller may see."
  [{:keys [instances command]} {:keys [source target update-triggers? instructions runs]}]
  (let [model #(migrate/expand (instance/definition-model instances (:definition-id %)))
        text (fn [{:keys [model-key version definition-id]}]
               (id/definition-text model-key version definition-id))
        sm (model source)
        tm (model target)
        texts {:source (text source) :target (text target)}
        suggested (migrate/generate sm tm update-triggers? texts)
        plan (or (not-empty instructions) suggested)]
    {:source-definition-id (:definition-id source)
     :target-definition-id (:definition-id target)
     :instructions suggested
     :instruction-findings (filterv (comp seq :failures) (migrate/validate sm tm plan texts))
     :runs (mapv (fn [{:keys [run-id open?]}]
                   {:run-id run-id
                    :failures (or (when open?
                                    (command/migration-failures command run-id
                                                                (:definition-id target) plan))
                                  ["no open run of the source definition"])})
                 runs)}))
