;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.value
  "Typed variable values (DESIGN 5.4). Registry of :type tags (see `types`):
   :null :boolean :short :integer :long :double :string :date :bytes :file :json :xml :object.
   Objects in application/x-java-serialized-object format are refused.
   Generators need only malli; no test.check at load."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me])
  (:import (java.time Instant)))

(def types
  [:null :boolean :short :integer :long :double :string :date :bytes :file :json :xml :object])

(def java-serialized "application/x-java-serialized-object")

(defn java-serialized-format?
  [fmt]
  (boolean (and (string? fmt)
                (str/starts-with? (str/lower-case (str/trim fmt)) java-serialized))))

(def Instant*
  [:fn {:gen/schema [:int {:min 0 :max 4102444800000}]
        :gen/fmap #(Instant/ofEpochMilli %)}
   #(instance? Instant %)])

(def Bytes
  [:fn {:gen/schema [:vector {:gen/max 16} [:int {:min -128 :max 127}]]
        :gen/fmap byte-array}
   bytes?])

;; JSON-shaped Clojure data; map keys are keywords (strings accepted on input)
(def Json
  [:schema {:registry {::json [:or :nil :boolean :int :string
                               [:double {:gen/infinite? false :gen/NaN? false}]
                               [:vector {:gen/max 3} [:ref ::json]]
                               [:map-of {:gen/max 3} [:or :keyword :string] [:ref ::json]]]}}
   [:ref ::json]])

(def Format
  [:and {:gen/schema [:enum "application/json" "application/xml" "text/xml"]}
   [:string {:min 1}]
   [:fn {:error/message "Java-serialized objects are refused"} #(not (java-serialized-format? %))]])

(def Value
  [:multi {:dispatch :type}
   [:null [:map [:type [:= :null]] [:value :nil]]]
   [:boolean [:map [:type [:= :boolean]] [:value :boolean]]]
   [:short [:map [:type [:= :short]] [:value [:int {:min -32768 :max 32767}]]]]
   [:integer [:map [:type [:= :integer]] [:value [:int {:min -2147483648 :max 2147483647}]]]]
   [:long [:map [:type [:= :long]] [:value :int]]]
   [:double [:map [:type [:= :double]] [:value [:double {:gen/infinite? false :gen/NaN? false}]]]]
   [:string [:map [:type [:= :string]] [:value :string]]]
   [:date [:map [:type [:= :date]] [:value Instant*]]]
   [:bytes [:map [:type [:= :bytes]] [:value Bytes]]]
   [:file [:map [:type [:= :file]]
           [:filename :string]
           [:mime {:optional true} [:maybe :string]]
           [:ref :uuid]
           [:size {:optional true} [:int {:min 0}]]
           [:sha256 {:optional true} :string]
           [:encoding {:optional true} :string]]]
   [:json [:map [:type [:= :json]] [:value Json] [:raw {:optional true} :string]]]
   [:xml [:map [:type [:= :xml]] [:value :string] [:raw {:optional true} :string]]]
   [:object [:map [:type [:= :object]]
             [:format Format]
             [:class {:optional true} :string]
             [:raw :string]
             [:value {:optional true} Json]]]])

(def InlineFile
  "A file as a client sends it; the command service stores the content and keeps a :ref."
  [:map
   [:type [:= :file]]
   [:filename [:string {:min 1}]]
   [:mime {:optional true} [:maybe :string]]
   [:encoding {:optional true} :string]
   [:content Bytes]])

(def Input
  "A value in a command."
  [:or {:gen/schema Value} Value InlineFile])

(def Values [:map-of :string Value])

(def validator (m/validator Value))

(defn valid?
  [v]
  (validator v))

(defn explain
  "Humanized errors, or nil when valid."
  [v]
  (some-> (m/explain Value v) me/humanize))

(defn generator
  "test.check generator for Value (requires test.check on the classpath)."
  []
  ((requiring-resolve 'malli.generator/generator) Value))
