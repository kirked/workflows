;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.render.poll
  "A region of a page that htmx refreshes (U5).

   A screen wraps what changes in (region ctx req opts content), puts the node in its content and
   also under :region of its view. While :live? the node asks its own URL again every :seconds,
   sending the hash of what it shows; the screen is rendered as usual and only the region is
   answered, or 204 when it is unchanged. The requests carry wf-poll, so they do not keep the
   session alive, and app.js drops them while the tab is hidden. When :live? is false the node
   carries no trigger, which stops the polling.

   Give focusable elements inside a region stable ids, so a swap keeps the focus. Forms and
   <details> belong outside it."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [ring.util.codec :as codec]
            [wf.ui.render.layout :as layout])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util HexFormat)))

(defn poll?
  [{:keys [headers]}]
  (= "true" (get headers "wf-poll")))

(defn- digest
  [x]
  (let [bytes (.getBytes (str (h/html x)) StandardCharsets/UTF_8)]
    (subs (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes)) 0 16)))

(defn- query-of
  "The query of the request without the hash, plus the new one."
  [{:keys [query-string]} hash]
  (let [kept (remove #(or (str/blank? %) (str/starts-with? % "h="))
                     (str/split (str query-string) #"&"))]
    (str/join "&" (concat kept [(str "h=" hash)]))))

(defn region
  "opts: {:id :seconds :live? :announce :version}; :announce is read out after a change. :version,
   when given, is what counts as a change instead of the content."
  [ctx req {:keys [id seconds live? announce version]} content]
  (let [hash (digest [:div (str (boolean live?)) (if (some? version) (pr-str version) content)])
        attrs (cond-> {:id id :class "region"}
                live? (assoc :hx-get (str (layout/url ctx (:uri req)) "?" (query-of req hash))
                             :hx-trigger (str "every " seconds "s")
                             :hx-target "this"
                             :hx-swap "outerHTML"
                             :hx-headers "{\"wf-poll\":\"true\"}"
                             :data-poll true)
                (and announce (poll? req)) (assoc :data-announce announce))]
    (with-meta [:div attrs content] {::hash hash})))

(defn answer
  "The response to a poll."
  [{:keys [query-string]} node]
  (let [params (codec/form-decode (str query-string))]
    (if (or (nil? node) (= (::hash (meta node)) (when (map? params) (get params "h"))))
      {:status 204 :headers {"Cache-Control" "private, no-store"}}
      {:status 200
       :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "private, no-store"}
       :body (str (h/html node))})))
