;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.jobs
  "Jobs and external tasks: lists, one of either, and changing retries and due dates."
  (:require [clojure.string :as str]
            [wf.ui.access :as access]
            [wf.ui.api :as api]
            [wf.ui.render.layout :as layout]
            [wf.ui.render.page :as page]
            [wf.ui.render.poll :as poll]
            [wf.ui.svg.diagram :as diagram]
            [wf.ui.views.components :as c]
            [wf.ui.views.error :as error]
            [wf.ui.views.preview :as preview])
  (:import (java.time LocalDateTime ZoneOffset)))

(def ^:private kinds
  {:job {:base "/jobs" :resource "/api/jobs" :noun ["job" "jobs"] :title "Jobs"
         :retries :job/set-retries :bulk :batch/set-job-retries :batch-kind "job-retries"}
   :external {:base "/external-tasks" :resource "/api/external-tasks"
              :noun ["external task" "external tasks"] :title "External tasks"
              :retries :external-task/update :bulk :batch/set-external-task-retries
              :batch-kind "external-task-retries"}})

(def ^:private switch
  [["jobs" "Jobs" "/jobs"] ["external" "External tasks" "/external-tasks"]])

(defn- nav
  [ctx current]
  [:nav.tabs {:aria-label "Kind of work"}
   (for [[k label path] switch]
     (c/link ctx {:id (str "work-" k) :aria-current (when (= k current) "page")} path nil label))])

(defn- brief
  [s]
  (let [s (str s)]
    (if (< 200 (count s)) (str (subs s 0 200) "\u2026") s)))

(defn- retries-cell
  [retries]
  (if (= 0 retries)
    (list (c/status-badge "failed") " no retries")
    retries))

(defn- definition-link
  [ctx {:keys [definition-id definition-key definition-version]}]
  (when definition-id
    [:a {:href (c/href ctx (str "/definitions/" definition-id))}
     definition-key (when definition-version (str " v" definition-version))]))

(defn- run-link
  [ctx run-id]
  (when run-id
    [:a {:href (c/href ctx (str "/runs/" run-id))} (c/short-id run-id)]))

(defn- item-link
  [ctx base id label]
  [:a {:id (str "item-" id) :href (c/href ctx (str base "/" id))} label " " (c/short-id id)])

;;; Lists

(def ^:private passed
  "Set by links, not by the form. Sent as given, so that a bad value fails rather than widens."
  ["definition-id" "process-step-id" "kind" "created-at-from" "created-at-to"])

(defn- filters-of
  "The core's parameters for the screen's."
  [{:strs [state definition-key batch-id topic] :as query}]
  (cond-> (into {} (remove (comp str/blank? val)) (select-keys query passed))
    (= "no-retries" state) (assoc "retries" "0")
    (seq definition-key) (assoc "definition-key" definition-key)
    (parse-uuid (str batch-id)) (assoc "batch-id" batch-id)
    (seq topic) (assoc "topic" topic)))

(defn- filters
  [ctx k {:strs [state definition-key batch-id topic] :as query}]
  (let [{:keys [base]} (kinds k)]
    [:form.filters {:method "get" :action (c/href ctx base) :role "search"}
     [:label "State "
      [:select {:name "state"}
       [:option {:value ""} "All"]
       [:option {:value "no-retries" :selected (= "no-retries" state)} "No retries left"]]]
     [:label "Definition key " [:input {:name "definition-key" :value definition-key}]]
     (when (= :external k)
       [:label "Topic " [:input {:name "topic" :value topic}]])
     (when batch-id [:input {:type "hidden" :name "batch-id" :value batch-id}])
     (for [[n v] (select-keys query passed)
           :when (not (str/blank? v))]
       [:input {:type "hidden" :name n :value v}])
     [:button {:type "submit"} "Filter"]
     [:a {:href (c/href ctx base)} "Clear"]]))

(defn- narrowed
  "Says what a link narrowed the list to."
  [{:strs [definition-id process-step-id kind] :as query}]
  (list
   (when (some seq [definition-id process-step-id kind])
     [:p.muted "Only "
      (str/join ", " (cond-> []
                       (seq kind) (conj (str "kind " kind))
                       (seq definition-id) (conj (str "definition " (c/short-id definition-id)))
                       (seq process-step-id) (conj (str "step " process-step-id))))
      "."])
   (c/instants "Created" query "created-at-from" "created-at-to")))

