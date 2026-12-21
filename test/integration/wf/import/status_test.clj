;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.import.status-test
  "GET /api/status/import and the history controls (pause, resume, plan) on H2 and, with Docker,
   PostgreSQL. Who may read the route is in the matrix of wf.http.authz-test."
  (:require [charred.api :as json]
            [clojure.test :refer [deftest is testing]]
            [wf.http.routes :as routes]
            [wf.import.history :as hist]
            [wf.import.items :as items]
            [wf.projection :as proj]
            [wf.service.command :as cmd]
            [wf.service.deploy :as deploy]
            [wf.store.datasource :as datasource]
            [wf.store.migrate :as migrate]
            [wf.store.test-db :as test-db])
  (:import (java.io ByteArrayInputStream)
           (java.time Instant)))

(defn- with-target
  [kind f]
  (let [[cfg stop] (test-db/fresh-db kind)]
    (try
      (with-open [admin (datasource/open cfg)]
        (migrate/migrate! kind admin)
        (with-open [ds (datasource/open (assoc cfg :db/pool {:max-size 4}))]
          (let [command (cmd/service {:ds ds :kind kind :project! proj/project!
                                      :load-model (deploy/model-loader kind)})
                dsvc (deploy/service {:ds ds :kind kind :command command})]
            (f {:ds ds :kind kind :handler (routes/handler {:deploy dsvc})}))))
      (finally (stop)))))

(defn- status
  [{:keys [handler]}]
  (let [r (handler {:request-method :get :uri "/api/status/import" :scheme :http
                    :server-name "localhost" :server-port 80 :headers {}
                    :body (ByteArrayInputStream. (byte-array 0))})
        b (:body r)]
    [(:status r) (json/read-json (if (string? b) b (slurp b)) :key-fn keyword)]))

(deftest status-and-controls
  (doseq [kind (test-db/kinds)]
    (testing (name kind)
      (with-target kind
        (fn [{:keys [ds] :as env}]
          (let [cfg {:ds ds :kind kind}
                sel (hist/parse-selection "{:history [{:state :finished}] :rate {:rows-per-second 10}}")]
            (testing "nothing imported yet"
              (let [[st body] (status env)]
                (is (= 200 st))
                (is (nil? (:import body)))
                (is (nil? (:history body)))
                (is (empty? (:items body)))))
            (testing "a planned selection is pending, and is read back"
              (hist/plan! cfg sel)
              (let [[_ body] (status env)]
                (is (= "pending" (get-in body [:history :status])))
                (is (= 10 (get-in body [:history :selection :rate :rows-per-second])))))
            (testing "pause and resume show"
              (hist/pause! cfg)
              (is (true? (get-in (second (status env)) [:history :paused])))
              (hist/resume! cfg)
              (is (false? (get-in (second (status env)) [:history :paused]))))
            (testing "per root rows are counted by status"
              (items/put! {:ds ds :kind kind} ds :history "r1" {:status :done :now (Instant/now)})
              (items/put! {:ds ds :kind kind} ds :history "r2" {:status :skipped :reason "x"})
              (let [[_ body] (status env)]
                (is (= {:done 1 :skipped 1} (get-in body [:history :counts])))
                (is (= {:done 1 :skipped 1} (get-in body [:items :history])))))))))))
