(ns wiki.edit
  "The viewer's write operations: annotations (create, edit, trash), page editing
  (read the source, save it back), and filing a Query answer as a wiki page.
  Operator-driven — these run only when the operator acts in the viewer; the agent
  itself never edits raw/.

  Annotations anchor in one of two ways. On a wiki page the selection is wrapped
  in [[<ann:id]] … [[>ann:id]] markers in the page source. On a stand-off page
  (wp:, source:, raw:) the target file is never touched: the anchor (page, quote,
  occurrence) goes in the annotation file's frontmatter. When a stand-off page is
  opened for editing its anchors are materialized as markers, so the operator can
  see the spans and they move with the text; on save the markers are stripped and
  each anchor's quote and occurrence are recomputed from where they ended up.

  Ports of the write paths of scripts/serve.py, scripts/standoff_markers.py and
  annotation_files.write_annotation."
  (:require [clojure.string :as str]
            [wiki.annotations :as ann]
            [wiki.files :as files]
            [wiki.journal :as journal]
            [wiki.namespaces :as nss]
            [wiki.text :as text]
            [wiki.writes :as writes])
  (:import (java.io File)
           (java.nio.file Files LinkOption StandardCopyOption)
           (java.util.concurrent TimeUnit)
           (java.util.regex Pattern)
           (org.yaml.snakeyaml DumperOptions DumperOptions$FlowStyle DumperOptions$ScalarStyle Yaml)
           (org.yaml.snakeyaml.nodes MappingNode Node NodeTuple ScalarNode SequenceNode Tag)))

(defn- invalid [& msg] (throw (ex-info (apply str msg) {:status 400})))
(defn- conflict [& msg] (throw (ex-info (apply str msg) {:status 409})))
(defn- py-repr [s] (str "'" s "'"))

