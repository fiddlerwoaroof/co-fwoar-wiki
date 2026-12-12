(ns wiki.namespaces
  "Single source of truth for namespace resolution on the JVM side.

  Every [[ref]] / viewer URL namespace — (none) -> wiki/<ref>.md,
  wp: -> wikipedia/<slug>.wikitext, source: -> sources/<name>, raw: -> raw/<path>,
  ann: -> annotations/<id>.md, plus the specials index/log/facts — resolves here.
  The per-namespace data lives in namespaces.json at the repo root, shared with
  viewer/namespaces.js; a new namespace is added there and nowhere else.

  Port of scripts/namespaces.py. A namespace is a map:
  {:name :prefix :directory :suffix :annotatable :standoff :federated :api
   :page_url :expand}."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.text :as text]))

(def ^:dynamic ^java.io.File *root*
  "The knowledge base's root directory: the working directory, unless wiki.main
  rebinds it (--root, else $WIKI_ROOT). Everything the backend reads or writes is
  resolved against this — never against where the code lives — so the same
  binary serves any directory laid out as a knowledge base."
  (.getCanonicalFile (io/file (System/getProperty "user.dir"))))

(defn file
  "A file under the knowledge-base root."
  ^java.io.File [& parts]
  (apply io/file *root* parts))

(def ^:private registries (atom {}))

(defn- load-registry [^java.io.File root]
  (or (@registries root)
      (let [r (json/read-str (slurp (io/file root "namespaces.json")) :key-fn keyword)]
        (swap! registries assoc root r)
        r)))

(defn forget-registry!
  "Read a root's namespaces.json again when next asked: it was read once (a replay of the
  history changes it under the same root, wiki.graph.replay)."
  [root]
  (swap! registries dissoc (io/file root)))

(defn all
  "Every namespace record, in namespaces.json order."
  []
  (load-registry *root*))

