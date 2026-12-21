;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.seal-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [wf.audit.anchor :as anchor]
            [wf.audit.chain :as chain]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.config :as config]
            [wf.schema.config :as schema])
  (:import (java.nio.file Files)
           (java.time Instant)))

(defn- h
  [n]
  (chain/sha256 (.getBytes (str n))))

(def ^:private heads
  [[(parse-uuid "00000000-0000-7000-8000-000000000002") 7 (h 2)]
   [(parse-uuid "00000000-0000-7000-8000-000000000001") 3 (h 1)]
   [(parse-uuid "ffffffff-0000-7000-8000-000000000001") 1 (h 3)]])

(deftest heads-round-trip
  (let [bs (seal/heads->bytes heads)]
    (is (= (* 3 seal/head-size) (alength bs)))
    (testing "sorted by unsigned stream id"
      (is (= [3 7 1] (map second (seal/bytes->heads bs)))))
    (is (nil? (seal/bytes->heads (byte-array 51))))))

(deftest seal-hash-binds-fields
  (let [base {:seal-id 1 :last-event-id 10 :root (h :r) :prev-hash nil}
        hx (seal/seal-hash base)]
    (is (= 32 (alength hx)))
    (is (java.util.Arrays/equals hx (seal/seal-hash (assoc base :prev-hash chain/genesis)))
        "first seal links to zero bytes")
    (doseq [m [{:seal-id 2} {:last-event-id 11} {:root (h :x)} {:prev-hash (h :p)}]]
      (is (not (java.util.Arrays/equals hx (seal/seal-hash (merge base m)))) (pr-str m)))))

(deftest build-signs-and-links
  (let [kp (keys/generate)
        ring (keys/from-pair "k1" kp)
        s1 (seal/build ring nil 5 heads (Instant/now))
        s2 (seal/build ring {:seal_id 1 :hash (:hash s1)} 9 heads (Instant/now))]
    (is (= 1 (:seal-id s1)))
    (is (= 2 (:seal-id s2)))
    (is (= :ok (keys/check ring "k1" 1 (:hash s1) (:signature s1))))
    (is (java.util.Arrays/equals ^bytes (:hash s1) ^bytes (:prev-hash s2)))
    (is (java.util.Arrays/equals ^bytes (chain/merkle-root heads) ^bytes (:root s1)))))

(deftest key-rotation-and-expiry
  (let [k1 (keys/generate) k2 (keys/generate)
        r1 (keys/from-pair "k1" k1)
        s (seal/build r1 nil 5 heads (Instant/now))
        r2 (-> (keys/from-pair "k2" k2) (keys/trust "k1" (.getPublic k1)))]
    (is (= :ok (keys/check r2 "k1" 1 (:hash s) (:signature s))) "old key stays trusted")
    (is (= :ok (keys/check (keys/trust r2 "k1" (.getPublic k1) :until-seal 1) "k1" 1 (:hash s) (:signature s))))
    (is (= :key-expired (keys/check (keys/trust r2 "k1" (.getPublic k1) :until-seal 0) "k1" 1 (:hash s) (:signature s))))
    (is (= :unknown-key (keys/check (keys/from-pair "k2" k2) "k1" 1 (:hash s) (:signature s))))
    (is (= :bad-signature (keys/check r2 "k2" 1 (:hash s) (:signature s))))
    (let [sig (aclone ^bytes (:signature s))]
      (aset-byte sig 0 (byte (bit-xor 1 (aget sig 0))))
      (is (= :bad-signature (keys/check r2 "k1" 1 (:hash s) sig))))))

