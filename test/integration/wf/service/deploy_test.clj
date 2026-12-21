;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.deploy-test
  "Deployment service on H2 and, with Docker, PostgreSQL 16 under the restricted service role."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)
           (java.time Instant)))

(defn- model-bytes
  ^bytes [path]
  (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models" path))))

(defn- bpmn
  "Parallel-gateway model with the given process key, one resource."
  [name key]
  {:name name
   :bytes (.getBytes (-> (slurp (io/file "test/models/engine/parallel.bpmn"))
                         (str/replace #"(<(?:\w+:)?process\s[^>]*?id=\")[^\"]+" (str "$1" key)))
                     "UTF-8")})

(def ^:private two-decisions
  (.getBytes
   "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" xmlns:camunda=\"http://camunda.org/schema/1.0/dmn\" id=\"graph\" name=\"Graph\" namespace=\"urn:g\">
  <decision id=\"a\" name=\"A\" camunda:historyTimeToLive=\"P30D\"><variable name=\"a\"/><literalExpression><text>1</text></literalExpression></decision>
  <decision id=\"b\" name=\"B\"><variable name=\"b\"/><literalExpression><text>2</text></literalExpression></decision>
</definitions>" "UTF-8"))

(defn- service-ds
  ^HikariDataSource [cfg]
  (if (= :postgres (:db/kind cfg))
    (let [c (HikariConfig.)]
      (.setJdbcUrl c (:db/url cfg))
      (.setUsername c (:db/user cfg))
      (.setPassword c (:db/password cfg))
      (.setMaximumPoolSize c 8)
      (.setConnectionInitSql c "SET ROLE wf_service")
      (HikariDataSource. c))
    (datasource/open (assoc cfg :db/pool {:max-size 8}))))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (service-ds cfg)]
          (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)})]
            (f {:kind kind :ds ds :admin admin :command command
                :svc (deploy/service {:ds ds :kind kind :command command})}))))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-env kind f))))

