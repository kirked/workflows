;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.bench.ui
  "Latency of the UI queries at volume (UI-IMPL Phase 1b: run search and incident groups p95
   1 s). Requests go through the Ring handler, one at a time, without authorization and as a
   user who may read 3 of the 10 definitions. Not part of any test run.

     clojure -M:dev:local:test -m wf.bench.ui [runs=100000] [incidents=5000] [closed=200000] [rounds=100]
     [url=<jdbc url> user= password=]   use a running PostgreSQL (a new database each time)"
  (:require [charred.api :as json]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [wf.auth.core :as auth]
            [wf.bench.env :as env]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource])
  (:import (java.io ByteArrayInputStream)
           (java.net URLEncoder)
           (java.time Instant)))

(def definitions 10)

(defn- shape
  [id x y w h]
  (str "<bpmndi:BPMNShape id=\"" id "_di\" bpmnElement=\"" id "\"><dc:Bounds x=\"" x "\" y=\"" y
       "\" width=\"" w "\" height=\"" h "\"/></bpmndi:BPMNShape>"))

(defn- model
  [key]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
       "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" targetNamespace=\"bench\""
       " xmlns:bpmndi=\"http://www.omg.org/spec/BPMN/20100524/DI\""
       " xmlns:dc=\"http://www.omg.org/spec/DD/20100524/DC\">"
       "<process id=\"" key "\" isExecutable=\"true\"><startEvent id=\"s\"/>"
       "<sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"work\"/><userTask id=\"work\"/>"
       "<sequenceFlow id=\"f2\" sourceRef=\"work\" targetRef=\"e\"/><endEvent id=\"e\"/>"
       "</process>"
       "<bpmndi:BPMNDiagram id=\"d\"><bpmndi:BPMNPlane id=\"pl\" bpmnElement=\"" key "\">"
       (shape "s" 100 100 36 36) (shape "work" 200 78 100 80) (shape "e" 360 100 36 36)
       "</bpmndi:BPMNPlane></bpmndi:BPMNDiagram></definitions>"))

;;; Requests

(defn call
  [handler user method uri {:keys [query body content-type]}]
  (let [text (cond (string? body) body body (json/write-json-str body))
        resp (handler (cond-> {:request-method method :uri uri
                               :headers (cond-> {}
                                          body (assoc "content-type" (or content-type "application/json"))
                                          user (assoc "x-user" user "x-proof" "s3cret"))}
                        query (assoc :query-string query)
                        body (assoc :body (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))))]
    (when-not (= 200 (:status resp))
      (throw (ex-info "request failed" {:uri uri :query query :response resp})))
    (let [out (:body resp)]
      (json/read-json (if (string? out) out (slurp out))))))

(defn- query-string
  [params]
  (str/join "&" (for [[k v] params
                      x (if (vector? v) v [v])]
                  (str k "=" (URLEncoder/encode (str x) "UTF-8")))))

(defn fetch
  [handler user path params]
  (call handler user :get (str "/api" path) {:query (not-empty (query-string params))}))

(defn deploy!
  [handler key]
  (let [b "xxBOUNDARYxx"
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n" key "\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"" key ".bpmn\"; filename=\"" key ".bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" (model key) "\r\n--" b "--\r\n")]
    (call handler nil :post "/api/deployments"
          {:body body :content-type (str "multipart/form-data; boundary=" b)})))

(defn template!
  "One real run per definition, whose rows the data set copies."
  [handler key]
  (let [v (fn [t x] {"type" t "value" x})]
    (get-in (call handler nil :post "/api/commands"
                  {:body {"command" "run/start" "definition" {"key" key} "business-key" "template"
                          "variables" {"customer" (v "string" "c") "region" (v "string" "north")
                                       "amount" (v "long" 1) "priority" (v "boolean" true)
                                       "orderId" (v "string" "ord-0")}}})
            ["run" "run-id"])))

;;; Data

(defn- exec!
  [ds & sqls]
  (doseq [s sqls] (jdbc/execute! ds [s])))

