;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.error
  "Query problems that are the caller's fault; the HTTP layer maps them to 400.")

(defn fail!
  "Throws ex-info with :type :wf.query/invalid and a keyword :code."
  [code msg data]
  (throw (ex-info msg (assoc data :type :wf.query/invalid :code code))))

(defn invalid?
  [e]
  (= :wf.query/invalid (:type (ex-data e))))
