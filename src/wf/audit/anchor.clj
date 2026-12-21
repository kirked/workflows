;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.anchor
  "External anchor of signed seals (DESIGN 6.5, Q4): an append-only record kept outside the
   database. A sink implements `Anchor`; `open` builds one from configuration by :kind
   (:file, :memory), and further kinds (write-once object storage) add a `defmethod`.

   A record is {:seal-id :last-event-id :root :prev-hash :hash :key-id :signature :created-at}
   with byte fields as hex text, enough to recompute and check a seal's hash and signature without
   the database. The file sink writes one JSON line per record, each carrying `prev-line`, the
   SHA-256 of the previous line, so editing, removing or reordering earlier lines shows."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wf.audit.chain :as chain])
  (:import (java.io File RandomAccessFile)
           (java.nio ByteBuffer)
           (java.nio.channels FileChannel)
           (java.nio.charset StandardCharsets)
           (java.nio.file OpenOption StandardOpenOption)
           (java.util HexFormat)))

(set! *warn-on-reflection* true)

(defprotocol Anchor
  (append! [sink record]
    "Appends a record; a no-op when the sink already holds that seal id or a later one.")
  (latest [sink] "The last readable record, or nil.")
  (read-all [sink]
    "Every entry in order: {:line n :record map} or {:line n :error kw} for one that cannot be
    read or breaks the line chain."))

(def hex (HexFormat/of))
(defn ->hex
  [^bytes bs]
  (when bs (.formatHex ^HexFormat hex bs)))
(defn hex->
  ^bytes [^String s]
  (when s (.parseHex ^HexFormat hex s)))

(defn record
  "The anchor record of a seal map."
  [{:keys [seal-id last-event-id root prev-hash hash key-id signature created-at]}]
  {:seal-id seal-id :last-event-id last-event-id :root (->hex root) :prev-hash (->hex prev-hash)
   :hash (->hex hash) :key-id key-id :signature (->hex signature) :created-at (str created-at)})

(defn- sha-hex
  [^String line]
  (->hex (chain/sha256 (.getBytes line StandardCharsets/UTF_8))))

(defn- line-of
  [rec prev-line]
  (json/write-json-str (array-map "seal-id" (:seal-id rec) "last-event-id" (:last-event-id rec)
                                  "root" (:root rec) "prev-hash" (:prev-hash rec) "hash" (:hash rec)
                                  "key-id" (:key-id rec) "signature" (:signature rec)
                                  "created-at" (:created-at rec) "prev-line" prev-line)))

(defn- parse-line
  [^String line]
  (try
    (let [m (json/read-json line)
          rec {:seal-id (get m "seal-id") :last-event-id (get m "last-event-id")
               :root (get m "root") :prev-hash (get m "prev-hash") :hash (get m "hash")
               :key-id (get m "key-id") :signature (get m "signature")
               :created-at (get m "created-at") :prev-line (get m "prev-line")}]
      (when (and (integer? (:seal-id rec)) (integer? (:last-event-id rec))
                 (string? (:root rec)) (string? (:hash rec)) (string? (:key-id rec))
                 (string? (:signature rec)) (string? (:created-at rec)))
        rec))
    (catch Exception _ nil)))

(defn- chained
  "Entries from lines, flagging each line whose prev-line does not match the previous line."
  [lines]
  (loop [[l & more] lines, n 1, prev nil, out []]
    (if (nil? l)
      out
      (let [rec (parse-line l)
            entry (cond (nil? rec) {:line n :error :unreadable}
                        (not= (:prev-line rec) prev) {:line n :error :line-chain :record rec}
                        :else {:line n :record rec})]
        (recur more (inc n) (sha-hex l) (conj out entry))))))

;;; Memory

(defrecord MemoryAnchor [state]
  Anchor
  (append! [_ rec]
    (swap! state (fn [v] (if (and (peek v) (>= (:seal-id (peek v)) (:seal-id rec))) v (conj v rec))))
    nil)
  (latest [_] (peek @state))
  (read-all [_] (into [] (map-indexed (fn [i r] {:line (inc i) :record r})) @state)))

(defn memory
  "Holds records in this process; for tests and the local profile."
  []
  (->MemoryAnchor (atom [])))

;;; File

(defn- last-line
  "The last non-empty line of a file, from its final 64 KiB, or nil."
  [^File f]
  (when (and (.exists f) (pos? (.length f)))
    (with-open [raf (RandomAccessFile. f "r")]
      (let [n (.length raf)
            start (max 0 (- n 65536))
            bs (byte-array (- n start))]
        (.seek raf start)
        (.readFully raf bs)
        (last (remove str/blank? (str/split-lines (String. bs StandardCharsets/UTF_8))))))))

(defn- lines-of
  [^File f]
  (if (.exists f)
    (with-open [r (io/reader f :encoding "UTF-8")]
      (into [] (remove str/blank?) (line-seq r)))
    []))

(defrecord FileAnchor [^File file]
  Anchor
  (append! [_ rec]
    (locking FileAnchor
      (when-let [parent (.getParentFile (.getAbsoluteFile file))] (.mkdirs parent))
      (with-open [ch (FileChannel/open (.toPath file)
                                       (into-array OpenOption [StandardOpenOption/CREATE
                                                               StandardOpenOption/APPEND
                                                               StandardOpenOption/WRITE]))
                  _lock (.lock ch)]
        (let [prev (last-line file)
              prev-rec (some-> prev parse-line)]
          (when-not (and prev-rec (>= (:seal-id prev-rec) (:seal-id rec)))
            (let [bs (.getBytes (str (line-of rec (some-> prev sha-hex)) "\n") StandardCharsets/UTF_8)]
              (.write ch (ByteBuffer/wrap bs))
              (.force ch true))))))
    nil)
  (latest [_] (some-> (last-line file) parse-line))
  (read-all [_] (chained (lines-of file))))

(defn file
  "Appends JSON lines to `path`. Stands for write-once storage in tests; a real deployment points
   it at storage the service cannot rewrite (append-only, object lock)."
  [path]
  (->FileAnchor (io/file path)))

;;; Configuration

(defmulti open
  "An anchor sink from configuration {:kind k ...}."
  :kind)

(defmethod open :memory [_] (memory))
(defmethod open :file [{:keys [path]}]
  (when-not path (throw (ex-info "Anchor :kind :file needs :path" {})))
  (file path))
(defmethod open :default [{:keys [kind]}]
  (throw (ex-info (str "Unknown anchor kind " (pr-str kind)) {:kind kind})))
