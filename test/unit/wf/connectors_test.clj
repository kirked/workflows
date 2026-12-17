(ns unit.wf.connectors-test
  (:require [clojure.test :refer [deftest is testing]]
            [unit.wf.engine.support :refer [ended? start-model]]
            [unit.wf.stub :as stub]
            [wf.bpmn.parse :as p]
            [wf.bpmn.validate :as validate]
            [wf.connectors :as c]
            [wf.engine.driver :as d]))

(defn- request
  ([conn url] (request conn url nil))
  ([conn url opts]
   (c/call conn {:id "http-connector" :input (merge {"url" url "method" "GET"} opts)})))

(defmacro with-server [[sym handler] & body]
  `(let [~sym (stub/serve ~handler)]
     (try ~@body (finally ((:stop ~sym))))))

(deftest request-and-response
  (with-server [s (fn [_] {:status 201 :headers {"X-Id" "7"} :body "made"})]
    (let [r (request (c/connectors nil) (str (:url s) "/a?q=1")
                     {"method" "post" "headers" {"X-In" "v"} "payload" "<x/>"})]
      (is (= [201 "made" "7"] [(:statusCode r) (:response r) (get-in r [:headers "x-id"])]))
      (is (= {:method "POST" :path "/a?q=1" :body "<x/>"}
             (select-keys (first @(:requests s)) [:method :path :body])))
      (is (= "v" (get-in (first @(:requests s)) [:headers "x-in"]))))))

(deftest invalid-input
  (let [conn (c/connectors nil)]
    (is (thrown-with-msg? Exception #"url is required" (request conn nil)))
    (is (thrown-with-msg? Exception #"method is required" (request conn "http://x" {"method" nil})))
    (is (thrown-with-msg? Exception #"absolute http" (request conn "file:///etc/passwd")))
    (is (thrown-with-msg? Exception #"unsupported connector"
                          (c/call conn {:id "soap-http-connector" :input {}})))))

(deftest allowed-hosts
  (with-server [s (fn [_] {:body "ok"})]
    (let [port (re-find #"\d+$" (:url s))
          allow (fn [entries] (c/connectors {:http {:allowed-hosts entries}}))]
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
      (let [conn (c/connectors nil)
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
                limited (c/connectors {:http {:allowed-hosts [(str "127.0.0.1:" port)]}})]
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
                                (request (c/connectors {:http {:timeout-ms 100}}) (str (:url s) "/slow")))))
        (testing "5xx results open the circuit, per host"
          (let [conn (c/connectors {:http {:failure-threshold 2}})]
            (dotimes [_ 2] (is (= 500 (:statusCode (request conn (str (:url s) "/bad"))))))
            (is (thrown-with-msg? Exception #"circuit breaker open" (request conn (:url s))))
            (with-server [t (fn [_] {})]
              (is (= 200 (:statusCode (request conn (:url t))))))))
        (testing "requests over the limit wait for a slot"
          (reset! (:requests s) [])
          (let [conn (c/connectors {:http {:max-concurrent 1}})
                held (future (request conn (str (:url s) "/slow")))
                _ (Thread/sleep 100)
                queued (future (request conn (:url s)))]
            (Thread/sleep 200)
            (is (= ["/slow"] (map :path @(:requests s))))
            (deliver release true)
            (is (= [200 200] [(:statusCode @held) (:statusCode @queued)]))))
        (finally (deliver release true))))))

(defn- bpmn [body]
  (.getBytes (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"
  xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"t\">
  <process id=\"p\" isExecutable=\"true\">" body "</process></definitions>")))

(defn- task [connector-id]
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
    (let [conn (c/connectors nil)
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
