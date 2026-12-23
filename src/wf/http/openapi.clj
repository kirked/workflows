;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.openapi
  "GET /api/schema: an OpenAPI 3.0 document from the Malli request schemas and the query registry."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [malli.json-schema :as js]
            [wf.http.commands :as commands]
            [wf.http.nativereports :as reports]
            [wf.query :as q]))

(def ^:private column-schema
  {:uuid {:type "string" :format "uuid"}
   :instant {:type "string" :format "date-time"}
   :int {:type "integer"}
   :num {:type "number"}
   :bool {:type "boolean"}
   :text {:type "string"}})

(defn- hoist
  "[schema components]: local definitions moved under #/components/schemas."
  [schema]
  (let [defs (atom {})
        s (walk/postwalk
           (fn [x]
             (cond
               (and (map? x) (:definitions x)) (do (swap! defs merge (:definitions x))
                                                   (dissoc x :definitions))
               (and (map? x) (string? (:$ref x)))
               (update x :$ref #(.replace ^String % "#/definitions/" "#/components/schemas/"))
               :else x))
           schema)]
    [s @defs]))

(def ^:private content-types ["application/json" "application/edn"])

(defn- content
  [schema]
  (zipmap content-types (repeat {:schema schema})))

(def ^:private error-ref {:$ref "#/components/schemas/Error"})

(defn- operation
  [summary schema & {:as extra}]
  (merge {:summary summary
          :responses {"200" {:description "OK" :content (content schema)}
                      "default" {:description "Error" :content (content error-ref)}}}
         extra))

(defn- query-param
  [n schema]
  {:name n :in "query" :required false :schema schema})

(def ^:private id-param [{:name "id" :in "path" :required true :schema (column-schema :uuid)}])

(def ^:private paging
  [(query-param "limit" {:type "integer" :minimum 1 :maximum 1000})
   (query-param "after" {:type "string"})])

(defn- filter-schema
  [e {:keys [kind column type sql]}]
  (case kind
    :variables {:type "array" :items {:type "string"}}
    :raw (column-schema (or type (if (str/includes? sql "?") :text :bool)))
    (column-schema (get-in e [:columns column :type]))))

(defn- resource-paths
  [engine [segment {:keys [entity]}]]
  (let [e (get-in engine [:registry :entities entity])
        item {:type "object"
              :properties (into (sorted-map)
                                (for [[k c] (:columns e) :when (not (:hidden c))]
                                  [k (column-schema (:type c))]))}
        filters (for [n (q/filter-names engine entity :native)]
                  (query-param n (filter-schema e (get-in e [:native-filters n]))))]
    [[(str "/api/" segment)
      {:get (operation (str "List " segment)
                       {:type "object" :properties {:items {:type "array" :items item}
                                                    :next {:type "string"}}}
                       :parameters (vec (concat (when (:open-col e)
                                                  [(query-param "open" {:type "boolean"})])
                                                filters paging)))}]
     [(str "/api/" segment "/{id}")
      {:get (operation (str "Read one of " segment) item
                       :parameters (if (#{:user :group} entity)
                                     [{:name "id" :in "path" :required true :schema (column-schema :text)}]
                                     id-param))}]]))

(defn- report-path
  [[path summary params]]
  [path
   {:get (operation summary {:type "object"}
                    :parameters
                    (into (if (str/includes? path "{name}")
                            [{:name "name" :in "path" :required true :schema {:type "string"}}]
                            [])
                          (for [[n t] params
                                :let [required? (str/ends-with? n "*")]]
                            (assoc (query-param (str/replace n "*" "") (column-schema t))
                                   :required required?))))}])

(defn document
  [engine resources]
  (let [[command components] (hoist (js/transform commands/requests))
        paths (-> (sorted-map)
                  (into (mapcat #(resource-paths engine %)) resources)
                  (into (map report-path) reports/catalog))]
    {:openapi "3.0.3"
     :info {:title "wf native API" :version "1"}
     :paths
     (-> paths
         (assoc "/api/commands"
                {:post (operation "Run one command" {:type "object"}
                                  :requestBody {:required true :content (content command)})}
                "/api/runs/{id}/events"
                {:get (operation "Events of a run, in order; stream=history gives its imported history (D11.5)"
                                 {:type "object"}
                                 :parameters (-> id-param
                                                 (into paging)
                                                 (conj (query-param "stream" {:type "string" :enum ["run" "history"]
                                                                              :default "run"}))))}
                "/api/files/{id}"
                {:get {:summary "Download a file" :parameters id-param
                       :responses {"200" {:description "Content"}}}}
                "/api/jobs/claim"
                {:post (operation "Lock external tasks of topics for a worker" {:type "object"}
                                  :requestBody {:required true
                                                :content (content {:type "object"})})}
                "/api/schema" {:get (operation "This document" {:type "object"})}
                "/api/me" {:get (operation "The caller and the rules that apply to them" {:type "object"})}
                "/api/definitions/{id}/diagram"
                {:get (operation "Elements drawn by the diagram interchange of a definition" {:type "object"}
                                 :parameters id-param)}
                "/api/definitions/{id}/elements"
                {:get (operation "Flow nodes and sequence flows of a process definition" {:type "object"}
                                 :parameters id-param)}
                "/api/definitions/{id}/xml"
                {:get {:summary "Download the deployed resource" :parameters id-param
                       :responses {"200" {:description "Content"}}}})
         (assoc-in ["/api/deployments" :post]
                   (operation "Deploy files" {:type "object"}
                              :requestBody {:required true
                                            :content {"multipart/form-data" {:schema {:type "object"}}}})))
     :components
     {:schemas (assoc components
                      "Error" {:type "object"
                               :properties {:error {:type "string"}
                                            :message {:type "string"}
                                            :explain {}}
                               :required ["error" "message"]})}}))
