;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.session
  "The UI keeps no server-side sessions: a payload is sealed (JWE, A256GCM) into cookies, split
   when it is too long for one. Also the single-flight cache for token refresh."
  (:require [buddy.sign.jwe :as jwe]
            [charred.api :as json]
            [clojure.string :as str])
  (:import (java.security MessageDigest SecureRandom)
           (java.util Base64)
           (java.util.concurrent ConcurrentHashMap)
           (java.util.function Function Predicate)))

(def key-bytes 32)

(def ^:private chunk-size 3800)

;; together under the header limit set for the adapter
(def max-chunks 6)

(defn random-bytes
  ^bytes [n]
  (let [b (byte-array n)]
    (.nextBytes (SecureRandom.) b)
    b))

(defn b64url
  [^bytes b]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) b))

(defn random-token
  []
  (b64url (random-bytes 32)))

(defn sha256
  ^bytes [^String s]
  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))

(defn decode-key
  "The bytes of a base64 key, or nil unless it decodes to key-bytes bytes."
  [s]
  (when (string? s)
    (try (let [k (.decode (Base64/getDecoder) (str/trim s))]
           (when (= key-bytes (alength k)) k))
         (catch IllegalArgumentException _ nil))))

(defn keyring
  "Seals with :key and also opens what :old-keys sealed. Without a :key a throwaway one is made."
  [{signing :key :keys [old-keys]}]
  (let [current (if signing
                  (or (decode-key signing) (throw (ex-info "Invalid session key" {})))
                  (random-bytes key-bytes))]
    {:current current
     :all (into [current] (keep decode-key) old-keys)}))

(defn seal
  "payload as a token usable only for that purpose."
  [{:keys [current]} purpose payload]
  (jwe/encrypt (.getBytes ^String (json/write-json-str (assoc payload :use purpose)) "UTF-8")
               current
               {:alg :dir :enc :a256gcm :zip true}))

(defn unseal
  "The payload of a token sealed for that purpose, or nil if it was not."
  [{:keys [all]} purpose token]
  (when token
    (some (fn [k]
            (try
              (let [payload (json/read-json (String. ^bytes (jwe/decrypt token k {:alg :dir :enc :a256gcm}) "UTF-8")
                                            :key-fn keyword)]
                (when (= purpose (:use payload)) (dissoc payload :use)))
              (catch Exception _ nil)))
          all)))

(defn cookies
  "Cookie name to value, from the request."
  [req]
  (into {}
        (for [part (str/split (get-in req [:headers "cookie"] "") #";")
              :let [[k v] (str/split (str/trim part) #"=" 2)]
              :when v]
          [k v])))

(defn set-cookie
  [cookie value {:keys [max-age]}]
  (str cookie "=" value "; Path=/" (when max-age (str "; Max-Age=" max-age))
       "; Secure; HttpOnly; SameSite=Lax"))

(defn- chunk-names
  [all cookie]
  (filter #(re-matches (re-pattern (str (java.util.regex.Pattern/quote cookie) "_\\d+")) %) (keys all)))

(defn read-split
  "The value written by write-split, or nil."
  [req cookie]
  (let [all (cookies req)
        [_ n head] (re-matches #"(\d)~(.*)" (get all (str cookie "_0") ""))]
    (when n
      (let [n (parse-long n)
            parts (cons head (for [i (range 1 n)] (get all (str cookie "_" i))))]
        (when (and (<= 1 n max-chunks) (every? some? parts))
          (apply str parts))))))

(defn write-split
  "Set-Cookie headers holding value, also removing parts the request has beyond them. Throws if
   the value needs more than max-chunks cookies."
  [req cookie value opts]
  (let [parts (mapv #(apply str %) (partition-all chunk-size value))
        n (count parts)
        _ (when (> n max-chunks) (throw (ex-info "Session too large" {:length (count value)})))
        written (into {} (for [i (range n)]
                           [(str cookie "_" i) (cond->> (parts i) (zero? i) (str n "~"))]))]
    (concat (for [[k v] (sort written)] (set-cookie k v opts))
            (for [k (chunk-names (cookies req) cookie)
                  :when (not (written k))]
              (set-cookie k "" {:max-age 0})))))

(defn clear-split
  [req cookie]
  (for [k (distinct (cons (str cookie "_0") (chunk-names (cookies req) cookie)))]
    (set-cookie k "" {:max-age 0})))

;;; single flight

(defn flights
  []
  (ConcurrentHashMap.))

(defn- purge
  [^ConcurrentHashMap m now hold-ms]
  (.removeIf (.values m)
             (reify Predicate
               (test [_ {:keys [done]}]
                 (boolean (some-> @done (+ hold-ms) (< now)))))))

(defn single-flight
  "Runs f once per key: callers that arrive while it runs, or within hold-ms after, get its
   result. A result with :retry is not held. f must not throw."
  [^ConcurrentHashMap m clock-ms hold-ms k f]
  (purge m (clock-ms) hold-ms)
  (let [done (atom nil)
        fresh {:done done
               :result (delay (let [r (f)]
                                (reset! done (clock-ms))
                                r))}
        entry (.computeIfAbsent m k (reify Function (apply [_ _] fresh)))
        result @(:result entry)]
    (when (:retry result) (.remove m k entry))
    result))

(defn held
  "The finished result for key, if it is still held."
  [^ConcurrentHashMap m k]
  (when-let [{:keys [done result]} (.get m k)]
    (when @done @result)))
