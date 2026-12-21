;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.modification
  "Process instance modification (Camunda 7.24): POST /process-instance/{id}/modification and
   POST /modification/execute. `instructions` and `modify` are the reusable core for the batch
   variant."
  (:require [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.service.definition :as definition]
            [wf.service.instance :as instance]))

(defn- invalid
  ([] (dto/bad-request ""))
  ([msg] (dto/bad-request msg)))

(defn- present
  [x]
  (when (and (some? x) (not= "" x)) x))

(defn- variables-of
  [dto-vars local?]
  (->> dto-vars
       (filter (fn [[_ v]] (= local? (boolean (and (map? v) (vars/flag (:local v)))))))
       (into {} (map (fn [[k v]] [k (if (map? v) (dissoc v :local) v)])))
       vars/decode
       not-empty))

(defn- ancestor
  [{:keys [ancestorActivityInstanceId]}]
  (when-let [a (present ancestorActivityInstanceId)]
    {:ancestor (:id (id/parse-activity a)) :ancestor-text a}))

(defn- required
  [type field value]
  (or (present value)
      (invalid (str "For instruction type '" type "': '" field "' must be set"))))

(defn- start-vars
  [m dto-vars]
  (let [v (variables-of dto-vars false) l (variables-of dto-vars true)]
    (cond-> m v (assoc :variables v) l (assoc :local-variables l))))

(defn- instruction
  [{:keys [type activityId transitionId activityInstanceId transitionInstanceId
           cancelCurrentActiveActivityInstances variables] :as i}]
  (case type
    "startBeforeActivity"
    (-> {:kind :start-before :element-id (required type "activityId" activityId)}
        (merge (ancestor i)) (start-vars variables))
    "startAfterActivity"
    (-> {:kind :start-after :element-id (required type "activityId" activityId)}
        (merge (ancestor i)) (start-vars variables))
    "startTransition"
    (-> {:kind :start-transition :flow-id (required type "transitionId" transitionId)}
        (merge (ancestor i)) (start-vars variables))
    "cancel"
    (let [given (filter present [activityId activityInstanceId transitionInstanceId])]
      (when-not (= 1 (count given))
        (invalid (str "For instruction type 'cancel': exactly one, 'activityId', "
                      "'activityInstanceId', or 'transitionInstanceId', is required")))
      (cond
        (present activityId) (cond-> {:kind :cancel-all :element-id activityId}
                               (vars/flag cancelCurrentActiveActivityInstances) (assoc :cancel-new? true))
        (present activityInstanceId) {:kind :cancel :step-id (:id (id/parse-activity activityInstanceId))
                                      :text activityInstanceId}
        :else {:kind :cancel :transition? true :step-id (id/text->uuid transitionInstanceId)
               :text transitionInstanceId}))
    (invalid)))

(defn instructions
  "Engine instructions of the DTO's `instructions`; nil when there are none. Throws Camunda's 400."
  [{:keys [instructions]}]
  (when (seq instructions) (mapv instruction instructions)))

(defn- options
  [{:keys [skipCustomListeners skipIoMappings annotation]} silent?]
  (cond-> {}
    silent? (assoc :silent? true)
    (vars/flag skipCustomListeners) (assoc :skip-custom-listeners? true)
    (vars/flag skipIoMappings) (assoc :skip-io-mappings? true)
    (present annotation) (assoc :annotation annotation)))

(defn modify
  "Modifies one run with the engine instructions; Camunda's errors as thrown by dto/fail."
  [{:keys [instances]} run-id ins dto-body actor text & [silent?]]
  (try
    (when-not (instance/modify! instances run-id (assoc (options dto-body silent?) :instructions ins :actor actor))
      (dto/fail 500 "ProcessEngineException"
                (str "ENGINE-13036 Process instance '" text "' cannot be modified. The process instance does not exist")
                0))
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [type status error-type]} (ex-data e)]
        (case type
          :engine/modification (dto/fail status error-type (ex-message e) 0)
          :engine/suspended (dto/fail 400 "SuspendedEntityInteractionException"
                                      (str "ENGINE-03043 Execution with id '" (id/uuid->text run-id)
                                           "' is suspended.")
                                      0)
          (throw e))))))

(defn- one-handler
  [svc]
  (fn [req]
    (let [body (dto/body req)]
      (when-let [ins (instructions body)]
        (modify svc (dto/path-uuid req :id) ins body (dto/actor req) (dto/path req :id)))
      dto/no-content)))

(defn query-ids
  "Run ids of a process instance query DTO."
  [svc query]
  (map (comp id/text->uuid :id)
       (dto/fetch svc {:entity :process-instance
                       :filter (into {} (map (fn [[k v]]
                                               [(name k) (if (= :processDefinitionId k)
                                                           (:id (id/parse-definition v))
                                                           v)]))
                                     query)})))

(defn- execute-handler
  [{:keys [definitions] :as svc}]
  (fn [req]
    (let [{:keys [processDefinitionId processInstanceIds processInstanceQuery] :as body} (dto/body req)
          ins (instructions body)]
      (when-not (seq (:instructions body)) (invalid "Modification instructions cannot be empty is empty"))
      (when-not (present processDefinitionId) (invalid "processDefinitionId is null"))
      (when-not (definition/get-definition definitions processDefinitionId)
        (invalid (str "no deployed process definition found with id '" processDefinitionId
                      "': processDefinition is null")))
      (let [ids (distinct (concat (map id/text->uuid processInstanceIds)
                                  (when (seq processInstanceQuery) (query-ids svc processInstanceQuery))))]
        (when-not (seq ids)
          (invalid "Process instance ids cannot be empty: Process instance ids is empty"))
        (doseq [u ids] (modify svc u ins body (dto/actor req) (id/uuid->text u) true))
        dto/no-content))))

(defn routes
  "Route data for /modification (the batch variants are added by their own resource)."
  [svc]
  ["/modification" ["/execute" {:post {:handler (execute-handler svc)}}]])

(defn instance-routes
  "Route data below /process-instance/{id}."
  [svc]
  ["/modification" {:post {:handler (one-handler svc)}}])
