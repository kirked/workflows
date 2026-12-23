;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.reports-test
  "The run report pages against the real core, on each database."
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
            [wf.service.report :as report]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db]
            [wf.ui.api :as api]
            [wf.ui.handler :as handler]
            [wf.ui.support :as s :refer [send!]]
            [wf.ui.views.reports :as reports])
  (:import (java.io ByteArrayInputStream)
           (java.time Clock)))

(defn- core-request
  [core request]
  (let [resp (core (merge {:scheme :http :server-name "localhost" :server-port 80
                           :remote-addr "10.0.0.1"}
                          request))
        out (some-> (:body resp) (as-> b (if (string? b) b (slurp b))))]
    (is (= 200 (:status resp)) out)
    (json/read-json out)))

(defn- post
  [{:keys [core]} uri content-type ^String body]
  (core-request core {:request-method :post :uri uri
                      :headers {"content-type" content-type "accept" "application/json"}
                      :body (ByteArrayInputStream. (.getBytes body "UTF-8"))}))

(defn- fetch
  "A core answer, unrestricted."
  [{:keys [core]} uri query]
  (core-request core {:request-method :get :uri uri :query-string query
                      :headers {"accept" "application/json"}}))

(defn- command
  [env c]
  (post env "/api/commands" "application/json" (json/write-json-str c)))

(defn- deploy!
  "Deploys test/ui/models/<model>, a .bpmn file unless it says otherwise."
  [env model]
  (let [file (if (str/includes? model ".") model (str model ".bpmn"))
        b "xxBOUNDARYxx"
        xml (slurp (io/file "test/ui/models" file))
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" model "\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"f\"; filename=\"" file "\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" xml "\r\n--" b "--\r\n")]
    (post env "/api/deployments" (str "multipart/form-data; boundary=" b) body)))

(defn- start!
  [env key variables]
  (get-in (command env {"command" "run/start" "definition" {"key" key} "variables" variables})
          ["run" "run-id"]))

(defn- complete-task!
  [env run]
  (let [task (-> (fetch env "/api/tasks" (str "open=true&run-id=" run)) (get-in ["items" 0 "task-id"]))]
    (command env {"command" "task/complete" "task-id" task})))

