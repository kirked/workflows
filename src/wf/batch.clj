;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.batch
  "Batches (DESIGN 8.5): a batch is a stream of its own. Creating one stores its items in the
   :batch/created event and a seed job; the seed job cuts the items into execution jobs and adds
   a monitor job; each execution job runs its items in one transaction; the monitor ends the
   batch once no job is left. All state changes are events on the batch stream, so the batch
   rows and jobs are derived and rebuild exactly. Jobs of a batch have no run or definition; their
   job definitions (seed, monitor, and one of the batch type) are derived from the batch id."
  (:require [charred.api :as c]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.job-definition :as jobdef]
            [wf.projection.row :as row]
            [wf.schema.event :as ev]
            [wf.store.events :as events]
            [wf.store.notify :as notify])
  (:import (java.time Instant)
           (java.time.temporal ChronoUnit)
           (java.util UUID)))

(def default-jobs-per-seed 100)
(def default-items-per-job 1)
(def default-poll-ms 30000)

(defn job-definition-id
  "Of a batch's \"seed\", \"monitor\" or \"batch\" (the type's own) job definition."
  ^UUID [batch-id role]
  (jobdef/id batch-id "batch" role))

(defn- kebab-one
  [db sql params]
  (jdbc/execute-one! db (into [sql] params) {:builder-fn rs/as-unqualified-kebab-maps}))

(defn info
  "The batch row (kebab keys), or nil. :period is a LocalDate."
  [db batch-id]
  (some-> (kebab-one db "SELECT * FROM wf.batches WHERE batch_id = ?" [batch-id])
          (update :period events/->date)))

(defn append!
  "Chains `decided` onto a batch stream and projects it, within `tx`. `period` is that of the
   stream. Returns the stored events."
  [{:keys [store kind project!]} tx batch-id period decided {:keys [now actor op-id]}]
  (when (seq decided)
    (let [prior (events/stream-events store tx period batch-id)
          stored (loop [[d & more] decided
                        prev (peek prior)
                        out []]
                   (if-not d
                     out
                     (let [e (chain/chain-event
                              (:hash prev)
                              (assoc d :stream/kind :batch :stream/id batch-id
                                     :seq (inc (or (:seq prev) 0)) :op-id op-id :actor actor
                                     :at now :recorded-at now :tenant-id nil :root-id nil))
                           e (events/insert-event! store tx period e)]
                       (recur more e (conj out e)))))]
      (project! tx {:run-id nil :root-id nil :events stored})
      (notify/in-tx! kind tx stored)
      stored)))

(defn create!
  "Starts a batch of `type` over `items` (strings) with a JSON-text `config`, within `tx`.
   Returns {:batch-id :events}."
  [{:keys [ids clock] :as command} tx {:keys [type config items jobs-per-seed items-per-job actor]
                                       :or {jobs-per-seed default-jobs-per-seed
                                            items-per-job default-items-per-job}}]
  (let [batch-id (ids)
        now (.truncatedTo ^Instant (clock) ChronoUnit/MICROS)
        total (quot (+ (count items) (dec items-per-job)) items-per-job)
        stored (append! command tx batch-id (row/month-start now)
                        [(ev/decided :batch/created
                                     {:type type :config config :items (vec items) :total-jobs total
                                      :jobs-per-seed jobs-per-seed :items-per-job items-per-job
                                      :seed-job-id (ids)}
                                     batch-id)]
                        {:now now :actor actor :op-id (ids)})]
    {:batch-id batch-id :events stored}))

(defn items
  "Every item of the batch, from its :batch/created event."
  [{:keys [store]} tx {:keys [batch-id period]}]
  (:items (:data (first (events/stream-events store tx period batch-id)))))

(defn role
  "Of a job's payload text: \"seed\", \"execute\" or \"monitor\"."
  [payload]
  (some-> payload c/read-json (get "role")))

(defn job-items
  "Item ids of an execution job's payload text."
  [payload]
  (some-> payload c/read-json (get "items")))

(defn seed
  "Events of one run of the seed job `seed-job-id`: the next execution jobs, and the monitor job
   once all are cut."
  [{:keys [ids] :as command} tx {:keys [batch-id total-jobs created-jobs jobs-per-seed items-per-job]
                                 :as b} seed-job-id]
  (let [all (items command tx b)
        n (min jobs-per-seed (- total-jobs created-jobs))
        jobs (vec (for [i (range n)
                        :let [from (* items-per-job (+ created-jobs i))]]
                    {:job-id (ids) :items (vec (take items-per-job (drop from all)))}))
        created (+ created-jobs n)]
    [(ev/decided :batch/seeded
                 (cond-> {:seed-job-id seed-job-id :created-jobs created :jobs jobs}
                   (>= created total-jobs) (assoc :monitor-job-id (ids)))
                 batch-id)]))

(defn monitor
  "Events of one run of monitor job `job-id`: the end of the batch when no job is left, else a
   new monitor job due after the poll time."
  [{:keys [ids batch-poll-ms]} tx {:keys [batch-id total-jobs created-jobs]} job-id ^Instant now]
  (let [left (:n (kebab-one tx "SELECT COUNT(*) AS n FROM wf.jobs WHERE batch_id = ? AND job_id <> ?"
                            [batch-id job-id]))]
    (if (and (zero? left) (= total-jobs created-jobs))
      [(ev/decided :batch/ended {:job-id job-id} batch-id)]
      [(ev/decided :batch/monitored
                   {:job-id job-id :next-job-id (ids)
                    :due (.plusMillis now (long (or batch-poll-ms default-poll-ms)))}
                   batch-id)])))

(defn executed
  [batch-id job-id n]
  (ev/decided :batch/executed {:job-id job-id :count n} batch-id))

(defn failure
  "Events recording a failure of job `j`: fewer retries, and an incident once none is left."
  [{:keys [ids]} {:keys [job-id retries]} _batch-id message details open-incidents?]
  (let [left (max 0 (dec (or retries 3)))]
    (cond-> [(ev/decided :job/failed {:job-id job-id :retries left :message message :details details}
                         job-id)]
      (and (zero? left) (not open-incidents?))
      (conj (ev/decided :incident/raised
                        {:incident-id (ids) :kind :failed-job :job-id job-id :message message}
                        job-id)))))

(defn suspension
  [batch-id suspended?]
  (ev/decided :batch/suspension-set {:suspended (boolean suspended?)} batch-id))

(defn removal
  "Deletion of a batch; `history-only?` when it is its history that was deleted."
  [batch-id cascade? & [history-only?]]
  (ev/decided :batch/deleted (cond-> {:cascade (boolean cascade?)}
                               history-only? (assoc :history-only true))
              batch-id))
