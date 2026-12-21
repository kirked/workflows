;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.handlers
  "Handler registry (DESIGN 5.5):
     {:delegates {name {:fn f :mode :detached}} :beans {bean {method f}}}
   A delegate gets {:variables :fields :execution :task} and returns nil or
   {:variables :bpmn-error}. A bean method gets the evaluated arguments; it changes variables by
   returning {:result :variables :bpmn-error}."
  (:require [malli.core :as m]
            [malli.error :as me]))

(def ^:private Handler [:maybe [:fn ifn?]])

(def Registry
  [:map {:closed true}
   [:delegates {:optional true}
    [:map-of :string [:map {:closed true} [:fn Handler] [:mode {:optional true} [:enum :sync :detached]]]]]
   [:beans {:optional true} [:map-of :string [:map-of :string Handler]]]])

(def Result
  [:maybe
   [:map {:closed true}
    [:variables {:optional true} [:map-of [:or :string :keyword] :any]]
    [:bpmn-error {:optional true}
     [:map {:closed true} [:code :string] [:message {:optional true} [:maybe :string]]]]]])

(defn- check
  [schema x msg data]
  (when-let [why (some-> (m/explain schema x) me/humanize)]
    (throw (ex-info (str msg ": " (pr-str why)) data))))

(defn registry
  "Merged registry from vars named by a symbol or a sequence of symbols; nil when none."
  [syms]
  (when (and syms (or (symbol? syms) (seq syms)))
    (reduce (fn [acc sym]
              (let [r (deref (or (requiring-resolve sym)
                                 (throw (ex-info (str "no handler registry " sym)
                                                 {:type :handler/invalid-registry}))))]
                (check Registry r (str "invalid handler registry " sym)
                       {:type :handler/invalid-registry})
                (merge-with #(merge-with merge %1 %2) acc r)))
            {}
            (if (symbol? syms) [syms] syms))))

(defn detached?
  [registry name]
  (= :detached (get-in registry [:delegates name :mode])))

(defn call
  "Runs one :invoke request against the registry."
  [registry {:keys [kind name input bean method args]}]
  (if (= :handler kind)
    (let [f (or (get-in registry [:delegates name :fn])
                (throw (ex-info (str "no handler registered for " name)
                                {:type :handler/unknown :name name})))
          r (f input)]
      (check Result r (str "invalid result of handler " name)
             {:type :handler/invalid-result :name name})
      r)
    (let [f (or (get-in registry [:beans bean method])
                (throw (ex-info (str "no bean method " bean "." method)
                                {:type :handler/unknown :name (str bean "." method)})))]
      (apply f args))))

(defn invoke-handler
  "The command service's :invoke-handler. A detached delegate is not run here: the throw carries
   :run, to be called outside the transaction."
  [registry]
  (fn [{:keys [kind name resumed?] :as invoke} _]
    (if (and (= :handler kind) (detached? registry name))
      (if resumed?
        (throw (ex-info (str "handler " name " is detached")
                        {:type :command/detached :run #(call registry invoke)}))
        (throw (ex-info (str "detached handler " name " must be on an asyncBefore service task")
                        {:type :handler/detached-misplaced :name name})))
      (call registry invoke))))
