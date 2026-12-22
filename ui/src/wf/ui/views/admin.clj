;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.admin
  "Users, groups, memberships and access rules, with their commands. A change that takes away
   the caller's own administrative rights is asked about a second time, and a delete shows what
   goes with it first."
  (:require [clojure.string :as str]
            [wf.authz :as authz]
            [wf.ui.access :as access]
            [wf.ui.api :as api]
            [wf.ui.render.layout :as layout]
            [wf.ui.views.components :as c]
            [wf.ui.views.error :as error]))

(def ^:private type-count-above 10)

(def ^:private listed-most 200)

(def ^:private admin-permissions
  [[:user [:create :update :delete]]
   [:group [:create :update :delete]]
   [:group-membership [:create :delete]]
   [:authorization [:read :create :update :delete]]])

(def ^:private effects
  [["grant" "Grant"] ["revoke" "Revoke"] ["global" "Global (everyone)"]])

(def ^:private resource-types (sort (map name (keys authz/resources))))

(defn- permissions-of
  "The permissions a rule on the resource type may name."
  [resource-type]
  (when-let [{:keys [permissions]} (authz/resources (keyword resource-type))]
    (concat [:all :none] (sort (disj permissions :all :none)))))

(defn- items
  [{:keys [api]} path query]
  (:items (api/fetch! api path query)))

(defn- optional-items
  [{:keys [api]} path query]
  (:items (api/fetch-optional api path query)))

(defn- find-by
  [ctx path k id]
  (when-not (str/blank? id)
    (first (items ctx path {k id}))))

(defn- field
  [form k]
  (let [v (get form k)]
    (str (if (vector? v) (first v) v))))

(defn- values
  [form k]
  (let [v (get form k)]
    (cond (vector? v) v (some? v) [v] :else [])))

(defn- post-form
  [ctx path attrs & content]
  (into [:form (merge {:method "post" :action (c/href ctx path)} attrs) (layout/csrf-input ctx)]
        content))

(defn- input
  ([label k] (input label k nil))
  ([label k attrs]
   [:label label " " [:input (merge {:name k :type "text" :autocomplete "off"} attrs)]]))

(defn- select
  [label k choices current]
  [:label label " "
   [:select {:name k}
    (for [[v l] choices]
      [:option {:value v :selected (= v current)} l])]])

(defn- user-link
  [ctx id]
  [:a {:href (c/href ctx "/admin/user" {"id" id})} id])

(defn- group-link
  [ctx id]
  [:a {:href (c/href ctx "/admin/group" {"id" id})} id])

;;; Sections

(defn- sections
  [ctx]
  (for [[k path label resource] [[:users "/admin/users" "Users" :user]
                                 [:groups "/admin/groups" "Groups" :group]
                                 [:rules "/admin/rules" "Access rules" :authorization]]
        :when (access/any-grant? ctx [[resource :read]])]
    [k path label]))

(defn- view
  [ctx current title & content]
  {:title title
   :active "/admin"
   :content (list (when-let [entries (seq (sections ctx))]
                    [:nav.tabs {:aria-label "Administration"}
                     (for [[k path label] entries]
                       (c/link ctx {:id (str "admin-" (name k))
                                    :aria-current (when (= k current) "page")}
                               path nil label))])
                  [:h1 title]
                  content)})

(defn- missing
  [what]
  (error/page 404 (str "There is no such " what ".")))

;;; Access rules

(defn- subject
  [ctx {:keys [user-id group-id effect]}]
  (cond
    (= "global" (name effect)) "Everyone"
    group-id (list "Group " (group-link ctx group-id))
    :else (list "User " (user-link ctx user-id))))

(defn- rules-table
  [ctx rules empty-text]
  (c/table
   {:caption "Access rules" :empty empty-text}
   ["Effect" "Who" "Resource" "Id" "Permissions" ""]
   (for [{:keys [access-rule-id effect resource-type resource-id permissions] :as r} rules]
     [(name effect) (subject ctx r) resource-type resource-id
      (str/join ", " (sort (map name permissions)))
      [:a {:href (c/href ctx "/admin/rule" {"id" access-rule-id})
           :aria-label (str "Open " (name effect) " rule on " resource-type " " resource-id)}
       "Open"]])))

