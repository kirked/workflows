;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.removal
  "The `clean` process (DESIGN 6.7): carries out the `removal` jobs that deletions in :erase and
   :purge mode leave (wf.store.removal). The only code that alters or deletes events; it needs the
   maintenance role. On H2 the service runs it itself (wf.service.cleanup).

   A job item is carried out once its :history/deleted event is sealed (when sealing is on) and the
   run, if it is one, has ended, so that live state stays rebuildable.
   Anything else waits for a later pass.
   :erase nulls `data` and `data_salt` of the covered events (the deletion records stay) and deletes
   the files the stream owns: all of them, or those the erased events refer to.
   :purge does that to the whole stream, writes a tombstone (wf.audit.tombstone) and deletes its
   events. When every stream of a past month is being purged, the tombstones are written and the
   month's partitions dropped instead (PostgreSQL), falling back to rows if the database refuses.
   Every step can be repeated, so a crash at any point is repaired by the next pass.

   A month that was archived (wf.service.archive) is not in the database any more: its items are
   applied to the detached tables and the export instead, which is replaced by a new signed
   revision; the purge's tombstone is written first, from the export's index.

   Config (`service`): :ds :kind; :archive config for wf.service.archive (:dir :ring, to rewrite
   exports; the state of months is read with :ds); :seals? wait for the seal that covers a deletion (default false);
   :clock :ids; :owner job lock owner; :batch-size jobs a pass (default 20); :lock-ms (default
   60000); :retry-ms wait before a waiting job is looked at again (default 5000)."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [wf.audit.tombstone :as tomb]
            [wf.codec :as codec]
            [wf.id :as id]
            [wf.schema.event :as ev]
            [wf.archive.export :as export]
            [wf.service.archive :as archive]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.store.dialect :as dialect]
            [wf.store.events :as events]
            [wf.store.removal :as store]
            [wf.store.seals :as seals]
            [wf.store.sql :as sql])
  (:import (java.time Instant LocalDate OffsetDateTime ZoneOffset)))

(defn service
  "Service map; see the namespace doc."
  [{:keys [kind] :as cfg}]
  (dialect/check-kind! kind)
  (let [svc (merge {:clock #(Instant/now) :ids id/uuid7 :seals? false :batch-size 20
                    :lock-ms 60000 :retry-ms 5000 :owner (str "clean-" (id/uuid7)) :notify! (fn [_])}
                   (dissoc cfg :archive)
                   {:store (events/store kind)})]
    (cond-> svc
      (not (dialect/single-node? kind))
      (assoc :archive (archive/service (merge {:ds (:ds svc) :kind kind :clock (:clock svc) :ids (:ids svc)}
                                              (:archive cfg)))))))

(defn- odt
  ^OffsetDateTime [^Instant t]
  (.atOffset t ZoneOffset/UTC))

(defn- q
  [svc db name params]
  (sql/call (:stmts (:store svc)) name db params))

;;; Erasing

