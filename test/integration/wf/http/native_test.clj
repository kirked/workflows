;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.native-test
  "The native API beside the compatible one, and the phase 3 exit scenario over both, on H2 and,
   with Docker, PostgreSQL under the service role."
  (:require [charred.api :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.codec :as codec]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^:private client (HttpClient/newHttpClient))

(defn- send!
  [{:keys [port]} method path headers body]
  (let [b (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
              (.method (str/upper-case (name method))
                       (if body
                         (HttpRequest$BodyPublishers/ofString body)
                         (HttpRequest$BodyPublishers/noBody))))
        _ (doseq [[k v] headers] (.header b k v))
        resp (.send ^HttpClient client (.build b) (HttpResponse$BodyHandlers/ofString))
        text (.body resp)
        ct (.orElse (.firstValue (.headers resp) "content-type") "")]
    [(.statusCode resp)
     (cond (str/blank? text) nil
           (str/starts-with? ct "application/json") (json/read-json text)
           (str/starts-with? ct "application/edn") (edn/read-string text)
           :else text)]))

(defn- api
  "Native API, JSON."
  ([env method path] (send! env method (str "/api" path) {} nil))
  ([env method path body]
   (send! env method (str "/api" path) {"Content-Type" "application/json"} (json/write-json-str body))))

(defn- rest!
  "Compatible API."
  ([env method path] (send! env method (str "/engine-rest" path) {} nil))
  ([env method path body]
   (send! env method (str "/engine-rest" path) {"Content-Type" "application/json"} (json/write-json-str body))))

(defn- ok
  [[status body]]
  (is (#{200 204} status) (pr-str body))
  body)

(defn- command
  [env c]
  (ok (api env :post "/commands" c)))

(defn- deploy!
  [env name & models]
  (let [b "xxBOUNDARYxx"
        part (fn [n content]
               (str "--" b "\r\nContent-Disposition: form-data; name=\"" n "\"; filename=\"" n "\"\r\n"
                    "Content-Type: application/octet-stream\r\n\r\n" content "\r\n"))
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" name "\r\n"
                  (apply str (for [m models]
                               (part (str m ".bpmn") (slurp (io/file "test/models/engine" (str m ".bpmn"))))))
                  "--" b "--\r\n")]
    (ok (send! env :post "/api/deployments"
               {"Content-Type" (str "multipart/form-data; boundary=" b)} body))))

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
            (f {:port (:port (meta stop-http)) :kind kind :ds ds :admin admin})
            (finally (stop-http) (.close ^java.io.Closeable ds)))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-server kind f))))

;;; Both APIs

