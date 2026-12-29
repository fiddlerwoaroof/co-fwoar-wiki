(ns wiki.init
  "wiki init — make a directory a knowledge base: the schema, the graph's
  vocabulary, the namespaces, the UI documents, and the tool's own documentation
  as wiki pages.

  What a new knowledge base is given is a *template*: a set of files, taken from
  a knowledge base that has them (the one this program was built in). It is

    bundled   on the classpath under template/, with template/manifest.json
              listing it: what `clojure -T:build` puts in the jar and the image
              (`wiki init --export DIR` writes one);
    or taken  from a knowledge base named with --from DIR, or $WIKI_TEMPLATE
              (bin/wiki names the checkout it runs from, so a program run from
              its sources has one too).

  resources/wiki/init.json says what goes in it. The meta documentation is every
  wiki page the index lists under Meta — among them a few invented example pages
  (a person, a work, a concept, a recipe), kept so that the views have something
  to show: a view's :example that names one of them comes with the view. Those
  pages cite facts, link to pages
  and cite sources that a new knowledge base does not have, so they are taken
  with what they need and without what they cannot have: the facts are not
  shipped (a new knowledge base starts with one fact, saying where its
  documentation came from, and the pages cite that — and with the invented fact and
  the invented entry of the log that a view's :example names, so that the views of a
  fact and of a log entry have something to show), a link to a page outside the
  template becomes its text, and a citation of a source, a raw file, a note or
  a federated page becomes the plain reference.

  `init!` never writes over a file that is there: run in a knowledge base, it
  adds only what is missing. Run again, it knows the one fact: a knowledge base that
  has it, or one of the same words, keeps its own, and the pages it is given cite that;
  one that has neither records it now, as any fact is recorded. `--export` into a
  template that has the fact keeps it too, so that exporting again changes only what
  the pages say."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.env :as env]
            [wiki.graph.pipeline :as pipeline]
            [wiki.journal :as journal]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.tickets :as tickets])
  (:import (java.io File)))

(def ^:private config (delay (json/read-str (slurp (io/resource "wiki/init.json")))))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

;; ------------------------------------------------------------ the meta pages

