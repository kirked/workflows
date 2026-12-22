;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.preview
  "Bulk operations act on what was shown (U8.1): the preview collects ids, and its form posts
   exactly those, never the filter.

   (collect api path query id-key)        {:ids :more?} of a core list, at most limit ids
   (form ctx opts)                        the count, the ids and the confirmation
   (submitted req)                        {:ids [uuid]} of the post, or {:problem text}

   The posting route's path must end in /bulk, which admits the larger body."
  (:require [clojure.string :as str]
            [wf.ui.api :as api]
            [wf.ui.render.layout :as layout]
            [wf.ui.views.components :as c]))

(def limit 10000)

(def typed-above
  "Larger counts must be typed to confirm."
  10)

(defn collect
  "The distinct id-key values of the rows matching query; :keep filters rows first."
  [api path query id-key & {f :keep
                            :or {f any?}}]
  (loop [ids []
         seen #{}
         after nil]
    (let [{:keys [items] more :next} (api/fetch! api path (assoc query "limit" 1000 "after" after))
          found (into [] (comp (filter f) (keep id-key) (distinct) (remove seen)) items)
          ids (into ids found)]
      (cond
        (< limit (count ids)) {:ids (subvec ids 0 limit) :more? true}
        more (recur ids (into seen found) more)
        :else {:ids ids :more? false}))))

(defn form
  "opts: {:action path :ids :more? :noun [singular plural] :verb text :hidden {name value}
   :fields hiccup}."
  [ctx {:keys [action ids more? noun verb hidden fields]}]
  (let [n (count ids)
        [one many] noun
        things (str n " " (if (= 1 n) one many))]
    (if (zero? n)
      [:p.empty.muted "Nothing matches, so there is nothing to do."]
      [:form.preview {:method "post" :action (c/href ctx action)}
       (layout/csrf-input ctx)
       [:input {:type "hidden" :name "ids" :value (str/join " " ids)}]
       (for [[k v] hidden]
         [:input {:type "hidden" :name k :value v}])
       [:p [:strong things] " will be affected. Those that appear later are not."]
       (when more?
         [:p.problem "More than " limit " match; this acts on the first " limit "."])
       fields
       (when (< typed-above n)
         [:label "Type " n " to confirm "
          [:input {:name "confirm" :inputmode "numeric" :autocomplete "off" :required true
                   :pattern (str n)}]])
       [:button {:type "submit"} verb " " things]])))

(defn submitted
  [{:keys [form]}]
  (let [given (into [] (comp (remove str/blank?) (distinct)) (str/split (str (get form "ids")) #" "))
        ids (into [] (keep parse-uuid) given)
        n (count ids)]
    (cond
      (or (zero? n) (not= n (count given))) {:problem "There is nothing valid to act on."}
      (< limit n) {:problem (str "At most " limit " at once.")}
      (and (< typed-above n) (not= (str n) (str/trim (str (get form "confirm")))))
      {:problem (str "Type " n " to confirm.")}
      :else {:ids ids})))
