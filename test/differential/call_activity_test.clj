;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.call-activity-test
  "Call activity scenarios against Camunda 7.24 and an in-process target on H2, reduced to
   snapshots without ids. Camunda's job executor must be off."
  (:require [charred.api :as json]
            [clojure.string :as str]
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
             :db/url (str "jdbc:h2:mem:ca" (random-uuid)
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

(def ^:dynamic *url* nil)

(defn- send!
  ([method path] (send! method path nil))
  ([method path body]
   (h/send-step (str *url* "/engine-rest")
                (cond-> {:method method :path path} body (assoc :body body))
                {})))

(defn- ok!
  [method path & [body]]
  (let [r (send! method path body)]
    (when-not (< (:status r) 300) (throw (ex-info (str method " " path " " (pr-str r)) r)))
    (:body r)))

(def ^:dynamic *java-lists?* false)

(defn- typed
  [x]
  (cond
    (string? x) {:value x :type "String"}
    (boolean? x) {:value x :type "Boolean"}
    (integer? x) {:value x :type "Integer"}
    (nil? x) {:value nil :type "Null"}
    ;; a multi-instance collection must be a java List in Camunda and Json here
    (not *java-lists?*) {:value (json/write-json-str x) :type "Json"}
    :else {:value (json/write-json-str x) :type "Object"
           :valueInfo {:serializationDataFormat "application/json"
                       :objectTypeName "java.util.ArrayList"}}))

(defn- vars
  [m]
  (into {} (map (fn [[k v]] [(name k) (typed v)])) m))

(defn- deploy!
  [models]
  (let [r (h/send-step (str *url* "/engine-rest")
                       {:method :post :path "/deployment/create"
                        :multipart {:fields {:deployment-name (first models)}
                                    :files (vec (for [m models]
                                                  [m (str m ".bpmn") (str "test/differential/models/" m ".bpmn")]))}}
                       {})]
    (assert (= 200 (:status r)) (pr-str r))
    (get-in r [:body "id"])))

;;; snapshot

(defn- instances
  "The instance and those it called, as [key id business-key suspended]."
  [pi]
  (let [i (send! :get (str "/process-instance/" pi))]
    (when (< (:status i) 300)
      (cons (update-keys (:body i) keyword)
            (mapcat #(instances (get % "id"))
                    (ok! :get (str "/process-instance?superProcessInstance=" pi)))))))

(defn- tree
  [n]
  [(if (= "processDefinition" (get n "activityType")) "process" (get n "activityId"))
   (get n "activityType")
   (vec (sort-by pr-str (map tree (get n "childActivityInstances"))))])

(defn- variable
  [pi v]
  [(let [a (get v "activityInstanceId")]
     (cond-> (if (= a pi) "process" (str/replace (str a) #":.*" ""))
       (#{"loopCounter" "item"} (get v "name")) (str/replace "#multiInstanceBody" "")))
   (get v "name")
   (get {"Object" "Json" "Long" "Integer"} (get v "type") (get v "type"))
   (let [x (get v "value")]
     (if (#{"Json" "Object"} (get v "type")) (json/read-json x) x))])

(defn- job-definition
  [j]
  (let [d (ok! :get (str "/job-definition/" (get j "jobDefinitionId")))]
    [(get d "activityId") (get d "jobConfiguration")]))

(defn- snapshot-one
  [omit {:keys [id definitionKey businessKey suspended]}]
  {:key definitionKey
   :business-key businessKey
   :suspended suspended
   :tree (when-not omit (tree (ok! :get (str "/process-instance/" id "/activity-instances"))))
   :vars (vec (sort-by pr-str (cond->> (map #(variable id %)
                                            (ok! :get (str "/variable-instance?deserializeValues=false&processInstanceIdIn=" id)))
                                ;; Camunda keeps completed instances' variables until the body ends
                                true (remove (comp #{""} first))
                                ;; only Camunda runs outputParameters of an interrupted activity
                                true (remove (comp #{"seen"} #(when (= "Null" (nth % 2)) (second %))))
                                omit (map #(assoc % 0 nil)))))
   :external (vec (sort (map #(get % "activityId")
                             (ok! :get (str "/external-task?processInstanceId=" id)))))
   :jobs (vec (sort-by pr-str (for [j (ok! :get (str "/job?processInstanceId=" id))]
                                [(job-definition j) (get j "retries")])))})

(defn- snapshot
  [{:keys [pi omit]}]
  (vec (sort-by pr-str (map #(snapshot-one omit %) (instances pi)))))

;;; actions

(defn- external-task
  "[task-id instance] of the open task of the activity, lowest business key first."
  [{:keys [pi]} process activity i]
  (let [ts (for [{:keys [id definitionKey businessKey]} (instances pi)
                 :when (= process definitionKey)
                 t (ok! :get (str "/external-task?processInstanceId=" id))
                 :when (= activity (get t "activityId"))]
             [businessKey (get t "id")])]
    (second (nth (vec (sort-by pr-str ts)) i))))

(defn- external!
  [run process activity i op body]
  (let [id (external-task run process activity i)]
    (ok! :post (str "/external-task/" id "/lock") {:workerId "w" :lockDuration 100000})
    (:status (send! :post (str "/external-task/" id "/" op) (assoc body :workerId "w")))))

(defn- called
  [{:keys [pi]} process i]
  (:id (nth (sort-by (comp str :businessKey) (filter #(= process (:definitionKey %)) (instances pi))) i)))

(defn- act!
  "Performs one action; returns what it shows the caller."
  [run [op a b c d]]
  (case op
    :complete (external! run a b (or d 0) "complete" {:variables (vars c)})
    :bpmn-error (external! run a b 0 "bpmnError" {:errorCode c :errorMessage d})
    :fail (external! run a b 0 "failure" {:errorMessage "oops" :retries 0})
    :message (:status (send! :post "/message" {:messageName a :processInstanceId (:pi run)}))
    :cancel (:status (send! :delete (str "/process-instance/" (:pi run))))
    :delete (:status (send! :delete (str "/process-instance/" (called run a (or b 0)))))
    :suspend (:status (send! :put (str "/process-instance/" (if a (called run a 0) (:pi run)) "/suspended")
                             {:suspended b}))
    :job (let [j (first (mapcat #(ok! :get (str "/job?processInstanceId=" (:id %))) (instances (:pi run))))]
           (:status (send! :post (str "/job/" (get j "id") "/execute"))))))

(def ^:private all ["ca-child" "ca-all"])

(def scenarios
  {:complete [all "caAll" {:mode "work" :x 1} [[:complete "caChild" "work" {:r 5 :x 2}]]]
   :mappings [["ca-child" "ca-map"] "caMap" {:mode "work" :a 1}
              [[:complete "caChild" "work" {:r 5}]]]
   :local-all [["ca-child" "ca-local"] "caLocal" {:m "work" :z 1}
               [[:complete "caChild" "work" {:r 5}]]]
   :error-end [all "caAll" {:mode "error"} []]
   :error-end-mapped [["ca-child" "ca-map"] "caMap" {:mode "error" :a 1} []]
   :error-external [all "caAll" {:mode "work"} [[:bpmn-error "caChild" "work" "boom" "m1"]]]
   :error-uncaught [all "caAll" {:mode "work"} [[:bpmn-error "caChild" "work" "other"]]]
   :error-outer [["ca-child" "ca-outer"] "caOuter" {:mode "error"} []]
   :error-nested [["ca-child" "ca-nest"] "caNest" {:mode "work"}
                  [[:bpmn-error "caChild" "work" "boom"]]]
   :no-wait [["ca-child" "ca-nest"] "caNest" {:mode "none"} []]
   :interrupt [all "caAll" {:mode "work"} [[:message "caStop"]]]
   :non-interrupting [all "caAll" {:mode "work"}
                      [[:message "caPing"] [:complete "caChild" "work" {}]]]
   :terminate [["ca-child" "ca-terminate"] "caTerm" {:mode "work"}
               [[:complete "caTerm" "other" {}]]]
   :cancel-caller [all "caAll" {:mode "work"} [[:cancel]]]
   :delete-called [all "caAll" {:mode "work"} [[:delete "caChild"]]]
   :delete-called-branch [["ca-child" "ca-terminate"] "caTerm" {:mode "work"}
                          [[:delete "caChild"]]]
   :delete-called-subprocess [["ca-child" "ca-outer"] "caOuter" {:mode "work"} [[:delete "caChild"]]]
   :delete-with-incident [all "caAll" {:mode "work"} [[:fail "caChild" "work"] [:cancel]]]
   :suspended-caller [all "caAll" {:mode "work"}
                      [[:suspend nil true] [:complete "caChild" "work" {}]]]
   :suspended-called [all "caAll" {:mode "work"} [[:suspend "caChild" true] [:message "caStop"]]]
   :mi-parallel [["ca-child" "ca-mi"] "caMi" {:mode "work" :items ["a" "b" "c"] :done 9}
                 [[:complete "caChild" "work" {:r 1} 1] [:complete "caChild" "work" {:r 2}]
                  [:complete "caChild" "work" {:r 3}]]]
   :mi-condition [["ca-child" "ca-mi"] "caMi" {:mode "work" :items ["a" "b" "c"] :done 1}
                  [[:complete "caChild" "work" {:r 1} 1]]]
   :mi-error [["ca-child" "ca-mi"] "caMi" {:mode "work" :items ["a" "b"] :done 9}
              [[:bpmn-error "caChild" "work" "boom"]]]
   :mi-delete [["ca-child" "ca-mi"] "caMi" {:mode "work" :items ["a" "b" "c"] :done 9}
               [[:delete "caChild" 1] [:complete "caChild" "work" {}]
                [:complete "caChild" "work" {}]]]
   :mi-no-wait [["ca-child" "ca-mi"] "caMi" {:mode "none" :items ["a" "b"] :done 9} []]
   :mi-sequential [["ca-child" "ca-miseq"] "caMiSeq" {:mode "work" :items ["a" "b"] :done 9}
                   [[:complete "caChild" "work" {:r 1}] [:complete "caChild" "work" {:r 2}]]]
   :mi-sequential-delete [["ca-child" "ca-miseq"] "caMiSeq"
                          {:mode "work" :items ["a" "b"] :done 9} [[:delete "caChild"]]]
   :async [["ca-child" "ca-async"] "caAsync" {:mode "work" :trace ""}
           [[:job] [:complete "caChild" "work" {}] [:job]]]
   :retries [["ca-retries"] "caRetries" {} []]})

(def ^:private async #{:async :retries})

(defn- trace
  [url id [models process variables actions]]
  (binding [*url* url]
    (let [dep (deploy! models)]
      (try
        (let [r (send! :post (str "/process-definition/key/" process "/start")
                       {:variables (vars variables)})
              run {:pi (get (:body r) "id") :omit (async id)}]
          (assert (= 200 (:status r)) (pr-str r))
          (into [(snapshot run)]
                (mapv (fn [a] [a (act! run a) (snapshot run)]) actions)))
        (finally (send! :delete (str "/deployment/" dep "?cascade=true")))))))

(def bindings
  [["caLatest" {}] ["caVersion" {:v 2}] ["caVersion" {:v "1"}] ["caVersion" {:v 9}]
   ["caTag" {:tag "two"}] ["caTag" {:tag "one"}] ["caTag" {:tag "nine"}]
   ["caDeployment" {}] ["caExpr" {:target "caVer"}] ["caExpr" {:target "nothing"}]])

(defn- binding-trace
  "[start status, version tasks reached] for each way of binding."
  [url]
  (binding [*url* url]
    (let [deps (mapv deploy! [["ca-ver1"] ["ca-ver2"]
                              ["ca-bind-latest" "ca-bind-version" "ca-bind-tag" "ca-bind-expr"]
                              ["ca-bind-deployment"] ["ca-ver3"]])]
      (try
        (vec (for [[process variables] bindings]
               (let [r (send! :post (str "/process-definition/key/" process "/start")
                              {:variables (vars (assoc variables :mode "work"))})
                     pi (get (:body r) "id")]
                 [process variables (:status r)
                  (when (= 200 (:status r))
                    (let [t (vec (for [i (instances pi)
                                       t (ok! :get (str "/external-task?processInstanceId=" (:id i)))]
                                   (get t "activityId")))]
                      (ok! :delete (str "/process-instance/" pi))
                      t))])))
        (finally (run! #(send! :delete (str "/deployment/" % "?cascade=true")) (reverse deps)))))))

(defn- each-side
  [f]
  (let [camunda (h/start-camunda (assoc (h/config)
                                        :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"}))
        target (start-target)]
    (try (f (:url camunda) (:url target))
         (finally ((:stop camunda)) ((:stop target))))))

(defn- relation-trace
  "Process definition keys returned by the call hierarchy filters."
  [url]
  (binding [*url* url]
    (let [dep (deploy! ["ca-child" "ca-all"])]
      (try
        (let [pi (get (ok! :post "/process-definition/key/caAll/start"
                           {:variables (vars {:mode "work"})})
                      "id")
              child (get (first (ok! :get (str "/process-instance?superProcessInstance=" pi))) "id")
              ks (fn [q] (sort (map #(get % "definitionKey")
                                    (ok! :get (str "/process-instance?" q)))))]
          [(ks (str "superProcessInstance=" pi))
           (ks (str "subProcessInstance=" child))
           (ks (str "rootProcessInstances=true&processInstanceIds=" pi "," child))
           (map #(select-keys % ["activityId" "activityType"])
                (get (ok! :get (str "/process-instance/" pi "/activity-instances"))
                     "childActivityInstances"))])
        (finally (send! :delete (str "/deployment/" dep "?cascade=true")))))))

(deftest ^:differential call-hierarchy-matches-camunda
  (each-side
   (fn [camunda target]
     (is (= (relation-trace camunda) (relation-trace target))))))

(deftest ^:differential call-activities-match-camunda
  (each-side
   (fn [camunda target]
     (doseq [[id scenario] (sort-by key scenarios)]
       (testing (name id)
         (is (= (binding [*java-lists?* true] (trace camunda id scenario))
                (trace target id scenario))))))))

(defn- timer-start-retries
  [url]
  (binding [*url* url]
    (let [dep (deploy! ["ca-retries-timer"])]
      (try (mapv #(get % "retries") (ok! :get "/job?processDefinitionKey=caRetriesTimer"))
           (finally (send! :delete (str "/deployment/" dep "?cascade=true")))))))

(deftest ^:differential timer-start-retries-match-camunda
  (each-side
   (fn [camunda target]
     (is (= (timer-start-retries camunda) (timer-start-retries target))))))

(deftest ^:differential bindings-match-camunda
  (each-side
   (fn [camunda target]
     (is (= (binding-trace camunda) (binding-trace target))))))

(deftest scenarios-have-models
  (is (every? (fn [[models]] (every? #(.exists (java.io.File. (str "test/differential/models/" % ".bpmn"))) models))
              (vals scenarios))))
