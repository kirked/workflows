;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.runs
  "Runs: the filtered list and one run with its diagram and tabs.

   The list takes q (business key, or a run id), status, definition-id, definition-key,
   variable and value, from and to (dates, UTC, of the start), started-at-from and started-at-to
   (instants, when no date is given), since=24h (of the end) and after."
  (:require [clojure.string :as str]
            [wf.ui.api :as api]
            [wf.ui.render.page :as page]
            [wf.ui.render.poll :as poll]
            [wf.ui.svg.diagram :as diagram]
            [wf.ui.views.bulk :as bulk]
            [wf.ui.views.components :as c]
            [wf.ui.views.definitions :as definitions]
            [wf.ui.views.error :as error]
            [wf.ui.views.repair :as repair])
  (:import (java.time Clock Duration LocalDate)))

(defn- definitions-of
  "{definition-id row} of those the caller may read."
  [{:keys [api]} rows]
  (into {}
        (keep (fn [id]
                (when-let [d (api/fetch-optional api (str "/api/definitions/" id) nil)]
                  [id d])))
        (distinct (keep :definition-id rows))))

(defn- definition-label
  [ctx definitions definition-id]
  (if-let [{:keys [model-key version] n :name} (get definitions definition-id)]
    [:a {:href (c/href ctx (str "/definitions/" definition-id))} (or n model-key) " v" version]
    [:span.muted (c/short-id definition-id)]))

(defn- run-link
  [ctx id-prefix {:keys [run-id business-key]}]
  [:a {:id (str id-prefix "-" run-id) :href (c/href ctx (str "/runs/" run-id))}
   (or (not-empty business-key) (c/short-id run-id))])

(defn runs-table
  "Rows of GET /api/runs; id-prefix keeps the link ids of two tables apart."
  [ctx rows id-prefix]
  (let [definitions (definitions-of ctx rows)]
    (c/table
     {:caption "Runs" :empty "No runs match."}
     ["Run" "Definition" "Status" "Started" "Ended"]
     (for [{:keys [definition-id status started-at ended-at] :as r} rows]
       [(run-link ctx id-prefix r) (definition-label ctx definitions definition-id)
        (c/status-badge status) (page/time-el started-at) (page/time-el ended-at)]))))

;;; List

(def ^:private statuses
  [["" "Any"] ["open" "Open"] ["active" "Active"] ["suspended" "Suspended"]
   ["completed" "Completed"] ["canceled" "Canceled"] ["failed" "Failed"]])

(defn- day
  "Midnight UTC after adding days to a yyyy-mm-dd date, or nil."
  [s days]
  (try
    (str (.plusDays (LocalDate/parse (str s)) days) "T00:00:00Z")
    (catch Exception _ nil)))

(defn query-of
  "The core's parameters for the screen's."
  [{:keys [^Clock clock]} {:strs [q status definition-id definition-key variable value from to
                                  started-at-from started-at-to since after]}]
  (cond-> {}
    (seq q) (assoc "business-key-like" (str "%" q "%"))
    (= "open" status) (assoc "open" "true")
    (and (seq status) (not= "open" status)) (assoc "status" status)
    (seq definition-id) (assoc "definition-id" definition-id)
    (seq definition-key) (assoc "definition-key" definition-key)
    (seq variable) (assoc "variable" (str variable ":eq:" value))
    (seq started-at-from) (assoc "started-at-from" started-at-from)
    (seq started-at-to) (assoc "started-at-to" started-at-to)
    (day from 0) (assoc "started-at-from" (day from 0))
    (day to 1) (assoc "started-at-to" (day to 1))
    (= "24h" since) (assoc "ended-at-from" (str (.minus (.instant clock) (Duration/ofHours 24))))
    (seq after) (assoc "after" after)))

(defn- filters
  [ctx {:strs [q status definition-id definition-key variable value from to since
               started-at-from started-at-to]}]
  [:form.filters {:method "get" :action (c/href ctx "/runs") :role "search"}
   [:label "Business key or run id " [:input {:name "q" :type "search" :value q}]]
   [:label "Status "
    [:select {:name "status"}
     (for [[v l] statuses]
       [:option {:value v :selected (= v (str status))} l])]]
   [:label "Definition key " [:input {:name "definition-key" :value definition-key}]]
   [:label "Variable " [:input {:name "variable" :value variable}]]
   [:label "equals " [:input {:name "value" :value value}]]
   [:label "Started from " [:input {:name "from" :type "date" :value from}]]
   [:label "to " [:input {:name "to" :type "date" :value to}]]
   (when definition-id [:input {:type "hidden" :name "definition-id" :value definition-id}])
   (when since [:input {:type "hidden" :name "since" :value since}])
   (when (seq started-at-from)
     [:input {:type "hidden" :name "started-at-from" :value started-at-from}])
   (when (seq started-at-to) [:input {:type "hidden" :name "started-at-to" :value started-at-to}])
   [:button {:type "submit"} "Filter"]
   [:a {:href (c/href ctx "/runs")} "Clear"]])

