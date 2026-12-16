(ns differential.harness-test
  (:require [clojure.test :refer [deftest is testing]]
            [differential.harness :as h]))

(deftest normalize-ids-and-timestamps
  (let [id "8f14e45f-ceea-467a-9575-ccd7a0b3b1f1"
        r [{:status 200 :body {"id" id "ref" id "other" "11111111-2222-3333-4444-555555555555"
                               "at" "2026-01-02T03:04:05.678+0000"}}]
        n (h/normalize [{}] r)]
    (is (= {"id" "<id-1>" "ref" "<id-1>" "other" "<id-2>" "at" "<timestamp>"}
           (:body (first n))))))

(deftest ignore-paths
  (is (= "<ignored>"
         (get-in (first (h/normalize [{:ignore [[:body "v"]]}] [{:body {"v" "1"}}]))
                 [:body "v"]))))

(deftest diff-reports-differences
  (is (nil? (h/diff-results [{:status 200}] [{:status 200}])))
  (is (= [{:step 0 :camunda {:status 200} :target {:status 404}}]
         (h/diff-results [{:status 200}] [{:status 404}]))))

(deftest scenarios-are-readable
  (is (= [:version :engine] (map :id (h/read-scenarios (clojure.java.io/file "test/differential/scenarios.edn"))))))

;; Needs Docker (or CAMUNDA_URL) and a running target (TARGET_URL or TARGET_START=1).
(deftest ^:differential phase-0-scenarios
  (let [cfg (h/config)]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (h/start-target cfg)]
        (try
          (doseq [[id d] (h/run (h/read-scenarios) (:url camunda) (:url target))]
            (testing (name id) (is (nil? d))))
          (finally ((:stop target)) ((:stop camunda))))))))
