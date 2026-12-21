;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns integration.wf.http.adapter-suite
  "Checks an adapter against the table in DESIGN.md section 3.4.
   An adapter under test is a map:
     :start     adapter start fn (symbol, so a child JVM can load it)
     :options   adapter options for the ordinary cases
     :idle      adapter options giving a short connection idle timeout (ms) as :idle-ms
     :features  set of :large-body, :client-gone"
  (:require [clojure.test :refer [is testing]]
            [wf.http.adapter :as adapter])
  (:import (java.io ByteArrayInputStream InputStream)
           (java.net InetSocketAddress Socket URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.time Duration)
           (java.util.concurrent CompletableFuture)))

(def gone-log (atom {}))

(defn- param
  [req k]
  (some->> (:query-string req) (re-find (re-pattern (str k "=([^&]*)"))) second))

(defn- zeros
  "Stream of n zero bytes that never holds more than one buffer."
  ^InputStream [n]
  (let [left (atom n)]
    (proxy [InputStream] []
      (read
        ([] (if (pos? @left) (do (swap! left dec) 0) -1))
        ([^bytes buf] (.read ^InputStream this buf 0 (alength buf)))
        ([^bytes buf off len]
         (let [k (min len @left)]
           (if (zero? k)
             -1
             (do (swap! left - k) k))))))))

(defn- drain
  [^InputStream in]
  (let [buf (byte-array 65536)]
    (loop [n 0]
      (let [r (.read in buf)]
        (if (neg? r) n (recur (+ n r)))))))

(defn test-handler
  [req]
  (case (:uri req)
    "/ping"  {:status 200 :body "pong"}
    "/wait"  (do (Thread/sleep (long (Long/parseLong (param req "ms"))))
                 {:status 200 :body "done"})
    "/count" {:status 200 :body (str (drain (:body req)))}
    "/big"   {:status 200 :headers {"Content-Type" "application/octet-stream"}
              :body (zeros (Long/parseLong (param req "n")))}
    "/gone"  (let [id (param req "id")]
               (if-let [gone? (:wf.http/client-gone? req)]
                 (loop [i 0]
                   (cond
                     (gone?)   (swap! gone-log assoc id :gone)
                     (< i 100) (do (Thread/sleep 50) (recur (inc i)))
                     :else     (swap! gone-log assoc id :timeout)))
                 (swap! gone-log assoc id :unsupported))
               {:status 200 :body "x"})
    "/read-gone" (do (try (drain (:body req))
                          (swap! gone-log assoc (param req "id") :read-failed)
                          (catch Exception _ (swap! gone-log assoc (param req "id") :read-failed)))
                     {:status 200 :body "x"})
    {:status 404 :body "?"}))

(defn client
  ^HttpClient []
  (-> (HttpClient/newBuilder)
      (.version java.net.http.HttpClient$Version/HTTP_1_1)
      (.connectTimeout (Duration/ofSeconds 10))
      .build))

(defn- req
  ^HttpRequest [port path & [publisher]]
  (let [b (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
              (.timeout (Duration/ofMinutes 5)))]
    (.build (if publisher (.POST b publisher) (.GET b)))))

(defn start!
  [{:keys [start options]} extra]
  (let [stop (adapter/start test-handler {:adapter start :host "127.0.0.1" :port 0
                                          :options (merge options extra)})]
    [stop (:port (meta stop))]))

