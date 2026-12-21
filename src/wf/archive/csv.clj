;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.archive.csv
  "CSV as PostgreSQL's COPY (FORMAT csv) writes and reads it: an unquoted empty field is null, a
   quoted empty one is an empty string. A record is a vector of strings and nils."
  (:import (java.io BufferedReader Reader Writer)))

(set! *warn-on-reflection* true)

(defn- field
  [^StringBuilder sb quoted?]
  (let [s (.toString sb)]
    (.setLength sb 0)
    (when (or quoted? (pos? (.length s))) s)))

(defn reduce-records
  "Reduces (f acc record) over the records of `rdr`."
  [^Reader rdr f init]
  (let [r (BufferedReader. rdr 65536)
        sb (StringBuilder.)]
    (loop [acc init, fields [], quoted? false, in-q? false, started? false]
      (let [c (.read r)]
        (cond
          (neg? c) (if started? (f acc (conj fields (field sb quoted?))) acc)

          in-q?
          (if (= c 34)
            (do (.mark r 1)
                (let [n (.read r)]
                  (if (= n 34)
                    (do (.append sb \") (recur acc fields true true true))
                    (do (when (>= n 0) (.reset r))
                        (recur acc fields true false true)))))
            (do (.append sb (char c)) (recur acc fields true true true)))

          (= c 44) (recur acc (conj fields (field sb quoted?)) false false true)
          (= c 10) (recur (f acc (conj fields (field sb quoted?))) [] false false false)
          (= c 13) (recur acc fields quoted? false started?)
          (= c 34) (recur acc fields true true true)
          :else (do (.append sb (char c)) (recur acc fields quoted? false true)))))))

(defn- plain?
  [^String s]
  (and (pos? (.length s))
       (loop [i 0]
         (or (= i (.length s))
             (let [c (.charAt s i)]
               (and (not (#{\, \" \newline \return} c)) (recur (inc i))))))))

(defn write-record
  "Writes one record; nil is an empty unquoted field."
  [^Writer w fields]
  (loop [[x & more] (seq fields), first? true]
    (when-not first? (.write w ","))
    (when (some? x)
      (let [^String s (str x)]
        (if (plain? s)
          (.write w s)
          (do (.write w "\"")
              (.write w (.replace s "\"" "\"\""))
              (.write w "\"")))))
    (when more (recur more false)))
  (.write w "\n"))
