;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.coverage-test
  "The rows of the D4.2 coverage table and nestings of them (cov-* models), against Camunda 7.24
   and an in-process target on H2. Camunda's job executor must be off."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [differential.call-activity-test :as ca]
            [differential.events-subprocess-test :as es]))

(def ^:private send! @#'ca/send!)
(def ^:private ok! @#'ca/ok!)
(def ^:private vars @#'ca/vars)
(def ^:private deploy! @#'ca/deploy!)
(def ^:private instances @#'ca/instances)
(def ^:private snapshot-one @#'ca/snapshot-one)
(def ^:private each-side @#'ca/each-side)
(def ^:private es-act! @#'es/act!)
(def ^:private incident @#'es/incident)

(defn- all-instances
  []
  (for [i (ok! :get "/process-instance")]
    (first (instances (get i "id")))))

(defn- ids
  [i path]
  (ok! :get (str path "?processInstanceId=" (:id i))))

(defn- snapshot
  [omit]
  (let [is (all-instances)
        incidents (mapcat #(ids % "/incident") is)
        by-id (into {} (map (juxt #(get % "id") identity)) incidents)
        sorted #(vec (sort-by pr-str %))]
    {:instances (sorted (map #(snapshot-one omit %) is))
     :priorities (sorted (for [i is
                               x (concat (ids i "/job") (ids i "/external-task"))]
                           [(get x "activityId") (get x "priority")]))
     :subscriptions (sorted (for [i is s (ids i "/event-subscription")]
                              [(get s "eventType") (get s "eventName") (get s "activityId")]))
     :incidents (sorted (map #(incident by-id %) incidents))}))

(defn- jobs-of
  [activity]
  (for [i (all-instances)
        j (ok! :get (str "/job?processInstanceId=" (:id i)))
        :let [d (ok! :get (str "/job-definition/" (get j "jobDefinitionId")))]
        :when (= activity (get d "activityId"))]
    j))

(defn- external!
  "Acts on the open task of the activity with the lowest loop counter."
  [activity op body]
  (let [ts (ok! :post "/external-task/fetchAndLock"
                {:workerId "w" :maxTasks 100
                 :topics [{:topicName "diff-cov" :lockDuration 100000}]})]
    (doseq [t ts] (ok! :post (str "/external-task/" (get t "id") "/unlock")))
    (if-let [t (->> ts
                    (filter #(= activity (get % "activityId")))
                    (sort-by #(vector (get % "processDefinitionKey")
                                      (str (get % "businessKey"))
                                      (get-in % ["variables" "loopCounter" "value"] 0)))
                    first)]
      (do (ok! :post (str "/external-task/" (get t "id") "/lock") {:workerId "w" :lockDuration 100000})
          (:status (send! :post (str "/external-task/" (get t "id") "/" op) (assoc body :workerId "w"))))
      :no-task)))

(defn- act!
  [run [op a b :as action]]
  (case op
    :complete (external! a "complete" {:variables (vars b)})
    :error (external! a "bpmnError" {:errorCode b})
    :job (if-let [j (first (jobs-of a))]
           (:status (send! :post (str "/job/" (get j "id") "/execute")))
           :no-job)
    :jobs (mapv #(:status (send! :post (str "/job/" (get % "id") "/execute"))) (vec (jobs-of a)))
    :fail-job (if-let [j (first (jobs-of a))]
                (:status (send! :put (str "/job/" (get j "id") "/retries") {:retries 0}))
                :no-job)
    :start (:status (send! :post (str "/process-definition/key/" a "/start") {:variables (vars b)}))
    :start-timer (if-let [j (first (ok! :get (str "/job?timers=true&processDefinitionKey=" a)))]
                   (:status (send! :post (str "/job/" (get j "id") "/execute")))
                   :no-job)
    :signal-all (:status (send! :post "/signal" {:name a}))
    (es-act! run action)))

(defn- trace
  "Snapshots after the start and each action. {url} in a variable is the side's own connector target."
  [url connector-url {:keys [models process variables actions omit]}]
  (binding [ca/*url* url]
    (let [dep (deploy! models)
          variables (update-vals variables #(if (= "{url}" %) connector-url %))]
      (try
        (let [r (send! :post (str "/process-definition/key/" process "/start")
                       {:variables (vars variables)})
              run {:pi (get (:body r) "id")}]
          (if (= 200 (:status r))
            (into [(snapshot omit)]
                  (mapv (fn [a] [a (act! run a) (snapshot omit)]) actions))
            [(:status r) (:body r)]))
        (finally (send! :delete (str "/deployment/" dep "?cascade=true")))))))

(defn- c
  [activity & [variables]]
  [:complete activity variables])

(defn- sc
  [models process variables & actions]
  {:models models :process process :variables variables :actions (vec actions)})

(defn- one
  [model variables & actions]
  (let [[w & more] (str/split model #"-")]
    (apply sc [model] (apply str w (map str/capitalize more)) variables actions)))

(def ^:private kids ["cov-kid" "cov-mid"])
(defn- calls
  [model process & actions]
  (apply sc (conj kids model) process {} actions))

(def scenarios
  [(one "cov-cat" {} [:job "tc"] (c "a"))
   (one "cov-sig" {} (c "w") (c "x") (c "w2") (c "y") (c "z"))
   (one "cov-sig" {} (c "w") (c "z") (c "zb") (c "x") (c "w2") (c "yb"))
   (one "cov-tasks" {} [:message "cov-m2"] [:message "cov-m1"] (c "br") (c "sd") (c "note"))
   (one "cov-tmr" {} [:job "tn"] [:job "ti"] (c "late") (c "tick"))
   (one "cov-tmr" {} (c "a") [:job "gt"] (c "timed"))
   (one "cov-tmr" {} (c "a") [:message "cov-m1"] (c "msgd"))
   (one "cov-tmr" {} (c "a") [:signal "cov-sg1"] (c "sigd"))])

(def mi-boundary-scenarios
  (vec (for [m ["cov-mib" "cov-mibs"]
             [variables & actions]
             [[{} (c "a") (c "a") (c "ok")]
              [{} [:message "cov-m1"] (c "ti")]
              [{} [:message "cov-m2"] (c "a") [:message "cov-m2"] (c "a") (c "tn") (c "tn") (c "ok")]
              [{} (c "a") [:error "a" "boom"] (c "te")]
              [{} (c "a" {:x 1}) (c "tc") (c "a") (c "ok")]
              [{:x 1} (c "a") (c "tc")]
              [{} (c "a") [:job "bt"] (c "a") (c "tt") (c "ok")]
              [{} (c "a") [:signal "cov-sg1"] (c "ts")]
              [{} [:cancel]]]]
         (apply one m variables actions))))

(def mi-esp-scenarios
  (vec (for [m ["cov-miesp" "cov-miesps"]
             [variables & actions]
             [[{} (c "a") (c "est") (c "b") (c "a") (c "b") (c "est") (c "after")]
              [{} [:job "tms"] (c "a") (c "tmt") (c "b")]
              [{} [:signal "cov-sg1"] (c "sgt") (c "sgt") (c "after")]
              [{} (c "a" {:x 1}) (c "cdt") (c "b")]
              [{} (c "a") (c "b") (c "est") (c "a") (c "est") (c "b") (c "after")]
              [{} [:cancel]]]]
         (apply one m variables actions))))

(defn- flat
  "Camunda's activity instance tree shows only some of the scopes around the handlers of a nested
   compensation, so those scenarios leave the tree out."
  [scenario]
  (assoc scenario :omit true))

(def nesting-scenarios
  (vec (concat
        [(one "cov-miflow" {:x 0} [:message "cov-m1"] (c "p") (c "q") (c "p") (c "q") [:message "cov-m1"] (c "k"))
         (one "cov-miflow" {:x 9} (c "p") (c "p") [:message "cov-m1"] [:message "cov-m2"] (c "k2") (c "k"))
         (one "cov-miflow" {:x 0} (c "p") (c "q") (c "p") (c "q") [:set {:x 1}] (c "k") (c "after"))
         (one "cov-txtx" {:no false :no2 false} (c "p") (c "a") (c "b") (c "q") (c "w"))
         (flat (one "cov-txtx" {:no false :no2 false} (c "p") (c "a") (c "b") (c "q") (c "done")
                    (c "undo-q") (c "undo-a") (c "undo-p") (c "w")))
         (one "cov-txtx" {:no true :no2 false} (c "p") (c "a") (c "b") (c "undo-a") (c "ih") (c "q") (c "done"))
         (one "cov-txtx" {:no false :no2 true} (c "p") (c "a") (c "b") (c "q") (c "undo-q") (c "undo-a") (c "undo-p")
              (c "oh") (c "w"))
         (one "cov-txesp" {:no false} (c "a") (c "b") (c "done") (c "undo-a") (c "w"))
         (flat (one "cov-txesp" {:no false} (c "a") [:message "cov-m1"] (c "m") (c "done")
                    (c "undo-m") (c "undo-a") (c "w")))
         (one "cov-txesp" {:no true} (c "a") (c "b") (c "undo-a") (c "cx"))
         (one "cov-txesp" {:no false} (c "a") [:error "b" "boom"] (c "h") (c "undo-a") (c "w"))
         (one "cov-esperr" {} (c "a") [:error "b" "boom"] (c "h1") (c "undo-h1") (c "undo-a") (c "w"))
         (calls "cov-top" "covTop" (c "k") (c "t1") (c "k2") (c "z") (c "m") (c "k") (c "k2") (c "z")
                (c "m") (c "ok"))
         (calls "cov-top" "covTop" [:error "k" "boom"] (c "t3"))
         (calls "cov-top" "covTop" (c "k") [:error "k2" "boom"] (c "t1") (c "t3"))
         (calls "cov-topp" "covTopp" (c "k") (c "k") (c "t1") (c "t1") (c "k2") (c "t2"))
         (calls "cov-topp" "covTopp" (c "k") [:error "k" "boom"] (c "t1") (c "t3"))
         (calls "cov-topesp" "covTopesp" (c "k") (c "p1t") (c "k2") (c "p2t"))
         (calls "cov-topesp" "covTopesp" [:error "k" "boom"] (c "p3t"))
         (calls "cov-txcall" "covTxcall" (c "p") (c "k") (c "t1") (c "k2") (c "t2") (c "undo-p") (c "w"))
         (calls "cov-txcall" "covTxcall" (c "p") [:error "k" "boom"] (c "t3") (c "undo-p") (c "w"))
         (calls "cov-txcall" "covTxcall" (c "p") (c "z") (c "z") (c "k") (c "k") (c "t1") (c "t1") [:cancel])]
        (for [m ["cov-espown" "cov-espowns" "cov-espownn" "cov-espownns" "cov-espref" "cov-esprefs"]]
          (cond-> (one m {} (c "a") [:message "cov-m1"] (c "h1") (c "h2") (c "undo-h2")
                       (c "undo-h1") (c "h3") (c "b") (c "undo-a") (c "undo-h1") (c "w"))
            (= "cov-esprefs" m) flat)))))

(def extension-scenarios
  [(assoc (one "cov-async" {:p 1} [:job "s"] [:job "sub"] [:job "ss"] [:job "f"] [:jobs "f"] (c "a")
               [:job "n"] [:job "n"] [:job "se"] [:job "sub"] [:job "c"]
               [:message "cov-m1"] [:job "c"] [:job "x"] [:job "e"])
          :omit true)
   (assoc (one "cov-async" {:p 1} [:job "s"] [:job "sub"] [:message "cov-m2"] [:job "bt"] (c "bt"))
          :omit true)
   (assoc (one "cov-async2" {} [:message "cov-m2"] [:job "b2"] [:signal "cov-sg1"] [:job "es"] (c "h")
               [:job "he"] [:message "cov-m1"] [:job "b"] (c "t") (c "t2"))
          :omit true)
   (one "cov-listen" {:trace "" :seed "v"} (c "a") [:message "cov-m1"] [:message "cov-m2"] (c "k"))
   (one "cov-listen" {:trace "" :seed "v"} (c "a") [:message "cov-m1"] [:cancel])
   (one "cov-ext" {:flag "no"} [:fail "x"] [:retries "x" 1] (c "x") (c "y"))
   (one "cov-ext" {:flag "yes"} (c "x") (c "h"))
   {:models ["cov-ext"] :process "covExt" :variables {:flag "no"}
    :actions [[:complete "x" {:flag "yes"}] (c "h")]}])

(def start-scenarios
  [(sc ["cov-swait" "cov-sthrow" "cov-sstart"] "covSwait" {}
       [:start "covSthrow" {:v 1}] (c "p") (c "a") (c "b") (c "q") (c "b") (c "a") (c "b2"))
   (sc ["cov-tstart"] "covTstart" {} [:start-timer "covTstart"] (c "b") (c "b"))])

(defn- compare!
  [scs]
  (each-side
   (fn [camunda target]
     (doseq [{:keys [process variables actions] :as s} scs]
       (testing (str process " " variables " " actions)
         ;; Camunda calls itself; the target runs on the host and uses the published port
         (is (= (trace camunda "http://localhost:8080/engine-rest/version" s)
                (trace target (str camunda "/engine-rest/version") s))))))))

(deftest ^:differential coverage-matches-camunda
  (compare! (concat scenarios mi-boundary-scenarios mi-esp-scenarios nesting-scenarios
                    extension-scenarios start-scenarios)))

(deftest scenarios-have-models
  (is (every? #(.exists (java.io.File. (str "test/differential/models/" % ".bpmn")))
              (mapcat :models (concat scenarios mi-boundary-scenarios mi-esp-scenarios
                                      nesting-scenarios extension-scenarios start-scenarios)))))