(defn meta-pages
  "The pages the index lists under the meta category -> [{:ref :summary}], read
  from index.md (which is written from the graph, and is there in a checkout)."
  [^File root]
  (let [f (io/file root "index.md")]
    (when (.isFile f)
      (->> (str/split-lines (slurp f :encoding "UTF-8"))
           (drop-while #(not= (str "## " (get @config "meta_category")) (str/trim %)))
           rest
           (take-while #(not (str/starts-with? % "## ")))
           (keep #(when-let [[_ ref summary] (re-matches #"^-\s+\[\[([^\]|#]+)(?:\|[^\]]*)?\]\]\s*[—–-]+\s*(.*?)\s*(?:\(\d{4}-\d{2}-\d{2}\))?\s*$" %)]
                    {:ref (str/trim ref) :summary summary}))
           vec))))

(defn- outside-code
  "Apply `f` to the parts of Markdown text that are not code — not inside a
  fenced block, not inside a code span — and leave the code as it is."
  [text f]
  (let [spans (fn [line]
                ;; a line as its code spans and what lies between them
                (loop [s line out []]
                  (if-let [[_ before ticks] (re-find #"^([^`]*)(`+)" s)]
                    (let [after (subs s (+ (count before) (count ticks)))
                          close (str/index-of after ticks)]
                      (if close
                        (recur (subs after (+ close (count ticks)))
                               (conj out (f before) (str ticks (subs after 0 close) ticks)))
                        (conj out (f before) (str ticks after))))
                    (conj out (f s)))))]
    (loop [lines (str/split text #"\n" -1) fence nil out []]
      (if-let [line (first lines)]
        (let [mark (second (re-find #"^ {0,3}(`{3,}|~{3,})" line))]
          (cond
            (and fence mark (str/starts-with? mark fence)) (recur (rest lines) nil (conj out line))
            fence (recur (rest lines) fence (conj out line))
            mark  (recur (rest lines) mark (conj out line))
            :else (recur (rest lines) nil (conj out (apply str (spans line))))))
        (str/join "\n" out)))))

(defn- portable-page
  "A meta page as a new knowledge base can hold it -> {:text}. A link to a page
  in `kept` stays; **a fact is not shipped** — the facts are what the operator of
  the knowledge base the template was made in said, and stays there — so a
  fact's citation in the text becomes the words `the author's instruction`, an
  entry of `## Sources` that cites only facts goes, and the page cites instead
  the one fact a new knowledge base starts with (`shipped`: its id), which says
  where this documentation came from; an annotation's markers go; a link to any other page becomes its label (or
  the page's name), and a citation of a source, a raw file, a note or a
  federated page the plain reference. (`examples`: the refs of the invented facts a
  view's example names, which do come with the template — a citation of one stays.)"
  [text kept prefixes shipped & [examples]]
  (let [examples (set examples)
        ;; the Sources section: its entries (a line starting "- ", with the lines under it)
        at      (str/last-index-of text "\n## Sources")
        [body sources] (if at [(subs text 0 at) (subs text at)] [text "\n## Sources\n"])
        entries (reduce (fn [acc line]
                          (if (or (str/starts-with? line "- ") (empty? acc))
                            (conj acc [line])
                            (update acc (dec (count acc)) conj line)))
                        [] (rest (str/split-lines (str/replace sources #"^\n## Sources[^\n]*\n?" "\n"))))
        only-facts? (fn [entry]
                      (let [t     (str/join "\n" entry)
                            links (map second (re-seq #"\[\[([^\]|]+)(?:\|[^\]]*)?\]\]" t))]
                        (and (seq links)
                             (every? #(str/starts-with? (str/trim %) "facts#") links)
                             (not-any? #(contains? examples (str/trim %)) links))))
        text    (str body "\n## Sources\n\n"
                     (str/join "\n" (mapcat identity (remove #(or (only-facts? %) (every? str/blank? %)) entries)))
                     (when (some #(not (or (only-facts? %) (every? str/blank? %))) entries) "\n")
                     "- [[facts#" shipped "]] (this documentation came with the tool)\n")
        link  (fn [[whole target label]]
                (let [target (str/trim target)
                      base   (first (str/split target #"#" 2))]
                  (cond
                    (re-matches #"[<>]ann:.*" target) ""
                    (= "facts" base) (if (or (= target (str "facts#" shipped)) (contains? examples target))
                                       whole
                                       "the author's instruction")
                    (contains? #{"index" "log"} base) whole
                    (some #(str/starts-with? target %) prefixes) (or (not-empty (some-> label str/trim)) target)
                    (contains? kept base) whole
                    :else (or (not-empty (some-> label str/trim)) target))))]
    {:text (outside-code text #(str/replace % #"\[\[([^\]|]+)(?:\|([^\]]*))?\]\]" link))}))

;; --------------------------------------------------------------- the one fact

(defn- fact-line
  "A line of the facts -> {:id :stamp :text :line}, or nil."
  [^String line]
  (let [sp (str/index-of line " ")
        at (when sp (str/index-of line ": " sp))]
    (when (and sp at)
      {:id (subs line 0 sp) :stamp (subs line (inc sp) at) :text (subs line (+ at 2)) :line line})))

(defn- facts-in
  "The facts of the knowledge base (or template) at `root`, oldest file first."
  [^File root]
  (for [^File f (sort (or (seq (.listFiles (io/file root "facts"))) []))
        :when (and (.isFile f) (re-matches #"\d{4}-\d{2}\.md" (.getName f)))
        line (str/split-lines (slurp f :encoding "UTF-8"))
        :let [fact (fact-line line)]
        :when fact]
    fact))

(defn- shipped-fact
  "The one fact a template gives, as a fact of its own: {:id :line :file}. That of
  `prior` (a directory holding facts) where it has one in these words, else one made now."
  [prior words]
  (let [body (or (some (fn [{:keys [stamp text]}] (when (= text words) (str stamp ": " text)))
                       (when prior (facts-in prior)))
                 (str (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssxxx")
                               (.truncatedTo (java.time.OffsetDateTime/now) java.time.temporal.ChronoUnit/SECONDS))
                      ": " words))]
    {:id (journal/fact-id body) :line (str (journal/fact-id body) " " body "\n")
     :file (nss/journal-file "facts" (subs body 0 7)) :date (subs body 0 10)}))

;; --------------------------------------------------------------- the template

(defn template-from
  "The template a knowledge base at `root` gives -> {relative-path text}, in a
  sorted map. `prior`, a template there is already (a directory), gives the one fact
  if it has it in the same words."
  [^File root & [prior]]
  (let [cfg      @config
        text     (fn [rel] (let [f (io/file root rel)] (when (.isFile f) (slurp f :encoding "UTF-8"))))
        ;; (the namespaces as made for `root`: wiki.namespace-set)
        prefixes (for [ns (nss/registry-json root) :let [p (get ns "prefix")] :when (seq p)] p)
        pages    (meta-pages root)
        kept     (set (map :ref pages))
        ;; the one fact a new knowledge base starts with: where its documentation came from
        fact     (shipped-fact prior (get cfg "shipped_fact"))
        ;; what the views the program comes with name as their examples
        examples (set (for [n (get (json/read-str (slurp (io/resource "wiki/ui/manifest.json"))) "components")
                            [_ object] (re-seq #":example[ \t]+\{[ \t]*:object[ \t]+\"([^\"]*)\""
                                               (or (some-> (io/resource (str "wiki/ui/components/" n ".edn")) slurp) ""))]
                        object))
        ;; an invented fact a view's example names (the views of a fact): it comes too, as
        ;; the line it is, in the file of its month — and nothing else the operator said
        example-facts (for [{:keys [id stamp line]} (facts-in root)
                            :when (and (examples (str "facts#" id)) (not= id (:id fact)))]
                        {:id id :line (str line "\n") :file (nss/journal-file "facts" (subs stamp 0 7))})
        made     (for [{:keys [ref]} pages :let [t (text (str "wiki/" ref ".md"))] :when t]
                   [ref (portable-page t kept prefixes (:id fact) (map #(str "facts#" (:id %)) example-facts))])
        ;; an invented entry of the log a view's example names (the views of a log entry),
        ;; if it mentions these pages alone: it comes as it was written, in the file of its
        ;; month — and nothing else of what was done here
        example-log (let [lines   (mapcat #(str/split-lines (slurp % :encoding "UTF-8"))
                                          (sort (filter #(re-matches #"\d{4}-\d{2}\.md" (.getName ^File %))
                                                        (or (seq (.listFiles (io/file root "log"))) []))))
                          entries (pipeline/log-entries lines)]
                      (for [[[date op title body] ref] (map vector entries (pipeline/log-entry-refs entries))
                            :let [said (str/trim (str/join "\n" body))]
                            :when (and (examples ref)
                                       (every? #(contains? kept %) (pipeline/links-in (str title "\n" said))))]
                        {:file (nss/journal-file "log" (subs date 0 7))
                         :text (str "## [" date "] " op " | " title (when (seq said) (str "\n\n" said)) "\n")}))
        ;; what the graph's LLM layer says of each page — what kind of thing it is
        ;; about, how it relates to the others — as its transactions leave it: a later
        ;; one's value for an attribute stands, the values of a list are gathered. A
        ;; relation to a page outside the template is left out.
        there?   (fn [v] (if (and (vector? v) (= ":node/ref" (first v))) (contains? kept (second v)) true))
        said     (reduce (fn [acc ^File f]
                           (reduce (fn [acc e]
                                     (if-not (and (map? e) (contains? kept (get e ":node/ref")))
                                       acc
                                       (update acc (get e ":node/ref")
                                               (fn [m]
                                                 (reduce (fn [m [k v]]
                                                           (cond
                                                             (= k ":node/ref") m
                                                             ;; a list of values (a lookup ref is a pair, not a list)
                                                             (and (vector? v) (not= ":node/ref" (first v)))
                                                             (assoc m k (vec (distinct (concat (get m k) (filter there? v)))))
                                                             (there? v) (assoc m k v)
                                                             :else m))
                                                         (or m {}) e)))))
                                   acc
                                   (try (json/read-str (slurp f :encoding "UTF-8")) (catch Exception _ []))))
                         {}
                         (sort (filter #(str/ends-with? (.getName ^File %) ".json")
                                       (or (seq (.listFiles (io/file root "graph" "llm"))) []))))
        ;; a ticket a view the program comes with names as its example, if it is about these pages alone
        ;; (graph/tickets/) — not the rest of the work, which is this knowledge base's —
        ;; without the facts it cites or is noted in: what the operator said is not the
        ;; template's to give
        ;; the questions put to the operator about these pages alone (graph/review/),
        ;; when a shipped view's example names them: they come too, as records
        reviews  (for [^File f (sort (or (seq (.listFiles (io/file root "graph" "review"))) []))
                       :when (str/ends-with? (.getName f) ".json")
                       :let [t (slurp f :encoding "UTF-8")
                             e (try (json/read-str t) (catch Exception _ nil))
                             about (map second (get e ":review/about"))]
                       :when (and e (examples (get e ":node/ref")) (seq about) (every? kept about) (empty? (get e ":review/answer")))]
                   [(str "graph/review/" (.getName f)) t (get e ":node/ref")])
        tickets  (for [^File f (sort (or (seq (.listFiles (io/file root "graph" "tickets"))) []))
                       :when (str/ends-with? (.getName f) ".json")
                       :let [e (try (json/read-str (slurp f :encoding "UTF-8")) (catch Exception _ nil))
                             about (map second (get e ":ticket/about"))]
                       :when (and e (examples (get e ":node/ref")) (seq about) (every? kept about))]
                   [(str "graph/tickets/" (.getName f))
                    (str (pyjson/indented (apply array-map ":node/ref" (get e ":node/ref")
                                                (mapcat (fn [k] (when-let [v (get e k)] [k v]))
                                                        (remove #{":ticket/cites" ":ticket/note"} tickets/graph-attrs)))
                                         {:indent 1})
                         "\n")
                    (get e ":node/ref")])
        ;; the invented frames a shipped view's example names (graph/llm/, frames and
        ;; tasks alone, pointing at nothing but themselves and these pages): their
        ;; transactions come too, after the documentation's, as one, citing the
        ;; template's fact — several where what one names says more of what another
        ;; does (an example world's plan: its steps point at the world)
        cands    (for [^File f (sort (filter #(str/ends-with? (.getName ^File %) ".json")
                                             (or (seq (.listFiles (io/file root "graph" "llm"))) [])))
                       :let [items (try (json/read-str (slurp f :encoding "UTF-8")) (catch Exception _ nil))
                             ents  (filter #(and (map? %) (get % ":node/ref")) items)
                             meta  (first (filter #(and (map? %) (= "datomic.tx" (get % ":db/id"))) items))
                             subjects (set (map #(get % ":node/ref") ents))
                             pointed (for [e ents [_ v] e
                                           r (cond (and (vector? v) (= ":node/ref" (first v))) [(second v)]
                                                   (and (sequential? v) (every? vector? v)) (keep #(when (= ":node/ref" (first %)) (second %)) v)
                                                   :else [])]
                                       r)]
                       :when (and (seq ents) (= (count items) (inc (count ents))) meta
                                  (some examples subjects)
                                  (every? #(or (str/starts-with? % "frame:") (str/starts-with? % "task:")) subjects))]
                   {:file f :ents ents :meta meta :subjects subjects :pointed pointed})
        ;; the stereotypes the program ships as data (resources/wiki/frame-verify-world.json),
        ;; which every knowledge base has (filed before the example frames, which are of it): the frame harness verifies a world with it, and an
        ;; example verification is of its type (frame-verification)
        stereotypes ((requiring-resolve 'wiki.frame/stereotype-tx) ((requiring-resolve 'wiki.frame-verify/shipped)) nil)
        all-subjects (into (set (mapcat :subjects cands)) (keep #(get % ":node/ref") stereotypes))
        chosen   (filter (fn [{:keys [pointed]}] (every? #(or (all-subjects %) (kept %)) pointed)) cands)
        frames   (when-let [{:keys [^File file meta]} (first chosen)]
                   [[(str "graph/llm/0003-" (str/replace (.getName file) #"^\d+-" ""))
                     (str "[\n"
                          (str/join (for [e (mapcat :ents chosen)]
                                      (str (json/write-str e :escape-unicode false :escape-slash false) ",\n")))
                          (json/write-str (cond-> (assoc meta ":tx/cites" [(:id fact)])
                                            (next chosen) (assoc ":tx/label" (str/join "; " (map #(get-in % [:meta ":tx/label"]) chosen))))
                                          :escape-slash false)
                          "\n]\n")]])]
    (when (empty? pages)
      (fail "no template here: " root " has no index.md listing pages under " (get cfg "meta_category")))
    (into (sorted-map)
          (concat
           (for [rel (get cfg "files") :let [t (text rel)] :when t] [rel t])
           ;; no ui/: the program comes with its documents and views, and a knowledge
           ;; base's ui/ holds only what it makes or changes of them (wiki.ui-store)
           (for [[rel t _] (concat reviews tickets)] [rel t])
           frames
           ;; the proposal prototypes the program ships (resources/wiki/frame-proposals.json):
           ;; what each item a frame's slot proposes must hold (wiki.frame, ticket:58bf9027)
           [["graph/llm/0004-proposal-prototypes.json"
             (str "[\n"
                  (str/join (for [e ((requiring-resolve 'wiki.frame/proposal-tx))]
                              (str (json/write-str e :escape-unicode false :escape-slash false) ",\n")))
                  (json/write-str {":db/id" "datomic.tx" ":tx/label" "the frame harness's proposal prototypes"
                                   ":tx/date" (:date fact) ":tx/cites" [(:id fact)] ":tx/basis" []}
                                  :escape-slash false)
                  "\n]\n")]
            ["graph/llm/0002-verify-world.json"
             (str "[\n"
                  (str/join (for [e stereotypes]
                              (str (json/write-str e :escape-unicode false :escape-slash false) ",\n")))
                  (json/write-str {":db/id" "datomic.tx" ":tx/label" "the frame harness's verification stereotype"
                                   ":tx/date" (:date fact) ":tx/cites" [(:id fact)] ":tx/basis" []}
                                  :escape-slash false)
                  "\n]\n")]
            ;; the ingest stereotypes the program ships (resources/wiki/frame-<id>.json, named
            ;; by init.json): without one no upload's run has a frame to fill
            ["graph/llm/0005-ingest-stereotypes.json"
             (str "[\n"
                  (str/join (for [id (get cfg "ingest_stereotypes")
                                  e  ((requiring-resolve 'wiki.frame/stereotype-tx)
                                      (json/read-str (slurp (io/resource (str "wiki/frame-" id ".json")))))]
                              (str (json/write-str e :escape-unicode false :escape-slash false) ",\n")))
                  (json/write-str {":db/id" "datomic.tx" ":tx/label" "the frame harness's ingest stereotypes"
                                   ":tx/date" (:date fact) ":tx/cites" [(:id fact)] ":tx/basis" []}
                                  :escape-slash false)
                  "\n]\n")]]
           (for [[ref {:keys [text]}] made] [(str "wiki/" ref ".md") text])
           ;; the example entries of the log, a file a month, an empty line between two
           (for [[file entries] (group-by :file example-log)] [file (str/join "\n" (map :text entries))])
           ;; the facts hold that one fact (first in its month's file), the invented ones
           ;; the views' examples name, and nothing else of the knowledge base the template
           ;; was made in: what its operator said is not the tool's to give away
           (for [[file facts] (group-by :file (cons fact example-facts))] [file (apply str (map :line facts))])
           [
            ;; each page's place in the index: what the graph is told of it, so that
            ;; index.md is written with them (wiki.catalog)
            ["graph/llm/0001-meta-documentation.json"
             (str "[\n"
                  (str/join (for [{:keys [ref summary]} pages :when (contains? (set (map first made)) ref)]
                              (str (json/write-str (into (array-map ":node/ref" ref)
                                                         (sort-by key (into {} (remove (fn [[_ v]] (and (vector? v) (empty? v))))
                                                                            (assoc (get said ref)
                                                                                   ":node/category" (get cfg "meta_category")
                                                                                   ":node/summary" summary))))
                                                   :escape-unicode false :escape-slash false)
                                   ",\n")))
                  (json/write-str {":db/id" "datomic.tx" ":tx/label" "the tool's own documentation"
                                   ":tx/date" (:date fact) ":tx/cites" [(:id fact)] ":tx/basis" []}
                                  :escape-slash false)
                  "\n]\n")]]))))

(defn- bundled
  "The template on the classpath (template/manifest.json lists it), or nil."
  []
  (when-let [m (io/resource "template/manifest.json")]
    (into (sorted-map)
          (for [rel (json/read-str (slurp m :encoding "UTF-8"))]
            [rel (slurp (io/resource (str "template/" rel)) :encoding "UTF-8")]))))

(defn template
  "The template to make a knowledge base from: the knowledge base `from` names
  (or $WIKI_TEMPLATE), else the one bundled with the program. (`prior`: as
  `template-from` has it.)"
  [from & [prior]]
  (if-let [dir (or from (when-not (io/resource "template/manifest.json") (env/get "WIKI_TEMPLATE")))]
    (template-from (.getCanonicalFile (io/file dir)) prior)
    (or (bundled)
        (fail "no template to make a knowledge base from: this program has none bundled — name a knowledge base with --from DIR"))))

(defn export!
  "Write a template into `dir`, with the manifest that lists it: what a build
  bundles. Any file listed in an earlier manifest there that is no longer in
  the template is removed. The one fact is kept where the template there has it."
  [from dir]
  (let [files    (template from dir)
        manifest (io/file dir "manifest.json")
        old      (when (.isFile manifest)
                   (try (json/read-str (slurp manifest :encoding "UTF-8"))
                        (catch Exception _ nil)))]
    (doseq [rel old :when (not (contains? files rel))]
      (let [f (io/file dir rel)]
        (when (.isFile f) (.delete f))))
    (doseq [[rel text] files]
      (let [f (io/file dir rel)]
        (io/make-parents f)
        (spit f text :encoding "UTF-8")))
    (spit manifest (json/write-str (vec (keys files)) :escape-slash false))
    (count files)))

;; ----------------------------------------------------- what runs the program
;;
;; A knowledge base made by the program is given what it takes to run the program in
;; it: a deps.edn naming the program as it is being run (the commit of its repository,
;; where the clojure CLI fetched it from there; else the directory it is run from) and
;; a bin/wiki that is `clojure -M:run` there. Neither is written over one that is there.

(def ^:private repository "https://github.com/fiddlerwoaroof/co-fwoar-wiki")

(defn- coordinate
  "How the program being run is named as a dependency, or nil where that cannot be
  told (it is run from a jar)."
  []
  (when-let [url (io/resource "wiki/main.clj")]
    (when (= "file" (.getProtocol url))
      (let [path (.getPath (io/file (.toURI url)))]
        (if-let [[_ sha] (re-find #"/\.gitlibs/libs/co\.fwoar/wiki/([0-9a-f]{40})/" path)]
          (str "{:git/url " (pr-str repository) "\n                       :git/sha " (pr-str sha) "}")
          (when-let [[_ root] (re-matches #"(.*)/src/wiki/main\.clj" path)]
            (str "{:local/root " (pr-str root) "}")))))))

(defn- runner-files
  "deps.edn and bin/wiki for a new knowledge base -> {path text}; none where the
  program cannot say how it is named."
  []
  (if-let [coord (coordinate)]
    {"deps.edn"
     (str ";; This knowledge base, and the program it is kept with (co.fwoar/wiki).\n"
          ";;\n"
          ";;   bin/wiki <command>      run the program here: bin/wiki alone lists the commands\n"
          ";;   bin/wiki serve          the viewer, at http://127.0.0.1:8788/\n"
          ";;   bin/wiki cap mint       a capability token, to sign in with\n"
          ";;\n"
          ";; What this knowledge base's plugins (plugins/*.clj) need is added to :deps.\n"
          "{:paths []\n"
          " :deps {co.fwoar/wiki " coord "}\n"
          " :aliases {:run {:main-opts [\"-m\" \"wiki.main\"]}}}\n")
     "bin/wiki"
     (str "#!/usr/bin/env bash\n"
          "# Run the wiki program on this knowledge base: bin/wiki <command> [args].\n"
          "# It is `clojure -M:run` here, where deps.edn names the program; a relative file\n"
          "# argument is relative to the knowledge base.\n"
          "set -euo pipefail\n"
          "cd \"$(dirname \"${BASH_SOURCE[0]}\")/..\"\n"
          "exec clojure -M:run \"$@\"\n")}
    {}))

;; ----------------------------------------------------------------- init

(defn initialized?
  "Is the directory a knowledge base? It has the graph's vocabulary, which every command
  reads first (the namespaces are made from the program and its graph: wiki.namespace-set)."
  [^File root]
  (or (.isFile (io/file root "graph" "schema.json")) (.isFile (io/file root "namespaces.json"))))

(defn- own-fact
  "The template's files made to cite the knowledge base's own copy of the one fact, for
  one that is a knowledge base already: its facts are its own, and not written over.
  The template's fact where it is there; else one of the same words; else, if a file
  to be written cites it, the fact recorded now. The template's journals — its facts and
  the example entries of its log — are left out: a knowledge base's are its own. -> files."
  [^File root files]
  (let [journal? (fn [rel] (re-matches #"(?:facts|log)/\d{4}-\d{2}\.md" rel))
        words  (get @config "shipped_fact")
        ;; the one fact among the template's (which may hold invented examples too): the
        ;; one in the words every template gives it, else the first
        given  (for [[rel t] files :when (re-matches #"facts/\d{4}-\d{2}\.md" rel)
                     line (str/split-lines t)
                     :let [fact (fact-line line)] :when fact]
                 fact)
        {:keys [id text]} (or (first (filter #(= words (:text %)) given)) (first given))
        facts  (facts-in root)
        new?   (fn [[rel _]] (not (.exists (io/file root rel))))
        cites? (some (fn [[_ t :as f]] (and (new? f) (or (str/includes? t (str "facts#" id)) (str/includes? t (str "\"" id "\"")))))
                     files)
        mine   (cond
                 (nil? id)                          id
                 (some #(= id (:id %)) facts)       id
                 (some #(= text (:text %)) facts)   (:id (first (filter #(= text (:text %)) facts)))
                 cites?                             (binding [nss/*root* root] (journal/append-fact! text))
                 :else                              id)
        ;; its journals are its own: no month of the template's facts or log is written
        ;; into a knowledge base that is one already (the examples stay with new ones)
        files  (into (sorted-map) (remove (fn [[rel _]] (journal? rel))) files)]
    (if (= id mine)
      files
      (into (sorted-map)
            (for [[rel t] files]
              [rel (-> t (str/replace (str "facts#" id) (str "facts#" mine)) (str/replace (str "\"" id "\"") (str "\"" mine "\"")))])))))

(defn init!
  "Make `root` a knowledge base from a template: each file that is not there is
  written, the folders made, the first log entry appended. -> {:wrote [path ...]
  :kept [path ...]} (nothing that was there is touched). Run in a knowledge base, the
  pages it is given cite its own copy of the one fact (`own-fact`). The graph and the
  index are built by the caller (`wiki build-index`), once the files are in place."
  [^File root files]
  (let [cfg   @config
        fresh (not (initialized? root))
        files (if fresh files (own-fact root files))
        extra (merge {".gitattributes" (get cfg "gitattributes")
                      ".gitignore"     (get cfg "gitignore")
                      "index.md"       ""}
                     ;; what runs the program here — for a directory that is being made a
                     ;; knowledge base, not one that already is (it has its own way)
                     (when fresh (runner-files)))
        result (reduce (fn [acc [rel text]]
                         (let [f (io/file root rel)]
                           (if (.exists f)
                             (update acc :kept conj rel)
                             (do (io/make-parents f)
                                 (spit f text :encoding "UTF-8")
                                 (update acc :wrote conj rel)))))
                       {:wrote [] :kept []}
                       (merge extra files))]
    (doseq [dir (get cfg "directories")] (.mkdirs (io/file root dir)))
    (let [launcher (io/file root "bin" "wiki")]
      (when (and (some #{"bin/wiki"} (:wrote result)) (.isFile launcher))
        (.setExecutable launcher true false)))
    ;; a knowledge base is a git repository: made one, where it is not inside one
    ;; already and git is at hand (nothing is committed: that is the operator's)
    (when fresh
      (let [git (fn [& args]
                  (try (let [p (-> (ProcessBuilder. ^java.util.List (into ["git" "-C" (str root)] args))
                                   (.redirectErrorStream true) .start)]
                         (slurp (.getInputStream p))
                         (.waitFor p))
                       (catch Exception _ -1)))]
        (when-not (zero? (git "rev-parse" "--is-inside-work-tree"))
          (git "init" "-q"))))
    (when fresh
      (binding [nss/*root* root]
        (journal/append-log! "init" (get cfg "log_title") (get cfg "log_text"))))
    result))

(def cli-spec
  "Structured CLI specification for `wiki init`."
  {:doc "make the directory a knowledge base: the schema, the graph's vocabulary, the namespaces, the UIs and the tool's documentation as wiki pages (nothing that is there is written over); --export writes the template a build bundles"
   :usage "[--from DIR] | --export DIR [--from DIR]"
   :positionals []
   :options [{:long "--from" :arg "DIR" :doc "template source directory"}
             {:long "--export" :arg "DIR" :doc "write a template without initializing"}]})

(defn run
  "wiki init [--from DIR] | --export DIR [--from DIR] -> exit code."
  [args]
  (cli/handle!
   "init" cli-spec args
   (fn [{:keys [opts]}]
     (let [from (opts "--from")]
       (if-let [dir (opts "--export")]
         (do (println (str "wrote a template of " (export! from (io/file dir)) " file(s) to " dir))
             0)
         (let [root nss/*root*
               {:keys [wrote kept]} (init! root (template from))]
           (println (str "initialized " root ": " (count wrote) " file(s) written"
                         (when (seq kept) (str ", " (count kept) " already there and left as they were"))))
           0))))))
