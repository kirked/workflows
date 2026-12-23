;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.svg.chart
  "Charts as SVG.

   (bars opts points) with points [{:label :value}] in time order. Each bar has a title, and the
   same numbers are in a table for screen readers.
   (spread row top) is one row's p50, p90 and p95 as nested bars, to stand beside its figures.
   (lines opts points) draws p50, p90 and p95 of points [{:label :p50 :p90 :p95}] in time order,
   gaps where a point has none; the caller shows the figures.
   (share n top) is one bar, for a count in a table."
  (:require [clojure.string :as str]))

(def ^:private width 480)
(def ^:private height 80)

(defn share
  "One bar for n against the largest, beside its figure."
  [n top]
  [:svg.spread {:viewBox "0 0 100 12" :preserveAspectRatio "none" :aria-hidden "true"}
   [:rect {:x 0 :y 0 :height 12 :width (long (Math/ceil (/ (* 100.0 n) (max 1 top))))}]])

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

(def ^:private percentiles [:p50 :p90 :p95])

(defn spread
  [row top]
  (let [share #(double (/ (* 100 (get row % 0)) (max 1 top)))]
    [:svg.spread {:viewBox "0 0 100 12" :preserveAspectRatio "none" :aria-hidden "true"}
     ;; widest first, so the shorter bars lie on top
     (for [k (reverse percentiles)]
       [:rect {:class (str "is-" (name k)) :x 0 :y 1 :width (share k) :height 10}])]))

(defn- runs-of
  "Stretches of adjacent [x value], broken at the points without one."
  [coords]
  (->> coords (partition-by (comp nil? second)) (filter (comp second first))))

(defn lines
  "opts: {:title :format :series}; format renders a value, series defaults to all three."
  [{:keys [title series] shown :format :or {series percentiles}} points]
  (let [values (for [p points, k series, :when (get p k)] (get p k))
        top (max 1 (reduce max 0 values))
        step (/ width (max 1 (count points)))
        x (fn [i] (double (+ (* i step) (/ step 2))))
        y (fn [v] (double (- height 4 (* (- height 8) (/ v top)))))]
    [:figure.chart.lines
     [:figcaption title (when (seq values) [:span.muted " (peak " (shown top) ")"])]
     [:svg {:viewBox (str/join " " [0 0 width height]) :preserveAspectRatio "none"
            :aria-hidden "true"}
      [:line.axis {:x1 0 :y1 (dec height) :x2 width :y2 (dec height)}]
      (for [k series
            :let [coords (map-indexed (fn [i p] [i (get p k)]) points)]]
        [:g {:class (str "is-" (name k))}
         (for [stretch (runs-of coords)]
           [:polyline {:points (str/join " " (for [[i v] stretch] (str (x i) "," (y v))))}])
         (for [[i v] coords
               :when v]
           ;; a zero length line, round capped: a dot that the stretched view box leaves round
           [:line.dot {:x1 (x i) :y1 (y v) :x2 (x i) :y2 (y v)}
            [:title (str (:label (nth points i)) " " (name k) ": " (shown v))]])])]
     [:ul.legend
      (for [k series]
        [:li {:class (str "is-" (name k))}
         [:svg {:viewBox "0 0 28 8" :aria-hidden "true"} [:line {:x1 1 :y1 4 :x2 27 :y2 4}]]
         " " (name k)])]]))
