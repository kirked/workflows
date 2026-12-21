;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.el
  "JUEL interpreter: parse to EDN, evaluate purely, no reflection."
  (:require [wf.el.coerce :as co]
            [wf.el.eval :as ev]
            [wf.el.lex :as lex]
            [wf.el.parse :as ps]))

(defn expression?
  "True if s contains a ${...} or #{...} part (unescaped)."
  [s]
  (boolean (some #(= :expr (first %)) (lex/split-template s))))

(defn parse
  "Template string to AST. Throws ex-info {:type :el/parse-error}."
  [s]
  (ps/parse s))

(defn literal?
  [ast]
  (= :el/lit (first ast)))

(defn evaluate
  "Pure. ctx: {:vars {} :beans {bean {method fn-or-anything}} :invoked {[bean method args] result}
   :now inst :user-id :user-groups :authenticated-user-id :execution {} :task {} :external-task {}
   :local-vars {}}. Returns {:value v} or {:invoke {:bean :method :args}} when a bean call
   has no entry in :invoked; re-run with the result added to continue. Throws ex-info
   {:type :el/eval-error} on failure."
  [ast ctx]
  (ev/evaluate ast ctx))

(defn run
  "Parse and evaluate a template string."
  [s ctx]
  (evaluate (parse s) ctx))

(def coerce co/coerce)

(defn- nodes
  [ast]
  (tree-seq vector? (fn [n]
                      (case (first n)
                        :el/lit nil
                        :el/ref nil
                        :el/prop [(nth n 1)]
                        :el/index [(nth n 1) (nth n 2)]
                        :el/fn (nth n 2)
                        :el/method (cons (nth n 1) (nth n 3))
                        :el/concat (nth n 1)
                        (filter vector? (rest n))))
            ast))

(defn bean-calls
  "Candidate bean calls (receiver is a plain identifier that is not an implicit object, method
   is not a known String/collection/date/Spin method):
   [{:bean :method :arity}]. Whether the name is a variable is only known at run time."
  [ast]
  (->> (nodes ast)
       (keep (fn [n]
               (when (and (= :el/method (first n))
                          (= :el/ref (first (nth n 1)))
                          (not (ev/implicit-names (second (nth n 1))))
                          (not (ev/value-method? (nth n 2) (count (nth n 3)))))
                 {:bean (second (nth n 1)) :method (nth n 2) :arity (count (nth n 3))})))
       distinct
       vec))

(defn refs
  "Free identifiers (variables or beans) read by the AST, excluding implicit objects."
  [ast]
  (->> (nodes ast)
       (keep #(when (and (= :el/ref (first %)) (not (ev/implicit-names (second %)))) (second %)))
       (into (sorted-set))))

(defn check
  "Static check against the allowlist; returns a vector of problems (empty if ok).
   opts {:beans {bean {method ...}}}: when given, a call on a plain identifier whose method is not
   a known value method must be a registered bean method."
  [ast {:keys [beans]}]
  (vec
   (for [n (nodes ast)
         :let [tag (first n)
               problem
               (case tag
                 :el/fn (let [[_ f args] n]
                          (when-not (contains? (get ev/builtin-fns f) (count args))
                            {:problem :unknown-function :name f :arity (count args)}))
                 :el/prop (let [[_ t p] n]
                            (when (and (= :el/ref (first t))
                                       (contains? ev/implicit-props (second t))
                                       (not (contains? (ev/implicit-props (second t)) p)))
                              {:problem :unknown-property :target (second t) :name p}))
                 :el/method (let [[_ t m args] n
                                  bean? (and (= :el/ref (first t)) (not (ev/implicit-names (second t))))
                                  ok? (ev/known-method? m (count args))]
                              (cond
                                (and bean? beans (not ok?) (not (contains? (get beans (second t)) m)))
                                {:problem :unknown-bean-method :bean (second t) :method m}
                                (and (not bean?) (not ok?))
                                {:problem :method-not-allowed :method m :arity (count args)}))
                 nil)]
         :when problem]
     problem)))
