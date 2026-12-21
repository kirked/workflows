;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.archive-test
  "Archiving a month (DESIGN 6.6) on PostgreSQL: export, detach, drop and restore under concurrent
   writers with `verify` passing at every stage, `--move-open`, erasure and purge reaching an
   export, and the refusal on H2."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [wf.archive.csv :as csv]
            [wf.archive.export :as export]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.audit.tombstone :as tomb]
            [wf.audit.verify :as verify]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.archive :as archive]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.history :as history]
            [wf.service.removal :as removal]
            [wf.service.removal-test :as rt]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io StringReader StringWriter)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.time Instant)
           (java.util.zip GZIPInputStream)))

(def ^:private send! @#'rt/send!)
(def ^:private ok! @#'rt/ok!)
(def ^:private deploy! @#'rt/deploy!)
(def ^:private start! @#'rt/start!)
(def ^:private ended-run! @#'rt/ended-run!)
(def ^:private api @#'rt/api)
(def ^:private traces @#'rt/traces)
(def ^:private scalar @#'rt/scalar)
(def ^:private b64 @#'rt/b64)

(def ^:private user-task @#'rt/user-task)
(def ^:private waiting @#'rt/waiting)

(defn- hikari
  [cfg role size]
  (doto (com.zaxxer.hikari.HikariDataSource.)
    (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg)) (.setPassword (:db/password cfg))
    (.setMaximumPoolSize size) (.setConnectionInitSql (str "SET ROLE " role))))

(defn- temp-dir
  []
  (str (Files/createTempDirectory "wf-archive" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- with-env
  "Runs (f env) on a fresh PostgreSQL database: the HTTP service as wf_service, `clean` as
   wf_maintenance, `archive` as wf_owner."
  [mode f]
  (let [[cfg stop] (test-db/fresh-db :postgres)
        dir (temp-dir)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! :postgres admin)
        (with-open [ds (hikari cfg "wf_service" 12)
                    maint (hikari cfg "wf_maintenance" 4)
                    owner (hikari cfg "wf_owner" 4)]
          (let [clock (atom (Instant/now))
                ring (keys/from-pair "k1" (keys/generate))
                command (cmd/service {:ds ds :kind :postgres :project! proj/project!
                                      :load-model (deploy/model-loader :postgres)
                                      :clock #(deref clock)})
                svc (deploy/service {:ds ds :kind :postgres :command command :history-mode mode})
                arch (archive/service {:ds owner :kind :postgres :dir dir :ring ring :cache-ms 0})]
            (f {:handler (routes/handler {:deploy svc}) :admin admin :ds ds :maint maint :kind :postgres
                :mode mode :clock clock :ring ring :dir dir :archive arch
                :history (history/service {:ds ds :kind :postgres :history-mode mode})
                :removal (removal/service {:ds maint :kind :postgres :seals? true :retry-ms 0
                                           :archive {:dir dir :ring ring :cache-ms 0}})}))))
      (finally (stop)))))

(defn- seal!
  [{:keys [admin kind ring]}]
  (seal/seal-once! {:ds admin :kind kind :ring ring :wait-ms 2000}))

(defn- verify-result
  [{:keys [admin kind ring archive]}]
  (verify/verify (merge {:ds admin :kind kind :ring ring} (archive/verify-opts archive)) {}))

(defn- verify-errors
  "The error findings of a verification of everything, shortened; [] when it passes."
  [env]
  (into [] (comp (filter #(= :error (:severity %)))
                 (map #(update-vals % (fn [v] (let [t (str v)] (subs t 0 (min 60 (count t))))))))
        (:findings (verify-result env))))

(defn- exists?
  [env table]
  (some? (scalar (:admin env) "SELECT to_regclass(?)" table)))

(defn- partition-state
  "Per table of the month: :attached, :detached or :gone."
  [env period]
  (let [p (export/month period)]
    (mapv (fn [t]
            (let [n (export/table-of t p)]
              (cond (not (exists? env n)) :gone
                    (scalar (:admin env) "SELECT relispartition FROM pg_class WHERE oid = ?::regclass" n) :attached
                    :else :detached)))
          export/table-names)))

(defn- month-at
  [ym]
  (Instant/parse (str ym "-15T10:00:00Z")))

;;; Looking in exports

(defn- gunzip
  ^String [^java.io.File f]
  (with-open [in (GZIPInputStream. (io/input-stream f))]
    (String. (.readAllBytes in) StandardCharsets/ISO_8859_1)))

(defn- hex-of
  [^String s]
  (str "\\x" (.formatHex (java.util.HexFormat/of) (.getBytes s StandardCharsets/UTF_8))))

(defn export-traces
  "[file sentinel] for every file of the exports under `dir` that holds a sentinel, as text or as
   the hex of bytea content."
  [dir sentinels]
  (vec (for [^java.io.File f (file-seq (io/file dir))
             :when (and (.isFile f) (str/ends-with? (.getName f) ".gz"))
             :let [text (gunzip f)]
             s sentinels
             :when (or (str/includes? text s) (str/includes? text (hex-of s)))]
         [(.getName f) s])))

;;; Concurrent writers

(defn- writers
  "n threads that start a run and complete its task until stopped; an atom of their results."
  [env n]
  (let [stats (atom {:ok 0 :errors [] :max-ms 0})
        stop? (atom false)
        paused? (atom false)
        busy (atom 0)
        one! (fn []
               (let [id (start! env "ut" {})
                     task (:id (first (second (send! env :get (str "/engine-rest/task?processInstanceId=" id)))))]
                 (ok! (send! env :post (str "/engine-rest/task/" task "/complete") {}))))
        fs (doall (for [_ (range n)]
                    (future
                      (while (not @stop?)
                        (if @paused?
                          (Thread/sleep 10)
                          (let [t0 (System/nanoTime)]
                            (swap! busy inc)
                            (try (if @paused? nil (one!)) (swap! stats update :ok inc)
                                 (catch Throwable t (swap! stats update :errors conj (str t)))
                                 (finally (swap! busy dec)))
                            (swap! stats update :max-ms max (quot (- (System/nanoTime) t0) 1000000))))))))]
    {:stats stats
     :pause! (fn [] (reset! paused? true) (while (pos? @busy) (Thread/sleep 10)))
     :resume! (fn [] (reset! paused? false))
     :stop! (fn [] (reset! stop? true) (run! deref fs) @stats)}))

(defn- checked
  "Seals and verifies everything with the writers paused; verify reads the whole log, and seals
   are only exact over a quiet window."
  [env w]
  ((:pause! w))
  (try (seal! env) (verify-errors env)
       (finally ((:resume! w)))))

(defn- progress!
  "Waits until the writers have done at least one more run; true if they did."
  [{:keys [stats]}]
  (let [n (:ok @stats)]
    (loop [i 0]
      (cond (> (:ok @stats) n) true
            (> i 200) false
            :else (do (Thread/sleep 50) (recur (inc i)))))))

(deftest csv-round-trip
  (let [recs [["a" nil "" "x,y" "q\"uote" "line\nbreak" "\\x00ff"] [nil nil nil] ["" "last"]]
        text (let [w (StringWriter.)] (run! #(csv/write-record w %) recs) (str w))]
    (is (= recs (csv/reduce-records (StringReader. text) conj [])))
    (is (= [["1" "2"]] (csv/reduce-records (StringReader. "1,2\r\n") conj [])))))

(deftest archive-needs-postgres
  (let [[cfg stop] (test-db/fresh-db :h2)]
    (try
      (with-open [ds (datasource/open cfg)]
        (migrate/migrate! :h2 ds)
        (let [svc (archive/service {:ds ds :kind :h2 :dir (temp-dir)})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only on PostgreSQL"
                                (archive/archive! svc {:period "2020-01"})))))
      (finally (stop)))))

(deftest archive-drop-restore-under-load
  (when (some #{:postgres} (test-db/kinds))
    (with-env :hide
      (fn [env]
        (let [admin (:admin env)
              arch (:archive env)
              sentinels ["S1-ann" "S1-comment" "S1-file-content" "KEEP-ann"]]
          (jdbc/execute! admin ["SELECT wf.create_partition(date '2020-01-01')"])
          (deploy! env {"ut" user-task "waiting" waiting})
          (reset! (:clock env) (month-at "2020-01"))
          (let [a (ended-run! env "S1")
                b (ended-run! env "KEEP")
                open (start! env "waiting" {:variables {:x {:value "OPEN-val"}}})
                before (:count (second (api env :get "/history/process-instance/count")))]
            (reset! (:clock env) (Instant/now))
            (seal! env)
            (testing "before"
              (is (= [] (verify-errors env)))
              (is (= [:attached] (distinct (partition-state env "2020-01")))))
            (testing "an open run blocks archiving unless it is moved"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"still open"
                                    (archive/archive! arch {:period "2020-01"})))
              (is (= [:attached] (distinct (partition-state env "2020-01")))))
            (let [w (writers env 3)
                  progress (volatile! [])]
              (try
                (is (progress! w))
                (testing "archive with --move-open"
                  ((:pause! w)) (seal! env) ((:resume! w))
                  (let [r (archive/archive! arch {:period "2020-01" :move-open? true})]
                    (is (pos? (:events r)))
                    (vswap! progress conj (progress! w)))
                  (is (= [:detached] (distinct (partition-state env "2020-01"))))
                  (is (= :archived (:state (archive/state arch "2020-01"))))
                  (is (zero? (scalar admin "SELECT COUNT(*) FROM wf.events WHERE period = DATE '2020-01-01' AND stream_kind <> 'archive'")))
                  (testing "the open run lives on in the current month"
                    (is (= 200 (first (api env :get (str "/process-instance/" open)))))
                    (is (zero? (scalar admin "SELECT COUNT(*) FROM wf.runs WHERE period = DATE '2020-01-01'"))))
                  (testing "after export: the export verifies without the database"
                    (let [r (export/check-full {:dir (:dir env) :ring (:ring env)} "2020-01"
                                               (:manifest-hash (archive/state arch "2020-01")))]
                      (is (:ok r) (pr-str (:findings r)))
                      (is (pos? (:events r)))))
                  (testing "after detach: the log verifies, the period is not queryable"
                    (is (= [] (checked env w)))
                    (is (= 404 (first (api env :get (str "/history/process-instance/" a)))))))
                (testing "the moved run still works"
                  (ok! (api env :delete (str "/process-instance/" open)))
                  (is (= [] (checked env w))))
                (testing "drop"
                  (archive/drop! arch {:period "2020-01"})
                  (vswap! progress conj (progress! w))
                  (is (= [:gone] (distinct (partition-state env "2020-01"))))
                  (is (= [] (traces admin sentinels)))
                  (is (= [] (checked env w)) "with the export as the source"))
                (testing "restore"
                  (let [r (archive/restore! arch {:period "2020-01"})]
                    (is (:loaded? r)))
                  (vswap! progress conj (progress! w))
                  (is (= [:attached] (distinct (partition-state env "2020-01"))))
                  (is (= :restored (:state (archive/state arch "2020-01"))))
                  (is (not (export/exists? (:dir env) "2020-01")))
                  (is (= [] (checked env w)))
                  (is (= 200 (first (api env :get (str "/history/process-instance/" a)))))
                  (is (= 200 (first (api env :get (str "/history/process-instance/" b)))))
                  (is (<= (long before) (long (:count (second (api env :get "/history/process-instance/count")))))))
                (finally
                  (let [{:keys [ok errors max-ms]} ((:stop! w))]
                    (is (empty? errors) (pr-str (take 3 errors)))
                    (is (pos? ok))
                    (is (every? true? @progress) "writers kept finishing runs during every stage")
                    (is (< max-ms 8000) (str "slowest writer step " max-ms " ms"))))))
            (testing "a month can be archived again after a restore"
              (seal! env)
              (archive/archive! arch {:period "2020-01"})
              (archive/drop! arch {:period "2020-01"})
              (archive/restore! arch {:period "2020-01"})
              (seal! env)
              (is (= [] (verify-errors env))))))))))

(deftest tampered-exports-are-reported
  (when (some #{:postgres} (test-db/kinds))
    (with-env :hide
      (fn [env]
        (let [arch (:archive env)]
          (jdbc/execute! (:admin env) ["SELECT wf.create_partition(date '2020-02-01')"])
          (deploy! env {"ut" user-task})
          (reset! (:clock env) (month-at "2020-02"))
          (ended-run! env "KEEP")
          (reset! (:clock env) (Instant/now))
          (seal! env)
          (archive/archive! arch {:period "2020-02"})
          (archive/drop! arch {:period "2020-02"})
          (seal! env)
          (is (= [] (verify-errors env)))
          (testing "a changed file is found by verify and refuses restore"
            (spit (io/file (:dir env) "2020-02" "notes.csv.gz") "tampered")
            (is (some #(= :archive-file-changed (:type %)) (:findings (verify-result env))))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not verify"
                                  (archive/restore! arch {:period "2020-02"}))))
          (testing "a missing export is found"
            (export/remove! (:dir env) "2020-02")
            (is (some #(= :archive-missing (:type %)) (:findings (verify-result env))))))))))

(defn- erasure-after-archive
  [mode]
  (with-env mode
    (fn [env]
      (let [admin (:admin env)
            arch (:archive env)
            deleted ["S1-ann" "S1-file-content" "S1-comment" "S1-attachment-bytes" "S1-attachment-name" "S1-bk"
                     (b64 "S1-file-content")]]
        (jdbc/execute! admin ["SELECT wf.create_partition(date '2020-03-01')"])
        (deploy! env {"ut" user-task})
        (reset! (:clock env) (month-at "2020-03"))
        (let [a (ended-run! env "S1")
              b (ended-run! env "KEEP")]
          (reset! (:clock env) (Instant/now))
          (is (= 204 (first (api env :delete (str "/history/process-instance/" a)))))
          (seal! env)
          (testing "a deletion that waits for `clean` stops archiving"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"run `clean` first"
                                  (archive/archive! arch {:period "2020-03"}))))
          (archive/archive! arch {:period "2020-03" :allow-pending? true})
          (archive/drop! arch {:period "2020-03"})
          (seal! env)
          (testing "control: the export still holds the values"
            (is (seq (export-traces (:dir env) deleted))))
          (testing "clean rewrites the export"
            (let [pass (removal/run-once! (:removal env))]
              (is (pos? (:done pass)))
              (is (zero? (:failed pass))))
            (is (zero? (removal/pending (:removal env))))
            (is (= [] (export-traces (:dir env) deleted)))
            (is (= [] (traces admin deleted)))
            (is (seq (export-traces (:dir env) ["KEEP-ann" "KEEP-comment"])) "other history stays")
            (is (= 2 (:revision (archive/state arch "2020-03")))))
          (testing "the rewritten export and the log verify"
            (let [r (export/check-full {:dir (:dir env) :ring (:ring env)} "2020-03"
                                       (:manifest-hash (archive/state arch "2020-03")))]
              (is (:ok r) (pr-str (:findings r))))
            (seal! env)
            (is (= [] (verify-errors env))))
          (testing "restoring brings back only what was kept"
            (archive/restore! arch {:period "2020-03"})
            (is (= [] (traces admin deleted)))
            (is (= 200 (first (api env :get (str "/history/process-instance/" b)))))
            (is (= 404 (first (api env :get (str "/history/process-instance/" a)))))
            (seal! env)
            (is (= [] (verify-errors env)))
            (when (= :purge mode)
              (is (zero? (scalar admin "SELECT COUNT(*) FROM wf.events WHERE stream_id = ?" (parse-uuid a))))
              (is (= 1 (scalar admin "SELECT COUNT(*) FROM wf.events WHERE type = 'stream/purged'"))))
            (proj/rebuild! admin {})
            (is (= [] (traces admin deleted)))))))))

(deftest erasure-reaches-the-export
  (when (some #{:postgres} (test-db/kinds))
    (doseq [mode [:erase :purge]]
      (testing (name mode) (erasure-after-archive mode)))))
