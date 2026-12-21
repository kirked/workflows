;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.restart-test
  "Restart of finished runs over HTTP handlers on H2 and, with Docker, PostgreSQL: results,
   Camunda's errors, history links, the user operation log and that rebuilding
   the projection gives the live tables. Behaviour against Camunda is in differential.restart-test."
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

(def ^:private model
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"urn:test\">
  <bpmn:process id=\"mod\" isExecutable=\"true\" camunda:historyTimeToLive=\"P30D\">
    <bpmn:startEvent id=\"s\"/>
    <bpmn:userTask id=\"A\"/>
    <bpmn:userTask id=\"B\"/>
    <bpmn:serviceTask id=\"AS\" camunda:asyncBefore=\"true\" camunda:type=\"external\" camunda:topic=\"t\"/>
    <bpmn:subProcess id=\"S\">
      <bpmn:startEvent id=\"ss\"/>
      <bpmn:userTask id=\"X\"/>
      <bpmn:userTask id=\"Y\"/>
      <bpmn:endEvent id=\"se\"/>
      <bpmn:sequenceFlow id=\"sf1\" sourceRef=\"ss\" targetRef=\"X\"/>
      <bpmn:sequenceFlow id=\"sf2\" sourceRef=\"X\" targetRef=\"Y\"/>
      <bpmn:sequenceFlow id=\"sf3\" sourceRef=\"Y\" targetRef=\"se\"/>
    </bpmn:subProcess>
    <bpmn:endEvent id=\"e\"/>
    <bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"A\"/>
    <bpmn:sequenceFlow id=\"f2\" sourceRef=\"A\" targetRef=\"B\"/>
    <bpmn:sequenceFlow id=\"f3\" sourceRef=\"B\" targetRef=\"S\"/>
    <bpmn:sequenceFlow id=\"f4\" sourceRef=\"S\" targetRef=\"e\"/>
  </bpmn:process>
</bpmn:definitions>")

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (migrate/migrate! kind ds)
        (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)})
              deploy (deploy/service {:ds ds :kind kind :command command})]
          (f {:ds ds :deploy deploy :handler (routes/handler {:deploy deploy})})))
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


(def ^:private derived
  ["runs" "steps" "variables" "tasks" "participants" "incidents" "jobs" "subscriptions"])

(defn- dump
  [{:keys [ds]}]
  (into {} (for [t derived]
             [t (set (map #(dissoc % :content)
                          (jdbc/execute! ds [(str "SELECT * FROM wf." t)]
                                         {:builder-fn rs/as-unqualified-lower-maps})))])))


(defn- restart
  [env def body]
  (call env :post (str "/process-definition/" def "/restart") body))

(defn- error
  [{:keys [status body]}]
  [status (get body "type") (get body "message")])

(defn- finish
  "Starts and cancels a run; its id."
  [env vars]
  (let [pi (get-in (call env :post "/process-definition/key/mod/start"
                         {:businessKey "bk" :variables vars})
                   [:body "id"])]
    (call env :delete (str "/process-instance/" pi))
    pi))

(defn- definition-id
  [env]
  (get-in (call env :get "/process-definition/key/mod") [:body "id"]))

