(ns wf.identity.password-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [wf.identity.password :as password])
  (:import (java.security MessageDigest)
           (java.util Base64)))

(defn- camunda-pwd [pw salt]
  (str "{SHA-512}"
       (.encodeToString (Base64/getEncoder)
                        (.digest (MessageDigest/getInstance "SHA-512")
                                 (.getBytes (str pw salt) "UTF-8")))))

(deftest modern-hash
  (let [h (password/encode "s3cret")]
    (is (str/starts-with? h "bcrypt+sha512$"))
    (is (= {:valid true :upgrade? false} (password/check "s3cret" h)))
    (is (false? (:valid (password/check "other" h))))))

(deftest camunda-salted-sha512
  (let [salt "q2LkQ0H3b1dZ8r0nYw9kXA=="
        h (password/camunda-hash (camunda-pwd "demo" salt) salt)]
    (is (= {:valid true :upgrade? true} (password/check "demo" h)))
    (is (false? (:valid (password/check "Demo" h)))))
  (is (:valid (password/check "demo" (password/camunda-hash (camunda-pwd "demo" nil) nil))))
  (is (nil? (password/camunda-hash "{SHA}abc=" "x"))))

(deftest unknown-account
  (is (= {:valid false} (password/check "x" nil))))
