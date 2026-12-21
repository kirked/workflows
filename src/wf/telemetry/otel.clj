;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.telemetry.otel
  "mu-log publisher that feeds :wf/metric events to a metrics backend. It is separate from the
   logging publisher and enabled by :telemetry :otel.

   Backends implement `Instruments`. `memory-backend` aggregates in memory (tests, REPL);
   `wf.telemetry.otlp/open` wraps one and exports it as OTLP/HTTP JSON, loaded only when telemetry
   is enabled. No OpenTelemetry SDK is involved."
  (:require [com.brunobonacci.mulog :as mu]
            [com.brunobonacci.mulog.buffer :as rb]
            [com.brunobonacci.mulog.publisher :as pub]
            [wf.telemetry :as t]))

(defprotocol Instruments
  "What the publisher needs from an exporter. Attributes are a map of string to string. A gauge is
   the last value set, read at each export; a histogram uses the catalog buckets."
  (counter-add! [b metric value attrs])
  (gauge-set! [b metric value attrs])
  (histogram-record! [b metric value attrs])
  (close! [b]))

(defn- attr-value
  [v]
  (if (keyword? v) (name v) (str v)))

(defn- clean-attrs
  "Only the attributes the catalog lists, as strings; this bounds label cardinality."
  [allowed attrs]
  (into {}
        (keep (fn [k] (when-some [v (get attrs k)] [(name k) (attr-value v)])))
        allowed))

(defn apply-event!
  "Feeds one :wf/metric event to the backend. Returns nil, or why it was dropped: :unknown (not in
   the catalog), :invalid (value not a number, or negative for a counter)."
  [backend {:keys [metric value attrs]}]
  (if-let [{:keys [kind] allowed :attrs} (get t/catalog metric)]
    (let [attrs* (clean-attrs allowed attrs)]
      (cond
        (not (number? value)) :invalid
        (= :counter kind) (if (neg? value) :invalid (counter-add! backend metric value attrs*))
        (= :gauge kind) (gauge-set! backend metric value attrs*)
        :else (histogram-record! backend metric value attrs*)))
    :unknown))

;;; In-memory backend

(deftype MemoryBackend [state]
  Instruments
  (counter-add! [_ metric value attrs]
    (swap! state update-in [:counters [metric attrs]] (fnil + 0) value) nil)
  (gauge-set! [_ metric value attrs]
    (swap! state assoc-in [:gauges [metric attrs]] value) nil)
  (histogram-record! [_ metric value attrs]
    (let [bounds (:buckets (get t/catalog metric))
          le (or (first (filter #(<= value %) bounds)) :inf)]
      (swap! state update-in [:histograms [metric attrs]]
             (fn [h]
               (-> (or h {:count 0 :sum 0.0 :min value :max value :buckets {}})
                   (update :count inc)
                   (update :sum + value)
                   (update :min min value)
                   (update :max max value)
                   (update-in [:buckets le] (fnil inc 0))))))
    nil)
  (close! [_] nil))

(defn memory-backend
  []
  (MemoryBackend. (atom {})))

(defn snapshot
  "{:counters {[metric attrs] sum} :gauges {[metric attrs] last} :histograms {[metric attrs] {...}}}"
  [^MemoryBackend b]
  @(.-state b))

;;; Publisher

(deftype OtelPublisher [backend buffer dropped]
  pub/PPublisher
  (agent-buffer [_] buffer)
  (publish-delay [_] 500)
  (publish [_ buf]
    (doseq [[_ e] (rb/items buf)
            :when (= t/event-name (:mulog/event-name e))]
      (when-let [why (try (apply-event! backend e)
                          (catch Throwable ex
                            (mu/log ::export-failed :mulog/level :warn :metric (:metric e) :exception ex)
                            :error))]
        (swap! dropped update why (fnil inc 0))))
    (rb/clear buf)))

(defn publisher
  "A mu-log publisher over `backend`; `dropped` (an atom) counts events refused, by reason."
  [backend dropped]
  (OtelPublisher. backend (rb/agent-buffer 20000) dropped))

(defn start!
  "Starts the publisher when :enabled? is true and turns emission on; returns {:stop fn :dropped atom}
   or nil when disabled. cfg is the :telemetry :otel map; :backend (an `Instruments`) replaces the
   OTLP exporter, for tests."
  [{:keys [enabled? backend] :as cfg}]
  (when enabled?
    (let [backend (or backend ((requiring-resolve 'wf.telemetry.otlp/open) cfg))
          dropped (atom {})
          stop-pub (mu/start-publisher! {:type :inline :publisher (publisher backend dropped)})]
      (t/enable! true)
      {:dropped dropped
       :backend backend
       :stop (fn []
               (t/enable! false)
               (stop-pub)
               (close! backend))})))
