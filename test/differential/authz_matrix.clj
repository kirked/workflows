;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.authz-matrix
  "Rule combinations shared by the Camunda run (differential.authz) and wf.authz-test.
   One resource (deployment) and permission (read); :other is delete.")

(def resource-type 9)

(def ^:private own-slots
  (for [level [:user :group] effect [:grant :revoke] id [:specific :star]]
    [level effect id]))

(defn- product
  [n choices]
  (if (zero? n)
    [[]]
    (for [c choices more (product (dec n) choices)] (cons c more))))

(defn- own-combos
  "Every way of filling `slots`; absent ones are dropped."
  [slots choices]
  (for [states (product (count slots) choices)]
    (vec (for [[slot state] (map vector slots states) :when state]
           (conj slot state)))))

(def matrices
  "Each combo is a vector of [level effect id listed-permission]. :pairs has two
   groups that disagree."
  {:full (delay (vec (own-combos own-slots [nil :read :other])))
   :pairs (delay (vec (own-combos (vec (for [level [:group :group2] effect [:grant :revoke]
                                             id [:specific :star]]
                                         [level effect id]))
                                  [nil :read])))})

(def global-states
  "[[specific star] ...] listed permission of the global rules, nil when absent."
  (vec (for [a [nil :read :other] b [nil :read :other]] [a b])))

(def variants
  {:full global-states
   :pairs [[nil nil] [:read nil] [nil :read] [:other :read]]})

(defn- permission
  [p]
  (if (= :read p) :read :delete))

(defn rules
  "wf.authz rules for one combo and global state; `specific` is the resource id."
  [combo [g-specific g-star] specific user group group2]
  (let [rule (fn [type extra id p]
               (merge {:type type :resource-type resource-type :resource-id id
                       :permissions #{(permission p)}}
                      extra))]
    (vec (concat
          (for [[level effect id p] combo]
            (rule effect
                  (case level :user {:user-id user} :group {:group-id group} :group2 {:group-id group2})
                  (if (= :specific id) specific "*")
                  p))
          (when g-specific [(rule :global {:user-id "*"} specific g-specific)])
          (when g-star [(rule :global {:user-id "*"} "*" g-star)])))))
