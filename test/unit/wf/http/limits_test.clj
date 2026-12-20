(ns wf.http.limits-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.http.limits :as limits])
  (:import (java.io ByteArrayInputStream)))

(defn- request [uri n declared]
  (cond-> {:uri uri :request-method :post :headers {}
           :body (ByteArrayInputStream. (byte-array n))}
    declared (assoc-in [:headers "content-length"] (str declared))))

(def ^:private echo
  (limits/wrap (fn [req] {:status 200 :body (count (slurp (:body req)))}) 10))

(deftest declared-length
  (testing "within the limit"
    (is (= 200 (:status (echo (request "/engine-rest/x" 10 10))))))
  (testing "over the limit is refused before reading, in the format of each API"
    (let [r (echo (request "/engine-rest/x" 11 11))]
      (is (= 413 (:status r)))
      (is (= "InvalidRequestException" (get-in r [:body :type]))))
    (let [r (echo (request "/api/commands" 11 11))]
      (is (= 413 (:status r)))
      (is (re-find #"too-large" (:body r))))))

(deftest undeclared-length
  (testing "a stream that passes the limit fails"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exceeds 10 bytes" (echo (request "/x" 11 nil)))))
  (testing "a lying length does not help"
    (is (thrown? clojure.lang.ExceptionInfo (echo (request "/x" 11 1)))))
  (testing "at the limit"
    (is (= 10 (:body (echo (request "/x" 10 nil)))))))
