;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.migration-test
  "Process instance migration against Camunda 7.24 and an in-process target on H2: plan
   generation and validation (Camunda's failure texts), execution errors, and what an executed
   plan leaves behind (tree, ids, tasks, jobs, subscriptions, variables, history). Each scenario is
   a function run on both sides; it returns what a caller sees with ids removed, and the two lists
   must be equal. Camunda's job executor must be off and its REST API needs a login (CAMUNDA_USER and
   CAMUNDA_PASSWORD, default demo). MIG_ONLY=generate,execute runs some scenarios. By design these
   differ and are normalized or avoided:
   - the order of generated instructions (Camunda: hash order) is sorted;
   - timer due dates are not compared, only whether the job exists;
   - a null plan (500 NullPointerException) and an instruction without activity ids (500
     IndexOutOfBounds) are 400 here, so they are not compared."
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
             :db/url (str "jdbc:h2:mem:mig" (random-uuid)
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
      (str/replace #"(mig[A-Za-z]+):\d+:" "$1:N:")))

;;; deployment and starting

(defn- deploy!
  [& models]
  (let [r (h/send-step (str (:url *side*) "/engine-rest")
                       (cond-> {:method :post :path "/deployment/create"
                                :multipart {:fields {:deployment-name "mig"}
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

;;; reading

(defn- instance-tree
  [pi]
  (:body (call :get (str "/process-instance/" pi "/activity-instances"))))

(defn- key-of
  [id]
  (re-find #"^[^:]+" (str id)))

(defn- tree
  [n]
  (let [process? (= "processDefinition" (get n "activityType"))]
    [(if process? (key-of (get n "processDefinitionId")) (get n "activityId"))
     (get n "activityType")
     (vec (sort-by pr-str (concat (map tree (get n "childActivityInstances"))
                                  (map (fn [t] ["transition" (get t "activityId") (get t "activityType")])
                                       (get n "childTransitionInstances")))))]))

(defn- instance-ids
  "{activity-id [instance ids]} of the live tree, ids as seen."
  [pi]
  (let [out (volatile! {})]
    (letfn [(walk [n]
              (when (get n "activityId") (vswap! out update (get n "activityId") (fnil conj []) (get n "id")))
              (run! walk (get n "childActivityInstances"))
              (run! walk (get n "childTransitionInstances")))]
      (walk (instance-tree pi)))
    (update-vals @out sort)))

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
     {:state (get hist "state") :definition (key-of (get hist "processDefinitionId"))}
     (when (:ok? at)
       (let [pd (get-in at [:body "processDefinitionId"])
             defs (job-defs pd)]
         {:tree (tree (:body at))
          :vars (vec (sort-by pr-str
                              (map (fn [v] [(owner pi v) (get v "name") (get v "type") (get v "value")])
                                   (ok! :get (str "/variable-instance?deserializeValues=false&processInstanceIdIn=" pi)))))
          :tasks (vec (sort (map #(vector (get % "taskDefinitionKey") (key-of (get % "processDefinitionId")))
                                 (ok! :get (str "/task?processInstanceId=" pi)))))
          :external (vec (sort (map #(vector (get % "activityId") (key-of (get % "processDefinitionId")))
                                    (ok! :get (str "/external-task?processInstanceId=" pi)))))
          :jobs (vec (sort-by pr-str (for [j (ok! :get (str "/job?processInstanceId=" pi))]
                                       [(defs (get j "jobDefinitionId")) (get j "retries")
                                        (key-of (get j "processDefinitionId")) (some? (get j "dueDate"))])))
          :subscriptions (vec (sort-by pr-str
                                       (for [s (ok! :get (str "/event-subscription?processInstanceId=" pi))]
                                         [(get s "eventType") (get s "eventName") (get s "activityId")])))
          :children (count (ok! :get (str "/process-instance?superProcessInstance=" pi)))})))))

(defn- activities
  "Historic activity instances of tasks, scopes and events with their definition; gateways and
   armed boundary events are left out."
  [pi]
  (vec (sort-by pr-str
                (for [a (ok! :get (str "/history/activity-instance?processInstanceId=" pi))
                      :when (not (re-find #"(?i)gateway|boundary|start" (get a "activityType")))]
                  [(get a "activityId") (get a "canceled") (some? (get a "endTime"))
                   (key-of (get a "processDefinitionId"))]))))

(defn- operations
  [pi]
  (vec (sort-by pr-str
                (for [o (ok! :get (str "/history/user-operation?processInstanceId=" pi))]
                  [(get o "operationType") (get o "entityType") (get o "category")]))))

;;; actions

(defn- pd-id
  [key]
  (get (ok! :get (str "/process-definition/key/" key)) "id"))

(defn- ins
  ([a] (ins a a))
  ([a b & [update?]]
   (cond-> {:sourceActivityIds [a] :targetActivityIds [b]} update? (assoc :updateEventTrigger true))))

(defn- plan
  [src tgt instructions & [extra]]
  (merge {:sourceProcessDefinitionId (pd-id src) :targetProcessDefinitionId (pd-id tgt)
          :instructions instructions}
         extra))

(defn- norm-plan
  [body]
  (-> body
      (update "sourceProcessDefinitionId" clean)
      (update "targetProcessDefinitionId" clean)
      (update "instructions" #(vec (sort-by pr-str %)))))

(defn- generate!
  [src tgt & [update?]]
  (let [r (call :post "/migration/generate"
                (cond-> {:sourceProcessDefinitionId (pd-id src) :targetProcessDefinitionId (pd-id tgt)}
                  (some? update?) (assoc :updateEventTriggers update?)))]
    [:generate (:status r)
     (if (:ok? r)
       (norm-plan (:body r))
       (clean (get-in r [:body "message"])))]))

(defn- generated
  [src tgt & [update?]]
  (let [r (call :post "/migration/generate"
                (cond-> {:sourceProcessDefinitionId (pd-id src) :targetProcessDefinitionId (pd-id tgt)}
                  (some? update?) (assoc :updateEventTriggers update?)))]
    (:body r)))

(defn- validate!
  [p]
  (let [r (call :post "/migration/validate" p)]
    [:validate (:status r)
     (if (:ok? r)
       {:instructions (vec (sort-by pr-str (for [x (get-in r [:body "instructionReports"])]
                                             [(get-in x ["instruction" "sourceActivityIds"])
                                              (get-in x ["instruction" "targetActivityIds"])
                                              (mapv clean (get x "failures"))])))
        :variables (update-vals (get-in r [:body "variableReports"]) #(mapv clean (get % "failures")))}
       (clean (get-in r [:body "message"])))]))

(defn- migrate!
  [p ids & [opts]]
  (let [r (call :post "/migration/execute"
                (merge {:migrationPlan p :processInstanceIds ids} opts))]
    [:migrate (:status r) (some-> r :body (get "type")) (some-> r :body (get "message") clean
                                                                (as-> m (str/join "\n\t" (sort (str/split (str/trim-newline m) #"\n\t(?=Cannot migrate)")))))
     (some-> r :body (get "validationReport") (as-> v (if (get v "instructionReports")
                                                        (mapv (fn [x] [(get x "failures")]) (get v "instructionReports"))
                                                        [(get v "failures")
                                                         (vec (sort-by pr-str
                                                                       (map #(vector (get % "sourceScopeId") (get % "failures"))
                                                                            (get v "activityInstanceValidationReports"))))])))]))

(defn- moved!
  "Migrates and observes: the answer, the instance after it, whether activity instance ids were kept."
  [p pi & [opts]]
  (let [before (instance-ids pi)
        m (migrate! p [pi] opts)
        after (when (= 204 (second m)) (instance-ids pi))]
    [m (snapshot pi)
     (when after (into {} (for [[k v] before :when (after k)] [k (= v (after k))])))]))

;;; scenarios

(defn- generating
  []
  [(generate! "migS" "migT")
   (generate! "migS" "migT" true)
   (generate! "migS" "migT" false)
   (generate! "migS" "migU")
   (generate! "migS" "migU" true)
   (generate! "migU" "migS" true)
   (generate! "migS" "migS")
   (generate! "migS" "migChild")
   [:generate-vars (let [r (call :post "/migration/generate"
                                 {:sourceProcessDefinitionId (pd-id "migS") :targetProcessDefinitionId (pd-id "migT")
                                  :variables {"x" {:value 1 :type "Integer"}}})]
                     [(:status r) (get-in r [:body "variables"])])]
   [:generate-missing (let [r (call :post "/migration/generate" {:targetProcessDefinitionId (pd-id "migT")})]
                        [(:status r) (get-in r [:body "type"]) (get-in r [:body "message"])])]
   [:generate-unknown (let [r (call :post "/migration/generate" {:sourceProcessDefinitionId "nope"
                                                                 :targetProcessDefinitionId (pd-id "migT")})]
                        [(:status r) (get-in r [:body "type"]) (get-in r [:body "message"])])]])

(defn- validating
  []
  [(validate! (plan "migS" "migT" [(ins "U") (ins "X") (ins "SP") (ins "SPU")]))
   (validate! (plan "migS" "migT" [(ins "zz" "U") (ins "U" "zz")]))
   (validate! (plan "migS" "migT" [(ins "U" "X") (ins "X" "AS") (ins "U" "SP") (ins "SP" "SPU")]))
   (validate! (plan "migS" "migT" [(ins "Ubt" "Ubm") (ins "Ubt" "SPbt") (ins "Ubm" "Ubm") (ins "SPbt")]))
   (validate! (plan "migS" "migT" [(ins "Ubt") (ins "U" "X" true) (ins "U" "U" true)]))
   (validate! (plan "migS" "migT" [(ins "Ubt" "Ubt" true) (ins "U")]))
   (validate! (plan "migS" "migT" [(ins "U" "U") (ins "U" "X") (ins "X" "X") (ins "AS" "X")]))
   (validate! (plan "migS" "migT" [(ins "MC") (ins "TC") (ins "MC" "TC") (ins "SC" "MC")]))
   (validate! (plan "migS" "migT" [(ins "MI#multiInstanceBody") (ins "U" "MI")]))
   (validate! (plan "migS" "migT" [(ins "MI") (ins "MI#multiInstanceBody" "MI#multiInstanceBody")]))
   (validate! (plan "migS" "migT" [(ins "MI")]))
   (validate! (plan "migS" "migT" [(ins "MI#multiInstanceBody") (ins "MI" "U")]))
   (validate! (plan "migS" "migT" [(ins "U" "MI") (ins "U" "MI#multiInstanceBody")]))
   (validate! (plan "migS" "migT" [(ins "fork") (ins "ES") (ins "ESs") (ins "ESU") (ins "CA")]))
   (validate! (plan "migS" "migU" [(ins "X") (ins "SPU") (ins "Ubt") (ins "SPbt") (ins "ES") (ins "ESs")]))
   (validate! (plan "migS" "migU" [(ins "SP") (ins "SPU") (ins "X") (ins "SPbt")]))
   (validate! (plan "migS" "migT" [(ins "ES" "ES") (ins "ESs" "ESs" true) (ins "ESU" "ESU")]))
   (validate! (plan "migS" "migT" [(ins "SPU" "X")]))
   (validate! (plan "migS" "migT" []))
   (validate! (plan "migS" "migT" [(ins "U")]
                    {:variables {"j" {:value "rO0AB" :type "Object"
                                      :valueInfo {:serializationDataFormat "application/x-java-serialized-object"
                                                  :objectTypeName "java.util.ArrayList"}}
                                 "ok" {:value 1 :type "Integer"}}}))
   [:validate-unknown (let [r (call :post "/migration/validate"
                                    {:sourceProcessDefinitionId "nope" :targetProcessDefinitionId (pd-id "migT")
                                     :instructions []})]
                        [(:status r) (get-in r [:body "type"]) (get-in r [:body "message"])])]])

(defn- execute-errors
  []
  (let [pi (start! "migS")
        child (start! "migChild")
        p (plan "migS" "migT" [(ins "U") (ins "X")])
        bad (plan "migS" "migT" [(ins "zz" "U")])]
    [(migrate! bad [pi])
     (migrate! p [])
     [:migrate-no-ids (:status (call :post "/migration/execute" {:migrationPlan p}))]
     (migrate! p ["nope"])
     (migrate! p [child])
     (migrate! (dissoc p :sourceProcessDefinitionId) [pi])
     (migrate! (dissoc p :targetProcessDefinitionId) [pi])
     (migrate! (assoc p :sourceProcessDefinitionId "nope") [pi])
     (migrate! (assoc p :targetProcessDefinitionId "nope") [pi])
     (migrate! p [pi])
     (snapshot pi)
     (migrate! (assoc p :variables {"x" {:value "a" :type "Integer"}}) [pi])
     (migrate! (plan "migS" "migT" [(ins "U" "U" true) (ins "X" "X")]) [pi])]))

(def ^:private full [(ins "fork") (ins "U") (ins "X") (ins "AS") (ins "MC") (ins "TC") (ins "SC") (ins "SP")
                     (ins "SPU") (ins "MI#multiInstanceBody") (ins "MI") (ins "CA") (ins "ES") (ins "ESU")])

(defn- executing
  []
  (let [pi (start! "migS" (into {} [["x" {:value 1 :type "Integer"}]]))
        base (plan "migS" "migT" (conj full (ins "Ubt") (ins "Ubm") (ins "SPbt") (ins "ESs")))]
    [(snapshot pi) (activities pi)
     (moved! base pi)
     (activities pi)
     (operations pi)]))

(defn- updating
  []
  (let [pi (start! "migS")
        p (assoc (generated "migS" "migT" true) "variables" nil)]
    [(let [g (generated "migS" "migT" true)] (norm-plan g))
     (moved! (-> p (update "instructions" vec)) pi)
     (activities pi)]))

(defn- scopes
  []
  (let [pi (start! "migS")
        sp (first (filter #(= "SP" (get % "activityId"))
                          (ok! :get (str "/execution?processInstanceId=" pi))))]
    (when sp (ok! :put (str "/execution/" (get sp "id") "/localVariables/loc") {:value "L" :type "String"}))
    [(snapshot pi)
     (moved! (plan "migS" "migU" (into (vec (remove #(#{"SP" "SPbt" "Ubm"} (first (:sourceActivityIds %))) full))
                                       [(ins "Ubt") (ins "SPbt") (ins "ESs")]))
             pi)
     (activities pi)]))

(defn- execution-options
  []
  (let [pi (start! "migS")]
    [(moved! (plan "migS" "migT" (conj full (ins "Ubt"))
                   {:variables {"added" {:value 7 :type "Integer"} "s" {:value "x" :type "String"}}})
             pi {:skipCustomListeners true :skipIoMappings true})
     (operations pi)]))

(defn- suspended
  []
  (let [pi (start! "migS")]
    (ok! :put (str "/process-instance/" pi "/suspended") {:suspended true})
    [(moved! (plan "migS" "migT" (conj full (ins "Ubt"))) pi)
     (snapshot pi)]))

(defn- by-query
  []
  (let [a (start! "migS") b (start! "migS")
        p (plan "migS" "migT" (conj full (ins "Ubt")))
        r (call :post "/migration/execute" {:migrationPlan p :processInstanceQuery {:processDefinitionId (pd-id "migS")}})]
    [[(:status r)] (snapshot a) (snapshot b)]))

(defn- back-and-forth
  []
  (let [pi (start! "migS")
        p (plan "migS" "migT" (conj full (ins "Ubt") (ins "Ubm") (ins "SPbt") (ins "ESs")))
        q (plan "migT" "migS" (conj full (ins "Ubt") (ins "Ubm") (ins "SPbt") (ins "ESs")))]
    [(moved! p pi)
     (moved! q pi)
     (activities pi)]))

(defn- finishing
  []
  (let [pi (start! "migS")
        p (plan "migS" "migT" (conj full (ins "Ubt") (ins "Ubm") (ins "SPbt") (ins "ESs")))]
    (migrate! p [pi])
    (let [t (get (first (ok! :get (str "/task?processInstanceId=" pi "&taskDefinitionKey=U"))) "id")]
      [(:status (call :post (str "/task/" t "/complete") {}))
       (snapshot pi)
       (activities pi)])))

(defn- differences
  "Short text of what differs between the Camunda result x and the target result y."
  [x y]
  (let [rows (fn [v] (if (and (vector? v) (some map? v)) (filter map? v) [v]))]
    (apply str
           (for [[a b] (map vector (rows x) (rows y))
                 :when (not= a b)
                 k (if (map? a) (filter #(not= (a %) (b %)) (keys a)) [:value])]
             (str "  " k "\n    camunda " (pr-str (if (map? a) (a k) a))
                  "\n    target  " (pr-str (if (map? b) (b k) b)) "\n")))))

(defn- calling
  []
  (let [pi (start! "migS")
        p (plan "migS" "migT" (conj full (ins "Ubt")))
        child (get (first (ok! :get (str "/process-instance?superProcessInstance=" pi))) "id")
        ct (get (first (ok! :get (str "/task?processInstanceId=" child))) "id")]
    [(moved! p pi)
     (snapshot child)
     (:status (call :post (str "/task/" ct "/complete") {}))
     (snapshot pi)
     (activities pi)]))

(def ^:private scenarios
  {:generate [["mig-src" "mig-tgt" "mig-scope" "mig-child"] generating]
   :validate [["mig-src" "mig-tgt" "mig-scope" "mig-child"] validating]
   :errors [["mig-src" "mig-tgt" "mig-scope" "mig-child"] execute-errors]
   :execute [["mig-src" "mig-tgt" "mig-scope" "mig-child"] executing]
   :update [["mig-src" "mig-tgt" "mig-scope" "mig-child"] updating]
   :scopes [["mig-src" "mig-tgt" "mig-scope" "mig-child"] scopes]
   :options [["mig-src" "mig-tgt" "mig-scope" "mig-child"] execution-options]
   :suspended [["mig-src" "mig-tgt" "mig-scope" "mig-child"] suspended]
   :call [["mig-src" "mig-tgt" "mig-scope" "mig-child"] calling]
   :query [["mig-src" "mig-tgt" "mig-scope" "mig-child"] by-query]
   :back-and-forth [["mig-src" "mig-tgt" "mig-scope" "mig-child"] back-and-forth]
   :finishing [["mig-src" "mig-tgt" "mig-scope" "mig-child"] finishing]})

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
(deftest ^:differential migration-scenarios
  (let [cfg (assoc (h/config) :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"})]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (start-target)
            only (some-> (System/getenv "MIG_ONLY") (str/split #",") (->> (map keyword) set))]
        (try
          (doseq [[id sc] (sort-by key scenarios)
                  :when (or (nil? only) (only id))]
            (testing (name id)
              (let [c (observe (assoc camunda :auth (camunda-auth)) sc)
                    t (observe target sc)]
                (is (not-any? :error c) (pr-str c))
                (is (= (count c) (count t)) (pr-str (filter :error t)))
                (doseq [[i x y] (map vector (range) c t)]
                  (is (= x y) (str (name id) " step " i "\n" (differences x y)))))))
          (finally ((:stop target)) ((:stop camunda))))))))
