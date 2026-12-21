;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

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

   Call activities. decide handles one run: it returns :calls for the shell to start as new runs
   and :raised for a BPMN error that leaves this run. The shell reports the outcome to the caller
   with :call/return, :call/error or :call/cancel (wf.service.command).

   Handlers (D5.5). Delegates, beans and connectors are only called through :invoke; the result goes in ctx
   :invoked {site {key result}} and decide runs again from the same state. A site is one place of
   one token, so a call in a loop runs each time round. ${execution.setVariable(..)} is applied
   here, after its expression. Listeners: execution start, end (also on cancel) and take; task create, assignment,
   update, complete, delete and timeout.

   User tasks. :task/claim, /assign, /delegate, /resolve and /update run the update listeners, then
   assignment when the assignee changed; creation runs create, then assignment. A task-local
   variable has the task id as its scope; task listeners see it, mappings do not. Each timeout
   listener has a timer job of its own, kept beside the task's wait.

   Variables. The shell always passes every variable of the run in ctx (D5.3 step 2), so decide
   never asks for more; only handler, bean and connector results
   use :invoke. ctx keys:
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
   Conditions are evaluated when armed (filters ignored), once per variable written or removed in
   or above the event's scope (variableName and variableEvents apply, interrupting events first),
   and by :conditions/evaluate (every waiting conditional). :message/correlate wakes the first waiting token
   (sorted by id) with that name and, when the command has a key, an equal key; :signal/deliver
   wakes all. A message or timer command that finds nothing fails; a signal is a no-op.
   A signal throw wakes the run's own waiting tokens at once; the :calls entry it adds has the shell
   deliver to other runs and signal start events. A message throw or end event with an
   implementation behaves as a service task, else it is a no-op.

   Compensation (Camunda 7.24). Completing an activity with a compensation boundary subscribes its
   handler in the enclosing scope (:compensation/subscribed); boundaries are never armed. A scope
   that completes holding subscriptions, or with a compensation event subprocess, keeps its local
   variables and becomes a subscription of its parent (:holder names the completed step).
   Cancelling a scope discards them. A throw takes the subscriptions of its own scope only (with
   activityRef, of that activity) and starts every handler at once as its siblings, marked
   :thrown-by, then waits. A compensated scope is a new token (:records = the completed step) that
   takes over the variables and runs the event subprocess, or else its own handlers. A cancel end
   cancels the rest of the transaction, compensates it and leaves by the cancel boundary.

   Errors (phase 2 item 6). Error and escalation boundaries are armed as tokens like the others but
   open no subscription or job. :step/bpmn-error on a task token (external task, handler) and error
   end events throw a BPMN error with a code. Propagation: the thrower's own boundaries first (error
   end event: none), then the boundaries of each enclosing subprocess outward. At one step a
   boundary with a matching code wins over a catch-all one (blank code); a thrown blank code only
   matches catch-alls. A catch cancels the holder and all inside it (reason :error), stores the
   thrown code and message in errorCodeVariable/errorMessageVariable (written from the holder's
   scope outward) and follows the boundary's flows in the holder's parent scope.
   Uncaught (Camunda 7 BpmnExceptionHandler, execution.end(true)): the thrower's path just ends as
   at a none end event, no incident, no run failure. In a called run an escalation the caller
   catches interrupting cancels the run; non-interrupting, it is reported in :escalated.
   Escalation: intermediate throw and end events with an escalation definition propagate the same
   way from their scope; an interrupting boundary cancels as for errors, a non-interrupting one
   spawns a token and stays armed and the thrower continues. Uncaught escalations are ignored.
   :step/fail records :job/failed (retries from the command, default 0) when the step has a job and
   an :incident/raised when no retries are left.

   Jobs. asyncBefore parks the token before its behaviour (a join: once it would fire), asyncAfter
   after output mappings and flow selection, the chosen flows kept in the job. A boundary event or
   gateway branch that must wait after firing moves to a new token outside what it guarded.
   :job/execute resumes an async token; :job/fail applies the element's retry cycle.
   Multi-instance (wf.bpmn.multi-instance). The body token holds nrOfInstances,
   nrOfActiveInstances and nrOfCompletedInstances; loopCounter and the element variable are on the
   instance token, in sequential loops on the body (as in Camunda). Instances are queued as [:instance body-id i] and get their token only when started, so a completion
   condition met by an earlier one leaves the rest without history.

   Event subprocesses. Message, signal, timer and conditional starts are armed with their scope
   (run or subprocess) as a token at the start event, like boundary tokens. Error and escalation
   starts open nothing; they are searched before the scope's boundaries. An interrupting one cancels
   the rest of the scope, including its boundary subscriptions and jobs but not its error and
   escalation boundaries. A link throw stands for the link catch of its name."
  (:require [clojure.string :as str]
            [wf.bpmn.multi-instance :as mi]
            [wf.dmn.eval :as dmn-eval]
            [wf.engine.evolve :as evo]
            [wf.engine.expr :as expr]
            [wf.engine.timer :as timer]
            [wf.id :as id]
            [wf.job-definition :as jobdef]
            [wf.schema.event :as ev])
  (:import (java.time Instant)))

;;; working env

(defn- st
  [env]
  (:state @(:v env)))
(defn- elem
  [env id]
  (get-in env [:model :elements id]))
(defn- token
  [env id]
  (get-in (st env) [:tokens id]))
(defn- new-id
  [env]
  ((get-in env [:ctx :new-id])))

(defn- emit!
  ([env type data]
   (emit! env type data (when (= "job" (namespace type)) (:job-id data))))
  ([env type data subject-id]
   (let [e (ev/decided type data subject-id)]
     (vswap! (:v env) (fn [m] (-> m (update :events conj e) (update :state evo/evolve e))))
     e)))

(defn- run-id
  [env]
  (:run/id (st env)))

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

