;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.rolling-upgrade-test
  "Two service nodes on one PostgreSQL behind a minimal in-JVM load balancer (raw sockets,
   one request per backend connection). Covers a rolling restart under steady load, the balancer's
   idle timeout against long polls, and whether a client disconnect reaches the backend."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.external :as external]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayOutputStream InputStream OutputStream)
           (java.net InetSocketAddress ServerSocket Socket SocketTimeoutException URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.time Duration)
           (java.util.concurrent ConcurrentLinkedQueue)
           (java.util.concurrent.atomic AtomicLong)))

(def ^:private model
  "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"roll\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">
    <startEvent id=\"s\"/>
    <serviceTask id=\"work\" camunda:type=\"external\" camunda:topic=\"roll\"/>
    <userTask id=\"after\"/>
    <sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"work\"/>
    <sequenceFlow id=\"f2\" sourceRef=\"work\" targetRef=\"after\"/>
  </process>
</definitions>")

;;; Load balancer

(defn- ascii
  ^bytes [^String s]
  (.getBytes s StandardCharsets/ISO_8859_1))

(defn- read-line*
  [^InputStream in]
  (let [b (ByteArrayOutputStream.)]
    (loop [prev -1]
      (let [c (.read in)]
        (cond
          (neg? c) nil
          (and (= c 10) (= prev 13)) (let [s (.toString b "ISO-8859-1")] (subs s 0 (dec (count s))))
          :else (do (.write b c) (recur c)))))))

(defn- read-request
  "Head lines (without hop headers) and body bytes of one request, or nil at EOF."
  [^InputStream in]
  (when-let [request-line (read-line* in)]
    (let [headers (loop [acc []]
                    (let [l (read-line* in)]
                      (if (or (nil? l) (str/blank? l)) acc (recur (conj acc l)))))
          len (or (some (fn [l] (let [[k v] (str/split l #":\s*" 2)]
                                  (when (= "content-length" (str/lower-case k)) (parse-long v))))
                        headers)
                  0)
          body (.readNBytes in (int len))]
      {:head (into [request-line]
                   (concat (remove #(re-find #"(?i)^(connection|keep-alive|upgrade|http2-settings):" %) headers)
                           ["Connection: close"]))
       :body body})))

(defn- write-status
  [^OutputStream out status text]
  (.write out (ascii (str "HTTP/1.1 " status " " text "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")))
  (.flush out))

(defn- backend-socket
  "A connection to a healthy backend, trying each once, round-robin; nil if none."
  [{:keys [healthy rr backends]}]
  (let [ports (vec (filter @healthy backends))
        n (count ports)
        start (.getAndIncrement ^AtomicLong rr)]
    (some (fn [i]
            (let [p (nth ports (mod (+ start i) n))]
              (try (doto (Socket.) (.connect (InetSocketAddress. "127.0.0.1" (int p)) 1000))
                   (catch java.io.IOException _ (swap! healthy disj p) nil))))
          (range n))))

(defn- serve-connection
  [{:keys [idle-ms propagate? stats] :as lb} ^Socket client]
  (try
    (let [in (.getInputStream client)
          out (.getOutputStream client)]
      (when-let [{:keys [head body]} (read-request in)]
        (if-let [^Socket be (backend-socket lb)]
          (try
            (.setSoTimeout be (int @idle-ms))
            (let [bout (.getOutputStream be)
                  bin (.getInputStream be)]
              (.write bout (ascii (str (str/join "\r\n" head) "\r\n\r\n")))
              (.write bout ^bytes body)
              (.flush bout)
              ;; after the request only a close can arrive from the client
              (let [done (atom false)]
                (Thread/startVirtualThread
                 (fn []
                   (try (when (neg? (.read in))
                          (when-not @done
                            (swap! stats update :client-disconnects inc)
                            (when @propagate? (.close be))))
                        (catch Exception _
                          (when (and @propagate? (not @done)) (.close be))))))
                (let [buf (byte-array 8192)]
                  (loop [sent? false client-ok? true]
                    (let [n (try (.read bin buf)
                                 (catch SocketTimeoutException _
                                   (swap! stats update :idle-timeouts inc)
                                   (when-not sent? (write-status out 504 "Gateway Timeout"))
                                   -1)
                                 (catch java.io.IOException _ -1))]
                      (when (pos? n)
                        (recur true (and client-ok?
                                         (try (.write out buf 0 n) (.flush out) true
                                              (catch java.io.IOException _ false))))))))
                (reset! done true)))
            (finally (.close be)))
          (write-status out 503 "Service Unavailable"))))
    (catch Exception _ nil)
    (finally (try (.close client) (catch Exception _ nil)))))

(defn- ready-port?
  [port]
  (try
    (with-open [s (Socket.)]
      (.connect s (InetSocketAddress. "127.0.0.1" (int port)) 500)
      (.setSoTimeout s 500)
      (.write (.getOutputStream s) (ascii "GET /api/status/ready HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
      (.flush (.getOutputStream s))
      (some-> (read-line* (.getInputStream s)) (str/includes? " 200")))
    (catch Exception _ false)))

(defn- start-lb
  "Backends are ports (a vector, read each connection). Settings are atoms so tests can change
   them: :idle-ms (no byte from the backend), :propagate? (close the backend on client close)."
  [backends {:keys [idle-ms propagate?]}]
  (let [ss (ServerSocket. 0 128 (java.net.InetAddress/getByName "127.0.0.1"))
        running (atom true)
        lb {:backends backends :healthy (atom #{}) :rr (AtomicLong. 0)
            :idle-ms (atom idle-ms) :propagate? (atom propagate?)
            :stats (atom {:idle-timeouts 0 :client-disconnects 0})}
        check! #(doseq [p backends]
                  (swap! (:healthy lb) (if (ready-port? p) conj disj) p))]
    (check!)
    (Thread/startVirtualThread
     (fn [] (while @running (check!) (Thread/sleep 100))))
    (Thread/startVirtualThread
     (fn []
       (while @running
         (try (let [c (.accept ss)] (Thread/startVirtualThread #(serve-connection lb c)))
              (catch Exception _ nil)))))
    (assoc lb :port (.getLocalPort ss)
           :stop (fn [] (reset! running false) (.close ss)))))

;;; Nodes

(defn- start-node
  [cfg port]
  (let [ds (doto (com.zaxxer.hikari.HikariDataSource.)
             (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg))
             (.setPassword (:db/password cfg)) (.setMaximumPoolSize 8)
             (.setConnectionInitSql "SET ROLE wf_service"))
        command (cmd/service {:ds ds :kind :postgres :project! proj/project!
                              :load-model (deploy/model-loader :postgres)})
        svc (deploy/service {:ds ds :kind :postgres :command command})
        poller (external/poller :listen (select-keys cfg [:db/kind :db/url :db/user :db/password]))
        ready (atom true)
        stop-http (adapter/start (routes/handler {:compat? true :deploy svc :external poller :ready? #(deref ready)})
                                 {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port port})]
    {:port (:port (meta stop-http))
     :ready ready
     :stop! (fn stop!
              ([] (stop! true))
              ([drain?]
               ;; drain: fail readiness, let the balancer notice, then answer waiters and stop
               (when drain?
                 (reset! ready false)
                 (Thread/sleep 400))
               (external/close! poller)
               (stop-http)
               (.close ds)))}))
(defn- with-cluster
  "f gets {:lb :nodes (atom of node maps) :restart! :cfg}"
  [lb-opts f]
  (let [[cfg stop] (test-db/fresh-db :postgres)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! :postgres admin))
      (let [nodes (atom [(start-node cfg 0) (start-node cfg 0)])
            lb (start-lb (vec (map :port @nodes)) lb-opts)]
        (try
          (f {:lb lb :cfg cfg :nodes nodes})
          (finally
            ((:stop lb))
            (doseq [n @nodes] (try ((:stop! n)) (catch Exception _ nil))))))
      (finally (stop)))))

;;; HTTP client

(def ^:private http (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 5)) .build))

(defn- call
  "[status body]; [:error message] for a transport failure."
  ([port method path] (call port method path nil 60000))
  ([port method path body timeout-ms]
   (try
     (let [req (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/engine-rest" path)))
                   (.timeout (Duration/ofMillis timeout-ms))
                   (.method (str/upper-case (name method))
                            (if body
                              (HttpRequest$BodyPublishers/ofString (json/write-json-str body))
                              (HttpRequest$BodyPublishers/noBody)))
                   (cond-> body (.header "Content-Type" "application/json"))
                   .build)
           resp (.send ^HttpClient http req (HttpResponse$BodyHandlers/ofString))
           b (.body resp)]
       [(.statusCode resp) (when (seq b) (try (json/read-json b) (catch Exception _ b)))])
     (catch Exception e [:error (str (class e))]))))

(defn- deploy!
  [port]
  (let [b "xxBOUNDARYxx"
        part (str "--" b "\r\nContent-Disposition: form-data; name=\"a\"; filename=\"roll.bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" model "\r\n--" b "--\r\n")
        req (-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/engine-rest/deployment/create")))
                (.header "Content-Type" (str "multipart/form-data; boundary=" b))
                (.POST (HttpRequest$BodyPublishers/ofString part)) .build)
        resp (.send ^HttpClient http req (HttpResponse$BodyHandlers/ofString))]
    (assert (= 200 (.statusCode resp)) (.body resp))))

(defn- fetch
  [port worker wait-ms lock-ms]
  (call port :post "/external-task/fetchAndLock"
        {:workerId worker :maxTasks 5 :asyncResponseTimeout wait-ms
         :topics [{:topicName "roll" :lockDuration lock-ms}]}
        (+ wait-ms 30000)))

(defn- count-of
  [port path]
  (get (second (call port :get path)) "count"))

(defn- sleep
  [ms]
  (Thread/sleep (long ms)))

;;; Tests

(defn- rolling-restart
  [drain?]
  (with-cluster {:idle-ms 20000 :propagate? true}
    (fn [{:keys [lb cfg nodes]}]
      (deploy! (:port (first @nodes)))
      (let [lb-port (:port lb)
            running (atom true)
            errors (ConcurrentLinkedQueue.)
            acked (ConcurrentLinkedQueue.)
            completed (ConcurrentLinkedQueue.)
            err! (fn [what] (.add errors [(System/currentTimeMillis) what]))
            starters (doall
                      (for [_ (range 2)]
                        (future
                          (while @running
                            (let [[st b] (call lb-port :post "/process-definition/key/roll/start"
                                               {} 10000)]
                              (if (= 200 st) (.add acked (get b "id")) (err! [:start st b])))
                            (sleep 20)))))
            workers (doall
                     (for [i (range 4)]
                       (future
                         (while @running
                           (let [[st tasks] (fetch lb-port (str "w" i) 500 3000)]
                             (if (= 200 st)
                               (doseq [t tasks]
                                 (let [[cs _] (call lb-port :post (str "/external-task/" (get t "id") "/complete")
                                                    {:workerId (str "w" i)} 10000)]
                                   (if (= 204 cs) (.add completed (get t "id")) (err! [:complete cs]))))
                               (do (err! [:fetch st tasks]) (sleep 50))))))))
            restarts (atom [])]
        (sleep 1500)
        ;; restart one node at a time; the balancer's slot for the node is its stable port, so a
        ;; restarted node must come back on the same port
        (doseq [i [0 1]]
          (let [t0 (System/currentTimeMillis)
                old (nth @nodes i)]
            ((:stop! old) drain?)
            (let [fresh (start-node cfg (:port old))]
              (swap! nodes assoc i fresh)
              (swap! restarts conj [i t0 (System/currentTimeMillis) (:port fresh)]))
            (sleep 2000)))
        (sleep 1500)
        (reset! running false)
        (run! deref starters)
        (run! deref workers)
        (let [live (first @nodes)
              ids (set acked)
              ;; locks of requests lost during a restart expire (3 s)
              _ (sleep 3500)
              _ (loop [n 0]
                  (let [[_ tasks] (fetch (:port live) "drain" 0 3000)]
                    (doseq [t tasks]
                      (call (:port live) :post (str "/external-task/" (get t "id") "/complete")
                            {:workerId "drain"} 10000))
                    (when (and (seq tasks) (< n 200)) (recur (inc n)))))
              instances (count-of (:port live) "/process-instance/count")
              waiting (count-of (:port live) "/task/count?taskDefinitionKey=after")
              open-ext (count-of (:port live) "/external-task/count")
              errs (vec errors)
              window (if (seq errs) (- (apply max (map first errs)) (apply min (map first errs))) 0)]
          (is (< 100 (count ids)) "load made progress")
          (is (= (count acked) (count ids)) "no start acknowledged twice")
          (is (zero? open-ext) "no external task left")
          (is (= instances waiting) "every instance finished its task exactly once")
          (is (<= (count ids) instances) "no acknowledged start lost")
          (is (= (count completed) (count (set completed))) "no task completed twice")
          (is (> 6000 window) "bounded error window")
          (is (empty? (filter #(> (first %) (+ 3000 (nth (last @restarts) 2))) errs))
              "no errors once the last node is back")
          {:acked (count ids) :errors (count errs) :window-ms window :by-kind (frequencies (map second errs))})))))

(deftest ^:docker rolling-restart-drained
  (is (zero? (:errors (rolling-restart true))) "draining loses no request"))

(deftest ^:docker rolling-restart-abrupt
  (let [r (rolling-restart false)]
    ;; recorded in docs/OPERATIONS.md
    (is (pos? (:acked r)))))

(defn- poll-and-leave
  "Sends a long-poll through the balancer on a raw socket and closes it after `ms`."
  [port wait-ms lock-ms ms]
  (let [body (json/write-json-str {:workerId "leaver" :maxTasks 1 :asyncResponseTimeout wait-ms
                                   :topics [{:topicName "roll" :lockDuration lock-ms}]})]
    (with-open [s (Socket. "127.0.0.1" (int port))]
      (.write (.getOutputStream s)
              (ascii (str "POST /engine-rest/external-task/fetchAndLock HTTP/1.1\r\nHost: x\r\n"
                          "Content-Type: application/json\r\nContent-Length: " (count (.getBytes body "UTF-8"))
                          "\r\n\r\n" body)))
      (.flush (.getOutputStream s))
      (sleep ms))))

(deftest ^:docker balancer-idle-timeout-and-disconnect
  (with-cluster {:idle-ms 1000 :propagate? true}
    (fn [{:keys [lb nodes]}]
      (deploy! (:port (first @nodes)))
      (let [direct (:port (first @nodes))
            start! #(call direct :post "/process-definition/key/roll/start" {} 10000)
            free #(count-of direct "/external-task/count?notLocked=true")]
        (testing "an idle timeout shorter than the long poll cuts the client off"
          (is (= 504 (first (fetch (:port lb) "w" 3000 1000))))
          (is (pos? (:idle-timeouts @(:stats lb)))))
        (testing "a longer idle timeout lets the poll run its course"
          (reset! (:idle-ms lb) 20000)
          (is (= [200 []] (fetch (:port lb) "w" 1500 1000))))
        (testing "a propagated disconnect leaves a later task free"
          (poll-and-leave (:port lb) 4000 60000 500)
          (sleep 600)
          (is (= 200 (first (start!))))
          (sleep 1000)
          (is (= 1 (free))))
        (testing "an unpropagated disconnect strands the task until its lock expires"
          (reset! (:propagate? lb) false)
          (let [before (free)]
            (poll-and-leave (:port lb) 4000 3000 500)
            (sleep 600)
            (start!)
            (sleep 1000)
            (is (= before (free)) "the new task was claimed for the departed client")
            (sleep 3500)
            (is (< before (free)) "and is free again after the lock duration")))))))
