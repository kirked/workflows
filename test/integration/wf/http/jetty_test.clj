;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns integration.wf.http.jetty-test
  (:require [clojure.test :refer [deftest is testing]]
            [integration.wf.http.adapter-suite :as suite]
            [wf.http.adapter :as adapter]
            [wf.http.routes :as routes])
  (:import (java.net.http HttpResponse$BodyHandlers)))

(def adapter
  {:start        'wf.http.jetty/start
   :features     #{:large-body :client-gone :no-server-header}
   :idle-ms      500
   :idle-options {:max-idle-time 500}})

(deftest basic (suite/basic adapter))
(deftest many-waiting (suite/many-waiting adapter))
(deftest long-wait (suite/long-wait adapter))
(deftest disconnects (suite/disconnects adapter))
(deftest large-bodies
  (is (suite/run-large-in-child-jvm adapter)))

(deftest concurrency-limit
  (testing "requests beyond the limit queue rather than fail"
    (suite/with-server [port adapter {:concurrency-limit 2}]
      (let [c  (suite/client)
            rs (doall (for [_ (range 6)]
                        (.sendAsync c (#'suite/req port "/wait?ms=300")
                                    (HttpResponse$BodyHandlers/ofString))))]
        (is (every? #(= 200 (.statusCode (.get %))) rs))))))

(deftest serves-the-ring-handler
  (let [h    (routes/handler {:compat? true})
        stop (adapter/start h {:adapter 'wf.http.jetty/start :host "127.0.0.1" :port 0})
        port (:port (meta stop))]
    (try
      (let [[status body] (#'suite/get-str (suite/client) port "/engine-rest/version")]
        (is (= [200 "{\"version\":\"7.24.0\"}"] [status body])))
      (finally (stop)))))
