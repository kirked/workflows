;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.engine.generative.models
  "test.check generator of executable model EDN (wf.schema.model shape). A block tree is generated
   (and shrunk), then `build` turns it into elements and flows.

   Soundness rules, so that a model never deadlocks by construction:
   - blocks are well nested with one entry and one exit; terminal branches (terminate end, error
     end) occur only as direct branches of a fork
   - an error end occurs only inside a subprocess with a boundary that catches its code
   - every loop body starts with a wait, so no cycle runs without a command
   - a non-interrupting boundary handler is wrapped in a subprocess (it may run several times at
     once, and instances must not mix at joins) and ends in its own none end; an interrupting
     one merges back through an exclusive gateway after the host
   - no inclusive pair under a fork that is itself inside a loop: a sibling token could reach
     the join through the back edge, which the structural join rule (rightly) never lets pass"
  (:require [clojure.test.check.generators :as gen]))

(def var-names ["c0" "c1" "c2" "c3"])
(def msg-names ["m0" "m1"])
(def sig-names ["s0" "s1"])
(def error-codes ["E0" "E1" "E2"])

;;; tree generators

(def ^:private gen-cond (gen/elements var-names))
(def ^:private gen-msg (gen/elements msg-names))
(def ^:private gen-sig (gen/elements sig-names))

(def ^:private gen-wait
  (gen/one-of
   [(gen/return {:t :leaf :kind :user})
    (gen/return {:t :leaf :kind :user})
    (gen/return {:t :leaf :kind :external})
    (gen/fmap (fn [n] {:t :leaf :kind :recv :name n}) gen-msg)
    (gen/fmap (fn [n] {:t :leaf :kind :c-msg :name n}) gen-msg)
    (gen/fmap (fn [n] {:t :leaf :kind :c-sig :name n}) gen-sig)
    (gen/return {:t :leaf :kind :c-timer})]))

(declare block)

(def ^:private gen-nowait
  (gen/elements [{:t :leaf :kind :manual} {:t :leaf :kind :plain} {:t :leaf :kind :throw}]))

(defn- gen-boundary
  [ctx size]
  (gen/bind
   (gen/frequency
    [[3 (gen/fmap (fn [[k n i]] {:kind k :name n :int? i})
                  (gen/tuple (gen/elements [:message :signal]) (gen/elements [0 1]) gen/boolean))]
     [2 (gen/fmap (fn [i] {:kind :timer :int? i}) gen/boolean)]
     [1 (gen/return {:kind :cycle :int? false})]
     [3 (gen/fmap (fn [c] {:kind :error :code c :int? true})
                  (gen/elements (conj error-codes "")))]])
   (fn [b]
     (gen/fmap (fn [h] (assoc b :handler h))
               (if (pos? size) (block ctx size) (gen/frequency [[3 gen-wait] [2 gen-nowait]]))))))

(defn- boundary-codes
  [bs]
  (into #{} (mapcat (fn [{:keys [kind code]}]
                      (when (= :error kind) (if (= "" code) error-codes [code]))))
        bs))

(defn- gen-boundaries
  [ctx size]
  (gen/frequency [[5 (gen/return [])]
                  [3 (gen/vector (gen-boundary ctx size) 1)]
                  [1 (gen/vector (gen-boundary ctx size) 2)]]))

(defn- gen-branches
  "Branch 0 is a normal block; others may be terminal."
  [ctx size n term-weight]
  (gen/bind
   (gen/vector (gen/frequency
                [[(- 20 term-weight) (gen/return :block)]
                 [(quot term-weight 2) (gen/return :terminate)]
                 [(quot term-weight 2) (if (seq (:codes ctx))
                                         (gen/fmap (fn [c] [:error c]) (gen/elements (vec (:codes ctx))))
                                         (gen/return :terminate))]])
               (dec n))
   (fn [kinds]
     (apply gen/tuple
            (map (fn [k] (cond (= k :block) (block ctx size)
                               (= k :terminate) (gen/return {:t :terminate})
                               :else (gen/return {:t :error-end :code (second k)})))
                 (cons :block kinds))))))

