;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.archive
  "Archiving of a month of history (DESIGN 6.6), PostgreSQL only.

   `archive!` checks that every root run of the month has ended (`:move-open?` moves the open ones
   to the current month first), that nothing waits to be erased in it and that its events are
   sealed and verify; detaches the ten partitions with DETACH PARTITION CONCURRENTLY; exports them
   to <dir>/<yyyy-mm>/ (wf.archive.export), reading the detached tables, which nothing can change
   any more; checks the export in full and appends :period/archived to the month's archive stream.
   An interrupted run is finished by running it again.
   `drop!` re-reads and verifies the export, then drops the detached tables (:period/dropped).
   `restore!` attaches the detached tables, or loads them from the export first if they are gone,
   verifies the month and deletes the export (:period/restored), since the database is then the one
   copy and an export left behind would keep what a later erasure removes.
   `rewrite-export!` is what `clean` calls for an archived month with erasures still to be carried
   out: it applies them to the detached tables and the export (:period/export-rewritten).
   `removal-ok` and `verify-deps` let `verify` accept streams that live only in an export.

   Archive state of a month is the last of :period/archived, -dropped and -restored in its archive
   stream (a stream of kind :archive in the base period, id wf.id/period-id).

   Config (`service`): :ds a connection of the role that owns the tables (see wf.store.archive),
   :kind, :dir export directory, :ring key ring (signing, to export), :clock, :ids, :cache-ms (how
   long `verify` may reuse what it read of the exports; default 30000)."
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.archive.export :as export]
            [wf.audit.tombstone :as tomb]
            [wf.audit.verify :as verify]
            [wf.id :as id]
            [wf.schema.event :as ev]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.store.dialect :as dialect]
            [wf.store.events :as events]
            [wf.store.archive :as store])
  (:import (java.time Instant LocalDate ZoneOffset)
           (java.util HexFormat)))

