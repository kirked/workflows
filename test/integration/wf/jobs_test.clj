;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.jobs-test
  "Job executor on H2 and, with Docker, PostgreSQL 16 under the service role."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [unit.wf.stub :as stub]
            [wf.jobs :as jobs]
            [wf.service.command :as cmd]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.service.job :as job]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)
           (java.time Instant)))

;;; Models

(defn- bpmn
  [id body]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"" id "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">" body "</process></definitions>"))

(defn- flow
  ([from to] (flow from to nil))
  ([from to condition]
   (str "<sequenceFlow id=\"" from "-" to "\" sourceRef=\"" from "\" targetRef=\"" to "\">"
        (when condition (str "<conditionExpression xsi:type=\"tFormalExpression\">" condition
                             "</conditionExpression>"))
        "</sequenceFlow>")))

;; a gateway whose condition calls the probe bean: the work of the job before it
(defn- step
  "A script task with async attrs followed by a gateway that calls probe.hit(name)."
  ([id attrs to] (step id attrs to ""))
  ([id attrs to ext]
   (str "<intermediateThrowEvent id=\"" id "\" " attrs ">" ext "</intermediateThrowEvent><exclusiveGateway id=\"g" id "\"/>"
        (flow id (str "g" id))
        (flow (str "g" id) to (str "${probe.hit('" id "')}")))))

(defn- cycle-ext
  [c]
  (str "<extensionElements><camunda:failedJobRetryTimeCycle>" c
       "</camunda:failedJobRetryTimeCycle></extensionElements>"))

(defn- timer-event
  [tag v]
  (str "<timerEventDefinition><" tag ">" v "</" tag "></timerEventDefinition>"))

;;; Environment

(defn- q
  [ds sql & ps]
  (jdbc/execute! ds (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- pool
  ^HikariDataSource [cfg]
  (if (= :postgres (:db/kind cfg))
    (let [c (HikariConfig.)]
      (.setJdbcUrl c (:db/url cfg))
      (.setUsername c (:db/user cfg))
      (.setPassword c (:db/password cfg))
      (.setMaximumPoolSize c 8)
      (.setConnectionInitSql c "SET ROLE wf_service")
      (HikariDataSource. c))
    (datasource/open (assoc cfg :db/pool {:max-size 8}))))

(defn- command-service
  [{:keys [kind probe]} ds]
  (cmd/service {:ds ds :kind kind
                :connectors (@(requiring-resolve 'wf.connectors/connectors) {:http {:block-private? false}})
                :load-model (deploy/model-loader kind)
                :project! @(requiring-resolve 'wf.projection/project!)
                :beans {"probe" {"hit" true}}
                :invoke-handler (fn [{:keys [args]} {:keys [run-id]}] (@probe run-id (first args)))}))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)
        cfg (cond-> cfg (= :h2 kind) (update :db/url str ";LOCK_TIMEOUT=10000"))]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (pool cfg)]
          (let [env {:kind kind :cfg cfg :ds ds :admin admin :probe (atom (fn [_ _] true))}
                command (command-service env ds)]
            (f (assoc env
                      :command command
                      :jobs {:command command}
                      :deploy (deploy/service {:ds ds :kind kind :command command})
                      :definitions (definition/service {:ds ds :kind kind :command command}))))))
      (finally (stop)))))

