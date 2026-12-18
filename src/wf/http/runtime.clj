(ns wf.http.runtime
  "Mounts the definition, process instance, execution, task and variable resources under an
  engine prefix."
  (:require [ring.middleware.params :as params]
            [wf.http.cleanup :as cleanup-routes]
            [wf.http.decisions :as decisions]
            [wf.http.definitions :as definitions]
            [wf.http.dto :as dto]
            [wf.http.executions :as executions]
            [wf.http.filters :as filters]
            [wf.http.history :as history]
            [wf.http.historylog :as historylog]
            [wf.http.instances :as instances]
            [wf.http.metrics :as metrics]
            [wf.http.notes :as notes]
            [wf.http.tasks :as tasks]
            [wf.http.variables :as variables]
            [wf.query :as q]
            [wf.service.cleanup :as cleanup]
            [wf.service.definition :as definition]
            [wf.service.history :as history-service]
            [wf.service.identity :as identity]
            [wf.service.instance :as instance]))

(defn routes
  "Reitit route data below `prefix`; `svc` needs :ds :kind :command."
  [{:keys [kind] :as svc} prefix]
  (let [cfg (select-keys svc [:ds :kind :command :history-mode :history-ttl])
        svc (assoc cfg
                   :identity (identity/service (select-keys svc [:ds :kind]))
                   :engine (q/engine kind)
                   :definitions (definition/service cfg)
                   :history (history-service/service cfg)
                   :cleanup (cleanup/service {:history (history-service/service cfg) :ttl (:history-ttl svc)})
                   :instances (instance/service cfg))]
    [prefix {:middleware [dto/wrap-errors params/wrap-params]}
     (definitions/routes svc prefix)
     (decisions/routes svc)
     (decisions/requirements-routes svc)
     (instances/routes svc (concat (variables/scope-routes svc :instance "/variables")
                                   (notes/instance-routes svc)))
     (executions/routes svc (variables/scope-routes svc :execution "/localVariables"))
     (tasks/routes svc (concat (variables/scope-routes svc :task "/variables")
                               (variables/scope-routes svc :task-local "/localVariables")
                               (notes/task-routes svc)))
     (variables/instance-routes svc)
     (into ["/history"] (concat (history/routes svc) (historylog/routes svc) (cleanup-routes/routes svc)
                                  (metrics/history-routes svc)))
     (into [""] (metrics/routes svc))
     (filters/routes svc prefix)]))
