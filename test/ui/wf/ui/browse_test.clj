;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.browse-test
  "The browse screens against the real core, on each database."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.auth.core :as auth]
            [wf.http.batch :as batch]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db]
            [wf.ui.api :as api]
            [wf.ui.handler :as handler]
            [wf.ui.support :as s :refer [send!]])
  (:import (java.io ByteArrayInputStream)
           (java.net URLEncoder)
           (java.time Clock)
           (java.util Base64)))

(def ^:private models ["order" "events" "hostile" "broken" "nolayout"])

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

(defn- start!
  [env key & {:as opts}]
  (get-in (command env (merge {"command" "run/start" "definition" {"key" key}}
                              (update-keys opts name)))
          ["run" "run-id"]))

(defn- with-env
  "f gets {:core (unrestricted core handler) :b (a UI browser) :as (atom user) :calls (atom paths)
   :identity}. Users other than admin are restricted."
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin))
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (let [service (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)
                                    :batch-runner (batch/runner {:kind kind})})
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
                                            :auth/upstream {:user-header "X-User" :groups-header "X-Groups"
                                                            :shared-secret-header "X-Proof"
                                                            :shared-secret "s3cret"
                                                            :group-map {"wf-admin" "wf-admin"}}}
                                           accounts))))
              user (atom "admin")
              calls (atom [])
              api-fn (fn [{:keys [path] :as request}]
                       (swap! calls conj path)
                       (secured (update request :headers merge
                                        (cond-> {"x-user" @user "x-proof" "s3cret"}
                                          (= "admin" @user) (assoc "x-groups" "wf-admin")))))
              ui (handler/handler {:api api-fn
                                   :config {:base-path ""
                                            :auth {:mode :gateway :gateway {:header "x-token"}}
                                            :session {:old-keys []}}
                                   :clock (Clock/systemUTC)})]
          (identity/seed! idn)
          (f {:core (routes/handler deps) :b (s/browser ui {"x-token" "t"}) :as user :calls calls
              :identity idn})))
      (finally (stop)))))

(defn- each-kind
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind f))))

(defn- grant!
  [{:keys [identity]} user resource id permissions]
  (identity/create-rule! identity {:type :grant :user-id user :resource-id id
                                   :resource-type (identity/resource-types resource)
                                   :permissions permissions}))

(defn- page
  [{:keys [b]} path & {:as headers}]
  (send! b :get path :headers headers))

(defn- body
  [env path]
  (let [{:keys [status body]} (page env path)]
    (is (= 200 status) (str path " " body))
    body))

(defn- rows
  "Items of a core list."
  [{:keys [core]} uri query]
  (let [{:keys [body]} (core {:request-method :get :uri uri :query-string query :scheme :http
                              :server-name "localhost" :server-port 80 :remote-addr "10.0.0.1"
                              :headers {"accept" "application/json"}})]
    (get (json/read-json (cond-> body (not (string? body)) slurp)) "items")))

(defn- definitions
  "{key definition-id}, from the list screen."
  [env]
  (into {}
        (map (fn [[_ id k]] [k id]))
        (re-seq #"href=\"/definitions/([0-9a-f-]{36})\"[^>]*>(?:(?!</a>).)*</a></div></td><td data-label=\"Key\" role=\"cell\"><div>([^<]*)<"
                (body env "/definitions"))))

