;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.definitions
  "Definitions: the list, one with its diagram and step statistics, and suspend and activate."
  (:require [wf.ui.access :as access]
            [wf.ui.api :as api]
            [wf.ui.render.layout :as layout]
            [wf.ui.render.poll :as poll]
            [wf.ui.svg.diagram :as diagram]
            [wf.ui.views.components :as c]
            [wf.ui.views.error :as error]))

(defn- label
  [{:keys [model-key] n :name}]
  (or n model-key))

(defn- state
  [{:keys [suspended]}]
  (c/status-badge (if suspended "suspended" "active")))

(defn index
  [{:keys [api] :as ctx} req]
  (let [{:strs [q kind versions after] :as query} (c/params req)
        {:keys [items] more :next}
        (api/fetch! api "/api/definitions"
                    {"latest" (when (not= "all" versions) "true")
                     "kind" (not-empty kind)
                     "model-key-like" (when (seq q) (str "%" q "%"))
                     "after" after})]
    {:title "Definitions"
     :active "/definitions"
     :content
     (list
      [:h1 "Definitions"]
      [:form.filters {:method "get" :action (c/href ctx "/definitions")}
       [:label "Key contains " [:input {:name "q" :type "search" :value q}]]
       [:label "Kind "
        [:select {:name "kind"}
         (for [[v l] [["" "Any"] ["process" "Process"] ["decision" "Decision"]
                      ["decision-requirements" "Decision requirements"]]]
           [:option {:value v :selected (= v (str kind))} l])]]
       [:label "Versions "
        [:select {:name "versions"}
         (for [[v l] [["" "Latest"] ["all" "All"]]]
           [:option {:value v :selected (= v (str versions))} l])]]
       [:button {:type "submit"} "Filter"]]
      (c/table
       {:caption "Definitions" :empty "No definitions match."}
       ["Name" "Key" "Version" "Kind" "State"]
       (for [{:keys [definition-id model-key version] :as d} items]
         [[:a {:id (str "definition-" definition-id)
               :href (c/href ctx (str "/definitions/" definition-id))} (label d)]
          model-key version (:kind d) (state d)]))
      (c/pager ctx "/definitions" query more))}))

(defn- actions
  "Suspend or activate, when the caller may."
  [ctx {:keys [definition-id model-key suspended kind]}]
  (when (and (= "process" kind)
             (access/permitted? ctx :process-definition/suspend {:definition-key model-key}))
    (let [verb (if suspended "activate" "suspend")]
      [:form.actions {:method "post" :action (c/href ctx (str "/definitions/" definition-id "/" verb))}
       (layout/csrf-input ctx)
       [:label [:input {:type "checkbox" :name "include-instances" :value "true"}]
        " Also " verb " its open runs"]
       [:button {:type "submit" :id "toggle-suspension"}
        (if suspended "Activate definition" "Suspend definition")]])))

(defn- steps
  "Step statistics; the diagram's text alternative."
  [drawing statistics]
  [:section
   [:h2 "Steps with open runs or incidents"]
   (c/table
    {:caption "Steps" :empty "No step has an open run or incident."}
    ["Step" "Open" "Incidents"]
    (for [{:keys [process-step-id instances incidents]} statistics]
      [(get (:names drawing) (diagram/step-id process-step-id) process-step-id)
       instances incidents]))])

(defn- counts-by-step
  [statistics k]
  (reduce (fn [m s] (update m (diagram/step-id (:process-step-id s)) (fnil + 0) (k s)))
          {}
          statistics))

(defn drawing-of
  "The base drawing of a process definition the core has just shown the caller, or nil."
  [{:keys [api diagrams]} {:keys [definition-id kind]}]
  (when (= "process" kind)
    (diagram/drawing diagrams definition-id
                     #(:elements (api/fetch! api (str "/api/definitions/" definition-id "/diagram") nil)))))

(defn detail
  [{:keys [api poll-seconds] :as ctx} {{:keys [id]} :path-params :as req}]
  (if-not (parse-uuid (str id))
    (error/page 404)
    (let [{:keys [model-key version version-tag kind definition-id] :as d}
          (api/fetch! api (str "/api/definitions/" id) nil)
          process? (= "process" kind)
          drawing (drawing-of ctx d)
          statistics (when process?
                       (:items (api/fetch-optional api "/api/reports/step-statistics"
                                                   {"definition-id" id})))
          body (list
                (when process?
                  (if drawing
                    (diagram/view drawing {:id definition-id :label (str "Diagram of " (label d))
                                           :open (counts-by-step statistics :instances)
                                           :incidents (counts-by-step statistics :incidents)})
                    [:p.muted "This model has no diagram layout."]))
                (when statistics (steps drawing statistics)))
          region (when process?
                   (poll/region ctx req {:id "statistics" :seconds poll-seconds :live? true
                                         :announce "Statistics updated"}
                                body))]
      {:title (label d)
       :active "/definitions"
       :region region
       :content
       (list
        [:p [:a {:href (c/href ctx "/definitions")} "All definitions"]]
        [:h1 (label d)]
        (c/facts [["Key" model-key] ["Version" version] ["Version tag" version-tag]
                  ["Kind" kind] ["State" (state d)]
                  ["Runs" (when process?
                            [:a {:href (c/href ctx "/runs" {"definition-id" definition-id
                                                            "status" "open"})}
                             "Open runs of this version"])]])
        (actions ctx d)
        (or region body))})))

(defn suspension
  "Handles the suspend (suspend? true) and activate forms."
  [{:keys [api] :as ctx} {{:keys [id]} :path-params :keys [form]} suspend?]
  (if-let [u (parse-uuid (str id))]
    (let [r (api {:method :post :path "/api/commands"
                  :body (cond-> {:command (if suspend? :definition/suspend :definition/activate)
                                 :definition {:id u}}
                          (= "true" (get form "include-instances")) (assoc :include-instances? true))})]
      (if (:error r)
        {:view (error/from-api r)}
        {:redirect (c/href ctx (str "/definitions/" id))}))
    {:view (error/page 404)}))
