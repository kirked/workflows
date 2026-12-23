;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.pages
  "Response times of the report pages (UI-IMPL Phase 12, target p95 2 s) on the data of
   wf.bench.reports: the standalone UI on Jetty over loopback, calling the API in memory, alone
   and while other screens poll. Not part of any test run.

     clojure -M:dev:local:test -m wf.bench.pages [runs=100000] [closed=200000] [decisions=100000]
       [rounds=50] [screens=50] [url=<jdbc url> user= password=]"
  (:require [next.jdbc :as jdbc]
            [wf.bench.env :as env]
            [wf.bench.reports :as reports]
            [wf.bench.ui :as ui]
            [wf.http.jetty :as jetty]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.ui.api :as api]
            [wf.ui.handler :as handler])
  (:import (java.net CookieManager URI)
           (java.net.http HttpClient HttpRequest HttpResponse HttpResponse$BodyHandlers)
           (java.time Clock)))

(def ^:private pages
  (concat
   (for [range ["24h" "7d" "30d"]]
     [(str "Durations, " range) (str "/reports?range=" range)])
   (for [range ["7d" "30d"]]
     [(str "Durations, one definition, " range) (str "/reports?definition-key=p3&range=" range)])
   [["Backlog" "/reports/backlog"]
    ["Backlog, one definition" "/reports/backlog?definition-key=p3"]]
   (for [range ["24h" "7d" "30d"]]
     [(str "Flow heatmap, " range) (str "/reports/heatmap?definition-key=p3&range=" range)])
   (for [range ["24h" "7d" "30d"]]
     [(str "Decisions, " range) (str "/reports/decisions?definition-key=score&range=" range)])
   (for [range ["24h" "7d" "30d"]]
     [(str "Engine, " range) (str "/reports/engine?range=" range)])
   [["Engine, one definition, 30d" "/reports/engine?definition-key=p3&range=30d"]]))

(def ^:private polled
  ["/reports/backlog" "/reports/engine?range=24h" "/reports/engine?range=7d"
   "/reports/backlog?definition-key=p3" "/reports/engine?range=30d"])

(defn- serve
  "The UI as `user`, on a free port; returns [url stop]."
  [core user]
  (let [core-api (api/in-memory core)
        headers (cond-> {"x-user" user "x-proof" "s3cret"}
                  (= "admin" user) (assoc "x-groups" "wf-admin"))
        ui (handler/handler {:api (fn [req] (core-api (update req :headers merge headers)))
                             :config {:base-path ""
                                      :auth {:mode :gateway :gateway {:header "x-token"}}
                                      :session {:old-keys []}}
                             :clock (Clock/systemUTC)})
        server (jetty/start ui {:host "127.0.0.1" :port 0})]
    [(str "http://127.0.0.1:" (:port (meta server))) server]))

(defn- client
  []
  (.build (.cookieHandler (HttpClient/newBuilder) (CookieManager.))))

