;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.files
  "Contents of imported file variables go to wf.files, owned by the stream whose event refers to
   them (DESIGN 11.4)."
  (:require [wf.store.sql :as sql])
  (:import (java.time ZoneOffset)))

(defn store!
  "Inserts `files` ({:file-id :owner-id :filename :mime :content :digest}, from wf.import.tree) in
   the partition `period`."
  [{:keys [store]} tx period files now]
  (doseq [{:keys [file-id owner-id filename mime content digest]} files]
    (sql/call (:stmts store) :insert-file tx
              {:period period :file-id file-id :owner-id owner-id :name filename
               :media-type (or mime "application/octet-stream")
               :size (alength ^bytes content) :sha256 digest :content content
               :created-at (.atOffset now ZoneOffset/UTC)})))
