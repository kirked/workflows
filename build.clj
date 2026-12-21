(ns build
  "Uberjar builds. Run with the :build alias: clojure -T:build prod"
  (:require [clojure.tools.build.api :as b])
  (:import (java.util.zip ZipFile)))

(def main-ns 'wf.main)
(def class-dir "target/classes")
(def prod-jar "target/wf.jar")
(def local-jar "target/wf-local.jar")

(defn- clean
  [_]
  (b/delete {:path "target"}))

(defn- uber
  [{:keys [aliases jar]}]
  (let [basis (b/create-basis {:project "deps.edn" :aliases aliases})]
    (b/delete {:path class-dir})
    (b/copy-dir {:src-dirs ["src" "resources"] :target-dir class-dir})
    (b/compile-clj {:basis basis :class-dir class-dir :ns-compile [main-ns]})
    (b/uber {:basis basis :class-dir class-dir :main main-ns :uber-file jar
             ;; merge SPI files (JDBC drivers, SLF4J providers) instead of dropping duplicates
             :conflict-handlers {"META-INF/services/.*" :append-dedupe}})
    jar))

(defn- entries
  [jar]
  (with-open [z (ZipFile. ^String jar)]
    (mapv #(.getName ^java.util.zip.ZipEntry %) (enumeration-seq (.entries z)))))

(defn check-no-h2
  "Fails when the jar contains any org/h2 class."
  [{:keys [jar] :or {jar prod-jar}}]
  (let [bad (filterv #(.startsWith ^String % "org/h2/") (entries jar))]
    (when (seq bad)
      (throw (ex-info (str jar " contains H2 classes") {:count (count bad) :first (first bad)})))
    (println jar "has no H2 classes")))

(defn prod
  "Production uberjar: no :local alias, verified free of H2."
  [_]
  (clean nil)
  (check-no-h2 {:jar (uber {:aliases [] :jar prod-jar})}))

(defn local
  "Local uberjar: includes H2 via the :local alias."
  [_]
  (b/delete {:path local-jar})
  (let [jar (uber {:aliases [:local] :jar local-jar})]
    (when-not (some #(.startsWith ^String % "org/h2/") (entries jar))
      (throw (ex-info "local jar is missing H2" {:jar jar})))
    (println jar "includes H2")))

(defn all
  [_]
  (prod nil) (local nil))
