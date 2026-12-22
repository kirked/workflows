;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.native
  "The native API (DESIGN 8.4): commands, lists and reads from the wf.query registry, deployments,
   files, a run's events, the schema document and claiming external tasks."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [malli.core :as m]
            [malli.error :as me]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [ring.middleware.multipart-params :as multipart]
            [ring.middleware.multipart-params.byte-array :as byte-array-store]
            [ring.middleware.params :as params]
            [wf.authz.context :as authz]
            [wf.codec :as codec]
            [wf.http.commands :as commands]
            [wf.http.deployments :as deployments]
            [wf.http.download :as download]
            [wf.http.format :as fmt]
            [wf.http.nativereports :as reports]
            [wf.http.openapi :as openapi]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.build :as build]
            [wf.service.cleanup :as cleanup]
            [wf.service.correlate :as correlate]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.service.external :as external]
            [wf.service.history :as history]
            [wf.service.identity :as identity]
            [wf.service.instance :as instance]
            [wf.service.job :as job]
            [wf.service.task :as task]
            [wf.store.events :as events]))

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
   "external-tasks" {:entity :external-task :id "job-id"}
   "subscriptions" {:entity :event-subscription :id "subscription-id"}
   "job-definitions" {:entity :job-definition :id "job-definition-id"}
   "batches" {:entity :batch :id "batch-id"}
   "users" {:entity :user :id "user-id" :text? true}
   "groups" {:entity :group :id "group-id" :text? true}
   "access-rules" {:entity :access-rule :id "access-rule-id"}))

;;; Errors

(def ^:private errors
  {:command/not-found [404 :run/not-found]
   :command/run-ended [409 :run/ended]
   :command/run-held [409 :run/held]
   :command/run-exists [409 :run/exists]
   :task/not-found [404 :task/not-found]
   :engine/task-claimed [409 :task/claimed]
   :task/persistence [409 :task/exists]
   :task/no-parent [400 :task/no-parent]
   :task/in-process [409 :task/in-process]
   :task/propagation [409 :task/propagation]
   :instance/definition-suspended [409 :definition/suspended]
   :definition/not-found [404 :definition/not-found]
   :definition/has-instances [409 :definition/has-instances]
   :deploy/not-found [404 :deployment/not-found]
   :deploy/has-instances [409 :deployment/has-instances]
   :deploy/duplicate-start [409 :deployment/duplicate-start]
   :deploy/invalid [400 :deployment/invalid]
   :deploy/bad-request [400 :deployment/bad-request]
   :dmn/error [400 :decision/failed]
   :correlate/mismatch [409 :message/mismatch]
   :correlate/invalid [400 :message/invalid]
   :signal/not-found [404 :step/not-found]
   :signal/not-subscribed [409 :signal/not-subscribed]
   :condition/no-start [409 :condition/no-start]
   :condition/not-found [404 :definition/not-found]
   :condition/failed [500 :condition/failed]
   :job/not-found [404 :job/not-found]
   :job/locked [409 :job/locked]
   :job/not-executable [409 :job/not-executable]
   :job/not-deletable [409 :job/not-deletable]
   :job/not-timer [409 :job/not-timer]
   :job/failed [409 :job/failed]
   :instance/no-activity [409 :step/no-activity]
   :history/not-found [404 :history/not-found]
   :batch/not-found [404 :batch/not-found]
   :batch/bad-request [400 :batch/bad-request]
   :job-definition/not-found [404 :job-definition/not-found]
   :job-definition/reset-with-jobs [400 :job-definition/reset-with-jobs]
   :incident/not-found [404 :incident/not-found]
   :incident/not-resolvable [409 :incident/not-resolvable]
   :authz/denied [403 :authorization/denied]
   :identity/bad-request [400 :identity/bad-request]
   :identity/not-found [404 :identity/not-found]
   :identity/exists [409 :identity/exists]})

