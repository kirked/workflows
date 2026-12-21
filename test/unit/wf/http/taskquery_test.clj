;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.taskquery-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.http.taskquery :as tq]))

(defn- failure
  [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e
         (select-keys (ex-data e) [:wf.http.dto/status :wf.http.dto/type]))))

(defn- message
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(defn- from-get
  [m]
  (tq/from-get {:query-params m}))

(deftest get-values
  (is (= {"priority" 3 "assigned" true "taskIdIn" ["a" "b"] "name" "x"
          "dueBefore" "2027-01-10T00:00:00.000+0000"}
         (from-get {"priority" "3" "assigned" "true" "taskIdIn" "a,b" "name" "x" "unknown" "y"
                    "dueBefore" "2027-01-10T00:00:00.000+0000"})))
  (is (= {"taskIdIn" []} (from-get {"taskIdIn" ""})))
  (is (= "Cannot set query parameter 'priority' to value 'x': Cannot convert value x to java type java.lang.Integer"
         (message #(from-get {"priority" "x"}))))
  (is (= "Cannot set query parameter 'dueBefore' to value '2027-01-10': Cannot convert value \"2027-01-10\" to java type java.util.Date"
         (message #(from-get {"dueBefore" "2027-01-10"})))))

(deftest variables
  (is (= {"taskVariables" [{:name "a" :operator "eq" :value 1}
                           {:name "b" :operator "like" :value "x%"}]}
         (from-get {"taskVariables" "a_eq_1,b_like_x%"})))
  (is (= "Invalid task variable comparator specified: zz"
         (message #(from-get {"taskVariables" "a_zz_1"}))))
  (is (= "Invalid process variable comparator specified: in"
         (message #(tq/from-json {"processVariables" [{"name" "a" "operator" "in" "value" 1}]}))))
  (is (= {:name "a" :operator "notLike" :value "x"}
         (first (get (tq/from-json {"processVariables" [{"name" "a" "operator" "notLike" "value" "x"}]})
                     "processVariables"))))
  (is (= "Invalid task variable comparator specified: notLike"
         (message #(tq/from-json {"taskVariables" [{"name" "a" "operator" "notLike" "value" "x"}]})))))

(deftest sorting
  (is (= [{:sortBy "created" :sortOrder "desc"}]
         (get (from-get {"sortBy" "created" "sortOrder" "desc"}) "sorting")))
  (is (= 400 (:wf.http.dto/status (failure #(from-get {"sortBy" "created"})))))
  (is (= 400 (:wf.http.dto/status (failure #(from-get {"sortBy" "taskVariable" "sortOrder" "asc"})))))
  (is (= "NotValidException"
         (:wf.http.dto/type (failure #(tq/from-json {"sorting" [{"sortBy" "created"}]}))))))

(deftest candidates
  (let [spec (fn [m] (tq/->spec (tq/from-json m) {}))]
    (is (= {"candidateUser" "u"} (:filter (spec {"candidateUser" "u"}))))
    (is (= {"candidateGroupAny" "g"}
           (:filter (spec {"candidateGroup" "g" "includeAssignedTasks" true}))))
    (is (= {"candidateGroup" "g"} (:filter (spec {"candidateGroup" "g" "candidateGroups" ["h"]}))))
    (is (= 500 (:wf.http.dto/status (failure #(spec {"candidateUser" "u" "candidateGroup" "g"})))))
    (testing "within an or group both are allowed, but the with-flags are not"
      (is (= [{"candidateUser" "u" "candidateGroup" "g"}]
             (mapv :filter (:or (spec {"orQueries" [{"candidateUser" "u" "candidateGroup" "g"}]})))))
      (is (= 500 (:wf.http.dto/status
                  (failure #(spec {"orQueries" [{"withCandidateGroups" true}]}))))))))

(deftest expressions
  (let [q (tq/from-json {"assigneeExpression" "${currentUser()}"
                         "candidateGroupsExpression" "${currentUserGroups()}"})
        p {:user-id "ann" :groups ["g1" "g2"]}]
    (is (= "BadUserRequestException" (:wf.http.dto/type (failure #(tq/->spec q {:principal p})))))
    (is (= {"assignee" "ann" "candidateGroups" ["g1" "g2"]}
           (:filter (tq/->spec q {:expressions? true :principal p}))))
    (is (re-matches #"\d{4}-\d\d-\d\dT.*"
                    (get-in (tq/->spec (tq/from-json {"dueBeforeExpression" "${dateTime().plusDays(2)}"})
                                       {:expressions? true :principal p})
                            [:filter "dueBefore"])))))

(deftest stored-form
  (is (= {"name" "x" "assigned" true "taskVariables" [] "processVariables" [] "caseInstanceVariables" []
          "orQueries" [{"assignee" "a" "taskVariables" [] "processVariables" []
                        "caseInstanceVariables" []}]}
         (tq/stored (tq/from-json {"name" "x" "assigned" true "unassigned" false
                                   "orQueries" [{"assignee" "a"}]}))))
  (is (= {"name" "b" "taskVariables" [{:name "a" :operator "eq" :value 1}
                                      {:name "c" :operator "eq" :value 2}]}
         (tq/merge-queries {"name" "a" "taskVariables" [{:name "a" :operator "eq" :value 1}]}
                           {"name" "b" "taskVariables" [{:name "c" :operator "eq" :value 2}]}))))
