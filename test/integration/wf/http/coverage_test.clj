;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.coverage-test
  "Phase 10 exit: every operation of the Camunda 7.24 OpenAPI document against the mounted routes.
   Derivation of D8.1 (399 operations): operations tagged Tenant or Telemetry are not provided (17,
   with the OPTIONS operations); the 15 start form operations (path contains form-variables,
   rendered-form, startForm, deployed-start-form or submit-form under /process-definition) and
   the 5 task form operations (/task/{id}/{form,deployed-form,rendered-form,form-variables,
   submit-form}) are deferred (20); everything else is the MVP (362). The table is kept in
   test/integration/wf/http/api-coverage.tsv; regenerate with (write-table!)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [reitit.core :as r]
            [wf.http.routes :as routes]
            [wf.openapi :as openapi]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.service.identity :as identity]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db]))

(def table-file "test/integration/wf/http/api-coverage.tsv")

(def ^:private doc (delay (openapi/read-doc)))

(defn- shape
  [p]
  (-> p (str/replace #"\{[^}]+\}" "{}") (str/replace #":[A-Za-z-]+" "{}")))

(defn- form?
  [tag path]
  (or (and (= tag "Process Definition")
           (re-find #"/(form-variables|rendered-form|startForm|deployed-start-form|submit-form)$" path))
      (and (= tag "Task")
           (re-find #"^/task/\{id\}/(form|deployed-form|rendered-form|form-variables|submit-form)$" path))))

(defn operations
  "[{:id :method :path :group}] in id order; :group is :mvp, :deferred or :not-provided."
  []
  (sort-by :id
           (for [[path item] (get @doc "paths")
                 [method op] item
                 :when (map? op)
                 :let [tag (first (get op "tags"))]]
             {:id (get op "operationId") :method (keyword method) :path path
              :group (cond (#{"Tenant" "Telemetry"} tag) :not-provided
                           (form? tag path) :deferred
                           :else :mvp)})))

(defn- mounted
  [router]
  (into #{}
        (for [[path data] (r/routes router)
              m (keys data) :when (#{:get :post :put :delete :options :head :patch} m)
              :let [p (some #(when (str/starts-with? path %) (subs path (count %)))
                            ["/engine-rest/engine/default" "/engine-rest"])]
              :when p]
          [m (shape p)])))

(defn table
  "[{:id :method :path :group :status}]; status is :implemented, :deferred, :not-provided or :missing."
  [router]
  (let [have (mounted router)]
    (for [{:keys [group method path] :as op} (operations)]
      (assoc op :status (case group
                          :mvp (if (have [method (shape path)]) :implemented :missing)
                          :deferred :deferred
                          :not-provided :not-provided)))))

(defn with-router
  [f]
  (let [[cfg stop] (test-db/fresh-db :h2)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! :h2 admin)
        (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 4}))]
          (let [command (cmd/service {:ds ds :kind :h2 :project! proj/project!
                                      :load-model (deploy/model-loader :h2)})
                deps {:compat? true
                      :deploy (deploy/service {:ds ds :kind :h2 :command command})
                      :identity (identity/service {:ds ds :kind :h2})}]
            (f (routes/router deps)))))
      (finally (stop)))))

(defn- render
  [rows]
  (str "operation\tmethod\tpath\tstatus\n"
       (str/join (for [{:keys [id method path status]} rows]
                   (str id "\t" (str/upper-case (name method)) "\t" path "\t" (name status) "\n")))))

(defn write-table!
  []
  (with-router #(spit table-file (render (table %)))))

(deftest every-mvp-operation-is-mounted
  (with-router
    (fn [router]
      (let [rows (table router)
            by (frequencies (map :status rows))]
        (is (= 399 (count rows)))
        (is (= [] (map :id (filter #(= :missing (:status %)) rows))) "MVP operations without a route")
        (is (= {:implemented 362 :deferred 20 :not-provided 17} by))
        (testing "the committed table is current"
          (is (= (render rows) (slurp (io/file table-file))) "run (wf.http.coverage-test/write-table!)"))))))