(defn- referenced-files
  "Ids of the files that event texts refer to (a file value's :ref, an attachment's :file-id)."
  [rows]
  (into #{}
        (comp (mapcat #(re-seq #"\"(?:ref|file-id)\"\s*:\s*\"([0-9a-f-]{36})\"" (:data %)))
              (keep #(parse-uuid (second %))))
        rows))

(defn- erase!
  "Erases the covered events of an item and the files they own. Files are matched by owner as
   well as id, so a value that merely names someone else's file deletes nothing."
  [svc tx {:keys [stream-id period seqs]}]
  (let [p {:period period :stream-id stream-id}]
    (if (empty? seqs)
      (do (q svc tx :erase-stream-events p)
          (q svc tx :delete-stream-files p))
      (let [files (referenced-files (q svc tx :seq-data (assoc p :seqs seqs)))]
        (q svc tx :erase-seq-events (assoc p :seqs seqs))
        (when (seq files)
          (q svc tx :delete-owned-files (assoc p :file-ids (vec files))))))))

;;; Purging

(defn- write-tombstone!
  "Appends the tombstone of a stream unless it has one; false when the stream has no events and
   no tombstone. `from` gives the last event and the deletion event of a stream that is not in the
   database (an archived month)."
  ([svc tx item] (write-tombstone! svc tx item nil))
  ([svc tx {:keys [stream-id period seq]} from]
   (let [p {:period period :stream-id stream-id}
         last-event (if from (:last-event from) (q svc tx :stream-last p))]
     (cond
       (tomb/for-stream (:store svc) tx stream-id) true

       (nil? last-event) false

       :else
       (let [deletion (if from (:deletion from) (q svc tx :get-event (assoc p :seq seq)))
             d (when (:data deletion)
                 (codec/decode-data :history/deleted (:version deletion) (:data deletion) :json))
             now (definition/micros ((:clock svc)))
             data (cond-> {:target-stream-id stream-id
                           :target-kind (keyword (:stream_kind last-event))
                           :mode :purge
                           :through-seq (:seq last-event)
                           :last-hash (tomb/hex (:hash last-event))
                           :deleted-at (or (some-> (:at deletion) seals/->instant) now)
                           :deletion-op-id (or (:op_id deletion) ((:ids svc)))}
                    (:actor deletion) (assoc :deleted-by (:actor deletion))
                    (:reason d) (assoc :reason (:reason d)))]
         (definition/append! svc tx {:kind :tombstone :id (id/tombstone-id stream-id)
                                     :period deploy/base-period :root-id nil}
                             [(ev/decided :stream/purged data stream-id)]
                             {:now now :actor nil :op-id ((:ids svc))})
         true)))))

(defn- purge!
  [svc tx item]
  (when (write-tombstone! svc tx item)
    (q svc tx :delete-stream-files {:period (:period item) :stream-id (:stream-id item)})
    (q svc tx :delete-stream-events {:period (:period item) :stream-id (:stream-id item)})))

;;; One pass

(defn- parse-item
  [m]
  {:stream-id (parse-uuid (get m "stream-id"))
   :period (LocalDate/parse (get m "period"))
   :seqs (vec (get m "seqs"))
   :seq (get m "seq")
   :event-id (get m "event-id")
   :mode (keyword (get m "mode"))})

(defn- item->json
  [{:keys [stream-id period seqs seq event-id mode]}]
  {"stream-id" (str stream-id) "period" (str period) "seqs" seqs "seq" seq
   "event-id" event-id "mode" (name mode)})

(defn- ready?
  [svc sealed-through {:keys [stream-id event-id]}]
  (and (or (not (:seals? svc)) (<= (long event-id) (long sealed-through)))
       (zero? (long (:n (q svc (:ds svc) :open-run-count {:run-id stream-id}))))))

(defn- in-tx
  [svc f]
  (definition/run-tx svc (fn [tx] (f tx) {:events []})))

(defn- partition-eligible?
  "A past month (not the base period) whose every stream is in `streams`."
  [svc period streams]
  (let [month (.withDayOfMonth (LocalDate/ofInstant ((:clock svc)) ZoneOffset/UTC) 1)]
    (and (.isBefore ^LocalDate period month)
         (not= period deploy/base-period)
         (every? streams (map :stream_id (q svc (:ds svc) :period-streams {:period period}))))))

(defn- drop-months!
  "Drops whole months where possible; the set of items it finished."
  [svc purges]
  (into #{}
        (mapcat
         (fn [[period items]]
           (let [streams (into #{} (map :stream-id) items)]
             (when (and (not (dialect/single-node? (:kind svc)))
                        (partition-eligible? svc period streams))
               (try
                 (doseq [batch (partition-all 100 items)]
                   (in-tx svc (fn [tx] (doseq [i batch] (write-tombstone! svc tx i)))))
                 (when (store/drop-period! (:store svc) (:ds svc) period)
                   items)
                 (catch Exception e
                   (mu/log ::partition-drop-refused :mulog/level :warn :period (str period)
                           :message (ex-message e))
                   nil))))))
        (group-by :period purges)))

(defn- from-export
  "The last event and deletion event of a purged stream as the database would give them."
  [{:keys [heads events]} {:keys [stream-id seq]}]
  (let [{:keys [kind last-seq last-hash]} (get heads stream-id)
        r (get events [stream-id seq])]
    {:last-event (when kind {:seq last-seq :hash (.parseHex (java.util.HexFormat/of) ^String last-hash)
                             :stream_kind kind})
     :deletion (when r {:data (r "data") :version (parse-long (r "version"))
                        :at (Instant/parse (-> (r "at") (str/replace-first " " "T") (str/replace #"\+00$" "Z")))
                        :op_id (parse-uuid (r "op_id")) :actor (r "actor")})}))

(defn- carry-out-archived!
  "Items of a month that is archived: a tombstone for each purge, then the export's rewrite."
  [svc period items]
  (try
    (let [asvc (:archive svc)
          purges (filter #(= :purge (:mode %)) items)
          found (archive/stream-heads asvc period (into #{} (map :stream-id) purges)
                                      (map (juxt :stream-id :seq) purges))]
      (in-tx svc (fn [tx] (doseq [i purges] (write-tombstone! svc tx i (from-export found i)))))
      (archive/rewrite-export! asvc period items)
      {})
    (catch Exception e
      (mu/log ::removal-failed :mulog/level :error :period period :exception e)
      (zipmap items (repeat (ex-message e))))))

(defn- carry-out!
  "Carries out ready items; {item error-text} of those that failed."
  [svc all-ready]
  (let [archived (when (:archive svc)
                   (into {} (keep (fn [p] (when (archive/archived? (:archive svc) (export/ym p)) [p true])))
                         (into #{} (map :period) all-ready)))
        {in-export true ready false} (group-by #(boolean (get archived (:period %))) all-ready)
        failed-export (reduce (fn [m [period items]]
                                (merge m (carry-out-archived! svc (export/ym period) items)))
                              {} (group-by :period in-export))
        purges (filter #(= :purge (:mode %)) ready)
        dropped (if (seq purges) (drop-months! svc purges) #{})]
    (reduce (fn [failed item]
              (if (dropped item)
                failed
                (try (in-tx svc (fn [tx]
                                  (if (= :purge (:mode item)) (purge! svc tx item) (erase! svc tx item))))
                     failed
                     (catch Exception e
                       (mu/log ::removal-failed :mulog/level :error :stream-id (str (:stream-id item))
                               :exception e)
                       (assoc failed item (ex-message e))))))
            failed-export ready)))

(defn- claim!
  [svc now]
  (let [until (odt (.plusMillis ^Instant now (long (:lock-ms svc))))
        now (odt now)]
    (into []
          (comp (filter #(pos? (long (q svc (:ds svc) :lock-removal-job
                                        {:job-id (:job_id %) :owner (:owner svc) :until until :now now}))))
                (map (fn [{:keys [job_id payload]}]
                       {:job-id job_id
                        :items (mapv parse-item (get (json/read-json payload) "items"))})))
          (q svc (:ds svc) :removal-jobs {:now now :limit (:batch-size svc)}))))

(defn- finish-job!
  [svc ^Instant now {:keys [job-id items]} remaining error]
  (if (empty? remaining)
    (q svc (:ds svc) :delete-removal-job {:job-id job-id})
    (do (when (not= (count items) (count remaining))
          (q svc (:ds svc) :set-job-payload
             {:job-id job-id :payload (json/write-json-str {"items" (mapv item->json remaining)})}))
        (q svc (:ds svc) :release-removal-job
           {:job-id job-id :until (odt (.plusMillis now (long (:retry-ms svc)))) :error error}))))

(defn run-once!
  "One pass over the removal jobs that are due: {:jobs n :done n :waiting n :failed n}."
  [svc]
  (let [now ((:clock svc))
        jobs (claim! svc now)
        sealed-through (if (:seals? svc)
                         (or (:last_event_id (seals/last-seal (:store svc) (:ds svc))) 0)
                         0)
        items (for [j jobs, i (:items j)] (assoc i :job (:job-id j)))
        {ready true waiting false} (group-by #(boolean (ready? svc sealed-through %)) items)
        failed (if (seq ready) (carry-out! svc ready) {})
        pending (into (set waiting) (keys failed))]
    (doseq [{:keys [job-id items] :as j} jobs]
      (finish-job! svc now j
                   (filterv #(pending (assoc % :job job-id)) items)
                   (some (fn [[i e]] (when (= job-id (:job i)) e)) failed)))
    {:jobs (count jobs) :done (- (count ready) (count failed))
     :waiting (count waiting) :failed (count failed)}))

(defn pending
  "Number of removal jobs not yet done."
  [svc]
  (store/pending (:store svc) (:ds svc)))
