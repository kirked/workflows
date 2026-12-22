;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns licences
  "Licence check and third-party notices over the resolved dependency graph.
   Run: clojure -T:build licences/check    (fails on unapproved licences)
        clojure -T:build licences/notices  (writes target/THIRD-PARTY-NOTICES.md)"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.deps :as deps]
            [clojure.xml :as xml])
  (:import (java.io File)
           (java.security MessageDigest)
           (java.util HexFormat)
           (javax.xml.parsers SAXParserFactory)))

(def config (edn/read-string (slurp "dev/licences.edn")))

(defn- startparse
  [^File f ch]
  (let [fac (doto (SAXParserFactory/newInstance)
              (.setFeature "http://apache.org/xml/features/disallow-doctype-decl" true))]
    (.parse (.newSAXParser fac) f ch)))

(defn- child
  [el tag]
  (first (filter #(= tag (:tag %)) (:content el))))
(defn- text
  [el tag]
  (some-> (child el tag) :content first str/trim))

(defn- pom-file
  [^String jar]
  (let [f (io/file (str/replace jar #"\.jar$" ".pom"))]
    (when (.exists f) f)))

(defn- repo-root
  "Local repository root, given a POM and the number of directories above it that belong to its coordinates."
  [^File pom depth]
  (nth (iterate #(.getParentFile ^File %) (.getParentFile pom)) depth))

(defn- pom-licences
  "Declared licences as [name url] pairs, following parent POMs. depth: see repo-root."
  [^File pom depth]
  (when (and pom (.exists pom))
    (let [root (xml/parse pom startparse)
          ls (some->> (child root :licenses) :content
                      (map (fn [l] [(text l :name) (text l :url)])))]
      (or (seq ls)
          (when-let [p (child root :parent)]
            (let [g (text p :groupId) a (text p :artifactId) v (text p :version)
                  f (io/file (repo-root pom depth) (str (str/replace g "." "/") "/" a "/" v "/" a "-" v ".pom"))]
              (pom-licences f (+ 2 (count (str/split g #"\."))))))))))

(defn- normalise
  [[nm url]]
  (let [s (str nm " " url)]
    (or (some (fn [[re id]] (when (re-find (re-pattern re) s) id)) (:patterns config))
        (str "UNKNOWN:" s))))

(defn- project-url
  [^File pom]
  (when (and pom (.exists pom)) (text (xml/parse pom startparse) :url)))

(defn- libs
  [aliases]
  (:libs (deps/create-basis {:project "deps.edn" :aliases aliases})))

(defn report
  "One map per library in the production and :local graphs."
  []
  (->> (merge (libs []) (libs [:local]))
       (map (fn [[lib {:keys [paths] :mvn/keys [version]}]]
              (let [jar (first paths)
                    pom (some-> jar pom-file)
                    declared (map normalise (pom-licences pom (+ 2 (count (str/split (namespace lib) #"\.")))))
                    override (get (:overrides config) lib)
                    ids (cond override [(:licence override)] (seq declared) declared :else ["MISSING"])]
                {:lib lib :version version :licences (vec (distinct ids)) :url (project-url pom)
                 :ok? (boolean (some (:approved config) ids))})))
       (sort-by (comp str :lib))))

(defn- sha256
  [file]
  (with-open [in (io/input-stream file)]
    (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") (.readAllBytes in)))))

(defn- vendored
  "The files copied into the repository, :ok? when approved and unchanged."
  []
  (for [{:keys [licence file] :as v} (:vendored config)]
    (assoc v
           :lib (:name v)
           :licences [licence]
           :ok? (boolean (and (some (:approved config) [licence]) (= (:sha256 v) (sha256 file)))))))

(defn check
  [_]
  (let [rows (concat (report) (vendored))
        bad (remove :ok? rows)]
    (doseq [{:keys [lib version licences]} bad]
      (println "UNAPPROVED" lib version (pr-str licences)))
    (println (count rows) "libraries checked," (count bad) "unapproved")
    (when (seq bad) (System/exit 1))))

(defn notices
  [_]
  (let [f (io/file "target/THIRD-PARTY-NOTICES.md")]
    (io/make-parents f)
    (spit f (str "# Third-party notices\n\n"
                 "Each library keeps its own licence. EPL and MPL libraries are used unmodified; "
                 "their source is available from the project URLs below.\n\n"
                 "| Library | Version | Licence | Project |\n| --- | --- | --- | --- |\n"
                 (str/join "\n" (for [{:keys [lib version licences url]} (concat (report) (vendored))]
                                  (str "| " lib " | " version " | " (str/join " or " licences) " | " url " |")))
                 "\n"))
    (println "wrote" (str f))))
