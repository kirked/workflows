;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.codec
  "Schema-driven encoding of events, run state and values to JSON text and EDN text.

   Stored event layout (permanent; changing it breaks hashes of written events). The `events`
   columns hold the header; the `data` column holds `(encode-data type data :json)`: one JSON
   object whose keys are the data schema's keys as strings (`ns/name` when namespaced). Key order
   is not guaranteed, so hashes cover the stored text, never a re-encoding.
   Wire forms: keyword -> string (`ns/name`), uuid -> lower case text, Instant -> ISO-8601 text,
   bytes -> base64 text, everything else as JSON. Map keys that are free-form (:json values) decode
   as keywords, so a string key there comes back as a keyword. EDN keeps keywords, uuids and
   instants (#inst, read back as Instant) and encodes only bytes as base64 text.

   `:version` is the version of the data shape. Reads pass through `upgrade`; stored events are
   never rewritten. One variable value lives in exactly one :variable/set event (DESIGN 6.3);
   `embedded-values` flags any other event that carries one."
  (:require [charred.api :as c]
            [clojure.edn :as edn]
            [malli.core :as m]
            [malli.error :as me]
            [wf.schema.event :as ev]
            [wf.schema.state :as state]
            [wf.schema.value :as v])
  (:import (java.time Instant)
           (java.util Base64 UUID)))

(set! *warn-on-reflection* true)

;;; Schema walk

(def ^:private instant-form (m/form v/Instant*))
(def ^:private bytes-form (m/form v/Bytes))

