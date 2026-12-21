;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.files
  "File contents of variables and attachments go to wf.files; events hold only a reference.
   `svc` is the command service."
  (:require [wf.audit.chain :as chain]
            [wf.store.sql :as sql])
  (:import (java.time Instant ZoneOffset)
           (java.util HexFormat)))

(def ^:private default-max-binary-bytes (* 10 1024 1024))

(defn- check-size!
  [limit ^bytes content name]
  (when (> (alength content) (long limit))
    (let [msg (str "Value of variable '" name "' exceeds the limit of " limit " bytes")]
      (throw (ex-info msg {:type :variable/too-large :wf.http/status 413
                           :wf.http/type "InvalidRequestException"})))))

(defn extract
  "[command files]: file contents replaced by refs, and the files to store."
  [{:keys [ids max-binary-bytes] :or {max-binary-bytes default-max-binary-bytes}} command]
  (let [files (volatile! [])
        refer (fn [name {:keys [type content value] :as t}]
                (case type
                  :bytes (do (check-size! max-binary-bytes value name) t)
                  :file (if-not content
                          t
                          (let [_ (check-size! max-binary-bytes content name)
                                file-id (ids)
                                digest (chain/sha256 content)]
                            (vswap! files conj (assoc t :file-id file-id :digest digest))
                            (-> (dissoc t :content)
                                (assoc :ref file-id
                                       :size (alength ^bytes content)
                                       :sha256 (.formatHex (HexFormat/of) digest)))))
                  t))
        walk (fn [vs] (into {} (map (fn [[n t]] [n (refer n t)])) vs))
        command (reduce (fn [c k] (cond-> c (get c k) (update k walk)))
                        command
                        [:variables :local-variables])]
    [command @files]))

(defn store!
  "Stores the extracted files whose ids are in `used`, the refs of the stored events."
  [{:keys [store]} tx {:keys [period owner-id]} files used ^Instant now]
  (let [used (set used)]
    (doseq [{:keys [file-id filename mime content digest]} files
            :when (used file-id)]
      (sql/call (:stmts store) :insert-file tx
                {:period period :file-id file-id :owner-id owner-id :name filename
                 :media-type (or mime "application/octet-stream")
                 :size (alength ^bytes content) :sha256 digest :content content
                 :created-at (.atOffset now ZoneOffset/UTC)}))))
