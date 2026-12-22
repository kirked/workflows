;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.components
  "Pieces shared by screens. All take plain data and return hiccup.

   (params req)                  query parameters, one string each
   (href ctx path params)        link within the UI; blank parameters are left out
   (link ctx attrs path params content)
                                 a link htmx swaps into main and puts in the address bar; give it
                                 an :id to keep the focus on it
   (table opts columns rows)     a table that becomes cards on phones; a row is a vector of cells
   (pager ctx path params next)  cursor paging: the core's :next goes into ?after=
   (status-badge status)         symbol and text, never colour alone
   (type-label t)                a step type in words
   (facts pairs)                 a definition list; nil values are left out
   (tabs ctx path params current choices)"
  (:require [clojure.string :as str]
            [ring.util.codec :as codec]
            [wf.ui.render.layout :as layout]))

(defn params
  [{:keys [query-string]}]
  (let [decoded (codec/form-decode (str query-string))]
    (if (map? decoded)
      (update-vals decoded #(if (vector? %) (first %) %))
      {})))

(defn href
  ([ctx path] (href ctx path nil))
  ([ctx path query]
   (let [kept (for [[k v] query
                    :when (not (str/blank? (str v)))]
                (str (codec/form-encode (name k)) "=" (codec/form-encode (str v))))]
     (str (layout/url ctx path) (when (seq kept) (str "?" (str/join "&" kept)))))))

(defn link
  [ctx attrs path query content]
  (let [to (href ctx path query)]
    [:a (merge {:href to :hx-get to :hx-target "main" :hx-push-url "true"} attrs) content]))

(defn table
  "opts: {:caption :empty}; columns are labels."
  [{:keys [caption empty] :or {empty "Nothing to show."}} columns rows]
  (if (seq rows)
    [:table.list {:role "table"}
     (when caption [:caption.sr-only caption])
     [:thead {:role "rowgroup"}
      [:tr {:role "row"} (for [c columns] [:th {:scope "col" :role "columnheader"} c])]]
     [:tbody {:role "rowgroup"}
      (for [row rows]
        [:tr {:role "row"}
         (map (fn [c cell] [:td {:role "cell" :data-label c} [:div cell]]) columns row)])]]
    [:p.empty.muted empty]))

(defn pager
  [ctx path query next-cursor]
  (let [after (get query "after")]
    (when (or after next-cursor)
      [:nav.pager {:aria-label "Pages"}
       (when after
         (link ctx {:id "first-page"} path (dissoc query "after") "First page"))
       (when next-cursor
         (link ctx {:id "next-page" :rel "next"} path (assoc query "after" next-cursor)
               "Next page"))])))

(def ^:private symbols
  {"active" "\u25cf" "suspended" "\u23f8" "completed" "\u2713" "canceled" "\u2715" "failed" "!"})

(defn status-badge
  [status]
  (when status
    (let [s (name status)]
      [:span.badge {:class (str "is-" s)}
       [:span {:aria-hidden "true"} (get symbols s "\u25cb")] " " s])))

(defn type-label
  "A step or incident type in words: userTask is \"user task\"."
  [t]
  (str/lower-case (str/replace (name t) #"-|(?<=[a-z])(?=[A-Z])" " ")))

(defn short-id
  "The end of an id; the start of a time-ordered one is the same for its neighbours."
  [id]
  (let [s (str id)]
    (subs s (max 0 (- (count s) 8)))))

(defn facts
  [pairs]
  [:dl.facts
   (for [[label value] pairs
         :when (some? value)]
     [:div [:dt label] [:dd value]])])

(defn tabs
  [ctx path query current choices]
  [:nav.tabs {:aria-label "Sections"}
   (for [[k label] choices]
     (link ctx {:id (str "tab-" k) :aria-current (when (= k current) "page")}
           path (assoc query "tab" k) label))])