(defn rules
  [{:keys [api] :as ctx} req]
  (let [query (c/params req)
        filters (select-keys query ["effect" "resource-type" "resource-id" "user-id" "group-id"])
        {found :items more :next}
        (api/fetch! api "/api/access-rules"
                    (assoc (into {} (remove (comp str/blank? val)) filters) "after" (get query "after")))]
    (view
     ctx :rules "Access rules"
     (when (access/permitted? ctx :authorization/create {})
       [:p [:a {:href (c/href ctx "/admin/rule/new")} "New access rule"]])
     [:form.filters {:method "get" :action (c/href ctx "/admin/rules")}
      (select "Effect" "effect" (cons ["" "Any"] effects) (str (get query "effect")))
      (select "Resource" "resource-type" (cons ["" "Any"] (map (juxt identity identity) resource-types))
              (str (get query "resource-type")))
      (input "Resource id" "resource-id" {:value (get query "resource-id")})
      (input "User id" "user-id" {:value (get query "user-id")})
      (input "Group id" "group-id" {:value (get query "group-id")})
      [:button {:type "submit"} "Filter"]]
     (rules-table ctx found "No access rules match.")
     (c/pager ctx "/admin/rules" query more))))

(defn- rule-fields
  [{:keys [effect user-id group-id resource-id permissions]} resource-type]
  (let [chosen (into #{} (map name) permissions)]
    (list
     (select "Effect" "effect" effects (or (some-> effect name) "grant"))
     (input "User id" "user-id" {:value (when (not= "*" user-id) user-id)})
     (input "Group id" "group-id" {:value group-id})
     (input "Resource id (* for all)" "resource-id" {:value (or resource-id "*") :required true})
     [:input {:type "hidden" :name "resource-type" :value resource-type}]
     [:p.muted "Name a user or a group, not both; a global rule names neither. A revoke rule takes the
      ticked permissions away."]
     [:fieldset.perms
      [:legend (str "Permissions on " resource-type)]
      (for [p (permissions-of resource-type)
            :let [p (name p)]]
        [:label [:input {:type "checkbox" :name "permission" :value p :checked (contains? chosen p)}]
         " " p])])))

(defn- type-form
  [ctx path carried current]
  [:form.filters {:method "get" :action (c/href ctx path)}
   (for [[k v] carried
         :when (not (str/blank? v))]
     [:input {:type "hidden" :name k :value v}])
   (select "Resource type" "resource-type" (map (juxt identity identity) resource-types) current)
   [:button {:type "submit"} "Choose"]])

(defn new-rule
  [ctx req]
  (let [{:strs [resource-type user-id group-id]} (c/params req)
        chosen (when (permissions-of resource-type) resource-type)]
    (if-not (access/permitted? ctx :authorization/create {})
      (error/page 403 "You may not create access rules.")
      (view
       ctx :rules "New access rule"
       (type-form ctx "/admin/rule/new" {"user-id" user-id "group-id" group-id} chosen)
       (when chosen
         (post-form ctx "/admin/rules/create" {:class "actions"}
                    (rule-fields {:user-id user-id :group-id group-id} chosen)
                    [:button {:type "submit"} "Create rule"]))))))

(defn- rule-by-id
  [ctx id]
  (when-let [u (parse-uuid (str id))]
    (first (items ctx "/api/access-rules" {"access-rule-id" (str u)}))))

(defn rule
  [ctx req]
  (let [{:strs [id] :as query} (c/params req)]
    (if-let [{:keys [access-rule-id effect resource-type resource-id permissions] :as r}
             (rule-by-id ctx id)]
      (let [asked (get query "resource-type")
            chosen (if (permissions-of asked) asked resource-type)
            ids {:authorization-id (str access-rule-id)}]
        (view
         ctx :rules "Access rule"
         (c/facts [["Effect" (name effect)] ["Who" (subject ctx r)] ["Resource" resource-type]
                   ["Resource id" resource-id]
                   ["Permissions" (str/join ", " (sort (map name permissions)))]])
         (when (access/permitted? ctx :authorization/update ids)
           [:section
            [:h2 "Change"]
            (type-form ctx "/admin/rule" {"id" (str access-rule-id)} chosen)
            (post-form ctx "/admin/rules/update" {:class "actions"}
                       [:input {:type "hidden" :name "id" :value (str access-rule-id)}]
                       (rule-fields (cond-> r (not= chosen resource-type) (dissoc :permissions)) chosen)
                       [:button {:type "submit"} "Save rule"])])
         (when (access/permitted? ctx :authorization/delete ids)
           (post-form ctx "/admin/rules/delete" {:class "actions"}
                      [:input {:type "hidden" :name "id" :value (str access-rule-id)}]
                      [:button {:type "submit"} "Delete rule"]))))
      (missing "access rule"))))

;;; Users

(defn users
  [{:keys [api] :as ctx} req]
  (let [{:strs [user-id email after] :as query} (c/params req)
        {found :items more :next}
        (api/fetch! api "/api/users" (cond-> {"after" after}
                                       (not (str/blank? user-id)) (assoc "user-id" user-id)
                                       (not (str/blank? email)) (assoc "email" email)))]
    (view
     ctx :users "Users"
     [:form.filters {:method "get" :action (c/href ctx "/admin/users")}
      (input "User id" "user-id" {:value user-id :type "search"})
      (input "Email" "email" {:value email :type "search"})
      [:button {:type "submit"} "Find"]]
     (c/table
      {:caption "Users" :empty "No users match."}
      ["User id" "Name" "Email"]
      (for [{:keys [first-name last-name] :as u} found]
        [(user-link ctx (:user-id u))
         (str/trim (str first-name " " last-name))
         (:email u)]))
     (c/pager ctx "/admin/users" query more)
     (when (access/permitted? ctx :user/create {})
       [:section
        [:h2 "New user"]
        [:p.muted "If people sign in through an identity provider, a local user with the same id as
         theirs is refused at sign-in unless the server links accounts."]
        (post-form ctx "/admin/users/create" {:class "actions"}
                   (input "User id" "id" {:required true})
                   (input "First name" "first-name")
                   (input "Last name" "last-name")
                   (input "Email" "email" {:type "email"})
                   (input "Password (optional)" "password"
                          {:type "password" :autocomplete "new-password"})
                   [:button {:type "submit"} "Create user"])]))))

(defn- memberships
  "Rows of the other side of a user's or group's memberships, with a removal button."
  [ctx {:keys [caption empty column rows id-of link-to allowed? fields]}]
  (c/table
   {:caption caption :empty empty}
   [column ""]
   (for [row rows
         :let [id (id-of row)]]
     [(link-to ctx id)
      (when (allowed? id)
        (post-form ctx "/admin/member/remove" {}
                   (for [[k v] (fields id)]
                     [:input {:type "hidden" :name k :value v}])
                   [:button {:type "submit" :aria-label (str "Remove " id)} "Remove"]))])))

(defn user
  [{:keys [api] :as ctx} req]
  (let [{:strs [id after] :as query} (c/params req)]
    (if-let [{:keys [first-name last-name email]} (find-by ctx "/api/users" "user-id" id)]
      (let [{groups :items more :next} (api/fetch! api "/api/groups" {"member" id "after" after})
            update? (access/permitted? ctx :user/update {:user-id id})]
        (view
         ctx :users (str "User " id)
         (c/facts [["First name" first-name] ["Last name" last-name] ["Email" email]])
         [:section
          [:h2 "Groups"]
          (memberships ctx {:caption "Groups" :empty "Not in any group." :column "Group" :rows groups
                            :id-of :group-id :link-to group-link
                            :allowed? #(access/permitted? ctx :membership/delete {:group-id %})
                            :fields (fn [g] {"user-id" id "group-id" g "back" "user"})})
          (c/pager ctx "/admin/user" query more)
          (when (access/any-grant? ctx [[:group-membership :create]])
            (post-form ctx "/admin/member/add" {:class "actions"}
                       [:input {:type "hidden" :name "user-id" :value id}]
                       [:input {:type "hidden" :name "back" :value "user"}]
                       (input "Group id" "group-id" {:required true})
                       [:button {:type "submit"} "Add to group"]))]
         [:section
          [:h2 "Access rules naming this user"]
          (rules-table ctx (optional-items ctx "/api/access-rules" {"user-id" id}) "None.")
          (when (access/permitted? ctx :authorization/create {})
            [:p [:a {:href (c/href ctx "/admin/rule/new" {"user-id" id})} "New rule for this user"]])]
         (when update?
           (list
            [:section
             [:h2 "Profile"]
             (post-form ctx "/admin/user/update" {:class "actions"}
                        [:input {:type "hidden" :name "id" :value id}]
                        (input "First name" "first-name" {:value first-name})
                        (input "Last name" "last-name" {:value last-name})
                        (input "Email" "email" {:value email :type "email"})
                        [:button {:type "submit"} "Save"])]
            [:section
             [:h2 "Password"]
             (post-form ctx "/admin/user/password" {:class "actions"}
                        [:input {:type "hidden" :name "id" :value id}]
                        (input "New password" "password"
                               {:type "password" :required true :autocomplete "new-password"})
                        (input "Your password, if you have a local account" "current"
                               {:type "password" :autocomplete "current-password"})
                        [:button {:type "submit"} "Set password"])
             (when (access/admin? ctx)
               (post-form ctx "/admin/user/unlock" {:class "actions"}
                          [:input {:type "hidden" :name "id" :value id}]
                          [:button {:type "submit"} "Unlock after failed sign-ins"]))]))
         (when (access/permitted? ctx :user/delete {:user-id id})
           (post-form ctx "/admin/user/delete" {:class "actions"}
                      [:input {:type "hidden" :name "id" :value id}]
                      [:button {:type "submit"} "Delete user"]))))
      (missing "user"))))

;;; Groups

(defn groups
  [{:keys [api] :as ctx} req]
  (let [{:strs [group-id name after] :as query} (c/params req)
        {found :items more :next}
        (api/fetch! api "/api/groups" (cond-> {"after" after}
                                        (not (str/blank? group-id)) (assoc "group-id" group-id)
                                        (not (str/blank? name)) (assoc "name" name)))]
    (view
     ctx :groups "Groups"
     [:form.filters {:method "get" :action (c/href ctx "/admin/groups")}
      (input "Group id" "group-id" {:value group-id :type "search"})
      (input "Name" "name" {:value name :type "search"})
      [:button {:type "submit"} "Find"]]
     (c/table
      {:caption "Groups" :empty "No groups match."}
      ["Group id" "Name" "Type"]
      (for [g found]
        [(group-link ctx (:group-id g)) (:name g) (:type g)]))
     (c/pager ctx "/admin/groups" query more)
     (when (access/permitted? ctx :group/create {})
       [:section
        [:h2 "New group"]
        (post-form ctx "/admin/groups/create" {:class "actions"}
                   (input "Group id" "id" {:required true})
                   (input "Name" "name")
                   (input "Type" "type")
                   [:button {:type "submit"} "Create group"])]))))

(defn group
  [{:keys [api] :as ctx} req]
  (let [{:strs [id after] :as query} (c/params req)]
    (if-let [{n :name t :type} (find-by ctx "/api/groups" "group-id" id)]
      (let [{members :items more :next} (api/fetch! api "/api/users"
                                                    {"member-of-group" id "after" after})]
        (view
         ctx :groups (str "Group " id)
         (c/facts [["Name" n] ["Type" t]])
         [:section
          [:h2 "Members"]
          (memberships ctx {:caption "Members" :empty "No members." :column "User" :rows members
                            :id-of :user-id :link-to user-link
                            :allowed? (constantly
                                       (access/permitted? ctx :membership/delete {:group-id id}))
                            :fields (fn [u] {"user-id" u "group-id" id "back" "group"})})
          (c/pager ctx "/admin/group" query more)
          (when (access/permitted? ctx :membership/create {:group-id id})
            (post-form ctx "/admin/member/add" {:class "actions"}
                       [:input {:type "hidden" :name "group-id" :value id}]
                       [:input {:type "hidden" :name "back" :value "group"}]
                       (input "User id" "user-id" {:required true})
                       [:button {:type "submit"} "Add member"]))]
         [:section
          [:h2 "Access rules granted to this group"]
          (rules-table ctx (optional-items ctx "/api/access-rules" {"group-id" id}) "None.")
          (when (access/permitted? ctx :authorization/create {})
            [:p [:a {:href (c/href ctx "/admin/rule/new" {"group-id" id})}
                 "New rule for this group"]])]
         (when (access/permitted? ctx :group/update {:group-id id})
           [:section
            [:h2 "Details"]
            (post-form ctx "/admin/group/update" {:class "actions"}
                       [:input {:type "hidden" :name "id" :value id}]
                       (input "Name" "name" {:value n})
                       (input "Type" "type" {:value t})
                       [:button {:type "submit"} "Save"])])
         (when (access/permitted? ctx :group/delete {:group-id id})
           (post-form ctx "/admin/group/delete" {:class "actions"}
                      [:input {:type "hidden" :name "id" :value id}]
                      [:button {:type "submit"} "Delete group"]))))
      (missing "group"))))

(defn home
  "The first section the caller may read."
  [ctx req]
  (case (ffirst (sections ctx))
    :groups (groups ctx req)
    :rules (rules ctx req)
    (users ctx req)))

;;; Own rights

(defn- rule-type
  "A row of /api/access-rules as wf.authz takes rules."
  [{:keys [effect user-id group-id resource-type resource-id permissions]}]
  {:type (keyword effect)
   :user-id user-id
   :group-id group-id
   :resource-type (authz/resource-type (keyword resource-type))
   :resource-id resource-id
   :permissions (into #{} (map keyword) permissions)})

(def ^:private subject-of (juxt :type :user-id :group-id :resource-type :resource-id))

(defn- without
  [rules gone]
  (remove #(= (subject-of %) (subject-of gone)) rules))

(defn- loses-rights?
  "Would the caller, with those groups and rules afterwards, lose an administrative permission?"
  [ctx change]
  (let [{:keys [authorization? user-id groups rules] :as who} (access/me ctx)]
    (when (and who authorization?)
      (let [{new-groups :groups new-rules :rules} (change {:groups groups :rules rules})
            before (authz/compile-rules rules {:user-id user-id :groups groups})
            after (authz/compile-rules new-rules {:user-id user-id :groups new-groups})]
        (boolean
         (some (fn [[resource permissions]]
                 (let [rtype (authz/resource-type resource)
                       ids (into #{"*"} (comp (filter #(= rtype (:resource-type %)))
                                              (map :resource-id))
                                 (concat rules new-rules))]
                   (some (fn [[id permission]]
                           (and (authz/decide before rtype id permission)
                                (not (authz/decide after rtype id permission))))
                         (for [id ids permission permissions] [id permission]))))
               admin-permissions))))))

(defn- leaving
  [group-id]
  (fn [{:keys [groups rules]}]
    {:groups (remove #{group-id} groups)
     :rules (remove #(= group-id (:group-id %)) rules)}))

(defn- me?
  [ctx user-id]
  (= user-id (:user-id (access/me ctx))))

;;; Commands

(defn- failed
  [{:keys [error message] :as r}]
  (if (= :conflict error)
    {:status 409 :title "Conflict" :content (list [:h1 "Conflict"] [:p message])}
    (error/from-api r)))

(defn- run
  "Posts the command and goes to the page."
  [{:keys [api] :as ctx} command to]
  (let [r (api {:method :post :path "/api/commands" :body command})]
    (if (:error r)
      {:view (failed r)}
      {:redirect (c/href ctx (first to) (second to))})))

(defn- resubmit
  "The posted fields again, with the answer the page asks for."
  [ctx path form added & content]
  (apply post-form ctx path {:class "actions"}
         (concat (for [[k v] form
                       :when (not ((conj #{"csrf" "count" "confirm-own"} added) k))
                       v (if (vector? v) v [v])]
                   [:input {:type "hidden" :name k :value v}])
                 content)))

(defn- cancel
  [ctx [path query]]
  [:a {:href (c/href ctx path query)} "Cancel"])

(defn- guarded
  "Runs do! once the caller has answered: first :preview, what a delete takes with it (with more
   than ten items the count is typed), then, when :own-rights? is true, a second confirmation."
  [ctx {:keys [form]} {:keys [path back preview own-rights?]} do!]
  (let [{:keys [title lines total]} preview
        typed? (and total (> total type-count-above))
        previewed? (or (not preview)
                       (and (= "yes" (field form "confirm"))
                            (or (not typed?) (= (str total) (str/trim (field form "count"))))))]
    (cond
      (not previewed?)
      {:view (view ctx nil title
                   (for [line lines] [:p line])
                   (resubmit ctx path form "confirm"
                             [:input {:type "hidden" :name "confirm" :value "yes"}]
                             (when typed?
                               (input (str "Type " total " to confirm") "count"
                                      {:required true :inputmode "numeric"}))
                             [:button {:type "submit"} title]
                             (cancel ctx back)))}

      (and (own-rights?) (not= "yes" (field form "confirm-own")))
      {:view (view ctx nil "Remove your own rights?"
                   [:p.problem "This takes administrative rights away from you. You may not be able to
                    give them back."]
                   (resubmit ctx path form "confirm-own"
                             (when typed?
                               [:input {:type "hidden" :name "count" :value (str total)}])
                             [:label [:input {:type "checkbox" :name "confirm-own" :value "yes"
                                              :required true}]
                              " Remove my own administrative rights"]
                             [:button {:type "submit"} "Confirm"]
                             (cancel ctx back)))}

      :else (do!))))

(defn- counted
  "[text n] of up to listed-most items, and whether there are more."
  [{:keys [api]} path query one many]
  (let [{found :items more :next} (api/fetch-optional api path (assoc query "limit" listed-most))
        n (count found)]
    [(str (when more "More than ") n " " (if (= 1 n) one many)) (cond-> n more inc)]))

(defn- optional
  [form k]
  (let [v (str/trim (field form k))]
    (when-not (= "" v) v)))

(defn- user-page
  [id]
  ["/admin/user" {"id" id}])

(defn- group-page
  [id]
  ["/admin/group" {"id" id}])

(defn create-user
  [ctx {:keys [form]}]
  (let [id (field form "id")
        password (field form "password")]
    (run ctx (cond-> {:command :user/create :user-id id}
               (optional form "first-name") (assoc :first-name (optional form "first-name"))
               (optional form "last-name") (assoc :last-name (optional form "last-name"))
               (optional form "email") (assoc :email (optional form "email"))
               (not= "" password) (assoc :password password))
         (user-page id))))

(defn update-user
  [ctx {:keys [form]}]
  (let [id (field form "id")]
    (run ctx {:command :user/update :user-id id :first-name (field form "first-name")
              :last-name (field form "last-name") :email (field form "email")}
         (user-page id))))

(defn set-password
  [ctx {:keys [form]}]
  (let [id (field form "id")
        current (field form "current")]
    (run ctx (cond-> {:command :user/set-password :user-id id :password (field form "password")}
               (not= "" current) (assoc :authenticated-user-password current))
         (user-page id))))

(defn unlock-user
  [ctx {:keys [form]}]
  (let [id (field form "id")]
    (run ctx {:command :user/unlock :user-id id} (user-page id))))

(defn delete-user
  [ctx {:keys [form] :as req}]
  (let [id (field form "id")
        [member-text members] (counted ctx "/api/groups" {"member" id} "group membership"
                                       "group memberships")
        [rule-text rules] (counted ctx "/api/access-rules"
                                   {"resource-type" "user" "resource-id" id}
                                   "access rule on this user" "access rules on this user")]
    (guarded
     ctx req
     {:path "/admin/user/delete"
      :back (user-page id)
      :preview {:title "Delete user"
                :total (+ members rules)
                :lines [(str "Deleting user " id " also removes " member-text " and " rule-text ".")
                        "Rules naming the user as who may act stay."]}
      :own-rights? #(and (me? ctx id) (loses-rights? ctx (constantly {:groups [] :rules []})))}
     #(run ctx {:command :user/delete :user-id id} ["/admin/users"]))))

(defn create-group
  [ctx {:keys [form]}]
  (let [id (field form "id")]
    (run ctx (cond-> {:command :group/create :group-id id}
               (optional form "name") (assoc :name (optional form "name"))
               (optional form "type") (assoc :type (optional form "type")))
         (group-page id))))

(defn update-group
  [ctx {:keys [form]}]
  (let [id (field form "id")]
    (run ctx {:command :group/update :group-id id :name (field form "name")
              :type (field form "type")}
         (group-page id))))

(defn delete-group
  [ctx {:keys [form] :as req}]
  (let [id (field form "id")
        [member-text members] (counted ctx "/api/users" {"member-of-group" id} "membership"
                                       "memberships")
        [rule-text rules] (counted ctx "/api/access-rules"
                                   {"resource-type" "group" "resource-id" id}
                                   "access rule on this group" "access rules on this group")]
    (guarded
     ctx req
     {:path "/admin/group/delete"
      :back (group-page id)
      :preview {:title "Delete group"
                :total (+ members rules)
                :lines [(str "Deleting group " id " also removes " member-text " and " rule-text ".")
                        "Rules granted to the group stay and apply again if it is recreated."]}
      :own-rights? #(and (some #{id} (:groups (access/me ctx))) (loses-rights? ctx (leaving id)))}
     #(run ctx {:command :group/delete :group-id id} ["/admin/groups"]))))

(defn- back-to
  [form]
  (if (= "user" (field form "back"))
    (user-page (field form "user-id"))
    (group-page (field form "group-id"))))

(defn add-member
  [ctx {:keys [form] :as req}]
  (let [user-id (str/trim (field form "user-id"))
        group-id (str/trim (field form "group-id"))
        back (back-to form)]
    (guarded
     ctx req
     {:path "/admin/member/add"
      :back back
      ;; the group may hold revoke rules
      :own-rights? #(and (me? ctx user-id)
                         (let [granted (map rule-type (optional-items ctx "/api/access-rules"
                                                                      {"group-id" group-id
                                                                       "limit" listed-most}))]
                           (loses-rights? ctx (fn [{:keys [groups rules]}]
                                                {:groups (conj (vec groups) group-id)
                                                 :rules (concat rules granted)}))))}
     #(run ctx {:command :membership/create :user-id user-id :group-id group-id} back))))

(defn remove-member
  [ctx {:keys [form] :as req}]
  (let [user-id (field form "user-id")
        group-id (field form "group-id")
        back (back-to form)]
    (guarded
     ctx req
     {:path "/admin/member/remove"
      :back back
      :own-rights? #(and (me? ctx user-id) (loses-rights? ctx (leaving group-id)))}
     #(run ctx {:command :membership/delete :user-id user-id :group-id group-id} back))))

(defn- posted-rule
  [form]
  (let [effect (field form "effect")]
    (cond-> {:effect (keyword effect)
             :resource-type (keyword (field form "resource-type"))
             :resource-id (str/trim (field form "resource-id"))
             :permissions (into #{} (map keyword) (values form "permission"))}
      (optional form "user-id") (assoc :user-id (optional form "user-id"))
      (optional form "group-id") (assoc :group-id (optional form "group-id")))))

(defn- as-authz
  "The posted rule, or nil when it names no known effect or resource type."
  [{:keys [effect resource-type] :as r}]
  (when (and (some #(= (name effect) (first %)) effects) (authz/resources resource-type))
    (rule-type (cond-> r (= :global effect) (assoc :user-id (:user-id r "*"))))))

(defn- rules-change
  [gone added]
  (fn [{:keys [groups rules]}]
    {:groups groups
     :rules (cond-> (if gone (without rules gone) rules)
              added (conj added))}))

(defn create-rule
  [ctx {:keys [form] :as req}]
  (let [posted (posted-rule form)
        {:keys [user-id group-id]} posted
        back (cond
               group-id (group-page group-id)
               user-id (user-page user-id)
               :else ["/admin/rules"])]
    (guarded
     ctx req
     {:path "/admin/rules/create"
      :back back
      :own-rights? #(when-let [added (as-authz posted)]
                      (loses-rights? ctx (rules-change nil added)))}
     #(run ctx (assoc posted :command :access-rule/create) back))))

(defn update-rule
  [ctx {:keys [form] :as req}]
  (if-let [{:keys [access-rule-id] :as old} (rule-by-id ctx (field form "id"))]
    (let [posted (posted-rule form)
          back ["/admin/rule" {"id" (str access-rule-id)}]]
      (guarded
       ctx req
       {:path "/admin/rules/update"
        :back back
        :own-rights? #(when-let [added (as-authz posted)]
                        (loses-rights? ctx (rules-change (rule-type old) added)))}
       #(run ctx (assoc posted :command :access-rule/update :access-rule-id access-rule-id) back)))
    {:view (missing "access rule")}))

(defn delete-rule
  [ctx {:keys [form] :as req}]
  (if-let [{:keys [access-rule-id effect resource-type resource-id] :as old}
           (rule-by-id ctx (field form "id"))]
    (guarded
     ctx req
     {:path "/admin/rules/delete"
      :back ["/admin/rule" {"id" (str access-rule-id)}]
      :preview {:title "Delete rule"
                :total 1
                :lines [(str "Deletes the " (name effect) " rule on " resource-type " " resource-id
                             " for " (or (:group-id old) (:user-id old)) ".")]}
      :own-rights? #(loses-rights? ctx (rules-change (rule-type old) nil))}
     #(run ctx {:command :access-rule/delete :access-rule-id access-rule-id} ["/admin/rules"]))
    {:view (missing "access rule")}))

(defn routes
  "screen and action are those of wf.ui.handler, bound to its context. /admin itself is a section
   of the layout."
  [screen action]
  [["/admin/users" (screen users)]
   ["/admin/user" (screen user)]
   ["/admin/groups" (screen groups)]
   ["/admin/group" (screen group)]
   ["/admin/rules" (screen rules)]
   ["/admin/rule" (screen rule)]
   ["/admin/rule/new" (screen new-rule)]
   ["/admin/users/create" {:post (action create-user)}]
   ["/admin/user/update" {:post (action update-user)}]
   ["/admin/user/password" {:post (action set-password)}]
   ["/admin/user/unlock" {:post (action unlock-user)}]
   ["/admin/user/delete" {:post (action delete-user)}]
   ["/admin/groups/create" {:post (action create-group)}]
   ["/admin/group/update" {:post (action update-group)}]
   ["/admin/group/delete" {:post (action delete-group)}]
   ["/admin/member/add" {:post (action add-member)}]
   ["/admin/member/remove" {:post (action remove-member)}]
   ["/admin/rules/create" {:post (action create-rule)}]
   ["/admin/rules/update" {:post (action update-rule)}]
   ["/admin/rules/delete" {:post (action delete-rule)}]])
