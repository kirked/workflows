;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.identity-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.audit.chain :as chain]
            [wf.identity.password :as password]
            [wf.projection :as proj]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.events :as events]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db]
            [wf.system :as system])
  (:import (java.security MessageDigest)
           (java.time Instant LocalDate)
           (java.util Base64)))

(defmacro ^:private with-db [[ds kind] & body]
  `(let [[cfg# stop#] (test-db/fresh-db ~kind)]
     (try
       (with-open [~ds (datasource/open cfg#)]
         (migrate/migrate! ~kind ~ds)
         ~@body)
       (finally (stop#)))))

(defn- norm
  [x]
  (cond (instance? java.sql.Array x) (vec (.getArray ^java.sql.Array x))
        (instance? java.sql.Timestamp x) (.toInstant ^java.sql.Timestamp x)
        (instance? java.time.OffsetDateTime x) (.toInstant ^java.time.OffsetDateTime x)
        :else x))

(defn- dump
  [ds]
  (into {}
        (for [t ["identities" "memberships" "access_rules"]]
          [t (set (for [r (jdbc/execute! ds [(str "SELECT * FROM wf." t)]
                                         {:builder-fn rs/as-unqualified-lower-maps})]
                    (update-vals r norm)))])))

(defn- event-rows
  [ds]
  (jdbc/execute! ds ["SELECT stream_id, CAST(data AS varchar) AS data, actor FROM wf.events
                      ORDER BY event_id"]
                 {:builder-fn rs/as-unqualified-lower-maps}))

(defn- failure-type
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- camunda-hash
  [pw salt]
  (password/camunda-hash
   (str "{SHA-512}" (.encodeToString (Base64/getEncoder)
                                     (.digest (MessageDigest/getInstance "SHA-512")
                                              (.getBytes (str pw salt) "UTF-8"))))
   salt))

(defn- hash-of
  [ds id]
  (:password_hash (jdbc/execute-one! ds ["SELECT password_hash FROM wf.identities
                                          WHERE kind = 'user' AND identity_id = ?" id]
                                     {:builder-fn rs/as-unqualified-lower-maps})))

(defn- suite
  [kind]
  (with-db [ds kind]
    (let [now (atom (Instant/parse "2026-05-01T10:00:00Z"))
          later! (fn [s] (swap! now #(.plusSeconds ^Instant % s)))
          svc (identity/service {:ds ds :kind kind :clock #(deref now)
                                 :lockout {:max-attempts 4}})]
      (testing "seeding happens once and later changes stay"
        (is (true? (identity/seed! svc)))
        (is (= (set (map first identity/starting-groups))
               (set (map :identity_id (jdbc/execute! ds ["SELECT identity_id FROM wf.identities"]
                                                     {:builder-fn rs/as-unqualified-lower-maps})))))
        (identity/delete-group! svc "wf-viewer")
        (is (false? (identity/seed! svc)))
        (is (nil? (identity/get-group svc "wf-viewer"))))

      (testing "rules of the starting groups"
        (let [rs (identity/rules svc "nobody" ["wf-deployer"])]
          (is (= 4 (count rs)))
          (is (= {:type :grant :user-id nil :group-id "wf-deployer" :resource-type 9
                  :resource-id "*" :permissions #{:create :read}}
                 (first (filter #(= 9 (:resource-type %)) rs)))))
        (is (empty? (identity/rules svc "nobody" []))))

      (testing "users, groups, memberships"
        (identity/create-user! svc {:user-id "ann" :first-name "Ann" :password "pw-ann-1"}
                               {:actor "root"})
        (identity/create-group! svc {:group-id "sales" :name "Sales" :type "WORKFLOW"})
        (identity/add-membership! svc "ann" "sales")
        (identity/add-membership! svc "ann" "wf-user")
        (is (= ["sales" "wf-user"] (identity/user-groups svc "ann")))
        (is (identity/user-exists? svc "ann"))
        (is (not (identity/user-exists? svc "bob")))
        (is (nil? (identity/user-revision svc "bob")))
        (identity/update-user! svc "ann" {:email "ann@example.test"})
        (is (= ["Ann" "ann@example.test"]
               ((juxt :first-name :email) (identity/get-user svc "ann"))))
        (identity/update-group! svc "sales" {:name "Sales team"})
        (is (= ["Sales team" "WORKFLOW"] ((juxt :name :type) (identity/get-group svc "sales"))))
        (is (= :identity/exists (failure-type #(identity/create-user! svc {:user-id "ann"}))))
        (is (= :identity/exists (failure-type #(identity/add-membership! svc "ann" "sales"))))
        (is (= :identity/not-found (failure-type #(identity/add-membership! svc "ann" "nope"))))
        (is (= :identity/bad-request (failure-type #(identity/create-user! svc {:user-id "*"}))))
        (is (= :identity/bad-request
               (failure-type #(identity/create-user! svc {:user-id "x" :password ""})))))

      (testing "access rules"
        (let [r {:type :grant :user-id "ann" :group-id nil :resource-type 6 :resource-id "invoice"
                 :permissions #{:read :create-instance}}
              id (identity/create-rule! svc r)
              g (identity/create-rule! svc {:type :global :resource-type 5 :resource-id "*"
                                            :permissions #{:read}})]
          (is (= (assoc r :id id) (identity/get-rule svc id)))
          (is (= #{r {:type :global :user-id "*" :group-id nil :resource-type 5 :resource-id "*"
                      :permissions #{:read}}}
                 (set (identity/rules svc "ann" []))))
          (is (= :identity/exists (failure-type #(identity/create-rule! svc r))))
          (is (= :identity/bad-request
                 (failure-type #(identity/create-rule! svc (assoc r :group-id "sales")))))
          (identity/update-rule! svc id (assoc r :type :revoke :resource-id (str (random-uuid))))
          (is (= :revoke (:type (identity/get-rule svc id))))
          (identity/delete-rule! svc g)
          (is (nil? (identity/get-rule svc g)))))

      (testing "passwords and revisions"
        (let [{:keys [revision] :as ok} (identity/verify-password svc "ann" "pw-ann-1")]
          (is (= "ann" (:user-id ok)))
          (is (= revision (identity/user-revision svc "ann")))
          (identity/set-password! svc "ann" "pw-ann-2")
          (is (< revision (identity/user-revision svc "ann"))))
        (is (nil? (identity/verify-password svc "ann" "pw-ann-1")))
        (later! 3)
        (is (identity/verify-password svc "ann" "pw-ann-2"))
        (is (nil? (identity/verify-password svc "ghost" "x"))))

      (testing "imported Camunda hash is upgraded on first use"
        (identity/create-user! svc {:user-id "demo" :password-hash (camunda-hash "demo" "c2FsdA==")})
        (is (nil? (identity/verify-password svc "demo" "nope")))
        (later! 3)
        (let [rev (identity/user-revision svc "demo")]
          (is (identity/verify-password svc "demo" "demo"))
          (is (str/starts-with? (hash-of ds "demo") "bcrypt+sha512$"))
          (is (= rev (identity/user-revision svc "demo")))
          (is (identity/verify-password svc "demo" "demo"))))

      (testing "lockout grows, becomes permanent, and unlocks"
        (let [fail! #(identity/verify-password svc "ann" "wrong")
              ok #(identity/verify-password svc "ann" "pw-ann-2")]
          (fail!)
          (is (nil? (ok)) "locked for 3 s")
          (later! 3)
          (is (ok))
          (is (zero? (:failed-logins (identity/get-user svc "ann"))))
          (fail!) (later! 3) (fail!) (later! 5)
          (is (nil? (ok)) "second delay is 6 s")
          (later! 1)
          (fail!) (later! 12) (fail!)
          (later! 3600)
          (is (nil? (ok)))
          (is (:locked? (identity/get-user svc "ann")))
          (identity/unlock-user! svc "ann" {:actor "root"})
          (is (ok))
          (fail!)))

      (testing "parallel guesses cannot outrun the lock"
        (dorun (pmap (fn [_] (identity/verify-password svc "demo" "guess")) (range 8)))
        (is (= 1 (:failed-logins (identity/get-user svc "demo")))))

      (testing "create-admin restores the admin rules"
        (let [admin-rules #(set (identity/rules svc "x" ["wf-admin"]))
              before (admin-rules)]
          (identity/delete-group! svc "wf-admin")
          (doseq [r (jdbc/execute! ds ["SELECT access_rule_id FROM wf.access_rules
                                        WHERE group_id = 'wf-admin' AND resource_type IN ('user', 'task')"]
                                   {:builder-fn rs/as-unqualified-lower-maps})]
            (identity/delete-rule! svc (:access_rule_id r)))
          (is (= :created (identity/create-admin! svc "root" "pw-root")))
          (is (= before (set (filter #(= "wf-admin" (:group-id %)) (admin-rules)))))
          (is (= ["wf-admin"] (identity/user-groups svc "root")))
          (is (= :updated (identity/create-admin! svc "root" "pw-root-2")))
          (is (identity/verify-password svc "root" "pw-root-2"))))

      (testing "deleting a user and a group"
        (identity/create-rule! svc {:type :grant :user-id "root" :resource-type 2
                                    :resource-id "sales" :permissions #{:read}})
        (identity/delete-group! svc "sales")
        (is (= ["wf-user"] (identity/user-groups svc "ann")))
        (is (not-any? #(= "sales" (:resource-id %)) (identity/rules svc "root" [])))
        (identity/delete-user! svc "demo")
        (identity/create-user! svc {:user-id "demo" :password "again"})
        (identity/create-group! svc {:group-id "sales"}))

      (testing "events carry actors and no secrets, chained per stream"
        (let [rows (event-rows ds)]
          (is (some #(= "root" (:actor %)) rows))
          (is (not-any? #(re-find #"pw-|bcrypt|sha512|c2FsdA|again" (str (:data %))) rows))
          (doseq [sid (distinct (map :stream_id rows))]
            (is (:ok (chain/verify-stream
                      (events/stream-events (:store svc) ds (LocalDate/of 1970 1 1) sid)))))))

      (testing "rebuild gives identical rows, hashes and counters kept"
        (identity/verify-password svc "ann" "wrong")
        (let [before (dump ds)]
          (proj/rebuild! ds {})
          (is (= before (dump ds)))
          (doseq [sid (distinct (map :stream_id (event-rows ds)))]
            (proj/rebuild! ds {:stream-id sid}))
          (is (= before (dump ds)))
          (jdbc/execute! ds ["DELETE FROM wf.memberships"])
          (jdbc/execute! ds ["UPDATE wf.identities SET name = 'zzz'"])
          (jdbc/execute! ds ["UPDATE wf.access_rules SET resource_id = 'zzz'"])
          (proj/rebuild! ds {})
          (is (= before (dump ds))))))))

(deftest identity-h2 (suite :h2))

(deftest ^:docker identity-postgres (suite :postgres))

(deftest create-admin-command
  (let [file (java.io.File/createTempFile "wf-pw" ".txt")]
    (try
      (spit file "from-file\n")
      (is (= 0 (system/run ["create-admin" "boss" "--password-file" (str file)])))
      (is (= 0 (with-in-str "from-stdin\n" (system/run ["create-admin" "boss2"]))))
      (is (= 64 (system/run ["create-admin"])))
      (is (= :identity/bad-request
             (failure-type #(with-in-str "" (system/run ["create-admin" "boss3"])))))
      (finally (.delete file)))))
