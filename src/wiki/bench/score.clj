(ns wiki.bench.score
  "Scoring a replayed task (wiki.bench), part by part, against what the operator accepted.

  **A bug** is scored by its fix's own tests: the contestant's tree, the test files as
  the fix commit has them laid over it, and each test the fix added or changed run by
  name — pass, fail, or could not be loaded. `bench validate` runs the same on the tree
  before the fix and on the fix itself; a test that fails before and passes after is one
  that tells (`telling`), and a run has solved its task when every telling test passes.

  **An ingest** has no such key: two good ingests share no sentence. Its score is in
  parts that can each be defended, and they are reported apart:

  - `citations` — do the pages hold up on their own terms: a Sources section, links
    that resolve in the contestant's tree, quotations found in the extraction cited
    (`quote-check`, a checker that can be replaced), citations of an extraction that
    name a page or a line the extraction has. It is a quality of what is there: a page
    left out lowers `links` and `coverage`, not this;
  - `coverage` — the share of the documents' pages (or lines) some claim cites;
  - `places` — agreement with the accepted pages on which pages and lines of the
    documents the claims cite;
  - `graph` — agreement with the accepted graph transaction: the judgments (type,
    author, relations, category, aliases, years) as triples, new pages matched to the
    accepted ones by their names;
  - `links` — which existing pages were changed, against those the accepted ingest
    changed, and how many of the accepted new pages have a counterpart;
  - `lint` — what the tree's own linter, as the commit before the work has it, reports
    of the result that it did not report of the base;
  - `review` — how many review items were filed, beside how many the accepted one filed.

  Each part's `score`, where it has one, is in [0, 1] and says in `of` how it was made;
  nothing here adds the parts up."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.set :as set]
            [clojure.string :as str]
            [wiki.bench.git :as git]
            [wiki.bench.replay :as replay]
            [wiki.quotes :as quotes])
  (:import (java.io File)))

;; ---------------------------------------------------------------- the quote checker

(def quote-check
  "The quote checker: (fn [markdown {source-name text}]) -> {:quotes n :unfound [q]}.
  The local one is wiki.quotes (letters and digits compared, each part between ellipses
  on its own); a stricter one — verbatim at the cited page — takes its place by
  `reset!`."
  (atom (fn [markdown texts]
          {:quotes (count (quotes/quotations markdown))
           :unfound (vec (or (quotes/unfound markdown texts) []))})))

;; ---------------------------------------------------------------- a side

(defn- added-lines [diff]
  (str/join "\n" (for [l (str/split-lines (str diff)) :when (and (str/starts-with? l "+") (not (str/starts-with? l "+++")))]
                   (subs l 1))))

(defn- sh-out [dir & args] (:out (apply sh/sh (concat args [:dir (str dir)]))))

