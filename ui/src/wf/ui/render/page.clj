;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.render.page
  "Turns a view into a response: the whole page, or only its content for htmx."
  (:require [hiccup2.core :as h]
            [wf.ui.render.layout :as layout])
  (:import (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)))

(def ^:private utc
  (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss 'UTC'") ZoneOffset/UTC))

(defn time-el
  "A <time> in UTC; app.js shows it in the browser's zone."
  [^Instant t]
  (when t
    [:time {:datetime (str t) :data-time true} (.format ^DateTimeFormatter utc t)]))

(defn htmx?
  [{:keys [headers]}]
  (= "true" (get headers "hx-request")))

(defn fragment?
  "True for an htmx request, except one restoring history, which needs the whole page."
  [{:keys [headers] :as req}]
  (and (htmx? req)
       (not= "true" (get headers "hx-history-restore-request"))))

(defn response
  "view: {:title :content}, optionally :status and :active (the path of the current section)."
  [ctx req {:keys [status] :as view}]
  {:status (or status 200)
   :headers {"Content-Type" "text/html; charset=utf-8"
             "Cache-Control" "private, no-store"
             "Vary" "HX-Request, HX-History-Restore-Request"}
   :body (if (fragment? req)
           (str (h/html (layout/fragment ctx view)))
           (str (h/html {:mode :html} (h/raw "<!DOCTYPE html>") (layout/document ctx req view))))})
