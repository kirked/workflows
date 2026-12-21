;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.openapi
  "Generates Malli schemas (EDN data) from the Camunda OpenAPI document.
   Dev tool: `(write!)` regenerates resources/openapi/camunda-7.24.malli.edn."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.walk :as walk]
            [malli.core :as m]))

(def source-resource "openapi/camunda-7.24.json")
(def output-file "resources/openapi/camunda-7.24.malli.edn")

;; keys that do not round-trip through the EDN reader stay strings
(defn- prop-key
  [k]
  (let [kw (keyword k)]
    (if (= kw (read-string (pr-str kw))) kw k)))

(defn- ref-key
  [ref]
  (keyword "camunda" (subs ref (count "#/components/schemas/"))))

(declare ->malli)

(defn- object->malli
  [{:strs [properties required additionalProperties]}]
  (let [req (set required)
        props (for [[k v] properties]
                (let [k (try (prop-key k) (catch Exception _ k))]
                  (if (contains? req (if (keyword? k) (name k) k))
                    [k (->malli v)]
                    [k {:optional true} (->malli v)])))]
    (cond
      (and (empty? props) (map? additionalProperties))
      [:map-of :string (->malli additionalProperties)]

      (and (empty? props) (not (false? additionalProperties)))
      [:map-of :string :any]

      :else (into [:map] props))))

(defn- ->malli*
  [{:strs [type enum items properties] :as s}]
  (cond
    (get s "$ref") [:ref (ref-key (get s "$ref"))]
    (get s "allOf") (into [:and] (map ->malli) (get s "allOf"))
    (or (get s "oneOf") (get s "anyOf")) (into [:or] (map ->malli) (or (get s "oneOf") (get s "anyOf")))
    (and enum (every? string? enum)) (into [:enum] enum)
    (or (= type "object") properties) (object->malli s)
    (= type "array") [:sequential (if items (->malli items) :any)]
    (= type "string") :string
    (= type "integer") :int
    (= type "number") 'number?
    (= type "boolean") :boolean
    :else :any))

(defn- ->malli
  [s]
  (let [m (->malli* s)]
    (if (get s "nullable") [:maybe m] m)))

(defn- json-schema
  [content]
  (get-in content ["application/json" "schema"]))

(defn- param
  [{:strs [name required schema]}]
  {:name name :required (boolean required) :schema (->malli (or schema {}))})

(defn- operation
  [path method {:strs [operationId parameters requestBody responses]}]
  (let [by-in (group-by #(get % "in") parameters)
        body (some-> requestBody (get "content") json-schema)]
    [operationId
     (cond-> {:method (keyword method)
              :path path
              :params {:path (mapv param (by-in "path"))
                       :query (mapv param (by-in "query"))}
              :responses (into (sorted-map)
                               (keep (fn [[code r]]
                                       (when-let [s (json-schema (get r "content"))]
                                         [code (->malli s)])))
                               responses)}
       body (assoc :request (->malli body)))]))

(defn generate
  "OpenAPI document (parsed, string keys) -> {:registry {...} :operations {id op}}."
  [doc]
  {:registry (into (sorted-map)
                   (map (fn [[k v]] [(ref-key (str "#/components/schemas/" k)) (->malli v)]))
                   (get-in doc ["components" "schemas"]))
   :operations (into (sorted-map)
                     (for [[path item] (get doc "paths")
                           [method op] item
                           :when (map? op)]
                       (operation path method op)))})

(def overrides-resource "openapi/overrides.edn")

(defn- apply-override
  [doc {:keys [at set ops response]}]
  (cond
    at (if (nil? set)
         (update-in doc (butlast at) dissoc (last at))
         (assoc-in doc at set))
    ops (reduce (fn [doc [path item]]
                  (reduce (fn [doc [method op]]
                            (if (and (map? op) (contains? (clojure.core/set ops) (get op "operationId")))
                              (assoc-in doc ["paths" path method "responses" response]
                                        {"description" "Camunda's error body."
                                         "content" {"application/json"
                                                    {"schema" {"$ref" "#/components/schemas/ExceptionDto"}}}})
                              doc))
                          doc item))
                doc (get doc "paths"))
    :else doc))

(defn read-doc
  "The OpenAPI document with overrides.edn applied."
  []
  (let [doc (with-open [r (io/reader (io/resource source-resource))]
              (json/read-json r))
        overrides (some-> (io/resource overrides-resource) slurp read-string)]
    (reduce apply-override doc overrides)))

(defn write!
  []
  (let [out (generate (read-doc))]
    (binding [*print-namespace-maps* false]
      (spit output-file (with-out-str (pp/pprint out))))
    (-> out :operations count)))

(defn load-schemas
  "The generated EDN, from the classpath."
  []
  (some-> (io/resource "openapi/camunda-7.24.malli.edn") slurp read-string))

(defn registry
  [{:keys [registry]}]
  (merge (m/default-schemas) registry))

(defn operation-schema
  "Malli schema (with registry) for the response of `op-id` at `status` (string)."
  [schemas op-id status]
  (when-let [s (get-in schemas [:operations op-id :responses status])]
    (m/schema s {:registry (registry schemas)})))

(defn operation-example
  "First JSON example of the 200 response of `op-id`, keywordized."
  [doc op-id]
  (some (fn [[_ item]]
          (some (fn [[_ op]]
                  (when (and (map? op) (= op-id (get op "operationId")))
                    (some-> (get-in op ["responses" "200" "content" "application/json" "examples"])
                            first val (get "value") walk/keywordize-keys)))
                item))
        (get doc "paths")))
