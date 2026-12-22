(ns build
  "Uberjar builds. Run with the :build alias: clojure -T:build prod"
  (:require [clojure.edn :as edn]
            [clojure.tools.build.api :as b])
  (:import (java.util.zip ZipFile)))

(def main-ns 'wf.main)
(def class-dir "target/classes")
(def prod-jar "target/wf.jar")
(def local-jar "target/wf-local.jar")
(def ui-main-ns 'wf.ui.main)
(def ui-jar "target/wf-ui.jar")

;; what the standalone UI needs, taken from the versions in deps.edn
(def ui-libs
  '[aero/aero buddy/buddy-sign ch.qos.logback/logback-classic com.brunobonacci/mulog
    com.cnuernber/charred hiccup/hiccup metosin/malli metosin/reitit-ring mount/mount
    net.logstash.logback/logstash-logback-encoder org.clojure/clojure ring/ring-core
    ring/ring-jetty-adapter])

(defn- clean
  [_]
  (b/delete {:path "target"}))

(defn- uber
  [{:keys [aliases jar]}]
  (let [basis (b/create-basis {:project "deps.edn" :aliases aliases})]
    (b/delete {:path class-dir})
    (b/copy-dir {:src-dirs ["src" "resources" "ui/src" "ui/resources"] :target-dir class-dir})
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

(defn check-no-jdbc
  "Fails when the jar contains a JDBC driver."
  [{:keys [jar] :or {jar ui-jar}}]
  (let [bad (filterv #(or (= % "META-INF/services/java.sql.Driver")
                          (.startsWith ^String % "org/h2/")
                          (.startsWith ^String % "org/postgresql/"))
                     (entries jar))]
    (when (seq bad)
      (throw (ex-info (str jar " contains a JDBC driver") {:count (count bad) :first (first bad)})))
    (println jar "has no JDBC driver")))

;; the core namespaces the UI may use (test/ui boundary test)
(def ui-leaves
  ["wf/auth/jwks.clj" "wf/auth/jwt.clj" "wf/authz.clj" "wf/authz/mapping.clj" "wf/http/jetty.clj"
   "wf/http/outbound.clj"])

(defn ui
  "Standalone UI uberjar: ui/ plus the leaf namespaces, no other core code and no JDBC driver."
  [_]
  (let [basis (b/create-basis {:project {:paths ["ui/src" "ui/resources"]
                                         :deps (select-keys (:deps (edn/read-string (slurp "deps.edn")))
                                                            ui-libs)}})
        dir "target/ui-classes"]
    (b/delete {:path dir})
    (b/delete {:path ui-jar})
    (b/copy-dir {:src-dirs ["ui/src" "ui/resources"] :target-dir dir})
    (doseq [leaf ui-leaves]
      (b/copy-file {:src (str "src/" leaf) :target (str dir "/" leaf)}))
    (b/copy-file {:src "resources/logback.xml" :target (str dir "/logback.xml")})
    (b/compile-clj {:basis basis :class-dir dir :ns-compile [ui-main-ns 'wf.http.jetty]})
    (b/uber {:basis basis :class-dir dir :main ui-main-ns :uber-file ui-jar
             :conflict-handlers {"META-INF/services/.*" :append-dedupe}})
    (check-no-jdbc {:jar ui-jar})))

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
  (prod nil) (local nil) (ui nil))
