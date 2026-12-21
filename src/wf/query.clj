;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query
  "Query builder for the list endpoints (D8.1 filters, D8.4 cursors).

   A spec is data:
     {:entity :process-instance        ; key in resources/query/entities.edn
      :style  :compat                  ; or :native (default :compat)
      :filter {\"businessKey\" \"A-1\"}   ; Camunda names (compat) or column names (native)
      :open   true                     ; true (default), false or :any
      ;; compat
      :sort [{:by \"instanceId\" :order \"asc\"}] :first-result 0 :max-results 50
      ;; native
      :limit 50 :after \"<cursor>\"
      ;; either; only rows the principal may read (see wf.authz)
      :authz {:principal {:user-id \"kim\" :groups [\"g\"]} :rules [...]}}

   Unknown entities, filters, sorts and bad values throw ex-info with
   :type :wf.query/invalid (see wf.query.error), never reach SQL."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.query.build :as build]
            [wf.query.cursor :as cursor]
            [wf.query.registry :as reg]
            [wf.query.shape :as shape]
            [wf.query.snippets :as snippets]
            [wf.store.dialect :as dialect]))

(defn engine
  "Builder for a dialect (:h2 or :postgres), optionally with another registry."
  ([kind] (engine kind @reg/default-registry))
  ([kind registry]
   {:kind kind
    :registry registry
    :snippets (snippets/load-snippets (dialect/check-kind! kind))}))

(def select-sqlvec build/select-sqlvec)
(def count-sqlvec build/count-sqlvec)
(def parse-variables-param build/parse-variables-param)

(defn entities
  [engine]
  (sort (keys (get-in engine [:registry :entities]))))

(defn filter-names
  "Filter names accepted for the entity in the style."
  [engine entity style]
  (let [e (reg/entity (:registry engine) entity)]
    (sort (keys (case style :compat (:filters e) :native (:native-filters e))))))

(def ^:private jdbc-opts {:builder-fn rs/as-unqualified-lower-maps})

(defn fetch!
  "Runs the spec on `db`. Returns {:items [mapped rows] :next cursor-or-nil};
   :next is only set for native lists with more rows."
  [db engine spec]
  (let [{:keys [sqlvec entity style limit]} (build/select engine spec)
        rows   (jdbc/execute! db sqlvec jdbc-opts)
        shown  (if limit (take limit rows) rows)
        mapper (shape/row-mapper entity style)]
    {:items (mapv mapper shown)
     :next  (when (and limit (> (count rows) limit))
              (cursor/encode (mapv #(get-in entity [:columns (first %) :type]) (:order entity))
                             (shape/key-values entity (last shown))))}))

(defn count!
  "Number of rows matching the spec's filters."
  [db engine spec]
  (long (:total (jdbc/execute-one! db (count-sqlvec engine spec) jdbc-opts))))
