;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.format
  "EDN and JSON bodies of the native API (DESIGN 8.4): content negotiation, the same keys in
   both, plain UUIDs and RFC 3339 times. Failures are ex-info {:type :api/error}."
  (:require [charred.api :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [wf.query.coerce :as coerce])
  (:import (java.io InputStream)
           (java.time Instant)
           (java.util Base64 Date)))

(defn fail
  ([status error message] (fail status error message nil))
  ([status error message explain]
   (throw (ex-info message {:type :api/error :status status :error error :explain explain}))))

(def ^:private media {:edn "application/edn" :json "application/json"})

(defn- format-of
  [s]
  (let [s (some-> s str/lower-case)]
    (cond (nil? s) nil
          (str/includes? s "application/edn") :edn
          (str/includes? s "application/json") :json)))

(defn response-format
  "By Accept, else by Content-Type, else JSON; nil when Accept allows neither."
  [req]
  (let [accept (get-in req [:headers "accept"])
        fallback (or (format-of (get-in req [:headers "content-type"])) :json)]
    (or (format-of accept)
        (when (or (str/blank? accept) (re-find #"\*/\*|application/\*" accept))
          fallback))))

(def ^:private edn-opts
  {:readers {'inst #(or (coerce/->instant %) (throw (ex-info "bad #inst" {})))}})

(defn read-body
  "The request body as data. JSON object keys stay strings."
  [req]
  (let [fmt (or (format-of (get-in req [:headers "content-type"]))
                (fail 415 :request/unsupported-media-type
                      "Content-Type must be application/edn or application/json"))
        body (:body req)
        s (if (instance? InputStream body) (slurp body) (str body))]
    (when (str/blank? s) (fail 400 :request/malformed "Empty request body"))
    (try
      (case fmt
        :edn (edn/read-string edn-opts s)
        :json (json/read-json s))
      (catch Exception _ (fail 400 :request/malformed (str "Malformed " (name fmt))))
      (catch StackOverflowError _ (fail 400 :request/malformed "Request body nested too deeply")))))

(defn- wire
  [x json?]
  (cond
    (map? x) (persistent!
              (reduce-kv (fn [m k v] (assoc! m (if json? (wire k true) k) (wire v json?)))
                         (transient {}) x))
    (or (sequential? x) (set? x)) (mapv #(wire % json?) x)
    (instance? Instant x) (if json? (str x) (tagged-literal 'inst (str x)))
    (instance? Date x) (wire (.toInstant ^Date x) json?)
    (bytes? x) (.encodeToString (Base64/getEncoder) ^bytes x)
    (and json? (keyword? x)) (subs (str x) 1)
    (and json? (uuid? x)) (str x)
    :else x))

(defn write
  "Text of `x` in fmt (:edn or :json)."
  [x fmt]
  (case fmt
    :json (json/write-json-str (wire x true))
    :edn (binding [*print-namespace-maps* false *print-length* nil *print-level* nil]
           (pr-str (wire x false)))))

(defn response
  [req status body]
  (let [fmt (or (response-format req) :json)]
    {:status status
     :headers {"Content-Type" (str (media fmt) "; charset=utf-8")
               "X-Content-Type-Options" "nosniff"}
     :body (write body fmt)}))
