;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.command
  "Commands, :invoke requests, decide results and ctx (DESIGN 5.2, 4.4).
   Command types: :run/start :step/complete :step/bpmn-error :step/fail :message/correlate
   :signal/deliver :timer/fire :job/execute :job/fail :job/update :job/delete :job/recalculate :incident/create
   :incident/resolve :incident/annotate
   :variables/set :conditions/evaluate :task/claim :task/assign :task/delegate :task/resolve
   :task/complete :task/update :task/link :task/bpmn-error :task/escalate
   :run/suspend :run/activate :run/modify :run/migrate :run/cancel,
   :batch/suspend :batch/activate :batch/delete,
   and, sent by the command service to a calling run, :call/return :call/error
   :call/escalation :call/cancel.
   Invoke kinds: :handler :connector :bean. Result: {:events [Decided] :invoke nil-or-Invoke}."
  (:require [malli.core :as m]
            [malli.error :as me]
            [wf.schema.event :as ev]
            [wf.schema.value :as v]))

(def Id :uuid)
(def Vars [:map-of {:gen/max 3} :string v/Input])
(def OptVars [:variables {:optional true} Vars])

(defn- cmd
  [t & fields]
  [t (into [:map {:closed true} [:type [:= t]]
            [:actor {:optional true} [:maybe :string]]]
           fields)])

(def Command
  [:multi {:dispatch :type}
   (apply cmd :run/start
          [:definition-id Id]
          [:business-key {:optional true} [:maybe :string]]
          [:start-element {:optional true} :string]
          [:parent {:optional true} [:maybe [:map [:run-id Id] [:step-id Id]]]]
          OptVars
          ;; a restart: start by instructions instead of at the start event; one operation id
          ;; for the runs of a call
          [:instructions {:optional true} [:vector {:min 1 :gen/max 3} ev/ModifyInstruction]]
          [:restarted-from {:optional true} Id]
          [:restart-count {:optional true} [:int {:min 1}]]
          [:op-id {:optional true} Id]
          ev/ModifyOptions)
   (cmd :step/complete
        [:step-id Id]
        OptVars
        [:local-variables {:optional true} Vars])
   (cmd :step/bpmn-error
        [:step-id Id]
        [:error-code :string]
        [:error-message {:optional true} [:maybe :string]]
        OptVars)
   (cmd :step/fail
        [:step-id Id]
        [:message {:optional true} [:maybe :string]]
        [:details {:optional true} [:maybe :string]]
        [:worker-id {:optional true} :string]
        [:retries {:optional true} [:int {:min 0}]]
        [:retry-timeout-ms {:optional true} [:int {:min 0}]]
        OptVars
        [:local-variables {:optional true} Vars])
   (cmd :message/correlate
        [:name :string]
        [:correlation-key {:optional true} [:maybe :string]]
        [:business-key {:optional true} [:maybe :string]]
        [:step-id {:optional true} Id]
        OptVars)
   (cmd :signal/deliver [:name :string] [:step-id {:optional true} Id] OptVars)
   (cmd :timer/fire [:job-id Id])
   (cmd :job/execute [:job-id Id])
   (cmd :job/fail
        [:job-id Id]
        [:message {:optional true} [:maybe :string]]
        [:details {:optional true} [:maybe :string]]
        [:retries [:maybe :int]]
        [:first? :boolean])
   (cmd :job/update
        [:job-id Id]
        [:retries {:optional true} [:int {:min 0 :max 100}]]
        [:due {:optional true} v/Instant*]
        [:priority {:optional true} :int]
        [:suspended {:optional true} :boolean])
   (cmd :job/delete [:job-id Id])
   (cmd :job/recalculate [:job-id Id] [:base v/Instant*])
   (cmd :incident/create
        [:execution-id Id]
        [:incident-type :string]
        [:configuration {:optional true} [:maybe :string]]
        [:message {:optional true} [:maybe :string]])
   (cmd :incident/resolve
        [:incident-id Id])
   (cmd :incident/annotate
        [:incident-id Id]
        [:annotation [:maybe :string]])
   (cmd :variables/set
        [:scope {:optional true} Id]
        [:task-id {:optional true} Id]
        [:local? {:optional true} :boolean]
        [:variables Vars]
        [:remove {:optional true} [:vector {:gen/max 3} :string]])
   (cmd :conditions/evaluate OptVars)
   (cmd :task/claim [:task-id Id] [:user-id [:maybe :string]])
   (cmd :task/assign [:task-id Id] [:user-id [:maybe :string]])
   (cmd :task/delegate [:task-id Id] [:user-id [:maybe :string]])
   (cmd :task/resolve [:task-id Id] OptVars)
   (cmd :task/complete [:task-id Id] OptVars)
   (cmd :task/update
        [:task-id Id]
        [:name [:maybe :string]]
        [:description [:maybe :string]]
        [:assignee [:maybe :string]]
        [:owner [:maybe :string]]
        [:delegation [:maybe [:enum "pending" "resolved"]]]
        [:priority :int]
        [:due [:maybe v/Instant*]]
        [:follow-up [:maybe v/Instant*]])
   ;; role "assignee" and "owner" set the field; anything else is a link
   (cmd :task/link
        [:task-id Id]
        [:op [:enum :add :remove]]
        [:user-id {:optional true} :string]
        [:group-id {:optional true} :string]
        [:role :string])
   (cmd :task/bpmn-error
        [:task-id Id]
        [:error-code :string]
        [:error-message {:optional true} [:maybe :string]]
        OptVars)
   (cmd :task/escalate [:task-id Id] [:escalation-code :string] OptVars)
   (cmd :run/suspend)
   (cmd :run/activate)
   (apply cmd :run/modify [:instructions [:vector {:gen/max 3} ev/ModifyInstruction]]
          ev/ModifyOptions)
   (apply cmd :run/migrate
          [:target-definition-id Id]
          [:mapping {:optional true} [:map-of {:gen/max 3} :string :string]]
          [:instructions {:optional true}
           [:vector {:gen/max 3} [:map {:closed true}
                                  [:source :string] [:target :string]
                                  [:update-event-trigger? {:optional true} :boolean]]]]
          [:variables {:optional true} [:map-of {:gen/max 3} :string v/Input]]
          ev/ModifyOptions)
   (cmd :run/cancel [:reason {:optional true} :string])
   (cmd :call/return [:step-id Id] [:called-run-id Id] [:variables [:map-of {:gen/max 3} :string v/Value]])
   (cmd :call/error
        [:step-id Id] [:called-run-id Id] [:variables [:map-of {:gen/max 3} :string v/Value]]
        [:code [:maybe :string]] [:message [:maybe :string]])
   (cmd :call/escalation
        [:step-id Id] [:called-run-id Id] [:variables [:map-of {:gen/max 3} :string v/Value]]
        [:code [:maybe :string]])
   (cmd :call/cancel [:step-id Id] [:called-run-id Id] [:reason {:optional true} [:maybe :string]])])

