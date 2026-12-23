;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.api
  "The api function of the UI: a request map for the core's native /api to a response map.

   Request: {:method :get, :path \"/api/...\", :query {}, :body data, :headers {}}.
   Response: {:status :headers :body}. A failed call also has :error and :message, where :error
   is :invalid, :unauthenticated, :forbidden, :not-found, :conflict, :unavailable, :unreachable
   or :failed; without an answer there is no :status. EDN and JSON bodies are read; others stay
   byte arrays. With :raw? in the request a successful body is left as bytes whatever its type.
   fetch! and fetch-optional are for reads that a screen cannot do without."
  (:require [charred.api :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as mu])
  (:import (java.io ByteArrayInputStream)
           (java.net URI URLEncoder)
           (java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers
                          HttpResponse HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.time Duration Instant)
           (java.util.concurrent ExecutionException TimeUnit TimeoutException)))

(def ^:private errors
  {400 :invalid 401 :unauthenticated 403 :forbidden 404 :not-found 409 :conflict 413 :invalid 422 :invalid
   503 :unavailable})

(defn- encode
  [x]
  (URLEncoder/encode (str (if (keyword? x) (name x) x)) StandardCharsets/UTF_8))

(defn- query-string
  "A sequential value repeats the parameter; nil is left out."
  [query]
  (let [pairs (for [[k v] query
                    v (if (sequential? v) v [v])
                    :when (some? v)]
                (str (encode k) "=" (encode v)))]
    (when (seq pairs) (str/join "&" pairs))))

(defn- check-path
  [path]
  (when-not (and (str/starts-with? (str path) "/api/") (not (re-find #"[?#\s]|/\.\.?(/|$)" path)))
    (throw (ex-info "Not an API path" {:path path}))))

(defn- wire-headers
  [headers body]
  (cond-> (merge {"accept" "application/edn"}
                 (update-keys headers str/lower-case))
    (some? body) (assoc "content-type" "application/edn")))

(defn- write-edn
  ^bytes [x]
  (binding [*print-namespace-maps* false *print-length* nil *print-level* nil]
    (.getBytes (pr-str x) StandardCharsets/UTF_8)))

(defn- decode
  [content-type ^bytes body]
  (cond
    (or (nil? body) (zero? (alength body))) nil
    (str/starts-with? (str content-type) "application/edn")
    (edn/read-string {:readers {'inst #(Instant/parse %)} :default tagged-literal}
                     (String. body StandardCharsets/UTF_8))
    (str/starts-with? (str content-type) "application/json")
    (json/read-json (String. body StandardCharsets/UTF_8))
    :else body))

(defn- response
  [status headers ^bytes body raw?]
  (let [headers (update-keys headers str/lower-case)
        data (if (and raw? (< status 400)) body (decode (get headers "content-type") body))]
    (cond-> {:status status :headers headers :body data}
      (>= status 400)
      (assoc :error (get errors status :failed)
             :message (or (when (map? data) (or (:message data) (get data "message")))
                          (str "The server answered " status))))))

(defn- failed
  [error message e]
  (mu/log ::call-failed :mulog/level :error :error error :exception e)
  {:error error :message message})

(defn- body-bytes
  ^bytes [body]
  (cond
    (nil? body) nil
    (string? body) (.getBytes ^String body StandardCharsets/UTF_8)
    (bytes? body) body
    :else (with-open [in (io/input-stream body)] (.readAllBytes in))))

(defn in-memory
  "Calls the core's Ring handler directly, on the caller's thread and without a timeout."
  [core-handler]
  (fn api [{:keys [method path query body headers raw?]}]
    (check-path path)
    (try
      (let [resp (core-handler
                  (cond-> {:request-method method
                           :uri path
                           :scheme :http
                           :protocol "HTTP/1.1"
                           :server-name "localhost"
                           :server-port 0
                           :remote-addr "127.0.0.1"
                           :headers (wire-headers headers body)}
                    (seq query) (assoc :query-string (query-string query))
                    (some? body) (assoc :body (ByteArrayInputStream. (write-edn body)))))]
        (response (:status resp) (:headers resp) (body-bytes (:body resp)) raw?))
      (catch Exception e
        (failed :failed "The call to the server failed" e)))))

(defn http
  "Calls the core at :url over HTTP. :timeout-ms bounds the whole exchange, body included.
   Redirects are not followed."
  [{:keys [url timeout-ms] :or {timeout-ms 30000}}]
  (let [base (str/replace url #"/+$" "")
        client (-> (HttpClient/newBuilder)
                   (.connectTimeout (Duration/ofMillis timeout-ms))
                   (.followRedirects HttpClient$Redirect/NEVER)
                   (.build))]
    (fn api [{:keys [method path query body headers raw?]}]
      (check-path path)
      (let [uri (URI. (str base path (some->> (query-string query) (str "?"))))
            builder (-> (HttpRequest/newBuilder uri)
                        (.method (str/upper-case (name method))
                                 (if (some? body)
                                   (HttpRequest$BodyPublishers/ofByteArray (write-edn body))
                                   (HttpRequest$BodyPublishers/noBody))))
            _ (doseq [[k v] (wire-headers headers body)] (.header builder k v))
            sent (.sendAsync client (.build builder) (HttpResponse$BodyHandlers/ofByteArray))]
        (try
          (let [^HttpResponse resp (.get sent (long timeout-ms) TimeUnit/MILLISECONDS)]
            (response (.statusCode resp)
                      (into {} (for [[k vs] (.map (.headers resp))] [k (str/join ", " vs)]))
                      (.body resp)
                      raw?))
          (catch TimeoutException e
            (.cancel sent true)
            (failed :unreachable "The server did not answer in time" e))
          (catch ExecutionException e
            (failed :unreachable "The server cannot be reached" e))
          (catch InterruptedException e
            (.cancel sent true)
            (.interrupt (Thread/currentThread))
            (failed :failed "The call was interrupted" e))
          (catch Exception e
            (failed :failed "The server's answer cannot be read" e)))))))

(defn fetch!
  "The body of a GET, or ex-info with the response under ::failed."
  [api path query]
  (let [r (api {:method :get :path path :query query})]
    (if (:error r)
      (throw (ex-info (str (:message r)) {::failed r}))
      (:body r))))

(defn fetch-optional
  "As fetch!, but nil when the caller may not see it."
  [api path query]
  (let [r (api {:method :get :path path :query query})]
    (case (:error r)
      nil (:body r)
      (:forbidden :not-found) nil
      (throw (ex-info (str (:message r)) {::failed r})))))
