;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.compensation-test
  "Compensation and transaction scenarios against Camunda 7.24 and an in-process target on H2.
   Camunda's job executor must be off."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [differential.call-activity-test :as ca]
            [differential.events-subprocess-test :as es]))

(def ^:private trace @#'es/trace)
(def ^:private each-side @#'ca/each-side)

(defn- one
  [id vars & actions]
  [[id] (apply str (for [[i w] (map-indexed vector (.split ^String id "-"))]
                     (if (zero? i) w (str (.toUpperCase (subs w 0 1)) (subs w 1)))))
   vars (vec actions)])

(defn- c
  [activity & [vars]]
  [:complete activity vars])

(def scenarios
  [(one "cp-basic" {} (c "a") (c "b") (c "undo-a") (c "undo-b") (c "w"))
   (one "cp-ref" {} (c "a") (c "b") (c "undo-a") (c "w") (c "undo-b"))
   (one "cp-none" {} (c "w"))
   (one "cp-nowait" {} (c "a") (c "undo-a") (c "w"))
   (one "cp-loop" {:again true} (c "a") (c "undo-a") (c "w" {:again false}))
   (one "cp-loop" {:again true} (c "a" {:again false}) (c "undo-a") (c "w"))
   (one "cp-sub" {} (c "pre") (c "a") (c "b") (c "x") (c "undo-x") (c "undo-a") (c "undo-b")
        (c "undo-pre") (c "w"))
   (one "cp-subh" {} (c "a") (c "b") (c "undo-b") (c "undo-a") (c "undo-sub") (c "w"))
   (one "cp-es" {} (c "a") (c "b") (c "x") (c "undo-x") (c "h1") (c "undo-a") (c "h2") (c "w"))
   (one "cp-mi" {} (c "m") (c "m") (c "undo-m") (c "undo-m") (c "w"))
   (one "cp-mi-seq" {} (c "m") (c "m") (c "m") (c "undo-m") (c "undo-m") (c "undo-m") (c "w"))
   (one "cp-mi-vars" {} (c "m") (c "m") (c "m") (c "undo-m") (c "undo-m") (c "undo-m") (c "w"))
   (one "cp-misub" {} (c "a") (c "a") (c "b") (c "b") (c "undo-b") (c "undo-a") (c "undo-b")
        (c "undo-a") (c "w"))
   (one "cp-mi-ref" {} (c "m") (c "m") (c "a") (c "undo-m") (c "undo-m") (c "w"))
   (one "cp-hsub" {} (c "a") (c "h1") (c "h2") (c "w"))
   (one "cp-esp" {} (c "a") [:message "m"] (c "undo-a") (c "h2") (c "b"))
   (one "cp-par" {} (c "a") (c "b") (c "undo-a") (c "w"))
   (one "cp-par" {} (c "a") (c "undo-a") (c "w") (c "b"))
   (one "cp-active" {} (c "a") (c "g") (c "w") (c "k"))
   (one "cp-activemi" {} (c "m") (c "g") (c "w") (c "m"))
   (one "cp-thr-sub" {} (c "a") (c "b") (c "undo-b") (c "x") (c "w"))
   (one "cp-thr-end" {} (c "a") (c "b") (c "undo-b") (c "w"))
   (one "cp-ref-sub" {} (c "a") (c "x") (c "undo-a") (c "w"))
   (one "cp-asyncafter" {} (c "a") (c "undo-a") [:job "t"] (c "w"))
   (one "cp-asyncthr" {} (c "a") [:job "t"] (c "undo-a") (c "w"))
   (one "cp-fail" {} (c "a") [:fail "undo-a"] [:retries "undo-a" 1] (c "undo-a") (c "w"))
   (one "cp-fail" {} (c "a") [:cancel])
   (one "cp-io" {} (c "a") (c "undo-a" {:z 1}) (c "w"))
   (one "cp-order" {:trace ""} (c "p") (c "a") (c "b") (c "q") (c "w"))
   (one "cp-order-es" {:trace ""} (c "p") (c "a") (c "b") (c "q") (c "w"))
   (one "cp-order-h" {:trace ""} (c "p") (c "a") (c "b") (c "w"))
   (one "cp-mi-order" {:trace ""} (c "m") (c "m") (c "m") (c "w"))
   (one "cp-o1" {:trace ""} (c "p") (c "m") (c "q"))
   (one "cp-o2" {:trace ""} (c "p") (c "mx") (c "nx") (c "q"))
   (one "cp-o3" {:trace ""} (c "p") (c "x") (c "y"))
   (one "cp-o4" {:trace ""} (c "p") (c "m") (c "undo-m") (c "w"))
   (one "cp-inesp" {} (c "a") [:message "m"] (c "b") (c "c") (c "w") (c "undo-b") (c "undo-a")
        (c "x"))
   (one "cp-erresp" {} (c "a") [:error "c" "z"] (c "undo-a") (c "w"))
   (one "cp-int" {} (c "a") [:message "m"] (c "w"))
   (one "cp-during" {} (c "a") [:message "m"] (c "x"))
   (one "cp-tx" {:no true} (c "a") (c "b") (c "c") (c "undo-b") (c "undo-a") (c "bad"))
   (one "cp-tx" {:no false} (c "a") (c "b") (c "c") (c "good"))
   (one "cp-tx2" {} (c "a") (c "q") (c "r") (c "undo-q") (c "undo-a") (c "bad"))
   (one "cp-txthrow" {} (c "a") (c "undo-a"))
   (one "cp-txmi" {:no true} (c "a") (c "a") (c "c") (c "c") (c "undo-a") (c "bad"))
   (one "cp-txmi" {:no false} (c "a") (c "a") (c "c") (c "c" {:no true}) (c "undo-a") (c "bad"))
   (one "cp-txerr" {} (c "a") [:error "c" "boom"] (c "bad") (c "w"))
   (one "cp-txnocomp" {} (c "a") (c "bad"))
   (one "cp-txcancel-wait" {} (c "a") (c "q") (c "undo-a") (c "bad"))
   (one "cp-txactive" {} (c "a") (c "g") (c "bad"))
   (one "cp-sub" {} (c "pre") (c "a") (c "b") (c "x") (c "undo-x") [:cancel])
   (one "cp-mitx" {} (c "a") (c "a") (c "undo-a") (c "undo-a") (c "w"))
   (one "cp-bndcomp" {} (c "a") [:message "m"] (c "x"))
   (one "cp-bndcomp" {} (c "a") (c "undo-a") (c "bad"))
   [["cp-ca-child" "cp-deep"] "cpDeep" {}
    [(c "k") (c "k2") (c "undo-k") (c "k") (c "k2") (c "undo-k") (c "undo-call") (c "undo-call")
     (c "w")]]
   [["cp-ca-child" "cp-ca"] "cpCa" {} [(c "k") (c "k2") (c "undo-k") (c "undo-call")]]
   [["cp-ca-child" "cp-txca"] "cpTxca" {:no true}
    [(c "k") (c "k2") (c "undo-k") (c "k") (c "k2") (c "undo-k") (c "c") (c "undo-call")
     (c "undo-call") (c "bad")]]])

(defn- merge-siblings
  "Camunda shows one node per compensated subprocess for all instances of a multi-instance one;
   the target shows one per instance."
  [x]
  (walk/postwalk
   (fn [n]
     (if (and (vector? n) (= 3 (count n)) (= "multiInstanceBody" (second n)))
       (update n 2 (fn [children]
                     (->> (group-by (juxt first second) children)
                          (mapcat (fn [[[id type] ns]]
                                    (if (= "subProcess" type)
                                      [[id type (vec (sort-by pr-str (mapcat #(nth % 2) ns)))]]
                                      ns)))
                          (sort-by pr-str)
                          vec)))
       n))
   x))

(defn- live-ids
  [[id _ children]]
  (cons id (mapcat live-ids children)))

(defn- drop-preserved
  "Camunda still lists the local variables a completed scope keeps for its handlers, under the
   process or the scope's activity; the target closes them with the step. Camunda lists no activity
   instance for a pending async job, so the tree of the two async throws is dropped."
  [x]
  (walk/postwalk
   (fn [n]
     (if (and (map? n) (:tree n))
       (let [live (set (mapcat live-ids (nth (:tree n) 2)))]
         (cond-> (update n :vars
                         (fn [vs]
                           (vec (remove (fn [[owner name]]
                                          (or (and (.startsWith ^String name "nrOf")
                                                   (not (and (live owner)
                                                             (.endsWith ^String owner
                                                                        "#multiInstanceBody"))))
                                              (and (#{"loc" "loopCounter"} name) (= "process" owner))))
                                        vs))))
           (#{"cpAsyncafter" "cpAsyncthr"} (:key n)) (dissoc :tree)))
       n))
   x))

(defn- normalized
  [url scenario]
  (drop-preserved (merge-siblings (trace url scenario))))

(deftest ^:differential compensation-matches-camunda
  (each-side
   (fn [camunda target]
     (doseq [[_ process variables actions :as scenario] scenarios]
       (testing (str process " " variables " " actions)
         (is (= (normalized camunda scenario) (normalized target scenario))))))))

(deftest scenarios-have-models
  (is (every? #(.exists (java.io.File. (str "test/differential/models/" % ".bpmn")))
              (mapcat first scenarios))))
