(ns wiki.refs
  "What a ref means, worked out from the namespaces alone: a [[ref]] or a viewer URL
  split into its namespace and what is named in it, the file it names, and a file's
  ref. One implementation for both sides: every function here is pure, and is given
  the namespaces (`nss`: the records wiki.namespace-set makes, in their order). Where those come
  from, and what is in the knowledge base's directories, is the platform's
  (wiki.namespaces: a .clj that reads the files, a .cljs that is given the list)."
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------- the text

(defn- space?
  "Is this character white space, as Python's str.isspace has it (no-break spaces
  included)? Listed, for neither platform's own notion is the other's."
  [c]
  (case c
    (\u0009 \u000a \u000b \u000c \u000d \u001c \u001d \u001e \u001f \u0020 \u0085 \u00a0 \u1680
     \u2000 \u2001 \u2002 \u2003 \u2004 \u2005 \u2006 \u2007 \u2008 \u2009 \u200a
     \u2028 \u2029 \u202f \u205f \u3000) true
    false))

(defn- trimmed
  "`s` without the characters at its ends that `drop?` holds of."
  [^String s drop?]
  (let [n     (count s)
        start (loop [i 0] (if (and (< i n) (drop? (.charAt s i))) (recur (inc i)) i))
        end   (loop [j n] (if (and (> j start) (drop? (.charAt s (dec j)))) (recur (dec j)) j))]
    (subs s start end)))

(defn strip "`s` without the white space at its ends." [s] (trimmed s space?))

;; ---------------------------------------------------------------- the namespaces

(defn by-name "A namespace by its short name (\"wp\", \"raw\", ...), or nil." [nss name]
  (first (filter #(= name (:name %)) nss)))

(defn wiki "The namespace of a ref that has no prefix." [nss]
  (or (by-name nss "wiki") {:name "wiki" :prefix "" :directory "wiki" :suffix ".md"}))

(defn prefixed "The namespaces with a prefix, in their order; wiki is the fallback." [nss]
  (filterv #(seq (:prefix %)) nss))

(def journals
  "The append-only records, kept a file a month: the special ref -> its directory."
  {"log" "log" "facts" "facts"})

;; ------------------------------------------------------------------ refs and files

(def ^:private read-of
  "The namespaces last asked about, as `split-ref` reads them: [nss (prefixed nss)
  (wiki nss) by-first], by-first the prefixed ones grouped by their prefix's first
  character, each group in their order. A ref is split at every link of a page
  drawn, over the same list."
  (atom nil))

(defn- read-namespaces [nss]
  (let [kept @read-of]
    (if (identical? nss (nth kept 0 nil))
      kept
      (let [with-prefix (prefixed nss)]
        (reset! read-of [nss with-prefix (wiki nss)
                         (reduce (fn [m ns] (update m (subs (:prefix ns) 0 1) (fnil conj []) ns)) {} with-prefix)])))))

(defn split-ref
  "Split a [[ref]] into [namespace, namespace-local rest]."
  [nss ref]
  (let [ref (strip ref)
        [_ _ plain by-first] (read-namespaces nss)]
    ;; (only a namespace whose prefix begins as the ref does can be its)
    (or (when (seq ref)
          (some (fn [ns]
                  (when (str/starts-with? ref (:prefix ns))
                    [ns (strip (subs ref (count (:prefix ns))))]))
                (get by-first (subs ref 0 1))))
        [plain ref])))

(defn- posix-join
  "Join path pieces the way pathlib does: empty and `.` segments vanish."
  [& parts]
  (->> parts
       (mapcat #(str/split % #"/"))
       (remove #{"" "."})
       (str/join "/")))

(defn rel-path
  "Repo-relative path of `rest` in namespace `ns`, or nil when the ref escapes the
  repo by naming an absolute path."
  [ns rest]
  (let [rest (strip rest)
        rest (cond
               (:federated ns)      (str/replace rest " " "_") ; MediaWiki titles
               (= "raw" (:name ns)) (trimmed rest #(= \/ %))   ; file or directory
               :else                rest)
        tail (str rest (:suffix ns))]
    ;; (a kind of entity's namespace has no directory: its refs name no file)
    (when-not (or (str/starts-with? tail "/") (nil? (:directory ns)))
      (posix-join (:directory ns) tail))))

(defn resolve-rel
  "Resolve a [[ref]] (including <ann:/>ann: markers) to a repo-relative path, or nil.
  `special` says what file a ref that names no page of a namespace is — (fn [base]) ->
  a path (the index's, a journal's), or nil for any other ref — its `#anchor` left off.
  (`facts#<id>` names a fact, whichever month holds it: that is not asked here.)"
  [nss special ref]
  (let [ref (strip ref)]
    (if (or (str/starts-with? ref "<ann:") (str/starts-with? ref ">ann:"))
      (rel-path (by-name nss "ann") (second (str/split ref #":" 2)))
      (or (special (first (str/split ref #"#" 2)))
          (let [[ns rest] (split-ref nss ref)]
            ;; a place on a month of a journal (log:2026-12#<an entry's heading>) is in
            ;; that month's file
            (rel-path ns (if (contains? journals (:name ns)) (first (str/split rest #"#" 2)) rest)))))))

(defn ref-for-path
  "Inverse of resolve-rel for repo-relative paths (\"wikipedia/S.wikitext\" -> \"wp:S\");
  nil when no namespace holds it."
  [nss rel]
  (some (fn [ns]
          (when (:directory ns)
          (let [prefix (str (:directory ns) "/")
                suffix (or (:suffix ns) "")]
            (when (and (str/starts-with? rel prefix)
                       (or (= "" suffix) (str/ends-with? rel suffix)))
              (str (:prefix ns)
                   (subs rel (count prefix) (- (count rel) (count suffix))))))))
        (cons (wiki nss) (prefixed nss))))
