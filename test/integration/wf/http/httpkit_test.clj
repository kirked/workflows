;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns integration.wf.http.httpkit-test
  "Second server: http-kit holds bodies in memory and has no client-gone?, so
   those cases are skipped."
  (:require [clojure.test :refer [deftest]]
            [integration.wf.http.adapter-suite :as suite]))

(def adapter
  {:start    'wf.http.httpkit/start
   :features #{}
   :idle-ms  500})

(deftest basic (suite/basic adapter))
(deftest many-waiting (suite/many-waiting adapter))
(deftest long-wait (suite/long-wait adapter))
(deftest disconnects (suite/disconnects adapter))
