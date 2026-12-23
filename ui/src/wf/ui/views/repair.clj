;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.repair
  "Repairing one run (IMPL Phase 6): its variables, suspension, cancellation, modification,
   migration and restart. The core decides; a refusal is shown with the core's own message."
  (:require [charred.api :as json]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [wf.ui.access :as access]
            [wf.ui.api :as api]
            [wf.ui.render.layout :as layout]
            [wf.ui.svg.diagram :as diagram]
            [wf.ui.views.components :as c]
            [wf.ui.views.definitions :as definitions]
            [wf.ui.views.error :as error]
            [wf.ui.views.preview :as preview])
  (:import (java.util Base64)))

;;; Shared with wf.ui.views.bulk

(defn command
  [{:keys [api]} body]
  (api {:method :post :path "/api/commands" :body body}))

;; an outline is {:elements :flows} of a definition

(defn outline-of
  "Nil when the caller may not read the definition."
  [{:keys [api]} definition-id]
  (api/fetch-optional api (str "/api/definitions/" definition-id "/elements") nil))

(defn elements-of
  [ctx definition-id]
  (:elements (outline-of ctx definition-id)))

(defn element-label
  [{:keys [id] n :name}]
  (if n (str n " (" id ")") id))

(defn- element-names
  [elements]
  (into {} (map (juxt :id element-label)) elements))

(defn- flow-label
  [names {:keys [id source target] n :name}]
  (str (or n id) ": " (get names source source) " to " (get names target target)))

(defn- under-select
  [params id choices label]
  (when choices
    (let [field (str "ancestor." id)]
      [:select {:name field :id field :aria-label (str label " under")}
       (for [[v l] (cons ["" "Choose the instance"] choices)]
         [:option {:value v :selected (= v (get params field ""))} l])])))

