;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.camunda
  "A Camunda 7.24 Run distribution (a copy of camunda/dist inside a JDK 21 container, never
   modified on disk) on a PostgreSQL Testcontainer, for the import tests. The importer reads the
   database it writes. CAMUNDA_DIST overrides the distribution path; CAMUNDA_JDK_IMAGE the JDK image."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [hato.client :as http])
  (:import (org.testcontainers DockerClientFactory)
           (org.testcontainers.containers GenericContainer Network)
           (org.testcontainers.containers.wait.strategy Wait)
           (org.testcontainers.postgresql PostgreSQLContainer)
           (org.testcontainers.utility DockerImageName MountableFile)))

(defn docker?
  []
  (try (.isDockerAvailable (DockerClientFactory/instance))
       (catch Throwable _ false)))

(defn- driver-jar
  []
  (-> (Class/forName "org.postgresql.Driver") .getProtectionDomain .getCodeSource .getLocation
      .toURI java.io.File. .getAbsolutePath))

(defn- dist
  []
  (let [d (or (System/getenv "CAMUNDA_DIST") "camunda/dist")]
    (.getAbsolutePath (io/file d))))

(defn- config-file
  []
  (let [f (java.io.File/createTempFile "camunda-default" ".yml")]
    (spit f (slurp (io/resource "wf/import/camunda-default.yml")))
    (.deleteOnExit f)
    (.getAbsolutePath f)))

(defn start!
  "{:url :jdbc {:jdbc-url :user :password} :stop fn}. Camunda's schema is created on start."
  []
  (let [net (Network/newNetwork)
        pg (doto (PostgreSQLContainer. "postgres:16")
             (.withNetwork net)
             (.withNetworkAliases (into-array String ["pg"]))
             (.withDatabaseName "camunda") (.withUsername "camunda") (.withPassword "camunda"))
        _ (.start pg)
        jdk (or (System/getenv "CAMUNDA_JDK_IMAGE") "eclipse-temurin:21-jre")
        c (doto (GenericContainer. (DockerImageName/parse jdk))
            (.withNetwork net)
            (.withCopyFileToContainer (MountableFile/forHostPath ^String (dist)) "/opt/camunda")
            (.withCopyFileToContainer (MountableFile/forHostPath ^String (config-file)) "/opt/extra/default.yml")
            (.withCopyFileToContainer (MountableFile/forHostPath ^String (driver-jar)) "/opt/extra/postgresql.jar")
            (.withCommand (into-array String
                                      ["bash" "-c"
                                       (str "cp /opt/extra/default.yml /opt/camunda/configuration/default.yml"
                                            " && cp /opt/extra/postgresql.jar /opt/camunda/configuration/userlib/"
                                            " && chmod +x /opt/camunda/internal/run.sh"
                                            " && exec /opt/camunda/internal/run.sh start")]))
            (.withExposedPorts (into-array Integer [(Integer/valueOf 8080)]))
            (.waitingFor (doto (Wait/forHttp "/engine-rest/engine")
                           (.forStatusCode 200)
                           (.withStartupTimeout (java.time.Duration/ofMinutes 10)))))]
    (try (.start c)
         (catch Throwable t (.stop pg) (throw t)))
    {:url (str "http://" (.getHost c) ":" (.getMappedPort c (int 8080)) "/engine-rest")
     :jdbc {:jdbc-url (.getJdbcUrl pg) :user (.getUsername pg) :password (.getPassword pg)}
     :stop (fn [] (.stop c) (.stop pg) (.close net))}))

;;; REST

(defn req
  "Camunda REST call; returns the parsed body (nil when empty), throwing on status >= 400."
  [{:keys [url]} method path & [body]]
  (let [r (http/request (cond-> {:method method :url (str url path)
                                 :headers {"accept" "application/json"}
                                 :throw-exceptions? false :as :string}
                          body (-> (assoc :body (json/write-json-str body))
                                   (assoc-in [:headers "content-type"] "application/json"))))
        parsed (when-not (str/blank? (:body r))
                 (try (json/read-json (:body r) :key-fn keyword) (catch Exception _ (:body r))))]
    (when (>= (:status r) 400)
      (throw (ex-info (str method " " path " -> " (:status r) " " (:body r))
                      {:status (:status r) :body parsed})))
    parsed))

(defn deploy!
  "Deploys files [[resource-name path-or-bytes] ...]; returns the deployment."
  [{:keys [url]} deployment-name files]
  (let [r (http/request {:method :post :url (str url "/deployment/create")
                         :throw-exceptions? false :as :string
                         :multipart (into [{:name "deployment-name" :content deployment-name}
                                           {:name "enable-duplicate-filtering" :content "false"}]
                                          (map (fn [[n x]]
                                                 {:name n :file-name n
                                                  :content (if (bytes? x) (java.io.ByteArrayInputStream. ^bytes x) (io/file x))}))
                                          files)})]
    (when (>= (:status r) 400) (throw (ex-info (str "deploy failed " (:body r)) {:status (:status r)})))
    (json/read-json (:body r) :key-fn keyword)))

(defn rest-vars
  "Variables as REST sends them; a map with :type is passed through (e.g. {:type \"Json\" :value \"[1]\"})."
  [variables]
  (into {} (map (fn [[k v]] [k (if (and (map? v) (contains? v :type)) v {:value v})])) variables))

(defn start-run
  "Starts by key; returns the instance."
  [c key variables & [business-key]]
  (req c :post (str "/process-definition/key/" key "/start")
       (cond-> {:variables (rest-vars variables)}
         business-key (assoc :businessKey business-key))))

(defn tasks
  [c run-id]
  (req c :get (str "/task?processInstanceId=" run-id)))

(defn complete-task!
  [c task-id variables]
  (req c :post (str "/task/" task-id "/complete")
       {:variables (rest-vars variables)}))

(defn jobs
  [c run-id]
  (req c :get (str "/job?processInstanceId=" run-id)))

(defn execute-job!
  [c job-id]
  (req c :post (str "/job/" job-id "/execute")))

(defn fetch-and-lock!
  "Fetches and locks external tasks of a topic."
  [c worker topic & [{:keys [lock-ms n] :or {lock-ms 60000 n 10}}]]
  (req c :post "/external-task/fetchAndLock"
       {:workerId worker :maxTasks n :topics [{:topicName topic :lockDuration lock-ms}]}))

(defn complete-external!
  [c task-id worker variables]
  (req c :post (str "/external-task/" task-id "/complete")
       {:workerId worker
        :variables (rest-vars variables)}))

(defn variables
  [c run-id]
  (into {} (map (fn [[k v]] [k (:value v)])) (req c :get (str "/process-instance/" run-id "/variables"))))

(defn activity-tree
  [c run-id]
  (req c :get (str "/process-instance/" run-id "/activity-instances")))

(defn run-state
  "{:active? bool}: a process instance still running in Camunda."
  [c run-id]
  (try (req c :get (str "/process-instance/" run-id)) (catch Exception _ nil)))
