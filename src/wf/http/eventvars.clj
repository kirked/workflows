;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.eventvars
  "Camunda variable DTOs ({value, type, valueInfo}) to and from typed values (DESIGN 5.4), as
   used by the message, signal and condition requests.
   Failures are ex-info {:type :http/variable :error-type \"InvalidRequestException\"|\"RestException\"}
   with Camunda's message; the caller decides the prefix and status."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [wf.query.coerce :as coerce]
            [wf.schema.value :as v])
  (:import (java.math BigDecimal)
           (java.util Base64)))

(defn- fail
  [error-type msg]
  (throw (ex-info msg {:type :http/variable :error-type error-type})))

(defn- cannot
  [value type java]
  (fail "InvalidRequestException"
        (str "Cannot convert value '" (if (nil? value) "null" value) "' of type '" type
             "' to java type " java)))

(defn- decapitalize
  [s]
  (str (str/lower-case (subs s 0 1)) (subs s 1)))

(defn- as-long
  [x lo hi type java]
  (let [n (cond (integer? x) x
                (and (number? x) (== x (Math/rint (double x)))) (long x)
                (and (string? x) (re-matches #"-?\d+" x)) (parse-long x)
                :else (cannot x type java))]
    (if (<= lo n hi) n (cannot x type java))))

(defn- infer
  [x]
  (cond
    (nil? x) {:type :null :value nil}
    (string? x) {:type :string :value x}
    (boolean? x) {:type :boolean :value x}
    (integer? x) (if (<= Integer/MIN_VALUE x Integer/MAX_VALUE)
                   {:type :integer :value (long x)}
                   {:type :long :value (long x)})
    (number? x) {:type :double :value (double x)}
    :else {:type :json :value x}))

(defn- serializable
  [x type]
  (when-not (or (nil? x) (string? x))
    (fail "InvalidRequestException"
          (str "Must provide 'null' or String value for value of SerializableValue type '" type "'."))))

(defn- file
  [x {:keys [filename mimeType mimetype encoding] :as info}]
  (when-not info
    (fail "InvalidRequestException" "Cannot create file without valueInfo."))
  (when (str/blank? (str filename))
    (fail "InvalidRequestException"
          "Cannot create file without filename! Please set a name into ValueInfo with key filename"))
  (let [content (when (string? x)
                  (try (.decode (Base64/getDecoder) (str/replace x #"\s" ""))
                       (catch IllegalArgumentException _ nil)))
        ;; the JavaScript client writes "mimetype"
        mime (or mimeType mimetype)]
    (when-not content
      (fail "InvalidRequestException" "Provided value is not of File, InputStream or byte[] type."))
    (cond-> {:type :file :filename (str filename) :content content}
      mime (assoc :mime (str mime))
      encoding (assoc :encoding (str encoding)))))

(defn- typed
  [x type info]
  (case (decapitalize type)
    "file" (file x info)
    "null" {:type :null :value nil}
    "boolean" (cond (boolean? x) {:type :boolean :value x}
                    (#{"true" "false"} x) {:type :boolean :value (= "true" x)}
                    :else (cannot x type "java.lang.Boolean"))
    "short" {:type :short :value (as-long x -32768 32767 type "java.lang.Short")}
    "integer" {:type :integer :value (as-long x Integer/MIN_VALUE Integer/MAX_VALUE type "java.lang.Integer")}
    "long" {:type :long :value (as-long x Long/MIN_VALUE Long/MAX_VALUE type "java.lang.Long")}
    "double" (cond (number? x) {:type :double :value (double x)}
                   (and (string? x) (re-matches #"-?\d+(\.\d+)?([eE][+-]?\d+)?" x))
                   {:type :double :value (parse-double x)}
                   :else (cannot x type "java.lang.Double"))
    "string" (cond (string? x) {:type :string :value x}
                   (or (number? x) (boolean? x)) {:type :string :value (str x)}
                   :else (cannot x type "java.lang.String"))
    "date" (if-let [i (and (string? x) (coerce/->instant x))]
             {:type :date :value i}
             (cannot x type "java.util.Date"))
    "bytes" (if (string? x)
              {:type :bytes :value (try (.decode (Base64/getDecoder) ^String x)
                                        (catch IllegalArgumentException _ (cannot x type "[B")))}
              (cannot x type "[B"))
    "json" (do (serializable x type)
               (if (nil? x)
                 {:type :null :value nil}
                 {:type :json :raw x
                  :value (try (json/read-json x :key-fn keyword)
                              (catch Exception _ (fail "InvalidRequestException"
                                                       (str "Cannot read json value '" x "'"))))}))
    "xml" (do (serializable x type)
              (if (nil? x) {:type :null :value nil} {:type :xml :value x :raw x}))
    "object" (do (serializable x type)
                 (let [fmt (:serializationDataFormat info)]
                   (when (or (nil? fmt) (v/java-serialized-format? fmt))
                     (fail "InvalidRequestException"
                           (str "Java serialized objects are not supported; use a JSON or XML "
                                "serializationDataFormat")))
                   (if (nil? x)
                     {:type :null :value nil}
                     (cond-> {:type :object :format fmt :raw x}
                       (:objectTypeName info) (assoc :class (:objectTypeName info))))))
    (fail "RestException" (str "Unsupported value type '" type "'"))))

(defn decode
  "Camunda variables map ({name {value type valueInfo}}, keyword or string keys) to
   {name typed-value}; nil gives {}."
  [vars]
  (into {}
        (map (fn [[k dto]]
               [(name k)
                (if (map? dto)
                  (let [x (get dto :value) type (get dto :type) info (get dto :valueInfo)]
                    (if (some? type) (typed x type info) (infer x)))
                  (infer dto))]))
        vars))

(defn- num-out
  [x]
  (if (instance? BigDecimal x) (.doubleValue ^BigDecimal x) x))

(defn encode-value
  "Typed value to the Camunda variable DTO."
  [{:keys [type value] :as t}]
  (let [dto (fn [ty val info] {:type ty :value val :valueInfo info})]
    (case type
      :null (dto "Null" nil {})
      :boolean (dto "Boolean" value {})
      :short (dto "Short" value {})
      :integer (dto "Integer" value {})
      :long (dto "Long" value {})
      :double (dto "Double" (num-out value) {})
      :string (dto "String" value {})
      :date (dto "Date" (coerce/format-date value) {})
      :bytes (dto "Bytes" (.encodeToString (Base64/getEncoder) ^bytes value) {})
      :json (dto "Json" (or (:raw t) (json/write-json-str value)) {})
      :xml (dto "Xml" (or (:raw t) value) {})
      :object (dto "Object" (:raw t)
                   (cond-> {:serializationDataFormat (:format t)}
                     (:class t) (assoc :objectTypeName (:class t))))
      :file (dto "File" nil (cond-> {:filename (:filename t)}
                              (:mime t) (assoc :mimeType (:mime t))
                              (:encoding t) (assoc :encoding (:encoding t)))))))

(defn encode
  [vars]
  (into {} (map (fn [[k t]] [k (encode-value t)])) vars))

(defn plain
  "Value as expressions and variable filters see it."
  [t]
  (case (:type t)
    :file (select-keys t [:filename :mime :encoding :size :ref])
    (:value t)))

(defn refuse-tenant!
  "Tenants are not provided (DESIGN 8.1): a request that addresses one is refused."
  [tenant-id]
  (when-not (str/blank? tenant-id)
    (throw (ex-info "Tenants are not supported: tenantId"
                    {:type :http/variable :error-type "InvalidRequestException" :tenant true}))))

(defn flag
  "JSON booleans, also as text."
  [x]
  (or (true? x) (= "true" (some-> x str str/lower-case))))
