;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.dmn
  "Malli schema for the parsed DMN model (wf.dmn.parse)."
  (:require [malli.core :as m]
            [malli.error :as me]))

(def Loc [:maybe [:tuple :int :int]])
(def Id [:maybe :string])

(def Cell
  [:map
   [:text [:maybe :string]]
   [:lang [:enum :feel :juel :other]]
   [:language {:optional true} [:maybe :string]]
   [:loc Loc]])

(def TypeRef [:maybe :string])

(def ItemDefinition
  [:schema {:registry {::item [:map
                               [:name [:maybe :string]]
                               [:id Id]
                               [:loc Loc]
                               [:collection? :boolean]
                               [:type-ref {:optional true} :string]
                               [:allowed-values {:optional true} :string]
                               [:components {:optional true} [:vector [:ref ::item]]]]}}
   [:ref ::item]])

(def Input
  [:map
   [:id Id] [:label [:maybe :string]] [:loc Loc]
   [:expr Cell]
   [:type-ref {:optional true} :string]
   [:allowed-values {:optional true} :string]
   [:input-variable {:optional true} :string]])

(def Output
  [:map
   [:id Id] [:label [:maybe :string]] [:name [:maybe :string]] [:loc Loc]
   [:type-ref {:optional true} :string]
   [:allowed-values {:optional true} :string]])

(def Rule
  [:map
   [:id Id] [:loc Loc] [:description [:maybe :string]]
   [:inputs [:vector Cell]]
   [:outputs [:vector Cell]]])

(def Table
  [:map
   [:hit-policy [:enum :unique :any :first :rule-order :collect :priority :output-order]]
   [:aggregation {:optional true} [:enum :sum :min :max :count]]
   [:inputs [:vector Input]]
   [:outputs [:vector Output]]
   [:rules [:vector Rule]]])

(def Requires
  [:map
   [:decisions [:vector :string]]
   [:inputs [:vector :string]]
   [:knowledge [:vector :string]]])

(def Variable
  [:map [:name [:maybe :string]] [:type-ref {:optional true} :string]])

(def Decision
  [:map
   [:id Id] [:name [:maybe :string]] [:loc Loc]
   [:kind [:enum :table :literal :unsupported :none]]
   [:requires Requires]
   [:variable {:optional true} Variable]
   [:history-ttl {:optional true} :string]
   [:version-tag {:optional true} :string]
   [:table {:optional true} Table]
   [:literal {:optional true} Cell]])

(def InputData
  [:map [:id Id] [:name [:maybe :string]] [:loc Loc] [:variable {:optional true} Variable]])

(def Issue
  [:map
   [:kind :keyword]
   [:id Id]
   [:loc Loc]])

(def Model
  [:map
   [:dmn/version [:enum "1.1" "1.2" "1.3"]]
   [:id Id] [:name [:maybe :string]] [:namespace [:maybe :string]]
   [:expression-language {:optional true} :string]
   [:item-definitions [:map-of :string ItemDefinition]]
   [:input-data [:vector InputData]]
   [:decisions [:map-of :string Decision]]
   [:decision-order [:vector :string]]
   [:unsupported [:vector Issue]]
   [:errors [:vector Issue]]])

(def ^:private validator (m/validator Model))

(defn valid?
  [model]
  (validator model))

(defn explain
  "Human-readable errors, or nil when valid."
  [model]
  (some-> (m/explain Model model) me/humanize))
