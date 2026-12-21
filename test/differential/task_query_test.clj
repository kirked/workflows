;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.task-query-test
  "Task queries (GET and POST /task, /task/count, with every filter, orQueries and sorting) and
   saved filters (/filter) against Camunda 7.24 and an in-process target on H2. Camunda's job
   executor must be off. By design these differ from Camunda and are not asserted:
   - GET variable values are typed, so numbers are not compared as text.
   - A filter keeps taskIdIn and withCandidateGroups; Camunda drops them on a round trip.
   - Expressions evaluate only the forms of wf.http.taskquery."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [differential.events-test :as events]
            [differential.harness :as h])
  (:import (java.net URLEncoder)))

(def ^:private model "test/differential/models/task-life.bpmn")

(defn- observe
  [url {:keys [steps] :as scenario} auth]
  (let [raw (mapv (fn [step r]
                    (walk/postwalk #(cond (map? %) (apply dissoc % (into ["taskState" "lastUpdated"] (:drop step)))
                                          (string? %) (str/replace % #"\btl:\d+:" "tl:v:")
                                          :else %)
                                   r))
                  steps (h/run-scenario url scenario auth))]
    (h/normalize steps raw)))

(defn- req
  ([method path] (req method path nil))
  ([method path body] (cond-> {:method method :path (str "/engine-rest" path)}
                        body (assoc :body body))))

(defn- enc
  [v]
  (URLEncoder/encode (str v) "UTF-8"))

