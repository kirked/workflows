;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.integration-test
  "The query builder against migrated tables on H2 and PostgreSQL: rows are
   inserted by hand, and both databases must give the same answers."
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [wf.query :as q]
            [wf.query.error :as err]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.sql Date)
           (java.time Instant LocalDate)
           (java.time ZoneOffset)
           (java.util UUID)))

(defn- u
  [n]
  (UUID. 0 n))
(defn- ts
  [s]
  (.atOffset (Instant/parse (str s "T00:00:00Z")) ZoneOffset/UTC))
(def ^:private period (Date/valueOf (LocalDate/now)))

(defn- ins!
  [ds table row]
  (let [cols (keys row)]
    (jdbc/execute-one!
     ds (into [(str "INSERT INTO wf." table " (" (clojure.string/join ", " (map #(clojure.string/replace (name %) "-" "_") cols))
                    ") VALUES (" (clojure.string/join ", " (repeat (count cols) "?")) ")")]
              (map row) cols))))

(def ^:private long-text (apply str (repeat 150 "x")))

(defn- load-data!
  [ds kind]
  (when (= :postgres kind) (jdbc/execute! ds ["SELECT wf.create_partitions()"]))
  (let [file (u 999)]
    (doseq [[n nm src at] [[1 "Invoice" "api" "2026-01-01"] [2 "Orders" nil "2026-02-01"]
                           [3 "Invoice extra" "api" "2026-03-01"]]]
      (ins! ds "deployments" {:deployment-id (u n) :name nm :source src :created-at (ts at)}))
    ;; d4 is hidden, d5 is a decision
    (doseq [[n k v dp opts] [[11 "invoice" 1 1 {:name "Invoice"}]
                             [12 "invoice" 2 3 {:name "Invoice" :version-tag "v2"}]
                             [13 "orders" 1 2 {:name "Orders" :suspended true :category "sales"}]
                             [14 "old" 1 1 {:hidden true}]
                             [15 "invoice" 1 1 {:kind "decision"}]]]
      (ins! ds "definitions" (merge {:definition-id (u n) :kind "process" :model-key k :version v
                                     :deployment-id (u dp) :file-id file} opts)))
    ;; r2 and r3 start together: paging must break the tie on the id
    (doseq [[n d bk st at open parent] [[21 11 "A-1" "active" "2026-04-01" true nil]
                                        [22 12 "A-2" "active" "2026-04-03" true nil]
                                        [23 12 "B-1" "suspended" "2026-04-03" true nil]
                                        [24 13 "A-3" "active" "2026-04-04" true nil]
                                        [25 12 "A-9" "completed" "2026-03-01" false nil]
                                        [26 13 "C-1" "active" "2026-04-05" true (u 22)]]]
      (ins! ds "runs" (cond-> {:run-id (u n) :open open :period period :root-id (u n)
                               :definition-id (u d) :business-key bk :status st
                               :started-at (ts at) :seq 1}
                        parent (assoc :parent-id parent)
                        (not open) (assoc :ended-at (ts "2026-03-02")))))
    (doseq [[n run d pid open] [[31 21 11 "approve" true] [32 22 12 "approve" true]
                                [33 22 12 "review" true] [34 24 13 "wait" true]
                                [35 25 12 "approve" false]]]
      (ins! ds "steps" {:step-id (u n) :open open :period period :run-id (u run) :root-id (u run)
                        :definition-id (u d) :process-step-id pid :step-type "userTask"
                        :status (if open "active" "completed") :started-at (ts "2026-04-02") :seq 2}))
    (doseq [[n run scope nm type txt num status open]
            [[41 21 21 "amount" "long" nil 100M "created" true]
             [42 21 21 "customer" "string" "acme" nil "created" true]
             [43 21 21 "gone" "long" nil 1M "deleted" true]
             [44 22 22 "amount" "double" nil 250.5M "created" true]
             [45 22 22 "customer" "string" "acme corp" nil "created" true]
             [46 22 33 "local" "string" "x" nil "created" true]
             [47 23 23 "amount" "long" nil 50M "created" true]
             [48 23 23 "customer" "string" "zed" nil "created" true]
             [49 23 23 "flag" "boolean" nil 1M "created" true]
             [50 24 24 "customer" "string" long-text nil "created" true]
             [51 25 25 "amount" "long" nil 7M "created" false]]]
      (ins! ds "variables" {:variable-id (u n) :open open :period period :run-id (u run) :root-id (u run)
                            :scope-id (u scope) :name nm :type type :text-value txt :num-value num
                            :status status :created-at (ts (str "2026-05-" (+ 10 (mod n 10))))}))
    (doseq [[n kind nm d run step pid at]
            [[61 "message" "order-paid" 11 21 31 "approve" "2026-04-01"]
             [62 "message" "order-paid" 12 22 32 "approve" "2026-04-02"]
             [63 "message" "start-order" 13 nil nil "start" "2026-04-03"]
             [64 "signal" "stop" 13 24 34 "wait" "2026-04-04"]]]
      (ins! ds "subscriptions" (cond-> {:subscription-id (u n) :kind kind :name nm :definition-id (u d)
                                        :process-step-id pid :created-at (ts at)}
                                 run (assoc :run-id (u run) :root-id (u run) :step-id (u step)))))
    (ins! ds "incidents" {:incident-id (u 71) :open true :period period :run-id (u 23)
                          :type "failedJob" :status "open" :created-at (ts "2026-04-04")})))

(defn- run-q
  "Mapped items of a spec."
  [ds eng spec] (:items (q/fetch! ds eng spec)))

(defn- vals-of
  [ds eng spec k]
  (mapv k (run-q ds eng (assoc spec :style :native))))

(defn- page-through
  "Native pages of `limit` rows, as vectors of k values."
  [ds eng spec k limit]
  (loop [after nil pages []]
    (let [{:keys [items next]} (q/fetch! ds eng (assoc spec :style :native :limit limit :after after))
          pages (conj pages (mapv k items))]
      (if next (recur next pages) pages))))

(defn- checks
  "[[label actual expected] ...]; the same on every database."
  [ds eng]
  (let [pi   (fn [filter & {:as more}]
               (mapv :businessKey (run-q ds eng (merge {:entity :process-instance :filter filter
                                                        :sort-by "businessKey" :sort-order "asc"}
                                                       more))))
        cmp  (fn [spec k] (mapv k (run-q ds eng spec)))
        pi-c (fn [filter] (q/count! ds eng {:entity :process-instance :filter filter}))
        ex   (fn [filter k] (vec (sort (cmp {:entity :execution :filter filter} k))))
        vi   (fn [spec k] (vec (sort (cmp (merge {:entity :variable-instance} spec) k))))
        pd   (fn [spec k] (vec (sort (cmp (merge {:entity :process-definition} spec) k))))
        sub  (fn [e filter] (vec (sort (map str (cmp {:entity e :filter filter} :id)))))
        bk   (fn [m] (:business-key m))
        us   (fn [& ns] (mapv #(str (u %)) ns))]
    [;; open flag
     ["open default" (pi {}) ["A-1" "A-2" "A-3" "B-1" "C-1"]]
     ["closed" (vals-of ds eng {:entity :process-instance :open false} :business-key) ["A-9"]]
     ["any" (count (run-q ds eng {:entity :process-instance :open :any :style :native})) 6]
     ;; filters
     ["key" (pi {"processDefinitionKey" "invoice"}) ["A-1" "A-2" "B-1"]]
     ["key in" (pi {"processDefinitionKeyIn" "orders,nothing"}) ["A-3" "C-1"]]
     ["definition id" (pi {"processDefinitionId" (u 13)}) ["A-3" "C-1"]]
     ["deployment" (pi {"deploymentId" (u 3)}) ["A-2" "B-1"]]
     ["bk like" (pi {"businessKeyLike" "A-%"}) ["A-1" "A-2" "A-3"]]
     ["bk like is not a regex" (pi {"businessKeyLike" "A.%"}) []]
     ["bk and key" (pi {"businessKey" "A-3" "processDefinitionKey" "orders"}) ["A-3"]]
     ["ids" (pi {"processInstanceIds" [(u 21) (str (u 23)) (u 999)]}) ["A-1" "B-1"]]
     ["suspended" (pi {"suspended" true}) ["B-1"]]
     ["active" (pi {"active" true}) ["A-1" "A-2" "A-3" "C-1"]]
     ["incident" (pi {"withIncident" true}) ["B-1"]]
     ["incident type" (pi {"incidentType" "failedJob"}) ["B-1"]]
     ["super" (pi {"superProcessInstance" (u 22)}) ["C-1"]]
     ["sub" (pi {"subProcessInstance" (u 26)}) ["A-2"]]
     ["roots" (pi {"rootProcessInstances" true}) ["A-1" "A-2" "A-3" "B-1"]]
     ["leaves" (pi {"leafProcessInstances" true}) ["A-1" "A-3" "B-1" "C-1"]]
     ["activity" (pi {"activityIdIn" ["approve" "wait"]}) ["A-1" "A-2" "A-3"]]
     ["tenant in matches nothing" (pi {"tenantIdIn" ["a"]}) []]
     ["without tenant ignored" (pi {"withoutTenantId" true}) ["A-1" "A-2" "A-3" "B-1" "C-1"]]
     ;; variables
     ["var num gt" (pi {"variables" [{:name "amount" :operator "gt" :value 100}]}) ["A-2"]]
     ["var num lteq" (pi {"variables" [{:name "amount" :operator "lteq" :value 100}]}) ["A-1" "B-1"]]
     ["var num in" (pi {"variables" [{:name "amount" :operator "in" :value [50 100]}]}) ["A-1" "B-1"]]
     ["var decimal eq" (pi {"variables" "amount_eq_250.5"}) ["A-2"]]
     ["var text eq" (pi {"variables" [{:name "customer" :operator "eq" :value "acme"}]}) ["A-1"]]
     ["var text neq" (pi {"variables" [{:name "customer" :operator "neq" :value "acme"}]}) ["A-2" "A-3" "B-1"]]
     ["var text like" (pi {"variables" [{:name "customer" :operator "like" :value "acme%"}]}) ["A-1" "A-2"]]
     ["var text in" (pi {"variables" [{:name "customer" :operator "in" :value ["zed" "acme"]}]}) ["A-1" "B-1"]]
     ["var text gt" (pi {"variables" [{:name "customer" :operator "gt" :value "acme"}]}) ["A-2" "A-3" "B-1"]]
     ["var long text" (pi {"variables" [{:name "customer" :operator "eq" :value long-text}]}) ["A-3"]]
     ["var long text prefix only" (pi {"variables" [{:name "customer" :operator "eq" :value (subs long-text 0 120)}]}) []]
     ["var boolean" (pi {"variables" [{:name "flag" :operator "eq" :value true}]}) ["B-1"]]
     ["var two" (pi {"variables" [{:name "amount" :operator "gt" :value 40} {:name "customer" :operator "eq" :value "zed"}]}) ["B-1"]]
     ["var deleted ignored" (pi {"variables" "gone_eq_1"}) []]
     ["var task-local ignored" (pi {"variables" [{:name "local" :operator "eq" :value "x"}]}) []]
     ["var closed run ignored" (pi {"variables" "amount_eq_7"}) []]
     ["var name case" (pi {"variables" "Amount_eq_100"}) []]
     ;; sort and page
     ["sort desc" (pi {} :sort-order "desc") ["C-1" "B-1" "A-3" "A-2" "A-1"]]
     ["sort by definition key then id"
      (pi {} :sort [{:by "definitionKey" :order "asc"}]) ["A-1" "A-2" "B-1" "A-3" "C-1"]]
     ["sort multiple"
      (pi {} :sort [{:by "definitionKey" :order "desc"} {:by "businessKey" :order "desc"}])
      ["C-1" "A-3" "B-1" "A-2" "A-1"]]
     ["page" (pi {} :first-result 2 :max-results 2) ["A-3" "B-1"]]
     ["page offset only" (pi {} :first-result 4) ["C-1"]]
     ["page max only" (pi {} :max-results 1) ["A-1"]]
     ["page zero" (pi {} :max-results 0) []]
     ["page beyond" (pi {} :first-result 50 :max-results 5) []]
     ["count" (pi-c {}) 5]
     ["count filtered" (pi-c {"processDefinitionKey" "invoice" "variables" "amount_lt_200"}) 2]
     ["count ignores paging"
      (q/count! ds eng {:entity :process-instance :first-result 3 :max-results 1}) 5]
     ["count with open false" (q/count! ds eng {:entity :process-instance :open false}) 1]
     ;; native cursor
     ["cursor pages"
      (page-through ds eng {:entity :process-instance} :business-key 2)
      [["C-1" "A-3"] ["B-1" "A-2"] ["A-1"]]]
     ["cursor exact fit"
      (page-through ds eng {:entity :process-instance :filter {"definition-id" (u 12)}} :business-key 2)
      [["B-1" "A-2"]]]
     ["cursor with filter and closed"
      (page-through ds eng {:entity :process-instance :open :any
                            :filter {"started-at-from" "2026-03-01T00:00:00Z"}} :business-key 4)
      [["C-1" "A-3" "B-1" "A-2"] ["A-1" "A-9"]]]
     ["native open filter" (vals-of ds eng {:entity :process-instance :open false :filter {"business-key" "A-9"}} :business-key) ["A-9"]]
     ;; shapes
     ["compat shape"
      (select-keys (first (run-q ds eng {:entity :process-instance :filter {"businessKey" "A-9"} :open false}))
                   [:id :businessKey :ended :suspended :startedAt :endedAt :tenantId])
      {:id (str (u 25)) :businessKey "A-9" :ended true :suspended false
       :startedAt "2026-03-01T00:00:00.000+0000" :endedAt "2026-03-02T00:00:00.000+0000" :tenantId nil}]
     ["native shape"
      (select-keys (first (run-q ds eng {:entity :process-instance :style :native :filter {"business-key" "A-2"}}))
                   [:run-id :started-at :open :status :definition-id])
      {:run-id (u 22) :started-at (Instant/parse "2026-04-03T00:00:00Z") :open true :status "active"
       :definition-id (u 12)}]
     ;; executions
     ["exec key" (ex {"processDefinitionKey" "invoice"} :id) (us 31 32 33)]
     ["exec activity" (ex {"activityId" "approve"} :id) (us 31 32)]
     ["exec bk" (ex {"businessKey" "A-2"} :id) (us 32 33)]
     ["exec instance" (ex {"processInstanceId" (u 22)} :id) (us 32 33)]
     ["exec signal" (ex {"signalEventSubscriptionName" "stop"} :id) (us 34)]
     ["exec message" (ex {"messageEventSubscriptionName" "order-paid"} :id) (us 31 32)]
     ["exec suspended" (ex {"suspended" true} :id) (us )]
     ["exec vars" (ex {"variables" "amount_gt_100"} :id) (us 32 33)]
     ["exec closed excluded" (count (run-q ds eng {:entity :execution})) 4]
     ["exec compat" (cmp {:entity :execution :filter {"activityId" "wait"}} :processInstanceId) [(str (u 24))]]
     ["exec count" (q/count! ds eng {:entity :execution :filter {"processDefinitionKey" "orders"}}) 1]
     ;; variable instances
     ["vi name" (vi {:filter {"variableName" "amount"}} :id) (us 41 44 47)]
     ["vi name like" (count (run-q ds eng {:entity :variable-instance :filter {"variableNameLike" "cust%"}})) 4]
     ["vi instance" (vi {:filter {"processInstanceIdIn" [(u 22)]}} :name) ["amount" "customer" "local"]]
     ["vi scope" (vi {:filter {"executionIdIn" [(u 33)]}} :name) ["local"]]
     ["vi values" (vi {:filter {"variableValues" "amount_gt_100"}} :id) (us 44)]
     ["vi text value" (vi {:filter {"variableValues" [{:name "customer" :operator "eq" :value "zed"}]}} :textValue) ["zed"]]
     ["vi num value" (vi {:filter {"variableName" "amount" "variableValues" "amount_eq_50"}} :numValue) [50M]]
     ["vi deleted hidden" (count (run-q ds eng {:entity :variable-instance :filter {"variableName" "gone"}})) 0]
     ["vi definition" (vi {:filter {"processInstanceIdIn" [(u 21)]}} :definitionId) (us 11 11)]
     ["vi closed" (vals-of ds eng {:entity :variable-instance :open false} :variable-id) [(u 51)]]
     ["vi sort" (cmp {:entity :variable-instance :filter {"processInstanceIdIn" [(u 21)]}
                      :sort [{:by "variableName" :order "desc"}]} :name)
      ["customer" "amount"]]
     ["vi count" (q/count! ds eng {:entity :variable-instance}) 9]
     ;; definitions
     ["def all compat" (cmp {:entity :process-definition :sort [{:by "key" :order "asc"} {:by "version" :order "desc"}]} :key)
      ["invoice" "invoice" "orders"]]
     ["def latest" (cmp {:entity :process-definition :filter {"latestVersion" true} :sort-by "key" :sort-order "asc"} :version) [2 1]]
     ["def key version" (pd {:filter {"key" "invoice" "version" 1}} :id) (us 11)]
     ["def key like" (count (pd {:filter {"keyLike" "inv%"}} :id)) 2]
     ["def suspended" (pd {:filter {"suspended" true}} :key) ["orders"]]
     ["def active" (count (pd {:filter {"active" true}} :id)) 2]
     ["def category" (pd {:filter {"category" "sales"}} :key) ["orders"]]
     ["def deployment" (pd {:filter {"deploymentId" (u 3)}} :id) (us 12)]
     ["def tag" (pd {:filter {"versionTag" "v2"}} :id) (us 12)]
     ["def without tag" (count (pd {:filter {"withoutVersionTag" true}} :id)) 2]
     ["def hidden" (pd {:filter {"key" "old"}} :id) []]
     ["def decision excluded" (pd {:filter {"name" "Invoice"}} :version) [1 2]]
     ["def sort deploy time" (cmp {:entity :process-definition :sort [{:by "deployTime" :order "desc"}]} :version) [2 1 1]]
     ["def ids" (pd {:filter {"processDefinitionIdIn" (str (u 11) "," (u 13))}} :id) (us 11 13)]
     ["def compat" (select-keys (first (cmp {:entity :process-definition :filter {"key" "orders"}} identity))
                                [:key :version :suspended :startableInTasklist :deploymentId :category])
      {:key "orders" :version 1 :suspended true :startableInTasklist true
       :deploymentId (str (u 2)) :category "sales"}]
     ["def count" (q/count! ds eng {:entity :process-definition :filter {"latestVersion" true}}) 2]
     ;; deployments
     ["dep all" (cmp {:entity :deployment :sort [{:by "name" :order "asc"}]} :name) ["Invoice" "Invoice extra" "Orders"]]
     ["dep name like" (cmp {:entity :deployment :filter {"nameLike" "Invoice%"} :sort [{:by "deploymentTime" :order "desc"}]} :name)
      ["Invoice extra" "Invoice"]]
     ["dep without source" (cmp {:entity :deployment :filter {"withoutSource" true}} :name) ["Orders"]]
     ["dep source" (cmp {:entity :deployment :filter {"source" "api"} :sort [{:by "id" :order "asc"}]} :name) ["Invoice" "Invoice extra"]]
     ["dep after before" (cmp {:entity :deployment :filter {"after" "2026-01-15T00:00:00.000+0000" "before" "2026-02-15T00:00:00.000+0000"}} :name) ["Orders"]]
     ["dep pages" (page-through ds eng {:entity :deployment} :name 2) [["Invoice extra" "Orders"] ["Invoice"]]]
     ["dep count" (q/count! ds eng {:entity :deployment :filter {"source" "api"}}) 2]
     ["dep compat shape" (select-keys (first (cmp {:entity :deployment :filter {"id" (u 2)}} identity)) [:id :name :deploymentTime :source])
      {:id (str (u 2)) :name "Orders" :deploymentTime "2026-02-01T00:00:00.000+0000" :source nil}]
     ;; subscriptions and message lookups
     ["sub all" (sub :event-subscription {}) (vec (sort (us 61 62 63 64)))]
     ["sub type" (sub :event-subscription {"eventType" "signal"}) (us 64)]
     ["sub name" (sub :event-subscription {"eventName" "order-paid"}) (us 61 62)]
     ["sub execution" (sub :event-subscription {"executionId" (u 32)}) (us 62)]
     ["sub instance" (sub :event-subscription {"processInstanceId" (u 24)}) (us 64)]
     ["sub activity" (sub :event-subscription {"activityId" "approve"}) (us 61 62)]
     ["msg name" (sub :message-subscription {"messageName" "order-paid"}) (us 61 62)]
     ["msg bk" (sub :message-subscription {"messageName" "order-paid" "businessKey" "A-2"}) (us 62)]
     ["msg start" (sub :message-subscription {"startEventsOnly" true}) (us 63)]
     ["msg definition key" (sub :message-subscription {"processDefinitionKey" "orders"}) (us 63)]
     ["msg excludes signals" (sub :message-subscription {"eventType" "signal"}) []]
     ["signal" (sub :signal-subscription {"signalName" "stop"}) (us 64)]
     ["sub tenant" (sub :event-subscription {"tenantIdIn" ["t"]}) []]
     ["sub sort" (cmp {:entity :event-subscription :sort [{:by "created" :order "desc"}]} :id)
      (mapv str (reverse (map u [61 62 63 64])))]
     ["sub compat" (select-keys (first (cmp {:entity :message-subscription :filter {"startEventsOnly" true}} identity))
                                [:eventType :eventName :executionId :activityId :createdDate :tenantId])
      {:eventType "message" :eventName "start-order" :executionId nil :activityId "start"
       :createdDate "2026-04-03T00:00:00.000+0000" :tenantId nil}]
     ["sub count" (q/count! ds eng {:entity :message-subscription}) 3]
     ["sub pages" (mapv count (page-through ds eng {:entity :event-subscription} :subscription-id 3)) [3 1]]
     ;; hostile input
     ["injection value"
      (pi {"businessKey" "x'; DROP TABLE wf.runs; --" "variables" [{:name "a'--" :operator "eq" :value "'; DELETE FROM wf.runs"}]})
      []]
     ["tables intact" (q/count! ds eng {:entity :process-instance :open :any}) 6]]))

(defn- run-checks!
  [kind]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [ds (datasource/open cfg)]
        (migrate/migrate! kind ds)
        (load-data! ds kind)
        (let [eng (q/engine kind)]
          (doseq [[label actual expected] (checks ds eng)]
            (testing (str (name kind) ": " label)
              (is (= expected actual))))
          (testing "errors are raised before any SQL runs"
            (doseq [spec [{:entity :process-instance :filter {"nope" 1}}
                          {:entity :process-instance :sort-by "nope" :sort-order "asc"}
                          {:entity :nope}]]
              (is (err/invalid? (try (q/fetch! ds eng spec) nil (catch Exception e e)))))
            (is (err/invalid? (try (q/fetch! ds eng {:entity :process-instance :style :native :after "garbage"})
                                   nil (catch Exception e e)))))))
      (finally (stop)))))

(deftest h2-queries
  (run-checks! :h2))

(deftest ^:docker postgres-queries
  (run-checks! :postgres))
