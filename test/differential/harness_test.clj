;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.harness-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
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

(deftest multipart-step-is-sent
  (let [seen (promise)
        srv (com.sun.net.httpserver.HttpServer/create (java.net.InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext srv "/up"
                    (reify com.sun.net.httpserver.HttpHandler
                      (handle [_ ex]
                        (deliver seen [(.getFirst (.getRequestHeaders ex) "Content-Type")
                                       (slurp (.getRequestBody ex))])
                        (.sendResponseHeaders ex 204 -1)
                        (.close ex))))
    (.start srv)
    (try
      (h/send-step (str "http://127.0.0.1:" (.getPort (.getAddress srv)))
                   {:method :post :path "/up"
                    :multipart {:fields {:deployment-name "n"}
                                :files [["a" "dep.bpmn" "test/differential/models/dep.bpmn"]]}}
                   {})
      (let [[ct body] @seen]
        (is (re-find #"^multipart/form-data; boundary=" ct))
        (is (re-find #"name=\"deployment-name\"" body))
        (is (re-find #"filename=\"dep.bpmn\"" body))
        (is (re-find #"diffDep" body)))
      (finally (.stop srv 0)))))

(deftest normalize-map-keys
  (let [n (h/normalize [{}] [{:body {"k:1:8f14e45f-ceea-467a-9575-ccd7a0b3b1f1" {"id" "8f14e45f-ceea-467a-9575-ccd7a0b3b1f1"}}}])]
    (is (= {"k:1:<id-1>" {"id" "<id-1>"}} (:body (first n))))))

(deftest diff-reports-differences
  (is (nil? (h/diff-results [{:status 200}] [{:status 200}])))
  (is (= [{:step 0 :camunda {:status 200} :target {:status 404}}]
         (h/diff-results [{:status 200}] [{:status 404}]))))

(deftest scenarios-are-readable
  (is (= [:version :engine :deployment-lifecycle :deployment-duplicates :deployment-errors :runtime] (map :id (h/read-scenarios (io/file "test/differential/scenarios.edn"))))))

;; Needs Docker (or CAMUNDA_URL) and a running target (TARGET_URL or TARGET_START=1).
(deftest ^:differential phase-0-scenarios
  (let [cfg (h/config)]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (h/start-target cfg)]
        (try
          (doseq [[id d] (h/run (h/read-scenarios) (:url camunda) target)]
            (testing (name id) (is (nil? d))))
          (finally ((:stop target)) ((:stop camunda))))))))
