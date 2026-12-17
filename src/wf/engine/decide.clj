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

  Handlers (D5.5). Delegates, beans and connectors are only called through :invoke; the result goes in ctx
  :invoked {site {key result}} and decide runs again from the same state. A site is one place of
  one token, so a call in a loop runs each time round. ${execution.setVariable(..)} is applied
  here, after its expression. Listeners: execution start, end (also on cancel) and take; task create, complete and
  delete. TODO phase 8: assignment, update and timeout task listeners.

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
  Conditions are evaluated on arrival at an intermediate catch or gateway branch, and by
  :conditions/evaluate (every waiting conditional, each firing again while true; the variable
  filters of the definition are ignored). :message/correlate wakes the first waiting token
  (sorted by id) with that name and, when the command has a key, an equal key; :signal/deliver
  wakes all. A message or timer command that finds nothing fails; a signal is a no-op.
  Signal throw events, and message throw events without an implementation, are no-ops here:
  delivery to other runs is the shell's job and in-run delivery is not needed yet. A message throw
  or end event with an implementation behaves as a service task. Compensation boundaries are not
  armed.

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
  an :incident/raised when no retries are left.

  Jobs. asyncBefore parks the token before its behaviour (a join: once it would fire), asyncAfter
  after output mappings and flow selection, the chosen flows kept in the job. A boundary event or
  gateway branch that must wait after firing moves to a new token outside what it guarded.
  :job/execute resumes an async token; :job/fail applies the element's retry cycle.
  TODO phase 6: event subprocesses (error, escalation, message, timer, signal start); a run of a
  model that has any is rejected with :engine/unsupported at :run/start."
  (:require [clojure.string :as str]
            [wf.engine.evolve :as evo]
            [wf.engine.expr :as expr]
            [wf.engine.timer :as timer]
            [wf.job-definition :as jobdef]
            [wf.schema.event :as ev])
  (:import (java.time Instant)))

;;; working env

(defn- st [env] (:state @(:v env)))
(defn- elem [env id] (get-in env [:model :elements id]))
(defn- token [env id] (get-in (st env) [:tokens id]))
(defn- new-id [env] ((get-in env [:ctx :new-id])))

