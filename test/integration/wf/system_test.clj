;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.system-test
  (:require [charred.api :as json]
            [clojure.test :refer [deftest is]]
            [wf.service.identity :as identity]
            [wf.system :as system])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers)
           (java.util Base64)))

(defn- get-url
  [port path & [credentials]]
  (let [b    (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
        _    (when credentials
               (.header b "Authorization"
                        (str "Basic " (.encodeToString (Base64/getEncoder) (.getBytes ^String credentials)))))
        resp (.send (HttpClient/newHttpClient) (.build b) (HttpResponse$BodyHandlers/ofString))]
    [(.statusCode resp) (some-> (not-empty (.body resp)) json/read-json)]))

(deftest local-profile-serves-camunda-endpoints
  (let [port (system/start {:profile :local :http {:port 0 :compat? true}})]
    (try
      (is (pos? port))
      (is (= 401 (first (get-url port "/engine-rest/version"))))
      (is (= 401 (first (get-url port "/engine-rest/engine"))))
      (is (= [200 {"status" "UP"}] (get-url port "/api/status/live")))
      (is (= [200 {"status" "UP"}] (get-url port "/api/status/ready")))
      (identity/create-user! (identity/service {:ds @#'system/datasource :kind :h2})
                             {:user-id "ann" :password "correct-horse-battery"})
      (is (= [200 {"version" "7.24.0"}]
             (get-url port "/engine-rest/version" "ann:correct-horse-battery")))
      (is (= 401 (first (get-url port "/engine-rest/version" "ann:nope"))))
      (finally (system/stop)))))
