;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.task-query-test
  "Task queries and saved filters over HTTP handlers on H2 and, with Docker, PostgreSQL.
   Behaviour against Camunda is in differential.task-query-test."
  (:require [charred.api :as json]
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

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
        (migrate/migrate! kind ds)
        (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)})
              deploy (deploy/service {:ds ds :kind kind :command command})]
          (f {:ds ds :handler (routes/handler {:compat? true :deploy deploy})})))
      (finally (stop)))))

(defn- call
  ([env method uri] (call env method uri nil nil))
  ([env method uri body] (call env method uri body nil))
  ([{:keys [handler]} method uri body query]
   (let [text (when body (json/write-json-str body))
         resp (handler {:request-method method :uri (str "/engine-rest" uri) :query-string query
                        :scheme :http :server-name "localhost" :server-port 80
                        :headers (if text {"content-type" "application/json"} {})
                        :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
         b (:body resp)
         b (if (instance? java.io.InputStream b) (slurp b) b)]
     {:status (:status resp)
      :body (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b) b)})))

(defn- rows
  [env sql]
  (jdbc/execute! (:ds env) [sql] {:builder-fn rs/as-unqualified-lower-maps}))

(defn- ids
  [resp]
  (mapv #(get % "id") (:body resp)))

(defn- seed!
  [env]
  (doseq [t [{:id "t1" :name "Alpha" :assignee "ann" :priority 1 :description "First task"
              :due "2027-01-10T00:00:00.000+0000"}
             {:id "t2" :name "beta" :assignee "bob" :owner "ann" :priority 5
              :followUp "2027-02-01T00:00:00.000+0000"}
             {:id "t3" :name "Gamma" :priority 3}]]
    (is (= 204 (:status (call env :post "/task/create" t)))))
  (is (= 204 (:status (call env :post "/task/t3/identity-links" {:groupId "g1" :type "candidate"}))))
  (is (= 204 (:status (call env :post "/task/t2/identity-links" {:userId "cy" :type "candidate"}))))
  (doseq [[t v n] [["t1" "a" 30] ["t2" "b" 20] ["t3" "c" 10]]]
    (is (= 204 (:status (call env :put (str "/task/" t "/localVariables/tag") {:value v :type "String"}))))
    (is (= 204 (:status (call env :put (str "/task/" t "/localVariables/n") {:value n :type "Integer"}))))))

(defn- list-ids
  "Ids sorted as text; the order of client chosen ids in a query is that of their stored uuids."
  [env query]
  (vec (sort (ids (call env :get "/task" nil query)))))

(defn- post-ids
  [env body]
  (vec (sort (ids (call env :post "/task" body)))))

(deftest task-filters
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (seed! env)
          (let [l #(list-ids env %)]
            (testing "names compare without case, assignees with"
              (is (= ["t1"] (l "name=alpha")))
              (is (= ["t2"] (l "nameLike=%25ETA")))
              (is (= ["t2" "t3"] (l "nameNotLike=alpha")))
              (is (= ["t1"] (l "descriptionLike=%25TASK")))
              (is (= [] (l "assignee=ANN")))
              (is (= ["t1" "t2"] (l "assigneeIn=ann,bob")))
              (is (= ["t2"] (l "assigneeNotIn=ann")) "no assignee is not 'not in'")
              (is (= [] (l "assigneeIn="))))
            (testing "numbers, dates and flags"
              (is (= ["t2" "t3"] (l "minPriority=3")))
              (is (= ["t1"] (l "dueDate=2027-01-10T00:00:00.000%2B0000")))
              (is (= ["t2" "t3"] (l "withoutDueDate=true")))
              (is (= ["t1" "t3"] (l "followUpBeforeOrNotExistent=2027-01-01T00:00:00.000%2B0000")))
              (is (= ["t3"] (l "unassigned=true")))
              (is (= ["t1" "t2" "t3"] (l "assigned=false")))
              (is (= 400 (:status (call env :get "/task" nil "dueBefore=2027-01-10"))))
              (is (= 400 (:status (call env :get "/task" nil "priority=x")))))
            (testing "candidates see unassigned tasks, unless asked for all"
              (is (= ["t3"] (l "candidateGroup=g1")))
              (is (= [] (l "candidateUser=cy")) "t2 is assigned")
              (is (= ["t2"] (l "candidateUser=cy&includeAssignedTasks=true")))
              (is (= ["t2"] (l "involvedUser=cy")))
              (is (= ["t1" "t2"] (l "involvedUser=ann")) "assignee or owner")
              (is (= ["t1" "t2" "t3"] (l "withCandidateGroups=false")) "a false flag changes nothing")
              (is (= [] (l "withCandidateUsers=true")) "t2 is assigned")
              (is (= ["t3"] (l "withCandidateGroups=true")))
              (is (= 500 (:status (call env :get "/task" nil "candidateUser=u&candidateGroup=g")))))
            (testing "case and tenant filters match nothing"
              (is (= [] (l "caseInstanceId=1")))
              (is (= [] (l "tenantIdIn=a"))))
            (testing "task variables, with operators and case flags"
              (let [vars (fn [& vs] {:taskVariables (mapv (fn [[n o v]] {:name n :operator o :value v}) vs)})]
                (is (= ["t1"] (post-ids env (vars ["tag" "eq" "a"]))))
                (is (= [] (post-ids env (vars ["tag" "eq" "A"]))))
                (is (= ["t1"] (post-ids env (assoc (vars ["tag" "eq" "A"]) :variableValuesIgnoreCase true))))
                (is (= ["t1" "t2"] (post-ids env (vars ["n" "gteq" 20]))))
                (is (= 400 (:status (call env :post "/task" (vars ["tag" "notLike" "x"])))) "not for task variables")
                (is (= ["t2" "t3"] (post-ids env (vars ["n" "lteq" 20])))))
              (is (= ["t1"] (l "taskVariables=tag_eq_a")))
              (is (= 400 (:status (call env :get "/task" nil "taskVariables=tag_zz_a"))))
              (is (= [] (post-ids env {:processVariables [{:name "tag" :operator "eq" :value "a"}]}))
                  "standalone tasks have no process"))
            (testing "or queries"
              (is (= ["t1" "t2"] (post-ids env {:orQueries [{:assignee "ann" :name "beta"}]})))
              (is (= ["t2"] (post-ids env {:priority 5 :orQueries [{:assignee "ann" :name "beta"}]})))
              (is (= ["t1" "t2" "t3"] (post-ids env {:orQueries [{}]})))
              (is (= ["t2" "t3"] (post-ids env {:orQueries [{:candidateGroup "g1" :candidateUser "cy"
                                                             :includeAssignedTasks true}]}))
                  "both candidate forms are allowed within a group")
              (is (= [] (post-ids env {:orQueries [{:assignee "ann"} {:assignee "bob"}]}))
                  "groups are anded")
              (is (= 500 (:status (call env :post "/task" {:orQueries [{:withCandidateGroups true}]})))))
            (testing "sorting"
              (let [sorted (fn [s] (ids (call env :post "/task" {:sorting s})))]
                (is (= ["t2" "t3" "t1"] (sorted [{:sortBy "priority" :sortOrder "desc"}
                                                 {:sortBy "name" :sortOrder "asc"}])))
                (is (= ["t1" "t2" "t3"] (sorted [{:sortBy "taskVariable" :sortOrder "desc"
                                                  :parameters {:variable "n" :type "Integer"}}])))
                (is (= ["t3" "t2" "t1"] (sorted [{:sortBy "taskVariable" :sortOrder "desc"
                                                  :parameters {:variable "tag" :type "String"}}])))
                (is (= ["t1" "t2" "t3"] (sorted [{:sortBy "nameCaseInsensitive" :sortOrder "asc"}])))
                (is (= 400 (:status (call env :post "/task" {:sorting [{:sortBy "name"}]}))))
                (is (= 400 (:status (call env :get "/task" nil "sortBy=taskVariable&sortOrder=asc"))))))
            (testing "expressions are forbidden in ad hoc queries"
              (let [r (call env :post "/task" {:assigneeExpression "${currentUser()}"})]
                (is (= [400 "BadUserRequestException"] [(:status r) (get-in r [:body "type"])]))))
            (testing "native list filters"
              (let [native (fn [q]
                             (let [r ((:handler env) {:request-method :get :uri "/api/tasks" :query-string q
                                                      :scheme :http :server-name "localhost" :server-port 80
                                                      :headers {}})
                                   b (:body r)]
                               (vec (sort (map #(get % "name")
                                               (get (json/read-json (if (string? b) b (slurp b))) "items"))))))]
                (is (= ["Gamma"] (native "candidate-group=g1")))
                (is (= ["Gamma"] (native "unassigned=true")))
                (is (= ["Alpha" "beta"] (native "involved-user=ann")))
                (is (= ["Alpha"] (native "name-like=Al%25")))))
            (testing "list options"
              (let [t (first (:body (call env :get "/task" nil
                                          "name=alpha&withTaskVariablesInReturn=true&withCommentAttachmentInfo=true")))]
                (is (= {"type" "String" "value" "a"} (select-keys (get-in t ["variables" "tag"]) ["type" "value"])))
                (is (= [false false] [(get t "comment") (get t "attachment")]))
                (is (nil? (get (first (:body (call env :get "/task" nil "name=alpha"))) "variables")))))
            (testing "paging"
              (is (= ["t3"] (ids (call env :get "/task" nil "sortBy=priority&sortOrder=asc&firstResult=1&maxResults=1"))))
              (is (= 3 (get-in (call env :post "/task/count" {}) [:body "count"]))))))))))

