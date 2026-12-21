;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.identity
  "/user, /group, /tenant, /identity and /authorization (Camunda 7.24). Differences: there are no
   tenants or password policy, and ids are not restricted to Camunda's default pattern."
  (:require [clojure.string :as str]
            [ring.middleware.params :as params]
            [wf.authz :as rules]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.query :as q]
            [wf.service.access :as access]
            [wf.service.identity :as identity]))

(def ^:private user-sorts #{"userId" "firstName" "lastName" "email"})
(def ^:private group-sorts #{"id" "name" "type"})
(def ^:private rule-sorts #{"resourceType" "resourceId"})
(def ^:private rule-types [:global :grant :revoke])

(defn- persistence
  []
  (dto/fail 500 "ProcessEnginePersistenceException"
            (str "An exception occurred in the persistence layer. Please check the server logs for "
                 "a detailed message and the entire exception stack trace.")
            0))

(defn- engine-error
  [message]
  (dto/fail 500 "ProcessEngineException" message 0))
(defn- null-error
  [message]
  (dto/fail 500 "NullValueException" message 0))

(defn- wrap-errors
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (case (:type (ex-data e))
          :identity/bad-request (dto/bad-request (ex-message e))
          :identity/not-found (dto/fail 404 "InvalidRequestException" (ex-message e))
          (throw e))))))

(defn- id
  [req]
  (dto/path req :id))
(defn- list-of
  [svc entity sorts]
  (fn [req] (dto/ok (dto/list-rows svc entity sorts req))))
(defn- count-of
  [svc entity sorts]
  (fn [req] (dto/ok (dto/count-rows svc entity sorts req))))

(defn- links
  [req prefix path entries]
  (dto/ok {:links (vec (for [[method suffix rel allowed?] entries :when (not (false? allowed?))]
                         {:method method :href (str (dto/base-url req prefix) path suffix) :rel rel}))}))

(defn- collection-options
  [prefix path create]
  (fn [req]
    (links req prefix path [["GET" "" "list"] ["GET" "/count" "count"]
                            ["POST" "/create" "create" (authz/permitted? create {})]])))

;;; Users

(defn- profile
  [{:keys [user-id first-name last-name email]}]
  {:id user-id :firstName first-name :lastName last-name :email email})

(defn- create-user
  [{:keys [identity]}]
  (fn [req]
    (let [{{uid :id :keys [firstName lastName email]} :profile
           {:keys [password]} :credentials} (dto/body req)]
      (try
        (access/create-user! identity (cond-> {:user-id uid :first-name firstName
                                               :last-name lastName :email email}
                                        password (assoc :password password))
                             (dto/actor req))
        dto/no-content
        (catch clojure.lang.ExceptionInfo e
          (case (:type (ex-data e))
            :identity/exists (dto/fail 400 "BadUserRequestException" "The user already exists" 0)
            :identity/bad-request (engine-error (str "User has an " (ex-message e) ": '" uid "'"))
            (throw e)))))))

(defn- user-routes
  [{:keys [identity] :as svc} prefix]
  ["/user"
   ["" {:get {:handler (list-of svc :user user-sorts)}
        :options {:handler (collection-options prefix "/user" :user/create)}}]
   ["/count" {:get {:handler (count-of svc :user user-sorts)}}]
   ["/create" {:post {:handler (create-user svc)}}]
   ["/{id}"
    ["" {:delete {:handler (fn [req]
                             (when (identity/user-exists? identity (id req))
                               (access/delete-user! identity (id req) (dto/actor req)))
                             dto/no-content)}
         :options {:handler (fn [req]
                              (let [ids {:user-id (id req)}]
                                (links req prefix (str "/user/" (id req))
                                       [["GET" "/profile" "self"]
                                        ["DELETE" "" "delete" (authz/permitted? :user/delete ids)]
                                        ["PUT" "/profile" "update" (authz/permitted? :user/update ids)]])))}}]
    ["/profile"
     {:get {:handler (fn [req] (dto/ok (profile (identity/get-user identity (id req)))))}
      :put {:handler (fn [req]
                       (let [{:keys [firstName lastName email]} (dto/body req)]
                         (access/update-user! identity (id req) {:first-name firstName
                                                                 :last-name lastName :email email}
                                              (dto/actor req))
                         dto/no-content))}}]
    ["/credentials"
     {:put {:handler (fn [req]
                       (let [{:keys [password authenticatedUserPassword]} (dto/body req)]
                         (access/set-password! identity (id req) password authenticatedUserPassword
                                               (dto/actor req))
                         dto/no-content))}}]
    ["/unlock"
     {:post {:handler (fn [req]
                        (authz/require-admin!)
                        (when (identity/user-exists? identity (id req))
                          (access/unlock-user! identity (id req) (dto/actor req)))
                        dto/no-content)}}]]])

