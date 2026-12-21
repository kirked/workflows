;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.preflight
  "Preflight scanner (DESIGN 11.3 step 1). Reads a directory of .bpmn/.dmn files
   and/or a Camunda 7 database, changes nothing, and writes an EDN report, a
   Markdown report and a skeleton handler registry (DESIGN 5.5).

     clojure -M:dev:local -m wf.import.preflight --dir models --out report
     clojure -M:dev:local -m wf.import.preflight --jdbc-url jdbc:postgresql://h/db --user u --out report"
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [wf.bpmn.validate :as validate]
            [wf.dmn.parse :as dmn]
            [wf.el :as el]
            [wf.import.preflight.db :as db]
            [wf.import.preflight.report :as report])
  (:import (java.io File)
           (java.nio.file Files)))

;;; sources: {:name :kind :load (fn [] bytes) :procs [{:key :label :runs :tenant}]}

(defn dir-sources
  [dir]
  (let [root (io/file dir)]
    (vec (for [^File f (sort-by #(.getPath ^File %) (file-seq root))
               :when (.isFile f)
               :let [n (.getName f)
                     kind (cond (re-find #"(?i)\.(bpmn|bpmn20\.xml)$" n) :bpmn
                                (re-find #"(?i)\.dmn$" n) :dmn)]
               :when kind]
           {:name (str (.relativize (.toPath root) (.toPath f)))
            :kind kind
            :load #(Files/readAllBytes (.toPath f))}))))

;;; fact extraction

(defn- proc-info
  [src key n-models]
  (or (some #(when (= key (:key %)) %) (:procs src))
      {:label (if (> n-models 1) (str (:name src) "#" key) (:name src)) :key key}))

(defn- bean-facts
  [ast]
  (for [c (el/bean-calls ast)] (assoc c :cat :bean)))

(defn- juel-facts
  [text delegate?]
  (try
    (let [ast (el/parse text)]
      (if (and delegate? (= :el/ref (first ast)))
        [{:cat :delegate :name (second ast) :via :delegate-expression}]
        (bean-facts ast)))
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn- script-lang
  [{:keys [language format]}]
  (if (= :other language) (keyword (str/lower-case (or format "other"))) language))

(defn- walk-facts
  "Delegates, bean calls and scripts inside an element or listener tree."
  [x]
  (cond
    (and (map? x) (= :class (:kind x)))
    (when (:class x) [{:cat :delegate :name (:class x) :via :class}])

    (and (map? x) (= :delegate-expression (:kind x)))
    (let [[_ _ text] (:expr x)] (when text (juel-facts text true)))

    (and (map? x) (= :script (:kind x)))
    [{:cat :script :language (script-lang x)}]

    (and (vector? x) (= :el/raw (first x)))
    (let [[_ lang text] x]
      (if (= :juel lang)
        (juel-facts text false)
        [{:cat :script :language (if (= :other lang) :other lang)}]))

    (map? x) (mapcat walk-facts (vals x))
    (coll? x) (mapcat walk-facts x)))

(defn- form-facts
  [el]
  (when-let [f (:form el)]
    (concat (when (:key f) [{:cat :form :kind :key :value (:key f)}])
            (when (:ref f) [{:cat :form :kind :ref :value (:ref f)}])
            (when (or (seq (:fields f)) (seq (:properties f)))
              [{:cat :form :kind :embedded :value "camunda:formData / formProperty"}]))))

(defn- element-facts
  [el]
  (let [ctx {:element (:id el) :type (:type el)}]
    (map #(merge ctx %)
         (concat (walk-facts (dissoc el :in :out :form))
                 (form-facts el)))))

(def ^:private problem-codes #{:expr/feel-parse :expr/feel-leading-equals :expr/juel-parse :expr/empty})

(defn- finding-facts
  [findings key]
  (for [f findings
        :when (= key (:process f))
        :let [code (:code f)]
        :when (not= "unsupported" (namespace code))]
    (if (= "expr" (namespace code))
      {:cat :expression-problem :code code :element (:id f) :text (:text f) :message (:message f)
       :unparseable? (contains? problem-codes code)}
      {:cat :finding :code code :element (:id f) :message (:message f)})))

(defn- analyze-bpmn
  [src bs]
  (let [{:keys [errors models]} (validate/validate-source bs)
        n (count models)]
    (if (and (empty? models) (seq errors))
      {:defs [{:label (:name src) :kind :bpmn :status :rejected}]
       :facts [{:cat :unparseable-file :def (:name src) :message (:message (first errors))}]}
      (let [infos (mapv #(proc-info src (:model/key %) n) models)]
        {:defs (mapv (fn [m i] (cond-> {:label (:label i) :kind :bpmn :key (:model/key m)
                                        :executable? (:model/executable? m) :status :ok}
                                 (:runs i) (assoc :runs (:runs i))
                                 (:tenant i) (assoc :tenant (:tenant i))))
                     models infos)
         :facts
         (vec
          (distinct
           (mapcat
            (fn [m i]
              (let [base {:def (:label i) :runs (:runs i)}]
                (map #(merge base %)
                     (concat
                      (for [u (:unsupported m)]
                        (if (= :zeebe-extension (:kind u))
                          {:cat :camunda8 :element (:id u) :detail (:detail u)}
                          {:cat :unsupported :kind (:kind u) :element (:id u) :loc (:loc u)
                           :detail (:detail u)}))
                      (mapcat element-facts (concat (vals (:elements m)) (vals (:flows m))
                                                    [{:id (:model/key m)
                                                      :execution-listeners (:execution-listeners m)}]))
                      (finding-facts errors (:model/key m))))))
            models infos)))}))))

;; Camunda Modeler writes JUEL cells with or without ${}; wrap bare ones so calls are found
(defn- cell-expr
  [t]
  (if (el/expression? t) t (str "${" t "}")))

(defn- dmn-juel-cells
  [m]
  (->> (tree-seq coll? seq m)
       (filter #(and (map? %) (= :juel (:lang %)) (string? (:text %))))
       (mapcat #(juel-facts (cell-expr (:text %)) false))))

(defn- analyze-dmn
  [src bs]
  (let [m (dmn/parse bs)
        procs (:procs src)
        label (if (seq procs) (str/join ", " (map :label procs)) (:name src))
        base {:def label :runs nil}]
    {:defs [(cond-> {:label label :kind :dmn :status :ok :decisions (vec (keys (:decisions m)))}
              (:tenant (first procs)) (assoc :tenant (:tenant (first procs))))]
     :facts
     (mapv #(merge base %)
           (concat
            (for [e (:errors m)]
              (if (#{:feel-parse :el-parse} (:kind e))
                {:cat :expression-problem :code (keyword "dmn" (name (:kind e))) :element (:id e)
                 :text (:text e) :message (:message e) :unparseable? true}
                {:cat :finding :code (keyword "dmn" (name (:kind e))) :element (:id e)
                 :message (:message e)}))
            (for [u (:unsupported m)]
              {:cat :unsupported :kind (keyword "dmn" (name (:kind u))) :element (:id u) :loc (:loc u)
               :detail (:language u)})
            (for [u (:unsupported m) :when (= :expression-language (:kind u))]
              {:cat :script :language (keyword (str/lower-case (or (:language u) "other")))})
            (dmn-juel-cells m)))}))

(defn analyze-source
  [src]
  (try
    (let [bs ((:load src))]
      (case (:kind src)
        :bpmn (analyze-bpmn src bs)
        :dmn (analyze-dmn src bs)))
    (catch Throwable t
      {:defs [{:label (:name src) :kind (:kind src) :status :rejected}]
       :facts [{:cat :unparseable-file :def (:name src) :message (ex-message t)}]})))

;;; aggregation

(defn- affected
  [fs]
  (let [ds (distinct (map (juxt :def :runs) fs))]
    {:defs (vec (sort (distinct (map first ds))))
     :runs (when (some second ds) (reduce + 0 (keep second ds)))}))

(defn- by
  [facts cat keyfn make]
  (->> (filter #(= cat (:cat %)) facts)
       (group-by keyfn)
       (sort-by (comp str key))
       (mapv (fn [[k fs]] (merge (make k fs) {:usages (count fs)} (affected fs))))))

(defn- id-blockers
  [db]
  (when (seq (:tenants db)) nil))

(defn- blockers
  [{:keys [db unsupported camunda8]}]
  (cond-> []
    (seq (:tenants db)) (conj (str "tenants present (" (count (:tenants db)) "): import is refused"))
    (seq (:batches db)) (conj (str (reduce + (map :count (:batches db))) " open batch(es): finish them before running or full scope"))
    (some pos? (map :runs (:java-serialized db)))
    (conj "Java-serialized variables on open runs: resolve in Camunda before cutover")
    (seq unsupported) (conj "unsupported elements: affected definitions deploy only as non-startable")
    (seq (:defs camunda8)) (conj "Camunda 8 models found: not supported")
    (> (count (:engines db)) 1) (conj "several engines found: preflight and import each separately (--schema, --prefix)")))

(defn build-report
  [results db meta]
  (let [defs (vec (mapcat :defs results))
        facts (vec (mapcat :facts results))
        c8 (filter #(= :camunda8 (:cat %)) facts)
        unsupported (by facts :unsupported :kind
                        (fn [k fs] {:kind k
                                    :at (vec (take 50 (map #(select-keys % [:def :element :loc :detail]) fs)))}))
        report {:preflight/version 1
                :source meta
                :summary {:definitions (count defs)
                          :bpmn (count (filter #(= :bpmn (:kind %)) defs))
                          :dmn (count (filter #(= :dmn (:kind %)) defs))
                          :rejected (count (filter #(= :rejected (:status %)) defs))
                          :open-runs (:open-runs db)}
                :definitions defs
                :unsupported unsupported
                :scripts (by facts :script :language (fn [k _] {:language k}))
                :camunda8 (assoc (affected c8) :elements (count c8))
                :forms (by facts :form (juxt :kind :value) (fn [[k v] _] {:kind k :value v}))
                :delegates (by facts :delegate :name
                               (fn [k fs] {:name k :via (vec (sort (distinct (map :via fs))))}))
                :beans (by facts :bean (juxt :bean :method)
                           (fn [[b m] fs] {:bean b :method m
                                           :arities (vec (sort (distinct (map :arity fs))))}))
                :expression-problems (vec (for [f facts :when (= :expression-problem (:cat f))]
                                            (select-keys f [:def :runs :element :code :text :message :unparseable?])))
                :findings (by facts :finding :code (fn [k _] {:code k}))
                :unparseable-files (vec (for [f facts :when (= :unparseable-file (:cat f))]
                                          (select-keys f [:def :message])))
                :tenants (:tenants db)
                :java-serialized (:java-serialized db)
                :cmmn (:cmmn db)
                :batches (:batches db)
                :id-formats (:id-formats db)
                :engines (:engines db)}]
    (assoc report :blockers (blockers {:db db :unsupported unsupported :camunda8 (:camunda8 report)}))))

(defn registry-skeleton
  "DESIGN 5.5 shape with every delegate and bean method found, all unbound."
  [{:keys [delegates beans]}]
  {:delegates (into (sorted-map) (map (fn [d] [(:name d) {:fn nil}])) delegates)
   :beans (into (sorted-map)
                (for [[b ms] (group-by :bean beans)]
                  [b (into (sorted-map) (map (fn [m] [(:method m) nil])) ms)]))})

;;; entry points

(defn- redact
  [url]
  (some-> url (str/replace #"(?i)(password=)[^&;]*" "$1***")))

(defn- clean
  [s]
  (str/replace s #"[–—]" "-"))

(defn- write-all
  [out report]
  (let [dir (io/file out)
        edn (fn [x] (clean (with-out-str (binding [*print-namespace-maps* false] (pp/pprint x)))))]
    (.mkdirs dir)
    (spit (io/file dir "preflight.edn") (edn report))
    (spit (io/file dir "preflight.md") (clean (report/markdown report)))
    (spit (io/file dir "handlers.skeleton.edn")
          (str ";; Skeleton handler registry (DESIGN 5.5): bind each nil to a function var.\n"
               (edn (registry-skeleton report))))))

(defn preflight
  "opts: :dir, :jdbc-url (with :user :password :schema :prefix), :out.
   Returns the report map; writes preflight.edn, preflight.md and
   handlers.skeleton.edn under :out when given."
  [{:keys [dir jdbc-url out] :as opts}]
  (when-not (or dir jdbc-url)
    (throw (ex-info "give :dir or :jdbc-url" {:type ::no-source})))
  (let [conn (when jdbc-url (db/connect opts))]
    (try
      (let [{dbs :sources dbinfo :db} (when conn (db/scan conn opts))
            sources (concat (when dir (dir-sources dir)) dbs)
            results (mapv analyze-source sources)
            report (build-report results dbinfo
                                 (cond-> {} dir (assoc :dir (str dir))
                                         jdbc-url (assoc :jdbc-url (redact jdbc-url))))]
        (when out (write-all out report))
        report)
      (finally (some-> conn .close)))))

(def ^:private flags
  {"--dir" :dir "--out" :out "--jdbc-url" :jdbc-url "--user" :user "--password" :password
   "--schema" :schema "--prefix" :prefix})

(defn- parse-args
  [args]
  (loop [[a v & more :as as] args opts {}]
    (cond (empty? as) opts
          (and (flags a) v) (recur more (assoc opts (flags a) v))
          :else (throw (ex-info (str "bad argument: " a) {:type ::usage})))))

(defn -main
  [& args]
  (try
    (let [opts (-> (parse-args args)
                   (update :password #(or % (System/getenv "WF_PREFLIGHT_PASSWORD"))))
          opts (update opts :out #(or % "preflight-report"))
          r (preflight opts)]
      (println (str "preflight: " (get-in r [:summary :definitions]) " definitions, "
                    (count (:blockers r)) " blocker(s); wrote " (:out opts) "/"))
      (doseq [b (:blockers r)] (println " -" b)))
    (catch clojure.lang.ExceptionInfo e
      (binding [*out* *err*]
        (println (ex-message e))
        (println "usage: --dir path | --jdbc-url url [--user u] [--password p] [--schema s] [--prefix p] [--out dir]"))
      (System/exit 2))))
