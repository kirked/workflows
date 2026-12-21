;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.state
  "Run state (DESIGN 5.1). Registry of wait kinds (see `wait-kinds`):
   :external-task :user-task :timer :message :signal :conditional :call-activity :event-gateway
   :async :none. Scope ids are the run id or a step id; token ids are step ids; all UUIDs.
   :process-step is the model element id. Variables live outside the state."
  (:require [malli.core :as m]
            [malli.error :as me]))

(def statuses [:active :suspended :completed :canceled :failed])

(def wait-kinds
  [:external-task :user-task :timer :message :signal :conditional :call-activity
   :event-gateway :async :none])

(def Waiting
  [:multi {:dispatch :kind}
   [:external-task [:map [:kind [:= :external-task]] [:job-id :uuid]]]
   [:user-task [:map [:kind [:= :user-task]] [:task-id :uuid]
                ;; current task fields; dates as ISO text
                [:task {:optional true} [:map-of :keyword [:maybe [:or :string :int]]]]
                [:timeouts {:optional true}
                 [:map-of :uuid [:map [:listener :string] [:repeat {:optional true} :string]
                                 [:incident-id {:optional true} :uuid]]]]]]
   [:timer [:map [:kind [:= :timer]] [:job-id :uuid] [:repeat {:optional true} :string]]]
   [:message [:map [:kind [:= :message]] [:subscription-id :uuid]]]
   [:signal [:map [:kind [:= :signal]] [:subscription-id :uuid]]]
   [:conditional [:map [:kind [:= :conditional]] [:subscription-id :uuid]]]
   [:call-activity [:map [:kind [:= :call-activity]] [:run-id :uuid]]]
   [:event-gateway [:map [:kind [:= :event-gateway]] [:subscription-ids [:vector {:gen/max 3} :uuid]]]]
   [:async [:map [:kind [:= :async]] [:job-id :uuid]]]
   [:none [:map [:kind [:= :none]]]]])

(def Scope
  [:map
   [:parent [:maybe :uuid]]
   [:process-step {:optional true} :string]])

(def Token
  [:map
   [:process-step :string]
   [:scope :uuid]
   [:waiting {:optional true} Waiting]
   [:thrown-by {:optional true} :uuid]
   [:records {:optional true} :uuid]])

(def Join
  [:map
   [:process-step :string]
   [:scope :uuid]
   [:arrived [:vector {:gen/max 4} :uuid]]])

(def Compensation
  [:map
   [:id :uuid]
   [:scope :uuid]
   [:activity :string]
   [:process-step :string]
   [:holder {:optional true} :uuid]])

(def State
  [:map
   [:run/id :uuid]
   [:run/status (into [:enum] statuses)]
   [:definition/id :uuid]
   [:scopes [:map-of {:gen/max 3} :uuid Scope]]
   [:tokens [:map-of {:gen/max 3} :uuid Token]]
   [:joins [:map-of {:gen/max 2} :uuid Join]]
   [:compensations [:vector {:gen/max 3} Compensation]]])

(defn initial
  "Empty active state for a new run (root scope has the run's id)."
  [run-id definition-id]
  {:run/id run-id
   :run/status :active
   :definition/id definition-id
   :scopes {run-id {:parent nil}}
   :tokens {}
   :joins {}
   :compensations []})

(def validator (m/validator State))

(defn valid?
  [s]
  (validator s))

(defn explain
  "Humanized errors, or nil when valid."
  [s]
  (some-> (m/explain State s) me/humanize))

(defn generator
  "test.check generator for State (requires test.check on the classpath)."
  []
  ((requiring-resolve 'malli.generator/generator) State))
