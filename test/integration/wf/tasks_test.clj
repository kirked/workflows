;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.tasks-test
  "/task over HTTP handlers on H2 and, with Docker, PostgreSQL. Behaviour against Camunda is in
   differential.task-test; this covers the SQL of both dialects."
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
          (f {:ds ds :deploy deploy :handler (routes/handler {:compat? true :deploy deploy})})))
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
     {:status (:status resp) :headers (:headers resp)
      :body (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b) b)})))

(defn- rows
  [env sql]
  (jdbc/execute! (:ds env) [sql] {:builder-fn rs/as-unqualified-lower-maps}))

(deftest task-lifecycle
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (deploy/deploy! (:deploy env)
                          {:name "t" :resources [{:name "task-life.bpmn"
                                                  :bytes (.getBytes (slurp "test/differential/models/task-life.bpmn"))}]})
          (let [pi (get-in (call env :post "/process-definition/key/tl/start"
                                 {:variables {:who {:value "ann"} :fu {:value "2027-02-01T00:00:00Z"}
                                              :log {:value ""}}})
                           [:body "id"])
                task (fn [] (get (:body (call env :get "/task" nil (str "processInstanceId=" pi))) 0))
                id (get (task) "id")
                op (fn [o body] (:status (call env :post (str "/task/" id "/" o) body)))
                n (fn [q] (get-in (call env :get "/task/count" nil q) [:body "count"]))]
            (is (= ["Review" "ann" 70 "embedded:app:forms/x.html" "Created"]
                   (map (task) ["name" "assignee" "priority" "formKey" "taskState"])))
            (is (= 500 (op "claim" {:userId "bob"})))
            (is (= 204 (op "unclaim" nil)))
            (is (= [1 1 1 0] (map n ["candidateUser=u9" "candidateGroup=g2" "unassigned=true"
                                     "candidateUser=nobody"])))
            (is (= 204 (op "assignee" {:userId "carl"})))
            (is (= 204 (op "delegate" {:userId "dee"})))
            (is (= ["dee" "carl" "PENDING"] (map (task) ["assignee" "owner" "delegationState"])))
            (is (= 204 (op "resolve" {})))
            (is (= 204 (:status (call env :put (str "/task/" id) {:name "N" :priority 5 :assignee "fay"}))))
            (is (= ["N" "fay" nil 5 nil "Updated"]
                   (map (task) ["name" "assignee" "owner" "priority" "due" "taskState"])))
            (is (= 204 (:status (call env :put (str "/task/" id "/localVariables/a") {:value 1}))))
            (is (= 1 (get-in (call env :get (str "/task/" id "/localVariables")) [:body "a" "value"])))
            (is (= 204 (op "complete" {})))
            (is (= 404 (:status (call env :get (str "/task/" id)))))
            (is (= [] (rows env "SELECT 1 AS x FROM wf.variables WHERE open AND task_id IS NOT NULL")))
            (is (= ["completed"] (map :status (rows env "SELECT status FROM wf.tasks"))))))))))

