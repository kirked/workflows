(ns wf.bpmn.multi-instance
  "Splits each multi-instance activity X into Camunda's two activities: the body
  \"X#multiInstanceBody\", which takes over the flows, boundary events and the loop's async
  settings, and the inner X inside it. A token at the body is the scope of one token per instance.")

(def ^:private suffix "#multiInstanceBody")

(defn- split [{:keys [elements flows] :as model} {:keys [id multi-instance] :as e}]
  (let [body-id (str id suffix)
        body (merge (select-keys e [:scope :loc :default :in :out :retry-cycle])
                    (select-keys multi-instance [:exclusive? :async-before? :async-after?])
                    {:id body-id :type :multi-instance-body :inner id :multi-instance multi-instance})
        inner (cond-> (-> e
                          (dissoc :multi-instance :default :retry-cycle)
                          (assoc :scope body-id :in [] :out [] :mi-body body-id))
                (:retry-cycle multi-instance) (assoc :retry-cycle (:retry-cycle multi-instance)))
        move (fn [m k] (cond-> m (= id (k m)) (assoc k body-id)))]
    (assoc model
           ;; compensation is per instance, so its boundary stays on the inner activity
           :elements (-> (update-vals elements #(if (= :compensation (get-in % [:event :kind]))
                                                  %
                                                  (move % :attached-to)))
                         (assoc body-id body id inner))
           :flows (reduce (fn [fs f]
                            (update fs f #(-> % (move :from) (move :to))))
                          flows
                          (concat (:in e) (:out e))))))

(defn expand
  "Idempotent."
  [model]
  (reduce split model
          (sort-by :loc (filter #(and (:multi-instance %) (not= :multi-instance-body (:type %)))
                                (vals (:elements model))))))