;; values are encoded; ${...} is substituted in the path
(defn- query
  [path q]
  (req :get (str path "?" (str/join "&" (map (fn [[k v]] (str (name k) "=" (str/replace (enc v) #"%24%7B(\w+)%7D" "\\${$1}")))
                                             q)))))

(def ^:private run-id (subs (str (random-uuid)) 0 8))
(defn- cid
  [s]
  (str s "-" run-id))
(def ^:private suffix (str "-" run-id))
(defn- fname
  [s]
  (str s suffix))

(def ^:private deploy
  {:method :post :path "/engine-rest/deployment/create"
   :multipart {:fields {:deployment-name "diff-task-query"}
               :files [["a" "task-life.bpmn" model]]}
   :ignore [[:body "links"] [:body "deploymentTime"] [:body "deployedProcessDefinitions"]]
   :save {:dep [:body "id"]}})

(defn- start
  [who bk save]
  (assoc (req :post "/process-definition/key/tl/start"
              {:businessKey bk
               :variables {:who {:value who} :fu {:value "2027-02-01T00:00:00Z"} :log {:value ""}
                           :city {:value "Oslo"} :size {:value 5 :type "Integer"}}})
         :ignore [[:body "links"]]
         :save {save [:body "id"]}))

(defn- create
  [id body]
  (req :post "/task/create" (assoc body :id (cid id))))
(defn- on
  [method id suffix & [body]]
  (req method (str "/task/" (cid id) suffix) body))

(def ^:private setup
  [(start "ann" "BK-1" :pi)
   (start "bob" "BK-2" :pi2)
   (create "s1" {:name "alpha" :assignee "ann" :priority 1 :description "First one"
                 :due "2027-01-10T00:00:00.000+0000"})
   (create "s2" {:name "Beta" :assignee "bob" :owner "ann" :priority 5
                 :followUp "2027-02-01T00:00:00.000+0000"})
   (create "s3" {:name "gamma" :priority 3})
   (on :post "s3" "/identity-links" {:groupId "g1" :type "candidate"})
   (on :post "s3" "/identity-links" {:userId "dee" :type "candidate"})
   (on :post "s2" "/identity-links" {:userId "cy" :type "candidate"})
   (on :put "s1" "/localVariables/tag" {:value "a" :type "String"})
   (on :put "s2" "/localVariables/tag" {:value "B" :type "String"})
   (on :put "s3" "/localVariables/tag" {:value "c" :type "String"})
   (on :put "s1" "/localVariables/n" {:value 30 :type "Integer"})
   (on :put "s2" "/localVariables/n" {:value 20 :type "Integer"})
   (on :put "s3" "/localVariables/n" {:value 10 :type "Integer"})
   (on :put "s1" "/localVariables/when" {:value "2027-01-01T00:00:00.000+0000" :type "Date"})])

(def ^:private cleanup
  (mapv #(on :delete % "") ["s1" "s2" "s3"]))

(defn- lst
  "GET /task and /task/count sorted by `by` (default name)."
  ([q] (lst q "name"))
  ([q by] [(query "/task" (assoc q :sortBy by :sortOrder "asc")) (query "/task/count" q)]))

(defn- post
  "POST /task sorted by name, and /task/count."
  [body]
  [(req :post "/task" (assoc body :sorting [{:sortBy "name" :sortOrder "asc"} {:sortBy "assignee" :sortOrder "asc"}]))
   (req :post "/task/count" body)])

(def ^:private names
  (concat
   (lst {:name "ALPHA"}) (lst {:name "alpha"}) (lst {:nameNotEqual "ALPHA"})
   (lst {:nameLike "%ETA"}) (lst {:nameLike "al%"}) (lst {:nameLike "_lpha"})
   (lst {:nameNotLike "%A"}) (lst {:description "FIRST ONE"}) (lst {:descriptionLike "%one"})
   (lst {:assignee "ann"}) (lst {:assignee "ANN"}) (lst {:assigneeLike "a%"}) (lst {:assigneeLike "A%"})
   (lst {:assigneeIn "ann,bob"}) (lst {:assigneeIn ""}) (lst {:assigneeNotIn "ann"})
   (lst {:owner "ann"}) (lst {:owner "ANN"})
   (lst {:taskId (cid "s1")}) (lst {:taskIdIn (str (cid "s1") "," (cid "s2"))})
   (lst {:taskDefinitionKey "t"}) (lst {:taskDefinitionKeyIn "t,herr"}) (lst {:taskDefinitionKeyNotIn "t"})
   (lst {:taskDefinitionKeyLike "t%"}) (lst {:taskDefinitionKeyLike "T%"})))

(def ^:private numbers-and-dates
  (concat
   (lst {:priority 3}) (lst {:minPriority 3}) (lst {:maxPriority 3}) (lst {:minPriority 3 :maxPriority 5})
   (lst {:priority "x"})
   (lst {:dueDate "2027-01-10T00:00:00.000+0000"}) (lst {:dueDate "2027-01-10T01:00:00.000+0100"})
   (lst {:dueBefore "2027-02-01T00:00:00.000+0000"}) (lst {:dueAfter "2027-02-01T00:00:00.000+0000"})
   (lst {:withoutDueDate "true"}) (lst {:withoutDueDate "false"})
   (lst {:followUpDate "2027-02-01T00:00:00.000+0000"})
   (lst {:followUpBefore "2027-03-01T00:00:00.000+0000"}) (lst {:followUpAfter "2027-01-01T00:00:00.000+0000"})
   (lst {:followUpBeforeOrNotExistent "2027-01-01T00:00:00.000+0000"})
   (lst {:createdBefore "2000-01-01T00:00:00.000+0000"}) (lst {:createdAfter "2000-01-01T00:00:00.000+0000"})
   (lst {:updatedAfter "2000-01-01T00:00:00.000+0000"})
   (lst {:dueBefore "2027-01-10"}) (lst {:dueBefore "2027-01-10T00:00:00Z"}) (lst {:dueBefore "x"})))

(def ^:private flags
  (concat
   (lst {:assigned "true"}) (lst {:assigned "false"}) (lst {:unassigned "true"}) (lst {:unassigned "false"})
   (lst {:assigned "true" :unassigned "true"}) (lst {:assigned "maybe"})
   (lst {:active "true"}) (lst {:suspended "true"}) (lst {:active "false"}) (lst {:suspended "false"})
   (lst {:active "true" :suspended "true"})))

(def ^:private candidates
  (concat
   (lst {:candidateGroup "g1"}) (lst {:candidateGroup "g1" :includeAssignedTasks "true"})
   (lst {:candidateGroup "G1"}) (lst {:candidateGroups "g1,g2"}) (lst {:candidateGroups "g2,nope"})
   (lst {:candidateGroupLike "g%"}) (lst {:candidateGroupLike "g%" :includeAssignedTasks "true"})
   (lst {:candidateUser "dee"}) (lst {:candidateUser "cy"}) (lst {:candidateUser "cy" :includeAssignedTasks "true"})
   (lst {:candidateUser "u9"})
   (lst {:candidateUser "dee" :candidateGroup "g1"}) (lst {:candidateUser "dee" :candidateGroups "g1,g2"})
   (lst {:candidateGroup "g1" :candidateGroups "g2"})
   (lst {:involvedUser "ann"}) (lst {:involvedUser "cy"}) (lst {:involvedUser "dee"}) (lst {:involvedUser "nobody"})
   (lst {:withCandidateGroups "true"}) (lst {:withoutCandidateGroups "true"})
   (lst {:withCandidateUsers "true"}) (lst {:withoutCandidateUsers "true"})
   (lst {:withCandidateGroups "true" :withoutCandidateGroups "true"})))

(def ^:private process-filters
  (concat
   (lst {:processInstanceId "${pi}"} "assignee") (lst {:processInstanceBusinessKey "BK-2"} "assignee")
   (lst {:processInstanceBusinessKeyLike "BK%"} "assignee")
   (lst {:processInstanceBusinessKeyIn "BK-1,BK-2"} "assignee") (lst {:processInstanceBusinessKey "bk-1"})
   (lst {:processDefinitionKey "tl"} "assignee") (lst {:processDefinitionKeyIn "tl,zz"} "assignee")
   (lst {:processDefinitionKey "zz"}) (lst {:processDefinitionName "x"}) (lst {:processDefinitionNameLike "%"})
   (lst {:processDefinitionId "${pd}"} "assignee")
   (lst {:executionId "${pi}"} "assignee")
   (lst {:delegationState "pending"}) (lst {:delegationState "RESOLVED"}) (lst {:delegationState "XX"})
   (lst {:caseInstanceId "1"}) (lst {:caseExecutionId "1"}) (lst {:caseDefinitionKey "a"})
   (lst {:caseInstanceBusinessKey "a"}) (lst {:tenantIdIn "a"}) (lst {:withoutTenantId "true"})
   (lst {:unknownParam "x"})))

(def ^:private variables
  (concat
   (lst {:taskVariables "tag_eq_a"}) (lst {:taskVariables "tag_neq_a"}) (lst {:taskVariables "tag_like_%B"})
   (lst {:taskVariables "tag_gt_a"}) (lst {:taskVariables "tag_lteq_B"})
   (lst {:taskVariables "tag_eq_a,when_eq_2027-01-01T00:00:00.000+0000"})
   (lst {:taskVariables "tag_zz_a"}) (lst {:taskVariables "garbage"}) (lst {:processVariables "city_eq_Oslo"} "assignee")
   (lst {:processVariables "city_like_Os%"} "assignee") (lst {:processVariables "city_eq_Bergen"})
   (lst {:processVariables "city_in_Oslo"}) (lst {:taskVariables "n_eq_30"})
   (post {:taskVariables [{:name "n" :operator "eq" :value 30}]})
   (post {:taskVariables [{:name "n" :operator "eq" :value 30.0}]})
   (post {:taskVariables [{:name "n" :operator "gteq" :value 20}]})
   (post {:taskVariables [{:name "n" :operator "lt" :value 20}]})
   (post {:taskVariables [{:name "n" :operator "gt" :value "a"}]})
   (post {:taskVariables [{:name "tag" :operator "notLike" :value "%a"}]})
   (post {:taskVariables [{:name "tag" :operator "like" :value "%A"}]})
   (post {:taskVariables [{:name "TAG" :operator "eq" :value "a"}]})
   (post {:taskVariables [{:name "TAG" :operator "eq" :value "A"}] :variableNamesIgnoreCase true
          :variableValuesIgnoreCase true})
   (post {:taskVariables [{:name "tag" :operator "eq" :value "A"}] :variableValuesIgnoreCase true})
   (post {:taskVariables [{:name "tag" :operator "eq" :value "a"} {:name "n" :operator "eq" :value 30}]})
   (post {:taskVariables [{:name "tag" :operator "eq" :value "a"} {:name "n" :operator "eq" :value 20}]})
   (post {:taskVariables [{:name "tag" :operator "eq"}]})
   (post {:taskVariables [{:name "tag" :operator "in" :value "a"}]})
   (post {:taskVariables [{:name "tag" :value "a"}]})
   (post {:processVariables [{:name "size" :operator "gt" :value 3}]})
   (post {:processVariables [{:name "size" :operator "lteq" :value 5}]})
   (post {:processVariables [{:name "city" :operator "neq" :value "Oslo"}]})
   (post {:processVariables [{:name "size" :operator "gt" :value 3}] :taskVariables [{:name "tag" :operator "eq" :value "a"}]})
   (post {:caseInstanceVariables [{:name "x" :operator "eq" :value 1}]})))

(def ^:private or-queries
  (concat
   (post {:orQueries [{:assignee "ann" :name "Beta"}]})
   (post {:priority 5 :orQueries [{:assignee "ann" :name "Beta"}]})
   (post {:orQueries [{:assignee "ann"} {:name "alpha"}]})
   (post {:orQueries [{:assignee "ann"} {:name "Beta"}]})
   (post {:orQueries [{}]})
   (post {:orQueries []})
   (post {:orQueries [{:candidateUser "dee" :candidateGroup "g1"}]})
   (post {:orQueries [{:candidateUser "dee" :candidateGroups ["g1" "g2"]}]})
   (post {:orQueries [{:withCandidateGroups true}]})
   (post {:orQueries [{:withoutCandidateUsers true}]})
   (post {:orQueries [{:taskVariables [{:name "n" :operator "eq" :value 30}]
                       :processVariables [{:name "city" :operator "eq" :value "Oslo"}]}]})
   (post {:orQueries [{:name "ALPHA" :variableNamesIgnoreCase true :taskVariables [{:name "TAG" :operator "eq" :value "b"}]
                       :variableValuesIgnoreCase true}]})
   (post {:orQueries [{:orQueries [{:name "alpha"}] :assignee "nobody"}]})
   (post {:orQueries [{:sorting [{:sortBy "name" :sortOrder "desc"}] :assignee "ann"}]})
   (post {:orQueries [{:dueBefore "2027-02-01T00:00:00.000+0000" :followUpBefore "2027-03-01T00:00:00.000+0000"}]})
   (post {:orQueries [{:assignee "ann"}] :assignee "ann"})
   (post {:orQueries [{:assignee "ann"}] :name "alpha" :unknownField 1})
   (post {:orQueries "x"})
   (post {:orQueries [{:priority "x"}]})
   (post {:orQueries [{:name "alpha"}] :assigneeExpression "${currentUser()}"})))

(def ^:private sorting
  (let [sorted (fn [s] (req :post "/task" {:sorting s}))
        by (fn [f o] {:sortBy f :sortOrder o})]
    [(sorted [(by "name" "desc")])
     (sorted [(by "priority" "desc") (by "name" "asc")])
     (sorted [(by "nameCaseInsensitive" "asc")])
     (sorted [(by "dueDate" "desc") (by "name" "asc")])
     (sorted [(by "description" "desc") (by "name" "asc")])
     (sorted [(by "instanceId" "asc") (by "name" "asc")])
     (sorted [(by "caseInstanceId" "asc") (by "name" "asc")])
     (sorted [{:sortBy "taskVariable" :sortOrder "desc" :parameters {:variable "n" :type "Integer"}}
              (by "name" "asc")])
     (sorted [{:sortBy "taskVariable" :sortOrder "asc" :parameters {:variable "tag" :type "String"}}
              (by "name" "asc")])
     (sorted [{:sortBy "processVariable" :sortOrder "asc" :parameters {:variable "size" :type "Integer"}}
              (by "name" "asc")])
     (sorted [{:sortBy "taskVariable" :sortOrder "asc" :parameters {:variable "n"}}])
     (sorted [{:sortBy "taskVariable" :sortOrder "asc"}])
     (sorted [{:sortBy "name"}])
     (sorted [{:sortOrder "asc"}])
     (sorted [(by "nope" "asc")])
     (sorted [(by "name" "up")])
     (query "/task" {:sortBy "taskVariable" :sortOrder "asc"})
     (query "/task" {:sortBy "name"})
     (query "/task" {:sortOrder "asc"})
     (query "/task" {:sortBy "nope" :sortOrder "asc"})
     (query "/task" {:sortBy "name" :sortOrder "up"})
     (query "/task" {:sortBy "priority" :sortOrder "desc" :firstResult 2 :maxResults 2})
     (query "/task" {:sortBy "priority" :sortOrder "desc" :firstResult 10})
     (query "/task" {:sortBy "priority" :sortOrder "desc" :maxResults 0})
     (query "/task" {:sortBy "priority" :sortOrder "desc" :maxResults -1})
     (query "/task" {:sortBy "priority" :sortOrder "desc" :firstResult "x"})
     (req :post "/task" {:sorting [(by "priority" "desc")]})]))

(def ^:private options
  [(query "/task" {:name "alpha" :withCommentAttachmentInfo "true"})
   (query "/task" {:name "alpha" :withTaskVariablesInReturn "true"})
   (query "/task" {:name "alpha" :withTaskLocalVariablesInReturn "true"})
   (query "/task" {:assignee "ann" :processInstanceId "${pi}" :withTaskVariablesInReturn "true"})
   (query "/task" {:assignee "ann" :processInstanceId "${pi}" :withTaskLocalVariablesInReturn "true"})
   (req :post "/task" {:name "alpha" :withTaskVariablesInReturn true})
   (req :post "/task/count" {})
   (query "/task" {:assigneeExpression "${currentUser()}"})
   (req :post "/task" {:dueBeforeExpression "${now()}"})
   (req :post "/task" {:candidateGroupsExpression "${currentUserGroups()}"})
   (req :post "/task/count" {:assignee "ann" :unknown 1})
   (req :post "/task/count" {:priority "x"})
   (req :post "/task/count" {:assigned "x"})
   (req :post "/task/count" {:dueBefore "2027-01-10"})])

;;; Saved filters

(def ^:private mine
  {:resourceType "Task" :name (fname "mine") :owner "ann"
   :query {:assignee "ann" :assigned false :bogus 1 :priority 1}
   :properties {:color "red"}})

(def ^:private filters
  (let [f "/filter/${f}"
        listing ["/list" "/count" "/singleResult"]]
    (concat
     [(assoc (req :post "/filter/create" mine) :save {:f [:body "id"]})
      (assoc (req :post "/filter/create"
                  {:resourceType "Task" :name (fname "everything") :query {}})
             :save {:all [:body "id"]})
      (assoc (req :post "/filter/create"
                  {:resourceType "Task" :name (fname "complex")
                   :query {:name "x" :taskVariables [{:name "a" :operator "eq" :value 1}]
                           :orQueries [{:assignee "a" :processVariables [{:name "b" :operator "like" :value "c"}]}]
                           :sorting [{:sortBy "name" :sortOrder "desc"}]
                           :dueBefore "2027-01-10T00:00:00.000+0000" :candidateGroups ["a" "b"]
                           :includeAssignedTasks false}
                   :properties {:n 1}})
             :save {:cx [:body "id"]})
      (assoc (req :post "/filter/create"
                  {:resourceType "Task" :name (fname "expr")
                   :query {:assigneeExpression "${currentUser()}" :dueBeforeExpression "${now()}"}})
             :save {:ex [:body "id"]})
      (req :post "/filter/create" {:resourceType "Foo" :name "x" :query {}})
      (req :post "/filter/create" {:name "x" :query {}})
      (req :post "/filter/create" {:resourceType "Task" :query {}})
      (req :post "/filter/create" {:resourceType "Task" :name ""  :query {}})
      (req :post "/filter/create" {:resourceType "Task" :name "noquery"})
      (assoc (req :post "/filter/create" {:resourceType "Task" :name (fname "np") :query {} :id "client"})
             :save {:np [:body "id"]})
      (req :get f) (query f {:itemCount "true"}) (req :get "/filter/nope") (req :get "/filter/${cx}")
      (req :get "/filter/${ex}")
      (query "/filter" {:nameLike (str "%" suffix)}) (query "/filter/count" {:nameLike (str "%" suffix)})
      (query "/filter" {:name (fname "mine")}) (query "/filter" {:nameLike (str "m%" suffix)})
      (query "/filter" {:nameLike (str "M%" suffix)})
      (query "/filter" {:owner "ann" :nameLike (str "%" suffix)})
      (query "/filter" {:resourceType "Task" :nameLike (str "%" suffix) :sortBy "name" :sortOrder "desc"})
      (query "/filter" {:nameLike (str "%" suffix) :sortBy "name" :sortOrder "asc" :firstResult 1 :maxResults 1})
      (query "/filter" {:sortBy "nope" :sortOrder "asc"}) (query "/filter" {:itemCount "true" :name (fname "mine")})
      (query "/filter" {:filterId "${f}"}) (query "/filter/count" {:name "nope"})]
     (for [s listing] (req :get (str f s)))
     (for [s listing] (req :post (str f s) {}))
     [(req :post (str f "/list") {:name "alpha"})
      (req :post (str f "/list") {:priority 3 :sorting [{:sortBy "name" :sortOrder "asc"}]})
      (req :post (str f "/list") {:orQueries [{:name "alpha"}]})
      (req :post (str f "/count") {:assignee "bob"})
      (req :post (str f "/list") {:priority "x"})
      (req :post (str f "/singleResult") {:assignee "ann"})
      (query (str f "/list") {:firstResult 0 :maxResults 1})
      (query (str f "/list") {:firstResult 5})
      (req :get "/filter/${all}/list?firstResult=0&maxResults=1")
      (req :get "/filter/${all}/count")
      (req :get "/filter/${all}/singleResult")
      (req :post "/filter/${all}/list" {:sorting [{:sortBy "name" :sortOrder "asc"}]})
      (req :post "/filter/${all}/list" {:name "gamma" :sorting [{:sortBy "name" :sortOrder "asc"}]})
      (req :get "/filter/nope/list") (req :get "/filter/nope/count") (req :get "/filter/nope/singleResult")
      (req :post "/filter/nope/list" {})
      (req :get "/filter/${cx}/count")
      (assoc (req :options "/filter") :ignore [[:body]])
      (assoc (req :options f) :ignore [[:body]])
      (req :put f {:name (fname "mine2") :query {:assignee "bob"}})
      (req :get f)
      (req :put f {:name (fname "mine3") :owner "bob" :query {:name "alpha"} :properties {:x 1}})
      (req :get f)
      (req :put f {:name "mine3" :resourceType "Other" :query {}})
      (req :put f {:name "mine3" :resourceType "Task" :query {}})
      (req :put f {:query {}})
      (req :put f {:name ""  :query {}})
      (req :put "/filter/nope" {:name "x" :query {}})
      (req :get f)
      (req :delete f) (req :delete f) (req :get f) (req :get (str f "/list")) (req :put f {:name "x" :query {}})
      (req :delete "/filter/${cx}") (req :delete "/filter/${ex}") (req :delete "/filter/${all}") (req :delete "/filter/${np}")
      (query "/filter/count" {:nameLike (str "%" suffix)})])))

(def ^:private scenarios
  (vec (for [[id steps] {:names names
                         :numbers-and-dates numbers-and-dates
                         :flags flags
                         :candidates candidates
                         :process-filters process-filters
                         :variables variables
                         :or-queries or-queries
                         :sorting sorting
                         :options options
                         :filters filters}]
         {:id id
          :steps (vec (concat [deploy] setup
                              [(assoc (query "/task" {:processInstanceId "${pi}"}) :save {:t [:body 0 "id"]})
                               (assoc (req :get "/process-definition/key/tl") :save {:pd [:body "id"]}
                                      :ignore [[:body]])
                               (req :put "/process-instance/${pi2}/suspended" {:suspended true})]
                              steps
                              cleanup
                              [(assoc (req :delete "/deployment/${dep}") :query {:cascade "true"})]))})))

;; Needs Docker (or CAMUNDA_URL).
(deftest ^:differential task-query-scenarios
  (let [cfg (h/config)]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (@#'events/start-target)]
        (try
          (doseq [{:keys [id steps] :as scenario} scenarios
                  :let [a (observe (:url camunda) scenario nil)
                        b (observe (:url target) scenario (:auth target))]]
            (testing (name id)
              (let [diffs (for [d (h/diff-results a b)]
                            (assoc d :request (select-keys (nth steps (:step d))
                                                           [:method :path :body])))]
                (is (empty? diffs) (str/join "\n" (map pr-str diffs))))))
          (finally ((:stop target)) ((:stop camunda))))))))
