(ns wf.audit.sealer
  "The background sealing job and scheduled verification (DESIGN 6.5), seal status and metrics.
  Every node may run it; the database admits one sealer at a time (PostgreSQL advisory lock, the
  H2 commit lock), so nodes take turns."
  (:require [com.brunobonacci.mulog :as mu]
            [wf.audit.keys :as keys]
            [wf.audit.seal :as seal]
            [wf.audit.verify :as verify])
  (:import (java.time Instant)
           (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

(set! *warn-on-reflection* true)

(def defaults
  {:interval-ms 60000
   :wait-ms 5000
   :verify {:enabled? true :interval-ms 3600000 :full-interval-ms 86400000}})

(defn- now-ms ^long [] (System/currentTimeMillis))

(defn tick!
  "One sealing pass followed by anchoring whatever the anchor lacks. Returns the seal result."
  [{:keys [deps cfg state]}]
  (let [result (try (seal/seal-once! (assoc deps :wait-ms (:wait-ms cfg)))
                    (catch Throwable t
                      (mu/log ::seal-failed :exception t)
                      {:status :error :message (ex-message t)}))]
    (swap! state (fn [s] (-> s
                             (update-in [:runs (:status result)] (fnil inc 0))
                             (assoc :last-run {:status (:status result) :at (str (Instant/now))}))))
    (when (= :deferred (:status result))
      (mu/log ::seal-deferred :mulog/level :warn :blocked (:blocked result)))
    (try (when (:anchor deps) (seal/anchor-pending! deps))
         (catch Throwable t
           (swap! state update :anchor-errors (fnil inc 0))
           (mu/log ::anchor-failed :mulog/level :warn :exception t)))
    result))

(defn verify!
  "Runs verification now and records it. opts as wf.audit.verify/verify."
  [{:keys [deps state]} opts]
  (let [r (verify/verify deps opts)
        errors (filterv #(= :error (:severity %)) (:findings r))]
    (swap! state assoc :verify {:ok (:ok r) :at (str (Instant/now)) :ms (now-ms)
                                :errors (count errors) :through-seal (:through-seal r)
                                :scope (if (:from-seal opts) :incremental :full)})
    (when-not (:ok r)
      (mu/log ::verify-failed :mulog/level :error :errors (count errors)
              :findings (pr-str (mapv #(update-vals % str) (take 20 errors)))))
    r))

(defn- scheduled-verify! [{:keys [cfg state] :as sealer}]
  (try
    (let [v (:verify @state)
          full-due? (or (nil? (:full-at @state))
                        (>= (- (now-ms) (long (:full-at @state))) (long (get-in cfg [:verify :full-interval-ms]))))
          r (if (or full-due? (not (:ok v)) (nil? (:through-seal v)))
              (do (swap! state assoc :full-at (now-ms))
                  (verify! sealer {}))
              (verify! sealer {:from-seal (inc (long (:through-seal v)))}))]
      r)
    (catch Throwable t (mu/log ::verify-error :exception t))))

(defn start!
  "Starts the jobs. deps: :ds :kind :ring :anchor; cfg: see `defaults`. Returns the sealer."
  [deps cfg]
  (let [cfg (merge-with (fn [a b] (if (map? a) (merge a b) b)) defaults cfg)
        exec (Executors/newScheduledThreadPool
              2 (reify ThreadFactory
                  (newThread [_ r] (doto (Thread. ^Runnable r "wf-sealer") (.setDaemon true)))))
        sealer {:deps deps :cfg cfg :state (atom {}) :exec exec}]
    (.scheduleWithFixedDelay ^ScheduledExecutorService exec ^Runnable #(tick! sealer)
                             0 (long (:interval-ms cfg)) TimeUnit/MILLISECONDS)
    (when (get-in cfg [:verify :enabled?])
      (.scheduleWithFixedDelay ^ScheduledExecutorService exec ^Runnable #(scheduled-verify! sealer)
                               (long (get-in cfg [:verify :interval-ms]))
                               (long (get-in cfg [:verify :interval-ms])) TimeUnit/MILLISECONDS))
    sealer))

(defn stop!
  [{:keys [^ScheduledExecutorService exec]}]
  (when exec
    (.shutdown exec)
    (.awaitTermination exec 10 TimeUnit/SECONDS)))

(defn status
  "The seal status document of GET /api/status/seals."
  [{:keys [deps state cfg]}]
  (merge {:enabled true}
         (seal/status deps)
         {:signing-key-id (keys/signing-key-id (:ring deps))
          :trusted-keys (vec (sort (keys (get-in deps [:ring :trusted]))))
          :interval-ms (:interval-ms cfg)
          :sealer (select-keys @state [:last-run :runs :anchor-errors])
          :verify (some-> (:verify @state) (dissoc :ms))}))

(defn- family [^StringBuilder sb name help samples]
  (when (seq samples)
    (.append sb (str "# HELP " name " " help "\n# TYPE " name " gauge\n"))
    (doseq [[labels v] samples]
      (.append sb (str name (when labels (str "{" labels "}")) " " v "\n")))))

(defn metrics-text
  "Prometheus text for seals and verification."
  [sealer]
  (let [s (status sealer)
        sb (StringBuilder.)
        one (fn [v] (when (some? v) [[nil v]]))]
    (family sb "wf_seal_last_id" "Id of the latest seal" (one (some-> s :last-seal :seal-id)))
    (family sb "wf_seal_age_seconds" "Age of the latest seal" (one (:age-seconds s)))
    (family sb "wf_seal_unsealed_events" "Events not yet covered by a seal" (one (:unsealed-events s)))
    (family sb "wf_seal_oldest_unsealed_age_seconds"
            "Age of the oldest event not yet sealed (commit to seal delay)"
            (one (or (:oldest-unsealed-age-seconds s) 0)))
    (family sb "wf_seal_anchor_lag" "Seals not yet in the external anchor" (one (get-in s [:anchor :lag])))
    (family sb "wf_seal_anchor_errors" "Failed anchor writes" (one (get-in s [:sealer :anchor-errors] 0)))
    (family sb "wf_seal_runs" "Sealing passes by result"
            (for [[k n] (get-in s [:sealer :runs])] [(str "result=\"" (name k) "\"") n]))
    (when-let [v (:verify s)]
      (family sb "wf_audit_verify_ok" "1 when the last verification found nothing wrong" (one (if (:ok v) 1 0)))
      (family sb "wf_audit_verify_errors" "Errors found by the last verification" (one (:errors v))))
    (str sb)))