(defn- emit! [env type data]
  (let [e (ev/decided type data (when (= "job" (namespace type)) (:job-id data)))]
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

(defn- execution [env]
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

(defn- ectx [env]
  (let [{:keys [extra task]} @(:v env)
        sc (eval-scope env)]
    (cond-> (assoc (:ctx env)
                   :vars (merge (visible env sc) extra)
                   :local-vars (merge (scope-plain env sc) extra)
                   :execution (execution env))
      task (assoc :task task))))

(declare put!)

(defn- typed [vars]
  (into {} (map (fn [[k x]] [(name k) (expr/->value x)])) vars))

(defn- effects?
  "A bean result that changes variables or throws, not a plain value."
  [r]
  (and (map? r)
       (or (contains? r :variables) (contains? r :bpmn-error))
       (every? #{:result :variables :bpmn-error} (keys r))))

(defn- site [env]
  (let [{:keys [site current]} @(:v env)] (or site [current :eval])))

(defn- apply-effects! [env s]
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
(defn- eval-cond [env x] (evaluate env #(expr/condition x %)))

(defn- with-es [env scope f]
  (vswap! (:v env) assoc :es scope)
  (try (f) (finally (vswap! (:v env) dissoc :es))))

;;; variable writes

(defn- cur-seq [env]
  (some-> (get-in env [:ctx :next-seq]) (+ (count (:events @(:v env))))))

(defn- put-local!
  "Set in exactly this scope. language: of the expression that computed the value."
  [env scope n typed & [language]]
  (let [old (get-in @(:v env) [:vs scope n])
        sq (cur-seq env)]
    (emit! env :variable/set (cond-> {:name n :scope scope :value typed}
                               (:seq old) (assoc :replaces (:seq old))
                               language (assoc :language language)))
    (vswap! (:v env) assoc-in [:vs scope n] {:value typed :seq sq})))

(defn- owner [env scope n]
  (some #(when (contains? (get-in @(:v env) [:vs %]) n) %) (chain env scope)))

(defn- put!
  "Propagating write: nearest enclosing scope that has the name, else the root."
  [env scope n typed & [language]]
  (put-local! env (or (owner env scope n) (run-id env)) n typed language))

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
                (conj acc [name t (expr/language (:ctx env) value)])))
            [] params)
    (finally (vswap! (:v env) dissoc :extra))))

(defn- eval-outputs [env params]
  (mapv (fn [{:keys [name value]}]
          [name (expr/->value (param-plain env value)) (expr/language (:ctx env) value)])
        params))

(defn- write-outputs! [env tok e]
  (doseq [[n t l] (eval-outputs env (:outputs e))] (put! env (:scope tok) n t l)))

(defn- start-mappings! [env tid e]
  (when (and (seq (:inputs e)) (not (contains? (:scopes (st env)) tid)))
    (doseq [[n t l] (eval-inputs env (:inputs e))] (put-local! env tid n t l))))

(defn- enqueue-front! [env ids] (vswap! (:v env) update :queue #(into (vec ids) %)))

(defn- join? [e]
  (and (#{:parallel-gateway :inclusive-gateway} (:type e)) (> (count (:in e)) 1)))

;;; handlers and listeners

(defn- fail! [type msg & {:as m}] (throw (ex-info msg (assoc m :type type))))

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

(defn- delegate-name [env {:keys [kind expr] :as impl}]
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
(defn- run-listener! [env {{:keys [kind] :as impl} :impl fields :fields}]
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
  (doseq [[i l] (map-indexed vector listeners)
          :when (= event (:event l))]
    (at-site env tid [place event i] event scope #(run-listener! env l))))

(defn- element-listen! [env tid event]
  (when-let [e (elem env (:process-step (token env tid)))]
    (listen! env (:execution-listeners e) event [tid nil] tid)))

(defn- task-listen! [env tid task-id event]
  (let [e (elem env (:process-step (token env tid)))]
    (vswap! (:v env) assoc :task (cond-> {:id (str task-id) :task-definition-key (:id e)
                                          :event-name event}
                                   (:name e) (assoc :name (:name e))))
    (try (listen! env (:task-listeners e) event [tid nil] [tid :task-listener])
         (finally (vswap! (:v env) dissoc :task)))))

(defn- process-listen! [env event]
  (listen! env (get-in env [:model :execution-listeners]) event [nil (run-id env)] :process))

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
                                (contains? (:joins (st env)) id)
                                (not= :after (get-in t [:waiting :phase])))
                       id))
        (:tokens (st env))))

(defn- arrive! [env flow from scope]
  (let [to (:to flow)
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

(declare raise-error! leave! guarded boundary? gateway-child? out-scope cancel-boundaries! end-of-path!
         cancelling!)

(defn- async-wait? [t] (= :async (get-in t [:waiting :kind])))

(defn- after-wait? [t] (and (async-wait? t) (= :after (get-in t [:waiting :phase]))))

(defn- job-priority [env e]
  (if-let [x (or (:job-priority e) (get-in env [:model :model/job-priority]))]
    (let [p (eval-expr env x)]
      (or (if (integer? p) (long p) (parse-long (str/trim (str p))))
          (throw (ex-info "job priority is not a number" {::expr/error "job priority is not a number"}))))
    0))

(defn- task-priority [env e]
  (if-let [x (or (get-in e [:impl :priority]) (get-in env [:model :model/task-priority]))]
    (let [p (eval-expr env x)]
      (or (if (integer? p) (long p) (parse-long (str/trim (str p))))
          (throw (ex-info "task priority is not a number" {::expr/error "task priority is not a number"}))))
    0))

(defn- job! [env tid e kind data]
  (let [{:keys [suspended priority]}
        (get-in env [:ctx :job-overrides (jobdef/id (:definition/id (st env)) (:id e)
                                                    (jobdef/variant kind (:phase data)))])]
    (emit! env :job/created
           (cond-> (merge {:job-id (new-id env) :step-id tid :process-step (:id e) :kind kind
                           :retries timer/default-retries
                           :priority (or priority (job-priority env e))
                           :exclusive (:exclusive? e true)}
                          data)
             suspended (assoc :suspended true)))))

(defn- async-after!
  "Park token tid behind an async-after job; a boundary or gateway branch token is replaced by one
  outside the guarded step, so that the caller can cancel it."
  [env tid tok e flows]
  (drop-scope-vars! env tid)
  (cancel-boundaries! env tid)
  (let [tid (if (or (boundary? env tok) (gateway-child? env tok))
              (let [scope (out-scope env tok)]
                (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
                (start-token! env (:process-step tok) scope))
              tid)]
    (job! env tid e :async (cond-> {:phase :after} (seq flows) (assoc :flows (mapv :id flows))))))

(defn- finish-step!
  "Complete the token and follow flows from scope `to`."
  [env tid tok to flows]
  (drop-scope-vars! env tid)
  (cancel-boundaries! env tid)
  (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
  (if (empty? flows)
    (end-of-path! env to)
    (enqueue-front! env (mapv #(arrive! env % tid to) flows))))

(defn- end-of-path! [env scope]
  (when (and (not= scope (:run/id (st env)))
             (token env scope)
             (not-any? #(and (= scope (:scope %)) (not (boundary? env %))) (vals (:tokens (st env)))))
    (leave! env scope)))

(defn- cancel-token! [env id reason]
  (when-let [t (token env id)]
    (cancelling! env id)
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
       (let [flows (with-es env (:scope tok) (fn [] (select-flows env e)))]
         (if (or park? (:async-after? e))
           (async-after! env tid tok e flows)
           (finish-step! env tid tok (out-scope env tok) flows)))))))

(defn- depth [state scope]
  (loop [s scope n 0] (if-let [p (get-in state [:scopes s :parent])] (recur p (inc n)) n)))

(defn- within? [state scope root]
  (loop [s scope] (cond (nil? s) false (= s root) true :else (recur (get-in state [:scopes s :parent])))))

(defn- cancel-scope! [env root reason]
  (let [s (st env)]
    (doseq [[id t] (->> (:tokens s)
                        (filter (fn [[_ t]] (within? s (:scope t) root)))
                        (sort-by (fn [[id t]] [(- (depth s (:scope t))) (str id)])))]
      (cancelling! env id)
      (drop-scope-vars! env id)
      (emit! env :step/cancelled {:step-id id :process-step (:process-step t) :reason reason}))))

(declare throw-from!)

(defn- end-step! [env tid e]
  (let [tok (token env tid)]
    (drop-scope-vars! env tid)
    (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
    (when (= :terminate (get-in e [:event :kind]))
      (cancel-scope! env (:scope tok) :terminated))
    (end-of-path! env (:scope tok))))

(defn- end! [env tid e]
  (let [tok (token env tid)
        kind (get-in e [:event :kind])]
    (element-listen! env tid "end")
    (vswap! (:v env) update :ended conj tid)
    (write-outputs! env tok e)
    (when (#{:error :escalation} kind) (throw-from! env (:scope tok) kind (get-in e [:event :code]) nil))
    ;; a caught interrupting throw has cancelled this token
    (when (token env tid)
      (if (:async-after? e)
        (async-after! env tid (token env tid) e nil)
        (end-step! env tid e)))))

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

(defn- boundary?
  "Armed boundary token: held by the step it is attached to."
  [env tok]
  (let [e (elem env (:process-step tok))]
    (and (= :boundary-event (:type e))
         (= (:attached-to e) (:process-step (token env (:scope tok)))))))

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
    (job! env tid e :timer (cond-> {:due due} repeat (assoc :repeat repeat)))))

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

(def ^:private external-activity-types
  {:send-task "sendTask" :business-rule-task "businessRuleTask"
   :intermediate-throw-event "intermediateMessageThrowEvent" :end-event "messageEndEvent"})

(defn- external-task! [env tid e]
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

(defn- run-impl! [env tid e]
  (case (get-in e [:impl :kind])
    :external (external-task! env tid e)
    (:class :delegate-expression :expression :connector) (delegate! env tid e)
    nil))

(defn- message-impl? [e]
  (and (:impl e) (= :message (get-in e [:event :kind]))))

(defn- wait! [env tid e]
  (case (:type e)
    :user-task (let [task-id (new-id env)]
                 (emit! env :task/created
                        (cond-> {:task-id task-id :step-id tid :process-step (:id e)}
                          (:name e) (assoc :name (:name e))))
                 (task-listen! env tid task-id "create"))
    (:receive-task :intermediate-catch-event) (when (arm-wait! env tid e) (leave! env tid))
    (:service-task :send-task :business-rule-task) (run-impl! env tid e)
    nil))

;;; token processing

(defn- run-script! [env e]
  (let [{:keys [language text resource]} (:impl e)
        fail #(throw (ex-info % {::expr/error %}))]
    (when (or resource (not= :feel language)) (fail "only inline FEEL scripts are supported"))
    (when (str/blank? text) (fail "script task has no script"))
    (let [x [:el/raw :feel (str/trim text)]
          r (eval-expr env x :script-task)]
      (when-let [rv (:result-variable e)]
        (put! env (eval-scope env) rv (expr/->value r) (expr/language (:ctx env) x))))))

(defn- raise! [env tid msg language]
  (vswap! (:v env) update :failed (fnil conj #{}) tid)
  (emit! env :incident/raised (cond-> {:incident-id (new-id env) :step-id tid :kind :expression :message msg}
                                 language (assoc :language language))))

(defn- guarded [env tid f]
  (try (f)
       (catch clojure.lang.ExceptionInfo ex
         (if-let [msg (::expr/error (ex-data ex))]
           (raise! env tid msg (::expr/language (ex-data ex)))
           (throw ex)))))

(defn- run-element! [env tid tok e]
  (start-mappings! env tid e)
  ;; boundary events start when they fire, joins once all have arrived
  (when-not (or (= :boundary-event (:type e)) (and (join? e) (not (join-ready? env tid e))))
    (element-listen! env tid "start"))
  (case (:type e)
    :script-task (do (run-script! env e) (leave! env tid))
    :intermediate-throw-event
    (if (message-impl? e)
      (run-impl! env tid e)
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
    (:sub-process :transaction) (do (arm-boundaries! env tid e) (enter-scope! env tid e))
    ;; a boundary token only gets here when resumed
    :boundary-event (leave! env tid)
    (do (when (attachable (:type e)) (arm-boundaries! env tid e))
        (wait! env tid e))))

(defn- process! [env tid]
  (when-let [tok (token env tid)]
    (when-not (async-wait? tok)
      (let [e (elem env (:process-step tok))]
        (vswap! (:v env) assoc :current tid)
        (guarded
         env tid
         #(if (and (:async-before? e) (or (not (join? e)) (join-ready? env tid e)))
            (job! env tid e :async {:phase :before})
            (run-element! env tid tok e)))))))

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
       (remove #(async-wait? (token env %)))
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
      (process-listen! env "end")
      (emit! env :run/ended {:status :completed}))))

(defn- cancelling!
  "End and delete listeners of a token about to be cancelled, if its step had started."
  [env id]
  (let [tok (token env id)]
    (when-not (or (boundary? env tok)
                  (gateway-child? env tok)
                  (async-wait? tok)
                  (contains? (:joins (st env)) id)
                  (contains? (:ended @(:v env)) id))
      (when-let [task-id (get-in tok [:waiting :task-id])] (task-listen! env id task-id "delete"))
      (element-listen! env id "end"))))

(defn- run-loop! [env] (settle! env) (finish! env))

;;; commands

(defn- set-vars! [env scope vars]
  (doseq [[n v] (sort-by key vars)] (put! env scope n v)))

;;; errors and escalations

(declare completable-token close-job! fire-boundary! resolve-incident!)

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

;; no error boundary caught it: the path ends here, as in Camunda
(defn- raise-error! [env tid code message]
  (let [tok (token env tid)]
    (close-job! env (:waiting tok))
    (when-not (throw-from! env tid :error code message)
      (element-listen! env tid "end")
      (drop-scope-vars! env tid)
      (cancel-boundaries! env tid)
      (emit! env :step/completed {:step-id tid :process-step (:process-step tok)})
      (end-of-path! env (:scope tok)))))

(defn- bpmn-error! [env {:keys [step-id error-code error-message variables]}]
  (let [tid (completable-token env step-id)]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) variables)
    (raise-error! env tid error-code error-message)
    (run-loop! env)))

(defn- set-result-vars! [env tid variables local-variables]
  (set-vars! env (nearest-scope env tid) variables)
  (doseq [[n v] (sort-by key local-variables)] (put-local! env tid n v)))

(defn- external-error
  "The first camunda:errorEventDefinition of the step whose expression holds, or nil."
  [env tid info]
  (let [tok (token env tid)]
    (when (= :external-task (get-in tok [:waiting :kind]))
      (vswap! (:v env) assoc :current tid)
      (vswap! (:v env) assoc-in [:extra "externalTask"] info)
      (try (some (fn [d] (when (and (:expression d) (eval-cond env (:expression d))) d))
                 (:error-event-definitions (elem env (:process-step tok))))
           (finally (vswap! (:v env) dissoc :extra))))))

(defn- fail-step! [env {:keys [step-id message details worker-id retries retry-timeout-ms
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

(defn- completable-token [env tid]
  (let [tok (or (token env tid) (fail! :engine/no-such-step "no such step" :step-id tid))
        e (elem env (:process-step tok))]
    (when (or (contains? #{:sub-process :transaction :event-based-gateway :boundary-event} (:type e))
              (async-wait? tok)
              (gateway-child? env tok)
              (contains? (:joins (st env)) tid))
      (fail! :engine/not-completable "step is not a wait state" :step-id tid))
    tid))

(defn- resolve-incident! [env w]
  (when-let [i (:incident-id w)]
    (emit! env :incident/resolved {:incident-id i :reason :resolved})))

(defn- close-job! [env w]
  (when (and (:job-id w) (#{:external-task :timer :async} (:kind w)))
    (resolve-incident! env w)
    (emit! env :job/completed {:job-id (:job-id w)})))

(defn- complete-token! [env tid vars]
  (let [tok (token env (completable-token env tid))]
    (vswap! (:v env) assoc :current tid)
    (set-vars! env (nearest-scope env tid) vars)
    (when-let [task-id (get-in tok [:waiting :task-id])] (task-listen! env tid task-id "complete"))
    (close-job! env (:waiting tok))
    (leave! env tid)))

(defn- complete-step! [env tid vars local-vars]
  (let [tid (completable-token env tid)]
    (vswap! (:v env) assoc :current tid)
    (set-result-vars! env tid vars local-vars)
    (if-let [d (external-error env tid {})]
      (raise-error! env tid (:error-code d) (:error-message d))
      (complete-token! env tid nil))
    (run-loop! env)))

(defn- fire-boundary! [env bid be vars reason]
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
        (cond
          (and (= :timer (:kind w)) (:repeat w))
          (let [{:keys [due repeat]} (try (timer/arm :cycle (:repeat w) (get-in env [:ctx :now]) {:after? true})
                                          (catch clojure.lang.ExceptionInfo ex
                                            (if-let [m (::timer/error (ex-data ex))]
                                              (throw (ex-info m {::expr/error m}))
                                              (throw ex))))]
            (job! env bid be :timer (cond-> {:due due} repeat (assoc :repeat repeat))))
          (= :timer (:kind w)) (emit! env :step/completed {:step-id bid :process-step (:process-step tok)})))
      (let [parent (out-scope env tok)]
        (leave! env bid (:async-before? be))
        (when-not (token env bid)
          (cancel-scope! env holder reason)
          (cancel-token! env holder reason)
          (end-of-path! env parent))))))

(defn- fire-gateway! [env cid vars]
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

(defn- job-token [env job-id]
  (token-waiting-on env :job-id job-id))

(defn- execute-job! [env {:keys [job-id]}]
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

(defn- retry-cycle-text [env tid e]
  (when-let [x (:retry-cycle e)]
    (vswap! (:v env) assoc :current tid)
    (try (str (eval-expr env x))
         (catch clojure.lang.ExceptionInfo ex
           (when-not (::expr/error (ex-data ex)) (throw ex))))))

(defn- fail-job! [env {:keys [job-id message details retries first?]}]
  (let [tid (job-token env job-id)
        {:keys [incident-id]} (:waiting (token env tid))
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

(defn- update-job! [env {:keys [job-id retries] :as c}]
  (let [tid (job-token env job-id)
        w (:waiting (token env tid))]
    (emit! env :job/updated (assoc (select-keys c [:retries :due :priority :suspended]) :job-id job-id))
    (cond
      (and retries (zero? retries) (not (:incident-id w)))
      (emit! env :incident/raised {:incident-id (new-id env) :step-id tid :job-id job-id
                                   :kind (if (= :external-task (:kind w)) :failed-external-task :failed-job)})
      (and retries (pos? retries)) (resolve-incident! env w))))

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
          (process-listen! env "start")
          (let [se (if (:start-element c)
                     (elem env (:start-element c))
                     (start-element env (get-in env [:model :model/key])))]
            (when-not se (fail! :engine/no-start "no none start event"))
            (enqueue-front! env [(start-token! env (:id se) run-id)]))
          (run-loop! env))
      :variables/set (variables-set! env c)
      :step/complete (complete-step! env (:step-id c) (:variables c) (:local-variables c))
      :step/bpmn-error (bpmn-error! env c)
      :step/fail (fail-step! env c)
      :task/complete (complete-step! env (token-waiting-on env :task-id (:task-id c)) (:variables c) nil)
      :timer/fire (fire-timer! env c)
      :job/execute (execute-job! env c)
      :job/fail (fail-job! env c)
      :job/update (update-job! env c)
      :incident/resolve (emit! env :incident/resolved
                               {:incident-id (:incident-id c) :reason :resolved})
      :incident/annotate (emit! env :incident/annotated
                                (select-keys c [:incident-id :annotation]))
      :message/correlate (correlate! env c)
      :signal/deliver (deliver-signal! env c)
      :conditions/evaluate (evaluate-conditions! env c)
      :run/suspend (when (= :active (:run/status s)) (emit! env :run/suspension-set {:suspended true}))
      :run/activate (when (= :suspended (:run/status s)) (emit! env :run/suspension-set {:suspended false}))
      :run/cancel (do (cancel-scope! env run-id :canceled)
                      (process-listen! env "end")
                      (emit! env :run/ended (cond-> {:status :canceled}
                                              (:reason c) (assoc :reason (:reason c)))))
      (fail! :engine/unsupported-command (str "unsupported command " (:type c))))))

(def ^:private suspended-ok
  #{:run/suspend :run/activate :run/cancel :variables/set :job/fail :job/update
    :incident/resolve :incident/annotate})

(defn decide
  "(model state command ctx) => {:events [Decided] :invoke nil-or-request}. On :invoke no events
  are returned; run again from the same state with the result in (:invoked ctx)."
  [model state command ctx]
  (let [env {:model model :ctx ctx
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
        {:events (:events @(:v env)) :invoke nil}
        (catch clojure.lang.ExceptionInfo ex
          (if-let [req (::expr/invoke (ex-data ex))]
            {:events []
             :invoke (cond-> req
                       (and (= :bean (:kind req)) (:current @(:v env)))
                       (assoc :step-id (:current @(:v env))))}
            (throw ex)))))))

(defn- invoke-key [{:keys [kind id name bean method args]}]
  (case kind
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
  "Runs decide, calling (f invoke) for each request, until done; returns the events. invoked:
  results already known. A :command/detached failure of f is rethrown with :invoked and :at."
  [model state command ctx f invoked]
  (let [ids (replayable (:new-id ctx))]
    (loop [invoked (or invoked {})]
      (let [{:keys [events invoke]} (decide model state command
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
          events)))))
