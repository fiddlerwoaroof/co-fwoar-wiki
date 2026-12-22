(ns wiki.namespaces
  "Single source of truth for namespace resolution on the JVM side.

  Every [[ref]] / viewer URL namespace — (none) -> wiki/<ref>.md,
  wp: -> wikipedia/<slug>.wikitext, source: -> sources/<name>, raw: -> raw/<path>,
  ann: -> annotations/<id>.md, plus the specials index/log/facts — resolves here.
  The namespaces are made, not kept (wiki.namespace-set; facts#b2d576b6,
  facts#e4f4be24): a federated wiki is a `namespace` entity of the graph, asserted by an
  LLM-layer transaction; the program's are the program's; a kind of entity of
  graph/types.json has one of its own. The server serves them (GET /namespaces.json) to
  whoever draws elsewhere. What a ref means is
  worked out from it by wiki.refs, which the browser runs too; here is what has the
  files: the registry read, the journals' months, a ref's file.

  Port of scripts/namespaces.py. A namespace is a map:
  {:name :prefix :directory :suffix :annotatable :standoff :federated :api
   :page_url :expand}."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.namespace-set :as nset]
            [wiki.refs :as refs]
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

(def ^:private registries
  "root -> {:key what the namespaces were made from (`made-of`) :at when that was last
  looked at (ms) :nss the namespaces}."
  (atom {}))

(defn- json-of [^java.io.File f]
  (when (.isFile f) (try (json/read-str (slurp f)) (catch Exception _ nil))))

(defn- made-of
  "What a root's namespaces are made from, cheaply told apart: a namespaces.json of its own,
  graph/types.json, the LLM layer's transactions and the stage."
  [^java.io.File root]
  (let [stat (fn [^java.io.File f] [(.lastModified f) (.length f)])
        llm  (io/file root "graph" "llm")]
    [(stat (io/file root "namespaces.json")) (stat (io/file root "graph" "types.json"))
     (stat llm) (count (or (.list llm) [])) (stat (io/file root "graph" "stage.json"))]))

(defn- names-a-namespace? [^String text] (str/includes? text "\"namespace:"))

(def ^:private tx-namespaces
  "[path modified length] -> a transaction file's tx-data where it names a namespace, else
  :none: a committed transaction never changes, so each is read once."
  (atom {}))

(defn- naming-namespaces
  "A transaction file's tx-data, where it names a namespace; nil otherwise."
  [^java.io.File f]
  (let [k [(.getPath f) (.lastModified f) (.length f)]
        v (or (@tx-namespaces k)
              (let [t (slurp f)
                    v (or (when (names-a-namespace? t) (try (json/read-str t) (catch Exception _ nil))) :none)]
                (swap! tx-namespaces assoc k v)
                v))]
    (when-not (= :none v) v)))

(defn registry-json
  "The namespaces of the knowledge base at `root`, made (wiki.namespace-set/compose) ->
  JSON-shaped records (string keys), in their order: its own namespaces.json where it has
  one, else the federated wikis its graph's transactions assert (graph/llm/, then the
  stage) and the program's; and a namespace for each kind of entity graph/types.json
  declares."
  [^java.io.File root]
  (let [llm    (io/file root "graph" "llm")
        datas  (concat (keep #(naming-namespaces (io/file llm %))
                             (sort (filter #(str/ends-with? % ".json") (or (.list llm) []))))
                       (let [f (io/file root "graph" "stage.json")]
                         (when (and (.isFile f) (names-a-namespace? (slurp f))) [(json-of f)])))]
    (nset/compose {:legacy (json-of (io/file root "namespaces.json"))
                   :datas  datas
                   :types  (or (get (json-of (io/file root "graph" "types.json")) "types") {})})))

(defn registry-text
  "The namespaces of the knowledge base at `root`, as the JSON the server serves (GET
  /namespaces.json) and a port binds."
  [^java.io.File root]
  (json/write-str (registry-json root)))

(defn- keywordized [records] (mapv #(into {} (for [[k v] %] [(keyword k) v])) records))

(defn- load-registry [^java.io.File root]
  (let [now (System/currentTimeMillis)
        {:keys [key at nss]} (@registries root)]
    (if (and nss (< (- now at) 2000))
      nss
      (let [k (made-of root)]
        (if (and nss (= k key))
          (do (swap! registries assoc-in [root :at] now) nss)
          (let [r (keywordized (registry-json root))]
            (swap! registries assoc root {:key k :at now :nss r})
            r))))))

(defn forget-registry!
  "Make a root's namespaces again when next asked (a replay of the history changes what
  they are made of under the same root, wiki.graph.replay)."
  [root]
  (swap! registries dissoc (io/file root)))

(defn all
  "Every namespace record, in their order (`registry-json`)."
  []
  (load-registry *root*))

(defn all-json
  "Every namespace record as JSON has it (string keys), in their order: what the graph's
  builder is given, and what the server serves."
  []
  (mapv #(into (array-map) (for [[k v] %] [(name k) v])) (all)))

(defn by-name
  "Look up a namespace by its short name (\"wp\", \"raw\", ...)."
  [name]
  (refs/by-name (all) name))

(defn wiki [] (by-name "wiki"))

(defn prefixed
  "The namespaces with a prefix, in registry order; wiki is the fallback."
  []
  (refs/prefixed (all)))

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
  refs/journals)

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

(defn rel-path
  "Repo-relative path of `rest` in namespace `ns`, or nil when the ref escapes the
  repo by naming an absolute path."
  [ns rest]
  (refs/rel-path ns rest))

(defn split-ref
  "Split a [[ref]] into [namespace, namespace-local rest]."
  [ref]
  (refs/split-ref (all) ref))

(defn resolve-rel
  "Resolve a [[ref]] (including <ann:/>ann: markers and specials) to a
  repo-relative path, or nil. A journal's special ref is its newest month's file;
  a `#anchor` is ignored (`facts#<id>` names a fact, whichever month holds it:
  `fact-rel` finds that)."
  [ref]
  (refs/resolve-rel (all) #(when (contains? specials %) (special-rel %)) ref))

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
  (refs/ref-for-path (all) rel))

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
