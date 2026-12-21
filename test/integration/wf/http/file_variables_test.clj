;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.file-variables-test
  "File and Bytes variables over both APIs on H2 and, with Docker, PostgreSQL. DTOs are those
   recorded from Camunda 7.24."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.external :as external]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.util Arrays Base64)))

(def ^:private client (HttpClient/newHttpClient))

(def ^:private limit 2000)

(def ^:private content (byte-array (range -128 128)))
(def ^:private content64 (.encodeToString (Base64/getEncoder) content))

(def ^:private model
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"files\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">
    <startEvent id=\"s\"/>
    <serviceTask id=\"work\" camunda:type=\"external\" camunda:topic=\"files\"/>
    <userTask id=\"after\"/>
    <sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"work\"/>
    <sequenceFlow id=\"f2\" sourceRef=\"work\" targetRef=\"after\"/>
  </process>
</definitions>")

(defn- send!
  "[status body headers]; body is parsed JSON, else bytes."
  [port method path body content-type]
  (let [req (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                (.method (str/upper-case (name method))
                         (if body
                           (HttpRequest$BodyPublishers/ofByteArray body)
                           (HttpRequest$BodyPublishers/noBody)))
                (cond-> content-type (.header "Content-Type" content-type))
                .build)
        resp (.send ^HttpClient client req (HttpResponse$BodyHandlers/ofByteArray))
        ^bytes b (.body resp)
        headers (into {} (map (fn [[k v]] [k (first v)])) (.map (.headers resp)))]
    [(.statusCode resp)
     (if (and (= "application/json" (headers "content-type")) (pos? (alength b)))
       (json/read-json (String. b "UTF-8"))
       b)
     headers]))

(defn- call
  ([env method path] (send! (:port env) method (str "/engine-rest" path) nil nil))
  ([env method path body]
   (send! (:port env) method (str "/engine-rest" path)
          (.getBytes (json/write-json-str body) "UTF-8") "application/json")))

(def ^:private boundary "xxBOUNDARYxx")

(defn- multipart
  "parts: [name filename content-type bytes]."
  [env path parts]
  (let [out (java.io.ByteArrayOutputStream.)
        text #(.write out (.getBytes ^String % "UTF-8"))]
    (doseq [[n filename ct data] parts]
      (text (str "--" boundary "\r\nContent-Disposition: form-data; name=\"" n "\""
                 (when filename (str "; filename=\"" filename "\"")) "\r\n"
                 (when ct (str "Content-Type: " ct "\r\n")) "\r\n"))
      (.write out ^bytes data)
      (text "\r\n"))
    (text (str "--" boundary "--\r\n"))
    (send! (:port env) :post (str "/engine-rest" path) (.toByteArray out)
           (str "multipart/form-data; boundary=" boundary))))

(defn- with-server
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (let [ds (if (= :postgres kind)
                   (doto (com.zaxxer.hikari.HikariDataSource.)
                     (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg))
                     (.setPassword (:db/password cfg)) (.setMaximumPoolSize 8)
                     (.setConnectionInitSql "SET ROLE wf_service"))
                   (datasource/open (assoc cfg :db/pool {:max-size 8})))
              command (cmd/service {:ds ds :kind kind :project! proj/project!
                                    :load-model (deploy/model-loader kind)
                                    :max-binary-bytes limit})
              svc (deploy/service {:ds ds :kind kind :command command})
              poller (external/poller)
              stop-http (adapter/start (routes/handler {:compat? true :deploy svc :external poller})
                                       {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})
              env {:port (:port (meta stop-http)) :ds ds :admin admin}]
          (try
            (let [[st body] (multipart env "/deployment/create"
                                       [["a" "files.bpmn" nil (.getBytes ^String model "UTF-8")]])]
              (assert (= 200 st) (pr-str body)))
            (f env)
            (finally (external/close! poller) (stop-http) (.close ^java.io.Closeable ds)))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-server kind f))))

(defn- file-var
  ([filename mime] (file-var content64 filename mime))
  ([value filename mime]
   {:type "File" :value value
    :valueInfo (cond-> {:filename filename} mime (assoc :mimeType mime))}))

(defn- start
  [env variables & {:as opts}]
  (call env :post "/process-definition/key/files/start" (merge {:variables variables} opts)))

(defn- same?
  [^bytes a ^bytes b]
  (Arrays/equals a b))

(defn- download
  [env path]
  (let [[st body headers] (call env :get path)]
    (is (= 200 st) path)
    [body headers]))

