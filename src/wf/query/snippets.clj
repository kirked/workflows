;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.snippets
  "HugSQL snippet fragments of one dialect from sql/common/query.sql and
   sql/<dialect>/query.sql. Nothing is interned, so both can load in one JVM."
  (:require [hugsql.core :as hugsql]
            [wf.store.dialect :as dialect]))

(defn load-snippets
  "Map of snippet keyword to (fn [params]) returning [sql & args]. A name in both
   files is an error."
  [kind]
  (let [[common dialect-dir] (dialect/sql-dirs kind)
        load (fn [dir] (hugsql/map-of-sqlvec-fns (str dir "/query.sql") {:fn-suffix ""}))
        c    (load common)
        d    (load dialect-dir)]
    (when-let [dup (seq (filter (set (keys c)) (keys d)))]
      (throw (ex-info "Snippet in both common and dialect" {:names dup})))
    (into {} (map (fn [[k v]] [k (:fn v)])) (merge c d))))

(defn frag
  "Fragment [sql & args] of snippet k."
  [snips k params]
  (if-let [f (get snips k)]
    (f params)
    (throw (ex-info "Unknown snippet" {:snippet k}))))
