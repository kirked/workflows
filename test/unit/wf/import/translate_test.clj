(ns wf.import.translate-test
  "Pure parts of the importer: ids, permission masks and variable values."
  (:require [clojure.test :refer [deftest is testing]]
            [wf.import.identity :as identity]
            [wf.import.ids :as ids]
            [wf.import.tree :as tree]))

(deftest ids-are-stable
  (is (= (ids/uuid "abc") (ids/uuid "abc")))
  (is (not= (ids/uuid "1") (ids/uuid "2")))
  (testing "a definition id is keyed by its last part"
    (is (= (ids/definition-uuid "p:1:xyz") (ids/definition-uuid "other:9:xyz"))))
  (is (= (ids/derived "step" "a" "b") (ids/derived "step" "a" "b")))
  (is (not= (ids/derived "step" "a" "b") (ids/derived "step" "a" "c"))))

(deftest permission-masks
  (is (= [#{:all} []] (identity/permissions 0 Integer/MAX_VALUE)))
  (is (= [#{:none} []] (identity/permissions 0 0)))
  (testing "a bit of an unknown resource type is reported, not dropped"
    (let [[perms unknown] (identity/permissions 9999 2)]
      (is (empty? perms))
      (is (seq unknown)))))

(deftest variable-values
  (is (= [:ok {:type :string :value "a"}] (tree/value {:type "string" :text "a"} {})))
  (is (= [:ok {:type :integer :value 3}] (tree/value {:type "integer" :long 3} {})))
  (is (= [:ok {:type :boolean :value true}] (tree/value {:type "boolean" :long 1} {})))
  (is (= [:ok {:type :null :value nil}] (tree/value {:type "null"} {})))
  (testing "values that cannot be carried are skipped with a reason"
    (is (= :skip (first (tree/value {:type "serializable" :bytearray-id "b"} {"b" (byte-array 1)}))))
    (is (= :skip (first (tree/value {:type "file"} {}))))
    (is (= :skip (first (tree/value {:type "mystery"} {}))))))
