;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.reports
  "Run reports: durations, backlog, flow heatmap, decisions and engine, over GET /api/reports.

   Each takes definition-key, definition-id (one version) and range (24h, 7d or 30d) in its URL;
   the backlog has no range, the heatmap also takes measure. The definition is a decision on the
   decisions page and a process on the others."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [wf.ui.api :as api]
            [wf.ui.render.page :as page]
            [wf.ui.render.poll :as poll]
            [wf.ui.svg.chart :as chart]
            [wf.ui.svg.diagram :as diagram]
            [wf.ui.views.batches :as batches]
            [wf.ui.views.components :as c]
            [wf.ui.views.definitions :as definitions])
  (:import (java.time Instant)
           (java.util Locale)))

(def ^:private backlog-seconds 30)

(def ^:private engine-seconds 30)

(def ^:private ranges [["24h" "Last 24 hours"] ["7d" "Last 7 days"] ["30d" "Last 30 days"]])

(def ^:private measures
  [["visits" "Visits"] ["open" "Open now"] ["incidents" "Incidents"] ["median" "Median time"]])

(def ^:private pages
  [["durations" "Durations" "/reports"]
   ["backlog" "Backlog" "/reports/backlog"]
   ["heatmap" "Flow heatmap" "/reports/heatmap"]
   ["decisions" "Decisions" "/reports/decisions"]
   ["engine" "Engine" "/reports/engine"]])

(defn- kind-of
  "The kind of definition a page reports on."
  [page]
  (if (= "decisions" page) "decision" "process"))

(defn duration
  "Whole milliseconds in words."
  [ms]
  (when ms
    (let [ms (long ms)
          s (quot ms 1000)]
      (cond
        (< ms 1000) (str ms " ms")
        (< s 60) (String/format Locale/ROOT "%.1f s" (object-array [(/ (quot ms 100) 10.0)]))
        (< s 3600) (str (quot s 60) " min " (rem s 60) " s")
        (< s 86400) (str (quot s 3600) " h " (quot (rem s 3600) 60) " min")
        :else (str (quot s 86400) " d " (quot (rem s 86400) 3600) " h")))))

(defn- timed
  "A duration cell; the title has the exact figure."
  [ms]
  (when ms
    [:span {:title (str (long ms) " ms")} (duration ms)]))

;;; The filter bar

(defn- definitions-list
  [{:keys [api]} kind query]
  (:items (api/fetch! api "/api/definitions" (assoc query "kind" kind "limit" 1000))))

