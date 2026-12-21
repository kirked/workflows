;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.variables
  "Variable resources of process instances, executions and tasks, and /variable-instance
   (Camunda 7.24). Object values are never deserialized. Process instance resources also take
   execution ids, and then see the variables of the enclosing scopes, as do a task's /variables."
  (:require [clojure.string :as str]
            [ring.middleware.multipart-params :as multipart]
            [ring.middleware.multipart-params.byte-array :as byte-array-store]
            [wf.http.download :as download]
            [wf.http.dto :as dto]
            [wf.http.errors :as errors]
            [wf.http.eventvars :as vars]
            [wf.id :as id]
            [wf.service.instance :as instance]
            [wf.service.task :as task]))

;;; Binary values

(defn binary-value
  "The download of a typed value, or Camunda's 400 when it is not binary."
  [{:keys [instances]} t owner-id]
  (case (:type t)
    :bytes (download/response {} (:value t))
    :file (download/response t (:content (instance/file instances (id/text->uuid (str (:ref t))))))
    (dto/bad-request (str "Value of variable with id " owner-id " is not a binary value."))))

(defn binary
  [svc row owner-id]
  (binary-value svc (dto/typed row) owner-id))

;;; Variables of a process instance, execution or task

;; kind: :instance, :execution, :task (variables) or :task-local (localVariables)

