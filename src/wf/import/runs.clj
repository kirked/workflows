;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.runs
  "Import of running process instances (DESIGN 11.4): warm copy, delta, activation, withdrawal.

   A tree (a root run and the runs it calls) is one transaction. Its streams keep the source ids
   (wf.id) and carry :run/started and :run/imported first, then the events that put every token in
   place (wf.import.tree). Until :run/import-activated the runs are held: their jobs do not run,
   commands are refused and messages and signals do not reach them."
  (:require [clojure.walk :as walk]
            [next.jdbc :as jdbc]
            [wf.audit.chain :as chain]
            [wf.engine.evolve :as evolve]
            [wf.id :as id]
            [wf.import.files :as files]
            [wf.import.ids :as ids]
            [wf.import.items :as items]
            [wf.import.source :as source]
            [wf.import.tree :as tree]
            [wf.projection :as proj]
            [wf.projection.row :as row]
            [wf.schema.event :as ev]
            [wf.service.identity :as identity]
            [wf.store.events :as events]
            [wf.store.notify :as notify]
            [wf.store.sql :as sql])
  (:import (java.security MessageDigest)
           (java.time Instant)
           (java.time.temporal ChronoUnit)
           (java.util Arrays)))

(defn service
  "cfg: :ds :kind :load-model (fn [tx definition-id]) and optional :clock :ids :max-binary-bytes
   (the limit of a file variable; larger ones are left out and reported)."
  [{:keys [kind] :as cfg}]
  (merge {:clock #(Instant/now) :ids id/uuid7 :max-binary-bytes tree/default-max-bytes}
         cfg
         {:store (events/store kind)
          :identity (identity/service (select-keys cfg [:ds :kind :clock :ids]))}))

(defn- micros
  ^Instant [^Instant t]
  (.truncatedTo t ChronoUnit/MICROS))

(defn fingerprint
  "Hash of the source rows of a tree, stable across reads."
  ^bytes [rows]
  (let [norm (walk/postwalk (fn [x]
                              (cond (bytes? x) (str "bytes:" (Arrays/hashCode ^bytes x))
                                    (instance? Instant x) (str x) ; its print form has an identity hash
                                    (map? x) (into (sorted-map) x)
                                    :else x))
                            rows)
        md (MessageDigest/getInstance "SHA-256")]
    (.digest md (.getBytes (pr-str norm) "UTF-8"))))

(defn run-id
  "Id of the run imported from a source instance; a replaced copy (revision above 0) has its own."
  [source-id revision]
  (if (pos? (or revision 0)) (ids/derived "run" source-id revision) (ids/uuid source-id)))

;;; Writing streams

(defn- append!
  "Chains `pairs` ([{:at :event}]) onto a run stream; times never go backwards. Returns stored."
  [{:keys [store]} tx {:keys [run-id root-id period]} prior pairs {:keys [now op-id actor]}]
  (loop [[{:keys [at event]} & more :as ps] pairs
         prev (peek prior)
         out []]
    (if (empty? ps)
      out
      (let [at (micros (let [a (or at now)] (if (and prev (.isBefore ^Instant a (:at prev))) (:at prev) a)))
            e (chain/chain-event
               (:hash prev)
               (assoc event :stream/kind :run :stream/id run-id :seq (inc (or (:seq prev) 0))
                      :op-id op-id :actor actor :at at :recorded-at now :tenant-id nil
                      :root-id root-id))
            e (events/insert-event! store tx period e)]
        (recur more e (conj out e))))))

(defn- write-run!
  [{:keys [store] :as svc} tx {:keys [run-id root-id period pairs locks files]} ctx]
  (let [target {:run-id run-id :root-id root-id :period period}
        _ (files/store! svc tx period files (:now ctx))
        stored (append! svc tx target [] pairs ctx)
        after (reduce evolve/evolve nil stored)]
    (proj/project! tx {:run-id run-id :root-id root-id :op-id (:op-id ctx) :period period
                       :events stored :state-after after})
    (identity/task-grants! (:identity svc) tx stored ctx)
    (doseq [{:keys [job-id owner until]} locks]
      (sql/call (:stmts store) :job-lock tx
                {:job-id job-id :owner owner
                 :until (.atOffset ^Instant (or until (.plusSeconds ^Instant (:now ctx) 300))
                                   java.time.ZoneOffset/UTC)}))
    (notify/in-tx! (:kind svc) tx stored)
    {:stored stored :state after}))

;;; Reading a tree

(defn- proc-def
  [rows proc-id]
  (:proc-def-id (first (filter #(= proc-id (:id %)) (:executions rows)))))

(defn- plan
  "Everything needed to write a tree, or {:skip reason}: [{:proc-id :run-id :translation ...}]"
  [svc tx src root-source-id revision {:keys [now]}]
  (let [proc-ids (source/tree-run-ids src root-source-id)
        rows (source/tree-rows src proc-ids)
        parents (into {} (for [ai (:activities rows) :when (:call-proc-inst-id ai)]
                           [(:call-proc-inst-id ai)
                            {:proc-id (:proc-inst-id ai) :ai ai}]))
        rid (fn [proc-id] (run-id proc-id revision))
        root-run (rid root-source-id)
        runs (for [p proc-ids]
               (let [mine? (fn [r] (or (= p (:proc-inst-id r)) (= p (:process-instance-id r))))
                     own (into {} (map (fn [[k v]] [k (if (and (sequential? v) (not= :links k)) (filterv mine? v) v)])) rows)
                     own (assoc own :blobs (:blobs rows))
                     def-text (proc-def rows p)]
                 {:proc-id p :rows own :def-text def-text
                  :definition-id (some-> def-text ids/definition-uuid)
                  :parent (when-let [par (parents p)]
                            {:run-id (rid (:proc-id par))
                             :step-id (ids/derived "step" (rid (:proc-id par)) (:id (:ai par)))})
                  :business-key (:business-key (first (filter #(= p (:id %)) (:executions rows))))}))
        plans (mapv (fn [r]
                      (let [model (try ((:load-model svc) tx (:definition-id r)) (catch Exception _ nil))]
                        (if model
                          (assoc r :run-id (rid (:proc-id r)) :model model)
                          (assoc r :run-id (rid (:proc-id r)) :missing true))))
                    runs)]
    {:rows rows :root-run root-run :plans plans :fingerprint (fingerprint rows)
     :period (row/month-start (or (:start-time (first (filter #(= root-source-id (:proc-inst-id %)) (:started rows)))) now))}))

(defn- translate-all
  [plans {:keys [now max-binary-bytes]}]
  (mapv (fn [p]
          (if (:missing p)
            (assoc p :skipped [{:what :run :id (:proc-id p)
                                :reason (str "definition " (:def-text p) " is not imported")}])
            (merge p (tree/translate (assoc (select-keys p [:model :run-id :definition-id :rows :parent
                                                            :business-key])
                                            :proc-id (:proc-id p) :now now
                                            :max-binary-bytes max-binary-bytes)))))
        plans))

;;; Import

(defn- skipped-of
  [translated]
  (vec (mapcat (fn [t] (map #(assoc % :run (:proc-id t)) (:skipped t))) translated)))

(defn- item-data
  [translated revision]
  {:revision revision
   :runs (mapv (fn [t] {:source-id (:proc-id t) :run-id (str (:run-id t)) :tokens (:tokens t)}) translated)
   :skipped (skipped-of translated)})

(defn- put-item!
  [svc tx kind source-id status extra]
  (items/put! svc tx kind source-id (assoc extra :status status :now ((:clock svc)))))

(defn import-tree!
  "Imports (or re-imports as a new revision) the tree of one root source instance. Returns
   {:status :done|:skipped :reason :runs [run-id] :skipped [..]}."
  [{:keys [ds clock] :as svc} src root-source-id {:keys [revision] :or {revision 0}}]
  (let [now (micros (clock))
        pre (jdbc/with-transaction [tx ds]
              (plan svc tx src root-source-id revision {:now now}))]
    (items/ensure-partition! svc ds (:period pre))
    (jdbc/with-transaction [tx ds]
      (events/txid! (:store svc) tx)
      (let [translated (translate-all (:plans pre) {:now now :max-binary-bytes (:max-binary-bytes svc)})]
        (if-let [bad (first (filter :missing translated))]
          (do (put-item! svc tx :run root-source-id :skipped
                         {:reason (first (map :reason (:skipped bad)))
                          :fingerprint (:fingerprint pre) :data (item-data translated revision)})
              {:status :skipped :reason (first (map :reason (:skipped bad))) :skipped (skipped-of translated)})
          (let [op-id ((:ids svc))
                ctx {:now now :op-id op-id :actor nil}
                root (:root-run pre)]
            (doseq [t translated]
              (write-run! svc tx {:run-id (:run-id t) :root-id root :period (:period pre)
                                  :pairs (:events t) :locks (:locks t) :files (:files t)}
                          ctx))
            (put-item! svc tx :run root-source-id :done
                       {:fingerprint (:fingerprint pre) :data (item-data translated revision)})
            {:status :done :runs (mapv :run-id translated) :skipped (skipped-of translated)}))))))

;;; Withdraw and activate

(defn- stream-state
  [{:keys [store]} tx run-id]
  (when-let [r (events/find-run store tx run-id)]
    (let [prior (events/stream-events store tx (:period r) run-id)]
      {:run r :prior prior :state (reduce evolve/evolve nil prior)})))

(defn- append-decided!
  [svc tx run-id pairs ctx]
  (let [{:keys [run prior state]} (stream-state svc tx run-id)
        target {:run-id run-id :root-id (:root-id run) :period (:period run)}
        stored (append! svc tx target prior pairs ctx)
        after (reduce evolve/evolve state stored)]
    (proj/project! tx {:run-id run-id :root-id (:root-id run) :op-id (:op-id ctx) :period (:period run)
                       :events stored :state-before state :state-after after})
    stored))

(defn- pair
  [t data]
  {:event (ev/decided t data)})

(defn withdraw!
  "Ends the imported runs of a source tree without a trace in the live views: every open step is
   cancelled, the run ends canceled and its derived rows are hidden."
  [{:keys [ds clock] :as svc} root-source-id reason]
  (jdbc/with-transaction [tx ds]
    (events/txid! (:store svc) tx)
    (let [now (micros (clock))
          item (items/get-item svc tx :run root-source-id)
          ctx {:now now :op-id ((:ids svc)) :actor nil}
          run-ids (mapv #(java.util.UUID/fromString (:run-id %)) (get-in item [:data :runs]))]
      (doseq [rid (reverse run-ids)
              :let [{:keys [state]} (stream-state svc tx rid)]
              :when (and state (not (#{:completed :canceled :failed} (:run/status state))))]
        (append-decided! svc tx rid
                         (concat [(pair :run/import-withdrawn {:source ids/source :reason reason})]
                                 (for [[sid t] (sort-by (comp str key) (:tokens state))]
                                   (pair :step/cancelled {:step-id sid :process-step (:process-step t)
                                                          :reason :canceled}))
                                 [(pair :run/ended {:status :canceled :reason "import withdrawn"})
                                  (pair :history/deleted {:target-stream-id rid :mode :hide :seqs []
                                                          :reason "import withdrawn"})])
                         ctx))
      (items/put! svc tx :run root-source-id
                  {:status :withdrawn :reason reason :fingerprint (:fingerprint item)
                   :data (:data item) :now now})
      {:withdrawn run-ids})))

(defn activate!
  "Ends the hold of every imported run that is done and not yet active."
  [{:keys [ds clock] :as svc}]
  (let [done (jdbc/with-transaction [tx ds] (items/items svc tx :run))
        n (volatile! 0)]
    (doseq [item done
            :when (and (= :done (:status item)) (not (get-in item [:data :activated])))]
      (jdbc/with-transaction [tx ds]
        (events/txid! (:store svc) tx)
        (let [now (micros (clock))
              ctx {:now now :op-id ((:ids svc)) :actor nil}]
          (doseq [r (get-in item [:data :runs])
                  :let [rid (java.util.UUID/fromString (:run-id r))]]
            (append-decided! svc tx rid [(pair :run/import-activated {:source ids/source})] ctx)
            (vswap! n inc))
          (items/put! svc tx :run (:source-id item)
                      {:status :done :fingerprint (:fingerprint item)
                       :data (assoc (:data item) :activated true) :now now}))))
    @n))
