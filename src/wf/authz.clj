;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.authz
  "Camunda 7.24 authorization (D9.2). Pure.

   Rule: {:type :global|:grant|:revoke :user-id :group-id :resource-type int
          :resource-id str :permissions #{kw}}
   On a :revoke rule, :permissions are the permissions taken away."
  (:require [wf.authz.mapping :as mapping]))

(def resources mapping/resources)

(defn resource-type
  "Camunda's number for a resource keyword (numbers pass through)."
  [r]
  (if (int? r) r (or (get-in resources [r :type])
                     (throw (ex-info "Unknown resource type" {:resource r})))))

(defn- applies?
  "Level a rule belongs to for this principal, or nil."
  [{:keys [user-id groups]} rule]
  (case (:type rule)
    :global :global
    (:grant :revoke) (cond
                       (and user-id (= user-id (:user-id rule))) :user
                       (and (:group-id rule) (some #{(:group-id rule)} groups)) :group)))

(defn compile-rules
  "Indexes the principal's rules for repeated `decide` calls."
  [rules principal]
  (reduce (fn [c rule]
            (if-let [level (applies? principal rule)]
              (cond-> (update-in c [:index [(:resource-type rule) (:resource-id rule)] level]
                                 (fnil conj []) rule)
                (= :revoke (:type rule)) (assoc :revokes? true))
              ;; Camunda also counts revokes for user "*" although they never match
              (cond-> c (and (= :revoke (:type rule)) (= "*" (:user-id rule))) (assoc :revokes? true))))
          {:index {} :revokes? false}
          rules))

(defn- has?
  [rule permission]
  (let [ps (:permissions rule)]
    (boolean (or (contains? ps permission) (contains? ps :all)))))

(defn- verdict
  "true, false or nil (no say) for the rules of one level and resource id."
  [rules permission revokes?]
  (cond
    (some #(and (not= :revoke (:type %)) (has? % permission)) rules) true
    ;; Like Camunda's authorizationCheckRevokes=auto: denials only count once the
    ;; principal has some revoke. A global rule lacking the permission then denies.
    (and revokes? (some (fn [r] (case (:type r)
                                  :revoke (has? r permission)
                                  :global (not (has? r permission))
                                  false))
                        rules))
    false))

(defn decide
  "`authorized?` over compiled rules. A nil or \"*\" id consults only \"*\" rules."
  [{:keys [index revokes?]} rtype resource-id permission]
  (let [rtype (resource-type rtype)
        id    (some-> resource-id str)
        ids   (if (and id (not= "*" id)) [id "*"] ["*"])]
    (true? (first (for [level [:user :group :global]
                        i     ids
                        :let  [v (verdict (get-in index [[rtype i] level]) permission revokes?)]
                        :when (some? v)]
                    v)))))

(defn authorized?
  "May the principal {:user-id :groups} use `permission` on the resource?"
  [rules principal rtype resource-id permission]
  (decide (compile-rules rules principal) rtype resource-id permission))

(defn permitted?
  "Checks a command of wf.authz.mapping/commands. `ids` supplies the resource ids
   it names, e.g. {:run-id u :definition-key \"invoice\"}. An alternative whose id
   is absent is skipped (a standalone task has no definition)."
  [rules principal command ids]
  (let [clauses (or (get mapping/commands command)
                    (throw (ex-info "Unknown command" {:command command})))
        c       (compile-rules rules principal)]
    (every? (fn [alternatives]
              (some (fn [[resource permission id-key]]
                      (when (or (= :any id-key) (some? (get ids id-key)))
                        (decide c resource (get ids id-key) permission)))
                    alternatives))
            clauses)))
