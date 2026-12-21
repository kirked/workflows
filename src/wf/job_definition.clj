;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.job-definition
  "Job definitions follow from the model: one per step and kind of job. Ids are derived, so
   events and projections agree on them without storing a mapping."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.bpmn.multi-instance :as mi])
  (:import (java.util UUID)))

(defn id
  "`variant` is \"async-before\", \"async-after\" or \"timer\"."
  ^UUID [definition-id process-step variant]
  (UUID/nameUUIDFromBytes
   (.getBytes (str "job-definition|" definition-id "|" process-step "|" variant) "UTF-8")))

(defn variant
  "Of a :job/created kind, phase and task listener id, or nil for jobs without a definition."
  [kind phase listener]
  (case kind
    :timer (if listener (str "timer-" listener) "timer")
    :async (str "async-" (name (or phase :before)))
    nil))

(defn- expr-text
  [x]
  (str (peek x)))

(defn- timer
  [{:keys [type event]} scope-start? event-start?]
  (let [[k x] (some (fn [k] (when-let [x (get event k)] [k x])) [:duration :date :cycle])]
    (when k
      {:variant "timer"
       :type (case type
               :start-event (cond scope-start? "timer-start-event"
                                  event-start? "timer-start-event-subprocess")
               :boundary-event "timer-transition"
               "timer-intermediate-transition")
       :configuration (str (.toUpperCase (name k)) ": " (expr-text x))})))

(defn- async
  [{:keys [type async-before? async-after?]}]
  (if (= :boundary-event type)
    ;; the engine parks every async boundary event behind the after job
    (when (or async-before? async-after?)
      [{:variant "async-after" :type "async-continuation"
        :configuration (if async-before? "async-before" "async-after")}])
    (for [[on? v] [[async-before? "async-before"] [async-after? "async-after"]]
          :when on?]
      {:variant v :type "async-continuation" :configuration v})))

(defn- timeouts
  [{:keys [task-listeners]}]
  (for [{:keys [event id] definition :timer} task-listeners
        :when (= "timeout" event)
        :let [[k x] (some (fn [k] (when-let [x (get definition k)] [k x])) [:duration :date :cycle])]
        :when k]
    {:variant (variant :timer nil id) :type "timer-task-listener"
     :configuration (str (.toUpperCase (name k)) ": " (expr-text x))}))

(defn of-model
  "[{:process-step :variant :type :configuration}] of a parsed process."
  [model]
  (let [{k :model/key :keys [elements]} (mi/expand model)]
    (vec (for [e (sort-by (juxt :loc :id) (vals elements))
               d (concat
                  (cond->> (async e)
                    (= :timer (get-in e [:event :kind]))
                    (cons (timer e (= k (:scope e))
                                 (= :event-sub-process (get-in elements [(:scope e) :type])))))
                  (timeouts e))
               :when (:type d)]
           (assoc d :process-step (:id e))))))

(defn overrides
  "{job-definition-id {:suspended :priority}} of a definition's job definitions that have either."
  [db definition-id]
  (into {}
        (map (fn [r] [(:job_definition_id r)
                      (cond-> {:suspended (boolean (:suspended r))}
                        (:priority r) (assoc :priority (long (:priority r))))]))
        (jdbc/execute! db [(str "SELECT job_definition_id, suspended, priority FROM wf.job_definitions"
                                " WHERE definition_id = ? AND (suspended OR priority IS NOT NULL)")
                           definition-id]
                       {:builder-fn rs/as-unqualified-lower-maps})))
