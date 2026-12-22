;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.render.assets
  "Static files and the theme's stylesheet and logos, served under names that carry a hash of
   their content."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [wf.ui.theme :as theme])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util HexFormat)))

(def ^:private css "text/css; charset=utf-8")
(def ^:private js "text/javascript; charset=utf-8")

(def ^:private files {"app.css" css "app.js" js "htmx.min.js" js})

(defn- read-file
  [file]
  (with-open [in (io/input-stream (or (io/resource (str "wf/ui/public/" file))
                                      (throw (ex-info "Missing UI asset" {:file file}))))]
    (.readAllBytes in)))

(defn- hashed-name
  [file ^bytes content]
  (let [hex (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") content))
        dot (str/last-index-of file ".")]
    (str (subs file 0 dot) "." (subs hex 0 12) (subs file dot))))

(defn load-assets
  "{:names {file hashed-name}, :files {hashed-name {:type :bytes}}}. A theme's logos are
   logo-light.* and logo-dark.*, listed under :logos {mode hashed-name}."
  [{:keys [logos] :as theme}]
  (let [add (fn [acc file type ^bytes content]
              (let [named (hashed-name file content)]
                (-> acc
                    (assoc-in [:names file] named)
                    (assoc-in [:files named] {:type type :bytes content}))))
        static (reduce (fn [acc [file type]] (add acc file type (read-file file))) {} files)
        themed (add static "theme.css" css (.getBytes ^String (theme/stylesheet theme) StandardCharsets/UTF_8))]
    (reduce (fn [acc [mode {:keys [type] content :bytes}]]
              (let [file (str "logo-" (name mode) (if (= "image/png" type) ".png" ".svg"))
                    acc (add acc file type content)]
                (assoc-in acc [:logos mode] (get-in acc [:names file]))))
            themed
            logos)))

(defn response
  "The asset of that hashed name, or nil."
  [assets named]
  (when-let [{:keys [type] content :bytes} (get-in assets [:files named])]
    {:status 200
     :headers (cond-> {"Content-Type" type
                       "Cache-Control" "public, max-age=31536000, immutable"}
                ;; an SVG opened on its own must not run anything
                (= "image/svg+xml" type)
                (assoc "Content-Security-Policy" "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; sandbox"))
     :body (io/input-stream ^bytes content)}))