(defn- fork
  [t ctx size term-weight]
  (let [ctx (cond-> ctx (and (#{:par :inc} t) (:in-loop? ctx)) (assoc :loop-fork? true))]
    (gen/bind (gen/choose 2 3)
              (fn [n]
                (gen/fmap (fn [bs] {:t t :branches bs
                                    :conds (vec (take n (cycle var-names)))})
                          (gen-branches ctx (quot size 2) n term-weight))))))

(defn block
  "Block generator; size bounds the depth and breadth."
  [ctx size]
  (let [size (long size)
        sub (fn [ctx size]
              (gen/bind (gen-boundaries ctx (quot size 3))
                        (fn [bs]
                          (let [codes (into (:codes ctx #{}) (boundary-codes bs))
                                ictx {:codes codes}]
                            (gen/fmap (fn [body] {:t :sub :body body :boundaries bs})
                                      (block ictx (quot size 2)))))))
        leaf (gen/bind (gen/frequency [[4 gen-wait] [2 gen-nowait]])
                       (fn [l]
                         (if (#{:manual :plain :throw} (:kind l))
                           (gen/return l)
                           (gen/fmap #(assoc l :boundaries %)
                                     (if (#{:c-msg :c-sig :c-timer} (:kind l))
                                       (gen/return [])
                                       (gen-boundaries ctx (quot size 3)))))))]
    (if (<= size 1)
      leaf
      (gen/frequency
       (cond-> [[3 leaf]
                [4 (gen/fmap (fn [xs] {:t :seq :items xs})
                             (gen/vector (block ctx (quot size 2)) 2 3))]
                [2 (fork :xor ctx size 6)]
                [2 (fork :par ctx size 2)]
                [2 (sub ctx size)]
                [1 (gen/fmap (fn [bs] {:t :ebg :branches bs})
                             (gen/vector (gen/fmap (fn [[c n t]] {:kind c :name n :then t})
                                                   (gen/tuple (gen/elements [:message :signal :timer])
                                                              (gen/elements [0 1])
                                                              (block ctx (quot size 3))))
                                         2 3))]
                [2 (let [lctx (assoc ctx :in-loop? true)]
                     (gen/fmap (fn [[w b c]] {:t :loop :body {:t :seq :items [w b]} :cond c})
                               (gen/tuple gen-wait (block lctx (quot size 2)) gen-cond)))]]
         (not (:loop-fork? ctx)) (conj [2 (fork :inc ctx size 6)]))))))

(def gen-tree
  (gen/sized (fn [n] (block {} (min 18 (+ 3 (quot n 5)))))))

;;; build

(def ^:dynamic *b* nil)
(def ^:dynamic *scope* nil)

(defn- el!
  [type props]
  (let [n (:n (swap! *b* update :n inc))
        id (str "e" n)]
    (swap! *b* assoc-in [:elements id]
           (merge {:id id :type type :scope *scope* :loc [n 0] :in [] :out [] :exclusive? true} props))
    id))

(defn- link!
  [from to & {:keys [cond default?]}]
  (let [n (:n (swap! *b* update :n inc))
        id (str "f" n)]
    (swap! *b* (fn [b]
                 (-> b
                     (assoc-in [:flows id] (cond-> {:id id :from from :to to :scope *scope* :loc [n 1]}
                                             cond (assoc :condition [:el/raw :juel (str "${" cond "}")])))
                     (update-in [:elements from :out] conj id)
                     (update-in [:elements to :in] conj id)
                     (cond-> default? (assoc-in [:elements from :default] id)))))
    id))

(declare build-block)

(defn- build-seq
  [items]
  (let [bs (mapv build-block items)]
    (doseq [[[_ x] [e _]] (partition 2 1 bs)] (link! x e))
    [(ffirst bs) (second (peek bs))]))

(defn- fork-pair
  "Gateway fork and join of type gt; conditions on all branches but the last (a default) when conditional?"
  [gt branches conds conditional?]
  (let [f (el! gt {})
        bs (mapv build-block branches)
        live (filterv (comp some? second) bs)
        j (el! gt {})
        last-i (dec (count bs))]
    (doseq [[i [e _]] (map-indexed vector bs)]
      (if conditional?
        (if (= i last-i)
          (link! f e :default? true)
          (link! f e :cond (nth conds i)))
        (link! f e)))
    (doseq [[_ x] live] (link! x j))
    [f j]))

(defn- leaf-element
  [{:keys [kind name]}]
  (case kind
    :user (el! :user-task {})
    :external (el! :service-task {:impl {:kind :external :topic [:el/lit "t"]}})
    :recv (el! :receive-task {:message {:name [:el/lit name]}})
    :c-msg (el! :intermediate-catch-event {:event {:kind :message :name [:el/lit name]}})
    :c-sig (el! :intermediate-catch-event {:event {:kind :signal :name [:el/lit name]}})
    :c-timer (el! :intermediate-catch-event {:event {:kind :timer :duration [:el/lit "PT1H"]}})
    :manual (el! :manual-task {})
    :plain (el! :task {})
    :throw (el! :intermediate-throw-event {:event {:kind :none}})))

(defn- boundary-event
  [host {:keys [kind name code int?]}]
  (el! :boundary-event
       {:attached-to host :interrupting? (boolean int?)
        :event (case kind
                 :message {:kind :message :name [:el/lit (nth msg-names name)]}
                 :signal {:kind :signal :name [:el/lit (nth sig-names name)]}
                 :timer {:kind :timer :duration [:el/lit "PT30M"]}
                 :cycle {:kind :timer :cycle [:el/lit "R3/PT10M"]}
                 :error (cond-> {:kind :error :ref (str "R" code) :error-code-variable "errCode"}
                          (not= "" code) (assoc :code code)))}))

(defn- with-boundaries
  "Attach boundaries to host (created in the current scope); returns [entry exit]."
  [host bs]
  (let [merge-gw (when (some :int? bs) (el! :exclusive-gateway {}))]
    (doseq [{:keys [int? handler] :as b} bs]
      (let [be (boundary-event host b)
            ;; a non-interrupting handler can run several times at once; a scope of its own keeps
            ;; their tokens from mixing at joins
            [e x] (build-block (if (or int? (= :leaf (:t handler)))
                                 handler
                                 {:t :sub :body handler :boundaries []}))]
        (link! be e)
        (if int?
          (when x (link! x merge-gw))
          (when x (link! x (el! :end-event {:event {:kind :none}}))))))
    (when merge-gw (link! host merge-gw))
    [host (or merge-gw host)]))

(defn- build-block
  [{:keys [t] :as b}]
  (case t
    :leaf (with-boundaries (leaf-element b) (:boundaries b))
    :seq (build-seq (:items b))
    :xor (fork-pair :exclusive-gateway (:branches b) (:conds b) true)
    :par (fork-pair :parallel-gateway (:branches b) nil false)
    :inc (fork-pair :inclusive-gateway (:branches b) (:conds b) true)
    :loop (let [e (el! :exclusive-gateway {})
                [be bx] (build-block (:body b))
                x (el! :exclusive-gateway {})
                out (el! :exclusive-gateway {})]
            (link! e be)
            (link! bx x)
            (link! x e :cond (:cond b))
            (link! x out :default? true)
            [e out])
    :sub (let [s (el! :sub-process {})
               [e x] (binding [*scope* s]
                       (let [st (el! :start-event {:event {:kind :none}})
                             [be bx] (build-block (:body b))
                             en (el! :end-event {:event {:kind :none}})]
                         (link! st be) (link! bx en) [st en]))]
           (with-boundaries s (:boundaries b)))
    :terminate [(el! :end-event {:event {:kind :terminate}}) nil]
    :error-end [(el! :end-event {:event {:kind :error :ref (str "R" (:code b)) :code (:code b)}}) nil]
    :ebg (let [g (el! :event-based-gateway {})
               m (el! :exclusive-gateway {})]
           (doseq [{:keys [kind name then]} (:branches b)]
             (let [c (el! :intermediate-catch-event
                          {:event (case kind
                                    :message {:kind :message :name [:el/lit (nth msg-names name)]}
                                    :signal {:kind :signal :name [:el/lit (nth sig-names name)]}
                                    :timer {:kind :timer :duration [:el/lit "PT1H"]})})
                   [e x] (build-block then)]
               (link! g c) (link! c e) (when x (link! x m))))
           [g m])))

(defn build
  "Block tree to a model map (wf.schema.model)."
  [tree]
  (binding [*b* (atom {:n 0 :elements {} :flows {}})
            *scope* "gen"]
    (let [st (el! :start-event {:event {:kind :none}})
          [e x] (build-block tree)
          en (el! :end-event {:event {:kind :none}})]
      (link! st e)
      (link! x en)
      {:model/key "gen" :model/executable? true
       :elements (:elements @*b*) :flows (:flows @*b*) :unsupported []})))

(def gen-model (gen/fmap build gen-tree))
