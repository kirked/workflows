;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.limits
  "Request body size limit. Bodies are read into memory, so an unbounded one is a way to exhaust
   the heap. A declared length over the limit is refused at once; an undeclared or understated one
   fails when the stream passes it."
  (:require [wf.http.errors :as errors]
            [wf.http.format :as fmt])
  (:import (java.io FilterInputStream InputStream)))

(def default-max-bytes 52428800)

(defn- too-large
  [max-bytes]
  (ex-info (str "Request body exceeds " max-bytes " bytes") {:type :request/too-large}))

(defn- limited
  ^InputStream [^InputStream in max-bytes]
  (let [n (volatile! 0)
        bump (fn [k]
               (when (> (vswap! n + k) max-bytes)
                 (throw (too-large max-bytes))))]
    (proxy [FilterInputStream] [in]
      (read
        ([] (let [b (.read in)] (when (>= b 0) (bump 1)) b))
        ([bs] (let [k (.read in ^bytes bs)] (when (pos? k) (bump k)) k))
        ([bs off len] (let [k (.read in ^bytes bs (int off) (int len))] (when (pos? k) (bump k)) k)))
      (skip [k] (let [s (.skip in k)] (when (pos? s) (bump s)) s)))))

(defn- refusal
  [req max-bytes]
  (let [message (.getMessage ^Exception (too-large max-bytes))]
    (if (.startsWith ^String (:uri req) "/api/")
      (fmt/response req 413 {:error :request/too-large :message message})
      (errors/error-response 413 "InvalidRequestException" message 0))))

(defn wrap
  "Ring middleware refusing bodies over `max-bytes`."
  [handler max-bytes]
  (fn [req]
    (let [declared (some-> (get-in req [:headers "content-length"]) parse-long)]
      (cond
        (and declared (> declared max-bytes)) (refusal req max-bytes)
        (instance? InputStream (:body req)) (handler (update req :body limited max-bytes))
        :else (handler req)))))
