(ns wiki.graph.pipeline
  "Deterministic metadata pipeline for the graph store.

  Extracts every fact about the corpus that a program can determine without
  judgment — titles, [[links]], ## Sources citations, git dates, annotation anchors, the log's entries, the facts,
  federated-wiki sidecars, source<->raw extraction pairs, embedding coverage
  (embeddings/manifest.json), page summaries (graph/summaries/) — and writes them to
  graph/transactions.json: a JSON array of transactions, one per extractor, each
  an array of entity maps keyed by \":node/ref\" and ending in a tx-metadata entity
  {\":db/id\" \"datomic.tx\" \":tx/source\" \"pipeline\" \":tx/label\" ...}, so
  provenance stays queryable.

  The judgment-requiring layer (entity types, authorship, typed relations) is not
  extracted here: the LLM writes one transaction per ingest to graph/llm/*.json.
  The graph a command reads is the store's (wiki.graph.present), into which these
  transactions go as a difference per commit (wiki.graph.layer). `snapshot!` folds the
  graph from the files instead — schema + pipeline + LLM transactions in-process
  (wiki.graph.core/build-db) — for `wiki build-graph --from-files`, to compare with.

  Port of scripts/build_graph.py; its transactions.json is byte-identical. Entities
  are array-maps with string keys, in the order the keys are written to JSON."
  (:require [clojure.data.json :as json]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.markdown :as md]
            [co.fwoar.moldable.db :as d]
            [wiki.annotations :as ann]
            [wiki.cli :as cli]
            [wiki.embed :as embed]
            [wiki.embeddings :as embeddings]
            [wiki.files :refer [children stem suffix walk]]
            [wiki.graph.core :as g]
            [wiki.graph.extracted :as extracted]
            [wiki.index :as index]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.graph.records :as records]
            [wiki.ask-runs :as ask-runs]
            [wiki.task-runs :as task-runs]
            [wiki.peers :as peers]
            [wiki.ingest :as ingest]
            [wiki.markdown.wiki :as markdown]
            [wiki.review :as review]
            [wiki.tickets :as tickets]
            [wiki.summaries :as summaries]
            [wiki.text :as text])
  (:import (java.io File)
           (java.time Instant OffsetDateTime ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

;; ------------------------------------------------------------------- patterns
;; Flags: d = only \n is a line break (Python's rule), U = Unicode \s \d \b.

(def ^:private ann-marker #"\[\[[<>]ann:[^\]]+\]\]")
(def ^:private ann-span #"(?s)\[\[<ann:([^\]]+)\]\](.*?)\[\[>ann:\1\]\]")
(def ^:private plain-raw
  (re-pattern (str "(?U)(?<![\\p{L}\\p{N}_:/\\[])raw/([^\\s)\\]`,;|]+)")))
(def ^:private heading #"(?mdU)^(#{2,3})\s+(.+?)\s*$")
(def ^:private sources-title #"(?U)^Sources\b")
(def ^:private log-head
  (re-pattern (str "(?U)^## \\[(\\d{4}-\\d{2}-\\d{2})\\] (" text/word-class "+) \\| (.*)$")))
(def ^:private fact-line #"(?U)^([0-9a-f]{6,}) (\S+): (.*)$")
(def ^:private org-id-raw #"(?mdiU)^\s*:ID:\s*(\S+)")
(def ^:private org-id-md #"(?i)org-id:\s*`?([0-9A-Fa-f][0-9A-Fa-f-]{7,})")

;; ----------------------------------------------------------------------- refs

(defn- lookup [ref] [":node/ref" ref])

(defn- tx-meta [label]
  (array-map ":db/id" "datomic.tx" ":tx/source" "pipeline" ":tx/label" label))

(defn canon
  "Canonical node ref for a [[link]] target, or nil for markers/empties. Section
  anchors are dropped (page#heading -> page) except on facts#<id>, whose anchor
  is the identity of a fact."
  [ref]
  (let [ref (text/strip ref)]
    (when-not (or (= ref "") (str/starts-with? ref "<ann:") (str/starts-with? ref ">ann:"))
      (let [i      (.indexOf ^String ref "#")
            base   (text/strip (if (neg? i) ref (subs ref 0 i)))
            anchor (text/strip (if (neg? i) "" (subs ref (inc i))))]
        (cond
          (= base "facts")               (if (= anchor "") "facts" (str "facts#" anchor))
          (contains? nss/specials base)  base
          (= base "")                    nil
          :else
          (let [[ns rest] (nss/split-ref base)
                rest (cond
                       (:federated ns) ; MediaWiki: underscores, first-letter case
                       (let [r (str/replace rest " " "_")
                             n (if (= r "") 0 (Character/charCount (.codePointAt ^String r 0)))]
                         (str (str/upper-case (subs r 0 n)) (subs r n)))
                       (= "raw" (:name ns)) (text/strip-chars rest "/")
                       :else rest)]
            (when (not= rest "")
              (str (:prefix ns) rest))))))))

(defn- fact-ref? [ref] (str/starts-with? ref "facts#"))

(defn- log-entry-ref?
  "Is this the ref of one entry of the log (log:2026-12#<its heading's id>), not of a month?"
  [ref]
  (boolean (re-matches #"log:\d{4}-\d{2}#.+" ref)))

(defn log-entries
  "A log's lines, its months read as one -> its entries, [date op title body-lines] each: an
  entry is headed `## [YYYY-MM-DD] <op> | <title>` and holds the lines down to the next."
  [lines]
  (loop [lines lines, out []]
    (if-let [line (first lines)]
      (if-let [[_ date op title] (re-find log-head line)]
        (recur (rest lines) (conj out [date op (text/strip title) []]))
        (recur (rest lines)
               (if (seq out) (update-in out [(dec (count out)) 3] conj line) out)))
      out)))

(defn log-entry-refs
  "The refs of a log's entries, in order ([date op title] each): the month of the entry's
  date and the id its heading has on that month's page (wiki.markdown.wiki/headings: the
  slug of the heading as written, numbered -2, -3 … where an earlier entry of the month
  has it) — so the ref is the entry's address in the viewer. The log is append-only, so
  an entry's ref never changes."
  [entries]
  (first
   (reduce (fn [[out used] [date op title]]
             (let [month (subs date 0 7)
                   base  (markdown/slug (str "[" date "] " op " | " title))
                   base  (if (= "" base) "section" base)
                   taken (get used month #{})
                   id    (first (remove taken (cons base (map #(str base "-" %) (iterate inc 2)))))]
               [(conj out (str "log:" month "#" id)) (update used month (fnil conj #{}) id)]))
           [[] {}]
           entries)))

(defn- ns-of [ref]
  (cond
    (fact-ref? ref)                "fact"
    (contains? nss/specials ref)   "special"
    :else                          (:name (first (nss/split-ref ref)))))

(defn- tree-of
  "A text's tree, as the Markdown engine reads it in the wiki's dialect."
  [s]
  (md/parse (str s) markdown/dialect))

(defn- kids
  "A node's children; a document's footnotes are among them (the engine keeps the notes'
  blocks in the document's attributes)."
  [node]
  (when (vector? node)
    (concat (when (= :doc (first node)) (mapcat val (sort-by key (:footnotes (second node)))))
            (drop 2 node))))

(defn- refs-under
  "Canonical refs of the wiki links under these nodes of a tree, in the order they are read."
  [nodes]
  (->> (mapcat #(tree-seq vector? kids %) nodes)
       (keep #(when (and (vector? %) (= :wikilink (first %))) (canon (:ref (second %)))))
       vec))

(defn links-in
  "Canonical refs of the [[links]] in a text, as the Markdown engine reads it
  (co.fwoar.markdown, in the wiki's dialect): what a reader is drawn as a link, and so
  nothing of a code span, a fenced or an indented block, mathematics or raw HTML, no
  annotation marker, and no `[[ref|label]]` that a table's cell cuts in two. The pipeline
  pairs no backticks of its own (ticket:f79999f5: a code span holding a literal fence gave
  the graph links out of code and lost real ones after it)."
  [s]
  (refs-under [(tree-of s)]))

(defn- text-under
  "What these nodes say as plain text, where a path may be written: the text, a link's
  label (its ref where it has none), a line break for a break and between blocks; nothing
  of code, mathematics, raw HTML or a footnote's mark."
  [nodes]
  (let [sb (StringBuilder.)]
    ((fn walk [n]
       (cond
         (string? n) (.append sb ^String n)
         (vector? n) (case (first n)
                       (:code :pre :raw :html :math :math-block :fnref :ann-open :ann-close) nil
                       (:softbreak :br) (.append sb "\n")
                       :wikilink (let [{:keys [ref label]} (second n)]
                                   (.append sb ^String (if (seq label) label ref)))
                       (do (run! walk (drop 2 n))
                           ;; (what stands in a line of text ends no line)
                           (when-not (#{:a :em :strong :del :img} (first n)) (.append sb "\n"))))))
     (into [:body {}] nodes))
    (str sb)))

(defn split-sources
  "A text's blocks, as the engine reads them -> [body sources-section]: the ## Sources section is the first second
  level heading that says Sources, with the blocks down to the next second level heading
  or the end; the body is the rest, footnotes included. A heading is the engine's to
  find: a line of a fenced block is none."
  [s]
  (let [blocks (vec (kids (tree-of s)))
        h2?    (fn [b] (and (vector? b) (= :h (first b)) (= 2 (:level (second b)))))
        start  (first (keep-indexed (fn [i b] (when (and (h2? b) (re-find sources-title (md/trim (md/text-of b)))) i))
                                    blocks))]
    (if-not start
      [blocks []]
      (let [end (or (first (keep-indexed (fn [i b] (when (and (> i start) (h2? b)) i)) blocks))
                    (count blocks))]
        [(into (subvec blocks 0 start) (subvec blocks end)) (subvec blocks start end)]))))

(defn org-ids
  "org-roam IDs in a raw .org note (:ID: properties) or its sources/ .md export
  (org-id: lines written by org_to_md.sh). Document ID first."
  [rel]
  (let [f (nss/file rel)]
    (if-not (.isFile f)
      []
      (text/kept f :org-ids
                 #(->> (re-seq (if (= ".org" (suffix (.getName f))) org-id-raw org-id-md)
                               (text/read-text f))
                       (map (fn [m] (str/upper-case (second m))))
                       distinct
                       vec)))))

;; ------------------------------------------------------------------------ git

(defn- git [& args]
  (try
    (let [r (apply sh/sh "git" (concat args [:dir nss/*root*]))]
      (when (zero? (:exit r)) (:out r)))
    (catch java.io.IOException _ nil)))

(def ^:private iso-seconds (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss'+00:00'"))

(defn- utc ^Instant [^String stamp]
  (.toInstant (OffsetDateTime/parse stamp)))

(defn- utc-iso [^Instant t]
  (.format iso-seconds (.atOffset (.truncatedTo t ChronoUnit/SECONDS) ZoneOffset/UTC)))

(defn- mtime-iso [^File f]
  (utc-iso (Instant/ofEpochMilli (.lastModified f))))

(defn- mtime-local
  "A file's mtime as a timestamp in this machine's own offset — as a commit made
  now would be dated — so that a page edited today is dated today before it is
  committed and after (index.md carries the date)."
  [^File f]
  (str (.truncatedTo (.toOffsetDateTime (.atZone (Instant/ofEpochMilli (.lastModified f)) (java.time.ZoneId/systemDefault)))
                     ChronoUnit/SECONDS)))

(defn- dirty-paths
  "Repo-relative paths with uncommitted changes (modified, added, untracked)."
  []
  (set (for [line (text/splitlines (or (git "status" "--porcelain" "--untracked-files=all") ""))
             :when (> (count line) 3)]
         (text/strip-chars (last (str/split (subs line 3) #" -> ")) "\""))))

(defn- older? [a b] (neg? (compare (utc a) (utc b))))

(defn- read-log
  "`raw` ({path [first-stamp last-stamp commits]}) with the commits `git log` printed in
  `out` added."
  [raw out]
  (loop [lines (text/splitlines out), stamp nil, hist raw]
    (if-let [line (first lines)]
      (cond
        (str/starts-with? line "\u0001")
        (recur (rest lines) (text/strip (subs line 1)) hist)

        (and (not= "" (text/strip line)) stamp)
        (let [[a b n] (get hist (text/strip line) [stamp stamp 0])]
          (recur (rest lines) stamp
                 (assoc hist (text/strip line)
                        [(if (older? stamp a) stamp a)
                         (if (older? b stamp) stamp b)
                         (inc n)])))

        :else (recur (rest lines) stamp hist))
      hist)))

(def ^:private log-args
  ;; (every commit that changed a file, merges' sides included: without --full-history,
  ;; git leaves out the side of a merge whose result is the other's, and which side that is
  ;; depends on where the log begins — so a history worked out a commit at a time would not
  ;; be the one read at once)
  ["log" "--full-history" "--format=%x01%aI" "--name-only" "--no-renames"])

(defn- logged
  "`raw` with the commits of one `git log` over `args` added."
  [raw args]
  (if-let [out (apply git (concat log-args args))]
    (read-log raw out)
    raw))

(defn- dated
  "{path [created modified commits modified-at]}, from `raw`."
  [raw]
  (into {}
        (for [[p [a b n]] raw]
          [p [(subs a 0 10) (subs b 0 10) n (utc-iso (utc b))]])))

(defn git-history
  "{repo-relative path [created modified commits modified-at]} from one git log
  pass. Dates are YYYY-MM-DD in the commit's own offset; modified-at is the latest
  commit's timestamp in UTC — or, for a file with uncommitted changes, its mtime —
  so staleness checks can compare within a day."
  [dirs]
  (if-let [raw (when (git "rev-parse" "-q" "--verify" "HEAD") (logged {} (cons "--" dirs)))]
    (dated
     (reduce
      (fn [hist path]
        (let [f (nss/file path)]
          (if (and (some #(str/starts-with? path (str (text/rstrip-chars % "/") "/")) dirs)
                   (.isFile f))
            (let [m (mtime-local f)
                  [a b n] (get hist path [m m 0])]
              (assoc hist path [a (if (older? b m) m b) n]))
            hist)))
      raw
      (dirty-paths)))
    {}))

(def ^:dynamic *git-history*
  "Where a history is replayed (wiki.graph.replay): what stands for `git-history`, worked
  out from the commit before (`history-since`). nil elsewhere."
  nil)

(defn history-since
  "For a replay, whose files are a commit's with nothing uncommitted: `git-history` as of
  `commit`, from `raw` — what `logged` had of the commits as far as `since` (nil: none) —
  and the commits after it, read from the repository at `repo`. -> [history raw]. git
  failing is an error (marked :wiki/environment: a failure of the machine, not of the
  commit)."
  [raw since commit dirs repo]
  (let [{:keys [exit out err]} (apply sh/sh "git" (concat log-args (when since [(str "^" since)]) [commit "--"] dirs
                                                          [:dir (str repo)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "git log: " (str/trim err)) {:wiki/error true :wiki/environment true})))
    (let [raw (read-log raw out)]
      [(dated raw) raw])))

(def ^:dynamic *strict*
  "Where a history is replayed (wiki.graph.replay): a part of the graph that cannot be
  derived fails the build, which the replay records against the commit, instead of being
  passed over with a word on stderr as a build of the working tree does."
  false)

(def ^:dynamic *local-state*
  "Whether a build lays over what git does not hold — the ingest queue (wiki.ingest),
  the Ask runs recorded here (wiki.ask-runs) and the shared lists (wiki.peers). A build of the working tree does; a commit
  derived for a store (wiki.graph.replay, wiki.graph.layer) does not: what a commit
  derives to is its files' and the program's, and local state is laid over the reading
  instead, never transacted (facts#10c781c7). The invented example run the program ships
  is the program's data, as its UI documents are: in every commit's derivation."
  true)

;; ---------------------------------------------------------------------- build

(defn- journal
  "A journal's files, oldest first: a file a month, or the one file (facts.md, log.md) of
  a knowledge base that has not had them split (`wiki split-journals`) — as every commit
  of this one's history before 2026-12-09 is, which a replay derives (wiki.graph.replay)."
  [j]
  (or (seq (nss/journal-files j))
      (let [one (str j ".md")] (when (.isFile (nss/file one)) [one]))))

(defn- text-says
  "What a wiki page's text `s` says of itself, the page being `ref`."
  [s ref]
  (let [[body sources] (split-sources s)]
    {:title      (text/title-of s ref)
     :words      (text/word-count s)
     :sections   (vec (for [[_ _ h] (re-seq heading s)
                            :when (not= "Sources" (text/strip h))]
                        h))
     :body-links (vec (sort (disj (set (refs-under body)) ref)))
     :cited      (set (refs-under sources))
     :plain-raw  (vec (for [[_ p] (re-seq plain-raw (text-under sources))]
                        (text/rstrip-chars p ".")))
     ;; what the Sources section says was extracted from what (wiki.graph.extracted)
     :made-from  (extracted/said sources)
     :spans      (vec (for [[_ id span] (re-seq ann-span s)]
                        [id (text/strip (text/squeeze (str/replace span ann-marker "")))]))}))

(defn- page-says
  "What a wiki page says from its text alone — kept while the file is unchanged where a
  history is replayed (wiki.text/*kept*): what is joined with other files is not here."
  [^File f ref]
  (text/kept f :page #(text-says (text/read-text f) ref)))

(defn- cites-of
  "A page's citations, from what its text says: the links of its Sources section and the
  plain raw/ paths there that name a file, but never the page itself, sorted."
  [{:keys [cited plain-raw]} ref]
  (-> cited
      (into (for [p plain-raw :when (.exists (nss/file "raw" p))] (str "raw:" p)))
      (disj ref)
      sort
      vec))

(defn page-refs
  "What a page's Markdown `s` links to and cites, read as the pipeline reads a page of
  wiki/ (:node/links-to, :node/cites), the page being `ref` -> {:links [ref] :cites
  [ref]}: what a world's proposed page would give the graph (wiki.frame, its items)."
  [s ref]
  (let [m (text-says (str s) ref)]
    {:links (:body-links m) :cites (cites-of m ref)}))

(defn- entry-links
  "`links-in` of a log entry's text — kept, where a history is replayed (wiki.text/*kept*),
  by the text itself: the log is appended to at nearly every commit, and an entry once
  written does not change, so only the new entries are read again."
  [s]
  (if-let [a text/*kept*]
    (let [k [::log-links s]
          v (get-in @a k ::none)]
      (if (= v ::none)
        (let [v (links-in s)] (swap! a assoc-in k v) v)
        v))
    (links-in s)))

(defn- truthy [x]
  (not (or (nil? x) (false? x) (= x "") (= x 0))))

(defn types-tx
  "graph/types.json's \"types\" as the pipeline asserts them: an entity a type, then what a
  type of a value holds — its fields, its choices and its validators, an entity each
  (co.fwoar.moldable.value-types)."
  [types]
  (vec (concat
        (for [[n d] (sort-by key (when (map? types) types)) :when (map? d)]
          (cond-> (array-map ":type/name" n)
            (seq (get d "isa"))    (assoc ":type/isa" (vec (get d "isa")))
            (string? (get d "doc")) (assoc ":type/doc" (get d "doc"))
            (string? (get d "base")) (assoc ":type/base" (get d "base"))
            (string? (get d "when")) (assoc ":type/when" (get d "when"))))
        ;; what a type of a value holds (co.fwoar.moldable.value-types): its fields, its
        ;; choices and its validators, an entity each
        (for [[n d] (sort-by key (when (map? types) types)) :when (map? d)
              e (concat
                 (map-indexed (fn [i {:strs [name type optional doc]}]
                                (cond-> (array-map ":node/ref" (str "type:" n "/" name) ":field/of" [":type/name" n] ":field/name" name
                                                   ":field/type" type ":field/order" (inc i))
                                  (true? optional) (assoc ":field/optional" true)
                                  (string? doc)    (assoc ":field/doc" doc)))
                              (get d "fields"))
                 (map-indexed (fn [i {:strs [value label]}]
                                (cond-> (array-map ":node/ref" (str "type:" n "=" value) ":choice/of" [":type/name" n]
                                                   ":choice/value" value ":choice/order" (inc i))
                                  (string? label) (assoc ":choice/label" label)))
                              (get d "choices"))
                 (for [{:strs [name kind grade message query script]} (get d "validators")]
                   (cond-> (array-map ":node/ref" (str "type:" n "!" name) ":validator/of" [":type/name" n]
                                      ":validator/name" name ":validator/kind" kind ":validator/grade" grade
                                      ":validator/message" message)
                     query  (assoc ":validator/query" query)
                     script (assoc ":validator/script" script))))]
          e))))

(defn build
  "-> the pipeline's transactions (JSON-shaped), one per extractor."
  []
  (let [nodes (volatile! {})
        node! (fn [ref & kvs]
                (when-not (contains? @nodes ref)
                  (let [rel (when-not (or (fact-ref? ref) (log-entry-ref? ref)) (nss/resolve-rel ref))
                        n   (array-map ":node/ref" ref ":node/ns" (ns-of ref))
                        n   (cond
                              (fact-ref? ref) (assoc n ":node/exists" true) ; verified below
                              (log-entry-ref? ref) (assoc n ":node/exists" true) ; made from the entry itself
                              (nil? rel)      (assoc n ":node/exists" false)
                              (.exists (nss/file rel))
                              (assoc n ":node/exists" true ":node/path" rel)
                              :else           (assoc n ":node/exists" false))]
                    (vswap! nodes assoc ref n)))
                (when kvs
                  (vswap! nodes update ref #(apply assoc % kvs))))

        ;; ---- wiki pages
        wiki-texts (vec (for [name (children "wiki") :when (str/ends-with? name ".md")
                              :let [f (nss/file "wiki" name)]]
                          [(stem name) (text/read-text f) f]))
        ann-spans  (volatile! {})
        links-tx
        (vec
         (keep
          (fn [[ref _ f]]
            (let [{:keys [title words sections body-links cited plain-raw spans]} (page-says f ref)]
              (apply node! ref
                     ":node/title" title
                     ":node/words" words
                     (when (seq sections) [":node/section" sections]))
              (let [cites (cites-of {:cited cited :plain-raw plain-raw} ref)]
                (run! node! (concat body-links cites))
                (doseq [[id span] spans]
                  (vswap! ann-spans update id (fnil conj []) [ref span]))
                (when (or (seq body-links) (seq cites))
                  (cond-> (array-map ":node/ref" ref)
                    (seq body-links) (assoc ":node/links-to" (mapv lookup body-links))
                    (seq cites)      (assoc ":node/cites" (mapv lookup cites)))))))
          wiki-texts))

        ;; ---- raw/ and sources/
        ;; files under a directory, recursively, skipping hidden paths and editor backups
        ;; names are NFC, as git stores them and as pages cite them: a macOS working
        ;; tree may hold a decomposed (NFD) name, which would otherwise mint a second
        ;; node for the same file (the filesystem opens either form)
        files-in  (fn [dir]
                    (vec (for [r (walk dir)
                               :when (and (.isFile (nss/file dir r))
                                          (not-any? #(str/starts-with? % ".") (str/split r #"/"))
                                          (not (str/ends-with? r "~")))]
                           (java.text.Normalizer/normalize r java.text.Normalizer$Form/NFC))))
        raw-files (files-in "raw")
        raw-name    (fn [r] (last (str/split r #"/")))
        raw-org-tx  (vec (keep (fn [r]
                                 ;; the path, as in the search index (names repeat across folders)
                                 (node! (str "raw:" r) ":node/title" r)
                                 (when (= ".org" (suffix (raw-name r)))
                                   (when-let [ids (seq (org-ids (str "raw/" r)))]
                                     (array-map ":node/ref" (str "raw:" r) ":node/org-id" (vec ids)))))
                               raw-files))
        ;; sources/ nests (sources/De_Anima/, sources/recipes/), like raw/
        source-names (files-in "sources")
        src-org-tx  (vec (keep (fn [name]
                                 (let [ref (str "source:" name)]
                                   (node! ref
                                          ":node/title" name
                                          ":node/words" (let [f (nss/file "sources" name)]
                                                          (text/kept f :words #(text/word-count (text/read-text f)))))
                                   (when (= ".md" (suffix name))
                                     (when-let [ids (seq (org-ids (str "sources/" name)))]
                                       (array-map ":node/ref" ref ":node/org-id" (vec ids))))))
                               source-names))
        ;; an extraction is tied to its raw file by evidence, never by a likeness
        ;; (wiki.graph.extracted): the path `extract` writes, the name, what a page says
        made-from    (extracted/ties source-names raw-files
                                     (mapcat (fn [[ref _ f]] (:made-from (page-says f ref))) wiki-texts))
        extracted-tx (vec (keep (fn [name]
                                  (when-let [{:keys [raw]} (get made-from name)]
                                    (array-map ":node/ref" (str "source:" name)
                                               ":source/extracted-from" (lookup (str "raw:" raw)))))
                                source-names))

        ;; ---- federated caches
        fed-tx
        (vec
         (for [ns (nss/federated)
               :let [dir (:directory ns)]
               side (walk dir)
               :when (str/ends-with? side ".json")
               :let [slug (subs side 0 (- (count side) (count ".json")))]
               :when (.exists (nss/file dir (str slug (:suffix ns))))
               :let [meta (try (let [m (json/read-str (slurp (nss/file dir side)))]
                                 (if (map? m) m {}))
                               (catch Exception _ {}))
                     ref  (str (:prefix ns) slug)
                     _    (node! ref ":node/title" (if (truthy (get meta "title"))
                                                     (get meta "title")
                                                     (str/replace slug "_" " ")))
                     e    (reduce (fn [e k]
                                    (if (some? (get meta k))
                                      (assoc e (str ":fed/" k) (get meta k))
                                      e))
                                  (array-map ":node/ref" ref)
                                  ["url" "revision" "fetched"])]
               :when (> (count e) 1)]
           e))

        ;; ---- annotations
        ann-tx
        (vec
         (mapcat
          identity
          (for [name (children "annotations")
               :when (str/ends-with? name ".md")
               :let [id  (stem name)
                     ref (str "ann:" id)
                     {:keys [anchors body kind]} (ann/read-annotation (nss/file "annotations" name))
                     paged  (filter #(and (map? %) (truthy (get % "page"))) anchors)
                     spans  (get @ann-spans id [])
                     on     (-> (set (keep #(canon (str (get % "page"))) paged))
                                (into (map first spans))
                                sort
                                vec)
                     quotes (-> (vec (for [a paged :when (truthy (get a "quote"))] (str (get a "quote"))))
                                (into (remove #(= "" %) (map second spans))))
                     note-links (vec (sort (set (links-in body))))
                     ;; titled as the search index titles it: the note, else the highlighted text
                     _ (node! ref ":node/title"
                              (text/title-of (ann/embeddable-text anchors body id (map second wiki-texts)) id))
                     _ (run! node! (concat on note-links))]]
           (cons
            (cond-> (array-map ":node/ref" ref ":ann/kind" kind ":ann/note" (text/strip body))
              (seq on)         (assoc ":ann/on" (mapv lookup on))
              (seq quotes)     (assoc ":ann/quote" (vec (sort (set quotes))))
              (seq note-links) (assoc ":node/links-to" (mapv lookup note-links)))
            ;; each stand-off anchor, in frontmatter order, as its own entity: the
            ;; catalog (wiki.graph.derived) gives the viewer page/quote/occurrence
            (for [[i a] (map-indexed vector anchors) :when (map? a)]
              (cond-> (array-map ":anchor/id" (str id "#" (inc i))
                                 ":anchor/of" (lookup ref)
                                 ":anchor/seq" (inc i))
                (contains? a "page")       (assoc ":anchor/page" (str (get a "page")))
                (contains? a "quote")      (assoc ":anchor/quote" (str (get a "quote")))
                (some? (get a "occurrence")) (assoc ":anchor/occurrence" (get a "occurrence"))))))))

        ;; ---- the facts (a file a month under facts/, oldest first)
        facts-tx
        (vec
         (for [rel  (journal "facts")
               :let [f (nss/file rel)]
               [id time fact] (text/kept f :facts
                                         #(vec (for [line (text/splitlines (text/read-text f))
                                                     :let [[_ id time fact] (re-find fact-line line)]
                                                     :when id]
                                                 [id time fact])))
               :let [ref (str "facts#" id)
                     _   (node! ref ":node/title" (text/truncate fact 80))]]
           (array-map ":node/ref" ref ":fact/time" time ":fact/text" fact)))
        known-facts (set (map #(get % ":node/ref") facts-tx))
        _ (doseq [ref (keys @nodes) :when (fact-ref? ref)]
            (vswap! nodes assoc-in [ref ":node/exists"] (contains? known-facts ref)))

        ;; ---- the log (a file a month under log/, oldest first, read as one)
        entries
        (log-entries (mapcat #(text/splitlines (text/read-text (nss/file %))) (journal "log")))
        ;; an entry is a node of its own, named by where it is read: the month's page and
        ;; its heading's id there (`log-entry-refs`)
        log-tx
        (vec
         (map-indexed
          (fn [i [[date op title body] ref]]
            (let [said     (text/strip (str/join "\n" body))
                  mentions (->> (entry-links (str title "\n" (str/join "\n" body)))
                                (filter #(truthy (get-in @nodes [% ":node/exists"])))
                                set sort vec)]
              (node! ref ":node/title" (str date " " title))
              (cond-> (array-map ":node/ref" ref ":log/date" date ":log/op" op
                                 ":log/title" title ":log/seq" (inc i))
                (not= "" said) (assoc ":log/text" said)
                (seq mentions) (assoc ":log/mentions" (mapv lookup mentions)))))
          (map vector entries (log-entry-refs entries))))

        ;; ---- the corpus search covers (wiki.index/corpus, the one definition)
        _ (doseq [{:keys [rel]} (index/corpus)
                  :let [ref (nss/ref-for-path rel)]
                  :when ref]
            (node! ref ":node/indexed" true))

        ;; ---- embeddings: what each document was embedded from, and whether its
        ;; text has changed since (the hash build-embeddings compares)
        embed-tx
        (let [f (nss/file "embeddings" "manifest.json")]
          (if-not (.exists f)
            []
            (let [current (into {} (for [d (embeddings/gather)]
                                     ;; (an annotation's text is drawn from the pages too)
                                     [(:path d) (if (str/starts-with? (:path d) "annotations/")
                                                  (embed/content-hash (:text d))
                                                  (text/kept (nss/file (:path d)) :embed-hash #(embed/content-hash (:text d))))]))]
              (vec (for [d (get (text/kept f :json #(json/read-str (slurp f))) "docs")
                         :let [path (get d "path")
                               cur  (current path)
                               ref  (when cur (nss/ref-for-path path))]
                         :when ref ; gone from the corpus: nothing to say
                         :let [_ (node! ref)]]
                     (cond-> (array-map ":node/ref" ref
                                        ":embed/hash" (get d "hash")
                                        ":embed/chunks" (get d "n_chunks")
                                        ":embed/tokens" (get d "n_tokens"))
                       (not= cur (get d "hash")) (assoc ":embed/stale" true)))))))

        ;; ---- page summaries: one committed entity map per page (wiki.summaries)
        summary-tx
        (vec (for [name (children summaries/dir)
                   :when (str/ends-with? name ".json")
                   :let [e   (try (json/read-str (slurp (nss/file summaries/dir name)))
                                  (catch Exception _ nil))
                         ref (when (map? e) (get e ":node/ref"))]
                   :when (string? ref)
                   :let [_    (node! ref)
                         page (some-> (nss/resolve-rel ref) nss/file)
                         stale? (and (not (get e ":summary/edited"))
                                     page (.isFile ^File page)
                                     (not= (get e ":summary/hash")
                                           (text/kept page :summary-hash #(embed/content-hash (text/read-text page)))))]]
               ;; built whole: assoc past 8 keys would turn it into an (unordered) hash-map
               (apply array-map ":node/ref" ref
                      (concat (mapcat (fn [a] (when (some? (get e a)) [a (get e a)]))
                                      summaries/graph-attrs)
                              (when stale? [":summary/stale" true])))))

        ;; ---- records: rows of tabular raw data, by the mappings in graph/records/
        ;; (a reference to something that is no node is left out; a mapping that
        ;; cannot be run is reported and contributes nothing, rather than failing
        ;; the whole build)
        records-tx
        (let [es    (try (records/entities)
                         (catch Exception e
                           (binding [*out* *err*]
                             (println (str "graph: records skipped — " (or (ex-message e) (str e)))))
                           []))
              known (into (set (keys @nodes)) (map #(get % ":node/ref") es))
              ref?  (fn [v] (and (vector? v) (= ":node/ref" (first v))))
              refs? (fn [v] (or (ref? v) (and (vector? v) (seq v) (every? ref? v))))
              part  (fn [e keep?]
                      (apply array-map ":node/ref" (get e ":node/ref")
                             (mapcat (fn [[k v]]
                                       (cond
                                         (= k ":node/ref") nil
                                         (not (keep? v))   nil
                                         (ref? v)          (when (known (second v)) [k v])
                                         (refs? v)         (when-let [vs (seq (filter #(known (second %)) v))] [k (vec vs)])
                                         :else             [k v]))
                                     e)))]
          ;; every record first, then what they refer to: a reference resolves only
          ;; to an entity already there, and records refer to each other in any order
          (vec (concat (for [e es] (part e (complement refs?)))
                       (for [e es :let [m (part e refs?)] :when (> (count m) 1)] m))))

        ;; ---- the review queue and the tickets: one committed entity map per item
        ;; (wiki.review, wiki.tickets). An item is a record of its own kind: no page,
        ;; its namespace its type. What it refers to (the pages it is about, the
        ;; facts that answer it, the tickets it waits on) is a reference, kept only
        ;; where the thing is a node
        ;; and the ingest queue (wiki.ingest): the operator's uploads, local state;
        ;; and the Ask runs with their tool calls (wiki.ask-runs), local state too, and
        ;; the task runs (wiki.task-runs); and the shared lists and who decides what of
        ;; them (wiki.peers), local state
        [review-tx ticket-tx ingest-tx ask-tx task-run-tx peer-tx]
        (let [reviews (review/items)
              tickets (tickets/tickets)
              uploads (if *local-state* (ingest/graph-items) [])
              [asks calls] (ask-runs/graph-items *local-state*)
              task-runs (task-runs/graph-items *local-state*)
              [peers lists authorities shared-items shared-links shared-entries] (peers/graph-items *local-state*)
              known   (into (set (keys @nodes))
                            (concat (keep #(get % ":node/ref") records-tx)
                                    (map #(get % ":node/ref") reviews)
                                    (map #(get % ":node/ref") tickets)
                                    (map #(get % ":node/ref") uploads)
                                    (map #(get % ":node/ref") asks)
                                    (map #(get % ":node/ref") calls)
                                    (map #(get % ":node/ref") task-runs)
                                    (map #(get % ":node/ref") (concat peers lists shared-items shared-links shared-entries))))
              ref?    (fn [v] (and (vector? v) (seq v)
                                   (or (= ":node/ref" (first v))
                                       (every? #(and (vector? %) (= ":node/ref" (first %))) v))))
              kept    (fn [v] (if (= ":node/ref" (first v))
                                (when (known (second v)) v)
                                (when-let [vs (seq (filter #(known (second %)) v))] (vec vs))))
              items   (fn [es ns attrs]
                        (vec (concat
                              (for [e es]
                                (apply array-map ":node/ref" (get e ":node/ref") ":node/ns" ns ":node/exists" true
                                       (mapcat (fn [a] (let [v (get e a)] (when (and (some? v) (not (ref? v))) [a v])))
                                               attrs)))
                              (for [e es
                                    :let [m (apply array-map ":node/ref" (get e ":node/ref")
                                                   (mapcat (fn [a] (let [v (get e a)]
                                                                     (when (ref? v) (when-let [k (kept v)] [a k]))))
                                                           attrs))]
                                    :when (> (count m) 1)]
                                m))))]
          [(items reviews "review" review/graph-attrs)
           (items tickets "ticket" tickets/graph-attrs)
           (items uploads "ingest" ingest/graph-attrs)
           ;; every run and call first, then their references: a run's points at its calls
           (let [es (concat (items asks "ask-run" ask-runs/graph-attrs) (items calls "tool-call" ask-runs/call-attrs))]
             (vec (concat (filter #(contains? % ":node/ns") es) (remove #(contains? % ":node/ns") es))))
           (items task-runs "task-run" task-runs/graph-attrs)
           ;; (every entity first, then their references: an entry points at a link)
           (let [es (concat (items peers "peer" peers/peer-attrs) (items lists "shared-list" peers/list-attrs)
                            (items authorities "authority" peers/authority-attrs)
                            (items shared-items "shared-item" peers/item-attrs)
                            (items shared-links "shared-link" peers/link-attrs)
                            (items shared-entries "shared-entry" peers/entry-attrs))]
             (vec (concat (filter #(contains? % ":node/ns") es) (remove #(contains? % ":node/ns") es))))])

        ;; ---- the type hierarchy: graph/types.json, one entity per type
        declared-tx
        (let [f (nss/file "graph" "types.json")
              types (when (.isFile ^File f)
                      (try (get (json/read-str (slurp f)) "types") (catch Exception _ nil)))]
          (types-tx types))

        ;; ---- git history (wiki/ sources/ annotations/)
        hist   ((or *git-history* git-history) ["wiki" "sources" "annotations"])
        sorted-nodes (mapv @nodes (sort (keys @nodes)))
        git-tx (vec (for [n sorted-nodes
                          :let [[created modified commits modified-at]
                                (get hist (get n ":node/path" ""))]
                          :when created]
                      (array-map ":node/ref" (get n ":node/ref")
                                 ":node/created" created
                                 ":node/modified" modified
                                 ":node/commits" commits
                                 ":node/modified-at" modified-at)))]
    (vec (for [[label tx] [["nodes" sorted-nodes]
                           ["wiki links & citations" links-tx]
                           ["git history" git-tx]
                           ["source extractions" extracted-tx]
                           ["org-roam ids" (into raw-org-tx src-org-tx)]
                           ["federated sidecars" fed-tx]
                           ["annotations" ann-tx]
                           ["facts" facts-tx]
                           ["log" log-tx]
                           ["embeddings" embed-tx]
                           ["page summaries" summary-tx]
                           ["records" records-tx]
                           ;; the moldable UI itself: its documents, views, components,
                           ;; commands and capabilities (co.fwoar.moldable.meta)
                           ["moldable UIs" (try ((requiring-resolve 'wiki.ui-store/parts))
                                                (catch Exception e
                                                  (when *strict*
                                                    (throw (ex-info (str "the UIs: " (or (ex-message e) (str e))) {} e)))
                                                  (binding [*out* *err*]
                                                    (println (str "graph: the UIs skipped — " (or (ex-message e) (str e)))))
                                                  []))]
                           ["review queue" review-tx]
                           ["tickets" ticket-tx]
                           ["ingest queue" ingest-tx]
                           ["ask runs" ask-tx]
                           ["task runs" task-run-tx]
                           ["shared lists and peers" peer-tx]
                           ["types" declared-tx]]
               :when (seq tx)]
           (conj (vec tx) (tx-meta label))))))

;; -------------------------------------------------------------------- writing

(def py-json
  "Entities are written with their keys in their own order (array-maps)."
  pyjson/ordered)

(defn transactions-json
  "One entity per line: greppable and diff-friendly while staying valid JSON."
  [txs]
  (str "[\n"
       (str/join ",\n" (for [tx txs] (str "[\n" (str/join ",\n" (map py-json tx)) "\n]")))
       "\n]\n"))

(defn llm-files
  "Sorted repo-relative paths of the LLM transaction files."
  []
  (for [name (children "graph/llm") :when (str/ends-with? name ".json")]
    (str "graph/llm/" name)))

(defn llm-times
  "{graph/llm/<file> iso-time it was last written}: the latest commit touching it,
  or its mtime when uncommitted. Staleness compares these with :node/modified-at."
  []
  (let [hist (git-history ["graph/llm"])]
    (vec (for [rel (llm-files)]
           [rel (if-let [h (get hist rel)] (nth h 3) (mtime-iso (nss/file rel)))]))))

(defn meta-json
  "graph/meta.json, formatted as json.dumps(..., indent=1)."
  [times]
  (str "{\n \"llm_committed\": {"
       (when (seq times)
         (str "\n" (str/join ",\n" (for [[k v] times] (str "  " (pyjson/ordered k) ": " (pyjson/ordered v)))) "\n "))
       "}\n}\n"))

(defn write!
  "Write graph/transactions.json and graph/meta.json; -> the LLM file times."
  [txs]
  (.mkdirs (nss/file "graph"))
  (let [times (llm-times)]
    (text/spit-whole! (nss/file "graph" "transactions.json") (transactions-json txs))
    (text/spit-whole! (nss/file "graph" "meta.json") (meta-json times))
    times))

(defn snapshot!
  "Apply schema + pipeline + LLM transactions and write graph/db.json:
  {built, schema, stats, llm, db}. -> {:stats :warnings}."
  [txs times]
  (let [schema    (json/read-str (slurp (nss/file "graph" "schema.json")))
        committed (into {} times)
        files     (for [rel (llm-files)]
                    (try
                      {:file rel :data (json/read-str (slurp (nss/file rel))) :committed (committed rel)}
                      (catch Exception e
                        {:warning (str rel ": invalid JSON (" (ex-message e) ") — skipped")})))
        {:keys [db warnings llm-report]}
        (g/build-db {:schema     schema
                     :namespaces (nss/all-json)
                     :pipeline   txs
                     :llm-files  (remove :warning files)})
        warnings  (into (vec (keep :warning files)) warnings)
        s         (g/stats db)
        stats     {"datoms"       (:datoms s)
                   "nodes"        (:nodes s)
                   "wiki_pages"   (:wiki-pages s)
                   "typed_pages"  (:typed-pages s)
                   "pipeline_txs" (count txs)
                   "llm_txs"      (count llm-report)
                   "warnings"     (count warnings)}]
    (text/spit-whole! (nss/file "graph" "db.json")
          (json/write-str {"built"  (str (.truncatedTo (Instant/now) ChronoUnit/MILLIS))
                           "schema" schema
                           "stats"  stats
                           "llm"    (for [r llm-report]
                                      {"file" (:file r) "datoms" (:datoms r) "minted" (:minted r)})
                           "db"     (d/serializable db)}
                          :escape-unicode false
                          :escape-slash false))
    {:stats stats :warnings warnings :db db}))

(def cli-spec
  "Structured CLI specification for `wiki build-graph`."
  {:doc "extract the deterministic graph (graph/transactions.json) and snapshot graph/db.json"
   :positionals []
   :options [{:long "--no-snapshot" :doc "write graph/transactions.json without snapshotting graph/db.json"}
             {:long "--strict" :doc "exit non-zero on graph warnings"}
             {:long "--quiet" :doc "suppress warnings on stderr"}]})

(defn run
  "`wiki build-graph --from-files` (wiki.graph.present/run): the graph folded from the
  files, with no store. -> exit code."
  [args]
  (cli/handle!
   "build-graph" cli-spec args
   (fn [{:keys [opts]}]
     (let [txs   (build)
           times (write! txs)]
       (println (str "wrote graph/transactions.json: " (count txs) " transactions, "
                     (reduce + (map #(dec (count %)) txs)) " entities"))
       (if (opts "--no-snapshot")
         0
         (let [{:keys [stats warnings]} (snapshot! txs times)]
           (when-not (opts "--quiet")
             (binding [*out* *err*]
               (doseq [w warnings] (println (str "warning: " w)))))
           (println (str "wrote graph/db.json: " (stats "datoms") " datoms, " (stats "nodes")
                         " nodes; " (stats "typed_pages") "/" (stats "wiki_pages")
                         " wiki pages typed by the LLM layer (" (stats "llm_txs") " LLM tx"
                         (when (not= 1 (stats "llm_txs")) "s") ", " (count warnings) " warning"
                         (when (not= 1 (count warnings)) "s") ")"))
           (if (and (opts "--strict") (seq warnings)) 1 0)))))))