(defmacro with-server [[port-sym adapter extra] & body]
  `(let [[stop# ~port-sym] (start! ~adapter ~extra)]
     (try ~@body (finally (stop#)))))

(defn- get-str
  [^HttpClient c port path]
  (let [r (.send c (req port path) (HttpResponse$BodyHandlers/ofString))]
    [(.statusCode r) (.body r) r]))

(defn- await-until
  [timeout-ms pred]
  (let [end (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (or (pred)
          (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(defn basic
  [adapter]
  (with-server [port adapter nil]
    (let [[status body r] (get-str (client) port "/ping")]
      (is (= [200 "pong"] [status body]))
      (when (:no-server-header (:features adapter))
        (is (nil? (.orElse (.firstValue (.headers r) "server") nil)))))))

(defn many-waiting
  "Many requests parked at once must not block a new one."
  [adapter]
  (let [n 1000]
    (with-server [port adapter {:concurrency-limit (+ n 100)}]
      (let [c      (client)
            ;; Ramp connects: a burst overflows the OS listen backlog (macOS caps it at 128).
            parked (doall (for [i (range n)]
                            (do (when (and (pos? i) (zero? (mod i 50))) (Thread/sleep 50))
                                (.sendAsync c (req port "/wait?ms=2000") (HttpResponse$BodyHandlers/ofString)))))
            t0     (System/nanoTime)]
        (Thread/sleep 500)
        (is (= [200 "pong"] (take 2 (get-str (client) port "/ping"))))
        (is (< (/ (- (System/nanoTime) t0) 1e9) 1.9) "probe answered while others wait")
        (is (every? #(= 200 (.statusCode ^java.net.http.HttpResponse (.get ^CompletableFuture %))) parked))))))

(defn long-wait
  "A request still running after the connection idle timeout is not cut off."
  [adapter]
  (let [idle (:idle-ms adapter)]
    (with-server [port adapter (:idle-options adapter)]
      (let [t0 (System/nanoTime)
            [status body] (get-str (client) port (str "/wait?ms=" (* 3 idle)))]
        (is (= [200 "done"] [status body]))
        (is (> (/ (- (System/nanoTime) t0) 1e6) (* 3 idle)))))))

(defn disconnects
  [adapter]
  (with-server [port adapter nil]
    (testing "client leaving during a wait"
      (with-open [s (Socket.)]
        (.connect s (InetSocketAddress. "127.0.0.1" (int port)) 5000)
        (doto (.getOutputStream s)
          (.write (.getBytes "GET /gone?id=a HTTP/1.1\r\nHost: x\r\n\r\n"))
          (.flush))
        (Thread/sleep 300))
      (if (contains? (:features adapter) :client-gone)
        (is (await-until 8000 #(= :gone (get @gone-log "a"))) "client-gone? turned true")
        (do (await-until 8000 #(get @gone-log "a"))
            (is (= :unsupported (get @gone-log "a"))))))
    (testing "client leaving mid-body (streaming servers only; others never start the handler)"
      (when (contains? (:features adapter) :large-body)
       (with-open [s (Socket.)]
        (.connect s (InetSocketAddress. "127.0.0.1" (int port)) 5000)
        (doto (.getOutputStream s)
          (.write (.getBytes "POST /read-gone?id=b HTTP/1.1\r\nHost: x\r\nContent-Length: 100000\r\n\r\nabc"))
          (.flush))
        (Thread/sleep 300))
       (is (await-until 8000 #(get @gone-log "b")) "handler notices the broken body")))
    (testing "client leaving after sending the whole body"
      (with-open [s (Socket.)]
        (.connect s (InetSocketAddress. "127.0.0.1" (int port)) 5000)
        (doto (.getOutputStream s)
          (.write (.getBytes "POST /gone?id=c HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc"))
          (.flush))
        (Thread/sleep 300))
      (when (contains? (:features adapter) :client-gone)
        (is (await-until 8000 #(= :gone (get @gone-log "c"))))))
    (testing "client still connected is not reported gone"
      (when (contains? (:features adapter) :client-gone)
        (let [f (.sendAsync (client) (req port "/gone?id=d") (HttpResponse$BodyHandlers/ofString))]
          (is (= 200 (.statusCode (.get f))))
          (is (= :timeout (get @gone-log "d"))))))
    (testing "server healthy afterwards"
      (is (= [200 "pong"] (take 2 (get-str (client) port "/ping")))))))

(defn large-bodies
  "Run in a child JVM with a small heap."
  [adapter]
  (let [n (* 1024 1024 1024)]
    (with-server [port adapter nil]
      (let [c (client)
            up (.send c (req port "/count"
                             (HttpRequest$BodyPublishers/fromPublisher
                              (HttpRequest$BodyPublishers/ofInputStream #(zeros n)) n))
                      (HttpResponse$BodyHandlers/ofString))
            down (.send c (req port (str "/big?n=" n))
                        (HttpResponse$BodyHandlers/ofInputStream))]
        (is (= (str n) (.body up)))
        (is (= n (with-open [in ^InputStream (.body down)] (drain in))))))))

(defn run-large-in-child-jvm
  "Spawn a JVM with a 64 MB heap that runs `large-bodies`; true if it succeeds."
  [adapter]
  (let [java (str (System/getProperty "java.home") "/bin/java")
        pb   (doto (ProcessBuilder. ^java.util.List
                                    [java "-Xmx64m" "-cp" (System/getProperty "java.class.path")
                                     "clojure.main" "-m" "integration.wf.http.adapter-suite"
                                     (pr-str adapter)])
               (.redirectErrorStream true))
        p    (.start pb)
        out  (slurp (.getInputStream p))]
    (when-not (zero? (.waitFor p))
      (println out))
    (zero? (.waitFor p))))

(defn -main
  [adapter-edn]
  (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
    (large-bodies (read-string adapter-edn))
    (let [{:keys [fail error]} @clojure.test/*report-counters*]
      (shutdown-agents)
      (System/exit (if (zero? (+ fail error)) 0 1)))))
