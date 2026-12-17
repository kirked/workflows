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
