;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.restart-test
  "Restart of finished process instances against Camunda 7.24 and an in-process target on H2. Each
   scenario is a function run on both sides; it returns what a caller sees (the status, type and
   message of every restart, the new instances and their history) with ids removed, and the lists
   must be equal. Camunda's job executor must be off and its REST API needs a login (CAMUNDA_USER and
   CAMUNDA_PASSWORD, default demo). Messages of an unknown instruction type are Jackson's text in
   Camunda, so only the status is compared."
  (:require [clojure.string :as str]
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
             :db/url (str "jdbc:h2:mem:rst" (random-uuid)
                          ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")}
        ds (datasource/open (assoc cfg :db/pool {:max-size 8}))
        _ (migrate/migrate! :h2 ds)
        command (cmd/service {:ds ds :kind :h2 :project! proj/project!
                              :load-model (deploy/model-loader :h2)})
        stop (adapter/start (routes/handler {:compat? true :deploy (deploy/service {:ds ds :kind :h2 :command command})})
                            {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
    {:url (str "http://127.0.0.1:" (:port (meta stop)))
     :stop (fn [] (stop) (.close ^java.io.Closeable ds))}))

(def ^:dynamic *side* nil)

(defn- call
  ([method path] (call method path nil))
  ([method path body]
   (let [r (h/send-step (str (:url *side*) "/engine-rest")
                        (cond-> {:method method :path path}
                          body (assoc :body body)
                          (:auth *side*) (assoc :auth (:auth *side*)))
                        {})]
     (assoc r :ok? (< (:status r) 300)))))

(defn- ok!
  [method path & [body]]
  (let [r (call method path body)]
    (when-not (:ok? r) (throw (ex-info (str method " " path " " (pr-str r)) r)))
    (:body r)))

(def ^:private uuid-re #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn- clean
  [s]
  (-> (str s)
      (str/replace uuid-re "<id>")
      (str/replace #"(rstmain|rstother):\d+:" "$1:N:")
      (str/replace #"'\d+'" "'<n>'")))

(defn- deploy!
  [& models]
  (let [r (h/send-step (str (:url *side*) "/engine-rest")
                       (cond-> {:method :post :path "/deployment/create"
                                :multipart {:fields {:deployment-name "rst"}
                                            :files (mapv (fn [i m] [(str "f" i) (str m ".bpmn")
                                                                    (str "test/differential/models/" m ".bpmn")])
                                                         (range) models)}}
                         (:auth *side*) (assoc :auth (:auth *side*)))
                       {})]
    (assert (= 200 (:status r)) (pr-str r))
    (get-in r [:body "id"])))

(defn- undeploy!
  [dep]
  (call :delete (str "/deployment/" dep "?cascade=true&skipCustomListeners=true")))

(defn- vars
  [m]
  (into {} (map (fn [[k v]] [(name k) (if (map? v) v {:value v :type (if (string? v) "String" "Integer")})])) m))

(defn- start!
  [key & [m bk]]
  (get (ok! :post (str "/process-definition/key/" key "/start")
            (cond-> {:variables (vars (or m {}))} bk (assoc :businessKey bk)))
       "id"))

(defn- def-id
  [key]
  (get (ok! :get (str "/process-definition/key/" key)) "id"))

(defn- task-of
  [pi activity]
  (get (first (ok! :get (str "/task?processInstanceId=" pi "&taskDefinitionKey=" activity))) "id"))

(defn- complete!
  [pi activity]
  (ok! :post (str "/task/" (task-of pi activity) "/complete") {}))

(defn- finished
  "A run completed through A and B, X, Y."
  [key m bk]
  (let [pi (start! key m bk)]
    (doseq [a ["A" "B" "X" "Y"]] (complete! pi a))
    pi))

(defn- canceled
  [key m bk]
  (let [pi (start! key m bk)]
    (ok! :delete (str "/process-instance/" pi))
    pi))

;;; observations

(defn- described
  "What a new instance looks like, by the restarted instance's position in `olds`."
  [olds h]
  (let [pi (get h "id")]
    {:from (.indexOf ^java.util.List olds (get h "restartedProcessInstanceId"))
     :bk (get h "businessKey")
     :state (get h "state")
     :start (get h "startActivityId")
     :vars (vec (sort-by pr-str
                         (map (juxt #(get % "name") #(get % "type") #(get % "value"))
                              (ok! :get (str "/history/variable-instance?processInstanceId=" pi)))))
     :tasks (vec (sort (map #(get % "taskDefinitionKey") (ok! :get (str "/task?processInstanceId=" pi)))))
     :activities (vec (sort-by pr-str
                               (for [a (ok! :get (str "/history/activity-instance?processInstanceId=" pi))
                                     :when (not (re-find #"(?i)gateway|boundary" (get a "activityType")))]
                                 [(get a "activityId") (get a "canceled")])))}))

(defn- news
  [olds known]
  (->> (ok! :get "/history/process-instance")
       (remove #(known (get % "id")))
       (filter #(some #{(get % "restartedProcessInstanceId")} olds))
       (map #(described olds %))
       (sort-by pr-str)
       vec))

(defn- operations
  [pd]
  (vec (sort-by pr-str
                (for [o (ok! :get (str "/history/user-operation?operationType=RestartProcessInstance"
                                       "&processDefinitionId=" pd))]
                  [(get o "operationType") (get o "entityType") (get o "category") (get o "property")
                   (get o "newValue") (nil? (get o "processInstanceId"))]))))

(defn- all-ids
  []
  (set (map #(get % "id") (ok! :get "/history/process-instance"))))

(defn- restart!
  "Restarts; the observation is the status, type and message, and the new instances. An unknown
   instruction type is a 400 with Jackson's text in Camunda, so only its status is compared."
  [pd olds body]
  (let [known (all-ids)
        r (call :post (str "/process-definition/" pd "/restart") body)]
    (if (some #(= "bogus" (:type %)) (:instructions body))
      [:restart (:status r)]
      [:restart (:status r) (some-> r :body (get "type")) (some-> r :body (get "message") clean)
       (when (:ok? r) (news olds known))])))

(defn- before
  [activity & [m]]
  (merge {:type "startBeforeActivity" :activityId activity} m))
(defn- after
  [activity & [m]]
  (merge {:type "startAfterActivity" :activityId activity} m))
(defn- transition
  [flow & [m]]
  (merge {:type "startTransition" :transitionId flow} m))

;;; scenarios

(defn- basic
  []
  (let [pd (def-id "rstmain")
        a (finished "rstmain" {:x 1 :y "a"} "bk-a")
        b (canceled "rstmain" {:x 2} "bk-b")
        olds [a b]]
    [(restart! pd olds {:processInstanceIds [a] :instructions [(before "B")]})
     (restart! pd olds {:processInstanceIds [b] :instructions [(before "A")]})
     (restart! pd olds {:processInstanceIds [b] :instructions [(after "A")] :withoutBusinessKey true})
     (restart! pd olds {:processInstanceIds [a] :instructions [(transition "f3")]})
     (restart! pd olds {:processInstanceIds [a] :instructions [(before "e")]})
     (restart! pd olds {:processInstanceIds [a] :instructions [(before "B") (before "Y")]})
     (operations pd)]))

(defn- query
  []
  (let [pd (def-id "rstmain")
        a (finished "rstmain" {} "q1")
        b (finished "rstmain" {} "q2")
        olds [a b]]
    [(restart! pd olds {:historicProcessInstanceQuery {:processInstanceBusinessKey "q1"}
                        :instructions [(before "B")]})
     (restart! pd olds {:historicProcessInstanceQuery {:processInstanceBusinessKey "q1"}
                        :processInstanceIds [a b] :instructions [(before "B")]})
     (restart! pd olds {:historicProcessInstanceQuery {:processInstanceBusinessKey "none"}
                        :instructions [(before "B")]})
     (operations pd)]))

(defn- variables
  []
  (let [pd (def-id "rstmain")
        a (start! "rstmain" {:x 1 :z "zz" :o "orig"} "v")
        _ (ok! :put (str "/process-instance/" a "/variables/x") {:value 5 :type "Integer"})
        _ (ok! :put (str "/process-instance/" a "/variables/y") {:value "late" :type "String"})
        _ (ok! :delete (str "/process-instance/" a "/variables/z"))
        _ (doseq [t ["A" "B" "X" "Y"]] (complete! a t))]
    [(restart! pd [a] {:processInstanceIds [a] :instructions [(before "B")]})
     (restart! pd [a] {:processInstanceIds [a] :instructions [(before "B")] :initialVariables true})]))

(defn- errors
  []
  (let [pd (def-id "rstmain")
        a (finished "rstmain" {} "e")
        open (start! "rstmain" {} "open")
        o (finished "rstother" {} "o")
        olds [a open o]
        ins [(before "B")]]
    [(restart! pd olds {:processInstanceIds [a]})
     (restart! pd olds {:processInstanceIds [a] :instructions []})
     (restart! pd olds {:processInstanceIds [a] :instructions [{:type "cancel" :activityId "A"}]})
     (restart! pd olds {:instructions ins})
     (restart! pd olds {:processInstanceIds [] :instructions ins})
     (restart! pd olds {:processInstanceIds [nil] :instructions ins})
     (restart! pd olds {:processInstanceIds ["nope"] :instructions ins})
     (restart! pd olds {:processInstanceIds [open] :instructions ins})
     (restart! pd olds {:processInstanceIds [a open] :instructions ins})
     (restart! pd olds {:processInstanceIds [o] :instructions ins})
     (restart! "nope" olds {:processInstanceIds [a] :instructions ins})
     (restart! pd olds {:processInstanceIds [a] :instructions [(before "zz")]})
     (restart! pd olds {:processInstanceIds [a] :instructions [(after "zz")]})
     (restart! pd olds {:processInstanceIds [a] :instructions [(transition "zz")]})
     (restart! pd olds {:processInstanceIds [a] :instructions [(before "B") (before "zz")]})
     (restart! pd olds {:processInstanceIds [a] :instructions [(after "e")]})
     (restart! pd olds {:processInstanceIds [a] :instructions [{:type "startBeforeActivity"}]})
     (restart! pd olds {:processInstanceIds [a] :instructions [{:type "startTransition"}]})
     (restart! pd olds {:processInstanceIds [a] :instructions [{:type "bogus"}]})
     (restart! pd olds {:historicProcessInstanceQuery {:processInstanceBusinessKey "open"} :instructions ins})
     (operations pd)
     (count (ok! :get "/history/process-instance"))]))

(defn- suspended
  []
  (let [pd (def-id "rstmain")
        a (finished "rstmain" {} "s")]
    (ok! :put (str "/process-definition/" pd "/suspended") {:suspended true :includeProcessInstances false})
    [(restart! pd [a] {:processInstanceIds [a] :instructions [(before "B")]})
     (count (ok! :get "/history/process-instance"))]))

(def ^:private scenarios
  {:basic [["rst-main" "rst-other"] basic]
   :query [["rst-main" "rst-other"] query]
   :variables [["rst-main" "rst-other"] variables]
   :errors [["rst-main" "rst-other"] errors]
   :suspended [["rst-main" "rst-other"] suspended]})

(defn- camunda-auth
  []
  {:user (or (System/getenv "CAMUNDA_USER") "demo")
   :pass (or (System/getenv "CAMUNDA_PASSWORD") "demo")})

(defn- observe
  [side [models scenario]]
  (binding [*side* side]
    (let [dep (apply deploy! models)]
      (try (scenario)
           (catch Exception e [{:error (ex-message e) :data (ex-data e)}])
           (finally (undeploy! dep))))))

;; Needs Docker (or CAMUNDA_URL).
(deftest ^:differential restart-scenarios
  (let [cfg (assoc (h/config) :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"})]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (start-target)
            only (some-> (System/getenv "RST_ONLY") (str/split #",") (->> (map keyword) set))]
        (try
          (doseq [[id sc] (sort-by key scenarios)
                  :when (or (nil? only) (only id))]
            (testing (name id)
              (let [c (observe (assoc camunda :auth (camunda-auth)) sc)
                    t (observe target sc)]
                (is (not-any? :error c) (pr-str c))
                (is (= (count c) (count t)) (pr-str (filter :error t)))
                (doseq [[i x y] (map vector (range) c t)]
                  (is (= x y) (str (name id) " step " i))))))
          (finally ((:stop target)) ((:stop camunda))))))))
