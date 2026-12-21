;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.connectors
  "http-connector (DESIGN 5.6). Inputs url, method, headers, payload; result statusCode, response,
   headers. Any status is a result: only a request that gets no response throws. Retries are the job
   executor's. A circuit breaker and a concurrency limit are kept per host:port. Each hop resolves
   its host once and refuses private addresses unless allowed (wf.http.outbound)."
  (:require [clojure.string :as str]
            [diehard.bulkhead :as bulkhead]
            [diehard.circuit-breaker :as breaker]
            [diehard.core :as dh]
            [wf.http.outbound :as outbound])
  (:import (dev.failsafe CircuitBreakerOpenException TimeoutExceededException)
           (java.net URI URL)))

(def ^:private defaults
  {:timeout-ms 20000 :max-concurrent 10 :failure-threshold 5 :delay-ms 30000
   :max-response-bytes 10485760 :block-private? true :allow-private [] :max-redirects 5})

(defn connectors
  "Instance from the :connectors config. :http opts: :allowed-hosts (nil allows any; entries are
   host, host:port or *.domain), :block-private? (refuse hosts that resolve to loopback, private,
   link-local, metadata or other reserved addresses; default true), :allow-private (host names,
   *.domain, IPs or CIDRs exempt from that), :max-redirects, :timeout-ms (per request),
   :max-concurrent, :failure-threshold, :delay-ms (open circuit), :max-response-bytes (a larger
   response fails). :resolver (host to addresses) replaces DNS, for tests."
  [{opts :http}]
  {:http (merge defaults opts)
   :hosts (atom {})})

(defn- fail
  ([msg] (fail msg nil))
  ([msg cause]
   (throw (ex-info (str "http-connector: " msg) {:type :connector/failed} cause))))

(defn- port
  [^URI u]
  (let [p (.getPort u)]
    (cond (not= -1 p) p
          (= "https" (str/lower-case (.getScheme u))) 443
          :else 80)))

(defn- allowed?
  [allowed ^URI u]
  (or (nil? allowed)
      (let [host (str/lower-case (.getHost u))]
        (boolean
         (some (fn [entry]
                 (let [[_ h p] (re-matches #"(\[[^\]]*\]|[^:]*)(?::(\d+))?" (str/lower-case entry))]
                   (and h
                        (or (nil? p) (= (parse-long p) (port u)))
                        (if (str/starts-with? h "*.")
                          (str/ends-with? host (subs h 1))
                          (= h host)))))
               allowed)))))

(defn- target
  "The checked URI of url."
  ^URI [{:keys [allowed-hosts]} url]
  (let [u (try (URI. url) (catch Exception _ (fail "invalid url")))]
    (when-not (and (#{"http" "https"} (some-> (.getScheme u) str/lower-case))
                   (.getHost u)
                   ;; URI and URL must agree on the host that was checked
                   (= (.getHost u) (.getHost (URL. url))))
      (fail "url must be an absolute http or https url"))
    (when-not (allowed? allowed-hosts u)
      (fail (str "host " (.getHost u) ":" (port u) " is not in the allowed hosts")))
    u))

(defn- host-state
  [{:keys [hosts] opts :http} k]
  (-> (swap! hosts update k
             #(or % (delay {:bulkhead (bulkhead/bulkhead {:concurrency (:max-concurrent opts)})
                            :breaker (breaker/circuit-breaker
                                      {:failure-threshold (:failure-threshold opts)
                                       :delay-ms (:delay-ms opts)
                                       :fail-if (fn [r e] (boolean (or e (some-> r :status (>= 500)))))})})))
      (get k)
      deref))

