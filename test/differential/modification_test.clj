;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.modification-test
  "Process instance modification against Camunda 7.24 and an in-process target on H2. Each
   scenario is a function run on both sides; it returns what a caller sees (the status, type and
   message of every modification, and a snapshot of the instance after it) with ids removed, and
   the two lists must be equal. Camunda's job executor must be off, and its REST API needs a login
   (CAMUNDA_USER and CAMUNDA_PASSWORD, default demo) for the user operation log. By design these
   differ and are normalized or avoided:
   - a local variable written for a start lands in the nearest enclosing scope of the started
     activity, not on an execution of its own (DESIGN D8.2);
   - an unknown or missing instruction type is a 400 whose body is Jackson's text in Camunda (JSON
     here), so only the status is compared;
   - ids in messages are replaced, so an unknown id may differ in its text."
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
             :db/url (str "jdbc:h2:mem:mod" (random-uuid)
                          ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")}
        ds (datasource/open (assoc cfg :db/pool {:max-size 8}))
        _ (migrate/migrate! :h2 ds)
        command (cmd/service {:ds ds :kind :h2 :project! proj/project!
                              :load-model (deploy/model-loader :h2)})
        stop (adapter/start (routes/handler {:compat? true :deploy (deploy/service {:ds ds :kind :h2 :command command})})
                            {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
    {:url (str "http://127.0.0.1:" (:port (meta stop)))
     :stop (fn [] (stop) (.close ^java.io.Closeable ds))}))

;;; calls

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
      (str/replace #"(modmain|modcomp|modlisten):\d+:" "$1:N:")))

;;; deployment and starting

(defn- deploy!
  [& models]
  (let [r (h/send-step (str (:url *side*) "/engine-rest")
                       (cond-> {:method :post :path "/deployment/create"
                                :multipart {:fields {:deployment-name "mod"}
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

(defn- start!
  [key & [vars]]
  (get (ok! :post (str "/process-definition/key/" key "/start") {:variables (or vars {})}) "id"))

(defn- var-value
  [v]
  (if (map? v) v {:value v :type (if (string? v) "String" "Integer")}))

(defn- vars
  [m]
  (into {} (map (fn [[k v]] [(name k) (var-value v)])) m))

;;; reading

(defn- instance-tree
  [pi]
  (:body (call :get (str "/process-instance/" pi "/activity-instances"))))

(defn- aids
  "Ids of the activity (or transition) instances of an activity, in a stable order."
  [pi activity]
  (let [out (volatile! [])]
    (letfn [(walk [n]
              (when (= activity (get n "activityId")) (vswap! out conj (get n "id")))
              (run! walk (get n "childActivityInstances"))
              (run! walk (get n "childTransitionInstances")))]
      (walk (instance-tree pi)))
    @out))

(defn- aid
  [pi activity]
  (or (first (aids pi activity)) (throw (ex-info (str "no instance of " activity) {}))))

(defn- by-counter
  "Activity instance ids of an activity, ordered by their loopCounter."
  [pi activity]
  (let [counters (into {} (map (juxt #(get % "activityInstanceId") #(get % "value")))
                       (filter #(= "loopCounter" (get % "name"))
                               (ok! :get (str "/variable-instance?processInstanceIdIn=" pi))))]
    (sort-by #(counters % 99) (aids pi activity))))

(defn- tree
  [n]
  (let [process? (= "processDefinition" (get n "activityType"))]
    [(if process? "process" (get n "activityId"))
     (get n "activityType")
     (vec (sort-by pr-str (concat (map tree (get n "childActivityInstances"))
                                  (map (fn [t] ["transition" (get t "activityId") (get t "activityType")])
                                       (get n "childTransitionInstances")))))]))

(defn- owner
  [pi v]
  (let [a (get v "activityInstanceId")]
    (if (= a pi) "process" (str/replace (str a) #":.*" ""))))

(defn- job-defs
  [pd]
  (into {} (map (fn [d] [(get d "id") [(get d "activityId") (get d "jobType") (get d "jobConfiguration")]]))
        (ok! :get (str "/job-definition?processDefinitionId=" pd))))

(defn- snapshot
  [pi]
  (let [at (call :get (str "/process-instance/" pi "/activity-instances"))
        hist (ok! :get (str "/history/process-instance/" pi))]
    (merge
     {:state (get hist "state")}
     (when (:ok? at)
       (let [pd (get-in at [:body "processDefinitionId"])
             defs (job-defs pd)]
         {:tree (tree (:body at))
          :vars (vec (sort-by pr-str
                              (map (fn [v] [(owner pi v) (get v "name") (get v "type") (get v "value")])
                                   (ok! :get (str "/variable-instance?deserializeValues=false&processInstanceIdIn=" pi)))))
          :tasks (vec (sort (map #(get % "taskDefinitionKey") (ok! :get (str "/task?processInstanceId=" pi)))))
          :external (vec (sort (map #(get % "activityId") (ok! :get (str "/external-task?processInstanceId=" pi)))))
          :jobs (vec (sort-by pr-str (for [j (ok! :get (str "/job?processInstanceId=" pi))]
                                       [(defs (get j "jobDefinitionId")) (get j "retries")])))
          :subscriptions (vec (sort-by pr-str
                                       (for [s (ok! :get (str "/event-subscription?processInstanceId=" pi))]
                                         [(get s "eventType") (get s "eventName") (get s "activityId")])))
          :children (count (ok! :get (str "/process-instance?superProcessInstance=" pi)))})))))

(defn- activities
  "Historic activity instances of tasks, scopes and events; gateways (one entry per arrival in
   Camunda) and armed boundary events are left out."
  [pi]
  (vec (sort-by pr-str
                (for [a (ok! :get (str "/history/activity-instance?processInstanceId=" pi))
                      :when (not (re-find #"(?i)gateway|boundary|start" (get a "activityType")))]
                  [(get a "activityId") (get a "canceled") (some? (get a "endTime"))]))))

(defn- operations
  [pi]
  (vec (sort-by pr-str
                (for [o (ok! :get (str "/history/user-operation?processInstanceId=" pi))]
                  [(get o "operationType") (get o "entityType") (get o "category") (get o "annotation")]))))

;;; actions

(defn- mod!
  "Modifies; the observation is the status, type and message and the instance after it."
  ([pi instructions] (mod! pi instructions nil))
  ([pi instructions opts]
   (let [r (call :post (str "/process-instance/" pi "/modification")
                 (merge {:instructions instructions} opts))]
     [:mod (:status r) (some-> r :body (get "type")) (some-> r :body (get "message") clean)
      (when (:ok? r) (snapshot pi))])))

(defn- task-of
  [pi activity]
  (get (first (ok! :get (str "/task?processInstanceId=" pi "&taskDefinitionKey=" activity))) "id"))

(defn- complete!
  [pi activity]
  [:complete activity (:status (call :post (str "/task/" (task-of pi activity) "/complete") {}))
   (snapshot pi)])

(defn- before
  [activity & [m]]
  (merge {:type "startBeforeActivity" :activityId activity} m))
(defn- after
  [activity & [m]]
  (merge {:type "startAfterActivity" :activityId activity} m))
(defn- transition
  [flow & [m]]
  (merge {:type "startTransition" :transitionId flow} m))
(defn- cancel-instance
  [id]
  {:type "cancel" :activityInstanceId id})
(defn- cancel-transition
  [id]
  {:type "cancel" :transitionInstanceId id})
(defn- cancel-all
  [activity & [m]]
  (merge {:type "cancel" :activityId activity} m))

;;; scenarios

(defn- basic
  []
  (let [pi (start! "modmain")]
    [(snapshot pi)
     (mod! pi [(before "D")])
     (mod! pi [(before "B")])
     (mod! pi [(after "A")])
     (mod! pi [(transition "f5")])
     (mod! pi [(transition "f6")])
     (mod! pi [(cancel-instance (aid pi "A"))])
     (mod! pi [(cancel-all "D")])
     (mod! pi [(before "e")])
     (mod! pi [(before "s")])
     (activities pi)
     (operations pi)]))

(defn- order
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(cancel-all "A") (before "D")])
     (mod! pi [(before "C") (cancel-all "C")])
     (mod! pi [(before "C") (cancel-all "C" {:cancelCurrentActiveActivityInstances true})])
     (mod! pi [(before "B") (before "B") (cancel-all "B")])
     (mod! pi [(cancel-all "D") (cancel-all "B")])
     (mod! pi [(cancel-all "B") (before "A")])
     (activities pi)]))

(defn- errors
  []
  (let [pi (start! "modmain")
        sub (start! "modmain")]
    (mod! sub [(before "Y")])
    (mod! sub [(before "Y" {:ancestorActivityInstanceId sub})])
    [(mod! pi [(before "zz")])
     (mod! pi [(after "zz")])
     (mod! pi [(transition "zz")])
     (mod! pi [(before "f1")])
     (mod! pi [{:type "startBeforeActivity"}])
     (mod! pi [{:type "startAfterActivity"}])
     (mod! pi [{:type "startTransition" :activityId "A"}])
     (mod! pi [{:type "cancel"}])
     (mod! pi [{:type "cancel" :activityId "A" :activityInstanceId (aid pi "A")}])
     (take 2 (mod! pi [{:type "bogus"}]))
     (take 2 (mod! pi [{}]))
     (mod! pi [(after "e")])
     (mod! pi [(after "fork")])
     (mod! pi [(cancel-instance "zz")])
     (mod! pi [(cancel-transition "zz")])
     (mod! pi [(cancel-all "zz")])
     (mod! pi [(before "Y" {:ancestorActivityInstanceId "zz"})])
     (mod! pi [(before "Y" {:ancestorActivityInstanceId (aid pi "A")})])
     (mod! sub [(before "X")])
     (mod! sub [(before "ss")])
     (mod! "nope" [(before "A")])
     (mod! pi [])
     (mod! pi [(cancel-instance (aid pi "A")) (before "zz")])
     (snapshot pi)
     (mod! sub [(before "X" {:ancestorActivityInstanceId (aid sub "S")})])
     (snapshot sub)
     (mod! pi [(before "D" {:variables {"x" {:value "1" :type "Integer"}}})])
     (mod! pi [(before "D" {:variables {"x" {:value "a" :type "Bogus"}}})])
     (mod! pi [(before "D" {:variables {"x" {:value "a" :type "Integer"}}})])]))

(defn- suspended
  []
  (let [pi (start! "modmain")]
    (ok! :put (str "/process-instance/" pi "/suspended") {:suspended true})
    [(mod! pi [(before "D")])
     (mod! pi [])]))

(defn- scopes
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "Y")])
     (mod! pi [(before "Y" {:ancestorActivityInstanceId pi})])
     (mod! pi [(before "X")])
     (mod! pi [(before "X" {:ancestorActivityInstanceId (aid pi "S")})])
     (mod! pi [(cancel-instance (first (aids pi "Y")))])
     (mod! pi [(transition "sf2" {:ancestorActivityInstanceId (aid pi "S")})])
     (mod! pi [(before "se" {:ancestorActivityInstanceId (aid pi "S")})])
     (mod! pi [(cancel-all "S")])
     (mod! pi [(transition "sf1")])
     (mod! pi [(before "ss")])
     (mod! pi [(cancel-all "Y")])
     (mod! pi [(cancel-all "X")])
     (activities pi)]))

(defn- scope-climb
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "Y")])
     (mod! pi [(cancel-instance (aid pi "Y"))])
     (mod! pi [(before "X")])
     (mod! pi [(cancel-instance (aid pi "X")) (before "Y")])
     (mod! pi [(cancel-instance (aid pi "A"))])
     (activities pi)
     (operations pi)]))

(defn- variables
  []
  (let [pi (start! "modmain" (vars {"a" 1}))
        typed (fn [v & [local]] (cond-> {:value v :type "String"} local (assoc :local true)))]
    [(mod! pi [(before "D" {:variables {"v" (typed "x") "a" {:value 5 :type "Integer"}}})])
     (mod! pi [(before "Y" {:variables {"w" (typed "y") "v2" (typed "z" true)}})])
     (mod! pi [(before "B" {:variables {"b" (typed "bb")}})])
     (mod! pi [(transition "f4" {:variables {"t" (typed "tt")}})])
     (mod! pi [(after "D" {:variables {"u" (typed "uu")}})])
     (mod! pi [(before "M#multiInstanceBody" {:variables {"m" (typed "mm")}})])
     (mod! pi [(cancel-all "D")])]))

(defn- annotation
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "D")] {:annotation "first"})
     (mod! pi [(before "D")] {:skipCustomListeners true :skipIoMappings true})
     (operations pi)]))

(defn- multi-instance
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "M#multiInstanceBody")])
     (mod! pi [(before "M")])
     (mod! pi [(cancel-instance (first (by-counter pi "M")))])
     (mod! pi [(cancel-all "M")])
     (mod! pi [(before "M")])
     (mod! pi [(before "Q")])
     (mod! pi [(before "Q")])
     (mod! pi [(before "Q#multiInstanceBody")])
     (complete! pi "Q")
     (mod! pi [(cancel-all "Q#multiInstanceBody")])
     (mod! pi [(before "M#multiInstanceBody")])
     (complete! pi "M")
     (mod! pi [(cancel-instance (first (by-counter pi "M")))])
     (mod! pi [(cancel-instance (first (by-counter pi "M")))])
     (mod! pi [(cancel-instance (first (by-counter pi "M")))])
     (activities pi)]))

(defn- fetch-external
  [pi]
  (let [ts (ok! :post "/external-task/fetchAndLock"
                {:workerId "w" :maxTasks 10
                 :topics [{:topicName "modtopic" :lockDuration 100000 :processInstanceId pi}]})]
    (vec (sort (map #(get % "activityId") ts)))))

(defn- async
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "AS")])
     (mod! pi [(cancel-transition (aid pi "AS"))])
     (mod! pi [(before "AS")])
     (mod! pi [(cancel-all "AS")])
     (mod! pi [(before "AF")])
     (complete! pi "AF")
     (mod! pi [(cancel-all "AF")])
     (mod! pi [(before "AS")])
     (mod! pi [(cancel-instance (aid pi "AS"))])
     (mod! pi [(cancel-transition (aid pi "A"))])
     (activities pi)]))

(defn- external
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "AS")])
     (let [job (get (first (ok! :get (str "/job?processInstanceId=" pi))) "id")]
       [:execute (:status (call :post (str "/job/" job "/execute")))])
     (snapshot pi)
     (fetch-external pi)
     (mod! pi [(cancel-all "AS")])
     (snapshot pi)]))

