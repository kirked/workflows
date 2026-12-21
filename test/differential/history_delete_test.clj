;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.history-delete-test
  "History deletion, history time to live and cleanup (DESIGN 6.7) against Camunda 7.24 and an
   in-process target on H2. Needs CAMUNDA_URL (or Docker) with the job executor off. Not compared
   (see README): removal times (the integration tests check end plus time to live), cleanup job
   ids and dates, and the cleanup configuration, which reports enforcement off here."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [differential.events-test :as events]
            [differential.harness :as h]))

(def ^:private model "test/differential/models/hist-del.bpmn")

(defn- req
  ([method path] (req method path nil))
  ([method path body] (cond-> {:method method :path (str "/engine-rest" path)}
                        body (assoc :body body))))

(defn- ignoring
  [step & paths]
  (assoc step :ignore (vec paths)))

(def ^:private deploy
  {:method :post :path "/engine-rest/deployment/create"
   :multipart {:fields {:deployment-name "diff-history-delete"}
               :files [["a" "hist-del.bpmn" model]]}
   :ignore [[:body "links"] [:body "deploymentTime"] [:body "deployedProcessDefinitions"]]
   :save {:dep [:body "id"]}})

(defn- start
  [key vars save]
  (assoc (req :post (str "/process-definition/key/" key "/start") {:variables vars})
         :ignore [[:body "links"]]
         :save {save [:body "id"]}))

(def ^:private vars {:who {:value "ann"} :n {:value 1 :type "Integer"}})

(def ^:private noisy
  [[:body 0 "id"] [:body "id"] [:body 0 "removalTime"] [:body "removalTime"]
   [:body 0 "processDefinitionId"] [:body "processDefinitionId"]
   [:body 0 "createTime"] [:body 0 "executionId"] [:body 0 "activityInstanceId"]])

(defn- ttl-put
  [path body]
  (req :put (str "/process-definition/" path "/history-time-to-live") body))

(def ^:private report "/history/process-definition/cleanable-process-instance-report")

(def ^:private steps
  [deploy
   (assoc (req :get "/process-definition?key=hdq") :save {:pdq [:body 0 "id"]} :ignore [[:body]])
   (start "hdq" vars :a)
   (start "hdq" vars :b)
   (start "hdw" vars :w)
   (req :delete "/process-instance/${a}")
   (req :delete "/process-instance/${b}")
   (assoc (req :get "/history/variable-instance?processInstanceId=${a}&sortBy=variableName&sortOrder=asc")
          :save {:va [:body 0 "id"]} :ignore noisy)
   ;; deletion
   (req :delete "/history/process-instance/${w}")
   (req :delete "/history/process-instance/nope")
   (req :delete "/history/process-instance/nope/variable-instances")
   (req :delete "/history/variable-instance/nope")
   (req :delete "/history/variable-instance/${va}")
   (req :get "/history/variable-instance/${va}")
   (req :delete "/history/variable-instance/${va}")
   (assoc (req :get "/history/variable-instance?processInstanceId=${a}") :ignore noisy)
   (req :delete "/history/process-instance/${a}/variable-instances")
   (req :get "/history/variable-instance/count?processInstanceId=${a}")
   (req :get "/history/process-instance/count?processInstanceId=${a}")
   (req :delete "/history/process-instance/${w}/variable-instances")
   (req :delete "/history/process-instance/${a}")
   (req :get "/history/process-instance/${a}")
   (req :delete "/history/process-instance/${a}")
   (req :get "/history/process-instance/count?processInstanceId=${a}")
   (req :get "/history/process-instance/count?processDefinitionKey=hdq")
   ;; time to live
   (req :put "/process-definition/${pdq}/history-time-to-live" {:historyTimeToLive 7})
   (ttl-put "key/hdq" {:historyTimeToLive 5})
   (ttl-put "key/hdq" {:historyTimeToLive "6"})
   (ttl-put "key/hdq" {:historyTimeToLive 0})
   (ttl-put "key/hdq" {:historyTimeToLive -1})
   (ttl-put "key/hdq" {:historyTimeToLive "abc"})
   (ttl-put "key/hdq" {:historyTimeToLive nil})
   (ttl-put "key/hdq" {})
   (ttl-put "key/nope" {:historyTimeToLive 5})
   (assoc (req :get "/process-definition/key/hdq") :ignore [[:body "id"] [:body "deploymentId"] [:body "version"]])
   (assoc (req :get (str report "?processDefinitionKeyIn=hdq")) :ignore noisy)
   (req :get (str report "/count?processDefinitionKeyIn=hdq"))
   (assoc (req :get (str report "?processDefinitionKeyIn=hdq,hdw&compact=true&sortBy=finished&sortOrder=desc"))
          :ignore noisy)
   (req :get (str report "?sortBy=nope&sortOrder=asc"))
   (req :get (str report "?sortBy=finished"))
   (assoc (req :get (str report "?processDefinitionKeyIn=hdq&maxResults=0")) :ignore noisy)
   (assoc (req :get (str report "?processDefinitionKeyIn=hdq&tenantIdIn=t")) :ignore noisy)
   (req :get "/history/decision-definition/cleanable-decision-instance-report/count")
   (req :get "/history/batch/cleanable-batch-report")
   ;; cleanup
   (ignoring (req :post "/history/cleanup")
             [:body "id"] [:body "dueDate"] [:body "createTime"])
   (ignoring (req :get "/history/cleanup/job")
             [:body "id"] [:body "dueDate"] [:body "createTime"])
   (assoc (req :get "/history/process-instance/count?processDefinitionKey=hdq") :ignore [])
   (assoc (req :delete "/deployment/${dep}") :query {:cascade "true"})])

(defn- observe
  [url scenario auth]
  (h/normalize (:steps scenario) (h/run-scenario url scenario auth)))

(defn- camunda-auth
  []
  {:user (or (System/getenv "CAMUNDA_USER") "demo")
   :pass (or (System/getenv "CAMUNDA_PASSWORD") "demo")})

;; Needs Docker (or CAMUNDA_URL).
(deftest ^:differential history-delete-scenarios
  (let [cfg (h/config)]
    (if-not (or (:camunda-url cfg) (h/docker-available?))
      (println "SKIP differential: Docker not available and CAMUNDA_URL unset")
      (let [camunda (h/start-camunda cfg)
            target (@#'events/start-target)
            scenario {:id :history-delete :steps steps}]
        (try
          (let [a (observe (:url camunda) scenario (camunda-auth))
                b (observe (:url target) scenario (:auth target))
                diffs (for [d (h/diff-results a b)]
                        (assoc d :request (select-keys (nth steps (:step d)) [:method :path :body])))]
            (is (empty? diffs) (str/join "\n" (map pr-str diffs))))
          (finally ((:stop target)) ((:stop camunda))))))))
