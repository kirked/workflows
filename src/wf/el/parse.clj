;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.el.parse
  "Precedence parser: tokens to EDN AST.
   Nodes: [:el/lit v] [:el/ref name] [:el/prop e name] [:el/index e k] [:el/fn name args]
   [:el/method e name args] [:el/neg e] [:el/not e] [:el/empty e] [:el/if c a b]
   [:el/concat parts] and binary [:el/+ a b] ... [:el/and a b] [:el/or a b]."
  (:require [wf.el.lex :as lex]))

(def ^:private reserved #{"and" "or" "not" "eq" "ne" "lt" "gt" "le" "ge" "div" "mod" "empty"
                          "true" "false" "null" "instanceof"})

(def ^:private levels
  [{"||" :el/or "or" :el/or}
   {"&&" :el/and "and" :el/and}
   {"==" :el/== "eq" :el/== "!=" :el/!= "ne" :el/!=}
   {"<" :el/< "lt" :el/< ">" :el/> "gt" :el/> "<=" :el/<= "le" :el/<= ">=" :el/>= "ge" :el/>=}
   {"+" :el/+ "-" :el/-}
   {"*" :el/* "/" :el/div "div" :el/div "%" :el/mod "mod" :el/mod}])

(defn- parse-tokens
  [toks]
  (let [toks (vec toks)
        n (count toks)
        i (volatile! 0)
        peek* (fn [] (when (< @i n) (nth toks @i)))
        pos (fn [] (if-let [t (peek*)] (:pos (meta t)) "end"))
        next! (fn [] (let [t (nth toks @i)] (vswap! i inc) t))
        op? (fn [t o] (and t (= :op (first t)) (= o (second t))))
        word? (fn [t w] (and t (= :word (first t)) (= w (second t))))
        expect! (fn [o] (if (op? (peek*) o) (next!) (lex/fail (str "expected " o) (pos))))]
    (letfn [(binop-of [lvl t]
              (when t
                (case (first t)
                  :op (get lvl (second t))
                  :word (get lvl (second t))
                  nil)))
            (parse-expr []
              (let [c (parse-level 0)]
                (if (op? (peek*) "?")
                  (do (next!)
                      (let [a (parse-expr)]
                        (expect! ":")
                        [:el/if c a (parse-expr)]))
                  c)))
            (parse-level [k]
              (if (= k (count levels))
                (parse-unary)
                (let [lvl (nth levels k)]
                  (loop [l (parse-level (inc k))]
                    (if-let [o (binop-of lvl (peek*))]
                      (do (next!) (recur [o l (parse-level (inc k))]))
                      l)))))
            (parse-unary []
              (let [t (peek*)]
                (cond
                  (op? t "-") (do (next!) [:el/neg (parse-unary)])
                  (op? t "!") (do (next!) [:el/not (parse-unary)])
                  (word? t "not") (do (next!) [:el/not (parse-unary)])
                  (word? t "empty") (do (next!) [:el/empty (parse-unary)])
                  :else (parse-suffix (parse-primary)))))
            (parse-args []
              (expect! "(")
              (if (op? (peek*) ")")
                (do (next!) [])
                (loop [args [(parse-expr)]]
                  (cond
                    (op? (peek*) ",") (do (next!) (recur (conj args (parse-expr))))
                    :else (do (expect! ")") args)))))
            (parse-suffix [e]
              (let [t (peek*)]
                (cond
                  (op? t ".")
                  (do (next!)
                      (let [w (peek*)]
                        (when-not (= :word (first w)) (lex/fail "expected property name" (pos)))
                        (next!)
                        (if (op? (peek*) "(")
                          (recur-suffix [:el/method e (second w) (parse-args)])
                          (recur-suffix [:el/prop e (second w)]))))
                  (op? t "[")
                  (do (next!)
                      (let [k (parse-expr)]
                        (expect! "]")
                        (recur-suffix [:el/index e k])))
                  :else e)))
            (recur-suffix [e] (parse-suffix e))
            (parse-primary []
              (let [t (peek*)]
                (when-not t (lex/fail "unexpected end of expression" "end"))
                (case (first t)
                  :num (do (next!) [:el/lit (second t)])
                  :str (do (next!) [:el/lit (second t)])
                  :op (if (op? t "(")
                        (do (next!) (let [e (parse-expr)] (expect! ")") e))
                        (lex/fail (str "unexpected " (second t)) (pos)))
                  :word (let [w (second t)]
                          (next!)
                          (case w
                            "true" [:el/lit true]
                            "false" [:el/lit false]
                            "null" [:el/lit nil]
                            (cond
                              (contains? reserved w) (lex/fail (str "unexpected keyword " w) (:pos (meta t)))
                              (op? (peek*) "(") [:el/fn w (parse-args)]
                              :else [:el/ref w]))))))]
      (when (zero? n) (lex/fail "empty expression" 0))
      (let [e (parse-expr)]
        (when (< @i n) (lex/fail (str "unexpected " (second (peek*))) (pos)))
        e))))

(defn parse
  "Parse a template string such as \"order-${id}\" into an AST."
  [s]
  (let [parts (lex/split-template s)
        asts (mapv (fn [[k v]] (if (= k :text) [:el/lit v] (parse-tokens v))) parts)]
    (case (count asts)
      0 [:el/lit ""]
      1 (first asts)
      [:el/concat asts])))
