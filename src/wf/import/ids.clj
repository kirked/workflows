;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.ids
  "Ids of imported things (DESIGN 6.8, 11.4): a source id keeps its identity through wf.id, so a
   UUID, a number or any other text maps to the same UUID every time, and the same id text can be
   looked up in the compatible API."
  (:require [clojure.string :as str]
            [wf.id :as id])
  (:import (java.nio.charset StandardCharsets)
           (java.util UUID)))

(def source "camunda7")

(defn uuid
  "UUID of a source id text."
  ^UUID [text]
  (id/text->uuid text))

(defn definition-uuid
  "UUID of a process definition id (`key:version:id`) or decision definition id."
  ^UUID [text]
  (id/text->uuid (last (str/split (str text) #":"))))

(defn derived
  "A UUID for a thing the source has no id for (a boundary token, a join arrival); stable."
  ^UUID [& parts]
  (UUID/nameUUIDFromBytes (.getBytes ^String (apply str "wf-import:" (interpose "|" parts))
                                     StandardCharsets/UTF_8)))

(defn history-stream-id
  "Stream of the history of an imported run (DESIGN 11.5); not the run's own stream."
  ^UUID [^UUID run-id]
  (id/history-stream-id run-id))
