;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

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