(defn service
  "Service map; see the namespace doc."
  [{:keys [kind] :as cfg}]
  (dialect/check-kind! kind)
  (merge {:clock #(Instant/now) :ids id/uuid7 :notify! (fn [_]) :cache (atom {})}
         cfg
         {:store (events/store kind)}))

(defn- fail!
  [type msg & kvs]
  (throw (ex-info msg (apply hash-map :type type kvs))))

(defn- require-postgres!
  [{:keys [kind]}]
  (when (dialect/single-node? kind)
    (fail! :archive/unsupported "archive is available only on PostgreSQL; H2 has no partitions to detach")))

(defn- require-dir!
  [{:keys [dir]}]
  (when (str/blank? dir)
    (fail! :archive/no-dir "No export directory configured (:archive :dir, WF_ARCHIVE_DIR)")))

(defn- errors
  [findings]
  (filterv #(= :error (:severity %)) findings))

(defn- findings-message
  [what findings]
  (str what ": " (str/join "; " (map #(pr-str (dissoc % :severity)) (take 5 findings)))
       (when (> (count findings) 5) (str " (and " (- (count findings) 5) " more)"))))

;;; State

(defn state
  "{:state :archived|:dropped|:restored|nil :manifest-hash h :revision n} of a month (`yyyy-mm`)."
  [{:keys [store ds]} period]
  (reduce (fn [st {:keys [type data]}]
            (case type
              :period/archived (assoc st :state :archived :manifest-hash (:manifest-hash data) :revision 1)
              :period/export-rewritten (assoc st :manifest-hash (:manifest-hash data) :revision (:revision data))
              :period/dropped (assoc st :state :dropped)
              :period/restored (assoc st :state :restored :manifest-hash nil)
              st))
          {:state nil}
          (events/stream-events store ds deploy/base-period (id/period-id period))))

(defn states
  "{period state} for every month that has an archive stream."
  [{:keys [ds] :as svc}]
  (into (sorted-map)
        (for [r (jdbc/execute! ds ["SELECT DISTINCT stream_id FROM wf.events WHERE stream_kind = 'archive'"]
                               {:builder-fn rs/as-unqualified-lower-maps})
              :let [first-event (first (events/stream-events (:store svc) ds deploy/base-period (:stream_id r)))
                    period (get-in first-event [:data :period])]
              :when period]
          [period (state svc period)])))

(defn- record!
  "Appends one event to the month's archive stream."
  [svc period type data]
  (definition/run-tx
    svc
    (fn [tx]
      (let [now (definition/micros ((:clock svc)))
            stored (definition/append! svc tx {:kind :archive :id (id/period-id period)
                                               :period deploy/base-period :root-id nil}
                                       [(ev/decided type (assoc data :period period))]
                                       {:now now :actor nil :op-id ((:ids svc))})]
        {:events stored}))))

;;; Checks

(defn- verify-deps
  [svc]
  {:ds (:ds svc) :kind (:kind svc) :ring (:ring svc)})

(defn- first-of-month
  ^LocalDate [svc]
  (.withDayOfMonth (LocalDate/ofInstant ((:clock svc)) ZoneOffset/UTC) 1))

(defn- check-period!
  [svc ^LocalDate p]
  (when (or (not (.isBefore p (first-of-month svc))) (not (.isAfter p deploy/base-period)))
    (fail! :archive/bad-period (str "Only past months can be archived, not " (export/ym p)))))

(defn- check-export!
  [svc period expected]
  (let [r (export/check-full svc period expected)]
    (when-not (:ok r)
      (fail! :archive/export-invalid (findings-message (str "Export of " period " does not verify") (errors (:findings r)))
             :findings (:findings r)))
    r))

;;; Archive

(defn- move-open!
  "Moves what is open in `p` to the current month; the number of trees moved."
  [svc ^LocalDate p {:keys [runs tasks]}]
  (let [to (first-of-month svc)]
    (+ (count (filter #(store/move-run-tree! (:ds svc) % p to) runs))
       (count (filter #(store/move-task! (:ds svc) % p to) tasks)))))

(defn- before-detach!
  [svc ^LocalDate p {:keys [move-open? allow-pending?]}]
  (let [ps (export/ym p)
        open (store/open-roots (:ds svc) p)]
    (when (or (seq (:runs open)) (seq (:tasks open)))
      (if move-open?
        (mu/log ::open-moved :period ps :trees (move-open! svc p open))
        (fail! :archive/open-runs
               (str (count (:runs open)) " run(s) and " (count (:tasks open)) " task(s) of " ps
                    " are still open; end them or use --move-open: "
                    (str/join ", " (take 10 (concat (:runs open) (:tasks open)))))
               :open open)))
    (when-not allow-pending?
      (when-let [items (seq (store/pending-removal (:ds svc) p))]
        (fail! :archive/pending-removal
               (str (count items) " deletion(s) in " ps " still wait to be carried out; run `clean` first"))))
    (let [hi (store/period-max-event (:ds svc) p)]
      (when (and hi (> (long hi) (long (store/last-sealed-event (:ds svc)))))
        (fail! :archive/unsealed (str "Events of " ps " are not all sealed yet; wait for the sealer"))))
    (let [r (verify/verify (assoc (verify-deps svc) :removal-ok? (tomb/removal-ok (:kind svc) (:ds svc)))
                           {:period p :anchor? false})]
      (when-not (:ok r)
        (fail! :archive/verify-failed (findings-message (str "Verification of " ps " failed") (errors (:findings r)))
               :findings (:findings r))))))

(defn archive!
  "Archives month `period` (`yyyy-mm`): see the namespace doc. opts: :move-open?, :allow-pending?
   (leave erasures that wait to `clean`, which then rewrites the export). Returns
   {:period :events :streams :manifest-hash}."
  [svc {:keys [period] :as opts}]
  (require-postgres! svc)
  (require-dir! svc)
  (let [p (export/month period)
        st (state svc period)]
    (check-period! svc p)
    (when (#{:archived :dropped} (:state st))
      (fail! :archive/already (str period " is already archived")))
    (let [parts (store/partitions (:ds svc) p)]
      (when (empty? parts)
        (fail! :archive/no-partitions (str "No partitions exist for " period)))
      (when (some :attached? (vals parts))
        (before-detach! svc p opts))
      (when-not (= (set export/table-names) (set (keys parts)))
        (fail! :archive/no-partitions (str "Some partitions of " period " are missing: "
                                           (str/join ", " (remove parts export/table-names)))))
      (doseq [t export/table-names
              :let [part (get parts t)]
              :when (:attached? part)]
        (store/detach! (:ds svc) t p part))
      (let [m (export/export! svc p {:revision 1})
            r (check-export! svc period (:manifest-hash m))]
        (record! svc period :period/archived
                 {:manifest-hash (:manifest-hash m)
                  :events (long (get-in m ["events" "count"] 0))
                  :streams (long (get-in m ["events" "streams"] 0))
                  :first-seal (long (or (get-in m ["seals" "first"]) 0))
                  :last-seal (long (or (get-in m ["seals" "last"]) 0))})
        {:period period :events (:events r) :streams (:streams r) :manifest-hash (:manifest-hash m)}))))

;;; Drop and restore

(defn drop!
  "Drops the detached tables of an archived month after verifying its export."
  [svc {:keys [period]}]
  (require-postgres! svc)
  (require-dir! svc)
  (let [st (state svc period)
        p (export/month period)]
    (case (:state st)
      :archived nil
      :dropped (fail! :archive/already (str period " is already dropped"))
      (fail! :archive/not-archived (str period " is not archived")))
    (check-export! svc period (:manifest-hash st))
    (doseq [t export/table-names] (store/drop-table! (:ds svc) t p))
    (record! svc period :period/dropped {})
    {:period period}))

(defn restore!
  "Brings an archived month back; see the namespace doc."
  [svc {:keys [period]}]
  (require-postgres! svc)
  (require-dir! svc)
  (let [st (state svc period)
        p (export/month period)]
    (when-not (#{:archived :dropped} (:state st))
      (fail! :archive/not-archived (str period " is not archived")))
    (check-export! svc period (:manifest-hash st))
    (let [parts (store/partitions (:ds svc) p)
          intact? (and (= :archived (:state st))
                       (= (set export/table-names) (set (keys parts)))
                       (not-any? :attached? (vals parts)))]
      (when-not intact?
        (export/load! svc p store/parent-of))
      (doseq [t export/table-names] (store/attach! (:ds svc) t p))
      (let [r (verify/verify (assoc (verify-deps svc) :removal-ok? (tomb/removal-ok (:kind svc) (:ds svc)))
                             {:period p :anchor? false})]
        (when-not (:ok r)
          (doseq [t export/table-names] (store/detach! (:ds svc) t p {}))
          (fail! :archive/verify-failed
                 (findings-message (str "Restored " period " does not verify; detached again") (errors (:findings r)))
                 :findings (:findings r))))
      (record! svc period :period/restored {})
      (export/remove! (:dir svc) period)
      {:period period :loaded? (not intact?)})))

;;; Erasure in an archived month

(defn archived?
  "Does the month live only as detached tables and an export?"
  [svc period]
  (boolean (#{:archived :dropped} (:state (state svc period)))))

(defn stream-heads
  "For streams of an archived month: {stream-id {:kind :last-seq :last-hash}} from its export, and
   the rows of the events at `pairs` ([stream-id seq]) as {pair row}."
  [svc period stream-ids pairs]
  (require-dir! svc)
  (let [idx (export/index (:dir svc) period)]
    {:heads (select-keys idx stream-ids)
     :events (export/find-events (:dir svc) period pairs)}))

(defn rewrite-export!
  "Carries out erasures in an archived month: items {:stream-id :seqs :mode} are applied to the
   detached tables, if still there, and the export is replaced by a new signed revision."
  [svc period items]
  (require-dir! svc)
  (let [p (export/month period)
        erase (reduce (fn [m {:keys [stream-id seqs mode]}]
                        (if (= :purge mode)
                          m
                          (update m stream-id
                                  (fn [cur] (cond (or (= :all cur) (empty? seqs)) :all
                                                  :else (into (or cur #{}) seqs))))))
                      {} items)
        purge (into #{} (comp (filter #(= :purge (:mode %))) (map :stream-id)) items)]
    (doseq [i items] (store/erase-in-detached! (:ds svc) p i))
    (let [r (export/rewrite! svc period {:erase (apply dissoc erase purge) :purge purge})]
      (record! svc period :period/export-rewritten
               {:manifest-hash (:manifest-hash r) :revision (:revision r)
                :streams-purged (count purge) :streams-erased (count (apply dissoc erase purge))})
      r)))

;;; Verification support

(defn- cached
  [svc k f]
  (let [now (System/currentTimeMillis)
        c (get @(:cache svc) k)]
    (if (and c (< (- now (:at c)) (long (:cache-ms svc 30000))))
      (:v c)
      (let [v (f)] (swap! (:cache svc) assoc k {:at now :v v}) v))))

(defn- archived-states
  [svc]
  (into {} (filter (fn [[_ st]] (#{:archived :dropped} (:state st)))) (states svc)))

(defn- hex
  ^String [^bytes bs]
  (.formatHex (HexFormat/of) bs))

(defn removal-ok
  "A verify :removal-ok? function: a tombstone, or an export that lists the stream with a head at
   or beyond the sealed one (and the same hash at that seq), covers a stream missing from the log."
  [svc]
  (let [tomb-ok (tomb/removal-ok (:kind svc) (:ds svc))
        indexes (fn []
                  (cached svc :indexes
                          #(into {}
                                 (for [[period st] (archived-states svc)
                                       :let [r (export/check-files svc period (:manifest-hash st))]
                                       :when (empty? (errors (:findings r)))
                                       [sid e] (export/index (:dir svc) period)]
                                   [sid e]))))]
    (fn [stream-id sq h]
      (or (tomb-ok stream-id sq h)
          (when-let [e (get (indexes) stream-id)]
            (and (>= (long (:last-seq e)) (long sq))
                 (or (> (long (:last-seq e)) (long sq))
                     (and h (= (hex h) (:last-hash e))))))))))

(defn extra-findings
  "What verify adds: the light check of every archived month's export."
  [svc]
  (vec (for [[period st] (archived-states svc)
             f (:findings (export/check-files svc period (:manifest-hash st)))]
         f)))

(defn verify-opts
  "Entries for the deps of wf.audit.verify/verify when an export directory is configured."
  [svc]
  {:removal-ok? (removal-ok svc)
   :extra-findings #(extra-findings svc)})

(defn list-periods
  "[{:period :state :manifest-hash :revision}] of every archived month."
  [svc]
  (mapv (fn [[period st]] (assoc st :period period)) (states svc)))
