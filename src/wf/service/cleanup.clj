;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.cleanup
  "History cleanup (DESIGN 6.7): deletes finished process trees and standalone decision
   evaluations whose removal time has passed, for the definitions that :history/ttl enforces, in
   that definition's mode. A tree with any open run is never touched. Each tree is one transaction,
   so a failure leaves the others done. Also the cleanable reports.

   Config (`service`): :history (wf.service.history service), :ttl the :history/ttl config,
   :clock (default Instant/now), :batch-size (default 100), :removal (wf.service.removal service;
   given where the service does the `clean` process's work itself, as on H2, and run after each
   cleanup)."
  (:require [wf.history.ttl :as ttl]
            [wf.id :as id]
            [wf.service.history :as history]
            [wf.service.removal :as removal]
            [wf.store.sql :as sql])
  (:import (java.time Instant OffsetDateTime ZoneOffset)
           (java.util UUID)))

(defn service
  "Service map; see the namespace doc."
  [cfg]
  (merge {:clock #(Instant/now) :batch-size 100 :job (atom nil)} cfg))

(defn- odt
  ^OffsetDateTime [^Instant t]
  (.atOffset t ZoneOffset/UTC))

(def ^:private epoch (odt Instant/EPOCH))

(defn- q
  [{:keys [history]} name params]
  (sql/call (:stmts (:store history)) name (:ds history) params))

(defn- pages
  "Lazily the rows of `statement`, paged by removal time and `id-key`."
  [svc statement now id-key]
  (let [size (:batch-size svc)]
    ((fn more [after-at after-id]
       (lazy-seq
        (let [rows (q svc statement {:now (odt now) :after-at after-at :after-id after-id :limit size})]
          (when (seq rows)
            (let [l (last rows)]
              (concat rows (when (= size (count rows))
                             (more (:removal_at l) (get l id-key)))))))))
     epoch (UUID. 0 0))))

(defn- enforced
  [svc row]
  (let [{:keys [enforce? mode]} (ttl/enforcement (:ttl svc) (:model_key row))]
    (when (and enforce? mode) mode)))

(defn remove!
  "Carries out the pending erasures and purges where this service does that itself (:removal);
   the result of wf.service.removal/run-once!, or nil."
  [svc]
  (when-let [r (:removal svc)] (removal/run-once! r)))

(defn clean!
  "Cleans up now; {:runs n :decisions n} of what was deleted."
  [svc]
  (let [now ((:clock svc))
        tally (volatile! {:runs 0 :decisions 0})]
    (doseq [root (pages svc :due-roots now :run_id)
            :let [mode (enforced svc root)]
            :when mode]
      (let [runs (q svc :tree-runs {:root-id (:run_id root)})]
        (when-not (some :open runs)
          (history/delete-expired! (:history svc) {:runs runs} mode)
          (vswap! tally update :runs + (count runs)))))
    (doseq [d (pages svc :due-decisions now :decision_id)
            :let [mode (enforced svc d)]
            :when mode]
      (history/delete-expired! (:history svc) {:decisions [d]} mode)
      (vswap! tally update :decisions inc))
    (remove! svc)
    @tally))

;;; Job and configuration (as Camunda's /history/cleanup)

(defn enabled?
  [svc]
  (ttl/enabled? (:ttl svc)))

(defn run-job!
  "POST /history/cleanup: cleans up at once, and remembers the job."
  [svc]
  (let [now ((:clock svc))]
    (when (enabled? svc) (clean! svc))
    (reset! (:job svc) {:id (str (id/uuid7)) :created now :due (or (ttl/next-start (:window (:ttl svc)) now) now)})))

(defn job
  [svc]
  @(:job svc))

(defn configuration
  "{:enabled? :window {:start :end} | nil}"
  [svc]
  {:enabled? (enabled? svc)
   :window (when-let [w (:window (:ttl svc))] (ttl/window-times w ((:clock svc))))})

(defn due?
  "Should the scheduler clean up at `now`?"
  [svc ^Instant now]
  (and (enabled? svc) (ttl/in-window? (:window (:ttl svc)) now)))

;;; Reports

(defn report
  "Rows {:definition-id :key :name :version :ttl :finished :cleanable} of definitions of `kind`
   (:process or :decision), in key and version order; for :batch, rows {:type :ttl :finished
   :cleanable} per batch type, in type order."
  [svc kind]
  (if (= kind :batch)
    (mapv (fn [r] {:type (:type r) :ttl nil :finished (long (:finished r))
                   :cleanable (long (or (:cleanable r) 0))})
          (q svc :batch-report {:now (odt ((:clock svc)))}))
    (mapv (fn [r]
            {:definition-id (id/definition-text (:model_key r) (:version r) (:definition_id r))
             :key (:model_key r) :name (:name r) :version (:version r)
             :ttl (ttl/days (:time_to_live r))
             :finished (long (:finished r)) :cleanable (long (:cleanable r))})
          (q svc (if (= kind :process) :process-report :decision-report) {:now (odt ((:clock svc)))}))))
