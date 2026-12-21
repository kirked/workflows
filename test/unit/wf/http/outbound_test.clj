;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.http.outbound-test
  (:require [clojure.test :refer [deftest is testing]]
            [wf.connectors :as c]
            [wf.http.outbound :as outbound])
  (:import (clojure.lang ExceptionInfo)
           (java.io IOException)
           (java.net InetAddress ServerSocket)))

(def ^:private loopback (InetAddress/getByName "127.0.0.1"))

(defn- serve
  "Runs (handle socket) on a thread per connection. Returns {:port :url :count :stop}."
  [handle]
  (let [ss (ServerSocket. 0 50 loopback)
        socks (atom [])
        release (promise)
        acceptor (Thread.
                  ^Runnable
                  (fn []
                    (try (loop []
                           (let [s (.accept ss)
                                 t (Thread. ^Runnable #(try (handle s release) (catch Exception _ nil)))]
                             (swap! socks conj s)
                             (.setDaemon t true)
                             (.start t))
                           (recur))
                         (catch IOException _ nil))))]
    (.setDaemon acceptor true)
    (.start acceptor)
    {:port (.getLocalPort ss)
     :url (str "http://127.0.0.1:" (.getLocalPort ss) "/")
     :count #(count @socks)
     :stop (fn []
             (deliver release true)
             (.close ss)
             (doseq [s @socks] (try (.close ^java.net.Socket s) (catch IOException _ nil))))}))

(defn- read-head
  [sock]
  (let [in (.getInputStream ^java.net.Socket sock)]
    (loop [tail ""]
      (when-not (.endsWith tail "\r\n\r\n")
        (let [b (.read in)]
          (when-not (neg? b)
            (recur (let [t (str tail (char b))] (subs t (max 0 (- (count t) 4)))))))))))

(defn- reply
  "Handler: reads the request head, writes wire, closes."
  [wire]
  (fn [^java.net.Socket sock _]
    (read-head sock)
    (let [out (.getOutputStream sock)]
      (.write out (.getBytes ^String wire "ISO-8859-1"))
      (.flush out))
    (.close sock)))

(defn- hang
  "Handler: accepts and neither reads nor answers."
  [_ release]
  (deref release 20000 nil))

(defmacro with-server [[sym handler] & body]
  `(let [~sym (serve ~handler)]
     (try ~@body (finally ((:stop ~sym))))))

(defn- req
  [url opts]
  (outbound/request (merge {:method :get :url url :timeout-ms 2000 :max-bytes 100000
                            :block-private? false}
                           opts)))

(defn- failure
  "The message of an :outbound/failed exception thrown by f, else nil."
  [f]
  (try (f) nil
       (catch ExceptionInfo e
         (when (= :outbound/failed (:type (ex-data e))) (ex-message e)))))

(defn- ms-of
  [f]
  (let [t0 (System/nanoTime)]
    (f)
    (quot (- (System/nanoTime) t0) 1000000)))

(deftest method-validation
  (with-server [s (reply "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")]
    (testing "hostile or unlisted methods are refused before any connection"
      (doseq [m ["GET\r\nX-Injected: 1" "GE T" "GET /x HTTP/1.1\r\n\r\nGET" "" "TRACE" "CONNECT"
                 "G\u0000ET" nil 42]]
        (is (some? (failure #(req (:url s) {:method m}))) (pr-str m)))
      (is (zero? ((:count s)))))
    (testing "allowed methods, any case"
      (is (= "ok" (:body (req (:url s) {:method "get"}))))
      (is (= 200 (:status (req (:url s) {:method :Post :body "x"})))))))

(deftest connector-rejects-invalid-methods
  (let [conn (c/connectors {:http {:block-private? false}})]
    (doseq [m ["GET\r\nX: 1" "GE T" "TRACE" "G\tET"]]
      (is (thrown-with-msg? ExceptionInfo #"method is invalid"
                            (c/call conn {:id "http-connector" :input {"url" "http://127.0.0.1:1/" "method" m}}))
          (pr-str m)))))

(deftest writes-and-handshake-respect-the-deadline
  (testing "a server that never reads a large body"
    (with-server [s hang]
      (let [body (String. (char-array 33554432 \a))
            ms (ms-of #(is (= "timed out" (failure (fn [] (req (:url s) {:method :post :body body
                                                                         :timeout-ms 500}))))))]
        (is (< ms 3000)))))
  (testing "a server that never answers the TLS handshake"
    (with-server [s hang]
      (let [ms (ms-of #(is (some? (failure (fn [] (req (str "https://127.0.0.1:" (:port s) "/")
                                                       {:timeout-ms 500}))))))]
        (is (< ms 3000))))))

(deftest lookup-and-connect-respect-the-deadline
  (testing "a slow resolver"
    (let [ms (ms-of #(is (= "timed out" (failure (fn [] (req "http://slow.test/"
                                                             {:timeout-ms 300
                                                              :resolver (fn [_] (Thread/sleep 5000) [])}))))))]
      (is (< ms 2000))))
  (testing "a refusing first address falls through to the next"
    (with-server [s (reply "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")]
      (let [refused (InetAddress/getByName "::1")]
        (is (= "ok" (:body (req (str "http://multi.test:" (:port s) "/")
                                {:resolver (fn [_] [refused loopback])})))))))
  (testing "an unreachable address does not outlast the deadline"
    (let [ms (ms-of #(is (some? (failure (fn [] (req "http://stuck.test:81/"
                                                     {:timeout-ms 300
                                                      :resolver (fn [_] [(InetAddress/getByName "10.255.255.1")
                                                                         (InetAddress/getByName "10.255.255.2")])}))))))]
      (is (< ms 2000)))))

(deftest truncated-responses-fail
  (doseq [wire ["HTTP/1.1 200 OK"
                "HTTP/1.1 200 OK\r\nX-A: 1"
                "HTTP/1.1 200 OK\r\nX-A: 1\r\n"
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n"
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nab"
                ""]]
    (with-server [s (reply wire)]
      (is (some? (failure #(req (:url s) nil))) (pr-str wire)))))

(deftest content-encoding
  (with-server [s (reply "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 2\r\n\r\nab")]
    (is (re-find #"content-encoding" (failure #(req (:url s) nil)))))
  (with-server [s (reply "HTTP/1.1 200 OK\r\nContent-Encoding: Identity\r\nContent-Length: 2\r\n\r\nab")]
    (is (= "ab" (:body (req (:url s) nil))))))

(deftest chunked-framing
  (let [chunked (fn [body] (str "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" body))]
    (testing "well formed"
      (with-server [s (reply (chunked "5\r\nhello\r\n6 ;x=1\r\n world\r\n0\r\nT: 1\r\n\r\n"))]
        (is (= "hello world" (:body (req (:url s) nil))))))
    (testing "malformed"
      (doseq [[body msg] [["-5\r\nhello\r\n0\r\n\r\n" #"malformed chunk size"]
                          ["5zz\r\nhello\r\n0\r\n\r\n" #"malformed chunk size"]
                          ["+5\r\nhello\r\n0\r\n\r\n" #"malformed chunk size"]
                          ["\r\n" #"malformed chunk size"]
                          ["ffffffffffffffff\r\n" #"malformed chunk size"]
                          ["5\r\nhelloXX\r\n0\r\n\r\n" #"malformed chunk"]
                          ["5\r\nhello0\r\n\r\n" #"malformed chunk"]
                          ["7fffffffffffffff\r\n" #"exceeds"]]]
        (with-server [s (reply (chunked body))]
          (is (re-find msg (or (failure #(req (:url s) nil)) "")) (pr-str body)))))))

(deftest reserved-ranges
  (doseq [ip ["2001:0:4136:e378:8000:63bf:3fff:fdd2" "2001::1" "64:ff9b:1::1" "64:ff9b:1:ffff::1"
              "192.88.99.1"]]
    (is (outbound/blocked? (InetAddress/getByName ip)) ip))
  (doseq [ip ["2001:4860:4860::8888" "2001:1::1" "192.88.98.1" "192.88.100.1" "64:ff9b:2::1"]]
    (is (not (outbound/blocked? (InetAddress/getByName ip))) ip)))

(deftest allow-private-entries
  (doseq [e ["10.0.0.0/8" "10.1.2.3" "*.internal" "svc.local" "fd00::/8" "::1" "0.0.0.0/0" "::/0"
             "127.0.0.1/32" "::ffff:10.0.0.1"]]
    (is (nil? (outbound/entry-error e)) e))
  (doseq [e ["10.0.0.0/33" "10.0.0.256" "10.0.0/8" "fe80::/129" "10.0.0.0/" "10.0.0.0/x" "10.0.0.0/-1"
             "::g/8" "zzz/8" "1:2:3:4:5:6:7:8:9"]]
    (is (some? (outbound/entry-error e)) e)))

(deftest invalid-urls-fail-cleanly
  (doseq [u ["http://a_b/" "ftp://example.com/" "example.com" "http:///x" "http://[::1/" "" nil]]
    (is (some? (failure #(req u nil))) (pr-str u))))
