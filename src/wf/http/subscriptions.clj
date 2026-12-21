;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.subscriptions
  "GET /event-subscription and /event-subscription/count (Camunda 7.24) over wf.query.
   Mounted under an engine prefix with `routes`, which needs a service map with :ds :kind.
   Query errors are Camunda's. createdAfter and createdBefore do not exist in 7.24 and are ignored,
   as it ignores them."
  (:require [clojure.string :as str]
            [ring.middleware.params :as params]
            [wf.authz.context :as authz]
            [wf.http.errors :as errors]
            [wf.query :as q]))

(def ^:private sorts #{"created" "tenantId"})
(def ^:private bool-params ["withoutTenantId" "includeEventSubscriptionsWithoutTenantId"])

(defn- fail
  ([message] (fail 400 "InvalidRequestException" message))
  ([status type message]
   (throw (ex-info message {::status status ::type type}))))

(defn- bad-value
  [k v & [why]]
  (fail (str "Cannot set query parameter '" k "' to value '" v "'" (when why (str ": " why)))))

(defn- wrap-errors
  [handler]
  (fn [req]
    (try
      (handler req)
      (catch clojure.lang.ExceptionInfo e
        (let [{::keys [status type] t :type} (ex-data e)]
          (cond status (errors/error-response status type (ex-message e) nil)
                (= :wf.query/invalid t) (errors/error-response 400 "InvalidRequestException" (ex-message e) nil)
                :else (throw e)))))))

(defn- paging
  [qp k]
  (when-let [v (get qp k)]
    ;; Camunda answers 404 for a number it cannot convert
    (or (when (re-matches #"-?\d{1,9}" v) (parse-long v))
        (fail 404 "QueryParamException" "HTTP 404 Not Found"))))

(defn- sorting
  [qp]
  (let [by (get qp "sortBy") order (get qp "sortOrder")]
    (when (and by (not (sorts by))) (bad-value "sortBy" by))
    (when (and order (not (#{"asc" "desc"} order))) (bad-value "sortOrder" order))
    (when (not= (some? by) (some? order))
      (fail "Only a single sorting parameter specified. sortBy and sortOrder required"))
    (when by [{:by by :order order}])))

(defn- filters
  [engine qp]
  (let [names (set (q/filter-names engine :event-subscription :compat))
        _ (doseq [k bool-params
                  :let [v (get qp k)]
                  :when (and v (not (#{"true" "false"} (str/lower-case v))))]
            (bad-value k v (str "Cannot convert value " v " to java type java.lang.Boolean")))
        f (into {} (filter (fn [[k v]] (and (names k) (string? v)))) qp)]
    (cond-> f
      (= "conditional" (get f "eventType")) (assoc "eventType" "condition")
      (= "condition" (get f "eventType")) (assoc "eventType" "")
      (= "compensate" (get f "eventType")) (assoc "eventType" "compensation")
      (= "compensation" (get f "eventType")) (assoc "eventType" "")
      ;; no subscription has a tenant, so this asks for all of them
      (= "true" (get qp "includeEventSubscriptionsWithoutTenantId")) (dissoc "tenantIdIn"))))

(defn- dto
  [r]
  (-> (select-keys r [:id :eventType :eventName :executionId :processInstanceId :activityId
                      :createdDate :tenantId])
      (update :eventType #(case % "condition" "conditional" "compensation" "compensate" %))))

(defn- ok
  [body]
  {:status 200 :headers {"Cache-Control" "no-cache"} :body body})

(defn- list-handler
  [{:keys [ds engine]}]
  (fn [{qp :query-params}]
    (let [spec {:entity :event-subscription :filter (filters engine qp) :sort (sorting qp)}
          first-result (paging qp "firstResult")
          max-results (paging qp "maxResults")]
      (ok (if (and max-results (neg? max-results))
            []
            (mapv dto (:items (q/fetch! ds engine
                                        (authz/scoped
                                         (assoc spec
                                                :first-result (some-> first-result (max 0))
                                                :max-results max-results))))))))))

(defn- count-handler
  [{:keys [ds engine]}]
  (fn [{qp :query-params}]
    (sorting qp)
    (ok {:count (q/count! ds engine (authz/scoped {:entity :event-subscription
                                                   :filter (filters engine qp)}))})))

(defn routes
  "Reitit route data below `prefix`; `svc` needs :ds and :kind."
  [{:keys [ds kind]} prefix]
  (let [svc {:ds ds :engine (q/engine kind)}]
    [prefix {:middleware [wrap-errors params/wrap-params]}
     ["/event-subscription"
      ["" {:get {:handler (list-handler svc)}}]
      ["/count" {:get {:handler (count-handler svc)}}]]]))
