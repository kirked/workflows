;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.batch
  "Batch operations behind the compatible API (DESIGN 8.5): creating a batch of a type, suspension
   and deletion. `svc` is {:command command-service}; opts: :actor. The work of a batch runs in the
   job executor (wf.jobs), through the command service's :batch-runner.

   Failures are ex-info with :type :batch/not-found, :batch/bad-request (:message)."
  (:require [next.jdbc :as jdbc]
            [wf.authz.context :as authz]
            [wf.batch :as batch]
            [wf.store.events :as events]
            [wf.store.notify :as notify])
  (:import (java.time Instant)
           (java.time.temporal ChronoUnit)))

(def commands
  "Authorization command of each batch type."
  {"instance-deletion" :batch/cancel
   "instance-migration" :batch/migrate
   "instance-modification" :batch/modify
   "instance-restart" :batch/restart
   "set-job-retries" :batch/set-job-retries
   "set-external-task-retries" :batch/set-external-task-retries
   "instance-update-suspension-state" :batch/suspend-instances
   "historic-instance-deletion" :batch/delete-finished
   "historic-decision-instance-deletion" :batch/delete-decisions
   "process-set-removal-time" :batch/set-removal-time
   "decision-set-removal-time" :batch/set-removal-time
   "batch-set-removal-time" :batch/set-removal-time
   "set-variables" :batch/set-variables
   "correlate-message" :batch/correlate-message})

(defn- tx!
  "(f tx) in one transaction appending batch events; returns f's result."
  [{:keys [ds kind store]} f]
  (let [r (events/call-with-commit-lock
           store
           (fn []
             (jdbc/with-transaction [tx ds]
               (events/txid! store tx)
               (f tx))))]
    (notify/committed! kind (:events r))
    r))

(defn info
  "The batch row, or nil."
  [{:keys [command]} batch-id]
  (batch/info (:ds command) batch-id))

(defn create!
  "Starts a batch; returns its row. `items` are strings, `config` JSON text."
  [{:keys [command]} {:keys [type items] :as spec}]
  (authz/check! (or (commands type) (throw (ex-info "Unknown batch type" {:type :batch/bad-request})))
                {})
  (when (empty? items)
    (throw (ex-info "No items" {:type :batch/bad-request :message "no items"})))
  (let [r (tx! command #(batch/create! command % spec))]
    (batch/info (:ds command) (:batch-id r))))

(defn- running
  [{:keys [command]} batch-id]
  (let [b (batch/info (:ds command) batch-id)]
    (when (or (nil? b) (:ended-at b))
      (throw (ex-info "no such batch" {:type :batch/not-found :batch-id batch-id})))
    b))

(defn- append!
  [{:keys [command]} b decided {:keys [actor]}]
  (tx! command
       (fn [tx]
         {:events (batch/append! command tx (:batch-id b) (:period b) decided
                                 {:now (.truncatedTo ^Instant ((:clock command)) ChronoUnit/MICROS)
                                  :actor actor :op-id ((:ids command))})})))

(defn suspend!
  [svc batch-id suspended? opts]
  (authz/check! :batch/suspend {:batch-id (str batch-id)})
  (let [b (running svc batch-id)]
    (append! svc b [(batch/suspension batch-id suspended?)] opts)
    nil))

(defn delete!
  "Removes a running batch with its jobs; with `cascade?` its history too."
  [svc batch-id cascade? opts]
  (authz/check! :batch/delete {:batch-id (str batch-id)})
  (let [b (running svc batch-id)]
    (append! svc b [(batch/removal batch-id cascade?)] opts)
    nil))

(defn delete-history!
  "Removes the history of an ended batch."
  [svc batch-id opts]
  (authz/check! :batch/delete-history {:batch-id (str batch-id)})
  (let [b (or (info svc batch-id)
              (throw (ex-info "no such batch" {:type :batch/not-found :batch-id batch-id})))]
    (append! svc b [(batch/removal batch-id true true)] opts)
    nil))
