;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.el-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [wf.el :as el])
  (:import (java.time Instant)))

(defn- val-of
  [s ctx]
  (:value (el/run s ctx)))
(defn- error?
  [s ctx]
  (try (el/run s ctx) false
       (catch clojure.lang.ExceptionInfo e
         (contains? #{:el/eval-error :el/parse-error} (:type (ex-data e))))))

(deftest parse-shapes
  (is (= [:el/lit "plain"] (el/parse "plain")))
  (is (= [:el/> [:el/ref "amount"] [:el/lit 100]] (el/parse "${amount > 100}")))
  (is (= [:el/concat [[:el/lit "order-"] [:el/ref "id"]]] (el/parse "order-${id}")))
  (is (= (el/parse "${a}") (el/parse "#{a}")))
  (is (= [:el/if [:el/ref "a"] [:el/lit 1] [:el/lit 2]] (el/parse "${a ? 1 : 2}")))
  (is (= [:el/method [:el/ref "p"] "m" [[:el/ref "x"] [:el/lit 5]]] (el/parse "${p.m(x, 5)}")))
  (is (= [:el/+ [:el/lit 1] [:el/* [:el/lit 2] [:el/lit 3]]] (el/parse "${1 + 2 * 3}")))
  (is (= [:el/- [:el/- [:el/lit 1] [:el/lit 2]] [:el/lit 3]] (el/parse "${1 - 2 - 3}")))
  (is (= [:el/empty [:el/ref "x"]] (el/parse "${empty x}")))
  (is (el/expression? "a${b}"))
  (is (not (el/expression? "a\\${b}"))))

(deftest parse-errors
  (doseq [s ["${1 +}" "${a" "${}" "${a b}" "${'x}" "${(1}" "${a.}" "${1 ? 2}" "${a ? b : }" "${and}" "${ns:f(1)}"
             "${a = 1}" "${a @ b}" "${'a\\nb'}" "${{}}"]]
    (is (error? s {}) s)))

(def ^:private now (Instant/parse "2024-03-15T10:20:30Z"))

(defn- run-fixtures
  [resource]
  (when-let [r (io/resource resource)]
    (let [cases (edn/read-string {:readers {}} (slurp r))]
      (doseq [{:keys [expr vars expect error failing]} cases
              :when (not failing)
              :let [ctx {:vars vars :now now}]]
        (if error
          (is (error? expr ctx) expr)
          (let [v (val-of expr ctx)]
            (is (and (= expect v) (= (class expect) (class v)))
                (str expr " => " (pr-str v) " expected " (pr-str expect))))))
      (count cases))))

(deftest fixtures
  (is (> (run-fixtures "models/el/coercion.edn") 50)))

(deftest real-model-fixtures
  (is (not (neg? (or (run-fixtures "models/el/real.edn") 0)))))

(deftest string-methods
  (let [v (fn [e vars] (val-of e {:vars vars}))]
    (is (true? (v "${f.matches('A.*[.]csv')}" {"f" "Abc.csv"})))
    (is (false? (v "${f.matches('A')}" {"f" "Abc"})) "full match")
    (is (= "a_b_c" (v "${f.replaceAll('[ -]', '_')}" {"f" "a b-c"})))
    (is (= "X-b-b" (v "${f.replaceFirst('a', 'X')}" {"f" "a-b-b"})))
    (is (= "b-a" (v "${f.replaceAll('(a)-(b)', '$2-$1')}" {"f" "a-b"})))
    (is (= ["a" "b"] (v "${f.split(',')}" {"f" "a,b,,"})) "trailing empties dropped")
    (is (= 2 (v "${f.split('/').size()}" {"f" "x/y"})))
    (is (= ["a" "b,c"] (v "${f.split(',', 2)}" {"f" "a,b,c"})))
    (is (error? "${f.matches('(')}" {:vars {"f" "x"}}))
    (is (error? "${f.matches('a')}" {:vars {"f" 1}}))))

(deftest date-methods
  (let [v #(val-of % {:now now :vars {}})]
    (is (= "2024-03-15" (v "${dateTime().toString('yyyy-MM-dd')}")))
    (is (= "20240315102030" (v "${dateTime().toString('YYYYMMddHHmmss')}")))
    (is (= "2024-03-15T10" (v "${dateTime().toString('yyyy-MM-dd\\'T\\'HH')}")))
    (is (= (Instant/parse "2023-12-15T10:20:30Z") (v "${dateTime().minusMonths(3)}")))
    (is (= (Instant/parse "2024-04-15T10:20:30Z") (v "${dateTime().plusMonths(1)}")))
    (is (= (Instant/parse "2024-02-29T10:20:30Z") (v "${dateTime().minusMonths(12).plusMonths(11).plusDays(14)}")))
    (is (= (Instant/parse "2024-01-01T00:00:00Z") (v "${dateTime().parse('2024-01-01')}")))
    (is (= (Instant/parse "2024-01-01T05:00:00Z") (v "${dateTime().parse('2024-01-01T05:00:00Z')}")))
    (is (= now (v "${dateTime().toDate().toInstant()}")))
    (is (error? "${dateTime().parse('nope')}" {:now now}))))

(deftest execution-methods
  (let [ctx {:now now :vars {"b" 1 :a 2} :execution {:id "e1"}}]
    (is (= #{"a" "b"} (val-of "${execution.getVariableNames()}" ctx)))
    (testing "setVariable is a side effect: surfaces as an invoke on bean execution"
      (is (= {:invoke {:bean "execution" :method "setVariable" :args ["k" 1]}}
             (el/run "${execution.setVariable('k', 1)}" ctx)))
      (is (= {:value nil}
             (el/run "${execution.setVariable('k', 1)}"
                     (assoc ctx :invoked {["execution" "setVariable" ["k" 1]] nil}))))
      (is (empty? (el/check (el/parse "${execution.setVariable('k', 1)}") {}))))
    (is (error? "${s.setVariable('k', 1)}" {:vars {"s" "x"}}))))

(deftest value-methods-are-not-beans
  (let [ast (el/parse "${f.replaceAll('a', 'b').split(',') + g.endsWith('x') + files.size() + job.prop('p') + svc.run(1)}")]
    (is (= [{:bean "svc" :method "run" :arity 1}] (el/bean-calls ast)))
    (is (= [{:problem :unknown-bean-method :bean "svc" :method "run"}]
           (el/check ast {:beans {}})))
    (is (empty? (el/check (el/parse "${f.matches('a') && g.minusMonths(1).toInstant()}") {:beans {}})))))

(deftest variable-lookup
  (is (= 1 (val-of "${x}" {:vars {"x" 1}})))
  (is (= 1 (val-of "${x}" {:vars {:x 1}})))
  (is (nil? (val-of "${x}" {:vars {"x" nil}})))
  (is (= "b" (val-of "${m.a.c}" {:vars {"m" {:a {:c "b"}}}}))))

(deftest short-circuit
  (is (false? (val-of "${false && missing}" {})))
  (is (true? (val-of "${true || missing}" {}))))

(deftest implicit-objects
  (let [ctx {:vars {"v" 3 "task" "shadowed"}
             :execution {:id "e1" :process-business-key "bk"}
             :authenticated-user-id "kermit"}]
    (is (= 3 (val-of "${execution.getVariable('v')}" ctx)))
    (is (nil? (val-of "${execution.getVariable('nope')}" ctx)))
    (is (= "bk" (val-of "${execution.processBusinessKey}" ctx)))
    (is (= "bk" (val-of "${execution.getProcessBusinessKey()}" ctx)))
    (is (= "e1" (val-of "${execution.id}" ctx)))
    (is (nil? (val-of "${execution.tenantId}" ctx)))
    (is (= "kermit" (val-of "${authenticatedUserId}" ctx)))
    (is (nil? (val-of "${caseExecution}" ctx)))
    (is (true? (val-of "${execution.hasVariable('v')}" ctx)))
    (testing "implicit name without a context object falls back to variables"
      (is (= "shadowed" (val-of "${task}" ctx))))
    (is (error? "${execution.bogus}" ctx))
    (is (error? "${execution.setExecution('a', 1)}" ctx))
    (is (error? "${execution.getClass()}" ctx))))

(deftest functions
  (let [now (Instant/parse "2025-01-01T00:00:00Z")
        ctx {:now now :user-id "u1" :user-groups ["g1" "g2"]}]
    (is (= "u1" (val-of "${currentUser()}" ctx)))
    (is (= ["g1" "g2"] (val-of "${currentUserGroups()}" ctx)))
    (is (= now (val-of "${now()}" ctx)))
    (is (= (Instant/parse "2025-01-04T00:00:00Z") (val-of "${dateTime().plusDays(3)}" ctx)))
    (is (true? (val-of "${now() < dateTime().plusHours(1)}" ctx)))
    (is (error? "${nope()}" ctx))
    (is (error? "${now(1)}" ctx))))

(deftest value-methods
  (let [ctx {:vars {"s" "Hello" "l" [1 2 3] "m" {"a" 1}}}]
    (is (= 5 (val-of "${s.length()}" ctx)))
    (is (= 3 (val-of "${l.size()}" ctx)))
    (is (true? (val-of "${s.equals('Hello')}" ctx)))
    (is (true? (val-of "${s.contains('ell')}" ctx)))
    (is (true? (val-of "${l.contains(2)}" ctx)))
    (is (true? (val-of "${m.containsKey('a')}" ctx)))
    (is (= "HELLO" (val-of "${s.toUpperCase()}" ctx)))
    (is (= "ell" (val-of "${s.substring(1, 4)}" ctx)))
    (is (error? "${s.getClass()}" ctx))
    (is (error? "${s.length(1)}" ctx))
    (is (error? "${nullvar.size()}" {:vars {"nullvar" nil}}))))

(deftest spin
  (let [ctx {:vars {"j" "{\"a\":{\"b\":[1,2,{\"c\":\"x\"}]},\"n\":null,\"t\":true}"
                    "x" "<r id=\"7\"><i>a</i><i>b</i><k/></r>"}}]
    (is (= "x" (val-of "${S(j).prop('a').prop('b').elements()[2].prop('c').stringValue()}" ctx)))
    (is (= 3 (val-of "${JSON(j).prop('a').prop('b').elements().size()}" ctx)))
    (is (true? (val-of "${JSON(j).prop('t').boolValue()}" ctx)))
    (is (true? (val-of "${JSON(j).hasProp('n')}" ctx)))
    (is (= ["a" "n" "t"] (sort (val-of "${JSON(j).fieldNames()}" ctx))))
    (is (= "7" (val-of "${XML(x).attr('id').value()}" ctx)))
    (is (= 2 (val-of "${S(x).childElements('i').size()}" ctx)))
    (is (= "a" (val-of "${S(x).childElement('i').textContent()}" ctx)))
    (is (= "r" (val-of "${S(x).name()}" ctx)))
    (is (= 1 (val-of "${S(m).prop('a').numberValue()}" {:vars {"m" {"a" 1}}})))
    (is (error? "${JSON(j).prop('zz')}" ctx))
    (is (error? "${JSON('{bad')}" ctx))
    (is (error? "${S('<!DOCTYPE a [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><a>&e;</a>').textContent()}" ctx))))

(deftest bean-calls
  (let [ast (el/parse "${pricing.discount(order, 5) > 1 ? audit.log(x) : 0}")
        beans {"pricing" {"discount" 1} "audit" {"log" 1}}
        ctx {:vars {"order" {"id" 1} "x" 2} :beans beans}]
    (testing "listing"
      (is (= [{:bean "pricing" :method "discount" :arity 2} {:bean "audit" :method "log" :arity 1}]
             (el/bean-calls ast))))
    (testing "invoke then continue"
      (let [r1 (el/evaluate ast ctx)
            req (:invoke r1)]
        (is (= {:bean "pricing" :method "discount" :args [{"id" 1} 5]} req))
        (let [ctx2 (assoc ctx :invoked {["pricing" "discount" [{"id" 1} 5]] 10})
              r2 (el/evaluate ast ctx2)]
          (is (= {:bean "audit" :method "log" :args [2]} (:invoke r2)))
          (is (= {:value "done"}
                 (el/evaluate ast (assoc-in ctx2 [:invoked ["audit" "log" [2]]] "done")))))))
    (testing "nil results are results"
      (is (= {:value nil} (el/run "${pricing.discount(1)}"
                                  (assoc ctx :invoked {["pricing" "discount" [1]] nil})))))
    (testing "variable wins over bean"
      (is (= {:value 3} (el/run "${pricing.size()}" (assoc-in ctx [:vars "pricing"] [1 2 3])))))
    (testing "short-circuit avoids invoke"
      (is (= {:value false} (el/run "${false && pricing.discount(1)}" ctx))))
    (testing "implicit objects are passed as plain maps"
      (let [r (el/run "${pricing.discount(execution)}"
                      (assoc ctx :execution {:id "e1"}))]
        (is (= {:id "e1" :variables {"order" {"id" 1} "x" 2}} (first (get-in r [:invoke :args]))))))
    (testing "unknown bean method and unknown names"
      (is (error? "${pricing.nope(1)}" ctx))
      (is (error? "${ghost.run(1)}" ctx)))))

(deftest static-check
  (let [beans {"pricing" {"discount" 1}}]
    (is (empty? (el/check (el/parse "${pricing.discount(1) + execution.getVariable('a')}") {:beans beans})))
    (is (= [{:problem :unknown-bean-method :bean "pricing" :method "nope"}]
           (el/check (el/parse "${pricing.nope(1)}") {:beans beans})))
    (is (= [{:problem :method-not-allowed :method "exec" :arity 0}]
           (el/check (el/parse "${s.length().exec()}") {})))
    (is (= [{:problem :unknown-function :name "foo" :arity 0}] (el/check (el/parse "${foo()}") {})))
    (is (= [{:problem :unknown-property :target "execution" :name "bogus"}]
           (el/check (el/parse "${execution.bogus}") {})))
    (is (empty? (el/check (el/parse "${a.b(1)}") {})))
    (is (= #{"a" "b"} (el/refs (el/parse "${a + b.c(execution.id)}"))))))

;; properties

(def gen-small (gen/large-integer* {:min -1000000 :max 1000000}))

(defspec arithmetic-matches-clojure 200
  (prop/for-all [a gen-small b gen-small c gen-small]
                (let [ctx {:vars {"a" a "b" b "c" c}}]
                  (and (= (+ a (* b c)) (val-of "${a + b * c}" ctx))
                       (= (- (- a b) c) (val-of "${a - b - c}" ctx))
                       (= (* (+ a b) c) (val-of "${(a + b) * c}" ctx))
                       (= (< a b) (val-of "${a < b}" ctx))
                       (= (not (< a b)) (val-of "${a ge b}" ctx))))))

(defspec numeric-strings-coerce 200
  (prop/for-all [a gen-small b gen-small]
                (and (= (+ a b) (val-of "${x + y}" {:vars {"x" (str a) "y" b}}))
                     (= (= a b) (val-of "${x == y}" {:vars {"x" (str a) "y" b}})))))

(defspec division-and-modulo 200
  (prop/for-all [a gen-small b (gen/such-that (complement zero?) gen-small)]
                (let [ctx {:vars {"a" a "b" b}}]
                  (and (= (/ (double a) (double b)) (val-of "${a / b}" ctx))
                       (= (rem a b) (val-of "${a % b}" ctx))))))

(defspec literal-text-is-identity 200
  (prop/for-all [s (gen/fmap #(apply str %) (gen/vector (gen/elements (seq "abc 12$#{}.-_")) 0 20))]
                (let [s (str/replace s #"[$#]\{" "x")]
                  (= s (val-of s {})))))

(defspec ternary-and-logic 200
  (prop/for-all [p gen/boolean q gen/boolean]
                (let [ctx {:vars {"p" p "q" q}}]
                  (and (= (if p 1 2) (val-of "${p ? 1 : 2}" ctx))
                       (= (and p q) (val-of "${p && q}" ctx))
                       (= (or p q) (val-of "${p or q}" ctx))
                       (= (not p) (val-of "${!p}" ctx))))))

(defspec equality-is-symmetric 200
  (prop/for-all [a (gen/one-of [gen-small (gen/fmap str gen-small) gen/boolean (gen/return nil)])
                 b (gen/one-of [gen-small (gen/fmap str gen-small) gen/boolean (gen/return nil)])]
                (let [ctx {:vars {"a" a "b" b}}
                      run #(try (val-of % ctx) (catch clojure.lang.ExceptionInfo _ ::err))]
                  (and (= (run "${a == b}") (run "${b == a}"))
                       (let [e (run "${a == b}")] (or (= e ::err) (= (not e) (run "${a != b}"))))))))

(defspec concat-stringifies 200
  (prop/for-all [a gen-small b (gen/fmap str gen/string-alphanumeric)]
                (= (str "x" a "-" b) (val-of "x${a}-${b}" {:vars {"a" a "b" b}}))))
