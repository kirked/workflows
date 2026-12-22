;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.query.build
  "Pure SQL generation: spec + registry + snippets -> parameterised sqlvec.
   Table, column and join text comes from the registry and snippets only;
   user input is reduced to bind parameters or to a registry lookup."
  (:require [clojure.string :as str]
            [wf.authz.sql :as authz]
            [wf.query.coerce :as coerce]
            [wf.query.cursor :as cursor]
            [wf.query.error :as err]
            [wf.query.registry :as reg]
            [wf.query.snippets :as sn]))

(def max-in 1000)
(def default-limit 50)
(def max-limit 1000)

(defn- sv-join
  "One sqlvec from sqlvecs, joined by sep."
  [sep svs]
  (into [(str/join sep (map first svs))] (mapcat rest) svs))

(defn- never
  []
  ["1 = 0"])

(defn- fname
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- kget
  [m k]
  (let [v (get m (keyword k))] (if (some? v) v (get m (name k)))))

;;; Variables

(def ^:private var-ops #{"eq" "neq" "gt" "gteq" "lt" "lteq" "like" "notlike" "in"})

(defn parse-variables-param
  "Camunda GET form: \"name_op_value,...\" to [{:name :operator :value}]. A value is
   a boolean, number or string."
  [s]
  (into []
        (comp (remove str/blank?)
              (map (fn [item]
                     (let [[_ n op v] (re-matches #"(?s)(.+?)_(eq|neq|gt|gteq|lt|lteq|like)_(.*)" item)]
                       (when-not n
                         (err/fail! :bad-variable (str "Invalid variable filter " (pr-str item)) {:value item}))
                       {:name n :operator op
                        :value (cond (#{"true" "false"} v) (= "true" v)
                                     (re-matches #"-?\d{1,18}" v) (parse-long v)
                                     (re-matches #"-?\d+\.\d+" v) (bigdec v)
                                     :else v)}))))
        (str/split s #",")))

(defn- num-value
  [v ctx]
  (cond
    (boolean? v) (if v 1M 0M)
    (number? v) (coerce/->param :num v ctx)
    (or (inst? v) (instance? java.time.temporal.TemporalAccessor v))
    (bigdec (.toEpochMilli ^java.time.Instant (coerce/->instant v)))))

(defn- value-kind
  [v]
  (cond (nil? v) :null
        (string? v) :text
        (or (number? v) (boolean? v) (inst? v) (instance? java.time.temporal.TemporalAccessor v)) :num
        :else :bad))

(defn- var-cond
  "Predicate on a variables row `a` (alias) for one {name operator value}. opts :names-ic and
   :values-ic compare names and text values without case."
  [snips a c {:keys [names-ic values-ic]}]
  (let [nm  (kget c :name)
        op  (some-> (kget c :operator) name str/lower-case)
        v   (kget c :value)
        ctx {:name (str "variable " (pr-str nm))}
        col (fn [c*] (str a "." c*))
        f   (fn [k params] (sn/frag snips k params))
        ic  (fn [plain ic-k] (if values-ic ic-k plain))]
    (when-not (and (string? nm) (not (str/blank? nm)))
      (err/fail! :bad-variable "Variable filter needs a name" {:variable c}))
    (when-not (var-ops op)
      (err/fail! :bad-variable (str "Unknown variable operator " (pr-str op))
                 {:variable c :allowed (sort var-ops)}))
    (let [name-sv (f (if names-ic :ieq :eq) {:col (col "name") :v nm})
          value-sv
          (if (= "in" op)
            (let [vs (coerce/->list v ctx)
                  ks (set (map value-kind vs))]
              (cond
                (empty? vs) (never)
                (> (count vs) max-in) (err/fail! :too-many-values "Too many values" ctx)
                (= #{:text} ks) (f :in {:col (col "text_value") :vs (mapv #(coerce/->param :text % ctx) vs)})
                (= #{:num} ks) (f :in {:col (col "num_value") :vs (mapv #(num-value % ctx) vs)})
                :else (err/fail! :bad-variable "Variable list values must all be text or all numbers"
                                 {:variable c})))
            (case (value-kind v)
              :null (case op
                      "eq" (f :eq {:col (col "type") :v "null"})
                      "neq" (f :neq {:col (col "type") :v "null"})
                      (err/fail! :bad-variable (str "Operator " op " does not apply to null") {:variable c}))
              :text (case op
                      "eq" (if values-ic
                             (f :ieq {:col (col "text_value") :v v})
                             (f :text-eq {:col (col "text_value") :v v}))
                      "neq" (f (ic :neq :ineq) {:col (col "text_value") :v v})
                      "like" (f (ic :like :ilike) {:col (col "text_value") :v v})
                      "notlike" (f (ic :nlike :inlike) {:col (col "text_value") :v v})
                      (f (keyword op) {:col (col "text_value") :v v}))
              :num (if (#{"like" "notlike"} op)
                     (err/fail! :bad-variable "Operator like needs a text value" {:variable c})
                     (f (keyword op) {:col (col "num_value") :v (num-value v ctx)}))
              (err/fail! :bad-variable "Unsupported variable value" {:variable c})))]
      [name-sv value-sv])))

(defn- var-cond*
  "var-cond; a :lenient? eq on text also matches the number or boolean it spells."
  [snips a c opts]
  (let [[n v] (var-cond snips a c opts)
        s (kget c :value)
        other (when (and (kget c :lenient?) (= "eq" (kget c :operator)))
                (cond (#{"true" "false"} s) (= "true" s)
                      (re-matches #"-?\d{1,18}" s) (parse-long s)
                      (re-matches #"-?\d+\.\d+" s) (bigdec s)))]
    (if (nil? other)
      [n v]
      (let [[_ w] (var-cond snips a (assoc c :value other) opts)
            w (if (boolean? other)
                (sv-join " AND " [[(str a ".type = 'boolean'")] w])
                w)
            [sql & ps] (sv-join ") OR (" [v w])]
        [n (into [(str "((" sql "))")] ps)]))))

(defn- variables-filter
  [snips fname* {:keys [mode scope alias]} value opts]
  (let [conds (cond (string? value) (parse-variables-param value)
                    (sequential? value) (vec value)
                    :else (err/fail! :bad-value (str "Expected a list for " fname*) {:name fname*}))]
    (for [c conds
          :let [[n v] (var-cond* snips (if (= mode :self) alias "xv") c opts)]]
      (case mode
        :self (sv-join " AND " [n v])
        :exists (let [[sql & ps] (sv-join " AND " [n v])]
                  (into [(str "EXISTS (SELECT 1 FROM wf.variables xv WHERE " scope
                              " AND xv.status = 'created' AND " sql ")")]
                        ps))))))

;;; Filters

(defn- list-value
  [v ctx]
  (let [vs (coerce/->list v ctx)]
    (when (> (count vs) max-in)
      (err/fail! :too-many-values (str "More than " max-in " values for " (:name ctx)) ctx))
    vs))

(defn- apply-filter
  "{:sqls [sqlvec ...] :joins #{alias}} for one filter, or nil when it adds nothing."
  [snips e fname* {:keys [kind column op type joins] :as d :or {kind :cmp}} v opts]
  (let [ctx {:name fname*}]
    (case kind
      :ignore nil
      :never (when-not (and (sequential? v) (empty? v)) {:sqls [(never)]})
      :variables {:sqls (vec (variables-filter snips fname* d v opts))}
      :cmp
      (let [{:keys [expr type]} (get-in e [:columns column])
            j (some-> (get-in e [:columns column :join]) vector set)]
        {:joins j
         :sqls
         [(case op
            (:in :nin) (let [vs (list-value v ctx)]
                         (if (empty? vs)
                           (if (= :in op) (never) ["1 = 1"])
                           (sn/frag snips op {:col expr :vs (mapv #(coerce/->param type % ctx) vs)})))
            (:like :ilike :nlike :inlike) (sn/frag snips op {:col expr :v (coerce/->param :text v ctx)})
            ;; a stored instant has finer than millisecond precision, a client's value does not
            :eq-ms (let [^java.time.OffsetDateTime t (coerce/->param type v ctx)]
                     (sv-join " AND " [(sn/frag snips :gteq {:col expr :v t})
                                       (sn/frag snips :lt {:col expr :v (.plus t 1 java.time.temporal.ChronoUnit/MILLIS)})]))
            (sn/frag snips op {:col expr :v (coerce/->param type v ctx)}))]})
      :raw
      (let [sql (:sql d)
            js  (set joins)]
        (cond
          (str/includes? sql "?*")
          (let [vs (list-value v ctx)]
            {:joins js
             :sqls [(if (empty? vs)
                      (never)
                      (into [(str "(" (str/replace sql "?*" (str/join "," (repeat (count vs) "?"))) ")")]
                            (map #(coerce/->param type % ctx)) vs))]})

          (str/includes? sql "?")
          {:joins js
           :sqls [(into [(str "(" sql ")")] (repeat (:repeat d 1) (coerce/->param type v ctx)))]}

          ;; a flag: true applies, false is the same as absent (as in Camunda)
          (coerce/->param :bool v ctx) {:joins js :sqls [[(str "(" sql ")")]]})))))

(defn- unknown!
  [what e names allowed]
  (err/fail! (keyword (str "unknown-" what))
             (str "Unknown " what " " (str/join ", " (map pr-str names))
                  " for " (name (:name e)) "; allowed: " (str/join ", " (sort allowed)))
             {:entity (:name e) :unknown (vec names) :allowed (vec (sort allowed))}))

;;; Plan

(defn- style-filters
  [e style]
  (case style
    :compat (:filters e)
    :native (:native-filters e)))

(defn- join-closure
  "Joins to emit, in declared order, for the wanted aliases."
  [e wanted]
  (let [by-alias (into {} (map (juxt :alias identity)) (:joins e))
        all (loop [seen #{} todo (seq wanted)]
              (if-let [a (first todo)]
                (if (seen a) (recur seen (rest todo))
                    (recur (conj seen a) (concat (rest todo) (:needs (by-alias a)))))
                seen))]
    (filter (comp all :alias) (:joins e))))

(defn- col-join
  [e k]
  (get-in e [:columns k :join]))

(defn- open-predicate
  [e spec]
  (let [o (if (contains? spec :open) (:open spec) true)]
    (cond
      (nil? o) nil
      (= :any o) nil
      (not (boolean? o)) (err/fail! :bad-value (str "open must be true, false or :any: " (pr-str o)) {:name "open"})
      (:open-col e) [(if o (:open-col e) (str "NOT " (:open-col e)))]
      o nil
      :else (err/fail! :unsupported (str (name (:name e)) " has no open flag") {:entity (:name e)}))))

(defn- sort-order
  [x]
  (case (some-> x name str/lower-case)
    "asc" :asc
    "desc" :desc
    (err/fail! :bad-sort-order (str "sortOrder must be asc or desc: " (pr-str x)) {:value x})))

(def ^:private variable-types
  {"string" :text "integer" :num "long" :num "short" :num "double" :num "boolean" :num "date" :num})

(defn- variable-sort
  "A sort key on a variable: the entity's scope condition, the variable name, its column."
  [e by params]
  (let [name* (kget params :variable)
        type* (some-> (kget params :type) str/lower-case)]
    (when-not (and (string? name*) (not (str/blank? name*)) (variable-types type*))
      (err/fail! :bad-sort (str "Sorting by " by " needs parameters variable and type, a type of "
                                (str/join ", " (sort (keys variable-types))))
                 {:sort by :parameters params}))
    {:scope (get-in e [:variable-sorts by]) :name name* :type (variable-types type*)}))

(defn- sort-items
  [e spec]
  (let [items (cond
                (:sort spec) (mapv (fn [m] {:by (kget m :by) :order (kget m :order)
                                            :params (kget m :parameters)})
                                   (:sort spec))
                (or (:sort-by spec) (:sort-order spec))
                [{:by (:sort-by spec) :order (:sort-order spec)}]
                :else [])
        ignored? (fn [by] (contains? (set (:ignored-sorts e)) (str by)))
        known? (fn [by] (or (get (:sorts e) (str by)) (get (:variable-sorts e) (str by)) (ignored? by)))]
    (doseq [{:keys [by order]} items]
      (when (or (nil? by) (nil? order))
        (err/fail! :bad-sort "sortBy and sortOrder must be given together" {:sort items})))
    (let [unknown (remove (comp known? :by) items)]
      (when (seq unknown)
        (unknown! "sort" e (map :by unknown)
                  (concat (keys (:sorts e)) (keys (:variable-sorts e)) (:ignored-sorts e)))))
    (into []
          (comp (remove (comp ignored? :by))
                (map (fn [{:keys [by order params]}]
                       [(if (get (:variable-sorts e) (str by))
                          (variable-sort e (str by) params)
                          (get (:sorts e) (str by)))
                        (sort-order order)])))
          items)))

(defn- order-frag
  [snips e x dir]
  (if (map? x)
    (let [{:keys [scope name type]} x]
      [(str "(SELECT xv." (if (= :text type) "text_value" "num_value")
            " FROM wf.variables xv WHERE " scope " AND xv.name = ? AND xv.status = 'created') "
            (if (= dir :asc) "ASC" "DESC") " NULLS LAST")
       name])
    (if (and (:nulls-first e) (= dir :asc))
      [(str (get-in e [:columns x :expr]) " ASC NULLS FIRST")]
      (sn/frag snips (if (= dir :asc) :order-asc :order-desc)
               {:col (get-in e [:columns x :expr])}))))

(defn- non-neg
  [v what]
  (let [n (coerce/->param :int v {:name what})]
    (when (neg? n) (err/fail! :bad-value (str what " must not be negative") {:name what :value v}))
    n))

(defn- group-filters
  "Applied filters of one {name value} map: [{:sqls :joins}]."
  [{:keys [snippets]} e fdefs flt opts]
  (let [fs (into (sorted-map)
                 (comp (map (fn [[k v]] [(fname k) v])) (remove (comp nil? second)))
                 flt)]
    (when-let [bad (seq (remove fdefs (keys fs)))]
      (unknown! "filter" e bad (keys fdefs)))
    (vec (keep (fn [[n v]] (apply-filter snippets e n (get fdefs n) v opts)) fs))))

(defn- spec-opts
  [m]
  {:names-ic (:names-ignore-case m) :values-ic (:values-ignore-case m)})

(defn- or-predicate
  "One sqlvec true when any predicate of the group holds, or nil for a group without any."
  [applied]
  (when-let [sqls (seq (mapcat :sqls applied))]
    (let [[sql & ps] (sv-join " OR " sqls)]
      (into [(str "(" sql ")")] ps))))

(defn- plan
  [{:keys [registry snippets] :as engine} spec counting?]
  (let [e     (assoc (reg/entity registry (:entity spec)) :name (:entity spec))
        style (or (:style spec) :compat)
        fdefs (style-filters e style)
        _     (when (and (:or spec) (not= :compat style))
                (err/fail! :unsupported "Or groups need the compatible style" {:entity (:name e)}))
        applied (group-filters engine e fdefs (:filter spec) (spec-opts spec))
        groups  (mapv #(group-filters engine e fdefs (:filter %) (spec-opts %)) (:or spec))
        fsqls   (concat (mapcat :sqls applied) (keep or-predicate groups))
        fjoins  (into #{} (mapcat :joins) (concat applied (apply concat groups)))
        open    (open-predicate e spec)
        fixed   (map vector (:where e))
        order   (case style
                  :compat (sort-items e spec)
                  :native (do (when (or (:sort spec) (:sort-by spec))
                                (err/fail! :unsupported "Native lists have a fixed order" {:entity (:name e)}))
                              (:order e)))
        sort-j  (keep (fn [[ck]] (col-join e ck)) order)
        types   (mapv #(get-in e [:columns (first %) :type]) (:order e))
        after   (when (and (= style :native) (not counting?) (:after spec))
                  (let [dir (second (first (:order e)))
                        vals (cursor/decode types (:after spec))]
                    (sn/frag snippets (if (= dir :asc) :after-asc :after-desc)
                             {:cols (mapv #(get-in e [:columns (first %) :expr]) (:order e))
                              :vals vals})))
        allowed (when (contains? spec :authz)
                  (authz/predicate (:authz spec) (:entity spec)
                                   (if (contains? spec :open)
                                     (if (nil? (:open spec)) :any (:open spec))
                                     true)))
        where   (vec (concat fixed (when open [open]) fsqls (when allowed [allowed])
                             (when after [after])))]
    {:entity e :style style :where where :types types
     :filter-joins fjoins :sort-joins sort-j
     :select-joins (->> (:columns e) vals (remove :hidden) (keep :join))
     :order order}))

(defn- from-clause
  [e wanted]
  (str (:from e) (apply str (map #(str " " (:sql %)) (join-closure e wanted)))))

(defn- where-clause
  [where]
  (when (seq where)
    (let [[sql & ps] (sv-join " AND " where)]
      (into [(str " WHERE " sql)] ps))))

(defn count-sqlvec
  "[sql & params] counting the rows the filters match, ignoring sort and paging."
  [engine spec]
  (let [{:keys [entity where filter-joins]} (plan engine spec true)
        [w & ps] (or (where-clause where) [""])]
    (into [(str "SELECT COUNT(*) AS total FROM " (from-clause entity filter-joins) w)] ps)))

(defn select
  "{:sqlvec [sql & params] :entity e :style s :limit n :types [..]}. :limit is the
   page size for native lists; the sqlvec fetches one row more to detect a next page."
  [{:keys [snippets] :as engine} spec]
  (let [{:keys [entity style where order filter-joins sort-joins select-joins types]} (plan engine spec false)
        cols   (->> (:columns entity) (remove (comp :hidden val)) (sort-by (comp name key))
                    (map (fn [[k {:keys [expr]}]] (str expr " AS " (reg/column-name k)))))
        from   (from-clause entity (concat filter-joins sort-joins select-joins))
        [w & wps] (or (where-clause where) [""])
        ;; native orders end in a unique column; compat ones get the pk as tie-break
        order* (concat (map (fn [[ck dir]] (order-frag snippets entity ck dir)) order)
                       (when (= style :compat)
                         (map #(sn/frag snippets :order-asc {:col %})
                              (remove (set (map (comp :expr (:columns entity) first) order)) (:pk entity)))))
        [o & ops] (sv-join ", " order*)
        limit  (when (= style :native)
                 (let [n (if (some? (:limit spec)) (non-neg (:limit spec) "limit") default-limit)]
                   (when (or (zero? n) (> n max-limit))
                     (err/fail! :bad-value (str "limit must be 1 to " max-limit) {:name "limit" :value n}))
                   n))
        first-r (when (= style :compat) (some-> (:first-result spec) (non-neg "firstResult")))
        max-r   (when (= style :compat) (some-> (:max-results spec) (non-neg "maxResults")))
        page   (cond
                 limit (sn/frag snippets :page {:offset 0 :limit (inc limit)})
                 max-r (sn/frag snippets :page {:offset (or first-r 0) :limit max-r})
                 first-r (sn/frag snippets :offset-only {:offset first-r}))
        [p & pps] (or page [nil])]
    {:sqlvec (-> [(str "SELECT " (str/join ", " cols) " FROM " from w " ORDER BY " o
                       (when p (str " " p)))]
                 (into wps) (into ops) (into pps))
     :entity entity :style style :limit limit :types types}))

(defn select-sqlvec
  [engine spec]
  (:sqlvec (select engine spec)))
