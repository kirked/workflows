;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.http.routes-test
  (:require [charred.api :as json]
            [clojure.test :refer [deftest is testing]]
            [wf.http.errors :as errors]
            [wf.http.routes :as routes]))

(defn- call
  [h method uri & [body]]
  (let [resp (h (cond-> {:request-method method :uri uri :headers {}}
                  body (-> (assoc :body (java.io.ByteArrayInputStream. (.getBytes ^String body))
                                  :headers {"content-type" "application/json"}))))]
    (cond-> resp
      (string? (:body resp)) (update :body json/read-json))))

(deftest status
  (let [ready (atom true)
        h     (routes/handler {:ready? #(deref ready)})]
    (is (= {"status" "UP"} (:body (call h :get "/api/status/live"))))
    (is (= 200 (:status (call h :get "/api/status/ready"))))
    (reset! ready false)
    (let [r (call h :get "/api/status/ready")]
      (is (= 503 (:status r)))
      (is (= {"status" "DOWN"} (:body r))))
    (is (= 200 (:status (call h :get "/api/status/live"))))))

(deftest camunda-shapes
  (let [h (routes/handler {:compat? true})]
    (doseq [prefix ["/engine-rest" "/engine-rest/engine/default"]]
      (testing prefix
        (let [r (call h :get (str prefix "/version"))]
          (is (= 200 (:status r)))
          (is (= "application/json" (get-in r [:headers "Content-Type"])))
          (is (= {"version" "7.24.0"} (:body r))))
        (is (= [{"name" "default"}] (:body (call h :get (str prefix "/engine")))))))))

(deftest compat-api-is-optional
  (doseq [h [(routes/handler {}) (routes/handler {:compat? false})]]
    (is (= 404 (:status (call h :get "/engine-rest/version"))))
    (is (= 404 (:status (call h :get "/engine-rest/engine/default/engine"))))
    (is (= 200 (:status (call h :get "/api/status/live"))))))

(deftest error-format
  (let [h (routes/handler {:compat? true
                           :extra-routes
                           [["/boom" {:get {:handler (fn [_] (throw (errors/http-error 404 "NotFoundException" "gone" 7)))}}]
                            ["/crash" {:get {:handler (fn [_] (throw (RuntimeException. "secret")))}}]
                            ["/in" {:post {:parameters {:body [:map [:n :int]]}
                                           :handler    (fn [_] {:status 200 :body {:ok true}})}}]]})]
    (is (= {"type" "NotFoundException" "message" "gone" "code" 7}
           (:body (call h :get "/boom"))))
    (is (= 404 (:status (call h :get "/boom"))))
    (let [r (call h :get "/crash")]
      (is (= 500 (:status r)))
      (is (= "RestException" (get-in r [:body "type"])))
      (is (not (re-find #"secret" (pr-str (:body r))))))
    (let [r (call h :get "/nope")]
      (is (= 404 (:status r)))
      (is (= #{"type" "message" "code"} (set (keys (:body r))))))
    (is (= 405 (:status (call h :post "/engine-rest/version"))))
    (is (= 200 (:status (call h :post "/in" "{\"n\":1}"))))
    (let [r (call h :post "/in" "{\"n\":\"x\"}")]
      (is (= 400 (:status r)))
      (is (= "InvalidRequestException" (get-in r [:body "type"]))))
    (is (= 400 (:status (call h :post "/in" "{oops"))))))

(deftest hardening
  (let [h (routes/handler {:max-body-bytes 8
                           :extra-routes [["/in" {:post {:handler (fn [_] {:status 200 :body {:ok true}})}}]]})]
    (testing "every response is marked as not to be sniffed"
      (doseq [r [(call h :get "/api/status/live") (call h :get "/nope") (call h :get "/boom")]]
        (is (= "nosniff" (get-in r [:headers "X-Content-Type-Options"])))))
    (testing "the body limit applies to both APIs"
      (is (= 413 (:status (call h :post "/in" "{\"n\":12345678}"))))
      (is (= 200 (:status (call h :post "/in" "{\"n\":1}")))))))
