;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.admin-test
  "The administration screens against the real core, on each database, and who may use every
   route of the UI."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [reitit.core :as reitit]
            [wf.auth.core :as auth]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db]
            [wf.ui.api :as api]
            [wf.ui.auth :as ui-auth]
            [wf.ui.handler :as handler]
            [wf.ui.support :as s :refer [send!]])
  (:import (java.io ByteArrayInputStream)
           (java.time Clock)
           (java.util Base64)))

;;; a core whose users are named by the gateway token

(def ^:private role-groups
  {"admin" "wf-admin"
   "operator" "wf-operator"
   "deployer" "wf-deployer"
   "worker" "wf-worker"
   "user" "wf-user"
   "viewer" "wf-viewer"})

(def ^:private ui-config
  {:base-path ""
   :auth {:mode :gateway :gateway {:header "x-token"}}
   :session {:old-keys []}})

(defn- post
  [core uri content-type ^String body]
  (let [resp (core {:request-method :post :uri uri :scheme :http :server-name "localhost"
                    :server-port 80 :remote-addr "10.0.0.1"
                    :headers {"content-type" content-type "accept" "application/json"}
                    :body (ByteArrayInputStream. (.getBytes body "UTF-8"))})
        out (some-> (:body resp) (as-> b (if (string? b) b (slurp b))))]
    (is (= 200 (:status resp)) out)
    (json/read-json out)))

(defn- command
  [{:keys [core]} c]
  (post core "/api/commands" "application/json" (json/write-json-str c)))

(defn- deploy!
  [{:keys [core]} model]
  (let [b "xxBOUNDARYxx"
        xml (slurp (io/file "test/ui/models" (str model ".bpmn")))
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" model "\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"f\"; filename=\"" model ".bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" xml "\r\n--" b "--\r\n")]
    (post core "/api/deployments" (str "multipart/form-data; boundary=" b) body)))

(defn- rows
  "Items of a core list."
  [{:keys [core]} uri query]
  (let [{:keys [body]} (core {:request-method :get :uri uri :query-string query :scheme :http
                              :server-name "localhost" :server-port 80 :remote-addr "10.0.0.1"
                              :headers {"accept" "application/json"}})]
    (get (json/read-json (cond-> body (not (string? body)) slurp)) "items")))

(defn- with-env
  "f gets {:core (unrestricted core handler) :ui :identity}. A browser's x-token is its user."
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin))
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (let [service (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)})
              idn (identity/service {:ds ds :kind kind})
              deps {:compat? false :deploy (deploy/service {:ds ds :kind kind :command service})
                    :identity idn}
              accounts (into {} (for [[k g] {:verify-password identity/verify-password
                                             :user-groups identity/user-groups
                                             :user-exists? identity/user-exists?
                                             :user-revision identity/user-revision}]
                                  [k (partial g idn)]))
              secured (api/in-memory
                       (routes/handler
                        (assoc deps :auth (auth/authenticator
                                           {:auth/mode :upstream
                                            :auth/upstream
                                            {:user-header "X-User" :groups-header "X-Groups"
                                             :shared-secret-header "X-Proof" :shared-secret "s3cret"
                                             :link-accounts? true
                                             :group-map (into {} (map (fn [g] [g g])) (vals role-groups))}}
                                           accounts))))
              api-fn (fn [request]
                       (let [user (subs (get-in request [:headers "authorization"]) 7)]
                         (secured (update request :headers merge
                                          (cond-> {"x-user" user "x-proof" "s3cret"}
                                            (role-groups user) (assoc "x-groups" (role-groups user)))))))]
          (identity/seed! idn)
          (f {:core (routes/handler deps)
              :ui (handler/handler {:api api-fn :config ui-config :clock (Clock/systemUTC)})
              :identity idn})))
      (finally (stop)))))

(defn- each-kind
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind f))))

(defn- as
  "A browser for user, with its CSRF token; no token for nil."
  [{:keys [ui]} user]
  (let [b (s/browser ui (if user {"x-token" user} {}))]
    (assoc b :csrf (when user (s/csrf (send! b :get "/"))))))

(defn- page
  [b path]
  (send! b :get path))

(defn- body
  [b path]
  (let [{:keys [status body]} (page b path)]
    (is (= 200 status) (str path " " body))
    body))

(defn- submit
  [{:keys [csrf] :as b} path form]
  (send! b :post path (if (some map? (vals form)) :multipart :form)
         (cond-> form csrf (assoc "csrf" csrf))))

