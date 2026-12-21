;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.task-test
  "The /task lifecycle, task listeners and task variables against Camunda 7.24 and an in-process
   target on H2. Camunda's job executor must be off."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [differential.events-test :as events]
            [differential.harness :as h]))

(def ^:private model "test/differential/models/task-life.bpmn")

(defn- observe
  "Normalized results of a scenario on one side. A step's :drop keys are removed first, so that
   they take no id number. The target keeps counting definition versions across cascade deletes."
  [url {:keys [steps] :as scenario} auth]
  (let [raw (mapv (fn [step r]
                    (walk/postwalk #(cond (map? %) (apply dissoc % (:drop step))
                                          (string? %) (str/replace % #"\btl:\d+:" "tl:v:")
                                          :else %)
                                   r))
                  steps (h/run-scenario url scenario auth))]
    (h/normalize steps raw)))

(defn- req
  ([method path] (req method path nil))
  ([method path body] (cond-> {:method method :path (str "/engine-rest" path)}
                        body (assoc :body body))))

;; in the path: saved ids are only substituted there
(defn- query
  [path q]
  (req :get (str path "?" (str/join "&" (map (fn [[k v]] (str (name k) "=" v)) q)))))

(def ^:private deploy
  {:method :post :path "/engine-rest/deployment/create"
   :multipart {:fields {:deployment-name "diff-task"}
               :files [["a" "task-life.bpmn" model]]}
   :ignore [[:body "links"] [:body "deploymentTime"] [:body "deployedProcessDefinitions"]]
   :save {:dep [:body "id"]}})

(def ^:private start
  [(assoc (req :post "/process-definition/key/tl/start"
               {:variables {:who {:value "ann"} :fu {:value "2027-02-01T00:00:00Z"}
                            :log {:value ""}}})
          :ignore [[:body "links"]]
          :save {:pi [:body "id"]})
   (assoc (query "/task" {:processInstanceId "${pi}"}) :save {:t [:body 0 "id"]})])

(def ^:private task (req :get "/task/${t}"))
(def ^:private variables (req :get "/process-instance/${pi}/variables"))
(def ^:private tasks (query "/task" {:processInstanceId "${pi}" :sortBy "created" :sortOrder "asc"}))
(def ^:private cleanup (query "/task/count" {:processInstanceId "${pi}"}))

(defn- act
  "A task operation followed by what it changed."
  [op body]
  [(req :post (str "/task/${t}/" op) body) task variables])

(def ^:private lifecycle
  (concat
   [task
    (query "/task/count" {:processInstanceId "${pi}"})
    (query "/task" {:processInstanceId "${pi}" :assignee "ann"})
    (query "/task" {:processInstanceId "${pi}" :candidateGroup "g1"})
    (query "/task" {:processInstanceId "${pi}" :sortBy "created"})
    (query "/task" {:processInstanceId "${pi}" :sortBy "nope" :sortOrder "asc"})
    (req :post "/task" {:processInstanceId "${pi}"})
    variables]
   (act "claim" {:userId "bob"})
   (act "claim" {:userId "ann"})
   (act "unclaim" nil)
   (act "unclaim" nil)
   [(query "/task" {:processInstanceId "${pi}" :candidateGroup "g2"})
    (query "/task" {:processInstanceId "${pi}" :candidateUser "u9"})
    (query "/task" {:processInstanceId "${pi}" :unassigned "true"})]
   (act "claim" {:userId "bob"})
   (act "claim" {})
   (act "assignee" {:userId "carl"})
   (act "assignee" {:userId "carl"})
   (act "delegate" {:userId "dee"})
   (act "resolve" {:variables {:r {:value 1}}})
   (act "delegate" {:userId "eve"})
   [(req :put "/task/${t}" {:name "N" :description "D" :priority 10 :assignee "fay" :owner "gus"
                            :delegationState "RESOLVED" :due "2027-05-05T00:00:00.000+0100"})
    task variables
    (req :put "/task/${t}" {:delegationState "zz"})
    (req :put "/task/${t}" {})
    task variables]))