(defn- chosen
  "What the URL picks, as far as the core lets the caller see it. An id of another key than the one
   given is dropped: the key was just changed. :unknown? when the id names nothing to show, so that
   the report is not silently widened."
  [{:keys [api] :as ctx} kind params]
  (let [id (not-empty (get params "definition-id"))
        found (when (and id (parse-uuid id))
                (api/fetch-optional api (str "/api/definitions/" id) nil))
        usable (when (= kind (:kind found)) found)
        k (or (not-empty (get params "definition-key")) (:model-key usable))
        one (when (= k (:model-key usable)) usable)]
    {:kind kind
     :key k
     :definition one
     :unknown? (boolean (and id (not usable)))
     :versions (when k (sort-by :version > (definitions-list ctx kind {"model-key" k})))
     :range (get (into #{} (map first) ranges) (get params "range") "7d")
     :measure (get (into #{} (map first) measures) (get params "measure") "visits")}))

(defn- state
  "The choice as URL parameters; defaults are left out."
  [{k :key :keys [definition] r :range}]
  {"definition-key" k
   "definition-id" (:definition-id definition)
   "range" (when (not= "7d" r) r)})

(defn- core-filters
  [{k :key :keys [definition]}]
  (cond
    definition {"definition-id" (str (:definition-id definition))}
    k {"definition-key" k}
    :else {}))

(defn- select
  [label named current options]
  [:label label " "
   [:select {:name named}
    (for [[v l] options]
      [:option {:value v :selected (= (str v) (str current))} l])]])

(defn- definition-name
  [{n :name :keys [model-key version]}]
  (str (or n model-key "none") (when version (str " v" version))))

(defn- filter-bar
  [ctx page path {k :key :keys [kind definition versions measure] r :range}]
  (let [latest (definitions-list ctx kind {"latest" "true"})
        known (into (sorted-map) (map (fn [d] [(:model-key d) (or (:name d) (:model-key d))])) latest)
        known (cond-> known (and k (not (known k))) (assoc k k))]
    [:form.filters {:method "get" :action (c/href ctx path) :role "search"}
     (select (if (= "decision" kind) "Decision" "Definition") "definition-key" k
             (cons ["" (if (= "decision" kind) "Choose one" "All definitions")]
                   (sort-by (comp str/lower-case second) known)))
     (when k
       (select "Version" "definition-id" (:definition-id definition)
               (cons ["" (if (#{"heatmap" "decisions"} page) "Latest" "All versions")]
                     (for [d versions] [(:definition-id d) (str "v" (:version d))]))))
     (when (not= "backlog" page)
       (select "Range" "range" r ranges))
     (when (= "heatmap" page)
       (select "Shade by" "measure" measure measures))
     [:button {:type "submit"} "Show"]]))

(defn- screen
  "body is called with the choice when it names something to report on."
  [ctx req page body]
  (let [kind (kind-of page)
        choice (chosen ctx kind (c/params req))
        [_ title path] (first (filter #(= page (first %)) pages))
        shown (if (:unknown? choice)
                {:content [:p.problem {:role "alert"}
                           (str "No such " kind " definition, or you may not read it.")]}
                (body choice))]
    {:title (str title " report")
     :active "/reports"
     :region (:region shown)
     :content (list [:h1 "Reports"]
                    [:nav.tabs {:aria-label "Reports"}
                     (for [[k label to] pages]
                       ;; a definition means nothing to a page of the other kind
                       (c/link ctx {:id (str "report-" k) :aria-current (when (= k page) "page")}
                               to (cond-> (state choice)
                                    (not= kind (kind-of k)) (select-keys ["range"]))
                               label))]
                    (filter-bar ctx page path choice)
                    (:content shown))}))

(defn- period
  [said {:keys [from to]}]
  (c/instants said {"from" (str from) "to" (str to)} "from" "to"))

;;; Durations

(def ^:private spread-note
  [:p.muted "Bars show p50, p90 and p95, darkest to lightest."])

(defn- largest
  [items]
  (reduce max 0 (keep :p95 items)))

(defn- version-table
  [ctx choice items]
  (let [top (largest items)]
    (c/table
     {:caption "Run durations by version" :empty "No completed run you can see in this range."}
     ["Definition" "Version" "Runs" "p50" "p90" "p95" "Spread"]
     (for [{:keys [definition-id definition-key version p50 p90 p95] n :name :as item}
           items]
       [(c/link ctx {:id (str "version-" definition-id)} "/reports"
                (assoc (state choice) "definition-key" definition-key "definition-id" definition-id)
                (or n definition-key))
        version (:count item) (timed p50) (timed p90) (timed p95) (chart/spread item top)]))))

(defn- day
  [time]
  (subs (str time) 0 10))

(defn- trend
  [points]
  (let [points (for [p points] (assoc p :label (day (:time p))))]
    [:section
     [:h2 "Trend by day (UTC)"]
     [:div.trends
      (chart/lines {:title "Run duration" :format duration} points)
      (chart/bars {:title "Runs completed" :class "good"}
                  (for [p points] {:label (:label p) :value (:count p)}))]
     [:details.figures
      [:summary "Figures by day"]
      (c/table {:caption "Run durations by day"}
               ["Day" "Runs" "p50" "p90" "p95"]
               (for [{:keys [label p50 p90 p95] :as p} points]
                 [label (:count p) (timed p50) (timed p90) (timed p95)]))]]))

(defn- step-label
  "A multi-instance body shares its activity's name."
  [names process-step-id said]
  (let [element (diagram/step-id process-step-id)]
    (str (or said (get names element) element)
         (when (not= element process-step-id) " (all instances)"))))

(defn- elements-of
  "The elements of a definition; nil when it may not be read."
  [{:keys [api]} definition-id]
  (:elements (api/fetch-optional api (str "/api/definitions/" definition-id "/elements") nil)))

(defn- names-of
  [elements]
  (into {} (keep (fn [e] (when (:name e) [(:id e) (:name e)]))) elements))

(defn- step-table
  [{:keys [api] :as ctx} {r :range} {:keys [definition-id] :as d}]
  (let [{:keys [items]} (api/fetch! api "/api/reports/step-percentiles"
                                    {"definition-id" (str definition-id) "range" r})
        top (largest items)
        elements (elements-of ctx definition-id)
        names (names-of elements)
        types (into {} (map (juxt :id :type)) elements)]
    [:section
     [:h2 "Steps of " (definition-name d) ", slowest first"]
     (c/table
      {:caption "Step durations" :empty "No completed step you can see in this range."}
      ["Step" "Type" "Completed" "p50" "p90" "p95" "Spread"]
      (for [{:keys [process-step-id p50 p90 p95] n :name :as item} items]
        [(step-label names process-step-id n) (c/step-type-label types item) (:count item)
         (timed p50) (timed p90) (timed p95) (chart/spread item top)]))]))

(defn durations
  [{:keys [api] :as ctx} req]
  (screen
   ctx req "durations"
   (fn [{:keys [definition versions] r :range :as choice}]
     (let [{:keys [items] points :trend :as report}
           (api/fetch! api "/api/reports/run-percentiles" (assoc (core-filters choice) "range" r))
           one (or definition (first versions))]
       {:content
        (list (period "Runs ended" report)
              spread-note
              (version-table ctx choice items)
              (when (seq items) (trend points))
              (when one (step-table ctx choice one)))}))))

;;; Backlog

(def ^:private buckets
  "[figure label boundary-from boundary-to]; from is inclusive, to exclusive."
  [[:under-1h "Under 1 h" :hour nil]
   [:from-1h "1 to 24 h" :day :hour]
   [:from-24h "1 to 7 days" :week :day]
   [:over-7d "Over 7 days" nil :week]
   [:total "Total" nil nil]])

(def ^:private sections
  [["run" "Runs"] ["task" "Human tasks"] ["job" "Jobs"] ["external-task" "External tasks"]])

(defn- list-of
  "[path parameters from-key to-key] of the list that shows a row; tasks have none."
  [{:keys [kind job-kind definition-id process-step-id]}]
  (let [ids {"definition-id" definition-id "process-step-id" process-step-id}]
    (case (name kind)
      "run" ["/runs" (assoc ids "status" "open" "process-step-id" nil)
             "started-at-from" "started-at-to"]
      "job" ["/jobs" (assoc ids "kind" (some-> job-kind name)) "created-at-from" "created-at-to"]
      "external-task" ["/external-tasks" ids "created-at-from" "created-at-to"]
      nil)))

(defn- figure
  [ctx boundaries {:keys [kind job-kind definition-id process-step-id] :as row}
   [k label from to]]
  (let [n (get row k 0)
        [path query from-key to-key] (list-of row)]
    (if (and path (pos? n))
      [:a {:id (str/join "-" ["backlog" (name kind) (some-> job-kind name) definition-id
                              process-step-id (name k)])
           :href (c/href ctx path (cond-> query
                                    from (assoc from-key (get boundaries from))
                                    to (assoc to-key (get boundaries to))))
           :aria-label (str n ", " label ", show in the list")}
       n]
      n)))

(defn- step-names
  "{definition-id {step-id name}} of the definitions of rows with a step."
  [ctx rows]
  (into {}
        (map (fn [id] [id (names-of (elements-of ctx id))]))
        (distinct (for [r rows :when (and (:process-step-id r) (:definition-id r))]
                    (:definition-id r)))))

(defn- definition-cell
  [ctx {:keys [definition-id definition-key version] n :name}]
  (let [said (definition-name {:name n :model-key definition-key :version version})]
    (if definition-id
      [:a {:href (c/href ctx (str "/definitions/" definition-id))} said]
      said)))

(defn- backlog-section
  [ctx boundaries names [kind title] rows]
  (let [steps? (not= "run" kind)
        job? (= "job" kind)]
    [:section
     [:h2 title " (" (reduce + 0 (map :total rows)) " open)"]
     (c/table
      {:caption title :empty "Nothing open that you can see."}
      (concat (when job? ["Job kind"]) ["Definition"] (when steps? ["Step"])
              (map second buckets))
      (for [{:keys [job-kind definition-id process-step-id] :as row} rows]
        (vec (concat
              (when job? [(some-> job-kind name)])
              [(definition-cell ctx row)]
              (when steps?
                [(when process-step-id
                   (step-label (get names definition-id) process-step-id nil))])
              (map #(figure ctx boundaries row %) buckets)))))]))

(defn backlog
  [{:keys [api] :as ctx} req]
  (screen
   ctx req "backlog"
   (fn [choice]
     (let [{:keys [as-of boundaries items]}
           (api/fetch! api "/api/reports/backlog" (core-filters choice))
           names (step-names ctx items)
           by-kind (group-by (comp name :kind) items)
           ;; the age boundaries move with every call, so only the counts make a change
           region (poll/region
                   ctx req {:id "backlog" :seconds backlog-seconds :live? true
                            :announce "Backlog updated" :version items}
                   (list
                    [:p.muted "Ages as of " (page/time-el (Instant/parse (str as-of))) "."]
                    (for [s sections]
                      (backlog-section ctx boundaries names s (get by-kind (first s))))))]
       {:region region
        :content (list [:p.muted "Open work by age. Human tasks have no list to link to yet."]
                       region)}))))

;;; Flow heatmap

(defn- by-element
  "One row per drawn element: the activity's own where a multi-instance body shares it."
  [items]
  (into {}
        (map (juxt (comp diagram/step-id :process-step-id) identity))
        (sort-by #(if (str/includes? (:process-step-id %) "#") 0 1) items)))

(defn- heat
  "The overlay of wf.ui.svg.diagram."
  [items names measure label]
  (let [k (keyword measure)
        rows (into {} (filter (comp pos? #(or % 0) k val)) (by-element items))
        top (reduce max 1 (map k (vals rows)))
        shown (if (= :median k) duration str)]
    (into {}
          (map (fn [[id row]]
                 (let [v (k row)]
                   [id {:share (/ (double v) top)
                        :figure (shown v)
                        :title (str (get names id id) ": " (str/lower-case label) " " (shown v))}])))
          rows)))

(defn- heat-table
  [items names measure]
  (let [k (keyword measure)]
    (c/table
     {:caption "Step figures" :empty "No step activity you can see in this range."}
     ["Step" "Visits" "Open now" "Incidents" "Median time"]
     (for [{:keys [process-step-id visits incidents median] :as row}
           (sort-by (juxt #(- (or (k %) 0)) :process-step-id) items)]
       [(step-label names process-step-id nil) visits (:open row) incidents (timed median)]))))

(defn heatmap
  [{:keys [api] :as ctx} req]
  (screen
   ctx req "heatmap"
   (fn [{:keys [definition versions measure] r :range k :key}]
     (if-let [{:keys [definition-id] :as d} (or definition (first versions))]
       (let [{:keys [items] :as report}
             (api/fetch! api "/api/reports/step-heat"
                         {"definition-id" (str definition-id) "range" r})
             names (names-of (elements-of ctx definition-id))
             drawing (definitions/drawing-of ctx d)
             label (second (first (filter #(= measure (first %)) measures)))]
         {:content
          (list
           [:h2 (definition-name d)]
           (period "Counted" report)
           (if drawing
             (list
              [:p.muted "Darker shading is a higher figure: " (str/lower-case label) "."]
              (diagram/view drawing {:id definition-id
                                     :label (str "Heatmap of " (definition-name d))
                                     :heat (heat items names measure label)}))
             [:p.muted "This model has no diagram layout."])
           (heat-table items names measure))})
       {:content [:p.muted (if k
                             "No version of this process definition that you may read."
                             "Choose a definition to see its heatmap.")]}))))

;;; Decisions

(defn- value-text
  "Strings as they are, anything else as JSON, so that null and lists are told apart from text."
  [v]
  (if (string? v) v (json/write-json-str v)))

(defn- counted
  "Rows of a label, a count and its bar against the largest."
  [caption columns rows]
  (let [top (reduce max 1 (map :count rows))]
    (c/table
     {:caption caption :empty "Nothing to show."}
     (conj columns "Share")
     (for [{:keys [cells] n :count} rows]
       (conj (vec cells) n (chart/share n top))))))

(defn- output-section
  [{:keys [id label values other] n :name}]
  (let [said (or (not-empty label) (not-empty n) id)]
    [:section
     [:h2 "Values of " said]
     (counted (str "Values of " said) ["Value" "Type" "Count"]
              (for [{v :value t :type n :count} values]
                {:cells [(value-text v) t] :count n}))
     (when (pos? other)
       [:p.muted "Other values: " other "."])]))

(defn- evaluations
  [days]
  (let [points (for [d days] {:label (day (:time d)) :value (:count d)})]
    [:section
     [:h2 "Evaluations by day (UTC)"]
     [:div.trends (chart/bars {:title "Evaluations" :class "good"} points)]
     [:details.figures
      [:summary "Figures by day"]
      (c/table {:caption "Evaluations by day"}
               ["Day" "Evaluations"]
               (for [{:keys [label value]} points] [label value]))]]))

(defn decisions
  [{:keys [api] :as ctx} req]
  (screen
   ctx req "decisions"
   (fn [{:keys [definition versions] r :range k :key}]
     (if-let [{:keys [definition-id] :as d} (or definition (first versions))]
       (let [{:keys [days rules outputs truncated] n :evaluations seen :read :as report}
             (api/fetch! api "/api/reports/decision-outcomes"
                         {"definition-id" (str definition-id) "range" r})]
         {:content
          (list
           [:h2 (definition-name d)]
           (period "Evaluated" report)
           (if (zero? n)
             [:p.muted "No evaluation you can see in this range."]
             (list
              (when truncated
                [:p.notice "Rule hits and output values cover the newest " seen " of " n
                 " evaluations. The figures by day cover all of them."])
              (evaluations days)
              [:section
               [:h2 "Hits per rule"]
               (if (seq rules)
                 (counted "Hits per rule" ["Rule" "Hits"]
                          (for [{:keys [rule-id] n :count} rules] {:cells [rule-id] :count n}))
                 [:p.muted "No rule was hit: a literal expression has none."])]
              (map output-section outputs))))})
       {:content [:p.muted (if k
                             "No version of this decision that you may read."
                             "Choose a decision to see its outcomes.")]}))))

;;; Engine

(defn- moment
  "An hour or day of the range, in UTC."
  [unit time]
  (let [s (str time)]
    (if (= "day" unit) (day s) (str (subs s 0 10) " " (subs s 11 16)))))

(defn- throughput
  [{:keys [unit items]}]
  (let [points (for [p items] (assoc p :label (moment unit (:time p))))
        by (if (= "day" unit) "day" "hour")]
    [:section
     [:h2 "Jobs by " by " (UTC)"]
     [:div.trends
      (chart/bars {:title "Jobs completed" :class "good"}
                  (for [p points] {:label (:label p) :value (:completed p)}))
      (chart/bars {:title "Jobs failed" :class "bad"}
                  (for [p points] {:label (:label p) :value (:failed p)}))
      (chart/lines {:title "Time from due to completion" :format duration :series [:p50 :p95]}
                   points)]
     ;; not in <details>: a poll would close it
     (c/table {:caption (str "Jobs by " by) :empty "No job was completed or failed in this range."}
              [(str/capitalize by) "Completed" "Failed" "p50" "p95"]
              (for [{:keys [label completed failed p50 p95]} points
                    :when (pos? (+ completed failed))]
                [label completed failed (timed p50) (timed p95)]))]))

(defn- batch-section
  [ctx items more]
  [:section
   [:h2 "Running batches"]
   (c/table {:caption "Running batches" :empty "No batches are running."}
            ["Batch" "Type" "State" "Progress" "Failed" "Started"]
            (for [{:keys [batch-id type failed-jobs started-at] :as b} items]
              [[:a {:id (str "batch-" batch-id) :href (c/href ctx (str "/batches/" batch-id))}
                (c/short-id batch-id)]
               type (batches/state b) (batches/progress b) failed-jobs (page/time-el started-at)]))
   (when more
     [:p [:a {:id "all-batches" :href (c/href ctx "/batches")} "All batches"]])])

(defn engine
  [{:keys [api] :as ctx} req]
  (screen
   ctx req "engine"
   (fn [{r :range :as choice}]
     (let [report (api/fetch! api "/api/reports/job-throughput"
                              (assoc (core-filters choice) "range" r))
           {:keys [items] more :next} (api/fetch! api "/api/batches" {"limit" 20})
           ;; the window moves with every call, so only the figures make a change
           region (poll/region
                   ctx req {:id "engine" :seconds engine-seconds :live? true
                            :announce "Engine figures updated" :version [(:items report)
                                                                         (mapv (juxt :batch-id :suspended :total-jobs
                                                                                     :remaining-jobs :failed-jobs)
                                                                               items)
                                                                         (some? more)]}
                   (list
                    (period "Counted" report)
                    (throughput report)
                    (batch-section ctx items more)))]
       {:region region
        :content (list [:p.muted "Jobs of runs hidden from history count too. Batches are not"
                        " narrowed by the definition."]
                       region)}))))
