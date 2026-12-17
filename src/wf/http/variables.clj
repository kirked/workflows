(ns wf.http.variables
  "Variable resources of process instances and executions, and /variable-instance (Camunda 7.24).
  Object values are never deserialized. Binary upload (POST .../data) is not provided."
  (:require [wf.http.dto :as dto]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.service.instance :as instance])
  (:import (java.io ByteArrayInputStream)))

;;; Binary values

(defn- attachment [media-type filename content]
  {:status 200
   :headers (cond-> {"Content-Type" (or media-type "application/octet-stream")}
              filename (assoc "Content-Disposition" (str "attachment; filename=\"" filename "\"")))
   :body (ByteArrayInputStream. ^bytes content)})

(defn- binary [{:keys [instances]} row owner-id]
  (let [t (dto/typed row)]
    (case (:type t)
      :bytes (attachment nil nil (:value t))
      :file (attachment (:mime t) (:filename t)
                        (:content (instance/file instances (id/text->uuid (str (:ref t))))))
      (dto/bad-request (str "Value of variable with id " owner-id " is not a binary value.")))))

;;; Variables of a process instance or execution

;; scope: {:run-id :scope-id :label "process instance" | "execution"}

(defn- resolve-scope
  "The scope addressed by {id}, or nil. Process instance resources accept only run ids."
  [{:keys [instances]} req kind]
  (when-let [x (instance/execution instances (dto/path-uuid req :id))]
    (case kind
      :instance (when-not (:step? x) (assoc x :label "process instance"))
      :execution (assoc x :label "execution"))))

(defn- missing [req]
  (str "execution " (dto/path req :id) " doesn't exist: execution is null"))

(defn- scope! [svc req kind error-type prefix]
  (or (resolve-scope svc req kind)
      (dto/fail 500 error-type (str prefix (missing req)) 0)))

(defn- rows [svc {:keys [scope-id]}]
  (dto/fetch svc {:entity :variable-instance :filter {"executionIdIn" [scope-id]}}))

(defn- find-row [svc req scope]
  (let [n (dto/path req :name)]
    (or (first (filter #(= n (:name %)) (rows svc scope)))
        (dto/fail 404 "InvalidRequestException"
                  (str (:label scope) " variable with name " n " does not exist")))))

(defn- label [kind] (if (= :instance kind) "process instance" "execution"))

(defn- modify!
  "Writes to a scope. `decode` yields the typed values; failures are reported after `what`."
  [{:keys [instances]} req kind scope what {:keys [decode remove]}]
  (try
    (instance/modify-variables! instances scope {:set (when decode (decode))
                                                 :remove remove
                                                 :local? (= :execution kind)
                                                 :actor (dto/actor req)})
    dto/no-content
    (catch clojure.lang.ExceptionInfo e
      (let [t (:type (ex-data e))]
        (cond
          (= :http/variable t) (dto/bad-request (str what ": " (ex-message e)))
          (some-> t namespace #{"engine" "command"}) (dto/fail 500 "RestException" (str what ": " (ex-message e)) 0)
          :else (throw e))))))

(defn- list-handler [svc kind]
  (fn [req]
    (dto/ok (dto/variable-map (rows svc (scope! svc req kind "NullValueException" ""))))))

(defn- modifications-handler [svc kind]
  (fn [req]
    (let [what (str "Cannot modify variables for " (label kind))
          scope (scope! svc req kind "RestException" (str what ": "))
          {:keys [modifications deletions]} (dto/body req)]
      (if (or (seq modifications) (seq deletions))
        (modify! svc req kind scope what {:decode #(vars/decode modifications) :remove (seq deletions)})
        dto/no-content))))

(defn- get-handler [svc kind]
  (fn [req]
    (let [scope (scope! svc req kind "RestException"
                        (str "Cannot get " (label kind) " variable " (dto/path req :name) ": "))]
      (dto/ok (dto/variable (find-row svc req scope))))))

(defn- put-handler [svc kind]
  (fn [req]
    (let [n (dto/path req :name)
          what (str "Cannot put " (label kind) " variable " n)
          scope (scope! svc req kind "RestException" (str what ": "))]
      (modify! svc req kind scope what {:decode #(vars/decode {n (dto/body req)})}))))

(defn- delete-handler [svc kind]
  (fn [req]
    (let [n (dto/path req :name)
          what (str "Cannot delete " (label kind) " variable " n)
          scope (scope! svc req kind "RestException" (str what ": "))]
      (if (some #(= n (:name %)) (rows svc scope))
        (modify! svc req kind scope what {:remove [n]})
        dto/no-content))))

(defn- data-handler [svc kind]
  (fn [req]
    (let [scope (scope! svc req kind "RestException"
                        (str "Cannot get " (label kind) " variable " (dto/path req :name) ": "))]
      (binary svc (find-row svc req scope) (dto/path req :id)))))

(defn scope-routes
  "Subroutes below /{id}: `segment` is \"/variables\" or \"/localVariables\"."
  [svc kind segment]
  [[segment {:get {:handler (list-handler svc kind)} :post {:handler (modifications-handler svc kind)}}]
   [(str segment "/{name}") {:get {:handler (get-handler svc kind)}
                             :put {:handler (put-handler svc kind)}
                             :delete {:handler (delete-handler svc kind)}}]
   [(str segment "/{name}/data") {:get {:handler (data-handler svc kind)}}]])

;;; /variable-instance

(def ^:private sorts #{"variableName" "variableType" "activityInstanceId" "tenantId"})

(defn- instance-row [{:keys [instances]} req]
  (let [r (or (instance/variable instances (dto/path-uuid req :id))
              (dto/fail 404 "InvalidRequestException"
                        (str "Variable instance with Id '" (dto/path req :id) "' does not exist.")))
        text #(some-> % id/uuid->text)]
    (assoc r :id (text (:variable-id r))
           :processInstanceId (text (:run-id r))
           :executionId (text (:scope-id r))
           :definitionId (text (:definition-id r))
           :taskId (text (:task-id r)))))

(defn instance-routes [svc]
  (let [list-handler (fn [req] (dto/ok (dto/variable-instances
                                        svc (dto/list-rows svc :variable-instance sorts req))))
        count-handler (fn [req] (dto/ok (dto/count-rows svc :variable-instance sorts req)))]
    ["/variable-instance"
     ["" {:get {:handler list-handler} :post {:handler list-handler}}]
     ["/count" {:get {:handler count-handler} :post {:handler count-handler}}]
     ["/{id}" {:get {:handler (fn [req]
                                (dto/ok (first (dto/variable-instances svc [(instance-row svc req)]))))}}]
     ["/{id}/data" {:get {:handler (fn [req]
                                     (binary svc (instance-row svc req) (dto/path req :id)))}}]]))
