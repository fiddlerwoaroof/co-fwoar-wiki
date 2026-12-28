(ns wiki.source-coverage
  "How much of the sources the wiki cites, and where: `wiki coverage`.

  A *document* is a source as a reader would count it: a file of sources/ or a text
  file of raw/, together with what it was extracted from — the raw file the graph says
  so of (:source/extracted-from), and a file beside it in sources/ by the same name
  under another extension (a saved page and its Markdown, a PDF and its
  `.extract.txt`). One of its files carries its text (an extraction before what it was
  made from), and that text is divided into *units*: pages, where it has `--- page N
  ---` markers; else sections, where it is Markdown with headings; else blocks of
  `block-lines` lines.

  A *citation* is a link to one of a document's files in a wiki page — `[[source:…]]`,
  `[[raw:…]]`, or a plain `raw/…` path — with the place the text after it names:
  `(page 3)`, `pages 3–5, 9`, `lines 10–40` (which are *units*: a line is in a page, a
  section or a block), a heading named by its words or a paragraph by how it begins (`§
  \"Value Rigidity\"`, `¶ beginning \"I decided to\"`: the unit the one such heading or
  paragraph of the text is in, where there is one), a place by the source's own division (`§2.1`, `¶4`, `cap. 16 l.
  1`: a *place*, which no unit can be told from), or nothing (the *whole*). A link to a
  directory cites every document under it as a *folder*.

  Which pages there are, which files, and what was extracted from what are asked of
  the graph; where in a source a page cites is in no attribute, so it is read from the
  pages' text. Report only."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.cli :as cli]
            [wiki.graph.store :as store]
            [wiki.namespaces :as nss]
            [wiki.text :as text])
  (:import [java.io File]))

(def block-lines "The lines of a unit where a text has neither pages nor headings." 50)

;; --------------------------------------------------------------- places

(def ^:private a-range #"(\d+)(?:\s*[–—-]\s*(\d+))?")
(def ^:private range-list
  "\\d+(?:\\s*[–—-]\\s*\\d+)?(?:\\s*(?:,|and|&|,\\s*and)\\s*\\d+(?:\\s*[–—-]\\s*\\d+)?)*")
(def ^:private pages-at (re-pattern (str "(?i)(?<![\\p{L}\\p{N}])(?:pages?|pp?\\.)\\s*(" range-list ")")))
(def ^:private lines-at (re-pattern (str "(?i)(?<![\\p{L}\\p{N}])lines?\\s*(" range-list ")")))
(def ^:private place-at
  "A place by a source's own division: a section or paragraph sign, a folio between
  slashes, an abbreviated division with its number, a Bekker number."
  (re-pattern (str "§|¶|\\(/\\s*\\d+\\s*/\\)"
                   "|(?i)(?<![\\p{L}\\p{N}])(?:cap|lib|lect|ch|chapter|art|sec|section|book|bk|no|qq?|aa?|d|l|n)\\.?\\s*\\d+"
                   "|(?<![\\p{L}\\p{N}])[IVXLC]+\\.\\d+"
                   "|(?<![\\p{L}\\p{N}])\\d+[ab]\\d+")))

(def ^:private quoted "\\s*[\"“]([^\"“”]{2,})[\"”]")
(def ^:private heading-at
  "A heading named by its words: § \"Value Rigidity\", section \"…\"."
  (re-pattern (str "(?i)(?:§|(?<![\\p{L}\\p{N}])(?:section|heading))" quoted)))
(def ^:private paragraph-at
  "A paragraph named by how it begins: ¶ beginning \"I decided to\", paragraph \"…\"."
  (re-pattern (str "(?i)(?:¶|(?<![\\p{L}\\p{N}])(?:paragraphs?|para\\.?))(?:\\s+(?:beginning|starting|that\\s+begins|opening)(?:\\s+with)?)?" quoted)))
(def ^:private and-quoted
  "Another of the same after one: … \"A\" and \"B\"; … \"A\", \"B\"."
  (re-pattern (str "\\s*(?:,\\s*and|,|;|and|&)" quoted)))

(defn- long-of [s] (Long/parseLong s))

(defn- named
  "The places of `kind` the text names by quoted words with `re`, and those listed after
  each (\"A\" and \"B\")."
  [kind re ^String tail]
  (let [m (re-matcher re tail)]
    (loop [out []]
      (if-not (.find m)
        out
        (let [more (let [m2 (re-matcher and-quoted tail)]
                     (loop [at (.end m) acc []]
                       (.region m2 at (count tail))
                       (if (.lookingAt m2) (recur (.end m2) (conj acc (.group m2 1))) acc)))]
          (recur (into out (for [t (cons (.group m 1) more)] {:kind kind :text t}))))))))

(defn ranges
  "The ranges a list of numbers names — \"3\", \"3–5, 9\", \"3 and 5\" -> [[3 3]] …; an end
  written short (\"123–5\") is completed from the start."
  [s]
  (vec (for [[_ a b] (re-seq a-range (str s))
             :let [from (long-of a)
                   to   (if-not b
                          from
                          (let [to (long-of b)]
                            (if (and (< to from) (< (count b) (count a)))
                              (long-of (str (subs a 0 (- (count a) (count b))) b))
                              to)))]
             :when (<= from to)]
         [from to])))

(defn places
  "The places the text after a citation names -> [{:kind :page|:line :from n :to n} …
  {:kind :heading|:paragraph :text \"…\"} … {:kind :place}]: pages and lines as ranges; a
  heading named by its words (§ \"Heading\") and a paragraph by how it begins (¶ beginning
  \"…\"), which `locate` finds in the text; any other place once. \"12 pages\" (a count) is
  none."
  [tail]
  (let [tail  (str tail)
        of    (fn [kind re] (for [[_ l] (re-seq re tail), [a b] (ranges l)] {:kind kind :from a :to b}))
        found (vec (concat (of :page pages-at) (of :line lines-at)
                           (named :heading heading-at tail) (named :paragraph paragraph-at tail)))]
    (cond
      (seq found) found
      (re-find place-at tail) [{:kind :place}]
      :else [])))

(def ^:private a-citation
  "A link to a source or a raw file, or a plain raw/ path as the pipeline reads one."
  (re-pattern (str "(?U)\\[\\[\\s*(source|raw):([^\\]|#]+)(?:#[^\\]|]*)?(?:\\|[^\\]]*)?\\]\\]"
                   "|(?<![\\p{L}\\p{N}_:/\\[])raw/([^\\s)\\]`,;|]+)")))

