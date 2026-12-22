;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.model
  "Malli schema for the compiled process model (DESIGN 4.1): flat, id-indexed
   :elements and :flows. Expressions are AST placeholders until wf.el and
   wf.feel land: [:el/lit v] for constants, [:el/raw lang text] for unparsed text."
  (:require [malli.core :as m]
            [malli.error :as me]))

(def Expr
  [:or
   [:tuple [:= :el/lit] :any]
   [:tuple [:= :el/raw] [:enum :juel :feel :groovy :javascript :other] :string]])

(def Loc [:tuple :int :int])

(def element-types
  [:start-event :end-event :intermediate-catch-event :intermediate-throw-event :boundary-event
   :service-task :send-task :receive-task :user-task :business-rule-task :manual-task :task
   :script-task :call-activity
   :exclusive-gateway :parallel-gateway :inclusive-gateway :event-based-gateway :complex-gateway
   :sub-process :event-sub-process :transaction :multi-instance-body])

(def event-kinds
  [:none :message :timer :signal :conditional :error :escalation :compensation :cancel
   :link :terminate :multiple])

(def Event
  [:map
   [:kind (into [:enum] event-kinds)]
   [:ref {:optional true} [:maybe :string]]
   [:name {:optional true} [:maybe Expr]]
   [:duration {:optional true} Expr]
   [:date {:optional true} Expr]
   [:cycle {:optional true} Expr]
   [:condition {:optional true} Expr]
   [:variable-name {:optional true} :string]
   [:variable-events {:optional true} [:vector :string]]
   [:code {:optional true} [:maybe :string]]
   [:error-message-variable {:optional true} :string]
   [:activity-ref {:optional true} :string]
   [:in {:optional true} [:vector :map]]
   [:wait-for-completion? {:optional true} :boolean]
   [:defs {:optional true} [:vector [:ref ::event]]]])

(def Param
  [:map
   [:name :string]
   [:value [:or Expr
            [:tuple [:= :el/list] [:vector :any]]
            [:tuple [:= :el/map] :map]]]])

(def Field [:map [:name :string] [:value Expr]])

(def Listener
  [:map
   [:event :string]
   [:impl [:map [:kind [:enum :class :expression :delegate-expression :script]]]]
   [:fields {:optional true} [:vector Field]]])

(def Impl
  [:map
   [:kind [:enum :class :expression :delegate-expression :external :connector :script :dmn
           :mail :other]]])

(def Element
  [:map
   [:id :string]
   [:type (into [:enum] element-types)]
   [:scope :string]
   [:name {:optional true} :string]
   [:loc {:optional true} Loc]
   [:in [:vector :string]]
   [:out [:vector :string]]
   [:default {:optional true} :string]
   [:async-before? {:optional true} :boolean]
   [:async-after? {:optional true} :boolean]
   [:exclusive? {:optional true} :boolean]
   [:job-priority {:optional true} Expr]
   [:retry-cycle {:optional true} Expr]
   [:impl {:optional true} Impl]
   [:result-variable {:optional true} :string]
   [:inputs {:optional true} [:vector Param]]
   [:outputs {:optional true} [:vector Param]]
   [:execution-listeners {:optional true} [:vector Listener]]
   [:task-listeners {:optional true} [:vector Listener]]
   [:fields {:optional true} [:vector Field]]
   [:event {:optional true} Event]
   [:attached-to {:optional true} :string]
   [:interrupting? {:optional true} :boolean]
   [:compensation? {:optional true} :boolean]
   ;; compensation boundary: the associated activity
   [:handler {:optional true} :string]
   [:triggered-by-event? {:optional true} :boolean]
   [:multi-instance {:optional true} :map]
   [:form {:optional true} :map]
   [:user {:optional true} :map]
   [:call {:optional true} :map]
   [:message {:optional true} :map]
   [:properties {:optional true} [:map-of :string :string]]
   [:instantiate? {:optional true} :boolean]])

(def Flow
  [:map
   [:id :string]
   [:from :string]
   [:to :string]
   [:scope :string]
   [:name {:optional true} :string]
   [:loc {:optional true} Loc]
   [:condition {:optional true} Expr]])

(def Bounds
  [:map [:x number?] [:y number?] [:width number?] [:height number?]])

;; BPMN diagram interchange; no effect on execution
(def Layout
  [:map
   [:shapes {:optional true}
    [:map-of :string [:map [:bounds Bounds] [:label {:optional true} Bounds]]]]
   [:edges {:optional true}
    [:map-of :string [:map
                      [:waypoints [:vector [:map [:x number?] [:y number?]]]]
                      [:label {:optional true} Bounds]]]]])

(def Unsupported
  [:map
   [:kind [:enum :non-feel-script :complex-gateway :cmmn-call :async-signal :zeebe-extension
           :ad-hoc-sub-process :standard-loop :unknown-element :unsupported-listener-script]]
   [:id {:optional true} [:maybe :string]]
   [:detail {:optional true} :string]
   [:loc {:optional true} Loc]])

(def Model
  [:schema
   {:registry {::event Event}}
   [:map
    [:model/key :string]
    [:model/executable? :boolean]
    [:model/name {:optional true} :string]
    [:model/history-ttl {:optional true} :string]
    [:model/version-tag {:optional true} :string]
    [:model/job-priority {:optional true} Expr]
    [:model/task-priority {:optional true} Expr]
    [:elements [:map-of :string Element]]
    [:flows [:map-of :string Flow]]
    [:model/layout {:optional true} Layout]
    [:unsupported [:vector Unsupported]]]])

(def validator (m/validator Model))

(defn valid?
  [model]
  (validator model))

(defn explain
  "Human-readable errors, or nil when valid."
  [model]
  (some-> (m/explain Model model) me/humanize))
