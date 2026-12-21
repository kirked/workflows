;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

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

(deftest file-variables
  (let [row {:type "file" :text "a.txt" :text2 "text/plain#UTF-8" :bytearray-id "b"}
        owner (ids/uuid "run")
        [st v f] (tree/value row {"b" (.getBytes "hello" "UTF-8")} {:owner owner})]
    (is (= :ok st))
    (is (= {:type :file :filename "a.txt" :mime "text/plain" :encoding "UTF-8" :size 5} (dissoc v :ref :sha256)))
    (is (= (:ref v) (:file-id f)))
    (is (= owner (:owner-id f)))
    (is (= "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824" (:sha256 v)))
    (is (= "hello" (String. ^bytes (:content f) "UTF-8"))))
  (testing "no mime type or encoding"
    (let [[_ v f] (tree/value {:type "file" :text "x" :text2 "#" :bytearray-id "b"} {"b" (byte-array 1)} {})]
      (is (not (contains? v :mime)))
      (is (nil? (:mime f)))))
  (testing "a file over the limit is skipped"
    (let [[st reason] (tree/value {:type "file" :text "big" :bytearray-id "b"} {"b" (byte-array 11)}
                                  {:max-bytes 10})]
      (is (= :skip st))
      (is (re-find #"over the limit of 10" reason)))))
