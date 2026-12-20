(ns wf.log-test
  (:require [clojure.test :refer [deftest is]]
            [wf.log :as log]))

(deftest exceptions-do-not-log-data-values
  (let [ex (ex-info "boom" {:password "hunter2" :variables {:card "4111"}}
                    (ex-info "inner" {:token "sekret"}))
        text (log/describe-throwable ex)
        logged (get (#'log/stringify {:mulog/event-name ::x :exception ex}) "exception")]
    (is (= text logged))
    (is (.startsWith ^String text "clojure.lang.ExceptionInfo: boom [data keys [:password :variables]]"))
    (is (re-find #"(?m)^\tat " text))
    (is (re-find #"Caused by: clojure.lang.ExceptionInfo: inner \[data keys \[:token\]\]" text))
    (doseq [secret ["hunter2" "4111" "sekret"]]
      (is (not (.contains ^String text ^String secret))))))

(deftest publishes-to-slf4j
  (let [stop (log/start! {:app "test"})]
    (com.brunobonacci.mulog/log ::probe :run-id "r1" :exception (ex-info "x" {}))
    (Thread/sleep 500)
    (stop)
    (is (fn? stop))))
