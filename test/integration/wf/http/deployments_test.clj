;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.deployments-test
  "Deployment endpoints through the Jetty adapter with real multipart uploads, on H2 and, with
   Docker, PostgreSQL."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.id :as id]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayOutputStream)
           (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)))

(def ^:private client (HttpClient/newHttpClient))

(defn- model
  ^bytes [path]
  (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models" path))))

(defn- process
  ^bytes [key]
  (.getBytes (str/replace (slurp (io/file "test/models/engine/parallel.bpmn"))
                          #"(<(?:\w+:)?process\s[^>]*?id=\")[^\"]+" (str "$1" key))
             "UTF-8"))

(def ^:private graph
  (.getBytes
   "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" xmlns:camunda=\"http://camunda.org/schema/1.0/dmn\" id=\"graph\" name=\"Graph\" namespace=\"urn:g\">
  <decision id=\"a\" name=\"A\" camunda:historyTimeToLive=\"P30D\"><variable name=\"a\"/><literalExpression><text>1</text></literalExpression></decision>
  <decision id=\"b\" name=\"B\"><variable name=\"b\"/><literalExpression><text>2</text></literalExpression></decision>
</definitions>" "UTF-8"))

(defn- multipart
  "fields [[name value]], files [[field filename bytes]] => [content-type bytes]"
  [fields files]
  (let [b "----wfboundary7MA4YWxkTrZu0gW"
        out (ByteArrayOutputStream.)
        w (fn [^String s] (.write out (.getBytes s StandardCharsets/UTF_8)))]
    (doseq [[k v] fields]
      (w (str "--" b "\r\nContent-Disposition: form-data; name=\"" k "\"\r\n\r\n" v "\r\n")))
    (doseq [[k fname bs] files]
      (w (str "--" b "\r\nContent-Disposition: form-data; name=\"" k "\"; filename=\"" fname
              "\"\r\nContent-Type: application/octet-stream\r\n\r\n"))
      (.write out ^bytes bs)
      (w "\r\n"))
    (w (str "--" b "--\r\n"))
    [(str "multipart/form-data; boundary=" b) (.toByteArray out)]))

(defn- call
  "[status headers body] with the body parsed when JSON."
  [{:keys [port]} method path & {:keys [query form bytes?]}]
  (let [uri (URI. (str "http://127.0.0.1:" port path
                       (when query (str "?" (str/join "&" (map (fn [[k v]] (str k "=" (java.net.URLEncoder/encode (str v) "UTF-8"))) query))))))
        [ct body] (when form (multipart (:fields form) (:files form)))
        req (-> (HttpRequest/newBuilder uri)
                (.method (str/upper-case (name method))
                         (if body (HttpRequest$BodyPublishers/ofByteArray body) (HttpRequest$BodyPublishers/noBody)))
                (cond-> ct (.header "Content-Type" ct))
                .build)
        resp (.send ^HttpClient client req (if bytes? (HttpResponse$BodyHandlers/ofByteArray) (HttpResponse$BodyHandlers/ofString)))
        hs (into {} (map (fn [[k v]] [k (first v)])) (.map (.headers resp)))
        b (.body resp)]
    [(.statusCode resp) hs
     (cond bytes? b
           (and (string? b) (str/includes? (get hs "content-type" "") "json")) (json/read-json b)
           :else b)]))

(defn- create
  [env fields files & [prefix]]
  (call env :post (str (or prefix "/engine-rest") "/deployment/create")
        :form {:fields fields :files files}))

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
                                    :load-model (deploy/model-loader kind)})
              svc (deploy/service {:ds ds :kind kind :command command})
              stop-http (adapter/start (routes/handler {:compat? true :deploy svc})
                                       {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})]
          (try
            (f {:port (:port (meta stop-http)) :svc svc :command command :admin admin})
            (finally (stop-http) (.close ^java.io.Closeable ds)))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-server kind f))))

(defn- count-rows
  [{:keys [admin]} t]
  (:n (first (jdbc/execute! admin [(str "SELECT COUNT(*) AS n FROM wf." t)] {:builder-fn rs/as-unqualified-lower-maps}))))

