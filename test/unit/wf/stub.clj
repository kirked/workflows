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
