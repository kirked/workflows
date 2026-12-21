;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.auth.support
  "A local OIDC issuer and fake local accounts."
  (:require [buddy.core.keys :as keys]
            [buddy.sign.jws :as jws]
            [charred.api :as json]
            [ring.adapter.jetty :as jetty])
  (:import (java.security KeyPairGenerator)
           (java.util Base64)))

(defn key-pair
  [kid]
  (let [kp (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 2048)))]
    {:kid kid :public (.getPublic kp) :private (.getPrivate kp)}))

(defn sign
  [{:keys [kid private]} claims]
  (jws/sign (json/write-json-str claims) private {:alg :rs256 :header {:kid kid}}))

(defn b64
  [^String s]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.getBytes s "UTF-8")))

(defn basic
  [user password]
  (str "Basic " (.encodeToString (Base64/getEncoder) (.getBytes (str user ":" password) "UTF-8"))))

(defn- jwk
  [{:keys [kid public]}]
  (assoc (update-keys (keys/public-key->jwk public) name) "kid" kid "use" "sig"))

(defn issuer
  "{:url :keys (atom of key pairs) :fetches (atom of JWKS request count) :stop fn}"
  [& pairs]
  (let [ks      (atom (vec pairs))
        fetches (atom 0)
        url     (promise)
        server  (jetty/run-jetty
                 (fn [{:keys [uri]}]
                   (let [body (case uri
                                "/.well-known/openid-configuration" {"issuer" @url "jwks_uri" (str @url "/jwks")}
                                "/jwks" (do (swap! fetches inc) {"keys" (map jwk @ks)})
                                nil)]
                     (if body
                       {:status 200 :headers {"Content-Type" "application/json"} :body (json/write-json-str body)}
                       {:status 404})))
                 {:host "127.0.0.1" :port 0 :join? false})]
    (deliver url (str "http://127.0.0.1:" (.getLocalPort (first (.getConnectors server)))))
    {:url @url :keys ks :fetches fetches :stop #(.stop server)}))

(defn accounts
  "`db` is an atom of {user-id {:password :revision :groups :locked?}}."
  [db verifications]
  {:verify-password (fn [u p]
                      (swap! verifications inc)
                      (let [a (get @db u)]
                        (when (and a (not (:locked? a)) (= p (:password a)))
                          {:user-id u :revision (:revision a)})))
   :user-groups     (fn [u] (get-in @db [u :groups] []))
   :user-exists?    (fn [u] (contains? @db u))
   :user-revision   (fn [u] (get-in @db [u :revision]))})
