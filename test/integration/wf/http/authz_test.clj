;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.authz-test
  "Phase 4 exit: every route has an authorization entry, and each starting role may do exactly
   what D9.2 lists, however the caller authenticates."
  (:require [charred.api :as json]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [reitit.core :as r]
            [unit.wf.auth.support :as auth-support]
            [wf.auth.core :as auth]
            [wf.http.authz :as authz]
            [wf.http.commands :as commands]
            [wf.http.routes :as routes]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)))

(def ^:private roles {\A "wf-admin" \O "wf-operator" \D "wf-deployer"
                      \W "wf-worker" \U "wf-user" \V "wf-viewer"})

(def ^:private decisions
  (str "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"authz-g\""
       " name=\"g\" namespace=\"t\"><decision id=\"authz-d\" name=\"d\">"
       "<variable name=\"d\"/><literalExpression><text>1</text></literalExpression></decision>"
       "<decision id=\"authz-e\" name=\"e\"><variable name=\"e\"/><literalExpression><text>2</text></literalExpression>"
       "</decision></definitions>"))

(def ^:private group-map (zipmap (vals roles) (vals roles)))

(def ^:private models
  (into {} (for [n ["inst" "ev-msg" "ev-sig" "ev-cond" "ev-start"]]
             [n (slurp (str "test/differential/models/" n ".bpmn"))])))

;;; Environment

(defn- accounts
  [idn]
  (into {} (for [[k f] {:verify-password identity/verify-password :user-groups identity/user-groups
                        :user-exists? identity/user-exists? :user-revision identity/user-revision}]
             [k (partial f idn)])))

(defn- with-env
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)
        key-pair (auth-support/key-pair "k1")
        {:keys [url] stop-issuer :stop} (auth-support/issuer key-pair)]
    (try
      (with-open [admin-ds (datasource/open cfg)]
        (migrate/migrate! kind admin-ds)
        (with-open [ds (if (= :postgres kind)
                         (doto (com.zaxxer.hikari.HikariDataSource.)
                           (.setJdbcUrl (:db/url cfg)) (.setUsername (:db/user cfg))
                           (.setPassword (:db/password cfg)) (.setMaximumPoolSize 8)
                           (.setConnectionInitSql "SET ROLE wf_service"))
                         (datasource/open (assoc cfg :db/pool {:max-size 8})))]
          (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)})
                idn (identity/service {:ds ds :kind kind})
                deps {:compat? true :deploy (deploy/service {:ds ds :kind kind :command command}) :identity idn}
                app (fn [config]
                      (routes/handler (assoc deps :auth (auth/authenticator config (accounts idn)))))
                direct (app {:auth/mode :direct
                             :auth/basic {:enabled? true}
                             :auth/oidc {:issuer url :audience "wf" :user-claim ["sub"]
                                         :groups-claim ["groups"] :group-map group-map}})
                upstream (app {:auth/mode :upstream
                               :auth/upstream {:user-header "X-User" :groups-header "X-Groups"
                                               :shared-secret-header "X-Proof"
                                               :shared-secret "s3cret" :group-map group-map}})]
            (identity/seed! idn)
            (doseq [[c group] (assoc roles \R "wf-admin")]
              (identity/create-user! idn {:user-id (str "basic-" c) :password "pw"})
              (identity/add-membership! idn (str "basic-" c) group))
            (f {:identity idn :deps deps :direct direct :upstream upstream :key key-pair :issuer url
                :counter (atom 0)}))))
      (finally (stop-issuer) (stop)))))

(defn- credentials
  "[handler headers] of the role's caller under the authentication method."
  [{:keys [direct upstream key issuer]} method role]
  (case method
    :basic [direct {"authorization" (auth-support/basic (str "basic-" role) "pw")}]
    :oidc [direct {"authorization"
                   (str "Bearer "
                        (auth-support/sign key {"iss" issuer "aud" "wf" "sub" (str "oidc-" role)
                                                "exp" (+ 600 (quot (System/currentTimeMillis) 1000))
                                                "groups" [(roles role)]}))}]
    :upstream [upstream {"x-proof" "s3cret" "x-user" (str "up-" role) "x-groups" (roles role)}]))

