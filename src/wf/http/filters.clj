;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.filters
  "/filter (Camunda 7.24): saved task queries, and the task lists they give. A filter's query is
   kept in Camunda's TaskQueryDto form (wf.http.taskquery/stored). Differences: expressions
   evaluate only the forms wf.http.taskquery lists, and a query that extends a filter's may use
   them too."
  (:require [charred.api :as json]
            [wf.authz.context :as authz]
            [wf.http.dto :as dto]
            [wf.http.taskquery :as taskquery]
            [wf.http.tasks :as tasks]
            [wf.id :as id]
            [wf.service.identity :as identity]))

(def ^:private sorts #{"filterId" "resourceType" "name" "owner"})

(defn- missing
  ([id] (missing id 0))
  ([id code]
   (dto/fail 404 "InvalidRequestException" (str "Filter with id '" id "' does not exist.") code)))

(defn- filter-uuid
  [req]
  (dto/path-uuid req :id))

(defn- dto-of
  [{:keys [id resource-type name owner query properties]}]
  {:id id :resourceType resource-type :name name :owner owner :query query
   :properties (or properties {})})

(defn- fetch-filter
  "The filter of the path, or a 404 with `code`."
  ([svc req] (fetch-filter svc req 0))
  ([{:keys [identity]} req code]
   (or (identity/get-filter identity (filter-uuid req)) (missing (dto/path req :id) code))))

;;; Task lists

(defn- principal
  [req]
  (:wf/principal req))

(defn- task-spec
  "Task query spec of the filter, extended by the request's body for a POST."
  [filter-dto req]
  (let [q (cond-> (taskquery/from-json (:query filter-dto))
            (= :post (:request-method req))
            (taskquery/merge-queries (try (taskquery/from-json (dto/body req))
                                          (catch clojure.lang.ExceptionInfo e
                                            (if (:wf.http.dto/status (ex-data e))
                                              (dto/bad-request "Invalid query for resource type 'Task'")
                                              (throw e))))))]
    (authz/scoped (assoc (taskquery/->spec q {:expressions? true :principal (principal req)})
                         :entity :task))))

(defn- item-count
  [svc filter-dto req]
  (:count (dto/count-spec svc (task-spec filter-dto req))))

(defn- single-result
  [svc filter-dto req]
  (let [rows (dto/fetch svc (assoc (task-spec filter-dto req) :first-result 0 :max-results 2))]
    (case (count rows)
      0 dto/no-content
      1 (dto/ok (first (tasks/dtos svc rows)))
      (dto/fail 400 "InvalidRequestException" "Filter does not returns a valid single result" 0))))

;;; Creating and changing

(defn- check-content!
  [what {:keys [name query]}]
  (when (or (not (string? name)) (empty? name) (not (map? query)))
    (dto/fail 400 "InvalidRequestException" (str "Unable to " what " filter with invalid content") 0)))

(defn- normalized
  [body]
  (taskquery/stored (taskquery/from-json (:query body))))

(defn- create
  [{:keys [identity]}]
  (fn [req]
    (let [{:keys [resourceType name owner properties] :as body} (dto/body req)]
      (when-not (= "Task" resourceType)
        (dto/fail 400 "InvalidRequestException"
                  (str "Unable to create filter with invalid resource type '" (or resourceType "null") "'")))
      (when-not (contains? body :query)
        (dto/bad-request ""))
      (check-content! "create" body)
      ;; Camunda answers with the properties as given, null when absent
      (dto/ok (assoc (dto-of (identity/create-filter!
                              identity {:resource-type "Task" :name name :owner owner
                                        :query (normalized body) :properties properties}
                              {:actor (dto/actor req)}))
                     :properties properties)))))

(defn- update-filter
  [{:keys [identity] :as svc}]
  (fn [req]
    (let [old (fetch-filter svc req nil)
          {:keys [resourceType name owner properties] :as body} (dto/body req)]
      (check-content! "update" body)
      (when (and resourceType (not= resourceType (:resource-type old)))
        (dto/fail 400 "InvalidRequestException"
                  (str "Unable to update filter from resource type '" (:resource-type old)
                       "' to '" resourceType "'")))
      (identity/update-filter! identity (filter-uuid req)
                               {:name name :owner owner :query (normalized body)
                                :properties (or properties {})}
                               {:actor (dto/actor req)})
      dto/no-content)))

;;; Reading

(defn- row-dto
  [{:keys [id resourceType name owner query properties]}]
  {:id id :resourceType resourceType :name name :owner owner
   :query (json/read-json query)
   :properties (if properties (json/read-json properties) {})})

(defn- with-count
  [svc req dtos]
  (if (dto/flag req "itemCount")
    (mapv #(assoc % :itemCount (item-count svc % req)) dtos)
    dtos))

(defn- list-handler
  [svc]
  (fn [req]
    (dto/ok (with-count svc req (mapv row-dto (dto/list-rows svc :filter sorts req))))))

(defn- get-handler
  [svc]
  (fn [req]
    (let [f (dto-of (fetch-filter svc req nil))]
      (dto/ok (cond-> f (dto/flag req "itemCount") (assoc :itemCount (item-count svc f req)))))))

(defn- links
  [req prefix path entries]
  (dto/ok {:links (vec (for [[method suffix rel allowed?] entries :when (not (false? allowed?))]
                         {:method method :href (str (dto/base-url req prefix) path suffix)
                          :rel rel}))}))

(defn routes
  "Route data for /filter below `prefix`; `svc` is the runtime service with :identity."
  [svc prefix]
  (let [with-filter (fn [f] (fn [req] (f (dto-of (fetch-filter svc req)) req)))
        both (fn [h] {:get {:handler h} :post {:handler h}})]
    ["/filter"
     ["" {:get {:handler (list-handler svc)}
          :options {:handler (fn [req]
                               (links req prefix "/filter"
                                      [["GET" "" "list"] ["GET" "/count" "count"]
                                       ["POST" "/create" "create" (authz/permitted? :filter/create {})]]))}}]
     ["/count" {:get {:handler (fn [req] (dto/ok (dto/count-rows svc :filter sorts req)))}}]
     ["/create" {:post {:handler (create svc)}}]
     ["/{id}"
      ["" {:get {:handler (get-handler svc)}
           :put {:handler (update-filter svc)}
           :delete {:handler (fn [req]
                               (fetch-filter svc req)
                               (identity/delete-filter! (:identity svc) (filter-uuid req)
                                                        {:actor (dto/actor req)})
                               dto/no-content)}
           :options {:handler
                     (fn [req]
                       (let [f (fetch-filter svc req nil)
                             ids {:filter-id (:id f)}
                             path (str "/filter/" (:id f))]
                         (links req prefix path
                                [["GET" "" "self"] ["GET" "/singleResult" "singleResult"]
                                 ["POST" "/singleResult" "singleResult"] ["GET" "/list" "list"]
                                 ["POST" "/list" "list"] ["GET" "/count" "count"]
                                 ["POST" "/count" "count"]
                                 ["DELETE" "" "delete" (authz/permitted? :filter/delete ids)]
                                 ["PUT" "" "update" (authz/permitted? :filter/update ids)]])))}}]
      ["/list" (both (with-filter (fn [f req] (dto/ok (tasks/task-list svc (task-spec f req) req)))))]
      ["/count" (both (with-filter (fn [f req] (dto/ok (dto/count-spec svc (task-spec f req))))))]
      ["/singleResult" (both (with-filter (fn [f req] (single-result svc f req))))]]]))