(deftest restart-runs
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "mod.bpmn" :bytes (.getBytes ^String model)}]})
          (let [d (definition-id env)
                old (finish env {"v" {:value 1 :type "Integer"}})
                ins [{:type "startBeforeActivity" :activityId "B"}]
                open (get-in (call env :post "/process-definition/key/mod/start" {}) [:body "id"])]
            (testing "errors, in Camunda's order"
              (is (= [400 "InvalidRequestException" "Restart instructions cannot be empty: instructions is empty"]
                     (error (restart env d {:processInstanceIds [old] :instructions []}))))
              (is (= [400 "InvalidRequestException" "processInstanceIds is empty"]
                     (error (restart env d {:instructions ins}))))
              (is (= [400 "InvalidRequestException" "Historic process instance cannot be found: historicProcessInstanceId is null"]
                     (error (restart env d {:processInstanceIds ["nope"] :instructions ins}))))
              (is (= [500 "ProcessEngineException"
                      (str "ENGINE-13040 Historic process instance '" open
                           "' cannot be restarted. It is not completed or terminated.")]
                     (error (restart env d {:processInstanceIds [open] :instructions ins}))))
              (is (= [400 "InvalidRequestException"
                      "no deployed process definition found with id 'nope': processDefinition is null"]
                     (error (restart env "nope" {:processInstanceIds [old] :instructions ins})))))
            (testing "a restart"
              (is (= 204 (:status (restart env d {:processInstanceIds [old] :instructions ins}))))
              (let [[n :as news] (filter #(= old (get % "restartedProcessInstanceId"))
                                         (:body (call env :get "/history/process-instance")))]
                (is (= 1 (count news)))
                (is (= "bk" (get n "businessKey")))
                (is (= "B" (get n "startActivityId")))
                (is (= 1 (get-in (call env :get (str "/process-instance/" (get n "id") "/variables/v"))
                                 [:body "value"]))))
              (testing "the operation log"
                (let [ops (:body (call env :get "/history/user-operation?operationType=RestartProcessInstance"))]
                  (is (= #{"nrOfInstances" "async"} (set (map #(get % "property") ops)))))))
            (testing "by query, without a business key"
              (is (= 204 (:status (restart env d {:historicProcessInstanceQuery {:processInstanceId old}
                                                  :withoutBusinessKey true :instructions ins}))))
              (is (some #(and (= old (get % "restartedProcessInstanceId")) (nil? (get % "businessKey")))
                        (:body (call env :get "/history/process-instance")))))
            (testing "rebuilding the projection gives the live tables"
              (let [before (dump env)]
                (proj/rebuild! (:ds env) {})
                (is (= before (dump env)))))))))))

(defn- random-instruction
  [^java.util.Random rnd]
  (let [pick #(nth % (.nextInt rnd (count %)))]
    (case (.nextInt rnd 3)
      0 {:type "startBeforeActivity" :activityId (pick ["A" "B" "AS" "S" "X" "Y" "e"])}
      1 {:type "startAfterActivity" :activityId (pick ["s" "A" "B" "AS" "ss" "X"])}
      2 {:type "startTransition" :transitionId (pick ["f1" "f2" "f3" "f4" "sf2"])})))

(deftest random-restarts-rebuild
  (with-env :h2
    (fn [env]
      (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "mod.bpmn" :bytes (.getBytes ^String model)}]})
      (let [rnd (java.util.Random. 7)
            d (definition-id env)
            pis (atom (vec (repeatedly 4 #(finish env {"v" {:value 1 :type "Integer"}}))))
            accepted (atom 0)]
        (dotimes [_ 40]
          (let [ids (distinct (repeatedly (inc (.nextInt rnd 2)) #(nth @pis (.nextInt rnd (count @pis)))))
                r (restart env d {:processInstanceIds ids
                                  :initialVariables (.nextBoolean rnd)
                                  :withoutBusinessKey (.nextBoolean rnd)
                                  :instructions (vec (repeatedly (inc (.nextInt rnd 2)) #(random-instruction rnd)))})]
            (is (contains? #{204 400 500} (:status r)) (pr-str r))
            (when (= 204 (:status r))
              (swap! accepted inc)
              (doseq [h (:body (call env :get "/history/process-instance"))
                      :let [id (get h "id")]
                      :when (and (not (some #{id} @pis)) (get h "endTime"))]
                (swap! pis conj id)))))
        (is (< 5 @accepted))
        (testing "rebuilding the projection gives the live tables"
          (let [before (dump env)]
            (proj/rebuild! (:ds env) {})
            (is (= before (dump env)))))
        (testing "every stream keeps its hash chain"
          (doseq [h (:body (call env :get "/history/process-instance"))
                  :let [run-id (java.util.UUID/fromString (get h "id"))
                        st (events/store :h2)
                        period (:period (events/find-run st (:ds env) run-id))
                        es (events/stream-events st (:ds env) period run-id)]]
            (is (:ok (chain/verify-stream es)) (pr-str (chain/verify-stream es)))))))))
