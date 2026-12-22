;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.svg.chart
  "Bar charts as SVG: (bars opts points) with points [{:label :value}] in time order. Each bar
   has a title, and the same numbers are in a table for screen readers."
  (:require [clojure.string :as str]))

(def ^:private width 480)
(def ^:private height 80)

(defn bars
  "opts: {:title :class}."
  [{:keys [title class]} points]
  (let [total (reduce + 0 (map :value points))
        top (max 1 (reduce max 0 (map :value points)))
        step (/ width (max 1 (count points)))]
    [:figure.chart {:class class}
     [:figcaption title " " [:strong total] (when (pos? total) [:span.muted " (peak " top ")"])]
     [:svg {:viewBox (str/join " " [0 0 width height]) :preserveAspectRatio "none"
            :aria-hidden "true"}
      [:line.axis {:x1 0 :y1 (dec height) :x2 width :y2 (dec height)}]
      (map-indexed
       (fn [i {:keys [label value]}]
         (let [h (if (zero? value) 0 (max 2 (long (* (- height 4) (/ value top)))))]
           [:rect.bar-value {:x (double (+ (* i step) 1)) :y (- height 1 h)
                             :width (double (max 1 (- step 2))) :height h}
            [:title (str label ": " value)]]))
       points)]
     [:table.sr-only
      [:caption title]
      [:tbody
       (for [{:keys [label value]} points
             :when (pos? value)]
         [:tr [:th {:scope "row"} label] [:td value]])]]]))