(defn- events
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "MC")])
     (mod! pi [(before "TC")])
     (mod! pi [(cancel-all "MC")])
     (mod! pi [(before "MC")])
     (mod! pi [(before "bt")])
     (mod! pi [(before "B")])
     (mod! pi [(before "bm")])
     (mod! pi [(before "btEnd")])
     (mod! pi [(cancel-all "B")])
     (mod! pi [(before "C")])
     (mod! pi [(before "ESU")])
     (mod! pi [(before "esStart")])
     (mod! pi [(cancel-all "ESU")])
     (mod! pi [(before "S")])
     (mod! pi [(cancel-all "S")])
     (activities pi)]))

(defn- messages
  []
  (let [pi (start! "modmain")
        correlate (fn [name] [:message name (:status (call :post "/message" {:messageName name :processInstanceId pi}))
                              (snapshot pi)])]
    [(mod! pi [(before "MC")])
     (correlate "mcmsg")
     (mod! pi [(before "B")])
     (correlate "bmmsg")
     (mod! pi [(cancel-all "B")])
     (correlate "bmmsg")
     (correlate "esmsg")
     (mod! pi [(before "TC")])
     (mod! pi [(cancel-all "TC")])]))

(defn- call-activity
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "CA")])
     (mod! pi [(before "CA")])
     (let [child (get (first (ok! :get (str "/process-instance?superProcessInstance=" pi))) "id")]
       [:child (some? child) (snapshot child)])
     (mod! pi [(cancel-instance (first (aids pi "CA")))])
     (mod! pi [(before "CA")])
     (let [child (get (first (ok! :get (str "/process-instance?superProcessInstance=" pi))) "id")]
       (complete! child "CT"))
     (snapshot pi)
     (mod! pi [(cancel-all "CA")])
     (activities pi)]))

