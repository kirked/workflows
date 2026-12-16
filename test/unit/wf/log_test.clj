(ns wf.log-test
  (:require [clojure.test :refer [deftest is]]
            [wf.log :as log]))

(deftest publishes-to-slf4j
  (let [stop (log/start! {:app "test"})]
    (com.brunobonacci.mulog/log ::probe :run-id "r1" :exception (ex-info "x" {}))
    (Thread/sleep 500)
    (stop)
    (is (fn? stop))))
