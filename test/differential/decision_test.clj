;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.decision-test
  "DMN against Camunda 7.24: decision results from Camunda's evaluate endpoint against
   wf.dmn.eval, and business rule tasks run on both sides. With CAMUNDA_DIST the invoice
   example's decisions are read from the distribution. A CAMUNDA_URL server needs
   camunda.bpm.default-serialization-format=application/json and no job executor."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [differential.call-activity-test :as ca]
            [differential.harness :as h]
            [wf.dmn.eval :as dmn-eval]
            [wf.dmn.parse :as dmn])
  (:import (java.util.zip ZipFile)))

;;; models

(defn- esc
  [s]
  (str/escape (str s) {\& "&amp;" \< "&lt;" \> "&gt;" \" "&quot;"}))

(defn- definitions
  [& decisions]
  (str "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/dmn\" id=\"defs\" name=\"d\" namespace=\"n\">"
       (str/join decisions) "</definitions>"))

(defn- decision
  [{:keys [key requires tag variable]} body]
  (str "<decision id=\"" (or key "k") "\" name=\"D\" camunda:historyTimeToLive=\"5\""
       (when tag (str " camunda:versionTag=\"" tag "\"")) ">"
       variable
       (str/join (for [r requires]
                   (str "<informationRequirement><requiredDecision href=\"#" r "\"/></informationRequirement>")))
       body "</decision>"))

(defn- text
  [tag s & [attrs]]
  (str "<" tag (or attrs "") "><text>" (esc s) "</text></" tag ">"))

(defn- table
  "rules: [[input-entries output-entries]]"
  [{:keys [key hit agg inputs outputs in-type out-type lang input-variable]
    :or {key "k" inputs ["x"] outputs ["o"]}
    :as opts}
   rules]
  (let [id (fn [& parts] (str " id=\"" key "-" (str/join parts) "\""))
        l (when lang (str " expressionLanguage=\"" lang "\""))]
    (decision
     opts
     (str "<decisionTable hitPolicy=\"" (or hit "UNIQUE") "\"" (when agg (str " aggregation=\"" agg "\"")) ">"
          (str/join (for [[n i] (map-indexed vector inputs)]
                      (str "<input" (id "i" n) (when input-variable (str " camunda:inputVariable=\"" input-variable "\"")) ">"
                           (text "inputExpression" i (str (when in-type (str " typeRef=\"" in-type "\"")) l))
                           "</input>")))
          (str/join (for [[n o] (map-indexed vector outputs)]
                      (str "<output" (id "o" n) " name=\"" o "\"" (when out-type (str " typeRef=\"" out-type "\"")) "/>")))
          (str/join (for [[n [ins outs]] (map-indexed vector rules)]
                      (str "<rule" (id "r" n) ">" (str/join (map #(text "inputEntry" % l) ins))
                           (str/join (map #(text "outputEntry" % l) outs)) "</rule>")))
          "</decisionTable>"))))

(defn- literal
  [{:keys [type name lang] :or {name "res"} :as opts} expr]
  (decision (assoc opts :variable (str "<variable name=\"" name "\"" (when type (str " typeRef=\"" type "\"")) "/>"))
            (text "literalExpression" expr (when lang (str " expressionLanguage=\"" lang "\"")))))

(def ^:private overlapping [[[">0"] ["1"]] [[">1"] ["1"]] [[">2"] ["2"]]])

(defn- always
  [& outputs]
  (vec (for [o outputs] [[""] (if (vector? o) o [o])])))

(def ^:private xs (mapv #(hash-map "x" %) [0 1 2 3]))

;;; cases: [id dmn key variable-maps]

(def cases
  (concat
   (for [hit ["UNIQUE" "ANY" "FIRST" "RULE ORDER" "COLLECT"]]
     [(str "hit " hit) (definitions (table {:hit hit} overlapping)) "k" xs])
   (for [agg ["SUM" "MIN" "MAX" "COUNT"]
         [nm rules opts] [["over" overlapping {}]
                          ["mixed" (always "1" "1.0" "2.5") {}]
                          ["strings" (always "\"1\"" "2") {}]
                          ["text" (always "\"a\"" "\"a\"") {}]
                          ["null" (always "null" "3") {}]
                          ["empty" (always "" "3") {}]
                          ["none" [[["false"] ["1"]]] {}]
                          ["all-empty" (always "") {}]
                          ["big" (always "3000000000" "2") {}]
                          ["integer" (always "1" "1") {:out-type "integer"}]
                          ["long" (always "1" "1") {:out-type "long"}]
                          ["double" (always "1" "1") {:out-type "double"}]
                          ["two outputs" (always ["1" "2"]) {:outputs ["a" "b"]}]]
         ;; Camunda's REST API cannot write a count of nothing
         :when (not (and (= "COUNT" agg) (#{"none" "all-empty"} nm)))]
     [(str agg " " nm) (definitions (table (assoc opts :hit "COLLECT" :agg agg) rules)) "k"
      (if (= "over" nm) (cond-> xs (= "COUNT" agg) (subvec 1)) [{"x" 1}])])
   [["any equal" (definitions (table {:hit "ANY" :outputs ["a" "b"]} (always ["1" "2"] ["1" "2"]))) "k" [{"x" 1}]]
    ["any 1 and 1.0" (definitions (table {:hit "ANY"} (always "1" "1.0"))) "k" [{"x" 1}]]
    ["any empty and null" (definitions (table {:hit "ANY"} (always "" "null"))) "k" [{"x" 1}]]
    ["empty outputs" (definitions (table {:outputs ["a" "b"]} (always ["" "2"]))) "k" [{"x" 1}]]
    ["no rules" (definitions (table {} [])) "k" [{"x" 1}]]
    ["no inputs" (definitions (table {:inputs []} [[[] ["1"]]])) "k" [{}]]
    ["missing variable" (definitions (table {} [[["< 5"] ["1"]]])) "k" [{} {"x" nil} {"x" "a"} {"x" 1}]]
    ["null test" (definitions (table {} [[["null"] ["1"]]])) "k" [{} {"x" 1}]]
    ["output failures" (definitions (table {:outputs ["a" "b" "c"]} (always ["y" "1 / 0" "x + \"a\""]))) "k" [{"x" 1}]]
    ["unary tests" (definitions (table {:hit "COLLECT"}
                                       (vec (for [[n t] (map-indexed vector ["1,2,3" "not(1,2)" "[1..3)" "]1..3]" "> y"
                                                                             "y" "cellInput > 1" "? > 1" "-" "\"a\""])]
                                              [[t] [(str n)]]))))
     "k" [{"x" 1 "y" 1} {"x" 3 "y" 2} {"x" "a"}]]
    ["input variable" (definitions (table {:input-variable "v" :outputs ["a" "b"]} [[["v > 1"] ["x" "v"]]])) "k" [{"x" 5}]]
    ["cellInput in output" (definitions (table {} [[[""] ["cellInput"]]])) "k" [{"x" 5}]]
    ["juel table" (definitions (table {:lang "juel" :inputs ["${x}"]}
                                      [[["cellInput > 1"] ["${x*2}"]] [["${cellInput == 1}"] ["${1.5}"]]]))
     "k" (conj xs {"x" nil})]
    ["juel unresolved" (definitions (table {:lang "juel"} [[["true"] ["text"]]])) "k" [{"x" 1}]]]
   (for [[type values] {"string" [1 1.5 "a" true nil]
                        "boolean" [true "TRUE" "yes" 1 nil]
                        "integer" [1 1.5 "1" " 1" "a" true 3000000000 5.0 nil]
                        "long" [1 1.5 "1" "a" 3000000000 nil]
                        "double" [1 1.5 "1" "a" true nil]
                        "date" ["2024-01-02T03:04:05" "2024-01-02" 1 nil #inst "2024-01-02T03:04:05"]
                        "number" [1 "1"]}
         :let [test (case type
                      "string" "\"1\",\"1.5\",\"a\",\"true\""
                      "boolean" "true"
                      "date" "date and time(\"2024-01-02T03:04:05\")"
                      "1,1.5,5,3000000000")]]
     [(str "input " type) (definitions (table {:in-type type} [[[test] ["\"hit\""]]])) "k" (mapv #(hash-map "x" %) values)])
   (for [type ["String" "boolean" "INTEGER" "long" "double" "date" "number"]
         [i e] (map-indexed vector ["1" "1.5" "\"1\"" "\"abc\"" "true" "\"true\"" "null" "3000000000" "4/2" "1/3"
                                    "date and time(\"2024-01-02T03:04:05\")" "\"2024-01-02T03:04:05\""
                                    "date(\"2024-01-02\")"])
         ;; untyped temporal values are Java objects in Camunda
         :when (not (and (= "number" type) (#{10 12} i)))]
     [(str "output " type " " e) (definitions (table {:out-type type} (always e))) "k" [{"x" 1}]])
   (for [type [nil "integer" "string" "boolean"]
         e ["x + 1" "null" "[1,2]" "{a: 1.5, b: [null]}" "y" "if x > 0 then \"a\" else \"b\""]]
     [(str "literal " type " " e) (definitions (literal {:type type} e)) "k" [{"x" 1}]])
   (let [req (fn [child] (definitions child (literal {:requires ["c"]} "[a, b]")))]
     (for [[nm child] [["single" (table {:key "c" :inputs [] :outputs ["a"]} [[[] ["1"]]])]
                       ["two outputs" (table {:key "c" :inputs [] :outputs ["a" "b"]} [[[] ["1" "2"]]])]
                       ["no match" (table {:key "c" :inputs [] :outputs ["a"]} [])]
                       ["collect one" (table {:key "c" :hit "COLLECT" :inputs [] :outputs ["a"]} [[[] ["1"]]])]
                       ["collect two" (table {:key "c" :hit "COLLECT" :inputs [] :outputs ["a" "b"]}
                                             [[[] ["1" "3"]] [[] ["2" "4"]]])]
                       ["rule order" (table {:key "c" :hit "RULE ORDER" :inputs [] :outputs ["a"]} [[[] ["1"]]])]
                       ["sum" (table {:key "c" :hit "COLLECT" :agg "SUM" :inputs [] :outputs ["a"]} [[[] ["1"]] [[] ["2"]]])]
                       ["literal" (literal {:key "c" :name "a"} "7")]
                       ["failing" (literal {:key "c" :name "a" :type "boolean"} "7")]]]
       [(str "requires " nm) (req child) "k" [{"a" 100 "b" 100}]]))
   [["graph" (definitions (literal {:key "base" :name "base"} "x")
               (literal {:key "l" :name "l" :requires ["base"]} "base + 1")
               (literal {:key "m" :name "m" :requires ["base"]} "base + 2")
               (literal {:requires ["l" "m"]} "[l, m, base, x]"))
     "k" [{"x" 1}]]
    ["graph order" (definitions (literal {:key "p" :name "v"} "v") (literal {:key "q" :name "v"} "2")
                     (literal {:requires ["q" "p"]} "v"))
     "k" [{"v" 1}]]
    ["undeclared requirement" (definitions (literal {:key "base" :name "base"} "x") (literal {} "base")) "k" [{"x" 1}]]]))

(def ^:private date-inputs
  [#inst "2024-01-02T03:04:05" #inst "2025-06-01" #inst "2024-01-02T05:04:05+02:00"
   #inst "2024-01-01" "2024-01-02T03:04:05"])

(def date-cases
  "Date variables as table inputs and in expressions."
  (concat
   (for [type [nil "date"]
         t ["date and time(\"2024-01-02T03:04:05\")"
            "< date and time(\"2024-03-01T00:00:00\")"
            "[date and time(\"2024-01-01T00:00:00\")..date and time(\"2024-01-02T03:04:05\"))"
            "date and time(\"2024-01-02T03:04:05Z\")"
            "> date and time(\"2024-01-01T00:00:00Z\")"
            "date(\"2024-01-02\")"
            "< date(\"2024-03-01\")"
            "date and time(date(\"2024-01-02\"), time(\"03:04:05\"))"
            "y" "< y" "cellInput.year = 2024" "date(cellInput) = date(\"2024-01-02\")"]]
     [(str "date input " type " " t)
      (definitions (table {:in-type type} [[[t] ["\"hit\""]]]))
      "k" (mapv #(hash-map "x" % "y" #inst "2024-03-01") date-inputs)])
   (for [e ["x.year" "x.hour" "x.weekday" "x.time" "x instance of date and time"
            "x = date and time(\"2024-01-02T03:04:05\")" "x = date(\"2024-01-02\")" "x = y" "x < y"
            "string(x)" "date and time(x)" "string(date(x))" "string(time(x))"]]
     [(str "date literal " e) (definitions (literal {} e))
      "k" [{"x" #inst "2024-01-02T03:04:05" "y" #inst "2024-03-01"}]])))

(defn- invoice-case
  "The distribution's invoice decisions, or nil without CAMUNDA_DIST."
  []
  (when-let [dist (System/getenv "CAMUNDA_DIST")]
    (when-let [jar (first (filter #(str/includes? (.getName ^java.io.File %) "invoice")
                                  (.listFiles (io/file dist "internal" "example"))))]
      (with-open [z (ZipFile. ^java.io.File jar)]
        (when-let [e (.getEntry z "invoiceBusinessDecisions.dmn")]
          ["invoice example" (slurp (.getInputStream z e)) "invoice-assign-approver"
           (vec (for [a [100 250 1000 1001] c ["Misc" "Travel Expenses" "Software License Costs" "Other"]]
                  {"amount" a "invoiceCategory" c}))])))))

;;; REST

(def ^:dynamic *url* nil)

(defn- send!
  [method path & [body]]
  (h/send-step (str *url* "/engine-rest") (cond-> {:method method :path path} body (assoc :body body)) {}))

(defn- deploy!
  "resources: [[name content]]; the response."
  [resources]
  (let [files (for [[n content] resources
                    :let [f (java.io.File/createTempFile "dmn" n)]]
                (do (.deleteOnExit f) (spit f content) [n n (str f)]))]
    (h/send-step (str *url* "/engine-rest")
                 {:method :post :path "/deployment/create"
                  :multipart {:fields {:deployment-name "dmn"} :files (vec files)}}
                 {})))

(defn- undeploy!
  [ids]
  (run! #(send! :delete (str "/deployment/" % "?cascade=true")) (reverse ids)))

(defn- typed
  [x]
  (cond
    (string? x) {:value x :type "String"}
    (boolean? x) {:value x :type "Boolean"}
    (int? x) {:value x :type (if (<= Integer/MIN_VALUE x Integer/MAX_VALUE) "Integer" "Long")}
    (float? x) {:value x :type "Double"}
    (inst? x) {:value (str (str/replace (str (.toInstant ^java.util.Date x)) "Z" "") ".000+0000") :type "Date"}
    :else {:value nil :type "Null"}))

(defn- variables
  [m]
  (update-vals m typed))

;;; decision results

(defn- number
  [x]
  (if (number? x) (double x) x))

(defn- plain
  [x]
  (cond
    (map? x) (into {} (map (fn [[k v]] [(str k) (plain v)])) x)
    (sequential? x) (mapv plain x)
    (inst? x) (str/replace (str x) "Z" "")
    :else (number x)))

(defn- camunda-results
  [url xml key inputs]
  (binding [*url* url]
    (let [d (deploy! [["a.dmn" xml]])]
      (assert (= 200 (:status d)) (str (pr-str d) " " xml))
      (try (vec (for [in inputs]
                  (let [r (send! :post (str "/decision-definition/key/" key "/evaluate") {:variables (variables in)})]
                    (if (= 200 (:status r))
                      (mapv (fn [row] (into {} (map (fn [[k v]] [k [(get v "type") (plain (get v "value"))]])) row))
                            (:body r))
                      :error))))
           (finally (undeploy! [(get-in d [:body "id"])]))))))

(defn- target-results
  "The same shape; a type is left out where Camunda reports none."
  [xml key inputs expected]
  (let [model (dmn/parse (.getBytes ^String xml "UTF-8"))
        inputs* (map (fn [m] (update-vals m #(if (inst? %) (.toInstant ^java.util.Date %) %))) inputs)]
    (assert (empty? (concat (:errors model) (:unsupported model))) (pr-str (:errors model)))
    (vec (map (fn [in exp]
                (try (vec (map-indexed
                           (fn [i row]
                             (into {} (map (fn [[k {:keys [type value]}]]
                                             (let [t (first (get-in exp [i k]))
                                                   v (if (instance? java.time.Instant value)
                                                       (str/replace (str value) "Z" (if t ".000+0000" ""))
                                                       (plain value))]
                                               [k [(when t (str/capitalize (name type))) v]])))
                                   row))
                           (:result (dmn-eval/evaluate model key in))))
                     (catch clojure.lang.ExceptionInfo _ :error)))
              inputs* (concat expected (repeat nil))))))

(defn- with-camunda
  [f]
  (let [camunda (h/start-camunda (assoc (h/config) :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"
                                                         "CAMUNDA_BPM_DEFAULTSERIALIZATIONFORMAT" "application/json"}))]
    (try (f (:url camunda))
         (finally ((:stop camunda))))))

(deftest ^:differential decisions-match-camunda
  (with-camunda
    (fn [url]
      (doseq [[id xml key inputs] (concat cases (some-> (invoice-case) vector))]
        (testing id
          (let [expected (camunda-results url xml key inputs)]
            (is (= expected (target-results xml key inputs expected)))))))))

(deftest ^:differential date-inputs-match-camunda
  ;; its own server: history of an untyped date input is a Java object, which needs the default
  ;; serialization format
  (let [camunda (h/start-camunda (assoc (h/config) :camunda-url nil
                                        :env {"CAMUNDA_BPM_JOBEXECUTION_ENABLED" "false"}))]
    (try (doseq [[id xml key inputs] date-cases]
           (testing id
             (let [expected (camunda-results (:url camunda) xml key inputs)]
               (is (= expected (target-results xml key inputs expected))))))
         (finally ((:stop camunda))))))

;;; business rule tasks

(defn- process
  [attrs io]
  (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
       " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"d\" targetNamespace=\"n\">"
       "<process id=\"dmnRule\" isExecutable=\"true\" camunda:historyTimeToLive=\"5\">"
       "<startEvent id=\"s\"/><sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"rule\"/>"
       "<businessRuleTask id=\"rule\" " attrs ">"
       (when io (str "<extensionElements><camunda:inputOutput>" io "</camunda:inputOutput></extensionElements>"))
       "</businessRuleTask><sequenceFlow id=\"f2\" sourceRef=\"rule\" targetRef=\"wait\"/>"
       "<receiveTask id=\"wait\"/></process></definitions>"))

(defn- ref-attrs
  [& {:as m}]
  (str/join " " (for [[k v] (merge {:decisionRef "k"} m) :when v]
                  (str "camunda:" (name k) "=\"" (esc v) "\""))))

(defn- out-param
  [n expr]
  (str "<camunda:outputParameter name=\"" n "\">" (esc expr) "</camunda:outputParameter>"))

(def ^:private shapes
  {"none" (table {} [])
   "one" (table {:hit "COLLECT"} (always "1"))
   "two" (table {:hit "COLLECT"} (always "1" "2"))
   "one row" (table {:outputs ["a" "b"]} (always ["1" "\"a\""]))
   "two rows" (table {:hit "COLLECT" :outputs ["a" "b"]} (always ["1" "\"a\""] ["2" ""]))
   "empty row" (table {} (always ""))
   "no sum" (table {:hit "COLLECT" :agg "SUM"} [[["false"] ["1"]]])})

(def rules
  "[id deployments-before-the-process process-resources variables]"
  (let [run (fn [id dmn attrs & [io vars]]
              [id [[["a.dmn" (definitions dmn)]]] [["p.bpmn" (process attrs io)]] (or vars {"x" 1})])]
    (concat
     (for [mapper [nil "singleEntry" "singleResult" "collectEntries" "resultList"]
           [shape dmn] (sort-by key shapes)]
       (run (str mapper " " shape) dmn (ref-attrs :resultVariable "r" :mapDecisionResult mapper)))
     (for [e ["1" "1.5" "\"a\"" "true" "null" "3000000000" "[1, \"a\"]" "{a: 1}"]]
       (run (str "type " e) (literal {} e) (ref-attrs :resultVariable "r" :mapDecisionResult "singleEntry")))
     (for [t ["integer" "long" "double" "string" "boolean" "date"]
           :let [e ({"boolean" "true" "date" "\"2024-01-02T03:04:05\""} t "1")]]
       (run (str "typed " t) (literal {:type t} e) (ref-attrs :resultVariable "r" :mapDecisionResult "singleEntry")))
     (let [one (table {} (always "1"))]
       [(run "no result variable" one (ref-attrs :mapDecisionResult "singleEntry"))
        (run "unknown mapper" one (ref-attrs :resultVariable "r" :mapDecisionResult "nope"))
        (run "reserved result variable" one (ref-attrs :resultVariable "decisionResult"))
        (run "no version" one (ref-attrs :decisionRefBinding "version"))
        (run "no version tag" one (ref-attrs :decisionRefBinding "versionTag"))
        (run "output parameters" one (ref-attrs)
             (str/join (map-indexed #(out-param (str "o" %1) %2)
                                    ["${decisionResult.getSingleEntry()}"
                                     "${decisionResult.getSingleResult().getEntry(\"o\")}"
                                     "${decisionResult.getSingleResult().o}"
                                     "${decisionResult.getResultList()}"
                                     "${decisionResult.collectEntries(\"o\")}"
                                     "${decisionResult.getFirstResult().getFirstEntry()}"
                                     "${decisionResult.size()}"
                                     "${decisionResult[0][\"o\"]}"
                                     "${decisionResult.get(0).o}"])))
        (run "mapped and output" one (ref-attrs :resultVariable "r" :mapDecisionResult "singleEntry")
             (out-param "o1" "${r + 1}"))
        (run "input parameter" (table {} (always "y")) (ref-attrs :resultVariable "r" :mapDecisionResult "singleEntry")
             "<camunda:inputParameter name=\"y\">local</camunda:inputParameter>")
        (run "local result variable" one (ref-attrs :resultVariable "r")
             "<camunda:inputParameter name=\"r\">local</camunda:inputParameter>")
        (run "expression reference" one
             (ref-attrs :decisionRef "${key}" :decisionRefBinding "version" :decisionRefVersion "${v}"
                        :resultVariable "r")
             nil {"key" "k" "v" 1 "x" 1})
        (run "date input" (table {:in-type "date"} [[["< date and time(\"2024-03-01T00:00:00\")"] ["\"hit\""]]])
             (ref-attrs :resultVariable "r" :mapDecisionResult "singleEntry") nil {"x" #inst "2024-01-02T03:04:05"})
        (run "hit policy violation" (table {} (always "1" "2")) (ref-attrs :resultVariable "r"))
        (run "bad transform" (table {:in-type "integer"} (always "1")) (ref-attrs :resultVariable "r") nil {"x" "a"})
        (run "bad juel" (literal {:lang "juel"} "${nothing}") (ref-attrs :resultVariable "r"))
        (run "unknown decision" one (ref-attrs :decisionRef "nothing"))]))))

(defn- version
  [n tag]
  [["a.dmn" (definitions (literal {:tag tag} (str n)))]])

(def bindings
  (vec (for [[id attrs] [["latest" {}]
                         ["version 1" {:decisionRefBinding "version" :decisionRefVersion "1"}]
                         ["version 9" {:decisionRefBinding "version" :decisionRefVersion "9"}]
                         ["tag one" {:decisionRefBinding "versionTag" :decisionRefVersionTag "one"}]
                         ["tag nine" {:decisionRefBinding "versionTag" :decisionRefVersionTag "nine"}]
                         ["tag twice" {:decisionRefBinding "versionTag" :decisionRefVersionTag "two"}]
                         ["deployment without it" {:decisionRefBinding "deployment"}]]]
         [id [(version 1 "one") (version 2 "two") (version 3 "two")]
          [["p.bpmn" (process (apply ref-attrs :resultVariable "r" :mapDecisionResult "singleEntry"
                                     (mapcat identity attrs))
                              nil)]]
          {}])))

(def ^:private same-deployment
  ["deployment" [(version 1 nil)]
   [["p.bpmn" (process (ref-attrs :decisionRefBinding "deployment" :resultVariable "r"
                                  :mapDecisionResult "singleEntry")
                       nil)]
    (first (version 2 nil))]
   {}])

(defn- value
  [v]
  [(get v "name")
   (get {"Object" "Json"} (get v "type") (get v "type"))
   (let [x (get v "value")]
     (cond-> x (#{"Object" "Json"} (get v "type")) json/read-json))])

(defn- rekey
  "Gives a rule's decision its own key, so that versions start at 1 on both sides."
  [[id before resources vars] k]
  (let [swap (fn [files]
               (mapv (fn [[n content]]
                       [n (-> content
                              (str/replace "<decision id=\"k\"" (str "<decision id=\"" k "\""))
                              (str/replace "camunda:decisionRef=\"k\"" (str "camunda:decisionRef=\"" k "\"")))])
                     files))]
    [id (mapv swap before) (swap resources) (cond-> vars (vars "key") (assoc "key" k))]))

(defn- long-as-integer
  "Outside the mapped result a whole number that fits is an integer here (DESIGN 5.4)."
  [vars]
  (if (keyword? vars)
    vars
    (vec (for [[n t x] vars] [n (if (and (= "Long" t) (not= "r" n)) "Integer" t) x]))))

(defn- outcome
  ":rejected at deployment, :failed (Camunda rolls back, the target raises an incident) or the
   variables the task wrote."
  [url [_ before resources vars]]
  (binding [*url* url]
    (let [deps (vec (for [r before
                          :let [d (deploy! r)]]
                      (do (assert (= 200 (:status d)) (pr-str d)) (get-in d [:body "id"]))))
          d (deploy! resources)
          deps (cond-> deps (= 200 (:status d)) (conj (get-in d [:body "id"])))]
      (try
        (if (not= 200 (:status d))
          :rejected
          (let [r (send! :post "/process-definition/key/dmnRule/start" {:variables (variables vars)})
                id (get (:body r) "id")]
            (if (or (not= 200 (:status r))
                    (seq (:body (send! :get (str "/incident?processInstanceId=" id)))))
              :failed
              (->> (:body (send! :get (str "/variable-instance?deserializeValues=false&processInstanceIdIn=" id)))
                   (remove #(contains? vars (get % "name")))
                   (map value)
                   (sort-by pr-str)
                   vec))))
        (finally (undeploy! deps))))))

(deftest ^:differential business-rule-tasks-match-camunda
  (with-camunda
    (fn [url]
      (let [target (@#'ca/start-target)]
        (try
          (doseq [[i [id :as rule]] (map-indexed vector (concat rules bindings [same-deployment]))
                  :let [rule (rekey rule (str "k" i))]]
            (testing id
              (is (= (long-as-integer (outcome url rule))
                     (long-as-integer (outcome (:url target) rule))))))
          (finally ((:stop target))))))))

;;; decision definition endpoints

(defn- decision-files
  []
  [["rest-g.dmn" (str/replace (definitions (literal {:key "rest-base" :name "base" :tag "one"} "x + 1")
                                (table {:key "rest-top" :inputs ["base"] :out-type "string"
                                        :requires ["rest-base"]}
                                       [[["> 1"] ["\"big\""]]]))
                              "id=\"defs\"" "id=\"rest-g\"")]
   ["rest-u.dmn" (definitions (table {:key "rest-u"} (always "1" "2")))]])

(def ^:private decision-requests
  (let [list-of (fn [path query] {:method :get :path (str path "?" query)})]
    (concat
     (for [q ["sortBy=key&sortOrder=asc" "sortBy=name&sortOrder=desc" "versionTag=one"
              "latestVersion=true&sortBy=id&sortOrder=asc" "resourceName=rest-g.dmn"
              "decisionRequirementsDefinitionKey=rest-g&sortBy=version&sortOrder=asc"
              "withoutDecisionRequirementsDefinition=true" "tenantIdIn=a" "maxResults=-1" "sortBy=key"
              "sortBy=nope&sortOrder=asc"]]
       (list-of "/decision-definition" (str "keyLike=rest%25&" q)))
     [(list-of "/decision-definition/count" "keyLike=rest%25")
      (list-of "/decision-requirements-definition" "keyLike=rest%25")
      (list-of "/decision-requirements-definition/count" "key=rest-g")]
     (for [path ["/decision-definition/key/rest-top" "/decision-requirements-definition/key/rest-g"]
           suffix ["" "/xml" "/diagram"]]
       {:method :get :path (str path suffix)})
     (for [path ["/decision-definition" "/decision-requirements-definition"]
           suffix ["/key/nope" "/key/nope/xml" "/nope" "/nope/xml" "/nope/diagram" "/key/rest-g/tenant-id/t"]]
       {:method :get :path (str path suffix)})
     (for [[k vars] [["rest-top" {"x" 1}] ["rest-top" {"x" 0}] ["rest-base" {"x" 1}] ["nope" {}]]]
       {:method :post :path (str "/decision-definition/key/" k "/evaluate") :body {:variables (variables vars)}})
     [{:method :post :path "/decision-definition/nope/evaluate" :body {:variables {}}}
      {:method :post :path "/decision-definition/key/rest-top/evaluate"
       :body {:variables {"x" {:value "q" :type "Integer"}}}}]
     (let [ttl "/decision-definition/key/rest-top/history-time-to-live"]
       (concat
        (for [v [9 "7" nil -1]]
          {:method :put :path ttl :body {:historyTimeToLive v}})
        [{:method :get :path "/decision-definition/key/rest-top"}
         {:method :put :path "/decision-definition/key/nope/history-time-to-live"
          :body {:historyTimeToLive 1}}])))))

(defn- normalize
  "Without the ids and times that differ between engines."
  [x]
  (cond
    (map? x) (into {} (for [[k v] x
                            :when (not= "deploymentId" k)]
                        [k (normalize v)]))
    (sequential? x) (mapv normalize x)
    (string? x) (str/replace x #"(:\d+):[0-9a-f-]{36}" "$1")
    :else x))

(defn- responses
  [url]
  (binding [*url* url]
    (let [d (deploy! (decision-files))]
      (assert (= 200 (:status d)) (pr-str d))
      (try (vec (for [{:keys [method path body]} decision-requests]
                  (let [r (send! method path body)]
                    [path (:status r) (normalize (:body r))])))
           (finally (undeploy! [(get-in d [:body "id"])]))))))

(deftest ^:differential decision-endpoints-match-camunda
  (with-camunda
    (fn [url]
      (let [target (@#'ca/start-target)]
        (try (doseq [[expected actual] (map vector (responses url) (responses (:url target)))]
               (is (= expected actual)))
             (finally ((:stop target))))))))

(deftest cases-parse
  (doseq [[id xml key] (concat cases date-cases)]
    (testing id
      (let [m (dmn/parse (.getBytes ^String xml "UTF-8"))]
        (is (= [] (:errors m)))
        (is (get (:decisions m) key))))))