(defn- compensation
  []
  (let [pi (start! "modcomp")]
    [(complete! pi "U1")
     (mod! pi [(before "thr")])
     (snapshot pi)
     (complete! pi "H1")
     (mod! pi [(before "U1")])
     (complete! pi "U1")
     (mod! pi [(before "thr")])
     (mod! pi [(cancel-all "H1")])
     (mod! pi [(after "U3")])
     (activities pi)]))

(defn- listeners
  []
  (let [pi (start! "modlisten" (vars {"trace" ""}))]
    [(snapshot pi)
     (mod! pi [(before "LT")] {:skipCustomListeners true})
     (mod! pi [(before "LT")] {:skipIoMappings true})
     (mod! pi [(before "LT")])
     (mod! pi [(before "LTI")] {:skipCustomListeners true :skipIoMappings true})
     (mod! pi [(cancel-all "LT")] {:skipCustomListeners true})
     (mod! pi [(cancel-all "LT")])
     (mod! pi [(cancel-all "LTI")])
     (mod! pi [(before "LTI")])]))

(defn- ending
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(cancel-all "A")])
     (activities pi)
     (operations pi)]))

(defn- ending-completed
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(cancel-all "A") (before "e")])
     (activities pi)
     (operations pi)]))

(defn- ending-by-cancel-last
  []
  (let [pi (start! "modmain")]
    [(mod! pi [(before "e") (cancel-all "A")])
     (activities pi)
     (operations pi)]))

