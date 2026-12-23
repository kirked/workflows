;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.native-reports-test
  "The report routes, on each database: figures from fixed times, ages and the list filters
   behind them, decision outcomes, job throughput, and what each permission reveals."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.auth.core :as auth]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.service.report :as report]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)
           (java.net URLEncoder)
           (java.time Instant OffsetDateTime ZoneOffset)
           (java.time.temporal ChronoUnit)))

(defn- model
  [key]
  (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
       "<process id=\"" key "\" name=\"N " key "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
       "<startEvent id=\"s\"/><userTask id=\"work\"/><parallelGateway id=\"g\"/>"
       "<serviceTask id=\"later\" camunda:asyncBefore=\"true\" camunda:expression=\"${true}\"/>"
       "<serviceTask id=\"out\" camunda:type=\"external\" camunda:topic=\"t\"/>"
       "<endEvent id=\"e1\"/><endEvent id=\"e2\"/>"
       "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"work\"/>"
       "<sequenceFlow id=\"f2\" sourceRef=\"work\" targetRef=\"g\"/>"
       "<sequenceFlow id=\"f3\" sourceRef=\"g\" targetRef=\"later\"/>"
       "<sequenceFlow id=\"f4\" sourceRef=\"g\" targetRef=\"out\"/>"
       "<sequenceFlow id=\"f5\" sourceRef=\"later\" targetRef=\"e1\"/>"
       "<sequenceFlow id=\"f6\" sourceRef=\"out\" targetRef=\"e2\"/></process></definitions>"))

(defn- call
  [handler user method uri {:keys [query body content-type]}]
  (let [text (if (or (nil? body) (string? body)) body (json/write-json-str body))
        resp (handler {:request-method method :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80 :remote-addr "10.0.0.1"
                       :headers (cond-> {}
                                  user (assoc "x-proof" "s3cret" "x-user" user)
                                  text (assoc "content-type" (or content-type "application/json")))
                       :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
        out (some-> (:body resp) (as-> b (if (string? b) b (slurp b))))]
    [(:status resp) (json/read-json out)]))

(defn- ok
  [[status body]]
  (is (= 200 status) (pr-str body))
  body)

(defn- fetch
  ([env path] (fetch env path {}))
  ([{:keys [handler user]} path params]
   (let [query (for [[k v] params] (str k "=" (URLEncoder/encode (str v) "UTF-8")))]
     (call handler user :get (str "/api" path)
           {:query (not-empty (str/join "&" query))}))))

(defn- items
  [env path params]
  (get (ok (fetch env path params)) "items"))

(defn- command
  [{:keys [handler]} c]
  (ok (call handler nil :post "/api/commands" {:body c})))

(defn- deploy!
  "Deploys one model and returns the definition id."
  [{:keys [handler] :as env} key]
  (let [b "xxBOUNDARYxx"
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" key "\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"" key ".bpmn\"; filename=\"" key ".bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" (model key) "\r\n--" b "--\r\n")
        dep (ok (call handler nil :post "/api/deployments"
                      {:body body :content-type (str "multipart/form-data; boundary=" b)}))]
    (get (first (items env "/definitions" {"deployment-id" (get-in dep ["deployment" "deployment-id"])}))
         "definition-id")))

(defn- start!
  [env key]
  (get-in (command env {"command" "run/start" "definition" {"key" key}}) ["run" "run-id"]))

(defn- complete!
  [env run]
  (command env {"command" "task/complete"
                "task-id" (get (first (items env "/tasks" {"run-id" run})) "task-id")}))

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
          (f {:ds ds
              :kind kind
              :identity idn
              :handler (routes/handler deps)
              :secured (routes/handler
                        (assoc deps :auth (auth/authenticator
                                           {:auth/mode :upstream
                                            :auth/upstream {:user-header "X-User" :groups-header "X-Groups"
                                                            :shared-secret-header "X-Proof"
                                                            :shared-secret "s3cret"
                                                            :group-map {}}}
                                           accounts)))})))
      (finally (stop)))))

(defn- allowed
  "The environment of a new user with `permissions` on the definitions with `key`."
  [{:keys [secured identity]} user key permissions]
  (identity/create-rule! identity {:type :grant :user-id user :resource-id key
                                   :resource-type (identity/resource-types :process-definition)
                                   :permissions permissions})
  {:handler secured :user user})