(defn candidate-side
  "What a contestant left, as a scorer reads it: the workspace of run `dir` from its
  base to its candidate commit."
  [^File ws base candidate]
  (let [changed (vec (for [l (str/split-lines (sh-out ws "git" "diff" "--no-ext-diff" "--name-status" "--no-renames" base candidate)) :when (seq l)]
                       (str/split l #"\t" 2)))
        read    (fn [p] (let [f (io/file ws p)] (when (.isFile f) (slurp f))))
        page?   (fn [p] (and (str/starts-with? p "wiki/") (str/ends-with? p ".md")))]
    {:changed changed
     :read read
     :exists? (fn [p] (.exists (io/file ws p)))
     :facts (fn [] (str/join "\n" (keep read (concat ["facts.md"] (for [^File f (.listFiles (io/file ws "facts"))] (str "facts/" (.getName f)))))))
     :new (set (for [[s p] changed :when (and (= s "A") (page? p))] p))
     :updated (set (for [[s p] changed :when (and (= s "M") (page? p))] p))
     :new-text (into {} (for [[s p] changed :when (and (#{"A" "M"} s) (page? p))]
                          [p (if (= s "A") (str (read p))
                                 (added-lines (sh-out ws "git" "diff" "--no-ext-diff" "-U0" "--no-renames" base candidate "--" p)))]))
     ;; (what the harness proposes of the graph is staged, not filed: the stage counts)
     :transactions (vec (concat (for [[s p] changed :when (and (= s "A") (re-find #"^graph/llm/.*\.json$" p)
                                                               (not (str/includes? p "bench-harness-kit")))]
                                  (str (read p)))
                                (keep read ["graph/stage.json"])))
     :reviews (count (for [[s p] changed :when (and (= s "A") (re-find #"^graph/review/.*\.json$" p))] p))}))

(defn accepted-side
  "What the operator accepted for an ingest `task`, read from its accepting commit."
  [task]
  (let [a (get task "accepted") b (get task "before")
        new (get-in task ["answer" "pages-new"]) upd (get-in task ["answer" "pages-updated"])]
    {:read (fn [p] (git/show a p))
     :new (set new) :updated (set upd)
     :new-text (into {} (concat (for [p new] [p (str (git/show a p))])
                                (for [p upd] [p (added-lines (git/out "diff" "--no-ext-diff" "-U0" "--no-renames" b a "--" p))])))
     :transactions (mapv #(str (git/show a %)) (get-in task ["answer" "transactions"]))
     :reviews (count (get-in task ["answer" "review-items"]))}))

;; ---------------------------------------------------------------- citations

(defn- ratio [n d] (when (pos? d) (double (/ n d))))
(defn- round3 [x] (when x (/ (Math/round (* 1000.0 (double x))) 1000.0)))
(defn- mean [xs] (let [xs (remove nil? xs)] (when (seq xs) (/ (reduce + xs) (count xs)))))

(defn- links
  "The wiki links of a text -> [[namespace ref]] (namespace nil for a page), anchors and
  labels dropped, annotation markers left out."
  [text]
  (vec (for [[_ inner] (re-seq #"\[\[([^\]\n]+)\]\]" (str text))
             :when (not (re-find #"^[<>]" inner))
             :let [target (str/trim (first (str/split inner #"\|" 2)))
                   [_ ns ref] (or (re-find #"^([a-z-]+):(.*)$" target) [nil nil target])]]
         [ns (str/trim (str ref))])))

(defn- resolves?
  "Does the link resolve in the side's tree? nil where its namespace is not one a tree
  answers for (a ticket, a review item)."
  [{:keys [exists? facts]} [ns ref]]
  (let [bare (first (str/split ref #"#" 2))
        exists? (comp boolean exists?)]
    (cond
      (and (nil? ns) (str/starts-with? ref "facts#"))
      (boolean (re-find (re-pattern (str "(?m)^" (java.util.regex.Pattern/quote (subs ref 6)))) (facts)))
      (nil? ns) (or (contains? #{"index" "log" "facts"} bare) (exists? (str "wiki/" bare ".md")))
      (= ns "source") (exists? (str "sources/" bare))
      (= ns "raw") (exists? (str "raw/" bare))
      (= ns "wp") (exists? (str "wikipedia/" (str/replace bare " " "_") ".wikitext"))
      (= ns "ann") (exists? (str "annotations/" bare ".md"))
      (#{"log" "facts"} ns) true
      :else nil)))

(defn- last-page
  "The last page an extraction marks (`--- page N ---`), or nil where it has no pages."
  [text]
  (some->> (re-seq #"(?m)^--- page (\d+) ---" (str text)) (map (comp parse-long second)) seq (apply max)))

(defn- line-count
  "How many lines an extraction has, or nil where it has none."
  [text]
  (when (seq (str text)) (count (str/split-lines (str text)))))

(defn body
  "A page's claims and their citations: its text before its Sources section, less the
  list items that begin with an extraction — such an item lists a source, with or
  without the section's heading (an updated page is read by the lines added to it,
  which seldom include the heading), and a range of pages there is no place a claim
  rests on."
  [text]
  (str/join "\n" (remove #(re-find #"^\s*[-*+]\s*\[\[source:" %)
                         (str/split-lines (first (str/split (str text) #"(?m)^## Sources\s*$" 2))))))

(def ^:private place-units
  "How a citation names a place, by unit: what is counted after the word."
  [["page" #"(?i)(?:\bpages?|\bpp?\.)\s*(\d+(?:\s*[–—-]\s*\d+)?(?:\s*,\s*\d+(?:\s*[–—-]\s*\d+)?)*)" 200]
   ["line" #"(?i)(?:\blines?|\bll?\.)\s*(\d+(?:\s*[–—-]\s*\d+)?(?:\s*,\s*\d+(?:\s*[–—-]\s*\d+)?)*)" 2000]])

(defn cited-places
  "The places of extractions a text cites -> #{[source unit n]}, unit \"page\" or
  \"line\": `[[source:NAME]] (page N)`, `pages N–M` every page of the range, `lines
  7, 47–85` every line of each range, several citations in one bracket each. (A
  heading, a section or an article named is not resolved: it is no place here.)"
  [text]
  (set (for [[_ name tail] (re-seq #"\[\[source:([^\]|#]+)[^\]]*\]\]([^\[\n]{0,80})" (str text))
             [unit re span] place-units
             [_ ranges] (re-seq re tail)
             r (str/split ranges #"\s*,\s*")
             :let [[a b] (map parse-long (re-seq #"\d+" r)) b (or b a)]
             n (range a (inc (min b (+ a span))))]
         [(str/trim name) unit n])))

(defn- source-citations
  "How many citations of an extraction a text's claims make (`body`), and how many of
  them name a place."
  [text]
  (let [cs (re-seq #"\[\[source:[^\]]+\]\]([^\[\n]{0,80})" (body text))]
    [(count cs) (count (filter #(re-find #"(?i)\b(pages?|pp?\.|lines?|l\.|§|para|section|chapter|heading|q\.|a\.)\s*[\w\d]" (second %)) cs))]))

(defn citations
  "The citations part for a side."
  [{:keys [new-text read] :as side}]
  (let [pages (keys new-text)
        all   (str/join "\n" (vals new-text))
        ls    (keep #(resolves? side %) (links all))
        qs    (for [p pages :let [whole (str (read p))
                                  texts (into {} (for [[ns ref] (links whole) :when (= ns "source")
                                                       :let [t (read (str "sources/" ref))] :when t] [ref t]))]]
                (if (seq texts) (@quote-check (get new-text p) texts)
                    {:quotes 0 :unfound [] :unchecked (count (quotes/quotations (get new-text p)))}))
        nq    (reduce + (map :quotes qs)) unfound (vec (mapcat :unfound qs))
        places (cited-places (str/join "\n" (map body (vals new-text))))
        size  (memoize (fn [s unit] (let [t (read (str "sources/" s))] (if (= unit "page") (last-page t) (line-count t)))))
        valid (for [[s unit n] places :let [lp (size s unit)] :when lp] (<= 1 n lp))
        ;; (a Sources section lists what is cited: a place is asked of the citations before it)
        [cites placed] (source-citations (str/join "\n" (map body (vals new-text))))
        sub   (array-map
               "sources-section" (ratio (count (filter #(re-find #"(?m)^## Sources\s*$" (str (read %))) pages)) (count pages))
               "links-resolve" (ratio (count (filter true? ls)) (count ls))
               "quotes-found" (ratio (- nq (count unfound)) nq)
               "places-exist" (ratio (count (filter true? valid)) (count valid))
               "citations-placed" (ratio placed cites))]
    (array-map "score" (round3 (mean (vals sub)))
               "of" "the mean of the shares below that are defined"
               "shares" (into (array-map) (for [[k v] sub] [k (round3 v)]))
               "pages" (count pages) "links" (count ls) "quotations" nq
               "quotations-unchecked" (reduce + (keep :unchecked qs))
               "quotations-not-found" (vec (take 20 unfound))
               "source-citations" cites)))

(defn- body-places [side] (cited-places (str/join "\n" (map body (vals (:new-text side))))))

(defn coverage
  "The coverage part: of what the task's documents have, the share a side's claims cite
  — a paged extraction by its pages, one without pages by its lines where `by-line`
  (the extractions the accepted pages cite by line) names it. The mean of the
  documents' shares."
  [task side read by-line]
  (let [docs (for [d (get task "documents") :when (str/starts-with? d "source:")
                   :let [n (subs d 7) t (read (str "sources/" n)) lp (last-page t)
                         unit (cond lp "page" (contains? by-line n) "line")
                         size (if (= unit "page") lp (line-count t))]
                   :when (and unit size)]
               [n unit size])
        places (body-places side)
        cited (for [[n unit size] docs] (count (filter (fn [[s u p]] (and (= s n) (= u unit) (<= 1 p size))) places)))
        shares (map (fn [[_ _ size] c] (ratio c size)) docs cited)]
    (array-map "score" (round3 (mean shares))
               "of" "the mean, over the task's extractions, of the share of each one's pages (lines, where it has no pages and the accepted pages cite it by line) that a claim cites; a Sources section's listing is not counted"
               "documents" (vec (map (fn [[n unit size] c] (array-map "source" n "unit" unit "cited" c "of" size)) docs cited)))))

(defn- prf [got want]
  (let [tp (count (set/intersection got want))
        p (ratio tp (count got)) r (ratio tp (count want))]
    (array-map "precision" (round3 p) "recall" (round3 r)
               "f1" (round3 (cond (and (empty? got) (empty? want)) nil
                                  (and p r (pos? (+ p r))) (/ (* 2 p r) (+ p r))
                                  :else 0.0))
               "got" (count got) "want" (count want) "both" tp)))

(defn places
  "The places part: the source-and-page pairs a side cites against the accepted side's."
  [side accepted]
  (let [a (body-places accepted)
        c (body-places side)
        m (prf c a)]
    (into (array-map "score" (when (seq a) (get m "f1"))
                     "of" "F1 of the places (an extraction's page, or its line) the claims cite against those the accepted pages' claims cite")
          m)))

;; ---------------------------------------------------------------- graph and links

(defn- slug [path] (-> path (str/replace #"^wiki/" "") (str/replace #"\.md$" "")))

(defn- similar [a b]
  (let [ta (set (str/split a #"-")) tb (set (str/split b #"-"))]
    (/ (count (set/intersection ta tb)) (max 1 (count (set/union ta tb))))))

(defn align
  "Match a side's new pages to the accepted new pages by their names -> {candidate-ref
  accepted-ref}: the same name, else the most alike (at least half their words shared),
  each accepted page matched once."
  [side accepted]
  (let [cs (map slug (:new side)) as (set (map slug (:new accepted)))
        same (set/intersection (set cs) as)
        pairs (sort-by (comp - first) (for [c cs :when (not (same c)) a as :when (not (same a))
                                            :let [s (similar c a)] :when (>= s 1/2)] [s c a]))]
    (loop [m (into {} (for [s same] [s s])) ps pairs]
      (if-let [[_ c a] (first ps)]
        (recur (if (or (contains? m c) (some #{a} (vals m))) m (assoc m c a)) (rest ps))
        m))))

(defn- triples
  "The judgments of transaction files' texts -> #{[ref attribute value]}, summaries and a
  transaction's account of itself left out; `rename` maps a ref to the accepted one."
  [texts rename]
  (let [r (fn [x] (get rename x x))
        value (fn value [v] (cond (and (vector? v) (= 2 (count v)) (= ":node/ref" (first v))) [(r (second v))]
                                  (sequential? v) (mapcat value v)
                                  :else [v]))]
    (set (for [t texts
               m (try (json/read-str t) (catch Exception _ nil))
               :when (and (map? m) (string? (get m ":node/ref"))
                          (not (re-find #"^(frame|task|task-run|review|ticket|proposal):" (get m ":node/ref"))))
               [k v] m
               :when (not (or (#{":node/ref" ":node/summary" ":db/id"} k) (str/starts-with? k ":tx/")))
               x (value v)]
           [(r (get m ":node/ref")) k (if (string? x) (str/lower-case (str/trim x)) x)]))))

(defn graph
  "The graph part: a side's judgments against the accepted transaction's."
  [side accepted]
  (let [rename (align side accepted)
        a (triples (:transactions accepted) {})
        c (triples (:transactions side) rename)
        of-attr (fn [ts k] (into {} (for [[r kk v] ts :when (= kk k)] [r v])))
        agree (fn [k] (let [am (of-attr a k) cm (of-attr c k) both (filter #(contains? cm %) (keys am))]
                        (ratio (count (filter #(= (am %) (cm %)) both)) (count am))))
        m (prf c a)]
    (into (array-map "score" (when (seq a) (get m "f1"))
                     "of" "F1 of the judgments (ref, attribute, value) against the accepted transaction's, new pages matched by name"
                     "type-agreement" (round3 (agree ":entity/type"))
                     "category-agreement" (round3 (agree ":node/category"))
                     "entities" (prf (set (map first c)) (set (map first a))))
          m)))

(defn links-part
  "The links part: the existing pages a side changed against those the accepted ingest
  changed, and the accepted new pages that have a counterpart."
  [side accepted]
  (let [m (prf (set (map slug (:updated side))) (set (map slug (:updated accepted))))
        rename (align side accepted)]
    (into (array-map "score" (if (seq (:updated accepted)) (get m "f1")
                                 (round3 (ratio (count (set (vals rename))) (count (:new accepted)))))
                     "of" (if (seq (:updated accepted))
                            "F1 of the existing pages changed against those the accepted ingest changed"
                            "the accepted ingest changed no existing page: the share of its new pages with a counterpart")
                     "new-pages" (count (:new side)) "new-pages-accepted" (count (:new accepted))
                     "new-pages-matched" (count (set (vals rename))))
          m)))

;; ---------------------------------------------------------------- lint

(defn own-linter
  "How the tree at `dir` lints itself -> {:kind :build :lint} (shell commands run at its
  root), or nil where it has no linter this scorer knows. An old commit is linted by
  its own tooling: today's check-links reads an old layout as hundreds of faults."
  [^File dir]
  (cond (and (.isFile (io/file dir "deps.edn"))
             (some #(.isFile (io/file dir % "wiki" "main.clj")) ["src" "libs/wiki/src"]))
        {:kind "the tree's own check-links (clojure -M -m wiki.main check-links), after its own build-index"
         :build "clojure -M -m wiki.main build-index" :lint "clojure -M -m wiki.main check-links"}
        (.isFile (io/file dir "scripts" "check_links.py"))
        {:kind "the tree's own scripts/check_links.py (python3)"
         :lint "python3 scripts/check_links.py"}))

(defn lint-report
  "What a linter printed -> {:ran? :lines #{line} :why}: it ran when its last line is
  its verdict (`ok`, or `N problem(s)`); else `why` is the last thing it said."
  [out]
  (let [ls (remove str/blank? (str/split-lines (str out)))]
    (if (some->> (last ls) (re-find #"^\d+ problem|^ok$"))
      {:ran? true :lines (set (remove #(re-find #"^\d+ problem|^ok$" %) ls))}
      {:ran? false :why (or (last ls) "it printed nothing")})))

(defn- own-lint
  "Lint the tree at `dir` with `linter`, under the sandbox -> `lint-report`'s map, with
  :built? where the linter has a build step."
  [home ^File dir {:keys [build lint]}]
  (let [built (when build (replay/shell home dir (str build " </dev/null") {:seconds 900 :limit 4000}))
        {:keys [out]} (replay/shell home dir (str "WIKI_SUMMARIES=off " lint " </dev/null") {:seconds 900 :limit 4000000})]
    (cond-> (lint-report out) built (assoc :built? (zero? (:exit built))))))

(defn- checkout!
  "A second checkout of the workspace's repository at `rev`, beside it -> its directory."
  [^File ws name rev]
  (let [at (io/file (.getParentFile ws) name)]
    (when-not (.exists at)
      (sh/sh "git" "worktree" "add" "-q" "--detach" (str at) rev :dir (str ws)
             :env (assoc (into {} (System/getenv)) "GIT_LFS_SKIP_SMUDGE" "1")))
    at))

(defn- export!
  "The tree of commit `rev` of the repository at `home`, written to the new directory
  `at` (no repository: what the scorer reads of the accepted history is not put in the
  workspace's)."
  [home rev ^File at]
  (.mkdirs at)
  (sh/sh "/bin/sh" "-c" (str "git archive --format=tar " rev " | tar -x -C '" (.getPath at) "'")
         :dir (str home) :env (assoc (into {} (System/getenv)) "GIT_LFS_SKIP_SMUDGE" "1"))
  at)

(defn- accepted-lint
  "What the accepted history left by its own linter: the lines the tree at the task's
  accepting commit prints that the tree before the work did not -> {\"new\" n}, or nil
  where the linter does not run. Kept under scratch/bench/lint-accepted/ (it is the
  same for every contestant)."
  [home task ^File top]
  (let [f (io/file home "scratch" "bench" "lint-accepted" (str (get task "id") ".json"))]
    (if (.isFile f)
      (json/read-str (slurp f))
      (let [b (export! home (get task "before") (io/file top "lint-before"))
            a (export! home (get task "accepted") (io/file top "lint-accepted"))
            linter (own-linter b)
            rb (when linter (own-lint home b linter)) ra (when linter (own-lint home a linter))
            r (when (and (:ran? rb) (:ran? ra))
                (array-map "new" (count (set/difference (:lines ra) (:lines rb)))
                           "gone" (count (set/difference (:lines rb) (:lines ra)))))]
        (when r (io/make-parents f) (spit f (json/write-str r)))
        r))))

(defn lint
  "The lint part: the lines the tree's own linter — as the commit before the work has
  it — prints for the candidate that it did not print for the base, each read in a
  checkout of its own, with what the accepted history left by the same measure beside
  it. Where the linter cannot run here the part says why and has no figure."
  [home task ^File ws base candidate]
  (let [b (checkout! ws "lint-base" base) c (checkout! ws "lint-cand" candidate)
        linter (own-linter b)]
    (if-not linter
      (array-map "score" nil "of" "not run: the tree before the work has no linter this scorer knows")
      (let [rb (own-lint home b linter) rc (own-lint home c linter)]
        (if-not (and (:ran? rb) (:ran? rc))
          (array-map "score" nil "of" (str "not run: " (:kind linter) " did not run here")
                     "linter" (:kind linter) "why" (or (:why rb) (:why rc)))
          (let [fresh (sort (set/difference (:lines rc) (:lines rb)))]
            (array-map "score" nil
                       "of" "no score: the count of new lines is the figure — what the tree's own linter, as the commit before the work has it, prints for the result and did not print for the base"
                       "linter" (:kind linter)
                       "index-built" (when (contains? rb :built?) (array-map "base" (:built? rb) "candidate" (:built? rc)))
                       "new" (count fresh) "gone" (count (set/difference (:lines rb) (:lines rc)))
                       "base-lines" (count (:lines rb))
                       "accepted" (accepted-lint home task (.getParentFile ws))
                       "lines" (vec (take 30 fresh)))))))))

;; ---------------------------------------------------------------- an ingest

(defn ingest
  "Every part for an ingest `task` and a run's workspace -> {part {...}}. `lint?` runs
  check-links twice (slow)."
  [home task {:keys [ws base candidate lint?]}]
  (let [side (candidate-side ws base candidate)
        acc  (accepted-side task)
        by-line (set (for [[s unit _] (body-places acc) :when (= unit "line")] s))]
    (cond-> (array-map
             "citations" (citations side)
             "coverage" (assoc (coverage task side (:read side) by-line)
                               "accepted" (get (coverage task acc (:read acc) by-line) "score"))
             "places" (places side acc)
             "graph" (graph side acc)
             "links" (links-part side acc)
             "review" (array-map "score" nil "of" "no score: a count beside the accepted ingest's"
                                 "filed" (:reviews side) "accepted" (:reviews acc)))
      lint? (assoc "lint" (lint home task ws base candidate)))))

;; ---------------------------------------------------------------- a bug

(defn- test-root
  "Where the test file `path` is run from in the tree `dir`: the root where its :test
  alias has the file's directory on its paths, else the library the file is in."
  [^File dir path]
  (let [paths (try (get-in (edn/read-string (slurp (io/file dir "deps.edn"))) [:aliases :test :extra-paths])
                   (catch Exception _ nil))
        lib   (second (re-find #"^(libs/[^/]+)/" path))]
    (cond (some #(str/starts-with? path (str % "/")) paths) ""
          (and lib (.isFile (io/file dir lib "deps.edn"))) lib
          :else "")))

(defn- driver
  "The Clojure that runs tests by name in a tree's own JVM and writes what each came to,
  assertion by assertion (resources/wiki/bench/driver.clj)."
  []
  (slurp (io/resource "wiki/bench/driver.clj")))

(defn assertion-keys
  "A test's recorded assertions, each named by what does not change between trees: its
  expected form and which occurrence of that form it is in the test -> [[key assertion]]."
  [assertions]
  (let [seen (atom {})]
    (vec (for [a assertions :let [e (get a "expected") n (get (swap! seen update e (fnil inc 0)) e)]]
           [[e n] a]))))

(defn telling-assertions
  "Of a test's assertions on the fix, those that pass there and did not pass (failed,
  or were never reached) on the tree before it -> [{\"expected\" \"occurrence\" \"contexts\"}]."
  [before fix]
  (let [was (into {} (for [[k a] (assertion-keys before)] [k (get a "type")]))]
    (vec (for [[[e n :as k] a] (assertion-keys fix)
               :when (and (= "pass" (get a "type")) (not= "pass" (was k)))]
           (array-map "expected" e "occurrence" n "contexts" (get a "contexts"))))))

(defn determined
  "The second verdict of a bug's run, beside the strict one: of the assertions a reading
  of the report classed as determined by it (`review`: {test [{\"expected\" \"occurrence\"}]},
  wiki.bench's bench/telling-tests-review.json), how many the run's tree passes. A task
  with none is not decidable from the report."
  [review assertions]
  (let [wanted (for [[t as] review a as] [t [(get a "expected") (get a "occurrence" 1)]])
        passed (set (for [[t as] assertions [k a] (assertion-keys as) :when (= "pass" (get a "type"))] [t k]))
        n (count wanted) k (count (filter passed wanted))]
    (if (zero? n)
      (array-map "decidable" false "solved" nil "of" "not decidable from the report: no telling assertion is determined by the task's words")
      (array-map "decidable" true "solved" (= k n) "passed" k "assertions" n
                 "of" "every telling assertion that the task's words determine passes"
                 "failed" (vec (for [[t [e o] :as w] wanted :when (not (passed w))] (array-map "test" t "expected" e "occurrence" o)))))))

(defn bug
  "Score a bug `task` for a run's workspace: a checkout of the candidate, the fix's test
  files laid over it, each test the fix added or changed run by name -> {\"tests\"
  {name result} …}. `telling`, where validation has it, is the names that fail before
  the fix and pass after; `review`, where a reading of the task has one, the assertions
  its words determine (`determined`). `suite?` also runs the tree's own JVM suite."
  [home task {:keys [ws candidate telling review suite? seconds]}]
  (let [at (io/file (.getParentFile ^File ws) "score")
        _  (when (.exists at)
             (sh/sh "git" "worktree" "remove" "--force" (str at) :dir (str ws)))
        _  (sh/sh "git" "worktree" "add" "-q" "--detach" (str at) candidate :dir (str ws)
                  :env (assoc (into {} (System/getenv)) "GIT_LFS_SKIP_SMUDGE" "1"))
        jvm (filter #(and (= "jvm" (get % "platform")) (seq (get % "tests")) (get % "ns")) (get task "tests"))
        _  (doseq [t (get task "tests")]
             (when-let [b (:out (sh/sh "git" "--no-optional-locks" "show" (str (get task "fix") ":" (get t "path"))
                                       :dir (str home) :out-enc :bytes))]
               (io/make-parents (io/file at (get t "path")))
               (with-open [o (io/output-stream (io/file at (get t "path")))] (.write o ^bytes b))))
        ;; (a test may read the graph the tree's own build-index makes: graph/db.json is not
        ;;  in a checkout, so the tree builds it before its tests are run)
        built  (when-let [b (:build (own-linter at))]
                 (zero? (:exit (replay/shell home at (str "WIKI_SUMMARIES=off " b " </dev/null") {:seconds 900 :limit 2000}))))
        groups (group-by #(test-root at (get % "path")) jvm)
        runs (vec (for [[root ts] groups
                        :let [spec (vec (for [t ts] [(symbol (get t "ns")) (mapv symbol (get t "tests"))]))
                              dir  (if (seq root) (io/file at root) at)
                              out-f (io/file dir ".bench-result.edn")
                              _    (spit (io/file dir ".bench-spec.edn") (pr-str spec))
                              _    (spit (io/file dir ".bench-driver.clj") (driver))
                              _    (.delete out-f)
                              aliases (str ":test" (when (and (some #(str/includes? (get % "path") "datahike") ts)
                                                              (try (contains? (:aliases (edn/read-string (slurp (io/file dir "deps.edn")))) :datahike)
                                                                   (catch Exception _ false)))
                                                     ":datahike"))
                              {:keys [exit out]} (replay/shell home dir (str "clojure -M" aliases " -e '(load-file \".bench-driver.clj\")'")
                                                               {:seconds (or seconds 1200) :limit 6000})
                              res (when (.isFile out-f) (try (edn/read-string (slurp out-f)) (catch Exception _ nil)))]]
                    {:root root :exit exit :results res
                     :expected (for [[n names] spec t names] (str n "/" t))
                     :tail (when-not res (apply str (take-last 1500 out)))}))
        results (into (sorted-map) (for [r runs n (:expected r)] [n (get-in (:results r) [n :result] "not run")]))
        assertions (into (sorted-map) (for [r runs n (:expected r) :let [as (get-in (:results r) [n :assertions])] :when as]
                                        [n (mapv #(into (array-map) (for [k [:type :expected :message :contexts :thrown] :when (or (not= k :thrown) (get % k))] [(name k) (get % k)])) as)]))
        whys (into (sorted-map) (for [r runs n (:expected r) :let [w (get-in (:results r) [n :why])] :when w] [n w]))
        tell (when telling (filter (set telling) (keys results)))
        passed (fn [names] (count (filter #(= "pass" (results %)) names)))
        suite (when suite?
                (let [{:keys [exit out]} (replay/shell home at "clojure -M:test:run-tests" {:seconds 2400 :limit 4000})]
                  (array-map "exit" exit "tail" (apply str (take-last 1200 out)))))]
    (cond-> (array-map
             "score" (round3 (if telling (ratio (passed tell) (count tell)) (ratio (passed (keys results)) (count results))))
             "of" (if telling "the share of the telling tests (failing before the fix, passing after) that pass"
                      "the share of the fix's JVM tests that pass (no validation yet says which tell)")
             "solved" (boolean (if telling (and (seq tell) (= (passed tell) (count tell)))
                                   (and (seq results) (= (passed (keys results)) (count results)))))
             "tests" results
             "index-built" built
             "why" (when (seq whys) whys)
             "telling" (some-> tell vec)
             "determined" (when review (determined review assertions))
             "assertions" assertions
             "not-run-here" (vec (distinct (for [t (get task "tests") :when (not= "jvm" (get t "platform"))] (get t "platform"))))
             "could-not-run" (vec (keep :tail runs)))
      suite (assoc "suite" suite))))
