;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.auth.gateway
  "Gateway sign-in: a proxy in front of the UI adds a JWT to each request. It is forwarded to
   the core, which verifies it; the UI neither reads nor keeps it."
  (:require [clojure.string :as str]))

(defn token
  "The token in the configured header, or nil."
  [{:keys [header]} req]
  (let [value (some-> (get-in req [:headers (str/lower-case header)])
                      str/trim
                      (str/replace #"(?i)^bearer\s+" ""))]
    (when (re-matches #"[A-Za-z0-9._~+/=-]+" (str value))
      value)))