(defn- error-of
  [^clojure.lang.ExceptionInfo e]
  (let [{t :type :as d} (ex-data e)]
    (cond
      (= :external/refused t) [(:status d) :external-task/refused nil]
      (= :variable/too-large t) [413 t nil]
      (= :request/too-large t) [413 t nil]
      (= :api/error t) [(:status d) (:error d) (:explain d)]
      (= :wf.query/invalid t) [400 :query/invalid nil]
      (errors t) (conj (errors t) (:resources d))
      (= "engine" (some-> t namespace)) [(if (= :engine/suspended t) 409 400)
                                         (if (= :engine/suspended t) :run/suspended t)
                                         nil])))

(defn- wrap-errors
  [handler]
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

(defn- variable
  [{:keys [type] :as r}]
  (let [t (instance/row->value r)]
    (-> (dissoc r :text-value :num-value :meta)
        (merge (dissoc t :type :raw :ref))
        (assoc :type (keyword type))
        (cond->
         (= :json (:type t)) (assoc :value (json/read-json (:raw t)))
         (= :object (:type t)) (assoc :value (:raw t))))))

(defn- present
  [entity rows]
  (if (= :variable-instance entity) (mapv variable rows) (vec rows)))

(defn- param
  [req k]
  (get (:query-params req) k))

(defn- resource!
  [req]
  (let [n (get-in req [:path-params :resource])]
    (or (resources n)
        (fmt/fail 404 :resource/not-found (str "No such resource: " n)))))

(defn- rule-permissions
  [{:keys [identity]} entity rows]
  (if (= :access-rule entity)
    (mapv #(assoc % :permissions (:permissions (identity/get-rule identity (:access-rule-id %)))) rows)
    rows))

(defn- variable-condition
  "A <name>:<op>:<value> parameter as a variables filter condition."
  [s]
  (let [[_ n op v] (re-matches #"(?s)(.+?):(eq|like):(.*)" (str s))]
    (when-not n
      (fmt/fail 400 :query/invalid "variable must be <name>:eq|like:<value>"))
    {:name n :operator op :value v :lenient? true}))

(defn- run-search
  [params]
  (if-let [v (get params "variable")]
    (do (when-not (or (get params "definition-id") (get params "definition-key"))
          (fmt/fail 400 :query/invalid "variable needs definition-id or definition-key"))
        (assoc params "variable" (mapv variable-condition (if (string? v) [v] v))))
    params))

(defn- list-rows
  [{:keys [ds engine] :as svc} {:keys [entity]} req]
  (let [qp (cond-> (:query-params req) (= :process-instance entity) run-search)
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

(defn- uuid!
  [req what]
  (let [s (get-in req [:path-params :id])]
    (or (parse-uuid s) (fmt/fail 404 what (str "No such id: " s)))))

(defn- row
  [{:keys [ds engine]} {:keys [entity] k :id} u]
  (first (present entity (:items (q/fetch! ds engine (authz/scoped {:entity entity :style :native :open :any
                                                                    :filter {k u} :limit 1}))))))

(defn- all-open
  [{:keys [ds engine]} entity run-id]
  (:items (q/fetch! ds engine (authz/scoped {:entity entity :style :native :open true
                                             :filter {"run-id" run-id} :limit build/max-limit}))))

(defn- scopes
  [{:keys [ds]} run-id]
  (let [r (jdbc/execute-one! ds ["SELECT CAST(state AS VARCHAR) AS state FROM wf.runs WHERE run_id = ? AND open"
                                 run-id]
                             {:builder-fn rs/as-unqualified-lower-maps})
        state (some-> (:state r) (codec/decode-state :json))]
    (vec (for [[sid s] (sort-by (comp str key) (:scopes state))]
           {:scope-id sid :parent-id (:parent s) :process-step-id (:process-step s)}))))

(defn- run-detail
  [svc run]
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

(defn- decision-detail
  "Inputs and outputs are held only by the event the row points to."
  [{:keys [ds command]} {:keys [decision-id] :as decision}]
  (let [r (jdbc/execute-one! ds ["SELECT period, stream_id, seq FROM wf.decisions WHERE decision_id = ?"
                                 decision-id]
                             {:builder-fn rs/as-unqualified-kebab-maps})
        period (let [p (:period r)] (if (instance? java.sql.Date p) (.toLocalDate ^java.sql.Date p) p))
        e (first (filter #(= (:seq r) (:seq %))
                         (events/stream-events (:store command) ds period (:stream-id r))))]
    (merge decision (select-keys (:data e) [:decision-key :decision-name :hit-policy :aggregation
                                            :collect-result :inputs :outputs]))))

(defn- read-one
  [svc resource req]
  (let [u (if (:text? resource)
            (get-in req [:path-params :id])
            (uuid! req :resource/not-found))
        r (or (row svc resource u)
              (fmt/fail 404 :resource/not-found (str "Not found: " u)))]
    (case (:entity resource)
      :process-instance (run-detail svc r)
      :decision (decision-detail svc r)
      :deployment (assoc r :resources (deploy/resources (:deploy svc) u))
      :task (assoc r :identity-links (vec (task/identity-links (:tasks svc) r)))
      :job (assoc r :stacktrace (job/stacktrace (:jobs svc) u))
      :external-task (assoc r :error-details (external/error-details (:external svc) u))
      (first (rule-permissions svc (:entity resource) [r])))))

;;; Events

;; ?stream=history gives the imported history of a run (D11.5): its own sequence numbers and hash
;; chain, `at` the original time and `recorded-at` that of the import
(defn- run-events
  [{:keys [ds command]} req]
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
        stream (case (param req "stream")
                 (nil "run") "run"
                 "history" "history"
                 (fmt/fail 400 :query/invalid "stream must be run or history"))
        all (events/stream-events st ds period (if (= "history" stream) (id/history-stream-id u) u))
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
      (= "history" stream) (assoc :stream "history")
      (> (count page) limit) (assoc :next (str (:seq (peek shown)))))))

;;; Deployments and files

(defn- deploy!
  [svc req]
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

(defn- file
  [svc req]
  (let [u (uuid! req :file/not-found)
        f (or (instance/file (:instances svc) u)
              (fmt/fail 404 :file/not-found (str "No such file: " u)))]
    (download/response {:mime (:media-type f) :filename (or (:name f) (id/uuid->text u))}
                       (:content f))))

;;; Caller and definition resources

(defn- me
  [{user :wf/principal}]
  {:user-id (:user-id user)
   :groups (vec (:groups user))
   :authorization? (boolean authz/*authz*)
   :rules (vec (:rules authz/*authz*))})

(defn- definition-row
  "Service row of the definition in the path, only when the caller may read it."
  [svc req]
  (let [u (uuid! req :definition/not-found)
        r (row svc (resources "definitions") u)]
    (or (when r (definition/get-of (:definitions svc) (:kind r) (str u)))
        (fmt/fail 404 :definition/not-found (str "Not found: " u)))))

(defn- definition-diagram
  [svc req]
  (let [d (definition-row svc req)]
    {:elements (definition/layout (:definitions svc) d)}))

(defn- definition-elements
  [svc req]
  (let [d (definition-row svc req)]
    {:elements (definition/elements (:definitions svc) d)}))

(defn- definition-xml
  [svc req]
  (let [{:keys [resource] :as d} (definition-row svc req)]
    (download/response {:mime "application/xml" :filename resource}
                       (definition/xml (:definitions svc) d))))

;;; Claiming

(def ^:private Claim
  [:map {:closed true}
   [:worker-id :string]
   [:max-tasks [:int {:min 0}]]
   [:use-priority? {:optional true} :boolean]
   [:newest? {:optional true} :boolean]
   [:wait-ms {:optional true} [:int {:min 0}]]
   [:topics [:vector
             [:map {:closed true}
              [:topic :string]
              [:lock-ms [:int {:min 1}]]
              [:variable-names {:optional true} [:vector :string]]
              [:local? {:optional true} :boolean]
              [:extension-properties? {:optional true} :boolean]
              [:business-key {:optional true} :string]
              [:definition-id {:optional true} :string]
              [:definition-ids {:optional true} [:vector :string]]
              [:definition-key {:optional true} :string]
              [:definition-keys {:optional true} [:vector :string]]
              [:version-tag {:optional true} :string]
              [:process-variables {:optional true} [:map-of :string :any]]]]]])

(defn- keywords
  [m]
  (if (map? m) (update-keys m keyword) m))

(defn- claim-request
  "Field names become keywords; the names in :process-variables stay strings."
  [body]
  (let [r (keywords body)
        r (if (sequential? (:topics r)) (update r :topics #(mapv keywords %)) r)]
    (when-let [e (m/explain Claim r)]
      (fmt/fail 400 :request/invalid "Invalid claim request" (me/humanize e)))
    r))

(defn- claimed-task
  [t]
  (assoc t :variables
         (into {}
               (map (fn [[n {:keys [type raw value] :as t}]]
                      [n (if (= :file type)
                           (select-keys t [:type :filename :mime :encoding :size :ref])
                           {:type type
                            :value (case type
                                     :json (json/read-json raw)
                                     :object raw
                                     value)})]))
               (:variables t))))

(defn- claim
  [svc req]
  (let [tasks (external/fetch-and-lock (:external svc) (claim-request (fmt/read-body req))
                                       {:client-gone? (:wf.http/client-gone? req)})]
    {:tasks (mapv claimed-task tasks)}))

;;; Routes

(defn routes
  "Reitit route data below /api; `svc` is a wf.service.deploy service with a :command."
  [{:keys [kind] :as deploy-svc} identity-svc poller]
  (let [cfg (select-keys deploy-svc [:ds :kind :command])
        history-cfg (select-keys deploy-svc [:ds :kind :command :history-mode :history-ttl])
        svc (assoc cfg
                   :engine (q/engine kind)
                   :deploy deploy-svc
                   :definitions (definition/service cfg)
                   :instances (instance/service cfg)
                   :history (history/service history-cfg)
                   :cleanup (cleanup/service {:history (history/service history-cfg)
                                              :ttl (:history-ttl deploy-svc)})
                   :correlate (correlate/service cfg)
                   :identity identity-svc
                   :jobs (select-keys cfg [:command])
                   :batches (select-keys cfg [:command])
                   :tasks (select-keys cfg [:ds :command])
                   :external (external/service (:command cfg) poller))
        ok (fn [req body] (fmt/response req 200 body))
        document (delay (openapi/document (:engine svc) resources))
        multi #(multipart/wrap-multipart-params % {:store (byte-array-store/byte-array-store)})]
    ["/api" {:middleware [wrap-errors params/wrap-params]}
     ["/commands"
      {:post {:handler (fn [req]
                         (ok req (commands/execute! svc (commands/parse (fmt/read-body req))
                                                    (get-in req [:wf/principal :user-id]))))}}]
     ["/jobs/claim" {:post {:handler (fn [req] (ok req (claim svc req)))}}]
     ["/schema" {:get {:handler (fn [req] (ok req @document))}}]
     ["/me" {:get {:handler (fn [req] (ok req (me req)))}}]
     ["/definitions/{id}/diagram" {:get {:handler (fn [req] (ok req (definition-diagram svc req)))}}]
     ["/definitions/{id}/elements" {:get {:handler (fn [req] (ok req (definition-elements svc req)))}}]
     ["/definitions/{id}/xml" {:get {:handler (fn [req] (definition-xml svc req))}}]
     (reports/routes svc ok)
     ["/files/{id}" {:get {:handler (fn [req] (file svc req))}}]
     ["/runs/{id}/events" {:get {:handler (fn [req] (ok req (run-events svc req)))}}]
     ["/deployments"
      {:get {:handler (fn [req] (ok req (list-rows svc (resources "deployments") req)))}
       :post {:middleware [multi]
              :handler (fn [req] (ok req (deploy! svc req)))}}]
     ["/{resource}" {:get {:handler (fn [req] (ok req (list-rows svc (resource! req) req)))}}]
     ["/{resource}/{id}" {:get {:handler (fn [req] (ok req (read-one svc (resource! req) req)))}}]]))
