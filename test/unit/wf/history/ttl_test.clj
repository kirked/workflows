;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.history.ttl-test
  (:require [clojure.test :refer [deftest is]]
            [wf.history.ttl :as ttl])
  (:import (java.time Instant)))

(deftest days
  (is (= 5 (ttl/days "5")))
  (is (= 5 (ttl/days "P5D")))
  (is (nil? (ttl/days "abc")))
  (is (nil? (ttl/days nil))))

(deftest removal-time
  (is (= (Instant/parse "2026-01-04T10:00:00Z") (ttl/removal-time (Instant/parse "2026-01-01T10:00:00Z") "3")))
  (is (nil? (ttl/removal-time (Instant/now) nil))))

(deftest window
  (let [w {:start "22:00" :end "02:00"}]
    (is (ttl/in-window? w (Instant/parse "2026-01-01T23:00:00Z")))
    (is (ttl/in-window? w (Instant/parse "2026-01-02T01:59:00Z")))
    (is (not (ttl/in-window? w (Instant/parse "2026-01-02T02:00:00Z"))))
    (is (ttl/in-window? nil (Instant/now)))
    (is (= (Instant/parse "2026-01-01T22:00:00Z") (ttl/next-start w (Instant/parse "2026-01-01T12:00:00Z"))))
    (is (= (Instant/parse "2026-01-02T22:00:00Z") (ttl/next-start w (Instant/parse "2026-01-02T12:00:00Z"))))
    (is (= {:start (Instant/parse "2026-01-01T22:00:00Z") :end (Instant/parse "2026-01-02T02:00:00Z")}
           (ttl/window-times w (Instant/parse "2026-01-01T12:00:00Z"))))))

(deftest enforcement
  (let [cfg {:enforce? true :mode :hide :definitions {"a" {:enforce? false} "b" {:mode :hide}}}]
    (is (= {:enforce? true :mode :hide} (ttl/enforcement cfg "x")))
    (is (= {:enforce? false :mode :hide} (ttl/enforcement cfg "a")))
    (is (ttl/enabled? cfg))
    (is (ttl/enabled? {:enforce? false :definitions {"a" {:enforce? true}}}))
    (is (not (ttl/enabled? {:enforce? false})))))