(defn- send!
  [handler headers {:keys [method uri query body content-type]}]
  (let [text (cond (string? body) body body (json/write-json-str body))
        resp (handler {:request-method method :uri uri :query-string query :scheme :http
                       :server-name "localhost" :server-port 80 :remote-addr "10.0.0.1"
                       :headers (cond-> headers
                                  text (assoc "content-type" (or content-type "application/json")))
                       :body (when text (ByteArrayInputStream. (.getBytes ^String text "UTF-8")))})
        b (:body resp)
        b (if (instance? java.io.InputStream b) (slurp b) b)]
    {:status (:status resp)
     :body (if (and (string? b) (re-find #"^\s*[\[{]" b)) (json/read-json b) b)}))

;;; Fixtures, made by a local administrator who is none of the callers

(defn- admin!
  [env request]
  (let [[h headers] (credentials env :basic \R)
        {:keys [status body] :as resp} (send! h headers request)]
    (assert (< status 300) (pr-str request resp))
    body))

(defn- GET
  [env uri & [query]]
  (admin! env {:method :get :uri uri :query query}))
(defn- POST
  [env uri body]
  (admin! env {:method :post :uri uri :body body}))
(defn- fresh
  [{:keys [counter]} prefix]
  (str prefix (swap! counter inc)))

(defn- multipart
  [uri files]
  (let [b "xxBOUNDARYxx"]
    {:method :post :uri uri :content-type (str "multipart/form-data; boundary=" b)
     :body (str (str/join (for [[n content] files]
                            (str "--" b "\r\nContent-Disposition: form-data; name=\"" n
                                 "\"; filename=\"" n "\"\r\nContent-Type: application/octet-stream\r\n\r\n"
                                 content "\r\n")))
                "--" b "--\r\n")}))

(defn- deploy!
  [env files]
  (admin! env (multipart "/engine-rest/deployment/create" files)))

(defn- definition!
  "A deployment of its own: {:deployment :definition :key}."
  [env]
  (let [k (fresh env "own")
        d (deploy! env [[(str k ".bpmn") (str/replace (models "inst") "diffInst" k)]])]
    {:deployment (get d "id") :definition (key (first (get d "deployedProcessDefinitions"))) :key k}))

(defn- instance!
  [env & [k]]
  (get (POST env (str "/engine-rest/process-definition/key/" (or k "diffInst") "/start")
         {:variables {:v {:value 1} :b {:value "aGk=" :type "Bytes"}}})
       "id"))

(defn- waiting!
  [env message]
  (get-in (POST env "/engine-rest/message" {:messageName message :resultEnabled true})
          [0 "processInstance" "id"]))

(defn- user!
  [env]
  (let [u (fresh env "u")]
    (POST env "/engine-rest/user/create" {:profile {:id u} :credentials {:password "pw"}})
    u))

(defn- group!
  [env]
  (let [g (fresh env "g")]
    (POST env "/engine-rest/group/create" {:id g :name g})
    g))

(defn- member!
  [env]
  (let [u (user! env) g (group! env)]
    (admin! env {:method :put :uri (str "/engine-rest/group/" g "/members/" u)})
    [u g]))

(defn- rule-body
  [env]
  {:type 1 :userId (fresh env "n") :resourceType 1 :resourceId "z" :permissions ["READ"]})

(defn- rule!
  [env]
  (get (POST env "/engine-rest/authorization/create" (rule-body env)) "id"))

(defn- shared!
  [env]
  (let [d (deploy! env (concat [["authz.dmn" decisions]]
                               (for [[n xml] models] [(str n ".bpmn") xml])))
        pd (get-in (GET env "/engine-rest/process-definition" "key=diffInst") [0 "id"])
        pi (instance! env)
        var-id (->> (GET env "/engine-rest/variable-instance" (str "processInstanceIdIn=" pi))
                    (some #(when (= "b" (get % "name")) (get % "id"))))
        [u g] (member! env)
        dep (get d "id")]
    {:dep dep :pd pd :pi pi :var var-id :user u :group g :rule (rule! env)
     :decision (get-in (GET env "/engine-rest/decision-definition" "key=authz-d") [0 "id"])
     :requirements (get-in (GET env "/engine-rest/decision-requirements-definition" "key=authz-g")
                           [0 "id"])
     :resource (get-in (GET env (str "/engine-rest/deployment/" dep "/resources")) [0 "id"])}))

(defn- external!
  "A fresh external task, locked by \"m\" when `lock?`; its id."
  [env lock?]
  (let [k (fresh env "ext")
        _ (deploy! env [[(str k ".bpmn")
                         (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                              " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
                              "<process id=\"" k "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
                              "<startEvent id=\"s\"/><serviceTask id=\"w\" camunda:type=\"external\""
                              " camunda:topic=\"" k "\"/><sequenceFlow id=\"f\" sourceRef=\"s\""
                              " targetRef=\"w\"/></process></definitions>")]])
        pi (instance! env k)
        id (get-in (GET env "/engine-rest/external-task" (str "processInstanceId=" pi)) [0 "id"])]
    (when lock?
      (admin! env {:method :post :uri (str "/engine-rest/external-task/" id "/lock")
                   :body {:workerId "m" :lockDuration 100000}}))
    {:id id :topic k}))

;; an async continuation with its job definition, out of retries when `failed?`
(defn- job!
  [env failed?]
  (let [k (fresh env "job")
        _ (deploy! env [[(str k ".bpmn")
                         (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                              " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
                              "<process id=\"" k "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
                              "<startEvent id=\"s\"/><userTask id=\"w\" camunda:asyncBefore=\"true\"/>"
                              "<sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/></process></definitions>")]])
        pi (instance! env k)
        {:strs [id jobDefinitionId]} (first (GET env "/engine-rest/job" (str "processInstanceId=" pi)))]
    (when failed?
      (admin! env {:method :put :uri (str "/engine-rest/job/" id "/retries") :body {:retries 0}}))
    {:id id :definition jobDefinitionId :key k :pi pi}))

;; only incidents that are not a job's may be resolved
(defn- incident!
  [env]
  (let [k (fresh env "inc")
        _ (deploy! env [[(str k ".bpmn")
                         (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                              " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" targetNamespace=\"t\">"
                              "<process id=\"" k "\" isExecutable=\"true\">"
                              "<startEvent id=\"s\"/><exclusiveGateway id=\"g\"/><userTask id=\"w\"/>"
                              "<sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"g\"/>"
                              "<sequenceFlow id=\"h\" sourceRef=\"g\" targetRef=\"w\">"
                              "<conditionExpression xsi:type=\"tFormalExpression\">${nope > 1}</conditionExpression>"
                              "</sequenceFlow></process></definitions>")]])
        pi (instance! env k)]
    (get (first (GET env "/engine-rest/incident" (str "processInstanceId=" pi))) "id")))

(declare task!)

;; a task with a comment (also on its process instance) and an attachment
(defn- notes!
  [env]
  (let [task (task! env)
        pi (get (GET env (str "/engine-rest/task/" task)) "processInstanceId")
        comment (get (POST env (str "/engine-rest/task/" task "/comment/create")
                       {:message "c" :processInstanceId pi})
                     "id")
        attachment (get (admin! env (multipart (str "/engine-rest/task/" task "/attachment/create")
                                               [["content" "x"]]))
                        "id")]
    {:task task :pi pi :comment comment :attachment attachment}))

;; a fresh user task with variable "b"; its id
(defn- task!
  [env]
  (let [k (fresh env "task")
        _ (deploy! env [[(str k ".bpmn")
                         (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                              " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
                              "<error id=\"e\" errorCode=\"x\"/><escalation id=\"x\" escalationCode=\"x\"/>"
                              "<process id=\"" k "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
                              "<startEvent id=\"s\"/><userTask id=\"w\"/><sequenceFlow id=\"f\""
                              " sourceRef=\"s\" targetRef=\"w\"/><boundaryEvent id=\"b\" attachedToRef=\"w\""
                              " cancelActivity=\"false\"><escalationEventDefinition escalationRef=\"x\"/>"
                              "</boundaryEvent></process></definitions>")]])
        pi (instance! env k)
        id (get-in (GET env "/engine-rest/task" (str "processInstanceId=" pi)) [0 "id"])]
    (admin! env {:method :put :uri (str "/engine-rest/task/" id "/localVariables/b")
                 :body {:value "aGk=" :type "Bytes"}})
    id))

(defn- timer-job!
  "A process waiting on a timer; {:id :pi} of its job."
  [env]
  (let [k (fresh env "tmr")
        _ (deploy! env [[(str k ".bpmn")
                         (str "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
                              " xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">"
                              "<process id=\"" k "\" isExecutable=\"true\" camunda:historyTimeToLive=\"30\">"
                              "<startEvent id=\"s\"/><intermediateCatchEvent id=\"w\"><timerEventDefinition>"
                              "<timeDuration>PT1H</timeDuration></timerEventDefinition></intermediateCatchEvent>"
                              "<sequenceFlow id=\"f\" sourceRef=\"s\" targetRef=\"w\"/></process></definitions>")]])
        pi (instance! env k)]
    {:id (get (first (GET env "/engine-rest/job" (str "processInstanceId=" pi))) "id") :pi pi}))

;;; The matrix: [label allowed-roles (fn [env shared] request) & flags]

(def ^:private all "AODWUV")
(def ^:private def-read "AODUV")
(def ^:private run-read "AOV")
(def ^:private dep-read "AOD")
(def ^:private starters "AOU")
(def ^:private run-write "AO")
(def ^:private admin "A")

(defn- req
  ([method uri] {:method method :uri (str "/engine-rest" uri)})
  ([method uri body] (assoc (req method uri) :body body))
  ([method uri body query] (assoc (req method uri body) :query query)))

(defn- definition-rows
  []
  (let [templates {"" :get "/xml" :get "/diagram" :get "/statistics" :get "/startForm" :get}]
    (concat
     (for [suffix ["" "/count"]]
       [[:get (str "/process-definition" suffix)] def-read
        (fn [_ _] (req :get (str "/process-definition" suffix)))])
     (for [[suffix] templates, by [:id :key]]
       [[:get (str (if (= :id by) "/process-definition/{id}" "/process-definition/key/{key}") suffix)]
        ;; forms are not supported: 404 for everyone
        (if (= "/startForm" suffix) "" def-read)
        (fn [_ s] (req :get (str "/process-definition/" (if (= :id by) (:pd s) "key/diffInst") suffix)))
        :status-only])
     [[[:post "/process-definition/{id}/start"] starters
       (fn [_ s] (req :post (str "/process-definition/" (:pd s) "/start") {}))]
      [[:post "/process-definition/key/{key}/start"] starters
       (fn [_ _] (req :post "/process-definition/key/diffInst/start" {}))]
      [[:put "/process-definition/{id}/suspended"] run-write
       (fn [e _] (req :put (str "/process-definition/" (:definition (definition! e)) "/suspended")
                      {:suspended true}))]
      [[:put "/process-definition/key/{key}/suspended"] run-write
       (fn [e _] (req :put (str "/process-definition/key/" (:key (definition! e)) "/suspended")
                      {:suspended true}))]
      [[:put "/process-definition/suspended"] run-write
       (fn [e _] (req :put "/process-definition/suspended"
                      {:suspended true :processDefinitionKey (:key (definition! e))}))]
      [[:delete "/process-definition/{id}"] admin
       (fn [e _] (req :delete (str "/process-definition/" (:definition (definition! e)))))]
      [[:delete "/process-definition/key/{key}"] admin
       (fn [e _] (req :delete (str "/process-definition/key/" (:key (definition! e)))))]
      [[:put "/process-definition/{id}/history-time-to-live"] admin
       (fn [_ s] (req :put (str "/process-definition/" (:pd s) "/history-time-to-live")
                      {:historyTimeToLive 5}))]
      [[:put "/process-definition/key/{key}/history-time-to-live"] admin
       (fn [_ _] (req :put "/process-definition/key/diffInst/history-time-to-live"
                      {:historyTimeToLive 5}))]])))

(defn- decision-rows
  []
  (concat
   (for [[base k id-of] [["/decision-definition" "authz-d" :decision]
                         ["/decision-requirements-definition" "authz-g" :requirements]]
         row (concat
              (for [suffix ["" "/count"]]
                [[:get (str base suffix)] def-read (fn [_ _] (req :get (str base suffix)))])
              (for [suffix ["" "/xml" "/diagram"], by [:id :key]]
                [[:get (str base (if (= :id by) "/{id}" "/key/{key}") suffix)] def-read
                 (fn [_ s] (req :get (str base "/" (if (= :id by) (id-of s) (str "key/" k)) suffix)))
                 :status-only])
              (for [suffix ["" "/xml" "/diagram"]]
                [[:get (str base "/key/{key}/tenant-id/{tenant}" suffix)] ""
                 (fn [_ _] (req :get (str base "/key/" k "/tenant-id/t" suffix)))
                 :nothing-there]))]
     row)
   (for [[method suffix body] [[:post "/evaluate" {}]
                               [:put "/history-time-to-live" {:historyTimeToLive 5}]]
         [template path allowed] [["/{id}" #(:decision %) admin]
                                  ["/key/{key}" (fn [_] "key/authz-d") admin]
                                  ["/key/{key}/tenant-id/{tenant}" (fn [_] "key/authz-d/tenant-id/t") ""]]]
     (cond-> [[method (str "/decision-definition" template suffix)] allowed
              (fn [_ s] (req method (str "/decision-definition/" (path s) suffix) body))]
       (= "" allowed) (conj :nothing-there)))))

(defn- tenant-rows
  []
  (for [[method suffix] [[:get ""] [:delete ""] [:get "/xml"] [:get "/diagram"] [:get "/statistics"]
                         [:get "/startForm"] [:post "/start"] [:put "/suspended"]
                         [:put "/history-time-to-live"]]]
    ;; there are no tenants: everyone gets the same 404 or 400
    [[method (str "/process-definition/key/{key}/tenant-id/{tenant}" suffix)] ""
     (fn [_ _] (req method (str "/process-definition/key/diffInst/tenant-id/t" suffix) {}))
     :nothing-there]))

(defn- variable-rows
  [base path]
  (let [on (fn [s] (str (path s) (str/replace base #".*\{id\}" "")))]
    [[[:get base] run-read (fn [_ s] (req :get (on s)))]
     [[:post base] run-write
      (fn [e _] (req :post (on {:pi (instance! e)}) {:modifications {:v {:value 2}}}))]
     [[:get (str base "/{name}")] run-read (fn [_ s] (req :get (str (on s) "/v")))]
     [[:put (str base "/{name}")] run-write
      (fn [e _] (req :put (str (on {:pi (instance! e)}) "/v") {:value 2}))]
     [[:delete (str base "/{name}")] run-write
      (fn [e _] (req :delete (str (on {:pi (instance! e)}) "/v")))]
     [[:get (str base "/{name}/data")] run-read (fn [_ s] (req :get (str (on s) "/b/data")))]
     [[:post (str base "/{name}/data")] run-write
      (fn [e _] (multipart (str "/engine-rest" (on {:pi (instance! e)}) "/b/data") [["data" "x"]]))]]))

(defn- runtime-rows
  []
  (concat
   (variable-rows "/process-instance/{id}/variables" #(str "/process-instance/" (:pi %)))
   (variable-rows "/execution/{id}/localVariables" #(str "/execution/" (:pi %)))
   (for [[collection allowed] [["/process-instance" run-read] ["/execution" run-read]
                               ["/variable-instance" run-read]]
         method [:get :post]
         suffix ["" "/count"]]
     [[method (str collection suffix)] allowed
      (fn [_ _] (req method (str collection suffix) (when (= :post method) {})))])
   [[[:get "/process-instance/{id}"] run-read (fn [_ s] (req :get (str "/process-instance/" (:pi s))))]
    [[:get "/execution/{id}"] run-read (fn [_ s] (req :get (str "/execution/" (:pi s))))]
    [[:get "/process-instance/{id}/activity-instances"] run-read
     (fn [_ s] (req :get (str "/process-instance/" (:pi s) "/activity-instances")))]
    [[:get "/variable-instance/{id}"] run-read (fn [_ s] (req :get (str "/variable-instance/" (:var s))))]
    [[:get "/variable-instance/{id}/data"] run-read
     (fn [_ s] (req :get (str "/variable-instance/" (:var s) "/data")))]
    [[:delete "/process-instance/{id}"] run-write
     (fn [e _] (req :delete (str "/process-instance/" (instance! e))))]
    [[:put "/process-instance/{id}/suspended"] run-write
     (fn [e _] (req :put (str "/process-instance/" (instance! e) "/suspended") {:suspended true}))]
    [[:post "/process-instance/{id}/modification"] run-write
     (fn [e _] (req :post (str "/process-instance/" (instance! e) "/modification")
                    {:instructions [{:type "startBeforeActivity" :activityId "approve"}]}))]
    [[:post "/modification/execute"] run-write
     (fn [e s] (req :post "/modification/execute"
                    {:processDefinitionId (:pd s) :processInstanceIds [(instance! e)]
                     :instructions [{:type "startBeforeActivity" :activityId "approve"}]}))]
    [[:post "/process-definition/{id}/restart"] run-write
     (fn [e _]
       (let [pi (instance! e)
             pd (get (admin! e {:method :get :uri "/engine-rest/process-definition/key/diffInst"}) "id")]
         (admin! e {:method :delete :uri (str "/engine-rest/process-instance/" pi)})
         (req :post (str "/process-definition/" pd "/restart")
              {:processInstanceIds [pi]
               :instructions [{:type "startBeforeActivity" :activityId "approve"}]})))]
    [[:post "/migration/generate"] def-read
     (fn [_ s] (req :post "/migration/generate"
                    {:sourceProcessDefinitionId (:pd s) :targetProcessDefinitionId (:pd s)}))]
    [[:post "/migration/validate"] def-read
     (fn [_ s] (req :post "/migration/validate"
                    {:sourceProcessDefinitionId (:pd s) :targetProcessDefinitionId (:pd s)
                     :instructions [{:sourceActivityIds ["approve"] :targetActivityIds ["approve"]}]}))]
    [[:post "/migration/execute"] run-write
     (fn [e _]
       (let [pd (get (admin! e {:method :get :uri "/engine-rest/process-definition/key/diffInst"}) "id")]
         (req :post "/migration/execute"
              {:migrationPlan {:sourceProcessDefinitionId pd :targetProcessDefinitionId pd
                               :instructions [{:sourceActivityIds ["approve"] :targetActivityIds ["approve"]}]}
               :processInstanceIds [(instance! e)]})))]
    [[:put "/process-instance/suspended"] run-write
     (fn [e _]
       (let [k (:key (definition! e))]
         (instance! e k)
         (req :put "/process-instance/suspended" {:suspended true :processDefinitionKey k})))]
    [[:get "/event-subscription"] run-read
     (fn [e _] (waiting! e "diff-ev-msg-start") (req :get "/event-subscription"))]
    [[:get "/event-subscription/count"] run-read (fn [_ _] (req :get "/event-subscription/count"))]
    [[:post "/message"] starters (fn [_ _] (req :post "/message" {:messageName "diff-ss-msg"}))]
    [[:post "/message" :correlate] run-write
     (fn [e _] (req :post "/message" {:messageName "diff-ev-msg"
                                      :processInstanceId (waiting! e "diff-ev-msg-start")}))]
    [[:post "/signal"] starters (fn [_ _] (req :post "/signal" {:name "diff-ss-sig"}))]
    [[:post "/signal" :deliver] run-write
     (fn [e _] (waiting! e "diff-ev-sig-start") (req :post "/signal" {:name "diff-ev-sig"}))]
    [[:post "/condition"] starters
     (fn [_ _] (req :post "/condition" {:variables {:diffAmount {:value 20}}}))]]))

(def ^:private work "AOW")

(defn- task-rows
  []
  (let [on (fn [method suffix allowed body & flags]
             (into [[method (str "/task/{id}" suffix)] allowed
                    (fn [e _] (req method (str "/task/" (task! e) (str/replace suffix #"\{(name|commentId|attachmentId)\}" "b")) body))]
                   flags))]
    (concat
     (for [method [:get :post]
           suffix ["" "/count"]]
       [[method (str "/task" suffix)] run-read
        (fn [e _] (task! e) (req method (str "/task" suffix) (when (= :post method) {})))])
     [(on :get "" run-read nil)
      (on :put "" admin {})
      (on :post "/claim" admin {:userId "m"})
      (on :post "/unclaim" admin nil)
      (on :post "/assignee" admin {:userId "m"})
      (on :post "/delegate" admin {:userId "m"})
      (on :post "/resolve" admin {})
      (on :post "/complete" admin {})
      (on :post "/bpmnError" admin {:errorCode "x"})
      (on :post "/bpmnEscalation" admin {:escalationCode "x"})
      (on :get "/identity-links" run-read nil :status-only)
      (on :post "/identity-links" admin {:userId "m" :type "candidate"})
      (on :post "/identity-links/delete" admin {:userId "m" :type "candidate"})
      (on :get "/comment" all nil :status-only)
      (on :post "/comment/create" all {:message "m"})
      (on :get "/attachment" all nil :status-only)
      [[:post "/task/{id}/attachment/create"] all
       (fn [e _] (multipart (str "/engine-rest/task/" (task! e) "/attachment/create") [["content" "x"]]))]
      [[:post "/task/create"] admin (fn [e _] (req :post "/task/create" {:id (fresh e "sa") :name "n"}))]
      [[:delete "/task/{id}"] admin
       (fn [e _]
         (let [id (fresh e "sd")]
           (POST e "/engine-rest/task/create" {:id id})
           (req :delete (str "/task/" id))))]]
     (let [note (fn [method suffix allowed body]
                  [[method (str "/task/{id}" suffix)] allowed
                   (fn [e _]
                     (let [{:keys [task comment attachment]} (notes! e)]
                       (req method (str "/task/" task
                                        (-> suffix
                                            (str/replace "{commentId}" comment)
                                            (str/replace "{attachmentId}" attachment)))
                            body)))])
           pi (fn [method suffix allowed body & flags]
                (into [[method (str "/process-instance/{id}/comment" suffix)] allowed
                       (fn [e _]
                         (let [{:keys [pi comment]} (notes! e)]
                           (req method (str "/process-instance/" pi "/comment"
                                            (str/replace suffix "{commentId}" comment))
                                (when body (assoc body :id comment)))))]
                      flags))]
       [(note :get "/comment/{commentId}" all nil)
        [[:put "/task/{id}/comment"] admin
         (fn [e _]
           (let [{:keys [task comment]} (notes! e)]
             (req :put (str "/task/" task "/comment") {:id comment :message "m"})))]
        (note :delete "/comment/{commentId}" admin nil)
        (note :delete "/comment" admin nil)
        (note :get "/attachment/{attachmentId}" all nil)
        (note :get "/attachment/{attachmentId}/data" all nil)
        (note :delete "/attachment/{attachmentId}" all nil)
        (pi :get "" run-read nil)
        (pi :put "" run-read {:message "m"})
        (pi :delete "" run-read nil :status-only)
        (pi :delete "/{commentId}" run-read nil :status-only)])
     (for [base ["/variables" "/localVariables"]
           row [(on :get base run-read nil)
                (on :post base run-write {:modifications {:v {:value 2}}})
                (on :get (str base "/{name}") run-read nil)
                (on :put (str base "/{name}") run-write {:value 2})
                (on :delete (str base "/{name}") run-write nil)
                (on :get (str base "/{name}/data") run-read nil)
                [[:post (str "/task/{id}" base "/{name}/data")] run-write
                 (fn [e _] (multipart (str "/engine-rest/task/" (task! e) base "/b/data")
                                      [["data" "x"]]))]]]
       row))))

(defn- external-rows
  []
  (let [on (fn [method suffix allowed lock? body]
             [[method (str "/external-task/{id}" suffix)] allowed
              (fn [e _] (req method (str "/external-task/" (:id (external! e lock?)) suffix) body))])]
    (concat
     (for [method [:get :post]
           suffix ["" "/count"]]
       [[method (str "/external-task" suffix)] run-read
        (fn [e _]
          (external! e false)
          (req method (str "/external-task" suffix) (when (= :post method) {})))])
     [[[:get "/external-task/topic-names"] run-read
       (fn [_ _] (req :get "/external-task/topic-names"))]
      [[:post "/external-task/fetchAndLock"] work
       (fn [e _] (req :post "/external-task/fetchAndLock"
                      {:workerId "m" :maxTasks 1
                       :topics [{:topicName (:topic (external! e false)) :lockDuration 1000}]}))]
      [[:post "/api/jobs/claim"] work
       (fn [e _] {:method :post :uri "/api/jobs/claim"
                  :body {:worker-id "m" :max-tasks 1
                         :topics [{:topic (:topic (external! e false)) :lock-ms 1000}]}})]
      [[:put "/external-task/retries"] run-write
       (fn [e _] (req :put "/external-task/retries"
                      {:retries 1 :externalTaskIds [(:id (external! e false))]}))]
      (on :get "" run-read false nil)
      (on :get "/errorDetails" run-read false nil)
      (on :post "/complete" work true {:workerId "m"})
      (on :post "/failure" work true {:workerId "m" :retries 1})
      (on :post "/bpmnError" work true {:workerId "m" :errorCode "x"})
      (on :post "/lock" work false {:workerId "m" :lockDuration 1000})
      (on :post "/extendLock" work true {:workerId "m" :newDuration 1000})
      (on :post "/unlock" work true nil)
      (on :put "/retries" run-write false {:retries 1})
      (on :put "/priority" run-write false {:priority 1})])))

(defn- deployment-rows
  []
  [[[:get "/deployment"] dep-read (fn [_ _] (req :get "/deployment"))]
   [[:get "/deployment/count"] dep-read (fn [_ _] (req :get "/deployment/count"))]
   [[:get "/deployment/{id}"] dep-read (fn [_ s] (req :get (str "/deployment/" (:dep s))))]
   [[:get "/deployment/{id}/resources"] dep-read
    (fn [_ s] (req :get (str "/deployment/" (:dep s) "/resources")))]
   [[:get "/deployment/{id}/resources/{rid}"] dep-read
    (fn [_ s] (req :get (str "/deployment/" (:dep s) "/resources/" (:resource s))))]
   [[:get "/deployment/{id}/resources/{rid}/data"] dep-read
    (fn [_ s] (req :get (str "/deployment/" (:dep s) "/resources/" (:resource s) "/data")))]
   [[:post "/deployment/create"] "AD"
    (fn [e _] (multipart "/engine-rest/deployment/create"
                         [["x.bpmn" (str/replace (models "inst") "diffInst" (fresh e "dep"))]]))]
   [[:delete "/deployment/{id}"] admin
    (fn [e _] (req :delete (str "/deployment/" (:deployment (definition! e)))))]])

(defn- identity-rows
  []
  (concat
   [[[:get "/user"] admin (fn [_ s] (req :get "/user" nil (str "id=" (:user s))))]
    [[:get "/user/count"] admin (fn [_ s] (req :get "/user/count" nil (str "id=" (:user s))))]
    [[:post "/user/create"] admin
     (fn [e _] (req :post "/user/create" {:profile {:id (fresh e "u")} :credentials {:password "pw"}}))]
    [[:delete "/user/{id}"] admin (fn [e _] (req :delete (str "/user/" (user! e))))]
    [[:get "/user/{id}/profile"] admin (fn [_ s] (req :get (str "/user/" (:user s) "/profile")))]
    [[:put "/user/{id}/profile"] admin
     (fn [e _] (req :put (str "/user/" (user! e) "/profile") {:firstName "x"}))]
    [[:put "/user/{id}/credentials"] admin
     (fn [e _] (req :put (str "/user/" (user! e) "/credentials")
                    {:password "new" :authenticatedUserPassword "pw"}))]
    [[:post "/user/{id}/unlock"] admin (fn [e _] (req :post (str "/user/" (user! e) "/unlock")))]
    [[:get "/group"] admin (fn [_ s] (req :get "/group" nil (str "id=" (:group s))))]
    [[:post "/group"] admin (fn [_ s] (req :post "/group" {:id (:group s)}))]
    [[:get "/group/count"] admin (fn [_ s] (req :get "/group/count" nil (str "id=" (:group s))))]
    [[:post "/group/count"] admin (fn [_ s] (req :post "/group/count" {:id (:group s)}))]
    [[:post "/group/create"] admin (fn [e _] (req :post "/group/create" {:id (fresh e "g")}))]
    [[:get "/group/{id}"] admin (fn [_ s] (req :get (str "/group/" (:group s))))]
    [[:put "/group/{id}"] admin (fn [e _] (req :put (str "/group/" (group! e)) {:name "x"}))]
    [[:delete "/group/{id}"] admin (fn [e _] (req :delete (str "/group/" (group! e))))]
    [[:put "/group/{id}/members/{userId}"] admin
     (fn [e s] (req :put (str "/group/" (group! e) "/members/" (:user s))))]
    [[:delete "/group/{id}/members/{userId}"] admin
     (fn [e _] (let [[u g] (member! e)] (req :delete (str "/group/" g "/members/" u))))]
    [[:get "/authorization"] admin (fn [_ _] (req :get "/authorization"))]
    [[:get "/authorization/count"] admin (fn [_ _] (req :get "/authorization/count"))]
    [[:get "/authorization/check"] all
     (fn [_ _] (req :get "/authorization/check" nil
                    "permissionName=CREATE&resourceName=Deployment&resourceType=9"))]
    [[:post "/authorization/create"] admin (fn [e _] (req :post "/authorization/create" (rule-body e)))]
    [[:get "/authorization/{id}"] admin (fn [_ s] (req :get (str "/authorization/" (:rule s))))]
    [[:put "/authorization/{id}"] admin
     (fn [e _] (req :put (str "/authorization/" (rule! e)) (rule-body e)))]
    [[:delete "/authorization/{id}"] admin (fn [e _] (req :delete (str "/authorization/" (rule! e))))]
    [[:get "/identity/groups"] admin
     (fn [_ s] (req :get "/identity/groups" nil (str "userId=" (:user s))))]
    [[:post "/identity/verify"] admin
     (fn [_ s] (req :post "/identity/verify" {:username (:user s) :password "pw"}))]]
   ;; OPTIONS lists what the caller may do, for any caller
   (for [[template path] [["/user" (fn [_] "/user")]
                          ["/user/{id}" #(str "/user/" (:user %))]
                          ["/group" (fn [_] "/group")]
                          ["/group/{id}" #(str "/group/" (:group %))]
                          ["/group/{id}/members" #(str "/group/" (:group %) "/members")]
                          ["/authorization" (fn [_] "/authorization")]
                          ["/authorization/{id}" #(str "/authorization/" (:rule %))]]]
     [[:options template] all (fn [_ s] (req :options (path s))) :status-only])
   (for [uri ["/version" "/engine" "/tenant" "/tenant/count"]]
     [[:get uri] all (fn [_ _] (req :get uri)) :status-only])
   [[[:get "/tenant/{id}"] "" (fn [_ _] (req :get "/tenant/x"))]]))

(defn- history-rows
  []
  (concat
   (for [collection ["/history/process-instance" "/history/activity-instance" "/history/task"
                     "/history/variable-instance" "/history/incident" "/history/decision-instance"
                     "/history/job-log" "/history/external-task-log" "/history/identity-link-log"
                     "/history/user-operation" "/history/detail"]
         method [:get :post]
         suffix ["" "/count"]]
     [[method (str collection suffix)] run-read
      (fn [e _]
        (when (= "/history/external-task-log" collection) (external! e false))
        (req method (str collection suffix) (when (= :post method) {})))])
   (for [path ["/history/process-instance/{id}" "/history/activity-instance/{id}"
               "/history/decision-instance/{id}" "/history/variable-instance/{id}"
               "/history/job-log/{id}" "/history/job-log/{id}/stacktrace"
               "/history/external-task-log/{id}" "/history/external-task-log/{id}/error-details"
               "/history/detail/{id}"]]
     [[:get path] ""
      (fn [_ _] (req :get (str/replace path "{id}" "nope")))])
   (for [path ["/history/process-instance/{id}" "/history/process-instance/{id}/variable-instances"
               "/history/variable-instance/{id}"]]
     ;; of a missing one, everyone gets 404
     [[:delete path] ""
      (fn [_ _] (req :delete (str/replace path "{id}" "nope")))])
   [[[:post "/history/cleanup"] admin (fn [_ _] (req :post "/history/cleanup"))]
    ;; after the cleanup above, which is the first row of its kind
    [[:get "/history/cleanup/job"] "AODWUV" (fn [_ _] (req :get "/history/cleanup/job"))]
    [[:get "/history/cleanup/jobs"] "AODWUV" (fn [_ _] (req :get "/history/cleanup/jobs"))]
    [[:get "/history/cleanup/configuration"] "AODWUV" (fn [_ _] (req :get "/history/cleanup/configuration"))]
    [[:get "/history/batch/cleanable-batch-report"] "AODWUV"
     (fn [_ _] (req :get "/history/batch/cleanable-batch-report")) :status-only]
    [[:get "/history/batch/cleanable-batch-report/count"] "AODWUV"
     (fn [_ _] (req :get "/history/batch/cleanable-batch-report/count")) :status-only]]
   (for [path ["/history/process-definition/cleanable-process-instance-report"
               "/history/process-definition/cleanable-process-instance-report/count"
               "/history/decision-definition/cleanable-decision-instance-report"
               "/history/decision-definition/cleanable-decision-instance-report/count"]]
     [[:get path] run-read (fn [_ _] (req :get path))])
   [[[:get "/history/process-definition/{id}/statistics"] run-read
     (fn [_ s] (req :get (str "/history/process-definition/" (:pd s) "/statistics")))]
    [[:get "/metrics"] run-write (fn [_ _] (req :get "/metrics" nil "name=process-instances"))]
    [[:get "/metrics/{name}/sum"] run-write (fn [_ _] (req :get "/metrics/process-instances/sum"))]]))

(defn- command
  [label allowed f]
  [[:command label] allowed
   (fn [e s] {:method :post :uri "/api/commands" :body (assoc (f e s) :command label)})])

(defn- batch!
  "A fresh suspension batch of one instance; its id."
  [env]
  (get (admin! env {:method :post :uri "/engine-rest/process-instance/suspended-async"
                    :body {:processInstanceIds [(instance! env)] :suspended true}})
       "id"))

(defn- decided!
  "A decision instance (of a fresh evaluation); its id."
  [env shared]
  (admin! env (req :post (str "/decision-definition/" (:decision shared) "/evaluate") {}))
  (get (first (GET env "/engine-rest/history/decision-instance")) "id"))

(defn- ended!
  "A finished instance; its id."
  [env]
  (let [pi (instance! env)]
    (admin! env {:method :delete :uri (str "/engine-rest/process-instance/" pi)})
    pi))

(defn- command-rows
  []
  (concat
   [(command "run/start" starters (fn [_ _] {:definition {:key "diffInst"}}))
    (command "run/cancel" run-write (fn [e _] {:run-id (instance! e)}))
    (command "run/modify" run-write
             (fn [e _] {:run-id (instance! e)
                        :instructions [{:kind :start-before :element-id "approve"}]}))
    (command "run/migrate" run-write
             (fn [e _] {:run-id (instance! e) :definition {:key "diffInst"}
                        :instructions [{:source "approve" :target "approve"}]}))
    (command "run/restart" run-write
             (fn [e _]
               (let [pi (instance! e)]
                 (admin! e {:method :delete :uri (str "/engine-rest/process-instance/" pi)})
                 {:definition {:key "diffInst"} :run-ids [pi]
                  :instructions [{:kind :start-before :element-id "approve"}]})))
    (command "run/suspend" run-write (fn [e _] {:run-id (instance! e)}))
    (command "run/activate" run-write (fn [e _] {:run-id (instance! e)}))
    (command "job/delete" run-write (fn [e _] {:job-id (parse-uuid (:id (job! e false)))}))
    (command "job/recalculate-due-date" run-write
             (fn [e _] {:job-id (parse-uuid (:id (timer-job! e)))}))
    (command "incident/create" run-write
             (fn [e _] {:run-id (instance! e) :incident-type "x"}))
    (command "operation/annotate" admin
             (fn [e _] (ended! e)
               {:op-id (get (first (GET e "/engine-rest/history/user-operation")) "operationId")
                :annotation "a"}))
    (command "history/delete-run" "A" (fn [e _] {:run-id (ended! e)}))
    (command "history/delete-variable" "A"
             (fn [e _] {:variable-id (get (first (GET e "/engine-rest/history/variable-instance"
                                                   (str "processInstanceId=" (ended! e))))
                                          "id")}))
    (command "history/delete-decision" "A"
             (fn [e s] (admin! e (req :post (str "/decision-definition/" (:decision s) "/evaluate") {}))
               {:decision-id (get (first (GET e "/engine-rest/history/decision-instance")) "id")}))
    (command "variables/set" run-write (fn [e _] {:run-id (instance! e) :variables {:v 2}}))
    (command "message/correlate" run-write
             (fn [e _] {:name "diff-ev-msg" :run-id (waiting! e "diff-ev-msg-start")}))
    (command "signal/deliver" run-write
             (fn [e _] (waiting! e "diff-ev-sig-start") {:name "diff-ev-sig"}))
    (command "conditions/evaluate" starters (fn [_ _] {:variables {:diffAmount 20}}))
    (command "definition/suspend" run-write (fn [e _] {:definition {:key (:key (definition! e))}}))
    (command "definition/activate" run-write (fn [e _] {:definition {:key (:key (definition! e))}}))
    (command "decision/evaluate" admin (fn [_ _] {:definition {:key "authz-d"}}))
    (command "decision/set-history-time-to-live" admin
             (fn [_ _] {:definition {:key "authz-d"} :days 5}))
    (command "definition/delete" admin (fn [e _] {:definition {:key (:key (definition! e))}}))
    (command "deployment/delete" admin (fn [e _] {:deployment-id (:deployment (definition! e))}))
    (command "job/set-retries" run-write (fn [e _] {:job-id (:id (job! e false)) :retries 1}))
    (command "job/set-due-date" run-write
             (fn [e _] {:job-id (:id (job! e false)) :due "2030-01-01T00:00:00Z"}))
    (command "job/set-priority" run-write (fn [e _] {:job-id (:id (job! e false)) :priority 1}))
    (command "job/suspend" run-write (fn [e _] {:job-id (:id (job! e false))}))
    (command "job/activate" run-write (fn [e _] {:job-id (:id (job! e false))}))
    (command "job/execute" run-write (fn [e _] {:job-id (:id (job! e false))}))
    (command "batch/suspend" run-write (fn [e _] {:batch-id (batch! e)}))
    (command "batch/activate" run-write (fn [e _] {:batch-id (batch! e)}))
    (command "batch/delete" run-write (fn [e _] {:batch-id (batch! e)}))
    (command "job-definition/suspend" run-write
             (fn [e _] {:job-definition-id (:definition (job! e false)) :include-jobs? true}))
    (command "job-definition/activate" run-write
             (fn [e _] {:job-definition-id (:definition (job! e false))}))
    (command "job-definition/set-priority" admin
             (fn [e _] {:job-definition-id (:definition (job! e false)) :priority 1}))
    (command "job-definition/set-retries" run-write
             (fn [e _] {:job-definition-id (:definition (job! e true)) :retries 1}))
    (command "task/claim" admin (fn [e _] {:task-id (task! e) :user-id "m"}))
    (command "task/unclaim" admin (fn [e _] {:task-id (task! e)}))
    (command "task/assign" admin (fn [e _] {:task-id (task! e) :user-id "m"}))
    (command "task/delegate" admin (fn [e _] {:task-id (task! e) :user-id "m"}))
    (command "task/resolve" admin (fn [e _] {:task-id (task! e)}))
    (command "task/complete" admin (fn [e _] {:task-id (task! e)}))
    (command "task/update" admin
             (fn [e _] {:task-id (task! e) :name "n" :description nil :assignee nil :owner nil
                        :delegation nil :priority 1 :due nil :follow-up nil}))
    (command "task/bpmn-error" admin (fn [e _] {:task-id (task! e) :error-code "x"}))
    (command "task/escalate" admin (fn [e _] {:task-id (task! e) :escalation-code "x"}))
    (command "task/create" admin (fn [e _] {:name (fresh e "cs")}))
    (command "task/delete" admin
             (fn [e _]
               (let [b (POST e "/api/commands" {:command "task/create" :name "d"})]
                 {:task-id (or (get b "taskId") (get b "task-id"))})))
    (command "task/add-identity" admin (fn [e _] {:task-id (task! e) :user-id "m" :role "candidate"}))
    (command "task/remove-identity" admin (fn [e _] {:task-id (task! e) :user-id "m" :role "candidate"}))
    (command "note/add" all (fn [e _] {:task-id (task! e) :kind "comment" :text "t"}))
    (command "note/change" admin
             (fn [e _] {:note-id (:comment (notes! e)) :text "t2"}))
    (command "note/delete" admin (fn [e _] {:note-id (:comment (notes! e))}))
    (command "history/delete-run-variables" "A" (fn [e _] {:run-id (ended! e)}))
    (command "history/set-removal-time" run-write (fn [e _] {:kind "run" :ids [(ended! e)] :clear? true}))
    (command "history/cleanup" "A" (fn [_ _] {}))
    (command "definition/set-history-time-to-live" admin
             (fn [e _] {:definition {:key (:key (definition! e))} :days 5}))
    (command "deployment/redeploy" "AD" (fn [e _] {:deployment-id (:deployment (definition! e))}))
    (command "message/trigger" run-write
             (fn [e _] {:step-id (waiting! e "diff-ev-msg-start") :name "diff-ev-msg"}))
    (command "batch/create" run-write
             (fn [e _] {:kind "run-suspension" :ids [(instance! e)] :suspended true}))
    (command "external-task/complete" work
             (fn [e _] {:external-task-id (:id (external! e true)) :worker-id "m"}))
    (command "external-task/fail" work
             (fn [e _] {:external-task-id (:id (external! e true)) :worker-id "m" :retries 1}))
    (command "external-task/bpmn-error" work
             (fn [e _] {:external-task-id (:id (external! e true)) :worker-id "m" :error-code "x"}))
    (command "external-task/lock" work
             (fn [e _] {:external-task-id (:id (external! e false)) :worker-id "m" :lock-ms 1000}))
    (command "external-task/extend-lock" work
             (fn [e _] {:external-task-id (:id (external! e true)) :worker-id "m" :lock-ms 1000}))
    (command "external-task/unlock" work (fn [e _] {:external-task-id (:id (external! e true))}))
    (command "external-task/set-retries" run-write
             (fn [e _] {:external-task-ids [(:id (external! e false))] :retries 1}))
    (command "external-task/set-priority" run-write
             (fn [e _] {:external-task-id (:id (external! e false)) :priority 1}))
    (command "incident/resolve" run-write (fn [e _] {:incident-id (incident! e)}))
    (command "incident/annotate" run-write (fn [e _] {:incident-id (incident! e) :annotation "a"}))]
   (map (fn [[label f]] (command label admin f))
        [["user/create" (fn [e _] {:user-id (fresh e "u")})]
         ["user/update" (fn [e _] {:user-id (user! e) :first-name "x"})]
         ["user/set-password" (fn [e _] {:user-id (user! e) :password "new"
                                         :authenticated-user-password "pw"})]
         ["user/delete" (fn [e _] {:user-id (user! e)})]
         ["user/unlock" (fn [e _] {:user-id (user! e)})]
         ["group/create" (fn [e _] {:group-id (fresh e "g")})]
         ["group/update" (fn [e _] {:group-id (group! e) :name "x"})]
         ["group/delete" (fn [e _] {:group-id (group! e)})]
         ["membership/create" (fn [e s] {:user-id (:user s) :group-id (group! e)})]
         ["membership/delete" (fn [e _] (let [[u g] (member! e)] {:user-id u :group-id g}))]
         ["access-rule/create" (fn [e _] {:effect "grant" :user-id (fresh e "n") :resource-type "user"
                                          :resource-id "z" :permissions ["read"]})]
         ["access-rule/update" (fn [e _] {:access-rule-id (rule! e) :effect "grant" :user-id "n"
                                          :resource-type "user" :resource-id (fresh e "z")
                                          :permissions ["read"]})]
         ["access-rule/delete" (fn [e _] {:access-rule-id (rule! e)})]])))

(defn- job-rows
  []
  (let [on (fn
             [method path allowed failed? body]
             [[method path] allowed
              (fn
                [e _] (let [j (job! e failed?)]
                        (req method (str/replace path "{id}" (str (:id j))) body)))])
        on-definition (fn
                        [method suffix allowed failed? body]
                        [[method (str "/job-definition/{id}" suffix)] allowed
                         (fn [e _] (req method (str "/job-definition/" (:definition (job! e failed?)) suffix)
                                        body))])]
    (concat
     (for [[collection allowed] [["/job" run-read] ["/job-definition" def-read]]
           method [:get :post]
           suffix ["" "/count"]]
       [[method (str collection suffix)] allowed
        (fn [e _] (job! e false) (req method (str collection suffix) (when (= :post method) {})))])
     [(on :get "/job/{id}" run-read false nil)
      (on :get "/job/{id}/stacktrace" run-read false nil)
      (on :post "/job/{id}/execute" run-write false nil)
      (on :put "/job/{id}/retries" run-write false {:retries 1})
      (on :put "/job/{id}/duedate" run-write false {:duedate nil})
      (on :put "/job/{id}/priority" run-write false {:priority 1})
      (on :put "/job/{id}/suspended" run-write false {:suspended true})
      [[:put "/job/suspended"] run-write
       (fn [e _] (req :put "/job/suspended" {:suspended true :processInstanceId (:pi (job! e false))}))]
      (on-definition :get "" def-read false nil)
      (on-definition :put "/suspended" run-write false {:suspended true :includeJobs true})
      (on-definition :put "/retries" run-write true {:retries 1})
      (on-definition :put "/jobPriority" admin false {:priority 1 :includeJobs true})
      [[:put "/job-definition/suspended"] run-write
       (fn [e _] (req :put "/job-definition/suspended"
                      {:suspended true :processDefinitionKey (:key (job! e false))}))]
      [[:get "/incident"] run-read (fn [e _] (incident! e) (req :get "/incident"))]
      [[:get "/incident/count"] run-read (fn [e _] (incident! e) (req :get "/incident/count"))]
      [[:get "/incident/{id}"] run-read (fn [e _] (req :get (str "/incident/" (incident! e))))]
      [[:delete "/incident/{id}"] run-write (fn [e _] (req :delete (str "/incident/" (incident! e))))]
      [[:put "/incident/{id}/annotation"] run-write
       (fn [e _] (req :put (str "/incident/" (incident! e) "/annotation") {:annotation "a"}))]
      [[:delete "/incident/{id}/annotation"] run-write
       (fn [e _] (req :delete (str "/incident/" (incident! e) "/annotation")))]])))

;; a fresh saved filter; its id
(defn- filter!
  [env]
  (get (POST env "/engine-rest/filter/create"
         {:resourceType "Task" :name (fresh env "f") :query {:name "no such task"}})
       "id"))

(defn- filter-rows
  []
  (concat
   [[[:get "/filter"] "AO" (fn [e _] (filter! e) (req :get "/filter"))]
    [[:get "/filter/count"] "AO" (fn [e _] (filter! e) (req :get "/filter/count"))]
    [[:post "/filter/create"] admin
     (fn [e _] (req :post "/filter/create" {:resourceType "Task" :name (fresh e "f") :query {}}))]
    [[:get "/filter/{id}"] "AO" (fn [e _] (req :get (str "/filter/" (filter! e))))]
    [[:put "/filter/{id}"] admin
     (fn [e _] (req :put (str "/filter/" (filter! e)) {:name "n" :query {}}))]
    [[:delete "/filter/{id}"] admin (fn [e _] (req :delete (str "/filter/" (filter! e))))]
    [[:options "/filter"] all (fn [_ _] (req :options "/filter")) :status-only]
    [[:options "/filter/{id}"] all (fn [e _] (req :options (str "/filter/" (filter! e)))) :status-only]]
   (for [method [:get :post]
         suffix ["/list" "/count" "/singleResult"]]
     [[method (str "/filter/{id}" suffix)] "AO"
      (fn [e _] (req method (str "/filter/" (filter! e) suffix) (when (= :post method) {})))
      :status-only])))

(def ^:private native-resources
  ;; [allowed, query for the list]; nil allowed: nothing writes these rows yet
  {"deployments" [dep-read] "definitions" [def-read] "runs" [run-read #(str "run-id=" (:pi %))] "steps" [run-read]
   "variables" [run-read] "tasks" [run-read] "incidents" [nil] "notes" [nil] "decisions" [nil]
   "jobs" [nil] "job-definitions" [nil] "batches" [nil]
   "users" [admin #(str "user-id=" (:user %))] "groups" [admin #(str "group-id=" (:group %))]
   "access-rules" [admin]})

(def ^:private id-keys
  {"deployments" "deployment-id" "definitions" "definition-id" "runs" "run-id" "steps" "step-id"
   "variables" "variable-id" "tasks" "task-id" "users" "user-id" "groups" "group-id"
   "access-rules" "access-rule-id"})

(defn- native-rows
  []
  (concat
   (for [[n [allowed query]] native-resources]
     (cond-> [[:get "/api/{resource}" n] (or allowed all)
              (fn [_ s] {:method :get :uri (str "/api/" n) :query (when query (query s))})]
       (nil? allowed) (conj :status-only)))
   (for [[n k] id-keys
         :let [[allowed query] (native-resources n)]]
     [[:get "/api/{resource}/{id}" n] allowed
      (fn [e s]
        (let [item (first (get (GET e (str "/api/" n) (when query (query s))) "items"))]
          {:method :get :uri (str "/api/" n "/" (get item k))}))])
   [[[:get "/api/deployments"] dep-read (fn [_ _] {:method :get :uri "/api/deployments"})]
    [[:post "/api/deployments"] "AD"
     (fn [e _] (assoc (multipart "/api/deployments"
                                 [["x.bpmn" (str/replace (models "inst") "diffInst" (fresh e "dep"))]])
                      :uri "/api/deployments"))]
    [[:get "/api/schema"] all (fn [_ _] {:method :get :uri "/api/schema"}) :status-only]
    [[:get "/api/status/live"] all (fn [_ _] {:method :get :uri "/api/status/live"}) :status-only]
    [[:get "/api/status/ready"] all (fn [_ _] {:method :get :uri "/api/status/ready"}) :status-only]
    [[:get "/api/status/seals"] "AO" (fn [_ _] {:method :get :uri "/api/status/seals"}) :status-only]
    [[:get "/api/status/import"] "AO" (fn [_ _] {:method :get :uri "/api/status/import"}) :status-only]
    [[:get "/api/files/{id}"] dep-read
     (fn [e s] {:method :get :uri (str "/api/files/" (get-in (GET e (str "/api/deployments/" (:dep s)))
                                                             ["resources" 0 "file-id"]))})]
    [[:get "/api/runs/{id}/events"] run-read
     (fn [_ s] {:method :get :uri (str "/api/runs/" (:pi s) "/events")})]
    [[:get "/api/{resource}" "external-tasks"] run-read
     (fn [e _] (external! e false) {:method :get :uri "/api/external-tasks"})]
    [[:get "/api/{resource}/{id}" "external-tasks"] run-read
     (fn [e _] {:method :get :uri (str "/api/external-tasks/" (:id (external! e false)))})]
    [[:get "/api/{resource}" "subscriptions"] run-read
     (fn [e _] (waiting! e "diff-ev-msg-start") {:method :get :uri "/api/subscriptions"})]
    [[:get "/api/{resource}/{id}" "subscriptions"] run-read
     (fn [e _]
       (waiting! e "diff-ev-msg-start")
       {:method :get
        :uri (str "/api/subscriptions/" (get-in (GET e "/api/subscriptions") ["items" 0 "subscription-id"]))})]
    [[:get "/api/status/cleanup"] all (fn [_ _] {:method :get :uri "/api/status/cleanup"}) :status-only]]
   (for [[path allowed query]
         [["run-durations" all "period-unit=month"]
          ["task-durations" all "period-unit=month"]
          ["task-counts" all "group-by=task-name"]
          ["candidate-group-task-counts" all nil]
          ["decision-statistics" all (str "definition-id=" (java.util.UUID/randomUUID))]
          ["definition-statistics" all nil]
          ["metrics" "AO" nil]]]
     [[:get (str "/api/reports/" path)] allowed
      (fn [e _] (instance! e) {:method :get :uri (str "/api/reports/" path) :query query})
      :status-only])
   [[[:get "/api/reports/step-statistics"] run-read
     (fn [e _] {:method :get :uri "/api/reports/step-statistics"
                :query (str "definition-id=" (last (str/split (:definition (definition! e)) #":")))})
     :status-only]
    [[:get "/api/reports/history-step-statistics"] run-read
     (fn [e _] {:method :get :uri "/api/reports/history-step-statistics"
                :query (str "definition-id=" (last (str/split (:definition (definition! e)) #":")))})
     :status-only]
    [[:get "/api/reports/incident-groups"] all
     (fn [_ _] {:method :get :uri "/api/reports/incident-groups"}) :status-only]
    [[:get "/api/reports/trends"] all
     (fn [_ _] {:method :get :uri "/api/reports/trends" :query "unit=day"}) :status-only]
    [[:get "/api/reports/run-percentiles"] all
     (fn [_ _] {:method :get :uri "/api/reports/run-percentiles"}) :status-only]
    [[:get "/api/reports/step-percentiles"] all
     (fn [_ _] {:method :get :uri "/api/reports/step-percentiles"
                :query (str "definition-id=" (java.util.UUID/randomUUID))}) :status-only]
    [[:get "/api/reports/step-heat"] all
     (fn [_ _] {:method :get :uri "/api/reports/step-heat"
                :query (str "definition-id=" (java.util.UUID/randomUUID))}) :status-only]
    [[:get "/api/reports/backlog"] all
     (fn [_ _] {:method :get :uri "/api/reports/backlog"}) :status-only]
    [[:get "/api/reports/decision-outcomes"] all
     (fn [_ _] {:method :get :uri "/api/reports/decision-outcomes"
                :query (str "definition-id=" (java.util.UUID/randomUUID))}) :status-only]
    [[:get "/api/reports/job-throughput"] all
     (fn [_ _] {:method :get :uri "/api/reports/job-throughput"}) :status-only]
    [[:get "/api/reports/migration-plan"] def-read
     (fn [e _]
       (let [u (last (str/split (:definition (definition! e)) #":"))]
         {:method :get :uri "/api/reports/migration-plan"
          :query (str "source-definition-id=" u "&target-definition-id=" u)}))
     :status-only]
    [[:get "/api/me"] all (fn [_ _] {:method :get :uri "/api/me"}) :status-only]
    [[:get "/api/definitions/{id}/diagram"] def-read
     (fn [e _] {:method :get
                :uri (str "/api/definitions/" (last (str/split (:definition (definition! e)) #":")) "/diagram")})
     :status-only]
    [[:get "/api/definitions/{id}/elements"] def-read
     (fn [e _] {:method :get
                :uri (str "/api/definitions/" (last (str/split (:definition (definition! e)) #":")) "/elements")})
     :status-only]
    [[:get "/api/definitions/{id}/xml"] def-read
     (fn [e _] {:method :get
                :uri (str "/api/definitions/" (last (str/split (:definition (definition! e)) #":")) "/xml")})
     :status-only]
    [[:get "/api/reports/cleanable"] all
     (fn [_ _] {:method :get :uri "/api/reports/cleanable" :query "kind=run"}) :status-only]
    [[:get "/api/reports/metrics/{name}/sum"] "AO"
     (fn [_ _] {:method :get :uri "/api/reports/metrics/process-instances/sum"}) :status-only]]))

(defn- batch-rows
  []
  (let [pd-id (fn [e] (get (admin! e {:method :get :uri "/engine-rest/process-definition/key/diffInst"}) "id"))
        instruction {:type "startBeforeActivity" :activityId "approve"}
        creating (fn [path allowed f & flags] (into [[:post path] allowed f] flags))]
    (concat
     (for [method [:get :post]
           suffix ["" "/count" "/statistics" "/statistics/count"]]
       [[method (str "/batch" suffix)] run-write
        (fn [e _] (batch! e) (req method (str "/batch" suffix)))])
     (for [method [:get :post]
           suffix ["" "/count"]]
       [[method (str "/history/batch" suffix)] run-write
        (fn [e _] (batch! e) (req method (str "/history/batch" suffix)))])
     [[[:get "/batch/{id}"] run-write (fn [e _] (req :get (str "/batch/" (batch! e))))]
      [[:put "/batch/{id}/suspended"] run-write
       (fn [e _] (req :put (str "/batch/" (batch! e) "/suspended") {:suspended true}))]
      [[:delete "/batch/{id}"] run-write (fn [e _] (req :delete (str "/batch/" (batch! e))))]
      [[:get "/history/batch/{id}"] run-write (fn [e _] (req :get (str "/history/batch/" (batch! e))))]
      [[:delete "/history/batch/{id}"] admin (fn [e _] (req :delete (str "/history/batch/" (batch! e))))]
      (creating "/process-instance/delete" run-write
                (fn [e _] (req :post "/process-instance/delete" {:processInstanceIds [(instance! e)]})))
      (creating "/process-instance/delete-historic-query-based" run-write
                (fn [e _] (req :post "/process-instance/delete-historic-query-based"
                               {:historicProcessInstanceQuery {:processInstanceId (instance! e)}})) :nothing-there)
      (creating "/process-instance/suspended-async" run-write
                (fn [e _] (req :post "/process-instance/suspended-async"
                               {:processInstanceIds [(instance! e)] :suspended true})))
      (creating "/process-instance/job-retries" run-write
                (fn [e _] (req :post "/process-instance/job-retries"
                               {:processInstances [(:pi (job! e false))] :retries 1})))
      (creating "/process-instance/job-retries-historic-query-based" run-write
                (fn [e _] (req :post "/process-instance/job-retries-historic-query-based"
                               {:historicProcessInstanceQuery {:processInstanceId (:pi (job! e false))}
                                :retries 1})) :nothing-there)
      (creating "/process-instance/variables-async" run-write
                (fn [e _] (req :post "/process-instance/variables-async"
                               {:processInstanceIds [(instance! e)] :variables {:x {:value 1}}})))
      (creating "/process-instance/message-async" run-write
                (fn [e _] (req :post "/process-instance/message-async"
                               {:messageName "none" :processInstanceIds [(instance! e)]})))
      (creating "/process-instance/{id}/modification-async" run-write
                (fn [e _] (req :post (str "/process-instance/" (instance! e) "/modification-async")
                               {:instructions [instruction]})))
      (creating "/modification/executeAsync" run-write
                (fn [e _] (req :post "/modification/executeAsync"
                               {:processDefinitionId (pd-id e) :processInstanceIds [(instance! e)]
                                :instructions [instruction]})))
      (creating "/migration/executeAsync" run-write
                (fn [e _] (let [pd (pd-id e)]
                            (req :post "/migration/executeAsync"
                                 {:migrationPlan {:sourceProcessDefinitionId pd :targetProcessDefinitionId pd
                                                  :instructions [{:sourceActivityIds ["approve"]
                                                                  :targetActivityIds ["approve"]}]}
                                  :processInstanceIds [(instance! e)]}))))
      (creating "/process-definition/{id}/restart-async" run-write
                (fn [e _] (req :post (str "/process-definition/" (pd-id e) "/restart-async")
                               {:processInstanceIds [(ended! e)] :instructions [instruction]})))
      (creating "/job/retries" run-write
                (fn [e _] (req :post "/job/retries" {:jobIds [(:id (job! e false))] :retries 1})))
      (creating "/external-task/retries-async" run-write
                (fn [e _] (req :post "/external-task/retries-async"
                               {:externalTaskIds [(:id (external! e false))] :retries 1})))
      (creating "/history/process-instance/delete" run-write
                (fn [e _] (req :post "/history/process-instance/delete" {:historicProcessInstanceIds [(ended! e)]})))
      (creating "/history/decision-instance/delete" run-write
                (fn [_ _] (req :post "/history/decision-instance/delete" {:historicDecisionInstanceIds ["x"]})))
      (creating "/history/process-instance/set-removal-time" run-write
                (fn [e _] (req :post "/history/process-instance/set-removal-time"
                               {:historicProcessInstanceIds [(ended! e)] :clearedRemovalTime true})) :nothing-there)
      (creating "/history/decision-instance/set-removal-time" run-write
                (fn [e s] (req :post "/history/decision-instance/set-removal-time"
                               {:historicDecisionInstanceIds [(decided! e s)]
                                :clearedRemovalTime true})) :nothing-there)
      (creating "/history/batch/set-removal-time" run-write
                (fn [e _] (req :post "/history/batch/set-removal-time"
                               {:historicBatchIds [(batch! e)] :clearedRemovalTime true})) :nothing-there)])))

(defn- operation-rows
  []
  (let [operation (fn [e] (ended! e)
                    (get (first (GET e "/engine-rest/history/user-operation")) "operationId"))
        history (fn [path allowed]
                  [[:get path] allowed
                   (fn [e _] (ended! e) (req :get path nil "reportType=duration&periodUnit=month"))])]
    [[[:get "/process-definition/statistics"] def-read (fn [_ _] (req :get "/process-definition/statistics"))]
     [[:get "/process-definition/{id}/static-called-process-definitions"] def-read
      (fn [_ s] (req :get (str "/process-definition/" (:pd s) "/static-called-process-definitions")))
      :status-only]
     [[:post "/deployment/{id}/redeploy"] "AD"
      (fn [e _] (req :post (str "/deployment/" (:deployment (definition! e)) "/redeploy") {}))]
     [[:get "/deployment/registered"] "AO" (fn [_ _] (req :get "/deployment/registered"))]
     [[:get "/schema/log"] "AO" (fn [_ _] (req :get "/schema/log"))]
     [[:post "/schema/log"] "AO" (fn [_ _] (req :post "/schema/log" {}))]
     [[:delete "/metrics/task-worker"] admin
      (fn [_ _] (req :delete "/metrics/task-worker" nil "date=2020-01-01T00:00:00.000%2B0000"))]
     [[:get "/identity/password-policy"] "" (fn [_ _] (req :get "/identity/password-policy"))]
     [[:post "/identity/password-policy"] "" (fn [_ _] (req :post "/identity/password-policy" {:password "x"}))]
     [[:get "/task/report/candidate-group-count"] run-read
      (fn [e _] (task! e) (req :get "/task/report/candidate-group-count"))]
     (history "/history/process-instance/report" run-read)
     (history "/history/task/report" run-read)
     [[:get "/history/decision-requirements-definition/{id}/statistics"] run-read
      (fn [e s]
        (admin! e (req :post (str "/decision-definition/" (:decision s) "/evaluate") {}))
        (req :get (str "/history/decision-requirements-definition/" (:requirements s) "/statistics")))]
     [[:put "/history/user-operation/{operationId}/set-annotation"] admin
      (fn [e _] (req :put (str "/history/user-operation/" (operation e) "/set-annotation") {:annotation "a"}))]
     [[:put "/history/user-operation/{operationId}/clear-annotation"] admin
      (fn [e _] (req :put (str "/history/user-operation/" (operation e) "/clear-annotation")))]
     [[:get "/history/variable-instance/{id}/data"] run-read
      (fn [_ s] (req :get (str "/history/variable-instance/" (:var s) "/data")))]
     [[:get "/history/detail/{id}/data"] run-read
      (fn [e s]
        (let [d (->> (GET e "/engine-rest/history/detail" (str "processInstanceId=" (:pi s)))
                     (some #(when (= "b" (get % "variableName")) (get % "id"))))]
          (req :get (str "/history/detail/" d "/data"))))]
     [[:delete "/job/{id}"] run-write (fn [e _] (req :delete (str "/job/" (:id (job! e false)))))]
     [[:post "/job/{id}/duedate/recalculate"] run-write
      (fn [e _] (req :post (str "/job/" (:id (timer-job! e)) "/duedate/recalculate")))]
     [[:post "/execution/{id}/signal"] run-write
      (fn [e _] (req :post (str "/execution/" (instance! e) "/signal") {}))]
     [[:post "/execution/{id}/create-incident"] run-write
      (fn [e _] (req :post (str "/execution/" (instance! e) "/create-incident") {:incidentType "x"}))]
     [[:get "/execution/{id}/messageSubscriptions/{name}"] run-read
      (fn [e _] (req :get (str "/execution/" (waiting! e "diff-ev-msg-start") "/messageSubscriptions/diff-ev-msg")))]
     [[:post "/execution/{id}/messageSubscriptions/{name}/trigger"] run-write
      (fn [e _] (req :post (str "/execution/" (waiting! e "diff-ev-msg-start")
                                "/messageSubscriptions/diff-ev-msg/trigger") {}))]]))

(defn- matrix
  []
  (vec (concat (operation-rows) (definition-rows) (decision-rows) (tenant-rows) (runtime-rows) (deployment-rows) (identity-rows)
               (command-rows) (native-rows) (history-rows) (external-rows) (job-rows) (task-rows) (filter-rows) (batch-rows))))

(defn- empty-result?
  [body]
  (or (= [] body)
      (and (map? body) (or (= {"count" 0} body) (= [] (get body "items")) (= [] (get body "groups")) (= [] (get body "tasks"))))))

(defn- outcome
  [{:keys [status body] :as resp} flags]
  (cond
    (contains? #{403 404 406} status) :denied
    (and (contains? flags :nothing-there) (contains? #{400 500} status)) :denied
    (and (= 200 status) (empty-result? body) (not (contains? flags :status-only))) :denied
    (< status 300) :allowed
    :else resp))

(defn- mismatches
  [env method]
  (let [shared (shared! env)]
    (vec
     (for [[label allowed request & flags] (matrix)
           role "AODWUV"
           :let [r (request env shared)
                 [h headers] (credentials env method role)
                 got (outcome (send! h headers r) (set flags))
                 want (if (str/index-of allowed role) :allowed :denied)]
           :when (not= want got)]
       [label (roles role) got]))))

(deftest every-route-has-an-entry
  (with-env :h2
    (fn [{:keys [deps]}]
      (let [declared (for [[template data] (r/routes (routes/router deps))
                           m [:get :post :put :delete :options :patch :head]
                           :when (contains? data m)]
                       [m template])
            strip #(str/replace % #"^/engine-rest(/engine/default)?" "")
            labels (map first (matrix))
            commanded (set (for [[m c] labels :when (= :command m)] c))
            exercised (cond-> (set (for [[m t] labels :when (not= :command m)] [m t]))
                        (seq commanded) (conj [:post "/api/commands"]))]
        (is (< 100 (count declared)))
        (testing "policy"
          (is (= [] (vec (remove (fn [[m t]] (authz/entry t m)) declared)))))
        (testing "every command is in the matrix"
          (is (= #{} (set/difference (set (map #(subs (str %) 1) commands/types)) commanded))))
        (testing "role matrix below"
          (is (= #{} (set/difference (set (map (fn [[m t]] [m (strip t)]) declared))
                                     exercised))))))))

(deftest a-route-without-an-entry-is-refused
  (with-env :h2
    (fn [{:keys [deps identity] :as env}]
      (let [h (routes/handler
               (assoc deps
                      :auth (auth/authenticator {:auth/mode :direct :auth/basic {:enabled? true}}
                                                (accounts identity))
                      :extra-routes [["/unlisted" {:get {:handler (fn [_] {:status 200})}}]]))]
        (is (= 403 (:status (send! h (second (credentials env :basic \A))
                                   {:method :get :uri "/unlisted"}))))))))

(deftest role-matrix
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-env kind
        (fn [env]
          ;; PostgreSQL differs in the queries, not in authentication
          (doseq [method (if (= :h2 kind) [:basic :oidc :upstream] [:basic])]
            (testing (name method)
              (is (= [] (mismatches env method))))))))))

(deftest forbidden-body
  (with-env :h2
    (fn [env]
      (let [[h headers] (credentials env :basic \V)]
        (shared! env)
        (is (= {:status 403
                :body {"type" "AuthorizationException"
                       "message" "The user with id 'basic-V' does not have 'CREATE' permission on resource 'User'."
                       "code" 0 "userId" "basic-V" "resourceName" "User" "resourceId" nil
                       "permissionName" "CREATE"
                       "missingAuthorizations" [{"permissionName" "CREATE" "resourceName" "User"
                                                 "resourceId" nil}]}}
               (send! h headers (req :post "/user/create" {:profile {:id "x"}}))))
        (let [r (send! h headers (req :delete (str "/process-instance/" (instance! env))))]
          (is (= 403 (:status r)))
          (is (str/starts-with? (get-in r [:body "message"])
                                "The user with id 'basic-V' does not have one of the following permissions: 'DELETE' permission on resource ")))
        (let [r (send! h headers {:method :post :uri "/api/commands"
                                  :body {:command "user/delete" :user-id "x"}})]
          (is (= [403 "authorization/denied"] [(:status r) (get-in r [:body "error"])])))))))

(deftest changes-apply-to-the-next-request
  (with-env :h2
    (fn [{:keys [direct identity] :as env}]
      (shared! env)
      (let [as (fn [password]
                 (:status (send! direct {"authorization" (auth-support/basic "basic-V" password)}
                                 (req :get "/process-instance/count"))))
            visible #(get (:body (send! direct {"authorization" (auth-support/basic "basic-V" %)}
                                        (req :get "/process-instance/count")))
                          "count")]
        (is (pos? (visible "pw")))
        (identity/remove-membership! identity "basic-V" "wf-viewer")
        (is (zero? (visible "pw")))
        (identity/add-membership! identity "basic-V" "wf-viewer")
        (is (pos? (visible "pw")))
        (admin! env (req :put "/user/basic-V/credentials"
                         {:password "new" :authenticatedUserPassword "pw"}))
        ;; in this order: a failure delays the account's next attempt
        (is (= 200 (as "new")))
        (is (= 401 (as "pw")))))))

(deftest spoofed-identity-headers
  (with-env :h2
    (fn [{:keys [direct upstream]}]
      (let [claimed {"x-user" "basic-A" "x-groups" "wf-admin"}
            users (req :get "/user")]
        (is (= 401 (:status (send! direct claimed users))))
        (is (= 401 (:status (send! upstream claimed users))))
        (is (= 401 (:status (send! upstream (assoc claimed "x-proof" "wrong") users))))
        (testing "a real caller's headers are ignored in direct mode"
          (is (= 403 (:status (send! direct (assoc claimed "authorization"
                                                   (auth-support/basic "basic-V" "pw"))
                                     (req :post "/user/create" {:profile {:id "x"}}))))))))))

(deftest worker-cannot-change-runs
  (with-env :h2
    (fn [{:keys [identity]}]
      (is (= [{:resource-type 8 :resource-id "*" :permissions #{:work-external-task}}]
             (mapv #(select-keys % [:resource-type :resource-id :permissions])
                   (identity/rules identity "nobody" ["wf-worker"])))))))