(defn- table
  [ctx k items]
  (let [{:keys [base title]} (kinds k)]
    (c/table
     {:caption title :empty (if (= :job k) "No jobs." "No external tasks.")}
     (if (= :job k)
       ["Job" "Definition" "Run" "Step" "Retries" "Due" "Error"]
       ["Task" "Definition" "Run" "Topic" "Retries" "Worker" "Error"])
     (for [{:keys [job-id kind run-id process-step-id retries due-at suspended error-message
                   topic worker-id] :as r} items]
       (if (= :job k)
         [(item-link ctx (if (= "external" (some-> kind name)) "/external-tasks" base) job-id
                     (some-> kind name))
          (definition-link ctx r)
          (run-link ctx run-id)
          (diagram/step-id process-step-id)
          (list (retries-cell retries) (when suspended (list " " (c/status-badge "suspended"))))
          (page/time-el due-at)
          (brief error-message)]
         [(item-link ctx base job-id "task")
          (definition-link ctx r)
          (run-link ctx run-id)
          topic
          (list (retries-cell retries) (when suspended (list " " (c/status-badge "suspended"))))
          worker-id
          (brief error-message)])))))

(defn- list-screen
  [{:keys [api poll-seconds] :as ctx} req k]
  (let [{:keys [base resource bulk title]} (kinds k)
        query (dissoc (c/params req) "h")
        {:keys [items] more :next} (api/fetch! api resource (assoc (filters-of query) "limit" 50
                                                                   "after" (get query "after")))
        region (poll/region ctx req {:id "work" :seconds poll-seconds :live? true
                                     :announce (str title " updated")}
                            (list (table ctx k items)
                                  (c/pager ctx base query more)))]
    {:title title
     :active "/jobs"
     :region region
     :content (list [:h1 title]
                    (nav ctx (if (= :job k) "jobs" "external"))
                    (filters ctx k query)
                    (narrowed query)
                    (when (and (= "no-retries" (get query "state"))
                               (access/permitted? ctx bulk {}))
                      [:p.actions
                       [:a {:id "retry-all" :href (c/href ctx (str base "/retry") query)}
                        "Retry all matching\u2026"]])
                    region)}))

(defn index
  [ctx req]
  (list-screen ctx req :job))

(defn external-index
  [ctx req]
  (list-screen ctx req :external))

(defn- retry-preview
  [{:keys [api] :as ctx} req k]
  (let [{:keys [resource bulk noun batch-kind]} (kinds k)]
    (if-not (access/permitted? ctx bulk {})
      (error/page 403)
      ;; only what is out of retries, whatever the query says
      {:title "Retry"
       :active "/jobs"
       :content (list [:h1 "Retry " (second noun) " with no retries left"]
                      (preview/form
                       ctx (assoc (preview/collect api resource
                                                   (assoc (filters-of (c/params req)) "retries" "0")
                                                   :job-id
                                                   :keep (if (= :job k)
                                                          ;; external tasks are retried apart
                                                           #(not= "external" (some-> (:kind %) name))
                                                           any?))
                                  :action "/batches/bulk"
                                  :noun noun
                                  :verb "Retry"
                                  :hidden {"kind" batch-kind}
                                  :fields [:label "Retries "
                                           [:input {:name "retries" :type "number" :min 1 :max 100
                                                    :value 1 :required true}]])))})))

(defn retry-jobs
  [ctx req]
  (retry-preview ctx req :job))

(defn retry-external-tasks
  [ctx req]
  (retry-preview ctx req :external))

;;; One

(defn- permission-ids
  [{:keys [run-id definition-key]}]
  (cond-> {}
    run-id (assoc :run-id (str run-id))
    definition-key (assoc :definition-key definition-key)))

