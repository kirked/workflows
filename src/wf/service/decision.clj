;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.decision
  "Decision binding and evaluation against deployed definitions."
  (:require [clojure.string :as str]
            [wf.dmn.eval :as dmn-eval]
            [wf.dmn.parse :as dmn]
            [wf.id :as id]
            [wf.store.sql :as sql])
  (:import (java.time LocalDate)))

;; wf.service.deploy/base-period, which cannot be required here (cycle)
(def ^:private base-period (LocalDate/of 1970 1 1))

(defn- failure
  [msg]
  (ex-info msg {:type :dmn/error}))

(defn definition-id
  "Definition id of the decision `key` under `binding`; `caller` is the definition id of the
   calling process, needed for the deployment binding."
  [{:keys [stmts]} tx caller {:keys [key binding version version-tag]}]
  (let [binding (or binding "latest")
        deployment (when (= "deployment" binding)
                     (:deployment_id (sql/call stmts :calling-definition tx {:definition-id caller})))
        rows (sql/call stmts
                       (case binding
                         "latest" :called-latest
                         "version" :called-version
                         "versionTag" :called-version-tag
                         "deployment" :called-deployment
                         (throw (failure (str "unknown binding " (pr-str binding)))))
                       tx
                       {:kind "decision" :model-key key :version (some-> version str/trim parse-long)
                        :version-tag version-tag :deployment-id deployment})]
    (cond
      (empty? rows)
      (throw (failure (str "no decision definition deployed with key = '" key "'"
                           (case binding
                             "version" (str ", version = '" version "'")
                             "versionTag" (str ", versionTag = '" version-tag "'")
                             "deployment" (str " in deployment = '" (some-> deployment id/uuid->text) "'")
                             ""))))
      (next rows)
      (throw (failure (str "Found more than one decision definition for key '" key
                           "' and versionTag '" version-tag "'")))
      :else (:definition_id (first rows)))))

(defn evaluate-definition
  "wf.dmn.eval/evaluate on a stored decision definition; each entry of :decisions also gets
   :definition-id where it has one. Throws ex-info :type :dmn/error."
  [{:keys [stmts]} tx definition-id vars opts]
  (let [r (or (sql/call stmts :definition-source tx {:definition-id definition-id :period base-period})
              (throw (failure "no such decision definition")))
        result (dmn-eval/evaluate (dmn/parse (:content r)) (:model_key r) vars opts)
        ids (into {(:model_key r) definition-id}
                  (map (juxt :model_key :definition_id))
                  (sql/call stmts :sibling-decisions tx {:definition-id definition-id}))]
    (update result :decisions
            (partial mapv (fn [d] (assoc d :definition-id (get ids (:decision-key d))))))))

(defn evaluate-ref
  "Resolves and evaluates the reference of a business rule task; failures are returned as
   {:error message}."
  [svc tx caller {:keys [decision variables]} opts]
  (try (evaluate-definition svc tx (definition-id svc tx caller decision) variables opts)
       (catch clojure.lang.ExceptionInfo e
         (if (= :dmn/error (:type (ex-data e)))
           {:error (ex-message e)}
           (throw e)))))
