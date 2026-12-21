;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.command-test
  "Command service on H2 and, with Docker, PostgreSQL 16 under the restricted service role."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.bpmn.parse :as parse]
            [wf.engine.driver :as d]
            [wf.engine.evolve :as evolve]
            [wf.service.command :as cmd]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)
           (java.sql SQLException)
           (java.time OffsetDateTime ZoneOffset)
           (java.util.concurrent CountDownLatch)))

(defn- load-model
  [n]
  (first (parse/parse (java.nio.file.Files/readAllBytes
                       (.toPath (io/file "test/models/engine" (str n ".bpmn")))))))

(defn- q
  [c sql & ps]
  (jdbc/execute! c (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

;;; Minimal stand-in for wf.projection: just the runs row the service locks on.
(defn- project!
  [tx {:keys [run-id root-id period events state-after]}]
  (let [e1 (first events)
        end (some #(when (= :run/ended (:type %)) %) events)
        last-seq (:seq (peek events))]
    (when (= :run/started (:type e1))
      (jdbc/execute! tx ["INSERT INTO wf.runs (run_id, open, period, root_id, definition_id, status,
                          started_at, seq) VALUES (?, true, ?, ?, ?, 'active', ?, ?)"
                         run-id period root-id (:definition/id state-after)
                         (.atOffset (:at e1) ZoneOffset/UTC) last-seq]))
    (if end
      (jdbc/execute! tx ["UPDATE wf.runs SET open = false, status = ?, seq = ? WHERE run_id = ? AND open"
                         (name (:status (:data end))) last-seq run-id])
      (jdbc/execute! tx ["UPDATE wf.runs SET seq = ? WHERE run_id = ? AND open" last-seq run-id]))))

(defn- service-ds
  "Pool whose connections run as wf_service on PostgreSQL."
  ^HikariDataSource [cfg]
  (if (= :postgres (:db/kind cfg))
    (let [c (HikariConfig.)]
      (.setJdbcUrl c (:db/url cfg))
      (.setUsername c (:db/user cfg))
      (.setPassword c (:db/password cfg))
      (.setMaximumPoolSize c 12)
      (.setConnectionInitSql c "SET ROLE wf_service")
      (HikariDataSource. c))
    (datasource/open (assoc cfg :db/pool {:max-size 12}))))

(defn- with-env
  "Calls (f env) on a fresh migrated database; env has :ds (service role), :admin, :svc-fn and the
   id of a registered definition."
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)
        cfg (cond-> cfg (= :h2 kind) (update :db/url str ";LOCK_TIMEOUT=60000"))]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (let [def-id (random-uuid)
              dep-id (random-uuid)]
          (jdbc/execute! admin ["INSERT INTO wf.deployments (deployment_id, created_at) VALUES (?, ?)"
                                dep-id (OffsetDateTime/now ZoneOffset/UTC)])
          (jdbc/execute! admin ["INSERT INTO wf.definitions (definition_id, kind, model_key, version,
                                 deployment_id, file_id) VALUES (?, 'process', 'm', 1, ?, ?)"
                                def-id dep-id (random-uuid)])
          (with-open [ds (service-ds cfg)]
            (f {:kind kind :ds ds :admin admin :definition-id def-id
                :svc (fn [opts]
                       (cmd/service (merge {:ds ds :kind kind :project! project!
                                            :load-model (fn [_ _] (load-model "parallel"))}
                                           opts)))}))))
      (finally (stop)))))

(defn- read-stream
  [{:keys [kind admin]} run-id]
  (let [st (events/store kind)
        period (:period (events/find-run st admin run-id))]
    (events/stream-events st admin period run-id)))

(defn- assert-stream!
  [env run-id]
  (let [es (read-stream env run-id)]
    (is (= (range 1 (inc (count es))) (map :seq es)) "gapless from 1")
    (is (:ok (chain/verify-stream es)) (pr-str (chain/verify-stream es)))
    (is (every? #(and (:root-id %) (:recorded-at %)) es))
    es))

(defn- start!
  [svc env]
  (cmd/execute! svc nil {:type :run/start :definition-id (:definition-id env)}))

(defn- waiting
  [r pstep]
  (vec (sort (keep (fn [[id t]] (when (= pstep (:process-step t)) id)) (:tokens (:state r))))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-env kind f))))