(defn- markup
  "Inline script or style, or injected tags, outside quoted attribute values."
  [html]
  (re-find #"<script(?![^>]*\bsrc)|<img src|<style|<[^>]*\s(style|on[a-z]+)="
           (str/replace html #"=\"[^\"]*\"" "=\"\"")))

(defn- encode
  [s]
  (URLEncoder/encode (str s) "UTF-8"))

(deftest definitions-and-diagrams
  (each-kind
   (fn [env]
     (run! #(deploy! env %) models)
     (let [ids (definitions env)]
       (is (= (set models) (set (keys ids))))
       (testing "every model with layout renders"
         (doseq [k (remove #{"nolayout"} models)]
           (let [html (body env (str "/definitions/" (ids k)))]
             (is (str/includes? html "<svg") k)
             (is (str/includes? html "class=\"d-shape") k)
             (is (str/includes? html "class=\"d-flow\"") k)
             (is (not (markup html)) k))))
       (testing "without layout there is the step list only"
         (start! env "nolayout")
         (let [html (body env (str "/definitions/" (ids "nolayout")))]
           (is (str/includes? html "no diagram layout"))
           (is (not (str/includes? html "<svg")))
           (is (str/includes? html "<td data-label=\"Step\" role=\"cell\"><div>work</div>"))))
       (testing "a diagram is not served without an authorized request"
         (grant! env "lim" :process-definition "order" #{:read})
         (reset! (:as env) "lim")
         (is (str/includes? (body env (str "/definitions/" (ids "order"))) "<svg"))
         (let [{:keys [status body]} (page env (str "/definitions/" (ids "events")))]
           (is (= 404 status))
           (is (not (str/includes? body "<svg"))))
         (is (= 404 (:status (page env (str "/definitions/" (random-uuid))))))
         (is (= 404 (:status (page env "/definitions/nope"))))
         (testing "nor to someone whose grant went away, though it is cached"
           (reset! (:as env) "nobody")
           (is (= 404 (:status (page env (str "/definitions/" (ids "order")))))))
         (reset! (:as env) "admin"))
       (testing "the drawing is fetched once"
         (reset! (:calls env) [])
         (body env (str "/definitions/" (ids "order")))
         (is (not-any? #(str/ends-with? % "/diagram") @(:calls env))))
       (testing "list filters and versions"
         (deploy! env "order")
         (is (str/includes? (body env "/definitions?q=ord") ">order<"))
         (is (not (str/includes? (body env "/definitions?q=ord") ">events<")))
         (is (str/includes? (body env "/definitions?kind=decision") "No definitions match.")))))))

(deftest suspend-and-activate
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [id (get (definitions env) "order")
           path (str "/definitions/" id)
           token (s/csrf (page env path))
           act (fn [verb form] (send! (:b env) :post (str path "/" verb) :form form))]
       (is (str/includes? (body env path) "Suspend definition"))
       (is (= 403 (:status (act "suspend" {}))))
       (let [{:keys [status headers]} (act "suspend" {"csrf" token})]
         (is (= [303 path] [status (get headers "Location")])))
       (is (str/includes? (body env path) "Activate definition"))
       (is (= 303 (:status (act "activate" {"csrf" token "include-instances" "true"}))))
       (is (str/includes? (body env path) "Suspend definition"))
       (testing "without the permission"
         (grant! env "lim" :process-definition "order" #{:read})
         (reset! (:as env) "lim")
         (is (not (str/includes? (body env path) "Suspend definition")))
         (is (= 403 (:status (act "suspend" {"csrf" (s/csrf (page env path))})))))))))

(def ^:private file-text "col\n1\n")

(deftest runs-and-home
  (each-kind
   (fn [env]
     (run! #(deploy! env %) ["order" "hostile"])
     (let [hostile "<img src=x onerror=alert(3)>"
           run (start! env "hostile" :business-key hostile
                       :variables {"who" {"type" "string" "value" hostile}
                                   "<b>n</b>" {"type" "json" "value" "{\"a\":\"</script>\"}"}
                                   "report" {"type" "file" "filename" "a\"<b>.csv" "mime" "text/csv"
                                             "value" (.encodeToString (Base64/getEncoder)
                                                                      (.getBytes ^String file-text "UTF-8"))}})
           other (start! env "order" :business-key "order-100")
           path (str "/runs/" run)]
       (command env {"command" "incident/create" "run-id" run "incident-type" "custom"
                     "message" "<script>alert(4)</script>"})
       (testing "no screen lets a name or value become markup"
         (doseq [p (concat ["/" "/runs" "/definitions"]
                           (for [t ["steps" "variables" "tasks" "jobs" "incidents" "events"]]
                             (str path "?tab=" t)))]
           (let [html (body env p)]
             (is (not (markup html)) p))))
       (testing "list"
         (is (str/includes? (body env "/runs") "order-100"))
         (is (not (str/includes? (body env "/runs?q=order-1") "onerror")))
         (is (str/includes? (body env "/runs?definition-key=order&status=open") "order-100"))
         (is (str/includes? (body env "/runs?status=completed") "No runs match."))
         (is (str/includes? (body env (str "/runs?definition-key=hostile&variable=who&value=" (encode hostile)))
                            "&lt;img"))
         (is (str/includes? (body env "/runs?variable=who&value=x") "role=\"alert\""))
         (is (str/includes? (body env "/runs?from=2000-01-01&to=2000-01-02") "No runs match.")))
       (testing "a run id in the search goes to the run"
         (let [{:keys [status headers]} (page env (str "/runs?q=" other))]
           (is (= [303 (str "/runs/" other)] [status (get headers "Location")]))))
       (testing "detail"
         (let [html (body env path)]
           (is (str/includes? html "d-overlay d-bad"))
           (is (str/includes? html "d-count")))
         (is (str/includes? (body env (str path "?tab=incidents")) "&lt;script&gt;alert(4)"))
         (is (str/includes? (body env (str path "?tab=events")) "run/"))
         (is (= 404 (:status (page env (str "/runs/" (random-uuid)))))))
       (testing "error messages and stack traces are text"
         (let [run (start! env "order" :variables {"approve" {"type" "boolean" "value" true}})
               first-row (fn [uri k] (get (first (rows env uri (str "run-id=" run))) k))
               _ (command env {"command" "task/complete" "task-id" (first-row "/api/tasks" "task-id")})
               job (first-row "/api/external-tasks" "job-id")]
           (command env {"command" "external-task/lock" "external-task-id" job "worker-id" "w"
                         "lock-ms" 60000})
           (command env {"command" "external-task/fail" "external-task-id" job "worker-id" "w"
                         "message" hostile "retries" 1
                         "details" "boom\n</pre><script>alert(5)</script>"})
           (let [html (body env (str "/runs/" run "?tab=jobs&job=" job))]
             (is (str/includes? html "&lt;img src=x"))
             (is (str/includes? html "&lt;/pre&gt;&lt;script&gt;alert(5)"))
             (is (not (markup html))))))
       (testing "file download keeps the core's headers"
         (let [link (second (re-find #"href=\"(/files/[0-9a-f-]+)\"" (body env (str path "?tab=variables"))))
               {:keys [status headers] :as resp} (page env link)]
           (is (= 200 status))
           (is (= file-text (slurp (:body resp))))
           (is (str/starts-with? (get headers "Content-Disposition") "attachment"))
           (is (= "nosniff" (get headers "X-Content-Type-Options")))
           (is (str/includes? (get headers "Content-Security-Policy") "sandbox"))
           (reset! (:as env) "nobody")
           (is (contains? #{403 404} (:status (page env link))))
           (is (= 404 (:status (page env path))))
           (reset! (:as env) "admin")))
       (testing "home"
         (let [html (body env "/")]
           (is (str/includes? html "Find runs"))
           (is (str/includes? html "Open runs"))
           (is (str/includes? html "Definitions with problems"))
           (is (str/includes? html "Last 24 hours"))
           (is (str/includes? html "order-100"))))
       (testing "home for someone who may only see the runs of one definition"
         (grant! env "lim" :process-definition "order" #{:read-instance})
         (reset! (:as env) "lim")
         (let [html (body env "/")]
           (is (str/includes? html "Find runs"))
           (is (str/includes? html "order-100"))
           (is (not (str/includes? html "onerror"))))
         (reset! (:as env) "nobody")
         (is (str/includes? (body env "/") "nothing here you can see yet")))))))

(defn- poll-url
  [html]
  (some-> (second (re-find #"<div[^>]*\shx-get=\"([^\"]+)\"" html))
          (str/replace "&amp;" "&")))

(deftest polling
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order" :variables {"approve" {"type" "boolean" "value" false}})
           path (str "/runs/" run)
           poll (fn [url] (page env url "hx-request" "true" "wf-poll" "true"))
           url (poll-url (body env path))]
       (is (str/includes? url "h="))
       (is (= 204 (:status (poll url))))
       (testing "a change sends the region only"
         (command env {"command" "variables/set" "run-id" run
                       "variables" {"note" {"type" "string" "value" "hello"}}})
         (command env {"command" "incident/create" "run-id" run "incident-type" "custom" "message" "m"})
         (let [{:keys [status body]} (poll url)]
           (is (= 200 status))
           (is (str/starts-with? body "<div"))
           (is (str/includes? body "data-announce=\"Run updated\""))
           (is (= 204 (:status (poll (poll-url body)))))))
       (testing "a finished run stops polling"
         (let [task (get (first (rows env "/api/tasks" (str "run-id=" run))) "task-id")]
           (command env {"command" "task/complete" "task-id" task})
           (let [{:keys [body]} (poll url)]
             (is (str/includes? body "completed"))
             (is (nil? (poll-url body))))
           (is (nil? (poll-url (body env path))))))
       (testing "home polls"
         (is (some? (poll-url (body env "/")))))))))
