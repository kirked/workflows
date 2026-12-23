;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.security
  "Browser controls (U4.3): response headers, CSRF token and Origin check, and the small form
   bodies the UI accepts."
  (:require [clojure.string :as str]
            [ring.middleware.multipart-params :as multipart]
            [ring.middleware.multipart-params.byte-array :as byte-array-store]
            [ring.util.codec :as codec])
  (:import (java.io ByteArrayInputStream InputStream)
           (java.net URI)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(def max-form-bytes 65536)

(def max-bulk-form-bytes
  "For paths ending in /bulk (ten thousand ids, wf.ui.views.preview) or /variables (values)."
  450000)

(def max-upload-bytes
  "The largest file, unless :max-upload-bytes says otherwise."
  10485760)

(def csrf-field "csrf")

(def csrf-header "x-csrf-token")

(def headers
  {"Content-Security-Policy"
   (str "default-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; "
        "form-action 'self'; frame-ancestors 'none'")
   "X-Content-Type-Options" "nosniff"
   "Referrer-Policy" "same-origin"
   "Cache-Control" "private, no-store"})

(defn wrap-headers
  "Adds the headers to every response; those the response already has are kept. An https
   public-url also gets HSTS."
  [handler public-url]
  (let [added (cond-> headers
                (str/starts-with? (str public-url) "https:")
                (assoc "Strict-Transport-Security" "max-age=31536000"))]
    (fn [req]
      (update (handler req) :headers #(merge added %)))))

(defn origin
  "scheme://host[:port] of a url, without a default port; nil if it has none."
  [url]
  (try
    (let [u (URI. (str url))
          scheme (some-> (.getScheme u) str/lower-case)
          port (.getPort u)]
      (when (and scheme (.getHost u))
        (str scheme "://" (str/lower-case (.getHost u))
             (when-not (or (neg? port) (= port ({"http" 80 "https" 443} scheme)))
               (str ":" port)))))
    (catch Exception _ nil)))

(defn own-origin
  "The configured public origin; without one (never in prod) the address the request came to."
  [public-url {:keys [scheme headers]}]
  (origin (or public-url (str (name (or scheme :http)) "://" (get headers "host")))))

(defn same-origin?
  [public-url req]
  (let [given (origin (get-in req [:headers "origin"]))]
    (boolean (and given (= given (own-origin public-url req))))))

(defn same?
  "Constant time comparison of two strings; false if either is missing."
  [^String a ^String b]
  (boolean
   (and a b (MessageDigest/isEqual (.getBytes a StandardCharsets/UTF_8)
                                   (.getBytes b StandardCharsets/UTF_8)))))

(defn read-form
  "The fields of a urlencoded body ({} when there is none), or nil when it is too large."
  [{:keys [^InputStream body uri]}]
  (if-not body
    {}
    (let [limit (if (re-find #"/(bulk|variables)\z" (str uri))
                  max-bulk-form-bytes
                  max-form-bytes)
          content (.readNBytes body (inc limit))]
      (when (<= (alength content) limit)
        (let [fields (codec/form-decode (String. content StandardCharsets/UTF_8))]
          (if (map? fields) fields {}))))))

(defn upload?
  "Whether the request sends a file; its body is read only once the caller is known."
  [{:keys [uri headers]}]
  (and (str/ends-with? (str uri) "/upload")
       (str/starts-with? (str/lower-case (str (get headers "content-type"))) "multipart/form-data")))

(defn read-upload
  "The fields of a multipart body, a file as {:filename :content-type :bytes}; nil when the body
   or a file is too large, {} when it cannot be read."
  [{:keys [^InputStream body]
    :as req} max-bytes]
  (if-not body
    {}
    (let [content (.readNBytes body (int (+ max-bytes max-form-bytes 1)))]
      (when (<= (alength content) (+ max-bytes max-form-bytes))
        (let [fields (try
                       (:multipart-params
                        (multipart/multipart-params-request
                         (assoc req :body (ByteArrayInputStream. content))
                         {:store (byte-array-store/byte-array-store) :encoding "UTF-8"}))
                       (catch Exception _ {}))]
          (when-not (some #(< max-bytes (alength ^bytes (:bytes % (byte-array 0))))
                          (filter map? (vals fields)))
            fields))))))

(defn csrf-ok?
  "Whether the form field or header carries the session's token."
  [token {:keys [form] :as req}]
  (same? token (or (get-in req [:headers csrf-header]) (get form csrf-field))))
