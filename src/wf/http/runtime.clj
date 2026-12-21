;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.runtime
  "Mounts the definition, process instance, execution, task and variable resources under an
   engine prefix."
  (:require [ring.middleware.params :as params]
            [wf.http.batch :as batch]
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
            [wf.http.migration :as migration]
            [wf.http.modification :as modification]
            [wf.http.notes :as notes]
            [wf.http.reports :as reports]
            [wf.http.system :as system]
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
     ;; before /process-instance/{id}, which would take its static siblings
     (into [""] (batch/routes svc))
     (instances/routes svc (concat (variables/scope-routes svc :instance "/variables")
                                   (notes/instance-routes svc)))
     (modification/routes svc)
     (migration/routes svc)
     (executions/routes svc (variables/scope-routes svc :execution "/localVariables"))
     (tasks/routes svc (concat (variables/scope-routes svc :task "/variables")
                               (variables/scope-routes svc :task-local "/localVariables")
                               (notes/task-routes svc)))
     (variables/instance-routes svc)
     (into ["/history"] (concat (reports/routes svc) (cleanup-routes/routes svc) (batch/history-routes svc) (history/routes svc) (historylog/routes svc)
                                (metrics/history-routes svc)))
     (into [""] (metrics/routes svc))
     (into [""] (system/routes svc))
     (filters/routes svc prefix)]))
