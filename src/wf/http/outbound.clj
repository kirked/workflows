;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.http.outbound
  "Outbound HTTP for the http-connector and OIDC fetches (SECURITY-REVIEW 6, 14). A host is
   resolved once, every address is checked against the private, loopback, link-local, metadata
   and other reserved ranges, and the connection goes to an address that was checked (the name
   is kept for Host and SNI), so a second lookup cannot answer differently (DNS rebinding).
   HTTP/1.1 only, no redirects (the caller follows and checks each hop), no proxies, one
   connection per request, bounded headers and body. One deadline covers the whole exchange:
   lookup, connect, TLS, writes and reads."
  (:require [clojure.string :as str])
  (:import (java.io ByteArrayOutputStream IOException InputStream OutputStream)
           (java.net InetAddress InetSocketAddress Socket SocketTimeoutException URI
                     UnknownHostException)
           (java.nio.charset Charset StandardCharsets)
           (java.util Arrays)
           (javax.net.ssl SNIHostName SSLSocket SSLSocketFactory)))

(defn- fail
  ([msg] (fail msg nil))
  ([msg cause] (throw (ex-info msg {:type :outbound/failed} cause))))

(defn- remaining-ms
  [deadline]
  (quot (- deadline (System/nanoTime)) 1000000))

;;; address checks

