;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.core
  "Import from Camunda 7 (DESIGN 11): orchestration of the steps and the reports.

   A config map `cfg` holds :ds :kind (the target), :source (wf.import.source handle) and optional
   :clock :ids :max-binary-bytes (limit of a file variable, default 10 MiB). `import-scope!` does scopes :definitions, :running and :full in one go; the steps can also
   be called singly: `warm!`, `delta!`, `activate!`, `verify`, `dry-run`. Everything is recorded in
   wf.import_items, so each call resumes where the last stopped."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [wf.bpmn.multi-instance :as mi]
            [wf.bpmn.parse :as bpmn]
            [wf.import.definitions :as definitions]
            [wf.import.dry :as dry]
            [wf.import.history :as history]
            [wf.import.identity :as identity]
            [wf.import.ids :as ids]
            [wf.import.items :as items]
            [wf.import.runs :as runs]
            [wf.import.source :as source]
            [wf.import.tree :as tree]
            [wf.service.definition :as definition]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as svc-identity])
  (:import (java.time Instant)))

(defn services
  "The services the steps need, from the target ds and kind."
  [{:keys [ds kind clock ids max-binary-bytes]}]
  (let [base (cond-> {:ds ds :kind kind}
               clock (assoc :clock clock)
               ids (assoc :ids ids)
               max-binary-bytes (assoc :max-binary-bytes max-binary-bytes))]
    {:items (runs/service (assoc base :load-model (deploy/model-loader kind)))
     :deploy (deploy/service base)
     :definition (definition/service base)
     :identity (svc-identity/service base)}))

;;; Progress

(defn- put-import!
  [svc status data]
  (items/put! svc (:ds svc) :import "camunda7" {:status status :data data :now (Instant/now)}))

(defn status
  "Progress for GET /api/status/import: the import record, the background history and item counts
   per kind and status."
  [{:keys [ds kind]}]
  (let [svc {:ds ds :kind kind}
        main (items/get-item svc ds :import "camunda7")]
    {:import (when main {:status (:status main) :updated-at (:updated-at main) :data (:data main)})
     :history (history/progress {:ds ds :kind kind})
     :items (items/counts svc ds)}))

;;; Preconditions

(defn preconditions
  "Findings that stop a running or full import: tenants."
  [src]
  (cond-> []
    (seq (source/tenants src)) (conj {:what :tenants :reason "the source has tenants, which are not supported"})))

(defn- open-batches
  [src]
  (try (-> (source/row src "SELECT COUNT(*) AS n FROM {ACT_RU_BATCH}") :n long)
       (catch Exception _ 0)))

;;; Steps

(defn definitions!
  "Identity data and deployments."
  [{:keys [source] :as cfg}]
  (let [sv (services cfg)
        i (identity/import! (:identity sv) source)
        d (definitions/import! (:items sv) (:deploy sv) (:definition sv) source)]
    {:identity (dissoc i :skipped) :definitions (dissoc d :skipped)
     :skipped (into (vec (:skipped i)) (:skipped d))}))

(defn- roots
  [src]
  (mapv :id (source/root-runs src)))

