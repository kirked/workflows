;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.native-complete-test
  "The native API beside the compatible one: redeploy, removal times, batches, definition and
   external task commands, the new resources and the reports (DESIGN 8.4)."
  (:require [charred.api :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private client (HttpClient/newHttpClient))

(defn- send!
  [{:keys [port]} method path headers body]
  (let [b (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
              (.method (str/upper-case (name method))
                       (if body
                         (HttpRequest$BodyPublishers/ofString body)
                         (HttpRequest$BodyPublishers/noBody))))
        _ (doseq [[k v] headers] (.header b k v))
        resp (.send ^HttpClient client (.build b) (HttpResponse$BodyHandlers/ofString))
        text (.body resp)
        ct (.orElse (.firstValue (.headers resp) "content-type") "")]
    [(.statusCode resp)
     (cond (str/blank? text) nil
           (str/starts-with? ct "application/json") (json/read-json text)
           (str/starts-with? ct "application/edn") (edn/read-string text)
           :else text)]))

(defn- api
  ([env method path] (send! env method (str "/api" path) {} nil))
  ([env method path body]
   (send! env method (str "/api" path) {"Content-Type" "application/json"} (json/write-json-str body))))

(defn- rest!
  ([env method path] (send! env method (str "/engine-rest" path) {} nil))
  ([env method path body]
   (send! env method (str "/engine-rest" path) {"Content-Type" "application/json"} (json/write-json-str body))))

(defn- ok
  [[status body]]
  (is (#{200 204} status) (pr-str body))
  body)

(defn- command
  [env c]
  (ok (api env :post "/commands" c)))

(defn- refused
  [env c]
  (api env :post "/commands" c))

(defn- deploy!
  [env name & models]
  (let [b "xxBOUNDARYxx"
        part (fn [n content]
               (str "--" b "\r\nContent-Disposition: form-data; name=\"" n "\"; filename=\"" n "\"\r\n"
                    "Content-Type: application/octet-stream\r\n\r\n" content "\r\n"))
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" name "\r\n"
                  (apply str (for [m models]
                               (part (str m ".bpmn") (slurp (io/file "test/models/engine" (str m ".bpmn"))))))
                  "--" b "--\r\n")]
    (ok (send! env :post "/api/deployments"
               {"Content-Type" (str "multipart/form-data; boundary=" b)} body))))

(defn- deploy-text!
  [env name file content]
  (let [b "xxBOUNDARYxx"
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" name "\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"" file "\"; filename=\"" file "\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" content "\r\n--" b "--\r\n")]
    (ok (send! env :post "/api/deployments"
               {"Content-Type" (str "multipart/form-data; boundary=" b)} body))))

(def ^:private external-model
  (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
       "<process id=\"ext\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
       "<startEvent id=\"s\"/><serviceTask id=\"w\" camunda:type=\"external\" camunda:topic=\"t1\"/>"
       "<sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/></process></definitions>"))

(defn- with-server
  [f]
  (let [kind :h2
        [cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (let [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))
              command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)})
              svc (deploy/service {:ds ds :kind kind :command command})
              stop-http (adapter/start (routes/handler {:compat? true :deploy svc})
                                       {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
          (try
            (f {:port (:port (meta stop-http)) :kind kind :ds ds})
            (finally (stop-http) (.close ^java.io.Closeable ds)))))
      (finally (stop)))))

(defn- start!
  [env key]
  (get-in (command env {"command" "run/start" "definition" {"key" key}}) ["run" "run-id"]))

(defn- items
  [env path]
  (get (ok (api env :get path)) "items"))

