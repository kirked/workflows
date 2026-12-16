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

(defn- config [kind conn]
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
