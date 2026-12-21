;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.xml
  "Hardened XML parsing (DESIGN 4.1). DTDs and external entities are refused,
   input size and nesting depth are capped, and every element keeps its
   line/column. Built on the JDK StAX reader; data.xml's event layer exposes no
   locations, so the tree is built here as plain maps.

   Node: {:tag [uri local] :attrs {[uri local] value} :text s :content [node] :loc [line col]}
   Unprefixed attributes have uri \"\"."
  (:import (java.io ByteArrayInputStream FilterInputStream InputStream)
           (javax.xml.stream XMLInputFactory XMLStreamConstants XMLStreamException XMLStreamReader)))

(set! *warn-on-reflection* true)

(def default-limits {:max-bytes (* 8 1024 1024) :max-depth 100 :max-nodes 500000})

(defn- fail
  [reason msg data]
  (throw (ex-info msg (assoc data :type ::rejected :reason reason))))

(defn- factory
  ^XMLInputFactory []
  (doto (XMLInputFactory/newFactory)
    (.setProperty XMLInputFactory/SUPPORT_DTD false)
    (.setProperty XMLInputFactory/IS_SUPPORTING_EXTERNAL_ENTITIES false)
    (.setProperty XMLInputFactory/IS_NAMESPACE_AWARE true)
    (.setProperty XMLInputFactory/IS_COALESCING true)
    (.setProperty XMLInputFactory/IS_REPLACING_ENTITY_REFERENCES false)
    ;; belt and braces for the JDK implementation
    (.setProperty "http://javax.xml.XMLConstants/property/accessExternalDTD" "")
    (.setProperty "http://javax.xml.XMLConstants/property/accessExternalSchema" "")
    (.setXMLResolver (reify javax.xml.stream.XMLResolver
                       (resolveEntity [_ _ _ _ _]
                         (fail :external-entity "external resource refused" {}))))))

(defn- limited-stream
  ^InputStream [^InputStream in max-bytes]
  (let [n (volatile! 0)
        bump (fn [k]
               (when (> (vswap! n + k) max-bytes)
                 (fail :too-large "input exceeds size limit" {:max-bytes max-bytes})))]
    (proxy [FilterInputStream] [in]
      (read
        ([] (let [b (.read in)] (when (>= b 0) (bump 1)) b))
        ([bs] (let [k (.read in ^bytes bs)] (when (pos? k) (bump k)) k))
        ([bs off len] (let [k (.read in ^bytes bs (int off) (int len))] (when (pos? k) (bump k)) k))))))

(defn- qn
  [^XMLStreamReader r]
  (let [q (.getName r)] [(.getNamespaceURI q) (.getLocalPart q)]))

(defn- attrs
  [^XMLStreamReader r]
  (persistent!
   (reduce (fn [m i]
             (let [q (.getAttributeName r i)]
               (assoc! m [(.getNamespaceURI q) (.getLocalPart q)] (.getAttributeValue r i))))
           (transient {}) (range (.getAttributeCount r)))))

(defn- parse-reader
  [^XMLStreamReader r {:keys [max-depth max-nodes]}]
  ;; stack of open nodes: {:tag :attrs :loc :text StringBuilder :content transient-vector}
  (loop [stack [] nodes 0 root nil]
    (if-not (.hasNext r)
      (or root (fail :malformed "no root element" {}))
      (let [ev (.next r)]
        (case (int ev) ;; StAX event codes: 1 start, 2 end, 4 chars, 6 space, 9 entity ref, 11 DTD, 12 CDATA
          11
          (fail :dtd "DOCTYPE declarations are not allowed" {})

          9
          (fail :entity "entity references are not allowed" {})

          1
          (let [loc (.getLocation r)
                depth (inc (count stack))]
            (when (> depth max-depth)
              (fail :too-deep "nesting depth exceeds limit" {:max-depth max-depth}))
            (when (> (inc nodes) max-nodes)
              (fail :too-many-nodes "element count exceeds limit" {:max-nodes max-nodes}))
            (recur (conj stack {:tag (qn r) :attrs (attrs r)
                                :loc [(.getLineNumber loc) (.getColumnNumber loc)]
                                :text (StringBuilder.) :content []})
                   (inc nodes) root))

          2
          (let [top (peek stack)
                node (-> top (update :text str) (assoc :content (:content top)))
                stack (pop stack)]
            (if (empty? stack)
              (recur stack nodes node)
              (recur (conj (pop stack) (update (peek stack) :content conj node)) nodes root)))

          (4 12 6)
          (do (when-let [top (peek stack)]
                (.append ^StringBuilder (:text top) (.getText r)))
              (recur stack nodes root))

          (recur stack nodes root))))))

(defn parse
  "Parse bytes or an InputStream into a node tree. Throws ex-info with
   {:type ::rejected :reason kw} for hostile or oversized input, and
   {:type ::malformed :line :col} for ill-formed XML."
  ([src] (parse src nil))
  ([src opts]
   (let [{:keys [max-bytes] :as limits} (merge default-limits opts)
         ^InputStream in (cond
                           (bytes? src) (do (when (> (alength ^bytes src) max-bytes)
                                              (fail :too-large "input exceeds size limit"
                                                    {:max-bytes max-bytes}))
                                            (ByteArrayInputStream. ^bytes src))
                           (instance? InputStream src) (limited-stream src max-bytes)
                           :else (throw (IllegalArgumentException. "bytes or InputStream expected")))
         r (.createXMLStreamReader (factory) in)]
     (try
       (parse-reader r limits)
       (catch XMLStreamException e
         (let [l (.getLocation e)]
           (throw (ex-info (.getMessage e)
                           {:type ::malformed :line (some-> l .getLineNumber)
                            :col (some-> l .getColumnNumber)}
                           e))))
       (finally (.close r))))))
