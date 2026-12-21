;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.preflight.db
  "Read-only Camunda 7 source: model XML and counts (DESIGN 11.2, 11.3 step 1).
   SQL is plain enough to run on PostgreSQL and H2. Every query is a SELECT."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.sql Blob Connection SQLException)))

(defn connect
  "Read-only autocommit connection. opts: :jdbc-url :user :password."
  ^Connection [{:keys [jdbc-url user password]}]
  (doto ^Connection (jdbc/get-connection (cond-> {:jdbcUrl jdbc-url}
                                           user (assoc :user user)
                                           password (assoc :password password)))
    (.setAutoCommit true)
    (.setReadOnly true)))

(defn- q
  [conn sql & params]
  (jdbc/execute! conn (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps}))

;; optional tables (CMMN, batches) may be absent; nil then
(defn- try-q
  [conn sql]
  (try (q conn sql) (catch SQLException _ nil)))

(defn- tbl
  [{:keys [schema prefix]} n]
  (str (when schema (str schema ".")) prefix n))

(defn- ->bytes
  ^bytes [b]
  (cond (bytes? b) b
        (instance? Blob b) (.getBytes ^Blob b 1 (int (.length ^Blob b)))))

(def ^:private uuid-re #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn id-format
  [s]
  (cond (nil? s) nil
        (re-matches #"[0-9]+" s) :numeric
        (re-matches uuid-re s) :uuid
        :else :other))

(defn- id-formats
  [conn o]
  (let [tally (fn [sql f]
                (reduce (fn [m row] (update m (id-format (f (:id_ row))) (fnil inc 0)))
                        {} (jdbc/plan conn [sql] {:builder-fn rs/as-unqualified-lower-maps})))]
    {:deployments (tally (str "SELECT ID_ FROM " (tbl o "ACT_RE_DEPLOYMENT")) identity)
     ;; definition ids are key:version:generated-id
     :definitions (tally (str "SELECT ID_ FROM " (tbl o "ACT_RE_PROCDEF")) #(last (str/split % #":")))
     :runs (tally (str "SELECT ID_ FROM " (tbl o "ACT_RU_EXECUTION") " WHERE PARENT_ID_ IS NULL") identity)}))

(defn- grouped-sources
  [conn o table kind runs]
  (->> (q conn (str "SELECT ID_, KEY_, VERSION_, DEPLOYMENT_ID_, RESOURCE_NAME_, TENANT_ID_ FROM "
                    (tbl o table) " ORDER BY KEY_, VERSION_"))
       (group-by (juxt :deployment_id_ :resource_name_))
       (map (fn [[[dep res] rows]]
              {:name (str res "@" dep)
               :kind kind
               :procs (mapv (fn [r] {:key (:key_ r)
                                     :label (str (:key_ r) ":v" (:version_ r))
                                     :id (:id_ r)
                                     :tenant (:tenant_id_ r)
                                     :runs (when runs (get runs (:id_ r) 0))})
                            rows)
               :load (fn []
                       (or (some-> (first (q conn (str "SELECT BYTES_ FROM " (tbl o "ACT_GE_BYTEARRAY")
                                                       " WHERE DEPLOYMENT_ID_ = ? AND NAME_ = ?")
                                             dep res))
                                   :bytes_ ->bytes)
                           (throw (ex-info "model resource missing in ACT_GE_BYTEARRAY"
                                           {:deployment dep :resource res}))))}))))

(defn- tenants
  [conn o]
  (let [by (fn [k table where]
             (for [r (q conn (str "SELECT TENANT_ID_, COUNT(*) AS C FROM " (tbl o table)
                                  " WHERE TENANT_ID_ IS NOT NULL" where " GROUP BY TENANT_ID_"))]
               [(:tenant_id_ r) k (long (:c r))]))]
    (->> (concat (by :definitions "ACT_RE_PROCDEF" "")
                 (by :decisions "ACT_RE_DECISION_DEF" "")
                 (by :deployments "ACT_RE_DEPLOYMENT" "")
                 (by :runs "ACT_RU_EXECUTION" " AND PARENT_ID_ IS NULL"))
         (reduce (fn [m [t k n]] (assoc-in m [t k] n)) (sorted-map))
         (mapv (fn [[t m]] (merge {:tenant t} m))))))

(defn- java-serialized
  [conn o labels]
  (->> (q conn (str "SELECT PROC_DEF_ID_, NAME_, TYPE_, TEXT_, TEXT2_, COUNT(*) AS C,"
                    " COUNT(DISTINCT PROC_INST_ID_) AS R FROM " (tbl o "ACT_RU_VARIABLE")
                    " WHERE TYPE_ = 'serializable' OR TEXT_ LIKE '%java-serialized%'"
                    " GROUP BY PROC_DEF_ID_, NAME_, TYPE_, TEXT_, TEXT2_"))
       (mapv (fn [r] {:def (get labels (:proc_def_id_ r) "(no definition)")
                      :name (:name_ r)
                      :class (or (:text2_ r) (:text_ r))
                      :count (long (:c r))
                      :runs (long (:r r))}))))

(defn- cmmn
  [conn o]
  (let [defs (try-q conn (str "SELECT KEY_, VERSION_, TENANT_ID_ FROM " (tbl o "ACT_RE_CASE_DEF")
                              " ORDER BY KEY_, VERSION_"))
        open (try-q conn (str "SELECT COUNT(*) AS C FROM " (tbl o "ACT_RU_CASE_EXECUTION")))]
    {:definitions (mapv (fn [r] {:key (:key_ r) :version (:version_ r) :tenant (:tenant_id_ r)}) defs)
     :open-executions (long (or (:c (first open)) 0))}))

(defn- batches
  [conn o]
  (mapv (fn [r] {:type (:type_ r) :count (long (:c r)) :total-jobs (some-> (:j r) long)})
        (try-q conn (str "SELECT TYPE_, COUNT(*) AS C, SUM(TOTAL_JOBS_) AS J FROM " (tbl o "ACT_RU_BATCH")
                         " GROUP BY TYPE_"))))

(defn- engines
  "Other engines show up as further sets of ACT_ tables (other schema or table prefix)."
  [conn]
  (->> (q conn "SELECT TABLE_SCHEMA, TABLE_NAME FROM INFORMATION_SCHEMA.TABLES
                WHERE UPPER(TABLE_NAME) LIKE '%ACT_RE_PROCDEF'")
       (mapv (fn [r] {:schema (:table_schema r)
                      :prefix (subs (:table_name r) 0 (- (count (:table_name r)) (count "ACT_RE_PROCDEF")))}))
       (sort-by (juxt :schema :prefix))
       vec))

(defn scan
  "{:sources [{:name :kind :procs :load}] :db {...}} for an open connection.
   opts: :schema :prefix select one engine's tables."
  [conn opts]
  (let [o (select-keys opts [:schema :prefix])
        runs (into {} (map (fn [r] [(:proc_def_id_ r) (long (:c r))]))
                   (q conn (str "SELECT PROC_DEF_ID_, COUNT(*) AS C FROM " (tbl o "ACT_RU_EXECUTION")
                                " WHERE PARENT_ID_ IS NULL AND PROC_DEF_ID_ IS NOT NULL GROUP BY PROC_DEF_ID_")))
        bpmn (grouped-sources conn o "ACT_RE_PROCDEF" :bpmn runs)
        dmn (grouped-sources conn o "ACT_RE_DECISION_DEF" :dmn nil)
        labels (into {} (for [s bpmn p (:procs s)] [(:id p) (:label p)]))]
    {:sources (vec (concat bpmn dmn))
     :db {:engines (engines conn)
          :tenants (tenants conn o)
          :java-serialized (java-serialized conn o labels)
          :cmmn (cmmn conn o)
          :batches (batches conn o)
          :id-formats (id-formats conn o)
          :open-runs (reduce + 0 (vals runs))}}))
