(ns wf.engine.decide
  "All BPMN semantics. Decisions are applied to a working copy of the state with `evolve`, so
  later decisions in one call see earlier ones. Control flow: tokens are processed from a
  depth-first work queue; waiting inclusive joins are re-checked when the queue drains.

  Inclusive join (Camunda reading, 7.24 InclusiveGatewayActivityBehavior): the join fires when
  EITHER the arrived tokens number at least the gateway's incoming flow count (checked first, no
  reachability test, so a late token that could still arrive does not hold it back and a later
  arrival fires it again), OR at least one token has arrived and no other token in the same scope
  that is not parked at a join can still reach the gateway along sequence flows (structural
  reachability, conditions ignored; this covers fewer activations than incoming flows). Loops
  count. A token inside a subprocess is represented by the subprocess token in the parent scope.
  Re-evaluation also happens after any token leaves, not only on arrival (see settle!).

  Variables. The shell always passes every variable of the run in ctx (D5.3 step 2), so decide
  never asks for more; only bean results use :invoke. ctx keys:
    :scoped-vars {scope-id {name {:value typed-value :seq n}}} (:seq = seq of its :variable/set)
    :next-seq    seq the first returned event will get; lets decide fill :replaces and
                 :set-seq for variables it wrote earlier in the same call
    :vars        legacy flat plain map, used as root-scope variables only if :scoped-vars is absent
  Reads see the nearest scope outward. A write (completion variables, result variable, output
  mappings, :variables/set) updates the nearest enclosing scope that has the name, else the root.
  Input mappings write locals in the step's own scope (created by the first :variable/set); a
  local set on a step without its own scope goes to the nearest enclosing scope (D8.2). Output
  mappings are evaluated in the step's scope and written to its parent. When a step with a
  scope completes or is cancelled, its variables are removed (:variable/removed).

  Event waits. Catch events, receive tasks, event-based gateways and boundary events open
  :subscription/opened (message or signal name and :correlation-key, evaluated on arrival;
  conditional) or :job/created kind :timer (due computed by wf.engine.timer from the ctx clock).
  There are no separate closing events: a subscription or job closes with the :step/completed or
  :step/cancelled of its step-id, a consumed job also with :job/completed. So each boundary event
  and each catch event of an event-based gateway is a token of its own:
  - boundary event: token at the boundary element in the scope of the attached step (which is
    thereby a scope). Armed when the attached step is entered, cancelled (:canceled) when it ends.
    Interrupting: on firing it leaves into the attached step's parent scope, then the attached
    step and everything inside it are cancelled (:interrupted). Non-interrupting: a new token is
    spawned and the boundary token stays; message, signal and conditional keep their
    subscription, a cycle timer re-arms from the remainder in the job's :repeat, other timers
    retire the boundary token. Interrupting cycle timers fire once.
  - event-based gateway: one token per following catch event in the gateway's own scope; the
    first to fire cancels the others (:interrupted) and the gateway token.
  Conditions are evaluated on arrival at an intermediate catch or gateway branch, and by
  :conditions/evaluate (every waiting conditional, each firing again while true; the variable
  filters of the definition are ignored). :message/correlate wakes the first waiting token
  (sorted by id) with that name and, when the command has a key, an equal key; :signal/deliver
  wakes all. A message or timer command that finds nothing fails; a signal is a no-op.
  Signal and message throw events (intermediate and end) are no-ops here: delivery to other runs
  is the shell's job and in-run delivery is not needed yet. Compensation boundaries are not armed.

  Errors (phase 2 item 6). Error and escalation boundaries are armed as tokens like the others but
  open no subscription or job. :step/bpmn-error on a task token (external task, handler) and error
  end events throw a BPMN error with a code. Propagation: the thrower's own boundaries first (error
  end event: none), then the boundaries of each enclosing subprocess outward. At one step a
  boundary with a matching code wins over a catch-all one (blank code); a thrown blank code only
  matches catch-alls. A catch cancels the holder and all inside it (reason :error), stores the
  thrown code and message in errorCodeVariable/errorMessageVariable (written from the holder's
  scope outward) and follows the boundary's flows in the holder's parent scope.
  Uncaught (Camunda 7 BpmnExceptionHandler, execution.end(true)): the thrower's path just ends as
  at a none end event, no incident, no run failure. UNCERTAIN, see differential testing.
  Escalation: intermediate throw and end events with an escalation definition propagate the same
  way from their scope; an interrupting boundary cancels as for errors, a non-interrupting one
  spawns a token and stays armed and the thrower continues. Uncaught escalations are ignored.
  :step/fail records :job/failed (retries from the command, default 0) when the step has a job and
  an :incident/raised when no retries are left; retry scheduling is phase 5.
  TODO phase 6: event subprocesses (error, escalation, message, timer, signal start); a run of a
  model that has any is rejected with :engine/unsupported at :run/start."
  (:require [clojure.string :as str]
            [wf.engine.evolve :as evo]
            [wf.engine.expr :as expr]
            [wf.engine.timer :as timer]
            [wf.schema.event :as ev])
  (:import (java.time Instant)))

