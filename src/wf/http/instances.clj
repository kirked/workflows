;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.instances
  "/process-instance (Camunda 7.24), without the variable resources (wf.http.variables)."
  (:require [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.modification :as modification]
            [wf.id :as id]
            [wf.service.instance :as instance]))

(def ^:private sorts #{"instanceId" "definitionKey" "definitionId" "tenantId" "businessKey"})

(defn- rows
  [svc filters]
  (dto/fetch svc {:entity :process-instance :filter filters}))

(defn- get-handler
  [svc]
  (fn [req]
    (if-let [r (first (rows svc {"processInstanceIds" [(dto/path-uuid req :id)]}))]
      (dto/ok (first (dto/process-instances svc [r])))
      (dto/fail 404 "InvalidRequestException"
                (str "Process instance with id " (dto/path req :id) " does not exist")))))

(defn- delete-handler
  [{:keys [instances]}]
  (fn [req]
    (try
      (instance/cancel! instances (dto/path-uuid req :id)
                        {:reason (dto/query req "deleteReason") :actor (dto/actor req)})
      dto/no-content
      (catch clojure.lang.ExceptionInfo e
        (cond
          (not (#{:instance/not-found :command/run-ended :command/not-found} (:type (ex-data e))))
          (throw e)
          (= "false" (dto/query req "failIfNotExists")) dto/no-content
          :else (dto/fail 404 "InvalidRequestException"
                          (str "No process instance found for id '" (dto/path req :id)
                               "': processInstance is null")
                          0))))))

(defn- suspend-one
  [{:keys [instances]}]
  (fn [req]
    (instance/suspend! instances (dto/path-uuid req :id) (vars/flag (:suspended (dto/body req))) (dto/actor req))
    dto/no-content))

(defn- suspend-many
  [{:keys [instances] :as svc}]
  (fn [req]
    (let [{:keys [suspended processDefinitionId processDefinitionKey processInstanceIds]} (dto/body req)
          ids (cond
                (seq processInstanceIds) (map id/text->uuid processInstanceIds)
                processDefinitionId
                (map (comp id/text->uuid :id)
                     (rows svc {"processDefinitionId" (:id (id/parse-definition processDefinitionId))}))
                processDefinitionKey
                (map (comp id/text->uuid :id) (rows svc {"processDefinitionKey" processDefinitionKey}))
                :else (dto/bad-request
                       "Either processDefinitionId or processDefinitionKey should be set to update the suspension state."))]
      (doseq [u ids]
        (instance/suspend! instances u (vars/flag suspended) (dto/actor req)))
      dto/no-content)))

(defn- activity-handler
  [{:keys [instances]}]
  (fn [req]
    (if-let [tree (instance/activity-tree instances (dto/path-uuid req :id))]
      (dto/ok (dto/activity-tree tree))
      (dto/fail 404 "InvalidRequestException"
                (str "Process instance with id " (dto/path req :id) " does not exist")))))

(defn routes
  "Route data for /process-instance; `variables` are the subroutes below /{id}."
  [svc variables]
  (let [list-handler (fn [req] (dto/ok (dto/process-instances
                                        svc (dto/list-rows svc :process-instance sorts req))))
        count-handler (fn [req] (dto/ok (dto/count-rows svc :process-instance sorts req)))]
    ["/process-instance"
     ["" {:get {:handler list-handler} :post {:handler list-handler}}]
     ["/count" {:get {:handler count-handler} :post {:handler count-handler}}]
     ["/suspended" {:put {:handler (suspend-many svc)}}]
     (into ["/{id}"
            ["" {:get {:handler (get-handler svc)} :delete {:handler (delete-handler svc)}}]
            ["/suspended" {:put {:handler (suspend-one svc)}}]
            ["/activity-instances" {:get {:handler (activity-handler svc)}}]
            (modification/instance-routes svc)]
           variables)]))
