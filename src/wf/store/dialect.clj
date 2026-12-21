;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.dialect
  "Everything that differs between PostgreSQL and H2 apart from SQL text.
   Nothing outside wf.store.* may test the database kind (D6.10)."
  (:require [next.jdbc :as jdbc]))

(def kinds #{:h2 :postgres})

(defn check-kind!
  [kind]
  (when-not (kinds kind)
    (throw (ex-info "Unknown :db/kind" {:kind kind :allowed kinds})))
  kind)

(defn sql-dirs
  "Classpath directories holding HugSQL files, common first."
  [kind]
  ["sql/common" (str "sql/" (name (check-kind! kind)))])

(defn migrations-dir
  [kind]
  (str "migrations/" (name (check-kind! kind))))

(defn single-node?
  "True when the database belongs to one process (embedded H2)."
  [kind]
  (= :h2 (check-kind! kind)))

(def ^:private migration-lock-key
  ;; arbitrary constant shared by all nodes
  7740290113)

(defn with-migration-lock
  "Calls (f conn) holding the migration lock on one dedicated connection.
   PostgreSQL: session advisory lock, so nodes starting together queue up.
   H2: one process only, so no lock."
  [kind ds f]
  (with-open [conn (jdbc/get-connection ds)]
    (case (check-kind! kind)
      :h2 (f conn)
      :postgres
      (do (jdbc/execute-one! conn ["SELECT pg_advisory_lock(?)" migration-lock-key])
          (try
            (f conn)
            (finally
              (jdbc/execute-one! conn ["SELECT pg_advisory_unlock(?)" migration-lock-key])))))))
