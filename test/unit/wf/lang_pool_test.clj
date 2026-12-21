;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.lang-pool-test
  "The bounded in-process evaluation pool (DESIGN 4.5): stuck evaluations, quarantine, suspension,
   saturation and cancellation of a catastrophic regex."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [wf.lang :as lang]))

(def ^:private limits {:timeout-ms 100 :max-result-size 1000 :max-depth 50})

(defn- spin-until
  [end-ms interruptible?]
  (loop []
    (when (and (< (System/currentTimeMillis) end-ms)
               (not (and interruptible? (.isInterrupted (Thread/currentThread)))))
      (recur))))

;; text is the milliseconds to burn
(defrecord Stubborn []
  lang/Language
  (version [_] "t")
  (contexts [_] lang/all-contexts)
  (parse [_ text] {:ok (parse-long text)})
  (check [_ _] [])
  (evaluate [_ ms _] (spin-until (+ (System/currentTimeMillis) ms) false) {:value ms})
  (referenced-names [_ _] []))

(defrecord Polite []
  lang/Language
  (version [_] "t")
  (contexts [_] lang/all-contexts)
  (parse [_ text] {:ok (parse-long text)})
  (check [_ _] [])
  (evaluate [_ ms _] (spin-until (+ (System/currentTimeMillis) ms) true) {:value ms})
  (referenced-names [_ _] []))

(defn- run
  ([impl text] (run impl text limits))
  ([impl text lim] (lang/run lang/in-process impl text {} lim)))

(defn- await-stuck
  [n]
  (loop [i 0]
    (cond (= n (:stuck (lang/stats))) true
          (> i 60) false
          :else (do (Thread/sleep 50) (recur (inc i))))))

(use-fixtures :each
  (fn [t]
    (lang/configure! {:max-threads 2 :queue 2 :max-stuck 2 :quarantine-ms 300})
    (try (t)
         (finally (lang/configure! nil)))))

(deftest stuck-evaluations-are-bounded
  (let [stubborn (->Stubborn)]
    (testing "a timeout abandons the evaluation, which keeps its thread"
      (is (= {:error "evaluation exceeded 100 ms"} (run stubborn "800")))
      (is (= 1 (:stuck (lang/stats))))
      (is (= 1 (:timeouts (lang/stats)))))
    (testing "the same expression is refused while quarantined"
      (is (re-find #"refused for a while" (:error (run stubborn "800"))))
      (is (= 1 (:rejected (lang/stats))))
      (is (= 1 (:stuck (lang/stats))) "no second thread was spent"))
    (testing "at the limit all evaluation is refused"
      (is (= "evaluation exceeded 100 ms" (:error (run stubborn "801"))))
      (is (= 2 (:stuck (lang/stats))))
      (is (re-find #"suspended: 2 timed-out" (:error (run (->Polite) "1")))))
    (testing "evaluation resumes when the stuck ones end"
      (is (await-stuck 0))
      (is (= {:value 1} (run (->Polite) "1")))
      (is (= {:value 800} (run stubborn "800" (assoc limits :timeout-ms 2000)))
          "and the quarantine ended with them"))
    (testing "threads stay within the pool size"
      (is (<= (count (filter #(= "wf-eval" (.getName ^Thread %)) (keys (Thread/getAllStackTraces)))) 2)))))

(deftest cooperative-evaluations-free-their-thread
  (is (= "evaluation exceeded 100 ms" (:error (run (->Polite) "5000"))))
  (is (await-stuck 0) "the interrupt ended it")
  (is (= {:value 1} (run (->Polite) "1")))
  (is (= "evaluation exceeded 100 ms" (:error (run (->Polite) "5000")))
      "not quarantined once it has ended"))

(deftest saturation-is-refused-not-queued-without-bound
  (lang/configure! {:max-threads 1 :queue 1 :max-stuck 5 :quarantine-ms 0})
  (let [slow (->Polite)
        lim (assoc limits :timeout-ms 3000)
        a (future (run slow "400" lim))
        _ (Thread/sleep 100)
        b (future (run slow "401" lim))
        _ (Thread/sleep 100)
        c (run slow "402" lim)]
    (is (= {:error "expression evaluation capacity is exhausted"} c))
    (is (= [{:value 400} {:value 401}] [@a @b]) "running and queued evaluations complete")))

(deftest catastrophic-regex-is-cancelled
  (let [juel (lang/lookup nil :juel)
        text "${s.matches('(.*x){20}y')}"
        ctx {:vars {"s" (str (apply str (repeat 40 "x")) "z")}}
        t0 (System/currentTimeMillis)]
    (is (= {:error "evaluation exceeded 100 ms"}
           (lang/run lang/in-process juel text ctx limits)))
    (is (await-stuck 0) "the interrupt reached the regex")
    (is (< (- (System/currentTimeMillis) t0) 5000))))