(def ^:private word #"[A-Za-z0-9]+")
(def ^:private linkish #"\[\[[^\]]*\]\]|`[^`]*`")
(def ^:private ann-start #"\[\[<ann:([^\]]+)\]\]")
(def ^:private ann-end #"\[\[>ann:([^\]]+)\]\]")
(def ^:private marker #"\[\[([<>])ann:([^\]]+)\]\]")

(defn- words->pattern
  "The word sequence, allowing any non-word characters between words."
  ^Pattern [words]
  (re-pattern (str/join "[^A-Za-z0-9]+" (map #(Pattern/quote %) words))))

(defn- matches
  "[[start end text] ...] for every match of a pattern."
  [^Pattern p ^String s]
  (let [m (.matcher p s)]
    (loop [out []]
      (if (.find m) (recur (conj out [(.start m) (.end m) (.group m)])) out))))

(defn- mtime
  "A file's modification time in seconds, with sub-second precision."
  [^File f]
  (/ (.to (Files/getLastModifiedTime (.toPath f) (make-array LinkOption 0)) TimeUnit/NANOSECONDS) 1e9))

;; ----------------------------------------------------------- annotation files

(defn- yaml-node
  "A YAML node for plain data, with every scalar left to the emitter to style.
  (The library's own string representer forces block style on multi-line strings;
  PyYAML, which wrote the existing files, single-quotes them.)"
  ^Node [x]
  (let [scalar (fn [^Tag tag s] (ScalarNode. tag (str s) nil nil DumperOptions$ScalarStyle/PLAIN))]
    (cond
      (map? x)        (MappingNode. Tag/MAP
                                    ^java.util.List (mapv (fn [[k v]] (NodeTuple. (yaml-node k) (yaml-node v))) x)
                                    DumperOptions$FlowStyle/BLOCK)
      (sequential? x) (SequenceNode. Tag/SEQ ^java.util.List (mapv yaml-node x) DumperOptions$FlowStyle/BLOCK)
      ;; PyYAML never writes a multi-line string plain; this emitter would, in a
      ;; block. Asking for single quotes gives PyYAML's choice (it still falls
      ;; back to double quotes where single quotes cannot express the text).
      (string? x)     (if (re-find #"[\n\u0085\u2028\u2029]" x)
                        (ScalarNode. Tag/STR x nil nil DumperOptions$ScalarStyle/SINGLE_QUOTED)
                        (scalar Tag/STR x))
      (integer? x)    (scalar Tag/INT x)
      (boolean? x)    (scalar Tag/BOOL x)
      (nil? x)        (scalar Tag/NULL "null")
      (float? x)      (scalar Tag/FLOAT x)
      :else           (scalar Tag/STR x))))

(defn- yaml-dump
  "yaml.safe_dump(x, allow_unicode=True, sort_keys=False)."
  [x]
  (let [opts (doto (DumperOptions.)
               (.setDefaultFlowStyle DumperOptions$FlowStyle/BLOCK)
               (.setAllowUnicode true)
               (.setWidth 80)
               (.setIndent 2))
        out  (java.io.StringWriter.)]
    (.serialize (Yaml. opts) (yaml-node x) out)
    (str out)))

(defn annotation-text
  "An annotation file's contents: frontmatter (omitted when there are no anchors
  and the kind is the default) + the note body."
  [anchors body kind]
  (let [body (str (str/replace body #"(?U)\s+\z" "") "\n")
        meta (cond-> (array-map)
               (seq anchors) (assoc "anchors" (mapv #(into (array-map) %) anchors))
               (not= kind ann/default-kind) (assoc "kind" kind))]
    (if (seq meta)
      (str "---\n" (yaml-dump meta) "---\n" body)
      body)))

(defn write-annotation! [^File f anchors body kind]
  (writes/step! f)
  (spit f (annotation-text anchors body kind)))

(defn- annotation-file ^File [id] (nss/file "annotations" (str id ".md")))

(defn- check-id [id]
  (when-not (re-matches #"[A-Za-z0-9_-]+" id) (invalid "bad annotation id"))
  (when-not (.isFile (annotation-file id))
    (throw (ex-info (str "annotations/" id ".md") {:status 400}))))

(defn- new-annotation-id [page-ref words]
  (let [slug (text/strip-chars (text/cp-take (str/join "-" (map str/lower-case (take 5 words))) 48) "-")
        base (str (nss/slugify-ref page-ref) "--" (if (= slug "") "note" slug))]
    (.mkdirs (nss/file "annotations"))
    (first (remove #(.exists (annotation-file %))
                   (cons base (map #(str base "-" %) (iterate inc 2)))))))

(defn create-annotation!
  "Annotate (or highlight) a selection on a page. -> {\"id\" \"page\" \"kind\"}."
  [page-ref selection note occurrence kind]
  (when-not (#{"annotation" "highlight"} kind)
    (invalid "bad annotation kind: " (py-repr kind)))
  (let [words (vec (re-seq word selection))
        [ns rest] (nss/split-ref page-ref)]
    ;; a highlight is a note-less mark by default; an annotation needs a note
    (when (or (empty? words) (and (= kind "annotation") (= "" (text/strip note))))
      (invalid (if (= kind "annotation") "need both selected text and a note" "need selected text")))
    (when (or (contains? nss/specials page-ref)
              (not (:annotatable ns))
              (not (re-matches #"[A-Za-z0-9_./ -]+" rest))
              (str/includes? rest ".."))
      (invalid "annotations are not supported on this page"))
    (when (and (= "raw" (:name ns)) (re-find #"\.(pdf|html|htm)$" (str/lower-case rest)))
      (invalid "annotations need a text layer; PDF/HTML raw files render in an iframe"))
    (let [rel    (nss/rel-path ns rest)
          target (nss/file rel)
          id
          (if (:standoff ns)
            ;; anchor via frontmatter: the target file is never mutated. Render
            ;; parity (and the meaning of `occurrence`) for a non-contiguous match
            ;; lives client-side, where the quote is anchored in the DOM.
            (do (when-not (.isFile target) (invalid page-ref))
                (when (zero? (ann/quote-findable selection (text/read-text target)
                                                 (nss/contiguous-quote-match? ns rest)))
                  (invalid "selection not found in " rel))
                (let [id (new-annotation-id page-ref words)]
                  (write-annotation! (annotation-file id)
                                     [(array-map "page" page-ref "quote" selection "occurrence" (max 1 occurrence))]
                                     note kind)
                  id))
            ;; anchor by inserting markers into the wiki page source. The rendered
            ;; selection differs from the source wherever inline markup intervenes,
            ;; so match the word sequence; reject matches whose boundaries cut
            ;; through a [[...]] or `...` token.
            (do (when-not (.isFile target) (invalid "wiki/" rest ".md"))
                (let [raw       (text/read-text target)
                      forbidden (matches linkish raw)
                      [s e hit] (first (remove (fn [[s e]]
                                                 (some (fn [[a b]] (or (< a s b) (< a e b))) forbidden))
                                               (matches (words->pattern words) raw)))]
                  (when-not hit
                    (invalid "selection not found in the page source "
                             "(it may cut through a link — try extending the selection)"))
                  (let [id (new-annotation-id rest words)]
                    (writes/step! target)
                    (spit target (str (subs raw 0 s) "[[<ann:" id "]]" hit "[[>ann:" id "]]" (subs raw e)))
                    (write-annotation! (annotation-file id) [] note kind)
                    id))))]
      {"id" id "page" page-ref "kind" kind})))

(defn edit-annotation!
  "Rewrite an annotation's note body; markers and anchors are untouched."
  [id note]
  (check-id id)
  (let [{:keys [anchors kind]} (ann/read-annotation (annotation-file id))]
    (when (and (= "" (text/strip note)) (not= kind "highlight"))
      (invalid "empty note — use ✕ to move it to trash/ instead"))
    (write-annotation! (annotation-file id) anchors note kind)
    {"id" id}))

(defn trash-annotation!
  "Move an annotation to trash/ and remove its markers from any wiki page."
  [id]
  (check-id id)
  (let [start (str "[[<ann:" id "]]") end (str "[[>ann:" id "]]")]
    (doseq [name (files/children "wiki")
            :when (str/ends-with? name ".md")
            :let [f (nss/file "wiki" name) raw (text/read-text f)]
            :when (str/includes? raw start)]
      (writes/step! f)
      (spit f (-> raw (str/replace start "") (str/replace end ""))))
    (.mkdirs (nss/file "trash"))
    (let [target (first (remove #(.exists ^File %)
                                (cons (nss/file "trash" (str id ".md"))
                                      (map #(nss/file "trash" (str id "-" % ".md")) (iterate inc 2)))))]
      (writes/step! (annotation-file id) target)
      (Files/move (.toPath (annotation-file id)) (.toPath ^File target) (make-array StandardCopyOption 0))
      {"id" id "trashed" (str "trash/" (.getName ^File target))})))

;; ---------------------------------------------------------- stand-off markers

(defn- nth-span
  "[start end] of the occurrence-th (1-based) word-sequence match of a quote, or nil."
  [s quote occurrence]
  (when-let [words (seq (re-seq word quote))]
    (when-let [[a b] (nth (matches (words->pattern words) s) (dec occurrence) nil)]
      [a b])))

(defn occurrence-at
  "1-based occurrence of the word-sequence match beginning at `start` (also used by
  wiki.bulk-highlight)."
  [s quote start]
  (if-let [words (seq (re-seq word quote))]
    (inc (count (filter #(< (first %) start) (matches (words->pattern words) s))))
    1))

(defn materialize
  "Wrap each anchor's span in markers. anchors: [{\"id\" \"quote\" \"occurrence\"}].
  -> [text-with-markers located-ids missing-ids]; an anchor whose quote can't be
  located at its occurrence is left unmarked and reported as missing."
  [s anchors]
  (let [{:keys [inserts located missing]}
        (reduce (fn [acc a]
                  (if-let [[st en] (nth-span s (get a "quote" "") (get a "occurrence" 1))]
                    (-> acc
                        (update-in [:inserts st :start] (fnil conj []) (str "[[<ann:" (get a "id") "]]"))
                        (update-in [:inserts en :end] (fnil conj []) (str "[[>ann:" (get a "id") "]]"))
                        (update :located conj (get a "id")))
                    (update acc :missing conj (get a "id"))))
                {:inserts (sorted-map) :located [] :missing []}
                anchors)
        sb (StringBuilder.)
        prev (reduce (fn [prev [p {:keys [start end]}]]
                       (.append sb (subs s prev p))
                       (run! #(.append sb ^String %) end)   ; close existing spans before...
                       (run! #(.append sb ^String %) start) ; ...opening new ones at the same point
                       p)
                     0 inserts)]
    (.append sb (subs s prev))
    [(str sb) located missing]))

(defn project
  "Strip markers and recompute anchors -> [clean-text {id {\"quote\" \"occurrence\"}}
  errors]. `errors` is non-empty for malformed pairing (duplicate, crossed or
  unclosed markers); the caller blocks the save so a clobbered marker can't
  corrupt an anchor."
  [s]
  (let [sb (StringBuilder.)
        {:keys [pos open spans errors order]}
        (reduce (fn [{:keys [pos open] :as acc} [st en whole]]
                  (.append sb (subs s pos st))
                  (let [[_ kind id] (re-matches marker whole)
                        at (.length sb)
                        acc (assoc acc :pos en)]
                    (cond
                      (= kind "<")
                      (cond-> (assoc-in acc [:open id] at)
                        (contains? open id) (update :errors conj (str "annotation marker " (py-repr id) ": duplicate start"))
                        (not (contains? open id)) (update :order conj id))
                      (not (contains? open id))
                      (update acc :errors conj (str "annotation marker " (py-repr id) ": end before start"))
                      :else
                      (-> acc (assoc-in [:spans id] [(get open id) at]) (update :open dissoc id)))))
                {:pos 0 :open {} :spans (array-map) :errors [] :order []}
                (matches marker s))
        _ (.append sb (subs s pos))
        clean (str sb)
        errors (into errors (for [id order :when (contains? open id)]
                              (str "annotation marker " (py-repr id) ": unclosed")))]
    [clean
     (into (array-map)
           (for [[id [a b]] spans
                 :let [q (subs clean a b)]]
             [id {"quote" q "occurrence" (occurrence-at clean q a)}]))
     errors]))

;; --------------------------------------------------------------- page editing

(defn- editable-target
  "Resolve a ref to [namespace repo-relative-path], enforcing the edit policy:
  wiki, source and raw pages only (wp: is a refetched cache, ann: has its own
  endpoint, and the specials are left out deliberately)."
  [ref]
  (let [ref (text/strip ref)
        _   (when (or (= ref "") (contains? nss/specials (first (str/split ref #"#" 2))))
              (invalid "this page is not editable"))
        [ns rest] (nss/split-ref ref)
        _   (when-not (#{"wiki" "source" "raw"} (:name ns))
              (invalid (:name ns) ": pages are not editable in the viewer"))
        _   (when (some #{".."} (str/split rest #"/")) (invalid "path escapes the wiki"))
        rel (nss/rel-path ns rest)
        base (str (.getCanonicalPath (nss/file (:directory ns))) File/separator)]
    (when-not (and rel (str/starts-with? (.getCanonicalPath (nss/file rel)) base))
      (invalid "path escapes the namespace directory"))
    [ns rel]))

(defn- page-anchors
  "All stand-off anchors pointing at a page: [{\"id\" \"quote\" \"occurrence\"}]."
  [page-ref]
  (vec (for [name (files/children "annotations")
             :when (str/ends-with? name ".md")
             a (:anchors (ann/read-annotation (nss/file "annotations" name)))
             :when (= page-ref (get a "page"))]
         {"id" (files/stem name)
          "quote" (str (or (get a "quote") ""))
          "occurrence" (let [o (get a "occurrence")] (if (and (integer? o) (not (zero? o))) o 1))})))

(defn read-page-src
  "Raw source + mtime of an editable page (the mtime guards against clobbering).
  For a stand-off page, each annotation anchored to it is materialized as markers;
  \"materialized\" lists the ids actually located and wrapped."
  [ref]
  (let [[ns rel] (editable-target ref)
        f (nss/file rel)]
    (when-not (.isFile f) (invalid ref))
    ;; (its time before its text: written between the two, the text is newer than the time
    ;; says, and a save made from it is a conflict — never a write over what was not read)
    (let [at          (mtime f)
          [s located] (if (:standoff ns)
                        (materialize (text/read-text f) (page-anchors ref))
                        [(text/read-text f) []])]
      (array-map "ref" ref "namespace" (:name ns) "text" s "mtime" at "materialized" located))))

(defn- wiki-marker-check
  "Inline-annotation invariants on a wiki page edit -> [errors warnings]. Errors
  block the save: malformed or unbalanced marker pairs, or a marker naming an
  annotation with no file. Warnings are allowed: an edit that removes an existing
  annotation's markers, orphaning its note."
  [old-text ^String new-text]
  (let [ids    (fn [p s] (map second (re-seq p s)))
        starts (frequencies (ids ann-start new-text))
        ends   (frequencies (ids ann-end new-text))
        errors (vec (mapcat
                     (fn [id]
                       (let [cs (get starts id 0) ce (get ends id 0)]
                         (cond-> []
                           (or (not= 1 cs) (not= 1 ce))
                           (conj (str "annotation marker " (py-repr id) " is unbalanced (starts=" cs ", ends=" ce ")"))
                           (and (= 1 cs) (= 1 ce)
                                (> (.indexOf new-text (str "[[<ann:" id "]]")) (.indexOf new-text (str "[[>ann:" id "]]"))))
                           (conj (str "annotation marker " (py-repr id) ": end precedes start"))
                           (not (.exists (annotation-file id)))
                           (conj (str "annotation marker " (py-repr id) " has no annotations/" id ".md file")))))
                     (sort (distinct (concat (keys starts) (keys ends))))))
        kept   (set (filter (set (keys ends)) (keys starts)))
        old    (filter (set (ids ann-end old-text)) (distinct (ids ann-start old-text)))]
    [errors
     (vec (for [id (sort (remove kept old))]
            (str "removed annotation " (py-repr id) ": annotations/" id ".md is now "
                 "unanchored — trash it with the ✕ on its note instead")))]))

(defn- same-anchor?
  "Unchanged if the quote's word sequence and the occurrence match — so a no-op
  save doesn't churn the stored quote."
  [anchor info]
  (and (= (re-seq word (str (or (get anchor "quote") ""))) (re-seq word (get info "quote")))
       (= (let [o (get anchor "occurrence")] (if (and (integer? o) (not (zero? o))) o 1))
          (get info "occurrence"))))

(defn- project-standoff!
  "Strip materialized markers from an edited stand-off page and rewrite the
  affected anchors -> [clean-text warnings]. Malformed pairing blocks the save. A
  marker the operator deleted drops its anchor on this page, with a warning; an
  anchor that couldn't be located at open is left alone but flagged if its quote
  is now unfindable."
  [page-ref s materialized]
  (let [[clean projected errors] (project s)
        _ (when (seq errors) (invalid (str/join "; " errors)))
        rewrite! (fn [id f]
                   (let [{:keys [anchors body kind]} (ann/read-annotation (annotation-file id))]
                     (when-let [anchors' (f (mapv #(into (array-map) %) anchors))]
                       (write-annotation! (annotation-file id) anchors' body kind)
                       anchors')))
        w1 (vec (keep (fn [[id info]]
                        (if-not (.isFile (annotation-file id))
                          (str "marker " (py-repr id) ": no annotation file; markers left in text")
                          (do (rewrite! id
                                        (fn [anchors]
                                          (let [hits (filter #(= page-ref (get % "page")) anchors)]
                                            (cond
                                              (empty? hits)
                                              (conj anchors (array-map "page" page-ref "quote" (get info "quote")
                                                                       "occurrence" (get info "occurrence")))
                                              (every? #(same-anchor? % info) hits) nil ; unchanged
                                              :else (mapv #(if (= page-ref (get % "page"))
                                                             (assoc % "quote" (get info "quote") "occurrence" (get info "occurrence"))
                                                             %)
                                                          anchors)))))
                              nil)))
                      projected))
        w2 (vec (for [id (sort (remove (set (keys projected)) (distinct materialized)))
                      :when (.isFile (annotation-file id))
                      :let [remaining (rewrite! id (fn [anchors] (vec (remove #(= page-ref (get % "page")) anchors))))]]
                  (if (seq remaining)
                    (str "removed annotation " (py-repr id) "'s anchor on this page")
                    (str "annotation " (py-repr id) " is now unanchored — trash it with the ✕ on its note"))))
        located (into (set materialized) (keys projected))
        w3 (vec (for [a (page-anchors page-ref)
                      :when (and (not (located (get a "id")))
                                 (zero? (ann/quote-findable (get a "quote") clean true)))]
                  (str "stand-off annotation " (py-repr (get a "id")) ": its quote was not found — "
                       "it will show as “quote not found”")))]
    [clean (-> w1 (into w2) (into w3))]))

(defn save-page!
  "Write an edited page, after enforcing annotation invariants."
  [ref s base-mtime materialized]
  (let [[ns rel] (editable-target ref)
        f (nss/file rel)]
    (when-not (.isFile f) (invalid ref))
    (when (and (number? base-mtime) (> (Math/abs (- (double (mtime f)) (double base-mtime))) 1e-6))
      (conflict "the file changed on disk since you opened it — reload the page and reapply your edits"))
    (let [[s warnings]
          (if (:standoff ns)
            ;; project materialized markers back to anchors, strip them from the file
            (project-standoff! ref s (or materialized []))
            (let [[errors warnings] (wiki-marker-check (text/read-text f) s)]
              (when (seq errors) (invalid (str/join "; " errors)))
              [s warnings]))]
      (writes/step! f)
      (spit f (-> s (str/replace "\r\n" "\n") (str/replace "\r" "\n")))
      (array-map "ok" true "ref" ref "mtime" (mtime f) "warnings" warnings))))

;; -------------------------------------------------------------- file an answer

(defn- git
  "Run git at the root -> [exit-code combined-output]. `extra` is variables to
  add to the environment git inherits from this process (nil for none)."
  [extra & args]
  (try
    (let [pb (doto (ProcessBuilder. ^java.util.List (vec (cons "git" args)))
               (.directory nss/*root*)
               (.redirectErrorStream true))
          _  (when extra (.putAll (.environment pb) ^java.util.Map extra))
          p  (.start pb)
          out (slurp (.getInputStream p))]
      [(.waitFor p) (text/strip out)])
    (catch java.io.IOException e [1 (ex-message e)])))

(defn git-repo? []
  (zero? (first (git nil "rev-parse" "--is-inside-work-tree"))))

(defn- merge-onto
  "A merge commit of `commit` into `base` (the HEAD found after `commit` was made on
  an older one): first parent `base`, its tree git's three-way merge of the two. A
  conflict throws, naming what conflicts."
  [base commit message]
  (let [[rc out] (git nil "merge-tree" "--write-tree" "--name-only" "--no-messages" base commit)
        [tree & conflicted] (str/split-lines out)]
    (when-not (zero? rc)
      (throw (ex-info (str "HEAD moved and merging into it conflicts in " (str/join ", " (remove str/blank? conflicted))
                           " (the commit " (subs commit 0 (min 8 (count commit))) " is kept, unreferenced)")
                      {::git true})))
    (let [[rc out] (git nil "commit-tree" tree "-p" base "-p" commit
                        "-m" (str "Merge: " (first (str/split-lines message)) "\n\nHEAD moved while it was committed; merged, not rebased (facts#051fbeed)."))]
      (when-not (zero? rc) (throw (ex-info (str "commit-tree failed: " out) {::git true})))
      out)))

(defn git-commit!
  "Append one commit to the current branch changing exactly `rels` to their
  on-disk contents, using only plumbing, so the real index and working tree are
  never touched: the new tree is built in a throwaway index seeded from HEAD,
  committed onto HEAD, and the branch ref moved with a compare-and-swap. (`git add`
  + `git commit -- paths` would disturb whatever is staged, and is refused
  mid-merge.) -> [committed? detail]; detail is \"nothing to commit\" when the paths
  already match HEAD.

  When HEAD moved meanwhile, the commit is merged into it, never given up on
  (facts#051fbeed) nor rebased: a merge commit whose first parent is the HEAD found,
  its tree git's three-way merge of the two (`merge-tree --write-tree`), so the
  branch's first-parent line only grows. Only a conflicting merge gives up, naming the
  paths; the commit made is then still in the repository, unreferenced."
  [rels message]
  (let [[rc head] (git nil "rev-parse" "HEAD")]
    (if-not (zero? rc)
      [false "no HEAD commit to build on"]
      (let [idx (File/createTempFile "wiki-commit-index-" "")
            _   (.delete idx) ; git wants to create it fresh; only the name was needed
            env {"GIT_INDEX_FILE" (.getPath idx)}
            step (fn [label & args]
                   (let [[rc out] (apply git env args)]
                     (when-not (zero? rc) (throw (ex-info (str label " failed: " out) {::git true})))
                     out))]
        (try
          (step "read-tree" "read-tree" head)
          (apply step "add" "add" "--" rels)
          (let [tree (step "write-tree" "write-tree")]
            (if (= tree (second (git nil "rev-parse" (str head "^{tree}"))))
              [false "nothing to commit"]
              (let [commit (second (let [[rc out] (git nil "commit-tree" tree "-p" head "-m" message)]
                                     (when-not (zero? rc) (throw (ex-info (str "commit-tree failed: " out) {::git true})))
                                     [rc out]))
                    done   (fn [c] ;; resync the real index for just these paths, so the tree reads clean
                             (apply git nil "reset" "-q" "--" rels)
                             [true c])]
                (loop [base head, tries 5]
                  (let [target   (if (= base head) commit (merge-onto base commit message))
                        [rc out] (git nil "update-ref" "HEAD" target base)] ; fails if HEAD moved
                    (cond
                      (zero? rc) (done target)
                      (zero? tries) [false (str "update-ref failed: " out)]
                      :else ;; HEAD moved: merge into where it is now (facts#051fbeed)
                      (let [[rc moved] (git nil "rev-parse" "HEAD")]
                        (if (or (not (zero? rc)) (= moved base))
                          [false (str "update-ref failed: " out)]
                          (recur moved (dec tries))))))))))
          (catch clojure.lang.ExceptionInfo e
            (if (::git (ex-data e)) [false (ex-message e)] (throw e)))
          (finally (.delete idx)))))))

(defn commit-once!
  "`git-commit!`, for a commit that may have been made already (the server stopped
  before it could say so: wiki.writes/later!) -> [committed? the commit, or why not]:
  paths that match HEAD are committed, in the last commit that changed them, and the
  index is brought to them, which the stop may have come before."
  [rels message]
  (let [[ok detail :as out] (git-commit! rels message)]
    (if (and (not ok) (= detail "nothing to commit"))
      (do (apply git nil "reset" "-q" "--" rels)
          [true (second (apply git nil "log" "-1" "--format=%H" "--" rels))])
      out)))

;; a refined page committed with the fact it cites (this month's facts: where the fact
;; was appended); best-effort, the answer saying whether it was
(writes/later-kind! "refine-commit"
                    (fn [{:strs [rel message]} body]
                      (let [[ok detail] (commit-once! [rel (nss/resolve-rel "facts")] message)]
                        (cond-> (assoc body "committed" (boolean ok))
                          (not ok) (assoc "warnings" [(str "saved, but the refine commit failed: " detail)])))))

(defn file-answer!
  "Persist a Query answer as a wiki page, with a provenance fact citation. A fresh
  answer refuses to overwrite an existing page. With `overwrite?` (a refined page
  saved back over itself) the page's current state is committed first, as a
  checkpoint, then it is overwritten and the refined version committed — the
  per-file trail a history view reads."
  [ref title question answer model overwrite?]
  (let [[ns rel] (editable-target ref)
        _ (when (not= "wiki" (:name ns)) (invalid "answers can only be filed to a wiki/ page"))
        f (nss/file rel)
        refine? (and (.exists f) overwrite?)
        by (fn [prefix] (if (seq model) (str prefix model (when (= prefix " (model: ") ")")) ""))]
    (when (and (.exists f) (not overwrite?))
      (conflict ref " already exists — choose a new name, or edit that page directly"))
    (when (= "" (text/strip (or answer "")))
      (invalid "nothing to file — the answer is empty"))
    (when (and refine? (git-repo?))
      ;; checkpoint the current page so the pre-refine version is recoverable; a real
      ;; failure means uncommitted edits could be lost by overwriting, so abort
      (let [[ok detail] (git-commit! [rel] (str "wiki: checkpoint " ref " before refine"))]
        (when-not (or ok (= detail "nothing to commit"))
          (conflict "could not commit the current " ref " before overwriting: " detail))))
    (let [question (str/join " " (re-seq #"(?U)\S+" (or question "")))
          id (journal/append-fact!
              (if refine?
                (str "Wiki page [[" ref "]] refined and overwritten from the viewer" (by " (model: "))
                (str "Wiki Query filed from the viewer Ask box" (by " (model: ") ": " question)))
          prov (if refine?
                 (str "refined from the prior version of this page" (by " by "))
                 (str "filed from a wiki Query" (by " answered by ")))
          heading (text/strip (if (seq title) title (str/replace ref "-" " ")))
          bullet (str "- [[facts#" id "]] — " prov
                      (when (and (seq question) (not refine?)) (str "; question: “" question "”")))
          answer (text/strip answer)
          ;; (a model asked for a page often writes its title too: that one is the page's)
          titled (if (re-find #"^#\s+\S" answer) answer (str "# " heading "\n\n" answer))]
      ;; the answer often already ends with its own Sources section: append the
      ;; provenance bullet under it rather than adding a second one
      (writes/step! f)
      (spit f (if (re-find #"(?mU)^#{2,}\s+Sources\s*$" answer)
                (str titled "\n" bullet "\n")
                (str titled "\n\n## Sources\n\n" bullet "\n")))
      (writes/written!) ; (before anything slow: the page is as this left it)
      (let [out (array-map "ok" true "ref" ref "fact" id "mtime" (mtime f) "committed" false "warnings" [])]
        (if (and refine? (git-repo?))
          (writes/later! out "refine-commit" {"rel" rel "message" (str "wiki: refine " ref (by " (model: "))})
          out)))))
