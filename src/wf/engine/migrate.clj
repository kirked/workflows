;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.engine.migrate
  "Migration plans as Camunda 7.24 builds and validates them: generation of equal-id instructions
   and the instruction validators with Camunda's messages. Pure over parsed models (wf.bpmn.parse
   output, multi-instance expanded). An instruction is {:source :target :update-event-trigger?}.
   Running the plan on an instance is wf.engine.decide's :run/migrate."
  (:require [clojure.string :as str]
            [wf.bpmn.multi-instance :as mi]))

(defn expand
  [model]
  (mi/expand model))

(defn- el
  [m id]
  (get-in m [:elements id]))

(defn- kind
  [e]
  (get-in e [:event :kind]))

(defn behavior
  "Camunda's activity behavior class (simple name) of an element; nil when it has none."
  [e]
  (case (:type e)
    :user-task "UserTaskActivityBehavior"
    (:service-task :send-task)
    (case (get-in e [:impl :kind])
      :external "ExternalTaskActivityBehavior"
      :expression "ServiceTaskExpressionActivityBehavior"
      :delegate-expression "ServiceTaskDelegateExpressionActivityBehavior"
      "ClassDelegateActivityBehavior")
    :business-rule-task (case (get-in e [:impl :kind])
                          :dmn "DmnBusinessRuleTaskActivityBehavior"
                          :external "ExternalTaskActivityBehavior"
                          :expression "ServiceTaskExpressionActivityBehavior"
                          :delegate-expression "ServiceTaskDelegateExpressionActivityBehavior"
                          "ClassDelegateActivityBehavior")
    :script-task "ScriptTaskActivityBehavior"
    :manual-task "ManualTaskActivityBehavior"
    :task "TaskActivityBehavior"
    :receive-task "ReceiveTaskActivityBehavior"
    :call-activity "CallActivityBehavior"
    (:sub-process :transaction :event-sub-process) "SubProcessActivityBehavior"
    :multi-instance-body (if (get-in e [:multi-instance :sequential?])
                           "SequentialMultiInstanceActivityBehavior"
                           "ParallelMultiInstanceActivityBehavior")
    :exclusive-gateway "ExclusiveGatewayActivityBehavior"
    :parallel-gateway "ParallelGatewayActivityBehavior"
    :inclusive-gateway "InclusiveGatewayActivityBehavior"
    :event-based-gateway "EventBasedGatewayActivityBehavior"
    :intermediate-catch-event (case (kind e)
                                :conditional "IntermediateConditionalEventBehavior"
                                :link "IntermediateCatchLinkEventActivityBehavior"
                                "IntermediateCatchEventActivityBehavior")
    :intermediate-throw-event (case (kind e)
                                :signal "ThrowSignalEventActivityBehavior"
                                :escalation "ThrowEscalationEventActivityBehavior"
                                :compensation "IntermediateThrowCompensationEventActivityBehavior"
                                :message "ClassDelegateActivityBehavior"
                                "IntermediateThrowNoneEventActivityBehavior")
    :end-event (case (kind e)
                 :error "ErrorEndEventActivityBehavior"
                 :terminate "TerminateEndEventActivityBehavior"
                 :signal "ThrowSignalEventActivityBehavior"
                 :escalation "ThrowEscalationEventActivityBehavior"
                 :cancel "CancelEndEventActivityBehavior"
                 :message "ClassDelegateActivityBehavior"
                 "NoneEndEventActivityBehavior")
    :start-event "NoneStartEventActivityBehavior"
    :boundary-event (if (= :conditional (kind e))
                      "BoundaryConditionalEventActivityBehavior"
                      "BoundaryEventActivityBehavior")
    nil))

(defn- event-type
  [e]
  (when (= :boundary-event (:type e))
    (case (kind e)
      :compensation "compensationBoundaryCatch"
      (str "boundary" (str/capitalize (name (or (kind e) :none)))))))

