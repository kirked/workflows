;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.decisions-test
  "Decision definition and decision requirements endpoints, decision history rows and their
   rebuild, on H2 and, with Docker, PostgreSQL. Authorization is checked with wf.authz.context."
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
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)))

(defn- decision
  [id attrs body]
  (str "<decision id=\"" id "\" name=\"D " id "\" camunda:historyTimeToLive=\"5\"" attrs ">" body "</decision>"))

(def ^:private graph
  (str "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/dmn\" id=\"g\" name=\"Graph\" namespace=\"urn:g\">"
       (decision "base" " camunda:versionTag=\"v1\""
                 "<variable name=\"base\"/><literalExpression><text>x + 1</text></literalExpression>")
       (decision "top" ""
                 (str "<informationRequirement><requiredDecision href=\"#base\"/></informationRequirement>"
                      "<decisionTable><input id=\"i\" label=\"In\"><inputExpression><text>base</text></inputExpression></input>"
                      "<output id=\"o\" name=\"o\" typeRef=\"string\"/>"
                      "<rule id=\"r1\"><inputEntry><text>&gt; 1</text></inputEntry>"
                      "<outputEntry><text>\"big\"</text></outputEntry></rule></decisionTable>"))
       "</definitions>"))

(def ^:private process
  (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"d\" targetNamespace=\"n\">"
       "<process id=\"p\" isExecutable=\"true\" camunda:historyTimeToLive=\"5\">"
       "<startEvent id=\"s\"/><sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"rule\"/>"
       "<businessRuleTask id=\"rule\" camunda:decisionRef=\"top\" camunda:resultVariable=\"r\"/>"
       "<sequenceFlow id=\"f2\" sourceRef=\"rule\" targetRef=\"wait\"/>"
       "<receiveTask id=\"wait\"/></process></definitions>"))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (if (= :postgres kind)
                         (doto (com.zaxxer.hikari.HikariDataSource.)
                           (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg))
                           (.setPassword (:db/password cfg)) (.setMaximumPoolSize 8)
                           (.setConnectionInitSql "SET ROLE wf_service"))
                         (datasource/open (assoc cfg :db/pool {:max-size 8})))]
          (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)})
                svc (deploy/service {:ds ds :kind kind :command command})]
            (f {:handler (routes/handler {:compat? true :deploy svc}) :admin admin}))))
      (finally (stop)))))

