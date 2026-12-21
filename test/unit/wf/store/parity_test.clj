;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.parity-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.store.dialect :as dialect]
            [wf.store.sql :as sql]
            [wf.store.storage-spec :as spec]))

(deftest storage-md-parses
  (let [s (spec/load-spec)]
    (is (= 22 (count s)))
    (is (= {:type "uuid" :null? false} (get-in s ["definitions" "definition_id"])))
    (is (= {:type "text" :null? true} (get-in s ["definitions" "tenant_id"])))))

(deftest statements-have-parity
  (is (empty? (spec/statement-problems))))

(deftest migration-ids-match
  (is (empty? (spec/migration-problems))))

(deftest both-dialects-load-in-one-jvm
  (let [pg (sql/load-statements :postgres)
        h2 (sql/load-statements :h2)]
    (is (= (set (keys pg)) (set (keys h2))))
    (is (contains? pg :ping))
    (is (contains? pg :db-version))))

(deftest unknown-kind-refused
  (is (thrown? clojure.lang.ExceptionInfo (dialect/sql-dirs :mysql))))

(deftest checker-detects-drift
  (let [spec {"t" {"a" {:type "uuid" :null? false} "b" {:type "text" :null? true}}}
        ok   {"t" {"a" {:null? false} "b" {:null? true}}}]
    (is (empty? (spec/schema-problems spec ok {:complete? true})))
    (is (empty? (spec/schema-problems spec {} {:complete? false})))
    (testing "missing table"
      (is (seq (spec/schema-problems spec {} {:complete? true}))))
    (testing "extra table, extra column, wrong nullability"
      (is (seq (spec/schema-problems spec (assoc ok "u" {}) {})))
      (is (seq (spec/schema-problems spec (assoc-in ok ["t" "c"] {:null? true}) {})))
      (is (seq (spec/schema-problems spec (assoc-in ok ["t" "a" :null?] true) {}))))))
