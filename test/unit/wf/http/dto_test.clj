;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.dto-test
  (:require [clojure.test :refer [deftest is]]
            [wf.http.dto :as dto]))

(deftest variable-rows
  (is (= {:type "Integer" :value 5 :valueInfo {}}
         (dto/variable {:type "integer" :numValue 5M})))
  (is (= {:type "Null" :value nil :valueInfo {}}
         (dto/variable {:type "null"})))
  (is (= {:type "Object" :value "{}"
          :valueInfo {:serializationDataFormat "application/json" :objectTypeName "a.B"}}
         (dto/variable {:type "object" :textValue "{}"
                        :meta "{\"format\":\"application/json\",\"class\":\"a.B\"}"}))))

(deftest activity-instance-tree
  (let [run (random-uuid)
        step (random-uuid)
        t (dto/activity-tree {:run-id run :definition-text "p:1:x" :name "P" :incidents []
                              :children [{:step-id step :process-step "a" :type "userTask" :name "A"
                                          :incidents [] :children []}]})
        child (first (:childActivityInstances t))]
    (is (= (str run) (:id t) (:parentActivityInstanceId child)))
    (is (= (str "a:" step) (:id child)))
    (is (= [(str step)] (:executionIds child)))))
