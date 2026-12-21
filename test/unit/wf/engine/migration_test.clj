;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.migration-test
  (:require [clojure.test :refer [deftest is]]
            [unit.wf.engine.support :refer [check! status]]
            [wf.bpmn.parse :as p]
            [wf.engine.driver :as d]))

(defn- model
  [body]
  (first (p/parse (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <message id=\"m1\" name=\"one\"/><message id=\"m2\" name=\"two\"/>
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))))

(defn- flow
  [from to]
  (str "<sequenceFlow id=\"" from "-" to "\" sourceRef=\"" from "\" targetRef=\"" to "\"/>"))
(defn- user
  [id]
  (str "<userTask id=\"" id "\"/>"))
(defn- bm
  [id on msg]
  (str "<boundaryEvent id=\"" id "\" attachedToRef=\"" on "\"><messageEventDefinition messageRef=\"" msg "\"/></boundaryEvent>"))

(def ^:private flat
  (model (str "<startEvent id=\"s\"/>" (user "A") "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "e")
              (bm "bm" "A" "m1") "<endEvent id=\"be\"/>" (flow "bm" "be"))))

(def ^:private nested
  (model (str "<startEvent id=\"s\"/><subProcess id=\"W\"><startEvent id=\"ws\"/>" (user "A")
              "<endEvent id=\"we\"/>" (flow "ws" "A") (flow "A" "we") "</subProcess>"
              "<endEvent id=\"e\"/>" (flow "s" "W") (flow "W" "e")
              (bm "wm" "W" "m2") "<endEvent id=\"be\"/>" (flow "wm" "be"))))

(defn- started
  [m]
  (let [drv (d/driver m)] (d/start! drv nil) (check! drv)))

(defn- migrate!
  [drv target ins & [opts]]
  (d/migrate! drv target ins opts)
  (check! drv))

(defn- open-subs
  [drv]
  (vals (:subscriptions (d/open-waits drv))))

(deftest keeps-ids-and-renames
  (let [drv (started flat)
        a (first (d/waiting drv "A"))
        renamed (model (str "<startEvent id=\"s\"/>" (user "A2") "<endEvent id=\"e\"/>" (flow "s" "A2") (flow "A2" "e")
                            (bm "bm2" "A2" "m1")))]
    (migrate! drv renamed [{:source "A" :target "A2"} {:source "bm" :target "bm2"}])
    (is (= [a] (d/waiting drv "A2")))
    (is (= ["A2" "bm2"] (d/steps-at drv)))
    (is (= 1 (count (open-subs drv))))
    (d/complete! drv a nil)
    (is (= :completed (status drv)))))

(deftest unmapped-leaf-fails
  (let [drv (started flat)
        err (try (d/migrate! drv flat [] nil) nil (catch clojure.lang.ExceptionInfo e e))]
    (is (= 400 (:status (ex-data err))))
    (is (re-find #"no migration instruction" (ex-message err)))
    (is (= ["A" "bm"] (d/steps-at drv)))))

(deftest unmapped-boundary-is-removed-and-new-one-armed
  (let [drv (started flat)
        target (model (str "<startEvent id=\"s\"/>" (user "A") "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "e")
                           (bm "other" "A" "m2") "<endEvent id=\"be\"/>" (flow "other" "be")))]
    (migrate! drv target [{:source "A" :target "A"}])
    (is (= ["two"] (map :name (open-subs drv))))
    (is (= 2 (count (d/steps-at drv))))))

(deftest update-event-trigger-rearms
  (let [drv (started flat)
        target (model (str "<startEvent id=\"s\"/>" (user "A") "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "e")
                           (bm "bm" "A" "m2") "<endEvent id=\"be\"/>" (flow "bm" "be")))]
    (migrate! drv target [{:source "A" :target "A"} {:source "bm" :target "bm" :update-event-trigger? true}])
    (is (= ["two"] (map :name (open-subs drv))))))

(deftest keeps-trigger-without-update
  (let [drv (started flat)
        target (model (str "<startEvent id=\"s\"/>" (user "A") "<endEvent id=\"e\"/>" (flow "s" "A") (flow "A" "e")
                           (bm "bm" "A" "m2") "<endEvent id=\"be\"/>" (flow "bm" "be")))]
    (migrate! drv target [{:source "A" :target "A"} {:source "bm" :target "bm"}])
    (is (= ["one"] (map :name (open-subs drv))))))

(deftest scope-added-and-removed
  (let [drv (started flat)
        a (first (d/waiting drv "A"))]
    (migrate! drv nested [{:source "A" :target "A"}])
    (let [w (first (d/waiting drv "W"))]
      (is (some? w))
      (is (= w (get-in (d/state drv) [:tokens a :scope])))
      (is (= ["two"] (map :name (open-subs drv))))
      (migrate! drv flat [{:source "A" :target "A"}])
      (is (nil? (get-in (d/state drv) [:tokens w])))
      (is (= (:run-id drv) (get-in (d/state drv) [:tokens a :scope])))
      (is (= ["one"] (map :name (open-subs drv)))))
    (d/complete! drv a nil)
    (is (= :completed (status drv)))))
