(ns wf.http.importstatus
  "GET /api/status/import: progress of the import from Camunda 7 (DESIGN 11), from wf.import_items."
  (:require [wf.http.format :as fmt]
            [wf.import.items :as items]))

(defn status
  "{:import {:status :updated-at :data} :items {kind {status n}}}; :import is nil before any import."
  [{:keys [ds kind]}]
  (let [svc {:ds ds :kind kind}
        main (items/get-item svc ds :import "camunda7")]
    {:import (when main (select-keys main [:status :updated-at :data]))
     :items (items/counts svc ds)}))

(defn routes
  "Route data; `deploy` is the deployment service (it carries :ds and :kind)."
  [deploy]
  [["/api/status/import" {:get {:handler (fn [req] (fmt/response req 200 (status deploy)))}}]])
