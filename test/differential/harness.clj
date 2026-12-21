;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.harness
  "Sends the same scenarios to a Camunda 7.24 container and to the target
   service, normalizes ids and timestamps, and diffs the results."
  (:require [charred.api :as json]
            [clojure.data :as data]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [hato.client :as http])
  (:import (org.testcontainers DockerClientFactory)
           (org.testcontainers.containers GenericContainer)
           (org.testcontainers.containers.wait.strategy Wait)
           (org.testcontainers.utility DockerImageName MountableFile)))

;; Config (env): CAMUNDA_URL skips the container; CAMUNDA_DIST is an extracted Camunda 7.24
;; Run distribution (camunda-bpm-run-7.24.0.tar.gz) copied into a JDK container;
;; CAMUNDA_IMAGE (when no dist) is a prebuilt Camunda image; CAMUNDA_JDK_IMAGE overrides
;; the JDK image; TARGET_URL is the service under test; TARGET_START=1 starts it via
;; wf.system/start. The target needs a login: TARGET_USER and TARGET_PASSWORD, or with
;; TARGET_START an administrator created for the run.
(defn config
  []
  {:camunda-url (System/getenv "CAMUNDA_URL")
   :camunda-dist (System/getenv "CAMUNDA_DIST")
   :camunda-image (or (System/getenv "CAMUNDA_IMAGE") "camunda/camunda-bpm-platform:7.24.0")
   :jdk-image (or (System/getenv "CAMUNDA_JDK_IMAGE") "eclipse-temurin:21-jre")
   :target-url (or (System/getenv "TARGET_URL") "http://localhost:8081")
   :target-start? (= "1" (System/getenv "TARGET_START"))
   :target-auth (when-let [user (System/getenv "TARGET_USER")]
                  {:user user :pass (System/getenv "TARGET_PASSWORD")})})

(defn docker-available?
  []
  (try (.isDockerAvailable (DockerClientFactory/instance))
       (catch Throwable _ false)))

;; Lifecycle: each returns {:url ... :stop (fn [])}.

(defn- dist-container
  [{:keys [camunda-dist jdk-image]}]
  ;; copied, not bind-mounted: the VM may not share the host path, and Run writes to its dir
  (doto (GenericContainer. (DockerImageName/parse jdk-image))
    (.withCopyFileToContainer (MountableFile/forHostPath ^String camunda-dist) "/opt/camunda")
    (.withCommand (into-array String ["bash" "-c" "chmod +x /opt/camunda/internal/run.sh && exec /opt/camunda/internal/run.sh start"]))))

(defn- image-container
  [{:keys [camunda-image]}]
  ;; image may be amd64-only; emulated on arm hosts
  (doto (GenericContainer. (DockerImageName/parse camunda-image))
    (.withCreateContainerCmdModifier
     (reify java.util.function.Consumer
       (accept [_ cmd] (.withPlatform ^com.github.dockerjava.api.command.CreateContainerCmd cmd "linux/amd64"))))))

