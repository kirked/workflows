;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.incidents
  "Open incidents: grouped (default) or flat, with trends, and the page of one group.

   A group is addressed by a hash of its definition, step, type and message, so that messages
   stay out of URLs."
  (:require [clojure.string :as str]
            [wf.ui.access :as access]
            [wf.ui.api :as api]
            [wf.ui.render.page :as page]
            [wf.ui.render.poll :as poll]
            [wf.ui.svg.chart :as chart]
            [wf.ui.svg.diagram :as diagram]
            [wf.ui.views.components :as c]
            [wf.ui.views.error :as error]
            [wf.ui.views.preview :as preview]
            [wf.ui.views.runs :as runs])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.util HexFormat)))

(def ^:private retries-of
  "Incident types that retrying resolves."
  {"failedJob" {:kind "job-retries" :command :batch/set-job-retries}
   "failedExternalTask" {:kind "external-task-retries" :command :batch/set-external-task-retries}})

(defn- may-retry?
  [ctx type]
  (when-let [{:keys [command]} (retries-of (some-> type name))]
    (access/permitted? ctx command {})))

(defn- brief
  [s]
  (let [s (str s)]
    (if (< 200 (count s)) (str (subs s 0 200) "\u2026") s)))

(defn- report-time
  "Report times arrive as ISO strings."
  [s]
  (page/time-el (some-> s str Instant/parse)))

(defn- definition-link
  [ctx {:keys [definition-id definition-key version definition-version] n :name}]
  (when definition-id
    [:a {:href (c/href ctx (str "/definitions/" definition-id))}
     (or n definition-key) (when-let [v (or version definition-version)] (str " v" v))]))

(defn- group-key
  [{:keys [definition-id process-step-id type message]}]
  (let [text (pr-str [(str definition-id) process-step-id (some-> type name) message])
        hash (.digest (MessageDigest/getInstance "SHA-256")
                      (.getBytes text StandardCharsets/UTF_8))]
    (subs (.formatHex (HexFormat/of) hash) 0 32)))