(defn- execute
  []
  (let [pd (get-in (ok! :get "/process-definition?key=modmain&latestVersion=true") [0 "id"])
        a (start! "modmain") b (start! "modmain")]
    [(:status (call :post "/modification/execute" {:processDefinitionId pd :processInstanceIds [a b]
                                                   :instructions [(before "D") (cancel-all "A")]
                                                   :annotation "bulk"}))
     (snapshot a) (snapshot b)
     (operations a)
     (let [r (call :post "/modification/execute" {:processDefinitionId pd :instructions []})]
       [(:status r) (get-in r [:body "type"]) (clean (get-in r [:body "message"]))])
     (let [r (call :post "/modification/execute" {:instructions [(before "D")] :processInstanceIds [a]})]
       [(:status r) (get-in r [:body "type"]) (clean (get-in r [:body "message"]))])
     (let [r (call :post "/modification/execute" {:processDefinitionId pd :instructions [(before "D")]})]
       [(:status r) (get-in r [:body "type"]) (clean (get-in r [:body "message"]))])
     (let [r (call :post "/modification/execute" {:processDefinitionId pd :instructions [(before "D")]
                                                  :processInstanceQuery {:processDefinitionId pd}})]
       [(:status r) (get-in r [:body "type"]) (clean (get-in r [:body "message"]))])
     (snapshot a) (snapshot b)]))