(deftest redeploy-and-definition-commands
  (with-server
    (fn [env]
      (let [dep (deploy! env "first" "msg-catch" "sig-catch")
            dep-id (get-in dep ["deployment" "deployment-id"])
            msg-def (some #(when (= "msg-catch" (get % "model-key")) (get % "definition-id"))
                          (get dep "definitions"))]
        (testing "redeploy all or chosen resources"
          (let [r (command env {"command" "deployment/redeploy" "deployment-id" dep-id})]
            (is (not= dep-id (get-in r ["deployment" "deployment-id"])))
            (is (= 2 (count (get r "definitions")))))
          (let [r (command env {"command" "deployment/redeploy" "deployment-id" dep-id
                                "names" ["msg-catch.bpmn"]})]
            (is (= 1 (count (get r "definitions")))))
          (is (= 404 (first (refused env {"command" "deployment/redeploy" "deployment-id" dep-id
                                          "names" ["nope.bpmn"]}))))
          (is (= 404 (first (refused env {"command" "deployment/redeploy"
                                          "deployment-id" "00000000-0000-0000-0000-000000000001"})))))
        (testing "time to live"
          (command env {"command" "definition/set-history-time-to-live"
                        "definition" {"id" msg-def} "days" 5})
          (is (= "5" (str (get (ok (api env :get (str "/definitions/" msg-def))) "time-to-live")))))
        (testing "suspend runs of a definition, and a choice of runs"
          (let [a (start! env "msg-catch")
                b (start! env "msg-catch")
                c (start! env "sig-catch")]
            (is (= 2 (get (command env {"command" "run/suspend" "definition" {"key" "msg-catch"}})
                          "runs")))
            (is (every? #(get (ok (api env :get (str "/runs/" %))) "suspended") [a b]))
            (is (false? (get (ok (api env :get (str "/runs/" c))) "suspended")))
            (command env {"command" "run/activate" "run-ids" [a b]})
            (is (not-any? #(get (ok (api env :get (str "/runs/" %))) "suspended") [a b]))
            (is (= 400 (first (refused env {"command" "run/suspend" "run-id" a
                                            "definition" {"key" "msg-catch"}}))))))
        (testing "job and job definition suspension by criteria"
          (command env {"command" "job/suspend" "definition" {"key" "msg-catch"}})
          (command env {"command" "job-definition/suspend" "definition" {"key" "msg-catch"}})
          (command env {"command" "job-definition/activate" "definition" {"key" "msg-catch"}})
          (command env {"command" "job/activate" "definition" {"key" "msg-catch"}}))))))

(deftest history-removal-and-cleanup
  (with-server
    (fn [env]
      (deploy! env "h" "msg-catch")
      (let [a (start! env "msg-catch")
            b (start! env "msg-catch")]
        (command env {"command" "run/cancel" "run-id" a})
        (testing "removal time of ended runs; open runs are skipped"
          (is (= 1 (get (command env {"command" "history/set-removal-time" "kind" "run"
                                      "ids" [a b] "clear?" true})
                        "count")))
          (is (= 1 (get (command env {"command" "history/set-removal-time" "kind" "run"
                                      "ids" [a] "removal-time" "2031-01-01T00:00:00Z"})
                        "count")))
          (is (= 0 (get (command env {"command" "history/set-removal-time" "kind" "decision"
                                      "ids" ["00000000-0000-0000-0000-000000000001"]})
                        "count")))
          (is (= 400 (first (refused env {"command" "history/set-removal-time" "kind" "run"
                                          "ids" []})))))
        (testing "variables of the history of a run"
          (command env {"command" "history/delete-run-variables" "run-id" a}))
        (testing "cleanup now"
          (is (get (command env {"command" "history/cleanup"}) "job-id"))
          (is (map? (ok (api env :get "/status/cleanup")))))))))

(deftest external-task-commands
  (with-server
    (fn [env]
      (deploy-text! env "e" "ext.bpmn" external-model)
      (let [task (fn [n] (first (items env (str "/external-tasks?run-id=" n))))
            one (fn []
                  (let [run (start! env "ext")]
                    [run (get (task run) "job-id")]))
            [r1 t1] (one)
            [r2 t2] (one)
            [_ t3] (one)
            [_ t4] (one)]
        (testing "a task is listed with its details"
          (is (= "t1" (get (task r1) "topic")))
          (is (= t1 (get (ok (api env :get (str "/external-tasks/" t1))) "job-id"))))
        (testing "lock, extend, unlock"
          (command env {"command" "external-task/lock" "external-task-id" t1 "worker-id" "w" "lock-ms" 60000})
          (is (= "w" (get (task r1) "worker-id")))
          (command env {"command" "external-task/extend-lock" "external-task-id" t1 "worker-id" "w"
                        "lock-ms" 90000})
          (is (= 400 (first (refused env {"command" "external-task/extend-lock" "external-task-id" t1
                                          "worker-id" "other" "lock-ms" 1000}))))
          (command env {"command" "external-task/unlock" "external-task-id" t1})
          (is (nil? (get (task r1) "worker-id"))))
        (testing "retries and priority"
          (command env {"command" "external-task/set-retries" "external-task-ids" [t1 t2] "retries" 5})
          (command env {"command" "external-task/set-priority" "external-task-id" t1 "priority" 7})
          (is (= [5 7] ((juxt #(get % "retries") #(get % "priority")) (task r1)))))
        (testing "complete, fail and report an error"
          (command env {"command" "external-task/lock" "external-task-id" t2 "worker-id" "w" "lock-ms" 60000})
          (command env {"command" "external-task/complete" "external-task-id" t2 "worker-id" "w"
                        "variables" {"done" true}})
          (is (= "completed" (get (ok (api env :get (str "/runs/" r2))) "status")))
          (command env {"command" "external-task/lock" "external-task-id" t3 "worker-id" "w" "lock-ms" 60000})
          (command env {"command" "external-task/fail" "external-task-id" t3 "worker-id" "w"
                        "message" "boom" "details" "trace" "retries" 0})
          (is (= "trace" (get (ok (api env :get (str "/external-tasks/" t3))) "error-details")))
          (command env {"command" "external-task/lock" "external-task-id" t4 "worker-id" "w" "lock-ms" 60000})
          (command env {"command" "external-task/bpmn-error" "external-task-id" t4 "worker-id" "w"
                        "error-code" "e1"}))))))

(deftest compatible-removal-time-of-nothing-is-a-400
  (with-server
    (fn [env]
      (doseq [[path body message]
              [["/history/process-instance/set-removal-time" {:historicProcessInstanceIds ["nope"]}
                "historicProcessInstances is empty"]
               ["/history/decision-instance/set-removal-time" {:historicDecisionInstanceIds ["nope"]}
                "historicDecisionInstances is empty"]
               ["/history/decision-instance/set-removal-time" {:historicDecisionInstanceIds []}
                "historicDecisionInstances is empty"]
               ["/history/batch/set-removal-time" {:historicBatchIds ["nope"]}
                "historicBatches is empty"]
               ["/history/batch/set-removal-time" {:historicBatchQuery {:batchId "nope"}}
                "historicBatches is empty"]
               ["/history/batch/set-removal-time" {}
                "Neither query nor ids provided."]]
              :let [[status r] (rest! env :post path (assoc body :clearedRemovalTime true))]]
        (is (= 400 status) path)
        (is (= {"type" "BadUserRequestException" "message" message} (select-keys r ["type" "message"]))
            (str path (pr-str body)))))))

(deftest batches
  (with-server
    (fn [env]
      (deploy! env "b" "msg-catch")
      (let [a (start! env "msg-catch")
            b (start! env "msg-catch")
            created (fn [c] (get (command env (assoc c "command" "batch/create")) "batch-id"))]
        (testing "suspension and cancellation"
          (is (created {"kind" "run-suspension" "ids" [a b] "suspended" true}))
          (is (created {"kind" "variables-set" "ids" [a] "variables" {"x" 1}}))
          (is (created {"kind" "message-correlate" "ids" [a] "name" "nothing"}))
          (is (created {"kind" "run-cancel" "ids" [a] "reason" "done"})))
        (testing "batches are listed"
          (is (<= 4 (count (items env "/batches")))))
        (testing "modification of runs"
          (is (created {"kind" "run-modify" "ids" [b]
                        "instructions" [{"kind" "start-before" "element-id" "wait"
                                         "variables" {"v" 1}}]})))
        (testing "removal times"
          (is (created {"kind" "removal-time-runs" "ids" [a] "clear?" true}))
          (is (created {"kind" "history-run-delete" "ids" [a]})))
        (testing "no ids and unknown kinds are refused"
          (is (= 400 (first (refused env {"command" "batch/create" "kind" "run-cancel" "ids" []}))))
          (is (= 400 (first (refused env {"command" "batch/create" "kind" "nope" "ids" [a]})))))))))

(deftest resources-and-reports
  (with-server
    (fn [env]
      (deploy! env "r" "msg-catch")
      (let [a (start! env "msg-catch")]
        (testing "subscriptions and external tasks"
          (let [subs (items env "/subscriptions")]
            (is (= [a] (distinct (keep #(get % "run-id") subs)))))
          (is (= [] (items env "/external-tasks"))))
        (command env {"command" "run/cancel" "run-id" a})
        (testing "reports answer items"
          (doseq [[path pred]
                  [["/reports/run-durations?period-unit=month" vector?]
                   ["/reports/task-durations?period-unit=quarter" vector?]
                   ["/reports/task-counts?group-by=task-name" vector?]
                   ["/reports/task-counts?group-by=definition" vector?]
                   ["/reports/candidate-group-task-counts" vector?]
                   ["/reports/definition-statistics?failed-jobs=true&incidents=all" #(= 1 (count %))]
                   ["/reports/cleanable?kind=run" #(= 1 (count %))]
                   ["/reports/cleanable?kind=decision" vector?]
                   ["/reports/cleanable?kind=batch" vector?]
                   ["/reports/metrics?name=process-instances" vector?]]]
            (let [body (ok (api env :get path))]
              (is (pred (get body "items")) path))))
        (testing "per definition statistics"
          (let [d (get (first (items env "/definitions")) "definition-id")]
            (is (vector? (get (ok (api env :get (str "/reports/step-statistics?definition-id=" d))) "items")))
            (is (seq (get (ok (api env :get (str "/reports/history-step-statistics?definition-id=" d
                                                 "&finished=true")))
                          "items")))
            (is (= 1 (get (ok (api env :get "/reports/metrics/process-instances/sum")) "value")))))
        (testing "bad parameters"
          (is (= 400 (first (api env :get "/reports/run-durations"))))
          (is (= 400 (first (api env :get "/reports/cleanable?kind=x"))))
          (is (= 400 (first (api env :get "/reports/step-statistics?definition-id=x")))))))))

(deftest schema-lists-the-new-capabilities
  (with-server
    (fn [env]
      (let [doc (ok (api env :get "/schema"))
            text (str/replace (json/write-json-str doc) "\\/" "/")]
        (doseq [s ["deployment/redeploy" "history/set-removal-time" "batch/create"
                   "external-task/complete" "message/trigger" "/api/reports/run-durations"
                   "/api/external-tasks" "/api/subscriptions" "/api/status/cleanup"]]
          (is (str/includes? text s) s))))))
