(ns wf.http.native
  "The native API (DESIGN 8.4): commands, lists and reads from the wf.query registry, deployments,
  files, a run's events and the schema document. POST /api/jobs/claim arrives with phase 5."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [ring.middleware.multipart-params :as multipart]
            [ring.middleware.multipart-params.byte-array :as byte-array-store]
            [ring.middleware.params :as params]
            [wf.authz.context :as authz]
            [wf.codec :as codec]
            [wf.http.commands :as commands]
            [wf.http.deployments :as deployments]
            [wf.http.format :as fmt]
            [wf.http.openapi :as openapi]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.build :as build]
            [wf.service.correlate :as correlate]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.service.instance :as instance]
            [wf.store.events :as events])
  (:import (java.io ByteArrayInputStream)
           (java.net URLEncoder)
           (java.util UUID)))

(def resources
  "Path segment to query entity and id column. Later phases add theirs."
  (array-map
   "deployments" {:entity :deployment :id "deployment-id"}
   "definitions" {:entity :definition :id "definition-id"}
   "runs" {:entity :process-instance :id "run-id"}
   "steps" {:entity :execution :id "step-id"}
   "variables" {:entity :variable-instance :id "variable-id"}
   "tasks" {:entity :task :id "task-id"}
   "incidents" {:entity :incident :id "incident-id"}
   "notes" {:entity :note :id "note-id"}
   "decisions" {:entity :decision :id "decision-id"}
   "jobs" {:entity :job :id "job-id"}
   "users" {:entity :user :id "user-id" :text? true}
   "groups" {:entity :group :id "group-id" :text? true}
   "access-rules" {:entity :access-rule :id "access-rule-id"}))

;;; Errors

(def ^:private errors
  {:command/not-found [404 :run/not-found]
   :command/run-ended [409 :run/ended]
   :command/run-exists [409 :run/exists]
   :instance/definition-suspended [409 :definition/suspended]
   :definition/not-found [404 :definition/not-found]
   :definition/has-instances [409 :definition/has-instances]
   :deploy/not-found [404 :deployment/not-found]
   :deploy/has-instances [409 :deployment/has-instances]
   :deploy/duplicate-start [409 :deployment/duplicate-start]
   :deploy/invalid [400 :deployment/invalid]
   :deploy/bad-request [400 :deployment/bad-request]
   :correlate/mismatch [409 :message/mismatch]
   :correlate/invalid [400 :message/invalid]
   :signal/not-found [404 :step/not-found]
   :signal/not-subscribed [409 :signal/not-subscribed]
   :condition/no-start [409 :condition/no-start]
   :condition/not-found [404 :definition/not-found]
   :condition/failed [500 :condition/failed]
   :authz/denied [403 :authorization/denied]
   :identity/bad-request [400 :identity/bad-request]
   :identity/not-found [404 :identity/not-found]
   :identity/exists [409 :identity/exists]})

(defn- error-of [^clojure.lang.ExceptionInfo e]
  (let [{t :type :as d} (ex-data e)]
    (cond
      (= :api/error t) [(:status d) (:error d) (:explain d)]
      (= :wf.query/invalid t) [400 :query/invalid nil]
      (errors t) (conj (errors t) (:resources d))
      (= "engine" (some-> t namespace)) [(if (= :engine/suspended t) 409 400)
                                         (if (= :engine/suspended t) :run/suspended t)
                                         nil])))

(defn- wrap-errors [handler]
  (fn [req]
    (try
      (when-not (fmt/response-format req)
        (fmt/fail 406 :request/not-acceptable "Accept must allow application/edn or application/json"))
      (handler req)
      (catch Throwable t
        (if-let [[status error explain] (when (instance? clojure.lang.ExceptionInfo t) (error-of t))]
          (fmt/response req status (cond-> {:error error :message (ex-message t)}
                                     explain (assoc :explain explain)))
          (do (mu/log ::unhandled-error :exception t)
              (fmt/response req 500 {:error :server/error :message "Internal error"})))))))

;;; Rows

