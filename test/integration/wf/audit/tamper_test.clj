;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.tamper-test
  "Sealing under concurrent, held and rolled back writers, key rotation, and detection of direct
   changes to sealed events, seals and the anchor, on H2 and, with Docker, PostgreSQL 16 (writers
   and the sealer run as wf_service; tampering as the owner)."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [next.jdbc.transaction]
            [wf.audit.anchor :as anchor]
            [wf.audit.chain :as chain]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.audit.sealer :as sealer]
            [wf.audit.verify :as verify]
            [wf.authz.context :as authz]
            [wf.http.authz :as http-authz]
            [wf.http.routes :as routes]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.seals :as store]
            [wf.store.test-db :as test-db])
  (:import (com.zaxxer.hikari HikariConfig HikariDataSource)
           (java.sql Connection)
           (java.time Instant LocalDate)
           (java.time.temporal ChronoUnit)
           (java.util.concurrent CountDownLatch TimeUnit)))

(def ^:private period (LocalDate/now))

(defn- service-ds
  ^HikariDataSource [cfg]
  (if (= :postgres (:db/kind cfg))
    (let [c (HikariConfig.)]
      (.setJdbcUrl c (:db/url cfg))
      (.setUsername c (:db/user cfg))
      (.setPassword c (:db/password cfg))
      (.setMaximumPoolSize c 16)
      (.setConnectionInitSql c "SET ROLE wf_service")
      (HikariDataSource. c))
    (datasource/open (assoc cfg :db/pool {:max-size 16}))))

(defn- with-env
  "Calls (f env) on a fresh database. env: :ds (service role), :admin, :kind, :st, :ring, :anchor
   and :heads, an atom of stream id to [seq hash]."
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)
        cfg (cond-> cfg (= :h2 kind) (update :db/url str ";LOCK_TIMEOUT=60000"))]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (service-ds cfg)]
          (f {:kind kind :ds ds :admin admin :st (events/store kind)
              :ring (keys/from-pair "k1" (keys/generate))
              :anchor (anchor/memory)
              :heads (atom {})})))
      (finally (stop)))))

(defn- run-kinds
  [f]
  (doseq [kind (test-db/kinds)]
    (testing (name kind) (with-env kind f))))

;;; Writers

(defn- now-us
  ^Instant []
  (.truncatedTo (Instant/now) ChronoUnit/MICROS))

(defn- event-for
  [[sq h] sid]
  (chain/chain-event h {:type :job/completed :version 1 :data {:job-id (random-uuid)}
                        :stream/kind :run :stream/id sid :seq (inc sq) :op-id (random-uuid)
                        :subject-id nil :actor nil :at (now-us) :recorded-at (now-us)
                        :root-id nil :tenant-id nil}))

(defn- write!
  "Inserts `n` events to each stream in transaction `tx`; returns {sid [seq hash]} to record once
   the transaction commits."
  [env tx sids n]
  (reduce (fn [local sid]
            (reduce (fn [local _]
                      (let [e (event-for (get local sid (get @(:heads env) sid [0 nil])) sid)
                            stored (events/insert-event! (:st env) tx period e)]
                        (assoc local sid [(:seq stored) (:hash stored)])))
                    local (range n)))
          {} sids))

(defn- append!
  "One command's events in a transaction of its own, as the command service does it. A throw
   inside rolls back and records nothing."
  [env sids n]
  (let [r (events/call-with-commit-lock
           (:st env)
           (fn []
             (jdbc/with-transaction [tx (:ds env)]
               (events/txid! (:st env) tx)
               (write! env tx sids n))))]
    (swap! (:heads env) merge r)
    r))

(defn- held-writer
  "A command that draws event ids and then waits. Returns (fn release [:commit | :rollback])."
  [env sids n]
  (let [ready (CountDownLatch. 1)
        decision (promise)
        result (future
                 (events/call-with-commit-lock
                  (:st env)
                  (fn []
                    (jdbc/with-transaction [tx (:ds env)]
                      (events/txid! (:st env) tx)
                      (let [r (write! env tx sids n)]
                        (.countDown ready)
                        (if (= :commit @decision)
                          (swap! (:heads env) merge r)
                          (.rollback ^Connection tx)))))))]
    (.await ready 10 TimeUnit/SECONDS)
    (fn [d] (deliver decision d) @result)))

