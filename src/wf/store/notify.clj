;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.notify
  "Wakes job executors when work appears: LISTEN/NOTIFY on PostgreSQL, an in-process signal on H2.
   Lossy by design; the executor also polls."
  (:require [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [wf.store.dialect :as dialect])
  (:import (java.sql Connection DriverManager Statement)
           (java.util Properties)
           (org.postgresql PGConnection)))

(def ^:private channel "wf_jobs")

(defonce ^:private listeners (atom {}))

(defn- work?
  [events]
  (some #(#{:job/created :job/failed :job/updated :run/suspension-set :definition/suspension-set
            :job-definition/updated :batch/created :batch/seeded :batch/monitored
            :batch/suspension-set}
          (:type %))
        events))

(defn in-tx!
  "Call inside the transaction that stored `events`; PostgreSQL delivers on commit."
  [kind tx events]
  (when (and (not (dialect/single-node? kind)) (work? events))
    (jdbc/execute! tx [(str "SELECT pg_notify('" channel "', '')")])))

(defn committed!
  "Call after the commit."
  [kind events]
  (when (and (dialect/single-node? kind) (work? events))
    (doseq [f (vals @listeners)] (f))))

(defn- connect
  ^Connection [{:db/keys [url user password]}]
  (let [p (Properties.)]
    (when user (.setProperty p "user" user))
    (when password (.setProperty p "password" password))
    (DriverManager/getConnection url p)))

(defn- listen-loop
  [cfg wake! running? conn-ref]
  (while @running?
    (try
      (with-open [c (connect cfg)
                  ^Statement s (.createStatement c)]
        (reset! conn-ref c)
        (.execute s (str "LISTEN " channel))
        (wake!)
        (let [pg (.unwrap c PGConnection)]
          (while @running?
            (when (pos? (count (.getNotifications pg 500))) (wake!)))))
      (catch Exception e
        (when @running?
          (mu/log ::listen-failed :exception e)
          (try (Thread/sleep 1000) (catch InterruptedException _)))))))

(defn listen!
  "Calls (wake!) when work may have appeared; returns a stop fn. PostgreSQL uses a dedicated
   connection made from the :db/* keys (it must bypass transaction pooling)."
  [{:db/keys [kind] :as cfg} wake!]
  (if (dialect/single-node? kind)
    (let [k (Object.)]
      (swap! listeners assoc k wake!)
      (fn [] (swap! listeners dissoc k)))
    (let [running? (atom true)
          conn (atom nil)
          t (doto (Thread. ^Runnable (bound-fn* #(listen-loop cfg wake! running? conn))
                           "wf-job-listener")
              (.setDaemon true)
              (.start))]
      (fn []
        (reset! running? false)
        (.join t 2000)
        (when-let [^Connection c @conn] (.close c))))))