(deftest start-and-complete
  (run-kinds
   (fn [env]
     (let [svc ((:svc env) {})
           r (start! svc env)
           run-id (:run-id r)
           [a] (waiting r "a")
           [b] (waiting r "b")]
       (is (= :active (:run/status (:state r))))
       (is (= (= :postgres (:kind env)) (some? (:txid r))))
       (let [r2 (cmd/execute! svc run-id {:type :step/complete :step-id a})
             r3 (cmd/execute! svc run-id {:type :step/complete :step-id b :actor "ann"})
             [after] (waiting r3 "after")
             r4 (cmd/execute! svc run-id {:type :step/complete :step-id after})]
         (is (= :completed (:run/status (:state r4))))
         (is (= 4 (count (set (map :op-id (mapcat :events [r r2 r3 r4]))))))
         (let [es (assert-stream! env run-id)]
           (is (= :run/ended (:type (peek es))))
           (is (= "ann" (:actor (first (filter #(= (:op-id r3) (:op-id %)) es)))))
           (is (= [(:state r4)] [(reduce evolve/evolve nil es)]))
           (testing "recorded-at and root-id are hashed"
             (is (not (:ok (chain/verify-stream (update-in es [1 :recorded-at] #(.plusSeconds ^java.time.Instant % 1))))))
             (is (not (:ok (chain/verify-stream (assoc-in es [1 :root-id] (random-uuid))))))))
         (is (= [{:open false :status "completed"}]
                (map #(select-keys % [:open :status])
                     (q (:admin env) "SELECT open, status FROM wf.runs WHERE run_id = ?" run-id))))
         (testing "command on an ended run fails cleanly"
           (let [n (count (read-stream env run-id))
                 ex (try (cmd/execute! svc run-id {:type :step/complete :step-id after}) nil
                         (catch clojure.lang.ExceptionInfo e e))]
             (is (= :command/run-ended (:type (ex-data ex))))
             (is (= n (count (read-stream env run-id))))))
         (testing "unknown run"
           (let [ex (try (cmd/execute! svc (random-uuid) {:type :step/complete :step-id a}) nil
                         (catch clojure.lang.ExceptionInfo e e))]
             (is (= :command/not-found (:type (ex-data ex)))))))))))

(deftest concurrent-commands-on-one-run
  (run-kinds
   (fn [env]
     (let [svc ((:svc env) {})
           run-id (:run-id (start! svc env))
           threads 8 each 8
           latch (CountDownLatch. 1)
           ops (->> (range threads)
                    (mapv (fn [t]
                            (future
                              (.await latch)
                              (doall (for [i (range each)]
                                       (:op-id (cmd/execute! svc run-id
                                                             {:type :variables/set
                                                              :variables (d/->values {(str "v" t) i})})))))))
                    (#(do (.countDown latch) (mapcat deref %))))
           es (assert-stream! env run-id)
           sets (filter #(= :variable/set (:type %)) es)]
       (is (= (* threads each) (count (set ops))))
       (is (= (* threads each) (count sets)))
       (is (apply distinct? (map :event-id es)))
       (testing "each thread's own variable has an unbroken replaces chain"
         (doseq [t (range threads)
                 :let [vs (filter #(= (str "v" t) (get-in % [:data :name])) sets)]]
           (is (= (map :seq (butlast vs)) (keep #(get-in % [:data :replaces]) (rest vs))))
           (is (= (range each) (map #(get-in % [:data :value :value]) vs)))))))))

(defn- sql-failure
  []
  (SQLException. "could not serialize access" "40001"))

(deftest retry-on-serialization-failure
  (run-kinds
   (fn [env]
     (let [run-id (:run-id (start! ((:svc env) {}) env))
           [a] (waiting {:state (:state (cmd/execute! ((:svc env) {}) run-id
                                                      {:type :variables/set :variables (d/->values {"x" 1})}))} "a")
           calls (atom 0)
           flaky (fn [tx m]
                   (project! tx m)
                   (when (= 1 (swap! calls inc)) (throw (sql-failure))))
           r (cmd/execute! ((:svc env) {:project! flaky}) run-id {:type :step/complete :step-id a})]
       (is (= 2 @calls) "retried once")
       (is (seq (:events r)))
       (assert-stream! env run-id)
       (testing "second failure is not retried"
         (reset! calls 0)
         (let [always (fn [_ _] (swap! calls inc) (throw (sql-failure)))
               ex (try (cmd/execute! ((:svc env) {:project! always}) run-id
                                     {:type :variables/set :variables (d/->values {"y" 1})})
                       nil (catch SQLException e e))]
           (is (some? ex))
           (is (= 2 @calls))
           (assert-stream! env run-id)))
       (testing "other failures are not retried and leave nothing behind"
         (reset! calls 0)
         (let [n (count (read-stream env run-id))
               boom (fn [_ _] (swap! calls inc) (throw (ex-info "boom" {})))]
           (is (thrown? clojure.lang.ExceptionInfo
                        (cmd/execute! ((:svc env) {:project! boom}) run-id
                                      {:type :variables/set :variables (d/->values {"z" 1})})))
           (is (= 1 @calls))
           (is (= n (count (read-stream env run-id))))))))))

(deftest run-ends-while-another-command-waits
  (run-kinds
   (fn [env]
     (let [r (start! ((:svc env) {}) env)
           run-id (:run-id r)
           [a] (waiting r "a")
           [b] (waiting r "b")
           _ (cmd/execute! ((:svc env) {}) run-id {:type :step/complete :step-id a})
           in-tx (promise) release (promise)
           holder (fn [tx m]
                    (project! tx m)
                    (when (some #(= :run/ended (:type %)) (:events m))
                      (deliver in-tx true)
                      @release))
           ender (future (try (cmd/execute! ((:svc env) {:project! holder}) run-id
                                            {:type :run/cancel})
                              (catch Throwable t t)))
           _ @in-tx
           waiter (future (try (cmd/execute! ((:svc env) {}) run-id {:type :step/complete :step-id b})
                               (catch Throwable t t)))]
       (Thread/sleep 500)
       (is (not (realized? waiter)) "blocked on the root lock")
       (deliver release true)
       (is (= :run/ended (-> @ender :events peek :type)))
       (is (= :command/run-ended (:type (ex-data @waiter))))
       (assert-stream! env run-id)))))

(deftest invoke-handler
  (run-kinds
   (fn [env]
     (let [calls (atom [])
           handler (fn [{:keys [method args]} _]
                     (swap! calls conj [method args])
                     (case method "discount" (* 2 (first args)) "vip" true))
           opts {:load-model (fn [_ _] (load-model "bean"))
                 :beans {"pricing" {"discount" 1 "vip" 1}}}
           start {:type :run/start :definition-id (:definition-id env)
                  :variables (d/->values {:amount 4 :who "ann"})}]
       (testing "default handler is an error and rolls back"
         (let [ex (try (cmd/execute! ((:svc env) opts) nil start) nil
                       (catch clojure.lang.ExceptionInfo e e))]
           (is (= :command/no-invoke-handler (:type (ex-data ex))))
           (is (empty? (q (:admin env) "SELECT 1 FROM wf.events")))))
       (testing "injected handler"
         (let [r (cmd/execute! ((:svc env) (assoc opts :invoke-handler handler)) nil start)]
           (is (= :completed (:run/status (:state r))))
           (is (= [["discount" [4]] ["vip" ["ann"]]] @calls))
           (assert-stream! env (:run-id r))))))))

(deftest hooks
  (run-kinds
   (fn [env]
     (let [seen (atom []) notified (atom [])
           project (fn [tx m] (project! tx m) (swap! seen conj m))
           notify! (fn [m] (swap! notified conj m))
           svc ((:svc env) {:project! project :notify! notify!})
           r (start! svc env)]
       (is (= [nil] (map :state-before @seen)))
       (is (= (:state r) (:state-after (first @seen))))
       (is (= (:events r) (:events (first @seen))))
       (is (= [(:op-id r)] (map :op-id @notified)))
       (testing "a failing notify does not fail the command"
         (let [svc ((:svc env) {:notify! (fn [_] (throw (ex-info "x" {})))})]
           (is (seq (:events (cmd/execute! svc (:run-id r)
                                           {:type :variables/set :variables (d/->values {"q" 1})}))))))
       (testing "nothing is notified for a rolled back command"
         (reset! notified [])
         (is (thrown? Exception (cmd/execute! ((:svc env) {:notify! notify! :project! (fn [_ _] (throw (ex-info "x" {})))})
                                              (:run-id r)
                                              {:type :variables/set :variables (d/->values {"q" 2})})))
         (is (empty? @notified)))))))

(deftest ^:docker service-role-cannot-change-events
  (when (some #{:postgres} (test-db/kinds))
    (with-env :postgres
      (fn [env]
        (let [svc ((:svc env) {})
              r (start! svc env)]
          (is (seq (read-stream env (:run-id r))))
          (doseq [stmt ["UPDATE wf.events SET hash = hash"
                        "UPDATE wf.events SET data = NULL"
                        "DELETE FROM wf.events"
                        "TRUNCATE wf.events"]]
            (is (thrown-with-msg? SQLException #"permission denied"
                                  (jdbc/execute! (:ds env) [stmt]))
                stmt))
          (is (seq (read-stream env (:run-id r)))))))))