(def ^:private task-variables
  (let [local "/task/${t}/localVariables"]
    [(req :get "/task/${t}/variables")
     (req :get local)
     (req :put (str local "/a") {:value 1 :type "Integer"})
     (req :put "/task/${t}/variables/shared" {:value "s"})
     (req :get (str local "/a"))
     (req :get "/task/${t}/variables/a")
     (req :get (str local "/nope"))
     (req :put (str local "/a") {:value "x" :type "Integer"})
     (req :post local {:modifications {:b {:value true}} :deletions ["a"]})
     (req :post local {:modifications {:b {:value "x" :type "Integer"}}})
     (req :delete (str local "/nope"))
     {:method :post :path "/engine-rest/task/${t}/localVariables/f/data"
      :multipart {:fields {:valueType "File"} :files [["data" "m.txt" model]]}}
     (assoc (req :get (str local "/f/data")) :ignore [[:body]])
     (req :get (str local "/b/data"))
     ;; Camunda has activity instance ids of its own; the file's value info differs
     (assoc (query "/variable-instance" {:taskIdIn "${t}" :sortBy "variableName" :sortOrder "asc"})
            :drop ["activityInstanceId"])
     (query "/process-instance/${pi}/variables" {:deserializeValues "false"})
     (req :get "/task/${t}/variables")
     (req :delete (str local "/b"))
     (req :delete (str local "/f"))
     (req :get local)
     variables]))

(def ^:private completion
  [(req :post "/task/${t}/complete" {:variables {:done {:value true}} :withVariablesInReturn true})
   tasks
   task
   (req :post "/task/${t}/claim" {:userId "x"})
   (req :post "/task/${t}/unclaim")
   (req :post "/task/${t}/assignee" {:userId "x"})
   (req :post "/task/${t}/delegate" {:userId "x"})
   (req :post "/task/${t}/resolve" {})
   (req :post "/task/${t}/complete" {})
   (req :post "/task/${t}/bpmnError" {:errorCode "bad"})
   (req :post "/task/${t}/bpmnEscalation" {:escalationCode "up"})
   (req :put "/task/${t}" {})
   (req :get "/task/${t}/variables")
   (req :get "/task/${t}/variables/a")
   (req :put "/task/${t}/variables/a" {:value 1})
   (req :post "/task/${t}/variables" {:modifications {:a {:value 1}}})
   (req :delete "/task/${t}/variables/a")])

(def ^:private errors
  [(req :post "/task/${t}/bpmnError" {})
   (req :post "/task/${t}/bpmnError" {:errorCode ""})
   (req :post "/task/${t}/bpmnError" {:errorCode "bad" :errorMessage "boom"
                                      :variables {:v {:value 2}}})
   ;; Camunda's execution of the handler is the process instance; ours is its step (DESIGN)
   (assoc tasks :drop ["executionId"])
   variables])

(def ^:private uncaught
  [(req :post "/task/${t}/bpmnError" {:errorCode "other"})
   cleanup])

(def ^:private escalations
  [(req :post "/task/${t}/bpmnEscalation" {})
   (req :post "/task/${t}/bpmnEscalation" {:escalationCode "zz"})
   task
   (req :post "/task/${t}/bpmnEscalation" {:escalationCode "up" :variables {:v {:value 3}}})
   tasks
   variables])

(def ^:private timeout
  [(assoc (query "/job" {:processInstanceId "${pi}"}) :ignore [[:body]]
          :save {:job [:body 0 "id"]})
   (req :post "/job/${job}/execute")
   variables
   task
   (query "/job/count" {:processInstanceId "${pi}"})])

(def ^:private suspended
  [(req :put "/process-instance/${pi}/suspended" {:suspended true})
   task
   (req :post "/task/${t}/claim" {:userId "ann"})
   (req :post "/task/${t}/assignee" {:userId "x"})
   (req :post "/task/${t}/delegate" {:userId "x"})
   (req :post "/task/${t}/resolve" {})
   (req :post "/task/${t}/complete" {})
   (req :post "/task/${t}/bpmnError" {:errorCode "bad"})
   (req :post "/task/${t}/bpmnEscalation" {:escalationCode "up"})
   (req :put "/task/${t}" {})
   (req :put "/task/${t}/localVariables/a" {:value 1})
   task
   variables])

