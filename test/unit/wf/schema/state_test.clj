;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.schema.state-test
  (:require [clojure.test :refer [deftest is]]
            [malli.generator :as mg]
            [wf.id :as id]
            [wf.schema.state :as s]))

(deftest initial-state-valid
  (is (s/valid? (s/initial (id/uuid7) (id/uuid7)))))

(deftest tokens-and-waits
  (let [r (id/uuid7) t (id/uuid7)
        st (-> (s/initial r (id/uuid7))
               (assoc :tokens {t {:process-step "charge" :scope r
                                  :waiting {:kind :external-task :job-id (id/uuid7)}}}))]
    (is (s/valid? st) (pr-str (s/explain st)))
    (is (not (s/valid? (assoc-in st [:tokens t :waiting :kind] :bogus))))
    (is (not (s/valid? (assoc st :run/status :weird))))
    (is (not (s/valid? (assoc-in st [:tokens "a1"] {:process-step "x" :scope r}))))))

(deftest generated-valid
  (doseq [x (mg/sample (s/generator) {:size 30 :seed 2})]
    (is (s/valid? x))))

(deftest no-size-limit-in-validation
  (let [r (id/uuid7)
        toks (into {} (repeatedly 8 (fn [] [(id/uuid7) {:process-step "x" :scope r}])))]
    (is (s/valid? (assoc (s/initial r (id/uuid7)) :tokens toks)))))
