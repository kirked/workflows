;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.build-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.query :as q]
            [wf.query.build :as build]
            [wf.query.cursor :as cursor]
            [wf.query.error :as err]
            [wf.query.registry :as reg])
  (:import (java.time OffsetDateTime)
           (java.util UUID)))

(def pg (q/engine :postgres))
(def h2 (q/engine :h2))

(defn- code
  [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (when (err/invalid? e) (:code (ex-data e))))))

(def deployment-cols
  "dp.created_at AS created_at, dp.deployment_id AS deployment_id, dp.name AS name, dp.source AS source, dp.tenant_id AS tenant_id")

(deftest golden-deployment
  (let [spec {:entity :deployment
              :filter {"nameLike" "inv%" "source" "api" "withoutSource" false}
              :sort [{:by "deploymentTime" :order "desc"}]
              :first-result 20 :max-results 10}]
    (is (= [(str "SELECT " deployment-cols " FROM wf.deployments dp"
                 " WHERE dp.name LIKE ? ESCAPE '\\' AND dp.source = ?"
                 " ORDER BY dp.created_at DESC NULLS LAST, dp.deployment_id ASC NULLS LAST"
                 " OFFSET ? ROWS FETCH FIRST ? ROWS ONLY")
            "inv%" "api" 20 10]
           (q/select-sqlvec pg spec)
           (q/select-sqlvec h2 spec)))
    (is (= ["SELECT COUNT(*) AS total FROM wf.deployments dp WHERE dp.name LIKE ? ESCAPE '\\' AND dp.source = ?"
            "inv%" "api"]
           (q/count-sqlvec pg spec)))))

(deftest golden-no-filters-no-paging
  (is (= [(str "SELECT " deployment-cols " FROM wf.deployments dp ORDER BY dp.deployment_id ASC NULLS LAST")]
         (q/select-sqlvec pg {:entity :deployment})))
  (is (= ["SELECT COUNT(*) AS total FROM wf.deployments dp"]
         (q/count-sqlvec pg {:entity :deployment})))
  (testing "offset alone"
    (is (str/ends-with? (first (q/select-sqlvec pg {:entity :deployment :first-result 3}))
                        "OFFSET ? ROWS"))))

(deftest joins-only-when-needed
  (let [sql (fn [spec] (first (q/select-sqlvec pg spec)))
        cnt (fn [spec] (first (q/count-sqlvec pg spec)))]
    (is (not (str/includes? (sql {:entity :process-instance}) "wf.definitions")))
    (is (str/includes? (sql {:entity :process-instance :filter {"processDefinitionKey" "k"}})
                       "JOIN wf.definitions d ON d.definition_id = r.definition_id"))
    (is (str/includes? (sql {:entity :process-instance :sort [{:by "definitionKey" :order "asc"}]})
                       "JOIN wf.definitions d"))
    (is (= "SELECT COUNT(*) AS total FROM wf.runs r WHERE r.open" (cnt {:entity :process-instance})))
    (testing "dependencies of a join"
      (is (str/includes? (sql {:entity :execution}) "JOIN wf.runs r")))))

