;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.files
  "A file variable downloaded through the UI, with the headers the core put on it."
  (:require [clojure.string :as str]
            [wf.ui.views.error :as error])
  (:import (java.io ByteArrayInputStream)))

(def ^:private kept
  ["content-type" "content-disposition" "content-security-policy" "x-content-type-options"])

(def ^:private names
  {"content-type" "Content-Type" "content-disposition" "Content-Disposition"
   "content-security-policy" "Content-Security-Policy" "x-content-type-options" "X-Content-Type-Options"})

(defn download
  [{:keys [api]} {{:keys [id]} :path-params}]
  (if-not (parse-uuid (str id))
    {:view (error/page 404)}
    (let [{:keys [headers body] :as r} (api {:method :get :path (str "/api/files/" id) :raw? true
                                             :headers {"accept" "application/edn"}})]
      (if (:error r)
        {:view (error/from-api r)}
        {:response
         {:status 200
          :headers (into {"Cache-Control" "private, no-store"}
                         (for [h kept
                               :let [v (get headers h)]
                               :when (not (str/blank? v))]
                           [(names h) v]))
          :body (ByteArrayInputStream. (or body (byte-array 0)))}}))))
