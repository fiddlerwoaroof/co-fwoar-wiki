(ns wiki.npy
  "Read and write numpy .npy files holding a 2-D little-endian float32 array (the
  format of embeddings/doc.npy and chunks.npy), and the float32 arithmetic the
  embedding code needs, done the way numpy does it so stored vectors stay
  bit-identical.

  A matrix is {:rows n :cols d :data float-array} in row-major order."
  (:require [clojure.string :as str])
  (:import (java.io File)
           (java.nio ByteBuffer ByteOrder)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files OpenOption)))

(set! *warn-on-reflection* true)
(set! *unchecked-math* true)

(defn matrix [rows cols ^floats data]
  {:rows rows :cols cols :data data})

(defn zeros [rows cols]
  (matrix rows cols (float-array (* (long rows) (long cols)))))

(defn load-matrix
  "Read a v1/v2 .npy file of dtype <f4, C order, 2-D."
  [^File f]
  (let [bytes  (Files/readAllBytes (.toPath f))
        buf    (.order (ByteBuffer/wrap bytes) ByteOrder/LITTLE_ENDIAN)
        major  (int (aget bytes 6))
        hlen   (if (= major 1)
                 (bit-and (int (.getShort buf 8)) 0xffff)
                 (.getInt buf 8))
        start  (if (= major 1) 10 12)
        header (String. bytes (int start) (int hlen) StandardCharsets/ISO_8859_1)
        [_ r c] (re-find #"'shape':\s*\((\d+),\s*(\d+)\)" header)]
    (when-not (and (= (aget bytes 0) (unchecked-byte 0x93))
                   (str/includes? header "'<f4'")
                   (str/includes? header "'fortran_order': False")
                   r)
      (throw (ex-info "npy: expected a 2-D little-endian float32 C-order array"
                      {:file (str f) :header header})))
    (let [rows (parse-long r)
          cols (parse-long c)
          data (float-array (* rows cols))]
      (.position buf (int (+ start hlen)))
      (.get (.asFloatBuffer buf) data)
      (matrix rows cols data))))

(defn save-matrix
  "Write a matrix as numpy.save does (format 1.0, header padded to 64 bytes)."
  [^File f {:keys [rows cols ^floats data]}]
  (let [dict   (str "{'descr': '<f4', 'fortran_order': False, 'shape': (" rows ", " cols "), }")
        pad    (mod (- 64 (mod (+ 10 (count dict) 1) 64)) 64)
        header (str dict (apply str (repeat pad \space)) "\n")
        buf    (.order (ByteBuffer/allocate (+ 10 (count header) (* 4 (alength data))))
                       ByteOrder/LITTLE_ENDIAN)]
    (.put buf (byte-array (map unchecked-byte [0x93 (int \N) (int \U) (int \M) (int \P) (int \Y) 1 0])))
    (.putShort buf (unchecked-short (count header)))
    (.put buf (.getBytes header StandardCharsets/ISO_8859_1))
    (.put (.asFloatBuffer buf) data)
    (Files/write (.toPath f) (.array buf) ^"[Ljava.nio.file.OpenOption;" (make-array OpenOption 0))
    nil))

(defn row
  "Copy of row i."
  ^floats [{:keys [cols ^floats data]} i]
  (let [cols (long cols) i (long i)]
    (java.util.Arrays/copyOfRange data (* i cols) (* (inc i) cols))))

(defn rows-slice
  "Rows [start, start+n) as a matrix."
  [{:keys [cols ^floats data]} start n]
  (let [cols (long cols) start (long start) n (long n)]
    (matrix n cols (java.util.Arrays/copyOfRange data (* start cols) (* (+ start n) cols)))))

(defn vstack
  "Concatenate matrices (or single rows as float-arrays) vertically."
  [cols parts]
  (let [arrays (map #(if (map? %) (:data %) %) parts)
        total  (long (reduce + (map #(alength ^floats %) arrays)))
        out    (float-array total)]
    (reduce (fn [^long off ^floats a]
              (System/arraycopy a 0 out off (alength a))
              (+ off (alength a)))
            0 arrays)
    (matrix (quot total (long cols)) cols out)))

(defn- pairwise-sum-sq
  "Sum of squares of data[off, off+n) in float32, in numpy's pairwise summation
  order (add.reduce along a contiguous axis), so norms match numpy's bit for bit."
  ^double [^floats a ^long off ^long n]
  (cond
    (< n 8)
    (loop [i 0, s (float 0.0)]
      (if (< i n)
        (let [x (aget a (+ off i))] (recur (inc i) (float (+ s (float (* x x))))))
        (double s)))

    (<= n 128)
    (let [r (float-array 8)]
      (dotimes [k 8]
        (let [x (aget a (+ off k))] (aset r k (float (* x x)))))
      (loop [i 8]
        (when (<= (+ i 8) n)
          (dotimes [k 8]
            (let [x (aget a (+ off i k))]
              (aset r k (float (+ (aget r k) (float (* x x)))))))
          (recur (+ i 8))))
      (let [res (float (+ (float (+ (float (+ (aget r 0) (aget r 1))) (float (+ (aget r 2) (aget r 3)))))
                          (float (+ (float (+ (aget r 4) (aget r 5))) (float (+ (aget r 6) (aget r 7)))))))]
        (loop [i (* 8 (quot n 8)), s res]
          (if (< i n)
            (let [x (aget a (+ off i))] (recur (inc i) (float (+ s (float (* x x))))))
            (double s)))))

    :else
    (let [n2 (quot n 2)
          n2 (- n2 (rem n2 8))]
      (double (float (+ (float (pairwise-sum-sq a off n2))
                        (float (pairwise-sum-sq a (+ off n2) (- n n2)))))))))

(defn l2norm!
  "L2-normalize every row in place (zero rows are left alone), as embed_lib.l2norm."
  [{:keys [rows cols ^floats data] :as m}]
  (let [rows (long rows) cols (long cols)]
    (dotimes [i rows]
      (let [off  (* i cols)
            norm (float (Math/sqrt (float (pairwise-sum-sq data off cols))))
            norm (if (zero? norm) (float 1.0) norm)]
        (dotimes [j cols]
          (aset data (+ off j) (float (/ (aget data (+ off j)) norm))))))
    m))

(defn dot
  "Dot product of row i of a matrix with a vector (float32 accumulation)."
  ^double [{:keys [cols ^floats data]} ^long i ^floats v]
  (let [cols (long cols) off (* i cols)]
    (loop [j 0, s (float 0.0)]
      (if (< j cols)
        (recur (inc j) (float (+ s (float (* (aget data (+ off j)) (aget v j))))))
        (double s)))))

(defn mat-vec
  "matrix @ vector -> float-array of length rows."
  ^floats [{:keys [rows] :as m} ^floats v]
  (let [rows (long rows) out (float-array rows)]
    (dotimes [i rows] (aset out i (float (dot m i v))))
    out))

(defn argsort-desc
  "Indices ordering a float-array from largest to smallest (stable)."
  [^floats xs]
  (let [idx (object-array (map long (range (alength xs))))]
    (java.util.Arrays/sort idx (reify java.util.Comparator
                                 (compare [_ a b]
                                   (Float/compare (aget xs (long b)) (aget xs (long a))))))
    (vec idx)))
