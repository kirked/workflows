;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.importstatus
  "GET /api/status/import: progress of the import from Camunda 7 (DESIGN 11), from wf.import_items."
  (:require [wf.http.format :as fmt]
            [wf.import.history :as history]
            [wf.import.items :as items]))

(defn status
  "{:import {:status :updated-at :data} :history progress-or-nil :items {kind {status n}}}; :import
   is nil before any import and :history before any selection (wf.import.history/progress)."
  [{:keys [ds kind]}]
  (let [svc {:ds ds :kind kind}
        main (items/get-item svc ds :import "camunda7")]
    {:import (when main (select-keys main [:status :updated-at :data]))
     :history (history/progress svc)
     :items (items/counts svc ds)}))

(defn routes
  "Route data; `deploy` is the deployment service (it carries :ds and :kind)."
  [deploy]
  [["/api/status/import" {:get {:handler (fn [req] (fmt/response req 200 (status deploy)))}}]])