(defn- parse-ipv4
  [s]
  (let [parts (str/split s #"\.")]
    (when-not (and (= 4 (count parts)) (every? #(re-matches #"\d{1,3}" %) parts)
                   (every? #(<= (parse-long %) 255) parts))
      (throw (IllegalArgumentException. (str "invalid IPv4 address " (pr-str s)))))
    (byte-array (map #(unchecked-byte (parse-long %)) parts))))

(defn- parse-entry
  "[address-bytes prefix-bits] for an IP or CIDR entry (a bare IP is a full-length prefix), nil
   for a host name. Throws IllegalArgumentException for a malformed address or prefix."
  [entry]
  (let [e (str/lower-case entry)
        [ip bits] (str/split e #"/" 2)
        v4? (re-matches #"\d+\.\d+\.\d+\.\d+" ip)
        v6? (re-matches #"[0-9a-f:]*:[0-9a-f:.]*" ip)]
    (cond
      (not (or v4? v6?))
      (when bits (throw (IllegalArgumentException. (str "invalid CIDR " (pr-str entry)))))

      :else
      (let [net (if v4?
                  (parse-ipv4 ip)
                  (try (.getAddress (InetAddress/getByName ip))
                       (catch UnknownHostException _
                         (throw (IllegalArgumentException. (str "invalid IPv6 address " (pr-str ip)))))))
            size (* 8 (alength ^bytes net))
            n (if bits
                (if (re-matches #"\d{1,3}" bits)
                  (parse-long bits)
                  (throw (IllegalArgumentException. (str "invalid prefix length in " (pr-str entry)))))
                size)]
        (when-not (<= 0 n size)
          (throw (IllegalArgumentException.
                  (str "prefix length in " (pr-str entry) " must be 0 to " size))))
        [net n]))))

(defn entry-error
  "A message if an :allow-private entry is malformed, else nil. Host names (and *.domain) are
   accepted as is; anything shaped like an IP address or CIDR must parse."
  [entry]
  (try (parse-entry entry) nil
       (catch IllegalArgumentException e (ex-message e))))

(defn- in-cidr?
  [^bytes addr [^bytes net bits]]
  (and (= (alength addr) (alength net))
       (let [full (quot bits 8)
             part (rem bits 8)]
         (and (Arrays/equals addr 0 full net 0 full)
              (or (zero? part)
                  (let [mask (bit-and 0xff (bit-shift-left 0xff (- 8 part)))]
                    (= (bit-and (aget addr full) mask) (bit-and (aget net full) mask))))))))

(def ^:private reserved
  (mapv parse-entry ["0.0.0.0/8" "10.0.0.0/8" "100.64.0.0/10" "127.0.0.0/8" "169.254.0.0/16"
                     "172.16.0.0/12" "192.0.0.0/24" "192.0.2.0/24" "192.88.99.0/24"
                     "192.168.0.0/16" "198.18.0.0/15" "198.51.100.0/24" "203.0.113.0/24"
                     "224.0.0.0/4" "240.0.0.0/4"
                     "::/96" "100::/64" "2001::/32" "2001:db8::/32" "64:ff9b:1::/48" "fc00::/7"
                     "fe80::/10" "fec0::/10" "ff00::/8"]))

(def ^:private nat64 (parse-entry "64:ff9b::/96"))
(def ^:private six-to-four (parse-entry "2002::/16"))

(defn blocked?
  "True for a loopback, private, link-local (including cloud metadata), shared, multicast or
   otherwise reserved address, and for IPv6 forms that embed one."
  [^InetAddress a]
  (let [b (.getAddress a)]
    (boolean
     (or (some #(in-cidr? b %) reserved)
         (when (= 16 (alength b))
           (when-let [v4 (cond (in-cidr? b nat64) (Arrays/copyOfRange b 12 16)
                               (in-cidr? b six-to-four) (Arrays/copyOfRange b 2 6))]
             (blocked? (InetAddress/getByAddress v4))))))))

(defn- name-match?
  [entry host]
  (if (str/starts-with? entry "*.")
    (str/ends-with? host (subs entry 1))
    (= entry host)))

(defn- exempt?
  "Whether the operator's allow-private entries (host names, *.domain, IPs or CIDRs) cover host
   or address."
  [entries host ^InetAddress a]
  (boolean
   (some (fn [entry]
           (or (name-match? (str/lower-case entry) (str/lower-case host))
               (when-let [net (try (parse-entry entry) (catch IllegalArgumentException _ nil))]
                 (in-cidr? (.getAddress a) net))))
         entries)))

(defn- lookup
  [host]
  (try (vec (InetAddress/getAllByName host))
       (catch UnknownHostException e (fail (str "cannot resolve host " host) e))))

(defn- bounded
  "Runs f on a daemon thread, abandoning it (interrupted) after ms."
  [f ms]
  (when-not (pos? ms) (fail "timed out"))
  (let [p (promise)
        t (Thread/startVirtualThread
           #(deliver p (try {:ok (f)} (catch Throwable e {:err e}))))
        r (deref p ms ::timeout)]
    (cond
      (= ::timeout r) (do (.interrupt t) (fail "timed out"))
      (:err r) (throw (:err r))
      :else (:ok r))))

(defn resolve-host
  "The addresses of host, looked up once (within :timeout-ms when given). With :block-private?
   every one must be public (or covered by :allow-private); a name with any blocked address is
   refused whole. :resolver replaces the system lookup (tests)."
  [host {:keys [block-private? allow-private resolver timeout-ms]}]
  (let [f (or resolver lookup)
        addrs (if timeout-ms (bounded #(f host) timeout-ms) (f host))]
    (when (empty? addrs) (fail (str "cannot resolve host " host)))
    (when block-private?
      (when (some #(and (blocked? %) (not (exempt? allow-private host %))) addrs)
        (fail (str "host " host " resolves to a private or reserved address (blocked)"))))
    addrs))

;;; HTTP/1.1

(def ^:private max-line 8192)
(def ^:private max-header-bytes 65536)

(defn- read-line*
  "A line without its terminator. The stream ending before the line does is a failure."
  [^InputStream in deadline]
  (let [out (ByteArrayOutputStream.)]
    (loop []
      (when (> (System/nanoTime) deadline) (fail "timed out"))
      (let [c (.read in)]
        (cond
          (neg? c) (fail "response truncated")
          (= c 10) nil
          :else (do (when (>= (.size out) max-line) (fail "response header line too long"))
                    (.write out c)
                    (recur)))))
    (str/replace (.toString out "ISO-8859-1") #"\r\z" "")))

(defn- read-headers
  [in deadline]
  (loop [acc {} total 0]
    (let [line (read-line* in deadline)
          total (+ total (count line))]
      (cond
        (> total max-header-bytes) (fail "response headers too large")
        (str/blank? line) acc
        :else (let [i (str/index-of line ":")]
                (when-not (and i (pos? i)) (fail "malformed response header"))
                (let [k (str/lower-case (subs line 0 i))
                      v (str/trim (subs line (inc i)))]
                  (recur (update acc k #(if % (str % ", " v) v)) total)))))))

(defn- read-n
  "Appends n bytes (or to the end of the stream when n is nil) to out, failing past max."
  [^InputStream in ^ByteArrayOutputStream out n max deadline]
  (let [buf (byte-array 8192)]
    (loop [left n]
      (when (> (System/nanoTime) deadline) (fail "timed out"))
      (when (or (nil? left) (pos? left))
        (let [r (.read in buf 0 (int (if left (min 8192 left) 8192)))]
          (cond
            (neg? r) (when left (fail "response body truncated"))
            :else (do (when (> r (- max (.size out)))
                        (fail (str "response exceeds " max " bytes")))
                      (.write out buf 0 r)
                      (recur (some-> left (- r))))))))))

(defn- chunk-size
  [line]
  (let [s (str/trim (first (str/split line #";" 2)))]
    (when-not (re-matches #"[0-9a-fA-F]{1,16}" s) (fail "malformed chunk size"))
    (try (Long/parseLong s 16)
         (catch NumberFormatException _ (fail "malformed chunk size")))))

(defn- read-chunked
  [^InputStream in ^ByteArrayOutputStream out max deadline]
  (loop []
    (let [size (chunk-size (read-line* in deadline))]
      (if (zero? size)
        (loop [] (when-not (str/blank? (read-line* in deadline)) (recur)))
        (do (when (or (neg? size) (> size (- max (.size out))))
              (fail (str "response exceeds " max " bytes")))
            (read-n in out size max deadline)
            (when-not (str/blank? (read-line* in deadline)) (fail "malformed chunk"))
            (recur))))))

(defn- read-body
  [in method status headers max deadline]
  (let [out (ByteArrayOutputStream.)
        cl (get headers "content-length")
        ce (some-> (get headers "content-encoding") str/trim str/lower-case)]
    (cond
      (or (= :head method) (<= 100 status 199) (#{204 304} status)) nil
      (not (contains? #{nil "" "identity"} ce)) (fail (str "unsupported content-encoding " ce))
      (some-> (get headers "transfer-encoding") str/lower-case (str/includes? "chunked"))
      (read-chunked in out max deadline)
      cl (let [n (try (Long/parseLong (str/trim cl))
                      (catch NumberFormatException _ (fail "malformed content-length")))]
           (when (or (neg? n) (> n max)) (fail (str "response exceeds " max " bytes")))
           (read-n in out n max deadline))
      :else (read-n in out nil max deadline))
    (.toByteArray out)))

(defn- decode
  [^bytes bs content-type]
  (let [cs (or (second (re-find #"(?i)charset\s*=\s*\"?([^\s;\"]+)" (str content-type))) "UTF-8")]
    (String. bs ^Charset (try (Charset/forName ^String cs) (catch Exception _ StandardCharsets/UTF_8)))))

(def ^:private token #"[!#$%&'*+.^_`|~0-9A-Za-z-]+")

(def ^:private methods-allowed #{"GET" "HEAD" "POST" "PUT" "PATCH" "DELETE" "OPTIONS"})

(defn valid-method?
  "Whether m (a string or keyword, any case) is a token naming an allowed HTTP method."
  [m]
  (let [s (when (or (string? m) (keyword? m)) (name m))]
    (boolean (and s (re-matches token s) (contains? methods-allowed (str/upper-case s))))))

(def ^:private own-headers #{"host" "content-length" "connection" "transfer-encoding" "upgrade" "expect"})

(defn- write-request
  [^OutputStream out method ^URI u ^String host-header headers ^bytes body]
  (let [path (str (let [p (.getRawPath u)] (if (str/blank? p) "/" p))
                  (some->> (.getRawQuery u) (str "?")))
        user (into {} (remove (fn [[k _]] (own-headers (str/lower-case k)))) headers)
        _ (doseq [[k v] user]
            (when-not (and (re-matches token k) (not (re-find #"[\r\n\u0000]" v)))
              (fail (str "invalid header " (pr-str k)))))
        head (str (str/upper-case (name method)) " " path " HTTP/1.1\r\n"
                  "Host: " host-header "\r\n"
                  "Connection: close\r\n"
                  "Accept-Encoding: identity\r\n"
                  (when-not (some #(= "user-agent" (str/lower-case %)) (keys user))
                    "User-Agent: wf-http-connector\r\n")
                  (when (or body (#{:post :put :patch} method))
                    (str "Content-Length: " (if body (alength body) 0) "\r\n"))
                  (apply str (map (fn [[k v]] (str k ": " v "\r\n")) user))
                  "\r\n")]
    (when (re-find #"[\r\n\u0000]" path) (fail "invalid url"))
    (.write out (.getBytes head StandardCharsets/ISO_8859_1))
    (when body (.write out body))
    (.flush out)))

(defn- try-connect
  "A connected socket, or the IOException."
  [^InetAddress a port ms]
  (let [s (Socket.)]
    (try (.connect s (InetSocketAddress. a (int port)) (int ms))
         s
         (catch IOException e
           (try (.close s) (catch IOException _ nil))
           e))))

(defn- connect
  "A socket to the first address that accepts, in the order resolved, each attempt limited by
   what is left of the deadline."
  ^Socket [addrs port deadline]
  (loop [as (seq addrs) err nil]
    (let [ms (remaining-ms deadline)]
      (cond
        (<= ms 0) (fail "timed out" err)
        (empty? as) (fail (str "cannot connect: " (some-> ^Throwable err ex-message)) err)
        :else (let [r (try-connect (first as) port ms)]
                (if (instance? Socket r) r (recur (next as) r)))))))

(defn- tls
  [^Socket raw host port]
  (let [^SSLSocket s (.createSocket ^SSLSocketFactory (SSLSocketFactory/getDefault) raw ^String host (int port) true)
        p (.getSSLParameters s)]
    (.setEndpointIdentificationAlgorithm p "HTTPS")
    (when-not (or (re-matches #"[\d.]+" host) (str/includes? host ":"))
      (.setServerNames p [(SNIHostName. ^String host)]))
    (.setSSLParameters s p)
    (.startHandshake s)
    s))

(defn- watch
  "Closes sock at the deadline unless the returned promise is delivered first; sets expired."
  [^Socket sock deadline expired]
  (let [done (promise)]
    (Thread/startVirtualThread
     #(when (= ::timeout (deref done (max 1 (remaining-ms deadline)) ::timeout))
        (reset! expired true)
        (try (.close sock) (catch IOException _ nil))))
    done))

(defn- parse-target
  [url]
  (let [u (try (URI. (str url)) (catch Exception _ (fail "invalid url")))
        scheme (some-> (.getScheme u) str/lower-case)]
    (when-not (and (#{"http" "https"} scheme) (.getHost u)) (fail "invalid url"))
    u))

(defn request
  "One HTTP/1.1 exchange, without following redirects. Options: :method (keyword), :url,
   :headers (string map), :body (string), :timeout-ms (the whole exchange), :max-bytes (largest
   body), and resolve-host's. Returns {:status :headers :body}: header names lower case, values
   joined with a comma, the body decoded by its charset."
  [{:keys [method url headers body timeout-ms max-bytes] :as opts}]
  (when-not (valid-method? method) (fail (str "invalid method " (pr-str method))))
  (let [method (keyword (str/lower-case (name method)))
        u (parse-target url)
        https? (= "https" (str/lower-case (.getScheme u)))
        host (let [h (.getHost u)] (if (str/starts-with? h "[") (subs h 1 (dec (count h))) h))
        port (let [p (.getPort u)] (if (neg? p) (if https? 443 80) p))
        default? (= port (if https? 443 80))
        deadline (+ (System/nanoTime) (* 1000000 (long timeout-ms)))
        addrs (resolve-host host (assoc opts :timeout-ms (remaining-ms deadline)))
        raw (connect addrs port deadline)
        expired (atom false)
        done (watch raw deadline expired)]
    (try
      (.setSoTimeout raw (int (max 1 (remaining-ms deadline))))
      (let [sock (if https? (tls raw host port) raw)
            in (java.io.BufferedInputStream. (.getInputStream sock))]
        (write-request (.getOutputStream sock) method u
                       (str (.getHost u) (when-not default? (str ":" port)))
                       headers (some-> body (.getBytes StandardCharsets/UTF_8)))
        (loop []
          (let [status-line (read-line* in deadline)
                [_ code] (re-matches #"HTTP/1\.[01] (\d{3})(?: .*)?" status-line)
                _ (when-not code (fail "malformed response status line"))
                status (parse-long code)
                hs (read-headers in deadline)]
            (if (and (<= 100 status 199) (not= 101 status))
              (recur)
              {:status status
               :headers hs
               :body (decode (read-body in method status hs max-bytes deadline) (get hs "content-type"))}))))
      (catch IOException e
        (cond
          (or @expired (instance? SocketTimeoutException e)) (fail "timed out" e)
          (instance? javax.net.ssl.SSLException e) (fail (str "tls failed: " (ex-message e)) e)
          :else (fail (str "connection failed: " (ex-message e)) e)))
      (finally
        (deliver done true)
        (try (.close raw) (catch IOException _ nil))))))
