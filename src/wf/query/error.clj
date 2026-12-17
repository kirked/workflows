(ns wf.query.error
  "Query problems that are the caller's fault; the HTTP layer maps them to 400.")

(defn fail!
  "Throws ex-info with :type :wf.query/invalid and a keyword :code."
  [code msg data]
  (throw (ex-info msg (assoc data :type :wf.query/invalid :code code))))

(defn invalid?
  [e]
  (= :wf.query/invalid (:type (ex-data e))))
