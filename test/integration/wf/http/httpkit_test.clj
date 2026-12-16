(ns integration.wf.http.httpkit-test
  "Second server: http-kit holds bodies in memory and has no client-gone?, so
  those cases are skipped."
  (:require [clojure.test :refer [deftest]]
            [integration.wf.http.adapter-suite :as suite]))

(def adapter
  {:start    'wf.http.httpkit/start
   :features #{}
   :idle-ms  500})

(deftest basic (suite/basic adapter))
(deftest many-waiting (suite/many-waiting adapter))
(deftest long-wait (suite/long-wait adapter))
(deftest disconnects (suite/disconnects adapter))