(deftest saved-filters
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (seed! env)
          (let [create (fn [m] (call env :post "/filter/create" m))
                f1 (:body (create {:resourceType "Task" :name "Mine" :owner "ann"
                                   :query {:assignee "ann" :bogus 1 :assigned false}
                                   :properties {:color "red"}}))
                id (get f1 "id")
                list-of (fn [path & [body]]
                          (call env (if body :post :get) (str "/filter/" id path) body))]
            (testing "creation normalizes the query"
              (is (= ["Task" "Mine" "ann" {"color" "red"}]
                     (map f1 ["resourceType" "name" "owner" "properties"])))
              (is (= {"assignee" "ann" "taskVariables" [] "processVariables" [] "caseInstanceVariables" []
                      "orQueries" []}
                     (get f1 "query"))))
            (testing "validation"
              (is (= 400 (:status (create {:resourceType "Foo" :name "x" :query {}}))))
              (is (= 400 (:status (create {:resourceType "Task" :name "" :query {}}))))
              (is (= 400 (:status (create {:resourceType "Task" :name "x"})))))
            (testing "reading"
              (is (= "Mine" (get-in (call env :get (str "/filter/" id)) [:body "name"])))
              (is (= 1 (get-in (call env :get (str "/filter/" id) nil "itemCount=true") [:body "itemCount"])))
              (is (= [404 "Filter with id 'nope' does not exist."]
                     (let [r (call env :get "/filter/nope")] [(:status r) (get-in r [:body "message"])])))
              (is (= 1 (get-in (call env :get "/filter/count" nil "nameLike=M%25") [:body "count"])))
              (is (= [id] (ids (call env :get "/filter" nil "name=Mine&sortBy=name&sortOrder=asc")))))
            (testing "running a filter"
              (is (= ["t1"] (ids (list-of "/list"))))
              (is (= 1 (get-in (list-of "/count") [:body "count"])))
              (is (= "t1" (get-in (list-of "/singleResult") [:body "id"])))
              (is (= ["t1"] (ids (list-of "/list" {:name "alpha" :orQueries [{:priority 1}]}))))
              (is (= [] (ids (list-of "/list" {:name "beta"}))) "the filter's assignee still applies")
              (is (= 204 (:status (list-of "/singleResult" {:name "beta"})))))
            (testing "expressions are evaluated for the caller, so without one they fail"
              (let [e (:body (create {:resourceType "Task" :name "Expr"
                                      :query {:assigneeExpression "${currentUser()}"}}))]
                (is (= "${currentUser()}" (get-in e ["query" "assigneeExpression"])))
                (is (= 500 (:status (call env :get (str "/filter/" (get e "id") "/list")))))))
            (testing "several results"
              (let [all (get-in (create {:resourceType "Task" :name "All" :query {}}) [:body "id"])]
                (is (= [400 "Filter does not returns a valid single result"]
                       (let [r (call env :get (str "/filter/" all "/singleResult"))]
                         [(:status r) (get-in r [:body "message"])])))))
            (testing "update and delete"
              (is (= 204 (:status (call env :put (str "/filter/" id)
                                        {:name "Bob's" :query {:assignee "bob"}}))))
              (let [f (:body (call env :get (str "/filter/" id)))]
                (is (= ["Bob's" nil {}] (map f ["name" "owner" "properties"]))))
              (is (= ["t2"] (ids (list-of "/list"))))
              (is (= 400 (:status (call env :put (str "/filter/" id)
                                        {:name "x" :resourceType "Other" :query {}}))))
              (is (= 400 (:status (call env :put (str "/filter/" id) {:query {}}))))
              (let [before (rows env "SELECT filter_id, name, owner, CAST(query AS VARCHAR) AS q FROM wf.filters")]
                (proj/rebuild! (:ds env) {})
                (is (= (set before)
                       (set (rows env "SELECT filter_id, name, owner, CAST(query AS VARCHAR) AS q FROM wf.filters")))
                    "rebuild keeps the filters"))
              (is (= 204 (:status (call env :delete (str "/filter/" id)))))
              (is (= 404 (:status (call env :delete (str "/filter/" id)))))
              (is (= 404 (:status (call env :get (str "/filter/" id "/list")))))
              (is (= [] (rows env "SELECT 1 AS x FROM wf.filters WHERE name = 'Mine'"))))
            (testing "OPTIONS lists the operations"
              (is (= ["list" "count" "create"]
                     (map #(get % "rel") (get-in (call env :options "/filter") [:body "links"])))))))))))
