;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.call-test
  "Call activities and signal throws across runs, on H2 and, with Docker, PostgreSQL."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.projection :as projection]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db]))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 4}))]
        (migrate/migrate! kind ds)
        (let [command (cmd/service {:ds ds :kind kind :project! projection/project!
                                    :load-model (deploy/model-loader kind)})]
          (f {:ds ds :command command
              :deploy (deploy/service {:ds ds :kind kind :command command})})))
      (finally (stop)))))

(defn- deploy!
  [env & models]
  (->> (deploy/deploy! (:deploy env)
                       {:name "call"
                        :resources (for [m models]
                                     {:name (str m ".bpmn")
                                      :bytes (java.nio.file.Files/readAllBytes
                                              (.toPath (io/file "test/differential/models"
                                                                (str m ".bpmn"))))})})
       :definitions
       (into {} (map (juxt :model-key :definition-id)))))

(defn- start!
  [env definition-id variables]
  (:run-id (cmd/execute! (:command env) nil
                         {:type :run/start :definition-id definition-id :variables variables})))

(defn- q
  [env sql]
  (jdbc/execute! (:ds env) [sql] {:builder-fn rs/as-unqualified-lower-maps}))

(defn- runs
  "[definition-key status] of every run, oldest first."
  [env]
  (mapv (juxt :model_key :status)
        (q env (str "SELECT d.model_key, r.status FROM wf.runs r JOIN wf.definitions d"
                    " ON d.definition_id = r.definition_id ORDER BY r.run_id"))))

(defn- string
  [s]
  {:type :string :value s})

(deftest call-and-cancel
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (let [d (deploy! env "ca-child" "ca-all")]
            (testing "an error end in the called process is caught by the caller"
              (start! env (d "caAll") {"mode" (string "error")})
              (is (= [["caAll" "active"] ["caChild" "terminated-externally"]] (runs env)))
              (is (= ["caught"] (mapv :process_step_id
                                      (q env "SELECT process_step_id FROM wf.jobs")))))))))
    (testing (str (name kind) " cancellation")
      (with-env kind
        (fn [env]
          (let [d (deploy! env "ca-child" "ca-all")
                parent (start! env (d "caAll") {"mode" (string "work")})]
            (is (= [["caAll" "active"] ["caChild" "active"]] (runs env)))
            (cmd/execute! (:command env) parent {:type :run/cancel :reason "test"})
            (is (= [["caAll" "terminated-externally"] ["caChild" "terminated-externally"]] (runs env)))
            (is (empty? (q env "SELECT run_id FROM wf.steps WHERE open")))
            (is (empty? (q env "SELECT job_id FROM wf.jobs")))))))))

(deftest signal-throw-reaches-other-runs
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (let [d (deploy! env "cov-swait" "cov-sthrow" "cov-sstart")
                _ (start! env (d "covSwait") {})
                thrower (start! env (d "covSthrow") {"v" {:type :integer :value 1}})
                step (:step_id (first (q env "SELECT step_id FROM wf.steps WHERE open AND process_step_id = 'p'")))]
            (cmd/execute! (:command env) thrower {:type :step/complete :step-id step})
            (is (= #{"a" "b" "q"}
                   (set (map :process_step_id (q env "SELECT process_step_id FROM wf.jobs")))))
            (is (= [["covSwait" "active"] ["covSthrow" "active"] ["covSstart" "active"]] (runs env)))
            (is (empty? (q env "SELECT subscription_id FROM wf.subscriptions WHERE run_id IS NOT NULL")))))))))
