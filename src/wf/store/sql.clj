;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.sql
  "Loads HugSQL statements for one dialect into a map; nothing is interned,
   so both databases can be loaded in one JVM (D6.9)."
  (:require [clojure.java.io :as io]
            [hugsql.adapter.next-jdbc :as adapter]
            [hugsql.core :as hugsql]
            [wf.store.dialect :as dialect]))

;; One entry per file name under sql/common, sql/postgres and sql/h2.
(def files ["meta" "events" "projection" "query" "deploy" "definition" "instance" "jobs" "call" "seals" "history" "removal" "import" "telemetry" "report"])

(def ^:private opts {:adapter (adapter/hugsql-adapter-next-jdbc)})

(defn- path
  [dir file]
  (str dir "/" file ".sql"))

(defn file-statements
  "Map of statement name to {:meta .. :fn ..} for one file in one dir, or nil
   if the file does not exist there."
  [dir file]
  (when (io/resource (path dir file))
    (hugsql/map-of-db-fns (path dir file) opts)))

(defn load-statements
  "Map of statement keyword to function (fn [db params] ...) for the dialect.
   A name defined in both common and the dialect dir is an error."
  [kind]
  (let [[common-dir dialect-dir] (dialect/sql-dirs kind)]
    (reduce
     (fn [acc file]
       (let [c (file-statements common-dir file)
             d (file-statements dialect-dir file)]
         (when-let [dup (seq (filter (set (keys c)) (keys d)))]
           (throw (ex-info "Statement in both common and dialect" {:file file :names dup})))
         (into acc (map (fn [[k v]] [k (:fn v)])) (merge c d))))
     {}
     files)))

(defn call
  "Runs statement `name` from a map returned by load-statements."
  [stmts name db params]
  (if-let [f (get stmts name)]
    (f db params)
    (throw (ex-info "Unknown statement" {:name name}))))
