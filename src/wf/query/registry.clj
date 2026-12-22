;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.registry
  "The entity registry (resources/query/entities.edn): loading, inheritance,
   derived native filters and validation. Later phases add entities as data."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wf.query.coerce :as coerce]
            [wf.query.error :as err]))

(def ^:private ident-re #"[a-z_][a-z0-9_]*\.[a-z_][a-z0-9_]*")
(def ops #{:eq :neq :gt :gteq :lt :lteq :like :in :ieq :ineq :ilike :inlike :nlike :nin :eq-ms})
(def ^:private kinds #{:cmp :raw :never :ignore :variables})

(defn plain-ident?
  [s]
  (boolean (and (string? s) (re-matches ident-re s))))

(defn alias-of
  "Alias part of a simple identifier such as \"r.run_id\"."
  [expr]
  (first (str/split expr #"\.")))

(defn- abstract?
  [k]
  (str/starts-with? (name k) "_"))

(defn- merge-entity
  [parent child]
  (reduce-kv
   (fn [acc k v]
     (case k
       (:columns :filters :sorts :native-extra) (update acc k merge v)
       :where (update acc k (fnil into []) v)
       :joins (update acc k (fn [js]
                              (let [seen (set (map :alias js))]
                                (into (vec js) (remove (comp seen :alias)) v))))
       :extends acc
       (assoc acc k v)))
   parent child))

(defn- resolve-entity
  [raw k]
  (let [e (get raw k)]
    (when-not e (throw (ex-info "Unknown parent entity" {:entity k})))
    (reduce merge-entity {}
            (concat (map #(resolve-entity raw %) (:extends e)) [e]))))

(defn- kebab->snake
  [k]
  (str/replace (name k) "-" "_"))

(defn- native-filters
  "Equality on every plain column, and -from (>=) / -to (<) on ordered ones, plus the entity's
   :native-extra filters, each {:same name} of a compatible one or its own definition."
  [{:keys [columns native-extra filters]}]
  (into (update-vals (or native-extra {}) (fn [{:keys [same] :as d}] (if same (get filters same) d)))
        (mapcat (fn [[k {:keys [expr type hidden]}]]
                  (when (and (not hidden) (not= k :open) (plain-ident? expr))
                    (let [n (name k)]
                      (cond-> [[n {:column k :op :eq}]]
                        (#{:instant :int :num} type)
                        (into [[(str n "-from") {:column k :op :gteq}]
                               [(str n "-to") {:column k :op :lt}]]))))))
        columns))

(defn- problem!
  [entity msg data]
  (throw (ex-info (str "Entity " entity ": " msg) (assoc data :entity entity))))

(defn- validate!
  [k {:keys [from pk columns filters sorts order joins] :as e}]
  (when-not (string? from) (problem! k "missing :from" {}))
  (when-not (seq pk) (problem! k "missing :pk" {}))
  (let [aliases (set (map :alias joins))]
    (doseq [[ck {:keys [expr type join]}] columns]
      (when-not (and (string? expr) (coerce/types type))
        (problem! k "bad column" {:column ck}))
      (when (and join (not (aliases join)))
        (problem! k "column joins an unknown alias" {:column ck :join join})))
    (doseq [{:keys [needs]} joins n needs]
      (when-not (aliases n) (problem! k "join needs an unknown alias" {:needs n})))
    (doseq [[fname {:keys [kind column op joins] :or {kind :cmp}}] filters]
      (when-not (kinds kind) (problem! k "bad filter kind" {:filter fname}))
      (when (= :cmp kind)
        (when-not (plain-ident? (get-in columns [column :expr]))
          (problem! k "filter column is missing or not a plain column" {:filter fname}))
        (when-not (ops op) (problem! k "bad filter operator" {:filter fname})))
      (doseq [a joins] (when-not (aliases a) (problem! k "filter joins an unknown alias" {:filter fname}))))
    (doseq [[sname ck] sorts]
      (let [{:keys [expr sort-expr]} (get columns ck)]
        (when-not (or (plain-ident? expr) (and sort-expr (string? expr)))
          (problem! k "sort column is missing or not a plain column" {:sort sname}))))
    (let [dirs (set (map second order))]
      (when (or (empty? order) (> (count dirs) 1) (not (every? #{:asc :desc} dirs)))
        (problem! k ":order needs columns that all run in one direction" {}))
      (doseq [[ck] order]
        (let [c (get columns ck)]
          (when-not (and c (not (:hidden c)) (plain-ident? (:expr c)))
            (problem! k "order column must be a selected plain column" {:column ck})))))
    (doseq [s pk] (when-not (plain-ident? s) (problem! k "bad :pk" {:pk s})))
    e))

(defn build
  "Registry from a map of raw entities."
  [raw]
  {:entities
   (into {}
         (comp (remove (comp abstract? key))
               (map (fn [[k _]]
                      (let [e (resolve-entity raw k)]
                        [k (-> (validate! k e)
                               (assoc :native-filters (native-filters e)))]))))
         raw)})

(defn load-registry
  ([] (load-registry "query/entities.edn"))
  ([resource]
   (build (edn/read-string (slurp (or (io/resource resource)
                                      (throw (ex-info "Entity file not found" {:resource resource}))))))))

(def default-registry (delay (load-registry)))

(defn entity
  [reg k]
  (or (get-in reg [:entities k])
      (err/fail! :unknown-entity (str "Unknown query entity " (pr-str k))
                 {:entity k :allowed (sort (keys (:entities reg)))})))

(defn column-name
  "SQL result alias of a column key."
  [k]
  (kebab->snake k))