(defn- upload
  "POST of a multipart form with one file part `content`."
  [{:keys [handler]} uri fields content]
  (let [b "xxBOUNDARYxx"
        body (str (apply str (for [[k v] fields]
                               (str "--" b "\r\nContent-Disposition: form-data; name=\"" k "\"\r\n\r\n" v "\r\n")))
                  (when content
                    (str "--" b "\r\nContent-Disposition: form-data; name=\"content\"; filename=\"a.txt\"\r\n"
                         "Content-Type: text/plain\r\n\r\n" content "\r\n"))
                  "--" b "--\r\n")
        resp (handler {:request-method :post :uri (str "/engine-rest" uri) :scheme :http
                       :server-name "localhost" :server-port 80
                       :headers {"content-type" (str "multipart/form-data; boundary=" b)}
                       :body (ByteArrayInputStream. (.getBytes ^String body "UTF-8"))})
        b (:body resp)
        b (if (instance? java.io.InputStream b) (slurp b) b)]
    {:status (:status resp) :headers (:headers resp)
     :body (if (and (string? b) (re-find #"^\s*[\{\[]" b)) (json/read-json b) b)}))

(def ^:private derived
  ["tasks" "participants" "notes" "variables" "files"])

(defn- dump
  [env]
  (into {} (for [t derived]
             [t (set (map #(dissoc % :variable_id :participant_id :content :sha256)
                          (rows env (str "SELECT * FROM wf." t))))])))

(deftest standalone-tasks
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          (let [status #(:status %)
                task #(call env :get (str "/task/" %))
                created (call env :post "/task/create"
                              {:id "client-1" :name "A" :assignee "ann" :owner "o" :priority 3})]
            (is (= 204 (status created)))
            (is (= 500 (status (call env :post "/task/create" {:id "client-1"}))))
            (is (= 400 (status (call env :post "/task/create" {:parentTaskId "nope"}))))
            (is (= ["client-1" "A" "ann" "o" 3] (map (:body (task "client-1")) ["id" "name" "assignee" "owner" "priority"])))
            (is (= 204 (status (call env :post "/task/create" {:id "sub-1" :parentTaskId "client-1"}))))
            (is (= "client-1" (get (:body (task "sub-1")) "parentTaskId")))
            (is (= 1 (get-in (call env :get "/task/count" nil "parentTaskId=client-1") [:body "count"])))
            (testing "variables follow the parent chain"
              (is (= 204 (status (call env :put "/task/client-1/variables/v" {:value 1}))))
              (is (= 204 (status (call env :put "/task/sub-1/variables/v" {:value 2}))))
              (is (= 204 (status (call env :put "/task/sub-1/variables/w" {:value 3}))))
              (is (= 204 (status (call env :put "/task/sub-1/localVariables/l" {:value 4}))))
              (is (= [2 3] (map #(get-in (:body (call env :get "/task/client-1/variables")) [% "value"]) ["v" "w"])))
              (is (= ["l" "v" "w"] (sort (keys (:body (call env :get "/task/sub-1/variables")))))))
            (testing "identity links"
              (is (= 204 (status (call env :post "/task/client-1/identity-links" {:userId "u1" :type "candidate"}))))
              (is (= 204 (status (call env :post "/task/client-1/identity-links" {:groupId "g1" :type "candidate"}))))
              (is (= 204 (status (call env :post "/task/client-1/identity-links/delete" {:groupId "g1" :type "candidate"}))))
              (is (= [["u1" "candidate"] ["ann" "assignee"] ["o" "owner"]]
                     (map (juxt #(get % "userId") #(get % "type")) (:body (call env :get "/task/client-1/identity-links")))))
              (is (= 400 (status (call env :post "/task/client-1/identity-links" {:groupId "g" :type "assignee"})))))
            (testing "comments and attachments"
              (let [c (:body (call env :post "/task/client-1/comment/create" {:message "hi" :processInstanceId "pi-x"}))
                    a (:body (upload env "/task/client-1/attachment/create" {"attachment-name" "n"} "data"))]
                (is (= ["hi" "client-1"] (map c ["message" "taskId"])))
                (is (= 204 (status (call env :put "/task/client-1/comment" {:id (get c "id") :message "ho"}))))
                (is (= ["ho"] (map #(get % "message") (:body (call env :get "/task/client-1/comment")))))
                (let [d (call env :get (str "/task/client-1/attachment/" (get a "id") "/data"))]
                  (is (= [200 "data"] [(status d) (:body d)]))
                  (is (= "nosniff" (get-in d [:headers "X-Content-Type-Options"]))))))
            (let [before (dump env)]
              (is (= before (do (proj/rebuild! (:ds env) {}) (dump env))) "rebuild keeps everything"))
            (is (= 204 (status (call env :post "/task/client-1/complete" {}))))
            (is (= 404 (status (task "sub-1"))))
            (is (= ["completed" "completed"] (map :status (rows env "SELECT status FROM wf.tasks ORDER BY task_id"))))
            (is (= 0 (count (rows env "SELECT 1 FROM wf.participants WHERE open"))))
            (is (= 204 (status (call env :delete "/task/client-1"))))
            (let [before (dump env)]
              (is (= before (do (proj/rebuild! (:ds env) {}) (dump env))) "rebuild after ending"))
            (testing "a subtask of a process task goes with it"
              (deploy/deploy! (:deploy env)
                              {:name "t" :resources [{:name "task-life.bpmn"
                                                      :bytes (.getBytes (slurp "test/differential/models/task-life.bpmn"))}]})
              (let [pi (get-in (call env :post "/process-definition/key/tl/start"
                                     {:variables {:who {:value "ann"} :fu {:value "2027-02-01T00:00:00Z"} :log {:value ""}}})
                               [:body "id"])
                    id (get-in (call env :get "/task" nil (str "processInstanceId=" pi)) [:body 0 "id"])]
                (is (= 204 (status (call env :post "/task/create" {:id "sub-2" :parentTaskId id}))))
                (is (= 204 (status (call env :put "/task/sub-2/variables/shared" {:value "s"}))))
                (is (= "s" (get-in (:body (call env :get (str "/process-instance/" pi "/variables"))) ["shared" "value"])))
                (is (= 500 (status (call env :delete (str "/task/" id)))))
                (call env :post (str "/task/" id "/comment/create") {:message "c"})
                (upload env (str "/task/" id "/attachment/create") {} "data")
                (is (= 204 (status (call env :post (str "/task/" id "/complete") {}))))
                (is (= 2 (count (concat (:body (call env :get (str "/task/" id "/comment")))
                                        (:body (call env :get (str "/task/" id "/attachment")))))))
                (is (= 404 (status (task "sub-2"))))))))))))
