;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.support
  "Helpers for engine tests; every action checks schema validity and replay equality."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [is]]
            [wf.bpmn.parse :as p]
            [wf.engine.driver :as d]
            [wf.schema.command :as cmd]
            [wf.schema.event :as ev]
            [wf.schema.model :as model]
            [wf.schema.state :as state]))

(defn load-model
  [n]
  (let [m (first (p/parse (java.nio.file.Files/readAllBytes (.toPath (io/file "test/models/engine" (str n ".bpmn"))))))]
    (assert (nil? (model/explain m)))
    m))

(defn check!
  [drv]
  (doseq [e (d/events drv)]
    (is (ev/valid? e) (pr-str (ev/explain e)))
    (is (ev/decided-validator (select-keys e [:type :version :data])) (pr-str (ev/decided-explain e))))
  (is (state/valid? (d/state drv)) (pr-str (state/explain (d/state drv))))
  (is (= (d/state drv) (d/replay drv)))
  (is (= (d/variable-store drv) (d/replay-variables drv)))
  (is (empty? (d/dangling-references drv)))
  (is (d/assert-no-open-waits! drv))
  drv)

(defn start-model
  "Like start, for an already loaded (possibly modified) model."
  ([model] (start-model model nil nil))
  ([model vars opts]
   (let [drv (d/driver model opts)]
     (d/start! drv vars)
     (check! drv))))

(defn start
  ([name] (start name nil nil))
  ([name vars] (start name vars nil))
  ([name vars opts]
   (let [drv (d/driver (load-model name) opts)]
     (d/start! drv vars)
     (check! drv))))

(defn complete
  ([drv step] (complete drv step nil))
  ([drv step vars]
   (d/complete! drv step vars)
   (check! drv)))

(defn finish-at
  "Complete the (only) token at element id."
  ([drv id] (finish-at drv id nil))
  ([drv id vars]
   (let [ids (d/waiting drv id)]
     (assert (= 1 (count ids)) (str "expected one token at " id ": " (d/steps-at drv)))
     (complete drv (first ids) vars))))

(defn status
  [drv]
  (:run/status (d/state drv)))
(defn ended?
  [drv]
  (and (= :completed (status drv)) (empty? (:tokens (d/state drv)))))
(defn types
  [drv]
  (mapv :type (d/events drv)))
(defn wait-kind
  [drv id]
  (get-in (d/state drv) [:tokens (first (d/waiting drv id)) :waiting :kind]))