(defn warm!
  "Imports every open run tree not yet imported, as held runs. Returns counts and the report."
  [{:keys [source ds] :as cfg}]
  (let [{svc :items} (services cfg)
        results (volatile! [])]
    (doseq [root (roots source)
            :let [item (items/get-item svc ds :run root)]
            :when (not (#{:done :skipped :withdrawn} (:status item)))]
      (let [r (try (runs/import-tree! svc source root {})
                   (catch Exception e
                     (items/put! svc ds :run root {:status :failed :reason (ex-message e)})
                     {:status :failed :reason (ex-message e) :skipped []}))]
        (vswap! results conj (assoc r :source-id root))))
    {:imported (count (filter #(= :done (:status %)) @results))
     :skipped-runs (vec (for [r @results :when (not= :done (:status r))]
                          (select-keys r [:source-id :status :reason])))
     :skipped (vec (mapcat :skipped @results))}))

(defn delta!
  "After quiesce: re-imports trees whose source rows changed, withdraws those that ended or
   vanished, adds new ones. Returns counts."
  [{:keys [source ds] :as cfg}]
  (let [{svc :items} (services cfg)
        current (set (roots source))
        done (filter #(#{:done :skipped} (:status %)) (items/items svc ds :run))
        counts (volatile! {:unchanged 0 :replaced 0 :withdrawn 0 :added 0})]
    (doseq [item done]
      (let [sid (:source-id item)]
        (cond
          (not (contains? current sid))
          (do (when (= :done (:status item)) (runs/withdraw! svc sid "ended in the source"))
              (vswap! counts update :withdrawn inc))

          :else
          (let [fp (runs/fingerprint (source/tree-rows source (source/tree-run-ids source sid)))]
            (if (items/same-fingerprint? fp (:fingerprint item))
              (vswap! counts update :unchanged inc)
              (let [rev (inc (long (or (get-in item [:data :revision]) 0)))]
                (when (= :done (:status item)) (runs/withdraw! svc sid "changed in the source"))
                (runs/import-tree! svc source sid {:revision rev})
                (vswap! counts update :replaced inc)))))))
    (let [known (set (map :source-id (items/items svc ds :run)))]
      (doseq [root current :when (not (contains? known root))]
        (runs/import-tree! svc source root {})
        (vswap! counts update :added inc)))
    @counts))

(defn skipped-runs
  "Runs the importer could not translate, which activation refuses unless acknowledged."
  [{:keys [ds] :as cfg}]
  (let [{svc :items} (services cfg)]
    (mapv (fn [i] {:source-id (:source-id i) :reason (:reason i)})
          (filter #(= :skipped (:status %)) (items/items svc ds :run)))))

(defn acknowledge!
  "Records that the operator has seen the skipped runs; activation needs it."
  [{:keys [ds] :as cfg} who]
  (let [{svc :items} (services cfg)]
    (items/put! svc ds :import "acknowledged"
                {:status :done :data {:by who :runs (mapv :source-id (skipped-runs cfg))}})))

(defn activate!
  "Releases the held runs and arms the start events. Refuses while skipped runs are not
   acknowledged. Returns the number of runs activated."
  [{:keys [source ds] :as cfg}]
  (let [{svc :items dsvc :deploy} (services cfg)
        skipped (skipped-runs cfg)
        ack (items/get-item svc ds :import "acknowledged")]
    (when (and (seq skipped) (not= (set (map :source-id skipped)) (set (get-in ack [:data :runs]))))
      (throw (ex-info "skipped runs are not acknowledged" {:type :import/unacknowledged :runs skipped})))
    (let [n (runs/activate! svc)]
      (deploy/arm! dsvc (vec (distinct (map :key (source/process-definitions source)))) {})
      (put-import! svc :activated {:runs n})
      n)))

;;; Verification

(defn- count-wf
  [ds sql ids]
  (if (empty? ids)
    0
    (:n (jdbc/execute-one! ds (into [(str sql " IN (" (str/join "," (repeat (count ids) "?")) ")")] ids)
                           {:builder-fn rs/as-unqualified-lower-maps}))))

(defn verify
  "Row counts of the source against what the target holds for the imported runs. Skipped
   things (see the item data) account for any difference. Returns {:ok? :checks [..]}."
  [{:keys [source ds] :as cfg}]
  (let [{svc :items} (services cfg)
        done (filter #(= :done (:status %)) (items/items svc ds :run))
        sources (mapcat #(map :source-id (get-in % [:data :runs])) done)
        run-ids (mapv #(java.util.UUID/fromString (:run-id %)) (mapcat #(get-in % [:data :runs]) done))
        skipped (mapcat #(get-in % [:data :skipped]) done)
        skipped-n (fn [what] (count (filter #(= what (keyword (:what %))) skipped)))
        rows (source/tree-rows source (vec sources))
        check (fn [what src-n wf-n]
                {:what what :source src-n :skipped (skipped-n what) :target wf-n
                 :ok? (= (- src-n (skipped-n what)) wf-n)})
        checks [{:what :runs :source (count sources) :target (count run-ids)
                 :ok? (= (count sources) (count run-ids))}
                (check :task (count (:tasks rows))
                       (count-wf ds "SELECT COUNT(*) AS n FROM wf.tasks WHERE open AND run_id" run-ids))
                (check :external-task (count (:external-tasks rows))
                       (count-wf ds "SELECT COUNT(*) AS n FROM wf.jobs WHERE kind = 'external' AND run_id" run-ids))
                (check :incident (count (:incidents rows))
                       (count-wf ds "SELECT COUNT(*) AS n FROM wf.incidents WHERE open AND run_id" run-ids))]]
    {:ok? (every? :ok? checks) :checks checks :skipped (vec skipped)}))

;;; Dry run

(defn dry-run
  "Translates every open run against the models in the source (nothing is written) and advances
   each in memory with stub handlers. Returns {:runs [{:source-id :status ..}] :skipped [..]}."
  [{:keys [source]}]
  (let [defs (into {} (map (fn [d] [(ids/definition-uuid (:id d)) d])) (source/process-definitions source))
        models (memoize (fn [def-uuid]
                          (when-let [d (defs def-uuid)]
                            (let [r (source/definition-resource source (:id d))]
                              (some->> (when (:bytes r) (bpmn/parse (:bytes r)))
                                       (filter #(= (:key d) (:model/key %)))
                                       first
                                       mi/expand)))))
        out (volatile! [])
        skipped (volatile! [])]
    (doseq [root (roots source)]
      (let [pids (source/tree-run-ids source root)
            rows (source/tree-rows source pids)
            all (:activities rows)
            parents (into {} (for [ai all :when (:call-proc-inst-id ai)]
                               [(:call-proc-inst-id ai) ai]))]
        (doseq [p pids]
          (let [own (into {} (map (fn [[k v]] [k (if (and (sequential? v) (not= :links k))
                                                   (filterv #(or (= p (:proc-inst-id %)) (= p (:process-instance-id %))) v)
                                                   v)]))
                          rows)
                def-uuid (ids/definition-uuid (:proc-def-id (first (filter #(= p (:id %)) (:executions rows)))))
                model (models def-uuid)
                run-id (ids/uuid p)]
            (if-not model
              (vswap! out conj {:source-id p :status :no-model})
              (let [t (tree/translate {:model model :run-id run-id :definition-id def-uuid :proc-id p
                                       :rows own :now (Instant/now)
                                       :parent (when-let [ai (parents p)]
                                                 {:run-id (ids/uuid (:proc-inst-id ai))
                                                  :step-id (ids/derived "step" (ids/uuid (:proc-inst-id ai)) (:id ai))})})
                    r (dry/advance {:model model :run-id run-id :definition-id def-uuid :events (:events t)})]
                (vswap! skipped into (map #(assoc % :run p) (:skipped t)))
                (vswap! out conj (assoc r :source-id p))))))))
    {:runs @out :skipped @skipped}))

;;; Whole import

(defn import-scope!
  "scope :definitions, :running or :full. :full also queues the background history, which
   wf.import.history runs after activation. Returns a report."
  [{:keys [source] :as cfg} scope]
  (put-import! (:items (services cfg)) :running {:scope scope})
  (when (#{:running :full} scope)
    (let [t (preconditions source)
          b (open-batches source)]
      (when (or (seq t) (pos? b))
        (throw (ex-info "import refused"
                        {:type :import/refused :findings (cond-> t (pos? b) (conj {:what :batches :reason (str b " unfinished batches")}))})))))
  (let [d (definitions! cfg)
        r (when (#{:running :full} scope) (warm! cfg))
        report (cond-> {:scope scope :definitions d}
                 r (assoc :running r)
                 (= :full scope) (assoc :history {:status :pending
                                                  :reason "runs after activation (wf.import.history)"}))]
    (put-import! (:items (services cfg)) :done (select-keys report [:scope]))
    report))
