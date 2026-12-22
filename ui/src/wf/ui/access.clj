;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.access
  "What to show (U4.4). The core decides every request; these only hide what it would refuse,
   using the rules of GET /api/me. ctx is the request's context, whose :me is a delay of that
   response. When the rules cannot be had, everything is shown."
  (:require [wf.authz :as authz]))

(defn- rule
  [{:keys [permissions] :as r}]
  (cond-> (update r :type keyword)
    permissions (assoc :permissions (into #{} (map keyword) permissions))))

(defn me
  "{:user-id :groups :authorization? :rules}, or nil. Rules are as wf.authz takes them; the
   response has their keywords as strings."
  [{response :me}]
  (when response
    (let [{:keys [status body]} @response]
      (when (= 200 status)
        (update body :rules #(mapv rule %))))))

(defn permitted?
  "May the caller run a command of wf.authz.mapping/commands on those ids?"
  [ctx command ids]
  (let [{:keys [authorization? rules] :as who} (me ctx)]
    (or (not authorization?)
        (authz/permitted? rules (select-keys who [:user-id :groups]) command ids))))

(defn authorized?
  "May the caller use permission on that resource?"
  [ctx resource resource-id permission]
  (let [{:keys [authorization? rules] :as who} (me ctx)]
    (or (not authorization?)
        (authz/authorized? rules (select-keys who [:user-id :groups]) resource resource-id permission))))

(defn admin?
  "For what the core allows administrators only."
  [ctx]
  (let [{:keys [authorization? groups]} (me ctx)]
    (or (not authorization?) (boolean (some #{"wf-admin"} groups)))))

(defn any-grant?
  "Whether any rule gives the caller one of the [resource permission] pairs on any id; for
   links to lists, which the core filters."
  [ctx needs]
  (let [{:keys [authorization? rules]} (me ctx)]
    (or (not authorization?)
        (boolean
         (some (fn [[resource permission]]
                 (let [rtype (authz/resource-type resource)]
                   (some #(and (not= :revoke (:type %))
                               (= rtype (:resource-type %))
                               (some (set (:permissions %)) [permission :all]))
                         rules)))
               needs)))))
