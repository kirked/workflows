;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.preflight.report
  "Markdown rendering of the preflight report."
  (:require [clojure.string :as str]))

(defn- cell
  [x]
  (-> (if (coll? x) (str/join ", " (map str x)) (str (when-not (nil? x) x)))
      (str/replace "|" "\\|")
      (str/replace #"\s*\n\s*" " ")))

(defn- defs-cell
  [ds]
  (let [n 8]
    (str (cell (take n ds)) (when (> (count ds) n) (str " (+" (- (count ds) n) " more)")))))

(defn- table
  [headers rows]
  (str "| " (str/join " | " headers) " |\n"
       "| " (str/join " | " (repeat (count headers) "---")) " |\n"
       (apply str (for [r rows] (str "| " (str/join " | " (map cell r)) " |\n")))
       "\n"))

(defn- section
  [title rows body]
  (str "## " title "\n\n" (if (seq rows) body "None found.\n\n")))

(defn- name-of
  [x]
  (if (keyword? x) (subs (str x) 1) (str x)))

(defn markdown
  [r]
  (let [s (:summary r)
        ranked (fn [xs] (sort-by #(- (or (:runs %) 0)) xs))]
    (str
     "# Camunda 7 import preflight\n\n"
     (str "Source: " (str/join "; " (for [[k v] (:source r)] (str (name k) " " v))) "\n\n")
     (table ["Definitions" "BPMN" "DMN" "Unreadable" "Open runs"]
            [[(:definitions s) (:bpmn s) (:dmn s) (:rejected s) (or (:open-runs s) "n/a (no database)")]])
     "## Blockers and warnings\n\n"
     (if (seq (:blockers r))
       (str (apply str (for [b (:blockers r)] (str "- " b "\n"))) "\n")
       "None.\n\n")
     (section "Unsupported elements" (:unsupported r)
              (table ["Kind" "Count" "Definitions" "Open runs"]
                     (for [u (:unsupported r)]
                       [(name-of (:kind u)) (:usages u) (defs-cell (:defs u)) (:runs u)])))
     (section "Scripts and non-JUEL expressions by language" (:scripts r)
              (table ["Language" "Count" "Definitions" "Open runs"]
                     (for [u (:scripts r)]
                       [(name-of (:language u)) (:usages u) (defs-cell (:defs u)) (:runs u)])))
     (section "Camunda 8 (zeebe) models" (:defs (:camunda8 r))
              (table ["Elements" "Definitions" "Open runs"]
                     [[(:elements (:camunda8 r)) (defs-cell (:defs (:camunda8 r))) (:runs (:camunda8 r))]]))
     (section "Form references" (:forms r)
              (table ["Kind" "Reference" "Uses" "Definitions" "Open runs"]
                     (for [u (:forms r)]
                       [(name-of (:kind u)) (:value u) (:usages u) (defs-cell (:defs u)) (:runs u)])))
     (section "Delegates" (:delegates r)
              (table ["Name" "Via" "Uses" "Definitions" "Open runs"]
                     (for [u (ranked (:delegates r))]
                       [(:name u) (map name (:via u)) (:usages u) (defs-cell (:defs u)) (:runs u)])))
     (section "Bean methods" (:beans r)
              (table ["Bean" "Method" "Argument counts" "Uses" "Definitions" "Open runs"]
                     (for [u (ranked (:beans r))]
                       [(:bean u) (:method u) (:arities u) (:usages u) (defs-cell (:defs u)) (:runs u)])))
     (section "Expression problems" (:expression-problems r)
              (table ["Definition" "Element" "Code" "Expression" "Problem" "Open runs"]
                     (for [u (:expression-problems r)]
                       [(:def u) (:element u) (name-of (:code u)) (:text u) (:message u) (:runs u)])))
     (section "Other validation findings" (:findings r)
              (table ["Code" "Count" "Definitions" "Open runs"]
                     (for [u (:findings r)]
                       [(name-of (:code u)) (:usages u) (defs-cell (:defs u)) (:runs u)])))
     (section "Unreadable files" (:unparseable-files r)
              (table ["Definition" "Reason"] (for [u (:unparseable-files r)] [(:def u) (:message u)])))
     (section "Tenants" (:tenants r)
              (table ["Tenant" "Definitions" "Decisions" "Deployments" "Open runs"]
                     (for [u (:tenants r)] [(:tenant u) (:definitions u) (:decisions u)
                                            (:deployments u) (:runs u)])))
     (section "Java-serialized variables" (:java-serialized r)
              (table ["Definition" "Variable" "Class" "Variables" "Runs"]
                     (for [u (:java-serialized r)]
                       [(:def u) (:name u) (:class u) (:count u) (:runs u)])))
     "## CMMN\n\n"
     (let [c (:cmmn r)]
       (if (or (seq (:definitions c)) (pos? (or (:open-executions c) 0)))
         (str (count (:definitions c)) " case definition(s), " (:open-executions c)
              " open case execution(s).\n\n"
              (table ["Key" "Version" "Tenant"] (for [d (:definitions c)] [(:key d) (:version d) (:tenant d)])))
         "None found.\n\n"))
     (section "Open batches" (:batches r)
              (table ["Type" "Batches" "Total jobs"]
                     (for [u (:batches r)] [(:type u) (:count u) (:total-jobs u)])))
     "## Id formats\n\n"
     (if-let [f (:id-formats r)]
       (table ["Ids" "Numeric" "UUID" "Other"]
              (for [[k v] f] [(name k) (get v :numeric 0) (get v :uuid 0) (get v :other 0)]))
       "No database.\n\n")
     (section "Engines" (:engines r)
              (table ["Schema" "Table prefix"] (for [e (:engines r)] [(:schema e) (:prefix e)])))
     (section "Definitions" (:definitions r)
              (table ["Definition" "Kind" "Status" "Tenant" "Open runs"]
                     (for [d (:definitions r)]
                       [(:label d) (name-of (:kind d)) (name-of (:status d)) (:tenant d) (:runs d)]))))))
