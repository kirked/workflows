;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.notes
  "Comments and attachments of tasks and process instances (Camunda 7.24)."
  (:require [clojure.string :as str]
            [wf.authz.context :as authz]
            [wf.http.download :as download]
            [wf.http.dto :as dto]
            [wf.http.variables :as variables]
            [wf.id :as id]
            [wf.query.coerce :as coerce]
            [wf.service.instance :as instance]
            [wf.service.note :as note]
            [wf.service.task :as task]))

(def ^:private text #(some-> % id/uuid->text))

(defn- self
  [req id]
  [{:method "GET" :href (str (dto/base-url req "") (str/replace (:uri req) #"create$" id)) :rel "self"}])

(defn- task-text
  [r]
  (or (:client-id r) (text (:task-id r))))

(defn- comment-dto
  [r links]
  {:links links :id (text (:note-id r)) :userId (:author r)
   :time (coerce/format-date (:created-at r)) :taskId (when (:task-id r) (task-text r))
   :message (:text r) :removalTime (some-> (:removal-at r) coerce/format-date) :rootProcessInstanceId (text (:root-id r))
   :processInstanceId (text (:run-id r))})

(defn- attachment-dto
  [r links]
  {:links links :id (text (:note-id r)) :name (:name r) :description (:text r)
   :taskId (task-text r) :type (:type r) :url (:url r)
   :createTime (coerce/format-date (:created-at r))
   :removalTime (some-> (:removal-at r) coerce/format-date)
   :rootProcessInstanceId (text (:root-id r))})

;;; Tasks

(defn- no-task
  [req status]
  (dto/fail status "InvalidRequestException" (str "No task found for task id " (dto/path req :id))))

(defn- task!
  [svc req status]
  (or (task/find-any svc (dto/path-uuid req :id)) (no-task req status)))

(defn- open-task!
  "Changing and deleting comments needs a running task."
  [svc req]
  (let [t (task! svc req 404)]
    (when-not (:open t)
      (dto/fail 400 "InvalidRequestException"
                (str "No task exists with taskId: " (dto/path req :id) ": task is null")))
    t))

(defn- note-of
  "The note in the path, if it is one of this kind on this task."
  [svc req kind param]
  (let [r (note/note svc (dto/path-uuid req param))]
    (when (and r (= kind (:kind r)) (= (:task-id r) (dto/path-uuid req :id)))
      r)))

(defn- missing
  [req what param]
  (dto/fail 404 "InvalidRequestException"
            (str what " with id " (dto/path req param) " does not exist for task id '"
                 (dto/path req :id) "'.")))

(defn- comment-list
  [svc]
  (fn [req]
    (let [t (task! svc req 404)]
      (dto/ok (mapv #(comment-dto % []) (note/task-notes svc "comment" (:task-id t)))))))

(defn- message!
  [body]
  (let [m (:message body)]
    (when (nil? m)
      (dto/fail 400 "InvalidRequestException" "Not enough parameters submitted" 0))
    (str m)))

(defn- comment-create
  [svc]
  (fn [req]
    (let [body (dto/body req)
          t (task! svc req 400)
          nid (note/add-comment! svc (:task-id t)
                                 {:message (message! body)
                                  :process-instance-id (some-> (:processInstanceId body) str id/text->uuid)}
                                 (dto/actor req))]
      (dto/ok (comment-dto (note/note svc nid) (self req (id/uuid->text nid)))))))

(defn- change!
  "PUT of {id, message}; `found` yields the comment for an id, `scope` names it in the error.
   `ready` runs once the comment is found."
  [svc req found scope ready]
  (let [{cid :id :keys [message]} (dto/body req)]
    (when (nil? cid) (dto/bad-request "commentId is null"))
    (when (nil? message) (dto/bad-request "message is null"))
    (let [r (or (found (id/text->uuid (str cid)))
                (dto/bad-request (str "No comment exists with commentId: " cid " and " scope
                                      ": comment is null")))]
      (ready)
      (note/change-comment! svc r (str message) (dto/actor req))
      dto/no-content)))

(defn- comment-change
  [svc]
  (fn [req]
    (let [t (task! svc req 404)]
      (change! svc req
               (fn [nid]
                 (let [r (note/note svc nid)]
                   (when (and r (= "comment" (:kind r)) (= (:task-id t) (:task-id r))) r)))
               (str "taskId: " (dto/path req :id))
               #(open-task! svc req)))))

(defn- attachments-of
  [svc req]
  (task! svc req 404)
  (note/task-notes svc "attachment" (dto/path-uuid req :id)))

(defn- part
  [params k]
  (let [v (get params k)]
    (if (sequential? v) (last v) v)))

(defn- attachment-create
  [svc]
  (fn [req]
    (let [params (:multipart-params req)]
      (when-not (some-> (get-in req [:headers "content-type"]) (str/starts-with? "multipart/"))
        (dto/fail 415 "NotSupportedException" "HTTP 415 Unsupported Media Type"))
      (let [t (task! svc req 400)
            field (fn [k] (let [v (part params k)] (when (string? v) v)))
            content (part params "content")
            content (when (map? content) content)
            url (field "url")
            _ (when-not (or content url)
                (dto/bad-request "No content or url to remote content exists to create the task attachment."))
            nid (note/add-attachment!
                 svc (:task-id t)
                 {:name (field "attachment-name") :description (field "attachment-description")
                  :type (field "attachment-type") :url url :content (:bytes content)
                  :filename (:filename content) :mime (:content-type content)}
                 (dto/actor req))]
        (dto/ok (attachment-dto (note/note svc nid) (self req (id/uuid->text nid))))))))

(defn- acceptable?
  "Camunda produces octet-stream only; an Accept that excludes it is refused first."
  [req]
  (let [a (get-in req [:headers "accept"])]
    (or (str/blank? a)
        (boolean (re-find #"\*/\*|application/\*|application/octet-stream" a)))))

(defn- attachment-data
  [{:keys [instances] :as svc}]
  (fn [req]
    (when-not (acceptable? req)
      (dto/fail 406 "NotAcceptableException" "HTTP 406 Not Acceptable"))
    (let [r (note-of svc req "attachment" :attachmentId)
          f (some->> (:file-id r) (instance/file instances))]
      (when-not f
        (dto/fail 404 "InvalidRequestException"
                  (str "Attachment content for attachment with id '" (dto/path req :attachmentId)
                       "' does not exist for task id '" (dto/path req :id) "'.")))
      (download/response {:filename (or (:name r) (:name f))} (:content f)))))

(defn task-routes
  "Subroutes below /task/{id}."
  [{:keys [command] :as svc}]
  [["/comment" {:get {:handler (comment-list svc)}
                :put {:handler (comment-change svc)}
                :delete {:handler (fn [req]
                                    (let [t (open-task! svc req)]
                                      (note/remove! svc (note/task-notes svc "comment" (:task-id t))
                                                    (dto/actor req))
                                      dto/no-content))}}]
   ["/comment/create" {:post {:handler (comment-create svc)}}]
   ["/comment/{commentId}"
    {:get {:handler (fn [req]
                      (if-let [r (note-of svc req "comment" :commentId)]
                        (dto/ok (comment-dto r []))
                        (missing req "Task comment" :commentId)))}
     :delete {:handler (fn [req]
                         (open-task! svc req)
                         (when-let [r (note-of svc req "comment" :commentId)]
                           (note/remove! svc [r] (dto/actor req)))
                         dto/no-content)}}]
   ["/attachment" {:get {:handler (fn [req]
                                    (dto/ok (mapv #(attachment-dto % []) (attachments-of svc req))))}}]
   ["/attachment/create"
    {:post {:middleware [(variables/wrap-upload (get command :max-binary-bytes (* 10 1024 1024)))]
            :handler (attachment-create svc)}}]
   ["/attachment/{attachmentId}"
    {:get {:handler (fn [req]
                      (if-let [r (note-of svc req "attachment" :attachmentId)]
                        (dto/ok (attachment-dto r []))
                        (missing req "Task attachment" :attachmentId)))}
     :delete {:handler (fn [req]
                         (if-let [r (note-of svc req "attachment" :attachmentId)]
                           (do (note/remove! svc [r] (dto/actor req))
                               dto/no-content)
                           (dto/fail 404 "InvalidRequestException"
                                     (str "Deletion is not possible. No attachment exists for task id '"
                                          (dto/path req :id) "' and attachment id '"
                                          (dto/path req :attachmentId) "'."))))}}]
   ["/attachment/{attachmentId}/data" {:get {:handler (attachment-data svc)}}]])

;;; Process instances

(defn- readable-run!
  "The run in the path; Camunda hides what the caller may not read."
  [{:keys [ds]} req]
  (let [u (dto/path-uuid req :id)
        info (authz/run-info ds u)]
    (when-not (and info (authz/permitted? :run/read {:run-id (id/uuid->text u)
                                                     :definition-key (:definition-key info)}))
      (dto/fail 404 "InvalidRequestException" (str "No process instance found for id " (dto/path req :id))))
    u))

(defn- running!
  "Changing comments needs a running process instance."
  [{:keys [ds]} req u]
  (when-not (:open (authz/run-info ds u))
    (dto/bad-request (str "No processInstance exists with processInstanceId: " (dto/path req :id)
                          ": processInstance is null"))))

(defn instance-routes
  "Subroutes below /process-instance/{id}."
  [svc]
  (let [of-run (fn [u nid]
                 (let [r (note/note svc nid)]
                   (when (and r (= "comment" (:kind r)) (= u (:run-id r))) r)))]
    [["/comment" {:get {:handler (fn [req]
                                   (dto/ok (mapv #(comment-dto % [])
                                                 (note/run-comments svc (readable-run! svc req)))))}
                  :put {:handler (fn [req]
                                   (let [u (readable-run! svc req)]
                                     (change! svc req #(of-run u %)
                                              (str "processInstanceId: " (dto/path req :id))
                                              #(running! svc req u))))}
                  :delete {:handler (fn [req]
                                      (let [u (readable-run! svc req)]
                                        (running! svc req u)
                                        (note/remove! svc (note/run-comments svc u) (dto/actor req))
                                        dto/no-content))}}]
     ["/comment/{commentId}" {:delete {:handler (fn [req]
                                                  (let [u (readable-run! svc req)]
                                                    (running! svc req u)
                                                    (when-let [r (of-run u (dto/path-uuid req :commentId))]
                                                      (note/remove! svc [r] (dto/actor req)))
                                                    dto/no-content))}}]]))