(defn index
  [{:keys [api] :as ctx} req]
  (let [{:strs [q] :as query} (c/params req)
        id (parse-uuid (str/trim (str q)))]
    (if (and id (api/fetch-optional api (str "/api/runs/" id) nil))
      {:redirect (c/href ctx (str "/runs/" id))}
      (let [{:keys [error message body]} (api {:method :get :path "/api/runs" :query (query-of ctx query)})
            {:keys [items] more :next} body]
        (when (and error (not= :invalid error))
          (throw (ex-info (str message) {:wf.ui.api/failed {:error error :message message}})))
        {:title "Runs"
         :active "/runs"
         :content (list [:h1 "Runs"]
                        (filters ctx query)
                        (c/instants "Started" query "started-at-from" "started-at-to")
                        (if error
                          [:p.problem {:role "alert"} message]
                          (list (bulk/links ctx query)
                                (runs-table ctx items "run")
                                (c/pager ctx "/runs" query more))))}))))

;;; One run

(def ^:private tab-labels
  [["steps" "Steps"] ["variables" "Variables"] ["tasks" "Tasks"] ["jobs" "Jobs"]
   ["incidents" "Incidents"] ["events" "Events"]])

(def ^:private long-text 2000)

(defn- shown
  "Untrusted text; hiccup escapes it."
  [s]
  (let [s (str s)]
    (if (< long-text (count s))
      [:pre {:tabindex "0" :role "region" :aria-label "Long value"}
       (subs s 0 long-text) "\u2026"]
      [:span.value s])))

(defn- variable-value
  [ctx {:keys [type value file-id filename mime size]}]
  (cond
    (= :file type) (list [:a {:id (str "file-" file-id) :href (c/href ctx (str "/files/" file-id))
                              :download true}
                          (or (not-empty filename) "file")]
                         [:span.muted " " mime (when size (str ", " size " bytes"))])
    (nil? value) [:span.muted "null"]
    (bytes? value) [:span.muted (alength ^bytes value) " bytes"]
    (coll? value) (shown (pr-str value))
    (inst? value) (page/time-el value)
    :else (shown value)))

(defn- step-name
  [drawing {:keys [process-step-id step-name]}]
  (or step-name
      (get (:names drawing) (diagram/step-id process-step-id))
      process-step-id))

(defn- page-of
  [{:keys [api]} resource run-id {:strs [after]}]
  (api/fetch! api (str "/api/" resource) {"run-id" (str run-id) "after" after}))

(defmulti ^:private tab-content
  (fn [_ctx _view tab] tab))

