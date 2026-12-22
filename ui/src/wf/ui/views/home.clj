;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.home
  "Home: run search, health counts, trends, definitions with problems and recent runs. Each
   part shows only what the caller may see, and recent runs need no more than a grant on runs."
  (:require [wf.ui.api :as api]
            [wf.ui.render.poll :as poll]
            [wf.ui.svg.chart :as chart]
            [wf.ui.views.components :as c]
            [wf.ui.views.runs :as runs])
  (:import (java.time Clock Duration Instant ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def ^:private hour
  (.withZone (DateTimeFormatter/ofPattern "MM-dd HH:00 'UTC'") ZoneOffset/UTC))

(def ^:private recent 10)

(defn- search
  [ctx]
  [:form.search {:method "get" :action (c/href ctx "/runs") :role "search"}
   [:label {:for "q"} "Find runs"]
   [:div
    [:input {:id "q" :name "q" :type "search" :autocomplete "off"
             :placeholder "Business key or run id"}]
    [:button {:type "submit"} "Search"]]])

(defn- incident-total
  [row]
  (reduce + 0 (map :count (:incidents row))))

(defn- tile
  [ctx label n path query class]
  [:li {:class (when (pos? n) class)}
   [:a {:href (c/href ctx path query)} [:strong n] [:span label]]])

(defn- counts
  [ctx rows completed]
  (let [total (fn [k] (reduce + 0 (map k rows)))]
    [:ul.tiles
     (tile ctx "Open runs" (total :instances) "/runs" {"status" "open"} nil)
     (tile ctx "Incidents" (reduce + 0 (map incident-total rows)) "/incidents" nil "bad")
     (tile ctx "Failed jobs" (total :failed-jobs) "/jobs" nil "bad")
     (tile ctx "Suspended" (total :suspended) "/runs" {"status" "suspended"} "warn")
     (when completed
       (tile ctx "Completed in 24 h" completed "/runs" {"status" "completed" "since" "24h"} nil))]))

(defn- trends
  [items]
  (let [points (fn [k] (map (fn [i] {:label (.format ^DateTimeFormatter hour (Instant/parse (:time i)))
                                     :value (k i)})
                            items))]
    [:section.trends
     [:h2 "Last 24 hours"]
     (chart/bars {:title "Completed runs" :class "good"} (points :completed))
     (chart/bars {:title "New incidents" :class "bad"} (points :incidents))]))

(defn- problems
  [ctx rows]
  (let [bad (->> rows
                 (filter #(or (pos? (:failed-jobs %)) (seq (:incidents %))))
                 (sort-by (juxt (comp - incident-total) (comp - :failed-jobs))))]
    [:section
     [:h2 "Definitions with problems"]
     (c/table
      {:caption "Definitions with problems" :empty "No incidents or failed jobs."}
      ["Definition" "Version" "Open runs" "Incidents" "Failed jobs"]
      (for [{:keys [definition-id version instances failed-jobs] k :key n :name :as row} (take recent bad)]
        [[:a {:id (str "problem-" definition-id)
              :href (c/href ctx (str "/definitions/" definition-id))} (or n k)]
         version instances (incident-total row) failed-jobs]))]))

(defn page
  [{:keys [api ^Clock clock poll-seconds] :as ctx} req]
  (let [now (.truncatedTo (.instant clock) ChronoUnit/HOURS)
        rows (:items (api/fetch-optional api "/api/reports/definition-statistics"
                                         {"failed-jobs" "true" "incidents" "all"}))
        items (:items (api/fetch-optional api "/api/reports/trends"
                                          {"unit" "hour"
                                           "from" (str (.minus now (Duration/ofHours 23)))
                                           "to" (str (.plus now (Duration/ofHours 1)))}))
        latest (:items (api/fetch-optional api "/api/runs" {"limit" recent}))
        completed (when items (reduce + 0 (map :completed items)))
        activity? (some (fn [i] (pos? (+ (:completed i) (:incidents i)))) items)
        body (list
              (when (seq rows) (counts ctx rows completed))
              (when (and items (or (seq rows) activity?)) (trends items))
              (when (seq rows) (problems ctx rows))
              (cond
                (seq latest) [:section
                              [:h2 "Recent runs"]
                              (runs/runs-table ctx latest "recent")
                              [:p [:a {:id "all-runs" :href (c/href ctx "/runs")} "All runs"]]]
                (empty? rows) [:p.empty
                               "There is nothing here you can see yet. Runs and definitions appear "
                               "once they exist and you have been given access to them."]
                :else [:p.empty.muted "No runs yet."]))
        region (poll/region ctx req {:id "overview" :seconds (* 6 poll-seconds) :live? true} body)]
    {:title "Home"
     :active "/"
     :region region
     :content (list [:h1.sr-only "Home"] (search ctx) region)}))
