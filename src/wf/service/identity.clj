;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.identity
  "Local users, groups, memberships and authorization rules (DESIGN 9.1, 9.2, STORAGE 3.6).
   Every change is events on identity or access-rule streams, projected in the same transaction.
   Password hashes and lockout counters are written directly and never logged.

   A user's memberships are events on the user's stream, and deleting a user or group appends one
   event per affected row, so that each row is rebuilt from a single stream.

   Config (`service`):
     :ds :kind      DataSource and :h2 or :postgres
     :clock :ids    default Instant/now and wf.id/uuid7
     :lockout       {:max-attempts 10 :delay-base 3 :delay-factor 2 :delay-max 60}, seconds (Camunda)

   Changing functions take an optional last map {:actor user-id}. Failures are ex-info with :type
   :identity/bad-request, :identity/exists or :identity/not-found."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.id :as id]
            [wf.identity.password :as password]
            [wf.projection :as proj]
            [wf.projection.sql :as psql]
            [wf.schema.event :as ev]
            [wf.store.dialect :as dialect]
            [wf.store.events :as events])
  (:import (java.sql SQLException)
           (java.time Instant LocalDate OffsetDateTime)
           (java.time.temporal ChronoUnit)
           (java.util UUID)))

(def resource-types
  "Camunda 7 resource type numbers."
  {:application 0 :user 1 :group 2 :group-membership 3 :authorization 4 :filter 5
   :process-definition 6 :task 7 :process-instance 8 :deployment 9 :decision-definition 10
   :tenant 11 :tenant-membership 12 :batch 13 :decision-requirements-definition 14 :report 15
   :dashboard 16 :operation-log-category 17 :optimize 18 :historic-task 19
   :historic-process-instance 20 :system 21})

(def ^:private resource-names (into {} (map (fn [[k v]] [v (name k)])) resource-types))

(def permissions
  "Camunda 7 permission names, and ours."
  #{:none :all :read :update :create :delete :access :read-task :update-task :create-instance
    :read-instance :update-instance :delete-instance :read-history :delete-history :task-work
    :task-assign :migrate-instance :retry-job :suspend :suspend-instance :update-instance-variable
    :update-task-variable :update-variable :read-variable :read-history-variable
    :read-instance-variable :update-history :delete-batch-history :read-batch-history :set
    :create-batch-migrate-process-instances :create-batch-modify-process-instances
    :create-batch-restart-process-instances :create-batch-delete-running-process-instances
    :create-batch-delete-finished-process-instances :create-batch-delete-decision-instances
    :create-batch-set-job-retries :create-batch-set-external-task-retries
    :create-batch-update-process-instances-suspend :create-batch-set-removal-time
    :create-batch-set-variables :work-external-task :read-task-variable
    :create-batch-correlate-message :edit :share})

(def ^:private admin-group "wf-admin")

