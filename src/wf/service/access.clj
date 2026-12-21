;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.access
  "Authorized management of users, groups, memberships and rules for both APIs, with Camunda's
   automatic rules. `svc` is a wf.service.identity service."
  (:require [wf.authz.context :as authz]
            [wf.service.identity :as identity]))

(defn- actor
  []
  (:user-id (:principal authz/*authz*)))

(defn- opts
  [who]
  {:actor (or who (actor))})

(defn- grant!
  [svc subject resource id permissions who]
  (identity/grant! svc [(assoc subject :resource-type (identity/resource-types resource)
                               :resource-id id :permissions permissions)]
                   (opts who)))

(defn create-user!
  [svc {:keys [user-id] :as user} who]
  (authz/check! :user/create {})
  (identity/create-user! svc user (opts who))
  (grant! svc {:user-id user-id} :user user-id #{:all} who))

(defn update-user!
  [svc user-id changes who]
  (authz/check! :user/update {:user-id user-id})
  (identity/update-user! svc user-id changes (opts who)))

(defn set-password!
  "`current` is the caller's own password, required of a caller with a local account."
  [svc user-id password current who]
  (authz/check! :user/update {:user-id user-id})
  (when (and who (identity/user-exists? svc who) (not (identity/verify-password svc who current)))
    (throw (ex-info "The given authenticated user password is not valid."
                    {:type :identity/bad-request})))
  (identity/set-password! svc user-id password (opts who)))

(defn delete-user!
  [svc user-id who]
  (authz/check! :user/delete {:user-id user-id})
  (identity/delete-user! svc user-id (opts who)))

(defn unlock-user!
  [svc user-id who]
  (authz/require-admin!)
  (identity/unlock-user! svc user-id (opts who)))

(defn create-group!
  [svc {:keys [group-id] :as group} who]
  (authz/check! :group/create {})
  (identity/create-group! svc group (opts who))
  (grant! svc {:group-id group-id} :group group-id #{:read} who))

(defn update-group!
  [svc group-id changes who]
  (authz/check! :group/update {:group-id group-id})
  (identity/update-group! svc group-id changes (opts who)))

(defn delete-group!
  [svc group-id who]
  (authz/check! :group/delete {:group-id group-id})
  (identity/delete-group! svc group-id (opts who)))

(defn add-membership!
  [svc user-id group-id who]
  (authz/check! :membership/create {:group-id group-id})
  (identity/add-membership! svc user-id group-id (opts who)))

(defn remove-membership!
  [svc user-id group-id who]
  (authz/check! :membership/delete {:group-id group-id})
  (identity/remove-membership! svc user-id group-id (opts who)))

(defn create-rule!
  [svc rule who]
  (authz/check! :authorization/create {})
  (identity/create-rule! svc rule (opts who)))

(defn update-rule!
  [svc rule-id rule who]
  (authz/check! :authorization/update {:authorization-id (str rule-id)})
  (identity/update-rule! svc rule-id rule (opts who)))

(defn delete-rule!
  [svc rule-id who]
  (authz/check! :authorization/delete {:authorization-id (str rule-id)})
  (identity/delete-rule! svc rule-id (opts who)))
