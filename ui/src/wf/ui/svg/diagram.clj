;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.svg.diagram
  "A process diagram as SVG, from the elements of GET /api/definitions/{id}/diagram.

   (cache) makes a store of base drawings keyed by definition id, whose content never changes.
   The caller must have been answered by the core for that definition before (drawing ...) is
   called: a cached drawing is served without asking again.

   (drawing cache definition-id load) returns {:box :svg :names}, or nil when the definition has
   no layout; load fetches the elements on a miss.
   (view drawing opts) puts overlays on it: opts {:id :open {step-id n} :incidents {step-id n}
   :heat {step-id {:share 0..1 :figure :title}} :label}. Pan and zoom are in app.js, which keys the view box on data-diagram."
  (:require [clojure.string :as str]
            [hiccup2.core :as h])
  (:import (java.util Locale)))

(def ^:private max-cached 200)

(defn cache
  []
  (atom {}))

(defn step-id
  "The element a step is drawn at: a multi-instance body is drawn as its activity."
  [process-step-id]
  (some-> process-step-id (str/replace #"#.*$" "")))

(def ^:private events
  #{:start-event :end-event :intermediate-catch-event :intermediate-throw-event :boundary-event})

(def ^:private gateway-marks
  {:exclusive-gateway "\u00d7" :parallel-gateway "+" :inclusive-gateway "\u25cb"
   :event-based-gateway "\u2b20" :complex-gateway "\u2733"})

(def ^:private containers #{:sub-process :event-sub-process :transaction})

(def ^:private task-marks
  {:user-task "user" :service-task "service" :send-task "send" :receive-task "receive"
   :script-task "script" :business-rule-task "rule" :manual-task "manual" :call-activity "call"})

(defn- coordinate
  "Whole numbers without the .0 the model's doubles print with."
  [x]
  (let [n (long x)]
    (if (== n x) n x)))

(defn- wrap-words
  "Lines of about n characters, at most `lines`."
  [text n lines]
  (let [words (mapcat #(map (partial apply str) (partition-all n %))
                      (str/split (str/trim text) #"\s+"))
        out (reduce (fn [acc word]
                      (let [line (peek acc)]
                        (if (and line (<= (+ (count line) 1 (count word)) n))
                          (conj (pop acc) (str line " " word))
                          (conj acc word))))
                    []
                    words)]
    (if (> (count out) lines)
      (conj (vec (take (dec lines) out)) (str (nth out (dec lines)) "\u2026"))
      out)))

(defn- text
  [class x y lines]
  [:text {:class class :x x :y y :text-anchor "middle"}
   (map-indexed (fn [i line] [:tspan {:x x :dy (if (zero? i) 0 13)} line]) lines)])

(defn- outside-label
  "Below the shape, or where the diagram put the label."
  [{:keys [name label bounds waypoints]}]
  (when name
    (let [{:keys [x y width height]} (or label bounds)
          [x y] (cond
                  label [(+ x (quot width 2)) (+ y 10)]
                  bounds [(+ x (quot width 2)) (+ y height 14)]
                  :else (let [[a b] (nth waypoints (quot (dec (count waypoints)) 2))
                              [c d] (nth waypoints (inc (quot (dec (count waypoints)) 2)) [a b])]
                          [(quot (+ a c) 2) (- (quot (+ b d) 2) 5)]))]
      (text "d-label" x y (wrap-words name 18 3)))))

(defn- arrow
  [[x1 y1] [x2 y2]]
  (let [angle (Math/atan2 (- y2 y1) (- x2 x1))
        corner (fn [turn]
                 (let [a (+ angle turn)]
                   (format "%.1f,%.1f" (double (- x2 (* 10 (Math/cos a))))
                           (double (- y2 (* 10 (Math/sin a)))))))]
    [:polygon.d-arrow {:points (str x2 "," y2 " " (corner 0.4) " " (corner -0.4))}]))

(defn- shape
  [{:keys [type name bounds waypoints] :as element}]
  (if waypoints
    (when (< 1 (count waypoints))
      [:g.d-edge
       [:polyline.d-flow {:points (str/join " " (map (fn [[x y]] (str x "," y)) waypoints))}]
       (arrow (nth waypoints (- (count waypoints) 2)) (peek waypoints))
       (outside-label element)])
    (when bounds
      (let [{:keys [x y width height]} bounds
            cx (coordinate (+ x (/ width 2)))
            cy (coordinate (+ y (/ height 2)))
            r (coordinate (/ (min width height) 2))]
        [:g.d-node
         (cond
           (events type)
           (list [:circle {:class (if (= :end-event type) "d-shape d-end" "d-shape") :cx cx :cy cy :r r}]
                 (when (#{:intermediate-catch-event :intermediate-throw-event :boundary-event} type)
                   [:circle.d-shape {:cx cx :cy cy :r (- r 3)}])
                 (outside-label element))
           (gateway-marks type)
           (list [:polygon.d-shape {:points (str cx "," y " " (+ x width) "," cy " "
                                                 cx "," (+ y height) " " x "," cy)}]
                 (text "d-mark" cx (+ cy 7) [(gateway-marks type)])
                 (outside-label element))
           :else
           (list [:rect {:class (cond-> "d-shape"
                                  (= :call-activity type) (str " d-call")
                                  (= :event-sub-process type) (str " d-dashed")
                                  (containers type) (str " d-container"))
                         :x x :y y :width width :height height :rx 8}]
                 (when-let [mark (task-marks type)]
                   [:text.d-kind {:x (+ x 6) :y (+ y 12)} mark])
                 (when name
                   (let [lines (wrap-words name (max 6 (quot width 7)) (max 1 (quot (- height 16) 13)))
                         top (if (containers type) (+ y 16) (- (+ cy 4) (* 13/2 (dec (count lines)))))]
                     (text "d-name" cx (long top) lines)))))]))))

(defn- extent
  "[x y width height] around everything, with a margin for labels and badges."
  [elements]
  (let [points (mapcat (fn [{:keys [bounds label waypoints]}]
                         (concat waypoints
                                 (for [{:keys [x y width height]} [bounds label]
                                       :when x
                                       p [[x y] [(+ x width) (+ y height)]]]
                                   p)))
                       elements)
        ;; a minimum size, centred, so small models are not blown up to the page width
        span (fn [vs least]
               (let [lo (apply min vs)
                     hi (apply max vs)
                     size (max least (+ (- hi lo) 60))]
                 [(coordinate (quot (- (+ lo hi) size) 2)) size]))
        [x width] (span (map first points) 640)
        [y height] (span (map second points) 240)]
    [x y width height]))

(defn- tidy
  "Numbers shortened and waypoints as [x y]."
  [element]
  (let [box #(update-vals % coordinate)]
    (cond-> element
      (:bounds element) (update :bounds box)
      (:label element) (update :label box)
      (:waypoints element) (update :waypoints (partial mapv (fn [{:keys [x y]}]
                                                              [(coordinate x) (coordinate y)]))))))

(defn base
  "{:box :svg :bounds :names}, or nil without layout."
  [elements]
  (when (some #(or (:bounds %) (seq (:waypoints %))) elements)
    (let [elements (map tidy elements)
          ;; containers first, then edges, so that nothing hides under them
          rank #(cond (containers (:type %)) 0 (:waypoints %) 1 :else 2)]
      {:box (extent elements)
       :svg (str (h/html (map shape (sort-by (juxt rank :id) elements))))
       :bounds (into {} (keep (fn [e] (when (:bounds e) [(:id e) (:bounds e)]))) elements)
       :names (into {} (keep (fn [e] (when (:name e) [(:id e) (:name e)]))) elements)})))

(defn drawing
  [cache definition-id load]
  (let [k (str definition-id)
        found (get @cache k ::none)]
    (if (not= ::none found)
      found
      (let [made (base (load))]
        (swap! cache #(assoc (if (< (count %) max-cached) % {}) k made))
        made))))

(defn- overlay
  [{:keys [bounds names]} open incidents]
  (for [id (sort (distinct (concat (keys open) (keys incidents))))
        :let [{:keys [x y width height] :as b} (get bounds id)
              n (get open id 0)
              bad (get incidents id 0)]
        :when (and b (or (pos? n) (pos? bad)))]
    [:g {:class (if (pos? bad) "d-overlay d-bad" "d-overlay")}
     [:title (str (get names id id) ": " n " open"
                  (when (pos? bad) (str ", " bad (if (= 1 bad) " incident" " incidents"))))]
     [:rect.d-at {:x (- x 4) :y (- y 4) :width (+ width 8) :height (+ height 8) :rx 10}]
     ;; open steps are a round badge, incidents a triangle, so colour is not the only difference
     (when (pos? n)
       (let [cx (+ x width)]
         [:g.d-count
          [:circle {:cx cx :cy y :r 11}]
          [:text {:x cx :y (+ y 4) :text-anchor "middle"} n]]))
     (when (pos? bad)
       ;; bottom corner, clear of the task type in the top one
       (let [cy (+ y height)]
         [:g.d-incident
          [:polygon {:points (str x "," (- cy 14) " " (+ x 15) "," (+ cy 11) " "
                                  (- x 15) "," (+ cy 11))}]
          [:text {:x x :y (+ cy 7) :text-anchor "middle"} bad]]))]))

(defn- heat-overlay
  "One hue, darker for a larger share; the figure says the same in text. Opacity is kept low enough
   to read the step's name through it."
  [{:keys [bounds]} heat]
  (for [[id {:keys [share figure] said :title}] (sort-by key heat)
        :let [{:keys [x y width height] :as b} (get bounds id)]
        :when b
        :let [w (+ 10 (* 7 (count figure)))
              right (+ x width)]]
    [:g.d-heat
     [:title said]
     [:rect.d-shade {:x x :y y :width width :height height :rx 8
                     :fill-opacity (String/format Locale/ROOT "%.2f"
                                                  (object-array [(double (+ 0.08 (* 0.32 share)))]))}]
     [:g.d-figure
      [:rect {:x (- right (quot w 2)) :y (- y 10) :width w :height 18 :rx 9}]
      [:text {:x right :y (+ y 3) :text-anchor "middle"} figure]]]))

(defn- picks
  "Targets over the pickable shapes, inert until app.js runs; containers first, so that what is in
   them stays reachable."
  [{:keys [bounds names]} ids]
  [:g.d-picks
   (for [id (->> ids
                 (filter bounds)
                 (sort-by (fn [id] [(- (* (:width (bounds id)) (:height (bounds id)))) id])))
         :let [{:keys [x y width height]} (bounds id)]]
     [:rect.d-pick {:data-element id :data-name (get names id id)
                    :x (- x 2) :y (- y 2) :width (+ width 4) :height (+ height 4) :rx 9}
      [:title (get names id id)]])])

(defn view
  "pick is {:ids :modes}: the elements that can be chosen in the drawing, and what choosing does."
  [{:keys [box svg] :as drawing} {:keys [id open incidents heat label pick]}]
  (let [[_ _ width height] box
        view-box (str/join " " box)]
    [:figure.diagram
     (when pick
       [:fieldset.pick-modes {:hidden true}
        [:legend "Picking a step in the diagram"]
        (map-indexed (fn [i [v l]]
                       [:label [:input {:type "radio" :name "pick" :value v :checked (zero? i)}]
                        " " l])
                     (:modes pick))])
     [:div.tools
      (for [[act sign named] [["out" "\u2212" "Zoom out"] ["in" "+" "Zoom in"] ["fit" "Fit" "Fit to screen"]]]
        [:button {:type "button" :id (str "diagram-" act) :data-zoom act :aria-label named} sign])]
     [:svg {:id "diagram" :data-diagram (str id) :data-box view-box :viewBox view-box
            :width width :height height :tabindex "0" :role "group"
            :aria-label (str label ". Arrow keys move, plus and minus zoom, zero fits.")}
      ;; drawn and escaped by base
      (h/raw svg)
      ;; under the badges, so that they stay readable
      (when pick (picks drawing (:ids pick)))
      (overlay drawing open incidents)
      (when heat (heat-overlay drawing heat))]]))
