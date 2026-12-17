(ns wf.http.runtime
  "Mounts the definition, process instance, execution and variable resources under an engine
  prefix."
  (:require [ring.middleware.params :as params]
            [wf.http.decisions :as decisions]
            [wf.http.definitions :as definitions]
            [wf.http.dto :as dto]
            [wf.http.executions :as executions]
            [wf.http.instances :as instances]
            [wf.http.variables :as variables]
            [wf.query :as q]
            [wf.service.definition :as definition]
            [wf.service.instance :as instance]))

(defn routes
  "Reitit route data below `prefix`; `svc` needs :ds :kind :command."
  [{:keys [kind] :as svc} prefix]
  (let [cfg (select-keys svc [:ds :kind :command])
        svc (assoc cfg
                   :engine (q/engine kind)
                   :definitions (definition/service cfg)
                   :instances (instance/service cfg))]
    [prefix {:middleware [dto/wrap-errors params/wrap-params]}
     (definitions/routes svc prefix)
     (decisions/routes svc)
     (decisions/requirements-routes svc)
     (instances/routes svc (variables/scope-routes svc :instance "/variables"))
     (executions/routes svc (variables/scope-routes svc :execution "/localVariables"))
     (variables/instance-routes svc)]))
