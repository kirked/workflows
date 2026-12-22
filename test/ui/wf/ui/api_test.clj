;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.api-test
  (:require [charred.api :as json]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [wf.http.jetty :as jetty]
            [wf.ui.api :as api])
  (:import (java.io ByteArrayInputStream)
           (java.time Instant)))

(defn- core
  "A stand-in for the core: echoes the request, or answers by path."
  [{:keys [uri request-method query-string headers body]}]
  (case uri
    "/api/slow" (do (Thread/sleep 500) {:status 200})
    "/api/missing" {:status 404 :headers {"Content-Type" "application/edn"}
                    :body (pr-str {:error :not-found :message "No such run"})}
    "/api/denied" {:status 401}
    "/api/broken" {:status 500 :headers {"Content-Type" "application/json"}
                   :body (json/write-json-str {"message" "boom"})}
    "/api/garbled" {:status 200 :headers {"Content-Type" "application/edn"} :body "{:a"}
    "/api/moved" {:status 302 :headers {"Location" "/api/echo"}}
    "/api/binary" {:status 200 :headers {"Content-Type" "application/octet-stream"}
                   :body (ByteArrayInputStream. (byte-array [1 2 3]))}
    {:status 200
     :headers {"Content-Type" "application/edn; charset=utf-8"}
     :body (pr-str {:method request-method
                    :query query-string
                    :accept (get headers "accept")
                    :auth (get headers "authorization")
                    :at (java.util.Date. 0)
                    :body (some-> body slurp edn/read-string)})}))

(defn- check
  [call]
  (testing "request and response"
    (let [{:keys [status body] :as resp} (call {:method :post
                                                :path "/api/echo"
                                                :query {:state [:a :b] :q "x &y" :none nil}
                                                :headers {"Authorization" "Basic x"}
                                                :body {:n 1}})]
      (is (= 200 status))
      (is (not (:error resp)))
      (is (= {:method :post :query "state=a&state=b&q=x+%26y" :accept "application/edn"
              :auth "Basic x" :at (Instant/parse "1970-01-01T00:00:00Z") :body {:n 1}}
             body))))
  (testing "failures"
    (is (= [404 :not-found "No such run"]
           ((juxt :status :error :message) (call {:method :get :path "/api/missing"}))))
    (is (= [401 :unauthenticated] ((juxt :status :error) (call {:method :get :path "/api/denied"}))))
    (is (= [500 :failed "boom"] ((juxt :status :error :message) (call {:method :get :path "/api/broken"}))))
    (is (= :failed (:error (call {:method :get :path "/api/garbled"}))))
    (is (= 302 (:status (call {:method :get :path "/api/moved"})))))
  (testing "other content stays bytes"
    (is (= [1 2 3] (vec (:body (call {:method :get :path "/api/binary"}))))))
  (testing "only API paths"
    (doseq [path ["/engine-rest/x" "/api/../engine-rest" "/api/a?b=1" "api/x" nil]]
      (is (thrown? Exception (call {:method :get :path path})) (str path)))))

(deftest in-memory
  (check (api/in-memory core))
  (is (= :failed (:error ((api/in-memory (fn [_] (throw (ex-info "x" {})))) {:method :get :path "/api/x"})))))

(deftest over-http
  (let [stop (jetty/start core {:host "127.0.0.1" :port 0})
        url (str "http://127.0.0.1:" (:port (meta stop)))]
    (try
      (check (api/http {:url (str url "/")}))
      (testing "a slow server"
        (is (= :unreachable
               (:error ((api/http {:url url :timeout-ms 100}) {:method :get :path "/api/slow"})))))
      (finally (stop))))
  (testing "no server"
    (let [resp ((api/http {:url "http://127.0.0.1:1" :timeout-ms 2000}) {:method :get :path "/api/x"})]
      (is (= :unreachable (:error resp)))
      (is (nil? (:status resp))))))