(defn- seal!
  [env & [wait-ms]]
  (seal/seal-once! (assoc (select-keys env [:ds :kind :ring]) :wait-ms (or wait-ms 300))))

(defn- anchor!
  [env]
  (seal/anchor-pending! (select-keys env [:ds :kind :anchor])))

(defn- check
  [env & [opts]]
  (verify/verify (select-keys env [:ds :kind :ring :anchor]) (or opts {})))

(defn- types
  [r]
  (set (map :type (:findings r))))

(defn- q
  [db sql & ps]
  (jdbc/execute! db (into [sql] ps) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- ids
  [& xs]
  (mapv #(parse-uuid (format "00000000-0000-7000-8000-%012x" %)) xs))
(def ^:private sa (first (ids 10)))
(def ^:private sb (first (ids 11)))
(def ^:private sc (first (ids 12)))
(def ^:private sd (first (ids 13)))

(defn- seeded
  "Three anchored seals: streams a b c (3 events each); a b d (2 each); a (2). In all a has 7
   events, b 5, c 3 and d 2."
  [env]
  (append! env [sa sb sc] 3)
  (is (= :sealed (:status (seal! env))))
  (append! env [sa sb sd] 2)
  (is (= :sealed (:status (seal! env))))
  (append! env [sa] 2)
  (is (= :sealed (:status (seal! env))))
  (anchor! env)
  env)

;;; Sealing

(deftest seals-chain-and-verify
  (run-kinds
   (fn [env]
     (is (= :idle (:status (seal! env))) "nothing to seal")
     (seeded env)
     (is (= :idle (:status (seal! env))))
     (let [seals (q (:admin env) "SELECT seal_id, prev_hash FROM wf.seals ORDER BY seal_id")
           r (check env)]
       (is (= [1 2 3] (map :seal_id seals)))
       (is (nil? (:prev_hash (first seals))))
       (is (:ok r) (pr-str r))
       (is (= {:seals 3 :streams 4 :events 17 :unsealed-events 0 :through-seal 3}
              (select-keys r [:seals :streams :events :unsealed-events :through-seal])))
       (is (empty? (:findings r)))
       (is (= 3 (count (anchor/read-all (:anchor env))))))
     (testing "events after the last seal are counted, not flagged"
       (append! env [sc] 1)
       (let [r (check env)]
         (is (:ok r))
         (is (= 1 (:unsealed-events r)))))
     (testing "status"
       (let [s (seal/status (assoc (select-keys env [:ds :kind :anchor]) :clock now-us))]
         (is (= 3 (get-in s [:last-seal :seal-id])))
         (is (= 1 (:unsealed-events s)))
         (is (= 0 (get-in s [:anchor :lag]))))))))

;;; Late commits and rolled back writers

(defn- event-id-of
  [env sid sq]
  (:event_id (first (q (:admin env) "SELECT event_id FROM wf.events WHERE stream_id = ? AND seq = ?" sid sq))))

(deftest late-commit-is-sealed-with-its-neighbours
  (run-kinds
   (fn [env]
     (append! env [sa] 1)
     (let [release (held-writer env [sb] 1)]
       (append! env [sc] 1)
       (testing "an older transaction still open defers sealing, even though a later id committed"
         (is (= :deferred (:status (seal! env 200)))))
       (is (= 2 (:count (store/unsealed (:st env) (:ds env) 0))) "the held event is invisible")
       (release :commit))
     (is (< (event-id-of env sb 1) (event-id-of env sc 1)) "the late commit has the lower id")
     (let [r (seal! env)]
       (is (= :sealed (:status r)))
       (is (>= (:last-event-id (:seal r)) (event-id-of env sc 1))))
     (let [r (check env)]
       (is (:ok r) (pr-str r))
       (is (= 3 (:events r)))
       (is (zero? (:unsealed-events r)))))))

(deftest rolled-back-writer-does-not-block-or-leave-a-hole
  (run-kinds
   (fn [env]
     (append! env [sa] 1)
     (let [release (held-writer env [sb] 2)]
       (append! env [sc] 1)
       (is (= :deferred (:status (seal! env 200))))
       (release :rollback))
     (is (= :sealed (:status (seal! env))) "sealing resumes once the writer has ended")
     (is (empty? (q (:admin env) "SELECT 1 FROM wf.events WHERE stream_id = ?" sb)))
     (is (:ok (check env)))
     (testing "a command that fails after drawing ids"
       (is (thrown? Exception
                    (events/call-with-commit-lock
                     (:st env)
                     #(jdbc/with-transaction [tx (:ds env)]
                        (events/txid! (:st env) tx)
                        (write! env tx [sd] 2)
                        (throw (Exception. "boom"))))))
       (append! env [sa] 1)
       (is (= :sealed (:status (seal! env))))
       (is (:ok (check env)))))))

(deftest concurrent-writers-and-sealer
  (run-kinds
   (fn [env]
     (let [streams (vec (apply ids (range 100 106)))
           stop (atom false)
           sealer-f (future
                      (loop [n 0]
                        (let [r (seal! env 500)
                              n (if (= :sealed (:status r)) (inc n) n)]
                          (if @stop n (do (Thread/sleep 5) (recur n))))))
           writers (doall
                    (for [sid streams]
                      (future
                        (dotimes [i 12]
                          (try (if (zero? (mod i 4))
                                 (events/call-with-commit-lock
                                  (:st env)
                                  #(jdbc/with-transaction [tx (:ds env)]
                                     (events/txid! (:st env) tx)
                                     (write! env tx [sid] 1)
                                     (throw (ex-info "rollback" {}))))
                                 (append! env [sid] (inc (mod i 3))))
                               (catch clojure.lang.ExceptionInfo _))
                          (Thread/sleep (long (rand-int 5)))))))]
       (run! deref writers)
       (reset! stop true)
       (is (pos? @sealer-f) "seals were taken while writers ran")
       (loop [i 0] (when (and (< i 5) (= :sealed (:status (seal! env)))) (recur (inc i))))
       (anchor! env)
       (let [r (check env)]
         (is (:ok r) (pr-str (take 5 (:findings r))))
         (is (zero? (:unsealed-events r)))
         (is (= (reduce + (map #(first (get @(:heads env) % [0])) streams)) (:events r))))))))

(deftest newest-open-writer-defers-sealing
  (run-kinds
   (fn [env]
     (append! env [sa] 1)
     (let [release (held-writer env [sb] 1)]
       (is (= :deferred (:status (seal! env 200))) "no later commit has completed yet")
       (release :commit))
     (is (= :sealed (:status (seal! env))))
     (is (:ok (check env))))))

(defn- stress-writer
  "One command per iteration, committed late or rolled back; ids are drawn well before commit."
  [env sid iterations]
  (future
    (dotimes [i iterations]
      (try (events/call-with-commit-lock
            (:st env)
            #(let [r (jdbc/with-transaction [tx (:ds env)]
                       (events/txid! (:st env) tx)
                       (let [r (write! env tx [sid] (inc (rand-int 3)))]
                         (Thread/sleep (long (rand-int 25)))
                         (when (zero? (mod (+ i (hash sid)) 4))
                           (throw (ex-info "rollback" {})))
                         r))]
               (swap! (:heads env) merge r)))
           (catch clojure.lang.ExceptionInfo _)))))

(deftest sealer-never-misses-a-late-commit-under-load
  (run-kinds
   (fn [env]
     (let [streams (vec (apply ids (range 200 204)))
           stop (atom false)
           bad (atom [])
           looped (fn [f]
                    (future (while (not @stop) (f) (Thread/sleep 1))))
           sealer-f (looped #(seal! env 2000))
           verifier-f (looped #(let [r (check env)]
                                 (when-not (:ok r) (swap! bad conj (take 3 (:findings r))))))
           writers (mapv #(stress-writer env % 80) streams)]
       (run! deref writers)
       (reset! stop true)
       (run! deref [sealer-f verifier-f])
       (is (empty? @bad) (pr-str (first @bad)))
       (loop [i 0] (when (and (< i 5) (= :sealed (:status (seal! env)))) (recur (inc i))))
       (let [r (check env)]
         (is (:ok r) (pr-str (take 5 (:findings r))))
         (is (zero? (:unsealed-events r)))
         (is (= (reduce + (map #(first (get @(:heads env) % [0])) streams)) (:events r))))))))

;;; Rotation

(deftest key-rotation
  (run-kinds
   (fn [env]
     (let [k2 (keys/generate)
           ring1 (:ring env)
           ring2 (keys/trust (keys/from-pair "k2" k2) "k1" (get-in ring1 [:trusted "k1" :public]))]
       (append! env [sa] 1) (seal! env)
       (append! env [sa] 1) (seal! env)
       (let [env2 (assoc env :ring ring2)]
         (append! env2 [sa] 1) (is (= :sealed (:status (seal! env2))))
         (append! env2 [sb] 1) (is (= :sealed (:status (seal! env2))))
         (anchor! env2)
         (is (= ["k1" "k1" "k2" "k2"] (map :key_id (q (:admin env) "SELECT key_id FROM wf.seals ORDER BY seal_id"))))
         (is (:ok (check env2)) "both keys verify")
         (testing "the old key retired after seal 2"
           (is (:ok (check (assoc env2 :ring (keys/trust ring2 "k1" (get-in ring1 [:trusted "k1" :public]) :until-seal 2))))))
         (testing "an exposed key, trusted only up to seal 1"
           (let [r (check (assoc env2 :ring (keys/trust ring2 "k1" (get-in ring1 [:trusted "k1" :public]) :until-seal 1)))]
             (is (not (:ok r)))
             (is (= [[2 :key-expired]] (map (juxt :seal-id :reason) (filter #(= :seal-signature-invalid (:type %)) (:findings r)))))))
         (testing "old key dropped from the ring"
           (let [r (check (assoc env2 :ring (keys/from-pair "k2" k2)))]
             (is (not (:ok r)))
             (is (= #{:unknown-key} (set (map :reason (filter #(= :seal-signature-invalid (:type %)) (:findings r))))))
             (is (contains? (types r) :anchor-forged)))))))))

;;; Tampering with sealed events

(defn- tampered
  "Verification after (f tx) made direct changes as the table owner; rolled back afterwards."
  [env f & [opts]]
  (jdbc/with-transaction [tx (:admin env) {:rollback-only true}]
    (f tx)
    (binding [next.jdbc.transaction/*nested-tx* :ignore]
      (check (assoc env :ds tx) opts))))

(defn- sql!
  [tx s & ps]
  (jdbc/execute! tx (into [s] ps)))

(defn- json-cast
  [env]
  (if (= :postgres (:kind env)) "CAST(? AS json)" "?"))

(defn- rewrite-stream!
  "Changes event `from-seq` of a stream and re-chains everything after it, as an attacker who
   recomputes hashes would."
  [env tx sid from-seq]
  (let [es (events/stream-events (:st env) tx period sid)]
    (reduce (fn [prev e]
              (let [e (cond-> e (= from-seq (:seq e)) (assoc :data {:job-id (random-uuid)}))]
                (if (< (:seq e) from-seq)
                  e
                  (let [n (chain/chain-event (:hash prev) e)]
                    (sql! tx (str "UPDATE wf.events SET data = " (json-cast env)
                                  ", data_salt = ?, data_hash = ?, prev_hash = ?, hash = ? WHERE stream_id = ? AND seq = ?")
                          (:data-json n) (:data-salt n) (:data-hash n) (:prev-hash n) (:hash n) sid (:seq e))
                    n))))
            nil es)))

(defn- raw-insert!
  [env tx event-id e]
  (sql! tx (str "INSERT INTO wf.events (period, event_id, stream_kind, stream_id, seq, root_id, subject_id,"
                " tenant_id, type, version, at, recorded_at, actor, op_id, data, data_salt, data_hash,"
                " prev_hash, hash) VALUES (?, ?, 'run', ?, ?, NULL, NULL, NULL, 'job/completed', 1, ?, ?, NULL, ?, "
                (json-cast env) ", ?, ?, ?, ?)")
        (java.sql.Date/valueOf period) event-id (:stream/id e) (:seq e)
        (.atOffset ^Instant (:at e) java.time.ZoneOffset/UTC) (.atOffset ^Instant (:recorded-at e) java.time.ZoneOffset/UTC)
        (:op-id e) (:data-json e) (:data-salt e) (:data-hash e) (:prev-hash e) (:hash e)))

(defn- seal-bound
  [env n]
  (:last_event_id (first (q (:admin env) "SELECT last_event_id FROM wf.seals WHERE seal_id = ?" n))))

(deftest tampering-with-events-is-detected
  (run-kinds
   (fn [env]
     (seeded env)
     (is (:ok (check env)))
     (let [on (fn [expected f & [opts]]
                (let [r (tampered env f opts)]
                  (is (not (:ok r)) (pr-str expected))
                  (is (every? (types r) expected) (str expected " in " (pr-str (types r))))
                  r))]
       (testing "update of data"
         (on [:chain-broken]
             #(sql! % (str "UPDATE wf.events SET data = " (json-cast env) " WHERE stream_id = ? AND seq = 2")
                    "{\"job-id\":\"11111111-1111-7111-8111-111111111111\"}" sa)))
       (testing "update of a hashed header field"
         (on [:chain-broken]
             #(sql! % "UPDATE wf.events SET at = ? WHERE stream_id = ? AND seq = 2"
                    (.atOffset (Instant/parse "2001-01-01T00:00:00Z") java.time.ZoneOffset/UTC) sb)))
       (testing "update with the chain recomputed to the end of the stream"
         (let [r (on [:seal-head-mismatch] #(rewrite-stream! env % sa 4))]
           (is (not (contains? (types r) :chain-broken)) "the chain alone looks fine")))
       (testing "delete in the middle"
         (on [:chain-broken] #(sql! % "DELETE FROM wf.events WHERE stream_id = ? AND seq = 3" sa)))
       (testing "truncated stream: last events removed"
         (on [:stream-truncated] #(sql! % "DELETE FROM wf.events WHERE stream_id = ? AND seq >= 6" sa))
         (on [:stream-truncated] #(sql! % "DELETE FROM wf.events WHERE stream_id = ? AND seq = 5" sb)))
       (testing "removed streams"
         (let [r (on [:stream-removed] #(sql! % "DELETE FROM wf.events WHERE stream_id = ?" sc))]
           (is (= [sc] (map :stream-id (filter #(= :stream-removed (:type %)) (:findings r))))))
         (on [:stream-removed] #(sql! % "DELETE FROM wf.events WHERE stream_id = ?" sd)))
       (testing "an event added to a sealed range"
         (let [e (event-for (get @(:heads env) sc) sc)]
           (on [:event-added] #(raw-insert! env % (seal-bound env 1) e)))
         (let [e (event-for [0 nil] (first (ids 200)))]
           (on [:event-added] #(raw-insert! env % (dec (seal-bound env 2)) e))))
       (testing "events added after the last seal are not yet detectable"
         (let [e (event-for (get @(:heads env) sc) sc)
               r (tampered env #(raw-insert! env % (inc (seal-bound env 3)) e))]
           (is (:ok r))
           (is (= 1 (:unsealed-events r)))))
       (testing "reordered by seq"
         (on [:chain-broken]
             #(do (sql! % "UPDATE wf.events SET seq = 1004 WHERE stream_id = ? AND seq = 4" sa)
                  (sql! % "UPDATE wf.events SET seq = 4 WHERE stream_id = ? AND seq = 5" sa)
                  (sql! % "UPDATE wf.events SET seq = 5 WHERE stream_id = ? AND seq = 1004" sa))))
       (testing "reordered by event id, within a seal and across seals"
         (let [swap (fn [tx s1 s2]
                      (let [i1 (event-id-of env sa s1) i2 (event-id-of env sa s2)]
                        (sql! tx "UPDATE wf.events SET event_id = -1 WHERE stream_id = ? AND seq = ?" sa s1)
                        (sql! tx "UPDATE wf.events SET event_id = ? WHERE stream_id = ? AND seq = ?" i1 sa s2)
                        (sql! tx "UPDATE wf.events SET event_id = ? WHERE stream_id = ? AND seq = ?" i2 sa s1)))]
           (on [:event-order] #(swap % 1 2))
           (on [:event-order] #(swap % 3 4))))
       (testing "an event moved to another seal's range by its id"
         (on [:stream-truncated]
             #(sql! % "UPDATE wf.events SET event_id = ? WHERE stream_id = ? AND seq = 3"
                    (inc (seal-bound env 1)) sa)))
       (testing "erased contents without a deletion event"
         (on [:erased-without-deletion]
             #(sql! % "UPDATE wf.events SET data = NULL, data_salt = NULL WHERE stream_id = ? AND seq = 2" sb)))
       (testing "nothing above changed the database"
         (is (:ok (check env))))))))

(deftest tampering-with-seals-and-anchor
  (run-kinds
   (fn [env]
     (seeded env)
     (let [on (fn [expected f & [opts]]
                (let [r (tampered env f opts)]
                  (is (not (:ok r)) (pr-str expected))
                  (is (every? (types r) expected) (str expected " in " (pr-str (types r))))
                  r))
           attacker (keys/generate)
           other-sig (fn [tx n sign-with key-id]
                       (let [h (:hash (first (store/list-seals (:st env) tx (dec n))))
                             ring (keys/from-pair key-id sign-with)
                             [_ sig] (keys/sign ring h)]
                         (sql! tx "UPDATE wf.seals SET signature = ?, key_id = ? WHERE seal_id = ?" sig key-id n)))]
       (testing "replaced signatures"
         (on [:seal-signature-invalid]
             #(sql! % "UPDATE wf.seals SET signature = ? WHERE seal_id = 2" (byte-array (repeat 64 1))))
         (on [:seal-signature-invalid] #(other-sig % 2 attacker "k1"))
         (let [r (on [:seal-signature-invalid] #(other-sig % 2 attacker "attacker"))]
           (is (= [:unknown-key] (map :reason (filter #(= :seal-signature-invalid (:type %)) (:findings r)))))))
       (testing "edited seal fields"
         (on [:seal-hash-mismatch] #(sql! % "UPDATE wf.seals SET last_event_id = last_event_id + 1 WHERE seal_id = 2"))
         (on [:seal-root-mismatch :seal-hash-mismatch]
             #(sql! % "UPDATE wf.seals SET root = ? WHERE seal_id = 1" (byte-array 32)))
         (on [:seal-heads-malformed]
             #(sql! % "UPDATE wf.seals SET heads = ? WHERE seal_id = 1" (byte-array 51))))
       (testing "removed seals"
         (on [:seal-missing] #(sql! % "DELETE FROM wf.seals WHERE seal_id = 3"))
         (on [:seal-gap :seal-missing] #(sql! % "DELETE FROM wf.seals WHERE seal_id = 2"))
         (on [:seal-missing] #(sql! % "DELETE FROM wf.seals"))
         (testing "without the anchor the last seals can be removed unnoticed"
           (is (:ok (tampered env #(sql! % "DELETE FROM wf.seals WHERE seal_id = 3") {:anchor? false})))))
       (testing "history rewritten and resealed by someone holding the signing key"
         (let [reseal (fn [tx]
                        (rewrite-stream! env tx sa 4)
                        (let [bounds (map :last-event-id (store/list-seals (:st env) tx))]
                          (sql! tx "DELETE FROM wf.seals WHERE seal_id > 1")
                          (doseq [bound (rest bounds)]
                            (let [prev (store/last-seal (:st env) tx)
                                  heads (store/range-heads (:st env) tx (:last_event_id prev) bound)
                                  s (seal/build (:ring env) prev bound heads (now-us))]
                              (store/insert-seal! (:st env) tx s)))))]
           (is (:ok (tampered env reseal {:anchor? false})) "the database alone cannot tell")
           (on [:anchor-mismatch] reseal)))
       (testing "attacker's own key throughout"
         (let [bounds (mapv #(seal-bound env %) [1 2 3])]
           (on [:anchor-mismatch :seal-signature-invalid]
               (fn [tx]
                 (sql! tx "DELETE FROM wf.seals")
                 (let [ring (keys/from-pair "k1" attacker)]
                   (loop [prev nil, from 0, [b & more] bounds]
                     (when b
                       (let [s (seal/build ring prev b (store/range-heads (:st env) tx from b) (now-us))]
                         (store/insert-seal! (:st env) tx s)
                         (recur {:seal_id (:seal-id s) :hash (:hash s)} b more)))))))))))))

(defn- file-env
  [env]
  (let [f (doto (java.io.File/createTempFile "wf-anchor" ".jsonl") (.delete) (.deleteOnExit))
        env (assoc env :anchor (anchor/file f))]
    (anchor! env)
    [env f]))

(deftest forged-anchor-is-detected
  (run-kinds
   (fn [env0]
     (seeded env0)
     (let [[env f] (file-env env0)
           lines (vec (line-seq (io/reader f)))
           write! (fn [ls] (spit f (str (str/join "\n" ls) "\n")))
           restore! #(write! lines)
           flip (fn [s] (str/replace-first s #"\"hash\":\"(.)" (fn [[_ ch]] (str "\"hash\":\"" (if (= ch "a") "b" "a")))))
           on (fn [expected ls]
                (write! ls)
                (let [r (check env)]
                  (is (not (:ok r)) (pr-str expected))
                  (is (every? (types r) expected) (str expected " in " (pr-str (types r))))
                  r))]
       (is (:ok (check env)))
       (testing "edited record"
         (on [:anchor-forged :anchor-line-chain-broken :anchor-mismatch] [(first lines) (flip (second lines)) (nth lines 2)])
         (on [:anchor-line-chain-broken] [(first lines) (str/replace (second lines) "\"created-at\":\"" "\"created-at\":\"1") (nth lines 2)]))
       (testing "removed and reordered records"
         (on [:anchor-gap :anchor-line-chain-broken] [(first lines) (nth lines 2)])
         (on [:anchor-line-chain-broken] [(first lines) (nth lines 2) (second lines)])
         (on [:anchor-gap] [(second lines) (nth lines 2)]))
       (testing "a record appended without the signing key"
         (let [a-ring (keys/from-pair "k1" (keys/generate))
               forged (-> (anchor/record (seal/build a-ring {:seal_id 3 :hash (:hash (peek (store/list-seals (:st env) (:ds env))))}
                                                     (+ 100 (seal-bound env 3)) [[sa 1 (byte-array 32)]] (now-us))))]
           (restore!)
           (anchor/append! (:anchor env) forged)
           (let [r (check env)]
             (is (not (:ok r)))
             (is (every? (types r) [:anchor-forged :seal-missing])))))
       (testing "a whole anchor rebuilt with another key"
         (let [ring (keys/from-pair "k1" (keys/generate))
               alien (anchor/file (doto (java.io.File/createTempFile "wf-alien" ".jsonl") (.delete) (.deleteOnExit)))]
           (doseq [s (store/list-seals (:st env) (:ds env))]
             (let [h (:hash s)
                   [_ sig] (keys/sign ring h)]
               (anchor/append! alien (anchor/record (assoc s :signature sig)))))
           (let [r (check (assoc env :anchor alien))]
             (is (not (:ok r)))
             (is (contains? (types r) :anchor-forged))
             (is (contains? (types r) :anchor-mismatch)))))
       (testing "a truncated tail is lag, which the sealer repairs"
         (write! (take 2 lines))
         (let [r (check env)]
           (is (:ok r))
           (is (= [:anchor-lag] (map :type (:findings r)))))
         (anchor! env)
         (is (empty? (:findings (check env)))))))))

;;; Scope

(deftest scopes
  (run-kinds
   (fn [env]
     (seeded env)
     (testing "stream scope"
       (is (:ok (tampered env #(sql! % "DELETE FROM wf.events WHERE stream_id = ? AND seq = 5" sb)
                          {:stream-id sa})))
       (is (not (:ok (tampered env #(sql! % "DELETE FROM wf.events WHERE stream_id = ? AND seq = 5" sb)
                               {:stream-id sb})))))
     (testing "from a seal on"
       (let [cut #(sql! % "DELETE FROM wf.events WHERE stream_id = ? AND seq = 3" sc)]
         (is (not (:ok (tampered env cut))))
         (is (:ok (tampered env cut {:from-seal 2 :anchor? false})))
         (is (= 2 (:events (check env {:from-seal 3}))))
         (is (:ok (check env {:from-seal 3})))))
     (testing "an incremental scan sees a rewritten chain through the head of a later seal"
       (is (not (:ok (tampered env #(rewrite-stream! env % sa 3) {:from-seal 3})))))
     (testing "period"
       (is (:ok (check env {:period period})))))))

;;; Prevention

(deftest ^:docker service-role-cannot-alter-the-log
  (when (some #{:postgres} (test-db/kinds))
    (with-env :postgres
      (fn [env]
        (seeded env)
        (doseq [s ["UPDATE wf.events SET type = 'x'" "DELETE FROM wf.events"
                   "UPDATE wf.seals SET key_id = 'x'" "DELETE FROM wf.seals"]]
          (is (thrown-with-msg? Exception #"permission denied" (jdbc/execute! (:ds env) [s])) s))))))

;;; Job, status and HTTP

(defn- await-until
  [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (pred)
          (when (< (System/currentTimeMillis) end) (Thread/sleep 25) (recur))))))

(deftest sealer-job-seals-promptly-and-verifies-on-schedule
  (run-kinds
   (fn [env]
     (let [svc (sealer/start! (select-keys env [:ds :kind :ring :anchor])
                              {:interval-ms 100 :wait-ms 200
                               :verify {:enabled? true :interval-ms 150 :full-interval-ms 100}})]
       (try
         (append! env [sa] 2)
         (let [t0 (System/currentTimeMillis)]
           (is (await-until #(= 1 (get-in (sealer/status svc) [:last-seal :seal-id])) 5000))
           (is (< (- (System/currentTimeMillis) t0) 5000) "commit to signed seal"))
         (is (await-until #(zero? (get-in (sealer/status svc) [:anchor :lag] 1)) 5000))
         (is (await-until #(some-> (sealer/status svc) :verify :ok) 5000) "scheduled verify ran")
         (testing "scheduled verification notices a change"
           (append! env [sb] 1)
           (is (await-until #(= 2 (get-in (sealer/status svc) [:last-seal :seal-id])) 5000))
           (jdbc/execute! (:admin env) ["DELETE FROM wf.events WHERE stream_id = ?" sb])
           (is (await-until #(false? (some-> (sealer/status svc) :verify :ok)) 5000)))
         (finally (sealer/stop! svc)))))))

(deftest http-status
  (run-kinds
   (fn [env]
     (seeded env)
     (let [svc (sealer/start! (select-keys env [:ds :kind :ring :anchor]) {:interval-ms 50000})
           handler (routes/handler {:sealer svc})
           get! (fn [path qs] (handler {:request-method :get :uri path :query-string qs
                                        :headers {"accept" "application/json"} :scheme :http
                                        :server-name "localhost" :server-port 80}))]
       (try
         (let [r (get! "/api/status/seals" nil)
               body (json/read-json (:body r))]
           (is (= 200 (:status r)))
           (is (= 3 (get-in body ["last-seal" "seal-id"])))
           (is (= "k1" (get body "signing-key-id")))
           (is (not (str/includes? (:body r) "PRIVATE"))))
         (let [r (get! "/api/status/seals" "verify=true")
               body (json/read-json (:body r))]
           (is (= true (get-in body ["verification" "ok"]))))
         (is (= 400 (:status (get! "/api/status/seals" "verify=true&stream=nope"))))
         (testing "no Prometheus endpoint; metrics go through OpenTelemetry"
           (is (= 404 (:status (get! "/api/status/metrics" nil)))))
         (testing "disabled"
           (let [r ((routes/handler {}) {:request-method :get :uri "/api/status/seals"
                                         :headers {"accept" "application/json"} :scheme :http
                                         :server-name "localhost" :server-port 80})]
             (is (= {"enabled" false} (json/read-json (:body r))))))
         (finally (sealer/stop! svc)))))))

(deftest status-routes-need-system-read
  (let [policy (http-authz/entry "/api/status/seals" :get)]
    (is (fn? policy))
    (is (nil? (http-authz/entry "/api/status/metrics" :get)))
    (is (nil? (policy {} {})) "no principal bound: allowed")
    (binding [authz/*authz* {:principal {:user-id "nobody" :groups []} :rules []}]
      (is (thrown? clojure.lang.ExceptionInfo (policy {} {}))))))