(defn- with-env
  "f gets {:core :b :as (atom user) :calls (atom paths) :identity}. Users other than admin are
   restricted."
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

(defn- markup
  "Inline script or style, or injected tags, outside quoted attribute values."
  [html]
  (re-find #"<script(?![^>]*\bsrc)|<img src|<style|<[^>]*\s(style|on[a-z]+)="
           (str/replace html #"=\"[^\"]*\"" "=\"\"")))

(defn- unescape
  [s]
  (str/replace s "&amp;" "&"))

(defn- table
  "The rows of the table with this caption, as {column cell-html}."
  [html caption]
  (when-let [[_ t] (re-find (re-pattern (str "(?s)<caption[^>]*>" caption "</caption>(.*?)</table>"))
                            html)]
    (for [[_ row] (re-seq #"(?s)<tr[^>]*>(.*?)</tr>" t)
          :when (str/includes? row "data-label")]
      (into {}
            (map (fn [[_ k v]] [k v]))
            (re-seq #"(?s)<td[^>]*data-label=\"([^\"]*)\"[^>]*><div>(.*?)</div></td>" row)))))

(defn- text
  [cell]
  (str/replace (or cell "") #"<[^>]*>" ""))

(defn- exact-ms
  [cell]
  (some-> (re-find #"title=\"(\d+) ms\"" (or cell "")) second parse-long))

(defn- definition-ids
  ([env] (definition-ids env "process"))
  ([env kind]
   (into {}
         (map (juxt #(get % "model-key") #(get % "definition-id")))
         (get (fetch env "/api/definitions" (str "latest=true&kind=" kind)) "items"))))

(defn- finished-and-open!
  "Two completed runs and one that stays at the charge and pack steps."
  [env]
  (deploy! env "order")
  (let [no {"approve" {"type" "boolean" "value" false}}]
    (dotimes [_ 2]
      (complete-task! env (start! env "order" no))))
  (let [open (start! env "order" {"approve" {"type" "boolean" "value" true}})]
    (complete-task! env open)
    open))

(deftest durations-in-words
  (is (= [nil "0 ms" "999 ms" "1.0 s" "59.9 s" "1 min 0 s" "59 min 59 s" "1 h 0 min" "1 d 1 h"]
         (map reports/duration [nil 0 999 1000 59999 60000 3599999 3600000 90000000]))))

(deftest durations-match-the-api
  (each-kind
   (fn [env]
     (finished-and-open! env)
     (deploy! env "external")
     (let [id (get (definition-ids env) "order")
           api (fetch env "/api/reports/run-percentiles" "range=7d")
           html (body env "/reports")]
       (testing "versions"
         (is (= (for [i (get api "items")]
                  [(get i "name") (str (get i "version")) (str (get i "count"))
                   (get i "p50") (get i "p90") (get i "p95")])
                (for [r (table html "Run durations by version")]
                  [(text (r "Definition")) (text (r "Version")) (text (r "Runs"))
                   (exact-ms (r "p50")) (exact-ms (r "p90")) (exact-ms (r "p95"))])))
         (is (= 2 (get-in api ["items" 0 "count"])))
         (is (str/includes? html "class=\"spread\"")))
       (testing "trend has a text equivalent"
         (is (= (for [p (get api "trend")]
                  [(subs (get p "time") 0 10) (str (get p "count")) (get p "p50")])
                (for [r (table html "Run durations by day")]
                  [(text (r "Day")) (text (r "Runs")) (exact-ms (r "p50"))])))
         (is (str/includes? html "class=\"chart lines\"")))
       (testing "steps of the chosen definition"
         (let [url (str "/reports?definition-key=order&definition-id=" id "&range=24h")
               steps (get (fetch env "/api/reports/step-percentiles"
                                 (str "range=24h&definition-id=" id))
                          "items")
               html (body env url)]
           (is (seq steps))
           (is (some #{"Review the order"} (map (comp text #(% "Step")) (table html "Step durations"))))
           (is (= (for [i steps] [(str (get i "count")) (get i "p50") (get i "p95")])
                  (for [r (table html "Step durations")]
                    [(text (r "Completed")) (exact-ms (r "p50")) (exact-ms (r "p95"))])))))
       (testing "the URL holds the filters and the page shows them"
         (let [html (body env "/reports?definition-key=order&range=30d")]
           (is (str/includes? html "<option selected value=\"order\">"))
           (is (str/includes? html "<option selected value=\"30d\">"))
           (is (str/includes? (unescape html) "/reports/backlog?definition-key=order"))
           (is (str/includes? (unescape html) "/reports/heatmap?definition-key=order&range=30d"))))
       (testing "a definition without finished runs"
         (let [html (body env "/reports?definition-key=external")]
           (is (str/includes? html "No completed run you can see in this range."))
           (is (not (str/includes? html "class=\"chart lines\"")))))
       (testing "bad values do not widen or break the report"
         (is (str/includes? (body env "/reports?range=1y")
                            "<option selected value=\"7d\">"))
         (doseq [bad ["nope" (str (random-uuid))]]
           (reset! (:calls env) [])
           (is (str/includes? (body env (str "/reports?definition-id=" bad))
                              "No such process definition"))
           (is (not-any? #(str/starts-with? % "/api/reports") @(:calls env)))))))))

(deftest backlog-figures-and-lists
  (each-kind
   (fn [env]
     (let [open (finished-and-open! env)
           _ (do (deploy! env "external") (start! env "external" {}))
           api (get (fetch env "/api/reports/backlog" nil) "items")
           html (body env "/reports/backlog")
           captions {"run" "Runs" "task" "Human tasks" "job" "Jobs" "external-task" "External tasks"}]
       (testing "figures"
         (doseq [[kind caption] captions]
           (is (= (for [i api :when (= kind (get i "kind"))] (str (get i "total")))
                  (for [r (table html caption)] (text (r "Total"))))
               kind)
           (is (str/includes? html (str caption " (" (reduce + 0 (for [i api :when (= kind (get i "kind"))]
                                                                   (get i "total")))
                                        " open)")))))
       (testing "multi-instance and step names"
         (is (str/includes? html "Pack the parcel"))
         (is (str/includes? html "Charge the card")))
       (testing "every figure that links leads to a list of that many"
         (let [links (for [[_ href n] (re-seq #"<a aria-label=\"[^\"]*\" href=\"([^\"]+)\" id=\"backlog-[^\"]+\">(\d+)</a>"
                                              html)]
                       [(unescape href) (parse-long n)])
               rows-of {"/runs" "Runs" "/external-tasks" "External tasks" "/jobs" "Jobs"}]
           (is (seq links))
           (doseq [[href n] links]
             (let [[path] (str/split href #"\?")
                   list-html (body env href)]
               (is (contains? rows-of path))
               (is (= n (count (re-seq #"<tr[^>]*>(?=<td)" list-html))) href)
               (when (re-find #"-at-(from|to)=" href)
                 (is (str/includes? list-html (if (= "/runs" path) "Started from" "Created from"))
                     href))))))
       (testing "tasks have no list"
         (is (not (str/includes? html "backlog-task-"))))
       (testing "the list honours the boundaries"
         (is (str/includes? (body env "/runs?started-at-to=2000-01-01T00:00:00Z") "No runs match."))
         (is (not (str/includes? (body env "/external-tasks?created-at-to=2000-01-01T00:00:00Z")
                                 "Charge the card"))))
       (testing "polling"
         (let [url (some-> (re-find #"<div[^>]*\shx-get=\"([^\"]+)\"" html) second unescape)
               poll #(page env % "hx-request" "true" "wf-poll" "true")]
           (is (str/includes? html "every 30s"))
           (is (= 204 (:status (poll url))))
           (command env {"command" "run/cancel" "run-id" open})
           (let [{:keys [status body]} (poll url)]
             (is (= 200 status))
             (is (str/starts-with? body "<div"))
             (is (str/includes? body "data-announce=\"Backlog updated\"")))))))))

(deftest heatmap-over-the-diagram
  (each-kind
   (fn [env]
     (finished-and-open! env)
     (deploy! env "nolayout")
     (start! env "nolayout" {})
     (let [ids (definition-ids env)
           api (get (fetch env "/api/reports/step-heat" (str "definition-id=" (ids "order"))) "items")
           by-step #(into {} (map (juxt (fn [r] (get r "process-step-id")) %)) api)
           html (body env "/reports/heatmap?definition-key=order")]
       (testing "overlay"
         (is (str/includes? html "<svg"))
         (is (str/includes? html "class=\"d-heat\""))
         (is (str/includes? html (str "<title>Review the order: visits "
                                      ((by-step #(get % "visits")) "review")))))
       (testing "table"
         (is (= (sort (for [r api] [(str (get r "visits")) (str (get r "open"))
                                    (str (get r "incidents")) (get r "median")]))
                (sort (for [r (table html "Step figures")]
                        [(text (r "Visits")) (text (r "Open now")) (text (r "Incidents"))
                         (exact-ms (r "Median time"))])))))
       (testing "measure"
         (let [html (body env "/reports/heatmap?definition-key=order&measure=open")]
           (is (str/includes? html "<title>Charge the card: open now 1</title>"))
           (is (not (str/includes? html "<title>Review the order")))))
       (testing "without layout the table stands alone"
         (let [html (body env "/reports/heatmap?definition-key=nolayout")]
           (is (str/includes? html "no diagram layout"))
           (is (not (str/includes? html "<svg")))
           (is (seq (table html "Step figures")))))
       (testing "no definition chosen"
         (is (str/includes? (body env "/reports/heatmap") "Choose a definition")))))))

(defn- evaluate!
  [env key type x]
  (command env {"command" "decision/evaluate" "definition" {"key" key}
                "variables" {"x" {"type" type "value" x}}}))

(defn- poll-url
  [html]
  (some-> (re-find #"<div[^>]*\shx-get=\"([^\"]+)\"" html) second unescape))

(defn- poll
  [env url]
  (page env url "hx-request" "true" "wf-poll" "true"))

(defn- rows-as
  [html caption & columns]
  (for [r (table html caption)]
    (mapv (comp text r) columns)))

(deftest decisions-match-the-api
  (each-kind
   (fn [env]
     (deploy! env "decisions.dmn")
     (doseq [x [5 5 20 200]]
       (evaluate! env "grade" "integer" x))
     (let [id (get (definition-ids env "decision") "grade")
           url (str "/reports/decisions?definition-key=grade&definition-id=" id)
           api (fetch env "/api/reports/decision-outcomes" (str "definition-id=" id))
           html (body env "/reports/decisions?definition-key=grade")]
       (testing "days, rules and values"
         (is (= [["low" "3"] ["high" "2"]] (rows-as html "Hits per rule" "Rule" "Hits")))
         (is (= (for [d (get api "days")] [(subs (get d "time") 0 10) (str (get d "count"))])
                (rows-as html "Evaluations by day" "Day" "Evaluations")))
         (is (= (for [v (get-in api ["outputs" 0 "values"])] [(get v "type") (str (get v "count"))])
                (rows-as html "Values of Band &lt;b&gt;" "Type" "Count")))
         (is (str/includes? html "class=\"chart good\""))
         (is (not (str/includes? html "Other values")))
         (is (not (str/includes? html "Truncated"))))
       (testing "names and values are text"
         (is (not (markup html)))
         (is (str/includes? html "&lt;img src=x&gt;")))
       (testing "truncated"
         (with-redefs [report/max-evaluations 2]
           (is (str/includes? (body env url) "cover the newest 2 of 4 evaluations"))))
       (testing "the tabs keep the range only"
         (let [html (unescape (body env (str url "&range=30d")))]
           (is (str/includes? html "href=\"/reports/engine?range=30d\""))
           (is (str/includes? html "<option selected value=\"grade\">"))))
       (testing "nothing chosen, and a process id"
         (deploy! env "order")
         (is (str/includes? (body env "/reports/decisions") "Choose a decision"))
         (reset! (:calls env) [])
         (is (str/includes? (body env (str "/reports/decisions?definition-id="
                                           (get (definition-ids env) "order")))
                            "No such decision definition"))
         (is (not-any? #(str/starts-with? % "/api/reports") @(:calls env))))
       (testing "past figures need history read"
         (grant! env "lim" :decision-definition "grade" #{:read})
         (grant! env "hist" :decision-definition "grade" #{:read :read-history})
         (reset! (:as env) "lim")
         (is (str/includes? (body env url) "No evaluation you can see"))
         (is (str/includes? (body env url) ">Reports</a>"))
         (reset! (:as env) "hist")
         (is (seq (table (body env url) "Hits per rule")))
         (reset! (:as env) "nobody")
         (reset! (:calls env) [])
         (is (str/includes? (body env url) "No such decision definition"))
         (is (not-any? #(str/starts-with? % "/api/reports") @(:calls env))))))))

(deftest literal-outputs-and-other-values
  (each-kind
   (fn [env]
     (deploy! env "decisions.dmn")
     (evaluate! env "echo" "string" "often")
     (evaluate! env "echo" "string" "often")
     (dotimes [i (+ report/max-output-values 2)]
       (evaluate! env "echo" "integer" i))
     (let [html (body env "/reports/decisions?definition-key=echo")
           rows (rows-as html "Values of echoed" "Value" "Type" "Count")]
       (is (= report/max-output-values (count rows)))
       (is (= ["often" "string" "2"] (first rows)))
       (is (str/includes? html "Other values: 3."))
       (is (str/includes? html "a literal expression has none"))))))

(deftest engine-figures-and-batches
  (each-kind
   (fn [env]
     (deploy! env "external")
     (start! env "external" {})
     (start! env "external" {})
     (let [claim (fn []
                   (get-in (post env "/api/jobs/claim" "application/json"
                                 (json/write-json-str
                                  {"worker-id" "w" "max-tasks" 1
                                   "topics" [{"topic" (get-in (fetch env "/api/external-tasks" nil)
                                                              ["items" 0 "topic"])
                                              "lock-ms" 60000}]}))
                           ["tasks" 0 "job-id"]))
           finish! #(command env {"command" "external-task/complete" "external-task-id" (claim)
                                  "worker-id" "w"})
           _ (finish!)
           left (get-in (fetch env "/api/external-tasks" nil) ["items" 0 "job-id"])
           batch (command env {"command" "batch/create" "kind" "external-task-retries"
                               "ids" [left] "retries" 3})
           html (body env "/reports/engine?range=24h")
           url (poll-url html)]
       (testing "figures"
         (is (= [["1" "0"]] (rows-as html "Jobs by hour" "Completed" "Failed")))
         (is (str/includes? html "Jobs completed <strong>1</strong>"))
         (is (not (str/includes? html "is-p90")))
         (is (= "day" (some-> (re-find #"Jobs by (day|hour)" (body env "/reports/engine")) second))))
       (testing "batch progress"
         (is (= [["set-external-task-retries" "0"]]
                (rows-as html "Running batches" "Type" "Failed")))
         (is (str/includes? html (str "id=\"batch-" (get batch "batch-id")))))
       (testing "polling"
         (is (str/includes? html "every 30s"))
         (is (= 204 (:status (poll env url))))
         (finish!)
         (let [{:keys [status body]} (poll env url)]
           (is (= 200 status))
           (is (str/includes? body "data-announce=\"Engine figures updated\""))
           (is (str/includes? body "Jobs completed <strong>2</strong>"))))
       (testing "past figures need history read, batches their own permission"
         (grant! env "lim" :process-definition "external" #{:read :read-instance})
         (reset! (:as env) "lim")
         (let [html (body env "/reports/engine?range=24h")]
           (is (str/includes? html "No job was completed or failed"))
           (is (str/includes? html "No batches are running."))))))))

(deftest hostile-names-are-text
  (each-kind
   (fn [env]
     (deploy! env "hostile")
     (let [who {"who" {"type" "string" "value" "a"}}]
       (complete-task! env (start! env "hostile" who))
       (start! env "hostile" who))
     (let [id (get (definition-ids env) "hostile")]
       (doseq [p ["/reports" (str "/reports?definition-id=" id)
                  "/reports/backlog" (str "/reports/heatmap?definition-id=" id)
                  "/reports/engine" (str "/reports/engine?range=24h&definition-id=" id)
                  "/reports/decisions?definition-key=%22%3E%3Cimg+src%3Dx%3E"
                  (str "/reports/heatmap?definition-id=" id "&measure=median")
                  "/reports?definition-key=%22%3E%3Cimg+src%3Dx%3E&range=%3Cscript%3E"
                  "/runs?started-at-from=%22%3E%3Cimg+src%3Dx%3E"
                  "/jobs?created-at-from=%22%3E%3Cimg+src%3Dx%3E"]]
         (let [{:keys [body]} (page env p)]
           (is (not (markup body)) p)))))))

(deftest only-what-may-be-read
  (each-kind
   (fn [env]
     (finished-and-open! env)
     (deploy! env "external")
     (start! env "external" {})
     (let [ids (definition-ids env)]
       (grant! env "lim" :process-definition "order" #{:read :read-instance})
       (reset! (:as env) "lim")
       (testing "another definition"
         (doseq [p ["/reports" "/reports/backlog"]]
           (is (not (str/includes? (body env p) "External work")) p))
         (reset! (:calls env) [])
         (let [html (body env (str "/reports/heatmap?definition-id=" (ids "external")))]
           (is (str/includes? html "No such process definition"))
           (is (not (str/includes? html "<svg"))))
         (is (not-any? #(str/starts-with? % "/api/reports") @(:calls env)))
         (is (str/includes? (body env "/reports/heatmap?definition-key=external")
                            "No version of this process definition")))
       (testing "past figures need history read"
         (is (str/includes? (body env "/reports") "No completed run you can see")))
       (testing "nothing granted"
         (reset! (:as env) "nobody")
         (let [html (body env "/reports/backlog")]
           (is (not (str/includes? html "Order fulfilment")))
           (is (str/includes? html "Nothing open that you can see.")))
         (is (not (str/includes? (body env "/reports") "Order fulfilment"))))))))
