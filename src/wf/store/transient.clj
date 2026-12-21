;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.transient
  (:import (java.sql SQLException)))

;; serialization, deadlock, lock timeout, concurrent update, duplicate stream seq
(def ^:private states #{"40001" "40P01" "55P03" "HYT00" "90131" "23505"})

(defn error?
  "Did `t` come from a conflict with another transaction or a lost connection?"
  [^Throwable t]
  (boolean (some (fn [x]
                   (when (instance? SQLException x)
                     (let [s (str (.getSQLState ^SQLException x))]
                       (or (states s) (.startsWith s "08") (.startsWith s "57P")))))
                 (take-while some? (iterate #(.getCause ^Throwable %) t)))))
