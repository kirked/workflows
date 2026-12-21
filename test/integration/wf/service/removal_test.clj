;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.removal-test
  "History deletion in :erase and :purge mode (DESIGN 6.7) on H2 and, with Docker, PostgreSQL:
   the `clean` process, seals that stay valid, rebuild, and a search of every table for the values."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.audit.tombstone :as tomb]
            [wf.audit.verify :as verify]
            [wf.authz.context :as authz]
            [wf.http.routes :as routes]
            [wf.id :as id]
            [wf.projection :as proj]
            [wf.service.cleanup :as cleanup]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.history :as history]
            [wf.service.removal :as removal]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util Base64)))

(defn- model
  [id body]
  (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"d-" id "\" targetNamespace=\"n\">"
       "<process id=\"" id "\" isExecutable=\"true\" camunda:historyTimeToLive=\"1\">" body
       "</process></definitions>"))

(def ^:private user-task
  (model "ut" (str "<startEvent id=\"s\"/><sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"t\"/>"
                   "<userTask id=\"t\"/><sequenceFlow id=\"f2\" sourceRef=\"t\" targetRef=\"e\"/><endEvent id=\"e\"/>")))

(def ^:private waiting
  (model "waiting" "<startEvent id=\"s\"/><sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/><receiveTask id=\"w\"/>"))

(def ^:private dmn
  (str "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/dmn\" id=\"g\" name=\"G\" namespace=\"urn:g\">"
       "<decision id=\"dec\" name=\"Dec\" camunda:historyTimeToLive=\"1\">"
       "<decisionTable><input id=\"i\"><inputExpression typeRef=\"string\"><text>s</text></inputExpression></input>"
       "<output id=\"o\" name=\"o\" typeRef=\"string\"/>"
       "<rule id=\"r1\"><inputEntry><text>\"nothing\"</text></inputEntry><outputEntry><text>\"y\"</text></outputEntry></rule>"
       "</decisionTable></decision></definitions>"))

(defn- b64
  [s]
  (.encodeToString (Base64/getEncoder) (.getBytes ^String s StandardCharsets/UTF_8)))

(defn- hikari
  [cfg role]
  (doto (com.zaxxer.hikari.HikariDataSource.)
    (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg)) (.setPassword (:db/password cfg))
    (.setMaximumPoolSize 6) (.setConnectionInitSql (str "SET ROLE " role))))

(defn- with-env
  "Runs (f env) on a fresh database; the HTTP service is `wf_service`, `clean` is `wf_maintenance`."
  [kind mode f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (if (= :postgres kind) (hikari cfg "wf_service") (datasource/open (assoc cfg :db/pool {:max-size 8})))
                    maint (if (= :postgres kind) (hikari cfg "wf_maintenance") ds)]
          (let [clock (atom (Instant/now))
                command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)
                                      :clock #(deref clock)})
                svc (deploy/service {:ds ds :kind kind :command command :history-mode mode})]
            (f {:handler (routes/handler {:deploy svc}) :admin admin :ds ds :maint maint :kind kind
                :mode mode :clock clock :ring (keys/from-pair "k1" (keys/generate))
                :history (history/service {:ds ds :kind kind :history-mode mode})
                :removal (removal/service {:ds maint :kind kind :seals? true :retry-ms 0})}))))
      (finally (stop)))))

