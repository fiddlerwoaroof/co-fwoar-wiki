(ns wiki.files
  "Listing files in the knowledge base, in the orders pathlib gives (the ported
  commands' outputs depend on iteration order)."
  (:require [clojure.string :as str]
            [wiki.namespaces :as nss]
            [wiki.text :as text])
  (:import (java.io File)
           (java.nio.file Files FileVisitOption)))

(defn base-name
  "The last component of a /-separated path."
  [^String path]
  (last (str/split path #"/")))

(defn stem
  "Path.stem: the file name without its last suffix."
  [^String name]
  (let [i (.lastIndexOf name ".")]
    (if (or (<= i 0) (= i (dec (count name)))) name (subs name 0 i))))

(defn suffix
  "Path.suffix, lower-cased (\"\" when there is none)."
  [^String name]
  (let [i (.lastIndexOf name ".")]
    (if (or (<= i 0) (= i (dec (count name)))) "" (str/lower-case (subs name i)))))

(defn compare-parts
  "Order relative paths as pathlib does: component by component."
  [a b]
  (loop [xs (str/split a #"/"), ys (str/split b #"/")]
    (cond
      (and (empty? xs) (empty? ys)) 0
      (empty? xs) -1
      (empty? ys) 1
      :else (let [c (compare (first xs) (first ys))]
              (if (zero? c) (recur (rest xs) (rest ys)) c)))))

(defn hidden?
  "Does any component of a relative path start with a dot?"
  [rel]
  (boolean (some #(str/starts-with? % ".") (str/split rel #"/"))))

(defn children
  "Names of the files directly in a directory under the root, sorted."
  [dir]
  (let [d (nss/file dir)]
    ;; (a listing is kept while nothing under the directory changes, where a history is
    ;; replayed: wiki.text/*kept*)
    (text/kept d :children
               #(if (.isDirectory d)
                  (sort (for [^File f (.listFiles d) :when (.isFile f)] (.getName f)))
                  []))))

(defn- walk-in [^File f ^java.nio.file.Path d]
  (if (.isDirectory f)
    (with-open [s (Files/walk d (make-array FileVisitOption 0))]
      (->> (iterator-seq (.iterator s))
           (remove #(= d %))
           (mapv #(str/replace (str (.relativize d %)) File/separator "/"))
           (sort compare-parts)
           vec))
    []))

(defn walk
  "Every path under a directory (not following directory symlinks), relative to
  it, in pathlib's sorted order."
  [dir]
  (let [f (nss/file dir)
        d (.toPath f)]
    (text/kept f :walk #(walk-in f d))))

(defn walk-files
  "The regular files under a directory, relative to it, sorted."
  [dir]
  (text/kept (nss/file dir) :walk-files #(filterv (fn [p] (.isFile (nss/file dir p))) (walk dir))))