(defn start-camunda
  [{:keys [camunda-url camunda-dist env] :as cfg}]
  (if camunda-url
    {:url camunda-url :stop (fn [])}
    (let [c (doto ^GenericContainer (if camunda-dist (dist-container cfg) (image-container cfg))
              (.withExposedPorts (into-array Integer [(Integer/valueOf 8080)]))
              (.waitingFor (doto (Wait/forHttp "/engine-rest/engine")
                             (.forStatusCode 200)
                             (.withStartupTimeout (java.time.Duration/ofMinutes 10)))))]
      (doseq [[k v] env] (.withEnv c k v))
      (.start c)
      {:url (str "http://" (.getHost c) ":" (.getMappedPort c (int 8080)))
       :stop #(.stop c)})))

(defn- create-admin!
  "An administrator in the database of the started system; returns its login."
  []
  (let [ds @(requiring-resolve 'wf.system/datasource)
        kind (:db/kind @(requiring-resolve 'wf.system/cfg))
        svc ((requiring-resolve 'wf.service.identity/service) {:ds ds :kind kind})
        auth {:user "differential" :pass (str (random-uuid))}]
    ((requiring-resolve 'wf.service.identity/create-admin!) svc (:user auth) (:pass auth))
    auth))

;; wf.system is resolved lazily. (start opts) boots the service listening on the port in
;; TARGET_URL; (stop) shuts it down.
(defn start-target
  [{:keys [target-url target-start? target-auth]}]
  (if-not target-start?
    {:url target-url :auth target-auth :stop (fn [])}
    (let [start (requiring-resolve 'wf.system/start)
          stop (requiring-resolve 'wf.system/stop)]
      (start {:profile :test :http {:port (.getPort (java.net.URI. target-url))}})
      {:url target-url :auth (create-admin!) :stop (fn [] (when stop (stop)))})))

;; Scenarios

(defn read-scenarios
  ([] (read-scenarios (io/resource "differential/scenarios.edn")))
  ([src] (edn/read-string (slurp src))))

(defn- subst
  [s vars]
  (str/replace s #"\$\{([^}]+)\}" (fn [[_ k]] (str (get vars (keyword k))))))

(defn- subst-known
  "Like subst, leaving alone what is not a saved id (expressions in bodies)."
  [s vars]
  (str/replace s #"\$\{([^}]+)\}" (fn [[m k]] (str (get vars (keyword k) m)))))

(defn- parse-body
  [{:keys [body headers]}]
  (let [ct (get headers "content-type" "")]
    (cond
      (str/blank? body) nil
      (str/includes? ct "json") (try (json/read-json body) (catch Exception _ body))
      :else body)))

(defn send-step
  "Runs one step against `base-url`; returns {:status :content-type :body}."
  [base-url {:keys [method path query body raw multipart auth]} vars]
  (let [resp (http/request
              (cond-> {:method method
                       :url (str base-url (subst path vars))
                       :headers {"accept" "application/json"}
                       :throw-exceptions? false
                       :as :string}
                auth (assoc :basic-auth auth)
                query (assoc :query-params (update-keys query name))
                body (-> (assoc :body (json/write-json-str
                                       (walk/postwalk #(cond-> % (string? %) (subst-known vars)) body)))
                         (assoc-in [:headers "content-type"] "application/json"))
                raw (assoc :body raw)
                multipart (assoc :multipart
                                 (into (mapv (fn [[k v]] {:name (name k) :content (subst v vars)})
                                             (:fields multipart))
                                       (map (fn [[field fname path]]
                                              {:name field :file-name fname :content (io/file path)}))
                                       (:files multipart)))))
        ct (some-> (get-in resp [:headers "content-type"]) (str/split #";") first str/trim)]
    {:status (:status resp)
     :content-type ct
     :body (parse-body resp)}))

(defn run-scenario
  "Runs all steps against one side; returns a vector of raw step results."
  [base-url {:keys [steps]} auth]
  (loop [[step & more] steps, vars {}, out []]
    (if-not step
      out
      (let [r (send-step base-url (cond-> step auth (assoc :auth auth)) vars)
            saved (update-vals (:save step) (fn [p] (get-in r p)))]
        (recur more (merge vars saved) (conj out r))))))

;; Normalization: ids and timestamps become placeholders. Ids are numbered by first
;; appearance within one side's run, so reuse of an id is still checked.

(def ^:private uuid-re #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
(def ^:private ts-re #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d+)?([+-]\d{2}:?\d{2}|Z)")

(defn- norm-string
  [ids s]
  (-> s
      (str/replace ts-re "<timestamp>")
      (str/replace uuid-re
                   (fn [id]
                     (let [id (str/lower-case id)
                           m (swap! ids (fn [m] (if (m id) m (assoc m id (inc (count m))))))]
                       (str "<id-" (m id) ">"))))))

(defn- norm-value
  [ids v]
  (cond
    (string? v) (norm-string ids v)
    (map? v) (into {}
                   (map (fn [[k x]] [(norm-string ids k) (norm-value ids x)]))
                   (sort-by (fn [[k _]] (str/replace (str k) uuid-re "")) v))
    (sequential? v) (mapv #(norm-value ids %) v)
    :else v))

(defn normalize
  "Applies placeholders to every step result; `steps` supplies per-step :ignore paths."
  [steps results]
  (let [ids (atom {})]
    (mapv (fn [step r]
            (reduce (fn [r path]
                      (cond-> r (some? (get-in r path)) (assoc-in path "<ignored>")))
                    (update r :body #(norm-value ids %))
                    (:ignore step)))
          steps results)))

(defn diff-results
  "nil when equal; else {:step n :camunda only-in-camunda :target only-in-target}."
  [camunda target]
  (when-not (= camunda target)
    (vec (keep-indexed
          (fn [i [c t]]
            (when (not= c t)
              (let [[a b] (data/diff c t)]
                {:step i :camunda a :target b})))
          (map vector camunda target)))))

(defn run
  "Runs every scenario against both sides; returns {scenario-id diff-or-nil}."
  [scenarios camunda-url {target-url :url auth :auth}]
  (into {}
        (map (fn [{:keys [id steps] :as sc}]
               [id (diff-results (normalize steps (run-scenario camunda-url sc nil))
                                 (normalize steps (run-scenario target-url sc auth)))]))
        scenarios))

(defn -main
  [& _]
  (let [cfg (config)]
    (when-not (or (:camunda-url cfg) (docker-available?))
      (println "Docker is not available and CAMUNDA_URL is not set") (System/exit 2))
    (let [camunda (start-camunda cfg)
          target (start-target cfg)]
      (let [ok? (try
                  (let [res (run (read-scenarios) (:url camunda) target)]
                    (doseq [[id d] res] (println id (if d (pr-str d) "ok")))
                    (every? nil? (vals res)))
                  (finally ((:stop target)) ((:stop camunda))))]
        (shutdown-agents)
        (System/exit (if ok? 0 1))))))
