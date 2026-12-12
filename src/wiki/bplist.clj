(ns wiki.bplist
  "A reader for Apple's binary property lists (`bplist00`), as in a Safari .webarchive.
  Dicts become maps (string keys), arrays vectors, data byte arrays, strings strings,
  integers longs, reals doubles, booleans, null nil, dates java.util.Date. Written here
  rather than taken from a library: the format is a trailer, an offset table and objects,
  and the program stays free of a dependency (and the deployed container of plutil).
  A malformed file is a :wiki/error ('corrupt property list'): every length and offset
  is checked against the object area, each object is decoded once (a shared one is
  shared), and a reference back to an object being decoded is refused."
  (:import (java.nio ByteBuffer)
           (java.nio.charset StandardCharsets)
           (java.util Arrays Date)))

(defn- fail [msg] (throw (ex-info msg {:wiki/error true})))
(defn- corrupt [] (fail "corrupt property list"))

(defn- uint [^bytes bs off n]
  (loop [i 0 acc 0]
    (if (< i n)
      (recur (inc i) (Math/addExact (Math/multiplyExact acc 256) (long (bit-and 0xff (aget bs (+ off i))))))
      acc)))

(defn- parse* [^bytes bs]
  (let [n (alength bs)]
    (when (or (< n 40) (not= "bplist00" (String. bs 0 8 StandardCharsets/ISO_8859_1)))
      (fail "not a binary property list (bplist00)"))
    (let [t      (- n 32)
          osize  (uint bs (+ t 6) 1)
          rsize  (uint bs (+ t 7) 1)
          nobj   (uint bs (+ t 8) 8)
          root   (uint bs (+ t 16) 8)
          table  (uint bs (+ t 24) 8)
          _      (when-not (and (<= 1 osize 8) (<= 1 rsize 8) (<= 0 nobj n) (<= 0 root) (< root nobj)
                                (<= 8 table t) (<= (* nobj osize) (- t table)))
                   (corrupt))
          ;; a read of len bytes at off lies in the object area [8, table)
          chk    (fn [off len] (when-not (and (<= 8 off) (<= 0 len) (<= (+ off len) table)) (corrupt)) off)
          offset (fn [i] (chk (uint bs (+ table (* i osize)) osize) 1))
          ;; -> [count data-offset] of an object whose low nibble `l` is a length
          len    (fn [off l]
                   (if (< l 15)
                     [l (inc off)]
                     (let [m (bit-and 0xff (aget bs (chk (inc off) 1)))
                           k (bit-shift-left 1 (bit-and 0x0f m))]
                       (when-not (and (= 1 (bit-shift-right m 4)) (<= k 8)) (corrupt))
                       (chk (+ off 2) k)
                       (let [c (uint bs (+ off 2) k)] (when-not (<= 0 c n) (corrupt)) [c (+ off 2 k)]))))
          memo   (object-array nobj)
          state  (byte-array nobj)           ; 0 not yet, 1 under way, 2 done
          obj    (fn obj [i]
                   (when-not (< -1 i nobj) (corrupt))
                   (case (aget state i)
                     2 (aget memo i)
                     1 (fail "corrupt property list (an object contains itself)")
                     (do
                       (aset state i (byte 1))
                       (let [v (let [off (offset i)
                                     b   (bit-and 0xff (aget bs off))
                                     hi  (bit-shift-right b 4)
                                     lo  (bit-and b 0x0f)
                                     buf (fn [o k] (chk o k) (ByteBuffer/wrap bs (int o) (int k)))
                                     refs (fn [c o] ; c references of rsize bytes from o
                                            (chk o (* c rsize))
                                            (fn [j] (uint bs (+ o (* j rsize)) rsize)))]
                                 (case hi
                                   0 (case lo 0 nil 8 false 9 true (corrupt))
                                   1 (let [k (bit-shift-left 1 lo)]
                                       (when-not (<= k 8) (corrupt))
                                       (chk (inc off) k)
                                       (if (= k 8) (.getLong (buf (inc off) 8)) (uint bs (inc off) k)))
                                   2 (let [k (bit-shift-left 1 lo)]
                                       (case (int k)
                                         8 (.getDouble (buf (inc off) 8))
                                         4 (double (.getFloat (buf (inc off) 4)))
                                         (corrupt)))
                                   3 (Date. (+ 978307200000 (long (* 1000 (.getDouble (buf (inc off) 8))))))
                                   4 (let [[c o] (len off lo)] (chk o c) (Arrays/copyOfRange bs (int o) (int (+ o c))))
                                   5 (let [[c o] (len off lo)] (chk o c) (String. bs (int o) (int c) StandardCharsets/US_ASCII))
                                   6 (let [[c o] (len off lo)] (chk o (* 2 c)) (String. bs (int o) (int (* 2 c)) StandardCharsets/UTF_16BE))
                                   8 (do (chk (inc off) (inc lo)) (uint bs (inc off) (inc lo)))
                                   10 (let [[c o] (len off lo) ref (refs c o)] (mapv #(obj (ref %)) (range c)))
                                   13 (let [[c o] (len off lo) ref (refs (* 2 c) o)]
                                        (into {} (map (fn [j] [(obj (ref j)) (obj (ref (+ c j)))])) (range c)))
                                   (corrupt)))]
                         (aset memo i v)
                         (aset state i (byte 2))
                         v)))) ]
      (obj root))))

(defn parse
  "bplist00 bytes -> the root value. A :wiki/error ex-info when it is not one or is corrupt."
  [^bytes bs]
  (try (parse* bs)
       (catch clojure.lang.ExceptionInfo e (throw e))
       (catch StackOverflowError _ (fail "corrupt property list (nested too deeply)"))
       (catch RuntimeException _ (corrupt))))
