;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.history-test
  "Background history import (DESIGN 11.5) against Camunda 7.24: what the compatible history API
   returns for imported runs is what Camunda returns for the originals, also for a run that was
   live at import and finished before its earlier history arrived. Needs Docker."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.keys :as keys]
            [wf.audit.verify :as verify]
            [wf.http.routes :as routes]
            [wf.import.camunda :as cam]
            [wf.import.core :as core]
            [wf.import.history :as hist]
            [wf.import.ids :as ids]
            [wf.import.items :as items]
            [wf.import.source :as source]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)
           (java.io ByteArrayInputStream)
           (java.time OffsetDateTime)))

(def ^:private models
  ["imp-user" "imp-ext" "imp-timer" "imp-boundary" "imp-catch" "imp-async" "imp-sub" "imp-mi"
   "imp-call" "imp-callee" "imp-gw" "imp-wait"])

;;; Environment

(defn- service-ds
  ^HikariDataSource [cfg]
  (if (= :postgres (:db/kind cfg))
    (let [c (HikariConfig.)]
      (.setJdbcUrl c (:db/url cfg))
      (.setUsername c (:db/user cfg))
      (.setPassword c (:db/password cfg))
      (.setMaximumPoolSize c 8)
      (.setConnectionInitSql c "SET ROLE wf_service")
      (HikariDataSource. c))
    (datasource/open (assoc cfg :db/pool {:max-size 8}))))

(defn- with-target
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (service-ds cfg)]
          (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)})
                dsvc (deploy/service {:ds ds :kind kind :command command})]
            (f {:kind kind :ds ds :admin admin :command command :deploy dsvc
                :handler (routes/handler {:compat? true :deploy dsvc})}))))
      (finally (stop)))))

(defn- send!
  [{:keys [handler]} uri & [method]]
  (let [[uri query] (str/split uri #"\?" 2)
        resp (handler {:request-method (or method :get) :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80 :headers {}
                       :body (ByteArrayInputStream. (byte-array 0))})
        b (:body resp)
        b (if (instance? java.io.InputStream b) (slurp b) b)]
    [(:status resp) (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b :key-fn keyword) b)]))

