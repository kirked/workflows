;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.download
  "Responses that serve uploaded bytes. The content is attacker controlled, so it is always an
   attachment, never sniffed, and sandboxed should a browser render it anyway."
  (:require [clojure.string :as str])
  (:import (java.io ByteArrayInputStream)
           (java.net URLEncoder)))

(def ^:private token "[A-Za-z0-9!#$&^_.+-]+")
(def ^:private media-type (re-pattern (str token "/" token)))
(def ^:private charset (re-pattern token))

(defn- content-type
  [mime encoding]
  (str (if (and mime (re-matches media-type mime)) mime "application/octet-stream")
       (when (and encoding (re-matches charset encoding)) (str ";charset=" encoding))))

(defn- disposition
  [filename]
  (if (str/blank? filename)
    "attachment"
    (str "attachment; filename=\""
         (str/replace filename #"[^\x20-\x7e]|[\"\\]" "_")
         "\"; filename*=UTF-8''"
         (str/replace (URLEncoder/encode ^String filename "UTF-8") "+" "%20"))))

(defn response
  [{:keys [mime encoding filename]} ^bytes content]
  {:status 200
   :headers {"Content-Type" (content-type mime encoding)
             "Content-Disposition" (disposition filename)
             "X-Content-Type-Options" "nosniff"
             "Content-Security-Policy" "default-src 'none'; sandbox"}
   :body (ByteArrayInputStream. content)})
