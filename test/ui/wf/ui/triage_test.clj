;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.triage-test
  "Incidents, jobs, external tasks, previews and batches against the real core."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.ui.browse-test]
            [wf.ui.support :as s :refer [send!]])
  (:import (java.io ByteArrayInputStream)))

(def ^:private each-kind @#'wf.ui.browse-test/each-kind)
(def ^:private deploy! @#'wf.ui.browse-test/deploy!)
(def ^:private start! @#'wf.ui.browse-test/start!)
(def ^:private grant! @#'wf.ui.browse-test/grant!)
(def ^:private rows @#'wf.ui.browse-test/rows)
(def ^:private body @#'wf.ui.browse-test/body)

(defn- status-of
  "The status of a command sent to the core."
  [{:keys [core]} c]
  (:status (core {:request-method :post :uri "/api/commands" :scheme :http :server-name "localhost"
                  :server-port 80 :remote-addr "10.0.0.1"
                  :headers {"content-type" "application/json" "accept" "application/json"}
                  :body (ByteArrayInputStream. (.getBytes (json/write-json-str c) "UTF-8"))})))

(defn- execute!
  [env job-id]
  (status-of env {"command" "job/execute" "job-id" job-id}))

(defn- jobs
  [env query]
  (rows env "/api/jobs" query))

(defn- incidents
  [env]
  (rows env "/api/incidents" "open=true&limit=1000"))

(defn- failing-run!
  "Starts a run whose job has failed for good."
  [env]
  (let [run (start! env "broken")]
    (is (= 409 (execute! env (get (first (jobs env (str "run-id=" run))) "job-id"))))
    run))

(defn- post
  "Posts a form of the UI, with the token of the session."
  [{:keys [b]
    :as env} path form]
  (let [token (s/csrf {:body (body env "/batches")})]
    (send! b :post path :form (assoc form "csrf" (or token (s/csrf {:body (body env "/")}))))))

(defn- field
  [html field-name]
  (second (re-find (re-pattern (str "name=\"" field-name "\" type=\"hidden\" value=\"([^\"]*)\""))
                   html)))

(defn- group-path
  [env]
  (second (re-find #"href=\"(/incidents/group/[0-9a-f]{32})\"" (body env "/incidents"))))

(defn- finish-batch!
  [env batch-id]
  (loop [n 0]
    (when (and (< n 40) (seq (rows env "/api/batches" (str "batch-id=" batch-id))))
      (doseq [j (jobs env (str "batch-id=" batch-id "&limit=100"))]
        (execute! env (get j "job-id")))
      (recur (inc n)))))

(deftest a-failed-group-is-retried
  (each-kind
   (fn [env]
     (deploy! env "broken")
     (dotimes [_ 12] (failing-run! env))
     (let [path (group-path env)]
       (testing "grouped by default, with a trend"
         (let [html (body env "/incidents")]
           (is (= 1 (count (re-seq #"id=\"group-" html))))
           (is (str/includes? html "<td data-label=\"Open\" role=\"cell\"><div>12</div>"))
           (is (str/includes? html (str "href=\"" path "/retry\"")))
           (is (str/includes? html "New incidents"))
           (is (= 12 (count (re-seq #"id=\"incident-" (body env "/incidents?tab=all")))))))
       (testing "a group has its error, stack trace and runs"
         (let [html (body env path)]
           (is (str/includes? html "id=\"stacktrace\""))
           (is (= 12 (count (re-seq #"id=\"affected-" html))))))
       (testing "a group that is gone says so"
         (is (str/includes? (body env (str "/incidents/group/" (apply str (repeat 32 "0"))))
                            "no open incidents")))
       (let [preview (body env (str path "/retry"))
             ids (field preview "ids")
             late (failing-run! env)
             form {"ids" ids "kind" (field preview "kind") "retries" "2"}]
         (testing "the preview counts and asks for the count"
           (is (str/includes? preview "<strong>12 jobs</strong>"))
           (is (str/includes? preview "name=\"confirm\""))
           (is (= 12 (count (str/split ids #" ")))))
         (testing "without the count nothing starts"
           (doseq [given [{} {"confirm" "11"}]]
             (is (= 400 (:status (post env "/batches/bulk" (merge form given))))))
           (is (empty? (rows env "/api/batches" ""))))
         (let [{:keys [status headers]} (post env "/batches/bulk" (assoc form "confirm" "12"))
               location (get headers "Location")]
           (is (= 303 status))
           (is (re-matches #"/batches/[0-9a-f-]{36}" (str location)))
           (let [batch-id (subs location (count "/batches/"))]
             (is (str/includes? (body env location) "<progress"))
             (is (str/includes? (body env "/batches") (str "href=\"" location "\"")))
             (testing "suspending and activating"
               (is (= 303 (:status (post env (str location "/suspend") {}))))
               (is (str/includes? (body env location) ">Activate<"))
               (is (= 303 (:status (post env (str location "/activate") {})))))
             (finish-batch! env batch-id)
             (is (str/includes? (body env location) "finished or was deleted"))))
         (testing "the previewed jobs are retried, the later one is not"
           (is (= #{late} (set (map #(get % "run-id") (incidents env)))))
           (is (= {2 12 0 1} (frequencies (map #(get % "retries") (jobs env "limit=100")))))))))))

(deftest batch-delete
  (each-kind
   (fn [env]
     (deploy! env "broken")
     (failing-run! env)
     (let [preview (body env "/jobs/retry")
           {:keys [headers]} (post env "/batches/bulk" {"ids" (field preview "ids")
                                                        "kind" "job-retries" "retries" "1"})
           location (get headers "Location")]
       (is (not (str/includes? preview "name=\"confirm\"")))
       (is (str/includes? (body env (str location "/delete")) "cannot be undone"))
       (is (= "/batches" (get-in (post env (str location "/delete") {}) [:headers "Location"])))
       (is (empty? (rows env "/api/batches" "")))))))

(deftest jobs-and-external-tasks
  (each-kind
   (fn [env]
     (deploy! env "broken")
     (deploy! env "external")
     (failing-run! env)
     (start! env "external")
     (let [job (get (first (jobs env "kind=async")) "job-id")
           task (get (first (rows env "/api/external-tasks" "")) "job-id")
           job-of (fn [] (first (jobs env (str "job-id=" job))))
           task-of (fn [] (first (rows env "/api/external-tasks" (str "job-id=" task))))]
       (testing "lists and detail"
         (is (str/includes? (body env "/jobs?state=no-retries") (str "item-" job)))
         (is (str/includes? (body env "/jobs?state=no-retries") "id=\"retry-all\""))
         (is (str/includes? (body env (str "/jobs/" job)) "id=\"stacktrace\""))
         (is (str/includes? (body env "/external-tasks") (str "item-" task)))
         (is (str/includes? (body env "/external-tasks?topic=nope") "No external tasks.")))
       (testing "retries and due date"
         (is (= 303 (:status (post env (str "/jobs/" job "/retries") {"retries" "3"}))))
         (is (= 3 (get (job-of) "retries")))
         (is (= 303 (:status (post env (str "/jobs/" job "/due") {"due" "2031-02-03T04:05"}))))
         (is (= "2031-02-03T04:05:00Z" (get (job-of) "due-at")))
         (is (= 400 (:status (post env (str "/jobs/" job "/due") {"due" "soon"})))))
       (testing "external tasks"
         (is (= 303 (:status (post env (str "/external-tasks/" task "/retries") {"retries" "0"}))))
         (is (= 0 (get (task-of) "retries")))
         (let [preview (body env "/external-tasks/retry")]
           (is (str/includes? preview "<strong>1 external task</strong>"))
           (is (= task (field preview "ids")))
           (is (not (str/includes? (body env "/jobs/retry") task))
               "not offered as a job")
           (let [location (get-in (post env "/batches/bulk" {"ids" task "retries" "1"
                                                             "kind" (field preview "kind")})
                                  [:headers "Location"])]
             (finish-batch! env (subs location (count "/batches/")))
             (is (= 1 (get (task-of) "retries"))))))))))

(deftest without-retry-permission
  (each-kind
   (fn [env]
     (deploy! env "broken")
     (deploy! env "external")
     (failing-run! env)
     (start! env "external")
     (let [job (get (first (jobs env "kind=async")) "job-id")
           task (get (first (rows env "/api/external-tasks" "")) "job-id")
           path (group-path env)]
       (grant! env "ro" :process-definition "*" #{:read :read-instance})
       (grant! env "ro" :batch "*" #{:read})
       (reset! (:as env) "ro")
       (testing "sees no control"
         (is (not (str/includes? (body env "/incidents") "/retry\"")))
         (is (not (str/includes? (body env path) "id=\"retry\"")))
         (is (not (str/includes? (body env "/jobs?state=no-retries") "id=\"retry-all\"")))
         (is (not (str/includes? (body env (str "/jobs/" job)) "<section aria-label=\"Actions\"")))
         (doseq [p [(str path "/retry") "/jobs/retry" "/external-tasks/retry"]]
           (is (= 403 (:status (send! (:b env) :get p))) p)))
       (testing "and is refused a forged one"
         (doseq [[p form] [["/batches/bulk" {"ids" job "kind" "job-retries" "retries" "1"}]
                           ["/batches/bulk" {"ids" task "kind" "external-task-retries"
                                             "retries" "1"}]
                           [(str "/jobs/" job "/retries") {"retries" "1"}]
                           [(str "/jobs/" job "/due") {"due" "2031-02-03T04:05"}]
                           [(str "/external-tasks/" task "/retries") {"retries" "1"}]]]
           (is (= 403 (:status (post env p form))) p))
         (reset! (:as env) "admin")
         (is (= 0 (get (first (jobs env (str "job-id=" job))) "retries")))
         (is (empty? (rows env "/api/batches" ""))))))))

(deftest bulk-limits
  (each-kind
   (fn [env]
     (let [ids (fn [n] (str/join " " (repeatedly n random-uuid)))
           send-ids (fn [path n] (:status (post env path {"ids" (ids n) "kind" "job-retries"
                                                          "retries" "1"})))]
       (testing "ten thousand ids fit; more do not"
         (is (= 400 (send-ids "/batches/bulk" 10000)))
         (is (= 400 (send-ids "/batches/bulk" 10001)))
         (is (= 413 (send-ids "/batches/bulk" 13000))))
       (testing "other paths keep the small limit"
         (is (= 413 (send-ids "/theme" 3000))))))))
