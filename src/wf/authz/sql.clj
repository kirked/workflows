;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.authz.sql
  "Authorization as a WHERE predicate for wf.query. The rules are resolved here
   with wf.authz/decide into one default and a list of exceptions per resource
   type, so SQL only tests membership. Each list is one array parameter."
  (:require [clojure.string :as str]
            [wf.authz :as authz]
            [wf.authz.mapping :as mapping]
            [wf.id :as id]))

(defn- parse-id
  [type s]
  (case type
    :text s
    ;; only the API's own form, since `decide` compares strings
    :uuid (let [u (id/text->uuid s)] (when (= s (id/uuid->text u)) u))))

(defn- subquery
  "Ids of definitions, runs or tasks whose definition key is in the array."
  [via]
  (case via
    :definition "SELECT ad.definition_id FROM wf.definitions ad WHERE ad.model_key = ANY(?)"
    :run (str "SELECT ar.run_id FROM wf.runs ar JOIN wf.definitions ad"
              " ON ad.definition_id = ar.definition_id WHERE ad.model_key = ANY(?)")
    :task (str "SELECT ak.task_id FROM wf.tasks ak JOIN wf.definitions ad"
               " ON ad.definition_id = ak.definition_id WHERE ad.model_key = ANY(?)")))

(defn- alternative
  "true, nil (never) or a sqlvec for one mapping alternative."
  [compiled {:keys [resource permission column type via required] guard :when}]
  (let [rtype    (authz/resource-type resource)
        default  (authz/decide compiled rtype nil permission)
        key-type (if via :text type)
        ids      (into []
                       (comp (filter (fn [[t id]] (and (= t rtype) (not= "*" id))))
                             (map second)
                             (filter #(not= default (authz/decide compiled rtype % permission)))
                             (keep #(parse-id key-type %)))
                       (keys (:index compiled)))
        arr      (when (seq ids)
                   (if (= :uuid key-type) (into-array java.util.UUID ids) (into-array String ids)))
        present  (when required (str column " IS NOT NULL"))
        [sql & ps] (cond
                     (and default arr)
                     [(str "(" column " IS NULL OR "
                           (if via
                             (str column " NOT IN (" (subquery via) ")")
                             (str column " <> ALL(?)"))
                           ")")
                      arr]
                     default [nil]
                     arr [(if via
                            (str column " IN (" (subquery via) ")")
                            (str column " = ANY(?)"))
                          arr]
                     :else [false])
        parts    (remove nil? [guard present sql])]
    (cond
      (false? sql) nil
      (empty? parts) true
      :else (into [(str "(" (str/join " AND " parts) ")")] ps))))

(defn- any-of
  [compiled alternatives]
  (let [rs (keep #(alternative compiled %) alternatives)]
    (cond
      (some true? rs) true
      (empty? rs) nil
      :else (into [(str "(" (str/join " OR " (map first rs)) ")")] (mapcat rest) rs))))

(defn- prefixed
  [prefix r]
  (cond
    (nil? r) nil
    (true? r) [prefix]
    :else (into [(str "(" prefix " AND " (first r) ")")] (rest r))))

(defn predicate
  "[sql & params] restricting `entity` rows to what {:principal :rules} may see, or
   nil when everything is. `open` is the query's true, false or :any."
  [{:keys [principal rules]} entity open]
  (let [m        (or (get mapping/entities entity)
                     (throw (ex-info "Entity has no authorization mapping" {:entity entity})))
        compiled (authz/compile-rules rules principal)
        flag     (:open m)
        r (cond
            (or (nil? flag) (true? open)) (any-of compiled (:read m))
            (false? open) (any-of compiled (:history m))
            :else (let [a (any-of compiled (:read m))
                        h (any-of compiled (:history m))
                        parts (keep identity [(prefixed flag a) (prefixed (str "NOT " flag) h)])]
                    (cond
                      (and (true? a) (true? h)) true
                      (empty? parts) nil
                      :else (into [(str "(" (str/join " OR " (map first parts)) ")")]
                                  (mapcat rest) parts))))]
    (cond
      (true? r) nil
      (nil? r) ["1 = 0"]
      :else r)))
