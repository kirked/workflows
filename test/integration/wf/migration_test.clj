;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.migration-test
  "Process instance migration over HTTP handlers on H2 and, with Docker, PostgreSQL: plan
   generation and validation, execution, Camunda's errors, the rows that follow the instances, and
   that rebuilding the projection gives the live tables. The native :run/migrate and :run/modify
   commands are here too. Behaviour against Camunda is in differential.migration-test."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (migrate/migrate! kind ds)
        (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)})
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
  ["runs" "steps" "variables" "tasks" "participants" "incidents" "jobs" "subscriptions"])

(defn- dump
  [{:keys [ds]}]
  (into {} (for [t derived]
             [t (set (map #(dissoc % :content)
                          (jdbc/execute! ds [(str "SELECT * FROM wf." t)]
                                         {:builder-fn rs/as-unqualified-lower-maps})))])))

(defn- tree
  "Activity ids of an instance in tree order, transitions as [:t id]."
  [env pi]
  (let [walk (fn walk [n]
               (concat (mapcat (fn [c] (cons (get c "activityId") (walk c))) (get n "childActivityInstances"))
                       (map (fn [t] [:t (get t "activityId")]) (get n "childTransitionInstances"))))]
    (vec (walk (:body (call env :get (str "/process-instance/" pi "/activity-instances")))))))

(defn- error
  [{:keys [status body]}]
  [status (get body "type") (get body "message")])

(defn- bpmn
  [body]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"urn:test\">
  <bpmn:message id=\"M1\" name=\"old\"/><bpmn:message id=\"M2\" name=\"new\"/>
  <bpmn:process id=\"mig\" isExecutable=\"true\" camunda:historyTimeToLive=\"P30D\">" body "</bpmn:process></bpmn:definitions>"))

(def ^:private v1
  (bpmn "<bpmn:startEvent id=\"s\"/>
    <bpmn:userTask id=\"A\"/>
    <bpmn:boundaryEvent id=\"bm\" attachedToRef=\"A\"><bpmn:messageEventDefinition messageRef=\"M1\"/></bpmn:boundaryEvent>
    <bpmn:boundaryEvent id=\"bt\" attachedToRef=\"A\"><bpmn:timerEventDefinition><bpmn:timeDuration>PT1H</bpmn:timeDuration></bpmn:timerEventDefinition></bpmn:boundaryEvent>
    <bpmn:serviceTask id=\"AS\" camunda:asyncBefore=\"true\" camunda:type=\"external\" camunda:topic=\"t\"/>
    <bpmn:endEvent id=\"e\"/><bpmn:endEvent id=\"be\"/>
    <bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"A\"/>
    <bpmn:sequenceFlow id=\"f2\" sourceRef=\"A\" targetRef=\"AS\"/>
    <bpmn:sequenceFlow id=\"f3\" sourceRef=\"AS\" targetRef=\"e\"/>
    <bpmn:sequenceFlow id=\"f4\" sourceRef=\"bm\" targetRef=\"be\"/>
    <bpmn:sequenceFlow id=\"f5\" sourceRef=\"bt\" targetRef=\"be\"/>"))

;; A moves into a new sub-process W, the message and the timer change
(def ^:private v2
  (bpmn "<bpmn:startEvent id=\"s\"/>
    <bpmn:subProcess id=\"W\"><bpmn:startEvent id=\"ws\"/><bpmn:userTask id=\"A\"/><bpmn:endEvent id=\"we\"/>
      <bpmn:sequenceFlow id=\"w1\" sourceRef=\"ws\" targetRef=\"A\"/><bpmn:sequenceFlow id=\"w2\" sourceRef=\"A\" targetRef=\"we\"/>
    <bpmn:boundaryEvent id=\"bm\" attachedToRef=\"A\"><bpmn:messageEventDefinition messageRef=\"M2\"/></bpmn:boundaryEvent>
    </bpmn:subProcess>
    <bpmn:boundaryEvent id=\"bt2\" attachedToRef=\"W\"><bpmn:timerEventDefinition><bpmn:timeDuration>PT2H</bpmn:timeDuration></bpmn:timerEventDefinition></bpmn:boundaryEvent>
    <bpmn:serviceTask id=\"AS\" camunda:asyncBefore=\"true\" camunda:type=\"external\" camunda:topic=\"t\"/>
    <bpmn:endEvent id=\"e\"/><bpmn:endEvent id=\"be\"/>
    <bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"W\"/>
    <bpmn:sequenceFlow id=\"f2\" sourceRef=\"W\" targetRef=\"AS\"/>
    <bpmn:sequenceFlow id=\"f3\" sourceRef=\"AS\" targetRef=\"e\"/>
    <bpmn:sequenceFlow id=\"f5\" sourceRef=\"bt2\" targetRef=\"be\"/>"))

