(ns wf.store.transient
  (:import (java.sql SQLException)))

;; serialization, deadlock, lock timeout, concurrent update, duplicate stream seq
(def ^:private states #{"40001" "40P01" "55P03" "HYT00" "90131" "23505"})

(defn error?
  "Did `t` come from a conflict with another transaction or a lost connection?"
  [^Throwable t]
  (boolean (some (fn [x]
                   (when (instance? SQLException x)
                     (let [s (str (.getSQLState ^SQLException x))]
                       (or (states s) (.startsWith s "08") (.startsWith s "57P")))))
                 (take-while some? (iterate #(.getCause ^Throwable %) t)))))
