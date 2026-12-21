;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.authz.context
  "The caller's rules for the current request (DESIGN 9.2). Services check against it; with none
   bound (engine work, or enforcement off) everything is allowed.

   Denials are ex-info {:type :authz/denied :user-id :missing [{:permission :resource :id}]}."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.authz :as authz]
            [wf.authz.mapping :as mapping]))

(def ^:dynamic *authz*
  "{:principal {:user-id :groups} :rules [rule]} or nil."
  nil)

(defmacro internal
  "Runs follow-on work of an operation that was already authorized."
  [& body]
  `(binding [*authz* nil] ~@body))

(def admin-group "wf-admin")

(def ^:private resource-names
  {:user "User" :group "Group" :group-membership "Group membership"
   :authorization "Authorization" :filter "Filter" :process-definition "ProcessDefinition"
   :process-instance "ProcessInstance" :task "Task" :deployment "Deployment"
   :decision-definition "DecisionDefinition" :batch "Batch" :system "System"
   :decision-requirements-definition "DecisionRequirementsDefinition"})

(defn resource-name
  [r]
  (get resource-names r (name r)))

(defn permission-name
  [p]
  (str/upper-case (str/replace (name p) "-" "_")))

(defn scoped
  "The query spec restricted to what the caller may read."
  [spec]
  (cond-> spec *authz* (assoc :authz *authz*)))

(defn- compiled
  []
  (authz/compile-rules (:rules *authz*) (:principal *authz*)))

(defn allowed?
  "May the caller use `permission` on the resource; a nil id means all of them."
  [resource permission id]
  (or (nil? *authz*) (authz/decide (compiled) resource id permission)))

(defn- missing
  "The alternatives of the first clause of `command` that fails, or nil."
  [command ids]
  (let [c (compiled)]
    (some (fn [alternatives]
            (let [usable (for [[resource permission id-key] alternatives
                               :when (or (= :any id-key) (some? (get ids id-key)))]
                           {:resource resource :permission permission
                            :id (some-> (get ids id-key) str)})]
              (when-not (some #(authz/decide c (:resource %) (:id %) (:permission %)) usable)
                (vec (remove #(= :work-external-task (:permission %)) usable)))))
          (or (mapping/commands command)
              (throw (ex-info "Unknown command" {:command command}))))))

(defn permitted?
  "`wf.authz/permitted?` for the caller."
  [command ids]
  (or (nil? *authz*) (nil? (missing command ids))))

(defn- named
  [id]
  (when (and id (not= "*" id)) id))

(defn- phrase
  [{:keys [resource permission id]}]
  (str "'" (permission-name permission) "' permission on resource "
       (if (named id)
         (str "'" id "' of type '" (resource-name resource) "'")
         (str "'" (resource-name resource) "'"))))

(defn deny!
  [alternatives]
  (let [user-id (:user-id (:principal *authz*))]
    (throw (ex-info (str "The user with id '" user-id "' does not have "
                         (if (= 1 (count alternatives))
                           (str (phrase (first alternatives)) ".")
                           (str "one of the following permissions: "
                                (str/join " or " (map phrase alternatives)))))
                    {:type :authz/denied :user-id user-id
                     :missing (mapv #(update % :id named) alternatives)}))))

(defn check!
  "Throws :authz/denied unless the caller may run `command` of wf.authz.mapping/commands. `ids`
   names its resources; \"*\" stands for every one."
  [command ids]
  (when *authz*
    (when-let [m (missing command ids)]
      (deny! m))))

(defn admin?
  []
  (or (nil? *authz*) (boolean (some #{admin-group} (:groups (:principal *authz*))))))

(defn require-admin!
  []
  (when-not (admin?)
    (throw (ex-info "ENGINE-03029 Required admin authenticated group or user."
                    {:type :authz/denied}))))

(defn run-info
  "{:definition-key :open} of a run, or nil."
  [db run-id]
  (let [q (fn [where]
            (jdbc/execute-one! db [(str "SELECT d.model_key AS definition_key, r.open FROM wf.runs r"
                                        " JOIN wf.definitions d ON d.definition_id = r.definition_id"
                                        " WHERE r.run_id = ?" where)
                                   run-id]
                               {:builder-fn rs/as-unqualified-kebab-maps}))]
    ;; the open partition first: the common case, and it avoids locking every month
    (or (q " AND r.open") (q ""))))

(defn run-ids
  "The ids map of a run for `check!`."
  [db run-id]
  {:run-id (str run-id) :definition-key (:definition-key (run-info db run-id))})
