;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.modification-test
  "Process instance modification over HTTP handlers on H2 and, with Docker, PostgreSQL: results,
   Camunda's errors, the activity instance tree, the user operation log and that rebuilding the
   projection gives the live tables. Behaviour against Camunda is in differential.modification-test."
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

(defn- instance-id
  [env activity pi]
  (letfn [(find-in [n] (or (when (= activity (get n "activityId")) (get n "id"))
                           (some find-in (get n "childActivityInstances"))
                           (some find-in (get n "childTransitionInstances"))))]
    (find-in (:body (call env :get (str "/process-instance/" pi "/activity-instances"))))))

(defn- modify
  [env pi body]
  (call env :post (str "/process-instance/" pi "/modification") body))

(defn- error
  [{:keys [status body]}]
  [status (get body "type") (get body "message")])

(deftest modification
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "mod.bpmn" :bytes (.getBytes ^String model)}]})
          (let [pi (get-in (call env :post "/process-definition/key/mod/start" {}) [:body "id"])]
            (is (= ["A"] (tree env pi)))
            (testing "start before, with variables"
              (is (= 204 (:status (modify env pi {:annotation "note"
                                                  :instructions [{:type "startBeforeActivity" :activityId "Y"
                                                                  :variables {"v" {:value 1 :type "Integer"}
                                                                              "w" {:value "x" :local true}}}]}))))
              (is (= ["A" "S" "Y"] (tree env pi)))
              (is (= 1 (get-in (call env :get (str "/process-instance/" pi "/variables/v")) [:body "value"]))))
            (testing "a transition instance and its cancellation"
              (is (= 204 (:status (modify env pi {:instructions [{:type "startBeforeActivity" :activityId "AS"}]}))))
              (is (= [:t "AS"] (last (tree env pi))))
              (let [t (instance-id env "AS" pi)]
                (is (= 204 (:status (modify env pi {:instructions [{:type "cancel" :transitionInstanceId t}]}))))
                (is (= ["A" "S" "Y"] (tree env pi)))))
            (testing "cancelling the only child climbs to the scope"
              (is (= 204 (:status (modify env pi {:instructions [{:type "cancel" :activityInstanceId (instance-id env "Y" pi)}]}))))
              (is (= ["A"] (tree env pi))))
            (testing "errors"
              (is (= [400 "NotValidException"
                      (str "Cannot perform instruction: Start before activity 'zz'; Element 'zz' does not exist in process '"
                           (get-in (call env :get (str "/process-instance/" pi)) [:body "definitionId"])
                           "': element is null")]
                     (error (modify env pi {:instructions [{:type "startBeforeActivity" :activityId "zz"}]}))))
              (is (= [400 "InvalidRequestException" "For instruction type 'startBeforeActivity': 'activityId' must be set"]
                     (error (modify env pi {:instructions [{:type "startBeforeActivity"}]}))))
              (is (= [500 "ProcessEngineException" "Cannot start after activity e; activity has no outgoing sequence flow to take"]
                     (error (modify env pi {:instructions [{:type "startAfterActivity" :activityId "e"}]}))))
              (is (= 204 (:status (modify env pi {:instructions []}))))
              (is (= ["A"] (tree env pi)) "a failed modification changes nothing"))
            (testing "user operation log"
              (let [ops (:body (call env :get (str "/history/user-operation?processInstanceId=" pi)))]
                (is (= (concat ["Create"] (repeat 4 "ModifyProcessInstance"))
                       (map #(get % "operationType") (sort-by #(get % "timestamp") ops))))
                (is (some #(= "note" (get % "annotation")) ops))))
            (testing "rebuilding the projection gives the live tables"
              (let [before (dump env)]
                (proj/rebuild! (:ds env) {})
                (is (= before (dump env)))))
            (testing "cancelling everything ends the instance"
              (is (= 204 (:status (modify env pi {:instructions [{:type "cancel" :activityId "A"}]}))))
              (is (= 404 (:status (call env :get (str "/process-instance/" pi "/activity-instances")))))
              (is (= "EXTERNALLY_TERMINATED"
                     (get-in (call env :get (str "/history/process-instance/" pi)) [:body "state"]))))
            (testing "an unknown instance"
              (is (= [500 "ProcessEngineException"
                      "ENGINE-13036 Process instance 'nope' cannot be modified. The process instance does not exist"]
                     (error (modify env "nope" {:instructions [{:type "cancel" :activityId "A"}]})))))))))))

(defn- tokens
  [env pi]
  (letfn [(ids [n] (concat (keep #(get % "id") (get n "childActivityInstances"))
                           (keep #(get % "id") (get n "childTransitionInstances"))
                           (mapcat ids (get n "childActivityInstances"))))]
    (vec (ids (:body (call env :get (str "/process-instance/" pi "/activity-instances")))))))

(defn- random-instruction
  [env ^java.util.Random rnd pi]
  (let [pick #(nth % (.nextInt rnd (count %)))
        elements ["A" "B" "AS" "S" "X" "Y" "e"]
        live (tokens env pi)]
    (case (.nextInt rnd 6)
      0 {:type "startBeforeActivity" :activityId (pick elements)}
      1 {:type "startAfterActivity" :activityId (pick elements)}
      2 {:type "startTransition" :transitionId (pick ["f1" "f2" "f3" "f4" "sf2"])}
      3 {:type "cancel" :activityId (pick elements)}
      4 (if (seq live)
          {:type "cancel" :activityInstanceId (pick live)}
          {:type "startBeforeActivity" :activityId "A"})
      5 {:type "startBeforeActivity" :activityId (pick elements)
         :variables {"r" {:value (.nextInt rnd 100) :type "Integer"}}})))

(deftest random-modifications-rebuild
  (with-env :h2
    (fn [env]
      (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "mod.bpmn" :bytes (.getBytes ^String model)}]})
      (let [rnd (java.util.Random. 42)
            pis (doall (for [_ (range 6)]
                         (get-in (call env :post "/process-definition/key/mod/start" {}) [:body "id"])))
            accepted (atom 0)]
        (doseq [_ (range 120)
                :let [pi (nth pis (.nextInt rnd (count pis)))]
                :when (= 200 (:status (call env :get (str "/process-instance/" pi "/activity-instances"))))]
          (let [n (inc (.nextInt rnd 2))
                ins (vec (repeatedly n #(random-instruction env rnd pi)))
                r (modify env pi {:instructions ins})]
            (is (contains? #{204 400 500} (:status r)) (pr-str ins r))
            (when (= 204 (:status r)) (swap! accepted inc))))
        (is (< 20 @accepted))
        (testing "rebuilding the projection gives the live tables"
          (let [before (dump env)]
            (proj/rebuild! (:ds env) {})
            (is (= before (dump env)))))
        (testing "every stream keeps its hash chain"
          (doseq [pi pis
                  :let [run-id (java.util.UUID/fromString pi)
                        st (events/store :h2)
                        period (:period (events/find-run st (:ds env) run-id))
                        es (events/stream-events st (:ds env) period run-id)]]
            (is (:ok (chain/verify-stream es)) (pr-str (chain/verify-stream es)))))))))
