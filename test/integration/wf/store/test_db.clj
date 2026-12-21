;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.test-db
  "Fresh databases for store tests: H2 in memory always, PostgreSQL 16 through
   Testcontainers when Docker is available."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc])
  (:import (org.testcontainers DockerClientFactory)
           (org.testcontainers.postgresql PostgreSQLContainer)))

(defn docker?
  []
  (try (.isDockerAvailable (DockerClientFactory/instance))
       (catch Throwable _ false)))

(defonce ^:private container (delay (doto (PostgreSQLContainer. "postgres:16") .start)))

(defmulti fresh-db
  "Returns [cfg stop-fn] for an empty database of the kind."
  identity)

(defmethod fresh-db :h2 [_]
  (let [cfg {:db/kind :h2
             :db/url  (str "jdbc:h2:mem:t" (random-uuid)
                           ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")}]
    [cfg (fn [] (with-open [c (jdbc/get-connection (:db/url cfg))] (.execute (.createStatement c) "SHUTDOWN")))]))

(defmethod fresh-db :postgres [_]
  (let [c  ^PostgreSQLContainer @container
        db (str "wf_" (str/replace (str (random-uuid)) "-" "_"))]
    (with-open [conn (jdbc/get-connection (.getJdbcUrl c) (.getUsername c) (.getPassword c))]
      (jdbc/execute! conn [(str "CREATE DATABASE " db)]))
    [{:db/kind     :postgres
      :db/url      (str "jdbc:postgresql://" (.getHost c) ":" (.getMappedPort c 5432) "/" db)
      :db/user     (.getUsername c)
      :db/password (.getPassword c)}
     (fn [])]))

(defn kinds
  "Kinds testable here; says so when PostgreSQL is skipped."
  []
  (if (docker?)
    [:h2 :postgres]
    (do (println "Docker unavailable: PostgreSQL store tests skipped")
        [:h2])))
