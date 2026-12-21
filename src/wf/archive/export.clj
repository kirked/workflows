;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.archive.export
  "Exports of one period (DESIGN 6.6), written and read without the service.

   Layout of <dir>/<yyyy-mm>/ (format 1):
     <table>.csv.gz   the ten partitioned tables, as COPY (FORMAT csv, HEADER) writes them, in UTC;
                      events by stream and seq, the others by id
     seals.csv.gz     the seals from the one covering the lowest event id to the one covering the
                      highest, so that they chain
     streams.csv.gz   stream_id, stream_kind, last_seq, last_hash: the head of every stream
     manifest.json    format, period, revision, files {name {rows bytes sha256}}, events, seals,
                      after-seal (the last seal when signed; limits an expired key's reach)
     manifest.sig     {key-id, signature}: Ed25519 over the SHA-256 of manifest.json
   The manifest hash (SHA-256 of manifest.json, hex) is what the log records in :period/archived
   and :period/export-rewritten, so an old or foreign export is noticed. A rewrite replaces the
   whole directory.

   Rows are read back as strings keyed by column name. This namespace needs no database except to
   `export!` (a connection that can read the partition tables) and to `load!`."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.archive.csv :as csv]
            [wf.audit.chain :as chain]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.audit.verify :as verify]
            [wf.codec :as codec])
  (:import (java.io BufferedWriter File InputStream InputStreamReader OutputStream OutputStreamWriter)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.time Instant LocalDate OffsetDateTime YearMonth)
           (java.util HexFormat UUID)
           (java.util.zip GZIPInputStream GZIPOutputStream)
           (org.postgresql PGConnection)))

(set! *warn-on-reflection* true)

(def format-version 1)

(def tables
  "The partitioned tables, and the order their rows are exported in."
  [["events" "stream_id, seq"] ["files" "file_id"] ["runs" "run_id"] ["steps" "step_id"]
   ["variables" "variable_id"] ["tasks" "task_id"] ["participants" "participant_id"]
   ["incidents" "incident_id"] ["notes" "note_id"] ["decisions" "decision_id"]])

(def table-names (mapv first tables))

(defn ym
  ^String [^LocalDate p]
  (str (YearMonth/from p)))

(defn month
  ^LocalDate [^String s]
  (.atDay (YearMonth/parse s) 1))

(defn suffix
  ^String [^LocalDate p]
  (str/replace (ym p) "-" "_"))

(defn table-of
  "Qualified name of the period's partition of `t`, attached or not."
  ^String [t ^LocalDate p]
  (str "wf_part." t "_" (suffix p)))

(defn- hex
  ^String [^bytes bs]
  (.formatHex (HexFormat/of) bs))

(defn- sha-hex
  [^bytes bs]
  (hex (chain/sha256 bs)))

(defn export-dir
  ^File [dir ^String period]
  (io/file dir period))

;;; Writing

(defn- file-info
  [^File f rows]
  {"rows" rows "bytes" (.length f) "sha256" (hex (chain/sha256 (Files/readAllBytes (.toPath f))))})

(defn- pg
  ^PGConnection [tx]
  (.unwrap ^java.sql.Connection tx PGConnection))

(defn- copy-file!
  "COPY of `select` into <dir>/<name>.csv.gz."
  ^File [^PGConnection pg ^File dir name select]
  (let [f (io/file dir (str name ".csv.gz"))]
    (with-open [raw (io/output-stream f)
                gz (GZIPOutputStream. raw 65536)
                w (BufferedWriter. (OutputStreamWriter. gz StandardCharsets/UTF_8) 65536)]
      (.copyOut (.getCopyAPI pg) (str "COPY (" select ") TO STDOUT WITH (FORMAT csv, HEADER true)") w))
    f))

(defn- count-of
  [tx sql & params]
  (let [r (jdbc/execute-one! tx (into [sql] params))] (first (vals r))))

(defn- write-signed!
  "Writes manifest.json and manifest.sig into `dir`; returns the manifest hash."
  [ring ^File dir manifest]
  (let [bs (.getBytes ^String (json/write-json-str manifest) StandardCharsets/UTF_8)
        [key-id sig] (keys/sign ring bs)]
    (with-open [o (io/output-stream (io/file dir "manifest.json"))] (.write o bs))
    (spit (io/file dir "manifest.sig")
          (json/write-json-str (array-map "key-id" key-id "signature" (hex sig))))
    (sha-hex bs)))

