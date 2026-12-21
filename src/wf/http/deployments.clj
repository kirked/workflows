;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.deployments
  "Camunda 7.24 deployment endpoints over wf.service.deploy and wf.query (DESIGN 8.1):
     POST   /deployment/create          multipart upload
     GET    /deployment, /deployment/count, /deployment/{id}
     GET    /deployment/{id}/resources, .../{rid}, .../{rid}/data
     DELETE /deployment/{id}?cascade=
   `routes` returns reitit data to mount under an engine prefix. Needs the router option
   {:conflicts nil} since /deployment/count and /deployment/create sit beside /deployment/{id}.
   Differences from Camunda: tenant-id is refused (400); an unknown resource id on /data is 404
   where Camunda answers 500; a bad activation time is 400 where Camunda answers 500; DMN errors
   are 400 ParseException where Camunda answers 500 ProcessEngineException."
  (:require [clojure.string :as str]
            [ring.middleware.multipart-params :as multipart]
            [ring.middleware.multipart-params.byte-array :as byte-array-store]
            [ring.middleware.params :as params]
            [wf.authz.context :as authz]
            [wf.http.download :as download]
            [wf.http.errors :as errors]
            [wf.http.system :as system]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.coerce :as coerce]
            [wf.query.error :as qerr]
            [wf.service.deploy :as deploy])
  (:import (java.time Instant OffsetDateTime)
           (java.time.format DateTimeFormatter DateTimeParseException)))

;;; Errors

(defn- bad-request
  [msg]
  (errors/error-response 400 "InvalidRequestException" msg nil))
(defn- not-found
  [msg]
  (errors/error-response 404 "InvalidRequestException" msg nil))

(defn- finding->json
  [{:keys [message loc id]}]
  {"message" message "line" (first loc) "column" (second loc)
   "mainElementId" id "еlementIds" (if id [id] [])})

(declare parse-failure)