(def ^:private admin-rules
  (into {} (map (fn [t] [t #{:all}])) (keys resource-types)))

(def starting-groups
  "DESIGN 9.2: [group-id name {resource-type permissions}], each granted on resource `*`."
  [[admin-group "Administrators" admin-rules]
   ["wf-operator" "Operators"
    {:process-definition #{:read :read-instance :read-history :read-task :read-instance-variable
                           :read-history-variable :create-instance :update-instance :retry-job
                           :suspend :suspend-instance :migrate-instance :delete-instance
                           :update-instance-variable :update-task-variable}
     :process-instance #{:read :create :update :delete :retry-job :suspend :update-variable}
     :task #{:read :read-history :read-variable :update-variable}
     :historic-task #{:read :read-variable}
     :historic-process-instance #{:read}
     :decision-definition #{:read :read-history}
     :decision-requirements-definition #{:read}
     :deployment #{:read}
     :batch #{:read :create :update :delete :read-history
              :create-batch-migrate-process-instances :create-batch-modify-process-instances
              :create-batch-restart-process-instances
              :create-batch-delete-running-process-instances :create-batch-set-job-retries
              :create-batch-set-external-task-retries
              :create-batch-update-process-instances-suspend :create-batch-set-variables}
     :operation-log-category #{:read}
     :filter #{:read}
     :report #{:read}
     :dashboard #{:read}
     :system #{:read}}]
   ["wf-deployer" "Deployers"
    {:deployment #{:create :read}
     :process-definition #{:read}
     :decision-definition #{:read}
     :decision-requirements-definition #{:read}}]
   ["wf-worker" "Workers"
    {:process-instance #{:work-external-task}}]
   ["wf-user" "Users"
    {:process-definition #{:read :create-instance}
     :process-instance #{:create}
     :decision-definition #{:read}
     :decision-requirements-definition #{:read}}]
   ["wf-viewer" "Viewers"
    {:process-definition #{:read :read-instance :read-history :read-task :read-instance-variable
                           :read-history-variable}
     :process-instance #{:read}
     :task #{:read :read-history :read-variable}
     :historic-task #{:read :read-variable}
     :historic-process-instance #{:read}
     :decision-definition #{:read :read-history}
     :decision-requirements-definition #{:read}}]])

(def ^:private base-period (LocalDate/of 1970 1 1))

(def ^:private default-lockout
  {:max-attempts 10 :delay-base 3 :delay-factor 2 :delay-max 60})

(defn service
  [{:keys [kind lockout] :as cfg}]
  (dialect/check-kind! kind)
  (-> (merge {:clock #(Instant/now) :ids id/uuid7} cfg)
      (assoc :lockout (merge default-lockout lockout)
             :store (events/store kind)
             ;; serialises password checks per account, so parallel guesses cannot outrun lockout
             :locks (vec (repeatedly 64 #(Object.))))))

(defn- failure
  [type msg data]
  (ex-info msg (assoc data :type type)))

(defn- bad!
  [msg]
  (throw (failure :identity/bad-request msg {})))

(defn- q
  [{:keys [kind]} tx op params]
  (psql/call-stmt (psql/for-tx (or tx kind)) tx op params))

(defn- instant
  ^Instant [t]
  (cond (nil? t) nil
        (instance? OffsetDateTime t) (.toInstant ^OffsetDateTime t)
        (instance? java.sql.Timestamp t) (.toInstant ^java.sql.Timestamp t)
        :else t))

;;; Writing

(defn- retryable?
  [^Throwable t]
  (loop [t t]
    (cond (nil? t) false
          (and (instance? SQLException t) (#{"40001" "23505"} (.getSQLState ^SQLException t))) true
          :else (recur (.getCause t)))))

(defn- run-tx
  "Runs (f tx ctx) in a transaction, retried twice on a concurrent change."
  [{:keys [ds store clock ids]} {:keys [actor]} f]
  (let [attempt (fn []
                  (events/call-with-commit-lock
                   store
                   (fn [] (jdbc/with-transaction [tx ds]
                            (events/txid! store tx)
                            (f tx {:actor actor :op-id (ids)
                                   :now (.truncatedTo ^Instant (clock) ChronoUnit/MICROS)})))))]
    (loop [n 0]
      (let [r (try {:ok (attempt)}
                   (catch Throwable t
                     (if (and (< n 2) (retryable? t)) {:retry true} (throw t))))]
        (if (:retry r) (recur (inc n)) (:ok r))))))

(defn- stream-id
  ^UUID [kind identity-id]
  (UUID/nameUUIDFromBytes (.getBytes (str "identity|" kind "|" identity-id) "UTF-8")))

(defn- emit!
  "Chains one event onto a stream, inserts and projects it."
  [{:keys [store]} tx {:keys [now actor op-id]} stream-kind sid type data]
  (let [prev (peek (events/stream-events store tx base-period sid))
        e (chain/chain-event
           (:hash prev)
           (assoc (ev/decided type data) :stream/kind stream-kind :stream/id sid
                  :seq (inc (or (:seq prev) 0)) :op-id op-id :actor actor :at now
                  :recorded-at now :tenant-id nil :root-id nil))
        e (events/insert-event! store tx base-period e)]
    (proj/project! tx {:events [e]})
    e))

(defn- identity-event!
  [svc tx ctx kind identity-id type data]
  (emit! svc tx ctx :identity (stream-id kind identity-id) type data))

(defn- row
  [svc tx kind identity-id]
  (q svc tx :select-identity {:kind kind :identity-id identity-id}))

(defn- require-row!
  [svc tx kind identity-id]
  (or (row svc tx kind identity-id)
      (throw (failure :identity/not-found (str "no such " kind) {:id identity-id}))))

(defn- check-id!
  [x]
  (when (or (not (string? x)) (str/blank? x) (= "*" x) (> (count x) 255))
    (bad! "invalid id"))
  x)

(defn- check-password!
  [p]
  (when (or (not (string? p)) (str/blank? p)) (bad! "password must not be empty"))
  p)

(defn- store-hash!
  [svc tx user-id hash]
  (q svc tx :set-password-hash {:identity-id user-id :password-hash hash}))

;;; Reading

(defn- user-map
  [{:keys [lockout clock]} r]
  (when r
    (let [until (instant (:locked_until r))]
      {:user-id (:identity_id r) :first-name (:first_name r) :last-name (:last_name r)
       :email (:email r) :revision (:revision r) :failed-logins (:failed_logins r)
       :locked? (boolean (or (>= (:failed_logins r) (:max-attempts lockout))
                             (and until (.isAfter until (clock)))))
       :locked-until until})))

(defn get-user
  [{:keys [ds] :as svc} user-id]
  (user-map svc (row svc ds "user" user-id)))

(defn get-group
  [{:keys [ds] :as svc} group-id]
  (when-let [r (row svc ds "group" group-id)]
    {:group-id (:identity_id r) :name (:name r) :type (:type r) :revision (:revision r)}))

(defn user-exists?
  [{:keys [ds] :as svc} user-id]
  (some? (row svc ds "user" user-id)))

(defn user-revision
  [{:keys [ds] :as svc} user-id]
  (:revision (row svc ds "user" user-id)))

(defn user-groups
  [{:keys [ds] :as svc} user-id]
  (mapv :group_id (q svc ds :select-user-groups {:user-id user-id})))

(defn- rule-map
  [r]
  {:id (:access_rule_id r)
   :type (keyword (:effect r))
   :user-id (:user_id r)
   :group-id (:group_id r)
   :resource-type (resource-types (keyword (:resource_type r)))
   :resource-id (:resource_id r)
   :permissions (into #{} (map keyword) (.getArray ^java.sql.Array (:permissions r)))})

(defn get-rule
  [{:keys [ds] :as svc} rule-id]
  (some-> (q svc ds :select-rule {:access-rule-id rule-id}) rule-map))

(defn rules
  "Global rules, the user's own and those of the groups."
  [{:keys [ds] :as svc} user-id group-ids]
  (mapv #(dissoc (rule-map %) :id)
        (q svc ds :select-rules {:user-id user-id
                                 :group-ids (if (seq group-ids) (vec group-ids) [nil])})))

;;; Passwords

(defn- record-failure!
  [{:keys [ds clock] :as svc} {:keys [identity_id failed_logins]}]
  (let [{:keys [delay-base delay-factor delay-max]} (:lockout svc)
        delay (long (min delay-max (* delay-base (Math/pow delay-factor failed_logins))))]
    (q svc ds :record-failed-login {:identity-id identity_id
                                    :locked-until (.plusSeconds ^Instant (clock) delay)})))

(defn verify-password
  "{:user-id :revision} or nil. A locked account fails whatever the password."
  [{:keys [ds locks] :as svc} user-id pw]
  (when (and (string? user-id) (string? pw))
    (let [lock (nth locks (mod (hash user-id) (count locks)))]
      (locking lock
        (let [r (row svc ds "user" user-id)
              locked? (:locked? (user-map svc r))
              stored (when-not locked? (:password_hash r))
              {:keys [valid upgrade?]} (password/check pw stored)]
          (cond
            valid (do (when (or (pos? (:failed_logins r)) (:locked_until r))
                        (q svc ds :reset-failed-logins {:identity-id user-id}))
                      (when upgrade?
                        (q svc ds :replace-password-hash {:identity-id user-id :old stored
                                                          :password-hash (password/encode pw)}))
                      {:user-id user-id :revision (:revision r)})
            stored (do (record-failure! svc r) nil)))))))

;;; Users

(defn- profile
  [m]
  {:first-name (:first-name m) :last-name (:last-name m) :email (:email m)})

(defn- create-user-tx!
  [svc tx ctx {:keys [user-id] pw :password h :password-hash :as user}]
  (when (row svc tx "user" user-id)
    (throw (failure :identity/exists "user already exists" {:id user-id})))
  (identity-event! svc tx ctx "user" user-id :identity/user-created
                   (assoc (profile user) :user-id user-id))
  (when-let [h (or h (some-> pw password/encode))]
    (store-hash! svc tx user-id h)))

(defn create-user!
  "user: :user-id :first-name :last-name :email, and :password or (for import) :password-hash."
  ([svc user] (create-user! svc user nil))
  ([svc {:keys [user-id] :as user} opts]
   (check-id! user-id)
   (when (contains? user :password) (check-password! (:password user)))
   (run-tx svc opts #(create-user-tx! svc %1 %2 user))
   (get-user svc user-id)))

(defn update-user!
  "Changes the profile fields present in `changes`."
  ([svc user-id changes] (update-user! svc user-id changes nil))
  ([svc user-id changes opts]
   (run-tx svc opts
           (fn [tx ctx]
             (let [old (user-map svc (require-row! svc tx "user" user-id))]
               (identity-event! svc tx ctx "user" user-id :identity/user-updated
                                (assoc (profile (merge old changes)) :user-id user-id)))))
   (get-user svc user-id)))

(defn- set-password-tx!
  [svc tx ctx user-id pw]
  (require-row! svc tx "user" user-id)
  (identity-event! svc tx ctx "user" user-id :identity/password-changed {:user-id user-id})
  (store-hash! svc tx user-id (password/encode pw)))

(defn set-password!
  ([svc user-id pw] (set-password! svc user-id pw nil))
  ([svc user-id pw opts]
   (check-password! pw)
   (run-tx svc opts #(set-password-tx! svc %1 %2 user-id pw))
   nil))

(defn- unlock-tx!
  [svc tx ctx user-id]
  (require-row! svc tx "user" user-id)
  (identity-event! svc tx ctx "user" user-id :identity/user-unlocked {:user-id user-id})
  (q svc tx :reset-failed-logins {:identity-id user-id}))

(defn unlock-user!
  ([svc user-id] (unlock-user! svc user-id nil))
  ([svc user-id opts]
   (run-tx svc opts #(unlock-tx! svc %1 %2 user-id))
   nil))

;;; Memberships

(defn- member?
  [svc tx user-id group-id]
  (some? (q svc tx :select-membership {:user-id user-id :group-id group-id})))

(defn- add-membership-tx!
  [svc tx ctx user-id group-id]
  (identity-event! svc tx ctx "user" user-id :identity/membership-added
                   {:user-id user-id :group-id group-id}))

(defn- remove-membership-tx!
  [svc tx ctx user-id group-id]
  (identity-event! svc tx ctx "user" user-id :identity/membership-removed
                   {:user-id user-id :group-id group-id}))

(defn add-membership!
  ([svc user-id group-id] (add-membership! svc user-id group-id nil))
  ([svc user-id group-id opts]
   (run-tx svc opts
           (fn [tx ctx]
             (require-row! svc tx "user" user-id)
             (require-row! svc tx "group" group-id)
             (when (member? svc tx user-id group-id)
               (throw (failure :identity/exists "already a member"
                               {:user-id user-id :group-id group-id})))
             (add-membership-tx! svc tx ctx user-id group-id)))
   nil))

(defn remove-membership!
  ([svc user-id group-id] (remove-membership! svc user-id group-id nil))
  ([svc user-id group-id opts]
   (run-tx svc opts
           (fn [tx ctx]
             (when-not (member? svc tx user-id group-id)
               (throw (failure :identity/not-found "not a member"
                               {:user-id user-id :group-id group-id})))
             (remove-membership-tx! svc tx ctx user-id group-id)))
   nil))

;;; Rules

(defn- check-rule!
  "Event data for a rule."
  [{:keys [type user-id group-id resource-type resource-id] perms :permissions}]
  (let [user-id (if (= :global type) (or user-id "*") user-id)]
    (case type
      :global (when (or (not= "*" user-id) group-id)
                (bad! "a global rule applies to everyone"))
      (:grant :revoke) (do (when (= (nil? user-id) (nil? group-id))
                             (bad! "a rule names either a user or a group"))
                           (check-id! (or user-id group-id)))
      (bad! "unknown rule type"))
    (when-not (resource-names resource-type) (bad! "unknown resource type"))
    (when (or (not (string? resource-id)) (str/blank? resource-id)) (bad! "invalid resource id"))
    (when-not (every? permissions perms) (bad! "unknown permission"))
    {:effect type :user-id user-id :group-id group-id
     :resource-type (resource-names resource-type) :resource-id resource-id
     :permissions (vec (sort (map name perms)))}))

(defn- same-rule
  [svc tx data]
  (some-> (q svc tx :select-same-rule data) :access_rule_id))

(defn- check-unique!
  [svc tx data rule-id]
  (let [other (same-rule svc tx (update data :effect name))]
    (when (and other (not= other rule-id))
      (throw (failure :identity/exists "a rule for this subject and resource exists"
                      {:id other})))))

(defn- create-rule-tx!
  [{:keys [ids] :as svc} tx ctx data]
  (let [rule-id (ids)]
    (check-unique! svc tx data rule-id)
    (emit! svc tx ctx :access-rule rule-id :access-rule/created data)
    rule-id))

(defn create-rule!
  "rule as returned by `rules`; returns the new rule id."
  ([svc rule] (create-rule! svc rule nil))
  ([svc rule opts]
   (let [data (check-rule! rule)]
     (run-tx svc opts #(create-rule-tx! svc %1 %2 data)))))

(defn- require-rule!
  [svc tx rule-id]
  (or (q svc tx :select-rule {:access-rule-id rule-id})
      (throw (failure :identity/not-found "no such rule" {:id rule-id}))))

(defn update-rule!
  "Replaces the whole rule."
  ([svc rule-id rule] (update-rule! svc rule-id rule nil))
  ([svc rule-id rule opts]
   (let [data (check-rule! rule)]
     (run-tx svc opts
             (fn [tx ctx]
               (require-rule! svc tx rule-id)
               (check-unique! svc tx data rule-id)
               (emit! svc tx ctx :access-rule rule-id :access-rule/updated data)))
     nil)))

(defn- delete-rule-tx!
  [svc tx ctx rule-id]
  (emit! svc tx ctx :access-rule rule-id :access-rule/deleted {}))

(defn delete-rule!
  ([svc rule-id] (delete-rule! svc rule-id nil))
  ([svc rule-id opts]
   (run-tx svc opts
           (fn [tx ctx]
             (require-rule! svc tx rule-id)
             (delete-rule-tx! svc tx ctx rule-id)))
   nil))

;;; Automatic rules

(defn- valid-id?
  [x]
  (and (string? x) (not (str/blank? x)) (not= "*" x) (<= (count x) 255)))

(defn- grant-tx!
  "Adds the permissions to the subject's rule on the resource, creating it when absent."
  [svc tx ctx grant]
  (when (valid-id? (or (:user-id grant) (:group-id grant)))
    (let [data (check-rule! (assoc grant :type :grant))]
      (if-let [rule-id (same-rule svc tx (update data :effect name))]
        (let [old (:permissions (rule-map (require-rule! svc tx rule-id)))
              new (into old (:permissions grant))]
          (when (not= old new)
            (emit! svc tx ctx :access-rule rule-id :access-rule/updated
                   (assoc data :permissions (vec (sort (map name new)))))))
        (create-rule-tx! svc tx ctx data)))))

(defn grant!
  "Grants {:user-id|:group-id :resource-type number :resource-id :permissions} in one transaction."
  ([svc grants] (grant! svc grants nil))
  ([svc grants opts]
   (run-tx svc opts (fn [tx ctx] (run! #(grant-tx! svc tx ctx %) grants)))
   nil))

(defn- task-text
  "The API id of a task: the client's own when it chose one."
  [tx task-id]
  (or (when (= 8 (id/version task-id))
        (:client_id (jdbc/execute-one! tx ["SELECT client_id FROM wf.tasks WHERE task_id = ?" task-id]
                                       {:builder-fn rs/as-unqualified-lower-maps})))
      (id/uuid->text task-id)))

(defn task-grants!
  "Camunda's rules for who a task is assigned or offered to, from stored events and inside their
   transaction `tx`."
  [svc tx events ctx]
  (doseq [{:keys [type data]} events
          :when (#{:task/created :task/assigned :task/updated :task/identity-added} type)
          subject (concat (for [u (concat [(:assignee data) (:owner data) (:user-id data)]
                                          (:candidate-users data))
                                :when u]
                            {:user-id u})
                          (for [g (cons (:group-id data) (:candidate-groups data)) :when g]
                            {:group-id g}))]
    (grant-tx! svc tx ctx (assoc subject
                                 :resource-type (resource-types :task)
                                 :resource-id (task-text tx (:task-id data))
                                 :permissions #{:read :update}))))

;;; Deleting users and groups

(defn- delete-rules-about!
  "As Camunda: rules on the deleted identity as a resource go; rules naming it as subject stay."
  [svc tx ctx resource-type identity-id]
  (doseq [r (q svc tx :select-resource-rules
               {:resource-type resource-type :resource-id identity-id})]
    (delete-rule-tx! svc tx ctx (:access_rule_id r))))

(defn delete-user!
  ([svc user-id] (delete-user! svc user-id nil))
  ([svc user-id opts]
   (run-tx svc opts
           (fn [tx ctx]
             (require-row! svc tx "user" user-id)
             (doseq [{g :group_id} (q svc tx :select-user-groups {:user-id user-id})]
               (remove-membership-tx! svc tx ctx user-id g))
             (delete-rules-about! svc tx ctx "user" user-id)
             (identity-event! svc tx ctx "user" user-id :identity/user-deleted
                              {:user-id user-id})))
   nil))

;;; Filters

(defn- filter-map
  [r]
  (when r
    {:id (id/uuid->text (:filter_id r)) :resource-type (:resource_type r) :name (:name r)
     :owner (:owner r)
     :query (json/read-json (:query r))
     :properties (some-> (:properties r) json/read-json)}))

(defn get-filter
  "The filter as {:id :resource-type :name :owner :query :properties}, or nil. `filter-id` is
   a uuid."
  [{:keys [ds] :as svc} filter-id]
  (some-> (q svc ds :select-filter {:filter-id filter-id}) filter-map))

(defn- filter-data
  [{:keys [resource-type name owner query properties]}]
  {:resource-type resource-type :name name :owner owner
   :query (json/write-json-str query)
   :properties (some-> properties json/write-json-str)})

(defn- owner-grant!
  [svc tx ctx filter-id owner]
  (when owner
    (grant-tx! svc tx ctx {:user-id owner :resource-type (resource-types :filter)
                           :resource-id (id/uuid->text filter-id) :permissions #{:all}})))

(defn create-filter!
  "Stores a filter of {:resource-type :name :owner :query :properties} (query and properties
   are JSON values) and gives its owner all permissions on it. Returns the filter."
  ([svc f] (create-filter! svc f nil))
  ([{:keys [ids] :as svc} {:keys [owner] :as f} opts]
   (let [filter-id (ids)]
     (run-tx svc opts
             (fn [tx ctx]
               (emit! svc tx ctx :filter filter-id :filter/created (filter-data f))
               (owner-grant! svc tx ctx filter-id owner)))
     (get-filter svc filter-id))))

(defn update-filter!
  "Replaces the filter's name, owner, query and properties."
  ([svc filter-id f] (update-filter! svc filter-id f nil))
  ([svc filter-id {:keys [owner] :as f} opts]
   (run-tx svc opts
           (fn [tx ctx]
             (let [old (q svc tx :select-filter {:filter-id filter-id})]
               (when-not old
                 (throw (failure :identity/not-found "no such filter" {:id filter-id})))
               (emit! svc tx ctx :filter filter-id :filter/updated
                      (filter-data (assoc f :resource-type (:resource_type old))))
               (owner-grant! svc tx ctx filter-id owner))))
   (get-filter svc filter-id)))

(defn delete-filter!
  "Removes the filter and the rules on it."
  ([svc filter-id] (delete-filter! svc filter-id nil))
  ([svc filter-id opts]
   (run-tx svc opts
           (fn [tx ctx]
             (when-not (q svc tx :select-filter {:filter-id filter-id})
               (throw (failure :identity/not-found "no such filter" {:id filter-id})))
             (delete-rules-about! svc tx ctx "filter" (id/uuid->text filter-id))
             (emit! svc tx ctx :filter filter-id :filter/deleted {})))
   nil))

;;; Groups

(defn- create-group-tx!
  [svc tx ctx {:keys [group-id type] n :name}]
  (when (row svc tx "group" group-id)
    (throw (failure :identity/exists "group already exists" {:id group-id})))
  (identity-event! svc tx ctx "group" group-id :identity/group-created
                   {:group-id group-id :name n :group-type type}))

(defn create-group!
  "group: :group-id :name :type."
  ([svc group] (create-group! svc group nil))
  ([svc {:keys [group-id] :as group} opts]
   (check-id! group-id)
   (run-tx svc opts #(create-group-tx! svc %1 %2 group))
   (get-group svc group-id)))

(defn update-group!
  ([svc group-id changes] (update-group! svc group-id changes nil))
  ([svc group-id changes opts]
   (run-tx svc opts
           (fn [tx ctx]
             (let [old (require-row! svc tx "group" group-id)
                   new (merge {:name (:name old) :type (:type old)} changes)]
               (identity-event! svc tx ctx "group" group-id :identity/group-updated
                                {:group-id group-id :name (:name new) :group-type (:type new)}))))
   (get-group svc group-id)))

(defn delete-group!
  ([svc group-id] (delete-group! svc group-id nil))
  ([svc group-id opts]
   (run-tx svc opts
           (fn [tx ctx]
             (require-row! svc tx "group" group-id)
             (doseq [{u :user_id} (q svc tx :select-group-members {:group-id group-id})]
               (remove-membership-tx! svc tx ctx u group-id))
             (delete-rules-about! svc tx ctx "group" group-id)
             (identity-event! svc tx ctx "group" group-id :identity/group-deleted
                              {:group-id group-id})))
   nil))

;;; Starting groups and the administrator

(defn- group-rules
  [group-id by-type]
  (for [[t perms] (sort-by (comp resource-types key) by-type)]
    (check-rule! {:type :grant :group-id group-id :resource-type (resource-types t)
                  :resource-id "*" :permissions perms})))

(defn seed!
  "Creates the starting groups and rules on a new installation, meaning one with no identity or
   access-rule events yet; otherwise does nothing. Returns true when it seeded."
  [svc]
  (run-tx svc nil
          (fn [tx ctx]
            (if (q svc tx :select-any-identity-event {})
              false
              (do (doseq [[g n by-type] starting-groups]
                    (create-group-tx! svc tx ctx {:group-id g :name n})
                    (doseq [data (group-rules g by-type)]
                      (create-rule-tx! svc tx ctx data)))
                  true)))))

(defn- restore-admin-tx!
  [svc tx ctx]
  (when-not (row svc tx "group" admin-group)
    (create-group-tx! svc tx ctx {:group-id admin-group :name "Administrators"}))
  (doseq [data (group-rules admin-group admin-rules)]
    (if-let [rule-id (same-rule svc tx (update data :effect name))]
      (when-not (= #{:all} (:permissions (rule-map (require-rule! svc tx rule-id))))
        (emit! svc tx ctx :access-rule rule-id :access-rule/updated data))
      (create-rule-tx! svc tx ctx data))))

(defn create-admin!
  "Creates the administrator, or resets and unlocks an existing user of that id; adds it to
   wf-admin and restores that group's rules. Returns :created or :updated."
  ([svc user-id pw] (create-admin! svc user-id pw nil))
  ([svc user-id pw opts]
   (check-id! user-id)
   (check-password! pw)
   (seed! svc)
   (run-tx svc opts
           (fn [tx ctx]
             (restore-admin-tx! svc tx ctx)
             (let [exists? (some? (row svc tx "user" user-id))]
               (if exists?
                 (do (set-password-tx! svc tx ctx user-id pw)
                     (unlock-tx! svc tx ctx user-id))
                 (create-user-tx! svc tx ctx {:user-id user-id :password pw}))
               (when-not (member? svc tx user-id admin-group)
                 (add-membership-tx! svc tx ctx user-id admin-group))
               (if exists? :updated :created))))))
