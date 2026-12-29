(ns wiki.lint
  "Lint the wiki: broken [[links]], orphan pages, missing citations, malformed
  facts, annotation marker pairing and stand-off anchor validity, and the graph
  store's errors and warnings. Also linkify-raw, which converts plain raw/ path
  citations in wiki pages to [[raw:...]] links.

  Ports of scripts/check_links.py and scripts/linkify_raw.py."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [co.fwoar.markdown :as md]
            [co.fwoar.moldable.db :as d]
            [wiki.annotations :as ann]
            [wiki.cli :as cli]
            [wiki.files :as files]
            [wiki.graph.checks :as checks]
            [wiki.graph.ledger :as ledger]
            [wiki.graph.present :as present]
            [wiki.graph.store :as store]
            [wiki.init :as init]
            [wiki.journal :as journal]
            [wiki.markdown.wiki :as wmd]
            [wiki.namespaces :as nss]
            [wiki.plugin :as plugin]
            [wiki.quote-check :as quote-check]
            [wiki.text :as text]))

(def ^:private link #"\[\[([^\]|]+)(?:\|[^\]]*)?\]\]")
(defn- prose
  "What a text says outside its code, as the Markdown engine reads it
  (co.fwoar.markdown, in the wiki's dialect): its wiki links and annotation
  markers, in order, one to a line, each written as a page writes it. What is code
  — a span, a fenced or an indented block — is the engine's to say, and so is
  what is no link for another reason (mathematics, raw HTML): the lint reports
  the links a reader is drawn, and pairs no backticks of its own (`s` may be the tree,
  parsed already; ticket:c9deb5c5:
  a code span holding a literal fence left every backtick after it paired with
  the wrong one, and a fenced block's `[[:prop :object]]` was reported as a
  broken link)."
  [s]
  (->> (tree-seq coll? seq (if (string? s) (md/parse s wmd/dialect) s))
       (keep (fn [node]
               (when (vector? node)
                 (let [[tag attrs] node]
                   (case tag
                     :wikilink  (str "[[" (:ref attrs) (when (seq (:label attrs)) (str "|" (:label attrs))) "]]")
                     :ann-open  (str "[[<ann:" (:id attrs) "]]")
                     :ann-close (str "[[>ann:" (:id attrs) "]]")
                     nil)))))
       (str/join "\n")))
(defn- cut-links
  "The text of a tree's table cells that holds a `[[`: a `[[ref|label]]` written in a
  table, whose bar ends the cell, so the link is drawn as two cells of broken text and
  the row has a cell too many (ticket:f79999f5). What is code or mathematics in a cell
  is not text."
  [tree]
  (let [found (volatile! [])]
    ((fn walk [n cell?]
       (cond
         (string? n) (when (and cell? (str/includes? n "[[")) (vswap! found conj n))
         (vector? n) (when-not (#{:code :pre :math :math-block :raw :html} (first n))
                       (let [cell? (or cell? (contains? #{:td :th} (first n)))]
                         (doseq [c (drop 2 n)] (walk c cell?))))))
     tree false)
    @found))
(def ^:private ann-start #"\[\[<ann:([^\]]+)\]\]")
(def ^:private ann-end #"\[\[>ann:([^\]]+)\]\]")
;; A fact must be exactly one line, `<id> <iso timestamp>: prompt`: that shape is
;; what makes facts.md safe to merge line by line.
(def ^:private fact-line #"(?U)^[0-9a-f]{6,} \d{4}-\d{2}-\d{2}T\d\d:\d\d:\d\d")

(defn- citation-pattern
  "Ground-truth citation forms: facts, raw/sources paths, annotations, and any
  federated-wiki directory or [[ns:...]] prefix."
  []
  (re-pattern
   (str "facts\\.md|\\[\\[facts|raw/|sources/|annotations/|\\[\\[source:|\\[\\[raw:|\\[\\[ann:"
        (apply str (for [ns (nss/federated)]
                     (str "|" (:directory ns) "/|\\[\\[" (:prefix ns)))))))

(defn- py-repr [x]
  (cond (nil? x) "None"
        (string? x) (str "'" x "'")
        (true? x) "True"
        (false? x) "False"
        :else (str x)))

(defn- exists? [rel] (boolean (and rel (.exists (nss/file rel)))))

(defn- entity-there?
  "Whether a ref of one of the graph's kinds (`ticket:<id>`, `review:<id>`: a namespace
  whose refs are entities, not files) names an entity the graph `db` holds. A link alone
  leaves a node in the graph, whose :node/exists is false and of which nothing else is
  said; a record that names no file (a frame) has a false one too, and attributes of its
  own. With no graph to ask (nil) it cannot be said, and is taken to be there: the report
  says the graph was skipped."
  [db ref]
  (or (nil? db)
      (let [said (d/q '[:find ?a ?v :in $ ?r :where [?e :node/ref ?r] [?e ?a ?v]] db (text/strip ref))]
        (boolean (some (fn [[a v]] (if (= :node/exists a) (true? v) (not (#{"node" "entity"} (namespace a))))) said)))))

(defn snapshot-lines
  "What the snapshot says it lacks of the present (wiki.graph.present): a merge whose graph
  conflicts and is not applied, a store that could not be brought on or was being brought on
  by another process, a clone with no store yet. check-links read the graph, so what was
  pending has been applied where it could be. -> lint lines (not counted as problems: the
  graph's report follows)."
  []
  (let [{:strs [from complete why no_store stopped_at overlay read_error store_place apply_error] :as had} (present/recorded)]
    (cond
      (nil? had)
      ["graph: graph/db.json says nothing of what it was read from (an older program wrote it): run build-index"]

      read_error
      [(str "graph warn: the store at " store_place " could not be read: " read_error
            " — the graph is folded from the files meanwhile (wiki store says more; make it again: wiki store forward)")]

      apply_error
      [(str "graph warn: the store could not be brought on: " apply_error " — what it lacks is laid over")]

      stopped_at
      [(str "graph warn: the merge " (subs stopped_at 0 8) " conflicts in the graph and is not applied: "
            "a transaction file committed after it settles it (wiki store bring says what)")]

      no_store
      [(str "graph: folded from the files (" why "): bin/wiki build-index --make makes the clone's store")]

      (not complete)
      [(str "graph: the snapshot is not the whole of the present (the store is being brought on by another "
            "process, or could not be: build-index says why)" (when overlay ": what it lacks is laid over"))]

      (= "files" from)
      [(str "graph: folded from the files (" why ")")]

      :else [])))

(defn graph-report
  "The graph store's errors and warnings as lint lines. -> [lines error-count]."
  []
  (if-let [db (store/load-db)]
    (let [results (checks/run db)
          lines   (for [r results
                        :when (not= "info" (:level r))
                        it (:items r)]
                    (str "graph " (:level r) ": " (:title r) ": " (:ref it)
                         (when (seq (:detail it)) (str " — " (:detail it)))))
          info    (reduce + (for [r results :when (= "info" (:level r))] (count (:items r))))
          errors  (reduce + (for [r results :when (= "error" (:level r))] (count (:items r))))]
      [(cond-> (into (snapshot-lines) lines)
         (pos? info) (conj (str "graph: " info " informational finding(s) — wiki graph-check")))
       errors])
    [["graph: skipped (needs graph/db.json — run build-index)"] 0]))

;; ---------------------------------------------------------------- stale bundles

;; ClojureScript compiles to committed bundles — the graph store's node CLI, the
;; moldable UIs' browser code — each stamped by its build script with a hash of
;; the inputs it was built from. A bundle whose stamp no longer matches has
;; fallen behind its sources: under advanced compilation one rebuild renames
;; identifiers across the whole file, so catching up late lands days of changes
;; as one unreadable diff.
(def ^:private bundles
  "Each stamped bundle: where it is, the directory of its sources, the name in
  its stamp line, and the script that rebuilds it."
  [;; the node CLI: the graph store, and the framework's graph code it is built on
   {:bundle "scripts/graph.cjs" :src ["libs/wiki/src/wiki/graph" "libs/moldable/src/co/fwoar/moldable"]
    :stamp "wiki-graph-inputs" :script "scripts/build-cljs.sh"}
   ;; the browser bundle is built from its own directory and from the portable code
   ;; it shares with the server: the UI renderer, the views, Markdown, the graph store
   {:bundle "libs/wiki/resources/viewer/ui.js" :src ["libs/wiki/src/wiki" "libs/wiki/src/wiki/graph" "libs/wiki/src/wiki/markdown" "libs/wiki/src/wiki/ui"
                                 "libs/peg/src/co/fwoar" "libs/markdown/src/co/fwoar" "libs/markdown/src/co/fwoar/markdown"
                                 "libs/moldable/src/co/fwoar" "libs/moldable/src/co/fwoar/moldable"]
    :stamp "wiki-ui-inputs" :script "scripts/build-ui.sh"}
   ;; the core the wiki's native apps run: the native core's API and the portable code
   ;; it shares with the server and the browser
   {:bundle "libs/wiki-apple/Sources/WikiKit/Resources/wiki-core.js"
    :src ["libs/wiki/src/wiki" "libs/wiki/src/wiki/graph" "libs/wiki/src/wiki/markdown"
          "libs/peg/src/co/fwoar" "libs/markdown/src/co/fwoar" "libs/markdown/src/co/fwoar/markdown"
          "libs/moldable/src/co/fwoar" "libs/moldable/src/co/fwoar/moldable"
          "libs/moldable-native/src/co/fwoar/moldable_native"]
    :stamp "wiki-native-inputs" :script "scripts/build-native.sh"}
   ;; the framework's own script and styles, for an application that is only its UIs
   ;; (the library's own build: its inputs are named from its directory, :base, so the
   ;; stamp is the same when the library is a repository of its own)
   {:bundle "libs/moldable/resources/co/fwoar/moldable/public/moldable.js"
    :base "libs/moldable" :src ["src/co/fwoar/moldable"] :config ["deps.edn" "shadow-cljs.edn"]
    :stamp "moldable-inputs" :script "scripts/build-moldable.sh"}
   ;; the core a native port runs, built from its own sources and the framework's
   ;; portable code beside it (only checked where the framework is beside it)
   {:bundle "libs/moldable-native/resources/co/fwoar/moldable_native/moldable-core.js"
    :base "libs/moldable-native" :src ["src/co/fwoar/moldable_native" "../moldable/src/co/fwoar/moldable"]
    :config ["deps.edn" "shadow-cljs.edn"]
    :stamp "moldable-native-inputs" :script "libs/moldable-native/build.sh"}])

(def ^:private copied
  "The viewer's copies of the framework's stylesheets: [copy source]."
  [["libs/wiki/resources/viewer/ui.css" "libs/moldable/resources/co/fwoar/moldable/css/ui.css"]
   ["libs/wiki/resources/viewer/graph.css" "libs/moldable/resources/co/fwoar/moldable/css/graph.css"]])

(defn- sha256-hex [^bytes bs]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") bs)]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn bundle-inputs-hash
  "The hash a build script stamps: sha256 over `sha256sum`'s lines (\"<hex>  <path>\")
  for the inputs — the .cljc/.cljs files directly in `src` (a directory, or
  several; default: the graph store's) and the build's own configuration —
  sorted bytewise. nil when this root has no such sources."
  ([] (bundle-inputs-hash "libs/wiki/src/wiki/graph"))
  ([src] (bundle-inputs-hash src nil))
  ([src {:keys [base config]}]
   ;; `base`: the directory the inputs are named from (and hashed by their names in)
   (let [at    (fn [p] (if base (str base "/" p) p))
         srcs  (for [dir (if (string? src) [src] src)
                     n   (files/children (at dir))
                     :when (re-find #"\.clj[cs]$" n)]
                 (str dir "/" n))
         paths (sort (concat srcs (or config ["deps.edn" "shadow-cljs.edn" "package.json" "pnpm-lock.yaml"])))]
     (when (and (seq srcs) (every? #(exists? (at %)) paths))
       (sha256-hex
        (.getBytes ^String
         (apply str (for [p paths]
                      (str (sha256-hex (java.nio.file.Files/readAllBytes (.toPath (nss/file (at p)))))
                           "  " p "\n")))
         "UTF-8"))))))

(defn stale-bundles
  "Problem lines for bundles missing a stamp or stamped from other inputs."
  []
  (concat
   (for [[copy source] copied
         :when (and (exists? copy) (exists? source)
                    (not= (slurp (nss/file source))
                          (second (str/split (slurp (nss/file copy)) #"\n" 2))))]
     (str "stale copy (edit " source ", then scripts/build-moldable.sh): " copy))
  (for [{:keys [bundle src stamp script] :as entry} bundles
        :let [want (bundle-inputs-hash src entry)]
        :when (and want (exists? bundle))
        :let [head (with-open [r (io/reader (nss/file bundle))]
                     (str/join "\n" (take 2 (line-seq r))))
              have (second (re-find (re-pattern (str "// " stamp ": ([0-9a-f]{64})")) head))]
        :when (not= want have)]
    (str "stale bundle (rebuild with " script "): " bundle
         (if have "" " (no inputs stamp)")))))

;; ---------------------------------------------------------------- stale fixtures

;; WikiKit's offline fixtures (wiki.native-fixtures) take a minute to check by
;; writing them again, so they carry a stamp, as a bundle does: a hash of what the
;; writer reads of this checkout. It is written with them; a checkout whose inputs
;; hash otherwise has left them behind. (The template's LLM-layer transactions are
;; not hashed: a change there that moves a Meta page's place is seen in index.md,
;; which names the Meta pages, and `--check` is the exact test.)
(def fixtures-stamp "libs/wiki-apple/Tests/WikiKitTests/Fixtures/inputs.stamp")

(defn- files-under [dir]
  (when (.isDirectory (nss/file dir))
    (for [n (sort (files/children dir))
          p (let [rel (str dir "/" n)]
              (if (.isDirectory (nss/file rel)) (files-under rel) [rel]))]
      p)))

(defn fixture-inputs-hash
  "The hash the fixtures' stamp holds: sha256 over \"<hex>  <path>\" lines for the
  Meta pages (the index names them), the schema, the types, the namespaces' making, the
  program's UI documents and components, and the portable code the panes are drawn
  by (the native bundle's inputs)."
  []
  (let [metas (map #(str "wiki/" (:ref %) ".md") (init/meta-pages (nss/file ".")))
        paths (sort (filter exists? (concat metas ["graph/schema.json" "graph/types.json" "libs/wiki/src/wiki/namespace_set.cljc"]
                                            (files-under "libs/wiki/resources/wiki/ui"))))
        code  (some #(when (= "wiki-native-inputs" (:stamp %)) (bundle-inputs-hash (:src %) %)) bundles)]
    (sha256-hex
     (.getBytes ^String
      (str (apply str (for [p paths]
                        (str (sha256-hex (java.nio.file.Files/readAllBytes (.toPath (nss/file p)))) "  " p "\n")))
           "meta " (str/join " " (map #(str "wiki/" (:ref %)) (init/meta-pages (nss/file "."))))
           "\ncode " code "\n")
      "UTF-8"))))

(defn fixtures-stamp-hash
  "What the stamp holds: the inputs' hash and the hash of each fixture file beside it
  (so a fixture written by hand, or from another graph, is seen as stale too)."
  []
  (let [dir   "libs/wiki-apple/Tests/WikiKitTests/Fixtures"
        names (filter #(str/ends-with? % ".json") (when (.isDirectory (nss/file dir)) (sort (files/children dir))))]
    (sha256-hex
     (.getBytes ^String
      (apply str (fixture-inputs-hash) "\n"
             (for [n names]
               (str (sha256-hex (java.nio.file.Files/readAllBytes (.toPath (nss/file (str dir "/" n))))) "  " n "\n")))
      "UTF-8"))))

(defn stale-fixtures
  "Problem lines when the fixtures' stamp is missing or from other inputs."
  []
  (when (and (exists? "libs/wiki-apple/Tests/WikiKitTests/Fixtures/offline-copy.json")
             (exists? "graph/schema.json"))
    (let [have (when (exists? fixtures-stamp) (str/trim (slurp (nss/file fixtures-stamp))))]
      (when (not= have (fixtures-stamp-hash))
        [(str "stale WikiKit fixtures (write them again: clojure -M:test -m wiki.native-fixtures): "
              fixtures-stamp (if have "" " (no inputs stamp)"))]))))

(defn stale-plugins
  "Problem lines for plugins that run in the browser whose bundle is missing, or
  was compiled from other text than their source now holds."
  []
  (for [{:keys [name state]} (plugin/browser-plugins) :when (not= :current state)]
    (str (if (= :missing state) "plugin not compiled" "stale plugin bundle")
         " (compile with scripts/build-plugins.sh): plugins/" name ".js")))

(defn check
  "Run every check. -> {:lines [problem lines, then graph lines] :problems n
  :graph-errors n}."
  []
  (let [pages       (vec (for [n (files/children "wiki") :when (str/ends-with? n ".md")] (str "wiki/" n)))
        annotations (vec (for [n (files/children "annotations") :when (str/ends-with? n ".md")]
                           (str "annotations/" n)))
        out         (volatile! [])
        problem!    (fn [& xs] (vswap! out conj (apply str xs)))

        fact-ids    (set
                     (for [rel (nss/journal-files "facts")
                           [i ln] (map-indexed vector (text/splitlines (text/read-text (nss/file rel))))
                           :let [id (cond
                                      (= "" (text/strip ln)) nil
                                      (re-find fact-line ln)
                                      (do ;; a fact is in the file of the month its timestamp names
                                        (when-not (= rel (nss/journal-file "facts" (subs (second (re-seq #"(?U)\S+" ln)) 0 7)))
                                          (problem! "fact in the wrong month's file at " rel ":" (inc i)))
                                        (first (re-seq #"(?U)\S+" ln)))
                                      :else (do (problem! "malformed fact (must be one line `<id> <iso>: prompt`) at " rel ":" (inc i))
                                                nil))]
                           :when id]
                       id))
        index-file  (nss/file "search-index.json")
        index-docs  (if (.exists index-file)
                      (try (get (json/read-str (slurp index-file)) "docs" {})
                           (catch Exception e
                             (problem! "invalid search-index.json: " (ex-message e))
                             {}))
                      {})

        graph       (delay (store/load-db)) ; asked only where a link names an entity

        ;; ---- links in pages, annotation notes, the index and the log
        scan-links  (fn [linked rel s]
                      (reduce
                       (fn [linked [_ ref]]
                         (let [i      (.indexOf ^String ref "#")
                               base   (if (neg? i) ref (subs ref 0 i))
                               anchor (if (neg? i) "" (subs ref (inc i)))
                               target (nss/resolve-rel ref)]
                           (cond
                             (and (= "facts" (text/strip base)) (not= anchor ""))
                             (when-not (fact-ids anchor)
                               (problem! "broken fact citation in " rel ": [[" ref "]]"))

                             ;; federated pages are fetched lazily — never "broken"
                             (:federated (first (nss/split-ref base))) nil

                             ;; an entity of the graph has no file: the graph says if it is there
                             (:entities (first (nss/split-ref base)))
                             (when-not (entity-there? @graph base)
                               (problem! "broken link in " rel ": [[" ref "]]"))

                             (not (exists? target))
                             (problem! "broken link in " rel ": [[" ref "]]"))
                           (conj linked target)))
                       linked
                       (re-seq link s)))
        {:keys [linked wiki-text]}
        (reduce
         (fn [acc rel]
           (let [s (if (str/starts-with? rel "annotations/")
                     (let [{:keys [body kind]} (ann/read-annotation (nss/file rel))]
                       (when-not (#{"annotation" "highlight"} kind)
                         (problem! "bad annotation kind in " rel ": " (py-repr kind)))
                       (prose body)) ; lint the note, not anchor quotes
                     (let [tree (md/parse (text/read-text (nss/file rel)) wmd/dialect)]
                       ;; (a page's only: a line of the log, once written, cannot be mended)
                       (when (str/starts-with? rel "wiki/")
                         (doseq [cell (cut-links tree)]
                           (problem! "link cut in two by a table cell in " rel ": " (text/strip cell)
                                     " (in a table the bar of [[ref|label]] is escaped: [[ref\\|label]])")))
                       (prose tree)))]
             (cond-> (update acc :linked scan-links rel s)
               (str/starts-with? rel "wiki/") (update :wiki-text conj [rel s]))))
         {:linked #{} :wiki-text []}
         (concat pages annotations ["index.md"] (nss/journal-files "log")))]

    ;; ---- nothing is left in the single files the journals were (a program from before
    ;; the split, still running, appends there, and nothing reads it)
    (doseq [rel ["facts.md" "log.md"] :when (.exists (nss/file rel))]
      (problem! rel " is not read any more: the journals are a file a month (wiki split-journals moves it)"))

    ;; ---- the journals are append-only: a month's file still begins with what the last
    ;; commit holds of it (not asked in the middle of a merge, whose union of two
    ;; sides' appends is committed before it is the file's past)
    (when (and (.exists (nss/file ".git")) (not (.exists (nss/file ".git" "MERGE_HEAD"))))
      (doseq [rel (mapcat nss/journal-files ["facts" "log"])
              :let [{:keys [exit out]} (shell/sh "git" "-c" "core.quotepath=false" "show" (str "HEAD:" rel)
                                                 :dir (str nss/*root*))]
              :when (and (zero? exit) (not (str/starts-with? (text/read-text (nss/file rel)) out)))]
        (problem! rel " is append-only: what the last commit holds of it was changed or removed")))

    ;; ---- a transaction file states what it did when it was committed: a store that has
    ;; applied it does not apply it again; and main's line, which stores follow, only grows (nor is this asked in the middle of a merge)
    (when (and (.exists (nss/file ".git")) (.isDirectory (nss/file "graph" "llm")) (not (.exists (nss/file ".git" "MERGE_HEAD"))))
      (run! problem! (try (doall (concat (some-> (ledger/swapped) list) (ledger/changed-files))) (catch clojure.lang.ExceptionInfo _ nil))))

    ;; ---- no tag is left bare in the journals (a merge or a hand edit may leave one)
    (doseq [rel (mapcat nss/journal-files ["facts" "log"])
            :let [s     (text/read-text (nss/file rel))
                  safe  (journal/protect s)]
            :when (not= s safe)
            [i [was now]] (map-indexed vector (map vector (str/split s #"\n" -1) (str/split safe #"\n" -1)))
            :when (not= was now)]
      (problem! "bare HTML tag at " rel ":" (inc i)
                " (drawn as an element, it can hide the rest of the page): put it in a code span"))

    ;; ---- annotation markers come in pairs
    (doseq [[rel s] wiki-text
            :let [starts (frequencies (map second (re-seq ann-start s)))
                  ends   (frequencies (map second (re-seq ann-end s)))]
            id (sort (distinct (concat (keys starts) (keys ends))))
            :when (or (not= 1 (get starts id)) (not= 1 (get ends id)))]
      (problem! "unbalanced annotation markers in " rel ": " id))

    ;; ---- every annotation is anchored, its anchors resolve, and it is indexed
    (let [all-wiki (str/join "\n" (map second wiki-text))]
      (doseq [rel annotations
              :let [id (files/stem (files/base-name rel))
                    anchors (:anchors (ann/read-annotation (nss/file rel)))]]
        (when (and (empty? anchors) (not (str/includes? all-wiki (str "[[<ann:" id "]]"))))
          (problem! "unanchored annotation (no marker or frontmatter anchor): " rel))
        (doseq [a anchors
                :let [page-ref (str (or (get a "page") ""))
                      [ns rest] (nss/split-ref page-ref)
                      target (nss/resolve-rel page-ref)
                      occurrence (get a "occurrence" 1)]]
          (cond
            (or (contains? nss/specials page-ref) (not (and (:annotatable ns) (:standoff ns))))
            (problem! "bad anchor page (not a stand-off namespace) in " rel ": " (py-repr page-ref))

            (not (and target (.isFile (nss/file target))))
            (problem! "anchor page missing in " rel ": " page-ref)

            :else
            (do
              (when-not (and (integer? occurrence) (>= occurrence 1))
                (problem! "bad anchor occurrence in " rel ": " (py-repr (get a "occurrence"))))
              (when (zero? (ann/quote-findable (str (or (get a "quote") ""))
                                               (text/read-text (nss/file target))
                                               (nss/contiguous-quote-match? ns rest)))
                (problem! "anchor quote not found in " target " (" rel ")")))))
        (let [doc (get index-docs rel)]
          (cond
            (empty? doc) (problem! "unindexed annotation (run bin/wiki build-index): " rel)
            (empty? (get doc "pages")) (problem! "unprocessed annotation (missing index page anchor): " rel)))))

    ;; ---- every page is linked from somewhere and cites ground truth
    (let [citation (citation-pattern)]
      (doseq [rel pages]
        (when-not (linked rel)
          (problem! "orphan page (no inbound links): " rel))
        (when-not (re-find citation (text/read-text (nss/file rel)))
          (problem! "no ground-truth citation: " rel))))

    (run! problem! (stale-bundles))
    (run! problem! (stale-plugins))
    (run! problem! (stale-fixtures))

    ;; ---- every quotation is in the source it cites, at the place it cites: a finding
    ;; the baseline (lint/quote-baseline.txt) does not hold is a problem; the known ones
    ;; are counted, in a line that is not one (wiki.quote-check)
    (let [{:keys [problems notes]} (quote-check/lint)
          [graph-lines graph-errors] (graph-report)]
      (run! problem! problems)
      {:lines (-> @out (into notes) (into graph-lines)) :problems (count @out) :graph-errors graph-errors})))

(def check-spec
  "Structured CLI specification for `wiki check-links`."
  {:doc "lint: broken links, orphans, missing citations, annotation anchors, quotations not in the source they cite (but for the baseline's), graph health"
   :positionals []
   :options [{:long "--graph-strict" :doc "treat graph errors as lint failures"}]})

(defn check-command
  "check-links [--graph-strict]. -> exit code (non-zero on problems)."
  [args]
  (cli/handle!
   "check-links" check-spec args
   (fn [{:keys [opts]}]
     (let [{:keys [lines problems graph-errors]} (check)
           problems (+ problems (if (opts "--graph-strict") graph-errors 0))]
       (run! println lines)
       (println (if (pos? problems) (str problems " problem(s)") "ok"))
       (if (pos? problems) 1 0)))))

;; ---------------------------------------------------------------- linkify-raw

(def ^:private a-link #"\[\[[^\]]*\]\]")
(def ^:private linespec ":\\d(?:[\\d,\\s-]*\\d)?")
(def ^:private raw-target
  (re-pattern (str "(?U)raw/([A-Za-z0-9._/-]+)(" linespec ")?|\\b(tr\\d{2}-cap\\d{2}\\.md)\\b")))
(def ^:private existing-link
  (re-pattern (str "(?U)\\[\\[raw:([^\\]|]+)\\]\\](" linespec ")")))

(defn- outside
  "Apply f to the parts of s that do not match `pattern`; matches pass through."
  [pattern f s]
  (let [m  (re-matcher pattern s)
        sb (StringBuilder.)]
    (loop [pos 0]
      (if (.find m)
        (do (.append sb ^String (f (subs s pos (.start m))))
            (.append sb (.group m))
            (recur (.end m)))
        (str (.append sb ^String (f (subs s pos))))))))

(defn- ticks-at "How many backticks stand at i." [^String s i end]
  (loop [j i] (if (and (< j end) (= \` (.charAt s j))) (recur (inc j)) (- j i))))

(defn- span-ranges
  "The code spans of s between `from` and `end` (one paragraph's text), as
  CommonMark pairs them: a run of backticks opens a span that the next run of the
  same length closes, a run nothing closes is text, and a backslash takes a
  backtick out of it. -> [[start end] ...]"
  [^String s from end]
  (loop [i from, out []]
    (cond
      (>= i end) out
      (and (= \\ (.charAt s i)) (< (inc i) end) (= \` (.charAt s (inc i)))) (recur (+ i 2) out)
      (= \` (.charAt s i))
      (let [k     (ticks-at s i end)
            close (loop [j (+ i k)]
                    (cond (>= j end) nil
                          (= \` (.charAt s j)) (let [m (ticks-at s j end)] (if (= m k) j (recur (+ j m))))
                          :else (recur (inc j))))]
        (if close (recur (+ close k) (conj out [i (+ close k)])) (recur (+ i k) out)))
      :else (recur (inc i) out))))

(defn- code-ranges
  "Where the code of a Markdown text is, by position: its fenced blocks — a line
  the engine reads as opening a fence (co.fwoar.markdown/fence-open; indented in a
  list or not), to the line that closes it (`fence-close?`) or the end — and,
  paragraph by paragraph outside them, its code spans. The fences are found
  first, as the engine finds them: a backtick in the prose never pairs with one.
  -> [[start end] ...], in order. (linkify-raw changes a text in place, so it
  needs positions, which the engine's tree does not keep; check-links reads the
  tree itself.)"
  [^String s]
  (let [n (count s)]
    (loop [at 0, fence nil, para nil, out []]
      (let [flush (fn [upto] (if para (into out (span-ranges s para upto)) out))]
        (if (>= at n)
          (if fence (conj out [(:start fence) n]) (flush n))
          (let [nl   (.indexOf s "\n" (int at))
                stop (if (neg? nl) n nl)
                next (if (neg? nl) n (inc nl))
                line (str/triml (subs s at stop))]
            (cond
              fence (if (md/fence-close? line fence)
                      (recur next nil nil (conj out [(:start fence) stop]))
                      (recur next fence nil out))
              (md/fence-open line) (recur next (assoc (md/fence-open line) :start at) nil (flush at))
              (md/blank? line) (recur next nil nil (flush at))
              :else (recur next nil (or para at) out))))))))

(defn- outside-code
  "Apply f to the parts of s that are not code (`code-ranges`); the code passes through."
  [f ^String s]
  (let [sb (StringBuilder.)]
    (loop [pos 0, ranges (code-ranges s)]
      (if-let [[start end] (first ranges)]
        (do (.append sb ^String (f (subs s pos start)))
            (.append sb (subs s start end))
            (recur (long end) (rest ranges)))
        (str (.append sb ^String (f (subs s pos))))))))

(defn linkify
  "-> [new-text changes], changes being [[old new] ...] in the order applied."
  [s]
  (let [changes (volatile! [])
        note!   (fn [old new] (vswap! changes conj [old new]) new)
        ;; fold a line spec trailing an existing [[raw:...]] link into its title
        migrate (fn [seg]
                  (str/replace seg existing-link
                               (fn [[whole rest spec]]
                                 (note! whole (str "[[raw:" rest "|" rest spec "]]")))))
        convert (fn [seg]
                  (str/replace seg raw-target
                               (fn [[whole path spec chapter]]
                                 (if chapter ; a bare chapter file of the De praedicamentis corpus
                                   (let [p (str "alb-de-predicamentis/" chapter)]
                                     (if (.isFile (nss/file "raw" p))
                                       (note! whole (str "[[raw:" p "|" chapter "]]"))
                                       whole))
                                   (let [p    (text/rstrip-chars path "./")
                                         tail (subs path (count p))]
                                     (cond
                                       (or (= p "") (not (.exists (nss/file "raw" p)))) whole
                                       spec  (note! whole (str "[[raw:" p "|" p spec "]]"))
                                       :else (note! whole (str "[[raw:" p "]]" (str/replace tail #"^/+" "")))))))))
        s (outside-code migrate s)
        ;; nor is a path inside a link changed
        s (outside-code #(outside a-link convert %) s)]
    [s @changes]))

(def linkify-spec
  "Structured CLI specification for `wiki linkify-raw`."
  {:doc "convert plain raw/ path citations in wiki pages to [[raw:...]] links"
   :positionals []
   :options [{:long "--write" :doc "apply conversions in place (dry-run by default)"}]})

(defn linkify-command
  "linkify-raw [--write]: dry-run by default, exiting non-zero if conversions are
  pending (so it doubles as a check). -> exit code."
  [args]
  (cli/handle!
   "linkify-raw" linkify-spec args
   (fn [{:keys [opts]}]
     (let [write? (boolean (opts "--write"))
           pending (reduce
                    (fn [pending name]
                      (let [f (nss/file "wiki" name)
                            [new changes] (linkify (text/read-text f))]
                        (when (seq changes)
                          (println (str "wiki/" name ": " (count changes) " conversion(s)"))
                          (doseq [[old link] changes] (println (str "  " old "  ->  " link)))
                          (when write? (spit f new)))
                        (+ pending (count changes))))
                    0
                    (filter #(str/ends-with? % ".md") (files/children "wiki")))]
       (println (if (pos? pending)
                  (str (if write? "wrote" "would write") " " pending " conversion(s)")
                  "nothing to convert"))
       (if (or write? (zero? pending)) 0 1)))))
