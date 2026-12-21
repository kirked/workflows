;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.source
  "Read-only Camunda 7.24 database (DESIGN 11.2). Every statement is a SELECT. Columns come back
   as kebab-case keywords without the trailing underscore (PROC_INST_ID_ is :proc-inst-id) and
   timestamps as Instants: Camunda writes wall-clock times in its own time zone (option :zone)."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.import.preflight.db :as db])
  (:import (java.sql Blob Connection Timestamp)
           (java.time ZoneId ZoneOffset)))

(defn open
  "Source handle. opts: :jdbc-url :user :password, :schema :prefix (tables), :zone (default UTC)."
  [{:keys [zone schema prefix] :as opts}]
  {:conn (db/connect opts)
   :schema schema
   :prefix prefix
   :zone (if zone (ZoneId/of zone) ZoneOffset/UTC)})

(defn close
  [{:keys [^Connection conn]}]
  (.close conn))

(defn- kebab
  [k]
  (-> (name k) (str/replace #"_$" "") (str/replace "_" "-") keyword))

(defn- tbl
  [{:keys [schema prefix]} n]
  (str (when schema (str schema ".")) prefix n))

(defn- bytes-of
  ^bytes [b]
  (cond (bytes? b) b
        (instance? Blob b) (.getBytes ^Blob b 1 (int (.length ^Blob b)))))

(defn- convert
  [{:keys [zone]} v]
  (cond (instance? Timestamp v)
        (.toInstant (.atZone (.toLocalDateTime ^Timestamp v) ^ZoneId zone))
        (instance? Blob v) (bytes-of v)
        :else v))

(defn rows
  "Maps for a statement; {t} in `sql` is replaced by the table prefix and schema: write
   {ACT_RU_TASK} for the table. Params follow."
  [src sql & params]
  (let [sql (str/replace sql #"\{(\w+)\}" (fn [[_ n]] (tbl src n)))]
    (mapv (fn [r] (into {} (map (fn [[k v]] [(kebab k) (convert src v)])) r))
          (jdbc/execute! (:conn src) (into [sql] params)
                         {:builder-fn rs/as-unqualified-lower-maps}))))

(defn row
  [src sql & params]
  (first (apply rows src sql params)))

(defn- in-clause
  [ids]
  (str "(" (str/join "," (repeat (count ids) "?")) ")"))

(defn rows-in
  "`sql` with one `IN` placeholder `%IN%` filled for the ids, in chunks."
  [src sql ids]
  (into [] (mapcat (fn [chunk]
                     (apply rows src (str/replace sql "%IN%" (in-clause chunk)) chunk)))
        (partition-all 500 ids)))

;;; Definitions

(defn deployments
  "Deployments, oldest first."
  [src]
  (rows src "SELECT ID_, NAME_, DEPLOY_TIME_, SOURCE_, TENANT_ID_ FROM {ACT_RE_DEPLOYMENT}
             ORDER BY DEPLOY_TIME_, ID_"))

(defn resources
  "{:id :name :bytes} of a deployment, without generated diagrams."
  [src deployment-id]
  (rows src "SELECT ID_, NAME_, BYTES_, GENERATED_ FROM {ACT_GE_BYTEARRAY}
             WHERE DEPLOYMENT_ID_ = ? AND (GENERATED_ IS NULL OR GENERATED_ = FALSE) ORDER BY NAME_"
        deployment-id))

(defn process-definitions
  [src]
  (rows src "SELECT ID_, KEY_, NAME_, VERSION_, DEPLOYMENT_ID_, RESOURCE_NAME_, SUSPENSION_STATE_,
                    TENANT_ID_ FROM {ACT_RE_PROCDEF} ORDER BY DEPLOYMENT_ID_, VERSION_"))

(defn decision-definitions
  [src]
  (rows src "SELECT ID_, KEY_, VERSION_, DEPLOYMENT_ID_, RESOURCE_NAME_, TENANT_ID_
             FROM {ACT_RE_DECISION_DEF} ORDER BY DEPLOYMENT_ID_, VERSION_"))

;;; Identity

(defn users
  [src]
  (rows src "SELECT ID_, FIRST_, LAST_, EMAIL_, PWD_, SALT_ FROM {ACT_ID_USER} ORDER BY ID_"))

(defn groups
  [src]
  (rows src "SELECT ID_, NAME_, TYPE_ FROM {ACT_ID_GROUP} ORDER BY ID_"))

(defn memberships
  [src]
  (rows src "SELECT USER_ID_, GROUP_ID_ FROM {ACT_ID_MEMBERSHIP} ORDER BY GROUP_ID_, USER_ID_"))

(defn tenants
  [src]
  (rows src "SELECT ID_, NAME_ FROM {ACT_ID_TENANT}"))

(defn authorizations
  [src]
  (rows src "SELECT ID_, TYPE_, GROUP_ID_, USER_ID_, RESOURCE_TYPE_, RESOURCE_ID_, PERMS_
             FROM {ACT_RU_AUTHORIZATION} ORDER BY ID_"))

(defn filters
  [src]
  (rows src "SELECT ID_, RESOURCE_TYPE_, NAME_, OWNER_, QUERY_, PROPERTIES_ FROM {ACT_RU_FILTER}
             ORDER BY ID_"))

;;; Runs

(defn root-runs
  "Top-level runs: process instances that are nobody's callee, oldest first."
  [src]
  (rows src "SELECT ID_ FROM {ACT_RU_EXECUTION} WHERE PARENT_ID_ IS NULL AND SUPER_EXEC_ IS NULL
             ORDER BY ID_"))

(defn tree-run-ids
  "Ids of the process instances of the tree below a root run, itself first."
  [src root-id]
  (into [root-id]
        (comp (map :id) (remove #{root-id}))
        (rows src "SELECT ID_ FROM {ACT_RU_EXECUTION} WHERE ROOT_PROC_INST_ID_ = ? AND PARENT_ID_ IS NULL
                   ORDER BY ID_" root-id)))

(defn tree-rows
  "Every source row of the process instances (a root and its callees), for translation and its
   fingerprint."
  [src run-ids]
  (let [by-run (fn [sql] (rows-in src sql run-ids))
        task-ids (fn [tasks] (map :id tasks))
        tasks (by-run "SELECT * FROM {ACT_RU_TASK} WHERE PROC_INST_ID_ IN %IN% ORDER BY ID_")
        vars (by-run "SELECT * FROM {ACT_RU_VARIABLE} WHERE PROC_INST_ID_ IN %IN% ORDER BY ID_")
        blobs (rows-in src "SELECT ID_, BYTES_ FROM {ACT_GE_BYTEARRAY} WHERE ID_ IN %IN%"
                       (keep :bytearray-id vars))]
    {:executions (by-run "SELECT * FROM {ACT_RU_EXECUTION} WHERE PROC_INST_ID_ IN %IN% ORDER BY ID_")
     :activities (by-run "SELECT ID_, PARENT_ACT_INST_ID_, PROC_DEF_ID_, PROC_INST_ID_, EXECUTION_ID_,
                                 ACT_ID_, TASK_ID_, CALL_PROC_INST_ID_, ACT_NAME_, ACT_TYPE_,
                                 START_TIME_, END_TIME_
                          FROM {ACT_HI_ACTINST} WHERE PROC_INST_ID_ IN %IN% AND END_TIME_ IS NULL
                          ORDER BY START_TIME_, ID_")
     :started (by-run "SELECT PROC_INST_ID_, START_TIME_, START_USER_ID_ FROM {ACT_HI_PROCINST}
                       WHERE PROC_INST_ID_ IN %IN%")
     :variables vars
     :blobs (into {} (map (juxt :id :bytes)) blobs)
     :tasks tasks
     :links (rows-in src "SELECT * FROM {ACT_RU_IDENTITYLINK} WHERE TASK_ID_ IN %IN% ORDER BY ID_"
                     (task-ids tasks))
     :jobs (by-run "SELECT * FROM {ACT_RU_JOB} WHERE PROCESS_INSTANCE_ID_ IN %IN% ORDER BY ID_")
     :external-tasks (by-run "SELECT * FROM {ACT_RU_EXT_TASK} WHERE PROC_INST_ID_ IN %IN% ORDER BY ID_")
     :subscriptions (by-run "SELECT * FROM {ACT_RU_EVENT_SUBSCR} WHERE PROC_INST_ID_ IN %IN% ORDER BY ID_")
     :incidents (by-run "SELECT * FROM {ACT_RU_INCIDENT} WHERE PROC_INST_ID_ IN %IN% ORDER BY ID_")}))

(defn definition-resource
  "{:key :version :bytes :name} for a process definition id, or nil."
  [src definition-id]
  (when-let [d (row src "SELECT KEY_, VERSION_, DEPLOYMENT_ID_, RESOURCE_NAME_ FROM {ACT_RE_PROCDEF}
                         WHERE ID_ = ?" definition-id)]
    (assoc d :bytes (:bytes (row src "SELECT BYTES_ FROM {ACT_GE_BYTEARRAY}
                                      WHERE DEPLOYMENT_ID_ = ? AND NAME_ = ?"
                                 (:deployment-id d) (:resource-name d))))))