(defn load-data!
  [ds templates n n-incidents n-closed]
  (exec! ds
         "CREATE TABLE bench_templates (k int PRIMARY KEY, run_id uuid NOT NULL)"
         ;; time-ordered like the engine's ids
         "CREATE FUNCTION bench_id(tag text, i int, ts timestamptz) RETURNS uuid IMMUTABLE LANGUAGE sql AS $$
            SELECT (lpad(to_hex((extract(epoch from ts) * 1000)::bigint), 12, '0') || '7'
                    || substr(md5(tag || i), 1, 3) || '8' || substr(md5(tag || i), 4, 15))::uuid $$")
  (doseq [[k id] (map-indexed vector templates)]
    (jdbc/execute! ds ["INSERT INTO bench_templates VALUES (?, ?::uuid)" k id]))
  ;; one anchor for every statement: ids derive from it
  (let [now (str "timestamptz '" (Instant/now) "'")
        started (fn [total] (str now " - ((" total " - i) * (interval '30 days' / " total "))"))
        open-runs (str "(SELECT i, " (started n) " AS ts FROM generate_series(1, " n ") i) g")]
    (exec! ds
           (str "INSERT INTO wf.runs SELECT (jsonb_populate_record(r, jsonb_build_object("
                "'run_id', bench_id('r', g.i, g.ts), 'root_id', bench_id('r', g.i, g.ts), "
                "'business_key', 'order-' || g.i, 'started_at', g.ts))).* FROM " open-runs
                " JOIN bench_templates t ON t.k = g.i % " definitions
                " JOIN wf.runs r ON r.run_id = t.run_id AND r.open")
           (str "INSERT INTO wf.variables SELECT (jsonb_populate_record(v, jsonb_build_object("
                "'variable_id', bench_id(v.name, g.i, g.ts), 'run_id', bench_id('r', g.i, g.ts), "
                "'root_id', bench_id('r', g.i, g.ts), 'scope_id', bench_id('r', g.i, g.ts), "
                "'created_at', g.ts, "
                "'text_value', CASE v.name WHEN 'customer' THEN 'cust-' || (g.i / 10 % 5000) "
                "  WHEN 'region' THEN (ARRAY['north', 'south', 'east', 'west'])[1 + g.i / 10 % 4] "
                "  WHEN 'orderId' THEN 'ord-' || g.i ELSE v.text_value END, "
                "'num_value', CASE v.name WHEN 'amount' THEN g.i / 10 % 10000 ELSE v.num_value END))).* FROM "
                open-runs
                " JOIN bench_templates t ON t.k = g.i % " definitions
                " JOIN wf.variables v ON v.run_id = t.run_id AND v.open")
           (str "INSERT INTO wf.runs SELECT (jsonb_populate_record(r, jsonb_build_object("
                "'run_id', bench_id('x', g.i, g.ts), 'root_id', bench_id('x', g.i, g.ts), "
                "'open', false, 'period', date_trunc('month', g.ts)::date, 'status', 'completed', "
                "'business_key', 'done-' || g.i, 'started_at', g.ts, "
                "'ended_at', g.ts + interval '1 minute', 'state', NULL))).* FROM "
                "(SELECT i, " (started n-closed) " - interval '2 minutes' AS ts FROM generate_series(1, " n-closed ") i) g"
                " JOIN bench_templates t ON t.k = g.i % " definitions
                " JOIN wf.runs r ON r.run_id = t.run_id AND r.open"))
    ;; open incidents on every (n / incidents)th run; four times as many resolved ones
    (doseq [[tag open? total] [["i" true n-incidents] ["j" false (* 4 n-incidents)]]]
      (exec! ds
             (str "INSERT INTO wf.incidents (incident_id, open, period, run_id, root_id, definition_id,
                     process_step_id, type, message, status, created_at, ended_at, cause_incident_id,
                     root_incident_id)
                   SELECT id, " open? ", " (if open? "date_trunc('month', now())::date" "date_trunc('month', ts)::date")
                  ", run_id, run_id, definition_id, 'work', 'failedJob', 'failure ' || (i % 50), "
                  (if open? "'open', ts, NULL" "'resolved', ts, ts + interval '1 hour'") ", id, id
                   FROM (SELECT g.i, g.ts, bench_id('" tag "', g.i, g.ts) AS id, r.run_id, r.definition_id
                         FROM (SELECT i, " (started total) " AS ts FROM generate_series(1, " total ") i) g
                         JOIN wf.runs r ON r.open AND r.business_key = 'order-' || (1 + (g.i * 7919) % " n ")) x")))
    (exec! ds "DROP TABLE bench_templates" "DROP FUNCTION bench_id(text, int, timestamptz)" "VACUUM ANALYZE")))

;;; Measurement

(defn- cases
  [hour-from day-from]
  (let [by (fn [& vs] {"definition-key" "p3" "variable" (vec vs)})]
    [["run search: variable eq, 10 matches" "/runs" (by "customer:eq:cust-13")]
     ["run search: variable eq, 25% match" "/runs" (by "region:eq:south")]
     ["run search: numeric eq, 10 matches" "/runs" (by "amount:eq:13")]
     ["run search: variable like, prefix" "/runs" (by "orderId:like:ord-123%")]
     ["run search: two variables" "/runs" (by "region:eq:south" "customer:eq:cust-13")]
     ["run search: variable, no match" "/runs" (by "customer:eq:nobody")]
     ["run search: like, leading %, no match" "/runs" (by "orderId:like:%nobody")]
     ["run search: business key prefix" "/runs" {"business-key-like" "order-1234%"}]
     ["run search: business key leading %" "/runs" {"business-key-like" "%999"}]
     ["run search: business key, no match" "/runs" {"business-key-like" "%nobody"}]
     ["incident groups" "/reports/incident-groups" {}]
     ["incident groups, one definition" "/reports/incident-groups" {"definition-key" "p3"}]
     ["trends by hour, 24 h" "/reports/trends" {"unit" "hour" "from" hour-from}]
     ["trends by day, 30 d" "/reports/trends" {"unit" "day" "from" day-from}]
     ["definition statistics" "/reports/definition-statistics" {}]]))

(defn measure
  [handler user [_ path params] rounds]
  (dotimes [_ 5] (fetch handler user path params))
  (let [times (vec (sort (repeatedly rounds #(let [t (System/nanoTime)]
                                               (fetch handler user path params)
                                               (env/since-ms t)))))
        result (fetch handler user path params)]
    {:p50 (env/pct times 0.5) :p95 (env/pct times 0.95) :max (peek times)
     :items (count (get result "items"))}))

(defn secured-handler
  "The handler of `deps` behind upstream authentication."
  [deps idn]
  (let [accounts (into {} (for [[k g] {:verify-password identity/verify-password
                                       :user-groups identity/user-groups
                                       :user-exists? identity/user-exists?
                                       :user-revision identity/user-revision}]
                            [k (partial g idn)]))]
    (routes/handler
     (assoc deps :auth (auth/authenticator
                        {:auth/mode :upstream
                         :auth/upstream {:user-header "X-User" :groups-header "X-Groups"
                                         :shared-secret-header "X-Proof"
                                         :shared-secret "s3cret"
                                         :group-map {"wf-admin" "wf-admin"}}}
                        accounts)))))

(defn grant!
  "Lets user lim read definitions p3, p4 and p5."
  [idn]
  (doseq [k ["p3" "p4" "p5"]]
    (identity/create-rule! idn {:type :grant :user-id "lim" :resource-id k
                                :resource-type (identity/resource-types :process-definition)
                                :permissions #{:read :read-instance :read-history}})))

(defn- bench
  [cfg {:strs [rounds] :as opts}]
  (let [n (long (env/opt opts "runs" 100000.0))
        n-incidents (long (env/opt opts "incidents" 5000.0))
        n-closed (long (env/opt opts "closed" 200000.0))
        rounds (parse-long (or rounds "100"))
        cfg (env/fresh-db cfg)]
    (with-open [admin (env/admin cfg)
                ds (datasource/open (assoc cfg :db/pool {:max-size 8}))]
      (env/create-partitions! admin 2)
      (let [kind :postgres
            command (cmd/service {:ds ds :kind kind :project! proj/project!
                                  :load-model (deploy/model-loader kind)})
            idn (identity/service {:ds ds :kind kind})
            deps {:compat? false :deploy (deploy/service {:ds ds :kind kind :command command})
                  :identity idn}
            _ (identity/seed! idn)
            plain (routes/handler deps)
            secured (secured-handler deps idn)
            keys (mapv #(str "p" %) (range definitions))
            _ (run! #(deploy! plain %) keys)
            templates (mapv #(template! plain %) keys)
            t (System/nanoTime)]
        (grant! idn)
        (load-data! admin templates n n-incidents n-closed)
        (println (format "%d open runs, %d open incidents, %d closed runs; loaded in %.0f s; %d rounds"
                         n n-incidents n-closed (/ (env/since-ms t) 1000.0) rounds))
        (println "| request | user | items | p50 ms | p95 ms | max ms |")
        (println "| --- | --- | --- | --- | --- | --- |")
        (let [now (Instant/now)]
          (doseq [c (cases (str (.minusSeconds now 86400)) (str (.minusSeconds now (* 30 86400))))
                  [label handler user] [["all" plain nil] ["restricted" secured "lim"]]]
            (let [{:keys [items p50 p95 max]} (measure handler user c rounds)]
              (println (format "| %s | %s | %d | %.0f | %.0f | %.0f |"
                               (first c) label items (double p50) (double p95) (double max)))
              (flush))))))))

(defn -main
  [& args]
  (let [opts (env/opts-of args)]
    (env/with-pg opts #(bench % opts)))
  (shutdown-agents))
