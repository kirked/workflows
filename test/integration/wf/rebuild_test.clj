;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.rebuild-test
  "The `rebuild` subcommand (wf.projection/rebuild-command) on H2 and, with Docker, PostgreSQL:
   derived tables equal the live ones after a rebuild, also after damage, scoped rebuilds, and
   the refusal while a node seems to be serving the database."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.notify :as notify]
            [wf.store.test-db :as test-db]
            [wf.system :as system])
  (:import (java.io ByteArrayInputStream)
           (java.time OffsetDateTime)))

(def ^:private model
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"urn:test\">
  <bpmn:process id=\"reb\" isExecutable=\"true\" camunda:historyTimeToLive=\"P30D\">
    <bpmn:startEvent id=\"s\"/>
    <bpmn:userTask id=\"A\" camunda:candidateGroups=\"g1\"/>
    <bpmn:serviceTask id=\"AS\" camunda:asyncBefore=\"true\" camunda:type=\"external\" camunda:topic=\"t\"/>
    <bpmn:endEvent id=\"e\"/>
    <bpmn:boundaryEvent id=\"T\" attachedToRef=\"A\"><bpmn:timerEventDefinition><bpmn:timeDuration>PT1H</bpmn:timeDuration></bpmn:timerEventDefinition></bpmn:boundaryEvent>
    <bpmn:endEvent id=\"e2\"/>
    <bpmn:sequenceFlow id=\"f4\" sourceRef=\"T\" targetRef=\"e2\"/>
    <bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"A\"/>
    <bpmn:sequenceFlow id=\"f2\" sourceRef=\"A\" targetRef=\"AS\"/>
    <bpmn:sequenceFlow id=\"f3\" sourceRef=\"AS\" targetRef=\"e\"/>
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
          (f {:ds ds :cfg cfg :deploy deploy :handler (routes/handler {:compat? true :deploy deploy})})))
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
  ["deployments" "definitions" "runs" "steps" "variables" "tasks" "participants" "incidents"
   "jobs" "subscriptions"])

(defn- dump
  [{:keys [ds]}]
  (into {} (for [t derived]
             [t (set (map #(dissoc % :content)
                          (jdbc/execute! ds [(str "SELECT * FROM wf." t)]
                                         {:builder-fn rs/as-unqualified-lower-maps})))])))

(defn- start
  [env vars]
  (get-in (call env :post "/process-definition/key/reb/start" {:variables vars}) [:body "id"]))

(defn- run-command
  [env opts]
  (let [lines (atom [])
        code (proj/rebuild-command (:ds env) opts #(swap! lines conj %))]
    {:code code :lines @lines}))

(defn- scenario!
  [env]
  (deploy/deploy! (:deploy env) {:name "m" :resources [{:name "reb.bpmn" :bytes (.getBytes ^String model)}]})
  (let [a (start env {"v" {:value 1 :type "Integer"} "s" {:value "text" :type "String"}})
        b (start env {})
        c (start env {"w" {:value true :type "Boolean"}})]
    (call env :delete (str "/process-instance/" c))
    {:a a :b b :c c}))

(deftest rebuild-gives-the-live-tables
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (let [{:keys [a]} (scenario! env)
                before (dump env)]
            (is (seq (get before "runs")))
            (is (seq (get before "tasks")))
            (testing "everything"
              (let [{:keys [code lines]} (run-command env {})]
                (is (= 0 code))
                (is (re-find #"^rebuilt \d+ streams, \d+ events$" (last lines)))
                (is (= before (dump env)))))
            (testing "after damage to the derived tables"
              (jdbc/execute! (:ds env) ["DELETE FROM wf.steps"])
              (jdbc/execute! (:ds env) ["UPDATE wf.tasks SET assignee = 'zed'"])
              (is (not= before (dump env)))
              (is (= 0 (:code (run-command env {}))))
              (is (= before (dump env))))
            (testing "one stream and one run tree"
              (is (= 0 (:code (run-command env {:stream-id (parse-uuid a)}))))
              (is (= 0 (:code (run-command env {:root-id (parse-uuid a)}))))
              (is (= before (dump env))))
            (testing "a stream with no events is reported"
              (let [{:keys [code lines]} (run-command env {:stream-id (random-uuid)})]
                (is (= 1 code))
                (is (re-find #"no events for stream" (last lines)))
                (is (= before (dump env)))))))))))

(deftest rebuild-refuses-while-a-node-seems-to-serve
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (scenario! env)
          (let [before (dump env)]
            (testing "an unexpired job lock"
              (let [n (jdbc/execute-one! (:ds env) ["UPDATE wf.jobs SET lock_owner = 'node', lock_until = ?"
                                                    (.plusHours (OffsetDateTime/now) 1)])]
                (is (pos? (::jdbc/update-count n)) "the scenario has a job")
                (is (pos? (:locked-jobs (proj/service-active (:ds env)))))
                (let [{:keys [code lines]} (run-command env {})]
                  (is (= 1 code))
                  (is (re-find #"stop the service, or pass --force" (last lines))))
                (testing "--force goes on"
                  (is (= 0 (:code (run-command env {:force? true}))))
                  (is (= (dissoc before "jobs") (dissoc (dump env) "jobs"))))
                (jdbc/execute! (:ds env) ["UPDATE wf.jobs SET lock_owner = NULL, lock_until = NULL"])))
            (when (= :postgres kind)
              (testing "a session listening for jobs"
                (is (zero? (:listeners (proj/service-active (:ds env)))))
                (let [stop (notify/listen! (:cfg env) (fn []))]
                  (try
                    (Thread/sleep 500)
                    (is (pos? (:listeners (proj/service-active (:ds env)))))
                    (is (= 1 (:code (run-command env {}))))
                    (is (= 0 (:code (run-command env {:force? true}))))
                    (finally (stop)))))))
          (testing "a failure leaves the tables as they were"
            (let [before (dump env)]
              (with-redefs [proj/rebuild! (fn [_ _] (throw (ex-info "boom" {})))]
                (let [{:keys [code lines]} (run-command env {})]
                  (is (= 1 code))
                  (is (re-find #"nothing was changed: boom" (last lines)))))
              (is (= before (dump env))))))))))

(deftest rebuild-in-one-transaction-rolls-back
  (with-env :h2
    (fn [env]
      (scenario! env)
      (let [before (dump env)
            boom (fn [_ _ _] (throw (ex-info "stream failed" {})))]
        (with-redefs [wf.projection/project! boom]
          (is (thrown? Exception (proj/rebuild! (:ds env) {}))))
        (is (= before (dump env)) "the clearing was rolled back")))))

(deftest command-line
  (is (= {} (system/rebuild-opts [])))
  (is (= {:force? true} (system/rebuild-opts ["--force"])))
  (let [id (random-uuid)]
    (is (= {:stream-id id :force? true} (system/rebuild-opts ["--stream" (str id) "--force"])))
    (is (= {:root-id id} (system/rebuild-opts ["--root" (str id)])))
    (is (nil? (system/rebuild-opts ["--stream" (str id) "--root" (str id)]))))
  (doseq [bad [["--stream"] ["--stream" "nope"] ["--bogus"] ["extra"]]]
    (is (nil? (system/rebuild-opts bad)) (pr-str bad)))
  (is (= 64 (system/run ["rebuild" "--bogus"]))))
