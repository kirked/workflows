;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.batches
  "Batches: the running ones, progress, suspending, deleting, and starting one from a preview."
  (:require [wf.ui.access :as access]
            [wf.ui.api :as api]
            [wf.ui.render.layout :as layout]
            [wf.ui.render.page :as page]
            [wf.ui.render.poll :as poll]
            [wf.ui.views.components :as c]
            [wf.ui.views.error :as error]
            [wf.ui.views.preview :as preview]))

(def ^:private bulk-kinds
  #{"job-retries" "external-task-retries"})

(defn- command
  [{:keys [api]} body]
  (api {:method :post :path "/api/commands" :body body}))

(defn- progress
  [{:keys [total-jobs remaining-jobs]}]
  (when (and total-jobs remaining-jobs (pos? total-jobs))
    (let [done (max 0 (- total-jobs remaining-jobs))]
      (list [:progress {:max total-jobs :value done :aria-label "Progress"}]
            " " done " of " total-jobs))))

(defn- state
  [{:keys [suspended]}]
  (c/status-badge (if suspended "suspended" "active")))

(defn index
  [{:keys [api poll-seconds] :as ctx} req]
  (let [query (dissoc (c/params req) "h")
        {:keys [items] more :next} (api/fetch! api "/api/batches" {"limit" 50
                                                                   "after" (get query "after")})
        region
        (poll/region
         ctx req {:id "batches" :seconds poll-seconds :live? true :announce "Batches updated"}
         (list
          (c/table {:caption "Batches" :empty "No batches are running."}
                   ["Batch" "Type" "State" "Progress" "Failed" "Started by" "Started"]
                   (for [{:keys [batch-id type failed-jobs started-by started-at] :as b} items]
                     [[:a {:id (str "batch-" batch-id) :href (c/href ctx (str "/batches/" batch-id))}
                       (c/short-id batch-id)]
                      type (state b) (progress b) failed-jobs started-by
                      (page/time-el started-at)]))
          (c/pager ctx "/batches" query more)))]
    {:title "Batches"
     :active "/batches"
     :region region
     :content (list [:h1 "Batches"] region)}))

(defn- may?
  [ctx command batch-id]
  (access/permitted? ctx command {:batch-id (str batch-id)}))

(defn detail
  [{:keys [api poll-seconds] :as ctx} {{:keys [id]} :path-params :as req}]
  (if-not (parse-uuid (str id))
    (error/page 404)
    (let [{:keys [batch-id type total-jobs failed-jobs suspended started-by started-at] :as b}
          (api/fetch-optional api (str "/api/batches/" id) nil)
          title (str "Batch " (c/short-id id))
          path (str "/batches/" id)
          region
          (poll/region
           ctx req {:id "batch" :seconds poll-seconds :live? (some? b) :announce "Batch updated"}
           (if-not b
             [:p "This batch has finished or was deleted."]
             (list
              (c/facts [["Id" [:code (str batch-id)]]
                        ["Type" type]
                        ["State" (state b)]
                        ["Progress" (progress b)]
                        ["Jobs" total-jobs]
                        ["Failed" failed-jobs]
                        ["Started by" started-by]
                        ["Started" (page/time-el started-at)]])
              (when (and failed-jobs (pos? failed-jobs))
                [:p [:a {:id "failed-jobs" :href (c/href ctx "/jobs" {"batch-id" (str batch-id)})}
                     "Its jobs"]]))))]
      {:title title
       :active "/batches"
       :region region
       :content
       (list [:p [:a {:href (c/href ctx "/batches")} "All batches"]]
             [:h1 title]
             region
             (when b
               [:div.actions
                (when (may? ctx :batch/suspend batch-id)
                  (let [verb (if suspended "activate" "suspend")]
                    [:form {:method "post" :action (c/href ctx (str path "/" verb))}
                     (layout/csrf-input ctx)
                     [:button {:type "submit"} (if suspended "Activate" "Suspend")]]))
                (when (may? ctx :batch/delete batch-id)
                  [:a {:id "delete" :href (c/href ctx (str path "/delete"))} "Delete\u2026"])]))})))

(defn confirm-delete
  [ctx {{:keys [id]} :path-params}]
  (cond
    (not (parse-uuid (str id))) (error/page 404)
    (not (may? ctx :batch/delete id)) (error/page 403)
    :else
    {:title "Delete batch"
     :active "/batches"
     :content (list [:h1 "Delete batch " (c/short-id id) "?"]
                    [:p "What it has not done yet will not be done. This cannot be undone."]
                    [:form.actions {:method "post" :action (c/href ctx (str "/batches/" id "/delete"))}
                     (layout/csrf-input ctx)
                     [:button {:type "submit"} "Delete batch"]
                     [:a {:href (c/href ctx (str "/batches/" id))} "Keep it"]])}))

(defn- change
  [ctx {{:keys [id]} :path-params} kind back]
  (if-let [batch-id (parse-uuid (str id))]
    (let [{:keys [error] :as r} (command ctx {:command kind :batch-id batch-id})]
      (if error
        {:view (error/from-api r)}
        {:redirect (c/href ctx back)}))
    {:view (error/page 404)}))

(defn suspension
  [ctx {{:keys [id]} :path-params :as req} suspend?]
  (change ctx req (if suspend? :batch/suspend :batch/activate) (str "/batches/" id)))

(defn delete
  [ctx req]
  (change ctx req :batch/delete "/batches"))

(defn create
  "Starts a batch on exactly the previewed ids."
  [ctx {:keys [form] :as req}]
  (let [{:keys [ids problem]} (preview/submitted req)
        kind (get form "kind")
        retries (parse-long (str (get form "retries")))]
    (cond
      problem {:view (error/page 400 problem)}
      (not (and (bulk-kinds kind) retries (<= 0 retries 100)))
      {:view (error/page 400 "That operation cannot be started.")}
      :else
      (let [{:keys [error body] :as r} (command ctx {:command :batch/create :kind (keyword kind)
                                                     :ids ids :retries retries})]
        (if error
          {:view (error/from-api r)}
          {:redirect (c/href ctx (str "/batches/" (:batch-id body)))})))))
