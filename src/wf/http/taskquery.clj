;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.taskquery
  "Camunda's TaskQueryDto: reads a GET query string, a POST body or a saved filter's query into a
   canonical map (field name to typed value), and turns that into a wf.query spec. The same map is
   what a filter stores, so a saved query and an ad hoc one take the same path.

   Differences from Camunda: GET variable values are typed (numbers and booleans are not compared
   as text); an operator-less variable is a 400, not a 500; expressions are evaluated for the
   forms `${currentUser()}`, `${currentUserGroups()}`, `${now()}` and `${dateTime()}` with
   plus/minus Years to Seconds."
  (:require [clojure.string :as str]
            [wf.http.dto :as dto]
            [wf.id :as id])
  (:import (java.time OffsetDateTime ZoneOffset)
           (java.time.format DateTimeFormatter DateTimeParseException)))

;;; Fields

(defn- names
  [& groups]
  (into [] (mapcat #(str/split % #"\s+")) groups))

(def ^:private field-types
  (merge
   (zipmap (names "processInstanceBusinessKey processInstanceBusinessKeyLike processDefinitionKey"
                  "processDefinitionId processDefinitionName processDefinitionNameLike"
                  "processInstanceId executionId taskDefinitionKey taskDefinitionKeyLike name"
                  "nameNotEqual nameLike nameNotLike description descriptionLike assignee"
                  "assigneeLike owner candidateGroup candidateGroupLike candidateUser involvedUser"
                  "parentTaskId taskId delegationState caseInstanceId caseInstanceBusinessKey"
                  "caseInstanceBusinessKeyLike caseDefinitionId caseDefinitionKey"
                  "caseDefinitionName caseDefinitionNameLike caseExecutionId")
           (repeat :string))
   (zipmap (names "processInstanceBusinessKeyIn processDefinitionKeyIn taskDefinitionKeyIn"
                  "taskDefinitionKeyNotIn assigneeIn assigneeNotIn taskIdIn processInstanceIdIn"
                  "activityInstanceIdIn candidateGroups tenantIdIn")
           (repeat :list))
   (zipmap (names "priority minPriority maxPriority") (repeat :int))
   (zipmap (names "assigned unassigned active suspended withoutDueDate withCandidateGroups"
                  "withoutCandidateGroups withCandidateUsers withoutCandidateUsers"
                  "includeAssignedTasks withoutTenantId variableNamesIgnoreCase"
                  "variableValuesIgnoreCase")
           (repeat :bool))
   (zipmap (names "dueDate dueBefore dueAfter followUpDate followUpBefore followUpAfter"
                  "followUpBeforeOrNotExistent createdOn createdBefore createdAfter updatedAfter")
           (repeat :date))
   (zipmap (names "taskVariables processVariables caseInstanceVariables") (repeat :vars))))

(def ^:private expression-bases
  (names "assignee assigneeLike owner candidateGroup candidateGroups candidateUser involvedUser"
         "createdBefore createdOn createdAfter dueBefore dueDate dueAfter followUpBefore"
         "followUpDate followUpAfter followUpBeforeOrNotExistent processInstanceBusinessKey"
         "processInstanceBusinessKeyLike taskDefinitionKeyLike nameLike nameNotLike descriptionLike"))

(def ^:private expression-fields
  (into {} (map (fn [b] [(str b "Expression") b])) expression-bases))

(def ^:private or-restricted
  (names "withCandidateGroups withoutCandidateGroups withCandidateUsers withoutCandidateUsers"))

(def sort-fields
  #{"instanceId" "caseInstanceId" "dueDate" "executionId" "caseExecutionId" "assignee" "created"
    "lastUpdated" "followUpDate" "description" "id" "name" "nameCaseInsensitive" "priority"
    "processVariable" "executionVariable" "taskVariable" "caseExecutionVariable"
    "caseInstanceVariable"})

(def ^:private variable-sort-fields
  #{"processVariable" "executionVariable" "taskVariable" "caseExecutionVariable"
    "caseInstanceVariable"})

;;; Scalars

(def ^:private date-format (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSSZ"))

(defn- format-date
  [^OffsetDateTime t]
  (.format date-format (.withOffsetSameInstant t ZoneOffset/UTC)))

(defn- parse-date
  [s]
  (when (string? s)
    (try (OffsetDateTime/parse s date-format)
         (catch DateTimeParseException _ nil))))

(def ^:private ^:dynamic *quiet* false)

(defn- cannot
  [field raw java]
  (dto/bad-request (if *quiet* "" (str "Cannot set query parameter '" field "' to value '" raw "': Cannot convert value "
                                       (if (= "java.util.Date" java) (str "\"" raw "\"") raw)
                                       " to java type " java))))

(def ^:private var-operators
  {"eq" "eq" "neq" "neq" "gt" "gt" "gteq" "gteq" "lt" "lt" "lteq" "lteq" "like" "like"
   "notlike" "notLike"})

(defn- typed-text
  "A GET variable value: booleans and numbers are typed, anything else is text."
  [v]
  (cond (#{"true" "false"} v) (= "true" v)
        (re-matches #"-?\d{1,18}" v) (parse-long v)
        (re-matches #"-?\d+\.\d+" v) (bigdec v)
        :else v))

(defn- var-label
  [field]
  (case field "taskVariables" "task" "processVariables" "process" "caseInstanceVariables" "case instance"))

(defn- variable-entry
  [field {:keys [name operator value] :as m}]
  (let [op (some-> operator str str/lower-case)]
    (when-not (and (string? name) (not (str/blank? name)))
      (dto/bad-request (str "Variable name is required in " field)))
    (when (nil? operator)
      (dto/fail 500 "NullPointerException" "Cannot invoke \"String.equals(Object)\" because \"op\" is null"))
    (when-not (and (var-operators op) (not (and (= "notlike" op) (= "taskVariables" field))))
      (dto/bad-request (str "Invalid " (var-label field) " variable comparator specified: " operator)))
    (cond-> {:name name :operator (var-operators op)}
      (contains? m :value) (assoc :value value))))

(defn- get-variables
  [field raw]
  (into []
        (comp (remove str/blank?)
              (map (fn [item]
                     (let [[_ n op v] (re-matches #"(?s)(.+?)_([A-Za-z]+)_(.*)" item)]
                       (when-not n
                         (dto/bad-request
                          (str "Cannot set query parameter '" field "' to value '" raw
                               "': variable query parameter has to have format KEY_OPERATOR_VALUE.")))
                       (variable-entry field {:name n :operator op :value (typed-text v)})))))
        (str/split raw #",")))

(defn- bool
  [field raw]
  (cond (boolean? raw) raw
        (and (string? raw) (#{"true" "false"} (str/lower-case raw))) (= "true" (str/lower-case raw))
        :else (cannot field raw "java.lang.Boolean")))

(defn- int-value
  [field raw]
  (cond (integer? raw) (long raw)
        (and (string? raw) (re-matches #"-?\d{1,9}" raw)) (parse-long raw)
        :else (cannot field raw "java.lang.Integer")))

(defn- date-value
  [field raw]
  (if-let [t (parse-date raw)]
    (format-date t)
    (cannot field raw "java.util.Date")))

(defn- text-list
  [field raw]
  (cond (string? raw) (if (str/blank? raw) [] (vec (str/split raw #",")))
        (sequential? raw) (mapv (fn [x]
                                  (if (or (string? x) (number? x))
                                    (str x)
                                    (dto/bad-request (str "Invalid value in " field))))
                                raw)
        :else (dto/bad-request (str "Invalid value for " field))))

(defn- field-value
  "The canonical value of one field; `get?` for text from a query string."
  [get? field type raw]
  (case type
    :string (if (or (string? raw) (number? raw) (boolean? raw))
              (str raw)
              (dto/bad-request (str "Invalid value for " field)))
    :list (let [vs (text-list field raw)]
            (when (or get? (seq vs)) vs))
    :int (int-value field raw)
    :bool (bool field raw)
    :date (date-value field raw)
    :vars (cond (and get? (string? raw)) (get-variables field raw)
                (sequential? raw) (mapv #(variable-entry field (update-keys % keyword)) raw)
                :else (dto/bad-request (str "Invalid value for " field)))))

(defn- type-of
  [field]
  (or (field-types field) (when (expression-fields field) :string)))

;;; Sorting

(defn- not-valid
  [message]
  (dto/fail 400 "NotValidException" message 0))

(defn- sort-item
  [get? {:keys [sortBy sortOrder parameters]}]
  (let [known? (and sortBy (sort-fields sortBy))
        order? (#{"asc" "desc"} sortOrder)]
    (if get?
      (do
        (when-not (or (nil? sortBy) (and known? (not (variable-sort-fields sortBy))))
          (dto/bad-request (str "Cannot set query parameter 'sortBy' to value '" sortBy "'")))
        (when-not (or (nil? sortOrder) order?)
          (dto/bad-request (str "Cannot set query parameter 'sortOrder' to value '" sortOrder "'")))
        (when-not (and sortBy sortOrder)
          (dto/bad-request "Only a single sorting parameter specified. sortBy and sortOrder required")))
      (do
        ;; Camunda ignores an unknown field, then fails on the direction
        (when-not known?
          (not-valid "You should call any of the orderBy methods first before specifying a direction: currentOrderingProperty is null"))
        (when-not order?
          (not-valid "Invalid query: call asc() or desc() after using orderByXX(): direction is null"))
        (when (variable-sort-fields sortBy)
          (let [p (update-keys (or parameters {}) keyword)]
            (when-not (:variable p) (dto/fail 500 "NullValueException" "variableName is null" 0))
            (when-not (:type p) (dto/fail 500 "NullValueException" "valueType is null" 0))))))
    (cond-> {:sortBy sortBy :sortOrder sortOrder}
      (seq parameters) (assoc :parameters parameters))))

;;; Canonical queries

(defn- canonical
  "Canonical map of a JSON-shaped (string keys) or GET (all text) query."
  [m get?]
  (let [m (update-keys m name)
        base (binding [*quiet* (not get?)]
               (into {}
                     (keep (fn [[k raw]]
                             (when-let [t (and (some? raw) (type-of k))]
                               (when-some [v (field-value get? k t raw)] [k v]))))
                     m))
        _ (when-let [d (get base "delegationState")]
            (when-not (#{"PENDING" "RESOLVED"} (str/upper-case d))
              (dto/bad-request (str "Valid values for property 'delegationState' are 'PENDING' or 'RESOLVED', but was '"
                                    d "'"))))
        _ (when (and (not get?) (some? (get m "orQueries")) (not (sequential? (get m "orQueries"))))
            (dto/bad-request ""))
        sorting (when-let [s (get m "sorting")]
                  (when-not (sequential? s) (dto/bad-request "sorting must be a list"))
                  (mapv #(sort-item get? (update-keys % keyword)) s))]
    (cond-> base
      sorting (assoc "sorting" sorting)
      (and (not get?) (sequential? (get m "orQueries")))
      (assoc "orQueries" (mapv #(canonical % false) (get m "orQueries"))))))

(defn from-json
  "Canonical query of a POST body or a filter's stored query."
  [m]
  (canonical (or m {}) false))

(defn from-get
  "Canonical query of a GET request's query string."
  [req]
  (let [qp (:query-params req)
        q (canonical (dissoc qp "sortBy" "sortOrder") true)]
    (cond-> q
      (or (get qp "sortBy") (get qp "sortOrder"))
      (assoc "sorting" [(sort-item true {:sortBy (get qp "sortBy") :sortOrder (get qp "sortOrder")})]))))

(defn from-request
  "Canonical query of a GET or POST request."
  [req]
  (if (= :post (:request-method req))
    (from-json (dto/body req))
    (from-get req)))

(defn stored
  "The JSON map a filter keeps for a canonical query: Camunda's own shape, false flags dropped."
  [q]
  (letfn [(one [q or?]
            (-> (into {}
                      (remove (fn [[k v]] (or (false? v) (#{"orQueries" "sorting"} k))))
                      q)
                (merge (into {} (map (fn [k] [k (get q k [])])) ["taskVariables" "processVariables"
                                                                 "caseInstanceVariables"]))
                (cond-> (and (not or?) (get q "sorting")) (assoc "sorting" (get q "sorting")))
                (cond-> (not or?) (assoc "orQueries" (mapv #(one % true) (get q "orQueries"))))))]
    (one q false)))

(defn merge-queries
  "`a` extended by `b`: scalars of `b` win; variable lists, or groups and sorting are appended."
  [a b]
  (reduce (fn [m [k v]]
            (assoc m k (if (#{"taskVariables" "processVariables" "caseInstanceVariables" "orQueries"
                              "sorting"} k)
                         (into (vec (get m k)) v)
                         v)))
          a b))

;;; Expressions

(defn- evaluate-date
  [^String body]
  (let [[head & steps] (str/split body #"\.")]
    (when (#{"now()" "dateTime()"} head)
      (reduce (fn [^OffsetDateTime t step]
                (when t
                  (when-let [[_ dir unit n] (re-matches #"(plus|minus)(Years|Months|Weeks|Days|Hours|Minutes|Seconds)\((\d+)\)" step)]
                    (let [n (parse-long n)
                          n (if (= "minus" dir) (- n) n)]
                      (case unit
                        "Years" (.plusYears t n) "Months" (.plusMonths t n) "Weeks" (.plusWeeks t n)
                        "Days" (.plusDays t n) "Hours" (.plusHours t n)
                        "Minutes" (.plusMinutes t n) "Seconds" (.plusSeconds t n))))))
              (OffsetDateTime/now ZoneOffset/UTC)
              steps))))

(defn- evaluate
  "Value of `${...}` text for a field of `type`; other text is itself."
  [{:keys [user-id groups]} field type text]
  (if-let [[_ body] (re-matches #"(?s)\s*\$\{\s*(.*?)\s*\}\s*" text)]
    (let [fail! #(dto/fail 500 "ProcessEngineException"
                           (str "Unable to evaluate expression of '" field "': " text) 0)
          v (case body
              "currentUser()" (or user-id (fail!))
              "currentUserGroups()" (vec (or groups (fail!)))
              (or (some-> (evaluate-date body) format-date) (fail!)))]
      (case type
        :list (if (sequential? v) (vec v) [v])
        (if (sequential? v) (first v) (str v))))
    (case type :list (text-list field text) text)))

(defn- resolve-expressions
  [q expressions? principal]
  (reduce (fn [m [k v]]
            (if-let [base (expression-fields k)]
              (do
                (when-not expressions?
                  (dto/fail 400 "BadUserRequestException"
                            "Expressions are forbidden in adhoc queries. This behavior can be toggled in the process engine configuration"
                            0))
                (-> m (dissoc k)
                    (assoc base (evaluate principal k (field-types base) v))))
              (assoc m k v)))
          {}
          q))

;;; Spec

(defn- invalid-usage
  [what]
  (dto/fail 500 "ProcessEngineException" (str "Invalid query usage: " what) 0))

(defn- candidates
  "Candidate filters, which only see unassigned tasks unless includeAssignedTasks."
  [m or?]
  (let [cu (get m "candidateUser") cg (get m "candidateGroup") cgs (get m "candidateGroups")
        sfx (if (true? (get m "includeAssignedTasks")) "Any" "")]
    (when-not or?
      (when (and cu cg) (invalid-usage "cannot set both candidateUser and candidateGroup"))
      (when (and cu cgs (not cg)) (invalid-usage "cannot set both candidateGroupIn and candidateUser")))
    (-> (apply dissoc m ["candidateUser" "candidateGroup" "candidateGroups" "candidateGroupLike"])
        (cond-> cu (assoc (str "candidateUser" sfx) cu)
                cg (assoc (str "candidateGroup" sfx) cg)
                (and cgs (not cg)) (assoc (str "candidateGroups" sfx) cgs)
                (get m "candidateGroupLike") (assoc (str "candidateGroupLike" sfx)
                                                    (get m "candidateGroupLike"))))))

(defn- group-spec
  [q or?]
  (when or?
    (doseq [f or-restricted :when (true? (get q f))]
      (invalid-usage (str "cannot set " f "() within 'or' query"))))
  (let [m (candidates q or?)]
    {:filter (-> (into {}
                       (remove (fn [[k v]]
                                 (or (false? v)
                                     (and (= "active" k) (true? (get m "suspended")))
                                     (#{"orQueries" "sorting" "includeAssignedTasks"
                                        "variableNamesIgnoreCase" "variableValuesIgnoreCase"} k))))
                       m)
                 (cond-> (get m "processDefinitionId")
                   (update "processDefinitionId" #(:id (id/parse-definition %)))
                   (get m "activityInstanceIdIn")
                   (update "activityInstanceIdIn" #(mapv (comp :id id/parse-activity) %))))
     :names-ignore-case (true? (get q "variableNamesIgnoreCase"))
     :values-ignore-case (true? (get q "variableValuesIgnoreCase"))}))

(defn ->spec
  "wf.query spec parts of a canonical query. `expressions?` allows ${...} fields (saved filters);
   `principal` is {:user-id :groups}."
  [q {:keys [expressions? principal]}]
  (let [res #(resolve-expressions % expressions? principal)
        q' (res (dissoc q "orQueries"))
        top (group-spec q' false)
        sorting (not-empty (get q "sorting"))]
    (cond-> (assoc top :or (mapv #(group-spec (res %) true) (get q "orQueries")))
      sorting (assoc :sort (mapv (fn [{:keys [sortBy sortOrder parameters]}]
                                   {:by sortBy :order sortOrder :parameters parameters})
                                 sorting)))))

(defn spec
  "The spec parts of the request's query."
  [req]
  (->spec (from-request req) {:principal (:wf/principal req)}))

