;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.datasource
  "HikariCP pool from the :db/* configuration keys."
  (:require [wf.store.dialect :as dialect])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)))

(defn open
  "Returns a HikariDataSource. cfg: :db/kind, :db/url, :db/user, :db/password,
   :db/pool {:max-size n}."
  ^HikariDataSource [{:db/keys [kind url user password pool]}]
  (dialect/check-kind! kind)
  (let [c (HikariConfig.)]
    (.setJdbcUrl c url)
    (when user (.setUsername c user))
    (when password (.setPassword c password))
    (.setPoolName c "wf")
    (.setMaximumPoolSize c (int (or (:max-size pool) 10)))
    (.setAutoCommit c true)
    (HikariDataSource. c)))

(defn close
  [^HikariDataSource ds]
  (.close ds))