(defmacro each-kind [env & body]
  `(doseq [kind# (test-db/kinds)]
     (testing (name kind#)
       (with-env kind# (fn [~env] ~@body)))))

(defn- deploy!
  [env id body]
  (-> (deploy/deploy! (:deploy env) {:name id :resources [{:name (str id ".bpmn")
                                                           :bytes (.getBytes (bpmn id body))}]})
      :definitions first :definition-id))

(defn- start!
  [env definition-id]
  (:run-id (cmd/execute! (:command env) nil {:type :run/start :definition-id definition-id})))

(defn- job-rows
  [env & [run-id]]
  (cond->> (q (:admin env) "SELECT * FROM wf.jobs ORDER BY created_at, job_id")
    run-id (filter #(= run-id (:run_id %)))
    true vec))

(defn- status
  [env run-id]
  (:status (first (q (:admin env) "SELECT status FROM wf.runs WHERE run_id = ?" run-id))))

(defn- completions
  "{job-id times-completed}"
  [env]
  (frequencies (map :subject_id (q (:admin env) "SELECT subject_id FROM wf.events WHERE type = 'job/completed'"))))

(defn- open-incidents
  [env]
  (q (:admin env) "SELECT * FROM wf.incidents WHERE open"))

(defn- await-true
  [f]
  (let [end (+ (System/currentTimeMillis) 60000)]
    (loop []
      (or (f)
          (if (< (System/currentTimeMillis) end)
            (do (Thread/sleep 25) (recur))
            false)))))

(defn- with-executor
  [env opts f]
  (let [ex (jobs/start! (:command env) (merge {:poll-ms 50 :listen (:cfg env)} opts))]
    (try (f ex)
         (finally (jobs/stop! ex)))))

(defn- instant
  [x]
  (jobs/->instant x))

;;; Tests

(deftest async-continuations
  (each-kind env
             (let [seen (atom [])
                   _ (reset! (:probe env) (fn [_ n] (swap! seen conj n) true))
                   d (deploy! env "p" (str "<startEvent id=\"s\" camunda:asyncBefore=\"true\"/>"
                                           (flow "s" "a")
                                           (step "a" "camunda:asyncBefore=\"true\"" "b")
                                           (step "b" "camunda:asyncAfter=\"true\"" "e")
                                           "<endEvent id=\"e\"/>"))
          ;; a long poll: progress comes from notifications
                   _ (with-executor env {:poll-ms 30000}
                       (fn [_]
                         (let [r (start! env d)]
                           (is (await-true #(= "completed" (status env r))))
                           (is (= ["a" "b"] @seen))
                           (is (= 3 (count (completions env))))
                           (is (empty? (job-rows env))))))])))

(deftest retries-and-incidents
  (each-kind env
             (let [ok (atom false)
                   calls (atom 0)
                   _ (reset! (:probe env) (fn [_ _] (swap! calls inc) (when-not @ok (throw (ex-info "boom" {}))) true))
                   d (deploy! env "p" (str "<startEvent id=\"s\"/>" (flow "s" "a")
                                           (step "a" "camunda:asyncBefore=\"true\"" "e") "<endEvent id=\"e\"/>"))]
               (with-executor env {}
                 (fn [_]
                   (let [r (start! env d)
                         _ (is (await-true #(seq (open-incidents env))))
                         [j] (job-rows env r)
                         id (:job_id j)]
                     (is (= [0 3] [(:retries j) @calls]))
                     (is (= "boom" (:error_message j)))
                     (is (= "a" (:process_step_id (first (open-incidents env)))))
                     (is (re-find #"boom" (job/stacktrace (:jobs env) id)))
                     (is (thrown? Exception (job/execute-now! (:jobs env) id)))
                     (reset! ok true)
                     (job/set-retries! (:jobs env) id 1 {})
                     (is (await-true #(= "completed" (status env r))))
                     (is (empty? (open-incidents env))))))
               (testing "retry cycle delays the next attempt"
                 (reset! ok false)
                 (let [d (deploy! env "c" (str "<startEvent id=\"s\"/>" (flow "s" "a")
                                               (step "a" "camunda:asyncBefore=\"true\"" "e" (cycle-ext "R3/PT1H"))
                                               "<endEvent id=\"e\"/>"))
                       r (start! env d)]
                   (with-executor env {}
                     (fn [_]
                       (is (await-true #(= 2 (:retries (first (job-rows env r))))))
                       (let [j (first (job-rows env r))]
                         (is (.isAfter ^Instant (instant (:due_at j)) (.plusSeconds (Instant/now) 3500)))
                         (is (nil? (:lock_owner j))))))
                   (testing "set due date makes it run now"
                     (reset! ok true)
                     (job/set-due-date! (:jobs env) (:job_id (first (job-rows env r))) (Instant/now) {})
                     (with-executor env {}
                       (fn [_] (is (await-true #(= "completed" (status env r))))))))))))

(deftest priorities-and-exclusive
  (each-kind env
             (let [seen (atom [])
                   _ (reset! (:probe env) (fn [_ n] (swap! seen conj n) true))
                   pri (fn [id n] (step id (str "camunda:asyncBefore=\"true\" camunda:jobPriority=\"" n "\"") "j"))
                   d (deploy! env "p" (str "<startEvent id=\"s\"/><parallelGateway id=\"f\"/>" (flow "s" "f")
                                           (flow "f" "a") (flow "f" "b") (flow "f" "c")
                                           (pri "a" 1) (pri "b" 30) (pri "c" 20)
                                           "<parallelGateway id=\"j\"/><endEvent id=\"e\"/>" (flow "j" "e")))
                   r (start! env d)]
               (testing "exclusive: one job of an instance is claimed at a time"
                 (let [ex {:command (:command env) :owner "x" :lock-ms 200}]
                   (is (= 1 (count (#'jobs/claim! ex 3))))
                   (is (= 0 (count (#'jobs/claim! ex 3))))))
               (testing "highest priority first"
                 (Thread/sleep 250)
                 (with-executor env {:concurrency 1}
                   (fn [_]
                     (is (await-true #(= "completed" (status env r))))
                     (is (= ["b" "c" "a"] @seen))))))))

(deftest timers-fire
  (each-kind env
             (let [d (deploy! env "p" (str "<startEvent id=\"s\"/><intermediateCatchEvent id=\"w\">"
                                           (timer-event "timeDuration" "PT1S") "</intermediateCatchEvent>"
                                           "<userTask id=\"u\"/>"
                                           "<boundaryEvent id=\"t\" attachedToRef=\"u\" cancelActivity=\"false\">"
                                           (timer-event "timeCycle" "R2/PT1S") "</boundaryEvent>"
                                           "<endEvent id=\"e\"/><endEvent id=\"e2\"/>"
                                           (flow "s" "w") (flow "w" "u") (flow "u" "e") (flow "t" "e2")))]
               (with-executor env {}
                 (fn [_]
                   (let [r (start! env d)]
                     (is (await-true #(= 3 (count (completions env)))))
                     (is (empty? (job-rows env r)))
                     (is (= "active" (status env r)))))))))

(deftest suspended-jobs-do-not-fire
  (each-kind env
             (let [d (deploy! env "p" (str "<startEvent id=\"s\"/><intermediateCatchEvent id=\"w\">"
                                           (timer-event "timeDuration" "PT0.5S") "</intermediateCatchEvent>"
                                           "<endEvent id=\"e\"/>" (flow "s" "w") (flow "w" "e")))
                   by-run (start! env d)
                   by-job (start! env d)
                   id (:job_id (first (job-rows env by-job)))]
               (cmd/execute! (:command env) by-run {:type :run/suspend})
               (job/set-suspended! (:jobs env) id true {})
               (with-executor env {}
                 (fn [_]
                   (Thread/sleep 1500)
                   (is (= 2 (count (job-rows env))))
                   (cmd/execute! (:command env) by-run {:type :run/activate})
                   (job/set-suspended! (:jobs env) id false {})
                   (is (await-true #(empty? (job-rows env)))))))))

(deftest timer-start-events
  (each-kind env
             (let [start (fn [cycle] (str "<startEvent id=\"s\">" (timer-event "timeCycle" cycle) "</startEvent>"
                                          "<userTask id=\"u\"/><intermediateCatchEvent id=\"w\">"
                                          (timer-event "timeDuration" "PT1H") "</intermediateCatchEvent>"
                                          "<endEvent id=\"e\"/>" (flow "s" "u") (flow "u" "w") (flow "w" "e")))
                   runs #(q (:admin env) "SELECT run_id, definition_id FROM wf.runs")
                   d1 (deploy! env "p" (start "R2/PT1H"))
                   [j1] (job-rows env)]
               (is (= [d1 nil "s" "timer"] ((juxt :definition_id :run_id :process_step_id :kind) j1)))
               (testing "executing the start job starts a run and arms the next cycle"
                 (job/execute-now! (:jobs env) (:job_id j1))
                 (is (= [d1] (map :definition_id (runs))))
                 (let [[j2] (job-rows env)]
                   (is (not= (:job_id j1) (:job_id j2)))
                   (is (= d1 (:definition_id j2)))))
               (testing "a new version supersedes the start timers, not the jobs of runs"
                 (let [r (:run_id (first (runs)))
                       _ (cmd/execute! (:command env) r
                                       {:type :step/complete
                                        :step-id (:step_id (first (q (:admin env) "SELECT step_id FROM wf.tasks WHERE open")))})
                       [old] (job-rows env r)
                       d2 (deploy! env "p" (start "R2/PT1S"))]
                   (is (= #{[r d1] [nil d2]} (set (map (juxt :run_id :definition_id) (job-rows env)))))
                   (is (= old (first (job-rows env r))))
                   (testing "not while the definition is suspended"
                     (definition/set-suspended! (:definitions env) [(definition/latest (:definitions env) "p")] true {})
                     (with-executor env {}
                       (fn [_]
                         (Thread/sleep 1500)
                         (is (= 1 (count (runs))))
                         (definition/set-suspended! (:definitions env) [(definition/latest (:definitions env) "p")] false {})
                         (is (await-true #(= 3 (count (runs)))))

                         (is (await-true #(= 1 (count (job-rows env)))))))))))))

(deftest a-stalled-job-cannot-commit
  (each-kind env
             (let [calls (atom 0)
                   _ (reset! (:probe env) (fn [_ _] (when (= 1 (swap! calls inc)) (Thread/sleep 1500)) true))
                   d (deploy! env "p" (str "<startEvent id=\"s\"/>" (flow "s" "a")
                                           (step "a" "camunda:asyncBefore=\"true\"" "e") "<endEvent id=\"e\"/>"))
                   r (start! env d)]
               (with-executor env {:lock-ms 500}
                 (fn [_]
                   (is (await-true #(= 1 @calls)))
                   (with-executor env {:lock-ms 5000}
                     (fn [_]
                       (is (await-true #(= "completed" (status env r))))))))
               (is (= 2 @calls))
               (is (= [1] (vals (completions env))))
               (is (empty? (open-incidents env))))))

(deftest nodes-die-without-losing-or-repeating-jobs
  (each-kind env
             (let [_ (reset! (:probe env) (fn [_ _] (Thread/sleep (long (rand-int 40))) true))
                   a "camunda:asyncBefore=\"true\""
                   d (deploy! env "p" (str "<startEvent id=\"s\"/><parallelGateway id=\"f\"/>" (flow "s" "f")
                                           (flow "f" "a") (flow "f" "b") (step "a" a "j") (step "b" a "j")
                                           "<parallelGateway id=\"j\"/>" (flow "j" "c")
                                           (step "c" (str a " camunda:exclusive=\"false\"") "e")
                                           "<endEvent id=\"e\"/>"))
                   runs (vec (repeatedly 40 #(start! env d)))
                   node (fn [] (let [ds (pool (:cfg env))]
                                 {:ds ds :ex (jobs/start! (command-service env ds)
                                                          {:poll-ms 50 :lock-ms 3000 :concurrency 3
                                                           :listen (:cfg env)})}))
                   nodes (atom (vec (repeatedly 3 node)))
                   kill! (fn [i]
                           (let [{:keys [ds ex]} (nth @nodes i)]
                             (jobs/kill! ex)
                             (.close ^HikariDataSource ds)))]
               (try
                 (dotimes [_ 3]
                   (Thread/sleep (long (+ 100 (rand-int 300))))
                   (let [i (rand-int 3)]
                     (kill! i)
                     (swap! nodes assoc i (node))))
                 (is (await-true #(every? (fn [r] (= "completed" (status env r))) runs))
                     (pr-str (frequencies (map #(status env %) runs)) (take 3 (job-rows env))))
                 (is (empty? (job-rows env)))
                 (is (empty? (open-incidents env)))
                 (let [done (completions env)]
                   (is (= 120 (count done)))
                   (is (every? #{1} (vals done))))
                 (finally
                   (doseq [{:keys [ds ex]} @nodes]
                     (jobs/stop! ex)
                     (.close ^HikariDataSource ds)))))))

(def calls (atom []))

(defn- tx-free
  [_]
  (swap! calls conj :detached)
  (when (= 1 (count (filter #{:detached} @calls)))
    (throw (ex-info "first try fails" {})))
  {:variables {:done true}})

(def registry {:delegates {"slow" {:fn #'tx-free :mode :detached}}})

(deftest detached-handlers
  (each-kind env
             (reset! calls [])
             (let [command (cmd/service {:ds (:ds env) :kind (:kind env) :handlers registry
                                         :load-model (deploy/model-loader (:kind env))
                                         :project! @(requiring-resolve 'wf.projection/project!)})
                   env (assoc env :command command
                              :deploy (deploy/service {:ds (:ds env) :kind (:kind env) :command command
                                                       :handlers registry}))
                   task (fn [attrs] (str "<startEvent id=\"s\"/>" (flow "s" "a")
                                         "<serviceTask id=\"a\" camunda:class=\"slow\" " attrs "/>"
                                         (flow "a" "u") "<userTask id=\"u\"/>"))]
               (testing "only on an asyncBefore activity"
                 (is (= :deploy/invalid
                        (try (deploy! env "bad" (task "")) nil
                             (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
               (let [d (deploy! env "p" (task "camunda:asyncBefore=\"true\""))]
                 (with-executor env {}
                   (fn [_]
                     (let [r (start! env d)]
                       (is (await-true #(seq (q (:admin env) "SELECT 1 FROM wf.tasks WHERE run_id = ?" r))))
                       (is (= [:detached :detached] @calls) "failed once, then retried")
                       (is (empty? (job-rows env r)))
                       (is (= ["done"] (map :name (q (:admin env) "SELECT name FROM wf.variables WHERE run_id = ?" r))))))))
               (testing "an external send task keeps its activity type"
                 (let [d (deploy! env "x" (str "<startEvent id=\"s\"/>" (flow "s" "t")
                                               "<sendTask id=\"t\" camunda:type=\"external\" camunda:topic=\"x\"/>"))
                       r (start! env d)]
                   (is (= ["sendTask"]
                          (map :step_type (q (:admin env) "SELECT step_type FROM wf.steps WHERE run_id = ? AND process_step_id = 't'" r)))))))))

(deftest async-connector-calls-outside-the-transaction
  (each-kind env
             (let [run (promise)
          ;; writing to the run from inside the request needs its lock to be free
                   server (stub/serve (fn [_]
                                        (cmd/execute! (:command env) @run
                                                      {:type :variables/set :variables {"during" {:type :boolean :value true}}})
                                        {:body "ok"}))]
               (try
                 (let [d (deploy! env "http" (str "<startEvent id=\"s\"/>
<serviceTask id=\"a\" camunda:asyncBefore=\"true\"><extensionElements><camunda:connector>
<camunda:inputOutput><camunda:inputParameter name=\"url\">" (:url server) "</camunda:inputParameter>
<camunda:inputParameter name=\"method\">GET</camunda:inputParameter>
<camunda:outputParameter name=\"body\">${response}</camunda:outputParameter></camunda:inputOutput>
<camunda:connectorId>http-connector</camunda:connectorId></camunda:connector></extensionElements></serviceTask>
<userTask id=\"u\"/>" (flow "s" "a") (flow "a" "u")))
                       id (start! env d)]
                   (deliver run id)
                   (jobs/execute-now! (:command env) (:job_id (first (job-rows env id))))
                   (is (= 1 (count @(:requests server))))
                   (is (empty? (job-rows env id)))
                   (is (= #{"during" "body"}
                          (set (map :name (q (:admin env) "SELECT name FROM wf.variables WHERE run_id = ?" id))))))
                 (finally ((:stop server)))))))