;;; Groups

(defn- group-body
  [req]
  (let [{n :name t :type} (dto/body req)] {:name n :type t}))

(defn- member
  [{:keys [identity]} f]
  (fn [req]
    (let [gid (id req) uid (dto/path req :userId)]
      (f identity uid gid (dto/actor req))
      dto/no-content)))

(defn- add-member!
  [identity uid gid actor]
  (authz/check! :membership/create {:group-id gid})
  (when-not (identity/get-group identity gid)
    (null-error (str "No group found with id '" gid "'.: group is null")))
  (when-not (identity/user-exists? identity uid)
    (null-error (str "No user found with id '" uid "'.: user is null")))
  (try (access/add-membership! identity uid gid actor)
       (catch clojure.lang.ExceptionInfo e
         (if (= :identity/exists (:type (ex-data e))) (persistence) (throw e)))))

(defn- remove-member!
  [identity uid gid actor]
  (try (access/remove-membership! identity uid gid actor)
       (catch clojure.lang.ExceptionInfo e
         (when-not (= :identity/not-found (:type (ex-data e))) (throw e)))))

(defn- group-routes
  [{:keys [identity] :as svc} prefix]
  ["/group"
   ["" {:get {:handler (list-of svc :group group-sorts)}
        :post {:handler (list-of svc :group group-sorts)}
        :options {:handler (collection-options prefix "/group" :group/create)}}]
   ["/count" {:get {:handler (count-of svc :group group-sorts)}
              :post {:handler (count-of svc :group group-sorts)}}]
   ["/create" {:post {:handler (fn [req]
                                 (let [gid (:id (dto/body req))]
                                   (try
                                     (access/create-group! identity (assoc (group-body req) :group-id gid)
                                                           (dto/actor req))
                                     dto/no-content
                                     (catch clojure.lang.ExceptionInfo e
                                       (case (:type (ex-data e))
                                         :identity/exists (persistence)
                                         :identity/bad-request
                                         (engine-error (str "Group has an " (ex-message e) ": '" gid "'"))
                                         (throw e))))))}}]
   ["/{id}"
    ["" {:get {:handler (fn [req]
                          (let [g (identity/get-group identity (id req))]
                            (dto/ok {:id (:group-id g) :name (:name g) :type (:type g)})))}
         :put {:handler (fn [req]
                          (access/update-group! identity (id req) (group-body req) (dto/actor req))
                          dto/no-content)}
         :delete {:handler (fn [req]
                             (authz/check! :group/delete {:group-id (id req)})
                             (when (identity/get-group identity (id req))
                               (access/delete-group! identity (id req) (dto/actor req)))
                             dto/no-content)}
         :options {:handler (fn [req]
                              (let [ids {:group-id (id req)}]
                                (links req prefix (str "/group/" (id req))
                                       [["GET" "" "self"]
                                        ["DELETE" "" "delete" (authz/permitted? :group/delete ids)]
                                        ["PUT" "" "update" (authz/permitted? :group/update ids)]])))}}]
    ["/members"
     ["" {:options {:handler (fn [req]
                               (let [ids {:group-id (id req)}]
                                 (links req prefix (str "/group/" (id req) "/members")
                                        [["DELETE" "" "delete" (authz/permitted? :membership/delete ids)]
                                         ["PUT" "" "create" (authz/permitted? :membership/create ids)]])))}}]
     ["/{userId}" {:put {:handler (member svc add-member!)}
                   :delete {:handler (member svc remove-member!)}}]]]])

;;; Authorizations

(def ^:private permission-order
  [:read :update :create :delete :access :read-task :update-task :create-instance :read-instance
   :update-instance :delete-instance :read-history :delete-history :task-work :task-assign
   :migrate-instance])

(defn- permission-names
  [ps]
  (cond
    (contains? ps :all) ["ALL"]
    (empty? (disj ps :none)) ["NONE"]
    :else (mapv authz/permission-name
                (sort-by (fn [p] [(let [i (.indexOf ^java.util.List permission-order p)]
                                    (if (neg? i) (count permission-order) i))
                                  (name p)])
                         (disj ps :none)))))

