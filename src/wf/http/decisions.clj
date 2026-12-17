(ns wf.http.decisions
  "/decision-definition and /decision-requirements-definition (Camunda 7.24). Differences: a
  single engine without tenants; an unauthorized read by id is 403 where Camunda answers 500; a
  time to live set for an unknown id is 404 where Camunda answers 500; an evaluation failure
  carries our message."
  (:require [clojure.string :as str]
            [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.service.definition :as definition])
  (:import (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.time ZoneOffset)
           (java.time.format DateTimeFormatter)))

(def ^:private decision
  {:kind "decision" :entity :decision-definition :noun "decision definition"
   :subject "decisionDefinition" :id-filter "decisionDefinitionId"
   :missing {:status 404 :type "InvalidRequestException"}
   :no-diagram "NotFoundException"
   :sorts #{"category" "key" "id" "name" "version" "deploymentId" "deployTime" "versionTag"
            "tenantId"}})

(def ^:private requirements
  {:kind "requirements" :entity :decision-requirements-definition
   :noun "decision requirements definition" :subject "decisionRequirementsDefinition"
   :id-filter "decisionRequirementsDefinitionId"
   :missing {:status 400 :type "InvalidRequestException"}
   :no-diagram "NotValidException"
   :sorts #{"category" "key" "id" "name" "version" "deploymentId" "tenantId"}})

(defn- no-key [{:keys [noun]} key tenant]
  (dto/fail 404 "RestException"
            (str "No matching " noun " with key: " key
                 (if tenant (str " and tenant-id: " tenant) " and no tenant-id"))))

(defn- unknown [{:keys [noun subject]} text]
  (str "no deployed " noun " found with id '" text "': " subject " is null"))

(defn- find-row
  "The definition of the {key} or {id} path parameter; `missing` is called with an unknown id."
  ([svc type req]
   (find-row svc type req (fn [text]
                            (let [{:keys [status] t :type} (:missing type)]
                              (dto/fail status t (unknown type text) 0)))))
  ([{:keys [definitions]} {:keys [kind] :as type} req missing]
   (if-let [k (dto/path req :key)]
     (or (definition/latest-of definitions kind k) (no-key type k nil))
     (let [text (dto/path req :id)]
       (or (definition/get-of definitions kind text) (missing text))))))

;;; Reads

(defn- definition-text [k v u]
  (when u (id/definition-text k v (id/text->uuid u))))

(defn- ttl-days [s]
  (some-> s (->> (re-matches #"P?(\d+)D?")) second parse-long))

(defn- ->dto [{:keys [kind]} r]
  (cond-> {:id (definition-text (:key r) (:version r) (:id r))
           :key (:key r) :category (:category r) :name (:name r) :version (:version r)
           :resource (:resource r) :deploymentId (:deploymentId r) :tenantId nil}
    (= "decision" kind)
    (assoc :decisionRequirementsDefinitionId
           (definition-text (:decisionRequirementsDefinitionKey r) (:requirementsVersion r)
             (:decisionRequirementsDefinitionId r))
           :decisionRequirementsDefinitionKey (:decisionRequirementsDefinitionKey r)
           :historyTimeToLive (ttl-days (:historyTimeToLive r))
           :versionTag (:versionTag r))))

(def ^:private id-filters
  ["decisionDefinitionId" "decisionDefinitionIdIn" "decisionRequirementsDefinitionId"
   "decisionRequirementsDefinitionIdIn"])

(defn- with-ids
  "Id filters take `key:version:uuid` text; queries compare uuids."
  [req]
  (let [uuids (fn [v] (str/join "," (map #(str (:id (id/parse-definition %))) (str/split v #","))))]
    (reduce (fn [req k]
              (cond-> req
                (string? (dto/query req k)) (update-in [:query-params k] uuids)))
            req
            id-filters)))

(defn- list-handler [svc {:keys [entity sorts] :as type}]
  (fn [req] (dto/ok (mapv #(->dto type %) (dto/list-rows svc entity sorts (with-ids req))))))

(defn- count-handler [svc {:keys [entity sorts]}]
  (fn [req] (dto/ok (dto/count-rows svc entity sorts (with-ids req)))))

(defn- read-handler [svc {:keys [entity id-filter] :as type}]
  (fn [req]
    (let [d (find-row svc type req)]
      (dto/ok (->dto type (first (dto/fetch svc {:entity entity
                                                 :filter {id-filter (:definition-id d)}})))))))

(defn- xml-handler [{:keys [definitions] :as svc} type]
  (fn [req]
    (let [d (find-row svc type req)]
      (dto/ok {:id (:text d)
               :dmnXml (String. ^bytes (definition/xml definitions d) StandardCharsets/UTF_8)}))))

(defn- diagram-handler [{:keys [definitions] :as svc} type]
  (fn [req]
    (let [d (find-row svc type req (fn [text]
                                     (dto/fail 400 (:no-diagram type) (unknown type text) 0)))]
      (if-let [{:keys [name media-type content]} (definition/diagram definitions d)]
        {:status 200
         :headers {"Content-Type" (or media-type "application/octet-stream")
                   "Content-Disposition" (str "attachment; filename=\"" name "\"")}
         :body (ByteArrayInputStream. ^bytes content)}
        dto/no-content))))

;;; Evaluation

(def ^:private local-date-time (DateTimeFormatter/ofPattern "uuuu-MM-dd'T'HH:mm:ss"))

(defn- output-value
  "An output without a typeRef has no type, as in Camunda, and a date is then a local date-time."
  [{:keys [type value] :as t}]
  (if (:untyped (meta t))
    {:type nil :valueInfo nil
     :value (if (= :date type)
              (.format ^DateTimeFormatter local-date-time (.atOffset ^java.time.Instant value ZoneOffset/UTC))
              value)}
    (vars/encode-value t)))

(defn- evaluate-handler [{:keys [definitions] :as svc}]
  (fn [req]
    (let [d (find-row svc decision req
                      (fn [text]
                        (dto/fail 404 "InvalidRequestException"
                                  (str "Cannot evaluate decision " text ": " (unknown decision text)) 0)))
          variables (vars/decode (:variables (dto/body req)))]
      (try
        (let [{:keys [result]} (definition/evaluate!
                                definitions d (update-vals variables vars/plain) {:actor (dto/actor req)})]
          (dto/ok (mapv (fn [row]
                          (into {} (map (fn [[n t]] [(str (or n "null")) (output-value t)])) row))
                        result)))
        (catch clojure.lang.ExceptionInfo e
          (if (= :dmn/error (:type (ex-data e)))
            (dto/fail 500 "RestException"
                      (str "Cannot evaluate decision " (:text d) ": " (ex-message e)) 0)
            (throw e)))))))

(defn- time-to-live-handler [{:keys [definitions] :as svc}]
  (fn [req]
    (let [d (find-row svc decision req)
          v (:historyTimeToLive (dto/body req))
          days (cond (nil? v) nil
                     (int? v) v
                     (string? v) (parse-long v))]
      (cond
        (and (some? v) (nil? days))
        (dto/bad-request (str "Cannot set historyTimeToLive to value '" v "'"))
        (nil? days)
        (dto/fail 400 "NotAllowedException" "Null historyTimeToLive values are not allowed" 0)
        (neg? days)
        (dto/fail 400 "BadUserRequestException"
                  "historyTimeToLive is not greater than or equal to 0" 0)
        :else (do (definition/set-time-to-live! definitions d days {:actor (dto/actor req)})
                  dto/no-content)))))

;;; Routes

(defn- resource-routes [svc type path actions]
  (let [missing (fn [req] (no-key type (dto/path req :key) (dto/path req :tenant)))
        getter (fn [handler] {:get {:handler handler}})
        item (fn [root]
               (into [root
                      ["" (getter (read-handler svc type))]
                      ["/xml" (getter (xml-handler svc type))]
                      ["/diagram" (getter (diagram-handler svc type))]]
                     (for [[suffix method handler] actions] [suffix {method {:handler handler}}])))]
    [path
     ["" (getter (list-handler svc type))]
     ["/count" (getter (count-handler svc type))]
     (into ["/key/{key}/tenant-id/{tenant}"
            ["" (getter missing)]
            ["/xml" (getter missing)]
            ["/diagram" (getter missing)]]
           (for [[suffix method _] actions] [suffix {method {:handler dto/refuse-tenant}}]))
     (item "/key/{key}")
     (item "/{id}")]))

(defn routes
  "Route data for /decision-definition; `svc` is from wf.http.runtime."
  [svc]
  (resource-routes svc decision "/decision-definition"
                   [["/evaluate" :post (evaluate-handler svc)]
                    ["/history-time-to-live" :put (time-to-live-handler svc)]]))

(defn requirements-routes
  "Route data for /decision-requirements-definition."
  [svc]
  (resource-routes svc requirements "/decision-requirements-definition" []))
