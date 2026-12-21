;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.store.storage-spec
  "Table spec parsed from STORAGE.md section 3, and the checks that compare it
   with a migrated database or with the SQL directories."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.store.migrate :as migrate]
            [wf.store.sql :as sql]))

(def ^:private row-re #"^\|\s*`(\w+)`\s*\|\s*([^|]*?)\s*\|\s*([^|]*?)\s*\|")

(defn parse-storage
  "{table-name {column-name {:type \"uuid\" :null? false}}} from STORAGE.md."
  [text]
  (let [section (-> text
                    (str/split #"(?m)^## 3\. Tables\s*$") second
                    (str/split #"(?m)^## 4\. ") first)]
    (loop [lines (str/split-lines section) table nil acc {}]
      (if-let [line (first lines)]
        (if-let [[_ t] (re-matches #"#{3,4}\s+`wf\.(\w+)`\s*" line)]
          (recur (rest lines) t (assoc acc t {}))
          (if-let [[_ col type nul] (and table (re-find row-re line))]
            (recur (rest lines) table
                   (assoc-in acc [table col] {:type type :null? (= "yes" nul)}))
            (recur (rest lines) table acc)))
        acc))))

(defn load-spec
  []
  (parse-storage (slurp "docs/STORAGE.md")))

(defn live-schema
  "{table {column {:null? bool}}} for schema wf in the connected database."
  [ds]
  (reduce
   (fn [acc {:keys [table_name column_name is_nullable]}]
     (assoc-in acc [(str/lower-case table_name) (str/lower-case column_name)]
               {:null? (= "YES" is_nullable)}))
   {}
   (jdbc/execute! ds ["SELECT table_name, column_name, is_nullable
                       FROM information_schema.columns
                       WHERE lower(table_schema) = 'wf'"]
                  {:builder-fn rs/as-unqualified-lower-maps})))

(defn schema-problems
  "Differences between spec and live schema, as strings. With complete? false
   (before Phase 3) spec tables may be absent, but any table that exists must
   match; set complete? true once all 21 tables are migrated."
  [spec live {:keys [complete?]}]
  (concat
   (for [t (sort (set/difference (set (keys live)) (set (keys spec))))]
     (str "table not in STORAGE.md: " t))
   (when complete?
     (for [t (sort (set/difference (set (keys spec)) (set (keys live))))]
       (str "table missing: " t)))
   (for [t (sort (set/intersection (set (keys spec)) (set (keys live))))
         :let [s (get spec t) l (get live t)]
         p (concat
            (for [c (sort (set/difference (set (keys s)) (set (keys l))))]
              (str t "." c " missing"))
            (for [c (sort (set/difference (set (keys l)) (set (keys s))))]
              (str t "." c " not in STORAGE.md"))
            (for [c (sort (set/intersection (set (keys s)) (set (keys l))))
                  :when (not= (:null? (s c)) (:null? (l c)))]
              (str t "." c " nullability: doc " (:null? (s c)) ", db " (:null? (l c)))))]
     p)))

;; Statement and migration parity

(defn- names
  [dir file]
  (set (keys (sql/file-statements dir file))))

(defn- disk-files
  [dir]
  (some->> (io/resource dir) io/file .list
           (filter #(str/ends-with? % ".sql"))
           (map #(str/replace % #"\.sql$" ""))
           set))

(defn statement-problems
  "A statement is in common, or under the same file and name in both dialect
   dirs; never in both places, never in one dialect only."
  []
  (let [pg "sql/postgres" h2 "sql/h2" cm "sql/common"]
    (concat
     (for [d [cm pg h2]
           f (set/difference (or (disk-files d) #{}) (set sql/files))]
       (str d "/" f ".sql is not listed in wf.store.sql/files"))
     (for [f sql/files
           :let [c (names cm f) p (names pg f) h (names h2 f)]
           msg (concat
                (for [n (set/union (set/intersection c p) (set/intersection c h))]
                  (str f "/" n " is in common and a dialect dir"))
                (for [n (set/difference p h)] (str f "/" n " missing from h2"))
                (for [n (set/difference h p)] (str f "/" n " missing from postgres")))]
       msg))))

(defn migration-problems
  []
  (let [p (migrate/migration-ids :postgres) h (migrate/migration-ids :h2)]
    (when (not= p h)
      [(str "migration ids differ: postgres " p ", h2 " h)])))
