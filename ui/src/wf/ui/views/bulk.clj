;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.bulk
  "The repairs of wf.ui.views.repair over the runs the run list's filter matches: /runs/bulk
   takes ?op= and the list's parameters, previews the ids and posts exactly those as a batch."
  (:require [clojure.string :as str]
            [wf.ui.access :as access]
            [wf.ui.api :as api]
            [wf.ui.views.components :as c]
            [wf.ui.views.error :as error]
            [wf.ui.views.preview :as preview]
            [wf.ui.views.repair :as repair]))

(def ^:private checked-per-call
  "The most runs one call of the core's migration preview judges."
  100)

(def ^:private calls-at-once 4)

(def ^:private listed-failures 200)

(def ^:private operations
  "op, batch command of the permission, link text, title."
  [["cancel" :batch/cancel "Cancel" "Cancel runs"]
   ["suspend" :batch/suspend-instances "Suspend" "Suspend runs"]
   ["activate" :batch/suspend-instances "Activate" "Activate runs"]
   ["variables" :batch/set-variables "Set a variable" "Set a variable on runs"]
   ["modify" :batch/modify "Modify" "Modify runs"]
   ["migrate" :batch/migrate "Migrate" "Migrate runs"]
   ["restart" :batch/restart "Restart finished" "Restart finished runs"]])

