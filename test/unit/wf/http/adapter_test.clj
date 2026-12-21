;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.http.adapter-test
  (:require [clojure.test :refer [deftest is]]
            [wf.http.adapter :as adapter]))

(defn start-fake
  [handler cfg]
  (fn stop [] [handler cfg]))

(deftest loads-by-name
  (let [stop (adapter/start :h {:adapter 'unit.wf.http.adapter-test/start-fake
                                :host "127.0.0.1" :port 1 :options {:a 1}})]
    (is (= [:h {:host "127.0.0.1" :port 1 :options {:a 1}}] (stop)))))

(deftest missing-adapter
  (doseq [a ['no.such.ns/start 'unit.wf.http.adapter-test/nope]]
    (let [e (try (adapter/start :h {:adapter a :port 1}) (catch Exception e e))]
      (is (re-find #"HTTP adapter .* not found" (ex-message e))))))

(deftest invalid-config
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid :http"
                        (adapter/start :h {:adapter 'x/y :port "80"}))))