(def ^:private scenarios
  {:basic [["mod-main" "mod-child"] basic]
   :order [["mod-main" "mod-child"] order]
   :errors [["mod-main" "mod-child"] errors]
   :suspended [["mod-main" "mod-child"] suspended]
   :scopes [["mod-main" "mod-child"] scopes]
   :scope-climb [["mod-main" "mod-child"] scope-climb]
   :variables [["mod-main" "mod-child"] variables]
   :annotation [["mod-main" "mod-child"] annotation]
   :multi-instance [["mod-main" "mod-child"] multi-instance]
   :async [["mod-main" "mod-child"] async]
   :external [["mod-main" "mod-child"] external]
   :events [["mod-main" "mod-child"] events]
   :messages [["mod-main" "mod-child"] messages]
   :call-activity [["mod-main" "mod-child"] call-activity]
   :compensation [["mod-comp"] compensation]
   :listeners [["mod-listen"] listeners]
   :ending [["mod-main" "mod-child"] ending]
   :ending-completed [["mod-main" "mod-child"] ending-completed]
   :ending-by-cancel-last [["mod-main" "mod-child"] ending-by-cancel-last]
   :execute [["mod-main" "mod-child"] execute]})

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
(deftest ^:differential modification-scenarios
  (let [cfg (assoc (h/config) :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"})]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (start-target)
            only (some-> (System/getenv "MOD_ONLY") (str/split #",") (->> (map keyword) set))]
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
