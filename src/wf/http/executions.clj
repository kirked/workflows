;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.executions
  "/execution (Camunda 7.24). An execution is an open step; a process instance id is also accepted
   as the id of its root execution."
  (:require [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.jobs :as jobs]
            [wf.id :as id]
            [wf.query :as q]
            [wf.service.instance :as instance]))

(def ^:private sorts #{"instanceId" "definitionKey" "definitionId" "tenantId"})

(defn- get-handler
  [{:keys [instances]}]
  (fn [req]
    (if-let [x (instance/execution instances (dto/path-uuid req :id))]
      (dto/ok (dto/execution {:id (id/uuid->text (:execution-id x))
                              :processInstanceId (id/uuid->text (:run-id x))}))
      (dto/fail 404 "InvalidRequestException"
                (str "Execution with id " (dto/path req :id) " does not exist")))))

(defn- subscription-handler
  [{:keys [ds engine]}]
  (fn [req]
    (let [exec (dto/path req :id) message (dto/path req :name)
          found (fn [filter]
                  (first (:items (q/fetch! ds engine (authz/scoped
                                                      {:entity :event-subscription :filter filter
                                                       :style :compat})))))
          s (or (found {"executionId" (dto/path-uuid req :id) "eventName" message "eventType" "message"})
                (found {"processInstanceId" (dto/path-uuid req :id) "eventName" message
                        "eventType" "message"}))]
      (if s
        (dto/ok (select-keys s [:id :eventType :eventName :executionId :processInstanceId :activityId
                                :createdDate :tenantId]))
        (dto/fail 404 "InvalidRequestException"
                  (str "Message event subscription for execution " exec " named " message
                       " does not exist"))))))

(defn- signal-handler
  [{:keys [instances]}]
  (fn [req]
    (let [exec (dto/path req :id)
          vs (vars/decode (:variables (dto/body req)))
          missing (fn [] (dto/fail 500 "RestException"
                                   (str "Cannot signal execution " exec ": execution " exec
                                        " doesn't exist: execution is null")
                                   0))]
      (when-not (try (instance/signal-execution! instances (dto/path-uuid req :id) vs (dto/actor req))
                     (catch clojure.lang.ExceptionInfo e
                       (if (#{:engine/not-completable :engine/no-such-step} (:type (ex-data e)))
                         (missing)
                         (throw e))))
        (missing))
      dto/no-content)))

(defn- trigger-handler
  [{:keys [instances]}]
  (fn [req]
    (let [exec (dto/path req :id) message (dto/path req :name)
          vs (vars/decode (:variables (dto/body req)))]
      (when-not (instance/trigger-message! instances (dto/path-uuid req :id) message vs (dto/actor req))
        (dto/fail 500 "RestException"
                  (str "Cannot trigger message " message " for execution " exec ": Execution with id '"
                       exec "' does not have a subscription to a message event with name '" message
                       "': eventSubscriptions is empty")
                  0))
      dto/no-content)))

(defn- create-incident-handler
  [{:keys [instances] :as svc}]
  (fn [req]
    (let [{:keys [incidentType configuration message]} (dto/body req)
          exec (dto/path req :id)]
      (when-not incidentType (dto/bad-request "incidentType is null"))
      (let [incident-id (try (instance/create-incident! instances (dto/path-uuid req :id)
                                                         {:incident-type incidentType
                                                          :configuration configuration :message message}
                                                         (dto/actor req))
                             (catch clojure.lang.ExceptionInfo e
                               (if (= :instance/no-activity (:type (ex-data e)))
                                 (dto/bad-request "Execution must be related to an activity: activity is null")
                                 (throw e))))]
        (if incident-id
          (dto/ok (jobs/incident-body svc incident-id))
          (dto/bad-request (str "Cannot find an execution with executionId '" exec
                                "': execution is null")))))))

(defn routes
  "Route data for /execution; `variables` are the subroutes below /{id}."
  [svc variables]
  (let [list-handler (fn [req] (dto/ok (mapv dto/execution (dto/list-rows svc :execution sorts req))))
        count-handler (fn [req] (dto/ok (dto/count-rows svc :execution sorts req)))]
    ["/execution"
     ["" {:get {:handler list-handler} :post {:handler list-handler}}]
     ["/count" {:get {:handler count-handler} :post {:handler count-handler}}]
     (into ["/{id}"
            ["" {:get {:handler (get-handler svc)}}]
            ["/signal" {:post {:handler (signal-handler svc)}}]
            ["/create-incident" {:post {:handler (create-incident-handler svc)}}]
            ["/messageSubscriptions/{name}"
             ["" {:get {:handler (subscription-handler svc)}}]
             ["/trigger" {:post {:handler (trigger-handler svc)}}]]]
           variables)]))