(def ^:private task-kinds #{:task :task-local})

(defn- label
  [kind]
  (case kind :instance "process instance" :execution "execution" "task"))

(defn- scope-of
  "The scope of the task or execution `u`, or nil: {:run-id :scope-id :label :chain}."
  [{:keys [instances] :as svc} u kind]
  (when-let [x (if (task-kinds kind)
                 (when-let [t (task/lookup svc u)]
                   (let [line (task/lineage svc t)
                         top (peek line)]
                     (assoc (when (:run-id top) (instance/execution instances (:step-id top)))
                            :task-id u
                            :line (mapv :task-id line))))
                 (instance/execution instances u))]
    (assoc x
           :label (label kind)
           :chain (case kind
                    :instance (instance/scope-chain instances (:run-id x) (:scope-id x))
                    :execution [(:scope-id x)]
                    :task (concat (:line x)
                                  (when (:run-id x)
                                    (instance/scope-chain instances (:run-id x) (:scope-id x))))
                    :task-local [u]))))

(defn- resolve-scope
  "The scope addressed by {id}, or nil."
  [svc req kind]
  (scope-of svc (dto/path-uuid req :id) kind))

(defn- missing
  [req kind]
  (let [what (if (task-kinds kind) "task" "execution")]
    (str what " " (dto/path req :id) " doesn't exist: " what " is null")))

(defn- scope!
  [svc req kind error-type prefix]
  (or (resolve-scope svc req kind)
      (dto/fail 500 error-type (str prefix (missing req kind)) 0)))

(defn- rows
  "Visible variables, the nearest scope winning."
  [svc {:keys [chain]}]
  (let [found (dto/fetch svc {:entity :variable-instance :filter {"executionIdIn" (vec chain)}})
        depth (zipmap (map str chain) (range))]
    (->> found
         (sort-by #(depth (str (id/text->uuid (str (:executionId %))))))
         (reduce (fn [m r] (if (m (:name r)) m (assoc m (:name r) r))) {})
         vals)))

(defn- find-row
  [svc req scope]
  (let [n (dto/path req :name)]
    (or (first (filter #(= n (:name %)) (rows svc scope)))
        (dto/fail 404 "InvalidRequestException"
                  (str (:label scope) " variable with name " n " does not exist")))))

(defn- modify!
  "Writes to a scope. `decode` yields the typed values; failures are reported after `what`."
  [{:keys [instances] :as svc} req kind scope what {:keys [decode remove]}]
  (try
    (if (task-kinds kind)
      (task/execute! svc (:task-id scope)
                     (cond-> {:type :variables/set :variables (if decode (decode) {})
                              :local? (= :task-local kind)}
                       (seq remove) (assoc :remove (vec remove)))
                     (dto/actor req))
      (instance/modify-variables! instances scope {:set (when decode (decode))
                                                   :remove remove
                                                   :local? (= :execution kind)
                                                   :actor (dto/actor req)}))
    dto/no-content
    (catch clojure.lang.ExceptionInfo e
      (let [t (:type (ex-data e))]
        (cond
          (= :http/variable t) (dto/bad-request (str what ": " (ex-message e)))
          (some-> t namespace #{"engine" "command"}) (dto/fail 500 "RestException" (str what ": " (ex-message e)) 0)
          :else (throw e))))))

(defn task-variables
  "The variable DTO map of a task (a uuid); only its own with `local?`."
  [svc task-id local?]
  (when-let [scope (scope-of svc task-id (if local? :task-local :task))]
    (dto/variable-map (rows svc scope))))

(defn- list-handler
  [svc kind]
  (fn [req]
    (dto/ok (dto/variable-map (rows svc (scope! svc req kind "NullValueException" ""))))))

(defn- modifications-handler
  [svc kind]
  (fn [req]
    (let [what (str "Cannot modify variables for " (label kind))
          scope (scope! svc req kind "RestException"
                        (str what (when (task-kinds kind) (str " " (dto/path req :id))) ": "))
          {:keys [modifications deletions]} (dto/body req)]
      (if (or (seq modifications) (seq deletions))
        (modify! svc req kind scope what {:decode #(vars/decode modifications) :remove (seq deletions)})
        dto/no-content))))

(defn- get-handler
  [svc kind]
  (fn [req]
    (let [scope (scope! svc req kind "RestException"
                        (str "Cannot get " (label kind) " variable " (dto/path req :name) ": "))]
      (dto/ok (dto/variable (find-row svc req scope))))))

(defn- put-handler
  [svc kind]
  (fn [req]
    (let [n (dto/path req :name)
          what (str "Cannot put " (label kind) " variable " n)
          scope (scope! svc req kind "RestException" (str what ": "))]
      (modify! svc req kind scope what {:decode #(vars/decode {n (dto/body req)})}))))

(defn- delete-handler
  [svc kind]
  (fn [req]
    (let [n (dto/path req :name)
          what (str "Cannot delete " (label kind) " variable " n)
          scope (or (resolve-scope svc req kind)
                    (dto/fail 500 "RestException"
                              (str what ": " (if (task-kinds kind)
                                               (str "Cannot find task with id " (dto/path req :id)
                                                    ": task is null")
                                               (missing req kind)))
                              0))]
      (if (some #(= n (:name %)) (rows svc scope))
        (modify! svc req kind scope what {:remove [n]})
        dto/no-content))))

(defn- data-handler
  [svc kind]
  (fn [req]
    (let [scope (scope! svc req kind "RestException"
                        (str "Cannot get " (label kind) " variable " (dto/path req :name) ": "))]
      (binary svc (find-row svc req scope) (dto/path req :id)))))

;;; Binary upload

(defn- part
  [params k]
  (let [v (get params k)]
    (if (sequential? v) (last v) v)))

(defn- upload
  "Typed value of the multipart parts `data` and `valueType`."
  [params]
  (let [data (part params "data")
        type (part params "valueType")
        {:keys [filename content-type bytes]} (when (map? data) data)]
    (cond
      (not (contains? #{nil "Bytes" "File"} type))
      (dto/bad-request (str "Unsupported valueType '" type "' for a binary upload"))
      (str/blank? filename)
      (dto/bad-request "The multipart request needs a part 'data' with a filename")
      (= "File" type)
      {:type :file :filename filename :content bytes
       :mime (if content-type
               (str/trim (first (str/split content-type #";")))
               "application/octet-stream")}
      :else {:type :bytes :value bytes})))

(defn- upload-handler
  [svc kind]
  (fn [req]
    (when (empty? (:multipart-params req))
      (dto/fail 415 "NotSupportedException" "HTTP 415 Unsupported Media Type" 0))
    (let [n (dto/path req :name)
          what (str "Cannot put " (label kind) " variable " n)
          scope (scope! svc req kind "RestException" (str what ": "))
          value (upload (:multipart-params req))]
      (modify! svc req kind scope what {:decode (constantly {n value})}))))

(defn wrap-upload
  [limit]
  (fn [handler]
    (multipart/wrap-multipart-params
     handler
     {:store (byte-array-store/byte-array-store)
      :max-file-size limit
      :max-file-count 4
      :error-handler (fn [_] (errors/error-response 413 "InvalidRequestException"
                                                    "The upload is too large" 0))})))

(defn scope-routes
  "Subroutes below /{id}: `segment` is \"/variables\" or \"/localVariables\"."
  [svc kind segment]
  [[segment {:get {:handler (list-handler svc kind)} :post {:handler (modifications-handler svc kind)}}]
   [(str segment "/{name}") {:get {:handler (get-handler svc kind)}
                             :put {:handler (put-handler svc kind)}
                             :delete {:handler (delete-handler svc kind)}}]
   [(str segment "/{name}/data")
    {:get {:handler (data-handler svc kind)}
     :post {:middleware [(wrap-upload (get-in svc [:instances :command :max-binary-bytes]
                                              (* 10 1024 1024)))]
            :handler (upload-handler svc kind)}}]])

;;; /variable-instance

(def ^:private sorts #{"variableName" "variableType" "activityInstanceId" "tenantId"})

(defn- instance-row
  [{:keys [instances]} req]
  (let [r (or (instance/variable instances (dto/path-uuid req :id))
              (dto/fail 404 "InvalidRequestException"
                        (str "Variable instance with Id '" (dto/path req :id) "' does not exist.")))
        text #(some-> % id/uuid->text)]
    (assoc r :id (text (:variable-id r))
           :processInstanceId (text (:run-id r))
           :executionId (text (:scope-id r))
           :activityInstanceId (text (:step-id r))
           :definitionId (text (:definition-id r))
           :taskId (text (:task-id r)))))

(defn instance-routes
  [svc]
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
