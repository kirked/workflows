;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.batch-test
  "Batches against Camunda 7.24 and an in-process target on H2. Each scenario is a function run on
   both sides; it returns what a caller sees (batches, their jobs and job definitions, statistics,
   incidents, the operation log and the status, type and message of every error) with ids removed,
   and the lists must be equal. Camunda's job executor must be off (the test starts it so) and its
   REST API needs a login (CAMUNDA_USER and CAMUNDA_PASSWORD, default demo). Jobs are run one by
   one with POST /job/{id}/execute."
  (:require [clojure.data :as data]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [differential.harness :as h]
            [wf.http.adapter :as adapter]
            [wf.http.batch :as batch]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]))

(defn- start-target
  []
  (let [cfg {:db/kind :h2
             :db/url (str "jdbc:h2:mem:bat" (random-uuid)
                          ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")}
        ds (datasource/open (assoc cfg :db/pool {:max-size 8}))
        _ (migrate/migrate! :h2 ds)
        command (cmd/service {:ds ds :kind :h2 :project! proj/project!
                              :load-model (deploy/model-loader :h2)
                              :batch-runner (batch/runner {:kind :h2})})
        stop (adapter/start (routes/handler {:compat? true :deploy (deploy/service {:ds ds :kind :h2 :command command})})
                            {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
    {:url (str "http://127.0.0.1:" (:port (meta stop)))
     :stop (fn [] (stop) (.close ^java.io.Closeable ds))}))

(def ^:dynamic *side* nil)

(def ^:dynamic *log-before* #{})

(defn- call
  ([method path] (call method path nil))
  ([method path body]
   (let [r (h/send-step (str (:url *side*) "/engine-rest")
                        (cond-> {:method method :path path}
                          body (assoc :body body)
                          (:auth *side*) (assoc :auth (:auth *side*)))
                        {})]
     (assoc r :ok? (< (:status r) 300)))))

(defn- ok!
  [method path & [body]]
  (let [r (call method path body)]
    (when-not (:ok? r) (throw (ex-info (str method " " path " " (pr-str r)) r)))
    (:body r)))

(def ^:private uuid-re #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn- clean
  [s]
  (-> (str s)
      (str/replace uuid-re "<id>")
      (str/replace #"batmain:\d+:" "batmain:N:")
      (str/replace #"'\d+'" "'<n>'")))

(defn- deploy!
  [& models]
  (let [r (h/send-step (str (:url *side*) "/engine-rest")
                       (cond-> {:method :post :path "/deployment/create"
                                :multipart {:fields {:deployment-name "bat"}
                                            :files (mapv (fn [i m] [(str "f" i) (str m ".bpmn")
                                                                    (str "test/differential/models/" m ".bpmn")])
                                                         (range) models)}}
                         (:auth *side*) (assoc :auth (:auth *side*)))
                       {})]
    (assert (= 200 (:status r)) (pr-str r))
    (get-in r [:body "id"])))

(defn- undeploy!
  [dep]
  (call :delete (str "/deployment/" dep "?cascade=true&skipCustomListeners=true")))

(defn- vars
  [m]
  (into {} (map (fn [[k v]] [(name k) (if (map? v) v {:value v :type (if (string? v) "String" "Integer")})])) m))

(defn- start!
  [key & [m bk]]
  (get (ok! :post (str "/process-definition/key/" key "/start")
            (cond-> {:variables (vars (or m {}))} bk (assoc :businessKey bk)))
       "id"))

(defn- def-id
  [key]
  (get (ok! :get (str "/process-definition/key/" key)) "id"))

;;; observations

(defn- err
  "What a failed call shows: status, type and message."
  [r]
  (when-not (:ok? r)
    [(:status r) (get-in r [:body "type"]) (clean (get-in r [:body "message"]))]))

(defn- instances
  [n]
  (vec (repeatedly n #(start! "batmain"))))

(defn- shape
  "A batch DTO without ids and times."
  [b]
  (-> (select-keys b ["type" "totalJobs" "jobsCreated" "batchJobsPerSeed" "invocationsPerBatchJob"
                      "suspended" "tenantId"])
      (assoc "executed" (some? (get b "executionStartTime")))))

(defn- definitions
  "Job definitions of a batch by type, normalised."
  [b]
  (vec (sort-by pr-str
                (for [k ["seedJobDefinitionId" "monitorJobDefinitionId" "batchJobDefinitionId"]
                      :let [d (first (ok! :get (str "/job-definition?jobDefinitionId=" (get b k))))]]
                  (-> (select-keys d ["jobType" "suspended" "processDefinitionId" "processDefinitionKey"
                                      "activityId" "overridingJobPriority" "tenantId"])
                      (assoc "configuration" (clean (get d "jobConfiguration"))))))))

(defn- jobs
  "Jobs of a batch, in seed, execution, monitor order, as [type retries suspended]."
  [b]
  (vec (for [[role k] [["seed" "seedJobDefinitionId"] ["batch" "batchJobDefinitionId"]
                       ["monitor" "monitorJobDefinitionId"]]
             j (sort-by #(get % "id") (ok! :get (str "/job?jobDefinitionId=" (get b k))))]
         [role (get j "retries") (get j "suspended") (some? (get j "dueDate"))])))

(defn- job-ids
  [b k]
  (mapv #(get % "id") (sort-by #(get % "id") (ok! :get (str "/job?jobDefinitionId=" (get b k))))))

(defn- exec!
  [b k & [n]]
  (vec (for [id (cond->> (job-ids b k) n (take n))]
         (let [r (call :post (str "/job/" id "/execute") {})] (:status r)))))

(defn- stats
  [id]
  (let [s (first (filter #(= id (get % "id")) (ok! :get "/batch/statistics")))]
    (select-keys s ["remainingJobs" "completedJobs" "failedJobs" "totalJobs" "jobsCreated"])))

(defn- batch-log
  "User operation entries of batches and of their creation, without ids, times and users."
  []
  (let [es (remove #(*log-before* (get % "operationId")) (ok! :get "/history/user-operation"))
        batched (set (for [e es :when (or (= "Batch" (get e "entityType")) (= "async" (get e "property")))]
                       (get e "operationId")))]
    (->> es
         (filter #(batched (get % "operationId")))
         (map (fn [e] [(get e "operationType") (get e "entityType") (get e "category") (get e "property")
                       (get e "orgValue") (clean (get e "newValue")) (some? (get e "batchId"))]))
         sort vec)))

(defn- history
  [id]
  (let [h (first (filter #(= id (get % "id")) (ok! :get "/history/batch")))]
    (when h (-> (shape h) (dissoc "suspended") (assoc "ended" (some? (get h "endTime")))))))

(defn- lifecycle
  []
  (let [pis (instances 3)
        r (call :post "/process-instance/delete" {:processInstanceIds pis :deleteReason "r"})
        b (:body r) id (get b "id")]
    [(shape b) (definitions b) (jobs b) (stats id)
     (exec! b "seedJobDefinitionId")
     (jobs b) (stats id)
     (exec! b "batchJobDefinitionId" 1)
     (jobs b) (stats id) (some? (get (ok! :get (str "/batch/" id)) "executionStartTime"))
     (exec! b "batchJobDefinitionId")
     (stats id)
     (exec! b "monitorJobDefinitionId")
     (jobs b)
     (count (ok! :get "/batch"))
     (:status (call :get (str "/batch/" id)))
     (history id)
     (count (filter (set pis) (map #(get % "id") (ok! :get "/process-instance"))))
     (batch-log)]))

(defn- suspension
  []
  (let [pis (instances 2)
        b (ok! :post "/process-instance/suspended-async" {:processInstanceIds pis :suspended true})
        id (get b "id")
        flags #(let [x (ok! :get (str "/batch/" id))] [(get x "suspended") (jobs x) (definitions x)])]
    [(shape b)
     (do (ok! :put (str "/batch/" id "/suspended") {:suspended true}) (flags))
     (count (ok! :get "/batch?suspended=true"))
     (do (ok! :put (str "/batch/" id "/suspended") {:suspended false}) (flags))
     (do (exec! b "seedJobDefinitionId") (exec! b "batchJobDefinitionId") (exec! b "monitorJobDefinitionId")
         (mapv #(get (ok! :get (str "/process-instance/" %)) "suspended") pis))
     (err (call :put (str "/batch/" id "/suspended") {:suspended true}))
     (batch-log)]))

(defn- failure
  []
  (let [pi (start! "batmain")
        d (def-id "batmain")
        b (ok! :post "/modification/executeAsync"
               {:processDefinitionId d :processInstanceIds [pi]
                :instructions [{:type "startBeforeActivity" :activityId "nope"}]})
        id (get b "id")]
    (exec! b "seedJobDefinitionId")
    (let [j (first (job-ids b "batchJobDefinitionId"))
          state #(let [x (ok! :get (str "/job/" j))] [(get x "retries") (some? (get x "exceptionMessage"))])]
      [(mapv (fn [_] (let [s (:status (call :post (str "/job/" j "/execute") {}))] [s (state)])) (range 3))
       (stats id)
       (mapv (fn [i] [(get i "incidentType") (get i "processInstanceId") (get i "processDefinitionId")
                      (= j (get i "configuration"))])
             (ok! :get "/incident"))
       (:status (call :put (str "/job/" j "/retries") {:retries 1}))
       (count (ok! :get "/incident"))
       (stats id)
       (:status (call :delete (str "/batch/" id)))
       (count (ok! :get "/batch"))
       (count (ok! :get "/job"))
       (count (ok! :get "/incident"))
       (history id)])))

(defn- deletion
  []
  (let [pis (instances 2)
        a (ok! :post "/process-instance/suspended-async" {:processInstanceIds pis :suspended true})
        b (ok! :post "/process-instance/suspended-async" {:processInstanceIds pis :suspended false})]
    (doseq [x [a b]]
      (exec! x "seedJobDefinitionId") (exec! x "batchJobDefinitionId") (exec! x "monitorJobDefinitionId"))
    [(history (get a "id")) (history (get b "id"))
     (:status (call :delete (str "/history/batch/" (get a "id"))))
     (history (get a "id"))
     (err (call :delete (str "/batch/" (get b "id") "?cascade=true")))
     (:status (call :get (str "/history/batch/" (get a "id"))))
     (let [c (ok! :post "/process-instance/suspended-async" {:processInstanceIds pis :suspended true})]
       [(:status (call :delete (str "/batch/" (get c "id") "?cascade=true")))
        (count (ok! :get "/batch")) (history (get c "id")) (count (ok! :get "/job"))
        (count (ok! :get "/job-definition?jobType=batch-seed-job"))])
     (let [c (ok! :post "/process-instance/suspended-async" {:processInstanceIds pis :suspended true})]
       [(:status (call :delete (str "/batch/" (get c "id"))))
        (count (ok! :get "/batch")) (history (get c "id"))])
     (batch-log)]))

(defn- types
  []
  (let [pis (instances 2)
        pi (first pis)
        d (def-id "batmain")
        post (fn [path body] (let [r (call :post path body)]
                               (if (:ok? r) (get-in r [:body "type"]) (err r))))]
    [(post "/process-instance/delete" {:processInstanceIds pis})
     (post "/process-instance/suspended-async" {:processInstanceIds pis :suspended true})
     (post "/process-instance/job-retries" {:processInstances pis :retries 2})
     (post "/process-instance/job-retries" {:processInstanceIds pis :retries 2})
     (post "/process-instance/variables-async" {:processInstanceIds pis :variables {"a" {:value 1 :type "Integer"}}})
     (post "/process-instance/message-async" {:messageName "x" :processInstanceIds pis})
     (post (str "/process-instance/" pi "/modification-async") {:instructions [{:type "cancel" :activityId "A"}]})
     (post "/modification/executeAsync" {:processDefinitionId d :processInstanceIds pis
                                         :instructions [{:type "cancel" :activityId "A"}]})
     (post "/job/retries" {:jobIds ["nope"] :retries 1})
     (post "/external-task/retries-async" {:externalTaskIds ["nope"] :retries 1})
     (post "/history/process-instance/delete" {:historicProcessInstanceIds pis})
     (post "/history/decision-instance/delete" {:historicDecisionInstanceIds ["nope"]})
     (post "/history/process-instance/set-removal-time" {:historicProcessInstanceIds pis :clearedRemovalTime true})
     (post "/process-instance/delete-historic-query-based" {:historicProcessInstanceQuery {:processDefinitionKey "batmain"}})
     (batch-log)
     (mapv (fn [b] (get b "type")) (sort-by #(get % "type") (ok! :get "/batch")))]))

(defn- errors
  []
  (let [d (def-id "batmain")
        post (fn [path body] (err (call :post path body)))]
    [(post "/process-instance/delete" {})
     (post "/process-instance/delete-historic-query-based" {})
     (post "/process-instance/job-retries" {:retries 1})
     (post "/process-instance/job-retries" {:processInstanceIds [(start! "batmain")]})
     (post "/job/retries" {:retries 1})
     (post "/job/retries" {:jobIds ["x"]})
     (post "/job/retries" {:jobIds ["x"] :retries -1})
     (post "/process-instance/suspended-async" {})
     (post "/process-instance/variables-async" {})
     (post "/process-instance/variables-async" {:processInstanceIds [(start! "batmain")]})
     (post "/process-instance/message-async" {})
     (post "/history/process-instance/delete" {})
     (post "/history/decision-instance/delete" {})
     (post "/external-task/retries-async" {})
     (post "/external-task/retries-async" {:externalTaskIds ["x"]})
     (post "/history/process-instance/set-removal-time" {})
     (post "/history/decision-instance/set-removal-time" {})
     (post "/history/batch/set-removal-time" {})
     (post "/history/process-instance/set-removal-time" {:historicProcessInstanceIds ["nope"] :clearedRemovalTime true})
     (post "/history/decision-instance/set-removal-time" {:historicDecisionInstanceIds ["nope"] :clearedRemovalTime true})
     (post "/history/decision-instance/set-removal-time" {:historicDecisionInstanceIds [] :clearedRemovalTime true})
     (post "/history/batch/set-removal-time" {:historicBatchIds ["nope"] :clearedRemovalTime true})
     (post "/history/batch/set-removal-time" {:historicBatchQuery {:batchId "nope"} :clearedRemovalTime true})
     (post "/modification/executeAsync" {})
     (post "/modification/executeAsync" {:processDefinitionId d})
     (err (call :get "/batch/nope"))
     (err (call :put "/batch/nope/suspended" {:suspended true}))
     (err (call :delete "/batch/nope"))
     (err (call :get "/history/batch/nope"))
     (err (call :delete "/history/batch/nope"))]))

(defn- removal
  []
  (let [pi (start! "batmain")]
    (ok! :delete (str "/process-instance/" pi))
    (let [at (fn [body] (let [b (ok! :post "/history/process-instance/set-removal-time"
                                     (assoc body :historicProcessInstanceIds [pi]))]
                          (exec! b "seedJobDefinitionId") (exec! b "batchJobDefinitionId")
                          (exec! b "monitorJobDefinitionId")
                          (get (ok! :get (str "/history/process-instance/" pi)) "removalTime")))]
      [(some? (get (ok! :get (str "/history/process-instance/" pi)) "removalTime"))
       (at {:absoluteRemovalTime "2030-01-01T00:00:00.000+0000"})
       (at {:clearedRemovalTime true})
       (some? (at {:calculatedRemovalTime true}))
       (ok! :get "/history/batch/count")
       (mapv #(dissoc % "tenantId") (ok! :get "/history/batch/cleanable-batch-report"))
       (batch-log)])))

(def ^:private scenarios
  {:lifecycle lifecycle :suspension suspension :failure failure :deletion deletion :types types
   :errors errors :removal removal})

(defn- camunda-auth
  []
  {:user (or (System/getenv "CAMUNDA_USER") "demo")
   :pass (or (System/getenv "CAMUNDA_PASSWORD") "demo")})

(defn- observe
  [side scenario]
  (binding [*side* side]
    (let [dep (deploy! "bat-main")]
      (try (binding [*log-before* (set (map #(get % "operationId") (ok! :get "/history/user-operation")))]
             (scenario))
           (catch Exception e [{:error (ex-message e) :data (ex-data e)}])
           (finally
             (doseq [b (ok! :get "/batch")] (call :delete (str "/batch/" (get b "id") "?cascade=true")))
             (doseq [b (ok! :get "/history/batch")] (call :delete (str "/history/batch/" (get b "id"))))
             (undeploy! dep))))))

(defn- multi-diff
  "Entries of each list that the other has fewer of."
  [x y]
  (let [fx (frequencies x) fy (frequencies y)
        more (fn [a b] (into {} (filter (fn [[k n]] (> n (get b k 0)))) a))]
    [(more fx fy) (more fy fx)]))

;; Needs Docker (or CAMUNDA_URL).
(deftest ^:differential batch-scenarios
  (let [cfg (assoc (h/config) :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"})]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (start-target)
            only (some-> (System/getenv "BAT_ONLY") (str/split #",") (->> (map keyword) set))]
        (try
          (doseq [[id sc] (sort-by key scenarios)
                  :when (or (nil? only) (only id))]
            (testing (name id)
              (let [c (observe (assoc camunda :auth (camunda-auth)) sc)
                    t (observe target sc)]
                (is (not-any? :error c) (pr-str c))
                (is (= (count c) (count t)) (pr-str (filter :error t)))
                (doseq [[i x y] (map vector (range) c t)]
                  (is (= x y) (str (name id) " step " i " only Camunda/target: " (pr-str (if (and (sequential? x) (sequential? y)) (multi-diff x y) (take 2 (data/diff x y))))))))))
          (finally ((:stop target)) ((:stop camunda))))))))