(def ^:private one-definition #{"modify" "migrate" "restart"})

(def ^:private filter-keys
  ["q" "status" "definition-id" "definition-key" "variable" "value" "from" "to" "since"
   "started-at-from" "started-at-to"])

(defn- operation
  [op]
  (some #(when (= op (first %)) %) operations))

(defn links
  "Links from the run list to the operations the caller may start on what it shows."
  [ctx params]
  (let [items (for [[op command label _] operations
                    :when (access/permitted? ctx command {})]
                [:a {:id (str "bulk-" op)
                     :href (c/href ctx "/runs/bulk" (assoc (select-keys params filter-keys) "op" op))}
                 label])]
    (when (seq items)
      [:nav.actions {:aria-label "All matching runs"}
       [:span "All matching runs:"]
       items])))

;;; Preview

(defn- matching
  "The ids to preview, and how many of them each definition version has."
  [{:keys [api]} query op]
  (let [{:keys [ids more?]} (preview/collect api "/api/runs"
                                             (assoc (dissoc query "after")
                                                    "open" (if (= "restart" op) "false" "true"))
                                             (juxt :run-id :definition-id))]
    {:ids (mapv first ids)
     :versions (frequencies (map second ids))
     :more? more?}))

(defn- form
  "The preview form for op; hidden and fields are the operation's own."
  [ctx {:keys [ids more?]} op verb hidden fields]
  (preview/form ctx {:action "/runs/bulk"
                     :ids ids
                     :more? more?
                     :noun ["run" "runs"]
                     :verb verb
                     :hidden (assoc hidden "op" op)
                     :fields fields}))

(defmulti ^:private body
  "What the screen of an operation shows: (body ctx op params found definition-id)."
  (fn [_ctx op _params _found _definition-id] op))

(defmethod body "cancel"
  [ctx op _ found _]
  (list [:p "Canceling cannot be undone."]
        (form ctx found op "Cancel" nil [:label "Reason " [:input {:name "reason" :id "reason"}]])))

(defmethod body "suspend"
  [ctx op _ found _]
  (form ctx found op "Suspend" nil nil))

(defmethod body "activate"
  [ctx op _ found _]
  (form ctx found op "Activate" nil nil))

(defmethod body "variables"
  [ctx op _ found _]
  (form ctx found op "Set the variable on" nil
        (list [:label "Name " [:input {:name "name" :id "name" :required true}]]
              (repair/value-fields {}))))

(defmethod body "modify"
  [ctx op _ found definition-id]
  (let [{:keys [elements]
         :as outline} (repair/outline-of ctx definition-id)]
    (form ctx found op "Modify" nil
          (list
           [:h2 "Cancel every instance of"]
           (c/table
            {:caption "Cancel" :empty "The definition has no steps."}
            ["Cancel" "Step"]
            (for [{:keys [id]
                   :as e} elements
                  :let [field (str "cancelall." id)]]
              [[:input {:type "checkbox" :name field :id field :value "true"
                        :aria-label (str "Cancel " (repair/element-label e))}]
               (repair/element-label e)]))
           [:h2 "Start steps"]
           (repair/starts-table outline {})
           [:label "Why " [:input {:name "annotation" :id "annotation"}]]
           (repair/skip-fields {})))))

(defmethod body "restart"
  [ctx op _ found definition-id]
  (form ctx found op "Restart" {"definition-id" definition-id}
        (list
         (repair/starts-table (repair/outline-of ctx definition-id) {})
         (for [[field label] [["initial-variables" "Use the variables each run started with"]
                              ["without-business-key" "Leave out the business keys"]]]
           [:label [:input {:type "checkbox" :name field :value "true"}] " " label])
         (repair/skip-fields {}))))

(defn- choose-target
  [ctx {:strs [key]
        :as params} definition-id]
  (let [source (api/fetch! (:api ctx) (str "/api/definitions/" definition-id) nil)
        k (or (not-empty key) (:model-key source))]
    (list
     [:p "From " (:model-key source) " v" (:version source) ". Choose the definition to move to."]
     [:form.filters {:method "get" :action (c/href ctx "/runs/bulk")}
      (for [[n v] (dissoc params "key" "target")]
        [:input {:type "hidden" :name n :value v}])
      [:label "Definition key " [:input {:name "key" :id "key" :value k}]]
      [:button {:type "submit"} "Show versions"]]
     (c/table
      {:caption "Targets" :empty "No other version of that key."}
      ["Definition" "Version"]
      (for [{version :version
             n :name
             id :definition-id
             mk :model-key} (repair/versions ctx k)
            :when (not= (str id) definition-id)]
        [[:a {:id (str "target-" id)
              :href (c/href ctx "/runs/bulk" (assoc (dissoc params "key") "target" (str id)))}
          (or n mk)]
         (str "v" version)])))))

(defn- plan-of
  "repair/migration-plan over all of ids; the first refusal wins."
  [ctx source target instructions ids]
  (let [call #(repair/migration-plan ctx source target instructions %)
        [head & more] (partition-all checked-per-call ids)]
    (loop [answer (call head)
           [group & groups] (partition-all calls-at-once more)]
      (if (or (:error answer) (not group))
        answer
        (let [answers (mapv deref (mapv (fn [part] (future (call part))) group))]
          (recur (or (some #(when (:error %) %) answers)
                     (update-in answer [:body :runs]
                                #(into (vec %) (mapcat (comp :runs :body)) answers)))
                 groups))))))

(defn- failing-runs
  [ctx runs blocked]
  [:section
   [:h2 "Runs that would fail"]
   [:p (count blocked) " of the " (count runs) " runs checked cannot be migrated with"
    " this mapping; in a batch they fail and the others go on."]
   (when (< listed-failures (count blocked))
     [:p.muted "The first " listed-failures " are listed."])
   (c/table
    {:caption "Failing runs"}
    ["Run" "Why"]
    (for [{:keys [run-id failures]} (take listed-failures blocked)]
      [[:a {:id (str "blocked-" run-id) :href (c/href ctx (str "/runs/" run-id))}
        (c/short-id run-id)]
       (str/join "; " failures)]))])

(defmethod body "migrate"
  [ctx op {:strs [target checked]
           :as params} {:keys [ids]
                        :as found} definition-id]
  (cond
    (not (parse-uuid (str target))) (choose-target ctx params definition-id)
    (empty? ids) (form ctx found op "Migrate" nil nil)
    :else
    (let [checked? (= "true" checked)
          given (repair/mapping-of params)
          {:keys [error]
           :as answer} (plan-of ctx definition-id target (when checked? given) ids)]
      (if error
        (:content (repair/refused ctx nil answer))
        (let [{:keys [instruction-findings runs]
               :as plan} (:body answer)
              mapping (if checked? given (vec (:instructions plan)))
              blocked (filter (comp seq :failures) runs)
              ready? (and (seq mapping) (empty? instruction-findings))]
          (list
           (when (empty? mapping) [:p.problem {:role "alert"} "Map at least one step."])
           (when (seq instruction-findings)
             [:p.problem {:role "alert"} "Some instructions are not allowed; see Problems below."])
           (when (seq blocked) (failing-runs ctx runs blocked))
           [:form.edit {:method "get" :action (c/href ctx "/runs/bulk")}
            (for [[n v] (assoc (select-keys params filter-keys) "op" op "definition-id" definition-id
                               "target" target "checked" "true")]
              [:input {:type "hidden" :name n :value v}])
            (repair/mapping-table (repair/elements-of ctx definition-id)
                                  (repair/elements-of ctx target)
                                  mapping
                                  (when (seq mapping) instruction-findings))
            [:button {:type "submit" :id "check"} "Check mapping"]]
           (when ready?
             (form ctx found op "Migrate"
                   (into {"definition-id" definition-id "target" target}
                         (mapcat (fn [{:keys [source target update-event-trigger?]}]
                                   (cond-> [[(str "map." source) target]]
                                     update-event-trigger? (conj [(str "trigger." source) "true"]))))
                         mapping)
                   (repair/skip-fields {})))))))))

(defn- choose-version
  "The operation acts on one definition version: a preview of its own for each."
  [ctx params {:keys [versions more?]}]
  (let [rows (for [[id n] versions]
               [(api/fetch-optional (:api ctx) (str "/api/definitions/" id) nil) id n])]
    (list
     [:p "The matching runs have " (count versions) " definition versions, and this acts on one"
      " at a time. Each has its own preview and batch."]
     (when more?
       [:p.problem "Only the first " preview/limit " matching runs are counted."])
     (c/table
      {:caption "Versions"}
      ["Definition" "Runs"]
      (for [[{version :version
              n :name
              mk :model-key} id total] (sort-by (fn [[d id _]] [(str (:model-key d))
                                                                (or (:version d) 0)
                                                                (str id)])
                                                rows)]
        [[:a {:id (str "source-" id)
              :href (c/href ctx "/runs/bulk" (assoc params "definition-id" (str id)))}
          (if mk (str (or n mk) " v" version) (c/short-id id))]
         total])))))

(defn- content-of
  [ctx {:strs [op definition-id]
        :as params} {:keys [ids versions]
                     :as found}]
  (cond
    (or (not (one-definition op)) (parse-uuid (str definition-id)))
    (body ctx op params found definition-id)

    (empty? ids) (form ctx found op "Act on" nil nil)
    (< 1 (count versions)) (choose-version ctx params found)

    :else
    (let [id (str (key (first versions)))]
      (body ctx op (assoc params "definition-id" id) found id))))

(defn screen
  "query-of turns the run list's parameters into the core's."
  [ctx req query-of]
  (let [{:strs [op]
         :as params} (c/params req)
        [_ command _ title] (operation op)]
    (cond
      (not command) (error/page 404)
      (not (access/permitted? ctx command {})) (error/page 403)
      :else
      {:title title
       :active "/runs"
       :content
       (list
        [:p [:a {:href (c/href ctx "/runs" (select-keys params filter-keys))} "Back to the runs"]]
        [:h1 title]
        (content-of ctx params (matching ctx (query-of ctx params) op)))})))

;;; Start

(defn- batch-of
  "{:batch fields of :batch/create} of the post, or {:problem text}."
  [{:strs [op reason annotation definition-id target]
    n "name"
    :as form}]
  (let [definition (parse-uuid (str definition-id))
        starts (repair/start-instructions form)]
    (case op
      "cancel" {:batch (cond-> {:kind :run-cancel}
                         (not (str/blank? reason)) (assoc :reason (str/trim reason)))}
      ("suspend" "activate") {:batch {:kind :run-suspension :suspended (= "suspend" op)}}
      "variables" (let [{v :variable
                         p :problem} (repair/typed-value (get form "type") (get form "value") form)]
                    (cond
                      (str/blank? n) {:problem "Give the variable a name."}
                      p {:problem p}
                      :else {:batch {:kind :variables-set :variables {n v}}}))
      "modify" (let [instructions
                     (into starts
                           (for [[k v] (sort form)
                                 :when (and (str/starts-with? k "cancelall.") (= "true" v))]
                             {:kind :cancel-all :element-id (subs k 10)}))]
                 (if (empty? instructions)
                   {:problem "Choose a step to start or cancel."}
                   {:batch (cond-> (merge {:kind :run-modify :instructions instructions}
                                          (repair/skips form))
                             (not (str/blank? annotation))
                             (assoc :annotation (str/trim annotation)))}))
      "migrate" (let [mapping (repair/mapping-of form)
                      to (parse-uuid (str target))]
                  (if (and definition to (seq mapping))
                    {:batch (merge {:kind :run-migrate
                                    :source-definition {:id definition}
                                    :target-definition {:id to}
                                    :instructions mapping}
                                   (repair/skips form))}
                    {:problem "Choose a target and map at least one step."}))
      "restart" (if (and definition (seq starts))
                  {:batch (merge {:kind :run-restart :definition {:id definition}
                                  :instructions starts}
                                 (repair/restart-options form))}
                  {:problem "Choose a step to start at."})
      {:problem "That operation cannot be started."})))

(defn start
  "Starts a batch on exactly the previewed ids."
  [ctx {:keys [form]
        :as req}]
  (let [{:keys [ids problem]} (preview/submitted req)
        {:keys [batch]
         other :problem} (batch-of form)]
    (if (or problem other)
      {:view (error/page 400 (or problem other))}
      (let [{:keys [error body]
             :as answer} (repair/command ctx (assoc batch :command :batch/create :ids ids))]
        (if error
          {:view (repair/refused ctx nil answer)}
          {:redirect (c/href ctx (str "/batches/" (:batch-id body)))})))))