(deftest json-values-and-download
  (run-kinds
   (fn [env]
     (let [[st r] (start env {"f" (file-var "a\"é.html" "text/html")
                              "b" {:type "Bytes" :value content64}}
                         :withVariablesInReturn true)
           pi (get r "id")
           dto {"type" "File" "value" nil
                "valueInfo" {"filename" "a\"é.html" "mimeType" "text/html"}}]
       (is (= 200 st) (pr-str r))
       (is (= dto (get-in r ["variables" "f"])))
       (is (= dto (second (call env :get (str "/process-instance/" pi "/variables/f")))))
       (is (= {"type" "Bytes" "value" content64 "valueInfo" {}}
              (get (second (call env :get (str "/process-instance/" pi "/variables"))) "b")))
       (testing "safe headers"
         (let [[body h] (download env (str "/process-instance/" pi "/variables/f/data"))]
           (is (same? content body))
           (is (= "text/html" (h "content-type")))
           (is (= "attachment; filename=\"a__.html\"; filename*=UTF-8''a%22%C3%A9.html"
                  (h "content-disposition")))
           (is (= "nosniff" (h "x-content-type-options")))
           (is (str/includes? (h "content-security-policy") "sandbox")))
         (let [[body h] (download env (str "/execution/" pi "/localVariables/b/data"))]
           (is (same? content body))
           (is (= "application/octet-stream" (h "content-type")))
           (is (= "attachment" (h "content-disposition")))))
       (testing "variable instance"
         (let [[_ rows] (call env :get (str "/variable-instance?processInstanceIdIn=" pi "&variableName=f"))]
           (is (same? content (first (download env (str "/variable-instance/"
                                                        (get (first rows) "id") "/data")))))))
       (testing "the event log holds a reference and digest, not the content"
         (let [rows (jdbc/execute! (:admin env) ["SELECT CAST(data AS VARCHAR) AS d FROM wf.events"]
                                   {:builder-fn rs/as-unqualified-lower-maps})]
           ;; one event has the inline Bytes value, none the File content
           (is (some #(str/includes? (str (:d %)) "sha256") rows))
           (is (= 1 (count (filter #(str/includes? (str (:d %)) (subs content64 0 40)) rows))))))
       (testing "rebuild keeps the content"
         (proj/rebuild! (:admin env) {})
         (is (same? content (first (download env (str "/process-instance/" pi "/variables/f/data"))))))))))

(deftest refused-values
  (run-kinds
   (fn [env]
     (let [error (fn [v] (let [[st b] (start env {"f" v})] [st (get b "message")]))
           big (.encodeToString (Base64/getEncoder) (byte-array (inc limit)))]
       (doseq [[v message] [[{:type "File" :value content64} "Cannot create file without valueInfo."]
                            [{:type "File" :value content64 :valueInfo {}}
                             "Cannot create file without filename!"]
                            [(file-var nil "a" nil) "not of File, InputStream or byte[] type."]]]
         (let [[st m] (error v)]
           (is (= 400 st))
           (is (str/includes? m message))))
       (is (= 413 (first (error (file-var big "a" nil)))))
       (is (= 413 (first (error {:type "Bytes" :value big}))))
       (is (zero? (:n (jdbc/execute-one! (:admin env) ["SELECT COUNT(*) AS n FROM wf.files WHERE name = 'a'"]
                                         {:builder-fn rs/as-unqualified-lower-maps}))))))))

(deftest upload-and-external-task
  (run-kinds
   (fn [env]
     (let [pi (get (second (start env {"f" (file-var "in.bin" nil)})) "id")
           [_ [task]] (call env :post "/external-task/fetchAndLock"
                            {:workerId "w" :maxTasks 1
                             :topics [{:topicName "files" :lockDuration 100000}]})
           execution (get task "executionId")
           at (fn [n] (str "/process-instance/" execution "/variables/" n))]
       (is (= {"type" "File" "value" nil "valueInfo" {"filename" "in.bin"}}
              (get-in task ["variables" "f"])))
       (testing "an execution id sees the enclosing scopes"
         (is (not= pi execution))
         (is (same? content (first (download env (str (at "f") "/data")))))
         (is (= "File" (get-in (second (call env :get (str "/process-instance/" execution "/variables")))
                               ["f" "type"]))))
       (testing "multipart"
         (let [data ["data" "up.txt" "text/plain; charset=UTF-8" content]
               file ["valueType" nil nil (.getBytes "File")]]
           (is (= 204 (first (multipart env (str (at "m") "/data") [data file]))))
           (is (= {"filename" "up.txt" "mimeType" "text/plain"}
                  (get (second (call env :get (str "/process-instance/" pi "/variables/m"))) "valueInfo")))
           (is (= 204 (first (multipart env (str "/execution/" pi "/localVariables/raw/data") [data]))))
           (is (= "Bytes" (get (second (call env :get (str "/process-instance/" pi "/variables/raw"))) "type")))
           (is (= 400 (first (multipart env (str (at "m") "/data") [file]))))
           (is (= 413 (first (multipart env (str (at "m") "/data")
                                        [["data" "big" nil (byte-array (inc limit))] file]))))
           (is (= 415 (first (call env :post (str (at "m") "/data") {}))))))
       (is (= 204 (first (call env :post (str "/external-task/" (get task "id") "/complete")
                               {:workerId "w" :variables {"out" (file-var "out.pdf" "application/pdf")}}))))
       (let [[body h] (download env (str "/process-instance/" pi "/variables/out/data"))]
         (is (same? content body))
         (is (= "application/pdf" (h "content-type"))))))))

(deftest native-api
  (run-kinds
   (fn [env]
     (let [pi (get (second (start env {})) "id")
           command (fn [file]
                     (send! (:port env) :post "/api/commands"
                            (.getBytes (json/write-json-str
                                        {:command "variables/set" :run-id pi :variables {"f" file}})
                                       "UTF-8")
                            "application/json"))
           file {:type "file" :filename "n.txt" :mime "text/plain" :value content64}
           [st b] (command file)]
       (is (= 200 st) (pr-str b))
       (is (= 400 (first (command (assoc (dissoc file :value) :ref (str (random-uuid)))))))
       (let [{:keys [file_id]} (jdbc/execute-one! (:admin env) ["SELECT file_id FROM wf.files WHERE name = 'n.txt'"]
                                                  {:builder-fn rs/as-unqualified-lower-maps})
             [st body h] (send! (:port env) :get (str "/api/files/" file_id) nil nil)]
         (is (= 200 st))
         (is (same? content body))
         (is (= "nosniff" (h "x-content-type-options")))
         (is (str/starts-with? (h "content-disposition") "attachment")))))))
