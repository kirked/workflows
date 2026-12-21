;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.jetty
  "Default adapter. The only namespace that touches Jetty or servlet classes."
  (:require [ring.adapter.jetty :as jetty])
  (:import (java.nio ByteBuffer)
           (org.eclipse.jetty.io Content$Chunk SocketChannelEndPoint)
           (org.eclipse.jetty.server Handler Handler$Wrapper Request Server ServerConnector)
           (org.eclipse.jetty.util.thread VirtualThreadPool)))

(def default-concurrency-limit 200)

(def ^:private ^:dynamic *client-gone* nil)

;; The pool's limit also counts the connector's acceptor and selector tasks.
(def ^:private connector-tasks 3)

(defn- pool
  [limit]
  (doto (VirtualThreadPool.)
    (.setName "wf-http")
    (.setMaxConcurrentTasks (int (+ limit connector-tasks)))))

(defn- drain-body
  "Non-blocking read of what is left of the body. True once at EOF; nil if the
   client is still sending; :error if the stream failed."
  [^Request req]
  (loop []
    (let [^Content$Chunk c (.read req)]
      (cond
        (nil? c)                                nil
        (.getFailure c)                         (do (.release c) :error)
        :else (let [last? (.isLast c)]
                (.release c)
                (if last? true (recur)))))))

(defn- client-gone?
  [^Request req]
  (let [eof (drain-body req)]
    (cond
      (= eof :error) true
      (nil? eof)     false
      :else
      ;; Body is consumed, so a read sees only a close (or pipelined bytes, which are rare).
      ;; EndPoint.fill reports 0 here even after the peer closed, so read the channel itself.
      (let [ep (.. req getConnectionMetaData getConnection getEndPoint)]
        (or (not (.isOpen ep))
            (.isInputShutdown ep)
            (and (instance? SocketChannelEndPoint ep)
                 (neg? (.read (.getChannel ^SocketChannelEndPoint ep) (ByteBuffer/allocate 1)))))))))

(defn- install-client-gone!
  [^Server server]
  (let [^Handler inner (.getHandler server)
        ^Handler none  nil
        ^Handler outer (proxy [Handler$Wrapper] [inner]
                         (handle [^Request req resp cb]
                           ;; The servlet layer dispatches on this thread, so a binding reaches the Ring handler.
                           ;; Call the next handler directly; proxy-super is unsafe under concurrency.
                           (binding [*client-gone* (fn [] (client-gone? req))]
                             (.handle ^Handler (.getHandler ^Handler$Wrapper this) req resp cb))))]
    (.setHandler server none)
    (.setHandler server outer)))

(defn- configure
  [accept-queue ^Server server]
  (doseq [^ServerConnector c (.getConnectors server)]
    (.setAcceptQueueSize c (int accept-queue)))
  (install-client-gone! server))

(defn- wrap-client-gone
  [handler]
  (fn [req]
    (handler (cond-> req *client-gone* (assoc :wf.http/client-gone? *client-gone*)))))

(defn start
  "Start Jetty on virtual threads. Options (besides ring-jetty's):
    :concurrency-limit  concurrent requests, default 200
    :accept-queue       listen backlog, default 1024"
  [handler {:keys [host port options]}]
  (let [{:keys [concurrency-limit accept-queue]
         :or   {concurrency-limit default-concurrency-limit accept-queue 1024}} options
        ^Server server (jetty/run-jetty
                        (wrap-client-gone handler)
                        (-> options
                            (dissoc :concurrency-limit :accept-queue)
                            (assoc :host host :port port :join? false
                                   :thread-pool (pool concurrency-limit)
                                   :acceptor-threads 1 :selector-threads 2
                                   :send-server-version? false
                                   :configurator (partial configure accept-queue))))
        actual (.getLocalPort ^ServerConnector (first (.getConnectors server)))]
    (with-meta (fn stop [] (.stop server))
      {:port actual})))