(defn- deploy-both!
  [env]
  (doseq [m [v1 v2]]
    (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "mig.bpmn" :bytes (.getBytes ^String m)}]})))

(defn- definition-ids
  [env]
  (let [ds (:body (call env :get "/process-definition?key=mig&sortBy=version&sortOrder=asc"))]
    (mapv #(get % "id") ds)))

(defn- rows
  [env table pi]
  (->> (jdbc/execute! (:ds env) [(str "SELECT * FROM wf." table " WHERE run_id = ?") (java.util.UUID/fromString pi)]
                      {:builder-fn rs/as-unqualified-lower-maps})
       (filter #(or (not (contains? % :open)) (:open %)))))

(deftest migration
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy-both! env)
          (let [[d1 d2] (definition-ids env)
                pi (get-in (call env :post (str "/process-definition/" d1 "/start") {}) [:body "id"])
                pi2 (get-in (call env :post (str "/process-definition/" d1 "/start") {}) [:body "id"])
                plan {:sourceProcessDefinitionId d1 :targetProcessDefinitionId d2
                      :instructions [{:sourceActivityIds ["A"] :targetActivityIds ["A"]}
                                     {:sourceActivityIds ["AS"] :targetActivityIds ["AS"]}
                                     {:sourceActivityIds ["bm"] :targetActivityIds ["bm"]}]}]
            (testing "generate"
              (let [{:keys [status body]} (call env :post "/migration/generate"
                                                {:sourceProcessDefinitionId d1 :targetProcessDefinitionId d2
                                                 :updateEventTriggers true})]
                (is (= 200 status))
                (is (= [["AS" false]]
                       (sort (map (juxt #(first (get % "sourceActivityIds")) #(get % "updateEventTrigger"))
                                  (get body "instructions")))))
                (is (nil? (get body "variables")))))
            (testing "validate"
              (is (= {"instructionReports" [] "variableReports" {}}
                     (:body (call env :post "/migration/validate" plan))))
              (let [bad (assoc plan :instructions [{:sourceActivityIds ["A"] :targetActivityIds ["we"]}
                                                   {:sourceActivityIds ["zz"] :targetActivityIds ["A"]}])
                    r (:body (call env :post "/migration/validate" bad))]
                (is (= [["Activities have incompatible types (UserTaskActivityBehavior is not compatible with NoneEndEventActivityBehavior)"]
                        ["Source activity 'zz' does not exist"]]
                       (map #(get % "failures") (get r "instructionReports"))))))
            (testing "errors"
              (is (= [400 "MigrationPlanValidationException"]
                     (take 2 (error (call env :post "/migration/execute"
                                          {:migrationPlan (assoc plan :instructions [{:sourceActivityIds ["zz"] :targetActivityIds ["A"]}])
                                           :processInstanceIds [pi]})))))
              (is (= [400 "BadUserRequestException" "Process instance ids cannot empty: process instance ids is empty"]
                     (error (call env :post "/migration/execute" {:migrationPlan plan :processInstanceIds []}))))
              (is (= [400 "InvalidRequestException" "ENGINE-23008 Source process definition with id 'nope' does not exist"]
                     (error (call env :post "/migration/execute"
                                  {:migrationPlan (assoc plan :sourceProcessDefinitionId "nope") :processInstanceIds [pi]}))))
              (is (= [500 "ProcessEngineException" "ENGINE-23003 Process instance 'nope' cannot be migrated. The process instance does not exist"]
                     (error (call env :post "/migration/execute" {:migrationPlan plan :processInstanceIds ["nope"]}))))
              (let [r (call env :post "/migration/execute"
                            {:migrationPlan (assoc plan :instructions [{:sourceActivityIds ["AS"] :targetActivityIds ["AS"]}])
                             :processInstanceIds [pi]})]
                (is (= [400 "MigratingProcessInstanceValidationException"] (take 2 (error r))))
                (is (re-find #"There is no migration instruction" (get-in r [:body "message"])))
                (is (= "A" (get-in r [:body "validationReport" "activityInstanceValidationReports" 0 "sourceScopeId"]))))
              (is (= ["A"] (tree env pi)) "a rejected migration changes nothing"))
            (testing "execute"
              (let [task-before (get (first (:body (call env :get (str "/task?processInstanceId=" pi)))) "id")]
                (is (= 204 (:status (call env :post "/migration/execute"
                                          {:migrationPlan plan :processInstanceIds [pi]}))))
                (is (= ["W" "A"] (tree env pi)))
                (let [t (first (:body (call env :get (str "/task?processInstanceId=" pi))))]
                  (is (= task-before (get t "id")) "tasks keep their ids")
                  (is (= d2 (get t "processDefinitionId"))))
                (is (= d2 (get-in (call env :get (str "/process-instance/" pi)) [:body "definitionId"])))
                (is (= ["old"] (map :name (rows env "subscriptions" pi))) "triggers stay without updateEventTrigger")
                (is (= ["bt2"] (map :process_step_id (rows env "jobs" pi))) "the timer of the new boundary")
                (is (= ["A" "W" "bm" "bt2"] (sort (map :process_step_id (rows env "steps" pi)))))))
            (testing "with updated trigger, suspended, by query"
              (call env :put (str "/process-instance/" pi2 "/suspended") {:suspended true})
              (is (= 204 (:status (call env :post "/migration/execute"
                                        {:migrationPlan (update plan :instructions
                                                                (fn [is] (mapv #(cond-> % (= ["bm"] (:sourceActivityIds %)) (assoc :updateEventTrigger true)) is)))
                                         :processInstanceQuery {:processDefinitionId d1}}))))
              (is (= ["new"] (map :name (rows env "subscriptions" pi2)))))
            (testing "migrating again back is rejected as the definition no longer matches"
              (is (= 500 (:status (call env :post "/migration/execute" {:migrationPlan plan :processInstanceIds [pi]})))))
            (testing "rebuilding the projection gives the live tables"
              (let [before (dump env)]
                (proj/rebuild! (:ds env) {})
                (is (= before (dump env)))))
            (testing "hash chains"
              (doseq [p [pi pi2]
                      :let [run-id (java.util.UUID/fromString p)
                            st (events/store kind)
                            period (:period (events/find-run st (:ds env) run-id))]]
                (is (:ok (chain/verify-stream (events/stream-events st (:ds env) period run-id))))))
            (testing "finishing the migrated instance"
              (let [t (first (:body (call env :get (str "/task?processInstanceId=" pi))))]
                (is (= 204 (:status (call env :post (str "/task/" (get t "id") "/complete") {}))))
                (is (= [[:t "AS"]] (tree env pi)))))))))))

(defn- ncall
  [env body]
  (let [text (json/write-json-str body)
        resp ((:handler env) {:request-method :post :uri "/api/commands" :scheme :http
                              :server-name "localhost" :server-port 80
                              :headers {"content-type" "application/json" "accept" "application/json"}
                              :body (ByteArrayInputStream. (.getBytes ^String text "UTF-8"))})
        b (:body resp)
        b (if (instance? java.io.InputStream b) (slurp b) b)]
    [(:status resp) (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b) b)]))

(deftest native-modify-and-migrate
  (with-env :h2
    (fn [env]
      (deploy-both! env)
      (let [[d1 d2] (definition-ids env)
            pi (get-in (call env :post (str "/process-definition/" d1 "/start") {}) [:body "id"])]
        (testing "run/modify"
          (is (= 200 (first (ncall env {:command "run/modify" :run-id pi
                                        :instructions [{:kind "start-before" :element-id "AS"}]}))))
          (is (= ["A" [:t "AS"]] (tree env pi)))
          (let [[st b] (ncall env {:command "run/modify" :run-id pi
                                   :instructions [{:kind "start-before" :element-id "zz"}]})]
            (is (= 400 st))
            (is (= "engine/modification" (get b "error"))))
          (is (= 404 (first (ncall env {:command "run/modify" :run-id (str (java.util.UUID/randomUUID))
                                        :instructions [{:kind "start-before" :element-id "A"}]})))))
        (testing "run/migrate"
          (let [r (ncall env {:command "run/migrate" :run-id pi :definition {:id (last (str/split d2 #":"))}
                              :instructions [{:source "A" :target "A"} {:source "AS" :target "AS"}]})]
            (is (= 200 (first r)) (pr-str r)))
          (is (= ["W" "A" [:t "AS"]] (tree env pi)))
          (is (= 400 (first (ncall env {:command "run/migrate" :run-id pi :definition {:id (last (str/split d1 #":"))}
                                        :instructions [{:source "A" :target "A"}]})))))
        (testing "the native commands leave rebuildable tables"
          (let [before (dump env)]
            (proj/rebuild! (:ds env) {})
            (is (= before (dump env)))))))))
