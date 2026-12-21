;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.identity
  "Import of users, groups, memberships, authorizations and filters (DESIGN 11.3 step 3).
   Camunda's admin group camunda-admin becomes wf-admin and merges with it. Password hashes are
   kept as they are; they are replaced on the first successful sign-in. Unknown permissions and
   authorizations that cannot be expressed are reported, never dropped silently."
  (:require [charred.api :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wf.id :as id]
            [wf.identity.password :as password]
            [wf.import.ids :as ids]
            [wf.import.items :as items]
            [wf.import.source :as source]
            [wf.service.identity :as svc]))

(def ^:private permission-bits
  (delay (edn/read-string (slurp (io/resource "import/camunda-permissions.edn")))))

(def ^:private resource-names (into {} (map (fn [[k v]] [v k])) svc/resource-types))

;; resource types whose ids are source row ids, not names
(def ^:private id-types #{:deployment :filter :process-instance :task :batch :historic-task
                          :historic-process-instance})

(defn group-id
  "Target id of a source group."
  [g]
  (if (= "camunda-admin" g) "wf-admin" g))

(defn- perm-key
  [n]
  (keyword (str/lower-case (str/replace n "_" "-"))))

(defn permissions
  "[#{perm-keyword} [unknown]] for a permission mask of a resource type."
  [resource-type mask]
  (cond
    (= mask Integer/MAX_VALUE) [#{:all} []]
    (zero? mask) [#{:none} []]
    :else
    (let [bits (get @permission-bits resource-type {})
          hits (filter (fn [[bit _]] (pos? (bit-and mask bit))) bits)
          covered (reduce bit-or 0 (map first hits))
          names (map second hits)]
      [(set (filter svc/permissions (map perm-key names)))
       (cond-> (vec (remove (comp svc/permissions perm-key) names))
         (pos? (bit-and mask (bit-not covered))) (conj (str "mask " mask)))])))

(defn- rule
  [a]
  (let [type (case (:type a) 0 :global 1 :grant 2 :revoke)
        rtype (resource-names (:resource-type a))
        [perms unknown] (permissions (:resource-type a) (:perms a))
        rid (let [r (:resource-id a)]
              (if (and (id-types rtype) (not= "*" r)) (id/uuid->text (ids/uuid r)) r))]
    {:rule (cond-> {:type type :resource-type (:resource-type a) :resource-id rid :permissions perms}
             (= :global type) (assoc :user-id "*")
             (and (not= :global type) (:user-id a)) (assoc :user-id (:user-id a))
             (and (not= :global type) (:group-id a)) (assoc :group-id (group-id (:group-id a))))
     :unknown unknown
     :source (:id a)
     :usable (and rtype (seq perms))}))

(defn- ignore-exists
  [f]
  (try (f) (catch clojure.lang.ExceptionInfo e
             (when-not (= :identity/exists (:type (ex-data e))) (throw e)))))

(defn import!
  "Imports identity data from the source. Returns {:users n :groups n :memberships n :rules n
   :filters n :skipped [..]}; each item is recorded in wf.import_items (kinds :user :group
   :authorization :filter), so a second run adds only what is new."
  [{:keys [ds] :as isvc} src]
  (let [skipped (volatile! [])
        note! (fn [what id reason] (vswap! skipped conj {:what what :id id :reason reason}))
        done? (fn [kind sid] (= :done (:status (items/get-item isvc ds kind sid))))
        mark! (fn [kind sid] (items/put! isvc ds kind sid {:status :done}))
        n (volatile! {:users 0 :groups 0 :memberships 0 :rules 0 :filters 0})
        bump! (fn [k] (vswap! n update k inc))]
    (svc/seed! isvc)
    (doseq [g (source/groups src)
            :let [gid (group-id (:id g))]
            :when (not (done? :group (:id g)))]
      (when-not (svc/get-group isvc gid)
        (ignore-exists #(svc/create-group! isvc {:group-id gid :name (or (:name g) gid)
                                                 :type (:type g)}))
        (bump! :groups))
      (mark! :group (:id g)))
    (doseq [u (source/users src)
            :when (not (done? :user (:id u)))]
      (when-not (svc/get-user isvc (:id u))
        (ignore-exists #(svc/create-user! isvc {:user-id (:id u) :first-name (:first u)
                                                :last-name (:last u) :email (:email u)
                                                :password-hash (password/camunda-hash (:pwd u) (:salt u))}))
        (when-not (password/camunda-hash (:pwd u) (:salt u))
          (note! :user (:id u) "password hash is not SHA-512; the user must reset the password"))
        (bump! :users))
      (mark! :user (:id u)))
    (doseq [m (source/memberships src)
            :let [k (str (:user-id m) "|" (:group-id m))]
            :when (not (done? :membership k))]
      (ignore-exists #(svc/add-membership! isvc (:user-id m) (group-id (:group-id m))))
      (bump! :memberships)
      (mark! :membership k))
    (doseq [t (source/tenants src)]
      (note! :tenant (:id t) "tenants are not supported"))
    (doseq [a (source/authorizations src)
            :when (not (done? :authorization (:id a)))]
      (let [{:keys [rule unknown usable]} (rule a)]
        (doseq [u unknown] (note! :authorization (:id a) (str "unknown permission " u)))
        (if-not usable
          (note! :authorization (:id a) "resource type or permissions not supported")
          (try (if (= :grant (:type rule))
                 (svc/grant! isvc [(select-keys rule [:user-id :group-id :resource-type :resource-id
                                                      :permissions])])
                 (ignore-exists #(svc/create-rule! isvc rule)))
               (bump! :rules)
               (mark! :authorization (:id a))
               (catch clojure.lang.ExceptionInfo e
                 (note! :authorization (:id a) (ex-message e)))))))
    (doseq [f (source/filters src)
            :when (not (done? :filter (:id f)))]
      (try
        (let [fsvc (assoc isvc :ids (constantly (ids/uuid (:id f))))]
          (svc/create-filter! fsvc {:resource-type (:resource-type f) :name (:name f) :owner (:owner f)
                                    :query (json/read-json (or (:query f) "{}"))
                                    :properties (some-> (:properties f) json/read-json)})
          (bump! :filters)
          (mark! :filter (:id f)))
        (catch clojure.lang.ExceptionInfo e
          (note! :filter (:id f) (ex-message e)))))
    (assoc @n :skipped @skipped)))
