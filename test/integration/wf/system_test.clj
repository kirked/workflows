(ns wf.system-test
  (:require [charred.api :as json]
            [clojure.test :refer [deftest is]]
            [wf.system :as system])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers)))

(defn- get-url [port path]
  (let [req  (.build (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path))))
        resp (.send (HttpClient/newHttpClient) req (HttpResponse$BodyHandlers/ofString))]
    [(.statusCode resp) (json/read-json (.body resp))]))

(deftest local-profile-serves-camunda-endpoints
  (let [port (system/start {:profile :local :http {:port 0}})]
    (try
      (is (pos? port))
      (is (= [200 {"version" "7.24.0"}] (get-url port "/engine-rest/version")))
      (is (= [200 [{"name" "default"}]] (get-url port "/engine-rest/engine")))
      (is (= [200 {"status" "UP"}] (get-url port "/api/status/ready")))
      (finally (system/stop)))))