(def ^:private triggers #{:message :signal :timer :conditional})

(defn- event-triggered?
  "Has a persistent event trigger an update can replace."
  [m e]
  (case (:type e)
    (:boundary-event :intermediate-catch-event) (contains? triggers (kind e))
    :receive-task true
    :start-event (and (= :event-sub-process (:type (el m (:scope e)))) (contains? triggers (kind e)))
    false))

(defn- event-scope
  "The element whose mapping the event of e depends on, or :process; nil without an event trigger."
  [m e]
  (case (:type e)
    :boundary-event (el m (:attached-to e))
    (:intermediate-catch-event :receive-task) e
    :event-sub-process (or (el m (:scope e)) :process)
    :start-event (when (= :event-sub-process (:type (el m (:scope e)))) (el m (:scope e)))
    nil))

(defn- scope-text
  [m texts side x]
  (if (map? x) (:id x) (get texts side (:model/key m))))

(def ^:private supported-types
  #{:user-task :receive-task :call-activity :sub-process :transaction :event-sub-process
    :multi-instance-body :parallel-gateway :inclusive-gateway :event-based-gateway})

(defn supported?
  "Does Camunda generate an instruction for the element."
  [m e]
  (case (:type e)
    (:service-task :send-task) (= :external (get-in e [:impl :kind]))
    :intermediate-catch-event (contains? triggers (kind e))
    :boundary-event (contains? (conj triggers :compensation) (kind e))
    :start-event (event-triggered? m e)
    (contains? supported-types (:type e))))

(defn- compatible?
  [a b]
  (= (behavior a) (behavior b)))

(defn- chain
  "Flow scopes of e, nearest first, without the process."
  [m e]
  (loop [s (:scope e) acc []]
    (if-let [p (and s (not= s (:model/key m)) (el m s))]
      (recur (:scope p) (conj acc p))
      acc)))

(defn- ins-text
  [{:keys [source target update-event-trigger?]}]
  (str "MigrationInstructionImpl{sourceActivityId='" source "', targetActivityId='" target
       "', updateEventTrigger='" (boolean update-event-trigger?) "'}"))

(defn- validating-text
  [{:keys [source target]}]
  (str "ValidatingMigrationInstructionImpl{sourceActivity=Activity(" source
       "), targetActivity=Activity(" target ")}"))

