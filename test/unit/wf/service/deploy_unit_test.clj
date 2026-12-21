;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.service.deploy-unit-test
  (:require [clojure.test :refer [deftest is]]
            [wf.service.deploy :as deploy]))

(deftest resource-kinds
  (is (= :bpmn (deploy/resource-kind "a.bpmn")))
  (is (= :bpmn (deploy/resource-kind "A.BPMN20.XML")))
  (is (= :dmn (deploy/resource-kind "x.dmn")))
  (is (= :dmn (deploy/resource-kind "x.dmn11.xml")))
  (is (= :cmmn (deploy/resource-kind "c.cmmn")))
  (is (= :cmmn (deploy/resource-kind "c.cmmn11.xml")))
  (is (nil? (deploy/resource-kind "notes.txt")))
  (is (nil? (deploy/resource-kind "plain.xml"))))

(deftest rejects-before-touching-the-database
  (let [svc (deploy/service {:ds nil :kind :h2})]
    (is (= :deploy/bad-request
           (:type (ex-data (try (deploy/deploy! svc {:resources []})
                                (catch clojure.lang.ExceptionInfo e e))))))))
