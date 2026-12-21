;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.definitions
  "/process-definition (Camunda 7.24). Differences: no start form (404), no scheduled suspension
   (400), no start instructions on start (400), a single engine without tenants."
  (:require [wf.authz.context :as authz]
            [wf.http.download :as download]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.http.restart :as restart]
            [wf.id :as id]
            [wf.service.definition :as definition]
            [wf.service.instance :as instance])
  (:import (java.nio.charset StandardCharsets)
           (java.time Instant)))

(def ^:private sorts
  #{"category" "key" "id" "name" "version" "deploymentId" "deployTime" "versionTag" "tenantId"})

(defn- no-key
  [key tenant]
  (dto/fail 404 "RestException"
            (str "No matching process definition with key: " key
                 (if tenant (str " and tenant-id: " tenant) " and no tenant-id"))))

(defn- by-id
  "Definition row for the {id} path parameter; `missing` is called with the id text."
  [{:keys [definitions]} req missing]
  (let [text (dto/path req :id)]
    (or (definition/get-definition definitions text) (missing text))))

(defn- by-key
  [{:keys [definitions]} req]
  (let [key (dto/path req :key)]
    (or (definition/latest definitions key) (no-key key nil))))

(defn- no-definition
  [text]
  (dto/fail 404 "InvalidRequestException" (str "No matching definition with id " text) 0))

(defn- resolver
  "(fn [svc req] row) for the {id} or {key} form of a read."
  [kind]
  (case kind
    :id #(by-id %1 %2 no-definition)
    :key by-key))

;;; Reads

(defn- definition-dto
  [svc d]
  (first (dto/definitions svc (dto/fetch svc {:entity :process-definition
                                              :filter {"processDefinitionId" (:definition-id d)}}))))

(defn- xml
  [{:keys [definitions]} d]
  {:id (:text d)
   :bpmn20Xml (String. ^bytes (definition/xml definitions d) StandardCharsets/UTF_8)})

(defn- diagram
  [{:keys [definitions] :as svc} req]
  (let [d (by-id svc req (fn [text]
                           (dto/fail 400 "NotFoundException"
                                     (str "no deployed process definition found with id '" text
                                          "': processDefinition is null")
                                     0)))]
    (if-let [{:keys [name media-type content]} (definition/diagram definitions d)]
      (download/response {:mime media-type :filename name} content)
      dto/no-content)))

(defn- statistics
  [{:keys [definitions]} d]
  (mapv (fn [s] {(keyword "@class") "org.camunda.bpm.engine.rest.dto.repository.ActivityStatisticsResultDto"
                 :id (:id s) :instances (:instances s) :failedJobs 0 :incidents []})
        (if (authz/permitted? :run/read {:run-id "*" :definition-key (:model-key d)})
          (definition/activity-statistics definitions [(:definition-id d)])
          [])))

(defn- all-statistics
  "GET /process-definition/statistics: every readable definition with its counts."
  [{:keys [definitions] :as svc}]
  (fn [req]
    (let [incidents? (dto/flag req "incidents")
          root? (dto/flag req "rootIncidents")
          type (dto/query req "incidentsForType")
          _ (when (and incidents? root?)
              (dto/bad-request
               "Only one of the query parameter includeIncidents or includeRootIncidents can be set."))
          rows (dto/fetch svc (dto/scoped-spec svc :process-definition sorts req))
          dtos (sort-by (juxt :key :version) (dto/definitions svc rows))
          counts (definition/process-statistics
                  definitions (map #(:id (id/parse-definition (:id %))) dtos)
                  {:failed-jobs? (dto/flag req "failedJobs")
                   :incidents (cond root? :root (or incidents? type) :all)
                   :type type})]
      (dto/ok (mapv (fn [d]
                      (let [c (get counts (:id (id/parse-definition (:id d))))]
                        {(keyword "@class") "org.camunda.bpm.engine.rest.dto.repository.ProcessDefinitionStatisticsResultDto"
                         :id (:id d) :instances (:instances c) :failedJobs (:failed-jobs c)
                         :incidents (mapv (fn [i] {:incidentType (:type i) :incidentCount (:count i)})
                                          (:incidents c))
                         :definition (assoc d :historyTimeToLive nil)}))
                    dtos)))))

(defn- called-from
  "The definitions the call activities of `d` name literally, with the activities calling them."
  [{:keys [definitions instances]} d]
  (let [calls (for [[step e] (instance/model-elements instances (:definition-id d))
                    :let [{:keys [called-element version binding]} (:call e)]
                    :when (= :el/lit (first called-element))]
                [(second called-element) step binding version])]
    (->> calls
         (keep (fn [[k step binding version]]
                 (let [vs (definition/versions definitions k)
                       target (if (and (= "version" binding) version)
                                (first (filter #(= (str (:version %)) (str (second version))) vs))
                                (first vs))]
                   (when target [target step]))))
         (group-by (comp :definition-id first)))))

(defn- static-called
  [{:keys [definitions] :as svc}]
  (fn [req]
    (let [d (by-id svc req (fn [text]
                             (dto/fail 404 "InvalidRequestException"
                                       (str "no deployed process definition found with id '" text
                                            "': processDefinition is null")
                                       nil)))
          from (called-from svc d)
          visible (into {} (map (juxt :id identity))
                        (dto/definitions svc (dto/fetch svc {:entity :process-definition :filter {}})))]
      (dto/ok (vec (for [[_ pairs] (sort-by (comp (juxt :model-key :version) first first) from)
                         :let [target (ffirst pairs)
                               dt (get visible (id/definition-text (:model-key target) (:version target)
                                                                   (:definition-id target)))]
                         :when dt]
                     (assoc dt
                            :calledFromActivityIds (vec (sort (map second pairs)))
                            :callingProcessDefinitionId (:id (definition-dto svc d)))))))))

(defn- read-handler
  [svc kind f]
  (let [resolve-row (resolver kind)]
    (fn [req] (dto/ok (f svc (resolve-row svc req))))))

;;; Delete

(defn- delete!
  [{:keys [definitions]} req rows]
  (try
    (definition/delete! definitions rows {:cascade? (dto/flag req "cascade") :actor (dto/actor req)})
    (catch clojure.lang.ExceptionInfo e
      (if (= :definition/has-instances (:type (ex-data e)))
        (dto/fail 500 "ProcessEngineException"
                  (str "ENGINE-03076 Deletion of process definition without cascading failed. "
                       "Process definition with id: " (:definition-id (ex-data e))
                       " can't be deleted, because there are " (:count (ex-data e))
                       " dependent process instances.")
                  0)
        (throw e))))
  ;; 200 with no body, as Camunda
  {:status 200})

(defn- delete-by-id
  [svc]
  (fn [req]
    (delete! svc req [(by-id svc req (fn [text]
                                       (dto/fail 404 "InvalidRequestException"
                                                 (str "No process definition found with id '" text
                                                      "': processDefinition is null")
                                                 0)))])))

(defn- delete-by-key
  [{:keys [definitions] :as svc}]
  (fn [req]
    (let [key (dto/path req :key)]
      (delete! svc req (or (seq (definition/versions definitions key)) (no-key key nil))))))

;;; Suspension

(defn- suspend!
  [{:keys [definitions]} req rows]
  (let [{:keys [suspended includeProcessInstances executionDate]} (dto/body req)]
    (when executionDate
      (dto/bad-request "Scheduled suspension is not supported: executionDate"))
    (definition/set-suspended! definitions rows (vars/flag suspended)
                               {:include-instances? (vars/flag includeProcessInstances)
                                :actor (dto/actor req)})
    dto/no-content))

(defn- suspend-by-id
  [{:keys [definitions] :as svc}]
  (fn [req]
    ;; an unknown id is 204, as Camunda
    (suspend! svc req (keep #(definition/get-definition definitions %) [(dto/path req :id)]))))

(defn- suspend-by-key
  [{:keys [definitions] :as svc}]
  (fn [req]
    (let [key (dto/path req :key)]
      (suspend! svc req (or (seq (definition/versions definitions key)) (no-key key nil))))))

(defn- suspend-many
  [{:keys [definitions] :as svc}]
  (fn [req]
    (let [{:keys [processDefinitionId processDefinitionKey]} (dto/body req)]
      (cond
        processDefinitionId
        (suspend! svc req (keep #(definition/get-definition definitions %) [processDefinitionId]))
        processDefinitionKey
        (suspend! svc req (definition/versions definitions processDefinitionKey))
        :else (dto/bad-request
               "Either processDefinitionId or processDefinitionKey should be set to update the suspension state.")))))

;;; Time to live

(defn- set-time-to-live!
  [{:keys [definitions]} req d]
  (definition/set-process-time-to-live! definitions d (dto/ttl-request-days req) {:actor (dto/actor req)})
  dto/no-content)

;;; Start

(defn- cannot-instantiate
  [status type text message code]
  (dto/fail status type (str "Cannot instantiate process definition " text ": " message) code))

(defn- start!
  [{:keys [instances] :as svc} req prefix d]
  (let [{:keys [variables businessKey withVariablesInReturn startInstructions]} (dto/body req)
        text (:text d)]
    (when (seq startInstructions)
      (dto/bad-request "Start instructions are not supported"))
    (try
      (let [decoded (vars/decode variables)
            r (instance/start! instances d {:business-key businessKey :variables decoded
                                            :actor (dto/actor req)})
            run (id/uuid->text (:run-id r))]
        (dto/ok
         (cond-> {:links [{:method "GET" :href (str (dto/base-url req prefix) "/process-instance/" run)
                           :rel "self"}]
                  :id run :definitionId text :businessKey businessKey :caseInstanceId nil
                  :ended (not (#{:active :suspended} (:status r)))
                  :suspended (= :suspended (:status r)) :tenantId nil
                  :definitionKey (:model-key d)}
           withVariablesInReturn (assoc :variables (vars/encode (:variables r))))))
      (catch clojure.lang.ExceptionInfo e
        (let [t (:type (ex-data e))]
          (cond
            (= :http/variable t)
            (cannot-instantiate 400 "InvalidRequestException" text (ex-message e) nil)
            (= :instance/definition-suspended t)
            (cannot-instantiate 500 "RestException" text
                                (str "ENGINE-03043 Process Definition with id '" text "' is suspended.") 0)
            (some-> t namespace #{"engine" "command"})
            (cannot-instantiate 500 "RestException" text (ex-message e) 0)
            :else (throw e)))))))

(defn- start-by-id
  [svc prefix]
  (fn [req]
    (start! svc req prefix
            (by-id svc req (fn [text]
                             (cannot-instantiate
                              500 "RestException" text
                              (str "no deployed process definition found with id '" text
                                   "': processDefinition is null")
                              0))))))

(defn- start-by-key
  [svc prefix]
  (fn [req] (start! svc req prefix (by-key svc req))))

(defn- start-form
  [_svc _d]
  (dto/fail 404 "RestException" "Forms are not supported" 0))

;;; Routes

(defn- tenant-routes
  [svc]
  (let [missing (fn [req] (no-key (dto/path req :key) (dto/path req :tenant)))
        refused {:handler dto/refuse-tenant}]
    ["/key/{key}/tenant-id/{tenant}"
     ["" {:get {:handler missing} :delete refused}]
     ["/xml" {:get {:handler missing}}]
     ["/diagram" {:get {:handler missing}}]
     ["/statistics" {:get {:handler missing}}]
     ["/startForm" {:get {:handler missing}}]
     ["/start" {:post refused}]
     ["/suspended" {:put refused}]
     ["/history-time-to-live" {:put refused}]]))

(defn routes
  "Route data for /process-definition; `svc` is from wf.http.runtime."
  [svc prefix]
  (let [list-handler (fn [req] (dto/ok (dto/definitions svc (dto/list-rows svc :process-definition sorts req))))
        getter (fn [kind f] {:get {:handler (read-handler svc kind f)}})]
    ["/process-definition"
     ["" {:get {:handler list-handler}}]
     ["/count" {:get {:handler (fn [req] (dto/ok (dto/count-rows svc :process-definition sorts req)))}}]
     ["/suspended" {:put {:handler (suspend-many svc)}}]
     ["/statistics" {:get {:handler (all-statistics svc)}}]
     (tenant-routes svc)
     ["/key/{key}"
      ["" {:get {:handler (read-handler svc :key definition-dto)} :delete {:handler (delete-by-key svc)}}]
      ["/xml" (getter :key xml)]
      ["/diagram" {:get {:handler (fn [req]
                                    (diagram svc (assoc-in req [:path-params :id] (:text (by-key svc req)))))}}]
      ["/statistics" (getter :key statistics)]
      ["/startForm" (getter :key start-form)]
      ["/start" {:post {:handler (start-by-key svc prefix)}}]
      ["/suspended" {:put {:handler (suspend-by-key svc)}}]
      ["/history-time-to-live" {:put {:handler (fn [req] (set-time-to-live! svc req (by-key svc req)))}}]]
     ["/{id}"
      ["" {:get {:handler (read-handler svc :id definition-dto)} :delete {:handler (delete-by-id svc)}}]
      ["/xml" (getter :id xml)]
      ["/diagram" {:get {:handler (fn [req] (diagram svc req))}}]
      ["/statistics" (getter :id statistics)]
      ["/static-called-process-definitions" {:get {:handler (static-called svc)}}]
      ["/startForm" (getter :id start-form)]
      ["/start" {:post {:handler (start-by-id svc prefix)}}]
      (restart/routes svc)
      ["/suspended" {:put {:handler (suspend-by-id svc)}}]
      ["/history-time-to-live" {:put {:handler (fn [req]
                                                 (set-time-to-live! svc req (by-id svc req no-definition)))}}]]]))
