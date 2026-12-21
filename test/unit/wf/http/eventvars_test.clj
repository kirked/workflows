;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.eventvars-test
  (:require [clojure.test :refer [deftest is]]
            [wf.http.eventvars :as vars]
            [wf.schema.value :as v]))

(defn- error
  [dto]
  (try (vars/decode {:x dto}) nil
       (catch clojure.lang.ExceptionInfo e [(:error-type (ex-data e)) (ex-message e)])))

(deftest untyped-and-typed
  (let [m (vars/decode {:s {:value "a"} :i {:value 1} :l {:value 12345678901} :d {:value 1.5}
                        :b {:value true} :n {:value nil} :m {:value {:a 1}}
                        :sh {:value "3" :type "short"} :dt {:value "2020-01-01T00:00:00.000+0000" :type "Date"}
                        :js {:value "{\"a\": 1}" :type "Json"}
                        :o {:value "[1]" :type "Object"
                            :valueInfo {:serializationDataFormat "application/json" :objectTypeName "a.B"}}})]
    (is (= [:string :integer :long :double :boolean :null :json :short :date :json :object]
           (map #(:type (m %)) ["s" "i" "l" "d" "b" "n" "m" "sh" "dt" "js" "o"])))
    (is (every? v/valid? (vals m)))
    (is (= {:type "Json" :value "{\"a\": 1}" :valueInfo {}} (vars/encode-value (m "js"))))
    (is (= "2020-01-01T00:00:00.000+0000" (:value (vars/encode-value (m "dt")))))))

(deftest errors
  (is (= ["InvalidRequestException" "Cannot convert value 'x' of type 'Integer' to java type java.lang.Integer"]
         (error {:value "x" :type "Integer"})))
  (is (= ["RestException" "Unsupported value type 'Bogus'"] (error {:value 1 :type "Bogus"})))
  (is (= ["InvalidRequestException" "Must provide 'null' or String value for value of SerializableValue type 'Json'."]
         (error {:value {:a 1} :type "Json"})))
  (is (= "InvalidRequestException"
         (first (error {:value "x" :type "Object"
                        :valueInfo {:serializationDataFormat "application/x-java-serialized-object"}})))))
