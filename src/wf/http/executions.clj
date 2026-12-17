(ns wf.http.executions
  "/execution (Camunda 7.24). An execution is an open step; a process instance id is also accepted
  as the id of its root execution."
  (:require [wf.http.dto :as dto]
            [wf.id :as id]
            [wf.service.instance :as instance]))

(def ^:private sorts #{"instanceId" "definitionKey" "definitionId" "tenantId"})

(defn- get-handler [{:keys [instances]}]
  (fn [req]
    (if-let [x (instance/execution instances (dto/path-uuid req :id))]
      (dto/ok (dto/execution {:id (id/uuid->text (:execution-id x))
                              :processInstanceId (id/uuid->text (:run-id x))}))
      (dto/fail 404 "InvalidRequestException"
                (str "Execution with id " (dto/path req :id) " does not exist")))))

(defn routes
  "Route data for /execution; `variables` are the subroutes below /{id}."
  [svc variables]
  (let [list-handler (fn [req] (dto/ok (mapv dto/execution (dto/list-rows svc :execution sorts req))))
        count-handler (fn [req] (dto/ok (dto/count-rows svc :execution sorts req)))]
    ["/execution"
     ["" {:get {:handler list-handler} :post {:handler list-handler}}]
     ["/count" {:get {:handler count-handler} :post {:handler count-handler}}]
     (into ["/{id}" ["" {:get {:handler (get-handler svc)}}]] variables)]))
