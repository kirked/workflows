;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.identity.password
  "Password hashes (DESIGN 9.1): bcrypt+sha512 through buddy, and Camunda 7's salted SHA-512,
   which the caller replaces on the first successful check."
  (:require [buddy.hashers :as hashers]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util Base64)))

(def ^:private alg :bcrypt+sha512)
(def ^:private camunda-prefix "camunda$sha512$")

(defn encode
  [password]
  (hashers/derive password {:alg alg}))

(defn camunda-hash
  "Stored form of a Camunda ACT_ID_USER PWD_ ({SHA-512}base64) and SALT_, or nil when the
   algorithm is not SHA-512."
  [pwd salt]
  (when-let [[_ digest] (re-matches #"\{SHA-512\}([A-Za-z0-9+/=]+)" (str pwd))]
    (str camunda-prefix salt "$" digest)))

(defn- camunda-valid?
  [password stored]
  (let [s (subs stored (count camunda-prefix))
        i (str/last-index-of s "$")
        salted (str password (subs s 0 i))
        actual (.digest (MessageDigest/getInstance "SHA-512")
                        (.getBytes salted StandardCharsets/UTF_8))]
    (MessageDigest/isEqual actual (.decode (Base64/getDecoder) (subs s (inc i))))))

(def ^:private dummy (delay (encode "no such account")))

(defn check
  "{:valid bool :upgrade? bool}. A nil hash is checked against a dummy, so that unknown accounts
   cost the same time."
  [password stored]
  (cond
    (nil? stored) (do (hashers/verify password @dummy {:limit #{alg}}) {:valid false})
    (str/starts-with? stored camunda-prefix) {:valid (camunda-valid? password stored)
                                              :upgrade? true}
    :else (let [{:keys [valid update]} (hashers/verify password stored {:limit #{alg}})]
            {:valid (boolean valid) :upgrade? (boolean update)})))