(defn- actions
  [ctx k {:keys [job-id retries] :as item}]
  (let [{:keys [base] command :retries} (kinds k)
        path (str base "/" job-id)
        ids (permission-ids item)
        retry? (access/permitted? ctx command ids)
        due? (and (= :job k) (access/permitted? ctx :job/execute ids))]
    (when (or retry? due?)
      [:section {:aria-label "Actions"}
       (when retry?
         [:form.actions {:method "post" :action (c/href ctx (str path "/retries"))}
          (layout/csrf-input ctx)
          [:label "Retries "
           [:input {:name "retries" :type "number" :min 0 :max 100 :required true
                    :value (max 1 (or retries 0))}]]
          [:button {:type "submit"} "Set retries"]])
       (when due?
         [:form.actions {:method "post" :action (c/href ctx (str path "/due"))}
          (layout/csrf-input ctx)
          [:label "Due (UTC) " [:input {:name "due" :type "datetime-local" :required true}]]
          [:button {:type "submit"} "Set due date"]])])))

(defn- one
  [{:keys [api poll-seconds] :as ctx} {{:keys [id]} :path-params :as req} k]
  (if-not (parse-uuid (str id))
    (error/page 404)
    (let [{:keys [base resource]} (kinds k)
          {:keys [job-id kind run-id process-step-id retries due-at suspended error-message
                  created-at priority topic worker-id lock-until stacktrace error-details]
           :as item} (api/fetch! api (str resource "/" id) nil)
          title (str (if (= :job k) "Job " "External task ") (c/short-id job-id))
          details (not-empty (if (= :job k) stacktrace error-details))
          region (poll/region
                  ctx req {:id "item" :seconds poll-seconds :live? true
                           :announce (str title " updated")}
                  (list
                   (c/facts [["Id" [:code (str job-id)]]
                             ["Kind" (some-> kind name)]
                             ["Definition" (definition-link ctx item)]
                             ["Run" (run-link ctx run-id)]
                             ["Step" (diagram/step-id process-step-id)]
                             ["Topic" topic]
                             ["Worker" worker-id]
                             ["Locked until" (page/time-el lock-until)]
                             ["Retries" (retries-cell retries)]
                             ["Priority" priority]
                             ["Due" (page/time-el due-at)]
                             ["State" (when suspended (c/status-badge "suspended"))]
                             ["Created" (page/time-el created-at)]])
                   [:h2 "Error"]
                   (if (seq error-message)
                     [:p.value error-message]
                     [:p.muted "No error."])
                   (when details
                     [:pre {:tabindex "0" :role "region" :aria-label "Stack trace" :id "stacktrace"} details])))]
      {:title title
       :active "/jobs"
       :region region
       :content (list [:p [:a {:href (c/href ctx base)} (str "All " (second (:noun (kinds k))))]]
                      [:h1 title]
                      region
                      (actions ctx k item))})))

(defn detail
  [ctx req]
  (one ctx req :job))

(defn external-detail
  [ctx req]
  (one ctx req :external))

;;; Changes

(defn- command
  "Posts the command and returns to the item."
  [{:keys [api] :as ctx} back body]
  (let [{:keys [error] :as r} (api {:method :post :path "/api/commands" :body body})]
    (if error
      {:view (error/from-api r)}
      {:redirect (c/href ctx back)})))

(defn set-retries
  [ctx {{:keys [id]} :path-params :keys [form]} k]
  (let [job-id (parse-uuid (str id))
        retries (parse-long (str (get form "retries")))]
    (if-not (and job-id retries (<= 0 retries 100))
      {:view (error/page 400 "Retries must be a number from 0 to 100.")}
      (command ctx (str (:base (kinds k)) "/" job-id)
               (if (= :job k)
                 {:command :job/set-retries :job-id job-id :retries retries}
                 {:command :external-task/set-retries :external-task-ids [job-id]
                  :retries retries})))))

(defn- utc
  [s]
  (try
    (.toInstant (LocalDateTime/parse (str s)) ZoneOffset/UTC)
    (catch Exception _ nil)))

(defn set-due-date
  [ctx {{:keys [id]} :path-params :keys [form]}]
  (let [job-id (parse-uuid (str id))
        due (utc (get form "due"))]
    (if-not (and job-id due)
      {:view (error/page 400 "That is not a date and time.")}
      (command ctx (str "/jobs/" job-id)
               {:command :job/set-due-date :job-id job-id
                :due (tagged-literal 'inst (str due))}))))