(defn- q
  [ds sql & ps]
  (jdbc/execute! ds (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

;;; Camunda side

(defn- ext!
  [c run topic worker & [fail?]]
  (let [x (first (filter #(= topic (:topicName %))
                         (cam/req c :get (str "/external-task?processInstanceId=" run))))]
    (when-not (:workerId x)
      (cam/req c :post (str "/external-task/" (:id x) "/lock") {:workerId worker :lockDuration 3600000}))
    (if fail?
      (cam/req c :post (str "/external-task/" (:id x) "/failure")
               {:workerId worker :errorMessage "boom" :errorDetails "d" :retries 0 :retryTimeout 0})
      (cam/complete-external! c (:id x) worker {}))))

(defn- start!
  [c key vars bk]
  (:id (cam/start-run c key vars bk)))

(defn- seed!
  "Runs of every outcome, and one live at the import. Returns {:name id}."
  [c tag]
  (let [done (start! c "impUser" {"x" 1} (str tag "-done"))
        _ (cam/complete-task! c (:id (first (cam/tasks c done))) {"y" "ok"})
        canc (start! c "impUser" {"x" 2} (str tag "-canc"))
        _ (cam/req c :delete (str "/process-instance/" canc "?skipCustomListeners=true"))
        call (start! c "impCall" {"x" 3} (str tag "-call"))
        callee (:id (first (cam/req c :get (str "/process-instance?superProcessInstance=" call))))
        _ (cam/complete-task! c (:id (first (cam/tasks c callee))) {})
        _ (ext! c call "imp-after-call" "w1")
        inc (start! c "impWait" {} (str tag "-inc"))
        _ (ext! c inc "imp-w" "w3" true)
        _ (ext! c inc "imp-w" "w3")
        live (start! c "impUser" {"x" 4} (str tag "-live"))]
    {:done done :canc canc :call call :inc inc :live live}))

;;; Comparison

(defn- ms
  [s]
  (when s
    (.toEpochMilli (.toInstant (OffsetDateTime/parse (str/replace s #"([+-]\d\d)(\d\d)$" "$1:$2"))))))

(defn- tree-of
  [c root]
  (mapv :id (cam/req c :get (str "/history/process-instance?rootProcessInstanceId=" root))))

(defn- digest
  "The history of the process instances as a comparable value, from `get` (fn [path] -> body)."
  [get ids]
  (into (sorted-map)
        (for [id ids]
          [id
           {:proc (let [p (first (get (str "/history/process-instance?processInstanceId=" id)))]
                    (-> (select-keys p [:businessKey :state :processDefinitionKey :deleteReason])
                        (assoc :start (ms (:startTime p)) :end (ms (:endTime p))
                               :removal (ms (:removalTime p)))))
            :acts (vec (sort (for [a (get (str "/history/activity-instance?processInstanceId=" id))]
                               (pr-str [(:activityId a) (:activityType a) (boolean (:canceled a))
                                        (ms (:startTime a)) (ms (:endTime a))]))))
            :vars (vec (sort (for [v (get (str "/history/variable-instance?processInstanceId=" id))]
                               (pr-str [(:name v) (:type v) (:value v)]))))
            :tasks (vec (sort (for [t (get (str "/history/task?processInstanceId=" id))]
                                (pr-str [(:name t) (:assignee t) (:taskDefinitionKey t) (:deleteReason t)]))))
            :incs (vec (sort (for [i (get (str "/history/incident?processInstanceId=" id))]
                               (pr-str [(:incidentType i) (:incidentMessage i) (:resolved i)
                                        (:deleted i) (:open i)]))))}])))

(defn- loose
  "A run that went on in both engines after the import: what its steps and variables are, not when
   or of which exact type."
  [d]
  (-> d
      (update :proc select-keys [:businessKey :state :processDefinitionKey])
      (update :acts #(vec (sort (map (fn [s] (vec (take 3 (read-string s)))) %))))
      (update :vars #(vec (sort (map (fn [s] (first (read-string s))) %))))))

(defn- compare!
  [c env root & [live?]]
  (let [ids (tree-of c root)
        cd (digest #(cam/req c :get %) ids)
        wd (digest #(let [[st b] (send! env (str "/engine-rest" %))] (when (= 200 st) b)) ids)]
    (doseq [id ids, k [:proc :acts :vars :tasks :incs]]
      (let [f (if live? #(get (loose (get % id)) k) #(get-in % [id k]))]
        (is (= (f cd) (f wd)) (str root " " id " " k))))
    (is (seq ids))))

;;; Scenario

(defn- verified?
  [{:keys [admin kind]}]
  (let [r (verify/verify {:ds admin :kind kind :ring (keys/from-pair "k1" (keys/generate))} {})]
    (when-not (:ok r) (println (pr-str (:findings r))))
    (:ok r)))

(def ^:private selection "{:history [{:state :finished} {:state :running}]}")

(deftest ^:docker imported-history-matches-camunda
  (when (cam/docker?)
    (let [c (cam/start!)]
      (try
        (let [src (source/open (:jdbc c))]
          (cam/deploy! c "imp" (for [m models] [(str m ".bpmn") (str "test/models/import/" m ".bpmn")]))
          (doseq [kind (test-db/kinds)]
            (testing (name kind)
              (with-target kind
                (fn [{:keys [ds command] :as env}]
                  (let [runs (seed! c (name kind))
                        cfg {:ds ds :kind kind :source src}
                        _ (core/import-scope! cfg :running)
                        _ (core/activate! cfg)
                        live (ids/uuid (:live runs))
                        task (first (q ds "SELECT task_id FROM wf.tasks WHERE run_id = ? AND open" live))]
                    ;; the live run ends before its history arrives
                    (cmd/execute! command live {:type :task/complete :task-id (:task_id task)})
                    (cam/complete-task! c (:id (first (cam/tasks c (:live runs)))) {})
                    (let [sel (hist/parse-selection selection)
                          report (hist/run! cfg sel)]
                      (is (= :done (:status report)) (pr-str report))
                      (is (pos? (:imported report)))
                      (testing "history in the compatible API equals Camunda's"
                        (doseq [[k id] runs] (testing (name k) (compare! c env id (= :live k)))))
                      (testing "progress"
                        (let [st (core/status cfg)]
                          (is (= :done (get-in st [:history :status])))
                          (is (pos? (get-in st [:history :counts :done])))))
                      (testing "a second run imports nothing"
                        (is (zero? (:imported (hist/run! cfg sel)))))
                      (testing "seals and verification accept the imported streams"
                        (is (verified? env)))
                      (testing "rebuild reproduces the same history"
                        (let [before (digest #(second (send! env (str "/engine-rest" %))) (tree-of c (:done runs)))]
                          (proj/rebuild! (:admin env) {})
                          (is (= before (digest #(second (send! env (str "/engine-rest" %)))
                                                (tree-of c (:done runs)))))))
                      (testing "deleting a run's history covers the imported stream"
                        (let [[st _] (send! env (str "/engine-rest/history/process-instance/" (:done runs)) :delete)]
                          (is (= 204 st))
                          (is (empty? (second (send! env (str "/engine-rest/history/activity-instance?processInstanceId=" (:done runs))))))
                          (proj/rebuild! (:admin env) {})
                          (is (empty? (second (send! env (str "/engine-rest/history/activity-instance?processInstanceId=" (:done runs))))))
                          (is (verified? env)))))))))))
        (finally ((:stop c)))))))

(defn- user-task
  [c run]
  (:id (first (cam/tasks c run))))

(defn- clear!
  "Ends every running instance, so that a scenario starts from the ones it makes."
  [c]
  (doseq [p (cam/req c :get "/process-instance")]
    (cam/req c :delete (str "/process-instance/" (:id p) "?skipCustomListeners=true"))))

(deftest ^:docker delta-withdraw-add-and-controls
  (when (cam/docker?)
    (let [c (cam/start!)]
      (try
        (let [src (source/open (:jdbc c))]
          (cam/deploy! c "imp" (for [m models] [(str m ".bpmn") (str "test/models/import/" m ".bpmn")]))
          (doseq [kind (test-db/kinds)]
            (testing (name kind)
              (with-target kind
                (fn [{:keys [ds] :as env}]
                  (clear! c)
                  (let [a (start! c "impUser" {"x" 1} "a")
                        b (start! c "impUser" {"x" 2} "b")
                        d (start! c "impUser" {"x" 3} "d")
                        cfg {:ds ds :kind kind :source src}
                        _ (core/import-scope! cfg :running)
                        sel (hist/parse-selection "{:history [{:state :finished}]}")]
                    (testing "delta without changes"
                      (is (= {:unchanged 3 :replaced 0 :withdrawn 0 :added 0} (core/delta! cfg))))
                    (cam/complete-task! c (user-task c a) {})
                    (cam/req c :put (str "/process-instance/" b "/variables/z") {:value 7 :type "Integer"})
                    (let [e (start! c "impUser" {"x" 4} "e")]
                      (testing "ended is withdrawn, changed replaced, new added"
                        (is (= {:unchanged 1 :replaced 1 :withdrawn 1 :added 1} (core/delta! cfg))))
                      (testing "the withdrawn run's rows are gone until its history arrives"
                        (is (empty? (q ds "SELECT run_id FROM wf.runs WHERE run_id = ?" (ids/uuid a)))))
                      (testing "pause stops the run before it starts, resume lets it go on"
                        (hist/pause! cfg)
                        (is (= {:status :paused :imported 0} (select-keys (hist/run! cfg sel) [:status :imported])))
                        (hist/resume! cfg))
                      (testing "the rate sleeps, a slow probe waits"
                        (let [slept (atom 0)
                              n (atom 0)
                              r (hist/run! cfg (assoc sel :rate {:rows-per-second 20 :pause-when {:command-p99-ms 10}})
                                           {:sleep! #(swap! slept + %)
                                            :probe #(if (< (swap! n inc) 4) 999 1)})]
                          (is (= :done (:status r)) (pr-str r))
                          (is (pos? (:imported r)) "at least the withdrawn run, ended in the source")
                          (is (pos? @slept))
                          (is (<= 3 (:throttled r)))))
                      (testing "the run that ended before the delta has its history"
                        (compare! c env a))
                      (testing "runs still open are not history"
                        (doseq [open [b d e]]
                          (is (empty? (second (send! env (str "/engine-rest/history/process-instance?processInstanceId="
                                                              open "&finished=true"))))))))
                    (testing "a run whose history was deleted here is not imported again"
                      (let [[st _] (send! env (str "/engine-rest/history/process-instance/" a) :delete)]
                        (is (= 204 st))
                        (items/delete! {:ds ds :kind kind} ds :history a)
                        (let [r (hist/run! cfg sel)]
                          (is (= 1 (:skipped r)) (pr-str r))
                          (is (= "history deleted here"
                                 (:reason (items/get-item {:ds ds :kind kind} ds :history a)))))
                        (is (empty? (second (send! env (str "/engine-rest/history/process-instance?processInstanceId=" a)))))))
                    (testing "verification still accepts everything"
                      (is (verified? env)))))))))
        (finally ((:stop c)))))))