(defn by-name
  "Look up a namespace by its short name (\"wp\", \"raw\", ...)."
  [name]
  (first (filter #(= name (:name %)) (all))))

(defn wiki [] (by-name "wiki"))

(defn prefixed
  "The namespaces with a prefix, in registry order; wiki is the fallback."
  []
  (filterv #(seq (:prefix %)) (all)))

(defn federated
  "The MediaWiki caches."
  []
  (filterv :federated (all)))

(def specials
  "The refs that name no page of a namespace: the index (a file), and the two
  journals (each a directory of files, a month in each — `journals`)."
  {"index" "index.md" "log" "log" "facts" "facts"})

(def journals
  "The append-only records, kept a file a month: the special ref -> its directory
  (`log/2026-12.md`, `facts/2026-12.md`). One month is one page of the viewer
  (the namespaces `log:` and `facts:` of namespaces.json name them:
  `log:2026-12`); the special ref alone is the newest."
  {"log" "log" "facts" "facts"})

(defn journal-files
  "A journal's files, oldest first -> [\"log/2026-06.md\" ...] (a month sorts as
  its name does)."
  [journal]
  (let [dir (journals journal)]
    (->> (.listFiles (io/file *root* dir))
         (keep (fn [^java.io.File f]
                 (when (and (.isFile f) (re-matches #"\d{4}-\d{2}\.md" (.getName f)))
                   (str dir "/" (.getName f)))))
         sort
         vec)))

(defn journal-file
  "The file of a journal that holds a month (\"2026-12\"), whether or not it is
  there yet."
  [journal month]
  (str (journals journal) "/" month ".md"))

(defn fact-rel
  "The facts file that holds a fact, by its id, or nil: the months are read,
  newest first, for a line that begins with it. (Only where one fact is asked
  for by name — `readable-file` of `facts#<id>`; a ref is resolved without it.)"
  [id]
  (let [head (str id " ")]
    (when (re-matches #"[0-9a-f]+" (str id))
      (some (fn [rel]
              (when (some #(str/starts-with? % head) (str/split-lines (slurp (io/file *root* rel))))
                rel))
            (rseq (journal-files "facts"))))))

(defn- special-rel
  "The file a special ref names: the index, or a journal's newest month (this
  month's, where it has none yet)."
  [base]
  (if (contains? journals base)
    (or (peek (journal-files base))
        (journal-file base (subs (str (java.time.LocalDate/now)) 0 7)))
    (specials base)))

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
  (let [rest (text/strip rest)
        rest (cond
               (:federated ns)      (str/replace rest " " "_") ; MediaWiki titles
               (= "raw" (:name ns)) (text/strip-chars rest "/") ; file or directory
               :else                rest)
        tail (str rest (:suffix ns))]
    (when-not (str/starts-with? tail "/")
      (posix-join (:directory ns) tail))))

(defn split-ref
  "Split a [[ref]] into [namespace, namespace-local rest]."
  [ref]
  (let [ref (text/strip ref)]
    (or (some (fn [ns]
                (when (str/starts-with? ref (:prefix ns))
                  [ns (text/strip (subs ref (count (:prefix ns))))]))
              (prefixed))
        [(wiki) ref])))

(defn resolve-rel
  "Resolve a [[ref]] (including <ann:/>ann: markers and specials) to a
  repo-relative path, or nil. A journal's special ref is its newest month's file;
  a `#anchor` is ignored (`facts#<id>` names a fact, whichever month holds it:
  `fact-file` finds that)."
  [ref]
  (let [ref (text/strip ref)]
    (cond
      (or (str/starts-with? ref "<ann:") (str/starts-with? ref ">ann:"))
      (rel-path (by-name "ann") (second (str/split ref #":" 2)))

      (contains? specials (first (str/split ref #"#" 2)))
      (special-rel (first (str/split ref #"#" 2)))

      :else
      (let [[ns rest] (split-ref ref)]
        ;; a place on a month of a journal (log:2026-12#<an entry's heading>) is in
        ;; that month's file
        (rel-path ns (if (contains? journals (:name ns)) (first (str/split rest #"#" 2)) rest))))))

(defn readable-file
  "The file a ref designates, for a read by a ref from outside (MCP read_page, the
  Ask engine's read_page tool) -> File, or nil.

  A ref names an object *within its namespace*: `raw:x` something under raw/,
  `source:x` under sources/, a wiki ref under wiki/, `ann:x` under annotations/;
  the specials index, log and facts name the index and each journal's newest
  month. The resolved file —
  symlinks followed — must lie inside that namespace's directory, so nothing
  outside the namespaces (.wiki-secret, .env, .git, .wiki-shares, the code) can
  be designated at all, however the ref is spelled. Within a namespace, hidden
  paths are unpublished, as on the static route."
  ^java.io.File [ref]
  (let [ref (text/strip (str ref))]
    (if (contains? specials (first (str/split ref #"#" 2)))
      (let [[base anchor] (str/split ref #"#" 2)]
        ;; facts#<id>: the month that holds the fact (else, as `facts`, the newest)
        (file (or (when (and (= "facts" base) (seq anchor)) (fact-rel anchor))
                  (special-rel base))))
      (when-let [rel (resolve-rel ref)]
        (let [[ns]  (split-ref ref)
              base  (.getCanonicalPath (file (:directory ns)))
              canon (.getCanonicalPath (file rel))
              inner (when (str/starts-with? canon (str base java.io.File/separator))
                      (subs canon (inc (count base))))]
          (when (and inner
                     (not-any? #(str/starts-with? % ".") (str/split inner #"[/\\\\]+")))
            (file rel)))))))

(defn ref-for-path
  "Inverse of resolve-rel for repo-relative paths (\"wikipedia/S.wikitext\" -> \"wp:S\")."
  [rel]
  (some (fn [ns]
          (let [prefix (str (:directory ns) "/")
                suffix (:suffix ns)]
            (when (and (str/starts-with? rel prefix)
                       (or (= "" suffix) (str/ends-with? rel suffix)))
              (str (:prefix ns)
                   (subs rel (count prefix) (- (count rel) (count suffix)))))))
        (cons (wiki) (prefixed))))

(defn slugify-ref
  "Make a ref usable inside an annotation id ([A-Za-z0-9_-]+). Identity for plain
  wiki refs, so legacy annotation ids stay stable."
  [ref]
  (text/strip-chars (str/replace (text/strip ref) #"[^A-Za-z0-9_-]+" "-") "-"))

(defn contiguous-quote-match?
  "Does a stand-off anchor's quote match contiguously against this file's raw
  text (preformatted source:/raw: files), or only as an in-order subsequence
  (markdown, wikitext)?"
  [ns rest]
  (and (contains? #{"source" "raw"} (:name ns))
       (not (str/ends-with? (str/lower-case rest) ".md"))))

(defn markdown-file?
  "Is `rest` a markdown-rendered file in this stand-off namespace?"
  [ns rest]
  (boolean (and (:standoff ns) (str/ends-with? (str/lower-case rest) ".md"))))

(defn spa-path?
  "Should this URL path fall back to the viewer SPA (vs a static 404)? Namespaced
  (colon in the first segment) or extensionless paths are SPA routes."
  [rel]
  (or (str/includes? (first (str/split rel #"/" 2)) ":")
      (not (str/includes? (last (str/split rel #"/" -1)) "."))))
