;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.service.note
  "Comments and attachments on tasks, as events on the stream of the task (or of its run). Camunda
   asks no permission to read or add them; callers check the rest. `svc` needs :ds and :command.
   Failures are ex-info with :type :note/*."
  (:require [wf.id :as id]
            [wf.service.files :as files]
            [wf.service.standalone :as standalone]
            [wf.service.task :as task]
            [wf.store.events :as events]))

(def ^:private select
  (str "SELECT n.note_id, n.kind, n.run_id, n.root_id, n.task_id, n.author, n.name, n.type, n.text,"
       " n.url, n.file_id, n.created_at, t.client_id,"
       " (SELECT r.removal_at FROM wf.runs r WHERE r.run_id = n.root_id) AS removal_at"
       " FROM wf.notes n LEFT JOIN wf.tasks t ON t.task_id = n.task_id"))

(defn- rows
  [{:keys [ds]} where params order]
  (standalone/query ds (into [(str select " WHERE " where " ORDER BY " order)] params)))

(defn task-notes
  "kind: \"comment\" (newest first) or \"attachment\" (oldest first)."
  [svc kind task-id]
  (rows svc "n.task_id = ? AND n.kind = ?" [task-id kind]
        (if (= "comment" kind) "n.created_at DESC, n.note_id DESC" "n.created_at, n.note_id")))

(defn run-comments
  "Comments that named the process instance."
  [svc run-id]
  (rows svc "n.run_id = ? AND n.kind = 'comment'" [run-id] "n.created_at DESC, n.note_id DESC"))

(defn note
  [svc note-id]
  (first (rows svc "n.note_id = ?" [note-id] "n.note_id")))

;;; Writing

(defn- on-task!
  "Runs (f tx ctx stream) holding the lock of the task's stream."
  [{:keys [command]} task-id actor f]
  (let [store (:store command)]
    (standalone/transact
     command actor
     (fn [tx ctx]
       (let [t (or (standalone/task-row tx task-id) (throw (task/not-found (id/uuid->text task-id))))]
         (if (:run-id t)
           (events/lock-root! store tx (:root-id t))
           (standalone/lock! tx task-id))
         (f tx ctx (standalone/stream-of command tx t)))))))

(defn- append!
  [{:keys [command]} tx ctx stream type data]
  (standalone/emit! command tx ctx stream [[type data]]))

(defn add-comment!
  "Returns the new note's id."
  [{:keys [command] :as svc} task-id {:keys [message process-instance-id]} actor]
  (let [nid ((:ids command))]
    (on-task! svc task-id actor
              (fn [tx ctx stream]
                (append! svc tx ctx stream :note/added
                         (cond-> {:note-id nid :kind :comment :task-id task-id :text message}
                           process-instance-id (assoc :process-instance-id process-instance-id)))))
    nid))

(defn add-attachment!
  "fields: :name :description :type, and :content (bytes, with :filename :mime) or :url. Returns
   the new note's id."
  [{:keys [command] :as svc} task-id {:keys [description content mime url] :as fields} actor]
  (let [nid ((:ids command))
        n (or (:name fields) (:filename fields))
        ;; content goes the way of a file variable, so the same limit applies
        [extracted stored] (files/extract command
                                          {:variables (if content
                                                        {(str (or n nid))
                                                         {:type :file :filename (:filename fields)
                                                          :mime mime :content content}}
                                                        {})})
        {:keys [ref size sha256]} (first (vals (:variables extracted)))]
    (on-task! svc task-id actor
              (fn [tx ctx stream]
                (append! svc tx ctx stream :note/added
                         (cond-> {:note-id nid :kind :attachment :task-id task-id
                                  :name (:name fields) :type (:type fields) :text description}
                           ref (assoc :file-id ref :size size :sha256 sha256)
                           (and url (not ref)) (assoc :url url)))
                (files/store! command tx {:period (:period stream)
                                          :owner-id (or (:run-id stream) task-id)}
                              stored [ref] (:now ctx))))
    nid))

(defn change-comment!
  [svc {:keys [task-id note-id]} message actor]
  (on-task! svc task-id actor
            (fn [tx ctx stream]
              (append! svc tx ctx stream :note/changed {:note-id note-id :text message}))))

(defn remove!
  "Deletes notes of one task; file content is insert-only and stays."
  [svc notes actor]
  (doseq [[task-id ns] (group-by :task-id notes)]
    (on-task! svc task-id actor
              (fn [tx ctx stream]
                (doseq [{:keys [note-id]} ns]
                  (append! svc tx ctx stream :note/removed {:note-id note-id}))))))