(defn- request
  "[ms status body]; fails on anything but a page without a problem or an unchanged poll."
  [^HttpClient http url poll?]
  (let [builder (.header (HttpRequest/newBuilder (URI. url)) "x-token" "t")
        builder (if poll?
                  (-> builder (.header "wf-poll" "true") (.header "hx-request" "true"))
                  builder)
        t (System/nanoTime)
        ^HttpResponse resp (.send http (.build builder) (HttpResponse$BodyHandlers/ofString))
        ms (env/since-ms t)
        status (.statusCode resp)
        body (str (.body resp))]
    (when-not (and (#{200 204} status) (not (re-find #"class=\"problem\"" body)))
      (throw (ex-info "request failed" {:url url :status status :body body})))
    [ms status body]))

(defn- stats
  [times]
  (let [times (vec (sort times))]
    (format "%.0f | %.0f | %.0f" (double (env/pct times 0.5)) (double (env/pct times 0.95))
            (double (peek times)))))

(defn- time-pages
  [title http base rounds]
  (println title)
  (println "| page | KiB | p50 ms | p95 ms | max ms |")
  (println "| --- | --- | --- | --- | --- |")
  (doseq [[label path] pages]
    (let [url (str base path)
          _ (dotimes [_ 3] (request http url false))
          times (vec (repeatedly rounds #(first (request http url false))))
          body (nth (request http url false) 2)
          size (count body)]
      ;; a page without its figures would time as a fast one
      (when-not (re-find (if (re-find #"heatmap" path) #"fill-opacity" #"<table") body)
        (throw (ex-info "page has no figures" {:url url :body body})))
      (println (format "| %s | %.0f | %s |" label (/ size 1024.0) (stats times)))
      (flush))))

(defn- screen
  "A polling page as a browser runs it, every 30 s from a random start until `stop`."
  [base path stop results]
  (Thread/startVirtualThread
   (fn []
     (let [http (client)
           body (nth (request http (str base path) false) 2)
           url (some-> (re-find #"hx-get=\"([^\"]+)\"" body) second (.replace "&amp;" "&"))]
       (when-not url
         (throw (ex-info "page does not poll" {:path path})))
       (loop [wait (long (rand-int 30000))]
         (when-not (deref stop wait false)
           (let [[ms status] (request http (str base url) true)]
             (swap! results conj [ms status])
             (recur (long (max 0 (- 30000 ms)))))))))))

(defn- bench
  [cfg {:strs [rounds] :as opts}]
  (let [n (long (env/opt opts "runs" 100000.0))
        n-closed (long (env/opt opts "closed" 200000.0))
        n-decisions (long (env/opt opts "decisions" 100000.0))
        screens (long (env/opt opts "screens" 50.0))
        rounds (parse-long (or rounds "50"))
        cfg (env/fresh-db cfg)]
    (with-open [admin (env/admin cfg)
                ds (datasource/open (assoc cfg :db/pool {:max-size 10}))]
      (env/create-partitions! admin 2)
      (let [kind :postgres
            command (cmd/service {:ds ds :kind kind :project! proj/project!
                                  :load-model (deploy/model-loader kind)})
            idn (identity/service {:ds ds :kind kind})
            deps {:compat? false :deploy (deploy/service {:ds ds :kind kind :command command})
                  :identity idn}
            _ (identity/seed! idn)
            plain (routes/handler deps)
            keys (mapv #(str "p" %) (range ui/definitions))
            _ (run! #(ui/deploy! plain %) keys)
            templates (mapv #(ui/template! plain %) keys)]
        (ui/load-data! admin templates n 5000 n-closed)
        (reports/load-report-data! admin n-decisions)
        (reports/load-batches! admin 20 1000)
        (ui/grant! idn)
        (identity/create-rule! idn {:type :grant :user-id "lim" :resource-id "score"
                                    :resource-type (identity/resource-types :decision-definition)
                                    :permissions #{:read :read-history}})
        (jdbc/execute! admin ["ANALYZE"])
        (let [secured (ui/secured-handler deps idn)
              [lim stop-lim] (serve secured "lim")
              [base stop-ui] (serve secured "admin")]
          (try
            (let [http (client)]
              (time-pages "Alone, admin" http base rounds)
              (time-pages "Alone, restricted user" (client) lim rounds)
              (let [stop (promise)
                    results (atom [])
                    t (System/nanoTime)
                    threads (vec (for [path (take screens (cycle polled))]
                                   (screen base path stop results)))]
                (time-pages (str "While " screens " screens poll, admin") http base rounds)
                ;; long enough for several rounds of polls
                (Thread/sleep (long (max 0 (- 120000 (env/since-ms t)))))
                (deliver stop true)
                (run! #(.join ^Thread %) threads)
                (let [polls @results
                      secs (/ (env/since-ms t) 1000.0)]
                  (println (format "%d polls in %.0f s (%d changed); p50 | p95 | max ms: %s"
                                   (count polls) secs (count (filter #(= 200 (second %)) polls))
                                   (stats (map first polls)))))))
            (finally
              (stop-ui)
              (stop-lim))))))))

(defn -main
  [& args]
  (let [opts (env/opts-of args)]
    (env/with-pg opts #(bench % opts)))
  (shutdown-agents))