(defn- q
  [c sql & ps]
  (jdbc/execute! c (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- norm
  [x]
  (cond (instance? java.sql.Timestamp x) (str (.toInstant ^java.sql.Timestamp x))
        (instance? java.time.OffsetDateTime x) (str (.toInstant ^java.time.OffsetDateTime x))
        (bytes? x) (vec x)
        :else x))

(defn- dump
  [c table]
  (->> (q c (str "SELECT * FROM wf." table))
       (mapv #(into (sorted-map) (map (fn [[k v]] [k (norm v)])) %))
       (sort-by pr-str)
       vec))

(defn- stream
  [{:keys [kind admin]} id]
  (events/stream-events (events/store kind) admin deploy/base-period id))

(defn- verify!
  [env id]
  (let [es (stream env id)]
    (is (seq es))
    (is (:ok (chain/verify-stream es)) (pr-str (chain/verify-stream es)))
    es))

(defn- ids
  [r]
  (mapv :definition-id (:definitions r)))

(deftest deploy-and-versions
  (run-kinds
   (fn [{:keys [svc admin] :as env}]
     (let [a (deploy/deploy! svc {:name "d1" :source "api" :actor "ann"
                                  :resources [(bpmn "a.bpmn" "alpha")
                                              {:name "g.dmn" :bytes two-decisions}
                                              {:name "notes.txt" :bytes (.getBytes "hi")}]})
           dep (:deployment a)
           defs (:definitions a)
           by (group-by :kind defs)]
       (is (= "d1" (:name dep)))
       (is (= "api" (:source dep)))
       (is (false? (:duplicate? a)))
       (testing "definitions"
         (is (= {"process" 1 "decision" 2 "requirements" 1} (update-vals by count)))
         (is (= [1] (map :version (by "process"))))
         (is (= "alpha" (:model-key (first (by "process")))))
         (is (= "g.dmn" (:resource (first (by "requirements")))))
         (is (= #{(:definition-id (first (by "requirements")))} (set (map :parent-id (by "decision")))))
         (is (= 30 (some-> (first (filter #(= "a" (:model-key %)) (by "decision"))) :time-to-live
                           (->> (re-find #"\d+")) parse-long)))
         (is (every? #(false? (:suspended %)) defs)))
       (testing "resources are stored byte for byte"
         (let [rs (deploy/resources svc (:deployment-id dep))]
           (is (= ["a.bpmn" "g.dmn" "notes.txt"] (map :name rs)))
           (is (= "hi" (String. ^bytes (:content (deploy/resource svc (:deployment-id dep)
                                                                  (:file-id (last rs)))))))
           (is (= (count (:bytes (bpmn "a.bpmn" "alpha"))) (:size (first rs))))))
       (testing "events"
         (let [es (verify! env (:deployment-id dep))]
           (is (= [:deployment/created] (map :type es)))
           (is (= "ann" (:actor (first es))))
           (is (= 3 (count (get-in (first es) [:data :resources])))))
         (doseq [d defs]
           (is (= [:definition/created] (map :type (verify! env (:definition-id d)))))))
       (testing "a second deployment numbers versions per key"
         (let [b (deploy/deploy! svc {:name "d2" :resources [(bpmn "a.bpmn" "alpha") (bpmn "b.bpmn" "beta")]})]
           (is (= {"alpha" 2 "beta" 1} (into {} (map (juxt :model-key :version)) (:definitions b))))))
       (testing "same key twice in one deployment: the later resource wins"
         (let [c (deploy/deploy! svc {:name "d3" :resources [(bpmn "x.bpmn" "gamma") (bpmn "y.bpmn" "gamma")]})]
           (is (= [["gamma" 1 "y.bpmn"]] (map (juxt :model-key :version :resource) (:definitions c))))))
       (testing "derived rows"
         (is (= 3 (count (q admin "SELECT * FROM wf.deployments"))))
         (is (= 7 (count (q admin "SELECT * FROM wf.definitions"))))
         (is (= 3 (count (q admin "SELECT * FROM wf.files WHERE owner_id = ?" (:deployment-id dep))))))))))

(deftest invalid-resources-reject-everything
  (run-kinds
   (fn [{:keys [svc admin]}]
     (let [bad {:name "bad.bpmn" :bytes (model-bytes "invalid/dangling-flows.bpmn")}
           ex (try (deploy/deploy! svc {:name "x" :resources [(bpmn "ok.bpmn" "ok") bad
                                                              {:name "z.dmn" :bytes (.getBytes "<nope/>")}]})
                   (catch clojure.lang.ExceptionInfo e e))
           d (ex-data ex)]
       (is (= :deploy/invalid (:type d)))
       (is (= #{"ok.bpmn" "bad.bpmn" "z.dmn"} (set (keys (:resources d)))))
       (is (seq (get-in d [:resources "bad.bpmn" :errors])))
       (is (empty? (get-in d [:resources "ok.bpmn" :errors])))
       (is (seq (get-in d [:resources "z.dmn" :errors])))
       (is (every? (fn [t] (zero? (:n (first (q admin (str "SELECT COUNT(*) AS n FROM wf." t))))))
                   ["deployments" "definitions" "files" "events"]))
       (is (= :deploy/invalid (:type (ex-data (try (deploy/deploy! svc {:resources [{:name "c.cmmn" :bytes (byte-array 1)}]})
                                                   (catch clojure.lang.ExceptionInfo e e))))))
       (is (= :deploy/bad-request (:type (ex-data (try (deploy/deploy! svc {:resources []})
                                                       (catch clojure.lang.ExceptionInfo e e))))))))))

(deftest duplicate-filtering
  (run-kinds
   (fn [{:keys [svc admin]}]
     (let [r1 [(bpmn "a.bpmn" "alpha")]
           d1 (deploy/deploy! svc {:name "n" :source "s" :resources r1 :enable-duplicate-filtering true})
           id1 (get-in d1 [:deployment :deployment-id])]
       (testing "identical resources reuse the latest deployment"
         (let [d (deploy/deploy! svc {:name "n" :source "s" :resources r1 :enable-duplicate-filtering true})]
           (is (:duplicate? d))
           (is (= id1 (get-in d [:deployment :deployment-id])))
           (is (empty? (:definitions d)))))
       (testing "without the flag it deploys again"
         (is (not= id1 (get-in (deploy/deploy! svc {:name "n" :source "s" :resources r1})
                               [:deployment :deployment-id]))))
       (testing "a different source, name or content is not a duplicate"
         (doseq [req [{:name "n" :source "other" :resources r1}
                      {:name "m" :source "s" :resources r1}
                      {:name "n" :source "s" :resources [(bpmn "a.bpmn" "alpha2")]}
                      {:name "n" :source "s" :resources (conj r1 (bpmn "b.bpmn" "beta"))}]]
           (is (false? (:duplicate? (deploy/deploy! svc (assoc req :enable-duplicate-filtering true)))))))
       (testing "no name, no filtering"
         (is (false? (:duplicate? (deploy/deploy! svc {:resources r1 :enable-duplicate-filtering true})))))
       (testing "deploy-changed-only keeps only new or changed resources"
         (let [src [(bpmn "a.bpmn" "alpha") (bpmn "b.bpmn" "beta")]
               a (deploy/deploy! svc {:name "co" :resources src :deploy-changed-only true})
               b (deploy/deploy! svc {:name "co" :resources src :deploy-changed-only true})
               c (deploy/deploy! svc {:name "co" :deploy-changed-only true
                                      :resources [(first src) (bpmn "b.bpmn" "beta2") (bpmn "c.bpmn" "gamma")]})]
           (is (= 2 (count (:definitions a))))
           (is (:duplicate? b))
           (is (= (get-in a [:deployment :deployment-id]) (get-in b [:deployment :deployment-id])))
           (is (not (:duplicate? c)))
           (is (= ["b.bpmn" "c.bpmn"] (map :name (deploy/resources svc (get-in c [:deployment :deployment-id])))))
           (is (= #{"beta2" "gamma"} (set (map :model-key (:definitions c)))))))
       (is (pos? (count (q admin "SELECT * FROM wf.deployments"))))))))

(deftest activation-time
  (run-kinds
   (fn [{:keys [svc]}]
     (let [future (.plusSeconds (Instant/now) 3600)
           later (deploy/deploy! svc {:name "x" :resources [(bpmn "a.bpmn" "alpha")] :activation-time future})
           past (deploy/deploy! svc {:name "y" :resources [(bpmn "a.bpmn" "alpha")]
                                     :activation-time (.minusSeconds (Instant/now) 5)})]
       (is (every? :suspended (:definitions later)))
       (is (not-any? :suspended (:definitions past)))))))

(defn- stream-period
  [{:keys [admin]} run-id]
  (q admin "SELECT period FROM wf.events WHERE stream_id = ? AND seq = 1" run-id))

(defn- start-run
  [{:keys [command]} definition-id]
  (cmd/execute! command nil {:type :run/start :definition-id definition-id}))

(deftest delete-deployment
  (run-kinds
   (fn [{:keys [svc admin command] :as env}]
     (let [d (deploy/deploy! svc {:name "d" :resources [(bpmn "a.bpmn" "alpha")]})
           dep (get-in d [:deployment :deployment-id])
           def-id (:definition-id (first (:definitions d)))]
       (testing "unknown deployment"
         (is (= :deploy/not-found (:type (ex-data (try (deploy/delete! svc (random-uuid) {})
                                                       (catch clojure.lang.ExceptionInfo e e)))))))
       (testing "with no runs"
         (let [r (deploy/delete! svc dep {})]
           (is (= 0 (:runs r)))
           (is (nil? (deploy/get-deployment svc dep)))
           (is (empty? (q admin "SELECT * FROM wf.deployments WHERE deployment_id = ?" dep)))
           (is (true? (:hidden (first (q admin "SELECT hidden FROM wf.definitions WHERE definition_id = ?" def-id)))))
           (is (= [:deployment/created :deployment/deleted] (map :type (verify! env dep))))
           (is (= [:definition/created :definition/hidden] (map :type (verify! env def-id))))
           (is (= 1 (count (q admin "SELECT * FROM wf.files WHERE owner_id = ?" dep)))
               "resources stay")))
       (testing "a hidden version still counts for numbering"
         (is (= 2 (:version (first (:definitions (deploy/deploy! svc {:resources [(bpmn "a.bpmn" "alpha")]}))))))))
     (testing "open runs"
       (let [d (deploy/deploy! svc {:name "r" :resources [(bpmn "p.bpmn" "parallel")]})
             dep (get-in d [:deployment :deployment-id])
             def-id (:definition-id (first (:definitions d)))
             r1 (start-run env def-id)
             r2 (start-run env def-id)
             run-ids [(:run-id r1) (:run-id r2)]
             ended (start-run env def-id)]
         (cmd/execute! command (:run-id ended) {:type :run/cancel})
         (testing "without cascade they reject"
           (let [e (try (deploy/delete! svc dep {}) (catch clojure.lang.ExceptionInfo e e))]
             (is (= :deploy/has-instances (:type (ex-data e))))
             (is (= 2 (:count (ex-data e))))
             (is (re-find #"^parallel:1:" (:definition-id (ex-data e))))
             (is (some? (deploy/get-deployment svc dep)))
             (is (= 3 (count (q admin "SELECT * FROM wf.runs WHERE definition_id = ?" def-id))))))
         (testing "with cascade runs are cancelled and their history hidden"
           (let [r (deploy/delete! svc dep {:cascade? true :actor "ann"})]
             (is (= 3 (:runs r)))
             (is (nil? (deploy/get-deployment svc dep)))
             (is (empty? (q admin "SELECT * FROM wf.runs WHERE definition_id = ?" def-id)))
             (is (empty? (q admin "SELECT * FROM wf.steps WHERE definition_id = ?" def-id)))
             (is (true? (:hidden (first (q admin "SELECT hidden FROM wf.definitions WHERE definition_id = ?" def-id)))))
             (doseq [id run-ids]
               (let [es (events/stream-events (events/store (:kind env)) admin
                                              (:period (first (stream-period env id))) id)]
                 (is (= [:run/ended :history/deleted] (map :type (take-last 2 es))))
                 (is (:ok (chain/verify-stream es)))
                 (is (= :hide (get-in (peek es) [:data :mode])))
                 (is (= "ann" (:actor (peek es))))))))))
     (testing "cascade without a command service"
       (let [svc2 (deploy/service {:ds (:ds env) :kind (:kind env)})
             d (deploy/deploy! svc2 {:resources [(bpmn "q.bpmn" "quiet")]})
             dep (get-in d [:deployment :deployment-id])]
         (is (:runs (deploy/delete! svc2 dep {:cascade? true}))))))))

(deftest rebuild-matches-incremental
  (run-kinds
   (fn [{:keys [svc admin ds] :as env}]
     (let [a (deploy/deploy! svc {:name "a" :source "s" :resources [(bpmn "a.bpmn" "alpha") {:name "g.dmn" :bytes two-decisions}]
                                  :activation-time (.plusSeconds (Instant/now) 60)})
           b (deploy/deploy! svc {:name "b" :resources [(bpmn "a.bpmn" "alpha") (bpmn "b.bpmn" "beta")]})
           c (deploy/deploy! svc {:name "c" :resources [(bpmn "c.bpmn" "gamma")]})
           _ (deploy/delete! svc (get-in b [:deployment :deployment-id]) {})
           tables ["deployments" "definitions"]
           before (mapv #(dump admin %) tables)
           files-before (mapv #(dissoc % :created_at) (dump admin "files"))]
       (is (= 2 (count (first before))))
       (is (= 7 (count (second before))))
       (is (= 2 (count (filter :hidden (second before)))))
       (testing "full rebuild"
         (is (pos? (:events (proj/rebuild! ds {}))))
         (is (= before (mapv #(dump admin %) tables)))
         (is (= files-before (mapv #(dissoc % :created_at) (dump admin "files"))) "files are not derived"))
       (testing "one stream"
         (proj/rebuild! ds {:stream-id (:definition-id (first (:definitions a)))})
         (proj/rebuild! ds {:stream-id (get-in c [:deployment :deployment-id])})
         (proj/rebuild! ds {:stream-id (get-in b [:deployment :deployment-id])})
         (is (= before (mapv #(dump admin %) tables))))
       (testing "rows without events survive a rebuild"
         (jdbc/execute! admin ["INSERT INTO wf.deployments (deployment_id, created_at) VALUES (?, ?)"
                               (random-uuid) (java.time.OffsetDateTime/now)])
         (proj/rebuild! ds {})
         (is (= 3 (count (dump admin "deployments")))))))))

(defn- start-model
  "Process `key` with start events [kind name] ..."
  [key & starts]
  {:name (str key ".bpmn")
   :bytes
   (.getBytes
    (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
         "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" targetNamespace=\"urn:t\">"
         (apply str (for [[i [kind n]] (map-indexed vector starts)]
                      (str "<" kind " id=\"ref" i "\" name=\"" n "\"/>")))
         "<process id=\"" key "\" isExecutable=\"true\">"
         (apply str (for [[i [kind _]] (map-indexed vector starts)]
                      (str "<startEvent id=\"s" i "\"><" kind "EventDefinition " kind "Ref=\"ref" i "\"/></startEvent>"
                           "<sequenceFlow id=\"f" i "\" sourceRef=\"s" i "\" targetRef=\"e\"/>")))
         "<endEvent id=\"e\"/></process></definitions>")
    "UTF-8")})

(deftest start-event-names
  (run-kinds
   (fn [{:keys [svc admin]}]
     (let [dep! (fn [& rs] (deploy/deploy! svc {:name "n" :resources rs}))
           refused (fn [& rs] (try (apply dep! rs) nil
                                   (catch clojure.lang.ExceptionInfo e [(:type (ex-data e)) (ex-message e)])))
           counts #(mapv (fn [t] (count (q admin (str "SELECT 1 FROM wf." t))))
                         ["deployments" "definitions" "files" "events" "subscriptions"])
           msg (fn [k] (start-model k ["message" "go"]))
           first-dep (dep! (msg "one"))]
       (testing "another process key may not take a message start name"
         (let [before (counts)]
           (is (= [:deploy/duplicate-start
                   (str "ENGINE-09011 Cannot deploy process definition 'two.bpmn': there already is a "
                        "message event subscription for the message with name 'go'.")]
                  (refused (msg "two"))))
           (is (= before (counts)) "nothing left behind")))
       (testing "nor two keys of one deployment"
         (is (= :deploy/duplicate-start
                (first (refused (start-model "a" ["message" "x"]) (start-model "b" ["message" "x"]))))))
       (testing "a new version of the same key may keep it"
         (is (dep! (msg "one"))))
       (testing "signal start names are shared between keys"
         (is (dep! (start-model "s1" ["signal" "bell"]) (start-model "s2" ["signal" "bell"]))))
       (testing "neither repeats within a process"
         (is (= :deploy/duplicate-start (first (refused (start-model "s3" ["signal" "z"] ["signal" "z"])))))
         (is (= :deploy/duplicate-start (first (refused (start-model "m3" ["message" "y"] ["message" "y"]))))))
       (testing "a name is free once its holder drops it"
         (dep! (start-model "one" ["message" "other"]))
         (is (dep! (msg "two"))))
       (testing "a deletion that would bring a taken name back is refused"
         (let [latest-one (dep! (start-model "one" ["message" "third"]))]
           (dep! (start-model "four" ["message" "other"]))
           (is (= :deploy/duplicate-start
                  (try (deploy/delete! svc (get-in latest-one [:deployment :deployment-id]) {})
                       nil
                       (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))
       (is first-dep)))))
