;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.audit.keys
  "Ed25519 keys for signing seals, with rotation (DESIGN 6.5, Q4).
   A key ring has one signing key and any number of trusted public keys by id. Rotating means
   signing with a new id while keeping the old public key trusted. A trusted key may carry
   :until-seal, the last seal it may have signed, which limits what an exposed key can forge.
   Private keys are never logged or returned by anything here."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.security KeyFactory KeyPair KeyPairGenerator PrivateKey PublicKey Signature)
           (java.security.spec PKCS8EncodedKeySpec X509EncodedKeySpec)
                      (java.util Base64)))

(set! *warn-on-reflection* true)

(defn generate
  "A new Ed25519 key pair (tests, development key)."
  ^KeyPair []
  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519")))

(defn- pem->der
  ^bytes [^String pem]
  (.decode (Base64/getMimeDecoder)
           (-> pem
               (str/replace #"-----(BEGIN|END)[^-]*-----" "")
               (str/replace #"\s+" ""))))

(defn- der->pem
  ^String [label ^bytes der]
  (str "-----BEGIN " label "-----\n"
       (.encodeToString (Base64/getMimeEncoder 64 (.getBytes "\n")) der)
       "\n-----END " label "-----\n"))

(defn private->pem
  [^PrivateKey k]
  (der->pem "PRIVATE KEY" (.getEncoded k)))
(defn public->pem
  [^PublicKey k]
  (der->pem "PUBLIC KEY" (.getEncoded k)))

(defn- factory
  ^KeyFactory []
  (KeyFactory/getInstance "Ed25519"))

(defn parse-private
  ^PrivateKey [^String pem]
  (try (.generatePrivate (factory) (PKCS8EncodedKeySpec. (pem->der pem)))
       (catch Exception _ (throw (ex-info "Signing key is not an Ed25519 PKCS8 PEM" {})))))

(defn parse-public
  ^PublicKey [^String pem]
  (try (.generatePublic (factory) (X509EncodedKeySpec. (pem->der pem)))
       (catch Exception _ (throw (ex-info "Public key is not an Ed25519 X509 PEM" {})))))

(defn- text-of
  [{:keys [pem file]} what]
  (cond pem pem
        file (try (slurp (io/file file))
                  (catch Exception _ (throw (ex-info (str "Cannot read " what " file") {:file (str file)}))))))

(defn- trusted-entry
  [id {:keys [public-key public-key-file until-seal]}]
  (let [pem (text-of {:pem public-key :file public-key-file} "public key")]
    (when-not pem (throw (ex-info "Trusted key has no public key" {:key-id id})))
    (cond-> {:public (parse-public pem)}
      until-seal (assoc :until-seal until-seal))))

(defn- dir-keys
  "Public keys in `dir`, one `<id>.pem` or `<id>.pub` file each."
  [dir]
  (into {}
        (for [^java.io.File f (some-> dir io/file .listFiles)
              :let [n (.getName f)]
              :when (re-matches #".+\.(pem|pub)" n)]
          [(str/replace n #"\.(pem|pub)$" "") {:public (parse-public (slurp f))}])))

(defn key-ring
  "Builds a key ring from the :audit/seals configuration:
     :signing      {:key-id id :private-key pem | :private-key-file path}
     :trusted-keys {id {:public-key pem | :public-key-file path, :until-seal n}}
     :trusted-keys-dir  directory of `<id>.pem` public keys
   The signing key's id must be trusted too, so that its seals verify. Returns
   {:signing {:key-id :private} (nil when only verifying), :trusted {id {:public :until-seal}}}."
  [{:keys [signing trusted-keys trusted-keys-dir]}]
  (let [trusted (merge (dir-keys trusted-keys-dir)
                       (into {} (map (fn [[id m]] [id (trusted-entry id m)])) trusted-keys))
        pem (when signing (text-of {:pem (:private-key signing) :file (:private-key-file signing)}
                                   "signing key"))
        priv (some-> pem parse-private)
        id (:key-id signing)]
    (when (and signing (not (and id priv)))
      (throw (ex-info "Signing needs :key-id and a private key" {:key-id id})))
    (when (and priv (not (trusted id)))
      (throw (ex-info "The signing key id must also be listed in :trusted-keys" {:key-id id})))
    (cond-> {:trusted trusted}
      priv (assoc :signing {:key-id id :private priv}))))

(defn from-pair
  "A key ring signing with `kp` as `id` (tests, development key)."
  ([id kp] (from-pair id kp nil))
  ([id ^KeyPair kp opts]
   {:signing {:key-id id :private (.getPrivate kp)}
    :trusted {id (merge {:public (.getPublic kp)} opts)}}))

(defn trust
  "Ring with `public` added under `id`."
  [ring id ^PublicKey public & {:as opts}]
  (assoc-in ring [:trusted id] (merge {:public public} opts)))

(defn verifying
  "Ring without the signing key."
  [ring]
  (dissoc ring :signing))

(defn sign
  "Ed25519 signature of `bs` by the signing key, as [key-id bytes]."
  [ring ^bytes bs]
  (let [{:keys [key-id ^PrivateKey private]} (or (:signing ring)
                                                 (throw (ex-info "No signing key configured" {})))
        s (doto (Signature/getInstance "Ed25519") (.initSign private) (.update bs))]
    [key-id (.sign s)]))

(defn signing-key-id
  [ring]
  (get-in ring [:signing :key-id]))

(defn check
  "Is `sig` over `bs` valid for key `key-id` as the signature of seal `seal-id`? Returns :ok or one
   of :unknown-key :key-expired :bad-signature."
  [ring key-id seal-id ^bytes bs ^bytes sig]
  (if-let [{:keys [^PublicKey public until-seal]} (get-in ring [:trusted key-id])]
    (cond
      (and until-seal (> (long seal-id) (long until-seal))) :key-expired
      (try (let [s (doto (Signature/getInstance "Ed25519") (.initVerify public) (.update bs))]
             (.verify s sig))
           (catch Exception _ false))
      :ok
      :else :bad-signature)
    :unknown-key))
