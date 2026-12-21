;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

;; clj-kondo has no class-level ban, so use its analysis output.
;; Fails on Jetty or servlet classes outside wf.http.jetty (and its sub-namespaces).
;; Run: clojure -Sdeps '{:deps {clj-kondo/clj-kondo {:mvn/version "2026.12.07"}}}' -M dev/check_jetty_confinement.clj [paths...]
(require '[clj-kondo.core :as kondo]
         '[clojure.string :as str])

(def forbidden ["org.eclipse.jetty." "javax.servlet." "jakarta.servlet."])

(defn allowed-ns?
  [ns-sym]
  (let [s (str ns-sym)]
    (or (= s "wf.http.jetty") (str/starts-with? s "wf.http.jetty."))))

(let [paths (or (seq *command-line-args*) ["src" "test" "dev"])
      {:keys [analysis]} (kondo/run! {:lint paths
                                      :config {:output {:analysis {:java-class-usages true}}}})
      ns-of-file (into {} (map (juxt :filename :name)) (:namespace-definitions analysis))
      bad (for [{:keys [class filename row col]} (:java-class-usages analysis)
                :when (some #(str/starts-with? (str class) %) forbidden)
                :when (not (allowed-ns? (ns-of-file filename)))]
            (format "%s:%d:%d: error: %s is only allowed in wf.http.jetty" filename row col class))]
  (run! println bad)
  (System/exit (if (seq bad) 1 0)))