(defn instruction-failures
  "Camunda's failure messages of one instruction within `plan` (all instructions)."
  [src tgt plan {:keys [source target update-event-trigger?]} texts]
  (let [s (el src source)
        t (el tgt target)
        by-source (group-by :source plan)
        live (group-by :source (filter #(and (el src (:source %)) (el tgt (:target %))) plan))
        mapped-to (fn [id] (some-> (get live id) first :target))]
    (if-not (and s t)
      (cond-> []
        (not s) (conj (str "Source activity '" source "' does not exist"))
        (not t) (conj (str "Target activity '" target "' does not exist")))
      (let [same-type (compatible? s t)
            es (event-scope src s)
            et (event-scope tgt t)]
        (vec
         (concat
          (when-not same-type
            [(str "Activities have incompatible types (" (behavior s) " is not compatible with "
                  (behavior t) ")")])
          (when (and same-type (event-type s) (not= (event-type s) (event-type t)))
            [(str "Events are not of the same type (" (event-type s) " != " (event-type t) ")")])
          (let [dups (get by-source source)]
            (when (next dups)
              [(str "There are multiple mappings for source activity id '" source "': "
                    (str/join ", " (map validating-text dups)))]))
          (when same-type
            (cond
              (and es (nil? et))
              [(str "The source activity's event scope (" (scope-text src texts :source es)
                    ") must be mapped but the target activity has no event scope")]
              (and es et
                   (not= (if (map? es) (mapped-to (:id es)) (:model/key tgt))
                         (if (map? et) (:id et) (:model/key tgt))))
              [(str "The source activity's event scope (" (scope-text src texts :source es)
                    ") must be mapped to the target activity's event scope ("
                    (scope-text tgt texts :target et) ")")]))
          (when (and same-type (= :conditional (kind s)) (not update-event-trigger?))
            ["Conditional event has to migrate with update event trigger."])
          (when (and update-event-trigger? (not (event-triggered? src s)))
            ["Cannot update event trigger because the activity does not define a persistent event trigger"])
          (when (and same-type (#{:parallel-gateway :inclusive-gateway} (:type s)))
            (concat
             (when (< (count (:in t)) (count (:in s)))
               ["The target gateway must have at least the same number of incoming sequence flows that the source gateway has"])
             (when (and (not= (:scope s) (:model/key src)) (not (mapped-to (:scope s))))
               [(str "The gateway's flow scope '" (:scope s) "' must be mapped")])))
          ;; a target below a multi-instance body is only reachable from the mapped body
          (when-let [b (some #(when (= :multi-instance-body (:type %)) %) (chain tgt t))]
            (when-not (some #(= (:id b) (:target %)) plan)
              [(str "Target activity '" target "' is a descendant of multi-instance body '" (:id b)
                    "' that is not mapped from the source process definition.")]))
          (when (and same-type (= :multi-instance-body (:type s)))
            (let [inner (some #(when (= (:inner s) (:source %)) %) plan)]
              (cond
                (nil? inner) ["Cannot remove the inner activity of a multi-instance body when the body is mapped"]
                (not= (:inner t) (:target inner))
                ["Must map the inner activity of a multi-instance body when the body is mapped"])))
          ;; the closest mapped ancestor must stay an ancestor
          (when-let [a (first (filter #(mapped-to (:id %)) (chain src s)))]
            (let [at (mapped-to (:id a))]
              (when-not (some #(= at (:id %)) (chain tgt t))
                [(str "The closest mapped ancestor '" (:id a) "' is mapped to scope '" at
                      "' which is not an ancestor of target scope '" target "'")])))))))))

(defn validate
  "[{:instruction ins :failures [msg]}] for every instruction of the plan, in order."
  [src tgt plan texts]
  (mapv (fn [ins] {:instruction ins :failures (instruction-failures src tgt plan ins texts)}) plan))

(defn invalid-message
  "Camunda's ENGINE-23001 text for the first failing instructions of a validated plan."
  [source-text target-text reports]
  (str "ENGINE-23001 Migration plan for process definition '" source-text "' to '" target-text
       "' is not valid:\n"
       (apply str (for [{:keys [instruction failures]} reports :when (seq failures)]
                    (str "\t Migration instruction " (ins-text instruction) " is not valid:\n"
                         (apply str (map #(str "\t\t" % "\n") failures)))))))

(defn- depth
  [m e]
  (count (chain m e)))

(defn generate
  "Equal-id instructions, as Camunda's mapEqualActivities: supported activities that exist in
   both models inside mapped scopes and that validate in the plan. update-triggers? is
   `updateEventTriggers`; conditional events always update."
  [src tgt update-triggers? texts]
  (let [parent-id (fn [e] (if (= :boundary-event (:type e)) (:attached-to e) (:scope e)))
        same-parent? (fn [e]
                       (let [root (fn [m p] (if (= p (:model/key m)) ::root p))]
                         (= (root src (parent-id e))
                            (root tgt (parent-id (el tgt (:id e)))))))
        candidates (->> (vals (:elements src))
                        (filter #(and (el tgt (:id %)) (supported? src %)
                                      (supported? tgt (el tgt (:id %)))
                                      (same-parent? %)))
                        (sort-by (juxt #(depth src %) :loc :id)))
        flag (fn [e] (boolean (and (event-triggered? src e)
                                   (or (= :conditional (kind e))
                                       (and update-triggers?
                                            (contains? #{:message :signal :timer} (kind e)))))))
        closure (fn [allowed]
                  (loop [plan [] done #{}]
                    (let [added (for [e candidates
                                      :when (and (allowed (:id e)) (not (done (:id e)))
                                                 (or (= (:model/key src) (parent-id e))
                                                     (done (parent-id e))))]
                                  (cond-> {:source (:id e) :target (:id e)}
                                    (flag e) (assoc :update-event-trigger? true)))]
                      (if (empty? added)
                        plan
                        (recur (into plan added) (into done (map :source) added))))))]
    (loop [allowed (into #{} (map :id) candidates)]
      (let [plan (closure allowed)
            bad (into #{} (comp (filter #(seq (instruction-failures src tgt plan % texts)))
                                (map :source))
                      plan)]
        (if (empty? bad) plan (recur (reduce disj allowed bad)))))))