(defn- done
  "The redirect of an accepted form."
  [b path form]
  (let [{:keys [status headers body]} (submit b path form)]
    (is (= 303 status) (str path " " form " " body))
    (get headers "Location")))

;;; administration

(deftest a-custom-group-is-created-granted-and-verified
  (each-kind
   (fn [env]
     (run! #(deploy! env %) ["order" "hostile"])
     (let [admin (as env "admin")]
       (is (str/includes? (body admin "/admin") "New user"))
       (is (= "/admin/user?id=casey"
              (done admin "/admin/users/create" {"id" "casey" "first-name" "Casey"})))
       (is (= "/admin/group?id=auditors"
              (done admin "/admin/groups/create" {"id" "auditors" "name" "Auditors"})))
       (let [casey (as env "casey")]
         (is (not (str/includes? (body casey "/definitions") ">order<")))
         (done admin "/admin/member/add" {"user-id" "casey" "group-id" "auditors" "back" "group"})
         (is (str/includes? (body admin "/admin/group?id=auditors") ">casey<"))
         (is (str/includes? (body admin "/admin/user?id=casey") ">auditors<"))
         (is (str/includes? (body admin "/admin/users?user-id=casey") "Casey"))
         (is (= "/admin/group?id=auditors"
                (done admin "/admin/rules/create"
                      {"effect" "grant" "group-id" "auditors" "user-id" ""
                       "resource-type" "process-definition" "resource-id" "order"
                       "permission" "read"})))
         (is (str/includes? (body casey "/definitions") ">order<"))
         (is (not (str/includes? (body casey "/definitions") ">hostile<")))
         (testing "what casey may not do is not offered"
           (is (not (str/includes? (body casey "/admin/group?id=auditors") "Delete group")))
           (is (= 403 (:status (submit casey "/admin/groups/create" {"id" "mine"})))))
         (testing "a rule is changed and deleted"
           (let [html (body admin "/admin/rules?group-id=auditors")
                 id (second (re-find #"/admin/rule\?id=([0-9a-f-]{36})" html))]
             (is (str/includes? (body admin (str "/admin/rule?id=" id)) "checked name=\"permission\" type=\"checkbox\" value=\"read\""))
             (done admin "/admin/rules/update"
                   {"id" id "effect" "grant" "group-id" "auditors" "resource-type" "process-definition"
                    "resource-id" "hostile" "permission" "read"})
             (is (str/includes? (body casey "/definitions") ">hostile<"))
             (let [{:keys [status body]} (submit admin "/admin/rules/delete" {"id" id})]
               (is (= 200 status))
               (is (str/includes? body "Delete rule")))
             (done admin "/admin/rules/delete" {"id" id "confirm" "yes"})
             (is (not (str/includes? (body casey "/definitions") ">hostile<")))))
         (testing "a removed member loses the group's rights"
           (done admin "/admin/rules/create"
                 {"effect" "grant" "group-id" "auditors" "resource-type" "process-definition"
                  "resource-id" "*" "permission" "read"})
           (is (str/includes? (body casey "/definitions") ">order<"))
           (done admin "/admin/member/remove" {"user-id" "casey" "group-id" "auditors" "back" "user"})
           (is (not (str/includes? (body casey "/definitions") ">order<"))))
         (testing "profile, password and group details"
           (done admin "/admin/user/update"
                 {"id" "casey" "first-name" "Casey" "last-name" "Jones" "email" "c@example.test"})
           (is (str/includes? (body admin "/admin/users?email=c%40example.test") "Casey Jones"))
           (done admin "/admin/user/password" {"id" "casey" "password" (str (random-uuid))})
           (done admin "/admin/group/update" {"id" "auditors" "name" "Audit" "type" "custom"})
           (is (str/includes? (body admin "/admin/groups?name=Audit") ">auditors<"))))))))

(deftest refusals-are-shown
  (each-kind
   (fn [env]
     (let [admin (as env "admin")]
       (done admin "/admin/groups/create" {"id" "g1"})
       (is (= 409 (:status (submit admin "/admin/groups/create" {"id" "g1"}))))
       (is (= 400 (:status (submit admin "/admin/rules/create"
                                   {"effect" "grant" "resource-type" "process-definition"
                                    "resource-id" "*" "permission" "read"}))))
       (is (= 404 (:status (page admin "/admin/user?id=nobody"))))
       (is (= 404 (:status (page admin "/admin/group?id=nothing"))))
       (is (= 404 (:status (page admin "/admin/rule?id=nope"))))))))

(deftest every-offered-permission-is-accepted
  (each-kind
   (fn [env]
     (let [admin (as env "admin")
           types (map second (re-seq #"<option value=\"([a-z-]+)\""
                                     (body admin "/admin/rule/new")))]
       (done admin "/admin/groups/create" {"id" "g1"})
       (is (< 10 (count types)))
       (doseq [t types
               :let [html (body admin (str "/admin/rule/new?resource-type=" t))
                     offered (mapv second (re-seq #"name=\"permission\" type=\"checkbox\" value=\"([a-z-]+)\""
                                                  html))]]
         (is (seq offered) t)
         (done admin "/admin/rules/create" {"effect" "grant" "group-id" "g1" "resource-type" t
                                            "resource-id" "*" "permission" offered}))))))

(defn- confirmation?
  [{:keys [status body]}]
  (and (= 200 status) (str/includes? body "Remove your own rights?")))

(deftest removing-ones-own-rights-is-asked-twice
  (each-kind
   (fn [env]
     (let [admin (as env "admin")]
       (done admin "/admin/users/create" {"id" "boss"})
       (done admin "/admin/groups/create" {"id" "chiefs"})
       (done admin "/admin/member/add" {"user-id" "boss" "group-id" "chiefs" "back" "group"})
       (doseq [[t ps] {"group" ["all"] "group-membership" ["all"] "authorization" ["all"] "user" ["all"]}]
         (done admin "/admin/rules/create" {"effect" "grant" "group-id" "chiefs" "resource-type" t
                                            "resource-id" "*" "permission" ps}))
       (let [boss (as env "boss")
             leave {"user-id" "boss" "group-id" "chiefs" "back" "group"}
             rule-id (second (re-find #"/admin/rule\?id=([0-9a-f-]{36})"
                                      (body boss "/admin/rules?group-id=chiefs&resource-type=user")))]
         (testing "a change that keeps them is not"
           (done boss "/admin/rules/create" {"effect" "grant" "user-id" "boss" "resource-type" "filter"
                                             "resource-id" "*" "permission" "read"}))
         (is (confirmation? (submit boss "/admin/member/remove" leave)))
         (is (confirmation? (submit boss "/admin/rules/delete" {"id" rule-id "confirm" "yes"})))
         (is (confirmation? (submit boss "/admin/rules/update"
                                    {"id" rule-id "effect" "grant" "group-id" "chiefs"
                                     "resource-type" "user" "resource-id" "*" "permission" "read"})))
         (is (confirmation? (submit boss "/admin/rules/create"
                                    {"effect" "revoke" "user-id" "boss" "resource-type" "group"
                                     "resource-id" "*" "permission" "delete"})))
         (is (str/includes? (:body (submit boss "/admin/group/delete" {"id" "chiefs"})) "Delete group"))
         (is (confirmation? (submit boss "/admin/group/delete" {"id" "chiefs" "confirm" "yes"})))
         (is (str/includes? (body admin "/admin/group?id=chiefs") ">boss<"))
         (done boss "/admin/member/remove" (assoc leave "confirm-own" "yes"))
         (is (= 403 (:status (submit boss "/admin/groups/create" {"id" "more"})))))))))

(deftest a-large-delete-is-counted
  (each-kind
   (fn [env]
     (let [admin (as env "admin")]
       (done admin "/admin/groups/create" {"id" "crowd"})
       (doseq [n (range 11)]
         (command env {"command" "user/create" "user-id" (str "u" n)})
         (command env {"command" "membership/create" "user-id" (str "u" n) "group-id" "crowd"}))
       (let [first-ask (:body (submit admin "/admin/group/delete" {"id" "crowd"}))
             total (second (re-find #"Type (\d+) to confirm" first-ask))]
         (is (str/includes? first-ask "11 memberships"))
         (is total)
         (is (= 200 (:status (submit admin "/admin/group/delete"
                                     {"id" "crowd" "confirm" "yes" "count" "3"}))))
         (is (= "/admin/groups"
                (done admin "/admin/group/delete" {"id" "crowd" "confirm" "yes" "count" total}))))
       (testing "a user with little is only previewed"
         (is (str/includes? (:body (submit admin "/admin/user/delete" {"id" "u1"})) "Delete user"))
         (is (= "/admin/users" (done admin "/admin/user/delete" {"id" "u1" "confirm" "yes"})))
         (is (= 404 (:status (page admin "/admin/user?id=u1")))))))))

;;; who may use every route

(def ^:private roles ["admin" "operator" "deployer" "worker" "user" "viewer" "none" nil])

;; expected statuses, one per role
(defn- everyone
  [status]
  (vec (repeat (count roles) status)))

(defn- only
  "ok for who, no for the other signed-in roles, 401 without a session."
  [who ok no]
  (mapv (fn [r] (cond (nil? r) 401 (who r) ok :else no)) roles))

(def ^:private everybody (set (remove nil? roles)))
(def ^:private admins #{"admin"})
(def ^:private ops #{"admin" "operator"})
(def ^:private readers #{"admin" "operator" "viewer"})

(defn- repairs
  "As (only ops ok 403), for one run: who cannot read it is told it is not there."
  [ok]
  [ok ok 404 404 404 403 404 401])

(defn- signed-in
  [status]
  (only everybody status status))

(defn- router-routes
  "#{[method template]} of the UI's router."
  []
  (let [ctx {:base-path "" :signin (ui-auth/settings ui-config (Clock/systemUTC))}]
    (into #{}
          (for [[template data] (reitit/routes (reitit/router (#'handler/routes ctx) {:conflicts nil}))
                method (filter #{:get :post :put :delete :patch} (keys data))]
            [method template]))))

(defn- attempts
  "Rows in the order they run: [method template statuses path form]; a path or form may be a
   function of the role. Every role tries a route before the next one, the administrator last
   so that the others still find what it deletes."
  [{:keys [definition run ended spare doomed file rule job task group batches]}]
  (let [def-path (str "/definitions/" definition)
        ;; two roles may delete a batch, so each gets its own
        own (fn [suffix] (fn [role] (str "/batches/" (batches (= "admin" role)) suffix)))
        bulk {"kind" "external-task-retries" "ids" task "retries" "1"}
        rule-form {"effect" "grant" "group-id" "targets" "resource-type" "filter" "resource-id" "x"
                   "permission" "read"}]
    [[:get "/" (signed-in 200) "/"]
     [:get "/assets/:file" (everyone 404) "/assets/nothing.js"]
     [:get "/auth/login" (everyone 303) "/auth/login"]
     [:get "/auth/callback" (everyone 400) "/auth/callback"]
     [:get "/auth/signed-out" (everyone 200) "/auth/signed-out"]
     [:post "/theme" (signed-in 303) "/theme" {"theme" "dark"}]

     [:get "/definitions" (signed-in 200) "/definitions"]
     [:get "/definitions/:id" (only (disj everybody "worker" "none") 200 404) def-path]
     [:post "/definitions/:id/suspend" (only ops 303 403) (str def-path "/suspend") {}]
     [:post "/definitions/:id/activate" (only ops 303 403) (str def-path "/activate") {}]
     [:get "/runs" (signed-in 200) "/runs"]
     [:get "/runs/:id" (only readers 200 404) (str "/runs/" run)]
     [:get "/files/:id" (only readers 200 403) file]
     [:get "/runs/bulk" (only ops 200 403) "/runs/bulk?op=suspend"]
     [:post "/runs/bulk" (only ops 303 403) "/runs/bulk" {"op" "suspend" "ids" spare}]
     [:get "/runs/:id/variables" (repairs 200) (str "/runs/" run "/variables")]
     [:post "/runs/:id/variables" (only ops 303 403)
      (str "/runs/" run "/variables") {"name" "m" "type" "string" "value" "x"}]
     [:post "/runs/:id/variables/upload" (only ops 303 403)
      (str "/runs/" run "/variables/upload")
      {"name" "u" "file" {:filename "u.txt" :type "text/plain" :content (.getBytes "u" "UTF-8")}}]
     [:post "/runs/:id/suspend" (only ops 303 403) (str "/runs/" spare "/suspend") {}]
     [:post "/runs/:id/activate" (only ops 303 403) (str "/runs/" spare "/activate") {}]
     [:get "/runs/:id/modify" (repairs 200) (str "/runs/" run "/modify")]
     [:post "/runs/:id/modify" (repairs 200)
      (str "/runs/" run "/modify") {"start.chase" "before"}]
     [:get "/runs/:id/migrate" (repairs 200) (str "/runs/" run "/migrate")]
     [:post "/runs/:id/migrate" (only ops 303 403)
      (str "/runs/" run "/migrate") {"target" definition "map.review" "review"}]
     [:get "/runs/:id/cancel" (repairs 200) (str "/runs/" run "/cancel")]
     ;; two roles may cancel a run, so each gets its own
     [:post "/runs/:id/cancel" (only ops 303 403)
      (fn [role] (str "/runs/" (doomed (= "admin" role)) "/cancel")) {}]
     [:get "/runs/:id/restart" (repairs 200) (str "/runs/" ended "/restart")]
     [:post "/runs/:id/restart" (repairs 303)
      (str "/runs/" ended "/restart") {"start.review" "before"}]

     [:get "/incidents" (signed-in 200) "/incidents"]
     [:get "/incidents/group/:group" (signed-in 200) (str "/incidents/group/" group)]
     ;; refused without either retry permission, whether or not the group is visible
     [:get "/incidents/group/:group/retry" (only #{"admin" "operator"} 200 403)
      (str "/incidents/group/" group "/retry")]
     [:get "/jobs" (signed-in 200) "/jobs"]
     [:get "/jobs/retry" (only ops 200 403) "/jobs/retry"]
     [:get "/jobs/:id" (only readers 200 404) (str "/jobs/" job)]
     [:post "/jobs/:id/retries" (only ops 303 403) (str "/jobs/" job "/retries") {"retries" "2"}]
     [:post "/jobs/:id/due" (only ops 303 403) (str "/jobs/" job "/due") {"due" "2030-01-01T00:00"}]
     [:get "/external-tasks" (signed-in 200) "/external-tasks"]
     [:get "/external-tasks/retry" (only ops 200 403) "/external-tasks/retry"]
     [:get "/external-tasks/:id" (only readers 200 404) (str "/external-tasks/" task)]
     [:post "/external-tasks/:id/retries" (only ops 303 403)
      (str "/external-tasks/" task "/retries") {"retries" "0"}]
     [:get "/batches" (signed-in 200) "/batches"]
     [:post "/batches/bulk" (only ops 303 403) "/batches/bulk" bulk]
     [:get "/batches/:id" (signed-in 200) (own "")]
     [:post "/batches/:id/suspend" (only ops 303 403) (own "/suspend") {}]
     [:post "/batches/:id/activate" (only ops 303 403) (own "/activate") {}]
     [:get "/batches/:id/delete" (only ops 200 403) (own "/delete")]
     [:post "/batches/:id/delete" (only ops 303 403) (own "/delete") {}]

     [:get "/reports" (signed-in 200) "/reports"]
     [:get "/reports/backlog" (signed-in 200) "/reports/backlog"]
     [:get "/reports/heatmap" (signed-in 200) "/reports/heatmap"]
     [:get "/reports/decisions" (signed-in 200) "/reports/decisions"]
     [:get "/reports/engine" (signed-in 200) "/reports/engine"]
     [:get "/admin" (signed-in 200) "/admin"]
     [:get "/admin/users" (signed-in 200) "/admin/users"]
     [:get "/admin/user" (only admins 200 404) "/admin/user?id=target"]
     [:get "/admin/groups" (signed-in 200) "/admin/groups"]
     [:get "/admin/group" (only admins 200 404) "/admin/group?id=targets"]
     [:get "/admin/rules" (signed-in 200) "/admin/rules"]
     [:get "/admin/rule" (only admins 200 404) (str "/admin/rule?id=" rule)]
     [:get "/admin/rule/new" (only admins 200 403) "/admin/rule/new?resource-type=filter"]
     [:post "/admin/users/create" (only admins 303 403)
      "/admin/users/create" (fn [role] {"id" (str "new-" role)})]
     [:post "/admin/user/update" (only admins 303 403)
      "/admin/user/update" {"id" "target" "first-name" "T"}]
     [:post "/admin/user/password" (only admins 303 403)
      "/admin/user/password" {"id" "target" "password" (str (random-uuid))}]
     [:post "/admin/user/unlock" (only admins 303 403) "/admin/user/unlock" {"id" "target"}]
     [:post "/admin/groups/create" (only admins 303 403)
      "/admin/groups/create" (fn [role] {"id" (str "new-" role)})]
     [:post "/admin/group/update" (only admins 303 403)
      "/admin/group/update" {"id" "targets" "name" "T"}]
     [:post "/admin/member/add" (only admins 303 403)
      "/admin/member/add" {"user-id" "target" "group-id" "targets"}]
     [:post "/admin/member/remove" (only admins 303 403)
      "/admin/member/remove" {"user-id" "target" "group-id" "targets"}]
     [:post "/admin/rules/create" (only admins 303 403) "/admin/rules/create" rule-form]
     [:post "/admin/rules/update" (only admins 303 404)
      "/admin/rules/update" (assoc rule-form "id" rule "resource-id" "y")]
     [:post "/admin/rules/delete" (only admins 303 404)
      "/admin/rules/delete" {"id" rule "confirm" "yes"}]
     [:post "/admin/user/delete" (only admins 303 403)
      "/admin/user/delete" {"id" "target" "confirm" "yes"}]
     [:post "/admin/group/delete" (only admins 303 403)
      "/admin/group/delete" {"id" "targets" "confirm" "yes"}]
     [:post "/auth/logout" (signed-in 200) "/auth/logout" {}]]))

(defn- fixtures
  [env]
  (let [admin (as env "admin")]
    (run! #(deploy! env %) ["order" "events"])
    (let [start (fn [key variables]
                  (get-in (command env {"command" "run/start" "definition" {"key" key}
                                        "variables" variables})
                          ["run" "run-id"]))
          run (start "order" {"report" {"type" "file" "filename" "a.csv" "mime" "text/csv"
                                        "value" (.encodeToString (Base64/getEncoder)
                                                                 (.getBytes "a,b" "UTF-8"))}})
          failing (start "order" {"approve" {"type" "boolean" "value" true}})
          _ (start "events" {})
          spare (start "order" {})
          doomed {false (start "order" {}) true (start "order" {})}
          ended (start "order" {})
          _ (command env {"command" "run/cancel" "run-id" ended})
          in (fn [path] (body admin path))
          first-id (fn [path pattern] (second (re-find pattern (in path))))
          human (get (first (rows env "/api/tasks" (str "run-id=" failing))) "task-id")
          _ (command env {"command" "task/complete" "task-id" human})
          task (get (first (rows env "/api/external-tasks" (str "run-id=" failing))) "job-id")
          _ (command env {"command" "external-task/lock" "external-task-id" task "worker-id" "w"
                          "lock-ms" 60000})
          _ (command env {"command" "external-task/fail" "external-task-id" task "worker-id" "w"
                          "message" "boom" "retries" 0})
          job (get (first (rows env "/api/jobs" "")) "job-id")
          batch (fn []
                  (let [to (done admin "/batches/bulk"
                                 {"kind" "external-task-retries" "ids" task "retries" "1"})]
                    (subs to (count "/batches/"))))]
      (done admin "/admin/users/create" {"id" "target"})
      (done admin "/admin/groups/create" {"id" "targets"})
      (done admin "/admin/rules/create" {"effect" "grant" "group-id" "targets" "resource-type" "filter"
                                         "resource-id" "*" "permission" "read"})
      {:run run
       :ended ended
       :spare spare
       :doomed doomed
       :task task
       :job job
       :group (first-id "/incidents" #"/incidents/group/([0-9a-f]{32})")
       :batches {false (batch) true (batch)}
       :definition (first-id "/definitions?q=order" #"href=\"/definitions/([0-9a-f-]{36})\"")
       :file (first-id (str "/runs/" run "?tab=variables") #"href=\"(/files/[0-9a-f-]+)\"")
       :rule (first-id "/admin/rules?group-id=targets" #"/admin/rule\?id=([0-9a-f-]{36})")})))

(deftest route-by-role
  (with-env (first (test-db/kinds))
    (fn [env]
      (let [fx (fixtures env)
            table (attempts fx)
            browsers (into {} (map (fn [r] [r (as env r)])) roles)]
        (is (every? some? (vals (dissoc fx :batches :doomed))) (pr-str fx))
        (testing "a new route needs a row"
          (is (= (router-routes) (into #{} (map (fn [[m t]] [m t])) table))))
        (doseq [[method template expected path form] table]
          (let [of (fn [x r] (if (fn? x) (x r) x))
                ;; the administrator goes last
                seen (into {}
                           (for [r (reverse roles)]
                             [r (:status (if (= :get method)
                                           (page (browsers r) (of path r))
                                           (submit (browsers r) (of path r) (of form r))))]))]
            (is (= expected (mapv seen roles)) (str method " " template))))))))