(deftest pem-keys-load-from-config
  (let [kp (keys/generate)
        dir (Files/createTempDirectory "wf-keys" (make-array java.nio.file.attribute.FileAttribute 0))
        priv (io/file (.toFile dir) "k9.key")
        pub (io/file (.toFile dir) "k9.pem")]
    (spit priv (keys/private->pem (.getPrivate kp)))
    (spit pub (keys/public->pem (.getPublic kp)))
    (let [ring (keys/key-ring {:signing {:key-id "k9" :private-key-file (str priv)}
                               :trusted-keys-dir (str (.toFile dir))})
          s (seal/build ring nil 5 heads (Instant/now))]
      (is (= :ok (keys/check (keys/verifying ring) "k9" 1 (:hash s) (:signature s))))
      (is (nil? (:signing (keys/verifying ring)))))
    (testing "the signing id must be trusted"
      (is (thrown? clojure.lang.ExceptionInfo
                   (keys/key-ring {:signing {:key-id "other" :private-key (slurp priv)}}))))
    (testing "bad key text never echoes the key"
      (let [e (try (keys/key-ring {:signing {:key-id "k9" :private-key "-----BEGIN PRIVATE KEY-----\nQUJD\n-----END PRIVATE KEY-----"}
                                   :trusted-keys {"k9" {:public-key (slurp pub)}}})
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (not (re-find #"QUJD" (str (ex-message e) (pr-str (ex-data e))))))))))

(defn- tmp-file
  []
  (doto (java.io.File/createTempFile "wf-anchor" ".jsonl") (.delete) (.deleteOnExit)))

(defn- rec
  [ring prev n]
  (anchor/record (seal/build ring prev (* 10 n) heads (Instant/parse "2026-01-01T00:00:00Z"))))

(deftest file-anchor-appends-and-chains
  (let [f (tmp-file)
        a (anchor/file f)
        ring (keys/from-pair "k1" (keys/generate))
        s1 (seal/build ring nil 10 heads (Instant/now))
        s2 (seal/build ring {:seal_id 1 :hash (:hash s1)} 20 heads (Instant/now))]
    (is (nil? (anchor/latest a)))
    (anchor/append! a (anchor/record s1))
    (anchor/append! a (anchor/record s2))
    (anchor/append! a (anchor/record s1))
    (is (= [1 2] (map (comp :seal-id :record) (anchor/read-all a))) "append is idempotent by seal id")
    (is (= 2 (:seal-id (anchor/latest a))))
    (is (every? #(nil? (:error %)) (anchor/read-all a)))
    (testing "edited line"
      (let [lines (vec (line-seq (io/reader f)))]
        (spit f (str (clojure.string/replace (first lines) "\"last-event-id\":10" "\"last-event-id\":11") "\n"
                     (second lines) "\n"))
        (is (= [nil :line-chain] (map :error (anchor/read-all a))))))
    (testing "garbage line"
      (spit f "not json\n")
      (is (= [:unreadable] (map :error (anchor/read-all a)))))))

(deftest memory-anchor
  (let [a (anchor/memory)
        ring (keys/from-pair "k1" (keys/generate))
        s1 (seal/build ring nil 10 heads (Instant/now))]
    (anchor/append! a (anchor/record s1))
    (anchor/append! a (anchor/record s1))
    (is (= 1 (count (anchor/read-all a))))))

(deftest anchor-kinds
  (is (satisfies? anchor/Anchor (anchor/open {:kind :memory})))
  (is (thrown? clojure.lang.ExceptionInfo (anchor/open {:kind :file})))
  (is (thrown? clojure.lang.ExceptionInfo (anchor/open {:kind :s3}))))

(deftest config-rules
  (let [local (config/load-config :local)]
    (is (:enabled? (:audit/seals local)))
    (is (not (:enabled? (:audit/seals (config/load-config :test))))))
  (testing "commit to signed seal stays under two minutes by default"
    (let [d (:audit/seals (config/load-config :local))
          interval (or (:interval-ms d) 60000)
          wait (or (:wait-ms d) 5000)]
      (is (< (+ interval wait) 120000))))
  (let [base {:db/kind :postgres :db/url "jdbc:postgresql://db/wf" :auth/mode :direct
              :http {:adapter 'wf.http.jetty/start :host "h" :port 1}
              :history/deletion {:mode :hide} :history/ttl {:enforce? false}}
        problems (fn [seals profile] (schema/cross-checks profile (assoc base :audit/seals seals)))
        ok {:enabled? true :signing {:key-id "k" :private-key "x"} :anchor {:kind :file :path "a"}}]
    (is (empty? (problems ok :prod)))
    (is (empty? (problems {:enabled? false} :prod)))
    (is (seq (problems (assoc ok :interval-ms 115000) :prod)) "interval plus wait over 2 minutes")
    (is (seq (problems (dissoc ok :signing) :prod)))
    (is (seq (problems (assoc ok :anchor {:kind :memory}) :prod)))
    (is (seq (problems (assoc ok :dev-key? true) :prod)))
    (is (empty? (problems {:enabled? true :dev-key? true :anchor {:kind :memory}} :local)))
    (is (nil? (schema/explain (assoc base :http {:adapter 'a/b :host "h" :port 1} :audit/seals ok))))
    (is (= "***" (get-in (config/redact (assoc base :audit/seals ok)) [:audit/seals :signing :private-key])))))
