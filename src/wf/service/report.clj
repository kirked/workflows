;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.report
  "Aggregates and previews behind the native /api/reports: open incident groups, trends over
   time and the preview of a migration. Restrictions are applied in SQL."
  (:require [wf.authz.sql :as authz-sql]
            [wf.engine.migrate :as migrate]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.service.command :as command]
            [wf.service.instance :as instance]
            [wf.store.sql :as sql])
  (:import (java.time Instant ZoneOffset)
           (java.time.temporal ChronoUnit)))

(defn service
  [{:keys [ds kind]}]
  {:ds ds :kind kind :stmts (sql/load-statements kind)})

(defn- restriction
  "Sqlvec keeping the rows of `entity` the caller may see."
  [authz entity open]
  (or (when authz (authz-sql/predicate authz entity open))
      ["1 = 1"]))

(defn incident-groups
  "Open incidents grouped by definition, process step, type and message, the largest first:
   {:items [...] :next? offset}."
  [{:keys [ds stmts]} {:keys [authz limit offset]}]
  (let [rows (sql/call stmts :incident-groups ds
                       {:authz (restriction authz :incident true)
                        :limit (inc limit) :offset offset})]
    (cond-> {:items (mapv (fn [r]
                            {:definition-id (:definition_id r)
                             :definition-key (:model_key r)
                             :version (:version r)
                             :name (:name r)
                             :process-step-id (:process_step_id r)
                             :type (:type r)
                             :message (:message r)
                             :count (:total r)
                             :first-seen (str (coerce/->instant (:first_seen r)))
                             :last-seen (str (coerce/->instant (:last_seen r)))})
                          (take limit rows))}
      (< limit (count rows)) (assoc :next (str (+ offset limit))))))

(def max-buckets 1000)

(def ^:private units {:hour ChronoUnit/HOURS :day ChronoUnit/DAYS})

(defn buckets
  "The start of each hour or day touching [from, to), nil when there are more than max-buckets."
  [unit ^Instant from ^Instant to]
  (let [^ChronoUnit u (units unit)
        start (.truncatedTo from u)
        xs (into [] (comp (take-while #(.isBefore ^Instant % to)) (take (inc max-buckets)))
                 (iterate #(.plus ^Instant % 1 u) start))]
    (when (<= (count xs) max-buckets)
      xs)))

(defn trends
  "Completed runs and new incidents of each hour or day, empty ones included."
  [{:keys [ds kind stmts]} {:keys [authz unit ^Instant from ^Instant to]}]
  (let [params {:unit (if (= :h2 kind) (.toUpperCase (name unit)) (name unit))
                :from (.atOffset from ZoneOffset/UTC)
                :to (.atOffset to ZoneOffset/UTC)}
        by-bucket (fn [statement entity open]
                    (into {} (map (juxt (comp coerce/->instant :bucket) :total))
                          (sql/call stmts statement ds
                                    (assoc params :authz (restriction authz entity open)))))
        runs (by-bucket :trend-completed-runs :process-instance false)
        incidents (by-bucket :trend-new-incidents :incident :any)]
    {:unit (name unit)
     :items (mapv (fn [t] {:time (str t) :completed (runs t 0) :incidents (incidents t 0)})
                  (buckets unit from to))}))

(defn migration-preview
  "Suggested instructions from definition row source to target, the findings of the plan in
   force (`instructions`, else the suggested ones), and why each of `runs` could not be
   migrated by it. runs are [{:run-id :open?}]; open? is whether it is an open run of source
   that the caller may see."
  [{:keys [instances command]} {:keys [source target update-triggers? instructions runs]}]
  (let [model #(migrate/expand (instance/definition-model instances (:definition-id %)))
        text (fn [{:keys [model-key version definition-id]}]
               (id/definition-text model-key version definition-id))
        sm (model source)
        tm (model target)
        texts {:source (text source) :target (text target)}
        suggested (migrate/generate sm tm update-triggers? texts)
        plan (or (not-empty instructions) suggested)]
    {:source-definition-id (:definition-id source)
     :target-definition-id (:definition-id target)
     :instructions suggested
     :instruction-findings (filterv (comp seq :failures) (migrate/validate sm tm plan texts))
     :runs (mapv (fn [{:keys [run-id open?]}]
                   {:run-id run-id
                    :failures (or (when open?
                                    (command/migration-failures command run-id
                                                                (:definition-id target) plan))
                                  ["no open run of the source definition"])})
                 runs)}))