(defn- find-group
  [api k]
  (loop [after nil]
    (let [{:keys [items] more :next} (api/fetch! api "/api/reports/incident-groups"
                                                 {"limit" 1000 "after" after})]
      (or (some #(when (= k (group-key %)) %) items)
          (when more (recur more))))))

(defn- selection
  "The query selecting a group's open incidents, and what it cannot express."
  [{:keys [definition-id process-step-id type message]}]
  (let [long? (< 2000 (count message))]
    {:query (cond-> {"open" "true" "type" (some-> type name)}
              definition-id (assoc "definition-id" (str definition-id))
              (not definition-id) (assoc "no-definition" "true")
              process-step-id (assoc "process-step-id" process-step-id)
              (not process-step-id) (assoc "no-process-step" "true")
              (and message (not long?)) (assoc "message" message)
              (nil? message) (assoc "no-message" "true"))
     ;; too long for a URL
     :keep (if long? #(= message (:message %)) any?)}))

;;; The list

(defn- group-rows
  [ctx items]
  (for [{:keys [process-step-id type message first-seen last-seen] n :count :as g} items
        :let [k (group-key g)
              path (str "/incidents/group/" k)]]
    [(definition-link ctx g)
     (diagram/step-id process-step-id)
     (some-> type c/type-label)
     [:a {:id (str "group-" k) :href (c/href ctx path)}
      (or (not-empty (brief message)) "(no message)")]
     n
     (report-time first-seen)
     (report-time last-seen)
     (when (may-retry? ctx type)
       [:a {:id (str "retry-" k) :href (c/href ctx (str path "/retry"))} "Retry\u2026"])]))

(defn- grouped
  [ctx query]
  (let [{:keys [items] more :next} (api/fetch! (:api ctx) "/api/reports/incident-groups"
                                               {"limit" 50 "after" (get query "after")})]
    [(c/table {:caption "Incident groups" :empty "No open incidents."}
              ["Definition" "Step" "Type" "Message" "Open" "First seen" "Last seen" "Action"]
              (group-rows ctx items))
     more]))

(defn- flat
  [ctx query]
  (let [{:keys [items] more :next} (api/fetch! (:api ctx) "/api/incidents"
                                               {"open" "true" "limit" 50 "after" (get query "after")})]
    [(c/table {:caption "Incidents" :empty "No open incidents."}
              ["Run" "Definition" "Step" "Type" "Message" "Created"]
              (for [{:keys [incident-id run-id process-step-id type message created-at] :as i} items]
                [(when run-id
                   [:a {:id (str "incident-" incident-id)
                        :href (c/href ctx (str "/runs/" run-id) {"tab" "incidents"})}
                    (c/short-id run-id)])
                 (definition-link ctx i)
                 (diagram/step-id process-step-id)
                 (some-> type c/type-label)
                 (brief message)
                 (page/time-el created-at)]))
     more]))

(def ^:private day-label
  (.withZone (DateTimeFormatter/ofPattern "d MMM") ZoneOffset/UTC))

(defn- trend
  [{:keys [api]}]
  (let [{:keys [items]} (api/fetch! api "/api/reports/trends" {"unit" "day"})]
    [:section.trends
     [:h2 "Last 30 days"]
     (chart/bars {:title "New incidents" :class "bad"}
                 (for [{:keys [time incidents]} items]
                   {:label (.format ^DateTimeFormatter day-label (Instant/parse (str time)))
                    :value incidents}))]))

(def ^:private views
  [["groups" "Grouped"] ["all" "All incidents"]])

(defn index
  [{:keys [poll-seconds] :as ctx} req]
  (let [query (dissoc (c/params req) "h")
        tab (if (= "all" (get query "tab")) "all" "groups")
        [content more] ((if (= "all" tab) flat grouped) ctx query)
        region (poll/region ctx req {:id "incidents" :seconds poll-seconds :live? true
                                     :announce "Incidents updated"}
                            (list content
                                  (c/pager ctx "/incidents" (assoc query "tab" tab) more)))]
    {:title "Incidents"
     :active "/incidents"
     :region region
     :content (list [:h1 "Incidents"]
                    (c/tabs ctx "/incidents" {} tab views)
                    region
                    (trend ctx))}))

;;; One group

(defn- trace
  "Error details of one incident of the group."
  [{:keys [api]} items]
  (when-let [{:keys [job-id type]} (first (filter :job-id items))]
    (let [external? (= "failedExternalTask" (some-> type name))
          found (api/fetch-optional api (str (if external? "/api/external-tasks/" "/api/jobs/")
                                             job-id)
                                    nil)]
      (not-empty (get found (if external? :error-details :stacktrace))))))

(def ^:private gone
  (list [:p "This group has no open incidents you can see."]))

(defn- with-group
  [{:keys [api] :as ctx} {{:keys [group]} :path-params} f]
  (if-let [g (find-group api group)]
    (f g)
    {:title "Incident group"
     :active "/incidents"
     :content (list [:h1 "Incident group"] gone
                    [:p [:a {:href (c/href ctx "/incidents")} "All incidents"]])}))

(defn detail
  [{:keys [api poll-seconds] :as ctx} {{:keys [group]} :path-params :as req}]
  (let [query (dissoc (c/params req) "h")
        path (str "/incidents/group/" group)
        g (find-group api group)
        content
        (if-not g
          gone
          (let [{:keys [process-step-id type message first-seen last-seen] n :count} g
                {selected :query keep-row :keep} (selection g)
                {:keys [items] more :next} (api/fetch! api "/api/incidents"
                                                       (assoc selected "limit" 50
                                                              "after" (get query "after")))
                items (filter keep-row items)
                ids (distinct (keep :run-id items))]
            (list
             (c/facts [["Definition" (definition-link ctx g)]
                       ["Step" (diagram/step-id process-step-id)]
                       ["Type" (some-> type c/type-label)]
                       ["Open incidents" n]
                       ["First seen" (report-time first-seen)]
                       ["Last seen" (report-time last-seen)]])
             [:h2 "Error"]
             [:p.value (or (not-empty message) "(no message)")]
             (if-let [t (trace ctx items)]
               [:pre {:tabindex "0" :role "region" :aria-label "Stack trace" :id "stacktrace"} t]
               [:p.muted "No stack trace."])
             (when (may-retry? ctx type)
               [:p.actions [:a {:id "retry" :href (c/href ctx (str path "/retry"))}
                            "Retry this group\u2026"]])
             [:h2 "Affected runs"]
             (if (seq ids)
               (runs/runs-table ctx
                                (:items (api/fetch! api "/api/runs"
                                                    {"run-id-in" (str/join "," ids) "limit" 50}))
                                "affected")
               [:p.empty.muted "No runs."])
             (c/pager ctx path query more))))
        region (poll/region ctx req {:id "group" :seconds poll-seconds :live? (some? g)
                                     :announce "Incident group updated"}
                            content)]
    {:title "Incident group"
     :active "/incidents"
     :region region
     :content (list [:p [:a {:href (c/href ctx "/incidents")} "All incidents"]]
                    [:h1 "Incident group"]
                    region)}))

(defn retry
  "The preview of retrying a group."
  [{:keys [api] :as ctx} req]
  (if-not (some #(may-retry? ctx %) (keys retries-of))
    (error/page 403)
    (with-group
      ctx req
      (fn [{:keys [type message] :as g}]
        (if-not (may-retry? ctx type)
          (error/page 403)
          (let [{selected :query keep-row :keep} (selection g)
                external? (= "failedExternalTask" (name type))]
            {:title "Retry incident group"
             :active "/incidents"
             :content
             (list [:h1 "Retry incident group"]
                   [:p.value (or (not-empty (brief message)) "(no message)")]
                   (preview/form
                    ctx (assoc (preview/collect api "/api/incidents" selected :job-id :keep keep-row)
                               :action "/batches/bulk"
                               :noun (if external? ["external task" "external tasks"] ["job" "jobs"])
                               :verb "Retry"
                               :hidden {"kind" (:kind (retries-of (name type)))}
                               :fields [:label "Retries "
                                        [:input {:name "retries" :type "number" :min 1 :max 100
                                                 :value 1 :required true}]])))}))))))
