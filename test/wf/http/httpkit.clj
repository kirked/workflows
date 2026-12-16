(ns wf.http.httpkit
  "Test-only adapter: proves the handler does not depend on Jetty."
  (:require [org.httpkit.server :as hk])
  (:import (java.util.concurrent Executors)))

(defn start
  [handler {:keys [host port options]}]
  (let [server (hk/run-server handler
                              (merge {:ip          host
                                      :legacy-return-value? false
                                      :port        port
                                      :worker-pool (Executors/newVirtualThreadPerTaskExecutor)}
                                     options))
        actual (hk/server-port server)]
    (with-meta (fn stop [] (hk/server-stop! server))
      {:port actual})))