(defn- rule-dto
  [{rid :id :keys [type user-id group-id resource-type resource-id permissions]}]
  {:id (str rid) :type (.indexOf ^java.util.List rule-types type)
   :permissions (permission-names permissions) :userId user-id :groupId group-id
   :resourceType resource-type :resourceId resource-id
   :removalTime nil :rootProcessInstanceId nil})

(def ^:private resource-keywords
  (into {} (map (fn [[k v]] [v k])) identity/resource-types))

(defn- number-param
  [req k]
  (when-let [v (dto/query req k)]
    (or (when (re-matches #"\d{1,9}" v) (parse-long v))
        (dto/bad-request (str "Cannot set query parameter '" k "' to value '" v "'")))))

(defn- rule-query
  "dto list requests with Camunda's numbers translated to the stored names."
  [req]
  (let [t (number-param req "type")
        r (number-param req "resourceType")]
    (cond-> req
      t (assoc-in [:query-params "type"] (name (get rule-types t :none)))
      r (assoc-in [:query-params "resourceType"]
                  (if-let [k (resource-keywords r)] (name k) "none")))))

(defn- parse-rule
  "Body of a create or update; `type` is the stored one on update."
  [{:keys [userId groupId resourceType resourceId permissions] :as body} type]
  (let [type (or type (get rule-types (:type body))
                 (dto/bad-request "Authorization type must be 0, 1 or 2"))
        resource (or (resource-keywords resourceType)
                     (dto/bad-request (str "Unknown resource type: " resourceType)))
        valid (get-in rules/resources [resource :permissions] #{:none :all})]
    (cond
      (and (= :global type) (or groupId (not (#{nil "*"} userId))))
      (engine-error (str "ENGINE-03028 Illegal value '" (or userId groupId)
                         "' for userId for GLOBAL authorization. Must be '*'"))
      (and (not= :global type) (= (nil? userId) (nil? groupId)))
      (null-error "Authorization must either have a 'userId' or a 'groupId'."))
    {:type type :user-id userId :group-id groupId :resource-type resourceType
     :resource-id resourceId
     :permissions (into #{}
                        (map (fn [p]
                               (let [k (keyword (str/replace (str/lower-case (str p)) "_" "-"))]
                                 (if (valid k)
                                   k
                                   (dto/fail 400 "BadUserRequestException"
                                             (str "The permission '" p "' is not valid for '"
                                                  (authz/resource-name resource) "' resource type.")
                                             0)))))
                        permissions)}))

(defn- rule-id
  [req]
  (parse-uuid (id req)))

(defn- check-permission
  [{:keys [identity]}]
  (fn [req]
    (let [required (fn [k] (or (dto/query req k)
                               (dto/bad-request (str "Query parameter '" k "' cannot be null"))))
          permission (required "permissionName")
          resource-name (required "resourceName")
          _ (required "resourceType")
          rtype (number-param req "resourceType")
          resource (resource-keywords rtype)
          k (keyword (str/replace (str/lower-case permission) "_" "-"))
          rid (dto/query req "resourceId")
          uid (dto/query req "userId")]
      (when-not (and resource (contains? (get-in rules/resources [resource :permissions] #{:none :all}) k))
        (dto/fail 400 "BadUserRequestException"
                  (str "The permission '" permission "' is not valid for '"
                       (str/upper-case (str/replace (name (or resource :unknown)) "-" "_"))
                       "' resource type.")
                  0))
      (when (and uid (not (authz/allowed? :authorization :read nil)))
        (dto/fail 403 "InvalidRequestException"
                  "You must have READ permission for Authorization resource."))
      (let [authorized (if uid
                         (let [groups (identity/user-groups identity uid)]
                           (rules/authorized? (identity/rules identity uid groups)
                                              {:user-id uid :groups groups} rtype rid k))
                         (authz/allowed? rtype k rid))]
        (dto/ok {:permissionName permission :resourceName resource-name :resourceId rid
                 :authorized (boolean authorized)})))))

(defn- authorization-routes
  [{:keys [identity] :as svc} prefix]
  (let [full (fn [row] (rule-dto (identity/get-rule identity (parse-uuid (:id row)))))]
    ["/authorization"
     ["" {:get {:handler (fn [req]
                           (dto/ok (mapv full (dto/list-rows svc :access-rule rule-sorts (rule-query req)))))}
          :options {:handler (collection-options prefix "/authorization" :authorization/create)}}]
     ["/count" {:get {:handler (fn [req]
                                 (dto/ok (dto/count-rows svc :access-rule rule-sorts (rule-query req))))}}]
     ["/check" {:get {:handler (check-permission svc)}}]
     ["/create" {:post {:handler (fn [req]
                                   (try
                                     (let [rid (access/create-rule! identity (parse-rule (dto/body req) nil)
                                                                    (dto/actor req))]
                                       (dto/ok (rule-dto (identity/get-rule identity rid))))
                                     (catch clojure.lang.ExceptionInfo e
                                       (if (= :identity/exists (:type (ex-data e))) (persistence) (throw e)))))}}]
     ["/{id}"
      {:get {:handler (fn [req] (dto/ok (rule-dto (identity/get-rule identity (rule-id req)))))}
       :put {:handler (fn [req]
                        (let [old (identity/get-rule identity (rule-id req))]
                          (try
                            (access/update-rule! identity (:id old) (parse-rule (dto/body req) (:type old))
                                                 (dto/actor req))
                            dto/no-content
                            (catch clojure.lang.ExceptionInfo e
                              (if (= :identity/exists (:type (ex-data e))) (persistence) (throw e))))))}
       :delete {:handler (fn [req]
                           (access/delete-rule! identity (rule-id req) (dto/actor req))
                           dto/no-content)}
       :options {:handler (fn [req]
                            (let [ids {:authorization-id (id req)}]
                              (links req prefix (str "/authorization/" (id req))
                                     [["GET" "" "self"]
                                      ["DELETE" "" "delete" (authz/permitted? :authorization/delete ids)]
                                      ["PUT" "" "update" (authz/permitted? :authorization/update ids)]])))}}]]))

;;; Identity service and tenants

(defn- visible
  [{:keys [ds engine]} entity filters]
  (:items (q/fetch! ds engine (authz/scoped {:entity entity :filter filters}))))

(defn- groups-of
  [svc]
  (fn [req]
    (let [uid (or (dto/query req "userId") (dto/bad-request "No user id was supplied"))
          groups (visible svc :group {"member" uid})
          users (->> groups
                     (mapcat #(visible svc :user {"memberOfGroup" (:id %)}))
                     (remove #(= uid (:id %)))
                     (distinct))]
      (dto/ok {:groups (mapv #(select-keys % [:id :name]) groups)
               :groupUsers (mapv #(select-keys % [:id :firstName :lastName]) users)}))))

(defn- verify
  [{:keys [identity]}]
  (fn [req]
    (let [{:keys [username password]} (dto/body req)]
      (when-not (and username password) (dto/bad-request "Username and password are required"))
      ;; a failed check counts towards the account's lockout
      (when-not (= username (dto/actor req))
        (authz/check! :user/read {:user-id username}))
      (dto/ok {:authenticatedUser username :groups nil :tenants nil
               :authenticated (boolean (identity/verify-password identity username password))}))))

(defn- no-policy
  [_]
  (dto/fail 404 "RestException" "Password policy is not enabled" 0))

(defn- other-routes
  [svc]
  [["/identity"
    ["/groups" {:get {:handler (groups-of svc)}}]
    ["/verify" {:post {:handler (verify svc)}}]
    ;; no password policy is configured; Camunda answers the same without one
    ["/password-policy" {:get {:handler no-policy} :post {:handler no-policy}}]]
   ["/tenant"
    ["" {:get {:handler (fn [_] (dto/ok []))}}]
    ["/count" {:get {:handler (fn [_] (dto/ok {:count 0}))}}]
    ["/{id}" {:get {:handler (fn [req]
                               (dto/fail 404 "InvalidRequestException"
                                         (str "Tenant with id " (id req) " does not exist")))}}]]])

(defn routes
  "Reitit route data below `prefix`; `svc` is a wf.service.identity service."
  [{:keys [ds kind] :as identity} prefix]
  (let [svc {:ds ds :engine (q/engine kind) :identity identity}]
    (into [prefix {:middleware [dto/wrap-errors wrap-errors params/wrap-params]}
           (user-routes svc prefix)
           (group-routes svc prefix)
           (authorization-routes svc prefix)]
          (other-routes svc))))
