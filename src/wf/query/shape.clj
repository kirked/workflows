;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.shape
  "Result rows: snake_case columns to camelCase JSON keys (compatible API) or
   kebab keywords (native API)."
  (:require [camel-snake-kebab.core :as csk]
            [clojure.string :as str]
            [wf.id :as id]
            [wf.query.coerce :as coerce]))

(defn- row-key
  [k]
  (keyword (str/replace (name k) "_" "-")))

(defn- out-key
  [style k {:keys [camel]}]
  (case style
    :native k
    :compat (keyword (or camel (csk/->camelCase (name k))))))

(defn- out-value
  [style type v]
  (when (some? v)
    (case style
      :native v
      :compat (case type
                :uuid (id/uuid->text v)
                :instant (coerce/format-date v)
                v))))

(defn row-mapper
  "Fn from a raw JDBC row (lower case keys) to the API shape, for the entity's
   selected columns."
  [entity style]
  (let [cols (->> (:columns entity)
                  (remove (comp :hidden val))
                  (mapv (fn [[k c]]
                          [(keyword (str/replace (name k) "-" "_")) k (:type c) (out-key style k c)])))]
    (fn [row]
      (reduce (fn [m [rk _ type ok]]
                (assoc m ok (out-value style type (coerce/->output type (get row rk)))))
              {} cols))))

(defn key-values
  "Normalised values of the entity's order columns in a raw row, for cursors."
  [entity row]
  (mapv (fn [[k]]
          (coerce/->output (get-in entity [:columns k :type])
                           (get row (keyword (str/replace (name k) "-" "_")))))
        (:order entity)))

(def ^:no-doc row-key* row-key)
