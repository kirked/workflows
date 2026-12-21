;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.log
  "mu-log publisher that writes events to SLF4J (Logback renders JSON)."
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [com.brunobonacci.mulog.buffer :as rb]
            [com.brunobonacci.mulog.publisher :as pub]
            [wf.telemetry :as telemetry])
  (:import (net.logstash.logback.argument StructuredArguments)
           (org.slf4j Logger LoggerFactory)))

(defn- level
  [{:keys [mulog/level exception]}]
  (cond level level exception :error :else :info))

(defn describe-throwable
  "Class, message and stack of an exception and its causes. ex-info data is shown by its keys
   only: its values can hold request or variable content."
  [^Throwable t]
  (let [chain (take 5 (take-while some? (iterate #(.getCause ^Throwable %) t)))
        line (fn [^Throwable e]
               (str (.getName (class e)) ": " (ex-message e)
                    (when-let [d (ex-data e)] (str " [data keys " (pr-str (vec (sort-by str (keys d)))) "]"))))]
    (str/join "\n"
              (concat [(line t)]
                      (map #(str "\tat " %) (take 15 (.getStackTrace t)))
                      (map #(str "Caused by: " (line %)) (rest chain))))))

(defn- stringify
  [m]
  (reduce-kv (fn [acc k v]
               (assoc acc (if (keyword? k) (subs (str k) 1) (str k))
                      (cond (keyword? v) (subs (str v) 1)
                            (or (number? v) (string? v) (boolean? v) (nil? v)) v
                            (instance? Throwable v) (describe-throwable v)
                            :else (pr-str v))))
             {} m))

(defn log-event!
  [^Logger logger event]
  (let [lvl  (level event)
        msg  (str (:mulog/event-name event))
        ^objects args (object-array [(StructuredArguments/entries (stringify (dissoc event :mulog/level)))])]
    (case lvl
      :error (.error logger (str msg " {}") args)
      :warn  (.warn logger (str msg " {}") args)
      :debug (.debug logger (str msg " {}") args)
      (.info logger (str msg " {}") args))))

(deftype Slf4jPublisher [^Logger logger buffer]
  pub/PPublisher
  (agent-buffer [_] buffer)
  (publish-delay [_] 200)
  (publish [_ buf]
    (doseq [[_ event] (rb/items buf)
            :when (not= telemetry/event-name (:mulog/event-name event))]
      (log-event! logger event))
    (rb/clear buf)))

(defn slf4j-publisher
  "Entry point for mulog's :custom publisher type."
  [{:keys [logger-name] :or {logger-name "wf.events"}}]
  (Slf4jPublisher. (LoggerFactory/getLogger ^String logger-name) (rb/agent-buffer 10000)))

(defn start!
  "Starts the publisher; returns a stop function."
  [context]
  (mu/set-global-context! context)
  (mu/start-publisher! {:type :custom :fqn-function "wf.log/slf4j-publisher"}))
