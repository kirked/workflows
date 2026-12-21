;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.native-coverage-test
  "Phase 10 exit: the native API covers everything the engine does (DESIGN 8.4). Every operation
   of the compatible API in api-coverage.tsv maps to a native command, resource, report or route,
   or is a listed exception with its reason; every queryable entity has a native resource; every
   command the engine runs is a native command or an internal one. A new compatible operation,
   entity or engine command fails this test until it is mapped or excepted, and what a rule names
   must exist and be in GET /api/schema."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [reitit.core :as r]
            [wf.http.commands :as commands]
            [wf.http.native :as native]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.query :as q]
            [wf.schema.command :as engine-command]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db]))

;;; Compatible operations

(defn- operations
  []
  (with-open [rdr (io/reader (io/file "test/integration/wf/http/api-coverage.tsv"))]
    (vec (for [line (rest (line-seq rdr))
               :let [[id method path status] (str/split line #"\t")]]
           {:id id :method (keyword (str/lower-case method)) :path path :status (keyword status)}))))

;; [methods path-regex target]; the first rule that matches an operation names its counterpart.
;; Targets: [:resource name], [:command type ...], [:route method template] and [:except reason].
(def ^:private rules
  (let [any #{:get :post :put :delete :options}
        write #{:post :put :delete}
        list? #{:get :post}
        cmd (fn [& types] (into [:command] types))
        res (fn [n] [:resource n])
        rep (fn [p] [:route :get (str "/api/reports/" p)])
        files [:route :get "/api/files/{id}"]]
    [[#{:options} #"/.*" [:except "OPTIONS lists the methods of a resource; native resources are plain GET"]]
     ;; Camunda discovery, sessions and its own model of authorization
     [#{:get} #"/(version|engine)" [:except "Camunda discovery; GET /api/schema describes the native API"]]
     [#{:get} #"/deployment/registered" [:except "process applications are not provided"]]
     [any #"/schema/log" [:except "Camunda database schema log"]]
     [#{:post} #"/identity/verify" [:except "authentication is not a resource; the API authenticates every request"]]
     [any #"/identity/password-policy" [:except "Camunda password policy; /api/commands user/set-password enforces the configured policy"]]
     [#{:get} #"/identity/groups" [:except "login helper; list /api/groups with a user-id filter"]]
     [#{:get} #"/authorization/check" [:except "Camunda permission check; native access rules are read at /api/access-rules"]]
     [any #"/filter(/.*)?" [:except "saved filters are Camunda-dialect queries; native lists take query parameters"]]
     [#{:delete} #"/metrics/task-worker" [:except "task worker metrics are not stored; the call is a no-op"]]
     [#{:post} #"/migration/(generate|validate)" [:except "dry runs of a plan; run/migrate refuses an invalid plan with the same findings"]]
     [#{:get} #"/process-definition/\{id\}/static-called-process-definitions"
      [:except "derivable from the model xml at /api/files/{id}"]]
     ;; history logs are derived from events
     [#{:get} #"/history/job-log/\{id\}/stacktrace" (res "jobs")]
     [list? #"/history/(job-log|external-task-log|identity-link-log|user-operation|detail)(/count)?" [:except "log entries are the events of GET /api/runs/{id}/events"]]
     [#{:get} #"/history/(job-log|external-task-log|detail)/\{id\}(/.*)?" [:except "log entries are the events of GET /api/runs/{id}/events"]]
     [#{:put} #"/history/user-operation/\{operationId\}/(set|clear)-annotation" (cmd "operation/annotate")]
     ;; access
     [#{:get} #"/authorization(/count|/\{id\})?" (res "access-rules")]
     [#{:post} #"/authorization/create" (cmd "access-rule/create")]
     [#{:put} #"/authorization/\{id\}" (cmd "access-rule/update")]
     [#{:delete} #"/authorization/\{id\}" (cmd "access-rule/delete")]
     [#{:get :post} #"/user(/count)?" (res "users")]
     [#{:get} #"/user/\{id\}/profile" (res "users")]
     [#{:post} #"/user/create" (cmd "user/create")]
     [#{:put} #"/user/\{id\}/profile" (cmd "user/update")]
     [#{:put} #"/user/\{id\}/credentials" (cmd "user/set-password")]
     [#{:delete} #"/user/\{id\}" (cmd "user/delete")]
     [#{:post} #"/user/\{id\}/unlock" (cmd "user/unlock")]
     [#{:get :post} #"/group(/count)?" (res "groups")]
     [#{:get} #"/group/\{id\}" (res "groups")]
     [#{:post} #"/group/create" (cmd "group/create")]
     [#{:put} #"/group/\{id\}" (cmd "group/update")]
     [#{:delete} #"/group/\{id\}" (cmd "group/delete")]
     [#{:put} #"/group/\{id\}/members/\{userId\}" (cmd "membership/create")]
     [#{:delete} #"/group/\{id\}/members/\{userId\}" (cmd "membership/delete")]
     ;; batches
     [#{:get} #"/(history/)?batch(/count|/statistics|/statistics/count|/\{id\})?" (res "batches")]
     [#{:put} #"/batch/\{id\}/suspended" (cmd "batch/suspend" "batch/activate")]
     [#{:delete} #"/(history/)?batch/\{id\}" (cmd "batch/delete")]
     [#{:get} #"/history/batch/cleanable-batch-report(/count)?" (rep "cleanable")]
     [#{:post} #"/history/batch/set-removal-time" (cmd "history/set-removal-time" "batch/create")]
     [#{:post} #"/job/retries" (cmd "batch/create")]
     [#{:post} #"/process-instance/(delete|variables-async|message-async|suspended-async|job-retries|delete-historic-query-based|job-retries-historic-query-based)" (cmd "batch/create")]
     [#{:post} #"/external-task/retries-async" (cmd "batch/create")]
     [#{:post} #"/(modification|migration)/executeAsync" (cmd "batch/create")]
     [#{:post} #"/process-instance/\{id\}/modification-async" (cmd "batch/create")]
     [#{:post} #"/process-definition/\{id\}/restart-async" (cmd "batch/create")]
     ;; definitions and deployments
     [#{:get} #"/(process-definition|decision-definition|decision-requirements-definition)(/count|/key/\{key\}(/tenant-id/\{tenant-id\})?|/\{id\})?" (res "definitions")]
     [#{:get} #"/(process-definition|decision-definition|decision-requirements-definition)/(key/\{key\}/(tenant-id/\{tenant-id\}/)?|\{id\}/)(xml|diagram)" files]
     [#{:get} #"/process-definition/(key/\{key\}/(tenant-id/\{tenant-id\}/)?|\{id\}/)statistics" (rep "step-statistics")]
     [#{:get} #"/process-definition/statistics" (rep "definition-statistics")]
     [#{:post} #"/process-definition/(key/\{key\}/(tenant-id/\{tenant-id\}/)?|\{id\}/)start" (cmd "run/start")]
     [#{:post} #"/process-definition/\{id\}/restart" (cmd "run/restart")]
     [#{:put} #"/process-definition/(key/\{key\}/(tenant-id/\{tenant-id\}/)?|\{id\}/)?suspended" (cmd "definition/suspend" "definition/activate")]
     [#{:put} #"/process-definition/(key/\{key\}/(tenant-id/\{tenant-id\}/)?|\{id\}/)history-time-to-live" (cmd "definition/set-history-time-to-live")]
     [#{:put} #"/decision-definition/(key/\{key\}/(tenant-id/\{tenant-id\}/)?|\{id\}/)history-time-to-live" (cmd "decision/set-history-time-to-live")]
     [#{:post} #"/decision-definition/(key/\{key\}/(tenant-id/\{tenant-id\}/)?|\{id\}/)evaluate" (cmd "decision/evaluate")]
     [#{:delete} #"/process-definition/(key/\{key\}(/tenant-id/\{tenant-id\})?|\{id\})" (cmd "definition/delete")]
     [#{:get} #"/deployment(/count|/\{id\}|/\{id\}/resources|/\{id\}/resources/\{resourceId\})?" (res "deployments")]
     [#{:get} #"/deployment/\{id\}/resources/\{resourceId\}/data" files]
     [#{:post} #"/deployment/create" [:route :post "/api/deployments"]]
     [#{:post} #"/deployment/\{id\}/redeploy" (cmd "deployment/redeploy")]
     [#{:delete} #"/deployment/\{id\}" (cmd "deployment/delete")]
     ;; runs, steps and variables
     [#{:get :post} #"/(history/)?process-instance(/count)?" (res "runs")]
     [#{:get} #"/(history/)?process-instance/\{id\}" (res "runs")]
     [#{:get} #"/process-instance/\{id\}/activity-instances" (res "runs")]
     [#{:delete} #"/process-instance/\{id\}" (cmd "run/cancel")]
     [#{:put} #"/process-instance(/\{id\})?/suspended" (cmd "run/suspend" "run/activate")]
     [#{:post} #"/process-instance/\{id\}/modification" (cmd "run/modify")]
     [#{:post} #"/(modification|migration)/execute" (cmd "run/modify" "run/migrate")]
     [#{:get :post} #"/(history/)?activity-instance(/count|/\{id\})?" (res "steps")]
     [#{:get :post} #"/execution(/count|/\{id\})?" (res "steps")]
     [#{:post} #"/execution/\{id\}/create-incident" (cmd "incident/create")]
     [#{:post} #"/execution/\{id\}/signal" (cmd "signal/deliver")]
     [#{:get} #"/execution/\{id\}/messageSubscriptions/\{messageName\}" (res "subscriptions")]
     [#{:post} #"/execution/\{id\}/messageSubscriptions/\{messageName\}/trigger" (cmd "message/trigger")]
     [#{:get :post} #"/(history/)?variable-instance(/count|/\{id\})?" (res "variables")]
     [#{:get} #"/(history/)?variable-instance/\{id\}/data" files]
     [#{:delete} #"/history/variable-instance/\{id\}" (cmd "history/delete-variable")]
     [#{:get} #"/(process-instance|execution|task)/\{id\}/(variables|localVariables)(/\{varName\})?" (res "variables")]
     [#{:get} #"/(process-instance|execution|task)/\{id\}/(variables|localVariables)/\{varName\}/data" files]
     [write #"/(process-instance|execution|task)/\{id\}/(variables|localVariables)(/\{varName\}(/data)?)?" (cmd "variables/set")]
     [#{:get} #"/event-subscription(/count)?" (res "subscriptions")]
     [#{:post} #"/message" (cmd "message/correlate")]
     [#{:post} #"/signal" (cmd "signal/deliver")]
     [#{:post} #"/condition" (cmd "conditions/evaluate")]
     [#{:get} #"/process-instance/\{id\}/comment" (res "notes")]
     [#{:put} #"/process-instance/\{id\}/comment" (cmd "note/change")]
     [#{:delete} #"/process-instance/\{id\}/comment(/\{commentId\})?" (cmd "note/delete")]
     ;; jobs, incidents and external tasks
     [list? #"/job(/count)?" (res "jobs")]
     [#{:get} #"/job/\{id\}(/stacktrace)?" (res "jobs")]
     [#{:delete} #"/job/\{id\}" (cmd "job/delete")]
     [#{:put} #"/job/suspended" (cmd "job/suspend" "job/activate")]
     [#{:put} #"/job/\{id\}/suspended" (cmd "job/suspend" "job/activate")]
     [#{:put} #"/job/\{id\}/duedate" (cmd "job/set-due-date")]
     [#{:post} #"/job/\{id\}/duedate/recalculate" (cmd "job/recalculate-due-date")]
     [#{:post} #"/job/\{id\}/execute" (cmd "job/execute")]
     [#{:put} #"/job/\{id\}/priority" (cmd "job/set-priority")]
     [#{:put} #"/job/\{id\}/retries" (cmd "job/set-retries")]
     [list? #"/job-definition(/count)?" (res "job-definitions")]
     [#{:get} #"/job-definition/\{id\}" (res "job-definitions")]
     [#{:put} #"/job-definition(/\{id\})?/suspended" (cmd "job-definition/suspend" "job-definition/activate")]
     [#{:put} #"/job-definition/\{id\}/jobPriority" (cmd "job-definition/set-priority")]
     [#{:put} #"/job-definition/\{id\}/retries" (cmd "job-definition/set-retries")]
     [#{:get} #"/(history/)?incident(/count|/\{id\})?" (res "incidents")]
     [#{:delete} #"/incident/\{id\}" (cmd "incident/resolve")]
     [#{:put :delete} #"/incident/\{id\}/annotation" (cmd "incident/annotate")]
     [list? #"/external-task(/count)?" (res "external-tasks")]
     [#{:get} #"/external-task/(topic-names|\{id\}|\{id\}/errorDetails)" (res "external-tasks")]
     [#{:post} #"/external-task/fetchAndLock" [:route :post "/api/jobs/claim"]]
     [#{:put} #"/external-task/retries" (cmd "external-task/set-retries")]
     [#{:put} #"/external-task/\{id\}/retries" (cmd "external-task/set-retries")]
     [#{:put} #"/external-task/\{id\}/priority" (cmd "external-task/set-priority")]
     [#{:post} #"/external-task/\{id\}/complete" (cmd "external-task/complete")]
     [#{:post} #"/external-task/\{id\}/failure" (cmd "external-task/fail")]
     [#{:post} #"/external-task/\{id\}/bpmnError" (cmd "external-task/bpmn-error")]
     [#{:post} #"/external-task/\{id\}/lock" (cmd "external-task/lock")]
     [#{:post} #"/external-task/\{id\}/extendLock" (cmd "external-task/extend-lock")]
     [#{:post} #"/external-task/\{id\}/unlock" (cmd "external-task/unlock")]
     ;; tasks and notes
     [list? #"/(history/)?task(/count)?" (res "tasks")]
     [#{:get} #"/task/\{id\}" (res "tasks")]
     [#{:get} #"/task/\{id\}/identity-links" (res "tasks")]
     [#{:post} #"/task/\{id\}/identity-links(/delete)?" (cmd "task/add-identity" "task/remove-identity")]
     [#{:get} #"/task/report/candidate-group-count" (rep "candidate-group-task-counts")]
     [#{:get} #"/history/task/report" (rep "task-durations")]
     [#{:post} #"/task/create" (cmd "task/create")]
     [#{:delete} #"/task/\{id\}" (cmd "task/delete")]
     [#{:put} #"/task/\{id\}" (cmd "task/update")]
     [#{:post} #"/task/\{id\}/assignee" (cmd "task/assign")]
     [#{:post} #"/task/\{id\}/claim" (cmd "task/claim")]
     [#{:post} #"/task/\{id\}/unclaim" (cmd "task/unclaim")]
     [#{:post} #"/task/\{id\}/delegate" (cmd "task/delegate")]
     [#{:post} #"/task/\{id\}/resolve" (cmd "task/resolve")]
     [#{:post} #"/task/\{id\}/complete" (cmd "task/complete")]
     [#{:post} #"/task/\{id\}/bpmnError" (cmd "task/bpmn-error")]
     [#{:post} #"/task/\{id\}/bpmnEscalation" (cmd "task/escalate")]
     [#{:get} #"/task/\{id\}/(comment|attachment)(/\{(commentId|attachmentId)\})?" (res "notes")]
     [#{:get} #"/task/\{id\}/attachment/\{attachmentId\}/data" files]
     [#{:post} #"/task/\{id\}/(comment/create|attachment/create)" (cmd "note/add")]
     [#{:put} #"/task/\{id\}/comment" (cmd "note/change")]
     [#{:delete} #"/task/\{id\}/(comment|attachment)(/\{(commentId|attachmentId)\})?" (cmd "note/delete")]
     ;; history
     [#{:get} #"/history/decision-instance(/count|/\{id\})?" (res "decisions")]
     [#{:post} #"/history/decision-instance/delete" (cmd "history/delete-decision" "batch/create")]
     [#{:post} #"/history/decision-instance/set-removal-time" (cmd "history/set-removal-time" "batch/create")]
     [#{:get} #"/history/decision-requirements-definition/\{id\}/statistics" (rep "decision-statistics")]
     [#{:post} #"/history/process-instance/delete" (cmd "history/delete-run" "batch/create")]
     [#{:post} #"/history/process-instance/set-removal-time" (cmd "history/set-removal-time" "batch/create")]
     [#{:delete} #"/history/process-instance/\{id\}" (cmd "history/delete-run")]
     [#{:delete} #"/history/process-instance/\{id\}/variable-instances" (cmd "history/delete-run-variables")]
     [#{:get} #"/history/process-instance/report" (rep "run-durations")]
     [#{:get} #"/history/process-definition/\{id\}/statistics" (rep "history-step-statistics")]
     [#{:get} #"/history/(process-definition/cleanable-process-instance-report|decision-definition/cleanable-decision-instance-report)(/count)?" (rep "cleanable")]
     [#{:post} #"/history/cleanup" (cmd "history/cleanup")]
     [#{:get} #"/history/cleanup/(configuration|job|jobs)" [:route :get "/api/status/cleanup"]]
     [#{:get} #"/metrics" (rep "metrics")]
     [#{:get} #"/metrics/\{metrics-name\}/sum" [:route :get "/api/reports/metrics/{name}/sum"]]]))

(defn- match
  [{:keys [method path]}]
  (some (fn [[methods re _target :as rule]]
          (when (and (methods method) (re-matches re path)) rule))
        rules))

(defn- target-of
  [{:keys [status] :as op}]
  (case status
    :deferred [:except "forms are deferred (DESIGN 8.1)"]
    :not-provided [:except "tenants and telemetry are not provided (DESIGN 8.1)"]
    (nth (match op) 2 nil)))

;;; Engine commands and entities

;; engine command types that are not native commands of that name, and what runs them
(def ^:private internal
  {:step/complete "the result of task/complete and external-task/complete"
   :step/bpmn-error "task/bpmn-error and external-task/bpmn-error"
   :step/fail "external-task/fail"
   :timer/fire "the job executor fires timers; job/execute fires one at once"
   :job/fail "the job executor records a failed job"
   :job/update "set-retries, set-due-date, set-priority and suspension of jobs"
   :job/recalculate "job/recalculate-due-date"
   :task/link "task/add-identity and task/remove-identity"
   :call/return "a called run answers its caller"
   :call/error "a called run answers its caller"
   :call/escalation "a called run answers its caller"
   :call/cancel "cancelling a caller cancels what it called"})

;; compatible and history flavours of one entity are the same native resource
(def ^:private entity-resource
  {:user "users" :group "groups" :access-rule "access-rules" :deployment "deployments"
   :process-definition "definitions" :decision-definition "definitions"
   :decision-requirements-definition "definitions" :definition "definitions"
   :process-instance "runs" :history-process-instance "runs"
   :execution "steps" :history-activity-instance "steps"
   :variable-instance "variables" :history-variable-instance "variables"
   :event-subscription "subscriptions" :message-subscription "subscriptions"
   :signal-subscription "subscriptions"
   :task "tasks" :history-task "tasks" :note "notes"
   :incident "incidents" :history-incident "incidents"
   :job "jobs" :job-definition "job-definitions" :external-task "external-tasks"
   :batch "batches" :history-batch "batches"
   :decision "decisions" :history-decision-instance "decisions"
   :filter nil})

(defn- schema-and-routes
  [f]
  (let [[cfg stop] (test-db/fresh-db :h2)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! :h2 admin)
        (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 4}))]
          (let [command (cmd/service {:ds ds :kind :h2 :project! proj/project!
                                      :load-model (deploy/model-loader :h2)})
                deps {:deploy (deploy/service {:ds ds :kind :h2 :command command})
                      :identity (identity/service {:ds ds :kind :h2})}
                resp ((routes/handler deps) {:request-method :get :uri "/api/schema"
                                             :headers {"accept" "application/json"}})
                body (:body resp)]
            (f (set (for [[path data] (r/routes (routes/router deps))
                          m (keys data) :when (#{:get :post :put :delete} m)]
                      [m path]))
               (json/read-json (if (string? body) body (slurp body)))))))
      (finally (stop)))))

(deftest every-compatible-operation-has-a-native-counterpart
  (let [ops (operations)
        targets (map (juxt identity target-of) ops)]
    (is (< 350 (count ops)))
    (testing "every operation is mapped or excepted"
      (is (= [] (mapv (fn [[{:keys [id method path]} _]] [id method path])
                      (filter (comp nil? second) targets)))))
    (testing "every rule is used by an operation"
      (let [used (set (keep #(match (first %)) (remove #(#{:deferred :not-provided} (:status (first %)))
                                                       targets)))]
        (is (= [] (mapv (fn [[_ re _]] (str re)) (remove used rules))))))
    (testing "exceptions are few and say why"
      (let [excepted (filter (fn [[op t]] (and (= :except (first t)) (= :implemented (:status op))
                                               (not (#{:options} (:method op)))))
                             targets)]
        (is (every? #(not (str/blank? (second (second %)))) excepted))
        (is (> 60 (count excepted)) "an exception is deliberate; map the operation instead")))
    (testing "what the rules name exists and is in the schema"
      (schema-and-routes
       (fn [mounted doc]
         (let [paths (set (keys (get doc "paths")))
               text (str/replace (json/write-json-str doc) "\\/" "/")
               named (distinct (keep second (remove (comp #{:except} first second) targets)))
               by (group-by first (map second targets))]
           (doseq [[kind & args] (distinct (keep second targets))]
             (case kind
               :resource (let [n (first args)]
                           (is (contains? native/resources n) n)
                           (is (paths (str "/api/" n)) n))
               :command (doseq [c args]
                          (is (some #{(keyword c)} commands/types) c)
                          (is (str/includes? text c) c))
               :route (let [[m t] args]
                        (is (mounted [m t]) t)
                        (is (paths t) t))
               :except nil))
           (is (seq named))
           (is (seq by))))))))

(deftest every-engine-command-is-native-or-internal
  (let [engine (map first (drop 2 engine-command/Command))
        native-types (set (map keyword (map #(subs (str %) 1) commands/types)))
        missing (remove #(or (native-types %) (internal %)) engine)]
    (is (= [] (vec missing)))
    (testing "the internal list names only engine commands"
      (is (= #{} (set/difference (set (keys internal)) (set engine)))))
    (testing "internal commands are not also native"
      (is (= #{} (set/intersection (set (keys internal)) native-types))))))

(deftest every-queryable-entity-is-a-native-resource
  (let [engine (q/engine :h2)
        entities (set (keys (get-in engine [:registry :entities])))]
    (testing "every entity is mapped"
      (is (= #{} (set/difference entities (set (keys entity-resource))))))
    (testing "the map names only entities"
      (is (= #{} (set/difference (set (keys entity-resource)) entities))))
    (testing "its resources exist"
      (is (= #{} (set/difference (set (remove nil? (vals entity-resource)))
                                 (set (keys native/resources))))))
    (testing "native resources serve entities of the map"
      (is (= #{} (set/difference (set (map :entity (vals native/resources)))
                                 (set (keys entity-resource))))))))
