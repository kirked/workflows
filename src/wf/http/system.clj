;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.system
  "Engine-level resources of Camunda 7.24: GET /deployment/registered and /schema/log. There is
   one engine, whose schema is ours, so the log has a single entry stamped with the service start."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.id :as id]
            [wf.query.coerce :as coerce])
  (:import (java.time Instant)))

(def ^:private started (Instant/now))

(defn registered
  [{:keys [ds]}]
  (fn [_]
    (authz/check! :system/read {:any "*"})
    (dto/ok (mapv (comp id/uuid->text :deployment_id)
                  (jdbc/execute! ds ["SELECT deployment_id FROM wf.deployments ORDER BY created_at DESC"]
                                 {:builder-fn rs/as-unqualified-lower-maps})))))

(defn- schema-log
  [version]
  (authz/check! :system/read {:any "*"})
  (dto/ok (if (or (nil? version) (= version "7.24.0"))
            [{:id "0" :timestamp (coerce/format-date started) :version "7.24.0"}]
            [])))

(defn routes
  "Route data for /schema; /deployment/registered is mounted with the deployment routes."
  [_svc]
  [["/schema/log" {:get {:handler (fn [req] (schema-log (dto/query req "version")))}
                   :post {:handler (fn [req] (schema-log (:version (dto/body req))))}}]])