(deftest open-flag
  (let [w (fn [spec] (first (q/count-sqlvec pg spec)))]
    (is (str/ends-with? (w {:entity :process-instance}) "WHERE r.open"))
    (is (str/ends-with? (w {:entity :process-instance :open false}) "WHERE NOT r.open"))
    (is (= "SELECT COUNT(*) AS total FROM wf.runs r" (w {:entity :process-instance :open :any})))
    (is (= :unsupported (code #(q/count-sqlvec pg {:entity :deployment :open false}))))
    (is (= :bad-value (code #(q/count-sqlvec pg {:entity :process-instance :open "yes"}))))))

(deftest operators-and-types
  (let [sv (fn [f] (q/count-sqlvec pg {:entity :process-definition :filter f}))
        id (UUID/randomUUID)]
    (is (= ["SELECT COUNT(*) AS total FROM wf.definitions d WHERE d.kind = 'process' AND NOT d.hidden AND d.version = ?" 3]
           (sv {"version" "3"})))
    (is (= (str "SELECT COUNT(*) AS total FROM wf.definitions d WHERE d.kind = 'process' AND NOT d.hidden"
                " AND d.model_key IN (?,?,?)")
           (first (sv {:keysIn "a, b,c"}))))
    (is (= [id] (rest (sv {"processDefinitionId" (str id)}))))
    (testing "false flags add nothing, empty lists match nothing"
      (is (not (str/includes? (first (sv {"suspended" false})) "suspended")))
      (is (str/ends-with? (first (sv {"keysIn" []})) "1 = 0")))
    (testing "tenants: filter matches nothing, withoutTenantId ignored"
      (is (str/ends-with? (first (sv {"tenantIdIn" ["t"]})) "1 = 0"))
      (is (not (str/includes? (first (sv {"withoutTenantId" true})) "tenant"))))
    (testing "nil values are absent"
      (is (= (q/count-sqlvec pg {:entity :process-definition})
             (sv {"name" nil}))))
    (testing "dates"
      (let [[_ d] (q/count-sqlvec pg {:entity :deployment :filter {"after" "2026-01-02T03:04:05.678+0000"}})]
        (is (= (OffsetDateTime/parse "2026-01-02T03:04:05.678Z") d))))
    (is (= :bad-value (code #(sv {"version" "x"}))))
    (is (= :bad-value (code #(sv {"processDefinitionId" ""}))))))

(deftest variables
  (let [f (fn [eng vars] (q/count-sqlvec eng {:entity :process-instance :filter {"variables" vars}}))
        tail (fn [sql] (second (re-find #"xv\.name = \? AND (.*)\)$" sql)))]
    (testing "numbers, text, null, in, like"
      (is (= "xv.num_value >= ?" (tail (first (f pg [{:name "n" :operator "gteq" :value 5}])))))
      (is (= "xv.num_value = ?" (tail (first (f pg [{:name "n" :operator "eq" :value true}])))))
      (is (= "xv.text_value LIKE ? ESCAPE '\\'"
             (tail (first (f pg [{"name" "s" "operator" "like" "value" "a%"}])))))
      (is (= "xv.type = ?" (tail (first (f pg [{:name "n" :operator "eq" :value nil}])))))
      (is (= "xv.text_value IN (?,?)"
             (tail (first (f pg [{:name "s" :operator "in" :value ["a" "b"]}]))))))
    (testing "text equality differs by dialect: pg uses the index prefix"
      (is (= "left(xv.text_value, 100) = left(?, 100) AND xv.text_value = ?"
             (tail (first (f pg [{:name "s" :operator "eq" :value "v"}])))))
      (is (= "xv.text_value = ?" (tail (first (f h2 [{:name "s" :operator "eq" :value "v"}]))))))
    (testing "GET form"
      (is (= [{:name "a" :operator "gt" :value 5} {:name "b_c" :operator "eq" :value "x y"}
              {:name "t" :operator "eq" :value true}]
             (q/parse-variables-param "a_gt_5,b_c_eq_x y,t_eq_true")))
      (is (= (f pg [{:name "a" :operator "gt" :value 5}]) (f pg "a_gt_5"))))
    (testing "variable instances compare their own row"
      (is (= ["SELECT COUNT(*) AS total FROM wf.variables v WHERE v.status = 'created' AND v.open AND v.name = ? AND v.num_value = ?" "a" 1M]
             (q/count-sqlvec pg {:entity :variable-instance :filter {"variableValues" "a_eq_1"}}))))
    (testing "errors"
      (is (= :bad-variable (code #(f pg [{:name "n" :operator "regex" :value 1}]))))
      (is (= :bad-variable (code #(f pg [{:name "n" :operator "like" :value 1}]))))
      (is (= :bad-variable (code #(f pg [{:name "n" :operator "gt" :value nil}]))))
      (is (= :bad-variable (code #(f pg [{:name "" :operator "eq" :value 1}]))))
      (is (= :bad-variable (code #(f pg [{:name "n" :operator "in" :value ["a" 1]}]))))
      (is (= :bad-variable (code #(f pg [{:name "n" :operator "eq" :value {:a 1}}]))))
      (is (= :bad-variable (code #(f pg "garbage")))))))

(deftest rejects-unknown-names
  (testing "filters"
    (is (= :unknown-filter (code #(q/select-sqlvec pg {:entity :deployment :filter {"nope" 1}}))))
    (let [e (try (q/select-sqlvec pg {:entity :deployment :filter {"x" 1}}) (catch Exception e e))]
      (is (re-find #"Unknown filter \"x\" for deployment; allowed: after, before, id," (ex-message e)))
      (is (= ["x"] (:unknown (ex-data e))))))
  (testing "sorts"
    (is (= :unknown-sort (code #(q/select-sqlvec pg {:entity :deployment :sort [{:by "id; DROP" :order "asc"}]}))))
    (is (= :bad-sort (code #(q/select-sqlvec pg {:entity :deployment :sort-by "id"}))))
    (is (= :bad-sort-order (code #(q/select-sqlvec pg {:entity :deployment :sort-by "id" :sort-order "up"}))))
    (is (= [:asc] (->> (q/select-sqlvec pg {:entity :deployment :sort-by "id" :sort-order "ASC"}) first
                       (re-seq #"ASC") (map (constantly :asc)) distinct))))
  (testing "entity"
    (is (= :unknown-entity (code #(q/select-sqlvec pg {:entity :nope})))))
  (testing "native vocabulary is separate"
    (is (= :unknown-filter (code #(q/select-sqlvec pg {:entity :deployment :style :native :filter {"nameLike" "x"}}))))
    (is (= :unknown-filter (code #(q/select-sqlvec pg {:entity :deployment :filter {"name-from" "x"}}))))
    (is (= :unsupported (code #(q/select-sqlvec pg {:entity :deployment :style :native :sort-by "id" :sort-order "asc"})))))
  (testing "paging"
    (is (= :bad-value (code #(q/select-sqlvec pg {:entity :deployment :first-result -1}))))
    (is (= :bad-value (code #(q/select-sqlvec pg {:entity :deployment :max-results "ten"}))))
    (is (= :bad-value (code #(q/select-sqlvec pg {:entity :deployment :style :native :limit 0}))))
    (is (= :bad-value (code #(q/select-sqlvec pg {:entity :deployment :style :native :limit 5000}))))
    (is (= :too-many-values (code #(q/select-sqlvec pg {:entity :process-instance
                                                        :filter {"processInstanceIds" (repeat 1001 "1")}}))))))

(deftest injection-never-reaches-sql
  (let [evil "x'); DROP TABLE wf.runs; --"
        sv   (q/select-sqlvec pg {:entity :process-instance
                                  :filter {"businessKey" evil "businessKeyLike" evil
                                           "processDefinitionKeyIn" [evil]
                                           "variables" [{:name evil :operator "eq" :value evil}
                                                        {:name "n" :operator "like" :value evil}]
                                           "activityIdIn" [evil]}
                                  :first-result 0 :max-results 1})]
    (is (not (re-find #"DROP|evil|--" (first sv))))
    (is (= 8 (count (filter #{evil} (rest sv))))))
  (testing "names and operators are looked up, never spliced"
    (doseq [bad ["businessKey = 1 OR 1=1" "r.run_id" "1; --" "id\u0000"]]
      (is (= :unknown-filter (code #(q/select-sqlvec pg {:entity :process-instance :filter {bad 1}}))))
      (is (= :unknown-sort (code #(q/select-sqlvec pg {:entity :process-instance :sort [{:by bad :order "asc"}]})))))
    (is (= :bad-sort-order (code #(q/select-sqlvec pg {:entity :process-instance :sort-by "instanceId"
                                                       :sort-order "asc; DROP TABLE x"}))))
    (is (= :bad-variable (code #(q/select-sqlvec pg {:entity :process-instance
                                                     :filter {"variables" [{:name "a" :operator "eq OR 1=1" :value 1}]}})))))
  (testing "list values stay bound"
    (is (= ["SELECT COUNT(*) AS total FROM wf.definitions d WHERE d.kind = 'process' AND NOT d.hidden AND d.model_key IN (?,?)"
            "a" "b') --"]
           (q/count-sqlvec pg {:entity :process-definition :filter {"keysIn" ["a" "b') --"]}})))))

(deftest native-cursor
  (let [ts (java.time.Instant/parse "2026-03-04T05:06:07.123456Z")
        id (UUID/randomUUID)
        tok (cursor/encode [:instant :uuid] [ts id])
        spec {:entity :process-instance :style :native :limit 20 :after tok
              :filter {"business-key" "k" "started-at-to" "2027-01-01T00:00:00Z"}}
        {[sql & params] :sqlvec limit :limit} (#'build/select pg spec)]
    (is (= 20 limit))
    (is (str/includes?
         sql (str " FROM wf.runs r WHERE r.open AND r.business_key = ? AND r.started_at < ?"
                  " AND (r.started_at, r.run_id) < (?,?)"
                  " ORDER BY r.started_at DESC NULLS LAST, r.run_id DESC NULLS LAST"
                  " OFFSET ? ROWS FETCH FIRST ? ROWS ONLY")))
    (is (= ["k" (OffsetDateTime/parse "2027-01-01T00:00:00Z")
            (OffsetDateTime/parse "2026-03-04T05:06:07.123456Z") id 0 21]
           params))
    (testing "count ignores the cursor"
      (is (= "SELECT COUNT(*) AS total FROM wf.runs r WHERE r.open AND r.business_key = ? AND r.started_at < ?"
             (first (q/count-sqlvec pg spec)))))
    (testing "bad tokens"
      (doseq [t ["!!!" (cursor/encode [:uuid] [id]) "bnVsbA"]]
        (is (= :bad-cursor (code #(q/select-sqlvec pg (assoc spec :after t)))))))))

(def ^:private base
  {:t {:from "wf.deployments t" :pk ["t.deployment_id"]
       :columns {:id {:expr "t.deployment_id" :type :uuid}
                 :name {:expr "t.name" :type :text}
                 :hid {:expr "j.name" :type :text :hidden true :join "j"}}
       :joins [{:alias "j" :sql "JOIN wf.files j ON j.file_id = t.deployment_id"}]
       :order [[:id :asc]]}})

(deftest registry-validation
  (is (map? (reg/build base)))
  (testing "bad definitions are refused at load"
    (doseq [[what f] {"mixed order directions" #(assoc-in % [:t :order] [[:name :asc] [:id :desc]])
                      "hidden order column" #(assoc-in % [:t :order] [[:hid :asc]])
                      "unknown join" #(assoc-in % [:t :columns :hid :join] "zz")
                      "filter on a missing column" #(assoc-in % [:t :filters] {"f" {:column :zz :op :eq}})
                      "filter on an expression" #(-> %
                                                     (assoc-in [:t :columns :e] {:expr "(t.a = 1)" :type :bool})
                                                     (assoc-in [:t :filters] {"f" {:column :e :op :eq}}))
                      "bad operator" #(assoc-in % [:t :filters] {"f" {:column :id :op :drop}})
                      "bad type" #(assoc-in % [:t :columns :id :type] :blob)
                      "sort on an expression" #(-> %
                                                   (assoc-in [:t :columns :e] {:expr "x OR 1" :type :bool})
                                                   (assoc-in [:t :sorts] {"s" :e}))}]
      (is (thrown? clojure.lang.ExceptionInfo (reg/build (f base))) what)))
  (testing "extends merges and abstract entities are not queryable"
    (let [r (reg/build (-> base
                           (assoc :_a {:filters {"f" {:column :id :op :eq}}})
                           (assoc :u {:extends [:t :_a] :where ["t.name = 'x'"]})))]
      (is (= [:t :u] (sort (keys (:entities r)))))
      (is (= #{"f"} (set (keys (get-in r [:entities :u :filters])))))
      (is (= ["t.name = 'x'"] (get-in r [:entities :u :where])))))
  (testing "shipped registry loads and covers the Phase 3 resources"
    (is (every? (set (q/entities pg))
                [:deployment :process-definition :process-instance :execution
                 :variable-instance :event-subscription :message-subscription]))))

(deftest every-entity-selects-and-counts
  (doseq [eng [pg h2] e (q/entities eng) style [:compat :native]]
    (is (string? (first (q/select-sqlvec eng {:entity e :style style}))) (str e style))
    (is (string? (first (q/count-sqlvec eng {:entity e :style style}))))))

(deftest case-insensitive-and-negated-operators
  (let [sql (fn [flt] (q/count-sqlvec pg {:entity :task :filter flt}))]
    (is (= "SELECT COUNT(*) AS total FROM wf.tasks t WHERE t.open AND LOWER(t.name) = LOWER(?)"
           (first (sql {"name" "Alpha"}))))
    (is (str/ends-with? (first (sql {"nameNotLike" "a%"})) "LOWER(t.name) NOT LIKE LOWER(?) ESCAPE '\\'"))
    (is (str/ends-with? (first (sql {"taskDefinitionKeyNotIn" ["a" "b"]})) "t.process_step_id NOT IN (?,?)"))
    (is (str/ends-with? (first (sql {"assigneeNotIn" []})) "1 = 1"))
    (testing "an instant is a one millisecond range"
      (let [[s & ps] (sql {"dueDate" "2027-01-10T00:00:00.000+0000"})]
        (is (str/ends-with? s "t.due_at >= ? AND t.due_at < ?"))
        (is (= 2 (count ps)))))))

(deftest or-groups
  (let [[s & ps] (q/count-sqlvec pg {:entity :task
                                     :filter {"priority" 1}
                                     :or [{:filter {"assignee" "ann" "owner" "bob"}}
                                          {:filter {}}
                                          {:filter {"name" "x"} :names-ignore-case true}]})]
    (is (str/includes? s "t.priority = ? AND (t.assignee = ? OR t.owner = ?) AND (LOWER(t.name) = LOWER(?))"))
    (is (= [1 "ann" "bob" "x"] ps))
    (is (code #(q/count-sqlvec pg {:entity :task :style :native :or [{:filter {}}]})))))

(deftest variable-filters-and-sorts
  (let [[s & ps] (q/select-sqlvec pg {:entity :task
                                      :filter {"taskVariables" [{:name "Foo" :operator "like" :value "a%"}]}
                                      :or [{:filter {"processVariables" [{:name "n" :operator "gt" :value 5}]}
                                            :names-ignore-case true}]
                                      :sort [{:by "taskVariable" :order "desc"
                                              :parameters {:variable "n" :type "Integer"}}
                                             {:by "caseInstanceId" :order "asc"}]})]
    (is (str/includes? s "xv.text_value LIKE ?"))
    (is (str/includes? s "LOWER(xv.name) = LOWER(?) AND xv.num_value > ?"))
    (is (str/includes? s "ORDER BY (SELECT xv.num_value FROM wf.variables xv WHERE xv.task_id = t.task_id"))
    (is (not (str/includes? s "case")))
    (is (= ["Foo" "a%" "n" 5M "n"] (take 5 ps)))
    (is (code #(q/select-sqlvec pg {:entity :task :sort [{:by "taskVariable" :order "asc"}]})))))

(deftest native-run-search-filters
  (let [sql (fn [filters] (q/select-sqlvec pg {:entity :process-instance :style :native :filter filters}))
        eq (fn [v] (first (sql {"variable" [{:name "a" :operator "eq" :value v :lenient? true}]})))]
    (testing "a lenient eq on text also matches the number or boolean it spells"
      (is (str/includes? (eq "5") "xv.num_value = ?"))
      (is (str/includes? (eq "true") "xv.type = 'boolean'"))
      (is (not (str/includes? (eq "five") "num_value"))))
    (is (str/includes? (first (sql {"business-key-like" "a%"})) "business_key LIKE ?"))
    (is (= :unknown-filter
           (code #(q/select-sqlvec pg {:entity :process-instance :filter {"run-id-in" ["x"]}}))))))
