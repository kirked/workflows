;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.boundary-test
  "The UI is a client of /api: of the core's namespaces it uses only leaf ones."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import (java.io PushbackReader)))

(def ^:private leaves
  '#{wf.id wf.authz wf.authz.mapping wf.auth.jwt wf.auth.jwks wf.http.outbound wf.http.jetty})

(defn- sources
  [dir]
  (filter #(str/ends-with? (str %) ".clj") (file-seq (io/file dir))))

(defn- core-symbols
  "Every wf.* namespace named in the file, outside the UI's own."
  [file]
  (with-open [in (PushbackReader. (io/reader file))]
    (binding [*read-eval* false]
      (->> (repeatedly #(read {:eof ::eof :read-cond :allow} in))
           (take-while #(not= ::eof %))
           (mapcat #(tree-seq coll? seq %))
           (filter symbol?)
           (keep #(let [s (or (namespace %) (name %))]
                    (when (and (str/starts-with? s "wf.") (not (str/starts-with? s "wf.ui.")))
                      (symbol s))))
           set))))

(deftest ui-uses-only-leaf-namespaces
  (let [used (into #{} (mapcat core-symbols) (sources "ui/src"))]
    (is (seq (sources "ui/src")))
    (is (empty? (remove leaves used))))
  (doseq [leaf leaves
          :let [f (io/file "src" (str (str/replace (name leaf) "." "/") ".clj"))]]
    (is (empty? (remove leaves (disj (core-symbols f) leaf))) (str leaf))))
