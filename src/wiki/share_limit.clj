(ns wiki.share-limit
  "A limit on guessing share links' names (wiki page share-edge-mirror, \"Guessing
  a name\"): the misses one source makes at /s/<name> are counted, and a source that
  has made `:misses` of them within `:window-ms` is answered 429 for `:block-ms` —
  whatever name it asks, without the name being looked up, so a blocked source
  learns nothing by going on.

  Only a miss counts (a name that is none, expired or revoked): reading a live share
  never does, however many files it takes. And a source goes on reading the shares
  it had already opened while it is blocked — the digests of their names are kept
  with it — so a reader behind an address that someone else got blocked is not cut
  off from a share they were reading.

  The table is in memory, lost when the server stops, and bounded (`:sources`
  entries; `:opened` names a source): when it is full what has lapsed is dropped,
  then the entries longest unseen.

  Who a source is, `source` says: the address of the socket's peer — an IPv6
  address as its /64, which is what one subscriber holds. A peer on this machine
  is a proxy or a tunnel, or the operator: it is a source only where the server
  was told the header its proxy puts the visitor's address in (`serve
  --share-tunnel cloudflared`: CF-Connecting-IP; `--share-proxy-header NAME`),
  and is not limited otherwise — every visitor behind a proxy the server knows
  nothing of would be one source, and one of them could shut the rest out. A header
  is never believed from a peer that is not this machine, and X-Forwarded-For
  never unless it is the header named."
  (:require [clojure.string :as str])
  (:import (java.net InetAddress Inet6Address)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(def limits
  "The rule: `:misses` within `:window-ms` block a source for `:block-ms`; the table
  holds `:sources` sources and `:opened` names for each."
  {:misses 20 :window-ms (* 10 60 1000) :block-ms (* 10 60 1000) :sources 4096 :opened 8})

(defonce ^:private table (atom {}))

(defn clear! "Forget every source (a test's)." [] (reset! table {}))

(defn size "How many sources are held." [] (count @table))

(def ^:private loopback #{"127.0.0.1" "::1" "0:0:0:0:0:0:0:1"})

(defn- canonical
  "An address literal as a source: IPv4 as written, IPv6 as its /64 — or nil for
  what is not an address (never a name: nothing is looked up)."
  [s]
  (let [s (some-> s str str/trim)]
    (when (and s (re-matches #"[0-9A-Fa-f:.]{2,45}" s))
      (try
        (let [a (InetAddress/getByName s)]
          (if (instance? Inet6Address a)
            (str (str/join ":" (for [[hi lo] (partition 2 (take 8 (.getAddress a)))]
                                 (format "%02x%02x" hi lo)))
                 "::/64")
            (.getHostAddress a)))
        (catch Exception _ nil)))))

(defn source
  "Who a request is from, for the limit, or nil where it is not limited: `peer` (the
  socket's), or — the peer being this machine — the address in the header the
  server was told its proxy sets (`proxy-header`, lower case; nil: told none)."
  [peer headers proxy-header]
  (if (contains? loopback peer)
    (when proxy-header (canonical (get headers proxy-header)))
    (canonical peer)))

(defn- digest [^String name]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" %) (.digest md (.getBytes name StandardCharsets/UTF_8))))))

(defn refused
  "The seconds a blocked source is to wait before asking `name` again, or nil where
  it is answered: it is not blocked, or it had opened that share before."
  [src name now]
  (when src
    (when-let [{:keys [until opened]} (get @table src)]
      (when (and until (< now until) (not (contains? opened (digest name))))
        (max 1 (long (Math/ceil (/ (- until now) 1000.0))))))))

(defn- pruned
  "The table within its bound: what has lapsed dropped, then the longest unseen."
  [m now]
  (let [{:keys [sources window-ms]} limits]
    (if (<= (count m) sources)
      m
      (let [live (into {} (filter (fn [[_ {:keys [until seen]}]]
                                    (or (and until (< now until)) (< (- now seen) window-ms))))
                       m)]
        (if (<= (count live) sources)
          live
          (into {} (take (quot sources 2) (sort-by (comp - :seen val) live))))))))

(defn miss!
  "Count a miss by `src`; block it where that is one too many."
  [src now]
  (when src
    (let [{:keys [misses window-ms block-ms]} limits]
      (swap! table
             (fn [m]
               (let [e (get m src)
                     e (if (and (:since e) (< (- now (:since e)) window-ms)) e (assoc e :n 0 :since now))
                     n (inc (:n e))
                     e (if (>= n misses)
                         (assoc e :n 0 :since now :until (+ now block-ms))
                         (assoc e :n n))]
                 (pruned (assoc m src (assoc e :seen now)) now)))))
    nil))

(defn hit!
  "Note that `src` opened the live share `name`: it goes on reading it if blocked."
  [src name now]
  (when src
    (let [d (digest name)]
      (when-not (contains? (:opened (get @table src)) d)
        (swap! table
               (fn [m]
                 (let [e      (get m src)
                       opened (:opened e #{})
                       opened (if (>= (count opened) (:opened limits)) #{} opened)]
                   (pruned (assoc m src (assoc e :opened (conj opened d) :seen now)) now))))))
    nil))