(defn- variable [{:keys [type] :as r}]
  (let [t (instance/row->value r)]
    (-> (dissoc r :text-value :num-value :meta)
        (merge (dissoc t :type :raw :ref))
        (assoc :type (keyword type))
        (cond->
         (= :json (:type t)) (assoc :value (json/read-json (:raw t)))
         (= :object (:type t)) (assoc :value (:raw t))))))

(defn- present [entity rows]
  (if (= :variable-instance entity) (mapv variable rows) (vec rows)))

(defn- param [req k] (get (:query-params req) k))

(defn- resource! [req]
  (let [n (get-in req [:path-params :resource])]
    (or (resources n)
        (fmt/fail 404 :resource/not-found (str "No such resource: " n)))))

(defn- rule-permissions [{:keys [identity]} entity rows]
  (if (= :access-rule entity)
    (mapv #(assoc % :permissions (:permissions (identity/get-rule identity (:access-rule-id %)))) rows)
    rows))

(defn- list-rows [{:keys [ds engine] :as svc} {:keys [entity]} req]
  (let [qp (:query-params req)
        open (case (get qp "open")
               nil :any
               "true" true
               "false" false
               (fmt/fail 400 :query/invalid "open must be true or false"))
        r (q/fetch! ds engine (authz/scoped {:entity entity :style :native :open open
                                             :filter (dissoc qp "open" "limit" "after")
                                             :limit (get qp "limit") :after (get qp "after")}))]
    (cond-> {:items (rule-permissions svc entity (present entity (:items r)))}
      (:next r) (assoc :next (:next r)))))

(defn- uuid! [req what]
  (let [s (get-in req [:path-params :id])]
    (or (parse-uuid s) (fmt/fail 404 what (str "No such id: " s)))))

(defn- row [{:keys [ds engine]} {:keys [entity] k :id} u]
  (first (present entity (:items (q/fetch! ds engine (authz/scoped {:entity entity :style :native :open :any
                                                                    :filter {k u} :limit 1}))))))

(defn- all-open [{:keys [ds engine]} entity run-id]
  (:items (q/fetch! ds engine (authz/scoped {:entity entity :style :native :open true
                                             :filter {"run-id" run-id} :limit build/max-limit}))))

(defn- scopes [{:keys [ds]} run-id]
  (let [r (jdbc/execute-one! ds ["SELECT CAST(state AS VARCHAR) AS state FROM wf.runs WHERE run_id = ? AND open"
                                 run-id]
                             {:builder-fn rs/as-unqualified-lower-maps})
        state (some-> (:state r) (codec/decode-state :json))]
    (vec (for [[sid s] (sort-by (comp str key) (:scopes state))]
           {:scope-id sid :parent-id (:parent s) :process-step-id (:process-step s)}))))

(defn- run-detail [svc run]
  (let [u (:run-id run)
        jobs (q/fetch! (:ds svc) (:engine svc)
                       (authz/scoped {:entity :job :style :native :filter {"run-id" u}
                                      :limit build/max-limit}))]
    (assoc run
           :scopes (scopes svc u)
           :steps (all-open svc :execution u)
           :tasks (all-open svc :task u)
           :jobs (:items jobs)
           :incidents (all-open svc :incident u))))

(defn- read-one [svc resource req]
  (let [u (if (:text? resource)
            (get-in req [:path-params :id])
            (uuid! req :resource/not-found))
        r (or (row svc resource u)
              (fmt/fail 404 :resource/not-found (str "Not found: " u)))]
    (case (:entity resource)
      :process-instance (run-detail svc r)
      :deployment (assoc r :resources (deploy/resources (:deploy svc) u))
      (first (rule-permissions svc (:entity resource) [r])))))

;;; Events

(defn- run-events [{:keys [ds command]} req]
  (let [u (uuid! req :run/not-found)
        st (:store command)
        {:keys [period]} (or (events/find-run st ds u)
                             (fmt/fail 404 :run/not-found (str "No such run: " u)))
        number (fn [k default]
                 (if-let [s (param req k)]
                   (or (when (re-matches #"\d{1,9}" s) (parse-long s))
                       (fmt/fail 400 :query/invalid (str k " must be a number")))
                   default))
        after (number "after" 0)
        limit (number "limit" build/default-limit)
        _ (when-not (<= 1 limit build/max-limit)
            (fmt/fail 400 :query/invalid (str "limit must be 1 to " build/max-limit)))
        all (events/stream-events st ds period u)
        deleted (into #{} (comp (filter #(= :history/deleted (:type %)))
                                (mapcat #(get-in % [:data :seqs])))
                      all)
        page (into [] (comp (filter #(< after (:seq %))) (take (inc limit))) all)
        shown (vec (take limit page))]
    (cond-> {:items (mapv (fn [e]
                            (cond-> (select-keys e [:seq :type :version :at :recorded-at :actor
                                                    :op-id :subject-id :data])
                              (deleted (:seq e)) (dissoc :data)))
                          shown)}
      (> (count page) limit) (assoc :next (str (:seq (peek shown)))))))

;;; Deployments and files

(defn- deploy! [svc req]
  (let [p (:multipart-params req)
        field (fn [k] (let [v (get p k)] (when (and (string? v) (not (str/blank? v))) v)))
        flag #(= "true" (some-> (field %) str/lower-case))
        r (deploy/deploy! (:deploy svc)
                          {:name (field "name")
                           :source (field "source")
                           :actor (get-in req [:wf/principal :user-id])
                           :enable-duplicate-filtering (flag "enable-duplicate-filtering")
                           :deploy-changed-only (flag "deploy-changed-only")
                           :activation-time (deployments/parse-activation (field "activation-time"))
                           :resources (deployments/resources-of p)})]
    (cond-> {:deployment (:deployment r) :definitions (:definitions r) :duplicate? (:duplicate? r)}
      (:op-id r) (assoc :op-id (:op-id r)))))

(defn- file [svc req]
  (let [u (uuid! req :file/not-found)
        f (or (instance/file (:instances svc) u)
              (fmt/fail 404 :file/not-found (str "No such file: " u)))]
    {:status 200
     ;; uploaded content must never render in the browser
     :headers {"Content-Type" (or (:media-type f) "application/octet-stream")
               "X-Content-Type-Options" "nosniff"
               "Content-Disposition" (str "attachment; filename*=UTF-8''"
                                          (str/replace (URLEncoder/encode (str (or (:name f) (id/uuid->text u))) "UTF-8")
                                                       "+" "%20"))}
     :body (ByteArrayInputStream. ^bytes (:content f))}))

;;; Routes

(defn routes
  "Reitit route data below /api; `svc` is a wf.service.deploy service with a :command."
  [{:keys [kind] :as deploy-svc} identity-svc]
  (let [cfg (select-keys deploy-svc [:ds :kind :command])
        svc (assoc cfg
                   :engine (q/engine kind)
                   :deploy deploy-svc
                   :definitions (definition/service cfg)
                   :instances (instance/service cfg)
                   :correlate (correlate/service cfg)
                   :identity identity-svc)
        ok (fn [req body] (fmt/response req 200 body))
        document (delay (openapi/document (:engine svc) resources))
        multi #(multipart/wrap-multipart-params % {:store (byte-array-store/byte-array-store)})]
    ["/api" {:middleware [wrap-errors params/wrap-params]}
     ["/commands"
      {:post {:handler (fn [req]
                         (ok req (commands/execute! svc (commands/parse (fmt/read-body req))
                                                    (get-in req [:wf/principal :user-id]))))}}]
     ["/schema" {:get {:handler (fn [req] (ok req @document))}}]
     ["/files/{id}" {:get {:handler (fn [req] (file svc req))}}]
     ["/runs/{id}/events" {:get {:handler (fn [req] (ok req (run-events svc req)))}}]
     ["/deployments"
      {:get {:handler (fn [req] (ok req (list-rows svc (resources "deployments") req)))}
       :post {:middleware [multi]
              :handler (fn [req] (ok req (deploy! svc req)))}}]
     ["/{resource}" {:get {:handler (fn [req] (ok req (list-rows svc (resource! req) req)))}}]
     ["/{resource}/{id}" {:get {:handler (fn [req] (ok req (read-one svc (resource! req) req)))}}]]))
