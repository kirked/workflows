;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.authz
  "Authorization of HTTP requests (DESIGN 9.2). `policy` has one entry per route and method, and a
   route without one is refused. An entry is a check run before the handler, returning nil or the
   response to send instead, or a keyword saying why none is needed:
     :open           no login
     :authenticated  any principal
     :filtered       the handler restricts its query (wf.authz.context/scoped)
     :service        the service it calls checks (wf.authz.context/check!)
     :handler        the handler checks
   Writes are also checked by their services. Where Camunda reads the object through an authorized
   query first, a hidden one is reported as missing."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [reitit.ring :as ring]
            [wf.authz.context :as authz]
            [wf.http.errors :as errors]
            [wf.http.format :as fmt]
            [wf.id :as id]
            [wf.service.definition :as definition]
            [wf.service.identity :as identity]
            [wf.service.instance :as instance]
            [wf.service.task :as task]))

(def ^:private prefixes #"^/engine-rest(/engine/default)?")

(defn- path
  [req k]
  (get-in req [:path-params k]))

(defn- not-found
  ([message] (not-found "InvalidRequestException" message nil))
  ([type message code]
   (assoc-in (errors/error-response 404 type message 0) [:body :code] code)))

;;; Definitions

(defn- definition-of
  [{:keys [definitions]} req]
  (if-let [k (path req :key)]
    (definition/latest definitions k)
    (definition/get-definition definitions (path req :id))))

(defn- readable?
  [d]
  (authz/permitted? :process-definition/read {:definition-key (:model-key d)}))

(defn- hidden-definition
  [req]
  (if-let [k (path req :key)]
    (not-found "RestException" (str "No matching process definition with key: " k " and no tenant-id") nil)
    (not-found "InvalidRequestException" (str "No matching definition with id " (path req :id)) 0)))

(defn- by-definition
  "Calls (f env req row) when the definition exists; the handler reports a missing one."
  [f]
  (fn [env req]
    (when-let [d (definition-of env req)]
      (f env req d))))

(def ^:private definition-visible
  (by-definition (fn [_ req d] (when-not (readable? d) (hidden-definition req)))))

(def ^:private definition-content
  (by-definition (fn [_ req d]
                   (cond
                     (readable? d) nil
                     (path req :key) (hidden-definition req)
                     :else (authz/check! :process-definition/read {:definition-key (:model-key d)})))))

(def ^:private start
  (by-definition (fn [_ req d]
                   (cond
                     (and (path req :key) (not (readable? d))) (hidden-definition req)
                     :else (authz/check! :run/start {:definition-key (:model-key d)})))))

(defn- on-definition
  [command]
  (by-definition (fn [_ _ d] (authz/check! command {:definition-key (:model-key d)}))))

;;; Decisions

(defn- on-decision
  "Policy for a \"decision\" or \"requirements\" definition. By key, one the caller may not read
   is missing; `command`, when given, is checked too, and is all that the id form needs."
  [kind command]
  (let [[read-command noun] ({"decision" [:decision-definition/read "decision definition"]
                              "requirements" [:decision-requirements/read
                                              "decision requirements definition"]}
                             kind)]
    (fn [{:keys [definitions]} req]
      (let [k (path req :key)
            d (if k
                (definition/latest-of definitions kind k)
                (definition/get-of definitions kind (path req :id)))]
        (when d
          (let [ids {:definition-key (:model-key d)}]
            (if (and k (not (authz/permitted? read-command ids)))
              (not-found "RestException" (str "No matching " noun " with key: " k " and no tenant-id") nil)
              (authz/check! (or command read-command) ids))))))))

(def ^:private decisions
  (into
   {}
   (mapcat (fn [[base kind]]
             (let [seen {:get (on-decision kind nil)}]
               (concat
                [[base {:get :filtered}]
                 [(str base "/count") {:get :filtered}]]
                (for [root ["/key/{key}" "/{id}"], suffix ["" "/xml" "/diagram"]]
                  [(str base root suffix) seen])
                ;; always 404 or 400
                (for [suffix ["" "/xml" "/diagram"]]
                  [(str base "/key/{key}/tenant-id/{tenant}" suffix) {:get :authenticated}])))))
   [["/decision-definition" "decision"] ["/decision-requirements-definition" "requirements"]]))

(def ^:private decision-actions
  (into {}
        (for [[suffix method command] [["/evaluate" :post :decision/evaluate]
                                       ["/history-time-to-live" :put :decision-definition/update]]
              [root policy] [["/key/{key}" (on-decision "decision" command)]
                             ["/{id}" (on-decision "decision" command)]
                             ["/key/{key}/tenant-id/{tenant}" :authenticated]]]
          [(str "/decision-definition" root suffix) {method policy}])))

;;; Runs and executions

(defn- execution-of
  [{:keys [instances]} req]
  (instance/execution instances (id/text->uuid (path req :id))))

(defn- run-ids
  [{:keys [ds]} run-id]
  (assoc (authz/run-ids ds run-id) :run-id (id/uuid->text run-id)))

(defn- on-execution
  "Checks `command` against the run of the execution in the path."
  [command]
  (fn [env req]
    (when-let [x (execution-of env req)]
      (authz/check! command (run-ids env (:run-id x))))))

(defn- visible-execution
  [label]
  (fn [env req]
    (when-let [x (execution-of env req)]
      (when-not (authz/permitted? :run/read (run-ids env (:run-id x)))
        (not-found (str label " with id " (path req :id) " does not exist"))))))

(defn- suspend-instances
  "By definition, the permission is needed on all of its instances."
  [{:keys [definitions]} req]
  (let [{:keys [suspended processDefinitionId processDefinitionKey processInstanceIds]} (:body-params req)
        k (or processDefinitionKey
              (some->> processDefinitionId (definition/get-definition definitions) :model-key))]
    (when (and (empty? processInstanceIds) k)
      (authz/check! (if (true? suspended) :run/suspend :run/activate)
                    {:run-id "*" :definition-key k}))))

(defn- migration-read
  "Planning needs read access to both definitions; a missing one is for the handler to report."
  [{:keys [definitions]} req]
  (let [b (:body-params req)
        p (or (:migrationPlan b) b)]
    (doseq [k [(:sourceProcessDefinitionId p) (:targetProcessDefinitionId p)]
            :let [d (when (string? k) (definition/get-definition definitions k))]
            :when d]
      (authz/check! :process-definition/read {:definition-key (:model-key d)}))))

(defn- on-task
  "Checks `command` against the task in the path; the handler reports a missing one."
  [command]
  (fn [env req]
    (when-let [t (task/lookup env (id/text->uuid (path req :id)))]
      (authz/check! command {:task-id (:id t) :definition-key (:definition-key t)}))))

(defn- visible-variable
  [{:keys [instances] :as env} req]
  (when-let [v (instance/variable instances (id/text->uuid (path req :id)))]
    (when-not (or (authz/permitted? :variables/read (run-ids env (:run-id v)))
                  (and (:task-id v)
                       (authz/allowed? :task :read (id/uuid->text (:task-id v)))))
      (not-found (str "Variable instance with Id '" (path req :id) "' does not exist.")))))

;;; Deployments and files

(defn- deployment-id
  [req]
  (id/uuid->text (id/text->uuid (path req :id))))

(defn- deployment-visible
  [message]
  (fn [_ req]
    (when-not (authz/permitted? :deployment/read {:deployment-id (deployment-id req)})
      (not-found (message (path req :id))))))

(defn- deployment-content
  [_ req]
  (authz/check! :deployment/read {:deployment-id (deployment-id req)}))

(defn- readable-attachment?
  "Sight of the task is enough for the files attached to it."
  [{:keys [ds] :as env} file-id]
  (when-let [{task-id :task_id} (jdbc/execute-one! ds ["SELECT task_id FROM wf.notes WHERE file_id = ?" file-id]
                                                   {:builder-fn rs/as-unqualified-lower-maps})]
    (when-let [t (task/find-any env task-id)]
      (authz/permitted? :task/read {:task-id (:id t) :definition-key (:definition-key t)}))))

(defn- file
  [{:keys [ds] :as env} req]
  (when-let [u (parse-uuid (path req :id))]
    (when-let [owner (:owner-id (jdbc/execute-one! ds ["SELECT owner_id FROM wf.files WHERE file_id = ?" u]
                                                   {:builder-fn rs/as-unqualified-kebab-maps}))]
      (cond
        (readable-attachment? env u) nil
        (authz/run-info ds owner) (authz/check! :variables/read (run-ids env owner))
        :else (if-let [t (task/find-any env owner)]
                (authz/check! :task/read {:task-id (:id t) :definition-key (:definition-key t)})
                (authz/check! :deployment/read {:deployment-id (id/uuid->text owner)}))))))

(defn- run-events
  [{:keys [ds] :as env} req]
  (when-let [u (parse-uuid (path req :id))]
    (when-let [{:keys [open]} (authz/run-info ds u)]
      (authz/check! (if open :run/read :history/read) (run-ids env u)))))

;;; Filters

(defn- on-filter
  "Checks `command` against the filter in the path when it exists; the handler reports a missing one."
  [command]
  (fn [{:keys [ds]} req]
    (let [u (id/text->uuid (path req :id))]
      (when (jdbc/execute-one! ds ["SELECT 1 FROM wf.filters WHERE filter_id = ?" u])
        (authz/check! command {:filter-id (id/uuid->text u)})))))

(def ^:private filters
  (let [read (on-filter :filter/read)]
    {"/filter" {:get :filtered :options :handler}
     "/filter/count" {:get :filtered}
     "/filter/create" {:post (fn [_ _] (authz/check! :filter/create {}))}
     "/filter/{id}" {:get read :put (on-filter :filter/update) :delete (on-filter :filter/delete)
                     :options :handler}
     "/filter/{id}/list" {:get read :post read}
     "/filter/{id}/count" {:get read :post read}
     "/filter/{id}/singleResult" {:get read :post read}}))

;;; Identity

(defn- hidden-user
  [{:keys [identity]} req]
  (let [u (path req :id)]
    (when-not (and (identity/user-exists? identity u) (authz/permitted? :user/read {:user-id u}))
      (not-found (str "User with id " u " does not exist")))))

(defn- hidden-group
  [{:keys [identity]} req]
  (let [g (path req :id)]
    (when-not (and (identity/get-group identity g) (authz/permitted? :group/read {:group-id g}))
      (not-found (str "Group with id " g " does not exist")))))

(defn- hidden-rule
  [{:keys [identity]} req]
  (let [r (parse-uuid (path req :id))]
    (when-not (and r (identity/get-rule identity r)
                   (authz/permitted? :authorization/read {:authorization-id (str r)}))
      (not-found (str "Authorization with id " (path req :id) " does not exist.")))))

;;; Policy

(defn- variables
  [base]
  {(str base) {:get (on-execution :variables/read) :post (on-execution :variables/set)}
   (str base "/{name}") {:get (on-execution :variables/read) :put (on-execution :variables/set)
                         :delete (on-execution :variables/set)}
   (str base "/{name}/data") {:get (on-execution :variables/read)
                              :post (on-execution :variables/set)}})

(def ^:private task-routes
  (let [read (on-task :task-variables/read)]
    (merge
     {"/task" {:get :filtered :post :filtered}
      "/task/count" {:get :filtered :post :filtered}
      "/task/create" {:post :service}
      "/task/{id}" {:get :filtered :put :service :delete :service}
      "/task/{id}/identity-links" {:get (on-task :task/read) :post :service}
      "/task/{id}/identity-links/delete" {:post :service}
      ;; Camunda asks nothing to read or add comments and attachments
      "/task/{id}/comment" {:get :authenticated :put (on-task :task/claim)
                            :delete (on-task :task/claim)}
      "/task/{id}/comment/create" {:post :authenticated}
      "/task/{id}/comment/{commentId}" {:get :authenticated :delete (on-task :task/claim)}
      "/task/{id}/attachment" {:get :authenticated}
      "/task/{id}/attachment/create" {:post :authenticated}
      "/task/{id}/attachment/{attachmentId}" {:get :authenticated :delete :authenticated}
      "/task/{id}/attachment/{attachmentId}/data" {:get :authenticated}
      "/process-instance/{id}/comment" {:get :service :put :service :delete :service}
      "/process-instance/{id}/comment/{commentId}" {:delete :service}}
     (into {} (for [op ["claim" "unclaim" "assignee" "delegate" "resolve" "complete" "bpmnError"
                        "bpmnEscalation"]]
                [(str "/task/{id}/" op) {:post :service}]))
     (into {} (for [base ["/task/{id}/variables" "/task/{id}/localVariables"]
                    entry {base {:get read :post :service}
                           (str base "/{name}") {:get read :put :service :delete :service}
                           (str base "/{name}/data") {:get read :post :service}}]
                entry)))))

(def ^:private tenant-definition
  (into {} (for [[suffix methods] {"" [:get :delete] "/xml" [:get] "/diagram" [:get]
                                   "/statistics" [:get] "/startForm" [:get] "/start" [:post]
                                   "/suspended" [:put] "/history-time-to-live" [:put]}]
             ;; always 404 or 400
             [(str "/process-definition/key/{key}/tenant-id/{tenant}" suffix)
              (zipmap methods (repeat :authenticated))])))

(def ^:private compatible
  (merge
   tenant-definition
   task-routes
   filters
   decisions
   decision-actions
   (variables "/process-instance/{id}/variables")
   (variables "/execution/{id}/localVariables")
   {"/version" {:get :authenticated}
    "/engine" {:get :authenticated}

    "/process-definition" {:get :filtered}
    "/process-definition/count" {:get :filtered}
    "/process-definition/suspended" {:put :service}
    "/process-definition/key/{key}" {:get definition-visible
                                     :delete (on-definition :process-definition/delete)}
    "/process-definition/key/{key}/xml" {:get definition-content}
    "/process-definition/key/{key}/diagram" {:get definition-content}
    "/process-definition/key/{key}/statistics" {:get definition-content}
    "/process-definition/key/{key}/startForm" {:get definition-content}
    "/process-definition/key/{key}/start" {:post start}
    "/process-definition/key/{key}/suspended" {:put (on-definition :process-definition/suspend)}
    "/process-definition/key/{key}/history-time-to-live" {:put (on-definition :process-definition/update)}
    "/process-definition/{id}" {:get definition-visible
                                :delete (on-definition :process-definition/delete)}
    "/process-definition/{id}/xml" {:get definition-content}
    "/process-definition/{id}/diagram" {:get definition-content}
    "/process-definition/{id}/statistics" {:get definition-content}
    "/process-definition/{id}/startForm" {:get definition-content}
    "/process-definition/{id}/start" {:post start}
    "/process-definition/{id}/restart" {:post :service}
    "/process-definition/{id}/suspended" {:put (on-definition :process-definition/suspend)}
    "/process-definition/{id}/history-time-to-live" {:put (on-definition :process-definition/update)}

    "/process-instance" {:get :filtered :post :filtered}
    "/process-instance/count" {:get :filtered :post :filtered}
    "/process-instance/suspended" {:put suspend-instances}
    "/process-instance/{id}" {:get (visible-execution "Process instance")
                              :delete (on-execution :run/cancel)}
    "/process-instance/{id}/suspended" {:put (on-execution :run/suspend)}
    "/process-instance/{id}/activity-instances" {:get (on-execution :run/read)}
    "/process-instance/{id}/modification" {:post :service}
    "/modification/execute" {:post :service}
    "/migration/generate" {:post migration-read}
    "/migration/validate" {:post migration-read}
    "/migration/execute" {:post :service}

    "/execution" {:get :filtered :post :filtered}
    "/execution/count" {:get :filtered :post :filtered}
    "/execution/{id}" {:get (visible-execution "Execution")}
    "/execution/{id}/signal" {:post :service}
    "/execution/{id}/create-incident" {:post :service}
    "/execution/{id}/messageSubscriptions/{name}" {:get :filtered}
    "/execution/{id}/messageSubscriptions/{name}/trigger" {:post :service}

    "/variable-instance" {:get :filtered :post :filtered}
    "/variable-instance/count" {:get :filtered :post :filtered}
    "/variable-instance/{id}" {:get visible-variable}
    "/variable-instance/{id}/data" {:get visible-variable}

    "/history/process-instance" {:get :filtered :post :filtered}
    "/history/process-instance/count" {:get :filtered :post :filtered}
    "/history/process-instance/{id}" {:get :filtered :delete :service}
    "/history/process-instance/{id}/variable-instances" {:delete :service}
    "/history/activity-instance" {:get :filtered :post :filtered}
    "/history/activity-instance/count" {:get :filtered :post :filtered}
    "/history/activity-instance/{id}" {:get :filtered}
    "/history/task" {:get :filtered :post :filtered}
    "/history/task/count" {:get :filtered :post :filtered}
    "/history/variable-instance" {:get :filtered :post :filtered}
    "/history/variable-instance/count" {:get :filtered :post :filtered}
    "/history/variable-instance/{id}" {:get :filtered :delete :service}
    "/history/process-definition/{id}/statistics" {:get :handler}
    "/metrics" {:get :handler}
    "/history/process-instance/report" {:get :filtered}
    "/history/task/report" {:get :filtered}
    "/history/decision-requirements-definition/{id}/statistics" {:get :filtered}
    "/task/report/candidate-group-count" {:get :filtered}
    "/process-definition/statistics" {:get :filtered}
    "/process-definition/{id}/static-called-process-definitions" {:get definition-visible}
    "/deployment/{id}/redeploy" {:post :service}
    "/metrics/task-worker" {:delete :handler}
    "/history/user-operation/{operationId}/set-annotation" {:put :service}
    "/history/user-operation/{operationId}/clear-annotation" {:put :service}
    "/history/variable-instance/{id}/data" {:get :filtered}
    "/history/detail/{id}/data" {:get :filtered}
    "/metrics/{name}/sum" {:get :handler}
    "/history/job-log" {:get :filtered :post :filtered}
    "/history/job-log/count" {:get :filtered :post :filtered}
    "/history/job-log/{id}" {:get :filtered}
    "/history/job-log/{id}/stacktrace" {:get :filtered}
    "/history/external-task-log" {:get :filtered :post :filtered}
    "/history/external-task-log/count" {:get :filtered :post :filtered}
    "/history/external-task-log/{id}" {:get :filtered}
    "/history/external-task-log/{id}/error-details" {:get :filtered}
    "/history/identity-link-log" {:get :filtered :post :filtered}
    "/history/identity-link-log/count" {:get :filtered :post :filtered}
    "/history/user-operation" {:get :filtered :post :filtered}
    "/history/user-operation/count" {:get :filtered :post :filtered}
    "/history/detail" {:get :filtered :post :filtered}
    "/history/detail/count" {:get :filtered :post :filtered}
    "/history/detail/{id}" {:get :filtered}
    "/history/incident" {:get :filtered :post :filtered}
    "/history/incident/count" {:get :filtered :post :filtered}
    "/history/decision-instance" {:get :filtered :post :filtered}
    "/history/decision-instance/count" {:get :filtered :post :filtered}
    "/history/decision-instance/{id}" {:get :filtered}
    "/history/cleanup" {:post :service}
    "/history/cleanup/job" {:get :authenticated}
    "/history/cleanup/jobs" {:get :authenticated}
    "/history/cleanup/configuration" {:get :authenticated}
    "/history/process-definition/cleanable-process-instance-report" {:get :service}
    "/history/process-definition/cleanable-process-instance-report/count" {:get :service}
    "/history/decision-definition/cleanable-decision-instance-report" {:get :service}
    "/history/decision-definition/cleanable-decision-instance-report/count" {:get :service}
    "/batch" {:get :filtered :post :filtered}
    "/batch/count" {:get :filtered :post :filtered}
    "/batch/statistics" {:get :filtered :post :filtered}
    "/batch/statistics/count" {:get :filtered :post :filtered}
    "/batch/{id}" {:get :filtered :delete :service}
    "/batch/{id}/suspended" {:put :service}
    "/process-instance/delete" {:post :service}
    "/process-instance/delete-historic-query-based" {:post :service}
    "/process-instance/suspended-async" {:post :service}
    "/process-instance/job-retries" {:post :service}
    "/process-instance/job-retries-historic-query-based" {:post :service}
    "/process-instance/variables-async" {:post :service}
    "/process-instance/message-async" {:post :service}
    "/process-instance/{id}/modification-async" {:post :service}
    "/modification/executeAsync" {:post :service}
    "/migration/executeAsync" {:post :service}
    "/process-definition/{id}/restart-async" {:post :service}
    "/job/retries" {:post :service}
    "/external-task/retries-async" {:post :service}
    "/history/batch" {:get :filtered :post :filtered}
    "/history/batch/count" {:get :filtered :post :filtered}
    "/history/batch/{id}" {:get :filtered :delete :service}
    "/history/process-instance/delete" {:post :service}
    "/history/decision-instance/delete" {:post :service}
    "/history/process-instance/set-removal-time" {:post :service}
    "/history/decision-instance/set-removal-time" {:post :service}
    "/history/batch/set-removal-time" {:post :service}
    "/history/batch/cleanable-batch-report" {:get :authenticated}
    "/history/batch/cleanable-batch-report/count" {:get :authenticated}

    "/job" {:get :filtered :post :filtered}
    "/job/count" {:get :filtered :post :filtered}
    "/job/suspended" {:put :service}
    "/job/{id}" {:get :filtered :delete :service}
    "/job/{id}/duedate/recalculate" {:post :service}
    "/job/{id}/stacktrace" {:get :service}
    "/job/{id}/execute" {:post :service}
    "/job/{id}/retries" {:put :service}
    "/job/{id}/duedate" {:put :service}
    "/job/{id}/priority" {:put :service}
    "/job/{id}/suspended" {:put :service}
    "/job-definition" {:get :filtered :post :filtered}
    "/job-definition/count" {:get :filtered :post :filtered}
    "/job-definition/suspended" {:put :service}
    "/job-definition/{id}" {:get :filtered}
    "/job-definition/{id}/suspended" {:put :service}
    "/job-definition/{id}/retries" {:put :service}
    "/job-definition/{id}/jobPriority" {:put :service}
    "/incident" {:get :filtered}
    "/incident/count" {:get :filtered}
    "/incident/{id}" {:get :filtered :delete :service}
    "/incident/{id}/annotation" {:put :service :delete :service}

    "/external-task" {:get :filtered :post :filtered}
    "/external-task/count" {:get :filtered :post :filtered}
    "/external-task/topic-names" {:get :filtered}
    "/external-task/fetchAndLock" {:post :service}
    "/external-task/retries" {:put :service}
    "/external-task/{id}" {:get :filtered}
    "/external-task/{id}/complete" {:post :service}
    "/external-task/{id}/failure" {:post :service}
    "/external-task/{id}/bpmnError" {:post :service}
    "/external-task/{id}/lock" {:post :service}
    "/external-task/{id}/extendLock" {:post :service}
    "/external-task/{id}/unlock" {:post :service}
    "/external-task/{id}/retries" {:put :service}
    "/external-task/{id}/priority" {:put :service}
    "/external-task/{id}/errorDetails" {:get :service}

    "/event-subscription" {:get :filtered}
    "/event-subscription/count" {:get :filtered}
    "/message" {:post :service}
    "/signal" {:post :service}
    "/condition" {:post :service}

    "/deployment" {:get :filtered}
    "/deployment/count" {:get :filtered}
    "/deployment/create" {:post :service}
    "/deployment/{id}" {:get (deployment-visible #(str "Deployment with id '" % "' does not exist"))
                        :delete (deployment-visible #(str "Deployment with id '" % "' do not exist"))}
    "/deployment/{id}/resources" {:get deployment-content}
    "/deployment/{id}/resources/{rid}" {:get deployment-content}
    "/deployment/{id}/resources/{rid}/data" {:get deployment-content}

    "/user" {:get :filtered :options :handler}
    "/user/count" {:get :filtered}
    "/user/create" {:post :service}
    "/user/{id}" {:delete :service :options :handler}
    "/user/{id}/profile" {:get hidden-user
                          :put (fn [env req]
                                 (or (hidden-user env req)
                                     (authz/check! :user/update {:user-id (path req :id)})))}
    "/user/{id}/credentials" {:put (fn [env req]
                                     (or (hidden-user env req)
                                         (authz/check! :user/update {:user-id (path req :id)})))}
    "/user/{id}/unlock" {:post :handler}

    "/group" {:get :filtered :post :filtered :options :handler}
    "/group/count" {:get :filtered :post :filtered}
    "/group/create" {:post :service}
    "/group/{id}" {:get hidden-group :put hidden-group :delete :handler :options :handler}
    "/group/{id}/members" {:options :handler}
    "/group/{id}/members/{userId}" {:put :handler :delete :service}

    "/authorization" {:get :filtered :options :handler}
    "/authorization/count" {:get :filtered}
    "/authorization/check" {:get :handler}
    "/authorization/create" {:post :service}
    "/authorization/{id}" {:get hidden-rule :put hidden-rule :delete hidden-rule :options :handler}

    "/identity/groups" {:get :filtered}
    "/identity/verify" {:post :handler}
    "/identity/password-policy" {:get :authenticated :post :authenticated}
    "/deployment/registered" {:get :handler}
    "/schema/log" {:get :handler :post :handler}
    "/tenant" {:get :authenticated}
    "/tenant/count" {:get :authenticated}
    "/tenant/{id}" {:get :authenticated}}))

(defn- system-read
  [_ _]
  (authz/check! :system/read {:any "*"}))

(def ^:private native
  {"/api/status/live" {:get :open}
   "/api/status/ready" {:get :open}
   "/api/status/seals" {:get system-read}
   "/api/status/import" {:get system-read}
   "/api/commands" {:post :service}
   "/api/jobs/claim" {:post :service}
   "/api/schema" {:get :authenticated}
   "/api/files/{id}" {:get file}
   "/api/me" {:get :authenticated}
   "/api/definitions/{id}/diagram" {:get :filtered}
   "/api/definitions/{id}/elements" {:get :filtered}
   "/api/definitions/{id}/xml" {:get :filtered}
   "/api/runs/{id}/events" {:get run-events}
   "/api/status/cleanup" {:get :authenticated}
   "/api/reports/run-durations" {:get :filtered}
   "/api/reports/task-durations" {:get :filtered}
   "/api/reports/task-counts" {:get :filtered}
   "/api/reports/candidate-group-task-counts" {:get :filtered}
   "/api/reports/decision-statistics" {:get :filtered}
   "/api/reports/incident-groups" {:get :filtered}
   "/api/reports/trends" {:get :filtered}
   "/api/reports/run-percentiles" {:get :filtered}
   "/api/reports/step-percentiles" {:get :filtered}
   "/api/reports/step-heat" {:get :filtered}
   "/api/reports/backlog" {:get :filtered}
   "/api/reports/decision-outcomes" {:get :filtered}
   "/api/reports/job-throughput" {:get :filtered}
   "/api/reports/migration-plan" {:get :handler}
   "/api/reports/definition-statistics" {:get :filtered}
   "/api/reports/step-statistics" {:get :handler}
   "/api/reports/history-step-statistics" {:get :handler}
   "/api/reports/cleanable" {:get :handler}
   "/api/reports/metrics" {:get :handler}
   "/api/reports/metrics/{name}/sum" {:get :handler}
   "/api/deployments" {:get :filtered :post :service}
   "/api/{resource}" {:get :filtered}
   "/api/{resource}/{id}" {:get :filtered}})

(defn entry
  "The policy of a route template and method, or nil."
  [template method]
  (get-in (if (re-find prefixes template) compatible native)
          [(str/replace template prefixes "") method]))

(defn- denied
  [req e]
  (if (.startsWith ^String (:uri req) "/api/")
    (fmt/response req 403 {:error :authorization/denied :message (ex-message e)})
    (errors/denied e)))

(defn middleware
  "Reitit middleware applying `policy`; `env` has :ds :definitions :instances :identity."
  [env]
  (fn [handler]
    (fn [req]
      (if-not authz/*authz*
        (handler req)
        (let [e (entry (:template (ring/get-match req)) (:request-method req))
              refusal (try
                        (cond
                          (fn? e) (e env req)
                          (nil? e) (authz/deny! [{:resource :application :permission :access}]))
                        (catch clojure.lang.ExceptionInfo ex
                          (if (= :authz/denied (:type (ex-data ex))) (denied req ex) (throw ex))))]
          (or refusal (handler req)))))))

(defn wrap
  "Binds the principal's rules, read for each request so that changes apply at once."
  [handler identity]
  (fn [req]
    (if-let [{:keys [user-id groups] :as principal} (:wf/principal req)]
      (binding [authz/*authz* {:principal principal
                               :rules (identity/rules identity user-id groups)}]
        (handler req))
      (handler req))))
