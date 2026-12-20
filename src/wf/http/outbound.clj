(ns wf.http.outbound
  "Outbound HTTP for the http-connector and OIDC fetches (SECURITY-REVIEW 6, 14). A host is
  resolved once, every address is checked against the private, loopback, link-local, metadata
  and other reserved ranges, and the connection goes to an address that was checked (the name
  is kept for Host and SNI), so a second lookup cannot answer differently (DNS rebinding).
  HTTP/1.1 only, no redirects (the caller follows and checks each hop), bounded headers and
  body, one deadline for the whole exchange."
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

;;; address checks

(defn- cidr
  [s]
  (let [[a bits] (str/split s #"/")]
    [(.getAddress (InetAddress/getByName ^String a)) (parse-long bits)]))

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
  (mapv cidr ["0.0.0.0/8" "10.0.0.0/8" "100.64.0.0/10" "127.0.0.0/8" "169.254.0.0/16"
              "172.16.0.0/12" "192.0.0.0/24" "192.0.2.0/24" "192.168.0.0/16" "198.18.0.0/15"
              "198.51.100.0/24" "203.0.113.0/24" "224.0.0.0/4" "240.0.0.0/4"
              "::/96" "100::/64" "2001:db8::/32" "fc00::/7" "fe80::/10" "fec0::/10" "ff00::/8"]))

(def ^:private nat64 (cidr "64:ff9b::/96"))
(def ^:private six-to-four (cidr "2002::/16"))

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
           (let [e (str/lower-case entry)]
             (or (name-match? e (str/lower-case host))
                 (and (or (re-matches #"\d+\.\d+\.\d+\.\d+(/\d+)?" e)
                          (re-matches #"[0-9a-f:]*:[0-9a-f:.]*(/\d+)?" e))
                      (let [[ip bits] (str/split e #"/")
                            net (.getAddress (InetAddress/getByName ^String ip))]
                        (in-cidr? (.getAddress a) [net (or (some-> bits parse-long)
                                                           (* 8 (alength net)))]))))))
         entries)))

(defn- lookup
  [host]
  (try (vec (InetAddress/getAllByName host))
       (catch UnknownHostException e (fail (str "cannot resolve host " host) e))))

(defn resolve-host
  "The addresses of host, looked up once. With :block-private? every one must be public (or
  covered by :allow-private); a name with any blocked address is refused whole. :resolver
  replaces the system lookup (tests)."
  [host {:keys [block-private? allow-private resolver]}]
  (let [addrs ((or resolver lookup) host)]
    (when (empty? addrs) (fail (str "cannot resolve host " host)))
    (when block-private?
      (when (some #(and (blocked? %) (not (exempt? allow-private host %))) addrs)
        (fail (str "host " host " resolves to a private or reserved address (blocked)"))))
    addrs))

;;; HTTP/1.1

(def ^:private max-line 8192)
(def ^:private max-header-bytes 65536)

(defn- read-line*
  [^InputStream in deadline]
  (let [out (ByteArrayOutputStream.)]
    (loop []
      (when (> (System/nanoTime) deadline) (fail "timed out"))
      (let [c (.read in)]
        (cond
          (neg? c) (when (zero? (.size out)) (fail "connection closed before a response"))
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
            :else (do (when (> (+ (.size out) r) max)
                        (fail (str "response exceeds " max " bytes")))
                      (.write out buf 0 r)
                      (recur (some-> left (- r))))))))))

(defn- read-chunked
  [^InputStream in out max deadline]
  (loop []
    (let [line (read-line* in deadline)
          size (try (Long/parseLong (str/trim (first (str/split line #";"))) 16)
                    (catch NumberFormatException _ (fail "malformed chunk size")))]
      (if (zero? size)
        (loop [] (when-not (str/blank? (read-line* in deadline)) (recur)))
        (do (when (> (+ (.size ^ByteArrayOutputStream out) size) max)
              (fail (str "response exceeds " max " bytes")))
            (read-n in out size max deadline)
            (read-line* in deadline)
            (recur))))))

(defn- read-body
  [in method status headers max deadline]
  (let [out (ByteArrayOutputStream.)
        cl (get headers "content-length")]
    (cond
      (or (= :head method) (<= 100 status 199) (#{204 304} status)) nil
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

(defn- connect
  "A socket to the first address that accepts, in the order resolved."
  ^Socket [addrs port timeout-ms]
  (let [last-error (volatile! nil)]
    (or (some (fn [^InetAddress a]
                (let [s (Socket.)]
                  (try (.connect s (InetSocketAddress. a (int port)) (int timeout-ms))
                       (.setSoTimeout s (int timeout-ms))
                       s
                       (catch IOException e
                         (vreset! last-error e)
                         (.close s)
                         nil))))
              addrs)
        (fail (str "cannot connect: " (some-> @last-error ex-message)) @last-error))))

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

(defn request
  "One HTTP/1.1 exchange, without following redirects. Options: :method (keyword), :url,
  :headers (string map), :body (string), :timeout-ms (connect, each read and the whole
  exchange), :max-bytes (largest body), and resolve-host's. Returns {:status :headers :body}:
  header names lower case, values joined with a comma, the body decoded by its charset."
  [{:keys [method url headers body timeout-ms max-bytes] :as opts}]
  (let [u (URI. url)
        https? (= "https" (str/lower-case (.getScheme u)))
        host (let [h (.getHost u)] (if (str/starts-with? h "[") (subs h 1 (dec (count h))) h))
        port (let [p (.getPort u)] (if (neg? p) (if https? 443 80) p))
        default? (= port (if https? 443 80))
        deadline (+ (System/nanoTime) (* 1000000 (long timeout-ms)))
        addrs (resolve-host host opts)
        raw (connect addrs port timeout-ms)]
    (try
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
      (catch SocketTimeoutException e (fail "timed out" e))
      (catch java.net.SocketException e (fail (str "connection failed: " (ex-message e)) e))
      (catch javax.net.ssl.SSLException e (fail (str "tls failed: " (ex-message e)) e))
      (finally (try (.close raw) (catch IOException _ nil))))))
