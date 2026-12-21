;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.extras-test
  "Suspended definitions, file variables, deletion of single imported historic variables and the
   history stream of GET /api/runs/{id}/events (DESIGN 11.4, 11.5, 6.7), against Camunda 7.24 and, in
   :hide, :erase and :purge mode, on H2 and PostgreSQL. Needs Docker."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.audit.tombstone :as tomb]
            [wf.audit.verify :as verify]
            [wf.http.routes :as routes]
            [wf.import.camunda :as cam]
            [wf.import.core :as core]
            [wf.import.history :as hist]
            [wf.import.ids :as ids]
            [wf.import.source :as source]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.history :as history]
            [wf.service.removal :as removal]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream InputStream)
           (java.time Instant)
           (java.util Arrays Base64)))

(def ^:private limit 2048)

;;; Environment

(defn- hikari
  [cfg role]
  (doto (com.zaxxer.hikari.HikariDataSource.)
    (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg)) (.setPassword (:db/password cfg))
    (.setMaximumPoolSize 6) (.setConnectionInitSql (str "SET ROLE " role))))

(defn- with-target
  [kind mode f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (if (= :postgres kind) (hikari cfg "wf_service") (datasource/open (assoc cfg :db/pool {:max-size 8})))
                    maint (if (= :postgres kind) (hikari cfg "wf_maintenance") ds)]
          (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)})
                dsvc (deploy/service {:ds ds :kind kind :command command :history-mode mode})]
            (f {:kind kind :ds ds :admin admin :mode mode
                :handler (routes/handler {:compat? true :deploy dsvc})
                :ring (keys/from-pair "k1" (keys/generate))
                :history (history/service {:ds ds :kind kind :history-mode mode})
                :removal (removal/service {:ds maint :kind kind :seals? true :retry-ms 0})}))))
      (finally (stop)))))

