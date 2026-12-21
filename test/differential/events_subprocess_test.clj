;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.events-subprocess-test
  "Event subprocess, escalation, link, conditional and incident propagation scenarios against
   Camunda 7.24 and an in-process target on H2. Camunda's job executor must be off."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [differential.call-activity-test :as ca]))

(def ^:private send! @#'ca/send!)
(def ^:private ok! @#'ca/ok!)
(def ^:private vars @#'ca/vars)
(def ^:private deploy! @#'ca/deploy!)
(def ^:private instances @#'ca/instances)
(def ^:private snapshot-one @#'ca/snapshot-one)
(def ^:private each-side @#'ca/each-side)

(defn- incident
  "An incident with its cause and root named by process and activity."
  [by-id i]
  (let [named (fn [id] (let [x (by-id id)]
                         [(str/replace (str (get x "processDefinitionId")) #":.*" "") (get x "activityId")]))]
    [(named (get i "id")) (get i "incidentType") (get i "failedActivityId") (get i "incidentMessage")
     (named (get i "causeIncidentId")) (named (get i "rootCauseIncidentId"))]))

(defn- snapshot
  [{:keys [pi]}]
  (let [is (instances pi)
        incidents (mapcat #(ok! :get (str "/incident?processInstanceId=" (:id %))) is)
        by-id (into {} (map (juxt #(get % "id") identity)) incidents)]
    {:instances (vec (sort-by pr-str (map #(snapshot-one false %) is)))
     :subscriptions (vec (sort-by pr-str
                                  (for [i is
                                        s (ok! :get (str "/event-subscription?processInstanceId=" (:id i)))]
                                    [(get s "eventType") (get s "eventName") (get s "activityId")])))
     :incidents (vec (sort-by pr-str (map #(incident by-id %) incidents)))}))

(defn- tasks
  [{:keys [pi]} activity]
  (vec (for [i (instances pi)
             t (ok! :get (str "/external-task?processInstanceId=" (:id i)))
             :when (= activity (get t "activityId"))]
         t)))

(defn- external!
  [run activity op body]
  (if-let [t (first (tasks run activity))]
    (do (ok! :post (str "/external-task/" (get t "id") "/lock") {:workerId "w" :lockDuration 100000})
        (:status (send! :post (str "/external-task/" (get t "id") "/" op) (assoc body :workerId "w"))))
    :no-task))

(defn- act!
  [{:keys [pi] :as run} [op a b]]
  (case op
    :complete (external! run a "complete" {:variables (vars b)})
    :error (external! run a "bpmnError" {:errorCode b})
    :fail (external! run a "failure" {:errorMessage "oops" :retries 0})
    :retries (:status (send! :put (str "/external-task/" (get (first (tasks run a)) "id") "/retries")
                             {:retries b}))
    :message (:status (send! :post "/message" {:messageName a :processInstanceId pi
                                               :processVariables (vars b)}))
    :signal (:status (send! :post "/signal" {:name a}))
    :set (:status (send! :post (str "/process-instance/" pi "/variables") {:modifications (vars a)}))
    :delete (:status (send! :delete (str "/process-instance/" pi "/variables/" a)))
    :set-local (:status (send! :post (str "/execution/" (get (first (tasks run a)) "executionId")
                                          "/localVariables")
                               {:modifications (vars b)}))
    :job (let [j (first (ok! :get (str "/job?processInstanceId=" pi "&activityId=" a)))]
           (if j (:status (send! :post (str "/job/" (get j "id") "/execute"))) :no-job))
    :cancel (:status (send! :delete (str "/process-instance/" pi)))))

(def scenarios
  [[["es-proc"] "esProc" {} [[:message "m-non" {:v 1}] [:message "m-non"] [:signal "sg-non"]
                             [:job "tc-s"] [:complete "a"] [:complete "b"] [:complete "non-t"]]]
   [["es-proc"] "esProc" {} [[:message "m-int"] [:message "m-non"] [:complete "int-t"]]]
   [["es-sub"] "esSub" {} [[:message "m-non"] [:complete "a"] [:complete "non-t"]]]
   [["es-sub"] "esSub" {} [[:message "m-int"] [:complete "int-t"]]]
   [["es-int"] "esInt" {} [[:message "m-non"] [:message "m-int"] [:message "m-b"] [:set {:x 5}]]]
   [["es-int"] "esInt" {} [[:error "a" "boom"] [:message "m-b"] [:error "er-t" "other"]]]
   [["es-err"] "esErr" {} [[:error "a" "spec"]]]
   [["es-err"] "esErr" {} [[:error "a" "other"]]]
   [["es-err2"] "esErr2" {} [[:error "a" "boom"]]]
   [["es-err2"] "esErr2" {} [[:error "a" "other"]]]
   [["es-thr"] "esThr" {} [[:error "a" "boom"] [:error "er-t" "boom"]]]
   [["es-thr"] "esThr" {} [[:message "m-non"] [:complete "n-t"]]]
   [["es-escb"] "esEscB" {} [[:complete "a"]]]
   [["es-esce"] "esEscE" {} [[:complete "a"] [:complete "int-t"]]]
   [["es-escp"] "esEscP" {} [[:complete "after"] [:complete "non-t"]]]
   [["es-link"] "esLink" {} [[:complete "a"] [:complete "a"]]]
   [["es-cond"] "esCond" {} [[:set {:x 2}] [:set {:x 3}] [:complete "tn"] [:set {:q 1}]
                             [:set-local "a" {:x 7}]]]
   [["es-cond"] "esCond" {} [[:complete "a" {:x 9}] [:complete "ti"] [:set {:z 1}]]]
   [["es-cond"] "esCond" {:x 9} []]
   [["es-cond"] "esCond" {:x 2 :y 1 :z 1} [[:complete "a"] [:complete "b"]]]
   [["es-cond"] "esCond" {} [[:set {:y 1}] [:set {:y 1}] [:delete "y"] [:set {:y 2}]]]
   [["es-cond"] "esCond" {} [[:complete "a"] [:complete "b" {:z 1}]]]
   [["es-gw"] "esGw" {} [[:complete "a"] [:set {:x 1}]]]
   [["es-gw"] "esGw" {} [[:complete "a" {:x 1}]]]
   [["es-gw"] "esGw" {:x 1} [[:complete "a"]]]
   [["es-ct1"] "esCt1" {} [[:set {:q 1}] [:set {:q 1 :r 2}]]]
   [["es-ct2"] "esCt2" {:q 1 :r 2} [[:set {:q 1}]]]
   [["es-ct3"] "esCt3" {:x 1} []]
   [["es-ct4"] "esCt4" {} [[:set {:x 1}] [:set {:x 2}] [:set {:y 2}]]]
   [["es-ct4"] "esCt4" {:x 1} []]
   [["es-cv"] "esCv" {} [[:complete "a" {:x 1}]]]
   [["es-cv"] "esCv" {} [[:set {:x 1}]]]
   [["es-cv2"] "esCv2" {:x 1} []]
   [["es-cv3"] "esCv3" {} [[:complete "a" {:x 1}]]]
   [["es-cv4"] "esCv4" {} [[:complete "a"] [:message "m-b" {:x 1}]]]
   [["es-child" "es-caller"] "esCaller" {} [[:complete "t1"] [:complete "a"]]]
   [["es-child" "es-caller2"] "esCaller2" {} [[:complete "non-t"] [:complete "a"]]]
   [["es-child" "es-mid" "es-outer"] "esOuter" {} [[:complete "a"]]]
   [["es-child" "es-miescal"] "esMiCall" {} [[:complete "a"] [:complete "a"] [:complete "t1"]]]
   [["es-misub"] "esMiSub" {} [[:error "a" "boom"] [:complete "er-t"]]]
   [["es-leaf" "es-inc1" "es-inc2"] "esInc2" {} [[:fail "a"] [:retries "a" 1] [:fail "a"]
                                                 [:complete "a"]]]])

(defn- trace
  [url [models process variables actions]]
  (binding [ca/*url* url]
    (let [dep (deploy! models)]
      (try
        (let [r (send! :post (str "/process-definition/key/" process "/start")
                       {:variables (vars variables)})
              run {:pi (get (:body r) "id")}]
          (if (= 200 (:status r))
            (into [(snapshot run)]
                  (mapv (fn [a] [a (act! run a) (snapshot run)]) actions))
            [(:status r)]))
        (finally (send! :delete (str "/deployment/" dep "?cascade=true")))))))

(defn- conditional-starts
  [url]
  (binding [ca/*url* url]
    (let [dep (deploy! ["es-cstart"])]
      (try
        [(sort-by pr-str (for [s (ok! :get "/event-subscription?eventType=conditional")]
                           [(get s "eventType") (get s "eventName") (get s "activityId")]))
         (vec (for [v [{} {:x 2} {:x 0} {:y 1} {:x 2 :y 1}]]
                (let [r (send! :post "/condition" {:variables (vars v)})]
                  [v (:status r)
                   (when (= 200 (:status r))
                     (vec (for [i (:body r)]
                            (let [s (snapshot {:pi (get i "id")})]
                              (send! :delete (str "/process-instance/" (get i "id")))
                              s))))])))]
        (finally (send! :delete (str "/deployment/" dep "?cascade=true")))))))

(deftest ^:differential events-and-event-subprocesses-match-camunda
  (each-side
   (fn [camunda target]
     (doseq [[_ process variables actions :as scenario] scenarios]
       (testing (str process " " variables " " actions)
         (is (= (trace camunda scenario) (trace target scenario))))))))

(deftest ^:differential conditional-starts-match-camunda
  (each-side
   (fn [camunda target]
     (is (= (conditional-starts camunda) (conditional-starts target))))))

(deftest scenarios-have-models
  (is (every? #(.exists (java.io.File. (str "test/differential/models/" % ".bpmn")))
              (mapcat first scenarios))))