(defn- ago
  [^long seconds]
  (.atOffset (.minusSeconds (Instant/now) seconds) ZoneOffset/UTC))

(defn- place!
  "Sets the times of a run and of its steps and tasks: started `age` seconds ago, lasting
   `seconds` when closed."
  [{:keys [ds]} run age seconds]
  (let [start (.truncatedTo (ago age) ChronoUnit/SECONDS)
        end (.plusSeconds start seconds)
        id (parse-uuid run)]
    (doseq [sql [["UPDATE wf.runs SET started_at = ? WHERE run_id = ?" start id]
                 ["UPDATE wf.runs SET ended_at = ? WHERE run_id = ? AND NOT open" end id]
                 ["UPDATE wf.steps SET started_at = ? WHERE run_id = ?" start id]
                 ["UPDATE wf.steps SET ended_at = ? WHERE run_id = ? AND NOT open" end id]
                 ["UPDATE wf.tasks SET created_at = ? WHERE run_id = ?" start id]
                 ["UPDATE wf.jobs SET created_at = ? WHERE run_id = ?" start id]]]
      (jdbc/execute! ds sql))))

(defn- figures
  "The report items without what differs from one database to the next."
  [rows]
  (mapv #(dissoc % "definition-id") rows))

(defn- scenario
  "Four completed runs of repA lasting 1 to 4 s, one of repB, and four open runs of repA aged
   30 minutes, 2 hours, 3 days and 10 days."
  [env]
  (let [a (deploy! env "repA")
        b (deploy! env "repB")]
    (doseq [[key seconds] [["repA" 1] ["repA" 2] ["repA" 3] ["repA" 4] ["repB" 10]]]
      (let [run (start! env key)]
        (complete! env run)
        (doseq [j (items env "/jobs" {"run-id" run "kind" "async"})]
          (command env {"command" "job/execute" "job-id" (get j "job-id")}))
        (doseq [j (get (ok (call (:handler env) nil :post "/api/jobs/claim"
                                 {:body {"worker-id" "w" "max-tasks" 10
                                         "topics" [{"topic" "t" "lock-ms" 60000}]}}))
                       "tasks")]
          (command env {"command" "external-task/complete" "external-task-id" (get j "job-id")
                        "worker-id" "w"}))
        (place! env run 3600 seconds)))
    (let [open (vec (for [age [1800 7200 (* 3 86400) (* 10 86400)]]
                      (let [run (start! env "repA")]
                        (place! env run age 0)
                        run)))]
      ;; one open run has passed its task and waits on the job and the external task
      (complete! env (first open))
      (place! env (first open) 1800 2)
      (command env {"command" "incident/create" "run-id" (second open) "incident-type" "custom"
                    "message" "m"})
      {:a a :b b})))

(defn- percentile-figures
  [env a]
  {:runs (figures (items env "/reports/run-percentiles" {}))
   :steps (items env "/reports/step-percentiles" {"definition-id" a})
   :heat (items env "/reports/step-heat" {"definition-id" a})
   :backlog (figures (items env "/reports/backlog" {}))})

(defn- work
  [rows]
  (some #(when (= "work" (get % "process-step-id")) %) rows))

(deftest run-reports
  (let [seen (atom {})]
    (doseq [kind (test-db/kinds)]
      (testing (name kind)
        (with-env kind
          (fn [env]
            (let [{:keys [a]} (scenario env)
                  report (percentile-figures env a)]
              (swap! seen assoc kind report)
              (testing "run percentiles"
                (is (= [["repA" 4 2500 3700 3850] ["repB" 1 10000 10000 10000]]
                       (mapv (apply juxt (map (fn [k] #(get % k))
                                              ["definition-key" "count" "p50" "p90" "p95"]))
                             (:runs report))))
                (let [{:strs [trend from to]} (ok (fetch env "/reports/run-percentiles"
                                                         {"definition-key" "repA" "range" "30d"}))]
                  (is (= 31 (count trend)))
                  (is (= 4 (reduce + (map #(get % "count") trend))))
                  (is (.isBefore (Instant/parse from) (Instant/parse to))))
                (is (= [] (items env "/reports/run-percentiles" {"definition-id" (random-uuid)}))))
              (testing "step percentiles"
                (testing "completed steps of open runs count too"
                  (is (= [5 2000 3600 3800]
                         (mapv (work (:steps report)) ["count" "p50" "p90" "p95"]))))
                (is (= "userTask" (get (work (:steps report)) "step-type"))))
              (testing "step heat"
                (is (= {"process-step-id" "work" "visits" 7 "open" 3 "incidents" 1 "median" 2000}
                       (select-keys (work (:heat report))
                                    ["process-step-id" "visits" "open" "incidents" "median"])))
                (is (= 1 (reduce + (map #(get % "incidents") (:heat report))))))
              (testing "backlog"
                (let [{:strs [boundaries] :as out} (ok (fetch env "/reports/backlog" {"definition-key" "repA"}))
                      rows (get out "items")
                      ages (fn [kind step]
                             (some (fn [r] (when (= [kind step] [(get r "kind") (get r "process-step-id")])
                                             (mapv r ["under-1h" "from-1h" "from-24h" "over-7d" "total"])))
                                   rows))]
                  (is (= [1 1 1 1 4] (ages "run" nil)))
                  (is (= [0 1 1 1 3] (ages "task" "work")))
                  (is (= [1 0 0 0 1] (ages "job" "later")))
                  (is (= [1 0 0 0 1] (ages "external-task" "out")))
                  (is (= "async" (some #(get % "job-kind") rows)))
                  (testing "the lists filter by the same boundaries"
                    (let [n (fn [path params] (count (items env path params)))
                          {:strs [hour day week]} boundaries]
                      (is (= 1 (n "/runs" {"definition-key" "repA" "open" true "started-at-from" hour})))
                      (is (= 1 (n "/runs" {"definition-key" "repA" "open" true "started-at-from" day
                                           "started-at-to" hour})))
                      (is (= 1 (n "/runs" {"definition-key" "repA" "open" true "started-at-to" week})))
                      (is (= 1 (n "/tasks" {"open" true "created-at-from" day "created-at-to" hour})))
                      (is (= 1 (n "/jobs" {"kind" "async" "created-at-from" hour})))
                      (is (= 1 (n "/external-tasks" {"created-at-from" hour})))))))
              (testing "bad requests"
                (doseq [path ["run-percentiles" "step-percentiles" "step-heat"]]
                  (is (= 400 (first (fetch env (str "/reports/" path)
                                           {"definition-id" a "range" "1y"})))))
                (is (= 400 (first (fetch env "/reports/step-percentiles"))))
                (is (= 400 (first (fetch env "/reports/step-heat")))))
              (testing "no read permission"
                (let [other (allowed env "other" "repB" #{:read :read-instance :read-history})]
                  (is (= ["repB"] (map #(get % "definition-key")
                                       (items other "/reports/run-percentiles" {}))))
                  (is (= [] (items other "/reports/step-percentiles" {"definition-id" a})))
                  (is (= [] (items other "/reports/step-heat" {"definition-id" a})))
                  (is (= [] (items other "/reports/backlog" {})))))
              (testing "no history read"
                (let [now (allowed env "nohist" "repA" #{:read :read-instance})
                      {:strs [trend] :as runs} (ok (fetch now "/reports/run-percentiles"))]
                  (is (= [] (get runs "items")))
                  (is (every? #(zero? (get % "count")) trend))
                  (is (= [] (items now "/reports/step-percentiles" {"definition-id" a})))
                  (let [heat (items now "/reports/step-heat" {"definition-id" a})]
                    (testing "the open run whose task started 10 days ago is no visit"
                      (is (= [2 3] (mapv (work heat) ["visits" "open"]))))
                    (is (not-any? #(contains? % "median") heat)))
                  (is (= 4 (get (first (filter #(= "run" (get % "kind"))
                                               (items now "/reports/backlog" {})))
                                "total"))))))))))
    (when-let [others (seq (rest (vals @seen)))]
      (let [one (first (vals @seen))]
        (doseq [other others]
          (is (= one other) "the databases agree"))))))

(def ^:private tiers
  (str "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/dmn\" namespace=\"t\" id=\"d\" name=\"d\">"
       "<decision id=\"tier\" name=\"Tier\" camunda:historyTimeToLive=\"30\">"
       "<decisionTable id=\"t\" hitPolicy=\"COLLECT\">"
       "<input id=\"i1\"><inputExpression typeRef=\"integer\"><text>x</text></inputExpression></input>"
       "<output id=\"o1\" name=\"band\" typeRef=\"string\"/>"
       "<output id=\"o2\" name=\"score\" typeRef=\"integer\"/>"
       "<rule id=\"low\"><inputEntry id=\"a\"><text>&gt; 0</text></inputEntry>"
       "<outputEntry id=\"b\"><text>\"low\"</text></outputEntry>"
       "<outputEntry id=\"c\"><text>1</text></outputEntry></rule>"
       "<rule id=\"high\"><inputEntry id=\"e\"><text>&gt; 10</text></inputEntry>"
       "<outputEntry id=\"f\"><text>\"high\"</text></outputEntry>"
       "<outputEntry id=\"g\"><text>2</text></outputEntry></rule>"
       "</decisionTable></decision></definitions>"))

(defn- upload!
  "Deploys one resource and returns the deployment id."
  [{:keys [handler]} resource content]
  (let [b "xxBOUNDARYxx"
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" resource "\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"" resource "\"; filename=\""
                  resource "\"\r\nContent-Type: application/octet-stream\r\n\r\n" content
                  "\r\n--" b "--\r\n")]
    (get-in (ok (call handler nil :post "/api/deployments"
                      {:body body :content-type (str "multipart/form-data; boundary=" b)}))
            ["deployment" "deployment-id"])))

(defn- definition-id
  [env deployment key]
  (some #(when (= key (get % "model-key")) (get % "definition-id"))
        (items env "/definitions" {"deployment-id" deployment})))

(defn- evaluate!
  [env x]
  (command env {"command" "decision/evaluate" "definition" {"key" "tier"}
                "variables" {"x" {"type" "integer" "value" x}}}))

(defn- decider
  "A new user with `permissions` on the decision with `key`."
  [{:keys [secured identity]} user key permissions]
  (identity/create-rule! identity {:type :grant :user-id user :resource-id key
                                   :resource-type (identity/resource-types :decision-definition)
                                   :permissions permissions})
  {:handler secured :user user})

(defn- outcomes
  [env id params]
  (ok (fetch env "/reports/decision-outcomes" (assoc params "definition-id" id))))

(defn- total
  [rows k]
  (reduce + 0 (map #(get % k) rows)))

(deftest decision-outcomes
  (let [seen (atom {})]
    (doseq [kind (test-db/kinds)]
      (testing (name kind)
        (with-env kind
          (fn [{:keys [ds] :as env}]
            (let [id (definition-id env (upload! env "tiers.dmn" tiers) "tier")]
              ;; the two oldest hit low only, the rest both rules
              (doseq [[i x] (map-indexed vector [5 5 20 20 20 0])]
                (evaluate! env x)
                (jdbc/execute! ds [(str "UPDATE wf.decisions SET evaluated_at = ?"
                                        " WHERE definition_id = ? AND evaluated_at > ?")
                                   (ago (if (< i 2) (- (* 3 86400) i) (- 600 i)))
                                   (parse-uuid id) (ago 60)]))
              (let [out (outcomes env id {})]
                (swap! seen assoc kind (dissoc out "from" "to"))
                (is (= [6 6 false] (map out ["evaluations" "read" "truncated"])))
                (is (= 8 (count (get out "days"))))
                (is (= 6 (total (get out "days") "count")))
                (is (= [{"rule-id" "low" "count" 5} {"rule-id" "high" "count" 3}]
                       (get out "rules")))
                (is (= [["o1" "band" [["low" 5] ["high" 3]] 0] ["o2" "score" [[1 5] [2 3]] 0]]
                       (for [o (get out "outputs")]
                         [(get o "id") (get o "name")
                          (mapv (juxt #(get % "value") #(get % "count")) (get o "values"))
                          (get o "other")]))))
              (testing "truncated to the newest evaluations, days still exact"
                (with-redefs [report/max-evaluations 4]
                  (let [out (outcomes env id {})]
                    (is (= [6 4 true] (map out ["evaluations" "read" "truncated"])))
                    (is (= 6 (total (get out "days") "count")))
                    (is (= {"low" 3 "high" 3}
                           (into {} (map (juxt #(get % "rule-id") #(get % "count")))
                                 (get out "rules")))))))
              (testing "access"
                (let [reader (decider env "reader" "tier" #{:read :read-history})
                      nohist (decider env "nohist" "tier" #{:read})
                      other (allowed env "proc" "tier" #{:read :read-history})]
                  (is (= 6 (get (outcomes reader id {}) "evaluations")))
                  (doseq [user [nohist other]]
                    (let [out (outcomes user id {"range" "30d"})]
                      (is (= [0 0 false [] []]
                             (map out ["evaluations" "read" "truncated" "rules" "outputs"])))
                      (is (zero? (total (get out "days") "count")))))))
              (testing "bad requests"
                (is (= 400 (first (fetch env "/reports/decision-outcomes"))))
                (is (= 400 (first (fetch env "/reports/decision-outcomes"
                                         {"definition-id" id "range" "1y"}))))))))))
    (when-let [others (seq (rest (vals @seen)))]
      (doseq [other others]
        (is (= (first (vals @seen)) other) "the databases agree")))))

(defn- timer-model
  "A run of `key` waits an hour; `key`S starts one every hour."
  [key]
  (let [timer (fn [element v]
                (str "<timerEventDefinition><" element ">" v "</" element "></timerEventDefinition>"))
        process (fn [k body]
                  (str "<process id=\"" k "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
                       body "</process>"))]
    (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
         " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
         (process key (str "<startEvent id=\"s\"/><intermediateCatchEvent id=\"wait\">"
                           (timer "timeDuration" "PT1H") "</intermediateCatchEvent><endEvent id=\"e\"/>"
                           "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"wait\"/>"
                           "<sequenceFlow id=\"f2\" sourceRef=\"wait\" targetRef=\"e\"/>"))
         (process (str key "S") (str "<startEvent id=\"s2\">" (timer "timeCycle" "R/PT1H")
                                     "</startEvent><endEvent id=\"e2\"/>"
                                     "<sequenceFlow id=\"f3\" sourceRef=\"s2\" targetRef=\"e2\"/>"))
         "</definitions>")))

(defn- execute!
  [env params]
  (doseq [j (items env "/jobs" params)]
    (command env {"command" "job/execute" "job-id" (get j "job-id")})))

(defn- claim!
  [{:keys [handler]}]
  (get (ok (call handler nil :post "/api/jobs/claim"
                 {:body {"worker-id" "w" "max-tasks" 10
                         "topics" [{"topic" "t" "lock-ms" 60000}]}}))
       "tasks"))

(defn- retime!
  "Sets the event times of the jobs of `stream` (a run or definition): created at `base`, completed
   or failed `seconds` later. A due date moves to 10s after `base` and counts from there."
  [{:keys [ds kind]} stream ^OffsetDateTime base ^long seconds]
  (let [id (parse-uuid stream)
        created (jdbc/execute! ds [(str "SELECT seq, CAST(data AS VARCHAR) AS data FROM wf.events"
                                        " WHERE stream_id = ? AND type = 'job/created'") id]
                               {:builder-fn rs/as-unqualified-lower-maps})
        from (if (some #(str/includes? (:data %) "\"due\"") created) (.plusSeconds base 10) base)]
    (doseq [{:keys [seq data]} created]
      (jdbc/execute! ds [(str "UPDATE wf.events SET at = ?, data = "
                              (if (= :h2 kind) "?" "CAST(? AS json)")
                              " WHERE stream_id = ? AND seq = ?")
                         base
                         (str/replace data #"(\"due\": ?\")[^\"]+" (str "$1" (.toInstant from)))
                         id seq]))
    (jdbc/execute! ds [(str "UPDATE wf.events SET at = ? WHERE stream_id = ?"
                            " AND type IN ('job/completed', 'job/failed')")
                       (.plusSeconds from seconds) id])))

(defn- throughput
  [env params]
  (ok (fetch env "/reports/job-throughput" (merge {"range" "24h"} params))))

(defn- busy
  "The buckets with anything in them, without their times."
  [out]
  (for [b (get out "items")
        :when (pos? (+ (get b "completed") (get b "failed")))]
    (dissoc b "time")))

(deftest job-throughput
  (let [seen (atom {})]
    (doseq [kind (test-db/kinds)]
      (testing (name kind)
        (with-env kind
          (fn [env]
            (let [_ (deploy! env "repA")
                  dep (upload! env "timers.bpmn" (timer-model "waits"))
                  starter (definition-id env dep "waitsS")
                  base (.minusHours (.truncatedTo (ago 0) ChronoUnit/HOURS) 3)
                  done (vec (for [seconds [1 2 3 4]]
                              (let [run (start! env "repA")]
                                (complete! env run)
                                (execute! env {"run-id" run "kind" "async"})
                                (doseq [j (claim! env)]
                                  (command env {"command" "external-task/complete"
                                                "external-task-id" (get j "job-id") "worker-id" "w"}))
                                (retime! env run base seconds)
                                run)))
                  waiting (start! env "waits")
                  _ (execute! env {"run-id" waiting})
                  _ (retime! env waiting base 5)
                  _ (execute! env {"definition-id" starter})
                  _ (retime! env starter base 6)
                  ;; a failed external task and a deleted job
                  open (start! env "repA")
                  _ (complete! env open)
                  job (get (first (claim! env)) "job-id")
                  _ (command env {"command" "external-task/fail" "external-task-id" job
                                  "worker-id" "w" "message" "m" "retries" 1})
                  _ (command env {"command" "job/delete"
                                  "job-id" (get (first (items env "/jobs" {"run-id" open "kind" "async"}))
                                                "job-id")})
                  _ (retime! env open base 7)
                  out (throughput env {})]
              (swap! seen assoc kind (mapv busy [out (throughput env {"definition-key" "repA"})]))
              (is (= "hour" (get out "unit")))
              (is (= 25 (count (get out "items"))))
              (testing "completions of jobs and external tasks, not the deletion"
                (is (= [10 1] [(total (get out "items") "completed") (total (get out "items") "failed")]))
                (is (= [8 1] (let [rows (get (throughput env {"definition-key" "repA"}) "items")]
                               [(total rows "completed") (total rows "failed")]))))
              (testing "latency is from the due date where there is one"
                (let [rows (get (throughput env {"definition-key" "waits"}) "items")
                      b (first (filter #(pos? (get % "completed")) rows))]
                  (is (= [1 5000 5000] (map b ["completed" "p50" "p95"])))))
              (testing "start timers belong to their definition stream"
                (is (= [6000] (keep #(get % "p50")
                                    (get (throughput env {"definition-id" starter}) "items")))))
              (testing "by day"
                (let [days (throughput env {"range" "7d"})]
                  (is (= "day" (get days "unit")))
                  (is (= 8 (count (get days "items"))))
                  (is (= 10 (total (get days "items") "completed")))))
              (testing "jobs of hidden runs still count"
                (let [reader (allowed env "reader" "repA" #{:read :read-history})
                      before (mapv busy [out (throughput reader {})])]
                  (doseq [run done]
                    (command env {"command" "history/delete-run" "run-id" run}))
                  (is (= [] (items env "/runs" {"definition-key" "repA" "open" false})))
                  (is (= before (mapv busy [(throughput env {}) (throughput reader {})])))
                  (is (= 8 (total (get (throughput reader {}) "items") "completed")))))
              (testing "no history read"
                (let [nohist (allowed env "nohist" "repA" #{:read :read-instance})
                      rows (get (throughput nohist {}) "items")]
                  (is (= 25 (count rows)))
                  (is (= [] (busy {"items" rows})))
                  (is (every? #(not (contains? % "p50")) rows))))
              (testing "bad requests"
                (is (= 400 (first (fetch env "/reports/job-throughput" {"unit" "week"}))))
                (is (= 400 (first (fetch env "/reports/job-throughput" {"range" "1y"}))))))))))
    (when-let [others (seq (rest (vals @seen)))]
      (doseq [other others]
        (is (= (first (vals @seen)) other) "the databases agree")))))
