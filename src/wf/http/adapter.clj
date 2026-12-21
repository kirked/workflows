;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.adapter
  "Server adapters are loaded by name. An adapter is
   (start handler {:keys [host port options]}) -> stop fn."
  (:require [malli.core :as m]))

(def http-schema
  [:map
   [:adapter [:or :symbol :string]]
   [:host {:optional true} :string]
   [:port [:int {:min 0 :max 65535}]]
   [:options {:optional true} [:maybe [:map-of :any :any]]]])

(defn resolve-adapter
  "Resolve the adapter symbol to its start function, or fail with a clear error."
  [sym]
  (let [sym (symbol sym)
        [f cause] (try
                    [(requiring-resolve sym) nil]
                    (catch java.io.FileNotFoundException e [nil e]))]
    (or f
        (throw (ex-info (str "HTTP adapter " sym " not found: is its library on the classpath, "
                             "and is :http :adapter a fully qualified function name?")
                        {:adapter sym} cause)))))

(defn start
  "Start the server named in the :http config; returns the stop fn."
  [handler {:keys [adapter host port options] :as config}]
  (when-not (m/validate http-schema config)
    (throw (ex-info "Invalid :http configuration"
                    {:explain (m/explain http-schema config)})))
  ((resolve-adapter adapter) handler {:host host :port port :options (or options {})}))
