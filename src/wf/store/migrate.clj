;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.migrate
  "Ragtime migrations, run under the dialect's migration lock."
  (:require [ragtime.next-jdbc :as rjdbc]
            [ragtime.protocols :as rp]
            [ragtime.repl :as repl]
            [wf.store.dialect :as dialect]))

(defn migrations
  "Ragtime migration maps for the dialect, in order."
  [kind]
  (rjdbc/load-resources (dialect/migrations-dir kind)))

(defn migration-ids
  [kind]
  (mapv :id (migrations kind)))

(defn- config
  [kind conn]
  {:datastore  (rjdbc/sql-database conn)
   :migrations (migrations kind)})

(defn migrate!
  "Applies pending migrations; safe to call from several nodes at once.
   Returns the ids applied by this call."
  [kind ds]
  (dialect/with-migration-lock
    kind ds
    (fn [conn]
      (let [cfg  (config kind conn)
            done (set (rp/applied-migration-ids (:datastore cfg)))]
        (repl/migrate cfg)
        (into [] (remove done) (migration-ids kind))))))