(defn- scope-plain
  [env scope]
  (update-vals (get-in @(:v env) [:vs scope]) #(expr/value->plain (:value %))))

(defn- visible
  [env scope]
  (into {} (mapcat #(scope-plain env %)) (reverse (chain env scope))))

(defn- eval-scope
  [env]
  (let [{:keys [es current]} @(:v env)]
    (or es (when (and current (token env current)) (nearest-scope env current)) (run-id env))))

(defn- execution
  [env]
  (let [{:keys [current event]} @(:v env)
        s (st env)
        step (:process-step (token env current))
        nm (:name (elem env step))
        bk (:run/business-key s)]
    (cond-> {:id (str (or current (:run/id s)))
             :process-instance-id (str (:run/id s))
             :process-definition-id (str (:definition/id s))}
      step (assoc :current-activity-id step :activity-instance-id (str current))
      nm (assoc :current-activity-name nm)
      bk (assoc :business-key bk :process-business-key bk)
      event (assoc :event-name event))))

(defn- ectx
  [env]
  (let [{:keys [extra task external-task]} @(:v env)
        sc (eval-scope env)
        task-local (when task (scope-plain env (parse-uuid (:id task))))]
    (cond-> (assoc (:ctx env)
                   :vars (merge (visible env sc) task-local extra)
                   :local-vars (merge (scope-plain env sc) task-local extra)
                   :execution (execution env))
      task (assoc :task task)
      external-task (assoc :external-task external-task))))

(declare put!)

(defn- typed
  [vars]
  (into {} (map (fn [[k x]] [(name k) (expr/->value x)])) vars))

(defn- effects?
  "A bean result that changes variables or throws, not a plain value."
  [r]
  (and (map? r)
       (or (contains? r :variables) (contains? r :bpmn-error))
       (every? #{:result :variables :bpmn-error} (keys r))))

(defn- site
  [env]
  (let [{:keys [site current]} @(:v env)] (or site [current :eval])))

(defn- apply-effects!
  [env s]
  (doseq [[k r] (get-in env [:ctx :invoked s])
          :when (and (effects? r) (not (contains? (:applied @(:v env)) [s k])))]
    (vswap! (:v env) update :applied conj [s k])
    (doseq [[n t] (sort-by key (typed (:variables r)))] (put! env (eval-scope env) n t))
    (when-let [e (:bpmn-error r)] (vswap! (:v env) assoc :thrown e))))

(defn- evaluate
  "(f ctx), asking the shell for bean results. execution.setVariable calls are collected and
   written afterwards: the variables must stay as they were, or a re-run would see other args."
  [env f]
  (let [s (site env)
        known (update-vals (get-in env [:ctx :invoked s]) #(if (effects? %) (:result %) %))
        ctx (ectx env)]
    (loop [sets (array-map)]
      (let [r (try {:value (f (assoc ctx :invoked (merge known sets)))}
                   (catch clojure.lang.ExceptionInfo ex
                     (let [{:keys [bean method args] :as req} (::expr/invoke (ex-data ex))]
                       (cond
                         (nil? req) (throw ex)
                         (and (= "execution" bean) (= "setVariable" method)) {:set [bean method args]}
                         :else (throw (ex-info "invoke" {::expr/invoke (assoc req :kind :bean :site s)}))))))]
        (if-let [k (:set r)]
          (recur (assoc sets k nil))
          (do (doseq [[_ _ [n x]] (keys sets)] (put! env (eval-scope env) (str n) (expr/->value x)))
              (apply-effects! env s)
              (:value r)))))))

(defn- eval-expr
  ([env x] (evaluate env #(expr/evaluate x %)))
  ([env x context] (evaluate env #(expr/evaluate x (assoc % :context context)))))
(defn- eval-cond
  [env x]
  (evaluate env #(expr/condition x %)))

(defn- with-es
  [env scope f]
  (vswap! (:v env) assoc :es scope)
  (try (f) (finally (vswap! (:v env) dissoc :es))))

;;; variable writes

(defn- cur-seq
  [env]
  (some-> (get-in env [:ctx :next-seq]) (+ (count (:events @(:v env))))))

(defn- put-local!
  "Set in exactly this scope. language: of the expression that computed the value."
  [env scope n typed & [language]]
  (let [old (get-in @(:v env) [:vs scope n])
        sq (cur-seq env)]
    (emit! env :variable/set (cond-> {:name n :scope scope :value typed}
                               (get-in @(:v env) [:task-scopes scope])
                               (assoc :task-id scope :step-id (get-in @(:v env) [:task-scopes scope]))
                               (:seq old) (assoc :replaces (:seq old))
                               language (assoc :language language)))
    (vswap! (:v env) assoc-in [:vs scope n] {:value typed :seq sq})
    (vswap! (:v env) update :changed (fnil conj []) [scope n (if old "update" "create")])))

(defn- owner
  [env scope n]
  (some #(when (contains? (get-in @(:v env) [:vs %]) n) %) (chain env scope)))

(defn- put!
  "Propagating write: nearest enclosing scope that has the name, else the root."
  [env scope n typed & [language]]
  (put-local! env (or (owner env scope n) (run-id env)) n typed language))

(defn- drop-var!
  [env scope n]
  (when-let [sq (:seq (get-in @(:v env) [:vs scope n]))]
    (emit! env :variable/removed {:name n :scope scope :set-seq sq}))
  (vswap! (:v env) update :vs (fn [vs] (let [vs (update vs scope dissoc n)]
                                         (cond-> vs (empty? (get vs scope)) (dissoc scope))))))

(defn- quietly
  "Writes made by f raise no variable events for conditional events."
  [env f]
  (let [before (:changed @(:v env))]
    (try (f) (finally (vswap! (:v env) assoc :changed before)))))

(defn- drop-scope-vars!
  [env scope]
  (doseq [n (sort (keys (get-in @(:v env) [:vs scope])))] (drop-var! env scope n)))

(defn- init-vars
  [state ctx]
  (or (:scoped-vars ctx)
      (when-let [m (:vars ctx)]
        {(:run/id state) (into {} (map (fn [[k x]] [(name k) {:value (expr/->value x) :seq nil}])) m)})
      {}))

;;; mappings

(defn- param-plain
  [env v]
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
                (conj acc [name t (expr/language (:ctx env) value)])))
            [] params)
    (finally (vswap! (:v env) dissoc :extra))))

(defn- eval-outputs
  [env params]
  (mapv (fn [{:keys [name value]}]
          [name (expr/->value (param-plain env value)) (expr/language (:ctx env) value)])
        params))

(defn- write-outputs!
  [env tok e]
  (when-not (:skip-io? @(:v env))
    (doseq [[n t l] (eval-outputs env (:outputs e))] (put! env (:scope tok) n t l))))

(defn- unmapped?
  "A step with locals was mapped already; a loop instance starts with its counter and element."
  [env tid {:keys [mi-body]}]
  (if mi-body
    (let [element (get-in (elem env mi-body) [:multi-instance :element-variable])]
      (every? #{"loopCounter" element} (keys (get-in @(:v env) [:vs tid]))))
    (not (contains? (:scopes (st env)) tid))))

(defn- start-mappings!
  [env tid e]
  (when (and (seq (:inputs e)) (not (:skip-io? @(:v env))) (unmapped? env tid e))
    (let [inputs (eval-inputs env (:inputs e))]
      (quietly env #(doseq [[n t l] inputs] (put-local! env tid n t l))))))

(defn- enqueue-front!
  [env ids]
  (vswap! (:v env) update :queue #(into (vec ids) %)))

(defn- join?
  [e]
  (and (#{:parallel-gateway :inclusive-gateway} (:type e)) (> (count (:in e)) 1)))

;;; handlers and listeners

(defn- fail!
  [type msg & {:as m}]
  (throw (ex-info msg (assoc m :type type))))

(defn- handler!
  "Result of the delegate at this site, asking the shell for it when not yet known."
  [env nm fields]
  (let [s (site env)
        known (get-in env [:ctx :invoked s])
        k [:handler nm]]
    (if (contains? known k)
      (get known k)
      (let [fields (into {} (map (fn [f] [(keyword (:name f)) (eval-expr env (:value f))])) fields)
            {:keys [current task resumed]} @(:v env)
            input (cond-> {:variables (update-keys (visible env (eval-scope env)) keyword)
                           :fields fields
                           :execution (execution env)}
                    task (assoc :task task))]
        (throw (ex-info "invoke"
                        {::expr/invoke (cond-> {:kind :handler :name nm :input input :site s}
                                         current (assoc :step-id current)
                                         (and current (= current resumed) (= s [current :task]))
                                         (assoc :resumed? true))}))))))

(defn- connector!
  "Response of the connector at this site, asking the shell for it when not yet known."
  [env {:keys [connector-id inputs]}]
  (let [input (into {} (map (fn [[n t]] [n (expr/value->plain t)])) (eval-inputs env inputs))
        s (site env)
        known (get-in env [:ctx :invoked s])
        k [:connector connector-id]]
    (if (contains? known k)
      (get known k)
      (let [{:keys [current resumed]} @(:v env)]
        (throw (ex-info "invoke"
                        {::expr/invoke (cond-> {:kind :connector :step-id current :id connector-id
                                                :input input :site s}
                                         (= current resumed) (assoc :resumed? true))}))))))

(defn- run-connector!
  "Calls the connector, then evaluates its output parameters over the response."
  [env {:keys [outputs] :as impl}]
  (let [{:keys [statusCode response headers]} (connector! env impl)]
    (vswap! (:v env) assoc :extra {"statusCode" statusCode "response" response "headers" headers})
    (try (doseq [[n t l] (eval-outputs env outputs)] (put! env (eval-scope env) n t l))
         (finally (vswap! (:v env) dissoc :extra)))))

(defn- delegate-name
  [env {:keys [kind expr] :as impl}]
  (if (= :class kind)
    (:class impl)
    (let [[_ n] (re-matches #"\s*[$#]\{\s*([A-Za-z_]\w*)\s*\}\s*" (nth expr 2))]
      (if (and n (not (contains? (visible env (eval-scope env)) n)))
        n
        (let [v (eval-expr env expr)]
          (if (string? v)
            v
            (throw (ex-info "delegate expression does not name a handler"
                            {::expr/error "delegate expression does not name a handler"}))))))))

(defn- at-site
  "Runs f with the token (or nil), site, event and scope (or nil) that expressions see."
  [env tid s event scope f]
  (let [ks [:current :site :event :es :thrown]
        saved (select-keys @(:v env) ks)]
    (vswap! (:v env) assoc :current tid :site s :event event :es scope :thrown nil)
    (try (f)
         (finally (vswap! (:v env) #(merge (apply dissoc % ks) saved))))))

;; a failing listener fails the command: the step it belongs to may already be gone
(defn- run-listener!
  [env {{:keys [kind] :as impl} :impl fields :fields}]
  (try
    (case kind
      :expression (eval-expr env (:expr impl) :listener)
      :script (when-not (:noop? impl)
                (when (or (:resource impl) (not= :feel (:language impl)))
                  (throw (ex-info "script" {::expr/error "only inline FEEL scripts are supported"})))
                (eval-expr env [:el/raw :feel (str/trim (:text impl))] :listener))
      (let [r (handler! env (delegate-name env impl) fields)]
        (when (:bpmn-error r)
          (fail! :engine/listener-failed "BPMN errors from listeners are not supported"))
        (doseq [[n t] (sort-by key (typed (:variables r)))] (put! env (eval-scope env) n t))))
    (when (:thrown @(:v env))
      (fail! :engine/listener-failed "BPMN errors from listeners are not supported"))
    (catch clojure.lang.ExceptionInfo ex
      (if-let [m (::expr/error (ex-data ex))]
        (fail! :engine/listener-failed (str "listener failed: " m))
        (throw ex)))))

(defn- listen!
  "Runs the listeners for `event`; `at` is [token-or-nil scope-or-nil], `place` keys the site."
  [env listeners event [tid scope] place]
  (when-not (:skip-listeners? @(:v env))
    (doseq [[i l] (map-indexed vector listeners)
            :when (= event (:event l))]
      (at-site env tid [place event i] event scope #(run-listener! env l)))))

(defn- element-listen!
  [env tid event]
  (when-let [e (elem env (:process-step (token env tid)))]
    (listen! env (:execution-listeners e) event [tid nil] tid)))

(defn- task-object
  "What expressions and handlers see as `task`."
  [env tid task-id event]
  (let [{{:keys [due follow-up] :as t} :task} (:waiting (token env tid))]
    {:id (str task-id) :task-definition-key (:process-step (token env tid)) :event-name event
     :name (:name t) :description (:description t) :assignee (:assignee t) :owner (:owner t)
     :priority (:priority t) :due-date (some-> due Instant/parse)
     :follow-up-date (some-> follow-up Instant/parse)}))

(defn- task-listen!
  "listener-id picks one timeout listener."
  [env tid task-id event & [listener-id]]
  (let [ls (cond->> (:task-listeners (elem env (:process-step (token env tid))))
             listener-id (filterv #(= listener-id (:id %))))]
    (vswap! (:v env) assoc :task (task-object env tid task-id event))
    (try (listen! env ls event [tid nil] [tid :task-listener])
         (finally (vswap! (:v env) dissoc :task)))))

(defn- process-listen!
  [env event]
  (listen! env (get-in env [:model :execution-listeners]) event [nil (run-id env)] :process))

;;; reachability

(defn- link-target
  "A link throw stands for the link catch of the same name in its scope."
  [env id]
  (let [e (elem env id)]
    (if (and (= :intermediate-throw-event (:type e)) (= :link (get-in e [:event :kind])))
      (some (fn [c] (when (and (= :intermediate-catch-event (:type c)) (= (:scope e) (:scope c))
                               (= (get-in e [:event :name]) (get-in c [:event :name])))
                      (:id c)))
            (vals (get-in env [:model :elements])))
      id)))

(defn- reachable?
  [env from to]
  (loop [todo [from] seen #{}]
    (cond
      (empty? todo) false
      :else
      (let [x (peek todo) todo (pop todo)]
        (cond
          (= x to) true
          (seen x) (recur todo seen)
          :else (recur (into todo (map #(link-target env (get-in env [:model :flows % :to]))) (:out (elem env x)))
                       (conj seen x)))))))

(defn- can-reach-join?
  [env j-id]
  (let [s (st env)
        jt (get-in s [:tokens j-id])
        target (:process-step jt)]
    (some (fn [[id t]]
            (and (not= id j-id)
                 (not (:thrown-by t))
                 (= (:scope t) (:scope jt))
                 (not (contains? (:joins s) id))
                 ;; a token at the gateway itself is the join token; others must travel on
                 (some #(reachable? env % target)
                       (map #(link-target env (get-in env [:model :flows % :to]))
                            (:out (elem env (:process-step t)))))))
          (:tokens s))))

(defn- join-ready?
  [env j-id e]
  (let [j (get-in (st env) [:joins j-id])]
    (and j
         (case (:type e)
           :parallel-gateway (>= (count (:arrived j)) (count (:in e)))
           :inclusive-gateway (and (seq (:arrived j))
                                   (or (>= (count (:arrived j)) (count (:in e)))
                                       (not (can-reach-join? env j-id))))))))

;;; flow selection

(defn- select-flows
  [env e]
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

(defn- start-token!
  [env step scope & [extra]]
  (let [id (new-id env)]
    (emit! env :step/started (merge {:step-id id :process-step step :scope scope} extra))
    id))

(defn- find-join-token
  [env step scope]
  (some (fn [[id t]] (when (and (= step (:process-step t)) (= scope (:scope t))
                                (contains? (:joins (st env)) id)
                                (not= :after (get-in t [:waiting :phase])))
                       id))
        (:tokens (st env))))

(defn- arrive!
  [env flow from scope]
  (let [to (link-target env (:to flow))
        e (elem env to)
        src (elem env (:from flow))
        language (when (and (:condition flow) (not= :parallel-gateway (:type src))
                            (not= (:default src) (:id flow)))
                   (expr/language (:ctx env) (:condition flow)))
        taken (fn [id] (emit! env :flow/taken (cond-> {:flow-id (:id flow) :from-step from :to-step id}
                                                language (assoc :language language))))]
    (listen! env (:execution-listeners flow) "take" [nil scope] [from to (:id flow)])
    (if (join? e)
      (if-let [j (find-join-token env to scope)]
        (do (taken j) j)
        (let [id (start-token! env to scope)] (taken id) id))
      (let [id (new-id env)]
        (taken id)
        (emit! env :step/started {:step-id id :process-step to :scope scope})
        id))))

(declare raise-error! leave! guarded boundary? esp-start? armed? gateway-child? out-scope cancel-boundaries!
         end-of-path! cancelling! instance-ended! retry-cycle-text dispatch-conditions! handler-done!
         record-completion! preserved? forget! esp-starts fire-boundary!
         run-element!)

(defn- async-wait?
  [t]
  (= :async (get-in t [:waiting :kind])))

(defn- after-wait?
  [t]
  (and (async-wait? t) (= :after (get-in t [:waiting :phase]))))

(defn- job-priority
  [env e]
  (if-let [x (or (:job-priority e) (get-in env [:model :model/job-priority]))]
    (let [p (eval-expr env x)]
      (or (if (integer? p) (long p) (parse-long (str/trim (str p))))
          (throw (ex-info "job priority is not a number" {::expr/error "job priority is not a number"}))))
    0))

(defn- task-priority
  [env e]
  (if-let [x (or (get-in e [:impl :priority]) (get-in env [:model :model/task-priority]))]
    (let [p (eval-expr env x)]
      (or (if (integer? p) (long p) (parse-long (str/trim (str p))))
          (throw (ex-info "task priority is not a number" {::expr/error "task priority is not a number"}))))
    0))

(defn- initial-retries
  [env tid e]
  (timer/initial-retries (retry-cycle-text env tid e)))

(defn- job!
  [env tid e kind data]
  (let [retries (initial-retries env tid e)
        {:keys [suspended priority]}
        (get-in env [:ctx :job-overrides (jobdef/id (:definition/id (st env)) (:id e)
                                                    (jobdef/variant kind (:phase data)
                                                                    (:listener data)))])]
    (emit! env :job/created
           (cond-> (merge {:job-id (new-id env) :step-id tid :process-step (:id e) :kind kind
                           :retries retries
                           :priority (or priority (job-priority env e))
                           :exclusive (:exclusive? e true)}
                          data)
             suspended (assoc :suspended true)))))

(defn- async-after!
  "Park token tid behind an async-after job; a boundary or gateway branch token is replaced by one
   outside the guarded step, so that the caller can cancel it."
  [env tid tok e flows]
  (if-let [body (:mi-body e)]
    (let [keep? #{"loopCounter" (get-in (elem env body) [:multi-instance :element-variable])}]
      (when-not (preserved? env tid)
        (doseq [n (sort (remove keep? (keys (get-in @(:v env) [:vs tid]))))] (drop-var! env tid n))))
    (when-not (preserved? env tid) (drop-scope-vars! env tid)))
  (cancel-boundaries! env tid)
  (let [tid (if (or (boundary? env tok) (gateway-child? env tok))
              (let [scope (out-scope env tok)]
                (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
                (start-token! env (:process-step tok) scope))
              tid)
        scope (:scope (token env tid))]
    ;; as in Camunda, each flow taken is a job of its own
    (doseq [[i fs] (map-indexed vector (if (seq flows) (map vector flows) [nil]))]
      (let [tid (if (zero? i) tid (start-token! env (:process-step tok) scope))]
        (job! env tid e :async (cond-> {:phase :after} fs (assoc :flows (mapv :id fs))))))))

(defn- finish-step!
  "Complete the token and follow flows from scope `to`."
  [env tid tok to flows]
  (cond
    (:thrown-by tok) (handler-done! env tid tok)
    (:mi-body (elem env (:process-step tok))) (instance-ended! env tid tok)
    :else (do (when-not (preserved? env tid) (drop-scope-vars! env tid))
              (cancel-boundaries! env tid)
              (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
              (if (empty? flows)
                (end-of-path! env to)
                (enqueue-front! env (mapv #(arrive! env % tid to) flows))))))

(defn- end-of-path!
  [env scope]
  (when (and (not= scope (:run/id (st env)))
             (token env scope)
             (not-any? #(and (= scope (:scope %)) (not (armed? env %))) (vals (:tokens (st env)))))
    (leave! env scope)))

(defn- cancel-token!
  [env id reason]
  (when-let [t (token env id)]
    (cancelling! env id)
    (forget! env id t)
    (drop-scope-vars! env id)
    (emit! env :step/cancelled {:step-id id :process-step (:process-step t) :reason reason})))

(defn- cancel-boundaries!
  [env tid]
  (doseq [id (->> (:tokens (st env))
                  (filter (fn [[_ t]] (and (= tid (:scope t)) (armed? env t))))
                  (map key) (sort-by str))]
    (cancel-token! env id :canceled)))

(defn- leave!
  "Evaluate output mappings, select the flows (in the parent scope; selection fails before any
   token moves, though outputs already written stay), drop the step's local variables, complete
   the token and follow the flows."
  [env tid & [park?]]
  (let [tok (token env tid)
        e (elem env (:process-step tok))]
    (vswap! (:v env) assoc :current tid)
    (guarded
     env tid
     (fn []
       (when (boundary? env tok) (element-listen! env tid "start"))
       (element-listen! env tid "end")
       (vswap! (:v env) update :ended conj tid)
       (write-outputs! env tok e)
       (record-completion! env tid tok e)
       ;; conditions after a multi-instance body still see its nrOf... variables
       (let [sc (if (= :multi-instance-body (:type e)) tid (:scope tok))
             flows (with-es env sc (fn [] (select-flows env e)))]
         (if (or park? (:async-after? e))
           (async-after! env tid tok e flows)
           (finish-step! env tid tok (out-scope env tok) flows)))))))

(defn- depth
  [state scope]
  (loop [s scope n 0] (if-let [p (get-in state [:scopes s :parent])] (recur p (inc n)) n)))

(defn- within?
  [state scope root]
  (loop [s scope] (cond (nil? s) false (= s root) true :else (recur (get-in state [:scopes s :parent])))))

(defn- cancel-scope!
  [env root reason & [keep?]]
  (let [s (st env)]
    (doseq [[id t] (->> (:tokens s)
                        (filter (fn [[id t]] (and (within? s (:scope t) root) (not (and keep? (keep? id t))))))
                        (sort-by (fn [[id t]] [(- (depth s (:scope t))) (str id)])))]
      (cancelling! env id)
      (forget! env id t)
      (drop-scope-vars! env id)
      (emit! env :step/cancelled {:step-id id :process-step (:process-step t) :reason reason}))))

(defn- interrupt-listeners!
  "Runs the listeners of the activity of token root, and of all inside it, ahead of its
   cancellation; with outputs?, a modification, also their output mappings."
  [env root & [outputs?]]
  (let [s (st env)]
    (doseq [id (concat (->> (:tokens s)
                            (filter (fn [[_ t]] (within? s (:scope t) root)))
                            (sort-by (fn [[id t]] [(- (depth s (:scope t))) (str id)]))
                            (map key))
                       [root])
            :when (token env id)]
      (let [tok (token env id)]
        (cancelling! env id)
        (when (and outputs? (not (armed? env tok)) (not (:records tok)) (not (async-wait? tok)))
          (write-outputs! env tok (elem env (:process-step tok)))))
      (vswap! (:v env) update :ended conj id))))

(declare throw-from! throw-compensation! throw-signal! cancel-end!)

(defn- end-step!
  [env tid e]
  (let [tok (token env tid)]
    (drop-scope-vars! env tid)
    (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
    (when (= :terminate (get-in e [:event :kind]))
      (cancel-scope! env (:scope tok) :terminated))
    (end-of-path! env (:scope tok))))

(defn- finish-end!
  [env tid e]
  ;; a caught interrupting throw has cancelled this token
  (when (token env tid)
    (if (:async-after? e)
      (async-after! env tid (token env tid) e nil)
      (end-step! env tid e))))

(defn- end!
  [env tid e]
  (let [tok (token env tid)
        kind (get-in e [:event :kind])]
    (element-listen! env tid "end")
    (vswap! (:v env) update :ended conj tid)
    (write-outputs! env tok e)
    (when (#{:error :escalation} kind)
      (throw-from! env (:scope tok) kind (get-in e [:event :code]) (get-in e [:event :message])))
    (when (= :signal kind) (throw-signal! env tid e))
    ;; the signal may have interrupted the thrower
    (when (token env tid)
      (case kind
        :cancel (cancel-end! env tid)
        :compensation (when-not (throw-compensation! env tid e) (finish-end! env tid e))
        (finish-end! env tid e)))))

(defn- start-element
  [env scope-key]
  (->> (vals (get-in env [:model :elements]))
       (filter #(and (= :start-event (:type %)) (= scope-key (:scope %))
                     (= :none (get-in % [:event :kind] :none))))
       (sort-by :loc)
       first))

(defn- initial-element
  "Where a start by key begins: the none start event, else the only start event of the process."
  [env]
  (let [k (get-in env [:model :model/key])
        starts (filter #(and (= :start-event (:type %)) (= k (:scope %)))
                       (vals (get-in env [:model :elements])))]
    (or (start-element env k)
        (when (= 1 (count starts)) (first starts)))))

(defn- enter-scope!
  [env tid e]
  (if-let [s (start-element env (:id e))]
    (enqueue-front! env [(start-token! env (:id s) tid)])
    (throw (ex-info "subprocess has no none start event" {::expr/error "subprocess has no none start event"}))))

;;; multi-instance

(defn- expr-fail
  [msg]
  (throw (ex-info msg {::expr/error msg})))

(defn- loop-collection
  [env {[kind x :as c] :collection}]
  (let [v (if (and (= :el/lit kind) (string? x))
            (get (visible env (eval-scope env)) x)
            (eval-expr env c))]
    (if (or (sequential? v) (instance? java.util.Collection v))
      (vec v)
      (expr-fail "multi-instance collection is not a collection"))))

(defn- instance-count
  [env {:keys [cardinality] :as spec}]
  (let [n (if cardinality
            (let [v (eval-expr env cardinality)]
              (cond (number? v) (long v)
                    (string? v) (parse-long (str/trim v))))
            (count (loop-collection env spec)))]
    (if (and n (not (neg? n)))
      n
      (expr-fail "number of multi-instance instances must be a non-negative number"))))

(defn- counter
  [env scope n]
  (long (or (get-in @(:v env) [:vs scope n :value :value])
            (expr-fail (str "multi-instance variable " n " is missing")))))

;; as in Camunda, conditional events see the loop counters being written
(defn- set-counter!
  [env scope n x]
  (put-local! env scope n (expr/->value x)))

(defn- start-instances!
  [env tid {{:keys [sequential?] :as spec} :multi-instance}]
  (let [n (instance-count env spec)]
    (if (zero? n)
      (leave! env tid)
      (let [started (if sequential? 1 n)]
        (set-counter! env tid "nrOfInstances" n)
        (set-counter! env tid "nrOfCompletedInstances" 0)
        (set-counter! env tid "nrOfActiveInstances" started)
        (enqueue-front! env (mapv (fn [i] [:instance tid i]) (range started)))))))

(defn- start-instance!
  "The new token, or nil when the body is gone or its element cannot be evaluated."
  [env body i]
  (when-let [tok (token env body)]
    (let [{:keys [inner] {:keys [element-variable collection] :as spec} :multi-instance}
          (elem env (:process-step tok))
          tid (volatile! nil)]
      (vswap! (:v env) assoc :current body)
      (guarded
       env body
       (fn []
         (let [item (when (and element-variable collection)
                      (vswap! (:v env) assoc :extra {"loopCounter" i})
                      (try (let [c (loop-collection env spec)]
                             (when-not (< i (count c))
                               (expr-fail "multi-instance collection has too few elements"))
                             [(expr/->value (nth c i))])
                           (finally (vswap! (:v env) dissoc :extra))))]
           (vreset! tid (start-token! env inner body))
           (let [sc (if (:sequential? spec) body @tid)]
             (set-counter! env sc "loopCounter" i)
             (when item (quietly env #(put-local! env sc element-variable (first item))))))))
      @tid)))

(defn- instance-ended!
  "Counts the instance, then leaves the body, or starts the next one of a sequential loop."
  [env tid tok]
  (let [body (:scope tok)
        {{:keys [sequential? completion-condition]} :multi-instance} (elem env (:process-step (token env body)))
        n (counter env body "nrOfInstances")
        done (inc (counter env body "nrOfCompletedInstances"))
        active (cond-> (counter env body "nrOfActiveInstances") (not sequential?) dec)
        i (counter env (if sequential? body tid) "loopCounter")
        ;; handlers do not see the loop variables of one instance
        _ (when (preserved? env tid)
            (doseq [v ["loopCounter" (get-in (elem env (:process-step (token env body)))
                                             [:multi-instance :element-variable])]
                    :when v]
              (drop-var! env tid v)))
        met? (when completion-condition
               (at-site env tid [tid :completion] nil nil
                        (fn []
                          (vswap! (:v env) assoc :extra {"nrOfInstances" n
                                                         "nrOfCompletedInstances" done
                                                         "nrOfActiveInstances" active})
                          (try (eval-cond env completion-condition)
                               (finally (vswap! (:v env) dissoc :extra))))))]
    (set-counter! env body "nrOfCompletedInstances" done)
    (when-not sequential? (set-counter! env body "nrOfActiveInstances" active))
    (when-not (preserved? env tid) (drop-scope-vars! env tid))
    (cancel-boundaries! env tid)
    (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
    (cond
      (or met? (if sequential? (>= (inc i) n) (or (>= done n) (zero? active))))
      ;; the body's boundary events are still armed for the last counter writes
      (do (dispatch-conditions! env)
          (when (token env body)
            (cancel-scope! env body :canceled)
            (leave! env body)))
      sequential? (enqueue-front! env [[:instance body (inc i)]]))))

;;; compensation

(defn- subscriptions
  "Compensation subscriptions owned by scope, oldest first."
  [env scope]
  (filterv #(= scope (:scope %)) (:compensations (st env))))

(defn- preserved?
  [env tid]
  (boolean (some #(= tid (:holder %)) (:compensations (st env)))))

(defn- unsubscribe!
  [env {:keys [id]}]
  (emit! env :compensation/removed {:subscription-id id}))

(defn- discard!
  "Drop the subscriptions of scope, and what completed scopes among them still hold."
  [env scope]
  (doseq [{:keys [holder] :as r} (subscriptions env scope)]
    (unsubscribe! env r)
    (when holder
      (discard! env holder)
      (drop-scope-vars! env holder))))

(defn- forget!
  [env tid tok]
  (discard! env tid)
  (when-let [old (:records tok)]
    (discard! env old)
    (drop-scope-vars! env old)))

(defn- compensation-handler
  "Element run to compensate activity e, or nil."
  [env e]
  (when-let [h (some #(when (and (= :boundary-event (:type %)) (= (:id e) (:attached-to %))
                                 (= :compensation (get-in % [:event :kind])))
                        (:handler %))
                     (vals (get-in env [:model :elements])))]
    (or (:mi-body (elem env h)) h)))

(defn- compensation-es
  "Start event of the compensation event subprocess of scope-key, or nil."
  [env scope-key]
  (some #(when (= :compensation (get-in % [:event :kind])) %) (esp-starts env scope-key)))

(def ^:private scope-types #{:sub-process :transaction :event-sub-process :multi-instance-body})

(defn- record-completion!
  [env tid tok e]
  (when-not (or (:thrown-by tok) (:records tok))
    (let [owner (out-scope env tok)
          subscribe! (fn [step holder]
                       (emit! env :compensation/subscribed
                              (cond-> {:subscription-id (new-id env) :scope-id owner
                                       :activity (:id e) :process-step step}
                                holder (assoc :holder holder))))]
      (when (scope-types (:type e))
        (let [es (compensation-es env (:id e))]
          (when (or es (seq (subscriptions env tid)))
            (subscribe! (if es (:scope es) (:id e)) tid))))
      ;; newest, so that it runs ahead of what the scope holds
      (when-let [h (compensation-handler env e)]
        (subscribe! h nil)))))

(defn- own-scopes
  "The event subprocesses between a throw in scope and the scope it acts for."
  [env scope acting]
  (take-while #(not= % acting) (iterate #(:scope (token env %)) scope)))

(defn- start-handler!
  "Token in scope for subscription r, waited for by thrower."
  [env thrower scope {:keys [activity process-step holder]}]
  (if holder
    (let [id (start-token! env activity scope {:thrown-by thrower :records holder})]
      (quietly env #(doseq [[n {:keys [value]}] (sort-by key (get-in @(:v env) [:vs holder]))]
                      (put-local! env id n value)
                      (drop-var! env holder n)))
      id)
    (start-token! env process-step scope {:thrown-by thrower})))

(defn- compensate!
  "Start the handlers of rs in (scope-of r), newest first; handlers that are scopes run after the
   plain ones, the last found first. True when thrower has to wait."
  [env thrower scope-of rs]
  (when (seq rs)
    (doseq [r rs] (unsubscribe! env r))
    (let [scoped? (fn [{:keys [activity process-step holder]}]
                    (if holder
                      (not= activity process-step)
                      (contains? scope-types (:type (elem env process-step)))))
          started (mapv (fn [r] [(scoped? r) (start-handler! env thrower (scope-of r) r)]) (rseq (vec rs)))]
      (enqueue-front! env (mapv (fn [[_ id]] [:compensate id])
                                (concat (remove first started) (reverse (filter first started))))))
    true))

(defn- acting-scope
  "The scope a throw in scope acts for: an event subprocess stands for the one around it."
  [env scope]
  (let [tok (token env scope)]
    (if (and tok
             (not (:records tok))
             (= :event-sub-process (:type (elem env (:process-step tok)))))
      (recur env (:scope tok))
      scope)))

(defn- throw-compensation!
  [env tid e]
  (let [from (:scope (token env tid))
        scope (acting-scope env from)
        owner (or (:records (token env scope)) scope)
        own (set (own-scopes env from scope))
        a (get-in e [:event :activity-ref])
        activities (when a #{a (:mi-body (elem env a))})]
    (compensate! env tid #(if (own (:scope %)) (:scope %) scope)
                 (cond->> (filterv #(or (= owner (:scope %)) (own (:scope %))) (:compensations (st env)))
                   a (filterv #(activities (:activity %)))))))

(defn- leave-transaction!
  "The cancel end tid has compensated: follow the cancel boundary, cancelling the transaction (the
   whole body of a multi-instance one)."
  [env tid]
  (let [{:keys [scope process-step]} (token env tid)
        holder (if (:mi-body (elem env (:process-step (token env scope))))
                 (:scope (token env scope))
                 scope)
        host (:process-step (token env holder))
        be (some #(when (and (= :boundary-event (:type %)) (= host (:attached-to %))
                             (= :cancel (get-in % [:event :kind])))
                    %)
                 (vals (get-in env [:model :elements])))]
    (when-not be
      (fail! :engine/no-cancel-boundary (str "no cancel boundary event for cancel end event " process-step)))
    (drop-scope-vars! env tid)
    (emit! env :step/completed {:step-id tid :process-step process-step})
    (fire-boundary! env (start-token! env (:id be) holder) be nil :canceled)))

(defn- cancel-end!
  [env tid]
  (let [{tx :scope} (token env tid)
        rs (subscriptions env tx)]
    (cancel-scope! env tx :canceled (fn [id _] (= id tid)))
    (when-not (compensate! env tid (constantly tx) rs)
      (leave-transaction! env tid))))

(defn- resume-thrower!
  [env tid]
  (when-let [tok (token env tid)]
    (let [e (elem env (:process-step tok))]
      (vswap! (:v env) assoc :current tid)
      (cond
        (:records tok) (handler-done! env tid tok)
        (not= :end-event (:type e)) (leave! env tid)
        (= :cancel (get-in e [:event :kind])) (leave-transaction! env tid)
        :else (finish-end! env tid e)))))

(defn- handler-done!
  [env tid {:keys [thrown-by process-step] :as tok}]
  (forget! env tid tok)
  (drop-scope-vars! env tid)
  (cancel-boundaries! env tid)
  (emit! env :step/completed {:step-id tid :process-step process-step})
  (when-not (some #(= thrown-by (:thrown-by %)) (vals (:tokens (st env))))
    (resume-thrower! env thrown-by)))

(defn- run-handler!
  "Run a started handler. Returns nil."
  [env tid]
  (when-let [{:keys [records] :as tok} (token env tid)]
    (let [e (elem env (:process-step tok))]
      (vswap! (:v env) assoc :current tid)
      (guarded
       env tid
       (fn []
         (if records
           (if-let [se (compensation-es env (:id e))]
             (run-handler! env (start-token! env (:scope se) tid {:thrown-by tid}))
             (when-not (compensate! env tid (constantly tid) (subscriptions env records))
               (handler-done! env tid tok)))
           (run-element! env tid tok e))))))
  nil)

;;; wait states

(defn- boundary?
  "Armed boundary token: held by the step it is attached to."
  [env tok]
  (let [e (elem env (:process-step tok))]
    (and (= :boundary-event (:type e))
         (= (:attached-to e) (:process-step (token env (:scope tok)))))))

(defn- esp-start?
  "Armed event subprocess start token: held by the scope that contains the event subprocess."
  [env tok]
  (let [e (elem env (:process-step tok))
        p (elem env (:scope e))]
    (and (= :start-event (:type e))
         (= :event-sub-process (:type p))
         (not= (:id p) (:process-step (token env (:scope tok)))))))

(defn- armed?
  [env tok]
  (or (boundary? env tok) (esp-start? env tok)))

(defn- gateway-child?
  [env tok]
  (some->> (token env (:scope tok)) :process-step (elem env) :type (= :event-based-gateway)))

(defn- out-scope
  "Scope that the flows leaving a token belong to: boundary events and gateway branches live in
   the scope of what they guard."
  [env tok]
  (if (or (boundary? env tok) (gateway-child? env tok))
    (get-in (st env) [:scopes (:scope tok) :parent])
    (:scope tok)))

(defn- sub!
  [env tid kind nm key]
  (emit! env :subscription/opened
         (cond-> {:subscription-id (new-id env) :step-id tid :kind kind}
           nm (assoc :name (str (eval-expr env nm)))
           key (assoc :correlation-key (str (eval-expr env key))))))

(defn- timer-job!
  [env tid e ev]
  (let [[k x] (some (fn [k] (when-let [x (get ev k)] [k x])) [:duration :date :cycle])
        _ (when-not k (throw (ex-info "timer event has no definition"
                                      {::expr/error "timer event has no definition"})))
        {:keys [due repeat]}
        (try (timer/arm k (eval-expr env x) (get-in env [:ctx :now]))
             (catch clojure.lang.ExceptionInfo ex
               (if-let [m (::timer/error (ex-data ex))] (throw (ex-info m {::expr/error m})) (throw ex))))
        ;; only non-interrupting boundary and event subprocess timers repeat
        repeat (when (and (armed? env (token env tid)) (false? (:interrupting? e))) repeat)]
    (job! env tid e :timer (cond-> {:due due} repeat (assoc :repeat repeat)))))

(defn- holds?
  "A conditional that cannot be evaluated, e.g. over a missing variable, is false."
  [env tid e]
  (vswap! (:v env) assoc :current tid)
  (try (boolean (eval-cond env (get-in e [:event :condition])))
       (catch clojure.lang.ExceptionInfo ex
         (if (::expr/error (ex-data ex)) false (throw ex)))))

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
                       (and (not (armed? env (token env tid))) (holds? env tid e)))
      :timer (do (timer-job! env tid e ev) false)
      false)))

(def ^:private armable-boundary #{:message :signal :timer :conditional :error :escalation})
(def ^:private attachable #{:user-task :receive-task :service-task :send-task :business-rule-task
                            :manual-task :task :call-activity :sub-process :transaction :multi-instance-body})

(defn- interrupting?
  [e]
  (not (false? (:interrupting? e))))

(defn- check-conditions!
  "Evaluate newly armed conditionals, interrupting ones first."
  [env armed]
  (enqueue-front! env (->> armed
                           (filter (fn [[_ e]] (= :conditional (get-in e [:event :kind]))))
                           (sort-by (fn [[_ e]] (if (interrupting? e) 0 1)))
                           (map (fn [[id _]] [:condition id])))))

(defn- arm!
  [env scope elements]
  (check-conditions! env (mapv (fn [e]
                                 (let [id (start-token! env (:id e) scope)]
                                   (arm-wait! env id e)
                                   [id e]))
                               (sort-by :loc elements))))

(defn- arm-boundaries!
  [env tid e]
  (arm! env tid (->> (vals (get-in env [:model :elements]))
                     (filter #(and (= :boundary-event (:type %)) (= (:id e) (:attached-to %))
                                   (armable-boundary (get-in % [:event :kind])))))))

(defn- esp-starts
  "Start events of the event subprocesses directly in scope-key."
  [env scope-key]
  (let [elements (get-in env [:model :elements])]
    (->> (vals elements)
         (filter #(and (= :start-event (:type %))
                       (let [p (get elements (:scope %))]
                         (and (= :event-sub-process (:type p)) (= scope-key (:scope p)))))))))

(defn- arm-event-subprocesses!
  [env scope scope-key]
  (arm! env scope (filter #(#{:message :signal :timer :conditional} (get-in % [:event :kind]))
                          (esp-starts env scope-key))))

(declare trigger!)

(defn- open-gateway!
  [env gid e]
  (let [kids (mapv (fn [f] (let [id (arrive! env (get-in env [:model :flows f]) gid gid)]
                             [id (elem env (:process-step (token env id)))]))
                   (:out e))
        now? (filterv (fn [[id ce]] (when (#{:intermediate-catch-event :receive-task} (:type ce))
                                      (arm-wait! env id ce)))
                      kids)]
    (when-let [[id] (first now?)] (trigger! env id nil))))

(def ^:private external-activity-types
  {:send-task "sendTask" :business-rule-task "businessRuleTask"
   :intermediate-throw-event "intermediateMessageThrowEvent" :end-event "messageEndEvent"})

(defn- external-task!
  [env tid e]
  (emit! env :job/created
         (cond-> {:job-id (new-id env) :step-id tid :kind :external-task
                  :priority (task-priority env e)}
           (get-in e [:impl :topic])
           (assoc :topic (str (eval-expr env (get-in e [:impl :topic]))))
           (external-activity-types (:type e))
           (assoc :activity-type (external-activity-types (:type e))))))

(defn- delegate!
  "Runs the class, delegate expression, expression or connector of e, then leaves or throws its
   BPMN error."
  [env tid {:keys [impl] :as e}]
  (let [error (at-site
               env tid [tid :task] nil nil
               (fn []
                 (case (:kind impl)
                   :connector (do (run-connector! env impl)
                                  (:thrown @(:v env)))
                   :expression
                   (let [v (eval-expr env (:expr impl))]
                     (when-let [rv (:result-variable e)]
                       (put! env (eval-scope env) rv (expr/->value v)
                             (expr/language (:ctx env) (:expr impl))))
                     (:thrown @(:v env)))
                   (let [r (handler! env (delegate-name env impl) (:fields e))]
                     (doseq [[n t] (sort-by key (typed (:variables r)))]
                       (put! env (eval-scope env) n t))
                     (:bpmn-error r)))))]
    (vswap! (:v env) assoc :current tid)
    (if error
      (raise-error! env tid (:code error) (:message error))
      (leave! env tid))))

(defn- decision!
  "Rows of the referenced decision, asking the shell for them when not yet known."
  [env {:keys [decision-ref binding version version-tag]}]
  (let [s (site env)
        k [:decision]
        known (get-in env [:ctx :invoked s])]
    (if (contains? known k)
      (get known k)
      (let [text (fn [x] (when x (some-> (eval-expr env x) str)))
            ref (cond-> {:key (text decision-ref) :binding (or binding "latest")}
                  version (assoc :version (text version))
                  version-tag (assoc :version-tag (text version-tag)))]
        (throw (ex-info "invoke"
                        {::expr/invoke {:kind :decision :step-id (:current @(:v env)) :decision ref
                                        :variables (visible env (eval-scope env)) :site s}}))))))

(defn- rule-task!
  "Business rule task with a decisionRef. Output mappings see the rows as decisionResult."
  [env tid {:keys [impl result-variable] :as e}]
  (at-site
   env tid [tid :task] nil nil
   (fn []
     (let [{:keys [result error] :as evaluation} (decision! env impl)
           fail (fn [msg] (throw (ex-info msg {::expr/error msg})))]
       (when error (fail error))
       (when-not (str/blank? result-variable)
         (when (= "decisionResult" result-variable)
           (fail "decisionResult cannot be used as result variable"))
         (put! env (eval-scope env) result-variable
               (try (dmn-eval/map-result (:map-decision-result impl) result)
                    (catch clojure.lang.ExceptionInfo ex
                      (if (= :dmn/error (:type (ex-data ex))) (fail (ex-message ex)) (throw ex))))))
       (vswap! (:v env) assoc :extra {"decisionResult" (dmn-eval/plain-rows result)})
       (doseq [[id data] (dmn-eval/history evaluation #(new-id env)
                                           {:step-id tid :process-step (:id e)})]
         (emit! env :decision/evaluated data id)))))
  (try (leave! env tid)
       (finally (vswap! (:v env) dissoc :extra))))

(defn- run-impl!
  [env tid e]
  (case (get-in e [:impl :kind])
    :external (external-task! env tid e)
    (:class :delegate-expression :expression :connector) (delegate! env tid e)
    :dmn (rule-task! env tid e)
    nil))

(defn- message-impl?
  [e]
  (and (:impl e) (= :message (get-in e [:event :kind]))))

(defn- typed-visible
  [env scope]
  (into {} (mapcat (fn [sc] (map (fn [[k v]] [k (:value v)]) (get-in @(:v env) [:vs sc]))))
        (reverse (chain env scope))))

(defn- typed-local
  [env scope]
  (update-vals (get-in @(:v env) [:vs scope] {}) :value))

(def ^:private null-value {:type :null :value nil})

(defn- in-variables
  [env tid mappings]
  (reduce (fn [acc {:keys [all? local? source source-expression target]}]
            (let [from (if local?
                         (typed-local env tid)
                         (typed-visible env (nearest-scope env tid)))]
              (cond
                all? (merge acc from)
                source-expression (assoc acc target (expr/->value (eval-expr env source-expression)))
                :else (assoc acc target (get from source null-value)))))
          {} mappings))

(defn- call!
  [env tid e]
  (let [{:keys [called-element binding version version-tag business-key in]} (:call e)
        text (fn [x] (when x (some-> (eval-expr env x) str)))
        call (cond-> {:step-id tid
                      :run-id (new-id env)
                      :key (text called-element)
                      :binding (or binding "latest")
                      :variables (in-variables env tid in)}
               version (assoc :version (text version))
               version-tag (assoc :version-tag (text version-tag))
               business-key (assoc :business-key (text business-key)))]
    (emit! env :call/started {:step-id tid :process-step (:id e) :called-run-id (:run-id call)})
    (vswap! (:v env) update :calls (fnil conj []) call)))

(defn- instant-of
  "A due or follow-up date: a date, or a duration from now."
  [env x]
  (when x
    (let [v (eval-expr env x)]
      (when-not (str/blank? (str v))
        (try (if (and (string? v) (str/starts-with? v "P"))
               (:due (timer/arm :duration v (get-in env [:ctx :now])))
               (timer/->instant v))
             (catch clojure.lang.ExceptionInfo ex
               (if-let [m (::timer/error (ex-data ex))] (throw (ex-info m {::expr/error m})) (throw ex))))))))

(defn- names-of
  "Candidate users or groups: a collection, or comma separated text."
  [env x]
  (when x
    (let [v (eval-expr env x)]
      (->> (cond (nil? v) []
                 (string? v) (str/split v #",")
                 (coll? v) v
                 (instance? java.util.Collection v) (seq v)
                 :else [v])
           (map #(str/trim (str %)))
           (remove str/blank?)
           distinct
           vec))))

(defn- task-priority-of
  [env x]
  (let [p (eval-expr env x)]
    (or (if (integer? p) (long p) (parse-long (str/trim (str p))))
        (throw (ex-info "task priority is not a number" {::expr/error "task priority is not a number"})))))

(defn- timeout-job!
  [env tid e {:keys [id] definition :timer}]
  (let [[k x] (some (fn [k] (when-let [x (get definition k)] [k x])) [:duration :date :cycle])
        _ (when-not (and id k)
            (throw (ex-info "a timeout listener needs an id and a timer"
                            {::expr/error "a timeout listener needs an id and a timer"})))
        {:keys [due repeat]}
        (try (timer/arm k (eval-expr env x) (get-in env [:ctx :now]))
             (catch clojure.lang.ExceptionInfo ex
               (if-let [m (::timer/error (ex-data ex))] (throw (ex-info m {::expr/error m})) (throw ex))))]
    (job! env tid e :timer (cond-> {:due due :listener id} repeat (assoc :repeat repeat)))))

(defn- user-task!
  [env tid e]
  (let [{:keys [assignee candidate-users candidate-groups due-date follow-up-date priority form-key
                documentation]} (:user e)
        task-id (new-id env)
        text (fn [x] (when x (not-empty (some-> (eval-expr env x) str))))
        who (text assignee)
        users (names-of env candidate-users)
        groups (names-of env candidate-groups)
        due (instant-of env due-date)
        follow-up (instant-of env follow-up-date)
        priority (when priority (task-priority-of env priority))
        form-key (text form-key)
        description (text documentation)]
    (emit! env :task/created
           (cond-> {:task-id task-id :step-id tid :process-step (:id e)}
             (:name e) (assoc :name (:name e))
             who (assoc :assignee who)
             (seq users) (assoc :candidate-users users)
             (seq groups) (assoc :candidate-groups groups)
             due (assoc :due due)
             follow-up (assoc :follow-up follow-up)
             priority (assoc :priority priority)
             form-key (assoc :form-key form-key)
             description (assoc :description description)))
    (doseq [l (:task-listeners e) :when (= "timeout" (:event l))]
      (timeout-job! env tid e l))
    (task-listen! env tid task-id "create")
    (when who (task-listen! env tid task-id "assignment"))))

(defn- wait!
  [env tid e]
  (case (:type e)
    :call-activity (call! env tid e)
    :user-task (user-task! env tid e)
    (:receive-task :intermediate-catch-event)
    (when (or (= :link (get-in e [:event :kind])) (arm-wait! env tid e)) (leave! env tid))
    (:service-task :send-task :business-rule-task) (run-impl! env tid e)
    nil))

;;; token processing

(defn- run-script!
  [env e]
  (let [{:keys [language text resource]} (:impl e)
        fail #(throw (ex-info % {::expr/error %}))]
    (when (or resource (not= :feel language)) (fail "only inline FEEL scripts are supported"))
    (when (str/blank? text) (fail "script task has no script"))
    (let [x [:el/raw :feel (str/trim text)]
          r (eval-expr env x :script-task)]
      (when-let [rv (:result-variable e)]
        (put! env (eval-scope env) rv (expr/->value r) (expr/language (:ctx env) x))))))

(defn- raise!
  [env tid msg language]
  (vswap! (:v env) update :failed (fnil conj #{}) tid)
  (emit! env :incident/raised (cond-> {:incident-id (new-id env) :step-id tid :kind :expression :message msg}
                                language (assoc :language language))))

(defn- guarded
  [env tid f]
  (try (f)
       (catch clojure.lang.ExceptionInfo ex
         (if-let [msg (::expr/error (ex-data ex))]
           (raise! env tid msg (::expr/language (ex-data ex)))
           (throw ex)))))

(defn- run-element!
  [env tid tok e]
  (start-mappings! env tid e)
  ;; boundary events start when they fire, joins once all have arrived
  (when-not (or (= :boundary-event (:type e)) (and (join? e) (not (join-ready? env tid e))))
    (element-listen! env tid "start"))
  (case (:type e)
    :script-task (do (run-script! env e) (leave! env tid))
    :intermediate-throw-event
    (cond
      (message-impl? e) (run-impl! env tid e)
      (= :compensation (get-in e [:event :kind]))
      (when-not (throw-compensation! env tid e) (leave! env tid))
      (= :signal (get-in e [:event :kind]))
      (do (throw-signal! env tid e)
          (when (token env tid) (leave! env tid)))
      :else
      (do (when (= :escalation (get-in e [:event :kind]))
            (throw-from! env (:scope tok) :escalation (get-in e [:event :code]) nil))
          (when (token env tid) (leave! env tid))))
    (:start-event :exclusive-gateway :manual-task :task) (leave! env tid)
    (:parallel-gateway :inclusive-gateway)
    (if (join? e)
      (when (join-ready? env tid e) (leave! env tid))
      (leave! env tid))
    :end-event (if (message-impl? e) (run-impl! env tid e) (end! env tid e))
    :event-based-gateway (open-gateway! env tid e)
    (:sub-process :transaction) (do (arm-boundaries! env tid e)
                                    (arm-event-subprocesses! env tid (:id e))
                                    (enter-scope! env tid e))
    :event-sub-process (let [se (first (filter #(= (:id e) (:scope %)) (esp-starts env (:scope e))))]
                         (arm-event-subprocesses! env tid (:id e))
                         (enqueue-front! env [(start-token! env (:id se) tid)]))
    :multi-instance-body (do (arm-boundaries! env tid e) (start-instances! env tid e))
    ;; a boundary token only gets here when resumed
    :boundary-event (leave! env tid)
    (do (when (attachable (:type e)) (arm-boundaries! env tid e))
        (wait! env tid e))))

(declare check-condition! run-handler!)

(defn- process!
  [env item]
  (when-let [[tid tok] (let [tid (cond
                                   (not (vector? item)) item
                                   (= :instance (first item)) (start-instance! env (nth item 1) (nth item 2))
                                   (= :compensate (first item)) (run-handler! env (nth item 1))
                                   :else (check-condition! env (nth item 1)))]
                         (when-let [tok (token env tid)] [tid tok]))]
    (when-not (async-wait? tok)
      (let [e (elem env (:process-step tok))]
        (vswap! (:v env) assoc :current tid)
        (guarded
         env tid
         #(if (and (:async-before? e) (or (not (join? e)) (join-ready? env tid e)))
            (job! env tid e :async {:phase :before})
            (run-element! env tid tok e)))))))

(defn- drain!
  [env]
  (loop []
    (dispatch-conditions! env)
    (let [[id & more] (:queue @(:v env))]
      (when id
        (vswap! (:v env) assoc :queue (vec more))
        (process! env id)
        (recur)))))

(defn- parked-inclusive
  [env]
  (->> (keys (:joins (st env)))
       (remove #(contains? (:failed @(:v env)) %))
       (remove #(async-wait? (token env %)))
       (filter #(= :inclusive-gateway (:type (elem env (:process-step (token env %))))))
       (sort-by str)))

(defn- settle!
  [env]
  (drain! env)
  (when-let [j (first (filter #(join-ready? env % (elem env (:process-step (token env %))))
                              (parked-inclusive env)))]
    (enqueue-front! env [j])
    (settle! env)))

(defn- finish!
  [env]
  (let [s (st env)]
    (when (and (= :active (:run/status s)) (every? #(esp-start? env %) (vals (:tokens s))))
      (cancel-boundaries! env (run-id env))
      (process-listen! env "end")
      (emit! env :run/ended {:status :completed}))))

(defn- cancelling!
  "End and delete listeners of a token about to be cancelled, if its step had started."
  [env id]
  (let [tok (token env id)]
    (when-not (or (armed? env tok)
                  (gateway-child? env tok)
                  (async-wait? tok)
                  (contains? (:joins (st env)) id)
                  (:records tok)
                  (contains? (:ended @(:v env)) id))
      (element-listen! env id "end")
      (when-let [task-id (get-in tok [:waiting :task-id])] (task-listen! env id task-id "delete")))))

(defn- run-loop!
  [env]
  (settle! env) (finish! env))

;;; commands

(defn- set-vars!
  [env scope vars]
  (doseq [[n v] (sort-by key vars)] (put! env scope n v)))

;;; errors and escalations

(declare completable-token close-job! resolve-incident!)

(defn- best-match
  "Of [code value] pairs ordered by preference, the value of a matching code, else of a catch-all."
  [code cands]
  (second (or (first (filter #(= code (first %)) (remove #(str/blank? (first %)) cands)))
              (first (filter #(str/blank? (first %)) cands)))))

(defn- boundary-catcher
  [env h kind code]
  (best-match code (->> (:tokens (st env))
                        (keep (fn [[id t]]
                                (let [be (elem env (:process-step t))]
                                  (when (and (= h (:scope t)) (boundary? env t) (= kind (get-in be [:event :kind])))
                                    [(:loc be) (get-in be [:event :code]) id]))))
                        (sort-by first)
                        (map rest))))

(defn- esp-catcher
  [env scope-key from kind code]
  (best-match code (->> (esp-starts env scope-key)
                        (filter #(and (= kind (get-in % [:event :kind])) (not= from (:scope %))))
                        (sort-by :loc)
                        (map (fn [se] [(get-in se [:event :code]) se])))))

(defn- find-catcher
  "What catches code thrown at step token (or scope) h: at each level outward the event
   subprocesses inside, then the armed boundaries on it. An event subprocess does not catch what is
   thrown inside itself."
  [env h kind code]
  (loop [h h from nil]
    (let [tok (token env h)
          scope-key (if tok (:process-step tok) (get-in env [:model :model/key]))]
      (if-let [se (esp-catcher env scope-key from kind code)]
        {:scope h :element se}
        (when tok
          (if-let [b (boundary-catcher env h kind code)]
            {:boundary b :element (elem env (:process-step (token env b)))}
            (recur (:scope tok) (:process-step tok))))))))

(declare fire-event-subprocess!)

(defn- catch!
  [env {:keys [boundary scope element]} code message]
  (let [ev (:event element)
        vscope (if boundary (:scope (token env (:scope (token env boundary)))) scope)]
    (when boundary (vswap! (:v env) assoc :current boundary))
    (doseq [[k v] [[(or (:error-code-variable ev) (:escalation-code-variable ev)) code]
                   [(:error-message-variable ev) message]]
            :when k]
      (put! env vscope k (expr/->value v)))
    (if boundary
      (fire-boundary! env boundary element nil :error)
      (fire-event-subprocess! env scope element :error))))

;; the caller cancels this run and handles the error at its call activity
(defn- propagate!
  [env kind code message]
  (cancel-scope! env (run-id env) :error)
  (vswap! (:v env) assoc :queue [] :raised {:kind kind :code code :message message})
  (process-listen! env "end")
  (emit! env :run/ended {:status :canceled :reason (str (name kind) " caught by calling process")}))

(defn- throw-from!
  "Propagate from step token h (usually a scope). True when something caught it."
  [env h kind code message]
  (if-let [c (find-catcher env h kind code)]
    (do (catch! env c code message)
        true)
    (when (:run/parent (st env))
      (case (some-> (get-in env [:ctx :caught-by-caller?]) (apply [kind code]))
        :interrupting (do (propagate! env kind code message) true)
        :non-interrupting (do (vswap! (:v env) update :escalated (fnil conj []) {:code code}) true)
        nil))))

;; no error boundary caught it: the path ends here, as in Camunda
(defn- raise-error!
  [env tid code message]
  (let [tok (token env tid)]
    (close-job! env (:waiting tok))
    (when-not (throw-from! env tid :error code message)
      (element-listen! env tid "end")
      (finish-step! env tid tok (:scope tok) []))))

(defn- bpmn-error!
  [env {:keys [step-id error-code error-message variables]}]
  (let [tid (completable-token env step-id)]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) variables)
    (raise-error! env tid error-code error-message)
    (run-loop! env)))

(defn- set-result-vars!
  [env tid variables local-variables]
  (set-vars! env (nearest-scope env tid) variables)
  (doseq [[n v] (sort-by key local-variables)] (put-local! env tid n v)))

(defn- external-error
  "The first camunda:errorEventDefinition of the step whose expression holds, or nil."
  [env tid info]
  (let [tok (token env tid)]
    (when (= :external-task (get-in tok [:waiting :kind]))
      (vswap! (:v env) assoc :current tid)
      (vswap! (:v env) assoc :external-task info)
      (try (some (fn [d] (when (and (:expression d) (eval-cond env (:expression d))) d))
                 (:error-event-definitions (elem env (:process-step tok))))
           (finally (vswap! (:v env) dissoc :external-task))))))

(defn- fail-step!
  [env {:keys [step-id message details worker-id retries retry-timeout-ms
               variables local-variables]}]
  (let [tid (completable-token env step-id)]
    (vswap! (:v env) assoc :current tid)
    (set-result-vars! env tid variables local-variables)
    (let [w (:waiting (token env tid))
          job-id (:job-id w)
          n (or retries 0)]
      (if-let [d (external-error env tid {"errorMessage" message "errorDetails" details
                                          "workerId" worker-id "retries" n})]
        (do (raise-error! env tid (:error-code d) (:error-message d))
            (run-loop! env))
        (do
          (when (and job-id (#{:external-task :async} (:kind w)))
            (emit! env :job/failed
                   (cond-> {:job-id job-id :retries n}
                     message (assoc :message message)
                     details (assoc :details details)
                     worker-id (assoc :worker-id worker-id)
                     (and retry-timeout-ms (pos? n))
                     (assoc :retry-at (.plusMillis ^Instant (get-in env [:ctx :now]) (long retry-timeout-ms))))))
          (cond
            (pos? n) (resolve-incident! env w)
            (not (:incident-id w))
            (emit! env :incident/raised
                   (cond-> {:incident-id (new-id env) :step-id tid
                            :kind (if (= :external-task (:kind w)) :failed-external-task :failed-job)}
                     message (assoc :message message)
                     job-id (assoc :job-id job-id)))))))))

;;; triggering waits

(defn- completable-token
  [env tid]
  (let [tok (or (token env tid) (fail! :engine/no-such-step "no such step" :step-id tid))
        e (elem env (:process-step tok))]
    (when (or (contains? #{:sub-process :transaction :event-sub-process :event-based-gateway
                           :boundary-event :multi-instance-body}
                         (:type e))
              (esp-start? env tok)
              (= :call-activity (get-in tok [:waiting :kind]))
              (async-wait? tok)
              (gateway-child? env tok)
              (contains? (:joins (st env)) tid)
              (some #(= tid (:thrown-by %)) (vals (:tokens (st env)))))
      (fail! :engine/not-completable "step is not a wait state" :step-id tid))
    tid))

(defn- resolve-incident!
  [env w]
  (when-let [i (:incident-id w)]
    (emit! env :incident/resolved {:incident-id i :reason :resolved})))

(defn- close-job!
  [env w]
  (when (and (:job-id w) (#{:external-task :timer :async} (:kind w)))
    (resolve-incident! env w)
    (emit! env :job/completed {:job-id (:job-id w)})))

(defn- close-timeouts!
  [env tid]
  (doseq [[job-id w] (sort-by (comp str key) (:timeouts (:waiting (token env tid))))]
    (resolve-incident! env w)
    (emit! env :job/completed {:job-id job-id})))

(defn- complete-token!
  [env tid vars]
  (let [tok (token env (completable-token env tid))]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) vars)
    (dispatch-conditions! env)
    (when (token env tid)
      (vswap! (:v env) assoc :current tid)
      (when-let [task-id (get-in tok [:waiting :task-id])] (task-listen! env tid task-id "complete"))
      (close-timeouts! env tid)
      (close-job! env (:waiting tok))
      (leave! env tid))))

(defn- complete-step!
  [env tid vars local-vars]
  (let [tid (completable-token env tid)]
    (vswap! (:v env) assoc :current tid)
    (set-result-vars! env tid vars local-vars)
    (dispatch-conditions! env)
    (when (token env tid)
      (if-let [d (external-error env tid {})]
        (raise-error! env tid (:error-code d) (:error-message d))
        (complete-token! env tid nil)))
    (run-loop! env)))

(declare rearm!)

(defn- fire-boundary!
  [env bid be vars reason]
  (let [tok (token env bid) w (:waiting tok) holder (:scope tok)]
    (set-vars! env holder vars)
    (when (= :timer (:kind w)) (close-job! env w))
    (if (false? (:interrupting? be))
      (when (= :ok (guarded env bid
                            (fn []
                              (element-listen! env bid "start")
                              (element-listen! env bid "end")
                              (write-outputs! env tok be)
                              (let [flows (with-es env holder (fn [] (select-flows env be)))
                                    to (out-scope env tok)]
                                (if (or (:async-before? be) (:async-after? be))
                                  (job! env (start-token! env (:id be) to) be :async
                                        (cond-> {:phase :after}
                                          (seq flows) (assoc :flows (mapv :id flows))))
                                  (enqueue-front! env (mapv #(arrive! env % bid to) flows))))
                              :ok)))
        (rearm! env bid be w))
      (let [parent (out-scope env tok)]
        (interrupt-listeners! env holder)
        (leave! env bid (:async-before? be))
        (when-not (token env bid)
          (cancel-scope! env holder reason)
          (cancel-token! env holder reason)
          (end-of-path! env parent))))))

(defn- fire-gateway!
  [env cid vars]
  (let [tok (token env cid) w (:waiting tok) g (:scope tok) gtok (token env g)
        parent (:scope gtok)]
    (set-vars! env g vars)
    (when (= :timer (:kind w)) (close-job! env w))
    (element-listen! env cid "start")
    (leave! env cid)
    (when-not (token env cid)
      (cancel-scope! env g :interrupted)
      (emit! env :step/completed {:step-id g :process-step (:process-step gtok)})
      (end-of-path! env parent))))

(defn- rearm!
  "A non-interrupting event fired: its token stays, unless a timer has no cycle left."
  [env tid e w]
  (cond
    (and (= :timer (:kind w)) (:repeat w))
    (let [{:keys [due repeat]} (try (timer/arm :cycle (:repeat w) (get-in env [:ctx :now]) {:after? true})
                                    (catch clojure.lang.ExceptionInfo ex
                                      (if-let [m (::timer/error (ex-data ex))]
                                        (throw (ex-info m {::expr/error m}))
                                        (throw ex))))]
      (job! env tid e :timer (cond-> {:due due} repeat (assoc :repeat repeat))))
    (= :timer (:kind w)) (emit! env :step/completed {:step-id tid :process-step (:id e)})))

(defn- fire-event-subprocess!
  "Start the event subprocess of start event se in scope (the run or a subprocess token)."
  [env scope se reason]
  (when (interrupting? se)
    ;; error and escalation boundaries of the scope open no subscription, so they stay
    (cancel-scope! env scope reason
                   (fn [_ t] (let [e (elem env (:process-step t))]
                               (and (= scope (:scope t))
                                    (boundary? env t)
                                    (#{:error :escalation} (get-in e [:event :kind])))))))
  (enqueue-front! env [(start-token! env (:scope se) scope)]))

(defn- fire-armed-start!
  [env tid se vars]
  (let [{w :waiting scope :scope} (token env tid)]
    (set-vars! env scope vars)
    (when (= :timer (:kind w)) (close-job! env w))
    (fire-event-subprocess! env scope se :interrupted)
    (when-not (interrupting? se) (rearm! env tid se w))))

(defn- trigger!
  "A subscription or timer of token tid was satisfied."
  [env tid vars]
  (let [tok (token env tid) e (elem env (:process-step tok))]
    (vswap! (:v env) assoc :current tid)
    (cond (= :boundary-event (:type e)) (fire-boundary! env tid e vars :interrupted)
          (esp-start? env tok) (fire-armed-start! env tid e vars)
          (gateway-child? env tok) (fire-gateway! env tid vars)
          :else (complete-token! env tid vars))))

(defn- token-waiting-on
  [env k id]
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

(defn- still-waiting?
  [env tid w]
  (and (token env tid)
       (= (:subscription-id w) (get-in (token env tid) [:waiting :subscription-id]))))

(defn- correlate!
  [env {:keys [name correlation-key step-id variables]}]
  (if-let [tid (first (filter #(or (nil? step-id) (= step-id %))
                              (waiting-tokens env :message
                                              #(and (= name (:name %))
                                                    (or (nil? correlation-key) (= correlation-key (:correlation-key %)))))))]
    (do (trigger! env tid variables) (run-loop! env))
    (fail! :engine/no-such-subscription "no message subscription matches" :name name)))

(defn- deliver-signal!
  [env {:keys [name step-id variables]}]
  (doseq [[tid w] (waiting-with env :signal #(= name (:name %)))
          :when (and (or (nil? step-id) (= step-id tid)) (still-waiting? env tid w))]
    (trigger! env tid variables))
  (run-loop! env))

(defn- throw-signal!
  "Camunda delivers to the waiting events before the thrower leaves."
  [env tid {:keys [event]}]
  (vswap! (:v env) assoc :current tid)
  (let [nm (str (eval-expr env (:name event)))
        vars (in-variables env tid (:in event))]
    (vswap! (:v env) update :calls (fnil conj []) {:signal nm :variables vars})
    (doseq [[wid w] (waiting-with env :signal #(= nm (:name %)))
            :when (still-waiting? env wid w)]
      (trigger! env wid vars))
    (vswap! (:v env) assoc :current tid)))

(defn- check-condition!
  "Fire the conditional event of token tid if it holds. Returns nil."
  [env tid]
  (when (= :conditional (get-in (token env tid) [:waiting :kind]))
    (let [e (elem env (:process-step (token env tid)))]
      (guarded env tid #(when (holds? env tid e) (trigger! env tid nil)))))
  nil)

(defn- listens?
  "Whether the conditional of token tid sees the variable event."
  [env tid [scope nm op]]
  (let [{:keys [variable-name variable-events]} (:event (elem env (:process-step (token env tid))))
        events (set (mapcat #(str/split (str/trim %) #"\s*,\s*") variable-events))]
    (and (some #{scope} (chain env (nearest-scope env tid)))
         (or (nil? variable-name) (= variable-name nm))
         (or (empty? events) (contains? events op)))))

(defn- dispatch-conditions!
  "Re-evaluate the conditionals that see each variable written since the last call."
  [env]
  (when-let [changes (seq (:changed @(:v env)))]
    (vswap! (:v env) assoc :changed [])
    (doseq [change changes]
      (doseq [[tid w] (->> (waiting-with env :conditional (constantly true))
                           (sort-by (fn [[tid _]]
                                      [(if (interrupting? (elem env (:process-step (token env tid)))) 0 1)
                                       (str tid)])))
              :when (and (still-waiting? env tid w) (listens? env tid change))]
        (check-condition! env tid)))
    (recur env)))

(defn- evaluate-conditions!
  [env {:keys [variables]}]
  (quietly env #(set-vars! env (run-id env) variables))
  (doseq [[tid w] (waiting-with env :conditional (constantly true))
          :when (still-waiting? env tid w)]
    (check-condition! env tid))
  (run-loop! env))

(defn- job-token
  [env job-id]
  (or (some (fn [[tid t]] (when (contains? (get-in t [:waiting :timeouts]) job-id) tid)) (:tokens (st env)))
      (token-waiting-on env :job-id job-id)))

(defn- job-wait
  "The wait the job belongs to: the token's, or one of its timeout listeners."
  [env tid job-id]
  (let [w (:waiting (token env tid))]
    (if-let [t (get (:timeouts w) job-id)]
      (assoc t :kind :timer :job-id job-id)
      w)))

(defn- fire-timeout!
  [env tid job-id]
  (let [{:keys [listener] repeat* :repeat :as w} (job-wait env tid job-id)
        e (elem env (:process-step (token env tid)))
        task-id (get-in (token env tid) [:waiting :task-id])]
    (vswap! (:v env) assoc :current tid)
    (close-job! env w)
    (when repeat*
      (let [{:keys [due] r :repeat} (timer/arm :cycle repeat* (get-in env [:ctx :now]) {:after? true})]
        (job! env tid e :timer (cond-> {:due due :listener listener} r (assoc :repeat r)))))
    (task-listen! env tid task-id "timeout" listener)
    (dispatch-conditions! env)))

(defn- fire-timer!
  [env {:keys [job-id]}]
  (let [tid (job-token env job-id)]
    (cond
      (get-in (token env tid) [:waiting :timeouts job-id]) (fire-timeout! env tid job-id)
      (= :timer (get-in (token env tid) [:waiting :kind])) (trigger! env tid nil)
      :else (fail! :engine/not-a-timer "job is not a timer" :job-id job-id))
    (run-loop! env)))

(defn- execute-job!
  [env {:keys [job-id]}]
  (let [tid (job-token env job-id)
        tok (token env tid)
        {:keys [phase flows] :as w} (:waiting tok)
        e (elem env (:process-step tok))]
    (when-not (= :async (:kind w))
      (fail! :engine/not-async "job is not an async continuation" :job-id job-id))
    (vswap! (:v env) assoc :current tid)
    (close-job! env w)
    (when (= :before phase) (vswap! (:v env) assoc :resumed tid))
    (guarded
     env tid
     #(cond
        (= :before phase) (run-element! env tid (token env tid) e)
        (= :end-event (:type e)) (end-step! env tid e)
        :else (finish-step! env tid tok (out-scope env tok)
                            (mapv (fn [f] (get-in env [:model :flows f])) flows))))
    (run-loop! env)))

(defn- retry-cycle-text
  [env tid e]
  (when-let [x (:retry-cycle e)]
    (vswap! (:v env) assoc :current tid)
    (try (str (eval-expr env x))
         (catch clojure.lang.ExceptionInfo ex
           (when-not (::expr/error (ex-data ex)) (throw ex))))))

(defn- fail-job!
  [env {:keys [job-id message details retries first?]}]
  (let [tid (job-token env job-id)
        {:keys [incident-id]} (job-wait env tid job-id)
        e (elem env (:process-step (token env tid)))
        now (get-in env [:ctx :now])
        {n :retries due :due} (timer/retry-plan (retry-cycle-text env tid e) retries first? now)]
    (emit! env :job/failed (cond-> {:job-id job-id :retries n :message message}
                             details (assoc :details details)
                             (and due (pos? n)) (assoc :retry-at due)))
    (when (and (zero? n) (not incident-id))
      (emit! env :incident/raised (cond-> {:incident-id (new-id env) :step-id tid
                                           :kind :failed-job :job-id job-id}
                                    message (assoc :message message))))))

(defn- delete-job!
  "As Camunda: the job goes, the token that waited for it stays where it is."
  [env {:keys [job-id]}]
  (let [tid (job-token env job-id)]
    (resolve-incident! env (job-wait env tid job-id))
    (emit! env :job/completed {:job-id job-id :deleted true})))

(defn- recalculate-job!
  "A new due date of a timer job, from its definition and `base`."
  [env {:keys [job-id base]}]
  (let [tid (job-token env job-id)
        w (job-wait env tid job-id)
        e (elem env (:process-step (token env tid)))
        ev (if-let [l (:listener w)]
             (:timer (first (filter #(= l (:id %)) (:task-listeners e))))
             (:event e))
        [k x] (some (fn [k] (when-let [x (get ev k)] [k x])) [:duration :date :cycle])]
    (when-not (and (= :timer (:kind w)) k)
      (fail! :engine/not-a-timer "job is not a timer" :job-id job-id))
    (vswap! (:v env) assoc :current tid)
    (emit! env :job/updated
           {:job-id job-id
            :due (:due (try (timer/arm k (eval-expr env x) base)
                            (catch clojure.lang.ExceptionInfo ex
                              (if-let [m (::timer/error (ex-data ex))]
                                (throw (ex-info m {::expr/error m}))
                                (throw ex)))))})))

(defn- create-incident!
  "A custom incident on the activity of an execution; a run id names its only activity."
  [env {:keys [execution-id incident-type configuration message]}]
  (let [tokens (:tokens (st env))
        tid (if (contains? tokens execution-id)
              execution-id
              (when (= 1 (count tokens)) (key (first tokens))))]
    (when-not tid
      (fail! :engine/no-activity "Execution must be related to an activity" :execution-id execution-id))
    (emit! env :incident/raised
           (cond-> {:incident-id (new-id env) :step-id tid :kind :custom
                    :process-step (:process-step (token env tid)) :incident-type incident-type}
             configuration (assoc :configuration configuration)
             message (assoc :message message)))))

(defn- update-job!
  [env {:keys [job-id retries] :as c}]
  (let [tid (job-token env job-id)
        w (job-wait env tid job-id)]
    (emit! env :job/updated (assoc (select-keys c [:retries :due :priority :suspended]) :job-id job-id))
    (cond
      (and retries (zero? retries) (not (:incident-id w)))
      (emit! env :incident/raised {:incident-id (new-id env) :step-id tid :job-id job-id
                                   :kind (if (= :external-task (:kind w)) :failed-external-task :failed-job)})
      (and retries (pos? retries)) (resolve-incident! env w))))

(declare task-changed!)

(defn- task-variables!
  "Task-local names are written in the task's scope, the rest from the task's execution. A local
   set, but not a removal alone, is an update of the task."
  [env {:keys [task-id local? variables remove]}]
  (let [tid (token-waiting-on env :task-id task-id)
        sc (nearest-scope env tid)
        local (fn [n] (or local? (contains? (get-in @(:v env) [:vs task-id]) n)))
        before (count (:events @(:v env)))
        touched (volatile! false)]
    (vswap! (:v env) assoc-in [:task-scopes task-id] tid)
    (doseq [[n v] (sort-by key variables)]
      (if (local n)
        (do (vreset! touched true)
            (quietly env #(put-local! env task-id n v)))
        (put! env sc n v)))
    (doseq [n remove]
      (if (local n)
        (when (contains? (get-in @(:v env) [:vs task-id]) n)
          (drop-var! env task-id n))
        (when-let [o (owner env sc n)]
          (drop-var! env o n)
          (vswap! (:v env) update :changed (fnil conj []) [o n "delete"]))))
    (dispatch-conditions! env)
    (when (and @touched (< before (count (:events @(:v env)))) (token env tid))
      (task-changed! env tid {} nil))))

(defn- variables-set!
  [env {:keys [scope local? variables remove]}]
  (let [sc (nearest-scope env (or scope (run-id env)))]
    (doseq [[n v] (sort-by key variables)]
      (if local? (put-local! env sc n v) (put! env sc n v)))
    (doseq [n remove]
      (when-let [o (if local? (when (contains? (get-in @(:v env) [:vs sc]) n) sc) (owner env sc n))]
        (drop-var! env o n)
        (vswap! (:v env) update :changed (fnil conj []) [o n "delete"])))))

;;; returns from a called run

(defn- call-token
  [env {:keys [step-id called-run-id]}]
  (when (= called-run-id (get-in (token env step-id) [:waiting :run-id]))
    step-id))

(defn- out-variables!
  "Output mappings, evaluated against the called run's variables."
  [env tid variables]
  (let [plain (update-vals variables expr/value->plain)]
    (doseq [{:keys [all? local? source source-expression target]} (:out (:call (elem env (:process-step (token env tid)))))
            :let [pairs (cond
                          all? (sort-by key variables)
                          source-expression
                          [[target (expr/->value
                                    (evaluate env #(expr/evaluate source-expression
                                                                  (assoc % :vars plain :local-vars plain))))]]
                          :else [[target (get variables source null-value)]])]
            [n v] pairs]
      (if local?
        (put-local! env tid n v)
        (put! env (nearest-scope env tid) n v)))))

(defn- returning!
  [env c f]
  (when-let [tid (call-token env c)]
    (vswap! (:v env) assoc :current tid)
    (try (out-variables! env tid (:variables c))
         (catch clojure.lang.ExceptionInfo ex
           (if-let [m (::expr/error (ex-data ex))]
             (fail! :engine/call-failed (str "output mapping failed: " m))
             (throw ex))))
    (f tid)
    (run-loop! env)))

(defn- empty-scope?
  [env scope]
  (not-any? #(and (= scope (:scope %)) (not (armed? env %))) (vals (:tokens (st env)))))

(defn- prune!
  "Cancel the scopes that a removed token leaves empty."
  [env scope]
  (when (and (not= scope (run-id env)) (token env scope) (empty-scope? env scope))
    (let [parent (:scope (token env scope))]
      (cancel-boundaries! env scope)
      (cancel-token! env scope :canceled)
      (prune! env parent))))

(defn- call-cancelled!
  "The called run was deleted: its call activity is cancelled with it."
  [env {:keys [reason] :as c}]
  (when-let [tid (call-token env c)]
    (let [tok (token env tid)
          body (:scope tok)]
      (vswap! (:v env) assoc :current tid)
      (when (:mi-body (elem env (:process-step tok)))
        (when-not (:sequential? (:multi-instance (elem env (:process-step (token env body)))))
          (set-counter! env body "nrOfActiveInstances" (dec (counter env body "nrOfActiveInstances")))))
      (cancel-boundaries! env tid)
      (cancel-token! env tid :canceled)
      (prune! env body)
      (if (empty-scope? env (run-id env))
        (do (cancel-boundaries! env (run-id env))
            (process-listen! env "end")
            (emit! env :run/ended (cond-> {:status :canceled} reason (assoc :reason reason))))
        (run-loop! env)))))

(defn catches?
  "How the run catches what step token step-id throws: nil, :interrupting or :non-interrupting."
  [model state step-id kind code]
  (when-let [c (find-catcher {:model (mi/expand model) :v (volatile! {:state state})} step-id kind code)]
    (if (interrupting? (:element c)) :interrupting :non-interrupting)))

(defn- task-changed!
  "Applies field changes and, unless action is nil, an assignment; then the update listeners, and
   the assignment ones when the assignee changed."
  [env tid changes action & [assignee]]
  (let [{:keys [task-id] t :task} (:waiting (token env tid))
        t' (merge t changes)
        instant (fn [x] (if (string? x) (Instant/parse x) x))]
    (vswap! (:v env) assoc :current tid)
    (emit! env :task/updated
           {:task-id task-id :name (:name t') :description (:description t') :owner (:owner t')
            :delegation (:delegation t') :priority (long (:priority t' 50))
            :due (instant (:due t')) :follow-up (instant (:follow-up t'))})
    (when action
      (emit! env :task/assigned {:task-id task-id :assignee assignee :action action}))
    (task-listen! env tid task-id "update")
    (when (and action (token env tid) (not= assignee (:assignee t)))
      (task-listen! env tid task-id "assignment"))))

(defn- task-link!
  [env tid {:keys [task-id op user-id group-id role]}]
  (let [add? (= :add op)]
    (case role
      "assignee" (task-changed! env tid {} (if add? :assign :unclaim) (when add? user-id))
      "owner" (task-changed! env tid {:owner (when add? user-id)} nil)
      (do (emit! env (if add? :task/identity-added :task/identity-removed)
                 (cond-> {:task-id task-id :role role}
                   user-id (assoc :user-id user-id)
                   group-id (assoc :group-id group-id)))
          (task-listen! env tid task-id "update")))))

(defn- task-command!
  [env {:keys [task-id user-id] :as c}]
  (let [tid (completable-token env (token-waiting-on env :task-id task-id))
        t (get-in (token env tid) [:waiting :task])
        user (not-empty user-id)]
    (vswap! (:v env) assoc :current tid)
    (case (:type c)
      :task/claim
      (do (when (and user (:assignee t) (not= user (:assignee t)))
            (fail! :engine/task-claimed (str "Task '" task-id "' is already claimed by someone else.")
                   :task-id task-id))
          (task-changed! env tid {} (if user :claim :unclaim) user))
      :task/assign (task-changed! env tid {} (if user :assign :unclaim) user)
      :task/delegate (task-changed! env tid {:owner (or (:owner t) (:assignee t)) :delegation "pending"}
                                    :delegate user)
      :task/resolve (do (set-vars! env (nearest-scope env tid) (:variables c))
                        (dispatch-conditions! env)
                        (when (token env tid)
                          (task-changed! env tid {:delegation "resolved"} :resolve
                                         (get-in (token env tid) [:waiting :task :owner]))))
      :task/link (task-link! env tid c)
      :task/update (task-changed! env tid (select-keys c [:name :description :owner :delegation
                                                          :priority :due :follow-up])
                                  :assign (not-empty (:assignee c))))
    (dispatch-conditions! env)
    (run-loop! env)))

(defn- task-error!
  [env {:keys [task-id error-code error-message variables]}]
  (let [tid (completable-token env (token-waiting-on env :task-id task-id))]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) variables)
    (let [tok (token env tid)
          caught-here? (find-catcher env tid :error error-code)]
      ;; a catch cancels the task; uncaught it ends here, and is deleted all the same
      (when-not caught-here?
        (cancelling! env tid)
        (vswap! (:v env) update :ended conj tid))
      (close-timeouts! env tid)
      (when-not (throw-from! env tid :error error-code error-message)
        (finish-step! env tid tok (:scope tok) [])))
    (run-loop! env)))

(defn- task-escalate!
  [env {:keys [task-id escalation-code variables]}]
  (let [tid (completable-token env (token-waiting-on env :task-id task-id))]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) variables)
    (when-not (throw-from! env tid :escalation escalation-code nil)
      (let [activity (:process-step (token env tid))]
        (fail! :engine/no-escalation-handler
               (str "ENGINE-02043 Execution with id '" activity "' throws an escalation event with "
                    "escalationCode '" escalation-code "', but no escalation handler was defined. "))))
    (dispatch-conditions! env)
    (run-loop! env)))

;;; modification (Camunda process instance modification)

(defn- modify-fail
  ([msg] (modify-fail 400 "NotValidException" msg))
  ([status type msg]
   (throw (ex-info msg {:type :engine/modification :status status :error-type type}))))

(defn- cannot
  "Camunda's failure of one instruction. {definition} in the message stands for the definition
   id text, which the service fills in."
  [what detail]
  (modify-fail (str "Cannot perform instruction: " what "; " detail)))

(defn- step-text
  [env id]
  (if (= id (run-id env))
    (str id)
    (id/activity-text (:process-step (token env id)) id)))

(defn- label
  "Camunda's name of an instruction, for its messages."
  [env {:keys [kind element-id flow-id ancestor ancestor-text]}]
  (str (case kind
         :start-before (str "Start before activity '" element-id "'")
         :start-after (str "Start after activity '" element-id "'")
         :start-transition (str "Start transition '" flow-id "'"))
       (when ancestor
         (str " with ancestor activity instance '" (or ancestor-text (step-text env ancestor)) "'"))))

(defn- scope-chain
  "The scope elements around e, outermost first, without the process."
  [env e]
  (let [k (get-in env [:model :model/key])]
    (loop [sc (:scope e) acc ()]
      (if (or (nil? sc) (= sc k) (nil? (elem env sc)))
        (vec acc)
        (recur (:scope (elem env sc)) (conj acc (elem env sc)))))))

(defn- instances-of
  "Ids of the live activity instances of an element, sorted."
  [env element-id]
  (->> (:tokens (st env))
       (filter (fn [[_ t]] (and (= element-id (:process-step t)) (not (:records t))
                                (not (armed? env t)) (not (gateway-child? env t)))))
       (map key) (sort-by str)))

(defn- anchor
  "[token-or-run-id missing-scope-elements] under which a start with this scope chain happens."
  [env ins e chain]
  (let [ancestor (:ancestor ins)
        ids (mapv :id chain)]
    (cond
      (= ancestor (run-id env)) [ancestor chain]

      ancestor
      (let [tok (token env ancestor)]
        (when-not (and tok (not (armed? env tok)))
          (cannot (label env ins) (str "Ancestor activity instance '" (or (:ancestor-text ins) ancestor)
                                       "' does not exist: ancestorInstance is null")))
        ;; a plain activity shares the execution of its enclosing scope
        (loop [a ancestor]
          (let [tk (token env a)
                i (.indexOf ^java.util.List ids (:process-step tk))]
            (cond
              (not (neg? i)) [a (subvec chain (inc i))]
              (and (not (scope-types (:type (elem env (:process-step tk)))))
                   (or (= (run-id env) (:scope tk)) (token env (:scope tk))))
              (if (= (run-id env) (:scope tk))
                [(run-id env) chain]
                (recur (:scope tk)))
              :else
              (cannot (label env ins) (str "Scope execution for '" (step-text env ancestor)
                                           "' cannot be found in parent hierarchy of flow element '"
                                           (:id e) "'"))))))

      :else
      (loop [i (dec (count chain))]
        (if (neg? i)
          [(run-id env) chain]
          (let [found (instances-of env (nth ids i))]
            (case (count found)
              0 (recur (dec i))
              1 [(first found) (subvec chain (inc i))]
              (modify-fail 500 "ProcessEngineException"
                           (str "Ancestor activity execution is ambiguous for activity Activity("
                                (nth ids i) ")")))))))))

(defn- created!
  [env id]
  (vswap! (:v env) update :created (fnil conj #{}) id))

(defn- add-instance!
  "A new instance of a multi-instance body, counted in."
  [env body]
  (let [n (counter env body "nrOfInstances")]
    (set-counter! env body "nrOfInstances" (inc n))
    (set-counter! env body "nrOfActiveInstances" (inc (counter env body "nrOfActiveInstances")))
    (enqueue-front! env [[:instance body n]])))

(defn- instantiate!
  "Starts the missing scopes under `parent`; returns the innermost scope."
  [env parent missing]
  (reduce (fn [parent e]
            (let [id (start-token! env (:id e) parent)]
              (created! env id)
              (case (:type e)
                :multi-instance-body (do (arm-boundaries! env id e)
                                         (set-counter! env id "nrOfInstances" 0)
                                         (set-counter! env id "nrOfCompletedInstances" 0)
                                         (set-counter! env id "nrOfActiveInstances" 0))
                :event-sub-process (arm-event-subprocesses! env id (:id e))
                (do (arm-boundaries! env id e)
                    (arm-event-subprocesses! env id (:id e))))
              id))
          parent missing))

(defn- begin!
  "Starts element e in scope; a join counts an arrival. flow: the sequence flow taken, if any."
  [env e scope flow ins]
  (let [join (join? e)
        existing (when join (find-join-token env (:id e) scope))
        id (or existing (if join (start-token! env (:id e) scope) (new-id env)))
        fid (or (:id flow) (first (:in e)))]
    (when (or join flow)
      (emit! env :flow/taken {:flow-id fid :from-step id :to-step id}))
    (when-not (or join existing)
      (emit! env :step/started {:step-id id :process-step (:id e) :scope scope}))
    (created! env id)
    (doseq [[n v] (sort-by key (:variables ins))] (put! env scope n v))
    (doseq [[n v] (sort-by key (:local-variables ins))]
      (put-local! env (if (scope-types (:type e)) id scope) n v))
    (enqueue-front! env [id])
    id))

(defn- start-at!
  "Starts element e (a start-before, or the target of a flow) under its ancestors."
  [env ins e flow]
  (let [chain (scope-chain env e)
        [parent missing] (anchor env ins e chain)
        scope (instantiate! env parent missing)]
    (vswap! (:v env) assoc :current scope)
    (cond
      ;; an instance of a multi-instance body, counted in
      (:mi-body e)
      (do (when (and (:sequential? (:multi-instance (last chain)))
                     (not-any? #(= (:id %) (:id (last chain))) missing))
            (modify-fail 500 "ProcessEngineException"
                         (str "Concurrent instantiation not possible for activities in scope "
                              (:id (last chain)))))
          (doseq [[n v] (sort-by key (:variables ins))] (put! env scope n v))
          (doseq [[n v] (sort-by key (:local-variables ins))] (put-local! env scope n v))
          (add-instance! env scope))

      (and (= :boundary-event (:type e)) (not flow)
           (some #(and (= (:id e) (:process-step (val %))) (boundary? env (val %))) (:tokens (st env))))
      (let [bid (->> (:tokens (st env))
                     (filter #(and (= (:id e) (:process-step (val %))) (boundary? env (val %))))
                     (map key) (sort-by str) first)]
        (trigger! env bid (:variables ins)))

      :else (begin! env e scope flow ins))))

(defn- element-of
  [env ins x]
  (or (elem env x)
      (cond
        (= :start-after (:kind ins))
        (cannot (label env ins) (str "Activity '" x "' does not exist: activity is null"))
        ;; the first instruction of a restart picks the scope to start in, before it is applied
        (:first-start? ins)
        (modify-fail 400 "InvalidRequestException"
                     (str "Element '" x "' does not exist in process {definition}: targetElement is null"))
        :else
        (cannot (label env ins) (str "Element '" x "' does not exist in process '{definition}': element is null")))))

(defn- take-flow!
  [env ins flow]
  (let [to (link-target env (:to flow))
        e (elem env to)]
    (listen! env (:execution-listeners flow) "take" [nil (run-id env)] [(:from flow) to (:id flow)])
    (start-at! env ins e flow)))

(defn- climb
  "The activity instance to cancel for tid: it moves up while it is the only live child."
  [env tid]
  (loop [id tid]
    (let [p (:scope (token env id))]
      (if (and (token env p)
               (= 1 (count (filter (fn [[_ t]] (and (= p (:scope t)) (not (armed? env t))
                                                    (not (gateway-child? env t))))
                                   (:tokens (st env))))))
        (recur p)
        id))))

(defn- cancel-instance!
  [env tid]
  (let [root (climb env tid)
        tok (token env root)
        parent (:scope tok)]
    (vswap! (:v env) assoc :current root)
    (when (:mi-body (elem env (:process-step tok)))
      (when-not (:sequential? (:multi-instance (elem env (:process-step (token env parent)))))
        (set-counter! env parent "nrOfActiveInstances" (dec (counter env parent "nrOfActiveInstances")))))
    (let [s (st env)
          throwers (into #{} (comp (filter (fn [[id t]] (or (= id root) (within? s (:scope t) root))))
                                   (keep (comp :thrown-by val)))
                         (:tokens s))]
      (interrupt-listeners! env root true)
      (cancel-scope! env root :modified)
      (cancel-token! env root :modified)
      ;; a throwing event waits for its handlers; with none left it is cancelled too
      (doseq [t (sort-by str throwers)
              :when (and (token env t) (not-any? #(= t (:thrown-by %)) (vals (:tokens (st env)))))]
        (cancel-instance! env t)))))

(defn- cancel-one!
  [env {:keys [step-id transition? text] :as ins}]
  (let [tok (token env step-id)
        what (str "Cancel " (if transition? "transition" "activity") " instance '"
                  (or text (str step-id)) "'")]
    (cond
      (= step-id (run-id env))
      (doseq [id (sort-by str (keep (fn [[id t]] (when (= (run-id env) (:scope t)) (when-not (armed? env t) id)))
                                    (:tokens (st env))))]
        (when (token env id) (cancel-instance! env id)))

      (or (nil? tok) (armed? env tok) (gateway-child? env tok)
          (if transition? (not (async-wait? tok)) (async-wait? tok)))
      (cannot what (if transition?
                     (str "Transition instance '" (or text step-id) "' does not exist: transitionInstance is null")
                     (str "Activity instance '" (or text step-id) "' does not exist: activityInstance is null")))

      :else (cancel-instance! env step-id))))

(defn- cancel-all!
  [env {:keys [element-id]}]
  (doseq [id (instances-of env element-id)
          :when (token env id)]
    (cancel-instance! env id)))

(defn- modify-instruction!
  [env {:keys [kind] :as ins}]
  (case kind
    :start-before (start-at! env ins (element-of env ins (:element-id ins)) nil)
    :start-after
    (let [e (element-of env ins (:element-id ins))
          out (:out (if-let [b (:mi-body e)] (elem env b) e))]
      (cond
        (empty? out) (modify-fail 500 "ProcessEngineException"
                                  (str "Cannot start after activity " (:element-id ins)
                                       "; activity has no outgoing sequence flow to take"))
        (next out) (modify-fail 500 "ProcessEngineException"
                                (str "Cannot start after activity " (:element-id ins)
                                     "; activity has more than one outgoing sequence flow"))
        :else (take-flow! env ins (get-in env [:model :flows (first out)]))))
    :start-transition
    (if-let [flow (get-in env [:model :flows (:flow-id ins)])]
      (take-flow! env ins flow)
      (if (:first-start? ins)
        (modify-fail 400 "InvalidRequestException"
                     (str "Element '" (:flow-id ins) "' does not exist in process {definition}: targetElement is null"))
        (cannot (label env ins) (str "Element '" (:flow-id ins) "' does not exist in process '{definition}': element is null"))))
    :cancel (cancel-one! env ins)
    :cancel-all (cancel-all! env ins)))

(defn- modify!
  "Runs the instructions in order, each to its next wait state. The run ends canceled when a
   cancellation leaves nothing live, as Camunda does."
  [env {:keys [instructions skip-custom-listeners? skip-io-mappings? silent? annotation restart?]}]
  (emit! env :run/modified
         (cond-> {:instructions (mapv #(select-keys % [:kind :element-id :flow-id :step-id :ancestor :cancel-new?
                                                       :transition? :text :ancestor-text])
                                      instructions)}
           skip-custom-listeners? (assoc :skip-custom-listeners? true)
           skip-io-mappings? (assoc :skip-io-mappings? true)
           silent? (assoc :silent? true)
           annotation (assoc :annotation annotation)))
  (vswap! (:v env) assoc :skip-listeners? skip-custom-listeners? :skip-io? skip-io-mappings?
          :created #{})
  (doseq [[n i] (map-indexed vector instructions)]
    (modify-instruction! env (cond-> i (and restart? (zero? n)) (assoc :first-start? true)))
    (settle! env))
  (if (and (empty-scope? env (run-id env)) (#{:cancel :cancel-all} (:kind (last instructions))))
    (do (cancel-boundaries! env (run-id env))
        (process-listen! env "end")
        (emit! env :run/ended {:status :canceled}))
    (finish! env)))

;;; migration (Camunda migration plan execution)

(defn- migration-fail
  [msg report]
  (throw (ex-info msg {:type :engine/modification :status 400
                       :error-type "MigratingProcessInstanceValidationException"
                       :report report})))

(defn- migrate-plan
  "How the live tokens move: {:map :retrigger :live :armed :dissolved :tokens :added :cancel}.
   :tokens is [{:step-id :process-step :scope?}] for the tokens that stay; :added new scope steps."
  [env target instructions]
  (let [tenv (assoc env :model target)
        mapping (into {} (map (juxt :source :target)) instructions)
        retrigger (into #{} (comp (filter :update-event-trigger?) (map :source)) instructions)
        toks (sort-by (comp str key) (:tokens (st env)))
        held? (fn [[_ t]] (or (armed? env t) (gateway-child? env t)))
        live (remove held? toks)
        scope-el? (fn [t] (scope-types (:type (elem env (:process-step t)))))
        unmapped (filter (fn [[_ t]] (and (not (mapping (:process-step t))) (not (scope-el? t)))) live)
        _ (when (seq unmapped)
            (migration-fail
             (str "ENGINE-23004 Cannot migrate process instance '" (run-id env) "':\n"
                  (apply str (for [[id t] unmapped]
                               (str "\tCannot migrate " (if (async-wait? t) "transition" "activity")
                                    " instance '" (if (async-wait? t) id (id/activity-text (:process-step t) id))
                                    "':\n\t\tThere is no migration instruction for this instance's activity\n"))))
             {:instances (mapv (fn [[id t]] {:step-id id :process-step (:process-step t)
                                             :transition? (async-wait? t)})
                               unmapped)}))
        dissolved (into #{} (comp (filter (fn [[_ t]] (not (mapping (:process-step t))))) (map key)) live)
        created (volatile! {})
        added (volatile! [])
        ancestors (fn [t]
                    (->> (iterate #(:scope (token env %)) (:scope t))
                         (take-while #(and % (token env %)))))
        parent-of (fn [t]
                    (let [te (get-in target [:elements (mapping (:process-step t))])
                          ancs (ancestors t)]
                      (reduce (fn [parent sc]
                                (or (some #(when (and (not (dissolved %))
                                                      (= (:id sc) (mapping (:process-step (token env %)))))
                                             %)
                                          ancs)
                                    (get @created [parent (:id sc)])
                                    (let [id (new-id env)]
                                      (vswap! created assoc [parent (:id sc)] id)
                                      (vswap! added conj {:step-id id :process-step (:id sc) :scope parent})
                                      id)))
                              (run-id env) (scope-chain tenv te))))
        moved (vec (for [[id t] live
                         :when (not (dissolved id))
                         :let [ps (mapping (:process-step t))
                               _ (when-not (get-in target [:elements ps])
                                   (modify-fail 400 "NotValidException"
                                                (str "Target activity '" ps "' does not exist")))
                               sc (parent-of t)]]
                     (cond-> {:step-id id :process-step ps}
                       (not= sc (:scope t)) (assoc :scope sc))))
        stays? (fn [[_ t]]
                 (let [holder (token env (:scope t))
                       hps (when holder (mapping (:process-step holder)))
                       b (get-in target [:elements (mapping (:process-step t))])
                       p (get-in target [:elements (:scope b)])]
                   (and (mapping (:process-step t))
                        (not (dissolved (:scope t)))
                        b
                        (cond
                          (gateway-child? env t) (:type b)
                          (retrigger (:process-step t)) false
                          (= :boundary-event (:type b)) (= hps (:attached-to b))
                          (= :event-sub-process (:type p))
                          (= (:scope p) (or hps (get-in target [:model/key])))
                          :else false))))
        keep (filter (every-pred held? stays?) toks)
        cancel (remove stays? (filter held? toks))]
    {:map mapping :retrigger retrigger :dissolved dissolved :added @added
     :tokens (into moved (map (fn [[id t]] {:step-id id :process-step (mapping (:process-step t))}))
                   keep)
     :cancel (mapv key cancel)}))

(defn- arm-missing!
  "Arms the boundary events and event subprocess starts of the target that no token holds yet."
  [env]
  (let [s (st env)
        held (fn [id] (into #{} (comp (filter #(= id (:scope (val %)))) (map (comp :process-step val)))
                            (:tokens s)))
        elements (vals (get-in env [:model :elements]))
        boundaries (fn [e id]
                     (let [h (held id)]
                       (filter #(and (= :boundary-event (:type %)) (= (:id e) (:attached-to %))
                                     (armable-boundary (get-in % [:event :kind]))
                                     (not (h (:id %))))
                               elements)))
        esps (fn [key id]
               (let [h (held id)]
                 (filter #(and (#{:message :signal :timer :conditional} (get-in % [:event :kind]))
                               (not (h (:id %))))
                         (esp-starts env key))))]
    (arm! env (run-id env) (esps (get-in env [:model :model/key]) (run-id env)))
    (doseq [[id t] (sort-by (comp str key) (:tokens s))
            :let [e (elem env (:process-step t))]
            :when (and e (not (armed? env t)) (not (gateway-child? env t)))]
      (arm! env id (boundaries e id))
      (when (#{:sub-process :transaction :event-sub-process} (:type e))
        (arm! env id (esps (:id e) id))))))

(defn- migrate!
  "Moves the run to the target definition (ctx :target-model), keeping its steps."
  [env {:keys [instructions mapping variables skip-custom-listeners? skip-io-mappings? silent?
               annotation target-definition-id]}]
  (let [target (mi/expand (get-in env [:ctx :target-model]))
        instructions (or (seq instructions) (map (fn [[a b]] {:source a :target b}) mapping))
        plan (migrate-plan env target instructions)
        from (:definition/id (st env))]
    (doseq [id (:cancel plan)] (cancel-token! env id :modified))
    (doseq [id (sort-by str (:dissolved plan))] (drop-scope-vars! env id))
    (let [s (st env)
          retrigger (vec (for [[id t] (sort-by (comp str key) (:tokens s))
                               :when (and (contains? (:retrigger plan) (:process-step t))
                                          (not (armed? env t))
                                          (#{:message :signal :timer :conditional}
                                           (get-in t [:waiting :kind])))]
                           id))]
      (emit! env :run/migrated
             (cond-> {:from-definition-id from :to-definition-id target-definition-id
                      :mapping (:map plan) :tokens (:tokens plan)}
               (seq (:added plan)) (assoc :added (:added plan))
               (seq (:dissolved plan)) (assoc :removed (vec (sort-by str (:dissolved plan))))
               (seq retrigger) (assoc :retrigger retrigger)
               skip-custom-listeners? (assoc :skip-custom-listeners? true)
               skip-io-mappings? (assoc :skip-io-mappings? true)
               silent? (assoc :silent? true)
               annotation (assoc :annotation annotation)))
      (let [env (assoc env :model target)]
        (vswap! (:v env) assoc :skip-listeners? skip-custom-listeners? :skip-io? skip-io-mappings?)
        (set-vars! env (run-id env) variables)
        (arm-missing! env)
        (doseq [id retrigger]
          (vswap! (:v env) assoc :current id)
          (arm-wait! env id (elem env (:process-step (token env id)))))
        (settle! env)
        (finish! env)))))

(defn- run-command!
  [env c]
  (let [s (st env)
        run-id (:run/id s)]
    (case (:type c)
      :run/start
      (do (emit! env :run/started
                 (cond-> {:definition-id (:definition-id c) :root-id run-id}
                   (:business-key c) (assoc :business-key (:business-key c))
                   (:parent c) (assoc :parent (:parent c))
                   (:restarted-from c) (assoc :restarted-from (:restarted-from c))
                   (:restart-count c) (assoc :restart-count (:restart-count c))
                   (:skip-custom-listeners? c) (assoc :skip-custom-listeners? true)
                   (:skip-io-mappings? c) (assoc :skip-io-mappings? true)))
          (set-vars! env run-id (:variables c))
          (process-listen! env "start")
          (if (seq (:instructions c))
            (do (arm-event-subprocesses! env run-id (get-in env [:model :model/key]))
                (modify! env (assoc (select-keys c [:instructions :skip-custom-listeners? :skip-io-mappings?])
                                    :silent? true :restart? true)))
            (let [se (if (:start-element c)
                       (elem env (:start-element c))
                       (initial-element env))]
              (when-not se (fail! :engine/no-start "no none start event"))
              (enqueue-front! env [(start-token! env (:id se) run-id)])
              (arm-event-subprocesses! env run-id (get-in env [:model :model/key]))
              (run-loop! env))))
      :variables/set (do (if (:task-id c) (task-variables! env c) (variables-set! env c))
                         (run-loop! env))
      :step/complete (complete-step! env (:step-id c) (:variables c) (:local-variables c))
      :step/bpmn-error (bpmn-error! env c)
      :step/fail (fail-step! env c)
      :task/complete (complete-step! env (token-waiting-on env :task-id (:task-id c)) (:variables c) nil)
      (:task/claim :task/assign :task/delegate :task/resolve :task/update :task/link)
      (task-command! env c)
      :task/bpmn-error (task-error! env c)
      :task/escalate (task-escalate! env c)
      :timer/fire (fire-timer! env c)
      :job/execute (execute-job! env c)
      :job/fail (fail-job! env c)
      :job/update (update-job! env c)
      :job/delete (delete-job! env c)
      :job/recalculate (recalculate-job! env c)
      :incident/create (create-incident! env c)
      :incident/resolve (emit! env :incident/resolved
                               {:incident-id (:incident-id c) :reason :resolved})
      :incident/annotate (emit! env :incident/annotated
                                (select-keys c [:incident-id :annotation]))
      :message/correlate (correlate! env c)
      :signal/deliver (deliver-signal! env c)
      :conditions/evaluate (evaluate-conditions! env c)
      :call/return (returning! env c #(leave! env %))
      :call/error (returning! env c #(raise-error! env % (:code c) (:message c)))
      :call/escalation (returning! env c #(throw-from! env % :escalation (:code c) nil))
      :call/cancel (call-cancelled! env c)
      :run/modify (modify! env c)
      :run/migrate (migrate! env c)
      :run/suspend (when (= :active (:run/status s)) (emit! env :run/suspension-set {:suspended true}))
      :run/activate (when (= :suspended (:run/status s)) (emit! env :run/suspension-set {:suspended false}))
      :run/cancel (do (cancel-scope! env run-id :canceled)
                      (process-listen! env "end")
                      (emit! env :run/ended (cond-> {:status :canceled}
                                              (:reason c) (assoc :reason (:reason c)))))
      (fail! :engine/unsupported-command (str "unsupported command " (:type c))))))

(def ^:private suspended-ok
  #{:run/migrate :run/suspend :run/activate :run/cancel :variables/set :task/claim :job/fail :job/update
    :job/delete :job/recalculate :incident/create :incident/resolve :incident/annotate :call/cancel})

(defn decide
  "(model state command ctx) => {:events [Decided] :invoke nil-or-request}. On :invoke no events
   are returned; run again from the same state with the result in (:invoked ctx)."
  [model state command ctx]
  (let [env {:model (mi/expand model) :ctx ctx
             :v (volatile! {:state state :events [] :queue [] :vs (init-vars state ctx) :current nil
                            :failed #{} :applied #{} :ended #{}})}]
    (cond
      (and (= :suspended (:run/status state)) (not (suspended-ok (:type command))))
      (throw (ex-info "run is suspended" {:type :engine/suspended :run-id (:run/id state)}))

      (and (not (#{:active :suspended} (:run/status state))) (not= :run/start (:type command)))
      {:events [] :invoke nil}

      :else
      (try
        (run-command! env command)
        (let [{:keys [events calls raised escalated]} @(:v env)]
          (cond-> {:events events :invoke nil}
            calls (assoc :calls calls)
            raised (assoc :raised raised)
            escalated (assoc :escalated escalated)))
        (catch clojure.lang.ExceptionInfo ex
          (if-let [req (::expr/invoke (ex-data ex))]
            {:events []
             :invoke (cond-> req
                       (and (= :bean (:kind req)) (:current @(:v env)))
                       (assoc :step-id (:current @(:v env))))}
            (throw ex)))))))

(defn- invoke-key
  [{:keys [kind id name bean method args]}]
  (case kind
    :decision [:decision]
    :handler [:handler name]
    :connector [:connector id]
    [bean method args]))

(defn- replayable
  "A factory of id generators that all yield the same sequence."
  [new-id]
  (let [made (atom [])]
    (fn []
      (let [n (atom -1)]
        (fn []
          (let [i (swap! n inc)]
            (when (= i (count @made)) (swap! made conj (new-id)))
            (nth @made i)))))))

(defn decide-invoking
  "Runs decide, calling (f invoke) for each request, until done; returns the events, with the :calls to start and the
   error :raised to the caller as metadata. invoked:
   results already known. A :command/detached failure of f is rethrown with :invoked and :at."
  [model state command ctx f invoked]
  (let [ids (replayable (:new-id ctx))]
    (loop [invoked (or invoked {})]
      (let [{:keys [events invoke] :as r} (decide model state command
                                                  (assoc ctx :new-id (ids) :invoked invoked))]
        (if invoke
          (let [at [(:site invoke) (invoke-key invoke)]
                _ (when (contains? (get invoked (first at)) (second at))
                    (throw (ex-info "invocation result was not consumed" {:invoke invoke})))
                result (try (f invoke)
                            (catch clojure.lang.ExceptionInfo ex
                              (if (= :command/detached (:type (ex-data ex)))
                                (throw (ex-info (ex-message ex)
                                                (assoc (ex-data ex) :invoked invoked :at at)))
                                (throw ex))))]
            (recur (assoc-in invoked at result)))
          (with-meta (vec events) (select-keys r [:calls :raised :escalated])))))))