(defmethod tab-content "steps"
  [ctx {:keys [run query drawing]} _]
  (let [{:keys [items] more :next} (page-of ctx "steps" (:run-id run) query)
        types (when (some #(= "activity" (:step-type %)) items)
                (into {} (map (juxt :id :type))
                      (repair/elements-of ctx (:definition-id run))))]
    [(c/table {:caption "Steps" :empty "No steps."}
              ["Step" "Type" "Status" "Started" "Ended"]
              (for [{:keys [status started-at ended-at] :as s} items]
                [(step-name drawing s) (c/step-type-label types s) (some-> status name)
                 (page/time-el started-at) (page/time-el ended-at)]))
     more]))

(defmethod tab-content "variables"
  [ctx {:keys [run query editable? path]} _]
  (let [{:keys [items] more :next} (page-of ctx "variables" (:run-id run) query)]
    [(c/table {:caption "Variables" :empty "No variables."}
              (cond-> ["Name" "Type" "Value" "Scope"] editable? (conj "Change"))
              (for [{n :name :keys [variable-id type scope-id] :as v} items]
                (cond-> [(shown n) (some-> type name) (variable-value ctx v)
                         (if (= scope-id (:run-id run)) "run" (c/short-id scope-id))]
                  editable? (conj [:a {:id (str "edit-" variable-id)
                                       :href (c/href ctx (str path "/variables")
                                                     {"name" n "scope" (str scope-id)})
                                       :aria-label (str "Edit " n)}
                                   "Edit"]))))
     more]))

(defmethod tab-content "tasks"
  [ctx {:keys [run query drawing]} _]
  (let [{:keys [items] more :next} (page-of ctx "tasks" (:run-id run) query)]
    [(c/table {:caption "Tasks" :empty "No tasks."}
              ["Task" "Assignee" "Status" "Created" "Ended"]
              (for [{n :name :keys [assignee status created-at ended-at process-step-id]} items]
                [(or n (step-name drawing {:process-step-id process-step-id})) assignee status
                 (page/time-el created-at) (page/time-el ended-at)]))
     more]))

(defn- job-error
  "Error and stack trace of the job chosen with ?job=."
  [{:keys [api]} run-id job-id]
  (when (parse-uuid (str job-id))
    (when-let [job (api/fetch-optional api (str "/api/jobs/" job-id) nil)]
      (when (= (str run-id) (str (:run-id job)))
        [:section.error {:aria-label "Job error"}
         [:h2 "Job " (c/short-id job-id)]
         [:p (:error-message job)]
         (if-let [trace (not-empty (:stacktrace job))]
           [:pre {:tabindex "0" :role "region" :aria-label "Stack trace" :id "stacktrace"} trace]
           [:p.muted "No stack trace."])]))))

(defmethod tab-content "jobs"
  [ctx {:keys [run query drawing path]} _]
  (let [{:keys [items] more :next} (page-of ctx "jobs" (:run-id run) query)]
    [(list
      (c/table {:caption "Jobs" :empty "No jobs."}
               ["Job" "Step" "Retries" "Due" "Error"]
               (for [{:keys [job-id kind retries due-at error-message] :as j} items]
                 [(c/link ctx {:id (str "job-" job-id)} path (assoc query "job" (str job-id))
                          (str (name kind) " " (c/short-id job-id)))
                  (step-name drawing j) retries (page/time-el due-at) (shown error-message)]))
      (job-error ctx (:run-id run) (get query "job")))
     more]))

(defmethod tab-content "incidents"
  [ctx {:keys [run query drawing]} _]
  (let [{:keys [items] more :next} (page-of ctx "incidents" (:run-id run) query)]
    [(c/table {:caption "Incidents" :empty "No incidents."}
              ["Step" "Type" "Message" "Status" "Created" "Ended"]
              (for [{:keys [type message status created-at ended-at] :as i} items]
                [(step-name drawing i) (some-> type c/type-label) (shown message) status
                 (page/time-el created-at) (page/time-el ended-at)]))
     more]))

(defmethod tab-content "events"
  [{:keys [api]} {:keys [run query]} _]
  (let [{:keys [items] more :next} (api/fetch! api (str "/api/runs/" (:run-id run) "/events")
                                               {"after" (get query "after")})]
    [(c/table {:caption "Events" :empty "No events."}
              ["#" "Time" "Event" "By" "Data"]
              (for [{n :seq :keys [type at actor data]} items]
                [n (page/time-el at) (subs (str type) 1) actor
                 (when data [:pre {:tabindex "0" :role "region" :aria-label "Event data"}
                             (let [s (pr-str data)]
                               (if (< long-text (count s)) (str (subs s 0 long-text) "\u2026") s))])]))
     more]))

(defn- at-steps
  "{step-id n} of rows of the run detail."
  [rows]
  (frequencies (keep (comp diagram/step-id :process-step-id) rows)))

(defn detail
  [{:keys [api poll-seconds] :as ctx} {{:keys [id]} :path-params :as req}]
  (if-not (parse-uuid (str id))
    (error/page 404)
    (let [{:keys [run-id definition-id business-key status started-at ended-at started-by
                  end-reason parent-id] :as run}
          (api/fetch! api (str "/api/runs/" id) nil)
          query (dissoc (c/params req) "h")
          tab (get (set (map first tab-labels)) (get query "tab") "steps")
          path (str "/runs/" run-id)
          definition (api/fetch-optional api (str "/api/definitions/" definition-id) nil)
          drawing (when definition (definitions/drawing-of ctx definition))
          [content more] (tab-content ctx {:run run :query query :drawing drawing :path path
                                           :editable? (repair/may-set? ctx run definition)}
                                      tab)
          live? (nil? ended-at)
          title (or (not-empty business-key) (str "Run " (c/short-id run-id)))
          body (list
                (c/facts [["Status" (c/status-badge status)]
                          ["Run id" [:code (str run-id)]]
                          ["Definition" (definition-label ctx {definition-id definition} definition-id)]
                          ["Started" (page/time-el started-at)]
                          ["Started by" started-by]
                          ["Ended" (page/time-el ended-at)]
                          ["End reason" end-reason]
                          ["Parent run" (when parent-id
                                          [:a {:href (c/href ctx (str "/runs/" parent-id))}
                                           (c/short-id parent-id)])]])
                (when drawing
                  (diagram/view drawing {:id definition-id :label (str "Diagram of " title)
                                         :open (at-steps (:steps run))
                                         :incidents (at-steps (:incidents run))}))
                (c/tabs ctx path (select-keys query ["tab"]) tab tab-labels)
                [:div.tab content]
                (c/pager ctx path (assoc query "tab" tab) more))
          region (poll/region ctx req {:id "run" :seconds poll-seconds :live? live?
                                       :announce "Run updated"}
                              body)]
      {:title title
       :active "/runs"
       :region region
       :content (list [:p [:a {:href (c/href ctx "/runs")} "All runs"]]
                      [:h1 title]
                      (repair/actions ctx run definition)
                      region)})))
