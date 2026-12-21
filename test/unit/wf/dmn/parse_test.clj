;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.dmn.parse-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [wf.dmn.parse :as p]
            [wf.schema.dmn :as schema]
            [wf.xml :as xml]))

(defn- load-model
  [n]
  (p/parse (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models/dmn" n)))))

(defn- kinds
  [ms k]
  (set (map :kind (get ms k))))

(deftest all-fixtures-validate
  (doseq [n ["discount.dmn" "policies.dmn" "languages.dmn" "broken.dmn" "modeler.dmn"]]
    (testing n (is (nil? (schema/explain (load-model n)))))))

(deftest discount
  (let [m (load-model "discount.dmn")
        d (get-in m [:decisions "discount"])
        t (:table d)]
    (is (= "1.3" (:dmn/version m)))
    (is (empty? (:errors m)))
    (is (empty? (:unsupported m)))
    (is (= "P30D" (:history-ttl d)))
    (is (= "v2" (:version-tag d)))
    (is (= {:decisions ["tier"] :inputs ["amountIn"] :knowledge []} (:requires d)))
    (is (= :first (:hit-policy t)))
    (is (= "amount" (-> t :inputs first :expr :text)))
    (is (= "number" (-> t :inputs first :type-ref)))
    (is (= "\"gold\",\"silver\"" (-> t :inputs second :allowed-values)))
    (is (= "pct" (-> t :outputs first :name)))
    (is (= [">= 100" "\"gold\""] (mapv :text (-> t :rules first :inputs))))
    (is (= [nil "-"] (mapv :text (-> t :rules second :inputs))))
    (is (vector? (-> t :rules first :loc)))
    (is (= :literal (get-in m [:decisions "tier" :kind])))
    (is (= "string" (get-in m [:decisions "tier" :variable :type-ref])))
    (is (= ["discount" "tier"] (:decision-order m)))
    (is (= "integer" (get-in m [:item-definitions "Customer" :components 0 :type-ref])))
    (is (= "amount" (-> m :input-data first :name)))))

(deftest hit-policies
  (let [m (load-model "policies.dmn")
        hp #(get-in m [:decisions % :table :hit-policy])]
    (is (= [:unique :any :rule-order :collect :collect :priority :output-order :unique]
           (map hp ["u" "any" "ro" "sum" "cnt" "prio" "oo" "dflt"])))
    (is (= :sum (get-in m [:decisions "sum" :table :aggregation])))
    (is (= :count (get-in m [:decisions "cnt" :table :aggregation])))
    (is (empty? (:errors m)))
    (is (= #{"prio" "oo"} (set (keep :decision (:unsupported m)))))
    (is (= #{:hit-policy} (kinds m :unsupported)))))

(deftest languages
  (let [m (load-model "languages.dmn")]
    (is (= "1.1" (:dmn/version m)))
    (is (empty? (:errors m)))
    (is (= #{:expression-language :decision-logic :business-knowledge-model}
           (kinds m :unsupported)))
    (is (= #{"groovy" "javascript"}
           (set (keep :language (filter #(= :expression-language (:kind %)) (:unsupported m))))))
    (is (= :juel (-> m :decisions (get "j") :table :inputs first :expr :lang)))
    (is (= :unsupported (get-in m [:decisions "ctx" :kind])))))

(deftest errors-recorded-with-locations
  (let [m (load-model "broken.dmn")
        errs (:errors m)
        of #(filter (comp #{%} :kind) errs)]
    (is (= #{:cycle :dangling-requirement :feel-parse :el-parse :hit-policy :rule-arity}
           (kinds m :errors)))
    (is (every? :loc errs))
    (is (= 3 (count (of :feel-parse))))
    (is (some :position (of :feel-parse)))
    (is (= 1 (count (of :el-parse))))
    (is (= "BOGUS" (:value (first (of :hit-policy)))))))

(deftest hostile-and-foreign-input
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not DMN"
                        (p/parse (.getBytes "<definitions xmlns=\"urn:x\"/>"))))
  (is (= :dtd (:reason (ex-data (try (p/parse (.getBytes "<!DOCTYPE a><a/>"))
                                     (catch clojure.lang.ExceptionInfo e e)))))))

(deftest modeler-namespace
  (let [m (load-model "modeler.dmn")
        t (get-in m [:decisions "plan" :table])]
    (is (= "1.1" (:dmn/version m)))
    (is (empty? (:errors m)))
    (is (empty? (:unsupported m)))
    (is (= :unique (:hit-policy t)))
    (is (= 3 (count (:rules t))))
    (is (= :juel (-> t :rules first :inputs first :lang)))))