;; client ids, unique per run: Camunda refuses one that was ever used
(def ^:private run-id (subs (str (random-uuid)) 0 8))
(defn- cid
  [s]
  (str s "-" run-id))

(defn- create
  [id body]
  (req :post "/task/create" (assoc body :id (cid id))))
(defn- on
  [method id suffix & [body]]
  (req method (str "/task/" (cid id) suffix) body))

(def ^:private standalone
  [(create "a" {:name "A" :description "d" :owner "o" :delegationState "PENDING" :priority 3
                :due "2027-05-05T00:00:00.000+0100" :processInstanceId "ignored" :formKey "x"})
   (on :get "a" "")
   (create "a" {})
   (create "b" {:parentTaskId "nope"})
   (req :post "/task/create" {:id (apply str (repeat 65 "x"))})
   (create "c" {:delegationState "bad"})
   (on :post "a" "/resolve" {})
   (on :get "a" "")
   (on :post "a" "/claim" {:userId "u1"})
   (on :post "a" "/unclaim")
   (on :post "a" "/claim" {:userId "u1"})
   (on :post "a" "/claim" {:userId "u2"})
   (on :post "a" "/delegate" {:userId "u3"})
   (on :get "a" "")
   (on :put "a" "" {:name "A2" :id "other"})
   (on :get "a" "")
   (req :put "/task/nope" {})
   (on :post "a" "/bpmnError" {:errorCode "x"})
   (on :put "a" "/variables/v" {:value 1})
   (on :get "a" "/variables")
   (on :get "a" "/localVariables/v")
   (create "s" {:parentTaskId (cid "a") :name "S"})
   (create "ss" {:parentTaskId (cid "s")})
   (on :get "s" "")
   (query "/task" {:parentTaskId (cid "a")})
   (on :get "ss" "/variables")
   (on :put "ss" "/variables/v" {:value 2})
   (on :put "ss" "/variables/w" {:value 3})
   (on :put "ss" "/localVariables/l" {:value 4})
   (on :get "a" "/variables")
   (on :get "ss" "/localVariables")
   (on :post "a" "/complete" {})
   (on :get "a" "")
   (on :get "s" "")
   (on :get "ss" "")
   (on :get "a" "/variables")
   (on :delete "a" "")
   (req :delete "/task/nope")
   (create "d" {})
   (create "e" {:parentTaskId (cid "d")})
   (on :delete "d" "")
   (on :get "e" "")])

(def ^:private links
  (let [add (fn [body] (on :post "l" "/identity-links" body))
        remove! (fn [body] (on :post "l" "/identity-links/delete" body))
        shown (fn [type] (query (str "/task/" (cid "l") "/identity-links") {:type type}))]
    [(create "l" {:assignee "ann"})
     (on :get "l" "/identity-links")
     (add {:userId "u1" :type "candidate"})
     (on :get "l" "/identity-links")
     (add {:groupId "g1" :type "candidate"})
     (shown "candidate")
     (remove! {:groupId "g1" :type "candidate"})
     (remove! {:groupId "g1" :type "candidate"})
     (add {:userId "bo" :type "assignee"})
     (add {:userId "cy" :type "owner"})
     (on :get "l" "")
     (on :get "l" "/identity-links")
     (add {:userId "u1" :groupId "g1" :type "candidate"})
     (add {:type "candidate"})
     (add {:groupId "g1" :type "assignee"})
     (remove! {:userId "u1"})
     (remove! {:groupId "g1" :type "owner"})
     (remove! {:userId "zz" :type "assignee"})
     (remove! {:userId "u1" :type "candidate"})
     (remove! {:userId "zz" :type "owner"})
     (on :get "l" "/identity-links")
     (req :get "/task/nope/identity-links")
     (req :post "/task/nope/identity-links" {:userId "u" :type "candidate"})
     (req :post "/task/nope/identity-links/delete" {:userId "u" :type "candidate"})
     (on :delete "l" "")]))

(def ^:private comment-drop ["userId" "links"])

(defn- multipart
  [path fields files]
  {:method :post :path (str "/engine-rest" path) :multipart {:fields fields :files files}
   :drop ["links"]})

