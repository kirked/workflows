;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.native-ui-test
  "The native routes the web UI adds: the caller, diagrams, run search, incident groups, trends
   and the migration preview, on each database, with and without restrictions."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.auth.core :as auth]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)
           (java.net URLEncoder)
           (java.time Instant)
           (java.time.temporal ChronoUnit)))

(def ^:private bpmn-ns
  (str "xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:bpmndi=\"http://www.omg.org/spec/BPMN/20100524/DI\""
       " xmlns:dc=\"http://www.omg.org/spec/DD/20100524/DC\""
       " xmlns:di=\"http://www.omg.org/spec/DD/20100524/DI\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\""))

(defn- model
  "A process of one user task `task`, with diagram interchange."
  [key task]
  (str "<definitions " bpmn-ns ">"
       "<process id=\"" key "\" name=\"N " key "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
       "<startEvent id=\"s\"/><userTask id=\"" task "\"/><endEvent id=\"e\"/>"
       "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"" task "\"/>"
       "<sequenceFlow id=\"f2\" sourceRef=\"" task "\" targetRef=\"e\"/></process>"
       "<bpmndi:BPMNDiagram><bpmndi:BPMNPlane bpmnElement=\"" key "\">"
       "<bpmndi:BPMNShape bpmnElement=\"" task "\"><dc:Bounds x=\"10\" y=\"20\" width=\"100\" height=\"80\"/>"
       "</bpmndi:BPMNShape>"
       "<bpmndi:BPMNEdge bpmnElement=\"f1\"><di:waypoint x=\"1\" y=\"2\"/><di:waypoint x=\"10\" y=\"2\"/>"
       "</bpmndi:BPMNEdge></bpmndi:BPMNPlane></bpmndi:BPMNDiagram></definitions>"))

(defn- call
  [handler user method uri {:keys [query body content-type]}]
  (let [text (if (or (nil? body) (string? body)) body (json/write-json-str body))
        resp (handler {:request-method method :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80 :remote-addr "10.0.0.1"
                       :headers (cond-> {}
                                  user (assoc "x-proof" "s3cret" "x-user" user)
                                  (= "admin" user) (assoc "x-groups" "wf-admin")
                                  text (assoc "content-type" (or content-type "application/json")))
                       :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
        out (some-> (:body resp) (as-> b (if (string? b) b (slurp b))))]
    [(:status resp)
     (if (some-> (get-in resp [:headers "Content-Type"]) (str/starts-with? "application/json"))
       (json/read-json out)
       out)]))

(defn- query-string
  [params]
  (str/join "&" (for [[k v] params
                      x (if (vector? v) v [v])]
                  (str k "=" (URLEncoder/encode (str x) "UTF-8")))))

(defn- ok
  [[status body]]
  (is (= 200 status) (pr-str body))
  body)

(defn- fetch
  ([env path] (fetch env path {}))
  ([{:keys [handler user]} path params]
   (call handler user :get (str "/api" path) {:query (not-empty (query-string params))})))

(defn- command
  [{:keys [handler]} c]
  (ok (call handler nil :post "/api/commands" {:body c})))

(defn- deploy!
  "Deploys one model and returns the definition id."
  [{:keys [handler]} key task]
  (let [b "xxBOUNDARYxx"
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" key "\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"" key ".bpmn\"; filename=\"" key ".bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" (model key task) "\r\n--" b "--\r\n")
        dep (ok (call handler nil :post "/api/deployments"
                      {:body body :content-type (str "multipart/form-data; boundary=" b)}))
        id (get-in dep ["deployment" "deployment-id"])]
    (-> (fetch {:handler handler} "/definitions" {"deployment-id" id})
        ok
        (get-in ["items" 0 "definition-id"]))))

(defn- start!
  [env key & {:keys [version] :as opts}]
  (let [definition (cond-> {"key" key} version (assoc "version" version))]
    (get-in (command env (merge {"command" "run/start" "definition" definition}
                                (update-keys (dissoc opts :version) name)))
            ["run" "run-id"])))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin))
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)})
              idn (identity/service {:ds ds :kind kind})
              deps {:compat? false :deploy (deploy/service {:ds ds :kind kind :command command})
                    :identity idn}
              accounts (into {} (for [[k g] {:verify-password identity/verify-password
                                             :user-groups identity/user-groups
                                             :user-exists? identity/user-exists?
                                             :user-revision identity/user-revision}]
                                  [k (partial g idn)]))]
          (identity/seed! idn)
          (f {:handler (routes/handler deps)
              :secured (routes/handler
                        (assoc deps :auth (auth/authenticator
                                           {:auth/mode :upstream
                                            :auth/upstream {:user-header "X-User" :groups-header "X-Groups"
                                                            :shared-secret-header "X-Proof"
                                                            :shared-secret "s3cret"
                                                            :group-map {"wf-admin" "wf-admin"}}}
                                           accounts)))
              :identity idn})))
      (finally (stop)))))

