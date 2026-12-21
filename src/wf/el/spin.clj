;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.el.spin
  "Read-only Spin subset: S(), JSON(), XML() with accessors. No reflection, no mapTo."
  (:require [charred.api :as json]
            [clojure.data.xml :as xml]
            [clojure.string :as str]
            [wf.el.coerce :as c]))

(defrecord Spin [kind node])

(defn- parse-json
  [s]
  (try (json/read-json s)
       (catch Exception e (c/el-error "invalid JSON" {:cause (ex-message e)}))))

(defn- parse-xml
  [s]
  (try (let [doc (xml/parse-str s :support-dtd false :namespace-aware false)]
         (dorun (tree-seq map? #(filter map? (:content %)) doc))
         (dorun (tree-seq coll? seq (:content doc)))
         doc)
       (catch Exception e (c/el-error "invalid XML" {:cause (ex-message e)}))))

(defn- text-of
  [e]
  (cond (string? e) e
        (map? e) (apply str (map text-of (:content e)))
        (sequential? e) (apply str (map text-of e))
        :else ""))

(defn- wrap
  [kind node]
  (->Spin kind node))

(defn make
  "Build a Spin value from a string or already parsed data. kind: :json :xml or nil (detect)."
  [kind v]
  (cond
    (instance? Spin v) v
    (string? v)
    (let [t (str/triml v)
          k (or kind (if (str/starts-with? t "<") :xml :json))]
      (if (= k :xml) (wrap :xml (parse-xml v)) (wrap :json (parse-json v))))
    (and (nil? kind) (or (map? v) (sequential? v))) (wrap :json v)
    (= kind :json) (wrap :json v)
    :else (c/el-error "cannot create Spin value" {:value v})))

(defn to-text
  [^Spin s]
  (case (:kind s)
    :json (json/write-json-str (:node s))
    :xml (xml/emit-str (:node s))
    :xml-attr (str (:value (:node s)))))

(defn- elem-name
  [e]
  (name (:tag e)))
(defn- children
  [e]
  (filter map? (:content e)))

(defn- arity-check
  [m args ok]
  (when-not (ok (count args)) (c/el-error (str "wrong argument count for " m) {})))

(defn call
  "Invoke method m on Spin s. Returns nil-safe plain values or Spin."
  [^Spin s m args]
  (let [n (:node s)
        a1 (first args)]
    (case (:kind s)
      :json
      (case m
        "prop" (do (arity-check m args #{1})
                   (if (and (map? n) (contains? n a1))
                     (wrap :json (get n a1))
                     (c/el-error (str "no such property " a1) {})))
        "hasProp" (and (map? n) (contains? n a1))
        "elements" (if (sequential? n) (mapv #(wrap :json %) n) (c/el-error "not an array" {}))
        "fieldNames" (if (map? n) (vec (keys n)) (c/el-error "not an object" {}))
        "isObject" (map? n)
        "isArray" (sequential? n)
        "isNull" (nil? n)
        "isString" (string? n)
        "isNumber" (number? n)
        "isBoolean" (boolean? n)
        "isValue" (not (or (map? n) (sequential? n)))
        "value" (if (or (map? n) (sequential? n)) (c/el-error "not a value node" {}) n)
        "stringValue" (if (string? n) n (c/el-error "not a string" {}))
        "numberValue" (if (number? n) n (c/el-error "not a number" {}))
        "boolValue" (if (boolean? n) n (c/el-error "not a boolean" {}))
        "toString" (to-text s))
      :xml
      (case m
        "attr" (let [v (get-in n [:attrs (keyword a1)])]
                 (if (some? v)
                   (wrap :xml-attr {:name a1 :value v})
                   (c/el-error (str "no such attribute " a1) {})))
        "hasAttr" (contains? (:attrs n) (keyword a1))
        "childElement" (if-let [e (first (filter #(= a1 (elem-name %)) (children n)))]
                         (wrap :xml e)
                         (c/el-error (str "no such child " a1) {}))
        "hasChildElement" (boolean (some #(= a1 (elem-name %)) (children n)))
        "childElements" (mapv #(wrap :xml %)
                              (if (seq args) (filter #(= a1 (elem-name %)) (children n)) (children n)))
        "textContent" (text-of n)
        "name" (elem-name n)
        "toString" (to-text s))
      :xml-attr
      (case m
        "value" (:value n)
        "name" (:name n)
        "toString" (str (:value n))))))

(def methods-by-kind
  {:json #{"prop" "hasProp" "elements" "fieldNames" "isObject" "isArray" "isNull" "isString"
           "isNumber" "isBoolean" "isValue" "value" "stringValue" "numberValue" "boolValue" "toString"}
   :xml #{"attr" "hasAttr" "childElement" "hasChildElement" "childElements" "textContent" "name" "toString"}
   :xml-attr #{"value" "name" "toString"}})

(def method-names (into #{} (mapcat identity) (vals methods-by-kind)))