(def ^:private notes
  (let [c "/task/${t}/comment"
        a "/task/${t}/attachment"
        pc "/process-instance/${pi}/comment"
        step (fn [r] (update r :drop #(into comment-drop %)))]
    (mapv
     step
     [(assoc (req :post (str c "/create") {:message " one\n" :processInstanceId "${pi}"})
             :save {:c1 [:body "id"]})
      (assoc (req :post (str c "/create") {:message "two"}) :save {:c2 [:body "id"]})
      (req :post (str c "/create") {})
      (req :get c)
      (req :get (str c "/${c1}"))
      (req :get (str c "/nope"))
      (req :put c {:id "${c1}" :message "edited"})
      (req :put c {:id "nope" :message "x"})
      (req :put c {:message "x"})
      (req :put c {:id "${c1}"})
      (req :get pc)
      (req :put pc {:id "${c1}" :message "again"})
      (req :put pc {:id "${c2}" :message "no"})
      (req :get "/process-instance/nope/comment")
      (req :delete (str c "/${c2}"))
      (req :delete (str c "/${c2}"))
      (req :delete (str pc "/${c1}"))
      (req :get c)
      (req :post "/task/nope/comment/create" {:message "x"})
      (req :get "/task/nope/comment")
      (req :get "/task/nope/comment/x")
      (req :put "/task/nope/comment" {:id "x" :message "x"})
      (req :delete "/task/nope/comment")
      (assoc (multipart (str a "/create") {:attachment-name "n" :attachment-description "d"
                                           :attachment-type "t"}
                        [["content" "m.txt" model]])
             :save {:a1 [:body "id"]})
      (assoc (multipart (str a "/create") {:url "http://example.com/x"} []) :save {:a2 [:body "id"]})
      (multipart (str a "/create") {:attachment-name "none"} [])
      (multipart "/task/nope/attachment/create" {:url "u"} [])
      (req :post (str a "/create") {})
      (req :get a)
      (req :get (str a "/${a1}"))
      (req :get (str a "/nope"))
      (assoc (req :get (str a "/${a1}/data")) :ignore [[:body]])
      (req :get (str a "/${a2}/data"))
      (query "/task/${t}" {:withCommentAttachmentInfo "true"})
      (req :delete (str a "/${a2}"))
      (req :delete (str a "/nope"))
      (req :get "/task/nope/attachment")
      (req :post "/task/${t}/complete" {})
      (req :get c)
      (assoc (req :get a) :drop ["removalTime"])
      (req :put c {:id "x" :message "x"})
      (req :delete c)
      (req :delete (str a "/${a1}"))
      (req :get pc)
      (req :delete pc)
      (req :get pc)])))

;; a subtask of a process task, and what identity links do to its listeners
(def ^:private process-subtasks
  [(create "p" {:parentTaskId "${t}"})
   (req :get "/task/${t}/identity-links?type=assignee")
   (req :post "/task/${t}/identity-links" {:groupId "gx" :type "candidate"})
   variables
   (req :post "/task/${t}/identity-links/delete" {:groupId "gx" :type "candidate"})
   variables
   (req :post "/task/${t}/identity-links" {:userId "zed" :type "assignee"})
   task
   variables
   (req :delete "/task/${t}")
   (on :put "p" "/variables/sub" {:value "s"})
   (on :get "p" "/variables/who")
   variables
   (req :post "/task/${t}/complete" {})
   (on :get "p" "")])

(def ^:private scenarios
  (vec (for [[id steps] {:lifecycle lifecycle
                         :variables task-variables
                         :completion completion
                         :bpmn-error errors
                         :uncaught-error uncaught
                         :escalation escalations
                         :timeout timeout
                         :suspended suspended
                         :standalone standalone
                         :identity-links links
                         :notes notes
                         :process-subtasks process-subtasks}]
         {:id id
          :steps (vec (concat [deploy] start steps
                              [(assoc (req :delete "/deployment/${dep}") :query {:cascade "true"})]))})))

;; Needs Docker (or CAMUNDA_URL).
(deftest ^:differential task-scenarios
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
                (is (empty? diffs) (pr-str (vec diffs))))))
          (finally ((:stop target)) ((:stop camunda))))))))