(defn- send!
  [{:keys [handler]} method uri & [body content-type]]
  (let [[uri query] (str/split uri #"\?" 2)
        text (cond (string? body) body body (json/write-json-str body))
        resp (handler {:request-method method :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80
                       :headers (if text {"content-type" (or content-type "application/json")} {})
                       :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
        b (:body resp)
        b (if (instance? java.io.InputStream b) (slurp b) b)]
    [(:status resp) (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b :key-fn keyword) b)]))

(defn- multipart!
  [env uri parts]
  (let [b "xxBOUNDARYxx"
        body (str (str/join (for [[n filename ctype content] parts]
                              (str "--" b "\r\nContent-Disposition: form-data; name=\"" n "\""
                                   (when filename (str "; filename=\"" filename "\""))
                                   (when ctype (str "\r\nContent-Type: " ctype))
                                   "\r\n\r\n" content "\r\n")))
                  "--" b "--\r\n")]
    (send! env :post uri body (str "multipart/form-data; boundary=" b))))

(defn- ok!
  [[status r]]
  (assert (< status 300) (pr-str [status r])) r)

(defn- deploy!
  [env files]
  (ok! (multipart! env "/engine-rest/deployment/create"
                   (for [[n content] files] [n (str n ".bpmn") nil content]))))

(defn- start!
  [env key body]
  (:id (ok! (send! env :post (str "/engine-rest/process-definition/key/" key "/start") body))))

(defn- ended-run!
  "A run of `ut` with variables, a file variable, a comment and an attachment, then completed."
  [env tag]
  (let [id (start! env "ut" {:businessKey (str tag "-bk")
                             :variables {:who {:value (str tag "-ann")}
                                         :doc {:type "File" :value (b64 (str tag "-file-content"))
                                               :valueInfo {:filename (str tag ".txt") :mimeType "text/plain"}}}})
        task (:id (first (second (send! env :get (str "/engine-rest/task?processInstanceId=" id)))))]
    (ok! (send! env :post (str "/engine-rest/task/" task "/comment/create") {:message (str tag "-comment")}))
    (ok! (multipart! env (str "/engine-rest/task/" task "/attachment/create")
                     [["attachment-name" nil nil (str tag "-attachment-name")]
                      ["content" "a.txt" "text/plain" (str tag "-attachment-bytes")]]))
    (ok! (send! env :post (str "/engine-rest/task/" task "/complete") {}))
    id))

(defn- ended-quick-run!
  "A run of `waiting` that is cancelled, with a variable."
  [env tag]
  (let [id (start! env "waiting" {:variables {:who {:value (str tag "-bob")}}})]
    (ok! (send! env :delete (str "/engine-rest/process-instance/" id)))
    id))

;;; Looking for values

(defn- tables
  [ds]
  (mapv (fn [r] (str (:table_schema r) "." (:table_name r)))
        (jdbc/execute! ds ["SELECT table_schema, table_name FROM information_schema.tables
                            WHERE LOWER(table_schema) IN ('wf', 'wf_part') AND table_type = 'BASE TABLE'"]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn- text-of
  ^String [v]
  (cond (nil? v) ""
        (bytes? v) (String. ^bytes v StandardCharsets/ISO_8859_1)
        :else (str v)))

(defn- traces
  "[table column sentinel] for every cell of every table, indexes aside, that holds a sentinel."
  [ds sentinels]
  (vec (for [t (tables ds)
             row (jdbc/execute! ds [(str "SELECT * FROM " t)] {:builder-fn rs/as-unqualified-lower-maps})
             [col v] row
             :let [s (text-of v)]
             sentinel sentinels
             :when (str/includes? s sentinel)]
         [t col sentinel])))

(defn- scalar
  [ds sql & params]
  (second (first (first (jdbc/execute! ds (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps})))))

(defn- seal!
  [{:keys [admin kind ring]}]
  (seal/seal-once! {:ds admin :kind kind :ring ring :wait-ms 2000}))

(defn- verified?
  [{:keys [admin kind ring]}]
  (let [r (verify/verify {:ds admin :kind kind :ring ring :removal-ok? (tomb/removal-ok kind admin)} {})]
    (when-not (:ok r) (println (pr-str (:findings r))))
    (:ok r)))

(defn- findings
  [{:keys [admin kind ring]}]
  (set (map :type (:findings (verify/verify {:ds admin :kind kind :ring ring
                                             :removal-ok? (tomb/removal-ok kind admin)} {})))))

(defn- api
  [env method uri]
  (send! env method (str "/engine-rest" uri)))

(defn- shape
  "What the compatible API shows, without ids."
  [env {:keys [a b d]}]
  (let [n (fn [uri] (count (second (api env :get uri))))]
    {:deleted-run (first (api env :get (str "/history/process-instance/" a)))
     :kept-run (first (api env :get (str "/history/process-instance/" b)))
     :deleted-vars (n (str "/history/variable-instance?processInstanceId=" a))
     :kept-vars (n (str "/history/variable-instance?processInstanceId=" b))
     :partly-vars (mapv :name (second (api env :get (str "/history/variable-instance?processInstanceId=" d))))
     :deleted-tasks (n (str "/history/task?processInstanceId=" a))
     :kept-tasks (n (str "/history/task?processInstanceId=" b))
     :runs (n "/history/process-instance")
     :count (second (api env :get "/history/process-instance/count"))
     :oplog-deleted (n (str "/history/user-operation?processInstanceId=" a))}))

(def ^:private deleted-values
  ["S1-ann" "S1-file-content" "S1-comment" "S1-attachment-bytes" "S1-attachment-name" "S1-bk"
   "S2-single" "S3-decided" (b64 "S1-file-content")])

(defn- scenario!
  "Creates the runs, deletes in the configured mode through the API; the ids it made."
  [env]
  (deploy! env {"ut" user-task "waiting" waiting})
  (ok! (multipart! env "/engine-rest/deployment/create" [["dec" "dec.dmn" nil dmn]]))
  (let [a (ended-run! env "S1")
        b (ended-run! env "KEEP")
        open (start! env "waiting" {:variables {:x {:value "KEEP-open"}}})
        d (ended-quick-run! env "KEEP-d")
        d2 (start! env "waiting" {:variables {:one {:value "S2-single"} :two {:value "KEEP-two"}}})
        _ (api env :delete (str "/process-instance/" d2))]
    (ok! (send! env :post "/engine-rest/decision-definition/key/dec/evaluate"
                {:variables {:s {:value "S3-decided"}}}))
    (let [decision-id (scalar (:admin env) "SELECT decision_id FROM wf.decisions WHERE run_id IS NULL")]
      (assert (= 204 (first (api env :delete (str "/history/process-instance/" a)))))
      (let [vid (:id (first (filter #(= "one" (:name %))
                                    (second (api env :get (str "/history/variable-instance?processInstanceId=" d2))))))]
        (assert (= 204 (first (api env :delete (str "/history/variable-instance/" vid))))))
      (authz/internal (history/delete-decision! (:history env) decision-id {:actor nil}))
      {:a a :b b :open open :d d2 :keep-d d})))

(deftest erase-and-purge
  (doseq [kind (test-db/kinds)
          mode [:hide :erase :purge]]
    (testing (str (name kind) " " (name mode))
      (with-env kind mode
        (fn [env]
          (let [ids (scenario! env)
                before (shape env ids)]
            (testing "the compatible API shows what it shows in :hide mode"
              (is (= {:deleted-run 404 :kept-run 200 :deleted-vars 0 :kept-vars 2 :partly-vars ["two"]
                      :deleted-tasks 0 :kept-tasks 1 :oplog-deleted 0}
                     (select-keys before [:deleted-run :kept-run :deleted-vars :kept-vars :partly-vars
                                          :deleted-tasks :kept-tasks :oplog-deleted]))))
            (testing "nothing is erased before the deletion is sealed, and the work waits"
              (is (= (= :hide mode) (zero? (removal/pending (:removal env))))))
            (if (= :hide mode)
              (do (is (seq (traces (:admin env) deleted-values)) "control: hide leaves the values in the log")
                  (seal! env)
                  (is (verified? env)))
              (do
                (let [pass (removal/run-once! (:removal env))]
                  (is (zero? (:done pass)) "not sealed yet")
                  (is (pos? (:waiting pass))))
                (seal! env)
                (is (seq (traces (:admin env) deleted-values)) "control: still there until it is carried out")
                (let [pass (removal/run-once! (:removal env))]
                  (is (pos? (:done pass)))
                  (is (zero? (:failed pass))))
                (is (zero? (removal/pending (:removal env))))
                (testing "no table holds any of the values"
                  (is (= [] (traces (:admin env) deleted-values))))
                (testing "other history is intact"
                  (is (pos? (long (scalar (:admin env) "SELECT COUNT(*) FROM wf.events WHERE data IS NOT NULL AND stream_id = ?"
                                          (parse-uuid (:b ids))))))
                  (is (seq (traces (:admin env) ["KEEP-bob" "KEEP-file-content" "KEEP-comment" "KEEP-two"
                                                 "KEEP-open"]))))
                (testing "the log, the seals and the tombstones verify"
                  (seal! env)
                  (is (verified? env)))
                (testing "events remain with their hashes after :erase, are gone after :purge"
                  (let [n (scalar (:admin env) "SELECT COUNT(*) FROM wf.events WHERE stream_id = ?" (parse-uuid (:a ids)))
                        t (tomb/for-stream {:stmts (:stmts (:store (:removal env)))} (:admin env) (parse-uuid (:a ids)))]
                    (if (= :purge mode)
                      (do (is (zero? n))
                          (is (= (parse-uuid (:a ids)) (:target-stream-id t)))
                          (is (= :purge (:mode t))))
                      (do (is (pos? n))
                          (is (nil? t))
                          (is (zero? (scalar (:admin env) "SELECT COUNT(*) FROM wf.events WHERE data IS NOT NULL AND stream_id = ? AND type <> 'history/deleted'"
                                             (parse-uuid (:a ids)))))))))
                ))
            (testing "rebuild does not bring the data back"
              (when (not= :purge mode) (is (verified? env)))
              (proj/rebuild! (:admin env) {})
              (is (= before (shape env ids)))
              (when-not (= :hide mode)
                (is (= [] (traces (:admin env) deleted-values))))
              (when (= :purge mode)
                (testing "a tombstone that is removed afterwards is noticed"
                  (jdbc/execute! (:admin env) ["DELETE FROM wf.events WHERE stream_id = ?"
                                               (id/tombstone-id (parse-uuid (:a ids)))])
                  (is (contains? (findings env) :stream-removed)))))))))))

(defn- partition-exists?
  [ds name]
  (some? (scalar ds "SELECT to_regclass(?)" name)))

(deftest whole-months-are-dropped
  (when (some #{:postgres} (test-db/kinds))
    (with-env :postgres :purge
      (fn [env]
        (let [admin (:admin env)
              month (fn [m] (Instant/parse (str "2020-" m "-15T10:00:00Z")))]
          (jdbc/execute! admin ["SELECT wf.create_partition(date '2020-01-01')"])
          (jdbc/execute! admin ["SELECT wf.create_partition(date '2020-02-01')"])
          (deploy! env {"ut" user-task})
          (reset! (:clock env) (month "01"))
          (let [j1 (ended-run! env "S1-jan")
                j2 (ended-run! env "S1-jan2")
                _ (reset! (:clock env) (month "02"))
                f1 (ended-run! env "S1-feb")
                f2 (ended-run! env "KEEP-feb")]
            (reset! (:clock env) (Instant/now))
            (is (partition-exists? admin "wf_part.events_2020_01"))
            (doseq [r [j1 j2 f1]]
              (is (= 204 (first (api env :delete (str "/history/process-instance/" r))))))
            (seal! env)
            (let [pass (removal/run-once! (:removal env))]
              (is (= {:done 3 :failed 0} (select-keys pass [:done :failed]))))
            (testing "a month whose every stream is purged is dropped, with its files"
              (is (not (partition-exists? admin "wf_part.events_2020_01")))
              (is (not (partition-exists? admin "wf_part.files_2020_01")))
              (is (= [] (traces admin ["S1-jan"]))))
            (testing "another month keeps its partition and what was not deleted"
              (is (partition-exists? admin "wf_part.events_2020_02"))
              (is (= [] (traces admin ["S1-feb"])))
              (is (seq (traces admin ["KEEP-feb"]))))
            (testing "each purged run has a tombstone and the log verifies"
              (is (= 3 (scalar admin "SELECT COUNT(*) FROM wf.events WHERE type = 'stream/purged'")))
              (seal! env)
              (is (verified? env))
              (proj/rebuild! admin {})
              (is (= 200 (first (api env :get (str "/history/process-instance/" f2)))))
              (is (= 404 (first (api env :get (str "/history/process-instance/" j1)))))
              (is (verified? env)))))))))

(deftest time-to-live-and-cascade
  (doseq [kind (test-db/kinds)
          mode [:erase :purge]]
    (testing (str (name kind) " " (name mode))
      (with-env kind mode
        (fn [env]
          (let [dep (:id (deploy! env {"ut" user-task}))
                a (ended-run! env "S1-ttl")
                clean (cleanup/service {:history (:history env)
                                        :ttl {:enforce? true :mode mode}
                                        :removal (removal/service {:ds (:maint env) :kind kind})
                                        :clock #(.plus (Instant/now) (java.time.Duration/ofDays 2))})]
            (testing "an expired run is deleted in the configured mode and carried out at once"
              (is (= {:runs 1 :decisions 0} (cleanup/clean! clean)))
              (is (= 404 (first (api env :get (str "/history/process-instance/" a)))))
              (is (zero? (removal/pending (:removal env))))
              (is (= [] (traces (:admin env) ["S1-ttl"]))))
            (let [b (ended-run! env "S1-cascade")]
              (testing "deleting a deployment with cascade does the same"
                (is (= 204 (first (api env :delete (str "/deployment/" dep "?cascade=true")))))
                (is (= 404 (first (api env :get (str "/history/process-instance/" b)))))
                (is (pos? (removal/pending (:removal env))))
                (seal! env)
                (is (pos? (:done (removal/run-once! (:removal env)))))
                (is (= [] (traces (:admin env) ["S1-cascade"])))
                (is (verified? env))))))))))
