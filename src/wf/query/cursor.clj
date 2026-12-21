;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.cursor
  "Opaque keyset cursors: the order-column values of the last row returned."
  (:require [charred.api :as json]
            [wf.query.coerce :as coerce]
            [wf.query.error :as err])
  (:import (java.nio.charset StandardCharsets)
           (java.util Base64)))

(defn- wire
  [type v]
  (case type
    (:uuid :text :bool :int) (if (= type :uuid) (str v) v)
    :num (str v)
    :instant (str (coerce/->instant v))))

(defn encode
  "Token for `vals` (normalised output values), by column types."
  [types vals]
  (let [s (json/write-json-str (mapv wire types vals))]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                     (.getBytes ^String s StandardCharsets/UTF_8))))

(defn decode
  "Bind parameters from a token; a damaged or foreign token is a caller error."
  [types token]
  (let [bad (fn [why] (err/fail! :bad-cursor (str "Invalid cursor: " why) {:cursor token}))
        vs  (try (json/read-json (String. (.decode (Base64/getUrlDecoder) ^String token)
                                          StandardCharsets/UTF_8))
                 (catch Exception _ (bad "unreadable")))]
    (when-not (and (sequential? vs) (= (count vs) (count types))) (bad "wrong shape"))
    (mapv (fn [t v]
            (when (nil? v) (bad "null key"))
            (coerce/->param t v {:name "cursor"}))
          types vs)))
