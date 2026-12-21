;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.openapi-test
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [wf.openapi :as openapi]))

(def schemas (delay (openapi/load-schemas)))

(deftest generated-file-is-current
  (is (= (openapi/generate (openapi/read-doc)) @schemas)
      "run (wf.openapi/write!) to regenerate"))

(deftest covers-version-and-engine
  (testing "operations present"
    (is (= "/version" (get-in @schemas [:operations "getRestAPIVersion" :path])))
    (is (= "/engine" (get-in @schemas [:operations "getProcessEngineNames" :path]))))
  (is (= 399 (count (:operations @schemas)))))

(deftest sample-responses-validate
  (let [doc (openapi/read-doc)]
    (doseq [op ["getRestAPIVersion" "getProcessEngineNames"]
            :let [s (openapi/operation-schema @schemas op "200")
                  ex (openapi/operation-example doc op)]]
      (is (some? s) op)
      (is (some? ex) op)
      (is (m/validate s ex) (str op " example"))
      (is (not (m/validate s 42)) (str op " rejects junk")))
    (is (not (m/validate (openapi/operation-schema @schemas "getRestAPIVersion" "200")
                         {:version 7}))
        "wrong property type")))

(deftest overrides-apply
  (let [err (openapi/operation-schema @schemas "getHistoricJobLog" "404")]
    (is (m/validate err {:type "InvalidRequestException" :message "x" :code nil}) "code may be null"))
  (is (contains? (get-in @schemas [:operations "getHistoricJobLogs" :responses]) "404")))

(deftest all-schemas-build
  (let [reg (openapi/registry @schemas)]
    (doseq [[k s] (:registry @schemas)]
      (is (some? (m/schema s {:registry reg})) (str k)))))