(defn- each-kind
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind f))))

(defn- limited
  "The environment of a user who may see only definitions with `key`."
  [{:keys [secured identity]} key]
  (identity/create-rule! identity {:type :grant :user-id "lim" :resource-id key
                                   :resource-type (identity/resource-types :process-definition)
                                   :permissions #{:read :read-instance :read-history}})
  {:handler secured :user "lim"})

(defn- items
  [env path params]
  (get (ok (fetch env path params)) "items"))

(deftest caller-diagram-and-xml
  (each-kind
   (fn [env]
     (let [a (deploy! env "diaA" "work")
           b (deploy! env "diaB" "work")
           lim (limited env "diaA")]
       (testing "me"
         (is (false? (get (ok (fetch env "/me")) "authorization?")))
         (let [me (ok (fetch lim "/me"))]
           (is (= "lim" (get me "user-id")))
           (is (true? (get me "authorization?")))
           (is (seq (get me "rules")))))
       (testing "diagram"
         (let [els (get (ok (fetch env (str "/definitions/" a "/diagram"))) "elements")
               by-id (into {} (map (juxt #(get % "id") identity)) els)]
           (is (= ["f1" "work"] (mapv #(get % "id") els)))
           (is (= {"x" 10.0 "y" 20.0 "width" 100.0 "height" 80.0}
                  (update-vals (get-in by-id ["work" "bounds"]) double)))
           (is (= "user-task" (get-in by-id ["work" "type"])))
           (is (= "sequence-flow" (get-in by-id ["f1" "type"])))
           (is (= 2 (count (get-in by-id ["f1" "waypoints"]))))))
       (testing "xml"
         (is (str/includes? (ok (fetch env (str "/definitions/" a "/xml"))) "id=\"diaA\"")))
       (testing "elements"
         (let [{els "elements" flows "flows"} (ok (fetch env (str "/definitions/" a "/elements")))]
           (is (= [["e" "end-event"] ["s" "start-event"] ["work" "user-task"]]
                  (mapv (juxt #(get % "id") #(get % "type")) els)))
           (is (= [["f1" "s" "work"] ["f2" "work" "e"]]
                  (mapv (juxt #(get % "id") #(get % "source") #(get % "target")) flows)))))
       (testing "restricted"
         (doseq [path ["/diagram" "/xml" "/elements"]]
           (is (= 200 (first (fetch lim (str "/definitions/" a path)))))
           (is (= 404 (first (fetch lim (str "/definitions/" b path)))))
           (is (= 404 (first (fetch env (str "/definitions/" (random-uuid) path)))))))))))

(deftest run-search-and-statistics
  (each-kind
   (fn [env]
     (let [a (deploy! env "findA" "work")
           _ (deploy! env "findB" "work")
           vars (fn [m] (update-vals m (fn [v]
                                         {"type" (cond (string? v) "string" (boolean? v) "boolean" :else "long")
                                          "value" v})))
           r1 (start! env "findA" :business-key "order-100" :variables (vars {"c" "acme" "n" 5 "p" true}))
           r2 (start! env "findA" :business-key "order-200" :variables (vars {"c" "other" "n" 7}))
           _ (start! env "findB" :business-key "x" :variables (vars {"c" "acme"}))
           found (fn [env params] (set (map #(get % "run-id") (items env "/runs" params))))
           search (fn [& vs] (found env {"definition-key" "findA" "variable" (vec vs)}))]
       (is (= #{r1} (search "c:eq:acme")))
       (is (= #{r2} (search "c:like:oth%")))
       (is (= #{r1} (search "n:eq:5")))
       (is (= #{r1} (search "p:eq:true")))
       (is (= #{} (search "c:eq:acme" "n:eq:7")))
       (is (= #{r2} (found env {"definition-id" a "variable" "c:eq:other"})))
       (is (= #{r1 r2} (found env {"business-key-like" "order-%"})))
       (is (= 400 (first (fetch env "/runs" {"variable" "c:eq:acme"}))))
       (is (= 400 (first (fetch env "/runs" {"definition-key" "findA" "variable" "c=acme"}))))
       (testing "restricted"
         (let [lim (limited env "findB")]
           (is (= #{} (found lim {"definition-key" "findA" "variable" "c:eq:acme"})))))
       (testing "suspended runs"
         (command env {"command" "run/suspend" "run-id" r2})
         (let [s (some #(when (= "findA" (get % "key")) %)
                       (items env "/reports/definition-statistics" {}))]
           (is (= [2 1] [(get s "instances") (get s "suspended")]))))))))

(deftest definition-search-and-step-statistics
  (each-kind
   (fn [env]
     (let [_ (deploy! env "browseA" "work")
           a2 (deploy! env "browseA" "work2")
           b (deploy! env "browseB" "work")
           ids (fn [env params] (set (map #(get % "definition-id") (items env "/definitions" params))))]
       (testing "latest versions"
         (is (= 3 (count (ids env {}))))
         (is (= #{a2 b} (ids env {"latest" true}))))
       (testing "key search ignores case"
         (is (= #{b} (ids env {"model-key-like" "%WSEB%"})))
         (is (= #{} (ids env {"model-key-like" "%nope%"}))))
       (testing "step statistics"
         (let [run (start! env "browseA")
               _ (start! env "browseA")
               _ (command env {"command" "incident/create" "run-id" run "incident-type" "custom"
                               "message" "m"})
               stats (fn [env] (map (juxt #(get % "process-step-id") #(get % "instances")
                                          #(get % "incidents"))
                                    (items env "/reports/step-statistics" {"definition-id" a2})))]
           (is (= [["work2" 2 1]] (stats env)))
           (is (empty? (ids (limited env "browseB") {"model-key-like" "browseA"})))))))))

(deftest incident-groups-and-trends
  (each-kind
   (fn [env]
     (let [a (deploy! env "incA" "work")
           _ (deploy! env "incB" "work")
           raise! (fn [run message]
                    (command env {"command" "incident/create" "run-id" run "incident-type" "custom"
                                  "message" message}))
           [r1 r2 r3] (repeatedly 3 #(start! env "incA"))
           other (start! env "incB")
           _ (do (raise! r1 "boom") (raise! r2 "boom") (raise! r3 "bang") (raise! other "boom"))
           groups (items env "/reports/incident-groups" {})
           top (first groups)]
       (testing "groups"
         (is (= [2 1 1] (mapv #(get % "count") groups)))
         (is (= ["incA" 1 "custom" "boom"]
                (map top ["definition-key" "version" "type" "message"])))
         (is (not (.isAfter (Instant/parse (top "first-seen")) (Instant/parse (top "last-seen"))))))
       (testing "the four fields select the incidents of a group"
         (let [filters (cond-> {"definition-id" (top "definition-id") "type" (top "type")
                                "message" (top "message")}
                         (top "process-step-id") (assoc "process-step-id" (top "process-step-id"))
                         (not (top "process-step-id")) (assoc "no-process-step" true))]
           (is (= 2 (count (items env "/incidents" filters))))))
       (testing "paging"
         (let [page (ok (fetch env "/reports/incident-groups" {"limit" 2}))
               more (ok (fetch env "/reports/incident-groups" {"limit" 2 "after" (get page "next")}))]
           (is (= 2 (count (get page "items"))))
           (is (= 1 (count (get more "items"))))
           (is (nil? (get more "next"))))
         (is (= 400 (first (fetch env "/reports/incident-groups" {"limit" 0})))))
       (let [task (get (first (items env "/tasks" {"run-id" r1})) "task-id")
             _ (command env {"command" "task/complete" "task-id" task})
             total (fn [rows k] (reduce + (map #(get % k) rows)))]
         (testing "trends"
           (doseq [[unit n] [["hour" [24 25]] ["day" [30 31]]]]
             (let [rows (items env "/reports/trends" {"unit" unit})]
               (is (some #{(count rows)} n))
               (is (= 1 (total rows "completed")))
               (is (= 4 (total rows "incidents")))))
           (let [past (str (.minus (Instant/now) 3 ChronoUnit/DAYS))
                 rows (items env "/reports/trends" {"unit" "day" "from" past "to" past})]
             (is (= 0 (total rows "completed"))))
           (is (= 400 (first (fetch env "/reports/trends" {"unit" "week"}))))
           (is (= 400 (first (fetch env "/reports/trends" {"unit" "hour" "from" "2000-01-01T00:00:00Z"})))))
         (testing "restricted"
           (let [lim (limited env "incB")]
             (is (= [["incB" 1]] (map (juxt #(get % "definition-key") #(get % "count"))
                                      (items lim "/reports/incident-groups" {}))))
             (let [rows (items lim "/reports/trends" {"unit" "day"})]
               (is (= [0 1] [(total rows "completed") (total rows "incidents")]))))))
       (is (some? a))))))

(deftest failed-job-execution
  (each-kind
   (fn [{:keys [handler]
         :as env}]
     (let [xml (slurp "test/ui/models/broken.bpmn")
           b "xxBOUNDARYxx"
           body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\nbroken\r\n"
                     "--" b "\r\nContent-Disposition: form-data; name=\"f\"; filename=\"broken.bpmn\"\r\n"
                     "Content-Type: application/octet-stream\r\n\r\n" xml "\r\n--" b "--\r\n")
           _ (ok (call handler nil :post "/api/deployments"
                       {:body body :content-type (str "multipart/form-data; boundary=" b)}))
           _ (start! env "broken")
           job (get (first (items env "/jobs" {})) "job-id")
           [status answer] (call handler nil :post "/api/commands"
                                 {:body {"command" "job/execute" "job-id" job}})]
       (testing "the failure is the answer, not an internal error, and is recorded"
         (is (= [409 "job/failed"] [status (get answer "error")]) (pr-str answer))
         (is (seq (get answer "message")))
         (is (= 1 (count (items env "/incidents" {"job-id" job}))))
         (is (= (get answer "message")
                (get (ok (fetch env (str "/jobs/" job))) "error-message"))))))))

(deftest migration-preview
  (each-kind
   (fn [env]
     (let [v1 (deploy! env "migA" "work")
           v2 (deploy! env "migA" "work2")
           foreign (deploy! env "migB" "work")
           _ (deploy! env "migA" "work")
           run (start! env "migA" :version 1)
           v3 (get (first (items env "/definitions" {"model-key" "migA" "version" 3})) "definition-id")
           alien (start! env "migB")
           preview (fn [env params]
                     (fetch env "/reports/migration-plan" params))
           base (fn [target] {"source-definition-id" v1 "target-definition-id" target
                              "run-ids" (str run "," alien)})
           failures (fn [body] (into {} (map (juxt #(get % "run-id") #(get % "failures"))) (get body "runs")))]
       (testing "a plan that works"
         (let [body (ok (preview env (base v3)))]
           (is (= [{"source" "work" "target" "work"}] (get body "instructions")))
           (is (= [] (get body "instruction-findings")))
           (is (= [] (get (failures body) run)))
           (is (= ["no open run of the source definition"] (get (failures body) alien)))))
       (testing "no instruction for where the run is"
         (let [body (ok (preview env (base v2)))]
           (is (= [] (get body "instructions")))
           (is (str/includes? (first (get (failures body) run)) "no migration instruction"))))
       (testing "a given plan"
         (let [body (ok (preview env (assoc (base v2) "instruction" "work:work2")))]
           (is (= [] (get (failures body) run))))
         (let [body (ok (preview env (assoc (base v2) "instruction" "work:nope")))]
           (is (seq (get body "instruction-findings")))
           (is (seq (get (failures body) run))))
         (is (= 400 (first (preview env (assoc (base v2) "instruction" "work"))))))
       (testing "nothing changed"
         (is (= v1 (get (ok (fetch env (str "/runs/" run))) "definition-id"))))
       (testing "restricted"
         (let [lim (limited env "migB")]
           (is (= 404 (first (preview lim (base v3)))))
           (is (= 200 (first (preview lim {"source-definition-id" foreign
                                           "target-definition-id" foreign}))))))))))