(deftest create-and-read
  (run-kinds
   (fn [env]
     (doseq [[prefix v] [["/engine-rest" 1] ["/engine-rest/engine/default" 2]]]
       (testing prefix
         (let [[st _ b] (create env [["deployment-name" (str "inv" prefix)] ["deployment-source" "api"]]
                                [["a" "alpha.bpmn" (process "alpha")]
                                 ["b" "graph.dmn" graph]
                                 ["c" "readme.txt" (.getBytes "hello")]]
                                prefix)
               id (get b "id")
               pd (get-in b ["deployedProcessDefinitions"])
               [pk p] (first pd)]
           (is (= 200 st))
           (is (re-matches #"[0-9a-f-]{36}" id))
           (is (= {"name" (str "inv" prefix) "source" "api" "tenantId" nil "deployedCaseDefinitions" nil}
                  (select-keys b ["name" "source" "tenantId" "deployedCaseDefinitions"])))
           (is (re-matches #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}\+0000" (get b "deploymentTime")))
           (is (= [{"method" "GET" "rel" "self"
                    "href" (str "http://127.0.0.1:" (:port env) prefix "/deployment/" id)}]
                  (get b "links")))
           (testing "process definition"
             (is (= 1 (count pd)))
             (is (re-matches #"alpha:\d+:[0-9a-f-]{36}" pk))
             (is (= pk (get p "id")))
             (is (= {"key" "alpha" "version" v "resource" "alpha.bpmn" "deploymentId" id
                     "suspended" false "tenantId" nil "versionTag" nil "description" nil "diagram" nil
                     "startableInTasklist" true "category" "urn:test"}
                    (dissoc p "id" "name" "historyTimeToLive"))))
           (testing "decisions and their requirements graph"
             (let [ds (get b "deployedDecisionDefinitions")
                   drds (get b "deployedDecisionRequirementsDefinitions")
                   [drd-id drd] (first drds)]
               (is (= #{"a" "b"} (set (map #(get % "key") (vals ds)))))
               (is (= 1 (count drds)))
               (is (= {"key" "graph" "version" v "resource" "graph.dmn" "deploymentId" id "tenantId" nil
                       "category" "urn:g" "name" "Graph"}
                      (dissoc drd "id")))
               (is (= #{drd-id} (set (map #(get % "decisionRequirementsDefinitionId") (vals ds)))))
               (is (= #{"graph"} (set (map #(get % "decisionRequirementsDefinitionKey") (vals ds)))))
               (is (= #{30 nil} (set (map #(get % "historyTimeToLive") (vals ds)))))))
           (testing "get"
             (let [[st hs g] (call env :get (str prefix "/deployment/" id))]
               (is (= 200 st))
               (is (= "application/json" (get hs "content-type")))
               (is (= {"links" [] "id" id "name" (str "inv" prefix) "source" "api" "tenantId" nil
                       "deploymentTime" (get b "deploymentTime")}
                      g))))
           (testing "resources"
             (let [[st _ rs] (call env :get (str prefix "/deployment/" id "/resources"))
                   by (into {} (map (juxt #(get % "name") identity)) rs)]
               (is (= 200 st))
               (is (= ["alpha.bpmn" "graph.dmn" "readme.txt"] (map #(get % "name") rs)))
               (is (every? #(= id (get % "deploymentId")) rs))
               (let [rid (get-in by ["readme.txt" "id"])
                     [s1 _ one] (call env :get (str prefix "/deployment/" id "/resources/" rid))
                     [s2 hs data] (call env :get (str prefix "/deployment/" id "/resources/" rid "/data") :bytes? true)]
                 (is (= [200 {"id" rid "name" "readme.txt" "deploymentId" id}] [s1 one]))
                 (is (= 200 s2))
                 (is (= "hello" (String. ^bytes data)))
                 (is (= "text/plain" (get hs "content-type")))
                 (is (= "attachment; filename=\"readme.txt\"; filename*=UTF-8''readme.txt"
                        (get hs "content-disposition"))))
               (let [rid (get-in by ["alpha.bpmn" "id"])
                     [_ hs data] (call env :get (str prefix "/deployment/" id "/resources/" rid "/data") :bytes? true)]
                 (is (= "application/xml" (get hs "content-type")))
                 (is (= (vec (process "alpha")) (vec data)) "byte for byte"))))))))))

(deftest create-errors
  (run-kinds
   (fn [env]
     (testing "invalid models are rejected with Camunda's parse error and nothing is stored"
       (let [[st _ b] (create env [["deployment-name" "bad"]]
                              [["a" "ok.bpmn" (process "ok")]
                               ["b" "bad.bpmn" (model "invalid/dangling-flows.bpmn")]])]
         (is (= 400 st))
         (is (= "ParseException" (get b "type")))
         (is (= 0 (get b "code")))
         (is (str/starts-with? (get b "message") "ENGINE-09005 Could not parse BPMN process. Errors: \n* "))
         (is (str/includes? (get b "message") "| resource bad.bpmn |"))
         (is (= ["bad.bpmn"] (keys (get b "details"))))
         (let [e (first (get-in b ["details" "bad.bpmn" "errors"]))]
           (is (= #{"message" "line" "column" "mainElementId" "\u0435lementIds"} (set (keys e))))
           (is (string? (get e "message")))
           (is (integer? (get e "line"))))
         (is (= [0 0 0] (map #(count-rows env %) ["deployments" "definitions" "files"])))))
     (testing "not XML"
       (let [[st _ b] (create env [] [["a" "x.bpmn" (.getBytes "not xml")]])]
         (is (= [500 "ProcessEngineException" 0] [st (get b "type") (get b "code")]))
         (is (str/starts-with? (get b "message") "ENGINE-09003 Could not parse 'x.bpmn'. "))))
     (testing "no resources"
       (is (= [400 {"type" "InvalidRequestException"
                    "message" "No deployment resources contained in the form upload." "code" nil}]
              (let [[st _ b] (create env [["deployment-name" "x"]] [])] [st b]))))
     (testing "tenants are refused"
       (let [[st _ b] (create env [["tenant-id" "acme"]] [["a" "a.bpmn" (process "a")]])]
         (is (= [400 "InvalidRequestException"] [st (get b "type")]))))
     (testing "bad activation time"
       (let [[st _ b] (create env [["deployment-activation-time" "junk"]] [["a" "a.bpmn" (process "a")]])]
         (is (= [400 "InvalidRequestException"] [st (get b "type")]))))
     (testing "activation time suspends the definitions"
       (let [[st _ b] (create env [["deployment-activation-time" "2999-01-01T00:00:00.000+0000"]]
                              [["a" "a.bpmn" (process "later")]])]
         (is (= 200 st))
         (is (= [true] (map #(get % "suspended") (vals (get b "deployedProcessDefinitions")))))))
     (testing "a GET on /create is not an unknown deployment"
       (is (= 405 (first (call env :get "/engine-rest/deployment/create"))))))))

(deftest duplicate-filtering
  (run-kinds
   (fn [env]
     (let [files [["a" "a.bpmn" (process "alpha")]]
           first-id (get (nth (create env [["deployment-name" "n"] ["enable-duplicate-filtering" "true"]] files) 2) "id")
           [st _ again] (create env [["deployment-name" "n"] ["enable-duplicate-filtering" "TRUE"]] files)]
       (is (= 200 st))
       (is (= first-id (get again "id")))
       (is (nil? (get again "deployedProcessDefinitions")))
       (is (nil? (get again "deployedDecisionDefinitions")))
       (let [[_ _ co] (create env [["deployment-name" "n"] ["deploy-changed-only" "true"]]
                              (conj files ["b" "b.bpmn" (process "beta")]))]
         (is (not= first-id (get co "id")))
         (is (= ["beta"] (map #(get % "key") (vals (get co "deployedProcessDefinitions"))))))
       (is (= 2 (count-rows env "deployments")))
       (is (not= first-id (get (nth (create env [["deployment-name" "n"] ["enable-duplicate-filtering" "maybe"]] files) 2) "id"))
           "a flag that is not true is false")))))

(deftest listing
  (run-kinds
   (fn [env]
     (let [mk (fn [n src] (get (nth (create env [["deployment-name" n] ["deployment-source" src]]
                                            [["a" "a.bpmn" (process n)]]) 2) "id"))
           ids (vec (for [[n s] [["aa" "x"] ["bb" "y"] ["cc" nil]]]
                      (do (Thread/sleep 5) (if s (mk n s)
                                               (get (nth (create env [["deployment-name" n]] [["a" "a.bpmn" (process n)]]) 2) "id")))))
           names (fn [q] (let [[st _ b] (call env :get "/engine-rest/deployment" :query q)] [st (mapv #(get % "name") b)]))
           cnt (fn [q] (get (nth (call env :get "/engine-rest/deployment/count" :query q) 2) "count"))]
       (is (= [200 ["aa" "bb" "cc"]] (names {})))
       (is (= 3 (cnt {})))
       (is (= [200 ["bb"]] (names {"name" "bb"})))
       (is (= [200 ["aa"]] (names {"nameLike" "%a%" "sortBy" "name" "sortOrder" "asc"})))
       (is (= [200 ["cc" "bb" "aa"]] (names {"sortBy" "name" "sortOrder" "desc"})))
       (is (= [200 ["bb"]] (names {"sortBy" "name" "sortOrder" "asc" "firstResult" 1 "maxResults" 1})))
       (is (= [200 ["aa"]] (names {"source" "x"})))
       (is (= [200 ["cc"]] (names {"withoutSource" "true"})))
       (is (= 1 (cnt {"withoutSource" "true"})))
       (is (= 0 (cnt {"source" "x" "name" "bb"})) "filters conjoin")
       (is (= [200 ["bb"]] (names {"id" (nth ids 1)})))
       (is (= [200 []] (names {"tenantIdIn" "acme"})))
       (is (= [200 ["aa" "bb" "cc"]] (names {"unknownParameter" "ignored"})))
       (testing "bad queries"
         (doseq [q [{"sortBy" "foo" "sortOrder" "asc"} {"sortBy" "name"} {"firstResult" "x"} {"before" "junk"}]]
           (let [[st _ b] (call env :get "/engine-rest/deployment" :query q)]
             (is (= [400 "InvalidRequestException" nil] [st (get b "type") (get b "code")]) (pr-str q)))))))))

(deftest not-found
  (run-kinds
   (fn [env]
     (let [id (get (nth (create env [] [["a" "a.bpmn" (process "alpha")]]) 2) "id")
           err (fn [r] [(first r) (get (nth r 2) "type") (get (nth r 2) "message") (get (nth r 2) "code")])]
       (is (= [404 "InvalidRequestException" "Deployment with id 'nope' does not exist" nil]
              (err (call env :get "/engine-rest/deployment/nope"))))
       (is (= [404 "InvalidRequestException" "Deployment resources for deployment id 'nope' do not exist." nil]
              (err (call env :get "/engine-rest/deployment/nope/resources"))))
       (is (= [404 "InvalidRequestException"
               (str "Deployment resource with resource id 'nope' for deployment id '" id "' does not exist.") nil]
              (err (call env :get (str "/engine-rest/deployment/" id "/resources/nope")))))
       (is (= 404 (first (call env :get (str "/engine-rest/deployment/" id "/resources/nope/data")))))
       (is (= [404 "InvalidRequestException" "Deployment with id 'nope' do not exist" nil]
              (err (call env :delete "/engine-rest/deployment/nope"))))))))

(deftest delete
  (run-kinds
   (fn [{:keys [command] :as env}]
     (let [mk (fn [k] (let [b (nth (create env [["deployment-name" k]] [["a" "a.bpmn" (process k)]]) 2)]
                        [(get b "id") (first (keys (get b "deployedProcessDefinitions")))]))
           [id1 _] (mk "one")]
       (testing "plain delete"
         (let [[st _ b] (call env :delete (str "/engine-rest/deployment/" id1))]
           (is (= [204 true] [st (or (nil? b) (= "" b))]))
           (is (= 404 (first (call env :get (str "/engine-rest/deployment/" id1)))))
           (is (= 404 (first (call env :delete (str "/engine-rest/deployment/" id1)))))
           (is (= 0 (get (nth (call env :get "/engine-rest/deployment/count") 2) "count")))))
       (testing "running instances"
         (let [[id def-text] (mk "two")
               def-id (id/parse-definition def-text)
               _run (cmd/execute! command nil {:type :run/start :definition-id (:id def-id)})
               [st _ b] (call env :delete (str "/engine-rest/deployment/" id))]
           (is (= [500 "ProcessEngineException" 0] [st (get b "type") (get b "code")]))
           (is (= (str "ENGINE-03076 Deletion of process definition without cascading failed. Process definition with id: "
                       def-text " can't be deleted, because there are 1 dependent process instances.")
                  (get b "message")))
           (is (= 200 (first (call env :get (str "/engine-rest/deployment/" id)))))
           (testing "cascade"
             (is (= 204 (first (call env :delete (str "/engine-rest/deployment/" id) :query {"cascade" "true"}))))
             (is (= 404 (first (call env :get (str "/engine-rest/deployment/" id)))))
             (is (= 0 (count-rows env "runs"))))))))))
