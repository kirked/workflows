;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.auth.jwt
  "Verification of bearer tokens."
  (:require [buddy.sign.jws :as jws]
            [charred.api :as json]
            [clojure.string :as str]
            [wf.auth.jwks :as jwks])
  (:import (java.util Base64)))

(def algorithms
  "Asymmetric only: `none` and the HMAC family can never be allowed."
  #{:rs256 :rs384 :rs512 :ps256 :ps384 :ps512 :es256 :es384 :es512})

(defn- invalid
  [reason]
  (throw (ex-info "Invalid token" {::reason reason})))

(defn- header
  [token]
  (try
    (let [[h] (str/split token #"\." 2)]
      (json/read-json (String. (.decode (Base64/getUrlDecoder) ^String h) "UTF-8")))
    (catch Exception _ (invalid :malformed))))

(defn- signed-claims
  [token key alg]
  (try
    (json/read-json (String. ^bytes (jws/unsign token key {:alg alg}) "UTF-8"))
    (catch Exception _ (invalid :signature))))

(defn verify
  "Claims (string keys) of a valid token, else throws ex-info with ::reason."
  [{:keys [keys issuer audience skew clock] allowed :algorithms} token]
  (let [h   (header token)
        alg (some-> (get h "alg") str/lower-case keyword)
        _   (when-not (and (algorithms alg) (contains? (set allowed) alg)) (invalid :alg))
        _   (when (get h "crit") (invalid :crit))
        k   (or (jwks/find-key keys (get h "kid")) (invalid :unknown-key))
        _   (when-not (and (= (:kty k) (if (str/starts-with? (name alg) "es") "EC" "RSA"))
                           (or (nil? (:alg k)) (= (:alg k) (get h "alg"))))
              (invalid :alg))
        {:strs [iss aud exp nbf] :as claims} (signed-claims token (:key k) alg)
        now (quot (clock) 1000)]
    (when-not (= iss issuer) (invalid :iss))
    (when-not (if (sequential? aud) (some #{audience} aud) (= aud audience)) (invalid :aud))
    (when-not (and (number? exp) (< (- now skew) exp)) (invalid :exp))
    (when-not (or (nil? nbf) (and (number? nbf) (<= nbf (+ now skew)))) (invalid :nbf))
    claims))
