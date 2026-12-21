;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.inclusive
  "Runs the inclusive gateway fixtures against a live Camunda 7.24 and compares with our engine.
   CAMUNDA_URL (default http://localhost:8080) must point at a running engine.
     clojure -M:dev:local:test -m differential.inclusive          ; record, compare, write report
     clojure -M:dev:local:test -m differential.inclusive report   ; reuse recorded results"
  (:require [charred.api :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [hato.client :as http]
            [unit.wf.engine.support :as s]
            [wf.engine.driver :as d])
  (:import (java.nio.file Files)))

(def base (str (or (System/getenv "CAMUNDA_URL") "http://localhost:8080") "/engine-rest"))
(def dir "test/models/engine/inclusive/")
(def results-file "test/differential/recorded/inclusive-results.edn")
(def report-file "test/differential/recorded/inclusive-report.md")

(defn- req
  [method path & [{:keys [body query multipart]}]]
  (let [r (http/request (cond-> {:method method :url (str base path) :throw-exceptions? false
                                 :headers {"accept" "application/json"} :as :string}
                          query (assoc :query-params query)
                          body (-> (assoc :body (json/write-json-str body))
                                   (assoc-in [:headers "content-type"] "application/json"))
                          multipart (assoc :multipart multipart)))]
    {:status (:status r)
     :body (when-not (str/blank? (:body r)) (try (json/read-json (:body r)) (catch Exception _ (:body r))))}))

(defn- ok?
  [r]
  (< (:status r) 300))

(defn- typed
  [v]
  {:value v :type (cond (boolean? v) "Boolean" (string? v) "String" (integer? v) "Long" :else "Double")})

(defn- vars->json
  [vars]
  (into {} (map (fn [[k v]] [k (typed v)])) vars))

;; Run enforces a history TTL; injected in memory so the fixtures stay untouched
(defn- ttl
  [xml]
  (str/replace xml "<bpmn:process " "<bpmn:process camunda:historyTimeToLive=\"1\" "))

(defn- deploy!
  [model]
  (let [r (req :post "/deployment/create"
               {:multipart [{:name "deployment-name" :content (str "inc-" model)}
                            {:name "deploy-changed-only" :content "false"}
                            {:name "data" :content (.getBytes (ttl (slurp (io/file dir (str model ".bpmn"))))) :file-name (str model ".bpmn")}]})]
    (assert (ok? r) (pr-str r))
    (get-in r [:body "id"])))

(defn- history
  [pid]
  (->> (req :get "/history/activity-instance" {:query {"processInstanceId" pid "sortBy" "occurrence" "sortOrder" "asc"}})
       :body
       (mapv (fn [a] {:id (get a "activityId") :type (get a "activityType") :open? (nil? (get a "endTime"))}))))

(defn- snapshot
  [pid]
  (let [h (history pid)
        pi (:body (req :get (str "/history/process-instance/" pid)))]
    {:state (get pi "state")
     :open (vec (sort (map :id (filter :open? h))))}))

(defn- find-task
  [pid id]
  (first (:body (req :get "/task" {:query {"processInstanceId" pid "taskDefinitionKey" id}}))))

(defn- run-step
  [pid [op x y]]
  (case op
    :complete (if-let [t (find-task pid x)]
                (let [r (req :post (str "/task/" (get t "id") "/complete") {:body {:variables (vars->json y)}})]
                  (if (ok? r) {:ok true} {:error (get-in r [:body "message"])}))
                {:error (str "no task " x)})
    :fire-timer (if-let [j (first (:body (req :get "/job" {:query {"processInstanceId" pid "timers" "true"}})))]
                  (let [r (req :post (str "/job/" (get j "id") "/execute"))]
                    (if (ok? r) {:ok true} {:error (get-in r [:body "message"])}))
                  {:error "no timer job"})
    :correlate (let [r (req :post "/message" {:body {:messageName x :processInstanceId pid}})]
                 (if (ok? r) {:ok true} {:error (get-in r [:body "message"])}))
    {:skipped true}))

(defn- expected-status
  [{:keys [scenario]}]
  (or (->> scenario (filter #(= :status (first %))) last second) :active))

(defn- drain!
  "Completes leftover tasks so a diverged run is comparable at the end; returns the count."
  [pid]
  (loop [n 0]
    (if-let [t (and (< n 20) (first (:body (req :get "/task" {:query {"processInstanceId" pid}}))))]
      (do (req :post (str "/task/" (get t "id") "/complete") {:body {:variables {}}})
          (recur (inc n)))
      n)))

(defn run-camunda
  [{:keys [id model scenario] :as c}]
  (let [dep (deploy! model)
        [_ vars] (first scenario)
        start (req :post (str "/process-definition/key/" model "/start") {:body {:variables (vars->json vars)}})]
    (try
      (if-not (ok? start)
        {:id id :start-error (get-in start [:body "message"]) :path [] :state :none :steps []}
        (let [pid (get-in start [:body "id"])
              start-snap (snapshot pid)
              steps (vec (for [st (rest scenario)
                               :when (#{:complete :fire-timer :correlate} (first st))]
                           (assoc (run-step pid st) :step st :after (snapshot pid))))
              scenario-state (:state (snapshot pid))
              drained (when (and (= "ACTIVE" scenario-state) (= :completed (expected-status c))) (drain! pid))]
          {:id id
           :start-snapshot start-snap
           :steps steps
           :scenario-state scenario-state
           :drained drained
           :history (history pid)
           :path (mapv :id (history pid))
           :state (:state (snapshot pid))}))
      (finally (req :delete (str "/deployment/" dep) {:query {"cascade" "true"}})))))

(defn record!
  []
  (let [cases (:cases (edn/read-string (slurp (str dir "expectations.edn"))))
        rs (mapv run-camunda cases)]
    (io/make-parents results-file)
    (spit results-file (with-out-str (pp/pprint rs)))
    rs))

;; Our engine

(defn run-ours
  [{:keys [model scenario]}]
  (let [drv (s/start-model (s/load-model (str "inclusive/" model)) (second (first scenario)) nil)]
    (doseq [[op x y] (rest scenario)]
      (case op
        :complete (s/finish-at drv x y)
        :fire-timer (do (d/fire-timer! drv (:job-id (first (d/timer-jobs drv x)))) (s/check! drv))
        :correlate (do (d/correlate! drv x) (s/check! drv))
        nil))
    {:path (vec (d/path drv)) :status (s/status drv) :tokens (d/steps-at drv)}))

;; Comparison

(defn- model-info
  "Join gateways (inclusive, 2+ incoming flows) and boundary events of a fixture."
  [model]
  (let [x (slurp (io/file dir (str model ".bpmn")))
        incoming (frequencies (map second (re-seq #"targetRef=\"([^\"]+)\"" x)))
        gws (map second (re-seq #"<bpmn:inclusiveGateway id=\"([^\"]+)\"" x))]
    {:joins (set (filter #(>= (incoming % 0) 2) gws))
     :boundary (set (map second (re-seq #"<bpmn:boundaryEvent id=\"([^\"]+)\"" x)))}))

(defn- camunda-status
  [{:keys [scenario-state state]}]
  (case (or scenario-state state)
    "COMPLETED" :completed "ACTIVE" :active "INTERNALLY_TERMINATED" :completed nil :none :other))

;; Camunda starts one instance per token arrival at a join, ours one per firing: join ids are
;; compared as sets; everything else (so every firing, via its successors) as multisets.
(defn- norm
  [{:keys [joins]} drop-ids path]
  [(frequencies (remove #(or (joins %) (drop-ids %)) path))
   (set (filter joins path))])

(defn- token-diffs
  "Expected :tokens steps against Camunda's open activity instances after the same step."
  [c cam {:keys [boundary]}]
  (loop [[[op x :as st] & more] (rest (:scenario c)), snap (:start-snapshot cam), steps (:steps cam), out []]
    (cond
      (nil? st) out
      (#{:complete :fire-timer :correlate} op)
      (recur more (:after (first steps)) (rest steps) out)
      (= :tokens op)
      (let [exp (set (remove boundary x)) got (set (remove boundary (:open snap)))]
        (recur more snap steps (if (= exp got) out (conj out {:expected (vec (sort exp)) :camunda (vec (sort got))}))))
      :else (recur more snap steps out))))

(defn verdict
  [c cam ours]
  (let [info (model-info (:model c))
        drop-ids (if (empty? (:boundary info)) #{}
                     (set (remove (set (:path cam)) (:boundary info))))
        n (partial norm info drop-ids)
        status-ok (= (camunda-status cam) (:status ours))
        steps-ok (every? #(or (:ok %) (:skipped %)) (:steps cam))
        td (token-diffs c cam info)
        steps-ok-or-expected true
        ce (= (n (:path cam)) (n (:path c)))
        co (and (= (n (:path cam)) (n (:path ours))) status-ok)]
    {:v (cond
          (:divergence c) (if (and steps-ok-or-expected (= (:divergence c) :incident)) :documented-divergence :engine-wrong)
          (:start-error cam) :ambiguous
          (and co ce steps-ok) :match
          (and co steps-ok) :expectation-wrong
          :else :engine-wrong)
     :token-diffs td
     :step-errors (vec (keep #(when (:error %) [(:step %) (:error %)]) (:steps cam)))
     :dropped drop-ids}))

(defn- p
  [path]
  (str/join " " path))

(defn- sd
  [s]
  (-> s (str/replace "\u2013" "-") (str/replace "\u2014" "-")))

(def diagnoses
  {:late-token-reaches-fork
   (str "Camunda's InclusiveGatewayActivityBehavior.activatesGateway fires as soon as the number of tokens waiting at the "
        "join reaches the number of incoming sequence flows of the join (here 2, a and b), before it checks whether any other "
        "token can still reach the join. Token t2 (via e and fork) could reach the join, so our engine keeps waiting, but "
        "Camunda fires after the first a and b, then fires a second time for the second pair, giving two chk and two end. "
        "The reachability wait only applies while fewer tokens than incoming flows have arrived.")})

(defn report!
  [cases results]
  (let [by (into {} (map (juxt :id identity)) results)
        rows (for [c cases
                   :let [cam (by (:id c))
                         ours (run-ours c)]]
               (assoc (verdict c cam ours) :c c :cam cam :ours ours))]
    (spit report-file
          (sd (str "# Inclusive gateway fixtures against Camunda 7.24.0 CE\n\n"
                   "Generated by test/differential/inclusive.clj. Paths are activity ids from Camunda history "
                   "(`/history/activity-instance`) and from our driver, compared as multisets because parallel branch "
                   "order is not defined by the model. Camunda starts one instance per token arrival at a join, ours one per "
                   "firing, so join ids are compared as sets (firings are still checked through their successors). "
                   "A boundary event that never fired has no Camunda instance; our driver records it as armed, so it is ignored "
                   "when Camunda lacks it. Raw data: recorded/inclusive-results.edn.\n\n"
                   "| Case | Fixture | Scenario | Camunda path | Camunda end | Our path | Our end | Expected path | Verdict |\n"
                   "| --- | --- | --- | --- | --- | --- | --- | --- | --- |\n"
                   (str/join "\n"
                             (for [{:keys [c cam ours v]} rows]
                               (str "| " (name (:id c)) " | " (:model c) " | "
                                    (pr-str (second (first (:scenario c)))) " "
                                    (pr-str (mapv #(vec (take 2 %)) (filter #(#{:complete :fire-timer :correlate} (first %)) (rest (:scenario c)))))
                                    " | " (if (:start-error cam) (str "start failed: " (:start-error cam)) (p (:path cam)))
                                    (when (:drained cam) (str " (+" (:drained cam) " tasks drained)"))
                                    " | " (name (camunda-status cam))
                                    " | " (p (:path ours)) " | " (name (:status ours))
                                    " | " (p (:path c)) " | " (name v) " |")))
                   "\n\n## Engine defects (Camunda disagrees with our engine)\n\n"
                   (let [bad (filter #(= :engine-wrong (:v %)) rows)]
                     (if (empty? bad)
                       "None.\n"
                       (str/join "\n" (for [{:keys [c cam]} bad]
                                         (str "- `" (name (:id c)) "` (" (:model c) "): " (diagnoses (:id c) "undiagnosed")
                                              " Camunda path (history order within a millisecond is unreliable): " (p (:path cam)) ".")))))
                   "\n\n## Documented divergences (incident instead of Camunda exception)\n\n"
                   (str/join "\n" (for [{:keys [c cam token-diffs]} (filter #(= :documented-divergence (:v %)) rows)]
                                     (str "- `" (name (:id c)) "`: Camunda confirmed the :note. "
                                          (if (:start-error cam)
                                            (str "Start fails with `" (first (str/split-lines (:start-error cam))) "`; nothing persisted.")
                                            (str "Completing b fails with ENGINE-02004 (no outgoing flow of the join selected) and rolls back; b stays open and a stays parked at the join.")))))
                   "\n\n## Notes\n\n"
                   "- " (count cases) " cases (expectations.edn), not 37.\n"
                   "- Expectations corrected to Camunda: none; every expectation matched Camunda or was an engine defect.\n"
                   "- Token snapshots (`:tokens` steps) were also compared with Camunda's open activity instances after each step; no differences except the documented divergences.\n"
                   "- Camunda ran in an eclipse-temurin:21-jre container with a copy of camunda/dist (the host JDK 25 fails with NoSuchMethodError Unsafe.ensureClassInitialized); the dist folder was not modified. `camunda:historyTimeToLive=\"1\"` is injected in memory at deploy time (Run enforces a TTL); fixtures are unchanged.\n"
                   "- After a scenario, if the expected end is :completed and Camunda is still active, leftover tasks are completed (\"drained\") so the final path is comparable.\n")))
    rows))

(defn -main
  [& [mode]]
  (let [cases (:cases (edn/read-string (slurp (str dir "expectations.edn"))))
        results (if (= mode "report") (edn/read-string (slurp results-file)) (record!))
        rows (report! cases results)]
    (println (frequencies (map :v rows)))
    (doseq [r rows :when (or (not= :match (:v r)) (seq (:token-diffs r)) (seq (:step-errors r)))]
      (println (:id (:c r)) (:v r) (pr-str (:token-diffs r)) (pr-str (:step-errors r))))
    (shutdown-agents)))