(def tail-length "How far after a citation its place is looked for." 120)

(defn- tail-of
  "The text after a citation in which its place stands: to the end of the line, the
  next citation or the next sentence, `tail-length` characters at most."
  [^String s from next-start]
  (let [end (min (count s) (+ from tail-length) (or next-start Long/MAX_VALUE))
        t   (subs s from end)
        t   (first (str/split t #"\n" 2))
        t   (or t "")
        cut (re-find #"^(.*?[\.\)])\s+\p{Lu}" t)]
    (if cut (second cut) t)))

(defn citations
  "The citations of a Markdown text, in order -> [{:path \"sources/…\"|\"raw/…\" :places
  […]}], a path as written (a directory's may end in a slash)."
  [markdown]
  (let [s  (str markdown)
        m  (re-matcher a-citation s)
        ms (loop [out []]
             (if (.find m)
               (recur (conj out {:start (.start m) :end (.end m)
                                 :ns (.group m 1) :name (.group m 2) :plain (.group m 3)}))
               out))]
    (vec (map (fn [{:keys [end ns name plain]} nxt]
                {:path   (if plain
                           (str "raw/" (text/rstrip-chars plain "."))
                           (str (if (= ns "source") "sources/" "raw/")
                                (-> name str/trim (str/replace #"^/+|/+$" ""))))
                 :places (places (tail-of s end (:start nxt)))})
              ms (concat (rest ms) [nil])))))

;; ---------------------------------------------------------------- units

(def ^:private page-marker #"^--- page (\d+) ---\s*$")
(def ^:private md-heading #"^#{1,6}\s+\S.*$")

(defn units
  "How a text is divided -> {:kind :page|:section|:block :units [{:n id :from line :to
  line}]}, lines counted from 1 and inclusive; `markdown?` says headings may divide it."
  [^String s markdown?]
  (let [lines  (vec (str/split s #"\n" -1))
        n      (count lines)
        starts (fn [re] (vec (keep-indexed (fn [i l] (when-let [m (re-find re l)] [(inc i) m])) lines)))
        cut    (fn [marks id]
                 (vec (map (fn [[from m] nxt] {:n (id m) :from from :to (if nxt (dec (first nxt)) n)})
                           marks (concat (rest marks) [nil]))))
        pages  (starts page-marker)
        heads  (when markdown?
                 ;; a heading inside a fenced block is not one
                 (let [fenced (volatile! false)]
                   (vec (keep-indexed
                         (fn [i l]
                           (cond
                             (re-find #"^\s*(```|~~~)" l) (do (vswap! fenced not) nil)
                             @fenced nil
                             (re-find md-heading l) [(inc i) l]))
                         lines))))]
    (cond
      (seq pages) {:kind :page :units (cut pages #(long-of (second %)))}
      (>= (count heads) 2)
      {:kind :section
       :units (let [us (cut heads identity)
                    us (if (> (ffirst heads) 1) (into [{:n nil :from 1 :to (dec (ffirst heads))}] us) us)]
                (vec (map-indexed (fn [i u] (assoc u :n (inc i))) us)))}
      :else {:kind :block
             :units (vec (for [i (range (max 1 (long (Math/ceil (/ n (double block-lines))))))]
                           {:n (inc i) :from (inc (* i block-lines)) :to (min n (* (inc i) block-lines))}))})))

(defn cited-units
  "The ids of the units the places name: a page by its number, lines by the units they
  fall in. A page of a text without pages names none."
  [{:keys [kind units]} places]
  (let [ids (set (map :n units))]
    (set (mapcat (fn [{k :kind :keys [from to]}]
                   (case k
                     :page (when (= kind :page) (filter ids (range from (inc to))))
                     :line (for [u units :when (and (<= (:from u) to) (>= (:to u) from))] (:n u))
                     nil))
                 places))))

;; ------------------------------------------------- places named by words

(defn- plain
  "A line or a quotation as its words alone: no Markdown marks, links as their text,
  quotation marks and dashes written one way, spaces single, letters lower-case, and no
  punctuation at its ends."
  [s]
  (-> (str s)
      (str/replace #"!?\[([^\]]*)\]\([^)]*\)" "$1")
      (str/replace #"^\s*#{1,6}\s+" "")
      (str/replace #"[*_`\[\]\\]" "")
      (str/replace #"[‘’]" "'")
      (str/replace #"[“”]" "\"")
      (str/replace #"[–—]" "-")
      (str/replace #"[\s\u00a0]+" " ")
      str/lower-case
      (str/replace #"^[\s\p{Punct}]+|[\s\p{Punct}]+$" "")))

(defn locate
  "The places with those named by words found in the text `s`: a heading -> the line
  that says exactly that (a Markdown heading where `markdown?`, else a line that is
  nothing else), or failing that the one heading that begins so; a paragraph -> the
  first line of the one paragraph (lines between blank lines) that begins so. Found, it
  is that line ({:kind :line}); not found, or found twice, it is a place no unit can be
  told from ({:kind :place})."
  [^String s markdown? places]
  (if-not (some #(#{:heading :paragraph} (:kind %)) places)
    (vec places)
    (let [lines (vec (str/split (str s) #"\n" -1))
          heads (delay (vec (keep-indexed
                             (fn [i l] (when (and (not (str/blank? l)) (or (not markdown?) (re-find md-heading l)))
                                         [(inc i) (plain l)]))
                             lines)))
          paras (delay (vec (for [run (partition-by #(str/blank? (second %)) (map-indexed vector lines))
                                  :when (not (str/blank? (second (first run))))]
                              [(inc (ffirst run)) (plain (str/join " " (map second run)))])))
          one   (fn [found] (when (= 1 (count found)) (ffirst found)))
          at    (fn [{:keys [kind text]}]
                  (let [t (plain text)]
                    (when (seq t)
                      (case kind
                        :heading   (or (one (filter #(= t (second %)) @heads))
                                       (when markdown? (one (filter #(str/starts-with? (second %) t) @heads))))
                        :paragraph (one (filter #(str/starts-with? (second %) t) @paras))))))]
      (vec (for [p places]
             (if (#{:heading :paragraph} (:kind p))
               (if-let [n (at p)] {:kind :line :from n :to n} {:kind :place})
               p))))))

;; ------------------------------------------------------------ documents

(def ^:private asset #"(?i)\.(png|jpe?g|gif|svg|css|ico|webp|js|otf|ttf|woff2?)$")
(def ^:private lfs-head "version https://git-lfs.github.com/spec/")

(defn- head-bytes ^bytes [^File f n]
  (with-open [in (java.io.FileInputStream. f)]
    (let [b (byte-array n) k (.read in b)]
      (java.util.Arrays/copyOf b (max 0 k)))))

(defn lfs-pointer?
  "Whether a file is a git-lfs pointer standing for what `git lfs pull` would bring."
  [^File f]
  (and (< (.length f) 1024)
       (str/starts-with? (String. (head-bytes f 64) "ISO-8859-1") lfs-head)))

(defn- text-file?
  "Whether a file reads as text: no NUL in its first bytes, and not a PDF."
  [^File f]
  (let [b (head-bytes f 4096)]
    (and (not (some zero? b))
         (not (str/starts-with? (String. b "ISO-8859-1") "%PDF")))))

(defn- stem
  "A path without what says how its text was made: `.extract.txt`, else its extension."
  [^String path]
  (or (second (re-find #"^(.*)\.extract\.txt$" path))
      (second (re-find #"^((?:.*/)?[^/.][^/]*)\.[^./]+$" path))
      path))

(def ^:private carrier-order
  "Which of a document's files carries its text: an extraction before what it was made from."
  [#"\.extract\.txt$" #"\.md$" #"\.txt$" #"\.org$" #"\.html?$"])

(defn- carrier [paths text?]
  (let [rank (fn [p] (or (first (keep-indexed (fn [i re] (when (re-find re p) i)) carrier-order)) 99))]
    (first (sort-by (juxt #(if (str/starts-with? % "sources/") 0 1) rank identity) (filter text? paths)))))

(defn group
  "The documents of a set of file paths: files of sources/ by the same stem are one, and
  so is a raw file with its extractions (`extracted`: source path -> raw path). -> a
  vector of sorted path vectors."
  [paths extracted]
  (let [paths  (set paths)
        key-of (fn [p] (if (str/starts-with? p "sources/") (stem p) p))
        ;; union: a source's stem with the raw file it was extracted from
        parent (reduce (fn [m [src raw]]
                         (if (and (paths src) (paths raw)) (assoc m (key-of raw) (key-of src)) m))
                       {} extracted)
        root   (fn root [k] (if-let [p (parent k)] (if (= p k) k (root p)) k))]
    (->> paths (group-by (comp root key-of)) vals (map (comp vec sort)) (sort-by first) vec)))

(defn- dir-of
  "The shelf a document stands on — its raw file's, where it has one: the first two
  path components, or the top directory."
  [^String path]
  (let [parts (str/split path #"/")]
    (if (> (count parts) 2) (str (first parts) "/" (second parts)) (first parts))))

(defn- words [^String s] (count (re-seq #"\S+" s)))

(defn- total [ds]
  (let [paged (filter #(= "page" (:kind %)) ds)
        st    (frequencies (map :status ds))]
    (array-map
     :documents   (count ds)
     :words       (reduce + (map :words ds))
     :units       (reduce + (map :units ds))
     :cited-units (reduce + (map :cited-units ds))
     :paged       (count paged)
     :pages       (reduce + (map :units paged))
     :cited-pages (reduce + (map :cited-units paged))
     :by-unit     (st "unit" 0)
     :by-place    (st "place" 0)
     :whole       (st "whole" 0)
     :folder-only (st "folder" 0)
     :uncited     (st "uncited" 0)
     :cited-by-2  (count (filter #(>= (count (:cited %)) 2) ds))
     :unread      (count (filter #(= "unread" (:kind %)) ds))
     :lfs         (count (filter :lfs ds)))))

(defn totals-of
  "The totals of some documents, and of each shelf of them -> {:totals :dirs}."
  [documents]
  {:totals (total documents)
   :dirs   (into (sorted-map) (for [[dir ds] (group-by :dir documents)] [dir (total ds)]))})

(defn measure
  "The coverage of `files` (path -> {:text s|nil :lfs? bool}; nil text: not readable as
  text) by `pages` (page ref -> its Markdown), `extracted` being source path -> raw path
  and `dirs` the directories a citation may name. -> {:documents [...] :totals {...} :dirs {shelf totals}}."
  [files pages extracted dirs]
  (let [docs    (group (keys files) extracted)
        of-path (into {} (for [d docs, p d] [p d]))
        cites   (for [[page md] pages, c (citations md)] (assoc c :page page))
        direct  (group-by #(of-path (:path %)) (filter #(of-path (:path %)) cites))
        folders (for [c cites
                      :let [dir (str/replace (:path c) #"/+$" "")]
                      :when (and (not (of-path (:path c))) (contains? dirs dir))]
                  [(str dir "/") (:page c)])
        documents
        (vec
         (for [d docs
               :let [car    (carrier d #(some? (:text (files %))))
                     s      (some-> car files :text)
                     u      (when s (units s (boolean (re-find #"\.md$" car))))
                     by     (group-by :page (direct d))
                     cited  (into (sorted-map)
                                  (for [[page cs] by
                                        :let [on  (cited-units u (locate s (boolean (re-find #"\.md$" (str car)))
                                                                         (mapcat :places (filter #(= car (:path %)) cs))))
                                              any (seq (mapcat :places cs))]]
                                    [page {:units (vec (sort on))
                                           :how   (cond (seq on) "unit" any "place" :else "whole")}]))
                     folder (vec (sort (set (for [[dir page] folders
                                                  :when (and (some #(str/starts-with? % dir) d)
                                                             (not (contains? cited page)))]
                                              page))))
                     all    (set (mapcat :units (vals cited)))
                     hows   (set (map :how (vals cited)))]]
           {:path     (or car (first d))
            :files    d
            :dir      (dir-of (or (first (filter #(str/starts-with? % "raw/") d)) car (first d)))
            :kind     (if u (name (:kind u)) "unread")
            :units    (count (:units u))
            :words    (if s (words s) 0)
            :lfs      (boolean (some #(:lfs? (files %)) d))
            :cited    cited
            :folder   folder
            :cited-units (count all)
            :status   (cond (hows "unit") "unit" (hows "place") "place" (hows "whole") "whole"
                            (seq folder) "folder" :else "uncited")}))]
    (assoc (totals-of documents) :documents documents)))

;; -------------------------------------------------------------- command

(defn- files-under
  "The files under a directory of the knowledge base, as paths from its root, hidden
  ones, editors' backups and assets aside."
  [top]
  (let [root (.toPath (nss/file))]
    (for [^File f (file-seq (nss/file top))
          :when (.isFile f)
          :let [p (java.text.Normalizer/normalize (str (.relativize root (.toPath f))) java.text.Normalizer$Form/NFC)]
          :when (not (or (re-find #"(^|/)\." p) (str/ends-with? p "~") (re-find asset p)
                         (str/ends-with? p "/ABOUT.md")))]
      p)))

(defn- dirs-under [top]
  (let [root (.toPath (nss/file))]
    (set (for [^File f (file-seq (nss/file top)) :when (.isDirectory f)]
           (java.text.Normalizer/normalize (str (.relativize root (.toPath f))) java.text.Normalizer$Form/NFC)))))

(defn report
  "The measure of this knowledge base, the graph `db` saying which pages there are and
  what was extracted from what."
  [db]
  (let [pages (into {} (for [[r p] (d/q '[:find ?r ?p
                                          :where [?e :node/ns "wiki"] [?e :node/exists true]
                                          [?e :node/ref ?r] [?e :node/path ?p]]
                                        db)
                             :let [f (nss/file p)] :when (.isFile f)]
                         [r (text/read-text f)]))
        extracted (into {} (for [[s r] (d/q '[:find ?sp ?rp
                                              :where [?s :source/extracted-from ?r]
                                              [?s :node/path ?sp] [?r :node/path ?rp]]
                                            db)]
                             [s r]))
        files (into {} (for [p (concat (files-under "sources") (files-under "raw"))
                             :let [f (nss/file p)
                                   lfs (lfs-pointer? f)]]
                         [p {:lfs? lfs
                             :text (when (and (not lfs) (text-file? f)) (text/read-text f))}]))]
    (measure files pages extracted (into (dirs-under "sources") (dirs-under "raw")))))

(def cli-spec
  "Structured CLI specification for `wiki coverage`."
  {:doc "how much of the sources the wiki cites, and where: each document's units (pages, sections, line blocks) and the wiki pages that cite them"
   :positionals []
   :options [{:long "--json" :doc "the whole measure as JSON: every document with its units and the pages citing it"}
             {:long "--under" :arg "PATH" :doc "only the documents under this path (sources/programming-favorites, raw/CLIM-spec)"}
             {:long "--status" :arg "S" :doc "only documents cited so: unit, place, whole, folder or uncited (several with commas)"}
             {:long "--list" :doc "list the documents, least cited first"}]})

(defn- pct [a b] (if (pos? b) (format "%.1f%%" (/ (* 100.0 a) b)) "—"))

(defn- json-doc [doc]
  (array-map "path" (:path doc) "files" (:files doc) "dir" (:dir doc) "kind" (:kind doc)
             "units" (:units doc) "cited_units" (:cited-units doc) "words" (:words doc)
             "status" (:status doc) "lfs_pointer" (:lfs doc)
             "cited_by" (into (sorted-map) (for [[p c] (:cited doc)] [p {"how" (:how c) "units" (:units c)}]))
             "folder_cited_by" (:folder doc)))

(defn- json-total [t] (into (array-map) (for [[k v] t] [(str/replace (name k) "-" "_") v])))

(defn- total-lines [t]
  [(str (:documents t) " documents, " (:words t) " words")
   (str "  cited by unit " (:by-unit t) ", by a place of the source's own " (:by-place t)
        ", whole " (:whole t) ", by a folder only " (:folder-only t) ", not cited " (:uncited t))
   (str "  cited by two or more pages: " (:cited-by-2 t) " of " (:documents t))
   (str "  pages of extractions cited by page: " (:cited-pages t) " of " (:pages t)
        " (" (pct (:cited-pages t) (:pages t)) "), in " (:paged t) " paged documents")
   (str "  units cited: " (:cited-units t) " of " (:units t) " (" (pct (:cited-units t) (:units t)) ")")
   (str "  not readable as text: " (:unread t) "; git-lfs pointers: " (:lfs t))])

(defn run
  "The coverage command — see `cli-spec`. -> exit code."
  [args]
  (cli/handle!
   "coverage" cli-spec args
   (fn [{:keys [opts]}]
     (if-let [db (store/load-db)]
       (let [{:keys [documents]} (report db)
             under  (some-> (opts "--under") (str/replace #"/+$" ""))
             status (some-> (opts "--status") (str/split #",") set)
             docs   (cond->> documents
                      under  (filter #(some (fn [p] (str/starts-with? p (str under "/"))) (:files %)))
                      status (filter #(status (:status %))))
             {:keys [totals dirs]} (totals-of docs)]
         (if (opts "--json")
           (println (json/write-str (array-map "totals" (json-total totals)
                                               "dirs" (into (sorted-map) (for [[k t] dirs] [k (json-total t)]))
                                               "documents" (mapv json-doc docs))
                                    :escape-slash false :escape-unicode false))
           (do (run! println (total-lines totals))
               (println)
               (println "documents\tby unit\tplace\twhole\tfolder\tuncited\t≥2 pages\tunits\tcited\tshelf")
               (doseq [[dir t] dirs]
                 (println (str/join "\t" [(:documents t) (:by-unit t) (:by-place t) (:whole t) (:folder-only t)
                                          (:uncited t) (:cited-by-2 t) (:units t) (:cited-units t) dir])))
               (when (opts "--list")
                 (println)
                 (doseq [doc (sort-by (juxt #(count (:cited %)) :cited-units :path) docs)]
                   (println (str/join "\t" [(:status doc) (str (:cited-units doc) "/" (:units doc) " " (:kind doc))
                                            (str (count (:cited doc)) " page(s)") (:path doc)]))))))
         0)
       (do (binding [*out* *err*] (println "wiki coverage: no graph snapshot — run bin/wiki build-index"))
           1)))))

;; ------------------------------------------------------------- for a drawing

(defonce ^:private kept (atom nil)) ; [the graph's last transaction, the documents as said]

(defn- said-of [doc]
  {"ref"    (nss/ref-for-path (:path doc))
   "title"  (:path doc)
   "shelf"  (:dir doc)
   "status" (:status doc)
   "kind"   (:kind doc)
   "units"  (:units doc)
   "cited"  (:cited-units doc)
   "pages"  (count (:cited doc))})

(defn said
  "The measure as a drawing is given it (wiki.ui's :source-coverage capability; GET
  /api/coverage): every document a reader may read (`may-read?`, of its ref) ->
  [{\"ref\" \"title\" (its path) \"shelf\" \"status\" (unit, place, whole, folder, uncited)
  \"kind\" (what its units are: page, section, block, unread) \"units\" \"cited\" (units)
  \"pages\" (the wiki pages citing it)} ...], the least cited first, as `--list` has
  them. The measure is a pass over every source and every page: it is worked out once
  per state of the graph `db` (its last transaction) and kept."
  [db {:keys [may-read?] :or {may-read? (constantly true)}}]
  (let [k    (:max-tx db)
        docs (or (when-let [[had docs] @kept] (when (and k (= k had)) docs))
                 (let [docs (->> (:documents (report db))
                                 (sort-by (juxt #(count (:cited %)) :cited-units :path))
                                 (mapv said-of))]
                   (reset! kept [k docs])
                   docs))]
    (filterv #(may-read? (get % "ref")) docs)))