(defn- send!
  [{:keys [handler]} method uri & [body content-type]]
  (let [[uri query] (str/split uri #"\?" 2)
        text (cond (string? body) body body (json/write-json-str body))
        resp (handler {:request-method method :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80
                       :headers (if text {"content-type" (or content-type "application/json")} {})
                       :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
        b (:body resp)
        b (if (instance? java.io.InputStream b) (slurp b) b)]
    [(:status resp) (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b) b)]))

(defn- deploy!
  [env files]
  (let [b "xxBOUNDARYxx"
        body (str (str/join (for [[n content] files]
                              (str "--" b "\r\nContent-Disposition: form-data; name=\"" n
                                   "\"; filename=\"" n "\"\r\n\r\n" content "\r\n")))
                  "--" b "--\r\n")
        [status r] (send! env :post "/engine-rest/deployment/create" body
                          (str "multipart/form-data; boundary=" b))]
    (assert (= 200 status) (pr-str r))
    r))

(defn- rows
  [{:keys [admin]}]
  (jdbc/execute! admin [(str "SELECT period, decision_id, parent_id, run_id, definition_id, step_id,"
                             " process_step_id, stream_id, seq, user_id, evaluated_at"
                             " FROM wf.decisions ORDER BY decision_id")]
                 {:builder-fn rs/as-unqualified-lower-maps}))

(deftest decision-endpoints
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy! env [["g.dmn" graph] ["p.bpmn" process]])
          (testing "lists"
            (let [[st ds] (send! env :get "/engine-rest/decision-definition?sortBy=key&sortOrder=asc")
                  [_ top] ds
                  [_ [drd]] (send! env :get "/engine-rest/decision-requirements-definition")]
              (is (= 200 st))
              (is (= ["base" "top"] (mapv #(get % "key") ds)))
              (is (= {"category" "urn:g" "resource" "g.dmn" "historyTimeToLive" 5 "versionTag" nil
                      "decisionRequirementsDefinitionKey" "g" "version" 1 "name" "D top"}
                     (select-keys top ["category" "resource" "historyTimeToLive" "versionTag"
                                       "decisionRequirementsDefinitionKey" "version" "name"])))
              (is (= (get drd "id") (get top "decisionRequirementsDefinitionId")))
              (is (= ["g" "Graph"] [(get drd "key") (get drd "name")]))
              (is (= [200 {"count" 1}]
                     (send! env :get "/engine-rest/decision-definition/count?versionTag=v1&latestVersion=true")))
              (is (= [200 {"count" 2}]
                     (send! env :get (str "/engine-rest/decision-definition/count?decisionRequirementsDefinitionId="
                                          (get drd "id")))))))
          (testing "one"
            (let [[_ d] (send! env :get "/engine-rest/decision-definition/key/top")
                  id (get d "id")]
              (is (= d (second (send! env :get (str "/engine-rest/decision-definition/" id)))))
              (is (= {"id" id "dmnXml" graph}
                     (second (send! env :get (str "/engine-rest/decision-definition/" id "/xml")))))
              (is (= 204 (first (send! env :get "/engine-rest/decision-definition/key/top/diagram"))))
              (is (= 204 (first (send! env :get "/engine-rest/decision-requirements-definition/key/g/diagram"))))
              (is (= graph (get (second (send! env :get "/engine-rest/decision-requirements-definition/key/g/xml"))
                                "dmnXml")))
              (is (= [404 "No matching decision definition with key: zz and no tenant-id"]
                     (let [[st b] (send! env :get "/engine-rest/decision-definition/key/zz")]
                       [st (get b "message")])))
              (is (= 404 (first (send! env :get "/engine-rest/decision-definition/zz"))))
              (is (= 400 (first (send! env :get "/engine-rest/decision-requirements-definition/zz"))))))
          (testing "evaluate"
            (is (= [200 [{"o" {"type" "String" "value" "big" "valueInfo" {}}}]]
                   (send! env :post "/engine-rest/decision-definition/key/top/evaluate"
                          {:variables {:x {:value 1}}})))
            (is (= [200 [{"base" {"type" nil "value" 6 "valueInfo" nil}}]]
                   (send! env :post "/engine-rest/decision-definition/key/base/evaluate"
                          {:variables {:x {:value 5 :type "Integer"}}})))
            (is (= 400 (first (send! env :post "/engine-rest/decision-definition/key/base/evaluate"
                                     {:variables {:x {:value "q" :type "Integer"}}})))))
          (testing "business rule task and history rows"
            (is (= 200 (first (send! env :post "/engine-rest/process-definition/key/p/start"
                                     {:variables {:x {:value 1}}}))))
            (let [rs (rows env)
                  by-run (group-by (comp some? :run_id) rs)]
              (is (= 5 (count rs)))
              (is (= [3 2] [(count (by-run false)) (count (by-run true))]))
              (is (= ["rule" "rule"] (map :process_step_id (by-run true))))
              (is (every? :step_id (by-run true)))
              (is (= 2 (count (filter :parent_id rs))))
              (testing "native read"
                (let [id (:decision_id (first (filter :parent_id (by-run true))))
                      [st d] (send! env :get (str "/api/decisions/" id))]
                  (is (= 200 st))
                  (is (= "base" (get d "decision-key")))
                  (is (= [{"name" "base" "value" {"type" "long" "value" 2}}] (get d "outputs")))))
              (testing "rebuild"
                (proj/rebuild! (:admin env) {})
                (is (= rs (rows env))))))
          (testing "history time to live"
            (let [put #(send! env :put "/engine-rest/decision-definition/key/top/history-time-to-live" %)
                  ttl #(get (second (send! env :get "/engine-rest/decision-definition/key/top"))
                            "historyTimeToLive")]
              (is (= 204 (first (put {:historyTimeToLive 9}))))
              (is (= 9 (ttl)))
              (is (= 204 (first (put {:historyTimeToLive "7"}))))
              (is (= [400 400 400] (map (comp first put) [{} {:historyTimeToLive -1} {:historyTimeToLive "P1D"}])))
              (proj/rebuild! (:admin env) {})
              (is (= 7 (ttl))))))))))
