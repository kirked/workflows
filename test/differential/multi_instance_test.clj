;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.multi-instance-test
  "Multi-instance scenarios against Camunda 7.24 and an in-process target on H2. Both sides are
   reduced to snapshots without ids, as sibling order is undefined. Camunda's job executor must be
   off (the container is started that way; do the same for a CAMUNDA_URL engine)."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [differential.harness :as h]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]))

(defn- start-target
  []
  (let [cfg {:db/kind :h2
             :db/url (str "jdbc:h2:mem:mi" (random-uuid)
                          ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")}
        ds (datasource/open (assoc cfg :db/pool {:max-size 8}))
        _ (migrate/migrate! :h2 ds)
        command (cmd/service {:ds ds :kind :h2 :project! proj/project!
                              :load-model (deploy/model-loader :h2)})
        stop (adapter/start (routes/handler {:compat? true :deploy (deploy/service {:ds ds :kind :h2 :command command})})
                            {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
    {:url (str "http://127.0.0.1:" (:port (meta stop)))
     :stop (fn [] (stop) (.close ^java.io.Closeable ds))}))

;;; calls

(def ^:dynamic *url* nil)

(defn- call
  ([method path] (call method path nil))
  ([method path body]
   (let [r (h/send-step (str *url* "/engine-rest") (cond-> {:method method :path path}
                                                     body (assoc :body body))
                        {})]
     (assoc r :ok? (< (:status r) 300)))))

(defn- ok!
  [method path & [body]]
  (let [r (call method path body)]
    (when-not (:ok? r) (throw (ex-info (str method " " path " " (pr-str r)) r)))
    (:body r)))

;; a collection named by variable must be a java List in Camunda and a Json array here
(def ^:dynamic *java-lists?* false)

(defn- collection
  [xs]
  (if *java-lists?*
    {:value (json/write-json-str xs) :type "Object"
     :valueInfo {:serializationDataFormat "application/json" :objectTypeName "java.util.ArrayList"}}
    {:value (json/write-json-str xs) :type "Json"}))

(defn- typed
  [x]
  (cond
    (and (map? x) (:type x)) x
    (string? x) {:value x :type "String"}
    (boolean? x) {:value x :type "Boolean"}
    (integer? x) {:value x :type "Integer"}
    :else (collection x)))

(defn- vars
  [m]
  (into {} (map (fn [[k v]] [(name k) (typed v)])) m))

(defn- start!
  [model variables]
  (let [r (h/send-step (str *url* "/engine-rest")
                       {:method :post :path "/deployment/create"
                        :multipart {:fields {:deployment-name model}
                                    :files [["a" (str model ".bpmn")
                                             (str "test/differential/models/" model ".bpmn")]]}}
                       {})
        _ (assert (= 200 (:status r)) (pr-str r))
        dep (get-in r [:body "id"])
        pd (first (vals (get-in r [:body "deployedProcessDefinitions"])))
        pi (get (ok! :post (str "/process-definition/" (get pd "id") "/start")
                     {:variables (vars variables)})
                "id")]
    {:dep dep :pd (get pd "id") :pi pi}))

(defn- undeploy!
  [{:keys [dep]}]
  (call :delete (str "/deployment/" dep "?cascade=true")))

;;; snapshot

(defn- tree
  [n]
  [(if (= "processDefinition" (get n "activityType")) "process" (get n "activityId"))
   (get n "activityType")
   (if (= "processDefinition" (get n "activityType")) "" (get n "activityName"))
   (vec (sort-by pr-str (map tree (get n "childActivityInstances"))))])

(defn- owner
  [activity-instance-id pi]
  (if (= activity-instance-id pi) "process" (str/replace (str activity-instance-id) #":.*" "")))

(defn- variable
  [pi v]
  ;; Camunda keeps completed instances' variables until the body ends (no owner)
  ;; Camunda reports a parallel instance's loopCounter and element on the body activity instance
  [(cond-> (owner (get v "activityInstanceId") pi)
     (#{"loopCounter" "item"} (get v "name")) (str/replace "#multiInstanceBody" ""))
   (get v "name") (get {"Object" "Json" "Long" "Integer"} (get v "type") (get v "type"))
   (let [x (get v "value")]
     (if (#{"Json" "Object"} (get v "type")) (json/read-json x) x))])

(defn- job-definitions
  [{:keys [pd]}]
  (into {} (map (fn [d] [(get d "id") [(get d "activityId") (get d "jobType") (get d "jobConfiguration")]]))
        (ok! :get (str "/job-definition?processDefinitionId=" pd))))

(defn- jobs
  [{:keys [pi]}]
  (ok! :get (str "/job?processInstanceId=" pi)))

(defn- snapshot
  "omit: :async drops the tree and variable owners; Camunda also lists the finished instances of
   a multi-instance body as transition instances, which the activity instance tree leaves out."
  [{:keys [pi omit] :as run}]
  (let [at (call :get (str "/process-instance/" pi "/activity-instances"))]
    (if-not (:ok? at)
      {:ended true}
      (let [defs (job-definitions run)]
        {:tree (when-not omit (tree (:body at)))
         :vars (vec (sort-by pr-str (cond->> (->> (ok! :get (str "/variable-instance?deserializeValues=false&processInstanceIdIn=" pi))
                                                  (map #(variable pi %))
                                                  (remove (comp #{""} first)))
                                       ;; Camunda keeps a finished instance's counter across asyncAfter
                                      omit (keep (fn [v] (when-not (= "loopCounter" (second v)) (assoc v 0 nil)))))))
         :external (vec (sort (map #(get % "activityId")
                                   (ok! :get (str "/external-task?processInstanceId=" pi)))))
         :jobs (vec (sort-by pr-str (for [j (jobs run)]
                                      [(defs (get j "jobDefinitionId"))
                                       (get j "retries")
                                       (get j "priority")])))
         :incidents (vec (sort (map #(get % "activityId")
                                    (ok! :get (str "/incident?processInstanceId=" pi)))))}))))

;;; actions

(defn- external-tasks
  "Open external tasks with the variables their execution sees."
  [{:keys [pi]}]
  (let [ts (ok! :post "/external-task/fetchAndLock"
                {:workerId "w" :maxTasks 100
                 :topics [{:topicName "diff-mi" :lockDuration 100000 :processInstanceId pi}]})]
    (doseq [t ts] (ok! :post (str "/external-task/" (get t "id") "/unlock")))
    (for [t ts]
      {:id (get t "id") :activity (get t "activityId")
       :vars (update-vals (get t "variables") #(get % "value"))})))

(defn- pick
  [run activity i]
  (or (first (filter #(and (= activity (:activity %))
                           (or (nil? i) (= i (get (:vars %) "loopCounter"))))
                     (external-tasks run)))
      (throw (ex-info "no external task" {:activity activity :i i}))))

(defn- external!
  [run activity i op body]
  (let [{:keys [id]} (pick run activity i)]
    (ok! :post (str "/external-task/" id "/lock") {:workerId "w" :lockDuration 100000})
    (:status (call :post (str "/external-task/" id "/" op) (assoc body :workerId "w")))))

(defn- act!
  "Performs one action; returns what it shows the caller."
  [run [op a b c]]
  (case op
    :complete (external! run a b "complete" {:variables (vars c)})
    :bpmn-error (external! run a b "bpmnError" {:errorCode c})
    :tasks (vec (sort-by pr-str (map (fn [t] [(:activity t)
                                              (select-keys (:vars t) ["loopCounter" "item" "nrOfInstances"
                                                                      "nrOfActiveInstances"
                                                                      "nrOfCompletedInstances" "local"])])
                                     (external-tasks run))))
    :message (:status (call :post "/message" {:messageName a :processInstanceId (:pi run)}))
    :set (:status (call :put (str "/process-instance/" (:pi run) "/variables/" a) (typed b)))
    :cancel (:status (call :delete (str "/process-instance/" (:pi run))))
    ;; execute the first job (by loop counter order when several) of the named definition
    :job (let [defs (job-definitions run)
               j (first (filter #(= [a b] ((juxt first last) (defs (get % "jobDefinitionId")))) (jobs run)))]
           (if j
             (< (:status (call :post (str "/job/" (get j "id") "/execute"))) 300)
             :no-job))))

(def scenarios
  {:parallel-completion
   ["mi-parallel" {:items ["a" "b" "c"] :done 2}
    [[:tasks] [:complete "mi" 1 {:r 1}] [:tasks] [:complete "mi" 0 {}] [:tasks]
     [:complete "after" nil {}]]]
   :parallel-all
   ["mi-parallel" {:items ["a" "b"] :done 9}
    [[:complete "mi" 0 {}] [:complete "mi" 1 {}]]]
   :parallel-empty ["mi-parallel" {:items [] :done 1} []]
   :parallel-cancel ["mi-parallel" {:items ["a" "b"] :done 9} [[:cancel]]]
   :sequential
   ["mi-sequential" {:json [10 20 30] :stop 1}
    [[:tasks] [:complete "mi" 0 {:r 1}] [:tasks] [:complete "mi" 1 {}] [:tasks]]]
   :sequential-all
   ["mi-sequential" {:json [7 "b"] :stop 9}
    [[:tasks] [:complete "mi" 0 {}] [:tasks] [:complete "mi" 1 {}]]]
   :cardinality-string
   ["mi-card" {:n "2"} [[:tasks] [:complete "mi" 0 {}] [:complete "mi" 1 {}]]]
   :listeners
   ["mi-listeners" {:trace ""}
    [[:tasks] [:complete "mi" 1 {}] [:complete "mi" 0 {}]]]
   :subprocess
   ["mi-subprocess" {:items ["a" "b"]}
    [[:tasks] [:complete "in" 1 {}] [:complete "in" 0 {}]]]
   :external-all
   ["mi-external" {:items ["a" "b"]}
    [[:message "diff-mi-note"] [:complete "noted" nil {}] [:complete "mi" 0 {}] [:complete "mi" 1 {}]]]
   :external-error
   ["mi-external" {:items ["a" "b" "c"]}
    [[:complete "mi" 0 {}] [:bpmn-error "mi" 1 "boom"]]]
   :async
   ["mi-async" {:z 0}
    [[:job "mi#multiInstanceBody" "async-before"]
     [:job "mi" "async-before"]
     [:set "z" 1]
     [:job "mi" "async-before"] [:job "mi" "async-before"]
     [:job "mi" "async-after"] [:job "mi" "async-after"]
     [:job "mi#multiInstanceBody" "async-after"]]
    :async]})

(defn- run-side
  [url [model variables actions omit]]
  (binding [*url* url]
    (let [run (assoc (start! model variables) :omit omit)]
      (try
        (reduce (fn [out a] (conj out {:action a :result (act! run a) :after (snapshot run)}))
                [{:after (snapshot run)}]
                actions)
        (finally (undeploy! run))))))

;; Needs Docker (or CAMUNDA_URL).
(deftest ^:differential multi-instance-scenarios
  (let [cfg (assoc (h/config) :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"})]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (start-target)]
        (try
          (doseq [[id sc] (sort-by key scenarios)]
            (testing (name id)
              (let [side (fn [url java-lists?]
                           (try (binding [*java-lists?* java-lists?] (run-side url sc))
                                (catch Exception e [{:error (ex-message e) :data (ex-data e)}])))
                    c (side (:url camunda) true)
                    t (side (:url target) false)]
                (is (not-any? :error c) (pr-str c))
                (is (= (count c) (count t)) (pr-str (filter :error t)))
                (doseq [[i x y] (map vector (range) c t)]
                  (is (= x y) (str (name id) " step " i))))))
          (finally ((:stop target)) ((:stop camunda))))))))
