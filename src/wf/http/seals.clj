(ns wf.http.seals
  "GET /api/status/seals (seal status, and a verification with verify=true) and
  GET /api/status/metrics (Prometheus text for seals and verification)."
  (:require [ring.middleware.params :as params]
            [wf.audit.anchor :as anchor]
            [wf.audit.sealer :as sealer]
            [wf.http.format :as fmt]
            [wf.lang :as lang]))

(defn- evaluation-metrics
  "Prometheus text for the in-process expression evaluation pool."
  []
  (let [s (lang/stats)]
    (apply str
           (for [[k name type help] [[:active "wf_eval_active" "gauge" "Expression evaluations running"]
                                     [:queued "wf_eval_queued" "gauge" "Expression evaluations waiting for a thread"]
                                     [:stuck "wf_eval_stuck" "gauge" "Timed-out evaluations still running (evaluation is refused at the limit)"]
                                     [:timeouts "wf_eval_timeouts_total" "counter" "Evaluations that exceeded their time limit"]
                                     [:rejected "wf_eval_rejected_total" "counter" "Evaluations refused: pool full, suspended or quarantined"]]]
             (str "# HELP " name " " help "\n# TYPE " name " " type "\n" name " " (get s k) "\n")))))

(defn- findings [r]
  (update r :findings (fn [fs] (mapv #(update-vals % (fn [v] (if (bytes? v) (anchor/->hex v) v))) fs))))

(defn- seals [svc req]
  (if-not svc
    (fmt/response req 200 {:enabled false})
    (let [p (:query-params req)
          stream (some-> (get p "stream") parse-uuid)]
      (when (and (get p "stream") (nil? stream))
        (fmt/fail 400 :query/invalid "stream must be a UUID"))
      (fmt/response req 200
                    (cond-> (sealer/status svc)
                      (= "true" (get p "verify"))
                      (assoc :verification
                             (findings (sealer/verify! svc (cond-> {} stream (assoc :stream-id stream))))))))))

(defn- guarded [f]
  (fn [req]
    (try (f req)
         (catch clojure.lang.ExceptionInfo e
           (let [{:keys [type status error explain]} (ex-data e)]
             (if (= :api/error type)
               (fmt/response req status (cond-> {:error error :message (ex-message e)} explain (assoc :explain explain)))
               (throw e)))))))

(defn routes
  "Route data; `svc` is a wf.audit.sealer handle or nil when sealing is off."
  [svc]
  [["/api/status/seals" {:middleware [params/wrap-params]
                         :get {:handler (guarded #(seals svc %))}}]
   ["/api/status/metrics" {:get {:handler (fn [_]
                                            {:status 200
                                             :headers {"Content-Type" "text/plain; version=0.0.4; charset=utf-8"}
                                             :body (str (when svc (sealer/metrics-text svc))
                                                        (evaluation-metrics))})}}]])
