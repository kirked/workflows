;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns unit.wf.xml-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [wf.xml :as xml])
  (:import (java.io ByteArrayInputStream)))

(defn- bs
  ^bytes [^String s]
  (.getBytes s "UTF-8"))

(defn- hostile
  [n]
  (io/file "test/models/hostile" n))

(defn- reason
  [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e (or (:reason (ex-data e)) (:type (ex-data e))))))

(deftest parses-with-locations
  (let [n (xml/parse (bs "<a xmlns=\"urn:x\" xmlns:p=\"urn:p\" p:k=\"v\" j=\"1\">\n  <b>hi</b>\n</a>"))]
    (is (= ["urn:x" "a"] (:tag n)))
    (is (= {["urn:p" "k"] "v" ["" "j"] "1"} (:attrs n)))
    (is (= 1 (first (:loc n))))
    (is (= [["urn:x" "b"] 2 "hi"]
           (let [b (first (:content n))] [(:tag b) (first (:loc b)) (:text b)])))))

(deftest hostile-samples-rejected
  (doseq [n ["xxe.xml" "billion-laughs.xml" "external-dtd.xml" "parameter-entity.xml"]]
    (testing n
      (is (= :dtd (reason #(xml/parse (io/input-stream (hostile n)))))))))

(deftest undefined-entity-rejected
  (is (= ::xml/malformed (reason #(xml/parse (io/input-stream (hostile "undefined-entity.xml")))))))

(deftest predefined-entities-and-cdata
  (is (= "<&>" (:text (xml/parse (bs "<a>&lt;&amp;&gt;</a>")))))
  (is (= "<x>" (:text (xml/parse (bs "<a><![CDATA[<x>]]></a>"))))))

(deftest limits
  (is (= :too-large (reason #(xml/parse (bs "<a>aaaaaaaaaaaaaaaaaaaa</a>") {:max-bytes 10}))))
  (is (= :too-large (reason #(xml/parse (ByteArrayInputStream. (bs "<a>aaaaaaaaaaaaaaaaaaaa</a>"))
                                        {:max-bytes 10}))))
  (let [deep (str (apply str (repeat 50 "<a>")) (apply str (repeat 50 "</a>")))]
    (is (= :too-deep (reason #(xml/parse (bs deep) {:max-depth 10}))))
    (is (some? (xml/parse (bs deep)))))
  (is (= :too-many-nodes (reason #(xml/parse (bs "<a><b/><b/><b/></a>") {:max-nodes 3})))))

(deftest malformed-reports-location
  (let [d (try (xml/parse (bs "<a>\n<b></a>")) (catch clojure.lang.ExceptionInfo e (ex-data e)))]
    (is (= ::xml/malformed (:type d)))
    (is (= 2 (:line d)))))