(defn- malformed
  [{:keys [resources kinds]}]
  (first (for [[n r] resources, e (:errors r)
               :when (and (= :bpmn (kinds n)) (= :wf.xml/malformed (:reason e)))]
           [n (second (re-find #"Message: ([^\n]*)" (str (:message e))))])))

(defn- parse-error
  [{:keys [resources kinds] :as d}]
  (if-let [[n sax] (malformed d)]
    (errors/error-response 500 "ProcessEngineException"
                           (str "ENGINE-09003 Could not parse '" n "'. " sax) 0)
    (parse-failure d)))

(defn- parse-failure
  [{:keys [resources kinds]}]
  (let [failing (filter (fn [[_ r]] (seq (:errors r))) resources)
        line (fn [res {:keys [message loc]}]
               (str "\n* " message " | resource " res
                    (when (first loc) (str " | line " (first loc) " | column " (second loc)))))
        dmn (some (fn [[n _]] (when (= :dmn (kinds n)) n)) failing)
        msg (if dmn
              (str "ENGINE-22004 Unable to transform DMN resource '" dmn "'.")
              (str "ENGINE-09005 Could not parse BPMN process. Errors: "
                   (apply str (for [[n r] failing, e (:errors r)] (line n e)))))]
    (assoc-in (errors/error-response 400 "ParseException" msg 0)
              [:body :details]
              (into {} (for [[n r] resources :when (or (seq (:errors r)) (seq (:warnings r)))]
                         [n {"errors" (mapv finding->json (:errors r))
                             "warnings" (mapv finding->json (:warnings r))}])))))

(defn- wrap-errors
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (case (:type d)
            :deploy/invalid (parse-error d)
            :deploy/bad-request (bad-request (ex-message e))
            :deploy/duplicate-start (errors/error-response 500 "ProcessEngineException" (ex-message e) 0)
            :deploy/not-found (not-found (str "Deployment with id '" (some-> (:deployment-id d) id/uuid->text)
                                              "' do not exist"))
            :deploy/has-instances
            (errors/error-response
             500 "ProcessEngineException"
             (str "ENGINE-03076 Deletion of process definition without cascading failed. "
                  "Process definition with id: " (:definition-id d)
                  " can't be deleted, because there are " (:count d) " dependent process instances.")
             0)
            :wf.query/invalid (bad-request (ex-message e))
            (throw e)))))))

;;; DTOs

(defn- ttl-days
  [s]
  (when s
    (or (some-> (re-matches #"\d+" s) parse-long)
        (some-> (re-matches #"P(\d+)D" s) second parse-long))))

(defn- def-id
  [d]
  (id/definition-text (:model-key d) (:version d) (:definition-id d)))

(defn- process-dto
  [d]
  {:id (def-id d) :key (:model-key d) :category (:category d) :description nil :name (:name d)
   :version (:version d) :resource (:resource d) :deploymentId (id/uuid->text (:deployment-id d))
   :diagram nil :suspended (:suspended d) :tenantId nil :versionTag (:version-tag d)
   :historyTimeToLive (ttl-days (:time-to-live d)) :startableInTasklist (:startable d)})

(defn- decision-dto
  [by-id d]
  (let [drd (some-> (:parent-id d) by-id)]
    {:id (def-id d) :key (:model-key d) :category (:category d) :name (:name d)
     :version (:version d) :resource (:resource d) :deploymentId (id/uuid->text (:deployment-id d))
     :tenantId nil
     :decisionRequirementsDefinitionId (some-> drd def-id)
     :decisionRequirementsDefinitionKey (:model-key drd)
     :historyTimeToLive (ttl-days (:time-to-live d)) :versionTag (:version-tag d)}))

(defn- drd-dto
  [d]
  {:id (def-id d) :key (:model-key d) :category (:category d) :name (:name d)
   :version (:version d) :resource (:resource d) :deploymentId (id/uuid->text (:deployment-id d))
   :tenantId nil})

(defn- by-kind
  [defs kind f]
  (when-let [ds (seq (filter #(= (name kind) (:kind %)) defs))]
    (into {} (map (fn [d] [(def-id d) (f d)])) ds)))

(defn- deployment-dto
  [{:keys [deployment-id name source created-at tenant-id]} links]
  {:links links :id (id/uuid->text deployment-id) :name name :source source
   :deploymentTime (coerce/format-date created-at) :tenantId tenant-id})

(defn- base-url
  [req prefix]
  (str (some-> (:scheme req) clojure.core/name) "://"
       (or (get-in req [:headers "host"]) (str (:server-name req) ":" (:server-port req)))
       prefix))

(defn- create-dto
  [req prefix {:keys [deployment definitions]}]
  (let [defs (remove :hidden definitions)
        by-id (into {} (map (juxt :definition-id identity)) defs)]
    (merge (deployment-dto deployment
                           [{:method "GET"
                             :href (str (base-url req prefix) "/deployment/" (id/uuid->text (:deployment-id deployment)))
                             :rel "self"}])
           {:deployedProcessDefinitions (by-kind defs :process process-dto)
            :deployedCaseDefinitions nil
            :deployedDecisionDefinitions (by-kind defs :decision #(decision-dto by-id %))
            :deployedDecisionRequirementsDefinitions (by-kind defs :requirements drd-dto)})))

(defn- resource-dto
  [deployment-id {:keys [file-id name]}]
  {:id (id/uuid->text file-id) :name name :deploymentId (id/uuid->text deployment-id)})

;;; Create

(defn- flag
  [v]
  (= "true" (some-> v str str/lower-case)))

(defn- field
  [params k]
  (let [v (get params k)] (when (string? v) v)))

(defn- upload?
  [v]
  (and (map? v) (not (str/blank? (:filename v)))))

(defn resources-of
  "The uploaded files of multipart params."
  [params]
  (->> (vals params)
       (mapcat #(if (sequential? %) % [%]))
       (filter upload?)
       (map (fn [{:keys [filename content-type bytes]}]
              {:name filename :bytes bytes :media-type content-type}))
       (sort-by :name)))

(defn parse-activation
  [s]
  (when-not (str/blank? s)
    (try (.toInstant (OffsetDateTime/parse s (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSSZ")))
         (catch DateTimeParseException _
           (try (Instant/parse s)
                (catch DateTimeParseException _
                  (throw (ex-info (str "Invalid format for deployment-activation-time: " s)
                                          {:type :deploy/bad-request}))))))))

(defn- create-handler
  [svc prefix]
  (fn [req]
    (let [p (:multipart-params req)
          tenant (field p "tenant-id")]
      (if-not (str/blank? tenant)
        (bad-request "Tenants are not supported: tenant-id")
        (let [result (deploy/deploy!
                      svc
                      {:name (field p "deployment-name")
                       :source (field p "deployment-source")
                       :enable-duplicate-filtering (flag (field p "enable-duplicate-filtering"))
                       :deploy-changed-only (flag (field p "deploy-changed-only"))
                       :activation-time (parse-activation (field p "deployment-activation-time"))
                       :actor (get-in req [:wf/principal :user-id])
                       :resources (resources-of p)})]
          {:status 200 :body (create-dto req prefix result)})))))

;;; Read

(defn- query-spec
  [engine qp]
  (let [names (set (q/filter-names engine :deployment :compat))
        num (fn [k]
              (when-let [v (get qp k)]
                (or (when (re-matches #"\d+" v) (parse-long v))
                    (throw (ex-info (str "Cannot set query parameter '" k "' to value '" v "'")
                                    {:type :wf.query/invalid})))))]
    (authz/scoped
     {:entity :deployment :style :compat
      :filter (into {} (filter (fn [[k _]] (names k))) qp)
     :sort-by (get qp "sortBy") :sort-order (get qp "sortOrder")
     :first-result (num "firstResult") :max-results (num "maxResults")})))

(defn- list-handler
  [{:keys [ds engine]}]
  (fn [req]
    (let [spec (query-spec engine (:query-params req))]
      {:status 200 :headers {"Cache-Control" "no-cache"}
       :body (mapv #(assoc % :links []) (:items (q/fetch! ds engine spec)))})))

(defn- count-handler
  [{:keys [ds engine]}]
  (fn [req]
    (let [spec (dissoc (query-spec engine (:query-params req)) :sort-by :sort-order :first-result :max-results)]
      {:status 200 :headers {"Cache-Control" "no-cache"}
       :body {:count (q/count! ds engine spec)}})))

(defn- deployment-id
  [req]
  (id/text->uuid (get-in req [:path-params :id])))

(defn- with-deployment
  [svc req f]
  (let [id-text (get-in req [:path-params :id])]
    (if-let [d (deploy/get-deployment svc (deployment-id req))]
      (f d)
      (not-found (str "Deployment with id '" id-text "' does not exist")))))

(defn- get-handler
  [svc]
  (fn [req]
    (with-deployment svc req
      (fn [d] {:status 200 :headers {"Cache-Control" "no-cache"} :body (deployment-dto d [])}))))

(defn- resources-handler
  [svc]
  (fn [req]
    (let [id-text (get-in req [:path-params :id])]
      (if-let [rs (deploy/resources svc (deployment-id req))]
        {:status 200 :headers {"Cache-Control" "no-cache"}
         :body (mapv #(resource-dto (deployment-id req) %) rs)}
        (not-found (str "Deployment resources for deployment id '" id-text "' do not exist."))))))

(def ^:private media-types
  {"bpmn" "application/xml" "dmn" "application/xml" "cmmn" "application/xml" "xml" "application/xml"
   "json" "application/json" "txt" "text/plain" "html" "text/html" "png" "image/png"
   "svg" "image/svg+xml" "jpg" "image/jpeg" "jpeg" "image/jpeg" "gif" "image/gif"})

(defn- media-type
  [name]
  (get media-types (some-> (re-find #"\.([A-Za-z0-9]+)$" name) second str/lower-case)
       "application/octet-stream"))

(defn- resource-handler
  [svc data?]
  (fn [req]
    (let [{:keys [id rid]} (:path-params req)
          dep (deployment-id req)
          r (when (deploy/get-deployment svc dep)
              (deploy/resource svc dep (id/text->uuid rid)))]
      (cond
        (nil? r) (not-found (str "Deployment resource with resource id '" rid "' for deployment id '"
                                 id "' does not exist."))
        data? (let [n (:name r)]
                (-> (download/response {:mime (media-type n) :filename n} (:content r))
                    (assoc-in [:headers "Cache-Control"] "no-cache")))
        :else {:status 200 :headers {"Cache-Control" "no-cache"} :body (resource-dto dep r)}))))

;;; Redeploy

(defn- missing-resources
  [dep-text what wanted]
  (errors/error-response
   404 "InvalidRequestException"
   (str "Cannot redeploy deployment '" dep-text "': The deployment with id '" dep-text
        "' does not contain the following resources with " what ": " (str/join ", " wanted))
   0))

(defn- redeploy-handler
  [svc prefix]
  (fn [req]
    (with-deployment
      svc req
      (fn [d]
        (let [dep (:deployment-id d)
              dep-text (get-in req [:path-params :id])
              {:keys [resourceIds resourceNames source]} (or (:body-params req) {})
              all (deploy/resources svc dep)
              by-id (into {} (map (juxt #(id/uuid->text (:file-id %)) identity)) all)
              by-name (into {} (map (juxt :name identity)) all)
              unknown-ids (remove by-id resourceIds)
              unknown-names (remove by-name resourceNames)]
          (authz/check! :deployment/read {:deployment-id (id/uuid->text dep)})
          (cond
            (seq unknown-ids) (missing-resources dep-text "id" unknown-ids)
            (seq unknown-names) (missing-resources dep-text "name" unknown-names)
            :else
            (let [chosen (if (or (seq resourceIds) (seq resourceNames))
                           (distinct (concat (map by-id resourceIds) (map by-name resourceNames)))
                           all)
                  result (deploy/deploy!
                          svc
                          {:name (:name d)
                           :source source
                           :actor (get-in req [:wf/principal :user-id])
                           :resources (mapv (fn [r]
                                              {:name (:name r)
                                               :bytes (:content (deploy/resource svc dep (:file-id r)))
                                               :media-type (:media-type r)})
                                            chosen)})]
              {:status 200 :body (create-dto req prefix result)})))))))

;;; Delete

(defn- delete-handler
  [svc]
  (fn [req]
    (let [id-text (get-in req [:path-params :id])]
      (if-not (deploy/get-deployment svc (deployment-id req))
        (not-found (str "Deployment with id '" id-text "' do not exist"))
        (do (deploy/delete! svc (deployment-id req)
                            {:cascade? (flag (get-in req [:query-params "cascade"]))
                             :actor (get-in req [:wf/principal :user-id])})
            {:status 204})))))

;;; Routes

(defn routes
  "Reitit route data for the deployment resources below `prefix`; `svc` is a wf.service.deploy
   service."
  [svc prefix]
  (let [svc (cond-> svc (not (:engine svc)) (assoc :engine (q/engine (:kind svc))))
        mw [wrap-errors params/wrap-params]]
    [prefix {:middleware mw}
     ["/deployment"
      ["" {:get {:handler (list-handler svc)}}]
      ["/count" {:get {:handler (count-handler svc)}}]
      ["/registered" {:get {:handler (system/registered svc)}}]
      ["/create" {:post {:middleware [#(multipart/wrap-multipart-params % {:store (byte-array-store/byte-array-store)})]
                         :handler (create-handler svc prefix)}}]
      ["/{id}" {:get {:handler (get-handler svc)}
               :delete {:handler (delete-handler svc)}}]
      ["/{id}/redeploy" {:post {:handler (redeploy-handler svc prefix)}}]
      ["/{id}/resources" {:get {:handler (resources-handler svc)}}]
      ["/{id}/resources/{rid}" {:get {:handler (resource-handler svc false)}}]
      ["/{id}/resources/{rid}/data" {:get {:handler (resource-handler svc true)}}]]]))
