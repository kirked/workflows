;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns hooks.style
  "Layout rules for definitions: the parameter vector of a single-arity defn
   starts on its own line, a return type hint sits on the same line as the
   vector, and docstring continuation lines align with the docstring text."
  (:require
   [clj-kondo.hooks-api :as api]
   [clojure.string :as str]))

(defn- finding
  [n message type]
  (api/reg-finding! (assoc (meta n) :message message :type type)))

(defn- multi-line-string?
  [n]
  (some? (:lines n)))

(defn- string-node?
  [n]
  (or (multi-line-string? n)
      (and (api/token-node? n) (string? (:value n)))))

(defn- check-doc
  [n]
  (when (and n (multi-line-string? n))
    (let [{:keys [row col]} (meta n)]
      (doseq [[i line] (map-indexed vector (rest (:lines n)))]
        (when (and (not (str/blank? line))
                   (< (count (take-while #{\space} line)) col))
          (api/reg-finding!
           {:row (+ row 1 i) :col 1 :end-row (+ row 1 i) :end-col (inc (count line))
            :message (str "docstring continuation lines should align with the text, "
                          "not the opening quote (indent " col ")")
            :type :docstring-indent}))))))

(defn- type-hint?
  [m]
  (and (api/token-node? m)
       (let [v (:value m)]
         (or (symbol? v) (string? v)))))

(defn- start-row
  [n]
  (or (some-> n :meta first meta :row) (:row (meta n))))

(defn- check-layout
  [[_ name-node & more]]
  (when (some type-hint? (:meta name-node))
    (finding name-node "put the return type hint before the parameter vector, on its line"
             :defn-layout))
  (let [[prev more] (loop [prev name-node
                           more more]
                      (let [n (first more)]
                        (if (and n (or (string-node? n) (api/map-node? n)))
                          (recur n (rest more))
                          [prev more])))
        unit (first more)]
    (when (and unit (api/vector-node? unit))
      (when (= (start-row unit) (:end-row (meta prev)))
        (finding unit "the parameter vector should start on a new line" :defn-layout))
      (when-let [hint (first (:meta unit))]
        (when (not= (:row (meta hint)) (:row (meta unit)))
          (finding unit "the return type hint should be on the same line as the parameter vector"
                   :defn-layout))))))

(defn check
  [{:keys [node]}]
  (let [[head _ & more :as children] (:children node)
        sym (some-> head :value)]
    (case (when (symbol? sym) (name sym))
      ("defn" "defn-") (do (check-layout children)
                           (check-doc (first more)))
      ("defmacro" "defmulti" "ns") (check-doc (first more))
      "def" (when (> (count children) 3) (check-doc (first more)))
      nil))
  nil)