(defn starts-table
  "Where to start: before or after a step, or along a flow; the text alternative of the diagram.
   under is (f element-id), the [value label] choices of ancestor instance where there are any."
  [{:keys [elements flows]} params & [under]]
  (let [names (element-names elements)
        under (or under (constantly nil))
        under? (some (comp under :id) elements)
        under-cell (fn [row id element-id label]
                     (cond-> row under? (conj (under-select params id (under element-id) label))))]
    (list
     (c/table
      {:caption "Where to start" :empty "The definition has no steps."}
      (cond-> ["Step" "Type" "Start"] under? (conj "Under"))
      (for [{:keys [id type]
             :as e} elements
            :let [field (str "start." id)
                  label (str "Start at " (element-label e))]]
        (under-cell
         [(element-label e) (c/type-label type)
          [:select {:name field :id field :aria-label label :data-pick "start" :data-element id}
           (for [[v l] [["" "No"] ["before" "Before it"] ["after" "After it"]]]
             [:option {:value v :selected (= v (get params field ""))} l])]]
         id id label)))
     (when (seq flows)
       [:details {:open (boolean (some #(str/starts-with? % "flow.") (keys params)))}
        [:summary "Start along a sequence flow"]
        (c/table
         {:caption "Sequence flows" :empty "The definition has no flows."}
         (cond-> ["Start" "Flow"] under? (conj "Under"))
         (for [{:keys [id source]
                :as f} flows
               :let [field (str "flow." id)
                     label (flow-label names f)]]
           (under-cell
            [[:input {:type "checkbox" :name field :id field :value "true"
                      :checked (= "true" (get params field))
                      :aria-label (str "Start along " label)}]
             label]
            id source label)))]))))

(defn start-instructions
  [form]
  (let [under (fn [instruction id]
                (let [ancestor (some-> (get form (str "ancestor." id)) parse-uuid)]
                  (cond-> instruction ancestor (assoc :ancestor ancestor))))]
    (vec (concat
          (for [[k v] (sort form)
                :when (and (str/starts-with? k "start.") (#{"before" "after"} v))
                :let [id (subs k 6)]]
            (under {:kind (if (= "before" v) :start-before :start-after) :element-id id} id))
          (for [[k v] (sort form)
                :when (and (str/starts-with? k "flow.") (= "true" v))
                :let [id (subs k 5)]]
            (under {:kind :start-transition :flow-id id} id))))))

(defn skip-fields
  [params]
  (list
   (for [[field label] [["skip-custom-listeners" "Skip custom listeners"]
                        ["skip-io-mappings" "Skip input and output mappings"]]]
     [:label [:input {:type "checkbox" :name field :value "true"
                      :checked (= "true" (get params field))}]
      " " label])))

(defn skips
  [form]
  (cond-> {}
    (= "true" (get form "skip-custom-listeners")) (assoc :skip-custom-listeners? true)
    (= "true" (get form "skip-io-mappings")) (assoc :skip-io-mappings? true)))

;;; Variables

(def types ["string" "boolean" "integer" "long" "short" "double" "date" "json" "xml" "object" "null"])

(defn- json-value
  [s]
  (try
    {:value (json/read-json s)}
    (catch Exception e
      {:problem (str "The value is not valid JSON: " (ex-message e))})))

(defn- object-value
  "An object is kept as its serialized text; nothing is deserialized here."
  [text {fmt "format"
         class-name "class"}]
  (let [fmt (str/trim (str fmt))
        {:keys [problem]} (when (str/starts-with? (str/lower-case fmt) "application/json")
                            (json-value text))]
    (cond
      (str/blank? fmt) {:problem "Give the serialization format of the object."}
      problem {:problem problem}
      :else {:variable (cond-> {:type :object :format fmt :raw text}
                         (not (str/blank? class-name)) (assoc :class (str/trim class-name)))})))

(defn typed-value
  "{:variable {:type :value}} of the form's type and text, or {:problem text}. Text that does
   not read as the type is sent as it is, so that the core says what is wrong with it. An
   object also reads the form's format and class."
  [type-name text form]
  (let [text (str/replace (str text) "\r\n" "\n")
        t (some #{type-name} types)
        trimmed (str/trim text)
        read-as (fn [f] (let [v (f trimmed)] (if (some? v) v text)))]
    (case t
      nil {:problem "Choose a type."}
      "null" {:variable {:type :null}}
      "json" (let [{:keys [value problem]} (json-value text)]
               (if problem {:problem problem} {:variable {:type :json :value value}}))
      "object" (object-value text form)
      {:variable {:type (keyword t)
                  :value (case t
                           "boolean" (read-as #({"true" true "false" false} %))
                           ("short" "integer" "long") (read-as parse-long)
                           "double" (read-as parse-double)
                           "date" trimmed
                           text)}})))

(defn value-fields
  "Type and value inputs; params holds what was typed."
  [{:strs [type value]
    fmt "format"
    class-name "class"}]
  (list
   [:label "Type "
    [:select {:name "type" :id "type"}
     (for [t types]
       [:option {:value t :selected (= t (or type "string"))} t])]]
   [:label "Value "
    ;; the parser drops a newline that starts a textarea
    [:textarea {:name "value" :id "value" :rows 6}
     (if (str/starts-with? (str value) "\n") (str "\n" value) value)]]
   [:label "Format (object only) "
    [:input {:name "format" :id "format" :value (or fmt "application/json")}]]
   [:label "Class (object only, optional) "
    [:input {:name "class" :id "class" :value class-name}]]
   [:p.muted "Booleans are true or false; dates are like 2026-01-31T12:00:00Z; null needs no value."]))

(defn- editable-text
  [{:keys [type value]}]
  (cond
    (nil? value) ""
    (= :json type) (json/write-json-str value)
    :else (str value)))

;;; One run

(defn- run-path
  [ctx run-id & more]
  (c/href ctx (apply str "/runs/" run-id more)))

(defn- definition-of
  [{:keys [api]} {:keys [definition-id]}]
  (api/fetch-optional api (str "/api/definitions/" definition-id) nil))

(defn- title-of
  [{:keys [run-id business-key]}]
  (or (not-empty business-key) (str "run " (c/short-id run-id))))

(defn- may?
  "Whether to offer operation op on the run."
  [ctx op run-id model-key]
  (let [ids {:run-id (str run-id) :definition-key model-key}]
    (case op
      :migrate (access/authorized? ctx :process-definition model-key :migrate-instance)
      :restart (and (access/permitted? ctx :run/start ids)
                    (access/permitted? ctx :history/read ids))
      (access/permitted? ctx op ids))))

(defn may-set?
  [ctx {:keys [run-id ended-at]} definition]
  (and (nil? ended-at) (may? ctx :variables/set run-id (:model-key definition))))

(defn- button-form
  [ctx action id label]
  [:form {:method "post" :action action}
   (layout/csrf-input ctx)
   [:button {:type "submit" :id id} label]])

(defn actions
  "What the caller may do to the run now."
  [ctx {:keys [run-id status ended-at]
        :as run} definition]
  (let [k (:model-key definition)
        link (fn [op id path label]
               (when (may? ctx op run-id k)
                 [:a {:id id :href (run-path ctx run-id path)} label]))
        items (keep identity
                    (if ended-at
                      [(link :restart "restart" "/restart" "Restart\u2026")]
                      (let [suspended? (= "suspended" (some-> status name))
                            verb (if suspended? "activate" "suspend")]
                        [(when (may-set? ctx run definition)
                           [:a {:id "add-variable" :href (run-path ctx run-id "/variables")}
                            "Add variable"])
                         (when (may? ctx (keyword "run" verb) run-id k)
                           (button-form ctx (run-path ctx run-id "/" verb) verb
                                        (str/capitalize verb)))
                         (when-not suspended?
                           (link :run/modify "modify" "/modify" "Modify\u2026"))
                         (link :migrate "migrate" "/migrate" "Migrate\u2026")
                         (link :run/cancel "cancel" "/cancel" "Cancel run\u2026")])))]
    (when (seq items)
      [:div.actions items])))

(defn- shell
  [ctx run heading & content]
  ;; the title has no run after "to" or "in": "Add variable - X"
  {:title (str (str/replace heading #" (to|in)$" "") " - " (title-of run))
   :active "/runs"
   :content (list [:p [:a {:href (run-path ctx (:run-id run))} "Back to the run"]]
                  [:h1 heading " " (title-of run)]
                  content)})

(defn- problem
  [text]
  (when text [:p.problem {:role "alert"} text]))

(defn explanation
  [explain]
  (when explain
    [:pre {:tabindex "0" :role "region" :aria-label "Explanation"} (str/trim (with-out-str (pprint/pprint explain)))]))

(defn refused
  "The page of a command the core would not carry out."
  [ctx run-id {:keys [body]
               :as answer}]
  (update (error/from-api answer) :content
          (fn [content]
            (list content
                  (explanation (:explain body))
                  (when run-id [:p [:a {:href (run-path ctx run-id)} "Back to the run"]])))))

(defn- send!
  "Sends the command; then to the url given by (to body)."
  [ctx run-id body to]
  (let [answer (command ctx body)]
    (if (:error answer)
      {:view (refused ctx run-id answer)}
      {:redirect (to (:body answer))})))

(defn- back
  [ctx run-id]
  (fn [_] (run-path ctx run-id)))

(defn- on-run
  "(f run-id) of the path, else not found."
  [{{:keys [id]} :path-params} f not-found]
  (if-let [run-id (parse-uuid (str id))]
    (f run-id)
    not-found))

(defn- on-run-screen
  "A screen for operation op: (f run definition), when the caller may and the run is in the
   state the operation needs."
  [{:keys [api]
    :as ctx} req op f]
  (on-run req
          (fn [run-id]
            (let [run (api/fetch! api (str "/api/runs/" run-id) nil)
                  definition (definition-of ctx run)
                  ended? (some? (:ended-at run))]
              (cond
                (not (may? ctx op run-id (:model-key definition))) (error/page 403)
                (not= ended? (= :restart op))
                (error/page 409 (if ended? "The run has ended." "The run is not finished."))
                :else (f run definition))))
          (error/page 404)))

(defn- on-run-action
  "As on-run for a post: (f run-id), a result of wf.ui.handler/action."
  [req f]
  (on-run req f {:view (error/page 404)}))

(defn- after-post
  "(f run) for a post that needs the run."
  [{:keys [api]
    :as ctx} run-id f]
  (let [answer (api {:method :get :path (str "/api/runs/" run-id)})]
    (if (:error answer)
      {:view (refused ctx nil answer)}
      (f (:body answer)))))

;; variables

(defn- variable-of
  [{:keys [api]} run-id variable scope]
  (first (:items (api/fetch! api "/api/variables" {"run-id" (str run-id)
                                                   "name" variable
                                                   "scope-id" scope}))))

(defn- upload-form
  "Stores a chosen file as a file or bytes variable; current fixes the name and the kind."
  [ctx run-id current params]
  [:form.edit {:method "post" :enctype "multipart/form-data"
               :action (run-path ctx run-id "/variables/upload")}
   (layout/csrf-input ctx)
   (if current
     (list [:input {:type "hidden" :name "name" :value (:name current)}]
           [:input {:type "hidden" :name "scope" :value (str (:scope-id current))}]
           [:input {:type "hidden" :name "as" :value (name (:type current))}])
     (list [:label "Name " [:input {:name "name" :id "upload-name" :required true
                                    :value (get params "name")}]]
           [:label "Keep as " [:select {:name "as" :id "as"}
                               (for [as ["file" "bytes"]]
                                 [:option {:value as :selected (= as (get params "as"))} as])]]))
   [:label "File " [:input {:type "file" :name "file" :id "file" :required true}]]
   [:button {:type "submit" :id "upload"} (if current "Replace the content" "Upload")]])

(defn- variable-page
  "current is the variable edited, nil to add one."
  [ctx run current params message]
  (let [run-id (:run-id run)
        n (:name current)
        scope (:scope-id current)
        binary? (contains? #{:file :bytes} (:type current))
        action (run-path ctx run-id "/variables")
        hidden (list
                (layout/csrf-input ctx)
                (when current
                  (list [:input {:type "hidden" :name "name" :value n}]
                        [:input {:type "hidden" :name "scope" :value (str scope)}])))]
    (shell
     ctx run (if current "Edit variable in" "Add variable to")
     (when (and current (not= scope run-id))
       [:p.muted "Local to a step (scope " (c/short-id scope) ")."])
     (problem message)
     (if binary?
       (list
        [:p "The variable " [:code n] " holds "
         (if (= :file (:type current))
           (list "the file " [:a {:href (c/href ctx (str "/files/" (:file-id current)))
                                  :download true}
                              (or (not-empty (:filename current)) "file")])
           "bytes")
         ". A new file replaces its content."]
        (upload-form ctx run-id current params))
       [:form.edit {:method "post" :action action}
        hidden
        (if current
          [:p "Name " [:code n]]
          [:label "Name " [:input {:name "name" :id "name" :required true :value (get params "name")}]])
        (value-fields params)
        [:button {:type "submit" :id "save"} "Save variable"]])
     (when-not current
       (list [:h2 "Or upload a file"]
             (upload-form ctx run-id nil params)))
     (when current
       [:form.actions {:method "post" :action action}
        hidden
        [:input {:type "hidden" :name "remove" :value "true"}]
        [:button {:type "submit" :id "remove"} "Remove variable"]]))))

(defn variable
  [ctx req]
  (on-run-screen
   ctx req :variables/set
   (fn [run _]
     (let [{n "name"
            scope "scope"} (c/params req)
           current (when (seq n)
                     (variable-of ctx (:run-id run) n (or (not-empty scope) (str (:run-id run)))))]
       (if (and (seq n) (not current))
         (error/page 404 "The run has no such variable.")
         (variable-page ctx run current
                        (when current
                          {"type" (name (:type current))
                           "value" (editable-text current)
                           "format" (:format current)
                           "class" (:class current)})
                        nil))))))

(defn- invalid-variable
  "[message explain]; the value's own error where there is one, as the rest of the union's
   explanation is about file values."
  [{:keys [message body]} n]
  (if-let [errors (seq (get-in body [:explain :variables n :value]))]
    [(str n ": " (str/join "; " errors)) nil]
    [message (:explain body)]))

(defn- change-variable
  "Sets or, without v, removes the variable the form names; on a problem the edit screen again."
  [ctx run-id {n "name"
               scope "scope"
               :as form} {v :variable
                          message :problem}]
  (let [local (when-let [s (parse-uuid (str scope))]
                (when (not= s run-id) {:scope s :local? true}))
        body (merge {:command :variables/set :run-id run-id} local
                    (if v {:variables {n v}} {:remove [n]}))
        again (fn [status message explain]
                (after-post
                 ctx run-id
                 (fn [run]
                   (let [current (when (seq scope) (variable-of ctx run-id n scope))]
                     {:view (-> (variable-page ctx run current form message)
                                (assoc :status status)
                                (update :content concat [(explanation explain)]))}))))]
    (cond
      (str/blank? n) (again 400 "Give the variable a name." nil)
      message (again 400 message nil)
      :else (let [{:keys [error]
                   :as answer} (command ctx body)]
              (case error
                nil {:redirect (run-path ctx run-id "?tab=variables")}
                :invalid (apply again 400 (invalid-variable answer n))
                {:view (refused ctx run-id answer)})))))

(defn set-variable
  [ctx {:keys [form]
        :as req}]
  (on-run-action
   req
   (fn [run-id]
     (change-variable ctx run-id form
                      (when-not (= "true" (get form "remove"))
                        (typed-value (get form "type") (get form "value") form))))))

(defn- uploaded
  "{:variable} of the posted file, or {:problem}."
  [{:strs [file as]}]
  (let [{:keys [filename content-type]
         content :bytes} (when (map? file) file)]
    (if (or (nil? content) (str/blank? filename))
      {:problem "Choose a file."}
      (let [data (.encodeToString (Base64/getEncoder) ^bytes content)]
        {:variable
         (if (= "bytes" as)
           {:type :bytes :value data}
           {:type :file
            :filename (str/replace filename #"^.*[/\\]" "")
            :mime (if (re-matches #"[\w.+-]+/[\w.+-]+" (str content-type))
                    content-type
                    "application/octet-stream")
            :value data})}))))

(defn upload-variable
  [ctx {:keys [form]
        :as req}]
  (on-run-action req (fn [run-id] (change-variable ctx run-id form (uploaded form)))))

;; suspend, activate, cancel

(defn suspension
  [ctx req suspend?]
  (on-run-action
   req
   (fn [run-id]
     (send! ctx run-id {:command (if suspend? :run/suspend :run/activate) :run-id run-id}
            (back ctx run-id)))))

(defn confirm-cancel
  [ctx req]
  (on-run-screen
   ctx req :run/cancel
   (fn [run _]
     (let [n (count (:steps run))]
       (shell
        ctx run "Cancel"
        [:p [:strong n " open " (if (= 1 n) "step" "steps")]
         " will be canceled and the run will end. This cannot be undone."]
        [:form.edit {:method "post" :action (run-path ctx (:run-id run) "/cancel")}
         (layout/csrf-input ctx)
         [:label "Reason " [:input {:name "reason" :id "reason"}]]
         [:button {:type "submit"} "Cancel the run"]
         [:a {:href (run-path ctx (:run-id run))} "Keep it"]])))))

(defn cancel
  [ctx {:keys [form]
        :as req}]
  (on-run-action
   req
   (fn [run-id]
     (let [reason (str/trim (str (get form "reason")))]
       (send! ctx run-id (cond-> {:command :run/cancel :run-id run-id}
                           (seq reason) (assoc :reason reason))
              (back ctx run-id))))))

;; modify

(defn- instance-label
  "steps is {step-id step}; the enclosing instance tells instances of a step apart."
  [names steps {:keys [parent-id]
                :as step}]
  (let [one (fn [{:keys [process-step-id step-name step-id]}]
              (str (or step-name (get names (diagram/step-id process-step-id)) process-step-id)
                   (when (str/ends-with? (str process-step-id) "#multiInstanceBody")
                     ", all instances")
                   " [" (c/short-id step-id) "]"))]
    (str (one step) (some->> (get steps parent-id) one (str " in ")))))

(defn- drawing-view
  "modes are the [value label] choices of what picking a step in the drawing does."
  [ctx run definition outline modes]
  (when-let [drawing (when definition (definitions/drawing-of ctx definition))]
    (diagram/view drawing {:id (:definition-id run)
                           :label (str "Diagram of " (title-of run))
                           :open (frequencies (keep (comp diagram/step-id :process-step-id)
                                                    (:steps run)))
                           :pick (when (seq (:elements outline))
                                   {:modes modes :ids (map :id (:elements outline))})})))

(def ^:private start-modes [["before" "Start before it"] ["after" "Start after it"]])

(defn- ancestors-of
  "(f element-id): the instances a start there could go under, nil when the core can tell."
  [{:keys [elements]} {:keys [run-id steps]}]
  (let [scope-of (into {} (map (juxt :id :scope)) elements)
        names (element-names elements)
        by-id (into {} (map (juxt :step-id identity)) steps)
        at (group-by (comp diagram/step-id :process-step-id) steps)
        body? #(str/includes? (str (:process-step-id %)) "#")]
    (fn [element-id]
      (let [chain (take-while some? (rest (iterate scope-of element-id)))]
        (when (some #(< 1 (count (remove body? (at %)))) chain)
          (concat (for [s (concat (filter body? (at element-id)) (mapcat at chain))]
                    [(str (:step-id s)) (instance-label names by-id s)])
                  [[(str run-id) "New enclosing instances"]]))))))

(defn- modify-page
  [ctx run definition params message]
  (let [{:keys [elements]
         :as outline} (outline-of ctx (:definition-id run))
        names (element-names elements)
        types (into {} (map (juxt :id :type)) elements)
        steps (into {} (map (juxt :step-id identity)) (:steps run))]
    (shell
     ctx run "Modify"
     (problem message)
     (drawing-view ctx run definition outline (conj start-modes ["cancel" "Cancel it"]))
     [:form.edit {:method "post" :action (run-path ctx (:run-id run) "/modify")}
      (layout/csrf-input ctx)
      [:h2 "Cancel open steps"]
      (c/table
       {:caption "Open steps" :empty "No step is open."}
       ["Cancel" "Step" "Type"]
       (for [{:keys [step-id process-step-id]
              :as s} (:steps run)
             :let [field (str "cancel." step-id)]]
         [[:input {:type "checkbox" :name field :id field :value "true"
                   :checked (= "true" (get params field))
                   :data-pick "cancel"
                   :data-element (if (str/includes? (str process-step-id) "#")
                                   process-step-id
                                   (diagram/step-id process-step-id))
                   :aria-label (str "Cancel " (instance-label names steps s))}]
          (instance-label names steps s) (c/step-type-label types s)]))
      [:h2 "Start steps"]
      (starts-table outline params (ancestors-of outline run))
      [:label "Why " [:input {:name "annotation" :id "annotation" :value (get params "annotation")}]]
      (skip-fields params)
      [:button {:type "submit" :id "review"} "Review changes"]])))

(defn modify
  [ctx req]
  (on-run-screen
   ctx req :run/modify
   (fn [run definition]
     (modify-page ctx run definition {} nil))))

(defn- cancel-instructions
  "Cancellations of the open steps ticked in the form."
  [run form]
  (let [waiting (into #{} (comp (filter #(= "async" (some-> (:kind %) name))) (keep :step-id))
                      (:jobs run))]
    (vec (for [{:keys [step-id]} (:steps run)
               :when (= "true" (get form (str "cancel." step-id)))]
           {:kind :cancel :step-id step-id :transition? (contains? waiting step-id)}))))

(defn- review-page
  "What the modification will do, with the form carried over to be confirmed."
  [ctx run form starts cancels message]
  (let [{:keys [elements flows]} (outline-of ctx (:definition-id run))
        names (element-names elements)
        flows (into {} (map (juxt :id identity)) flows)
        steps (into {} (map (juxt :step-id identity)) (:steps run))
        n (+ (count starts) (count cancels))]
    (shell
     ctx run "Confirm changes to"
     (problem message)
     [:ul
      (for [{:keys [kind element-id flow-id ancestor]} starts]
        [:li (case kind
               :start-before (list "Start before " (get names element-id element-id))
               :start-after (list "Start after " (get names element-id element-id))
               (list "Start along " (flow-label names (get flows flow-id {:id flow-id}))))
         (cond
           (= ancestor (:run-id run)) " in new enclosing instances"
           ancestor (list " under " (some->> (steps ancestor) (instance-label names steps))))])
      (for [{:keys [step-id]} cancels]
        [:li "Cancel " (instance-label names steps (steps step-id))])]
     [:form.edit {:method "post" :action (run-path ctx (:run-id run) "/modify")}
      (layout/csrf-input ctx)
      (for [[k v] (sort form)
            :when (not (#{"csrf" "confirm" "confirmed"} k))]
        [:input {:type "hidden" :name k :value v}])
      [:input {:type "hidden" :name "confirmed" :value "true"}]
      (when (< preview/typed-above n)
        [:label "Type " n " to confirm "
         [:input {:name "confirm" :id "confirm" :inputmode "numeric" :autocomplete "off"
                  :required true :pattern (str n)}]])
      [:button {:type "submit" :id "apply"} "Apply " n (if (= 1 n) " change" " changes")]
      [:a {:href (run-path ctx (:run-id run) "/modify")} "Start over"]])))

(defn apply-modification
  [ctx {:keys [form]
        :as req}]
  (on-run-action
   req
   (fn [run-id]
     (after-post
      ctx run-id
      (fn [run]
        (let [starts (start-instructions form)
              cancels (cancel-instructions run form)
              ;; starts first: cancelling the last step ends the run
              instructions (into starts cancels)
              n (count instructions)
              typed? (or (<= n preview/typed-above) (= (str n) (str/trim (str (get form "confirm")))))
              annotation (str/trim (str (get form "annotation")))]
          (cond
            (zero? n) {:view (assoc (modify-page ctx run (definition-of ctx run) form
                                                 "Choose a step to start or cancel.")
                                    :status 400)}
            (not= "true" (get form "confirmed"))
            {:view (on-run-screen ctx req :run/modify
                                  (fn [_ _] (review-page ctx run form starts cancels nil)))}
            (not typed?) {:view (assoc (review-page ctx run form starts cancels
                                                    (str "Type " n " to confirm."))
                                       :status 400)}
            :else (send! ctx run-id (cond-> (merge {:command :run/modify :run-id run-id
                                                    :instructions instructions}
                                                   (skips form))
                                      (seq annotation) (assoc :annotation annotation))
                         (back ctx run-id)))))))))

;; migrate

(defn mapping-of
  "The instructions of the form's map.<source> and trigger.<source> fields."
  [fields]
  (vec (for [[k v] (sort fields)
             :when (and (str/starts-with? k "map.") (seq v))
             :let [source (subs k 4)]]
         (cond-> {:source source :target v}
           (= "true" (get fields (str "trigger." source))) (assoc :update-event-trigger? true)))))

(defn migration-plan
  "The core's preview of migrating; without instructions it judges those it suggests."
  [{:keys [api]} source-id target-id instructions run-ids]
  (api {:method :get
        :path "/api/reports/migration-plan"
        :query {"source-definition-id" source-id
                "target-definition-id" target-id
                "run-ids" (not-empty (str/join "," run-ids))
                "instruction" (for [{:keys [source target update-event-trigger?]} instructions]
                                (str source ":" target (when update-event-trigger? ":update")))}}))

(defn mapping-table
  "A target choice per source step, filled in from instructions."
  [sources targets instructions findings]
  (let [chosen (into {} (map (juxt :source identity)) instructions)
        by-type (group-by :type targets)
        failures (into {} (map (fn [{:keys [instruction failures]}]
                                 [(:source instruction) failures]))
                       findings)]
    (c/table
     {:caption "Mapping" :empty "The definition has no steps."}
     ["From" "To" "Event trigger" "Problems"]
     (for [{:keys [id type]
            :as e} sources
           :let [{:keys [target update-event-trigger?]} (chosen id)
                 field (str "map." id)]]
       [(element-label e)
        [:select {:name field :id field :aria-label (str "Map " (element-label e) " to")}
         [:option {:value ""} "Not mapped"]
         (for [{t :id
                :as candidate} (by-type type)]
           [:option {:value t :selected (= t target)} (element-label candidate)])]
        [:label [:input {:type "checkbox" :name (str "trigger." id) :value "true"
                         :checked (boolean update-event-trigger?)
                         :aria-label (str "Update the event trigger of " (element-label e))}]
         " Update"]
        (when-let [f (failures id)]
          [:span.problem (str/join "; " f)])]))))

(defn versions
  "Process definitions of a key the caller may read, newest first."
  [{:keys [api]} model-key]
  (when (seq model-key)
    (->> (:items (api/fetch! api "/api/definitions" {"model-key" model-key "kind" "process"
                                                     "limit" 1000}))
         (sort-by :version >))))

(defn- target-page
  [ctx run definition wanted]
  (let [own (:model-key definition)
        k (or (not-empty wanted) own)
        rows (remove #(= (:definition-id %) (:definition-id run)) (versions ctx k))
        action (run-path ctx (:run-id run) "/migrate")]
    (shell
     ctx run "Migrate"
     [:p "Now on " own " v" (:version definition) ". Choose the definition to move to."]
     [:form.filters {:method "get" :action action}
      [:label "Definition key " [:input {:name "key" :id "key" :value k}]]
      [:button {:type "submit"} "Show versions"]]
     (c/table
      {:caption "Targets" :empty "No other version of that key."}
      ["Definition" "Version"]
      (for [{:keys [definition-id version]
             n :name
             mk :model-key} rows]
        [[:a {:id (str "target-" definition-id)
              :href (c/href ctx (str "/runs/" (:run-id run) "/migrate") {"target" definition-id})}
          (or n mk)]
         (str "v" version)])))))

(defn- plan-page
  [{:keys [api]
    :as ctx} run target-id params]
  (let [source-id (:definition-id run)
        run-id (:run-id run)
        target (api/fetch! api (str "/api/definitions/" target-id) nil)
        checked? (= "true" (get params "checked"))
        given (mapping-of params)
        answer (migration-plan ctx source-id target-id (when checked? given) [run-id])]
    (if (:error answer)
      (refused ctx run-id answer)
      (let [{:keys [instruction-findings runs]
             :as plan} (:body answer)
            mapping (if checked? given (vec (:instructions plan)))
            blocked (mapcat :failures runs)
            action (run-path ctx run-id "/migrate")]
        (shell
         ctx run "Migrate"
         [:p "To " (:model-key target) " v" (:version target) "."]
         (when (empty? mapping) (problem "Map at least one step."))
         (when (seq blocked)
           [:div {:role "alert"}
            [:p.problem "This run cannot be migrated with this mapping:"]
            [:ul (for [f blocked] [:li f])]])
         (when (seq instruction-findings)
           (problem "Some instructions are not allowed; see Problems below."))
         [:form.edit {:method "get" :action action}
          [:input {:type "hidden" :name "target" :value (str target-id)}]
          [:input {:type "hidden" :name "checked" :value "true"}]
          (mapping-table (elements-of ctx source-id) (elements-of ctx target-id) mapping
                         (when (seq mapping) instruction-findings))
          [:button {:type "submit" :id "check"} "Check mapping"]]
         (when (and (seq mapping) (empty? blocked) (empty? instruction-findings))
           [:form.edit {:method "post" :action action}
            (layout/csrf-input ctx)
            [:input {:type "hidden" :name "target" :value (str target-id)}]
            (for [{:keys [source target update-event-trigger?]} mapping]
              (list [:input {:type "hidden" :name (str "map." source) :value target}]
                    (when update-event-trigger?
                      [:input {:type "hidden" :name (str "trigger." source) :value "true"}])))
            (skip-fields params)
            [:p "The mapping above, as last checked, will be applied to this run."]
            [:button {:type "submit" :id "migrate"} "Migrate the run"]]))))))

(defn migrate
  [ctx req]
  (on-run-screen
   ctx req :migrate
   (fn [run definition]
     (let [{:strs [target]
            wanted "key"
            :as params} (c/params req)]
       (cond
         (str/blank? target) (target-page ctx run definition wanted)
         (not (parse-uuid target)) (error/page 404)
         :else (plan-page ctx run (parse-uuid target) params))))))

(defn apply-migration
  [ctx {:keys [form]
        :as req}]
  (on-run-action
   req
   (fn [run-id]
     (let [target (parse-uuid (str (get form "target")))
           mapping (mapping-of form)]
       (if (or (not target) (empty? mapping))
         {:view (error/page 400 "Choose a target and map at least one step.")}
         (send! ctx run-id (merge {:command :run/migrate :run-id run-id :definition {:id target}
                                   :instructions mapping}
                                  (skips form))
                (back ctx run-id)))))))

;; restart

(defn- restart-page
  [ctx run definition params message]
  (shell
   ctx run "Restart"
   [:p "A new run is started on the same definition, at the steps chosen. This one stays as it is."]
   (problem message)
   (drawing-view ctx (dissoc run :steps) definition
                 (outline-of ctx (:definition-id run)) start-modes)
   [:form.edit {:method "post" :action (run-path ctx (:run-id run) "/restart")}
    (layout/csrf-input ctx)
    (starts-table (outline-of ctx (:definition-id run)) params)
    (for [[field label] [["initial-variables" "Use the variables the run started with"]
                         ["without-business-key" "Leave out the business key"]]]
      [:label [:input {:type "checkbox" :name field :value "true"
                       :checked (= "true" (get params field))}]
       " " label])
    (skip-fields params)
    [:button {:type "submit" :id "apply"} "Restart"]]))

(defn restart
  [ctx req]
  (on-run-screen
   ctx req :restart
   (fn [run definition]
     (restart-page ctx run definition {} nil))))

(defn restart-options
  [form]
  (cond-> (skips form)
    (= "true" (get form "initial-variables")) (assoc :initial-variables? true)
    (= "true" (get form "without-business-key")) (assoc :without-business-key? true)))

(defn apply-restart
  [ctx {:keys [form]
        :as req}]
  (on-run-action
   req
   (fn [run-id]
     (after-post
      ctx run-id
      (fn [run]
        (let [instructions (start-instructions form)]
          (if (empty? instructions)
            {:view (assoc (restart-page ctx run (definition-of ctx run) form
                                        "Choose a step to start at.")
                          :status 400)}
            (send! ctx run-id (merge {:command :run/restart
                                      :definition {:id (:definition-id run)}
                                      :run-ids [run-id]
                                      :instructions instructions}
                                     (restart-options form))
                   (fn [{:keys [runs]}]
                     (run-path ctx (:run-id (first runs))))))))))))