(def types (->> (rest Command) (mapv first)))

(def Invoke
  [:multi {:dispatch :kind}
   [:handler [:map {:closed true}
              [:kind [:= :handler]] [:step-id {:optional true} Id] [:name :string]
              [:input {:optional true} :map]
              [:site {:optional true} :any]
              [:resumed? {:optional true} :boolean]]]
   [:connector [:map {:closed true}
                [:kind [:= :connector]] [:step-id Id] [:id :string]
                [:input {:optional true} [:map-of {:gen/max 3} :string :any]]
                [:site {:optional true} :any]
                [:resumed? {:optional true} :boolean]]]
   ;; the shell adds the result to ctx :invoked under site, then [bean method args] or
   ;; [:handler name] or [:connector id]
   [:bean [:map {:closed true}
           [:kind [:= :bean]] [:bean :string] [:method :string]
           [:args [:vector {:gen/max 3} :any]]
           [:step-id {:optional true} Id]
           [:site {:optional true} :any]]]])

(def Result
  [:map {:closed true}
   [:events [:vector {:gen/max 4} ev/Decided]]
   [:invoke [:maybe Invoke]]])

;; ctx as read by decide; :vars/:invoked/:now and the implicit objects are passed to wf.el as is
(def Ctx
  [:map
   [:now v/Instant*]
   [:new-id [:=> [:cat] :uuid]]
   [:vars [:map-of {:gen/max 3} :string :any]]
   [:invoked {:optional true} [:map-of :any :any]]
   [:variable-seqs {:optional true} [:map-of {:gen/max 3} :string [:int {:min 1}]]]
   [:beans {:optional true} [:map-of :string [:map-of :string :any]]]
   [:local-vars {:optional true} [:map-of :string :any]]
   [:user-id {:optional true} [:maybe :string]]
   [:user-groups {:optional true} [:vector {:gen/max 3} :string]]
   [:authenticated-user-id {:optional true} [:maybe :string]]
   [:execution {:optional true} :map]
   [:task {:optional true} :map]
   [:external-task {:optional true} :map]
   [:job-overrides {:optional true}
    [:map-of :uuid [:map
                    [:suspended {:optional true} :boolean]
                    [:priority {:optional true} [:maybe :int]]]]]])

(defn- vfn
  [schema]
  (m/validator schema))
(defn- efn
  [schema]
  (fn [x] (some-> (m/explain schema x) me/humanize)))

(def validator (vfn Command))
(def explain (efn Command))
(def invoke-validator (vfn Invoke))
(def explain-invoke (efn Invoke))
(def result-validator (vfn Result))
(def explain-result (efn Result))
(def ctx-validator (vfn Ctx))
(def explain-ctx (efn Ctx))

(defn valid?
  [c]
  (validator c))

(defn generator
  "test.check generator for Command (requires test.check on the classpath)."
  []
  ((requiring-resolve 'malli.generator/generator) Command))
