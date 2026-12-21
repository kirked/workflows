;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.preflight-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [wf.import.preflight :as pf]
            [wf.import.preflight.db :as db])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- tmp-dir
  []
  (str (Files/createTempDirectory "pf" (make-array FileAttribute 0))))

(defn- one
  [xs k v]
  (first (filter #(= v (get % k)) xs)))

(deftest directory-scan
  (let [out (tmp-dir)
        r (pf/preflight {:dir "test/models" :out out})]
    (testing "definitions"
      (is (= 0 (:rejected (:summary r))))
      (is (pos? (:bpmn (:summary r))))
      (is (pos? (:dmn (:summary r)))))
    (testing "unsupported and camunda 8"
      (is (= ["unsupported.bpmn"] (:defs (one (:unsupported r) :kind :complex-gateway))))
      (is (= ["unsupported.bpmn"] (:defs (:camunda8 r)))))
    (testing "scripts by language include FEEL, groovy and DMN cells"
      (is (every? (set (map :language (:scripts r))) [:feel :groovy :javascript]))
      (is (some #{"dmn/languages.dmn"} (:defs (one (:scripts r) :language :groovy)))))
    (testing "delegates and beans with argument counts"
      (let [b (one (:delegates r) :name "a.B")]
        (is (= [:class] (:via b)))
        (is (<= 2 (:usages b))))
      (is (= [:delegate-expression] (:via (one (:delegates r) :name "bean"))))
      (is (= [2] (:arities (one (:beans r) :method "go")))))
    (testing "DMN JUEL input and output entries are scanned; value methods are not beans"
      (is (= ["dmn/modeler.dmn"] (:defs (one (:beans r) :method "known"))))
      (is (= ["dmn/modeler.dmn"] (:defs (one (:beans r) :method "title"))))
      (is (empty? (filter #(= "matches" (:method %)) (:beans r)))))
    (testing "forms"
      (is (= ["tasks.bpmn"] (:defs (one (:forms r) :value "app:start.html")))))
    (testing "unparseable expressions"
      (is (some #(and (= "invalid/bad-expressions.bpmn" (:def %)) (:unparseable? %))
                (:expression-problems r))))
    (testing "no database facts"
      (is (nil? (:open-runs (:summary r))))
      (is (nil? (:tenants r))))
    (testing "files"
      (is (= (:summary r) (:summary (edn/read-string (slurp (io/file out "preflight.edn"))))))
      (let [reg (edn/read-string (slurp (io/file out "handlers.skeleton.edn")))]
        (is (= {:fn nil} (get-in reg [:delegates "a.B"])))
        (is (contains? (get-in reg [:beans "bean"]) "go"))
        (is (nil? (get-in reg [:beans "bean" "go"]))))
      (let [md (slurp (io/file out "preflight.md"))]
        (is (str/includes? md "## Bean methods"))
        (is (not (re-find #"[–—]" md)))))))

(deftest unreadable-file-is-reported
  (let [d (tmp-dir)]
    (spit (io/file d "bad.bpmn") "<not-closed")
    (spit (io/file d "xxe.dmn") "<!DOCTYPE a [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><a>&e;</a>")
    (let [r (pf/preflight {:dir d})]
      (is (= 2 (:rejected (:summary r))))
      (is (= #{"bad.bpmn" "xxe.dmn"} (set (map :def (:unparseable-files r))))))))

(deftest usage-needs-a-source
  (is (thrown? clojure.lang.ExceptionInfo (pf/preflight {}))))

;;; Camunda 7 database (H2 with an excerpt of the 7.24 schema)

(defn- statements
  []
  (->> (str/split (slurp "test/models/camunda7/h2-schema.sql") #";\s*\n")
       (map #(str/join "\n" (remove (fn [l] (str/starts-with? l "--")) (str/split-lines %))))
       (remove str/blank?)))

(defn- bytes-of
  [f]
  (.getBytes ^String (slurp (str "test/models/" f)) "UTF-8"))

(defn- seed!
  [c]
  (doseq [s (statements)] (jdbc/execute! c [s]))
  (let [ins (fn [t m] (jdbc/execute! c (into [(str "INSERT INTO " t " (" (str/join "," (map name (keys m)))
                                                   ") VALUES (" (str/join "," (repeat (count m) "?")) ")")]
                                             (vals m))))]
    (ins "ACT_RE_DEPLOYMENT" {:ID_ "100" :NAME_ "d1"})
    (ins "ACT_RE_DEPLOYMENT" {:ID_ "1b9c4e0e-6c4e-4f43-9b64-0a1d5ad9a001" :NAME_ "d2" :TENANT_ID_ "acme"})
    (ins "ACT_GE_BYTEARRAY" {:ID_ "b1" :NAME_ "tasks.bpmn" :DEPLOYMENT_ID_ "100" :BYTES_ (bytes-of "tasks.bpmn")})
    (ins "ACT_GE_BYTEARRAY" {:ID_ "b2" :NAME_ "discount.dmn" :DEPLOYMENT_ID_ "100"
                             :BYTES_ (bytes-of "dmn/discount.dmn")})
    (ins "ACT_GE_BYTEARRAY" {:ID_ "b3" :NAME_ "unsupported.bpmn"
                             :DEPLOYMENT_ID_ "1b9c4e0e-6c4e-4f43-9b64-0a1d5ad9a001"
                             :BYTES_ (bytes-of "unsupported.bpmn")})
    (ins "ACT_RE_PROCDEF" {:ID_ "tasks:1:101" :KEY_ "tasks" :VERSION_ 1 :DEPLOYMENT_ID_ "100"
                           :RESOURCE_NAME_ "tasks.bpmn"})
    (ins "ACT_RE_PROCDEF" {:ID_ "unsup:2:1b9c4e0e-6c4e-4f43-9b64-0a1d5ad9a002" :KEY_ "unsup" :VERSION_ 2
                           :DEPLOYMENT_ID_ "1b9c4e0e-6c4e-4f43-9b64-0a1d5ad9a001"
                           :RESOURCE_NAME_ "unsupported.bpmn" :TENANT_ID_ "acme"})
    (ins "ACT_RE_DECISION_DEF" {:ID_ "dec:1:102" :KEY_ "discount" :VERSION_ 1 :DEPLOYMENT_ID_ "100"
                                :RESOURCE_NAME_ "discount.dmn"})
    ;; three open runs of tasks, one child execution that must not count
    (doseq [i (range 3)]
      (ins "ACT_RU_EXECUTION" {:ID_ (str "e" i) :PROC_INST_ID_ (str "e" i) :PROC_DEF_ID_ "tasks:1:101"}))
    (ins "ACT_RU_EXECUTION" {:ID_ "child" :PROC_INST_ID_ "e0" :PARENT_ID_ "e0" :PROC_DEF_ID_ "tasks:1:101"})
    (ins "ACT_RU_VARIABLE" {:ID_ "v1" :TYPE_ "serializable" :NAME_ "order" :PROC_INST_ID_ "e0"
                            :PROC_DEF_ID_ "tasks:1:101" :TEXT2_ "com.acme.Order" :VAR_SCOPE_ "e0"})
    (ins "ACT_RU_VARIABLE" {:ID_ "v2" :TYPE_ "serializable" :NAME_ "order" :PROC_INST_ID_ "e1"
                            :PROC_DEF_ID_ "tasks:1:101" :TEXT2_ "com.acme.Order" :VAR_SCOPE_ "e1"})
    (ins "ACT_RU_VARIABLE" {:ID_ "v3" :TYPE_ "string" :NAME_ "plain" :PROC_INST_ID_ "e1"
                            :PROC_DEF_ID_ "tasks:1:101" :TEXT_ "x" :VAR_SCOPE_ "e1"})
    (ins "ACT_RU_BATCH" {:ID_ "bt" :REV_ 1 :TYPE_ "instance-migration" :TOTAL_JOBS_ 10})
    (ins "ACT_RE_CASE_DEF" {:ID_ "case:1:103" :KEY_ "case" :VERSION_ 1 :DEPLOYMENT_ID_ "100"})
    (ins "ACT_RU_CASE_EXECUTION" {:ID_ "ce1" :CASE_DEF_ID_ "case:1:103"})))

(deftest database-scan
  (let [url "jdbc:h2:mem:preflight;DB_CLOSE_DELAY=-1"]
    (with-open [c (jdbc/get-connection {:jdbcUrl url})]
      (seed! c)
      (let [out (tmp-dir)
            r (pf/preflight {:jdbc-url url :out out})
            tasks (one (:definitions r) :label "tasks:v1")]
        (is (= 3 (:open-runs (:summary r))))
        (is (= 3 (:runs tasks)))
        (is (some #{"discount:v1"} (map :label (:definitions r))))
        (testing "runs affected come from the database"
          (let [b (one (:beans r) :method "go")]
            (is (= ["tasks:v1"] (:defs b)))
            (is (= 3 (:runs b))))
          (is (= 0 (:runs (:camunda8 r))))
          (is (= 0 (:runs (one (:unsupported r) :kind :complex-gateway)))))
        (testing "instance facts"
          (is (= [{:tenant "acme" :definitions 1 :deployments 1}] (:tenants r)))
          (is (= [{:def "tasks:v1" :name "order" :class "com.acme.Order" :count 2 :runs 2}]
                 (:java-serialized r)))
          (is (= [{:type "instance-migration" :count 1 :total-jobs 10}] (:batches r)))
          (is (= 1 (count (:definitions (:cmmn r)))))
          (is (= 1 (:open-executions (:cmmn r))))
          (is (= {:deployments {:numeric 1 :uuid 1}
                  :definitions {:numeric 1 :uuid 1}
                  :runs {:other 3}}
                 (:id-formats r)))
          (is (= 1 (count (:engines r)))))
        (testing "blockers"
          (is (some #(str/includes? % "tenants") (:blockers r)))
          (is (some #(str/includes? % "batch") (:blockers r)))
          (is (some #(str/includes? % "Java-serialized") (:blockers r))))))))

(deftest credentials-are-not-echoed
  (is (= "jdbc:postgresql://h/db?user=u&password=***&ssl=true"
         (#'pf/redact "jdbc:postgresql://h/db?user=u&password=s3&ssl=true"))))

(deftest id-formats
  (is (= [:numeric :uuid :other nil]
         (map db/id-format ["12" "1b9c4e0e-6c4e-4f43-9b64-0a1d5ad9a001" "abc" nil]))))
