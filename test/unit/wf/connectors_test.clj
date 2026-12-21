;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.connectors-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [ended? start-model]]
            [unit.wf.stub :as stub]
            [wf.bpmn.parse :as p]
            [wf.bpmn.validate :as validate]
            [wf.connectors :as c]
            [wf.engine.driver :as d]
            [wf.http.outbound :as outbound])
  (:import (java.net InetAddress ServerSocket)))

(defn- open
  "Connectors for the local test servers: loopback is blocked by default."
  ([] (open nil))
  ([opts] (c/connectors {:http (merge {:block-private? false} opts)})))

(defn- request
  ([conn url] (request conn url nil))
  ([conn url opts]
   (c/call conn {:id "http-connector" :input (merge {"url" url "method" "GET"} opts)})))

(defmacro with-server [[sym handler] & body]
  `(let [~sym (stub/serve ~handler)]
     (try ~@body (finally ((:stop ~sym))))))

(deftest request-and-response
  (with-server [s (fn [_] {:status 201 :headers {"X-Id" "7"} :body "made"})]
    (let [r (request (open) (str (:url s) "/a?q=1")
                     {"method" "post" "headers" {"X-In" "v"} "payload" "<x/>"})]
      (is (= [201 "made" "7"] [(:statusCode r) (:response r) (get-in r [:headers "x-id"])]))
      (is (= {:method "POST" :path "/a?q=1" :body "<x/>"}
             (select-keys (first @(:requests s)) [:method :path :body])))
      (is (= "v" (get-in (first @(:requests s)) [:headers "x-in"]))))))

(deftest invalid-input
  (let [conn (open)]
    (is (thrown-with-msg? Exception #"url is required" (request conn nil)))
    (is (thrown-with-msg? Exception #"method is required" (request conn "http://x" {"method" nil})))
    (is (thrown-with-msg? Exception #"absolute http" (request conn "file:///etc/passwd")))
    (is (thrown-with-msg? Exception #"unsupported connector"
                          (c/call conn {:id "soap-http-connector" :input {}})))))

(deftest allowed-hosts
  (with-server [s (fn [_] {:body "ok"})]
    (let [port (re-find #"\d+$" (:url s))
          allow (fn [entries] (open {:allowed-hosts entries}))]
      (is (= "ok" (:response (request (allow ["127.0.0.1"]) (:url s)))))
      (is (= "ok" (:response (request (allow [(str "127.0.0.1:" port)]) (:url s)))))
      (doseq [entries [[] ["example.com"] ["127.0.0.1:1"] ["*.0.0.1.example"]]]
        (is (thrown-with-msg? Exception #"not in the allowed hosts" (request (allow entries) (:url s)))))
      (testing "userinfo does not pass for the host"
        (is (thrown-with-msg? Exception #"not in the allowed hosts"
                              (request (allow ["127.0.0.1"]) "http://127.0.0.1@other.invalid/"))))
      (testing "wildcards cover subdomains only"
        (is (thrown-with-msg? Exception #"not in the allowed hosts"
                              (request (allow ["*.example.invalid"]) "http://example.invalid/")))))))

(deftest redirects
  (with-server [other (fn [_] {:body "there"})]
    (with-server [s (fn [{:keys [path]}]
                      (case path
                        "/loop" {:status 302 :headers {"Location" "/loop"}}
                        "/see" {:status 303 :headers {"Location" "/end"}}
                        "/out" {:status 302 :headers {"Location" (str (:url other) "/")}}
                        "/go" {:status 302 :headers {"Location" "/end"}}
                        {:body "end"}))]
      (let [conn (open)
            url (:url s)]
        (is (= "end" (:response (request conn (str url "/go")))))
        (is (= 302 (:statusCode (request conn (str url "/go") {"method" "POST"}))))
        (is (= "end" (:response (request conn (str url "/see") {"method" "POST" "payload" "p"}))))
        (is (= ["GET" ""] ((juxt :method :body) (last @(:requests s)))))
        (is (thrown-with-msg? Exception #"too many redirects" (request conn (str url "/loop"))))
        (testing "credentials do not follow to another origin"
          (request conn (str url "/out") {"headers" {"Authorization" "t" "X-Keep" "k"}})
          (let [h (:headers (last @(:requests other)))]
            (is (= [nil "k"] [(h "authorization") (h "x-keep")]))))
        (testing "each hop is checked against the allowlist"
          (reset! (:requests other) [])
          (let [port (re-find #"\d+$" url)
                limited (open {:allowed-hosts [(str "127.0.0.1:" port)]})]
            (is (thrown-with-msg? Exception #"not in the allowed hosts"
                                  (request limited (str url "/out"))))
            (is (empty? @(:requests other)))))))))

(deftest timeout-breaker-and-concurrency
  (let [release (promise)]
    (with-server [s (fn [{:keys [path]}]
                      (case path
                        "/slow" (do (deref release 5000 nil) {})
                        "/bad" {:status 500}
                        {}))]
      (try
        (testing "timeout"
          (is (thrown-with-msg? Exception #"timed out"
                                (request (open {:timeout-ms 100}) (str (:url s) "/slow")))))
        (testing "5xx results open the circuit, per host"
          (let [conn (open {:failure-threshold 2})]
            (dotimes [_ 2] (is (= 500 (:statusCode (request conn (str (:url s) "/bad"))))))
            (is (thrown-with-msg? Exception #"circuit breaker open" (request conn (:url s))))
            (with-server [t (fn [_] {})]
              (is (= 200 (:statusCode (request conn (:url t))))))))
        (testing "requests over the limit wait for a slot"
          (reset! (:requests s) [])
          (let [conn (open {:max-concurrent 1})
                held (future (request conn (str (:url s) "/slow")))
                _ (Thread/sleep 100)
                queued (future (request conn (:url s)))]
            (Thread/sleep 200)
            (is (= ["/slow"] (map :path @(:requests s))))
            (deliver release true)
            (is (= [200 200] [(:statusCode @held) (:statusCode @queued)]))))
        (finally (deliver release true))))))

(defn- bpmn
  [body]
  (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))

(defn- task
  [connector-id]
  (str "<startEvent id=\"s\"/><serviceTask id=\"a\"><extensionElements><camunda:connector>
  <camunda:inputOutput>
    <camunda:inputParameter name=\"url\">${base}/items</camunda:inputParameter>
    <camunda:inputParameter name=\"method\">POST</camunda:inputParameter>
    <camunda:inputParameter name=\"headers\"><camunda:map>
      <camunda:entry key=\"X-N\">${n}</camunda:entry></camunda:map></camunda:inputParameter>
    <camunda:inputParameter name=\"payload\">hello</camunda:inputParameter>
    <camunda:outputParameter name=\"code\">${statusCode}</camunda:outputParameter>
    <camunda:outputParameter name=\"body\">${response}</camunda:outputParameter>
  </camunda:inputOutput>
  <camunda:connectorId>" connector-id "</camunda:connectorId>
  </camunda:connector></extensionElements></serviceTask><userTask id=\"u\"/><endEvent id=\"e\"/>
  <sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"a\"/>
  <sequenceFlow id=\"f2\" sourceRef=\"a\" targetRef=\"e\"/>"))

(deftest connector-task-in-the-engine
  (with-server [s (fn [_] {:status 200 :body "stored"})]
    (let [conn (open)
          drv (start-model (first (p/parse (bpmn (task "http-connector"))))
                           {:base (:url s) :n 3}
                           {:connector #(c/call conn %)})]
      (is (ended? drv))
      (is (= {"base" (:url s) "n" 3 "code" 200 "body" "stored"} (d/variables drv)))
      (is (= "3" (get-in (first @(:requests s)) [:headers "x-n"])))
      (is (= 1 (count @(:requests s)))))))

(deftest deployment-rejects-other-connectors
  (let [errors #(:errors (validate/validate-source (bpmn (task %))))]
    (is (empty? (errors "http-connector")))
    (doseq [[id msg] [["soap-http-connector" #"soap-http-connector is not supported"]
                      ["mail-send" #"mail-send is not supported"]
                      ["" #"no connectorId"]]]
      (is (= [:unsupported/connector] (map :code (errors id))))
      (is (re-find msg (:message (first (errors id))))))))

(deftest response-size-limit
  (with-server [s (fn [{:keys [path]}]
                    {:body (apply str (repeat (if (= "/big" path) 2000 100) "é"))
                     :headers {"Content-Type" "text/plain; charset=utf-8"}})]
    (let [conn (open {:max-response-bytes 1000})]
      (is (= (apply str (repeat 100 "é")) (:response (request conn (str (:url s) "/small")))))
      (is (thrown-with-msg? Exception #"exceeds 1000 bytes" (request conn (str (:url s) "/big")))))))

;;; SSRF (SECURITY-REVIEW 6)

(defn- addrs
  [& ips]
  (mapv #(InetAddress/getByName ^String %) ips))

(deftest blocked-ranges
  (doseq [ip ["127.0.0.1" "10.1.2.3" "172.16.0.1" "172.31.255.255" "192.168.1.1" "169.254.169.254"
              "100.64.0.1" "100.100.100.200" "0.0.0.0" "224.0.0.1" "255.255.255.255" "::1" "::"
              "fe80::1" "fc00::1" "fd00:ec2::254" "::ffff:127.0.0.1" "64:ff9b::7f00:1"
              "2002:7f00:1::1" "2002:a9fe:a9fe::1"]]
    (is (outbound/blocked? (InetAddress/getByName ip)) ip))
  (doseq [ip ["8.8.8.8" "172.32.0.1" "172.15.255.255" "100.63.255.255" "1.1.1.1"
              "2606:4700:4700::1111" "64:ff9b::808:808"]]
    (is (not (outbound/blocked? (InetAddress/getByName ip))) ip)))

(deftest private-addresses-are-blocked-by-default
  (with-server [s (fn [_] {:body "ok"})]
    (let [conn (c/connectors nil)]
      (doseq [url [(:url s) "http://169.254.169.254/latest/meta-data/" "http://[::1]:1/"
                   "http://localhost:1/" "http://0.0.0.0:1/" "http://10.0.0.1/"]]
        (is (thrown-with-msg? Exception #"private or reserved" (request conn url)) url))
      (is (empty? @(:requests s))))
    (testing "allow-private takes addresses, ranges and names"
      (doseq [entry ["127.0.0.1" "127.0.0.0/8" "127.0.0.1/32"]]
        (is (= "ok" (:response (request (c/connectors {:http {:allow-private [entry]}}) (:url s)))) entry))
      (is (thrown-with-msg? Exception #"private or reserved"
                            (request (c/connectors {:http {:allow-private ["10.0.0.0/8"]}}) (:url s)))))))

(deftest resolves-once-and-connects-to-the-checked-address
  (with-server [s (fn [_] {:body "ok"})]
    (let [port (re-find #"\d+$" (:url s))
          calls (atom [])
          resolver (fn [host] (swap! calls conj host) (addrs "127.0.0.1"))
          conn (open {:block-private? true :allow-private ["pinned.test"] :resolver resolver})]
      (testing "the name is looked up once and kept for Host"
        (is (= "ok" (:response (request conn (str "http://pinned.test:" port "/x")))))
        (is (= ["pinned.test"] @calls))
        (is (= (str "pinned.test:" port) (get-in (first @(:requests s)) [:headers "host"]))))
      (testing "another name is not exempt"
        (is (thrown-with-msg? Exception #"private or reserved" (request conn (str "http://other.test:" port "/")))))
      (testing "one blocked address among the answers refuses the name"
        (let [mixed (open {:block-private? true :resolver (fn [_] (addrs "8.8.8.8" "127.0.0.1"))})]
          (is (thrown-with-msg? Exception #"private or reserved" (request mixed (str "http://mixed.test:" port "/")))))))))

(deftest each-redirect-hop-is-resolved-and-checked
  (let [self (promise)]
    (with-server [s (fn [{:keys [path]}]
                      (case path
                        "/in" {:status 302 :headers {"Location" "/end"}}
                        "/out" {:status 302 :headers {"Location" (str @self "/end")}}
                        "/loop" {:status 302 :headers {"Location" "/loop"}}
                        {:body "end"}))]
      (deliver self (:url s))
      (let [port (re-find #"\d+$" (:url s))
            base (str "http://pinned.test:" port)
            conn (open {:block-private? true :allow-private ["pinned.test"]
                        :resolver (fn [_] (addrs "127.0.0.1"))})]
        (is (= "end" (:response (request conn (str base "/in")))))
        (reset! (:requests s) [])
        (testing "a redirect to an address that is not exempt is refused"
          (is (thrown-with-msg? Exception #"private or reserved" (request conn (str base "/out"))))
          (is (= ["/out"] (map :path @(:requests s)))))
        (testing "redirects are capped"
          (reset! (:requests s) [])
          (is (thrown-with-msg? Exception #"too many redirects"
                                (request (open {:max-redirects 2}) (str (:url s) "/loop"))))
          (is (= 3 (count @(:requests s)))))))))

(defn- raw-serve
  "Answers each connection with (respond out) after its request head."
  [respond]
  (let [ss (ServerSocket. 0 0 (InetAddress/getByName "127.0.0.1"))
        t (Thread. ^Runnable
           (fn []
             (try (loop []
                    (let [sock (.accept ss)]
                      (future
                        (with-open [sock sock]
                          (let [in (.getInputStream sock)]
                            (loop [tail ""]
                              (when-not (.endsWith tail "\r\n\r\n")
                                (let [b (.read in)]
                                  (when-not (neg? b) (recur (let [t (str tail (char b))] (subs t (max 0 (- (count t) 4)))))))))
                            (try (respond (.getOutputStream sock)) (catch Exception _ nil)))))
                      (recur)))
                  (catch Exception _ nil))))]
    (.setDaemon t true)
    (.start t)
    {:url (str "http://127.0.0.1:" (.getLocalPort ss)) :stop #(.close ss)}))

(defn- write!
  [out s]
  (.write out (.getBytes ^String s "ISO-8859-1"))
  (.flush out))

(deftest wire-format
  (let [serve (fn [respond] (raw-serve respond))
        get* (fn [s opts] (request (open opts) (:url s)))]
    (testing "chunked, with extensions and trailers"
      (let [s (serve #(write! % (str "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                                     "5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\nX-T: 1\r\n\r\n")))]
        (try (is (= "hello world" (:response (get* s nil))))
             (finally ((:stop s))))))
    (testing "body to the end of the stream"
      (let [s (serve #(write! % "HTTP/1.1 200 OK\r\nX-A: 1\r\nX-A: 2\r\n\r\nrest"))]
        (try (let [r (get* s nil)]
               (is (= ["rest" "1, 2"] [(:response r) (get-in r [:headers "x-a"])])))
             (finally ((:stop s))))))
    (testing "truncated, oversized and malformed responses fail"
      (doseq [[wire msg opts] [["HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc" #"truncated" nil]
                               ["HTTP/1.1 200 OK\r\nContent-Length: 5000\r\n\r\n" #"exceeds 100 bytes" {:max-response-bytes 100}]
                               ["HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n64\r\n"
                                #"exceeds 50 bytes" {:max-response-bytes 50}]
                               ["garbage\r\n\r\n" #"malformed" nil]
                               ["HTTP/1.1 200 OK\r\nContent-Length: x\r\n\r\n" #"content-length" nil]]]
        (let [s (serve #(write! % wire))]
          (try (is (thrown-with-msg? Exception msg (get* s opts)) wire)
               (finally ((:stop s)))))))
    (testing "the deadline covers the whole exchange, not each read"
      (let [s (serve (fn [out]
                       (write! out "HTTP/1.1 200 OK\r\n\r\n")
                       (dotimes [_ 100] (write! out "a") (Thread/sleep 50))))
            t0 (System/currentTimeMillis)]
        (try (is (thrown-with-msg? Exception #"timed out" (get* s {:timeout-ms 400})))
             (is (< (- (System/currentTimeMillis) t0) 3000))
             (finally ((:stop s))))))
    (testing "header values cannot inject lines"
      (with-server [s (fn [_] {:body "ok"})]
        (is (thrown-with-msg? Exception #"invalid header"
                              (request (open) (:url s) {"headers" {"X-A" "v\r\nInjected: 1"}})))
        (is (thrown-with-msg? Exception #"invalid header"
                              (request (open) (:url s) {"headers" {"X A" "v"}})))
        (is (empty? @(:requests s)))))))
