;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.migrate-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.sql :as sql]
            [wf.store.storage-spec :as spec]
            [wf.store.test-db :as test-db]))

(defmacro ^:private with-db [[ds kind cfg] & body]
  `(let [[~cfg stop#] (test-db/fresh-db ~kind)]
     (try
       (with-open [~ds (datasource/open ~cfg)] ~@body)
       (finally (stop#)))))

(deftest migrate-and-check
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-db [ds kind _cfg]
        (is (= (migrate/migration-ids kind) (migrate/migrate! kind ds)))
        (testing "second run is a no-op"
          (is (= [] (migrate/migrate! kind ds))))
        (testing "statements run"
          (let [stmts (sql/load-statements kind)]
            (is (= {:ok 1} (sql/call stmts :ping ds {})))
            (is (string? (:version (sql/call stmts :db-version ds {}))))))
        (testing "tables match STORAGE.md"
          (is (empty? (spec/schema-problems (spec/load-spec) (spec/live-schema ds)
                                            {:complete? true}))))
        (testing "schemas"
          (is (= (case kind :postgres #{"wf" "wf_part"} :h2 #{"wf"})
                 (into #{}
                       (map (comp str/lower-case :schema_name))
                       (jdbc/execute! ds ["SELECT schema_name FROM information_schema.schemata
                                           WHERE lower(schema_name) IN ('wf', 'wf_part')"]
                                      {:builder-fn rs/as-unqualified-lower-maps})))))))))

(deftest ^:docker postgres-roles-and-concurrent-start
  (when (some #{:postgres} (test-db/kinds))
    (with-db [ds :postgres cfg]
      (let [applied (->> (repeatedly 4 #(future (with-open [d (datasource/open cfg)]
                                                  (migrate/migrate! :postgres d))))
                         doall (mapcat deref))]
        (testing "each migration applied exactly once across four nodes"
          (is (= (migrate/migration-ids :postgres) (vec (sort applied)))))
        (testing "roles"
          (is (= #{"wf_owner" "wf_service" "wf_maintenance"}
                 (into #{} (map :rolname)
                       (jdbc/execute! ds ["SELECT rolname FROM pg_roles WHERE rolname LIKE 'wf\\_%'"]
                                      {:builder-fn rs/as-unqualified-lower-maps})))))
        (testing "schema owner"
          (is (= #{"wf_owner"}
                 (into #{} (map :schema_owner)
                       (jdbc/execute! ds ["SELECT schema_owner FROM information_schema.schemata
                                           WHERE schema_name IN ('wf', 'wf_part')"]
                                      {:builder-fn rs/as-unqualified-lower-maps})))))))))