(defn- send!
  [{opts :http :as c} ^URI u request]
  (let [k (str (str/lower-case (.getHost u)) ":" (port u))
        {bh :bulkhead cb :breaker} (host-state c k)
        ms (:timeout-ms opts)]
    (try
      (dh/with-bulkhead {:bulkhead bh :max-wait-ms ms}
        (dh/with-circuit-breaker cb
          (dh/with-timeout {:timeout-ms ms :interrupt? true}
            (outbound/request (merge (select-keys opts [:timeout-ms :block-private? :allow-private :resolver])
                                     request
                                     {:url (str u) :max-bytes (:max-response-bytes opts)})))))
      (catch CircuitBreakerOpenException e (fail (str "circuit breaker open for " k) e))
      (catch TimeoutExceededException e (fail (str "request to " k " timed out after " ms " ms") e))
      (catch Exception e
        (cond
          (= :connector/failed (:type (ex-data e))) (throw e)
          (:bulkhead (ex-data e)) (fail (str "too many concurrent requests to " k) e)
          :else (fail (str "request to " k " failed: " (or (ex-message e) (.getName (class e)))) e))))))

(defn- redirect
  "The next [uri request] when the response is one to follow (GET and HEAD, or 303), else nil."
  [^URI u {:keys [method] :as request} {:keys [status headers]}]
  (when-let [location (get headers "location")]
    (when (or (= 303 status)
              (and (#{301 302 307 308} status) (#{:get :head} method)))
      (let [next-uri (.resolve u (str location))
            same? (= [(.getScheme u) (.getHost u) (port u)]
                     [(.getScheme next-uri) (.getHost next-uri) (port next-uri)])
            request (cond-> request
                      (and (= 303 status) (not= :head method)) (-> (assoc :method :get) (dissoc :body))
                      (not same?) (update :headers
                                          #(into {} (remove (fn [[h _]]
                                                              (#{"authorization" "cookie" "proxy-authorization"}
                                                               (str/lower-case h))))
                                                 %)))]
        [next-uri request]))))

(defn- request-of
  [{:strs [url method headers payload]}]
  (when-not (and (string? url) (not (str/blank? url))) (fail "input url is required"))
  (when-not (and (string? method) (not (str/blank? method))) (fail "input method is required"))
  (when-not (outbound/valid-method? method) (fail "input method is invalid"))
  (when-not (or (nil? headers) (map? headers)) (fail "input headers must be a map"))
  (when-not (or (nil? payload) (string? payload)) (fail "input payload must be a string"))
  [url (cond-> {:method (keyword (str/lower-case method))
                :headers (into {} (keep (fn [[k v]] (when (some? v) [(name k) (str v)]))) headers)}
         payload (assoc :body payload))])

(defn- http-connector
  [{opts :http :as c} input]
  (let [[url request] (request-of input)]
    (loop [u (target opts url) request request hops 0]
      (let [{:keys [status body headers] :as response} (send! c u request)]
        (if-let [[next-uri request] (redirect u request response)]
          (if (< hops (:max-redirects opts))
            (recur (target opts (str next-uri)) request (inc hops))
            (fail "too many redirects"))
          {:statusCode status
           :response body
           :headers (into {} (keep (fn [[k v]]
                                     (when-not (str/starts-with? k ":")
                                       [k (if (string? v) v (str/join ", " v))])))
                          headers)})))))

(defn call
  "Runs one :connector :invoke request."
  [c {:keys [id input]}]
  (if (= "http-connector" id)
    (http-connector c input)
    (throw (ex-info (str "unsupported connector " id) {:type :connector/unsupported :id id}))))

(defn invoke-handler
  "Wraps a command service :invoke-handler to run connector requests. On an asyncBefore step
   (:resumed?) the throw carries :run, to be called outside the transaction, as for detached
   handlers; elsewhere the request runs inside it."
  [c other]
  (fn [{:keys [kind resumed?] :as invoke} ctx]
    (cond
      (not= :connector kind) (other invoke ctx)
      resumed? (throw (ex-info "connector runs outside the transaction"
                               {:type :command/detached :run #(call c invoke)}))
      :else (call c invoke))))
