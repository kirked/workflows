;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.authz-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [differential.authz-matrix :as m]
            [wf.authz :as authz]
            [wf.authz.mapping :as mapping]
            [wf.query.registry :as reg]))

(def ^:private recorded
  (delay (edn/read-string (slurp "test/differential/recorded/authz-matrix.edn"))))

(deftest matrix-agrees-with-camunda
  (doseq [matrix [:full :pairs]
          :let [combos @(m/matrices matrix)]
          {gstate :global :keys [check star list]} (get @recorded matrix)]
    (let [groups (cond-> ["g"] (= :pairs matrix) (conj "h"))
          diffs  (keep-indexed
                  (fn [i combo]
                    (let [rs (m/rules combo gstate "d" "u" "g" "h")
                          ok #(if (authz/authorized? rs {:user-id "u" :groups groups}
                                                     m/resource-type % :read)
                                \1 \0)
                          s  (ok "d")]
                      (when (not= [s (ok "*") s] [(nth check i) (nth star i) (nth list i)])
                        [combo (nth check i) (nth star i) (nth list i)])))
                  combos)]
      (is (= (count combos) (count check) (count star) (count list)))
      (is (empty? (take 3 diffs)) (str matrix " " gstate)))))

(defn- rule
  [type who id & perms]
  (merge {:type type :resource-type 8 :resource-id id :permissions (set perms)} who))

(def ^:private kim {:user-id "kim" :groups ["g"]})
(def ^:private u {:user-id "kim"})
(def ^:private g {:group-id "g"})

(defn- ok?
  [& rules]
  (authz/authorized? rules kim 8 "a" :read))

(deftest precedence
  (testing "user over group over global"
    (is (ok? (rule :grant u "*" :read) (rule :revoke g "a" :read)))
    (is (not (ok? (rule :revoke u "*" :read) (rule :grant g "a" :read))))
    (is (not (ok? (rule :revoke g "*" :read) (rule :global {} "a" :read)))))
  (testing "specific over * within a level, grant over revoke at the same id"
    (is (not (ok? (rule :grant u "*" :read) (rule :revoke u "a" :read))))
    (is (ok? (rule :grant u "a" :read) (rule :revoke u "a" :read))))
  (testing "a global rule lacking the permission denies only once a revoke exists"
    (let [rs [(rule :global {} "a" :update) (rule :global {} "*" :read)]]
      (is (apply ok? rs))
      (is (not (apply ok? (rule :revoke g "zzz" :read) rs)))))
  (testing "other principals, other types, no id, :all"
    (is (not (ok? (rule :grant {:user-id "lee"} "*" :read) (rule :grant {:group-id "x"} "*" :read))))
    (is (not (authz/authorized? [(rule :grant u "*" :read)] kim 7 "a" :read)))
    (is (not (authz/authorized? [(rule :grant u "a" :read)] kim 8 nil :read)))
    (is (ok? (rule :grant u "a" :all)))
    (is (not (ok? (rule :grant u "*" :all) (rule :revoke u "a" :all))))
    (is (not (authz/authorized? [(rule :grant {} "*" :read)] {} 8 "a" :read)))))

(deftest commands
  (let [grant (fn [resource id & perms]
                {:type :grant :user-id "kim" :resource-type (authz/resource-type resource)
                 :resource-id id :permissions (set perms)})
        may?  (fn [rules command ids] (authz/permitted? rules kim command ids))]
    (testing "starting needs both clauses"
      (let [a (grant :process-instance "*" :create)
            b (grant :process-definition "invoice" :create-instance)]
        (is (may? [a b] :run/start {:definition-key "invoice"}))
        (is (not (may? [a] :run/start {:definition-key "invoice"})))
        (is (not (may? [b] :run/start {:definition-key "invoice"})))))
    (testing "either the instance or its definition"
      (is (may? [(grant :process-instance "r1" :delete)] :run/cancel {:run-id "r1"}))
      (is (may? [(grant :process-definition "invoice" :delete-instance)]
                :run/cancel {:run-id "r1" :definition-key "invoice"}))
      (is (not (may? [(grant :process-definition "*" :delete-instance)] :run/cancel {:run-id "r1"}))))
    (testing "every alternative names a real permission"
      (doseq [[command clauses] mapping/commands
              alternatives clauses
              [resource permission] alternatives]
        (is (get-in authz/resources [resource :permissions permission])
            (str command " " resource " " permission))))))

(deftest every-entity-is-mapped
  (is (= (set (keys (:entities @reg/default-registry))) (set (keys mapping/entities))))
  (doseq [[entity {:keys [read history]}] mapping/entities
          {:keys [resource permission]} (concat read history)]
    (is (get-in authz/resources [resource :permissions permission]) (str/join " " [entity resource]))))