(defn- raw!
  "[status bytes] of a request to the service; JSON is asked for."
  [{:keys [handler]} method uri & [body]]
  (let [[uri query] (str/split uri #"\?" 2)
        text (when body (json/write-json-str body))
        resp (handler {:request-method method :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80
                       :headers (cond-> {"accept" "application/json"}
                                  text (assoc "content-type" "application/json"))
                       :body (ByteArrayInputStream. (.getBytes (or text "") "UTF-8"))})
        b (:body resp)]
    [(:status resp) (cond (instance? InputStream b) (.readAllBytes ^InputStream b)
                          (bytes? b) b
                          (string? b) (.getBytes ^String b "UTF-8")
                          :else (byte-array 0))]))

(defn- send!
  [env method uri & [body]]
  (let [[st b] (raw! env method uri body)
        s (String. ^bytes b "UTF-8")]
    [st (if (re-find #"^\s*[\[{]" s) (json/read-json s :key-fn keyword) s)]))

(defn- q
  [ds sql & ps]
  (jdbc/execute! ds (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- scalar
  [ds sql & ps]
  (second (first (first (apply q ds sql ps)))))

;;; Camunda side

(defn- blob
  [n seed]
  (byte-array (for [i (range n)] (unchecked-byte (+ seed (* 7 i))))))

(defn- file-var
  [^bytes content filename mime]
  {:type "File" :value (.encodeToString (Base64/getEncoder) content)
   :valueInfo (cond-> {:filename filename :encoding "UTF-8"} mime (assoc :mimeType mime))})

(defn- start!
  [c vars bk]
  (:id (cam/start-run c "impUser" (assoc vars "x" 1) bk)))

(defn- finish!
  [c run]
  (cam/complete-task! c (:id (first (cam/tasks c run))) {}))

;;; Checks

(defn- selected
  [m ks]
  (select-keys m ks))

(defn- vars-of
  [env run]
  (second (send! env :get (str "/engine-rest/history/variable-instance?processInstanceId=" run))))

(defn- var-id
  [env run name]
  (:id (first (filter #(= name (:name %)) (vars-of env run)))))

(defn- names-of
  [env run]
  (disj (set (map :name (vars-of env run))) "x" "y"))

(defn- seal!
  [{:keys [admin kind ring]}]
  (seal/seal-once! {:ds admin :kind kind :ring ring :wait-ms 2000}))

(defn- verified?
  [{:keys [admin kind ring]}]
  (let [r (verify/verify {:ds admin :kind kind :ring ring :removal-ok? (tomb/removal-ok kind admin)} {})]
    (when-not (:ok r) (println (pr-str (:findings r))))
    (:ok r)))

(defn- file-rows
  "Rows of wf.files that hold bytes of a file with the marker."
  [ds marker]
  (count (filter (fn [r] (let [c (:content r)]
                           (str/includes? (String. ^bytes (if (bytes? c) c (.getBytes ^java.sql.Blob c 1 (int (.length ^java.sql.Blob c)))) "ISO-8859-1")
                                          marker)))
                 (q ds "SELECT content FROM wf.files"))))

(defn- event-count
  [ds marker]
  (count (filter #(some-> (:data %) str (str/includes? marker))
                 (q ds "SELECT CAST(data AS VARCHAR) AS data FROM wf.events WHERE data IS NOT NULL"))))

(defn- apply-mode!
  "Carries out the erasures a deletion queued, once its events are sealed."
  [{:keys [mode removal] :as env}]
  (when-not (= :hide mode)
    (seal! env)
    (let [pass (removal/run-once! removal)]
      (is (zero? (:failed pass)) (pr-str pass)))
    (is (zero? (removal/pending removal)))
    (seal! env)))

(defn- api-events
  [env run stream]
  (let [[st b] (send! env :get (str "/api/runs/" (ids/uuid run) "/events"
                                    (when stream (str "?stream=" stream))))]
    (assert (= 200 st) (pr-str [st b]))
    b))

;;; Scenario

(def ^:private doc-live (blob 300 3))
(def ^:private doc-done (let [m (.getBytes "FILEMARK-done" "UTF-8")
                              rest (blob 200 9)
                              out (byte-array (+ (alength m) (alength rest)))]
                          (System/arraycopy m 0 out 0 (alength m))
                          (System/arraycopy rest 0 out (alength m) (alength rest))
                          out))

(deftest ^:docker suspension-files-deletion-and-history-stream
  (when (cam/docker?)
    (let [c (cam/start!)]
      (try
        (let [src (source/open (:jdbc c))]
          (cam/deploy! c "imp" [["imp-user.bpmn" "test/models/import/imp-user.bpmn"]])
          (cam/deploy! c "susp" [["imp-susp.bpmn" "test/models/import/imp-susp.bpmn"]])
          (cam/req c :put "/process-definition/key/impSusp/suspended" {:suspended true})
          (let [live (start! c {"who" "LIVE-who" "doc" (file-var doc-live "live.bin" "application/x-test")
                                "big" (file-var (blob (inc limit) 1) "big.bin" nil)}
                             "live")
                done (start! c {"who" "DONE-who" "doc" (file-var doc-done "done.bin" "application/octet-stream")}
                             "done")
                two (start! c {"gone" "SINGLE-gone" "gone2" "SINGLE-gone2" "keep" "KEEP-two"} "two")
                all (start! c {"ra" "RUN-ra" "rb" "RUN-rb"} "all")
                other (start! c {"ra" "OTHER-ra"} "other")
                camunda-info (:valueInfo (cam/req c :get (str "/process-instance/" live "/variables/doc")))]
            (doseq [r [done two all other]] (finish! c r))
            (doseq [kind (test-db/kinds)
                    mode [:hide :erase :purge]]
              (testing (str (name kind) " " (name mode))
                (with-target kind mode
                  (fn [{:keys [ds admin] :as env}]
                    (let [cfg {:ds ds :kind kind :source src :max-binary-bytes limit}
                          report (core/import-scope! cfg :running)]
                      (testing "definitions suspended in the source are suspended"
                        (is (= 1 (get-in report [:definitions :definitions :suspended])))
                        (is (true? (:suspended (second (send! env :get "/engine-rest/process-definition/key/impSusp")))))
                        (is (false? (:suspended (second (send! env :get "/engine-rest/process-definition/key/impUser")))))
                        (is (<= 400 (first (send! env :post "/engine-rest/process-definition/key/impSusp/start" {})))
                            "a suspended definition cannot be started"))
                      (testing "an oversize file is left out and reported"
                        (is (some #(and (= :variable (:what %)) (= "big" (:id %)) (re-find #"over the limit" (:reason %)))
                                  (get-in report [:running :skipped])))
                        (is (= #{"who" "doc" "x"}
                               (set (map clojure.core/name
                                         (keys (second (send! env :get (str "/engine-rest/process-instance/" live "/variables")))))))))
                      (core/activate! cfg)
                      (testing "a live run's file downloads as in Camunda"
                        (let [[st b] (raw! env :get (str "/engine-rest/process-instance/" live "/variables/doc/data"))
                              info (:valueInfo (second (send! env :get (str "/engine-rest/process-instance/" live "/variables/doc"))))]
                          (is (= 200 st))
                          (is (Arrays/equals ^bytes b ^bytes doc-live))
                          (is (= (selected camunda-info [:filename :mimeType :encoding])
                                 (selected info [:filename :mimeType :encoding])))
                          (let [fid (scalar admin "SELECT file_id FROM wf.variables WHERE name = 'doc' AND run_id = ?"
                                            (ids/uuid live))
                                [st b] (raw! env :get (str "/api/files/" fid))]
                            (is (= 200 st))
                            (is (Arrays/equals ^bytes b ^bytes doc-live)))))
                      (let [r (hist/run! cfg (hist/parse-selection "{:history [{:state :finished}]}"))]
                        (is (= :done (:status r)) (pr-str r)))
                      (testing "imported history keeps files"
                        (let [id (var-id env done "doc")
                              [st b] (raw! env :get (str "/engine-rest/history/variable-instance/" id "/data"))
                              v (first (filter #(= "doc" (:name %)) (vars-of env done)))]
                          (is (= 200 st))
                          (is (Arrays/equals ^bytes b ^bytes doc-done))
                          (is (= "File" (:type v)))
                          (is (= "done.bin" (get-in v [:valueInfo :filename])))))
                      (testing "the history stream of a run, apart from its own"
                        (let [h (api-events env done "history")
                              own (api-events env done nil)
                              items (:items h)
                              ats (map #(Instant/parse (:at %)) items)]
                          (is (= "history" (:stream h)))
                          (is (empty? (:items own)))
                          (is (= (range 1 (inc (count items))) (map :seq items)))
                          (is (= "history/imported" (:type (first items))))
                          (is (some #(= "variable/set" (:type %)) items))
                          (is (= ats (sort ats)))
                          (is (every? #(.isBefore (Instant/parse (:at %)) (Instant/parse (:recorded-at %))) items)
                              "at is the original time, recorded-at the import")
                          (let [paged (api-events env done "history")
                                a (send! env :get (str "/api/runs/" (ids/uuid done) "/events?stream=history&limit=2"))
                                b (send! env :get (str "/api/runs/" (ids/uuid done) "/events?stream=history&after="
                                                       (get-in a [1 :next]) "&limit=1000"))]
                            (is (= (map :seq (:items paged))
                                   (map :seq (concat (get-in a [1 :items]) (get-in b [1 :items]))))))
                          (is (= 400 (first (send! env :get (str "/api/runs/" (ids/uuid done) "/events?stream=x")))))))
                      (testing "single historic variables of imported history"
                        (let [before-keep (event-count admin "KEEP-two")
                              id1 (var-id env two "gone")
                              id2 (var-id env two "gone2")
                              doc-id (var-id env done "doc")]
                          (is (= #{"gone" "gone2" "keep"} (names-of env two)))
                          (is (= 204 (first (send! env :delete (str "/engine-rest/history/variable-instance/" id1)))))
                          (is (= 200 (first (send! env :post "/api/commands"
                                                   {"command" "history/delete-variable" "variable-id" (str (ids/uuid id2))}))))
                          (is (= 204 (first (send! env :delete (str "/engine-rest/history/variable-instance/" doc-id)))))
                          (is (= 404 (first (send! env :get (str "/engine-rest/history/variable-instance/" id1)))))
                          (is (= #{"keep"} (names-of env two)))
                          (is (= #{"who"} (names-of env done)))
                          (is (= 404 (first (send! env :get (str "/engine-rest/history/variable-instance/" doc-id "/data")))))
                          (testing "all variables of a run"
                            (is (= 204 (first (send! env :delete (str "/engine-rest/history/process-instance/" all "/variable-instances")))))
                            (is (empty? (vars-of env all)))
                            (is (= #{"ra"} (names-of env other))))
                          (if (= :hide mode)
                            (do (is (pos? (event-count admin "SINGLE-gone")) "control: hide keeps the values")
                                (is (pos? (file-rows admin "FILEMARK-done")))
                                (seal! env))
                            (do (apply-mode! env)
                                (is (zero? (event-count admin "SINGLE-gone")))
                                (is (zero? (event-count admin "RUN-ra")))
                                (is (zero? (file-rows admin "FILEMARK-done")) "the file went with its variable")
                                (is (= before-keep (event-count admin "KEEP-two")))))
                          (is (verified? env))
                          (testing "rebuild gives the same history"
                            (let [shape (fn [] [(names-of env two) (names-of env done) (vars-of env all) (names-of env other)])
                                  b (shape)]
                              (proj/rebuild! admin {})
                              (is (= b (shape)))
                              (is (= 404 (first (send! env :get (str "/engine-rest/history/variable-instance/" id1)))))
                              (is (verified? env))))
                          (testing "the rest of the live import is intact"
                            (is (= 200 (first (raw! env :get (str "/engine-rest/process-instance/" live "/variables/doc/data")))))
                            (is (= 1 (scalar admin "SELECT COUNT(*) FROM wf.runs WHERE run_id = ? AND open" (ids/uuid live))))))))))))))
        (finally ((:stop c)))))))
