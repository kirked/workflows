;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.definitions
  "Import of deployments, process definitions and decisions (DESIGN 11.3 step 2). Each Camunda
   deployment is deployed again in the order it was made, under its own deployment and definition
   ids and its own time, so versions come out as in the source. Resources wf cannot take (CMMN,
   forms, invalid models) are reported and their instances are skipped later. Definitions that are
   suspended in the source are suspended afterwards. Start events are not armed until activation."
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.import.ids :as ids]
            [wf.import.items :as items]
            [wf.import.source :as source]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]))

(defn- kind-of
  [name]
  (cond (re-find #"(?i)\.(bpmn|bpmn20\.xml)$" name) :bpmn
        (re-find #"(?i)\.dmn$" name) :dmn))

(defn- media-type
  [kind]
  (case kind :bpmn "application/xml" :dmn "application/xml"))

(defn- deploy-once!
  [dsvc dep resources preset]
  (deploy/import! dsvc {:name (or (:name dep) (:id dep)) :source (or (:source dep) "camunda7-import")
                        :created-at (:deploy-time dep) :deployment-id (ids/uuid (:id dep))
                        :definition-ids preset
                        :resources (mapv (fn [r] {:name (:name r) :bytes (:bytes r)
                                                  :media-type (media-type (kind-of (:name r)))})
                                         resources)}))

(defn import!
  "Imports every deployment not yet done; `defsvc` (wf.service.definition) suspends the definitions
   that are suspended in the source. Returns {:deployments n :definitions n :suspended n :skipped [..]}."
  [{:keys [ds] :as isvc} dsvc defsvc src]
  (let [procs (group-by :deployment-id (source/process-definitions src))
        decs (group-by :deployment-id (source/decision-definitions src))
        skipped (volatile! [])
        note! (fn [what id reason] (vswap! skipped conj {:what what :id id :reason reason}))
        n-dep (volatile! 0)
        n-def (volatile! 0)
        n-susp (volatile! 0)]
    (doseq [dep (source/deployments src)
            :when (not= :done (:status (items/get-item isvc ds :definition (:id dep))))]
      (let [all (source/resources src (:id dep))
            {ok true other false} (group-by (comp boolean kind-of :name) all)
            _ (doseq [r other]
                (note! :resource (str (:id dep) "/" (:name r)) "not a BPMN or DMN resource"))
            preset (merge (into {} (for [d (get procs (:id dep))]
                                     [[:process (:key d)] (ids/definition-uuid (:id d))]))
                          (into {} (for [d (get decs (:id dep))]
                                     [[:decision (:key d)] (ids/definition-uuid (:id d))])))
            ;; an invalid resource fails the deployment; drop what is named and try again
            result (loop [rs (vec ok) tries 0]
                     (let [r (try (deploy-once! dsvc dep rs preset)
                                  (catch clojure.lang.ExceptionInfo e
                                    (if (and (= :deploy/invalid (:type (ex-data e))) (< tries 5))
                                      {:invalid (set (keys (:resources (ex-data e))))
                                       :error e}
                                      (throw e))))]
                       (if-let [bad (:invalid r)]
                         (let [bad (set (filter (fn [n] (seq (get-in (ex-data (:error r)) [:resources n :errors]))) bad))]
                           (doseq [b bad]
                             (note! :resource (str (:id dep) "/" b)
                                    (str "invalid: " (str/join "; " (map :message (get-in (ex-data (:error r)) [:resources b :errors]))))))
                           (if (or (empty? bad) (empty? (remove (comp bad :name) rs)))
                             {:definitions []}
                             (recur (vec (remove (comp bad :name) rs)) (inc tries))))
                         r)))]
        (let [suspended (set (for [d (get procs (:id dep)) :when (= 2 (:suspension-state d))]
                               (ids/definition-uuid (:id d))))
              stale (filterv #(suspended (:definition-id %)) (:definitions result))]
          (when (seq stale)
            (authz/internal (definition/set-suspended! defsvc stale true {}))
            (vswap! n-susp + (count stale))))
        (items/put! isvc ds :definition (:id dep)
                    {:status :done
                     :data {:definitions (mapv (fn [d] (str (:definition-id d))) (:definitions result))}})
        (vswap! n-dep inc)
        (vswap! n-def + (count (:definitions result)))))
    {:deployments @n-dep :definitions @n-def :suspended @n-susp :skipped @skipped}))
