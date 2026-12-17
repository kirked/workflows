(ns wf.service.command-unit-test
  (:require [clojure.test :refer [deftest is]]
            [wf.service.command :as cmd])
  (:import (java.sql SQLException)
           (java.time Instant)))

(deftest retry-only-on-40001
  (let [retryable? #'cmd/retryable?]
    (is (retryable? (SQLException. "x" "40001")))
    (is (retryable? (RuntimeException. "wrapped" (SQLException. "x" "40001"))))
    (is (not (retryable? (SQLException. "x" "40P01"))))
    (is (not (retryable? (ex-info "x" {}))))))

(deftest instants-truncated-to-what-the-database-keeps
  (is (= (Instant/parse "2026-01-02T03:04:05.123456Z")
         (@#'cmd/micros (Instant/parse "2026-01-02T03:04:05.123456999Z")))))

(deftest defaults
  (let [svc (cmd/service {:kind :h2})]
    (is (nil? ((:project! svc) nil nil)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no invoke handler"
                          ((:invoke-handler svc) {} {})))))