(defn- kw->str
  ^String [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

(defn- strip
  [s]
  (loop [s s]
    (if (#{:schema :ref} (m/type s)) (recur (m/deref s)) s)))

(defn- b64
  ^String [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))
(defn- unb64
  ^bytes [^String s]
  (.decode (Base64/getDecoder) s))

(defn- kw-values?
  [s]
  (keyword? (first (m/children s))))

(defn- enc
  [schema x json?]
  (let [s (strip schema)]
    (case (m/type s)
      :map (let [ents (into {} (map (fn [[k _ c]] [k c])) (m/children s))]
             (persistent!
              (reduce-kv (fn [acc k val]
                           (let [kc (get ents k)
                                 ov (if kc (enc kc val json?) (enc [:any] val json?))]
                             (assoc! acc (if json? (kw->str k) k) ov)))
                         (transient {}) x)))
      :map-of (let [[kc vc] (m/children s)]
                (persistent!
                 (reduce-kv (fn [acc k val]
                              (assoc! acc (if json? (kw->str (enc kc k json?)) k) (enc vc val json?)))
                            (transient {}) x)))
      (:vector :sequential :set) (let [c (first (m/children s))] (mapv #(enc c % json?) x))
      :maybe (when (some? x) (enc (first (m/children s)) x json?))
      :multi (let [d (:dispatch (m/properties s))
                   t (d x)
                   b (some (fn [[tag _ c]] (when (= tag t) c)) (m/children s))]
               (if b (enc b x json?) x))
      :and (enc (first (m/children s)) x json?)
      :or (let [b (some #(when (m/validate % x) %) (m/children s))] (if b (enc b x json?) x))
      :fn (let [f (m/form s)]
            (cond
              (= f instant-form) (if json? (str x) (tagged-literal 'inst (str x)))
              (= f bytes-form) (b64 x)
              :else x))
      (:uuid) (if json? (str x) x)
      :keyword (if json? (kw->str x) x)
      (:enum :=) (if (and json? (keyword? x)) (kw->str x) x)
      :any (cond (and json? (keyword? x)) (kw->str x)
                 (and json? (uuid? x)) (str x)
                 :else x)
      x)))

(defn- dec*
  [schema x json?]
  (let [s (strip schema)]
    (case (m/type s)
      :map (if-not (map? x)
             x
             (let [ents (into {} (map (fn [[k _ c]] [(kw->str k) [k c]])) (m/children s))]
               (persistent!
                (reduce-kv (fn [acc k val]
                             (let [[kk kc] (get ents (kw->str k))
                                   key (or kk (if json? (keyword k) k))]
                               (assoc! acc key (if kc (dec* kc val json?) val))))
                           (transient {}) x))))
      :map-of (if-not (map? x)
                x
                (let [[kc vc] (m/children s)]
                  (persistent!
                   (reduce-kv (fn [acc k val]
                                (assoc! acc (if json? (dec* kc k json?) k) (dec* vc val json?)))
                              (transient {}) x))))
      (:vector :sequential :set) (if (sequential? x)
                                   (let [c (first (m/children s))] (mapv #(dec* c % json?) x))
                                   x)
      :maybe (when (some? x) (dec* (first (m/children s)) x json?))
      :multi (let [d (:dispatch (m/properties s))
                   t (get x (if json? (kw->str d) d))
                   t (if (and json? (string? t)) (keyword t) t)
                   b (some (fn [[tag _ c]] (when (= tag t) c)) (m/children s))]
               (if (and b (map? x)) (dec* b x json?) x))
      :and (dec* (first (m/children s)) x json?)
      :or (let [r (some (fn [b] (let [d (dec* b x json?)] (when (m/validate b d) [d]))) (m/children s))]
            (if r (first r) x))
      :fn (let [f (m/form s)]
            (cond
              (and json? (= f instant-form) (string? x)) (Instant/parse x)
              (and (= f bytes-form) (string? x)) (unb64 x)
              :else x))
      :uuid (if (and json? (string? x)) (UUID/fromString x) x)
      :keyword (if (and json? (string? x)) (keyword x) x)
      (:enum :=) (if (and json? (string? x) (kw-values? s)) (keyword x) x)
      :double (if (number? x) (double x) x)
      x)))

;;; Text

(def ^:private edn-opts {:readers {'inst #(Instant/parse ^String %)}})

(defn- write-text
  ^String [wire fmt]
  (case fmt
    :json (c/write-json-str wire)
    :edn (binding [*print-namespace-maps* false] (pr-str wire))))

(defn- read-text
  [^String s fmt]
  (case fmt
    :json (c/read-json s)
    :edn (edn/read-string edn-opts s)))

(defn- invalid!
  [what schema x]
  (throw (ex-info (str "invalid " what) {:type ::invalid :errors (me/humanize (m/explain schema x))})))

(defn- encode*
  [what schema x fmt]
  (let [s (m/schema schema)]
    (when-not (m/validate s x) (invalid! what s x))
    (write-text (enc s x (= fmt :json)) fmt)))

(defn- decode*
  [what schema text fmt]
  (let [s (m/schema schema)
        x (dec* s (read-text text fmt) (= fmt :json))]
    (when-not (m/validate s x) (invalid! what s x))
    x))

;;; Upgrades

(defonce ^:private upgrades (atom {}))

(defn register-upgrade!
  "f takes the raw parsed data (JSON: string keys) of `type` at `from-version` and returns it at
   from-version + 1."
  [type from-version f]
  (swap! upgrades assoc [type from-version] f))

(defn upgrade
  "Raw data of `type` stored at `version`, brought to the current version. Identity when current."
  [type version raw]
  (let [cur (ev/current-version type)]
    (when (or (nil? cur) (> version cur))
      (throw (ex-info "unknown event type or newer version" {:type ::unknown-version :event-type type :version version})))
    (loop [ver version raw raw]
      (if (= ver cur)
        raw
        (let [f (get @upgrades [type ver])]
          (when-not f (throw (ex-info "no upgrade" {:type ::no-upgrade :event-type type :from ver})))
          (recur (inc ver) (f raw)))))))

;;; Events

(def ^:private data-schemas
  (into {} (map (fn [t] [t (m/schema (ev/data-schema t))])) ev/types))

(defn encode-data
  "Text of `data` for event `type`; fmt :json (stored form) or :edn."
  [type data fmt]
  (encode* (str "data of " type) (get data-schemas type) data fmt))

(defn decode-data
  "Data of an event of `type` stored at `version`, upgraded and validated."
  [type version text fmt]
  (let [s (get data-schemas type)
        raw (upgrade type version (read-text text fmt))
        x (dec* s raw (= fmt :json))]
    (when-not (m/validate s x) (invalid! (str "data of " type) s x))
    x))

(defn encode-event
  "Full event (header and data) as text, for APIs and exports."
  [event fmt]
  (encode* "event" ev/Event event fmt))

(defn decode-event
  [text fmt]
  (let [raw (read-text text fmt)
        k (fn [n] (if (= fmt :json) n (keyword n)))
        t (let [t (get raw (k "type"))] (if (string? t) (keyword t) t))
        ver (get raw (k "version"))
        raw (cond-> raw
              (and t (integer? ver) (ev/current-version t))
              (-> (update (k "data") #(upgrade t ver %))
                  (assoc (k "version") (ev/current-version t))))
        x (dec* ev/Event raw (= fmt :json))]
    (when-not (m/validate ev/Event x) (invalid! "event" ev/Event x))
    x))

;;; State and values

(defn encode-state
  [s fmt]
  (encode* "state" state/State s fmt))
(defn decode-state
  [text fmt]
  (decode* "state" state/State text fmt))
(defn encode-value
  [x fmt]
  (encode* "value" v/Value x fmt))
(defn decode-value
  [text fmt]
  (decode* "value" v/Value text fmt))

;;; D6.3 check

(defn- value-map?
  [x]
  (and (map? x) (contains? (set v/types) (:type x)) (v/valid? x)))

(defn- find-values
  [x path]
  (cond
    (value-map? x) [path]
    (map? x) (mapcat (fn [[k val]] (find-values val (conj path k))) x)
    (sequential? x) (mapcat (fn [i val] (find-values val (conj path i))) (range) x)
    :else nil))

(defn embedded-values
  "Paths within the event's :data that hold a variable value where none may. Allowed: the
   :value of :variable/set, and :inputs and :outputs of :decision/evaluated. Empty when clean."
  [event]
  (let [data (:data event)]
    (vec
     (case (:type event)
       :variable/set (find-values (dissoc data :value) [:data])
       :decision/evaluated (find-values (dissoc data :inputs :outputs) [:data])
       (find-values data [:data])))))

(defn check-no-embedded-values
  "nil when clean, else {:type :seq :paths} naming the offending event."
  [event]
  (when-some [ps (seq (embedded-values event))]
    {:type (:type event) :seq (:seq event) :paths (vec ps)}))
