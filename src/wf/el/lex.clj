;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.el.lex
  "Template splitting and expression tokenizer. Tokens: [:num n] [:str s] [:word w] [:op o] with :pos meta.")

(defn fail
  [msg pos]
  (throw (ex-info (str "EL parse error: " msg " at " pos) {:type :el/parse-error :pos pos})))

(def ^:private num-re #"(?:\d+\.\d+|\d+|\.\d+)(?:[eE][+-]?\d+)?")
(def ^:private ops3 ["==" "!=" "<=" ">=" "&&" "||"])
(def ^:private ops1 (set "+-*/%()[].,?:<>!"))

(defn- word-start?
  [c]
  (Character/isJavaIdentifierStart (char c)))
(defn- word-part?
  [c]
  (Character/isJavaIdentifierPart (char c)))

(defn- read-string-lit
  [^String s i]
  (let [q (.charAt s i)
        sb (StringBuilder.)]
    (loop [j (inc i)]
      (when (>= j (count s)) (fail "unterminated string" i))
      (let [c (.charAt s j)]
        (cond
          (= c q) [(.toString sb) (inc j)]
          (= c \\) (let [n (when (< (inc j) (count s)) (.charAt s (inc j)))]
                     (if (contains? #{\\ \' \"} n)
                       (do (.append sb n) (recur (+ j 2)))
                       (fail "invalid escape" j)))
          :else (do (.append sb c) (recur (inc j))))))))

(defn- parse-num
  [^String t]
  (if (re-matches #"\d+" t)
    (try (Long/parseLong t) (catch NumberFormatException _ (bigint (biginteger t))))
    (Double/parseDouble t)))

(defn- tok
  [t v pos]
  (with-meta [t v] {:pos pos}))

(defn tokenize
  "Tokenize an expression body starting at i; stops after the closing }.
   Returns [tokens next-index]."
  [^String s i]
  (let [n (count s)]
    (loop [j i, out []]
      (if (>= j n)
        (fail "missing }" i)
        (let [c (.charAt s j)]
          (cond
            (Character/isWhitespace c) (recur (inc j) out)
            (= c \}) [out (inc j)]
            (or (= c \') (= c \"))
            (let [[v nj] (read-string-lit s j)] (recur nj (conj out (tok :str v j))))
            (or (Character/isDigit c)
                (and (= c \.) (< (inc j) n) (Character/isDigit (.charAt s (inc j)))))
            (let [m (re-find (re-matcher num-re (subs s j)))]
              (recur (+ j (count m)) (conj out (tok :num (parse-num m) j))))
            (word-start? c)
            (let [e (loop [k (inc j)] (if (and (< k n) (word-part? (.charAt s k))) (recur (inc k)) k))]
              (recur e (conj out (tok :word (subs s j e) j))))
            :else
            (if-let [o (some #(when (.startsWith s ^String % j) %) ops3)]
              (recur (+ j (count o)) (conj out (tok :op o j)))
              (if (contains? ops1 c)
                (recur (inc j) (conj out (tok :op (str c) j)))
                (fail (str "unexpected character " c) j)))))))))

(defn split-template
  "Split into [:text s] and [:expr tokens] parts. \\${ and \\#{ escape to literal text."
  [^String s]
  (let [n (count s)
        flush (fn [sb parts] (if (pos? (.length sb)) (conj parts [:text (.toString sb)]) parts))]
    (loop [i 0, sb (StringBuilder.), parts []]
      (if (>= i n)
        (flush sb parts)
        (let [c (.charAt s i)
              nxt (when (< (inc i) n) (.charAt s (inc i)))]
          (cond
            (and (= c \\) (< (+ i 2) n) (contains? #{\$ \#} nxt) (= \{ (.charAt s (+ i 2))))
            (recur (+ i 3) (.append sb (str nxt "{")) parts)
            (and (contains? #{\$ \#} c) (= nxt \{))
            (let [[toks end] (tokenize s (+ i 2))]
              (recur end (StringBuilder.) (conj (flush sb parts) [:expr toks])))
            :else (recur (inc i) (.append sb c) parts)))))))
