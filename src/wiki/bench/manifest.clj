(ns wiki.bench.manifest
  "The benchmark's tasks, made from the knowledge base's own history (wiki.bench): one
  for each ingest the log records, one for each bug ticket closed, up to a cut.

  A task names commits and paths and holds nothing of an answer: the commit before the
  work (`before`, what a contestant is given), the commit that holds what the operator
  accepted (`accepted` for an ingest, `fix` for a bug), and which paths of it are the
  answer. A scorer reads the answer from that commit; a contestant is never given it.

  An ingest is found from its log entry: the commit that added the heading (`logged`),
  and, among the commits since the log entry before it, the first that touched a file
  the entry names — the work began there, and `before` is its parent. A bug is found
  from the commits its ticket's outcome names (else the commits whose message names the
  ticket); its tests are the test files those commits added or changed."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.bench.git :as git])
  (:import (java.security MessageDigest)))

(defn- sha8 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (subs (apply str (map #(format "%02x" %) d)) 0 8)))

;; ---------------------------------------------------------------- the log

(defn- log-text
  "The whole log at a commit: log.md (before the journals were split) and log/*.md."
  [commit]
  (str/join "\n" (keep #(git/show commit %) (concat ["log.md"] (sort (git/tree commit "log"))))))

(defn entries
  "A log's entries -> [{:heading :day :op :title :body}], in the log's order."
  [text]
  (let [lines (str/split-lines (str text))
        heads (keep-indexed (fn [i l] (when (re-find #"^## \[" l) i)) lines)]
    (vec (for [[i j] (map vector heads (concat (rest heads) [(count lines)]))
               :let [h (nth lines i)
                     [_ day op title] (re-find #"^## \[(\d{4}-\d{2}-\d{2})\]\s+(\S+)\s*\|\s*(.*)$" h)]
               :when day]
           {:heading h :day day :op op :title (str/trim title)
            :body (str/trim (str/join "\n" (subvec lines (inc i) j)))}))))

(def ^:private entries-at (memoize (fn [commit] (if commit (entries (log-text commit)) []))))

(defn- added-entries
  "The entries a commit added to the log: those of it more than its parent has, by
  heading (so the commit that split the log into months adds none)."
  [commit]
  (let [before (frequencies (map :heading (entries-at (git/parent commit))))]
    (loop [es (entries-at commit) seen {} acc []]
      (if-let [e (first es)]
        (let [n (inc (get seen (:heading e) 0))]
          (recur (rest es) (assoc seen (:heading e) n)
                 (if (> n (get before (:heading e) 0)) (conj acc (assoc e :nth n)) acc)))
        acc))))

;; ------------------------------------------------- what an entry names

(def ^:private input-dirs ["raw" "sources" "wikipedia" "rldev" "osdev" "lm" "annotations"])
(def ^:private code-dirs ["libs" "src" "scripts" "plugins" "ui" "edge" "viewer" "test"])

(defn named-paths
  "The paths a text names: its wiki links as wiki/<ref>.md, its source: and raw: links,
  and paths under raw/ and sources/ written plainly."
  [text]
  (let [t (str text)]
    (set (concat
          (for [[_ r] (re-seq #"\[\[([^\]|#:]+)(?:#[^\]|]*)?(?:\|[^\]]*)?\]\]" t)
                :let [r (str/trim r)] :when (not (#{"index" "log" "facts"} r))]
            (str "wiki/" r ".md"))
          (for [[_ n] (re-seq #"\[\[source:([^\]|#]+)" t)] (str "sources/" (str/trim n)))
          (for [[_ n] (re-seq #"\[\[raw:([^\]|#]+)" t)] (str "raw/" (str/trim n)))
          (for [p (re-seq #"(?:raw|sources)/[^\s`'\"),;\]|]+" t)] (str/replace p #"[.:]+$" ""))))))

(defn- bare-names
  "The pages a text names without brackets: its hyphenated words that are pages of
  `pages` (the wiki's paths at the accepting commit), and its single words that are
  pages `created?` says the work made."
  [text pages created?]
  (set (for [w (re-seq #"(?<![\[\w/:#.-])[a-z0-9][a-z0-9-]*[a-z0-9](?![\w/-])" (str text))
             :let [p (str "wiki/" w ".md")]
             :when (and (contains? pages p) (or (str/includes? w "-") (created? p)))]
         p)))

(defn- named?
  "Is `path` one the entry names, or under a directory it names?"
  [names path]
  (or (contains? names path)
      (some #(let [d (str/replace % #"/+$" "")] (str/starts-with? path (str d "/"))) names)))

(defn history
  "What the benchmark reads of the history up to `cut`, made once: {:idx {commit place}
  (0 the cut, growing into the past) :at [commit by place] :touches {path [[place
  status]]}} over the content a task is made of."
  [cut]
  (let [order (git/lines "rev-list" "--topo-order" (str cut))
        idx   (zipmap order (range))
        out   (apply git/out "log" "--topo-order" "--no-merges" "--format=@%H" "--name-status" "--no-renames" (str cut)
                     "--" (concat ["wiki" "graph/llm" "graph/review"] input-dirs))]
    {:idx idx :at (vec order)
     :touches (reduce (fn [m chunk]
                        (let [[h & ls] (str/split-lines chunk) i (idx h)]
                          (reduce (fn [m l] (let [[st p] (str/split l #"\t" 2)] (if p (update m p (fnil conj []) [i st]) m)))
                                  m (remove str/blank? ls))))
                      {} (rest (str/split out #"(?m)^@")))}))

(def ^:private reach "How many commits before its log entry an ingest's work is looked for." 50)
(def ^:private gap "How many commits may lie between two parts of one ingest's work." 12)

(defn- began
  "Where the work of an entry logged at place `l` began: the place of the oldest commit
  of the run of commits nearest the log entry that created a file the entry names (else
  that last changed a page it names), or nil."
  [{:keys [touches]} l names]
  (let [paths   (for [[p ts] touches :when (named? names p)] [p ts])
        near    (fn [status? far]
                  (sort (distinct (for [[_ ts] paths [i st] ts :when (and (<= l i (+ l far)) (status? st))] i))))
        cluster (fn [is] (when (seq is)
                           (reduce (fn [end i] (if (<= (- i end) gap) i (reduced end))) (first is) (rest is))))]
    (or (cluster (near #{"A"} reach))
        (cluster (near #{"M"} 15)))))

(defn- node-refs
  "The refs a graph transaction file says something of."
  [text]
  (try (set (keep #(when (map? %) (let [r (get % ":node/ref")] (when (string? r) r))) (json/read-str text)))
       (catch Exception _ #{})))

(defn- ref-of [path] (-> path (str/replace #"^wiki/" "") (str/replace #"\.md$" "")))

(defn- mentions?
  "Does any of `texts` name the input file `path` (a source by its name, a raw file by
  its path, a federated page or an annotation by its slug)?"
  [texts path]
  (let [[top rest] (str/split path #"/" 2)
        key (if (#{"raw" "sources"} top) rest (str/replace (str rest) #"\.[^./]+$" ""))]
    (boolean (and (seq key) (some #(str/includes? % key) texts)))))

(def ^:private pages-at (memoize (fn [commit] (set (git/tree commit "wiki")))))

(defn- ingest-task
  "One ingest entry `e`, added by commit `logged` -> its task."
  [hist e logged]
  (let [text    (str (:title e) "\n" (:body e))
        l       (get (:idx hist) logged)
        made?   (fn [p] (some (fn [[i st]] (or (and (= st "A") (<= l i (+ l reach))) (<= l i (+ l 15)))) (get (:touches hist) p)))
        names   (into (named-paths text) (bare-names text (pages-at logged) made?))
        start   (some->> (began hist l names) (nth (:at hist)))
        start   (or start logged)
        before  (git/parent start)
        base    (or before "4b825dc642cb6eb9a060e54bf8d69288fbee4904")  ; the empty tree, for a root
        pages   (git/changes base logged "wiki")
        pick    (fn [status named] (vec (sort (for [[s p] pages :when (and (= s status) (str/ends-with? p ".md")
                                                                           (= named (boolean (named? names p))))] p))))
        new     (pick "A" true)
        updated (pick "M" true)
        answer-refs (set (map ref-of (concat new updated)))
        texts   (cons (str (:title e) "\n" (:body e)) (keep #(git/show logged %) (concat new updated)))
        txs     (vec (sort (for [[s p] (git/changes base logged "graph/llm") :when (= s "A")
                                 :when (some answer-refs (node-refs (git/show logged p)))] p)))
        reviews (vec (sort (for [[s p] (git/changes base logged "graph/review") :when (= s "A")
                                 :let [t (str (git/show logged p))]
                                 :when (some #(str/includes? t (str "\"" % "\"")) answer-refs)] p)))
        added   (for [[s p] (apply git/changes base logged input-dirs) :when (= s "A")
                      :when (or (named? names p) (mentions? texts p))] p)
        given   (for [p names :when (and (re-find #"^(raw|sources)/" p) before (git/show before p))] p)
        docs    (vec (sort (distinct (concat added given))))
        source? (some #(re-find #"^(raw|sources)/" %) docs)
        code?   (seq (apply git/changes base logged code-dirs))
        kind    (cond source? "source" (or code? (re-find #"ticket:" (str (:title e) (:body e)))) "tool" :else "integration")]
    (array-map
     "id" (str "ingest-" (sha8 (str (:heading e) "#" (:nth e))))
     "family" "ingest"
     "kind" kind
     "day" (:day e)
     "title" (:title e)
     "logged" logged
     "accepted" logged
     "before" before
     "began" start
     "commits-between" (count (git/lines "rev-list" (str base ".." logged)))
     "inputs" (vec (sort (distinct added)))
     "documents" (vec (for [p docs :when (re-find #"^(raw|sources)/" p)]
                        (str (if (str/starts-with? p "raw/") "raw:" "source:") (str/replace p #"^(raw|sources)/" ""))))
     "facts" (vec (distinct (map second (re-seq #"facts#([0-9a-f]{6,})" (:body e)))))
     "answer" (array-map "pages-new" new "pages-updated" updated
                         "pages-unnamed" (pick "A" false)
                         "transactions" txs "review-items" reviews)
     "resolved" (boolean (and before (seq (concat new updated))))
     "why-not" (cond (nil? before) "the work begins at the repository's first commit: there is no commit before it"
                     (empty? (concat new updated)) "no page the log entry names was added or changed between the log entry before it and this one"
                     :else nil))))

(defn ingests
  "A task for every ingest the log records up to `cut`, oldest first."
  [cut]
  (let [commits (git/lines "rev-list" "--reverse" "--topo-order" "--no-merges" (str cut) "--" "log.md" "log")
        logged  (for [c commits :let [es (added-entries c)] :when (seq es)] [c es])
        hist    (history cut)]
    (vec (for [[c es] logged e es :when (= "ingest" (:op e))]
           (ingest-task hist e c)))))

;; ---------------------------------------------------------------- bug tickets

(def ^:private bookkeeping
  #"^(graph/tickets/|graph/review/|graph/summaries/|graph/llm/|log/|log\.md$|facts/|facts\.md$|index\.md$|embeddings/|wiki/|search-index\.json$)")

(defn test-platform
  "Which kind of test a path is, or nil where it is not a test: jvm, cljs, browser, edge,
  rust or swift."
  [path]
  (cond
    (re-find #"(^|/)Tests/.*\.swift$" path) "swift"
    (re-find #"^libs/wiki-remote/.*\.rs$" path) "rust"
    (re-find #"^edge/.*(test|spec).*\.(js|mjs|ts)$|^edge/test/" path) "edge"
    (re-find #"^test/ui/|^libs/moldable/test/.*\.(js|mjs|sh|html)$|^test/native/.*\.(js|mjs)$" path) "browser"
    (re-find #"(^|/)test/.*\.cljs$" path) "cljs"
    (re-find #"(^|/)test/.*\.cljc?$" path) "jvm"
    :else nil))

(defn- platform
  "Which platform a changed file of a fix belongs to, test or not."
  [path]
  (or (test-platform path)
      (cond (str/ends-with? path ".swift") "swift"
            (str/ends-with? path ".rs") "rust"
            (str/starts-with? path "edge/") "edge"
            (re-find #"\.(cljs|js|css|html)$" path) "browser"
            (re-find #"\.(clj|cljc|edn|json)$" path) "jvm"
            :else nil)))

(defn deftests
  "A Clojure test file's tests -> {name text}: each top-level (deftest name …) to the
  next top-level form."
  [text]
  (let [lines (str/split-lines (str text))
        tops  (keep-indexed (fn [i l] (when (str/starts-with? l "(") i)) lines)]
    (into {} (for [[i j] (map vector tops (concat (rest tops) [(count lines)]))
                   :let [[_ n] (re-find #"^\(deftest\s+(?:\^\S+\s+)*([^\s\)]+)" (nth lines i))]
                   :when n]
               [n (str/join "\n" (subvec lines i j))]))))

(defn- test-ns [text] (second (re-find #"\(ns\s+([^\s\)]+)" (str text))))

(def ^:private test-heads
  "By platform, what begins a test in a file and names it."
  {"swift"   #"^\s*(?:@\w+(?:\([^)]*\))?\s+)*(?:private\s+|static\s+)*func\s+([A-Za-z0-9_]+)\s*[(<]"
   "rust"    #"^\s*(?:pub\s+)?(?:async\s+)?fn\s+([A-Za-z0-9_]+)\s*[(<]"
   "edge"    #"(?:\btest|\bit)\(\s*['\"`]([^'\"`]+)"
   "browser" #"(?:\btest|\bit|\bcheck|\bstep|\bsection)\(\s*['\"`]([^'\"`]+)"})

(defn- segments
  "A test file's tests -> {name text}: from each line `head` matches to the next."
  [text head]
  (let [lines (str/split-lines (str text))
        tops  (keep-indexed (fn [i l] (when-let [[_ n] (re-find head l)] [i n])) lines)]
    (into {} (for [[[i n] [j _]] (map vector tops (concat (rest tops) [[(count lines) nil]]))]
               [n (str/join "\n" (subvec lines i j))]))))

(defn- changed-tests
  "The tests of the file `path` that the fix added or changed, from `before` to `fix`."
  [before fix path]
  (let [was (git/show before path) now (str (git/show fix path))
        pf  (test-platform path)
        [a b] (if (#{"jvm" "cljs"} pf) [(deftests was) (deftests now)]
                  [(segments was (test-heads pf)) (segments now (test-heads pf))])]
    (vec (sort (for [[n t] b :when (not= t (get a n))] n)))))

(defn- fix-commits
  "The commits that fixed the ticket `t` (its entity map), oldest first, with how they
  were found: named in its outcome, else those whose message names it."
  [cut id t]
  (let [named (->> (re-seq #"\b[0-9a-f]{7,40}\b" (str (get t ":ticket/outcome")))
                   (filter #(re-find #"[0-9]" %))
                   (keep git/full) distinct (filter #(git/ancestor? % cut)))
        code? (fn [c] (some #(not (re-find bookkeeping %))
                            (map second (git/changes (or (git/parent c) c) c))))
        found (when (empty? named)
                (filter code? (git/lines "log" "--format=%H" "--no-merges" "-F" (str "--grep=" id) (str cut))))
        cs    (or (seq named) found)]
    {:how (cond (seq named) "named in the ticket's outcome" (seq found) "commits whose message names the ticket" :else nil)
     :commits (vec (sort-by #(parse-long (str/trim (git/out "show" "-s" "--format=%ct" %))) cs))}))

(defn- bug-task [cut path]
  (let [t   (json/read-str (git/show cut path))
        id  (str/replace (get t ":node/ref") #"^ticket:" "")
        status (get t ":ticket/status")
        {:keys [how commits]} (when (= "done" status) (fix-commits cut id t))
        ordered (seq commits)
        before (some-> (first ordered) git/parent)
        fix    (last ordered)
        files  (when (and before fix)
                 (vec (sort (distinct (for [c ordered [_ p] (git/changes (git/parent c) c) :when (not (re-find bookkeeping p))] p)))))
        tests  (vec (for [p files :when (and (test-platform p) (git/show fix p))
                          :let [names (changed-tests before fix p)]]
                      (array-map "path" p "platform" (test-platform p)
                                 "ns" (when (#{"jvm" "cljs"} (test-platform p)) (test-ns (git/show fix p)))
                                 "new-file" (nil? (git/show before p))
                                 "tests" names)))
        platforms (vec (sort (distinct (keep platform files))))
        test-platforms (vec (sort (distinct (map #(get % "platform") tests))))
        named-tests (reduce + (map #(count (get % "tests")) tests))]
    (array-map
     "id" (str "bug-" id)
     "family" "bug"
     "ticket" (str "ticket:" id)
     "title" (get t ":node/title")
     "opened" (get t ":ticket/opened")
     "closed" (get t ":ticket/closed")
     "status" status
     "part-of" (some-> (get t ":ticket/part-of") second (str/replace #"^ticket:" "") (->> (str "bug-")))
     ::words (str (get t ":node/title") "\n" (get t ":ticket/detail") "\n" (get t ":ticket/outcome"))
     "fix-commits" (vec ordered)
     "found-by" how
     "before" before
     "fix" fix
     "platforms" platforms
     "test-platforms" test-platforms
     "needs-xcode" (boolean (some #{"swift"} test-platforms))
     "fix-files" (vec (remove test-platform (or files [])))
     ;; one chain: the fix's commits are all there is from `before` to `fix`
     "one-chain" (boolean (and before fix (= (count ordered) (count (git/lines "rev-list" (str before ".." fix))))))
     "tests" tests
     "resolved" (boolean (and before fix))
     "scorable" (boolean (and before fix (pos? named-tests)))
     "why-not" (cond (not= "done" status) (str "the ticket is " status ", not done, at the cut")
                     (empty? ordered) "its outcome names no commit and no commit's message names the ticket"
                     (nil? before) "the fix is the repository's first commit"
                     (empty? tests) "the fix added or changed no test file"
                     (zero? named-tests) "the fix changed test files, but no test in them could be told apart as new or changed"
                     :else nil))))

(def ^:private wide-files "A fix that changes more source files than this is taken to carry other work." 12)

(def ^:private derived
  "What a fix changes because it changed something else: the exported template, compiled
  bundles, fixtures written again, the documentation."
  #"^libs/wiki/resources/template/|(^|/)[Ff]ixtures/|\.md$|\.(js|cjs|map)$|^deploy/")

(defn- source-files [t] (remove #(re-find derived %) (get t "fix-files")))

(defn subject
  "What a test file is about, by its name: `test/wiki/markdown_test.cljc` -> \"markdown\",
  `…/GzipTests.swift` -> \"gzip\"."
  [path]
  (-> (last (str/split path #"/")) (str/replace #"\.[a-z]+$" "") (str/replace #"(?i)[_-]?tests?$" "") str/lower-case))

(def ^:private general-subjects
  "Subjects that name the project or a whole library, not what a test file is about: a
  ticket that says one of these words names no file by it."
  #{"wiki" "moldable" "backend" "native" "core" "app" "ui"})

(defn named-by
  "Of the test files `tests` ([{\"path\" \"tests\" [name]}]), what a ticket's `words`
  name -> #{[path test]}: a test whose own name occurs in them (a name of eight
  characters or more), else every test of a file whose subject (`subject`) occurs in
  them as a word, whatever its case (a subject too general to name a file aside)."
  [words tests]
  (let [words (str words)]
    (set (for [t tests
               :let [s (subject (get t "path"))
                     by-name (filter #(and (>= (count %) 8) (str/includes? words %)) (get t "tests"))
                     file? (and (seq s) (not (general-subjects s)) (re-find (re-pattern (str "(?i)(?<![a-z])" (java.util.regex.Pattern/quote s) "(?![a-z])")) words))]
               n (cond (seq by-name) by-name file? (get t "tests"))]
           [(get t "path") n]))))

(defn bugs
  "A task for every bug ticket there is at `cut`. A fix is marked `wide` (and why) where
  its commits are also another ticket's, or change more than `wide-files` source files
  (tests and what is derived aside): its tests and its diff are then not the one bug's.

  Two cases of a shared commit are told apart. **An umbrella**: a ticket whose commits
  are those of the tickets that are part of it is the sum of its children, wide and
  marked so, and sharing a commit with it does not make a child wide. **A split**:
  where tickets that are not parent and child share a commit, each keeps the tests
  its own words name and no other sharer's do (`named-by`: a test by its name, else a
  test file by its subject); a ticket left with
  tests is narrow by them (`split` says what was shared and what was left out), one
  left with none stays wide."
  [cut]
  (let [tasks (vec (for [p (sort (git/tree cut "graph/tickets"))
                         :when (str/ends-with? p ".json")
                         :when (= "bug" (get (json/read-str (git/show cut p)) ":ticket/kind"))]
                     (bug-task cut p)))
        by-id (into {} (map (juxt #(get % "id") identity) tasks))
        users (reduce (fn [m t] (reduce #(update %1 %2 (fnil conj []) (get t "id")) m (get t "fix-commits"))) {} tasks)
        child? (fn [t parent-id] (= parent-id (get t "part-of")))
        umbrella? (fn [t] (boolean (some (fn [c] (some #(child? (by-id %) (get t "id")) (users c))) (get t "fix-commits"))))]
    (mapv (fn [t]
            (let [id (get t "id")
                  sharers (vec (sort (distinct (for [c (get t "fix-commits") u (users c)
                                                     :when (and (not= u id) (not (child? t u)))] u))))
                  mine   (named-by (::words t) (get t "tests"))
                  theirs (set (mapcat #(named-by (::words (by-id %)) (get t "tests")) sharers))
                  kept   (vec (for [tf (get t "tests")
                                    :let [ns (vec (filter #(and (mine [(get tf "path") %]) (not (theirs [(get tf "path") %]))) (get tf "tests")))]
                                    :when (seq ns)]
                                (assoc tf "tests" ns)))
                  split? (and (seq sharers) (not (umbrella? t)) (seq kept))
                  why (cond (umbrella? t) "it is the sum of the tickets that are part of it: each of them is a task"
                            split? nil
                            (seq sharers) "its fix commit is also another bug ticket's"
                            (> (count (source-files t)) wide-files) (str "its fix changes " (count (source-files t)) " source files beside its tests")
                            :else nil)]
              (cond-> (-> (dissoc t ::words)
                          (assoc "wide" (boolean why) "wide-why" why "umbrella" (umbrella? t)))
                split? (assoc "tests" kept
                              "test-platforms" (vec (sort (distinct (map #(get % "platform") kept))))
                              "needs-xcode" (boolean (some #(= "swift" (get % "platform")) kept))
                              "split" (array-map "shared-with" sharers
                                                 "tests-kept" (vec (for [tf kept n (get tf "tests")] (str (get tf "path") " " n)))
                                                 "tests-left-out" (let [k (set (for [tf kept n (get tf "tests")] [(get tf "path") n]))]
                                                                    (vec (for [tf (get t "tests") n (get tf "tests") :when (not (k [(get tf "path") n]))]
                                                                           (str (get tf "path") " " n)))))))))
          tasks)))

(defn summary
  "Counts over a manifest's tasks, with their denominators."
  [tasks]
  (let [n (count tasks) by (fn [k] (into (sorted-map) (frequencies (map #(get % k) tasks))))]
    (if (= "bug" (get (first tasks) "family"))
      (array-map "tasks" n
                 "resolved-to-commits" (count (filter #(get % "resolved") tasks))
                 "scorable-by-the-fix's-tests" (count (filter #(get % "scorable") tasks))
                 "scorable-by-test-platform" (into (sorted-map) (frequencies (mapcat #(get % "test-platforms") (filter #(get % "scorable") tasks))))
                 "needs-xcode" (count (filter #(get % "needs-xcode") tasks))
                 "wide" (count (filter #(get % "wide") tasks))
                 "umbrella" (count (filter #(get % "umbrella") tasks))
                 "split-by-the-test-files-a-ticket-names" (count (filter #(get % "split") tasks))
                 "not-one-chain" (count (filter #(and (get % "resolved") (not (get % "one-chain"))) tasks))
                 "jvm-scorable-narrow-one-chain" (count (filter #(and (get % "scorable") (some #{"jvm"} (get % "test-platforms"))
                                                                      (not (get % "wide")) (get % "one-chain")) tasks))
                 "why-not" (dissoc (by "why-not") nil))
      (array-map "tasks" n
                 "resolved-to-commits" (count (filter #(get % "resolved") tasks))
                 "by-kind" (by "kind")
                 "resolved-by-kind" (into (sorted-map) (frequencies (map #(get % "kind") (filter #(get % "resolved") tasks))))
                 "with-a-graph-transaction" (count (filter #(seq (get-in % ["answer" "transactions"])) tasks))
                 "why-not" (dissoc (by "why-not") nil)))))
