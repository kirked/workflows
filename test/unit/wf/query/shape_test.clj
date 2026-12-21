;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.shape-test
  (:require [clojure.test :refer [deftest is]]
            [wf.id :as id]
            [wf.query :as q]
            [wf.query.cursor :as cursor]
            [wf.query.registry :as reg]
            [wf.query.shape :as shape])
  (:import (java.sql Timestamp)
           (java.time Instant OffsetDateTime)
           (java.util UUID)))

(def ^:private e (reg/entity @reg/default-registry :process-instance))
(def ^:private uid (UUID/fromString "0198f000-0000-7000-8000-000000000001"))
(def ^:private raw
  {:run_id uid :business_key "k" :suspended false :ended true :open true
   :started_at (Timestamp/from (Instant/parse "2026-01-02T03:04:05.678Z"))
   :ended_at (OffsetDateTime/parse "2026-01-02T03:05:00Z") :tenant_id nil :held false})

(deftest compat-shape
  (let [m ((shape/row-mapper e :compat) raw)]
    (is (= {:id (str uid) :businessKey "k" :suspended false :ended true :tenantId nil
            :startedAt "2026-01-02T03:04:05.678+0000" :endedAt "2026-01-02T03:05:00.000+0000"
            :open true :held false}
           (select-keys m [:id :businessKey :suspended :ended :tenantId :startedAt :endedAt :open :held])))
    (is (contains? m :definitionId))
    (is (every? #(not (re-find #"[_-]" (name %))) (keys m)))))

(deftest compat-ids-use-api-text
  (let [n (id/text->uuid "42")
        m ((shape/row-mapper e :compat) (assoc raw :run_id n))]
    (is (= "42" (:id m)))))

(deftest native-shape
  (let [m ((shape/row-mapper e :native) raw)]
    (is (= uid (:run-id m)))
    (is (= (Instant/parse "2026-01-02T03:04:05.678Z") (:started-at m)))
    (is (= (Instant/parse "2026-01-02T03:05:00Z") (:ended-at m)))
    (is (contains? m :business-key))))

(deftest cursor-roundtrip
  (let [t (Instant/parse "2026-01-02T03:04:05.678901Z")
        tok (cursor/encode [:instant :uuid] (shape/key-values e (assoc raw :started_at t)))]
    (is (= [(OffsetDateTime/parse "2026-01-02T03:04:05.678901Z") uid]
           (cursor/decode [:instant :uuid] tok)))
    (is (re-matches #"[A-Za-z0-9_-]+" tok))))

(deftest filter-names-listed
  (is (some #{"businessKey"} (q/filter-names (q/engine :h2) :process-instance :compat)))
  (is (some #{"business-key"} (q/filter-names (q/engine :h2) :process-instance :native))))
