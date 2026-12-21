;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.batch-test
  "Batches over HTTP handlers on H2 and, with Docker, PostgreSQL: creation, seeding, execution,
   monitoring, failures, suspension and deletion, and that rebuilding the projection gives the
   live tables. Behaviour against Camunda is in differential.batch-test."
  (:require [charred.api :as json]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.http.batch :as batch]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)))

(def ^:private model
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"urn:test\">
  <bpmn:process id=\"bat\" isExecutable=\"true\" camunda:historyTimeToLive=\"P30D\">
    <bpmn:startEvent id=\"s\"/>
    <bpmn:userTask id=\"A\"/>
    <bpmn:endEvent id=\"e\"/>
    <bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"A\"/>
    <bpmn:sequenceFlow id=\"f2\" sourceRef=\"A\" targetRef=\"e\"/>
  </bpmn:process>
</bpmn:definitions>")

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (migrate/migrate! kind ds)
        (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)
                                    :batch-runner (batch/runner {:kind kind})})
              deploy (deploy/service {:ds ds :kind kind :command command})]
          (f {:ds ds :deploy deploy :handler (routes/handler {:compat? true :deploy deploy})})))
      (finally (stop)))))

(defn- call
  ([env method uri] (call env method uri nil))
  ([{:keys [handler]} method uri body]
   (let [text (when body (json/write-json-str body))
         [uri query] (str/split uri #"\?" 2)
         resp (handler {:request-method method :uri (str "/engine-rest" uri) :query-string query :scheme :http
                        :server-name "localhost" :server-port 80
                        :headers (if text {"content-type" "application/json"} {})
                        :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
         b (:body resp)
         b (if (instance? java.io.InputStream b) (slurp b) b)]
     {:status (:status resp)
      :body (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b) b)})))

(def ^:private derived
  ["runs" "steps" "variables" "tasks" "participants" "incidents" "jobs" "subscriptions" "batches"
   "job_definitions"])

(defn- dump
  [{:keys [ds]}]
  (into {} (for [t derived]
             [t (set (map #(dissoc % :content)
                          (jdbc/execute! ds [(str "SELECT * FROM wf." t)]
                                         {:builder-fn rs/as-unqualified-lower-maps})))])))

(defn- differences
  "Rows only in the live tables or only in the rebuilt ones, by table."
  [live rebuilt]
  (into {} (for [t (keys live)
                 :let [x (get live t) y (get rebuilt t)]
                 :when (not= x y)]
             [t {:live-only (set/difference x y) :rebuilt-only (set/difference y x)}])))

(defn- error
  [{:keys [status body]}]
  [status (get body "type") (get body "message")])

(defn- start
  [env]
  (get-in (call env :post "/process-definition/key/bat/start" {}) [:body "id"]))

(defn- jobs-of
  [env _batch-id]
  (:body (call env :get (str "/job?" "sortBy=jobId&sortOrder=asc"))))

(defn- run-job!
  [env job]
  (call env :post (str "/job/" (get job "id") "/execute")))

(defn- batch-jobs
  [env id]
  (filter #(= id (get % "batchId")) (jobs-of env id)))

(defn- by-definition
  [env id type]
  (let [b (:body (call env :get (str "/batch/" id)))
        jd (get b (case type :seed "seedJobDefinitionId" :monitor "monitorJobDefinitionId" :batch "batchJobDefinitionId"))]
    (filter #(= jd (get % "jobDefinitionId")) (batch-jobs env id))))

(deftest deletion-batch
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "bat.bpmn" :bytes (.getBytes ^String model)}]})
          (let [pis (vec (repeatedly 3 #(start env)))]
            (testing "errors"
              (is (= [400 "InvalidRequestException" "processInstanceIds is empty"]
                     (error (call env :post "/process-instance/delete" {})))))
            (let [{b :body status :status} (call env :post "/process-instance/delete"
                                                 {:processInstanceIds pis :deleteReason "gone"})
                  id (get b "id")]
              (is (= 200 status))
              (is (= "instance-deletion" (get b "type")))
              (is (= [3 0 100 1 false] ((juxt #(get % "totalJobs") #(get % "jobsCreated")
                                              #(get % "batchJobsPerSeed")
                                              #(get % "invocationsPerBatchJob") #(get % "suspended")) b)))
              (testing "a seed job and three job definitions"
                (is (= 1 (count (batch-jobs env id))))
                (is (= 3 (count (filter #(= id (get % "jobConfiguration"))
                                        (:body (call env :get "/job-definition")))))))
              (testing "seeding"
                (is (= 204 (:status (run-job! env (first (by-definition env id :seed))))))
                (is (= 3 (count (by-definition env id :batch))))
                (is (= 1 (count (by-definition env id :monitor))))
                (is (= 3 (get-in (call env :get (str "/batch/" id)) [:body "jobsCreated"]))))
              (testing "statistics before execution"
                (let [s (first (:body (call env :get "/batch/statistics")))]
                  (is (= [3 0 0] ((juxt #(get % "remainingJobs") #(get % "completedJobs")
                                        #(get % "failedJobs")) s)))))
              (testing "execution"
                (is (= 204 (:status (run-job! env (first (by-definition env id :batch))))))
                (let [s (first (:body (call env :get "/batch/statistics")))]
                  (is (= [2 1] ((juxt #(get % "remainingJobs") #(get % "completedJobs")) s)))
                  (is (some? (get (:body (call env :get (str "/batch/" id))) "executionStartTime"))))
                (doseq [j (by-definition env id :batch)] (run-job! env j))
                (is (= 0 (get-in (call env :get "/process-instance/count") [:body "count"]))))
              (testing "the monitor ends the batch"
                (is (= 204 (:status (run-job! env (first (by-definition env id :monitor))))))
                (is (= [] (:body (call env :get "/batch"))))
                (is (empty? (batch-jobs env id)))
                (let [h (first (:body (call env :get "/history/batch")))]
                  (is (= id (get h "id")))
                  (is (some? (get h "endTime"))))
                (is (= 404 (:status (call env :get (str "/batch/" id))))))
              (testing "rebuilding the projection gives the live tables"
                (let [before (dump env)]
                  (proj/rebuild! (:ds env) {})
                  (is (= {} (differences before (dump env))))))
              (testing "history deletion"
                (is (= 204 (:status (call env :delete (str "/history/batch/" id)))))
                (is (= [] (:body (call env :get "/history/batch"))))
                (let [before (dump env)]
                  (proj/rebuild! (:ds env) {})
                  (is (= {} (differences before (dump env)))))))))))))

(deftest failing-batch
  (with-env :h2
    (fn [env]
      (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "bat.bpmn" :bytes (.getBytes ^String model)}]})
      (let [pi (start env)
            d (get-in (call env :get "/process-definition/key/bat") [:body "id"])
            id (get-in (call env :post "/modification/executeAsync"
                             {:processDefinitionId d :processInstanceIds [pi]
                              :instructions [{:type "startBeforeActivity" :activityId "nope"}]})
                       [:body "id"])]
        (run-job! env (first (by-definition env id :seed)))
        (let [j (first (by-definition env id :batch))]
          (testing "a failure decrements the retries"
            (is (not= 204 (:status (run-job! env j))))
            (is (= 2 (get-in (call env :get (str "/job/" (get j "id"))) [:body "retries"])))
            (is (str/includes? (get-in (call env :get (str "/job/" (get j "id"))) [:body "exceptionMessage"])
                               "Start before activity 'nope'")))
          (testing "no retries left raises an incident"
            (run-job! env j) (run-job! env j)
            (let [inc (first (:body (call env :get "/incident")))]
              (is (= "failedJob" (get inc "incidentType")))
              (is (nil? (get inc "processInstanceId")))
              (is (= (get j "id") (get inc "configuration"))))
            (is (= [1 1] ((juxt #(get % "failedJobs") #(get % "remainingJobs"))
                          (first (:body (call env :get "/batch/statistics")))))))
          (testing "setting the retries resolves it"
            (is (= 204 (:status (call env :put (str "/job/" (get j "id") "/retries") {:retries 1}))))
            (is (= [] (:body (call env :get "/incident")))))
          (testing "suspension"
            (is (= 204 (:status (call env :put (str "/batch/" id "/suspended") {:suspended true}))))
            (is (true? (get-in (call env :get (str "/batch/" id)) [:body "suspended"])))
            (is (every? #(true? (get % "suspended")) (batch-jobs env id)))
            (is (= 204 (:status (call env :put (str "/batch/" id "/suspended") {:suspended false}))))
            (is (every? #(false? (get % "suspended")) (batch-jobs env id))))
          (testing "rebuilding the projection gives the live tables"
            (let [before (dump env)]
              (proj/rebuild! (:ds env) {})
              (is (= {} (differences before (dump env))))))
          (testing "deletion with cascade removes the history too"
            (is (= 204 (:status (call env :delete (str "/batch/" id "?cascade=true")))))
            (is (= [] (:body (call env :get "/batch"))))
            (is (= [] (:body (call env :get "/history/batch"))))
            (is (= [] (:body (call env :get "/incident"))))
            (is (= 400 (:status (call env :delete (str "/batch/" id)))))
            (let [before (dump env)]
              (proj/rebuild! (:ds env) {})
              (is (= {} (differences before (dump env)))))))))))

(deftest every-batch-stream-keeps-its-chain
  (with-env :h2
    (fn [env]
      (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "bat.bpmn" :bytes (.getBytes ^String model)}]})
      (let [id (get-in (call env :post "/process-instance/suspended-async"
                             {:processInstanceIds [(start env)] :suspended true})
                       [:body "id"])]
        (run-job! env (first (by-definition env id :seed)))
        (run-job! env (first (by-definition env id :batch)))
        (let [st (events/store :h2)
              b (jdbc/execute-one! (:ds env) ["SELECT period FROM wf.batches WHERE batch_id = ?" (java.util.UUID/fromString id)]
                                   {:builder-fn rs/as-unqualified-lower-maps})
              es (events/stream-events st (:ds env) (events/->date (:period b)) (java.util.UUID/fromString id))]
          (is (= [:batch/created :batch/seeded :batch/executed] (mapv :type es)))
          (is (:ok (chain/verify-stream es))))))))

(defn- drain!
  "Runs the seed, execution and monitor jobs of a batch to its end."
  [env id]
  (doseq [role [:seed :batch :monitor]
          j (by-definition env id role)]
    (run-job! env j)))

(deftest removal-time-log-and-report
  (with-env :h2
    (fn [env]
      (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "bat.bpmn" :bytes (.getBytes ^String model)}]})
      (let [pi (start env)]
        (call env :delete (str "/process-instance/" pi))
        (testing "errors"
          (doseq [p ["/history/process-instance/set-removal-time" "/history/decision-instance/set-removal-time"
                     "/history/batch/set-removal-time"]]
            (is (= [400 "BadUserRequestException" "Neither query nor ids provided."]
                   (error (call env :post p {:clearedRemovalTime true}))))))
        (let [r (call env :post "/history/process-instance/set-removal-time"
                      {:historicProcessInstanceIds [pi] :absoluteRemovalTime "2030-01-01T00:00:00.000+0000"})
              id (get-in r [:body "id"])]
          (is (= "process-set-removal-time" (get-in r [:body "type"])))
          (drain! env id)
          (is (= "2030-01-01T00:00:00.000+0000"
                 (get-in (call env :get (str "/history/process-instance/" pi)) [:body "removalTime"])))
          (testing "the batch is a historic batch and in the cleanable report"
            (is (= [id] (mapv #(get % "id") (:body (call env :get "/history/batch")))))
            (is (= [{"batchType" "process-set-removal-time" "historyTimeToLive" nil
                     "finishedBatchesCount" 1 "cleanableBatchesCount" 0}]
                   (mapv #(dissoc % "tenantId") (:body (call env :get "/history/batch/cleanable-batch-report")))))
            (is (= {"count" 1} (:body (call env :get "/history/batch/cleanable-batch-report/count")))))
          (testing "clearing it"
            (let [c (get-in (call env :post "/history/process-instance/set-removal-time"
                                  {:historicProcessInstanceIds [pi] :clearedRemovalTime true})
                            [:body "id"])]
              (drain! env c)
              (is (nil? (get-in (call env :get (str "/history/process-instance/" pi)) [:body "removalTime"])))))
          (testing "operation log"
            (let [b (get-in (call env :post "/process-instance/suspended-async"
                                  {:processInstanceIds [(start env)] :suspended true})
                            [:body "id"])]
              (call env :put (str "/batch/" b "/suspended") {:suspended true})
              (call env :put (str "/batch/" b "/suspended") {:suspended false})
              (is (= [["ActivateBatch" "Batch" "suspensionState" "active"]
                      ["SuspendBatch" "Batch" "suspensionState" "suspended"]]
                     (->> (:body (call env :get (str "/history/user-operation?batchId=" b)))
                          (map #(mapv % ["operationType" "entityType" "property" "newValue"]))
                          sort)))
              (is (= ["async" "nrOfInstances"]
                     (->> (:body (call env :get "/history/user-operation?operationType=SuspendJob"))
                          (map #(get % "property")) sort)))))
          (testing "rebuilding the projection gives the live tables"
            (let [before (dump env)]
              (proj/rebuild! (:ds env) {})
              (is (= {} (differences before (dump env)))))))))))

;;; Modification, migration and restart through a batch end as they do directly

(def ^:private cases
  ;; [kind instructions]; the same list runs directly and through batches
  [[:modify [{:type "startBeforeActivity" :activityId "A"}]]
   [:modify [{:type "startAfterActivity" :activityId "A"}]]
   [:modify [{:type "cancel" :activityId "A"} {:type "startBeforeActivity" :activityId "A"}]]
   [:modify [{:type "startBeforeActivity" :activityId "A"} {:type "startBeforeActivity" :activityId "A"}]]
   [:modify [{:type "cancel" :activityId "A"}]]
   [:migrate [{:sourceActivityIds ["A"] :targetActivityIds ["A"]}]]
   [:restart [{:type "startBeforeActivity" :activityId "A"}]]
   [:restart [{:type "startAfterActivity" :activityId "A"}]]])

(defn- shape
  "What is left of every instance of the definition: its state and the activities it holds."
  [env]
  (->> (:body (call env :get "/history/process-instance?processDefinitionKey=bat"))
       (map (fn [{:strs [id state]}]
              (let [tree (:body (call env :get (str "/process-instance/" id "/activity-instances")))]
                [state (vec (sort (map #(get % "activityId") (get tree "childActivityInstances"))))])))
       sort vec))

(defn- apply-case!
  [env async? pd [kind ins]]
  (let [ids (mapv (fn [_] (start env)) (range 3))]
    (case kind
      :modify
      (if async?
        (let [id (get-in (call env :post "/modification/executeAsync"
                               {:processDefinitionId pd :processInstanceIds ids :instructions ins})
                         [:body "id"])]
          (drain! env id))
        (doseq [i ids] (call env :post (str "/process-instance/" i "/modification") {:instructions ins})))
      :migrate
      (let [plan {:sourceProcessDefinitionId pd :targetProcessDefinitionId pd :instructions ins}]
        (if async?
          (drain! env (get-in (call env :post "/migration/executeAsync"
                                    {:migrationPlan plan :processInstanceIds ids})
                              [:body "id"]))
          (call env :post "/migration/execute" {:migrationPlan plan :processInstanceIds ids})))
      :restart
      (do (doseq [i ids] (call env :delete (str "/process-instance/" i)))
          (if async?
            (drain! env (get-in (call env :post (str "/process-definition/" pd "/restart-async")
                                      {:processInstanceIds ids :instructions ins})
                                [:body "id"]))
            (call env :post (str "/process-definition/" pd "/restart")
                  {:processInstanceIds ids :instructions ins}))))))

(defn- run-cases
  [async?]
  (with-env :h2
    (fn [env]
      (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "bat.bpmn" :bytes (.getBytes ^String model)}]})
      (let [pd (get-in (call env :get "/process-definition/key/bat") [:body "id"])
            shapes (mapv (fn [c] (apply-case! env async? pd c) (shape env)) cases)
            before (dump env)]
        (proj/rebuild! (:ds env) {})
        {:shapes shapes :rebuilt (differences before (dump env))
         :incidents (:body (call env :get "/incident"))}))))

(deftest batches-match-direct-execution
  (let [direct (run-cases false)
        batched (run-cases true)]
    (is (= (:shapes direct) (:shapes batched)))
    (is (= {} (:rebuilt batched)))
    (is (= [] (:incidents batched)))))
