;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.tree
  "Translates the open rows of one Camunda process instance into the events that put a wf run in
   the same position (DESIGN 11.4). Pure: rows in (wf.import.source), events and a report out.

   Camunda keeps an execution tree; wf keeps tokens, one per open step. Open activity instances
   (ACT_HI_ACTINST rows without an end) give the tokens; the jobs and subscriptions of boundary
   events, event subprocesses and async continuations give the rest. What cannot be translated is
   returned in :skipped, never dropped silently."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [wf.audit.chain :as chain]
            [wf.import.ids :as ids]
            [wf.schema.event :as ev])
  (:import (java.time Instant)))

(def ^:private body-suffix "#multiInstanceBody")

(defn- by
  [k rows]
  (into {} (map (juxt k identity)) rows))

(defn- skip
  [what id reason]
  {:what what :id id :reason reason})

;;; Variables

(def default-max-bytes (* 10 1024 1024))

(defn- file-value
  "[:ok value file] for a file variable: the value refers to the file, which the caller stores
   (wf.import.files) under `owner`, the stream that holds the event. Camunda keeps the name in TEXT_
   and `mime#encoding` in TEXT2_."
  [{:keys [text text2 bytearray-id]} ^bytes bytes {:keys [owner max-bytes] :or {max-bytes default-max-bytes}}]
  (if (> (alength bytes) (long max-bytes))
    [:skip (str "file of " (alength bytes) " bytes is over the limit of " max-bytes)]
    (let [[mime enc] (str/split (str text2) #"#" 2)
          digest (chain/sha256 bytes)
          file-id (ids/derived "file" owner bytearray-id)
          filename (if (str/blank? text) "file" text)]
      [:ok (cond-> {:type :file :filename filename :ref file-id :size (alength bytes)
                    :sha256 (.formatHex (java.util.HexFormat/of) digest)}
             (not (str/blank? mime)) (assoc :mime mime)
             (not (str/blank? enc)) (assoc :encoding enc))
       {:file-id file-id :owner-id owner :filename filename
        :mime (when-not (str/blank? mime) mime) :content bytes :digest digest}])))

(defn value
  "[:ok wf-value] or [:skip reason] for a variable row; blobs maps bytearray id to bytes. A file
   variable gives [:ok value file] with `opts` :owner (stream id) and :max-bytes."
  [{:keys [type text text2 long double bytearray-id] :as row} blobs & [opts]]
  (let [bytes (get blobs bytearray-id)]
    (case type
      "string" [:ok {:type :string :value (or text "")}]
      "integer" [:ok {:type :integer :value (clojure.core/long long)}]
      "long" [:ok {:type :long :value (clojure.core/long long)}]
      "short" [:ok {:type :short :value (clojure.core/long long)}]
      "double" [:ok {:type :double :value (clojure.core/double double)}]
      "boolean" [:ok {:type :boolean :value (= 1 (some-> long clojure.core/long))}]
      "null" [:ok {:type :null :value nil}]
      "date" (if long [:ok {:type :date :value (Instant/ofEpochMilli (clojure.core/long long))}]
                 [:ok {:type :null :value nil}])
      "bytes" (if bytes [:ok {:type :bytes :value bytes}] [:skip "no content"])
      "json" (try [:ok {:type :json :value (json/read-json text :key-fn keyword) :raw text}]
                  (catch Exception _ [:skip "json value does not parse"]))
      "xml" [:ok {:type :xml :value (or text "")}]
      "object" (let [fmt text]
                 (cond
                   (nil? bytes) [:skip "no content"]
                   (str/starts-with? (str/lower-case (str fmt)) "application/x-java-serialized-object")
                   [:skip "java-serialized object"]
                   :else
                   (let [raw (String. ^bytes bytes "UTF-8")]
                     [:ok (cond-> {:type :object :format fmt :raw raw}
                            text2 (assoc :class text2)
                            (str/includes? (str fmt) "json")
                            (assoc :value (try (json/read-json raw :key-fn keyword)
                                               (catch Exception _ nil))))])))
      "serializable" [:skip "java-serialized object"]
      "file" (if bytes (file-value row bytes opts) [:skip "no content"])
      [:skip (str "variable type " type)])))

;;; Model helpers

(defn- element
  [model id]
  (get-in model [:elements id]))

(defn- flow-targets
  [model id]
  (keep #(get-in model [:flows % :to]) (:out (element model id))))

(defn- reachable-from
  "Element ids reachable from the given ones, themselves included."
  [model starts]
  (loop [todo (vec starts) seen #{}]
    (if (empty? todo)
      seen
      (let [x (peek todo) todo (pop todo)]
        (if (seen x)
          (recur todo seen)
          (recur (into todo (flow-targets model x)) (conj seen x)))))))

(defn- cycle-remainder
  "Camunda repeats are Rn/start/interval; wf keeps the remainder Rn/interval."
  [repeat]
  (when repeat
    (let [parts (str/split repeat #"/")]
      (if (and (= 3 (count parts)) (re-matches #"R\d*" (first parts)))
        (str (first parts) "/" (last parts))
        repeat))))

(defn- t-max
  [a b]
  (if (and a b) (if (.isAfter ^Instant a ^Instant b) a b) (or a b)))

;;; Translation

(defn translate
  "in: :model (expanded wf model) :run-id :definition-id :proc-id (source id) :rows (tree rows of
   this instance) :parent {:run-id :step-id} :business-key :now :max-binary-bytes.
   Returns {:events [{:at :event}] :locks [{:job-id :owner :until}] :files [..] :skipped [..]
   :tokens n}; :files are those of file variables, to store with the run (wf.import.files)."
  [{:keys [model run-id definition-id proc-id rows parent business-key now max-binary-bytes]
    :or {max-binary-bytes default-max-bytes}}]
  (let [{:keys [executions activities variables blobs tasks links jobs external-tasks
                subscriptions incidents started]} rows
        execs (by :id executions)
        proc-exec (execs proc-id)
        started-at (or (:start-time (first started)) now)
        skipped (volatile! [])
        files (volatile! [])
        note! (fn [what id reason] (vswap! skipped conj (skip what id reason)))
        step-of (fn [& parts] (apply ids/derived "step" run-id parts))
        ai-by-id (by :id activities)
        sub-types #{"subProcess" "transaction" "multiInstanceBody" "callActivity"}
        ;; tokens: {:key :step-id :process-step :scope :at :ai :exec}
        ai-token (fn [ai]
                   {:key (:id ai) :step-id (step-of (:id ai)) :process-step (:act-id ai)
                    :at (:start-time ai) :ai ai :exec (:execution-id ai)})
        join-ais (filter #(#{"parallelGateway" "inclusiveGateway"} (:act-type %)) activities)
        plain-ais (remove #(#{"parallelGateway" "inclusiveGateway"} (:act-type %)) activities)
        tokens-by-ai (into {} (map (fn [ai] [(:id ai) (ai-token ai)])) plain-ais)
        scope-of-ai (fn [ai]
                      (let [p (:parent-act-inst-id ai)]
                        (if (or (nil? p) (= p proc-id)) run-id (:step-id (tokens-by-ai p)))))
        ;; the scope a thing that hangs off an execution belongs to: process instance or the
        ;; nearest open sub-process (or body) activity
        scope-of-exec
        (fn scope-of-exec [exec-id]
          (cond
            (nil? exec-id) nil
            (= exec-id proc-id) run-id
            :else (or (some #(when (and (sub-types (:act-type %)) (= exec-id (:execution-id %)))
                               (:step-id (tokens-by-ai (:id %))))
                            activities)
                      (recur (:parent-id (execs exec-id))))))
        ;; ancestors' scope for an async continuation: the one around the activity itself
        enclosing-scope (fn [exec-id]
                          (loop [e (:parent-id (execs exec-id))]
                            (cond (nil? e) run-id
                                  (= e proc-id) run-id
                                  :else (or (some #(when (and (sub-types (:act-type %)) (= e (:execution-id %)))
                                                     (:step-id (tokens-by-ai (:id %))))
                                                  activities)
                                            (recur (:parent-id (execs e)))))))
        job-of (fn [pred] (filter pred jobs))
        ;; artifacts claimed by the activity tokens
        timer-job (fn [exec-id cfg]
                    (first (job-of #(and (= exec-id (:execution-id %))
                                         (= cfg (:handler-cfg %))
                                         (#{"timer-intermediate-transition" "timer-transition"
                                            "timer-start-event-subprocess"} (:handler-type %))))))
        subscription (fn [exec-id act-id]
                       (first (filter #(and (= exec-id (:execution-id %)) (= act-id (:activity-id %))
                                            (#{"message" "signal" "conditional"} (:event-type %)))
                                      subscriptions)))
        used (volatile! #{})
        claim! (fn [x] (when x (vswap! used conj (:id x))) x)
        ev! (fn [t data at] {:at at :event (ev/decided t data)})
        task-by-id (by :id tasks)
        links-of (fn [task-id] (filter #(= task-id (:task-id %)) links))
        tokens (volatile! [])
        events (volatile! [])
        locks (volatile! [])
        job-steps (volatile! {})
        emit! (fn [e] (vswap! events conj e))
        add-token! (fn [t] (vswap! tokens conj t)
                     (emit! (ev! :step/started {:step-id (:step-id t) :process-step (:process-step t)
                                                :scope (:scope t)}
                                 (:at t))))
        job-event (fn [j t kind extra]
                    (let [jid (ids/uuid (:id j))]
                      (vswap! job-steps assoc (:id j) (:step-id t))
                      (when (:lock-owner j)
                        (vswap! locks conj {:job-id jid :owner (:lock-owner j) :until (:lock-exp-time j)}))
                      (ev! :job/created
                           (cond-> (merge {:job-id jid :step-id (:step-id t) :process-step (:process-step t)
                                           :kind kind :exclusive (not (false? (:exclusive j)))}
                                          extra)
                             (:retries j) (assoc :retries (min 100 (max 0 (long (:retries j)))))
                             (:priority j) (assoc :priority (long (:priority j)))
                             (= 2 (:suspension-state j)) (assoc :suspended true))
                           (t-max (:at t) started-at))))
        timer-wait! (fn [t j]
                      (emit! (job-event j t :timer
                                        (cond-> {:due (:duedate j)}
                                          (:repeat j) (assoc :repeat (cycle-remainder (:repeat j)))))))
        sub-wait! (fn [t s]
                    (emit! (ev! :subscription/opened
                                (cond-> {:subscription-id (ids/uuid (:id s)) :step-id (:step-id t)
                                         :kind (keyword (:event-type s))}
                                  (:event-name s) (assoc :name (:event-name s)))
                                (t-max (:at t) started-at))))
        el-type (fn [pstep] (:type (element model pstep)))
        ;; a completed scope that can still be compensated: its event scope execution holds its
        ;; variables and its handlers; wf calls it a holder, named by a step id of its own
        event-scopes (into {} (comp (filter :is-event-scope) (map (juxt :id identity))) executions)
        holder-of (fn [exec-id] (step-of "event-scope" exec-id))
        held (volatile! #{})
        subscribed-scope (fn [exec-id]
                           (if (event-scopes exec-id) (holder-of exec-id) (scope-of-exec exec-id)))]
    ;; 1. activity tokens, outermost first
    (let [depth (fn depth [ai] (if (or (nil? (:parent-act-inst-id ai)) (= proc-id (:parent-act-inst-id ai)))
                                 0 (inc (depth (ai-by-id (:parent-act-inst-id ai))))))
          ordered (sort-by (juxt depth :start-time :id) plain-ais)]
      (doseq [ai ordered]
        (let [t (assoc (tokens-by-ai (:id ai)) :scope (scope-of-ai ai))]
          (cond
            (not (element model (:process-step t)))
            (note! :step (:id ai) (str "element " (:act-id ai) " is not in the deployed model"))

            (:compensation? (element model (:process-step t)))
            (note! :compensation (:id ai) "compensation handler already running")

            :else
            (do
              (add-token! t)
              (let [ex (:execution-id ai)
                    e (element model (:process-step t))]
                (case (:act-type ai)
                  "userTask"
                  (if-let [tk (or (task-by-id (:task-id ai))
                                  (first (filter #(and (= ex (:execution-id %))
                                                       (= (:act-id ai) (:task-def-key %)))
                                                 tasks)))]
                    (let [ls (links-of (:id tk))
                          users (vec (keep #(when (and (= "candidate" (:type %)) (:user-id %)) (:user-id %)) ls))
                          groups (vec (keep #(when (and (= "candidate" (:type %)) (:group-id %)) (:group-id %)) ls))]
                      (vswap! used conj (:id tk))
                      (emit! (ev! :task/created
                                  (cond-> {:task-id (ids/uuid (:id tk)) :step-id (:step-id t)
                                           :process-step (:process-step t)}
                                    (:name tk) (assoc :name (:name tk))
                                    (:description tk) (assoc :description (:description tk))
                                    (:assignee tk) (assoc :assignee (:assignee tk))
                                    (:owner tk) (assoc :owner (:owner tk))
                                    (:delegation tk) (assoc :delegation (str/lower-case (:delegation tk)))
                                    (seq users) (assoc :candidate-users users)
                                    (seq groups) (assoc :candidate-groups groups)
                                    (:due-date tk) (assoc :due (:due-date tk))
                                    (:follow-up-date tk) (assoc :follow-up (:follow-up-date tk))
                                    (:priority tk) (assoc :priority (long (:priority tk))))
                                  (:create-time tk))))
                    (note! :wait (:id ai) "user task has no task row"))

                  ("receiveTask" "intermediateMessageCatch" "intermediateSignalCatch"
                                 "intermediateConditional")
                  (if-let [s (claim! (subscription ex (:act-id ai)))]
                    (sub-wait! t s)
                    (if-let [j (claim! (timer-job ex (:act-id ai)))]
                      (timer-wait! t j)
                      (note! :wait (:id ai) "catch event has no subscription")))

                  "intermediateTimer"
                  (if-let [j (claim! (timer-job ex (:act-id ai)))]
                    (timer-wait! t j)
                    (note! :wait (:id ai) "timer event has no job"))

                  "callActivity"
                  (if (:call-proc-inst-id ai)
                    (emit! (ev! :call/started {:step-id (:step-id t) :process-step (:process-step t)
                                               :called-run-id (ids/uuid (:call-proc-inst-id ai))}
                                (:start-time ai)))
                    (note! :wait (:id ai) "call activity has no called instance"))

                  "eventBasedGateway"
                  (doseq [f (:out e)]
                    (let [to (get-in model [:flows f :to])
                          kid {:step-id (step-of (:id ai) to) :process-step to :scope (:step-id t)
                               :at (:start-time ai)}]
                      (emit! (ev! :flow/taken {:flow-id f :from-step (:step-id t) :to-step (:step-id kid)}
                                  (:start-time ai)))
                      (add-token! kid)
                      (if-let [s (claim! (subscription ex to))]
                        (sub-wait! kid s)
                        (if-let [j (claim! (timer-job ex to))]
                          (timer-wait! kid j)
                          (note! :wait (:id ai) (str "event gateway branch " to " has no event"))))))

                  ("subProcess" "transaction" "multiInstanceBody") nil

                  ;; service-like tasks: an external task, or a continuation job
                  (if-let [x (first (filter #(= (:id ai) (:act-inst-id %)) external-tasks))]
                    (do
                      (vswap! used conj (:id x))
                      (vswap! job-steps assoc (:id x) (:step-id t))
                      (when (:worker-id x)
                        (vswap! locks conj {:job-id (ids/uuid (:id x)) :owner (:worker-id x)
                                            :until (:lock-exp-time x)}))
                      (emit! (ev! :job/created
                                  (cond-> {:job-id (ids/uuid (:id x)) :step-id (:step-id t)
                                           :process-step (:process-step t) :kind :external-task
                                           :topic (:topic-name x) :priority (long (or (:priority x) 0))}
                                    (some? (:retries x)) (assoc :retries (min 100 (max 0 (long (:retries x)))))
                                    (= 2 (:suspension-state x)) (assoc :suspended true)
                                    (#{:send-task :business-rule-task :intermediate-throw-event :end-event} (:type e))
                                    (assoc :activity-type (get {:send-task "sendTask"
                                                                :business-rule-task "businessRuleTask"
                                                                :intermediate-throw-event "intermediateMessageThrowEvent"
                                                                :end-event "messageEndEvent"}
                                                               (:type e))))
                                  (:start-time ai))))
                    (note! :wait (:id ai)
                           (str "activity " (:act-id ai) " (" (:act-type ai) ") has no translatable wait state")))))))))
      ;; 2. async continuations: a token at the activity, waiting for its job
      (doseq [j (filter #(= "async-continuation" (:handler-type %)) jobs)]
        (let [ex (execs (:execution-id j))
              pstep (:act-id ex)
              cfg (str (:handler-cfg j))
              after? (str/includes? cfg "listener")
              flow (second (re-find #"take\$(.+)$" cfg))
              t {:key (:id j) :step-id (step-of "async" (:id j)) :process-step pstep
                 :scope (enclosing-scope (:execution-id j)) :at (or (:duedate j) started-at)}]
          (if (and pstep (element model pstep))
            (do (claim! j)
                (add-token! (assoc t :at started-at))
                (emit! (job-event j t :async (cond-> {:phase (if after? :after :before)}
                                               flow (assoc :flows [flow])))))
            (note! :job (:id j) "async continuation has no activity in the deployed model"))))
      ;; 3. boundary events and event subprocess starts, from their jobs and subscriptions
      (let [artifact (fn [pstep ex-id] (or (first (filter #(and (= pstep (:handler-cfg %)) (= ex-id (:execution-id %))
                                                                (#{"timer-transition" "timer-start-event-subprocess"} (:handler-type %)))
                                                          jobs))
                                           (first (filter #(and (= pstep (:activity-id %)) (= ex-id (:execution-id %)))
                                                          subscriptions))))
            boundary-for (fn [host-token host-pstep]
                           (for [e (sort-by :loc (vals (:elements model)))
                                 :when (and (= :boundary-event (:type e)) (= host-pstep (:attached-to e))
                                            (#{:message :signal :timer :conditional :error :escalation}
                                             (get-in e [:event :kind])))]
                             [host-token e]))]
        (doseq [[ht e] (mapcat (fn [ai] (when-let [ht (tokens-by-ai (:id ai))]
                                          (when (element model (:act-id ai))
                                            (boundary-for ht (:act-id ai)))))
                               (sort-by (juxt :start-time :id) plain-ais))]
          (let [kind (get-in e [:event :kind])
                a (artifact (:id e) (:exec ht))
                t {:step-id (step-of (:key ht) (:id e)) :process-step (:id e) :scope (:step-id ht)
                   :at (:at ht)}]
            (cond
              (#{:error :escalation} kind) (add-token! t)
              (nil? a) (note! :boundary (:id e) "armed boundary event has no job or subscription")
              :else
              (do (claim! a)
                  (add-token! t)
                  (if (:handler-type a) (timer-wait! t a) (sub-wait! t a))))))
        ;; event subprocess starts: artifacts on a scope execution whose element is an ESP start
        (doseq [a (concat (filter #(= "timer-start-event-subprocess" (:handler-type %)) jobs)
                          (filter #(and (not (@used (:id %)))
                                        (= :start-event (el-type (:activity-id %))))
                                  subscriptions))]
          (let [pstep (or (:handler-cfg a) (:activity-id a))
                scope (scope-of-exec (:execution-id a))]
            (if (and (element model pstep) scope)
              (let [t {:step-id (step-of "esp" scope pstep) :process-step pstep :scope scope :at started-at}]
                (claim! a)
                (add-token! t)
                (if (:handler-type a) (timer-wait! t a) (sub-wait! t a)))
              (note! :event-subprocess (:id a) "event subprocess start has no scope or element")))))
      ;; 4. parallel and inclusive joins: one token, one arrival per waiting activity instance;
      ;; an inclusive join fires when its next arrival (or a token leaving) settles the run
      (doseq [[g ais] (group-by :act-id join-ais)]
        (let [e (element model g)
              others (reduce into #{} (map (fn [t] #{(:process-step t)}) @tokens))
              open-elsewhere (reachable-from model (disj others g))
              incoming (:in e)
              arrived-flows (vec (remove #(contains? open-elsewhere (get-in model [:flows % :from])) incoming))
              n (count ais)
              flows (vec (take n (distinct (concat arrived-flows incoming))))
              j {:step-id (step-of "join" g) :process-step g
                 :scope (scope-of-ai (first ais)) :at (apply min-key #(.toEpochMilli ^Instant %) (map :start-time ais))}]
          (if (< (count incoming) n)
            (note! :join g "more arrivals than incoming flows")
            (do (add-token! j)
                (doseq [[i f] (map-indexed vector flows)]
                  (emit! (ev! :flow/taken {:flow-id f :from-step (step-of "arrival" g i) :to-step (:step-id j)}
                              (:start-time (nth ais i))))))))))
    ;; 4b. compensation subscriptions, oldest first as the engine keeps them. Camunda names the
    ;; handler: a scope's own subscription (kept with its event scope) has the scope element and
    ;; the event scope execution as configuration.
    (doseq [s (sort-by (juxt :created :id) (filter #(= "compensate" (:event-type %)) subscriptions))]
      (let [scope (subscribed-scope (:execution-id s))
            holder-exec (:configuration s)
            b (when-not holder-exec
                (first (filter #(and (= :boundary-event (:type %)) (= (:activity-id s) (:handler %))
                                     (= :compensation (get-in % [:event :kind])))
                               (sort-by :loc (vals (:elements model))))))
            named (element model (:activity-id s))
            esp? (= :event-sub-process (:type named))
            activity (cond esp? (:scope named) holder-exec (:activity-id s) :else (:attached-to b))
            handler (when-not holder-exec (:handler b))
            pstep (cond holder-exec (:activity-id s)
                        :else (or (:mi-body (element model handler)) handler))]
        (cond
          (nil? scope) (note! :compensation (:id s) "compensation subscription of a scope that no longer exists")
          (not (element model activity)) (note! :compensation (:id s) (str "no compensable activity for handler " (:activity-id s)))
          (and holder-exec (not (event-scopes holder-exec))) (note! :compensation (:id s) "compensated scope has no event scope")
          :else
          (do (claim! s)
              (when holder-exec (vswap! held conj holder-exec))
              (emit! (ev! :compensation/subscribed
                          (cond-> {:subscription-id (ids/uuid (:id s)) :scope-id scope
                                   :activity activity :process-step pstep}
                            holder-exec (assoc :holder (holder-of holder-exec)))
                          (t-max (:created s) started-at)))))))
    ;; 5. variables, one event each, in a stable order
    (let [token-of-ai (fn [ai-id] (:step-id (tokens-by-ai ai-id)))
          open-ais-on (fn [exec-id] (filter #(= exec-id (:execution-id %)) plain-ais))
          scope-of-var
          (fn [{:keys [var-scope task-id]}]
            (let [x (execs var-scope)]
              (cond
                (and task-id (some #(= task-id (:task-id %)) activities))
                (token-of-ai (:id (first (filter #(= task-id (:task-id %)) activities))))
                (nil? x) nil
                (@held var-scope) (holder-of var-scope)
                (= var-scope proc-id) run-id
                :else
                (let [ais (open-ais-on var-scope)
                      kids (filter #(= var-scope (:parent-id %)) executions)
                      kid-ais (mapcat #(open-ais-on (:id %)) kids)]
                  (cond
                    (seq ais) (token-of-ai (:id (or (first (filter #(str/ends-with? (:act-id %) body-suffix) ais))
                                                    (first (sort-by :start-time ais)))))
                    (= 1 (count kid-ais)) (token-of-ai (:id (first kid-ais)))
                    (:is-concurrent x) nil
                    :else (or (scope-of-exec var-scope) nil))))))
          vars (sort-by (juxt :var-scope :name) variables)]
      (doseq [vr vars]
        (let [scope (scope-of-var vr)
              [st v file] (value vr blobs {:owner run-id :max-bytes max-binary-bytes})
              task-local (:task-id vr)]
          (cond
            (nil? scope) (note! :variable (str (:name vr) "@" (:var-scope vr))
                                "local variable of a scope that no longer exists")
            (= :skip st) (note! :variable (:name vr) v)
            :else
            (do
              (when file (vswap! files conj file))
              (emit! (ev! :variable/set
                          (cond-> {:name (:name vr) :scope scope :value v}
                            task-local (assoc :task-id (ids/uuid task-local)))
                          (or (some (fn [t] (when (= scope (:step-id t)) (:at t))) @tokens) started-at)))))))
      ;; 6. incidents
      (doseq [i incidents]
        (let [jid (when (#{"failedJob" "failedExternalTask"} (:incident-type i)) (:configuration i))
              step (or (get @job-steps jid)
                       (some (fn [t] (when (and (= (:activity-id i) (:process-step t))
                                                (= (:execution-id i) (:exec t)))
                                       (:step-id t)))
                             @tokens))
              kind (case (:incident-type i)
                     "failedJob" :failed-job
                     "failedExternalTask" :failed-external-task
                     :custom)]
          (if (and step (or jid (= :custom kind)))
            (emit! (ev! :incident/raised
                        (cond-> {:incident-id (ids/uuid (:id i)) :step-id step :kind kind
                                 :message (:incident-msg i)}
                          jid (assoc :job-id (ids/uuid jid))
                          (= :custom kind) (assoc :incident-type (:incident-type i)
                                                  :configuration (:configuration i)))
                        (or (:incident-timestamp i) started-at)))
            (note! :incident (:id i) "incident does not belong to a translated step")))))
    ;; 7. what is left over and run state
    (doseq [j jobs :when (not (@used (:id j)))]
      (note! :job (:id j) (str "job of type " (:handler-type j) " not translated")))
    (doseq [s subscriptions :when (not (@used (:id s)))]
      (note! :subscription (:id s) (str (:event-type s) " subscription not translated")))
    (doseq [x external-tasks :when (not (@used (:id x)))]
      (note! :external-task (:id x) "external task not translated"))
    (doseq [t tasks :when (not (@used (:id t)))]
      (note! :task (:id t) "task not translated"))
    (doseq [e executions :when (and (:is-event-scope e) (not (@held (:id e))))]
      (note! :compensation (:id e) "compensation event scope without a translated subscription"))
    (let [events @events
          suspended? (= 2 (:suspension-state proc-exec))
          head (ev! :run/started
                    (cond-> {:definition-id definition-id :root-id run-id}
                      business-key (assoc :business-key business-key)
                      parent (assoc :parent parent))
                    started-at)
          marker (ev! :run/imported {:source ids/source :source-id proc-id} started-at)]
      {:events (-> [head marker] (into events)
                   (cond-> suspended? (conj (ev! :run/suspension-set {:suspended true} started-at))))
       :locks @locks
       :files @files
       :skipped @skipped
       :tokens (count @tokens)})))
