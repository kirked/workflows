;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.scenarios-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :as s]
            [wf.engine.decide :as decide]
            [wf.engine.driver :as d]
            [wf.engine.evolve :as evolve]
            [wf.engine.expr :as expr]
            [wf.schema.command :as cmd]
            [wf.schema.state :as state])
  (:import (java.time Instant)))

(deftest wait-states
  (let [drv (s/start "waits")]
    (is (= :active (s/status drv)))
    (doseq [[id kind] [["ut" :user-task] ["rt" :message] ["timer" :timer] ["msg" :message]
                       ["sig" :signal] ["svc" :external-task]]]
      (testing id
        (is (= kind (s/wait-kind drv id)))
        (s/finish-at drv id)))
    (is (s/ended? drv))
    (is (= :run/ended (:type (last (d/events drv)))))
    (testing "event details"
      (let [by (group-by :type (d/events drv))]
        (is (= "Approve" (get-in by [:task/created 0 :data :name])))
        (is (= ["order-paid" "order-paid" "go"] (map #(get-in % [:data :name]) (:subscription/opened by))))
        (is (= (Instant/parse "2026-01-01T01:00:00Z") (get-in by [:job/created 0 :data :due])))
        (is (= "charge" (get-in by [:job/created 1 :data :topic])))
        (is (= 2 (count (:job/completed by))))))))

(deftest exclusive
  (is (= ["start" "gw" "big"] (d/path (s/start "xor" {:amount 500}))))
  (is (= ["start" "gw" "small"] (d/path (s/start "xor" {:amount 5}))))
  (is (= ["start" "gw" "mid"] (d/path (s/start "xor" {:amount 50}))))
  (testing "all started tokens end"
    (is (s/ended? (s/start "xor" {:amount 50}))))
  (testing "no matching flow and no default raises an incident"
    (let [drv (s/start "xor-nodefault" {:ok false})]
      (is (= :active (s/status drv)))
      (is (= ["gw"] (d/steps-at drv)))
      (is (= :expression (get-in (last (d/events drv)) [:data :kind])))
      (is (= :incident/raised (:type (last (d/events drv))))))
    (is (s/ended? (s/start "xor-nodefault" {:ok true})))))

(deftest parallel
  (let [drv (s/start "parallel")]
    (is (= ["a" "b"] (d/steps-at drv)))
    (s/finish-at drv "a")
    (testing "first arrival parks at the join"
      (is (= ["b" "join"] (d/steps-at drv)))
      (is (= 1 (count (:joins (d/state drv))))))
    (s/finish-at drv "b")
    (is (= ["after"] (d/steps-at drv)))
    (is (empty? (:joins (d/state drv))))
    (s/finish-at drv "after")
    (is (s/ended? drv))))

(defn- vars
  [& ks]
  (zipmap ks (repeat true)))

(deftest inclusive-basic
  (testing "fork evaluates all conditions; join waits for the taken branches"
    (let [drv (s/start "inclusive" {:ca true :cb true :cc false})]
      (is (= ["a" "b"] (d/steps-at drv)))
      (s/finish-at drv "b")
      (is (= ["a" "join"] (d/steps-at drv)))
      (s/finish-at drv "a")
      (is (= ["after"] (d/steps-at drv)))))
  (testing "single branch passes straight through"
    (let [drv (s/start "inclusive" {:ca false :cb false :cc true})]
      (s/finish-at drv "c")
      (is (= ["after"] (d/steps-at drv)))))
  (testing "three branches, any order"
    (let [drv (s/start "inclusive" {:ca true :cb true :cc true})]
      (doseq [id ["c" "a"]] (s/finish-at drv id))
      (is (= ["b" "join"] (d/steps-at drv)))
      (s/finish-at drv "b")
      (is (= ["after"] (d/steps-at drv)))
      (s/finish-at drv "after")
      (is (s/ended? drv))))
  (testing "no condition true and no default is an incident"
    (let [drv (s/start "inclusive" {:ca false :cb false :cc false})]
      (is (= :incident/raised (:type (last (d/events drv))))))))

(deftest inclusive-unreachable-branch
  (testing "other branch still can reach the join: wait; it diverts: join fires"
    (let [drv (s/start "inclusive-diverge")]
      (s/finish-at drv "b")
      (is (= ["a" "join"] (d/steps-at drv)))
      (s/finish-at drv "a" {:goJoin false})
      (is (= ["after"] (d/steps-at drv)))
      (s/finish-at drv "after")
      (is (s/ended? drv))))
  (testing "branch diverted first, the other one arrives alone and fires"
    (let [drv (s/start "inclusive-diverge")]
      (s/finish-at drv "a" {:goJoin false})
      (is (= ["b"] (d/steps-at drv)))
      (s/finish-at drv "b")
      (is (= ["after"] (d/steps-at drv)))))
  (testing "both arrive"
    (let [drv (s/start "inclusive-diverge")]
      (s/finish-at drv "a" {:goJoin true})
      (is (= ["b" "join"] (d/steps-at drv)))
      (s/finish-at drv "b")
      (is (= ["after"] (d/steps-at drv)))
      (is (= 1 (count (filter #{"join"} (d/path drv))))
          "one join token for both arrivals"))))

(deftest inclusive-loop
  (let [drv (s/start "inclusive-loop" {:repeat true})]
    (is (= ["a" "b"] (d/steps-at drv)))
    (s/finish-at drv "a")
    (s/finish-at drv "b")
    (is (= ["check"] (d/steps-at drv)))
    (s/finish-at drv "check")
    (testing "second round forks again with a fresh join"
      (is (= ["a" "b"] (d/steps-at drv)))
      (is (empty? (:joins (d/state drv)))))
    (s/finish-at drv "b")
    (s/finish-at drv "a")
    (s/finish-at drv "check" {:repeat false})
    (is (s/ended? drv))))

(deftest inclusive-nested
  (testing "all branches"
    (let [drv (s/start "inclusive-nested" (vars :usep :useq :usep1 :usep2))]
      (is (= ["p1" "p2" "q"] (d/steps-at drv)))
      (s/finish-at drv "q")
      (s/finish-at drv "p1")
      (is (= ["innerjoin" "outerjoin" "p2"] (d/steps-at drv)))
      (s/finish-at drv "p2")
      (is (= ["after"] (d/steps-at drv)))))
  (testing "inner pair with one branch, outer waits for q"
    (let [drv (s/start "inclusive-nested" (assoc (vars :usep :useq :usep1) :usep2 false))]
      (s/finish-at drv "p1")
      (is (= ["outerjoin" "q"] (d/steps-at drv)))
      (s/finish-at drv "q")
      (is (= ["after"] (d/steps-at drv)))))
  (testing "only the inner pair is taken"
    (let [drv (s/start "inclusive-nested" (assoc (vars :usep :usep1 :usep2) :useq false))]
      (s/finish-at drv "p2")
      (s/finish-at drv "p1")
      (is (= ["after"] (d/steps-at drv))))))

(deftest inclusive-join-without-waits
  (let [drv (s/start "inclusive-nowait")]
    (is (s/ended? drv))
    (is (= 1 (count (filter #{"join"} (d/path drv)))))))

(deftest subprocess
  (let [drv (s/start "subprocess")
        sp (first (d/waiting drv "sp"))]
    (is (= ["s1" "s2" "sp"] (d/steps-at drv)))
    (testing "scope id is the subprocess step id"
      (is (= {:parent (:run/id (d/state drv)) :process-step "sp"} (get-in (d/state drv) [:scopes sp])))
      (is (= sp (get-in (d/state drv) [:tokens (first (d/waiting drv "s1")) :scope]))))
    (s/finish-at drv "s1")
    (is (= ["s2" "sp"] (d/steps-at drv)) "scope stays open until the last token ends")
    (s/finish-at drv "s2")
    (is (= ["after"] (d/steps-at drv)))
    (is (= 1 (count (:scopes (d/state drv)))))
    (s/finish-at drv "after")
    (is (s/ended? drv)))
  (testing "nested"
    (let [drv (s/start "subprocess-nested")]
      (is (= 3 (count (:scopes (d/state drv)))))
      (s/finish-at drv "deep")
      (is (s/ended? drv))
      (is (= ["start" "outer" "ostart" "inner" "istart" "deep" "iend" "oend" "end"]
             (d/path drv))))))

(deftest terminate
  (let [drv (s/start "terminate")]
    (s/finish-at drv "a")
    (is (s/ended? drv))
    (is (= [:terminated] (->> (d/events drv) (filter #(= :step/cancelled (:type %))) (map #(get-in % [:data :reason]))))))
  (testing "plain end does not terminate"
    (let [drv (s/start "terminate")]
      (s/finish-at drv "b")
      (is (= ["a"] (d/steps-at drv)))))
  (testing "in a subprocess only the scope ends and the flow continues"
    (let [drv (s/start "terminate-sub")]
      (s/finish-at drv "s1")
      (is (= ["after"] (d/steps-at drv)))
      (is (= 1 (count (filter #(= :step/cancelled (:type %)) (d/events drv)))))
      (s/finish-at drv "after")
      (is (s/ended? drv)))))

(deftest sequence-flow-loop
  (let [drv (s/start "loop" {:n 0})]
    (doseq [n [1 2]]
      (s/finish-at drv "work" {:n n})
      (is (= ["work"] (d/steps-at drv))))
    (s/finish-at drv "work" {:n 3})
    (is (s/ended? drv))
    (is (= 3 (count (filter #{"work"} (d/path drv)))))
    (testing "variable updates reference the prior value"
      (let [sets (filter #(and (= :variable/set (:type %)) (= "n" (get-in % [:data :name]))) (d/events drv))]
        (is (nil? (get-in (first sets) [:data :replaces])))
        (is (every? some? (map #(get-in % [:data :replaces]) (rest sets))))))))

(deftest beans
  (let [calls (atom [])
        beans {"pricing" {"discount" (fn [a] (swap! calls conj [:discount a]) (* a 2))
                          "vip" (fn [w] (swap! calls conj [:vip w]) (= w "ann"))}}]
    (testing "driver resolves invokes and reruns decide"
      (let [drv (s/start "bean" {:amount 4 :who "ann"} {:beans beans})]
        (is (= ["start" "gw" "big"] (d/path drv)))
        (is (= [[:discount 4] [:vip "ann"]] @calls)))
      (is (= ["start" "gw" "small"] (d/path (s/start "bean" {:amount 4 :who "bob"} {:beans beans})))))
    (testing "decide returns :invoke and no events until the result is in ctx"
      (let [model (s/load-model "bean")
            ids (d/id-generator 9)
            st (state/initial (ids) (ids))
            c {:type :run/start :definition-id (:definition/id st) :variables (d/->values {:amount 4 :who "ann"})}
            ctx {:now (Instant/parse "2026-01-01T00:00:00Z") :new-id ids :vars {} :beans {"pricing" {"discount" 1 "vip" 1}}}
            r1 (decide/decide model st c ctx)]
        (is (cmd/result-validator r1))
        (is (= [] (:events r1)))
        (is (= {:kind :bean :bean "pricing" :method "discount" :args [4]}
               (dissoc (:invoke r1) :step-id :site)))
        (let [ids #(d/id-generator 8)
              run (fn [invoked] (decide/decide model st c (assoc ctx :new-id (ids) :invoked invoked)))
              answer (fn [r invoked v]
                       (let [{:keys [site bean method args]} (:invoke r)]
                         (assoc-in invoked [site [bean method args]] v)))
              i1 (answer (run {}) {} 8)
              r2 (run i1)
              r3 (run (answer r2 i1 true))]
          (is (= "vip" (get-in r2 [:invoke :method])))
          (is (nil? (:invoke r3)))
          (is (= :run/ended (:type (last (:events r3))))))))))

(deftest determinism-and-replay
  (testing "same inputs give the same event log"
    (let [run #(let [drv (s/start "inclusive-nested" (vars :usep :useq :usep1 :usep2))]
                 (doseq [id ["q" "p1" "p2" "after"]] (s/finish-at drv id))
                 (d/events drv))]
      (is (= (run) (run)))))
  (testing "evolve is total on every event type"
    (let [st (state/initial (d/id-generator) (d/id-generator))]
      (is (= st (evolve/evolve st {:type :operation/annotated :data {}}))))))

(deftest commands-on-ended-runs
  (let [drv (s/start "xor" {:amount 500})]
    (is (s/ended? drv))
    (is (= [] (:events (decide/decide (s/load-model "xor") (d/state drv)
                                      {:type :step/complete :step-id (java.util.UUID. 0 1)}
                                      {:now (Instant/now) :new-id (d/id-generator) :vars {}}))))))

(deftest complete-errors
  (let [drv (s/start "subprocess")]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a wait state"
                          (d/complete! drv (first (d/waiting drv "sp")))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such step"
                          (d/complete! drv (java.util.UUID. 5 5)))))
  (let [drv (s/start "parallel")]
    (s/finish-at drv "a")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a wait state"
                          (d/complete! drv (first (d/waiting drv "join")))))))

(deftest cancel-run
  (let [drv (s/start "parallel")]
    (d/execute! drv {:type :run/cancel :reason "x"})
    (s/check! drv)
    (is (= :canceled (s/status drv)))
    (is (empty? (:tokens (d/state drv))))))

;;; variables

(deftest variable-scoping
  (let [drv (s/start "vars-scope" {:x 1 :y 2})
        ot (first (d/waiting drv "ot"))
        outer (get-in (d/state drv) [:tokens ot :scope])]
    (testing "input mappings are local to the step's scope and shadow outer variables"
      (is (= {"x" "outer-x" "o" 12} (d/local-variables drv outer)))
      (is (= {"x" 1 "y" 2} (d/local-variables drv (:run-id drv))))
      (is (= {"x" "outer-x" "y" 2 "o" 12} (d/variables drv ot)))
      (is (= {"x" 1 "y" 2} (d/variables drv))))
    (testing "writes update the nearest scope that has the name, else the root"
      (s/complete drv ot {:y 3 :x "changed" :n 5})
      (is (= {"x" "changed" "o" 12} (d/local-variables drv outer)))
      (is (= {"x" 1 "y" 3 "n" 5} (d/variables drv))))
    (let [it (first (d/waiting drv "it"))
          inner (get-in (d/state drv) [:tokens it :scope])]
      (testing "nested scope sees the shadowing variable of its parent"
        (is (= {"x" "changed-inner"} (d/local-variables drv inner)))
        (is (= "changed" (get (d/variables drv outer) "x")))
        (is (= {"x" "changed-inner" "y" 3 "o" 12 "n" 5} (d/variables drv it))))
      (testing "a write from the inner scope reaches the outer local, not the root"
        (s/complete drv it {:o 99 :z 1}))
      (is (= ["after"] (d/steps-at drv))))
    (testing "scope end removes locals; output mapping copies to the parent"
      (is (= {"x" 1 "y" 3 "n" 5 "z" 1 "res" 99} (d/variables drv)))
      (is (= {(:run-id drv) 5} (update-vals (d/variable-store drv) count)))
      (let [rm (filter #(= :variable/removed (:type %)) (d/events drv))]
        (is (= 3 (count rm)))
        (is (every? #(not= (:run-id drv) (get-in % [:data :scope])) rm))))
    (s/finish-at drv "after")
    (is (s/ended? drv))
    (is (= 5 (count (d/variables drv))) "root variables stay after the run ends")))

(deftest explicit-variable-commands
  (let [drv (s/start "vars-scope" {:x 1 :y 2})
        ot (first (d/waiting drv "ot"))
        outer (get-in (d/state drv) [:tokens ot :scope])
        run! (fn [c] (d/execute! drv c) (s/check! drv))]
    (testing "local set on a non-scope step goes to the nearest enclosing scope"
      (run! {:type :variables/set :scope ot :local? true :variables (d/->values {:l 1})})
      (is (= {"x" "outer-x" "o" 12 "l" 1} (d/local-variables drv outer))))
    (testing "non-local set propagates; unscoped set starts at the root"
      (run! {:type :variables/set :scope ot :variables (d/->values {:x "px" :y 7 :w 2})})
      (is (= "px" (get (d/local-variables drv outer) "x")))
      (is (= {"x" 1 "y" 7 "w" 2} (d/variables drv)))
      (run! {:type :variables/set :variables (d/->values {:x 9})})
      (is (= 9 (get (d/variables drv) "x"))))
    (testing "remove finds the owning scope; local remove only touches the named scope"
      (run! {:type :variables/set :scope ot :variables {} :remove ["l" "w"]})
      (is (not (contains? (d/local-variables drv outer) "l")))
      (is (not (contains? (d/variables drv) "w")))
      (run! {:type :variables/set :scope ot :local? true :variables {} :remove ["y"]})
      (is (= 7 (get (d/variables drv) "y"))))
    (testing "replaces points at the previous set, including one made earlier in the same call"
      (let [sets (filter #(and (= :variable/set (:type %)) (= "x" (get-in % [:data :name]))
                               (= (:run-id drv) (get-in % [:data :scope])))
                         (d/events drv))]
        (is (= 2 (count sets)))
        (is (= (:seq (first sets)) (get-in (second sets) [:data :replaces])))))))

(deftest input-output-mappings
  (let [drv (s/start "vars-mapping" {:a 3 :b 4})
        t (first (d/waiting drv "t"))]
    (testing "literal, JUEL, FEEL, mixed text, list and map inputs"
      (is (= {"lit" "hello" "sum" 7 "fsum" 12 "msg" "order-3" "lst" ["1" 3] "mp" {"k" 4 "z" "lit"}
              "flst" [3 4 12] "seen" "hello"}
             (d/local-variables drv t)))
      (is (= {"a" 3 "b" 4} (d/variables drv))))
    (testing "values are typed"
      (let [vs (d/variable-store drv)]
        (is (= {:type :integer :value 7} (get-in vs [t "sum" :value])))
        (is (= :json (get-in vs [t "lst" :value :type])))
        (is (= :string (get-in vs [t "msg" :value :type])))))
    (testing "completion variables update the local that shadows them; outputs see the result"
      (s/complete drv t {:sum 100 :other 1})
      (is (= ["after"] (d/steps-at drv))
          "throw event with its own mapping ran through")
      (is (= {"a" 3 "b" 4 "other" 1 "total" 100 "ftotal" 13 "desc" "order-3" "olst" [100 "x"] "ev" 4}
             (d/variables drv))))
    (testing "locals of the throw event and task are removed"
      (is (= [(:run-id drv)] (keys (d/variable-store drv))))
      (let [by (group-by :type (d/events drv))]
        (is (= 9 (count (filter #(= (:scope (:data %)) t) (:variable/set by)))))
        (is (= 8 (count (filter #(= (:scope (:data %)) t) (:variable/removed by)))))))
    (s/finish-at drv "after")
    (is (s/ended? drv))))

(deftest script-tasks
  (let [drv (s/start "vars-script" {:a 1})]
    (testing "FEEL script with resultVariable ran; contexts and dates map to typed values"
      (is (= ["bad"] (d/steps-at drv)) "failing script raises an incident on its token")
      (is (= :incident/raised (:type (last (d/events drv)))))
      (is (= :expression (get-in (last (d/events drv)) [:data :kind])))
      (is (= 2 (get (d/variables drv) "r")) "first script wrote the root variable")
      (is (= {"x" 1 "l" [1 2] "when" "2026-01-02T03:04:05Z"} (get (d/variables drv) "fresh"))
          "result written from within the subprocess creates the root variable"))
    (testing "the subprocess local shadowing r took the second script's result, and was removed"
      (let [sets (filter #(and (= :variable/set (:type %)) (= "r" (get-in % [:data :name]))) (d/events drv))]
        (is (= 3 (count sets)))
        (is (= :json (get-in (nth sets 2) [:data :value :type])))
        (is (= (:seq (nth sets 1)) (get-in (nth sets 2) [:data :replaces])))
        (is (= (get-in (nth sets 1) [:data :scope]) (get-in (nth sets 2) [:data :scope])))
        (is (not= (:run-id drv) (get-in (nth sets 2) [:data :scope])))))
    (testing "dates map to :date, durations to strings"
      (is (= :date (:type (expr/->value (Instant/parse "2026-01-01T00:00:00Z")))))
      (is (= {:type :string :value "PT1H"} (expr/->value (java.time.Duration/ofHours 1))))
      (is (= {:type :double :value 1.5} (expr/->value 1.5M)))
      (is (= {:type :integer :value 2} (expr/->value 2.0M))))))