(defn- compat-view
  [env id]
  (let [[st i] (rest! env :get (str "/process-instance/" id))]
    (when (= 200 st)
      {:business-key (get i "businessKey")
       :definition (re-find #"[^:]+$" (get i "definitionId"))
       :suspended (get i "suspended")
       :variables (update-vals (ok (rest! env :get (str "/process-instance/" id "/variables")))
                               #(get % "value"))
       :steps (->> (ok (rest! env :get (str "/process-instance/" id "/activity-instances")))
                   (tree-seq #(seq (get % "childActivityInstances")) #(get % "childActivityInstances"))
                   rest
                   (map #(get % "activityId"))
                   frequencies)})))

(defn- native-view
  [env id]
  (let [[st r] (api env :get (str "/runs/" id))]
    (when (and (= 200 st) (get r "open"))
      (let [items #(get (ok (api env :get %)) "items")]
        {:business-key (get r "business-key")
         :definition (get r "definition-id")
         :suspended (get r "suspended")
         :variables (into {} (map (juxt #(get % "name") #(get % "value")))
                          (items (str "/variables?open=true&run-id=" id)))
         ;; an execution query shows active and suspended steps alike
         :steps (frequencies (map #(get % "process-step-id") (get r "steps")))}))))

(defn- same!
  "Both APIs show the run alike; returns the view."
  [env id]
  (let [c (compat-view env id)]
    (is (some? c) id)
    (is (= c (native-view env id)))
    c))

(defn- at
  [view]
  (set (keys (:steps view))))

;;; Checks over the database

(defn- q
  [env sql & ps]
  (jdbc/execute! (:admin env) (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- norm
  [x]
  (cond (instance? java.sql.Timestamp x) (str (.toInstant ^java.sql.Timestamp x))
        (instance? java.time.OffsetDateTime x) (str (.toInstant ^java.time.OffsetDateTime x))
        (instance? org.postgresql.util.PGobject x) (json/read-json (.getValue ^org.postgresql.util.PGobject x))
        (bytes? x) (vec x)
        (instance? java.sql.Clob x) (slurp (.getCharacterStream ^java.sql.Clob x))
        :else x))

(def ^:private derived
  ["deployments" "definitions" "runs" "steps" "variables" "tasks" "participants" "incidents"
   "decisions" "jobs" "subscriptions"])

(defn- dump
  [env]
  (into {} (for [t derived]
             [t (->> (q env (str "SELECT * FROM wf." t))
                     (map #(into (sorted-map) (update-vals % norm)))
                     (sort-by pr-str)
                     vec)])))

(defn- streams
  [{:keys [kind] :as env}]
  (let [store (events/store kind)]
    (for [{:keys [period stream_id]} (q env "SELECT DISTINCT period, stream_id FROM wf.events")]
      (events/stream-events store (:admin env) (.toLocalDate ^java.sql.Date period) stream_id))))

(deftest phase-3-exit-over-both-apis
  (run-kinds
   (fn [env]
     (let [dep (deploy! env "exit" "msg-catch" "sig-catch" "msg-start" "sig-start")
           doomed (deploy! env "doomed" "parallel")
           defs (into {} (map (juxt #(get % "model-key") #(get % "definition-id"))) (get dep "definitions"))
           secret (fn [n] (str "s3cr3t-" n))
           vars (fn [n] {"payload" (secret n) "n" 5})
           start-c (fn [key n] (get (ok (rest! env :post (str "/process-definition/key/" key "/start")
                                               {"businessKey" (str "c" n)
                                                "variables" (update-vals (vars n) (fn [v] {"value" v}))}))
                                    "id"))
           start-n (fn [key n] (get-in (command env {"command" "run/start" "definition" {"key" key}
                                                     "business-key" (str "n" n) "variables" (vars n)})
                                       ["run" "run-id"]))
           m1 (start-c "msg-catch" 1)
           m2 (start-n "msg-catch" 2)
           s1 (start-c "sig-catch" 3)
           s2 (start-n "sig-catch" 4)
           p1 (start-c "par" 5)]
       (testing "start and inspect"
         (doseq [[id at-step] [[m1 "wait"] [m2 "wait"] [s1 "wait"] [s2 "wait"]]]
           (is (= #{at-step} (at (same! env id))))
           (is (= "active" (get (ok (api env :get (str "/runs/" id))) "status"))))
         (is (= 2 (reduce + (vals (:steps (same! env p1)))))))
       (testing "variables and suspension from either side"
         (ok (rest! env :put (str "/process-instance/" m1 "/variables/extra") {"value" (secret "extra")}))
         (command env {"command" "variables/set" "run-id" m2 "variables" {"extra" (secret "extra2")}})
         (command env {"command" "variables/set" "run-id" m2 "variables" {"n" 6} "remove" ["payload"]})
         (is (= {"extra" (secret "extra2") "n" 6} (:variables (same! env m2))))
         (same! env m1)
         (ok (rest! env :put (str "/process-instance/" m1 "/suspended") {"suspended" true}))
         (is (true? (:suspended (same! env m1))))
         (command env {"command" "run/activate" "run-id" m1})
         (command env {"command" "run/suspend" "run-id" m2})
         (is (true? (:suspended (same! env m2))))
         (ok (rest! env :put (str "/process-instance/" m2 "/suspended") {"suspended" false})))
       (testing "correlate"
         (ok (rest! env :post "/message" {"messageName" "wfx-msg" "businessKey" "c1"
                                          "processVariables" {"got" {"value" (secret "msg")}}}))
         (is (= m2 (get-in (command env {"command" "message/correlate" "name" "wfx-msg"
                                         "business-key" "n2" "variables" {"got" (secret "msg2")}})
                           ["results" 0 "run-id"])))
         (is (= #{"after"} (at (same! env m1))))
         (is (= #{"after"} (at (same! env m2))))
         (is (= [409 "message/mismatch"]
                (let [[st b] (api env :post "/commands" {"command" "message/correlate" "name" "wfx-msg"})]
                  [st (get b "error")])))
         (ok (rest! env :post "/message" {"messageName" "wfx-start" "businessKey" "cs"}))
         (let [r (command env {"command" "message/correlate" "name" "wfx-start" "business-key" "ns"})]
           (is (= #{"work"} (at (same! env (get-in r ["results" 0 "run-id"])))))))
       (testing "signal"
         (let [step (get-in (ok (api env :get (str "/runs/" s1))) ["steps" 0 "step-id"])]
           (ok (rest! env :post "/signal" {"name" "wfx-sig" "executionId" step
                                           "variables" {"by" {"value" (secret "sig")}}})))
         (is (= #{"after"} (at (same! env s1))))
         (is (= #{"wait"} (at (same! env s2))))
         (is (= [s2] (map #(get % "run-id")
                          (get (command env {"command" "signal/deliver" "name" "wfx-sig"}) "results"))))
         (is (= #{"after"} (at (same! env s2))))
         (ok (rest! env :post "/signal" {"name" "wfx-sig-start"}))
         (is (= 1 (count (get (command env {"command" "signal/deliver" "name" "wfx-sig-start"}) "results")))))
       (testing "delete"
         (is (= 204 (first (rest! env :delete (str "/process-instance/" m1)))))
         (is (= "canceled" (get-in (command env {"command" "run/cancel" "run-id" m2}) ["run" "status"])))
         (doseq [id [m1 m2]]
           (is (nil? (compat-view env id)))
           (let [r (ok (api env :get (str "/runs/" id)))]
             (is (= [false "terminated-externally" []] (map r ["open" "status" "steps"])))))
         (is (= [409 "run/ended"]
                (let [[st b] (api env :post "/commands" {"command" "run/cancel" "run-id" m2})]
                  [st (get b "error")])))
         (is (= [409 "deployment/has-instances"]
                (let [[st b] (api env :post "/commands" {"command" "deployment/delete"
                                                         "deployment-id" (get-in doomed ["deployment" "deployment-id"])})]
                  [st (get b "error")])))
         (command env {"command" "deployment/delete" "cascade?" true
                       "deployment-id" (get-in doomed ["deployment" "deployment-id"])})
         (is (= 404 (first (api env :get (str "/runs/" p1)))))
         (is (= 404 (first (api env :get (str "/runs/" p1 "/events")))))
         (is (= 404 (first (rest! env :get (str "/process-instance/" p1))))))
       (testing "lists agree"
         (let [ids (fn [r k] (set (map #(get % k) r)))]
           (is (= (ids (ok (rest! env :get "/process-instance")) "id")
                  (ids (get (ok (api env :get "/runs?open=true&limit=100")) "items") "run-id")))
           (is (= (ids (ok (rest! env :get "/deployment")) "id")
                  (ids (get (ok (api env :get "/deployments")) "items") "deployment-id")))
           (is (= (set (vals defs))
                  (ids (get (ok (api env :get "/definitions")) "items") "definition-id")))))
       (testing "every stream is gapless and its chain valid"
         (doseq [es (streams env)]
           (is (= (range 1 (inc (count es))) (map :seq es)))
           (is (:ok (chain/verify-stream es)))))
       (testing "variable values appear only in their own :variable/set"
         (let [es (apply concat (streams env))]
           (is (empty? (keep codec/check-no-embedded-values es)))
           (is (= #{:variable/set}
                  (set (map :type (filter #(str/includes? (str (:data-json %)) "s3cr3t-") es)))))))
       (testing "rebuild gives the same rows"
         (let [before (dump env)]
           (is (pos? (:events (proj/rebuild! (:ds env) {}))))
           (let [after (dump env)]
             (doseq [t derived]
               (is (= (get before t) (get after t)) t)))))))))

(deftest formats-reads-and-errors
  (run-kinds
   (fn [env]
     (let [dep (deploy! env "f" "msg-catch" "sig-catch")
           edn! (fn [method path & [body]]
                  (send! env method (str "/api" path)
                         (cond-> {"Accept" "application/edn"} body (assoc "Content-Type" "application/edn"))
                         body))
           [st started] (edn! :post "/commands"
                              (str "{:command :run/start :definition {:key \"msg-catch\" :version 1}"
                                   " :business-key \"A-17\""
                                   " :variables {\"amount\" 120.50M \"order\" {:type :json :value {:lines 3}}"
                                   "             \"when\" #inst \"2026-01-02T03:04:05.678Z\""
                                   "             \"raw\" {:type :bytes :value \"aGk=\"}}}"))
           run (get-in started [:run :run-id])]
       (testing "EDN"
         (is (= 200 st) (pr-str started))
         (is (uuid? run))
         (is (uuid? (:op-id started)))
         (is (= :active (get-in started [:run :status])))
         (let [[_ r] (edn! :get (str "/runs/" run))]
           (is (= "A-17" (:business-key r)))
           (is (inst? (:started-at r)))
           (is (= [nil] (map :parent-id (:scopes r))))
           (is (= [[] [] []] (map r [:tasks :jobs :incidents])))))
       (testing "JSON has the same keys and values"
         (let [vs (fn [items k] (into {} (map (juxt #(get % (k :name)) #(select-keys % [(k :type) (k :value)]))) items))
               items (get (ok (api env :get (str "/variables?run-id=" run))) "items")]
           (is (= {"amount" {"type" "double" "value" 120.5}
                   "order" {"type" "json" "value" {"lines" 3}}
                   "when" {"type" "date" "value" "2026-01-02T03:04:05.678Z"}
                   "raw" {"type" "bytes" "value" "aGk="}}
                  (vs items name)))
           (is (= (set (map name (keys (first (:items (second (edn! :get (str "/variables?run-id=" run))))))))
                  (set (keys (first items)))))))
       (testing "events, paged"
         (let [[_ {:keys [items]}] (edn! :get (str "/runs/" run "/events"))
               a (ok (api env :get (str "/runs/" run "/events?limit=2")))
               b (ok (api env :get (str "/runs/" run "/events?limit=1000&after=" (get a "next"))))]
           (is (= :run/started (:type (first items))))
           (is (= (range 1 (inc (count items))) (map :seq items)))
           (is (= (map :seq items) (map #(get % "seq") (concat (get a "items") (get b "items")))))
           (is (nil? (get b "next")))))
       (testing "events of the history stream"
         (let [h (ok (api env :get (str "/runs/" run "/events?stream=history")))]
           (is (= "history" (get h "stream")))
           (is (empty? (get h "items")) "a native run has no imported history")
           (is (nil? (get (ok (api env :get (str "/runs/" run "/events?stream=run"))) "stream")))
           (is (= 400 (first (api env :get (str "/runs/" run "/events?stream=other")))))))
       (testing "cursor paging"
         (let [a (ok (api env :get "/definitions?limit=1"))
               b (ok (api env :get (str "/definitions?limit=1&after=" (get a "next"))))]
           (is (= #{"msg-catch" "sig-catch"}
                  (set (map #(get-in % ["items" 0 "model-key"]) [a b]))))
           (is (nil? (get b "next")))))
       (testing "deployments and files"
         (let [id (get-in dep ["deployment" "deployment-id"])
               d (ok (api env :get (str "/deployments/" id)))
               f (first (get d "resources"))]
           (is (= "f" (get d "name")))
           (is (= (slurp "test/models/engine/msg-catch.bpmn")
                  (ok (api env :get (str "/files/" (get f "file-id"))))))
           (is (= 404 (first (api env :get (str "/files/" (random-uuid))))))))
       (testing "every resource lists"
         (doseq [r ["deployments" "definitions" "runs" "steps" "variables" "tasks" "incidents" "notes"
                    "decisions" "jobs"]]
           (is (= 200 (first (api env :get (str "/" r)))) r)))
       (testing "errors"
         (let [err (fn [[st b]] [st (get b "error")])]
           (is (= [404 "resource/not-found"] (err (api env :get "/nothing"))))
           (is (= [404 "resource/not-found"] (err (api env :get "/runs/nope"))))
           (is (= [400 "query/invalid"] (err (api env :get "/runs?colour=red"))))
           (is (= [400 "query/invalid"] (err (api env :get "/runs?after=xx"))))
           (is (= [400 "command/unknown"] (err (api env :post "/commands" {"command" "run/explode"}))))
           (is (= [400 "command/invalid"] (err (api env :post "/commands" {"command" "run/cancel"}))))
           (is (= [404 "run/not-found"]
                  (err (api env :post "/commands" {"command" "run/cancel" "run-id" (str (random-uuid))}))))
           (is (= [415 "request/unsupported-media-type"]
                  (err (send! env :post "/api/commands" {"Content-Type" "text/plain"} "x"))))
           (is (= 406 (first (send! env :get "/api/runs" {"Accept" "text/html"} nil))))
           (testing "EDN is read as data only"
             (is (= :request/malformed
                    (:error (second (edn! :post "/commands" "#=(java.lang.System/exit 1)"))))))))
       (testing "schema"
         (let [doc (ok (api env :get "/schema"))]
           (is (= "3.0.3" (get doc "openapi")))
           (is (every? (get doc "paths") ["/api/commands" "/api/runs" "/api/runs/{id}/events" "/api/files/{id}"]))
           (is (str/includes? (pr-str doc) "deployment/delete"))
           (is (not (str/includes? (pr-str doc) "#/definitions/"))))
         (is (map? (second (edn! :get "/schema")))))))))