;;; working env

(defn- st [env] (:state @(:v env)))
(defn- elem [env id] (get-in env [:model :elements id]))
(defn- token [env id] (get-in (st env) [:tokens id]))
(defn- new-id [env] ((get-in env [:ctx :new-id])))

(defn- emit! [env type data]
  (let [e (ev/decided type data)]
    (vswap! (:v env) (fn [m] (-> m (update :events conj e) (update :state evo/evolve e))))
    e))

(defn- run-id [env] (:run/id (st env)))

(defn- nearest-scope
  "The scope id itself, else the scope containing that step."
  [env id]
  (let [s (st env)]
    (cond (contains? (:scopes s) id) id
          (contains? (:tokens s) id) (get-in s [:tokens id :scope])
          :else (throw (ex-info "no such scope" {:type :engine/no-such-scope :id id})))))

(defn- chain
  "scope and its ancestors, nearest first."
  [env scope]
  (take-while some? (iterate #(get-in (st env) [:scopes % :parent]) scope)))

(defn- scope-plain [env scope]
  (update-vals (get-in @(:v env) [:vs scope]) #(expr/value->plain (:value %))))

(defn- visible [env scope]
  (into {} (mapcat #(scope-plain env %)) (reverse (chain env scope))))

(defn- eval-scope [env]
  (let [{:keys [es current]} @(:v env)]
    (or es (when (and current (token env current)) (nearest-scope env current)) (run-id env))))

(defn- ectx [env]
  (let [{:keys [current extra]} @(:v env)
        sc (eval-scope env)]
    (cond-> (assoc (:ctx env)
                   :vars (merge (visible env sc) extra)
                   :local-vars (merge (scope-plain env sc) extra))
      current (assoc :execution {:id (str current)}))))

(defn- eval-expr [env x] (expr/evaluate x (ectx env)))
(defn- eval-cond [env x] (expr/condition x (ectx env)))

(defn- with-es [env scope f]
  (vswap! (:v env) assoc :es scope)
  (try (f) (finally (vswap! (:v env) dissoc :es))))

;;; variable writes

(defn- cur-seq [env]
  (some-> (get-in env [:ctx :next-seq]) (+ (count (:events @(:v env))))))

(defn- put-local!
  "Set in exactly this scope."
  [env scope n typed]
  (let [old (get-in @(:v env) [:vs scope n])
        sq (cur-seq env)]
    (emit! env :variable/set (cond-> {:name n :scope scope :value typed}
                               (:seq old) (assoc :replaces (:seq old))))
    (vswap! (:v env) assoc-in [:vs scope n] {:value typed :seq sq})))

(defn- owner [env scope n]
  (some #(when (contains? (get-in @(:v env) [:vs %]) n) %) (chain env scope)))

(defn- put!
  "Propagating write: nearest enclosing scope that has the name, else the root."
  [env scope n typed]
  (put-local! env (or (owner env scope n) (run-id env)) n typed))

(defn- drop-var! [env scope n]
  (when-let [sq (:seq (get-in @(:v env) [:vs scope n]))]
    (emit! env :variable/removed {:name n :scope scope :set-seq sq}))
  (vswap! (:v env) update :vs (fn [vs] (let [vs (update vs scope dissoc n)]
                                          (cond-> vs (empty? (get vs scope)) (dissoc scope))))))

(defn- drop-scope-vars! [env scope]
  (doseq [n (sort (keys (get-in @(:v env) [:vs scope])))] (drop-var! env scope n)))

(defn- init-vars [state ctx]
  (or (:scoped-vars ctx)
      (when-let [m (:vars ctx)]
        {(:run/id state) (into {} (map (fn [[k x]] [(name k) {:value (expr/->value x) :seq nil}])) m)})
      {}))

;;; mappings

(defn- param-plain [env v]
  (case (first v)
    :el/list (mapv #(param-plain env %) (second v))
    :el/map (into {} (map (fn [[k x]] [k (param-plain env x)])) (second v))
    (eval-expr env v)))

(defn- eval-inputs
  "Typed [name value] pairs in order; each sees the ones before it. Nothing is emitted, so a
  failing expression leaves no partial inputs."
  [env params]
  (try
    (reduce (fn [acc {:keys [name value]}]
              (let [t (expr/->value (param-plain env value))]
                (vswap! (:v env) assoc-in [:extra name] (expr/value->plain t))
                (conj acc [name t])))
            [] params)
    (finally (vswap! (:v env) dissoc :extra))))

(defn- eval-outputs [env params]
  (mapv (fn [{:keys [name value]}] [name (expr/->value (param-plain env value))]) params))

(defn- write-outputs! [env tok e]
  (doseq [[n t] (eval-outputs env (:outputs e))] (put! env (:scope tok) n t)))

(defn- start-mappings! [env tid e]
  (when (and (seq (:inputs e)) (not (contains? (:scopes (st env)) tid)))
    (doseq [[n t] (eval-inputs env (:inputs e))] (put-local! env tid n t))))

(defn- enqueue-front! [env ids] (vswap! (:v env) update :queue #(into (vec ids) %)))

(defn- join? [e]
  (and (#{:parallel-gateway :inclusive-gateway} (:type e)) (> (count (:in e)) 1)))

;;; reachability

(defn- reachable? [env from to]
  (loop [todo [from] seen #{}]
    (cond
      (empty? todo) false
      :else
      (let [x (peek todo) todo (pop todo)]
        (cond
          (= x to) true
          (seen x) (recur todo seen)
          :else (recur (into todo (map #(get-in env [:model :flows % :to])) (:out (elem env x)))
                       (conj seen x)))))))

(defn- can-reach-join? [env j-id]
  (let [s (st env)
        jt (get-in s [:tokens j-id])
        target (:process-step jt)]
    (some (fn [[id t]]
            (and (not= id j-id)
                 (= (:scope t) (:scope jt))
                 (not (contains? (:joins s) id))
                 ;; a token at the gateway itself is the join token; others must travel on
                 (some #(reachable? env % target)
                       (map #(get-in env [:model :flows % :to]) (:out (elem env (:process-step t)))))))
          (:tokens s))))

(defn- join-ready? [env j-id e]
  (let [j (get-in (st env) [:joins j-id])]
    (and j
         (case (:type e)
           :parallel-gateway (>= (count (:arrived j)) (count (:in e)))
           :inclusive-gateway (and (seq (:arrived j))
                                       (or (>= (count (:arrived j)) (count (:in e)))
                                           (not (can-reach-join? env j-id))))))))

;;; flow selection

(defn- select-flows [env e]
  (let [flows (mapv #(get-in env [:model :flows %]) (:out e))
        dflt (some #(when (= (:default e) (:id %)) %) flows)
        normal (remove #(= dflt %) flows)
        ok? (fn [f] (or (nil? (:condition f)) (eval-cond env (:condition f))))
        none! #(throw (ex-info (str "no outgoing sequence flow of " (:id e) " could be selected")
                               {::expr/error "no outgoing sequence flow could be selected"}))]
    (cond
      (empty? flows) []
      (= :parallel-gateway (:type e)) flows
      :else
      (let [sel (if (= :exclusive-gateway (:type e))
                  (some-> (some #(when (ok? %) %) normal) vector)
                  (vec (filter ok? normal)))]
        (cond (seq sel) sel dflt [dflt] :else (none!))))))

;;; moving tokens

(defn- start-token! [env step scope]
  (let [id (new-id env)]
    (emit! env :step/started {:step-id id :process-step step :scope scope})
    id))

(defn- find-join-token [env step scope]
  (some (fn [[id t]] (when (and (= step (:process-step t)) (= scope (:scope t))
                                (contains? (:joins (st env)) id))
                       id))
        (:tokens (st env))))

(defn- arrive! [env flow from scope]
  (let [to (:to flow)
        e (elem env to)
        taken (fn [id] (emit! env :flow/taken {:flow-id (:id flow) :from-step from :to-step id}))]
    (if (join? e)
      (if-let [j (find-join-token env to scope)]
        (do (taken j) j)
        (let [id (start-token! env to scope)] (taken id) id))
      (let [id (new-id env)]
        (taken id)
        (emit! env :step/started {:step-id id :process-step to :scope scope})
        id))))

(declare leave! guarded boundary? out-scope)

(defn- end-of-path! [env scope]
  (when (and (not= scope (:run/id (st env)))
             (token env scope)
             (not-any? #(and (= scope (:scope %)) (not (boundary? env %))) (vals (:tokens (st env)))))
    (leave! env scope)))

(defn- cancel-token! [env id reason]
  (when-let [t (token env id)]
    (drop-scope-vars! env id)
    (emit! env :step/cancelled {:step-id id :process-step (:process-step t) :reason reason})))

(defn- cancel-boundaries! [env tid]
  (doseq [id (->> (:tokens (st env))
                  (filter (fn [[_ t]] (and (= tid (:scope t)) (boundary? env t))))
                  (map key) (sort-by str))]
    (cancel-token! env id :canceled)))

(defn- leave!
  "Evaluate output mappings, select the flows (in the parent scope; selection fails before any
  token moves, though outputs already written stay), drop the step's local variables, complete
  the token and follow the flows."
  [env tid]
  (let [tok (token env tid)
        e (elem env (:process-step tok))]
    (vswap! (:v env) assoc :current tid)
    (guarded
     env tid
     (fn []
       (write-outputs! env tok e)
       (let [flows (with-es env (:scope tok) (fn [] (select-flows env e)))
             to (out-scope env tok)]
         (drop-scope-vars! env tid)
         (cancel-boundaries! env tid)
         (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
         (if (empty? flows)
           (end-of-path! env to)
           (enqueue-front! env (mapv #(arrive! env % tid to) flows))))))))

(defn- depth [state scope]
  (loop [s scope n 0] (if-let [p (get-in state [:scopes s :parent])] (recur p (inc n)) n)))

(defn- within? [state scope root]
  (loop [s scope] (cond (nil? s) false (= s root) true :else (recur (get-in state [:scopes s :parent])))))

(defn- cancel-scope! [env root reason]
  (let [s (st env)]
    (doseq [[id t] (->> (:tokens s)
                        (filter (fn [[_ t]] (within? s (:scope t) root)))
                        (sort-by (fn [[id t]] [(- (depth s (:scope t))) (str id)])))]
      (drop-scope-vars! env id)
      (emit! env :step/cancelled {:step-id id :process-step (:process-step t) :reason reason}))))

(declare throw-from!)

(defn- end! [env tid e]
  (let [tok (token env tid)
        kind (get-in e [:event :kind])]
    (write-outputs! env tok e)
    (when (#{:error :escalation} kind) (throw-from! env (:scope tok) kind (get-in e [:event :code]) nil))
    ;; a caught interrupting throw has cancelled this token
    (when (token env tid)
      (drop-scope-vars! env tid)
      (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
      (when (= :terminate kind)
        (cancel-scope! env (:scope tok) :terminated))
      (end-of-path! env (:scope tok)))))

(defn- start-element [env scope-key]
  (->> (vals (get-in env [:model :elements]))
       (filter #(and (= :start-event (:type %)) (= scope-key (:scope %))
                     (= :none (get-in % [:event :kind] :none))))
       (sort-by :loc)
       first))

(defn- enter-scope! [env tid e]
  (if-let [s (start-element env (:id e))]
    (enqueue-front! env [(start-token! env (:id s) tid)])
    (throw (ex-info "subprocess has no none start event" {::expr/error "subprocess has no none start event"}))))

;;; wait states

(defn- boundary? [env tok] (= :boundary-event (:type (elem env (:process-step tok)))))

(defn- gateway-child? [env tok]
  (some->> (token env (:scope tok)) :process-step (elem env) :type (= :event-based-gateway)))

(defn- out-scope
  "Scope that the flows leaving a token belong to: boundary events and gateway branches live in
  the scope of what they guard."
  [env tok]
  (if (or (boundary? env tok) (gateway-child? env tok))
    (get-in (st env) [:scopes (:scope tok) :parent])
    (:scope tok)))

(defn- sub! [env tid kind nm key]
  (emit! env :subscription/opened
         (cond-> {:subscription-id (new-id env) :step-id tid :kind kind}
           nm (assoc :name (str (eval-expr env nm)))
           key (assoc :correlation-key (str (eval-expr env key))))))

(defn- timer-job! [env tid e ev]
  (let [[k x] (some (fn [k] (when-let [x (get ev k)] [k x])) [:duration :date :cycle])
        _ (when-not k (throw (ex-info "timer event has no definition"
                                      {::expr/error "timer event has no definition"})))
        {:keys [due repeat]}
        (try (timer/arm k (eval-expr env x) (get-in env [:ctx :now]))
             (catch clojure.lang.ExceptionInfo ex
               (if-let [m (::timer/error (ex-data ex))] (throw (ex-info m {::expr/error m})) (throw ex))))
        ;; only non-interrupting boundary timers repeat
        repeat (when (and (boundary? env (token env tid)) (false? (:interrupting? e))) repeat)]
    (emit! env :job/created
           (cond-> {:job-id (new-id env) :step-id tid :kind :timer :due due}
             repeat (assoc :repeat repeat)))))

(defn- arm-wait!
  "Open the subscription or job of the catch event, receive task or boundary event e held by
  token tid. True when the event is a conditional that already holds (not for boundaries)."
  [env tid e]
  (let [ev (if (= :receive-task (:type e))
             (assoc (:message e) :kind :message)
             (:event e))]
    (case (:kind ev)
      (:message :signal) (do (sub! env tid (:kind ev) (:name ev) (:correlation-key ev)) false)
      :conditional (do (sub! env tid :conditional nil nil)
                       (and (not (boundary? env (token env tid)))
                            (do (vswap! (:v env) assoc :current tid)
                                (boolean (eval-cond env (:condition ev))))))
      :timer (do (timer-job! env tid e ev) false)
      false)))

(def ^:private armable-boundary #{:message :signal :timer :conditional :error :escalation})
(def ^:private attachable #{:user-task :receive-task :service-task :send-task :business-rule-task
                            :manual-task :task :call-activity :sub-process :transaction})

(defn- arm-boundaries! [env tid e]
  (doseq [b (->> (vals (get-in env [:model :elements]))
                 (filter #(and (= :boundary-event (:type %)) (= (:id e) (:attached-to %))
                               (armable-boundary (get-in % [:event :kind]))))
                 (sort-by :loc))]
    (arm-wait! env (start-token! env (:id b) tid) b)))

(declare trigger!)

(defn- open-gateway! [env gid e]
  (let [kids (mapv (fn [f] (let [id (arrive! env (get-in env [:model :flows f]) gid gid)]
                             [id (elem env (:process-step (token env id)))]))
                   (:out e))
        now? (filterv (fn [[id ce]] (when (#{:intermediate-catch-event :receive-task} (:type ce))
                                      (arm-wait! env id ce)))
                      kids)]
    (when-let [[id] (first now?)] (trigger! env id nil))))

(defn- wait! [env tid e]
  (case (:type e)
    :user-task (emit! env :task/created
                      (cond-> {:task-id (new-id env) :step-id tid :process-step (:id e)}
                        (:name e) (assoc :name (:name e))))
    (:receive-task :intermediate-catch-event) (when (arm-wait! env tid e) (leave! env tid))
    :service-task (when (= :external (get-in e [:impl :kind]))
                    (emit! env :job/created
                           (cond-> {:job-id (new-id env) :step-id tid :kind :external-task}
                             (get-in e [:impl :topic])
                             (assoc :topic (str (eval-expr env (get-in e [:impl :topic])))))))
    nil))

;;; token processing

(defn- run-script! [env e]
  (let [{:keys [language text resource]} (:impl e)
        fail #(throw (ex-info % {::expr/error %}))]
    (when (or resource (not= :feel language)) (fail "only inline FEEL scripts are supported"))
    (when (str/blank? text) (fail "script task has no script"))
    (let [r (eval-expr env [:el/raw :feel (str/trim text)])]
      (when-let [rv (:result-variable e)]
        (put! env (eval-scope env) rv (expr/->value r))))))

(defn- raise! [env tid msg]
  (vswap! (:v env) update :failed (fnil conj #{}) tid)
  (emit! env :incident/raised {:incident-id (new-id env) :step-id tid :kind :expression :message msg}))

(defn- guarded [env tid f]
  (try (f)
       (catch clojure.lang.ExceptionInfo ex
         (if-let [msg (::expr/error (ex-data ex))] (raise! env tid msg) (throw ex)))))

(defn- process! [env tid]
  (when-let [tok (token env tid)]
    (let [e (elem env (:process-step tok))]
      (vswap! (:v env) assoc :current tid)
      (guarded
       env tid
       #(case (do (start-mappings! env tid e) (:type e))
          :script-task (do (run-script! env e) (leave! env tid))
          :intermediate-throw-event
          (do (when (= :escalation (get-in e [:event :kind]))
                (throw-from! env (:scope tok) :escalation (get-in e [:event :code]) nil))
              (when (token env tid) (leave! env tid)))
          (:start-event :exclusive-gateway) (leave! env tid)
          (:parallel-gateway :inclusive-gateway)
          (if (join? e)
            (when (join-ready? env tid e) (leave! env tid))
            (leave! env tid))
          :end-event (end! env tid e)
          :event-based-gateway (open-gateway! env tid e)
          (:sub-process :transaction) (do (arm-boundaries! env tid e) (enter-scope! env tid e))
          (do (when (attachable (:type e)) (arm-boundaries! env tid e))
              (wait! env tid e)))))))

(defn- drain! [env]
  (loop []
    (let [[id & more] (:queue @(:v env))]
      (when id
        (vswap! (:v env) assoc :queue (vec more))
        (process! env id)
        (recur)))))

(defn- parked-inclusive [env]
  (->> (keys (:joins (st env)))
       (remove #(contains? (:failed @(:v env)) %))
       (filter #(= :inclusive-gateway (:type (elem env (:process-step (token env %))))))
       (sort-by str)))

(defn- settle! [env]
  (drain! env)
  (when-let [j (first (filter #(join-ready? env % (elem env (:process-step (token env %))))
                              (parked-inclusive env)))]
    (enqueue-front! env [j])
    (settle! env)))

(defn- finish! [env]
  (let [s (st env)]
    (when (and (= :active (:run/status s)) (empty? (:tokens s)))
      (emit! env :run/ended {:status :completed}))))

(defn- run-loop! [env] (settle! env) (finish! env))

;;; commands

(defn- set-vars! [env scope vars]
  (doseq [[n v] (sort-by key vars)] (put! env scope n v)))

(defn- fail! [type msg & {:as m}] (throw (ex-info msg (assoc m :type type))))

;;; errors and escalations

(declare completable-token close-job! fire-boundary!)

(defn- find-catcher
  "Armed boundary token of kind that catches code on step token h, else on the nearest enclosing
  step scope outward; a matching code beats a catch-all."
  [env h kind code]
  (loop [h h]
    (when-let [tok (token env h)]
      (let [cands (for [[id t] (:tokens (st env))
                        :when (and (= h (:scope t)) (boundary? env t))
                        :let [be (elem env (:process-step t))
                              c (get-in be [:event :code])]
                        :when (and (= kind (get-in be [:event :kind]))
                                   (or (str/blank? c) (= c code)))]
                    [(str/blank? c) (:loc be) id])]
        (or (some-> (seq (sort-by (juxt first second) cands)) first peek)
            (recur (:scope tok)))))))

(defn- catch! [env bid code message]
  (let [tok (token env bid)
        be (elem env (:process-step tok))
        ev (:event be)
        holder (:scope tok)
        vscope (:scope (token env holder))]
    (vswap! (:v env) assoc :current bid)
    (doseq [[k v] [[(or (:error-code-variable ev) (:escalation-code-variable ev)) code]
                   [(:error-message-variable ev) message]]
            :when k]
      (put! env vscope k (expr/->value v)))
    (fire-boundary! env bid be nil :error)))

(defn- throw-from!
  "Propagate from step token h (usually a scope). True when a boundary caught it."
  [env h kind code message]
  (when-let [b (find-catcher env h kind code)]
    (catch! env b code message)
    true))

(defn- bpmn-error! [env {:keys [step-id error-code error-message variables]}]
  (let [tid (completable-token env step-id)
        tok (token env tid)]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) variables)
    (close-job! env (:waiting tok))
    (when-not (throw-from! env tid :error error-code error-message)
      (drop-scope-vars! env tid)
      (cancel-boundaries! env tid)
      (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
      (end-of-path! env (:scope tok)))
    (run-loop! env)))

(defn- fail-step! [env {:keys [step-id message retries retry-timeout-ms]}]
  (let [tid (completable-token env step-id)
        w (:waiting (token env tid))
        job-id (:job-id w)
        n (or retries 0)]
    (when (and job-id (#{:external-task :async} (:kind w)))
      (emit! env :job/failed
             (cond-> {:job-id job-id :retries n}
               message (assoc :message message)
               (and retry-timeout-ms (pos? n))
               (assoc :retry-at (.plusMillis ^Instant (get-in env [:ctx :now]) (long retry-timeout-ms))))))
    (when (zero? n)
      (emit! env :incident/raised
             (cond-> {:incident-id (new-id env) :step-id tid
                      :kind (if (= :external-task (:kind w)) :failed-external-task :failed-job)}
               message (assoc :message message)
               job-id (assoc :job-id job-id))))))

;;; triggering waits

(defn- completable-token [env tid]
  (let [tok (or (token env tid) (fail! :engine/no-such-step "no such step" :step-id tid))
        e (elem env (:process-step tok))]
    (when (or (contains? #{:sub-process :transaction :event-based-gateway :boundary-event} (:type e))
              (gateway-child? env tok)
              (contains? (:joins (st env)) tid))
      (fail! :engine/not-completable "step is not a wait state" :step-id tid))
    tid))

(defn- close-job! [env w]
  (when (and (:job-id w) (#{:external-task :timer :async} (:kind w)))
    (emit! env :job/completed {:job-id (:job-id w)})))

(defn- complete-token! [env tid vars]
  (let [tok (token env (completable-token env tid))]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) vars)
    (close-job! env (:waiting tok))
    (leave! env tid)))

(defn- complete-step! [env tid vars]
  (complete-token! env tid vars)
  (run-loop! env))

(defn- fire-boundary! [env bid be vars reason]
  (let [tok (token env bid) w (:waiting tok) holder (:scope tok)]
    (set-vars! env holder vars)
    (when (= :timer (:kind w)) (close-job! env w))
    (if (false? (:interrupting? be))
      (when (= :ok (guarded env bid
                            (fn []
                              (write-outputs! env tok be)
                              (let [flows (with-es env holder (fn [] (select-flows env be)))]
                                (enqueue-front! env (mapv #(arrive! env % bid (out-scope env tok)) flows)))
                              :ok)))
        (cond
          (and (= :timer (:kind w)) (:repeat w))
          (let [{:keys [due repeat]} (try (timer/arm :cycle (:repeat w) (get-in env [:ctx :now]) {:after? true})
                                          (catch clojure.lang.ExceptionInfo ex
                                            (if-let [m (::timer/error (ex-data ex))]
                                              (throw (ex-info m {::expr/error m}))
                                              (throw ex))))]
            (emit! env :job/created (cond-> {:job-id (new-id env) :step-id bid :kind :timer :due due}
                                      repeat (assoc :repeat repeat))))
          (= :timer (:kind w)) (emit! env :step/completed {:step-id bid :process-step (:process-step tok)})))
      (let [parent (out-scope env tok)]
        (leave! env bid)
        (when-not (token env bid)
          (cancel-scope! env holder reason)
          (cancel-token! env holder reason)
          (end-of-path! env parent))))))

(defn- fire-gateway! [env cid vars]
  (let [tok (token env cid) w (:waiting tok) g (:scope tok) gtok (token env g)
        parent (:scope gtok)]
    (set-vars! env g vars)
    (when (= :timer (:kind w)) (close-job! env w))
    (leave! env cid)
    (when-not (token env cid)
      (cancel-scope! env g :interrupted)
      (emit! env :step/completed {:step-id g :process-step (:process-step gtok)})
      (end-of-path! env parent))))

(defn- trigger!
  "A subscription or timer of token tid was satisfied."
  [env tid vars]
  (let [tok (token env tid) e (elem env (:process-step tok))]
    (vswap! (:v env) assoc :current tid)
    (cond (= :boundary-event (:type e)) (fire-boundary! env tid e vars :interrupted)
          (gateway-child? env tok) (fire-gateway! env tid vars)
          :else (complete-token! env tid vars))))

(defn- token-waiting-on [env k id]
  (or (some (fn [[tid t]] (when (= id (get-in t [:waiting k])) tid)) (:tokens (st env)))
      (fail! :engine/no-such-step "nothing waits on that id" k id)))

(defn- waiting-tokens
  "Ids of tokens waiting with kind and (pred waiting), sorted."
  [env kind pred]
  (->> (:tokens (st env))
       (filter (fn [[_ t]] (and (= kind (get-in t [:waiting :kind])) (pred (:waiting t)))))
       (map key) (sort-by str)))

(defn- waiting-with
  "[token-id waiting] pairs as of now; an earlier trigger may cancel a later one (siblings of an
  event-based gateway), which still-waiting? then detects."
  [env kind pred]
  (mapv (fn [id] [id (get-in (st env) [:tokens id :waiting])]) (waiting-tokens env kind pred)))

(defn- still-waiting? [env tid w]
  (and (token env tid)
       (= (:subscription-id w) (get-in (token env tid) [:waiting :subscription-id]))))

(defn- correlate! [env {:keys [name correlation-key step-id variables]}]
  (if-let [tid (first (filter #(or (nil? step-id) (= step-id %))
                              (waiting-tokens env :message
                                              #(and (= name (:name %))
                                                    (or (nil? correlation-key) (= correlation-key (:correlation-key %)))))))]
    (do (trigger! env tid variables) (run-loop! env))
    (fail! :engine/no-such-subscription "no message subscription matches" :name name)))

(defn- deliver-signal! [env {:keys [name step-id variables]}]
  (doseq [[tid w] (waiting-with env :signal #(= name (:name %)))
          :when (and (or (nil? step-id) (= step-id tid)) (still-waiting? env tid w))]
    (trigger! env tid variables))
  (run-loop! env))

(defn- evaluate-conditions! [env {:keys [variables]}]
  (set-vars! env (run-id env) variables)
  (doseq [[tid w] (waiting-with env :conditional (constantly true))
          :when (still-waiting? env tid w)]
    (vswap! (:v env) assoc :current tid)
    (guarded env tid
             #(when (eval-cond env (get-in (elem env (:process-step (token env tid))) [:event :condition]))
                (trigger! env tid nil))))
  (run-loop! env))

(defn- fire-timer! [env {:keys [job-id]}]
  (let [tid (token-waiting-on env :job-id job-id)]
    (when-not (= :timer (get-in (token env tid) [:waiting :kind]))
      (fail! :engine/not-a-timer "job is not a timer" :job-id job-id))
    (trigger! env tid nil)
    (run-loop! env)))

(defn- variables-set! [env {:keys [scope local? variables remove]}]
  (let [sc (nearest-scope env (or scope (run-id env)))]
    (doseq [[n v] (sort-by key variables)]
      (if local? (put-local! env sc n v) (put! env sc n v)))
    (doseq [n remove]
      (when-let [o (if local? (when (contains? (get-in @(:v env) [:vs sc]) n) sc) (owner env sc n))]
        (drop-var! env o n)))))

(defn- run-command! [env c]
  (let [s (st env)
        run-id (:run/id s)]
    (case (:type c)
      :run/start
      (do (when (some #(= :event-sub-process (:type %)) (vals (get-in env [:model :elements])))
            (fail! :engine/unsupported "event subprocesses are not supported yet"))
          (emit! env :run/started
                 (cond-> {:definition-id (:definition-id c) :root-id run-id}
                   (:business-key c) (assoc :business-key (:business-key c))
                   (:parent c) (assoc :parent (:parent c))))
          (set-vars! env run-id (:variables c))
          (let [se (if (:start-element c)
                     (elem env (:start-element c))
                     (start-element env (get-in env [:model :model/key])))]
            (when-not se (fail! :engine/no-start "no none start event"))
            (enqueue-front! env [(start-token! env (:id se) run-id)]))
          (run-loop! env))
      :variables/set (variables-set! env c)
      :step/complete (complete-step! env (:step-id c) (:variables c))
      :step/bpmn-error (bpmn-error! env c)
      :step/fail (fail-step! env c)
      :task/complete (complete-step! env (token-waiting-on env :task-id (:task-id c)) (:variables c))
      :timer/fire (fire-timer! env c)
      :message/correlate (correlate! env c)
      :signal/deliver (deliver-signal! env c)
      :conditions/evaluate (evaluate-conditions! env c)
      :run/suspend (when (= :active (:run/status s)) (emit! env :run/suspension-set {:suspended true}))
      :run/activate (when (= :suspended (:run/status s)) (emit! env :run/suspension-set {:suspended false}))
      :run/cancel (do (cancel-scope! env run-id :canceled)
                      (emit! env :run/ended (cond-> {:status :canceled}
                                              (:reason c) (assoc :reason (:reason c)))))
      (fail! :engine/unsupported-command (str "unsupported command " (:type c))))))

(def ^:private suspended-ok #{:run/suspend :run/activate :run/cancel :variables/set})

(defn decide
  "(model state command ctx) => {:events [Decided] :invoke nil-or-request}. On :invoke no events
  are returned; run again from the same state with the result in (:invoked ctx)."
  [model state command ctx]
  (let [env {:model model :ctx ctx
             :v (volatile! {:state state :events [] :queue [] :vs (init-vars state ctx) :current nil
                    :failed #{}})}]
    (cond
      (and (= :suspended (:run/status state)) (not (suspended-ok (:type command))))
      (throw (ex-info "run is suspended" {:type :engine/suspended :run-id (:run/id state)}))

      (and (not (#{:active :suspended} (:run/status state))) (not= :run/start (:type command)))
      {:events [] :invoke nil}

      :else
      (try
        (run-command! env command)
        {:events (:events @(:v env)) :invoke nil}
        (catch clojure.lang.ExceptionInfo ex
          (if-let [req (::expr/invoke (ex-data ex))]
            {:events []
             :invoke (cond-> (assoc (select-keys req [:bean :method :args]) :kind :bean)
                       (:current @(:v env)) (assoc :step-id (:current @(:v env))))}
            (throw ex)))))))