(defn- swap-in!
  "Replaces <dir>/<period> by `tmp`."
  [^File tmp ^File target]
  (let [old (io/file (.getParentFile target) (str (.getName target) ".old"))]
    (when (.exists old) (run! #(io/delete-file % true) (reverse (file-seq old))))
    (when (.exists target) (Files/move (.toPath target) (.toPath old) (make-array StandardCopyOption 0)))
    (Files/move (.toPath tmp) (.toPath target) (make-array StandardCopyOption 0))
    (when (.exists old) (run! #(io/delete-file % true) (reverse (file-seq old))))))

(defn export!
  "Exports period `p` (a LocalDate, first of the month) from its partition tables. deps: :ds (a
   connection that may read them) :dir :ring (signing) :clock. Returns the manifest with
   :manifest-hash. Throws when an event of the period is not covered by a seal."
  [{:keys [ds dir ring clock]} ^LocalDate p {:keys [revision] :or {revision 1}}]
  (let [period (ym p)
        target (export-dir dir period)
        tmp (io/file dir (str period ".tmp"))]
    (when (.exists tmp) (run! #(io/delete-file % true) (reverse (file-seq tmp))))
    (.mkdirs tmp)
    (jdbc/with-transaction [tx ds {:read-only true :isolation :repeatable-read}]
      (let [pg (pg tx)
            ev (table-of "events" p)]
        (doseq [s ["SET LOCAL TimeZone = 'UTC'" "SET LOCAL DateStyle = 'ISO, MDY'"
                   "SET LOCAL bytea_output = 'hex'" "SET LOCAL extra_float_digits = 3"]]
          (jdbc/execute! tx [s]))
        (let [files (into (array-map)
                          (for [[t order] tables
                                :let [tbl (table-of t p)
                                      f (copy-file! pg tmp t (str "SELECT * FROM " tbl " ORDER BY " order))]]
                            [(.getName f) (file-info f (count-of tx (str "SELECT count(*) FROM " tbl)))]))
              {:keys [n streams lo hi]}
              (jdbc/execute-one! tx [(str "SELECT count(*) AS n, count(DISTINCT stream_id) AS streams,"
                                          " min(event_id) AS lo, max(event_id) AS hi FROM " ev)]
                                 {:builder-fn rs/as-unqualified-lower-maps})
              seal-first (when lo (count-of tx "SELECT min(seal_id) FROM wf.seals WHERE last_event_id >= ?" lo))
              seal-last (when hi (count-of tx "SELECT min(seal_id) FROM wf.seals WHERE last_event_id >= ?" hi))
              _ (when (and lo (not (and seal-first seal-last)))
                  (throw (ex-info (str "Events of " period " are not all sealed yet; wait for the sealer")
                                  {:period period})))
              seals-f (copy-file! pg tmp "seals"
                                  (if lo
                                    (str "SELECT * FROM wf.seals WHERE seal_id BETWEEN " seal-first " AND " seal-last
                                         " ORDER BY seal_id")
                                    "SELECT * FROM wf.seals WHERE false"))
              index-f (copy-file! pg tmp "streams"
                                  (str "SELECT DISTINCT ON (stream_id) stream_id, stream_kind, seq AS last_seq,"
                                       " encode(hash, 'hex') AS last_hash FROM " ev
                                       " ORDER BY stream_id, seq DESC"))
              after-seal (or (count-of tx "SELECT max(seal_id) FROM wf.seals") 0)
              files (assoc files
                           (.getName seals-f) (file-info seals-f (if lo (inc (- (long seal-last) (long seal-first))) 0))
                           (.getName index-f) (file-info index-f streams))
              manifest (array-map "format" format-version "period" period "revision" revision
                                  "created-at" (str (.truncatedTo ^Instant (clock) java.time.temporal.ChronoUnit/SECONDS))
                                  "files" files
                                  "events" (array-map "count" n "streams" streams "min-event-id" lo "max-event-id" hi)
                                  "seals" (array-map "first" seal-first "last" seal-last)
                                  "after-seal" after-seal)
              h (write-signed! ring tmp manifest)]
          (swap-in! tmp target)
          (assoc manifest :manifest-hash h))))))

;;; Reading

(defn- gz-reader
  ^java.io.Reader [^File f]
  (InputStreamReader. ^InputStream (GZIPInputStream. (io/input-stream f) 65536) StandardCharsets/UTF_8))

(defn- table-file
  ^File [dir period name]
  (io/file (export-dir dir period) (str name ".csv.gz")))

(defn reduce-rows
  "Reduces (f acc row) over the rows of one file of an export (`events`, `files`, `seals`,
   `streams`, a table), each as a map of column name to string or nil."
  [dir period name f init]
  (with-open [r (gz-reader (table-file dir period name))]
    (let [cols (volatile! nil)]
      (csv/reduce-records
       r
       (fn [acc rec]
         (if-let [c @cols]
           (f acc (zipmap c rec))
           (do (vreset! cols rec) acc)))
       init))))

(defn read-manifest
  "{:manifest map :bytes b :hash hex :sig {\"key-id\" .. \"signature\" ..}}, or nil without one."
  [dir period]
  (let [mf (io/file (export-dir dir period) "manifest.json")
        sf (io/file (export-dir dir period) "manifest.sig")]
    (when (and (.exists mf) (.exists sf))
      (let [bs (Files/readAllBytes (.toPath mf))]
        {:manifest (json/read-json (String. bs StandardCharsets/UTF_8))
         :bytes bs :hash (sha-hex bs)
         :sig (json/read-json (slurp sf))}))))

(defn exists?
  [dir period]
  (.exists (io/file (export-dir dir period) "manifest.json")))

(defn remove!
  [dir period]
  (let [d (export-dir dir period)]
    (run! #(io/delete-file % true) (reverse (file-seq d)))))

(defn- finding
  [period type & kvs]
  (apply array-map :type type :severity :error :period period kvs))

(defn check-files
  "Light check of an export: manifest, signature, and size and SHA-256 of every file. `expected`
   is the manifest hash the log recorded, when known. Returns {:findings [] :manifest m :hash h}."
  [{:keys [dir ring]} period expected]
  (if-let [{:keys [manifest bytes hash sig]} (read-manifest dir period)]
    (let [files (get manifest "files")
          on-disk (set (map #(.getName ^File %) (.listFiles (export-dir dir period))))
          fs (cond-> []
               (and expected (not= expected hash))
               (conj (finding period :archive-manifest-mismatch :recorded expected :found hash))

               (not= :ok (keys/check ring (get sig "key-id") (long (get manifest "after-seal" 0)) bytes
                                     (try (.parseHex (HexFormat/of) ^String (get sig "signature"))
                                          (catch Exception _ (byte-array 0)))))
               (conj (finding period :archive-signature-invalid :key-id (get sig "key-id")))

               (not= period (get manifest "period"))
               (conj (finding period :archive-wrong-period :found (get manifest "period")))

               (not= format-version (get manifest "format"))
               (conj (finding period :archive-unknown-format :found (get manifest "format"))))
          fs (into fs (for [n (remove (into #{"manifest.json" "manifest.sig"} (keys files)) on-disk)]
                        (finding period :archive-unlisted-file :file n)))
          fs (into fs
                   (for [[n {:strs [bytes sha256]}] files
                         :let [f (io/file (export-dir dir period) n)]
                         :when (or (not (.exists f)) (not= bytes (.length f))
                                   (not= sha256 (hex (chain/sha256 (Files/readAllBytes (.toPath f))))))]
                     (finding period :archive-file-changed :file n)))]
      {:findings fs :manifest manifest :hash hash})
    {:findings [(finding period :archive-missing)]}))

(defn index
  "Map of stream id to {:kind :last-seq :last-hash} from the export's streams file."
  [dir period]
  (reduce-rows dir period "streams"
               (fn [m r] (assoc m (UUID/fromString (r "stream_id"))
                                {:kind (r "stream_kind") :last-seq (parse-long (r "last_seq"))
                                 :last-hash (r "last_hash")}))
               {}))

;;; Rows as events and seals

(defn- ->bytes
  ^bytes [^String s]
  (when s (.parseHex (HexFormat/of) (subs s 2))))

(defn- ->instant
  ^Instant [^String s]
  (when s
    (let [t (str/replace-first s " " "T")
          t (if (re-find #"[+-]\d\d$" t) (str t ":00") t)]
      (.toInstant (OffsetDateTime/parse t)))))

(defn- ->uuid
  [^String s]
  (when s (UUID/fromString s)))

(defn row->event
  "An events row as the map wf.audit.chain hashes."
  [r]
  {:stream/kind (keyword (r "stream_kind")) :stream/id (->uuid (r "stream_id"))
   :seq (parse-long (r "seq")) :root-id (->uuid (r "root_id")) :subject-id (->uuid (r "subject_id"))
   :tenant-id (r "tenant_id") :type (keyword (r "type")) :version (parse-long (r "version"))
   :at (->instant (r "at")) :recorded-at (->instant (r "recorded_at")) :actor (r "actor")
   :op-id (->uuid (r "op_id")) :event-id (parse-long (r "event_id"))
   :data-json (r "data") :data-salt (->bytes (r "data_salt")) :data-hash (->bytes (r "data_hash"))
   :prev-hash (->bytes (r "prev_hash")) :hash (->bytes (r "hash"))})

(defn- row->seal
  [r]
  {:seal-id (parse-long (r "seal_id")) :last-event-id (parse-long (r "last_event_id"))
   :heads (->bytes (r "heads")) :root (->bytes (r "root")) :prev-hash (->bytes (r "prev_hash"))
   :hash (->bytes (r "hash")) :key-id (r "key_id") :signature (->bytes (r "signature"))})

(defn- decode-deletion
  [json]
  (try (codec/decode-data :history/deleted 1 json :json) (catch Exception _ nil)))

(defn- same?
  [a b]
  (and (some? a) (some? b) (java.util.Arrays/equals ^bytes a ^bytes b)))

(defn check-full
  "Full offline check: the light check, then every stream's hash chain, row counts against the
   manifest, the exported seals (links, hashes, signatures) and the head each seal recorded for
   every stream in the export. Erased contents are accepted only where a deletion in the export
   allows them. Returns {:ok :findings :events :streams :hash}."
  [{:keys [dir ring] :as deps} period expected]
  (let [{:keys [findings manifest hash]} (check-files deps period expected)]
    (if (or (nil? manifest) (some #(#{:archive-signature-invalid :archive-file-changed :archive-missing
                                       :archive-unknown-format} (:type %)) findings))
      {:ok false :findings findings :hash hash}
      (let [seals (reduce-rows dir period "seals" (fn [acc r] (conj acc (row->seal r))) [])
            [seal-findings expected-heads] (verify/check-seals ring seals {:partial? true})
            bounds (long-array (map :last-event-id seals))
            st (reduce-rows
                dir period "events"
                (fn [{:keys [cur buf] :as acc} r]
                  (let [e (row->event r)
                        acc (cond-> acc
                              (and cur (not= cur (:stream/id e)))
                              (-> (update :checks conj (chain/verify-stream buf))
                                  (assoc :buf [])))
                        acc (cond
                              (nil? (:data-json e)) (update acc :erased conj [(:stream/id e) (:seq e) (:type e)])
                              (= :history/deleted (:type e)) (update acc :deletions conj (decode-deletion (:data-json e)))
                              :else acc)
                        i (when (pos? (alength bounds)) (verify/seal-index bounds (:event-id e)))]
                    (cond-> (-> acc
                                (assoc :cur (:stream/id e))
                                (update :buf conj e)
                                (update :events inc)
                                (update :streams conj (:stream/id e))
                                (update :last assoc (:stream/id e) (:seq e)))
                      i (update :actual update [i (:stream/id e)]
                                (fn [c] (if (and c (>= (long (first c)) (long (:seq e)))) c [(:seq e) (:hash e)])))
                      (not i) (update :unsealed inc))))
                {:cur nil :buf [] :checks [] :deletions [] :erased [] :events 0 :streams #{} :last {}
                 :actual {} :unsealed 0})
            checks (cond-> (:checks st) (seq (:buf st)) (conj (chain/verify-stream (:buf st))))
            deletions (reduce (fn [m d]
                                (let [sid (:target-stream-id d)]
                                  (cond
                                    (not (and d (#{:erase :purge} (:mode d)))) m
                                    (empty? (:seqs d)) (assoc m sid :all)
                                    (= :all (get m sid)) m
                                    :else (update m sid (fnil into #{}) (:seqs d)))))
                              {} (:deletions st))
            streams (:streams st)
            fs (cond-> []
                 (not= (get-in manifest ["events" "count"]) (:events st))
                 (conj (finding period :archive-count-mismatch :file "events"
                                :manifest (get-in manifest ["events" "count"]) :found (:events st)))
                 (not= (get-in manifest ["events" "streams"]) (count streams))
                 (conj (finding period :archive-count-mismatch :file "streams"
                                :manifest (get-in manifest ["events" "streams"]) :found (count streams))))
            fs (into fs (for [c checks :when (not (:ok c))]
                          (finding period :chain-broken :seq (:seq c) :reason (:reason c))))
            fs (into fs (for [[sid sq t] (:erased st)
                              :when (not (verify/erasable? (get deletions sid) {:seq sq :type t}))]
                          (finding period :erased-without-deletion :stream-id sid :seq sq)))
            heads (for [[i exp] (map-indexed vector expected-heads)
                        :when exp
                        [sid [sq h]] exp
                        :when (contains? streams sid)
                        :let [a (get (:actual st) [i sid])
                              seal-id (:seal-id (nth seals i))]]
                    (cond
                      (nil? a) (finding period :seal-head-missing :stream-id sid :seal-id seal-id :seq sq)
                      (< (long (first a)) (long sq)) (finding period :stream-truncated :stream-id sid :seal-id seal-id)
                      (> (long (first a)) (long sq)) (finding period :event-added :stream-id sid :seal-id seal-id)
                      (not (same? (second a) h)) (finding period :seal-head-mismatch :stream-id sid :seal-id seal-id)))
            added (for [[[i sid] [sq]] (:actual st)
                        :when (not (some-> (nth expected-heads i) (get sid)))]
                    (finding period :event-added :stream-id sid :seal-id (:seal-id (nth seals i)) :seq sq))
            all (-> (vec findings)
                    (into (map #(assoc % :period period) seal-findings))
                    (into fs) (into (remove nil? heads)) (into added)
                    (cond-> (pos? (:unsealed st)) (conj (assoc (finding period :unsealed-events :count (:unsealed st))
                                                               :severity :warn))))]
        {:ok (not-any? #(= :error (:severity %)) all) :findings all
         :events (:events st) :streams (count streams) :hash hash}))))

;;; Rewriting after erasure

(defn- transform-file!
  "Streams file `name` of the export through (f record) into `out-dir`; f returns the record to
   keep or nil to drop it. The header goes through unchanged. Returns the file info."
  [dir period out-dir name header-f f]
  (let [out (io/file out-dir (str name ".csv.gz"))
        n (volatile! 0)]
    (with-open [r (gz-reader (table-file dir period name))
                raw (io/output-stream out)
                gz (GZIPOutputStream. ^OutputStream raw 65536)
                w (BufferedWriter. (OutputStreamWriter. gz StandardCharsets/UTF_8) 65536)]
      (let [head (volatile! nil)]
        (csv/reduce-records
         r
         (fn [_ rec]
           (if-let [h @head]
             (when-let [rec' (f h rec)] (vswap! n inc) (csv/write-record w rec'))
             (do (vreset! head (header-f rec)) (csv/write-record w rec)))
           nil)
         nil)))
    (file-info out @n)))

(defn- col-index
  [rec]
  (into {} (map-indexed (fn [i c] [c i])) rec))

(def ^:private file-refs #"\"(?:ref|file-id)\"\s*:\s*\"([0-9a-f-]{36})\"")

(defn rewrite!
  "Applies erasures and purges to the export of `period`, as :erase and :purge do to the
   database (wf.service.removal), and replaces it with a new signed revision.
   edits: {:erase {stream-id #{seq ..} | :all}, :purge #{stream-id ..}}. Erasing nulls `data` and
   `data_salt` of the events (never deletion records and tombstones) and drops the files the
   stream owns: all, or those the erased events name. Purging drops the stream's events, files and
   index entry. The derived tables are not touched (a deletion has removed their rows already).
   Returns {:manifest-hash h :revision n :purged n :erased n}."
  [{:keys [dir ring clock]} period {:keys [erase purge]}]
  (let [{:keys [manifest]} (read-manifest dir period)
        tmp (io/file dir (str period ".tmp"))
        refs (volatile! {})
        purge (set purge)
        keep-types #{"history/deleted" "stream/purged"}]
    (when (.exists tmp) (run! #(io/delete-file % true) (reverse (file-seq tmp))))
    (.mkdirs tmp)
    (let [ev (transform-file!
              dir period tmp "events" col-index
              (fn [ix rec]
                (let [sid (UUID/fromString (nth rec (ix "stream_id")))
                      sq (parse-long (nth rec (ix "seq")))
                      scope (get erase sid)
                      data (nth rec (ix "data"))]
                  (cond
                    (purge sid) nil
                    (and scope data (not (keep-types (nth rec (ix "type"))))
                         (or (= :all scope) (contains? scope sq)))
                    (do (when (set? scope)
                          (vswap! refs update sid (fnil into #{})
                                  (keep #(some-> (second %) parse-uuid)) (re-seq file-refs data)))
                        (-> (vec rec) (assoc (ix "data") nil) (assoc (ix "data_salt") nil)))
                    :else rec))))
          drop-all (into purge (keep (fn [[sid s]] (when (= :all s) sid))) erase)
          files (transform-file!
                 dir period tmp "files" col-index
                 (fn [ix rec]
                   (let [owner (UUID/fromString (nth rec (ix "owner_id")))]
                     (when-not (or (drop-all owner)
                                   (contains? (get @refs owner) (UUID/fromString (nth rec (ix "file_id")))))
                       rec))))
          idx (transform-file! dir period tmp "streams" col-index
                               (fn [ix rec] (when-not (purge (UUID/fromString (nth rec (ix "stream_id")))) rec)))
          untouched (remove #{"events.csv.gz" "files.csv.gz" "streams.csv.gz"} (keys (get manifest "files")))
          copied (into {} (for [n untouched
                                :let [src (io/file (export-dir dir period) n)
                                      dst (io/file tmp n)]]
                            (do (io/copy src dst) [n (get-in manifest ["files" n])])))
          revision (inc (long (get manifest "revision" 1)))
          evs (get manifest "events")
          manifest' (array-map "format" format-version "period" period "revision" revision
                               "created-at" (str (.truncatedTo ^Instant (clock) java.time.temporal.ChronoUnit/SECONDS))
                               "files" (merge copied
                                              {"events.csv.gz" ev "files.csv.gz" files "streams.csv.gz" idx})
                               "events" (array-map "count" (get ev "rows")
                                                   "streams" (get idx "rows")
                                                   "min-event-id" (get evs "min-event-id")
                                                   "max-event-id" (get evs "max-event-id"))
                               "seals" (get manifest "seals")
                               "after-seal" (get manifest "after-seal"))
          h (write-signed! ring tmp manifest')]
      (swap-in! tmp (export-dir dir period))
      {:manifest-hash h :revision revision :purged (count purge) :erased (count erase)})))

(defn find-events
  "Rows of events at the given [stream-id seq] pairs: {[sid seq] row}."
  [dir period pairs]
  (let [want (set pairs)]
    (reduce-rows dir period "events"
                 (fn [m r]
                   (let [k [(UUID/fromString (r "stream_id")) (parse-long (r "seq"))]]
                     (cond-> m (want k) (assoc k r))))
                 {})))

;;; Loading

(defn load!
  "Creates the period's partition tables (detached, as `LIKE` the parents) and loads them from the
   export. `ds` needs the rights to create tables in wf_part. `parent-of` gives a table's parent."
  [{:keys [ds dir]} ^LocalDate p parent-of]
  (let [period (ym p)]
    (doseq [t table-names
            :let [tbl (table-of t p)
                  f (table-file dir period t)]]
      (jdbc/with-transaction [tx ds]
        (let [pg (pg tx)]
          (jdbc/execute! tx [(str "DROP TABLE IF EXISTS " tbl)])
          (jdbc/execute! tx [(str "CREATE TABLE " tbl " (LIKE " (parent-of t)
                                  " INCLUDING DEFAULTS INCLUDING CONSTRAINTS)")])
          (jdbc/execute! tx ["SET LOCAL TimeZone = 'UTC'"])
          (with-open [r (gz-reader f)]
            (let [br (java.io.BufferedReader. r 65536)
                  cols (->> (str/split (.readLine br) #",") (map #(str "\"" % "\"")) (str/join ","))]
              (.copyIn (.getCopyAPI pg)
                       (str "COPY " tbl " (" cols ") FROM STDIN WITH (FORMAT csv)")
                       br))))))))
