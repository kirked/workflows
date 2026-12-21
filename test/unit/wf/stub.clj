;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.stub
  "Local HTTP server for connector tests."
  (:import (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.net InetSocketAddress)
           (java.util.concurrent Executors)))

(defn serve
  "handler: (fn [{:keys [method path headers body]}] {:status :headers :body}). Returns
   {:url :requests :stop}."
  [handler]
  (let [requests (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        pool (Executors/newCachedThreadPool)]
    (.createContext
     server "/"
     (reify HttpHandler
       (handle [_ x]
         (let [^HttpExchange x x
               req {:method (.getRequestMethod x)
                    :path (str (.getRequestURI x))
                    :headers (into {} (map (fn [[k v]] [(.toLowerCase ^String k) (first v)]))
                                   (.getRequestHeaders x))
                    :body (slurp (.getRequestBody x))}
               _ (swap! requests conj req)
               {:keys [status headers body]} (handler req)
               bytes (.getBytes (str body) "UTF-8")]
           (doseq [[k v] headers] (.add (.getResponseHeaders x) k v))
           (.sendResponseHeaders x (or status 200) (if (zero? (alength bytes)) -1 (alength bytes)))
           (with-open [out (.getResponseBody x)] (.write out bytes))))))
    (.setExecutor server pool)
    (.start server)
    {:url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
     :requests requests
     :stop (fn [] (.stop server 0) (.shutdownNow pool))}))
