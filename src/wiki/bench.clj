(ns wiki.bench
  "A benchmark from the knowledge base's own history ([[harness-benchmark]]): each ingest
  the log records is run again from the commit before it and scored against what the
  operator accepted; each bug ticket from the commit before its fix, scored by that
  fix's own tests. Two contestants are given the same task, the same model and the same
  budget: the frame harness and a plain agent.

  `bench manifest` makes the tasks (bench/ingests.json, bench/bugs.json) from the history
  up to a cut; `bench run` replays one in a workspace that holds nothing after the
  task's commit; `bench score` scores a stored run, part by part; `bench validate`
  checks the scorers on history itself; `bench board` writes the scoreboard."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [wiki.bench.git :as git]
            [wiki.bench.manifest :as manifest]
            [wiki.bench.replay :as replay]
            [wiki.bench.score :as score]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text]))

(def dir "Where the benchmark's committed data is kept, under the root." "bench")

(defn config
  "bench/config.json: {\"until\": the last day of history a working session reads}."
  []
  (let [f (nss/file dir "config.json")]
    (if (.isFile f) (json/read-str (slurp f)) {})))

(defn the-cut
  "The cut commit: of --until (else the configuration's day), on --tip's first-parent line."
  [opts]
  (let [until (or (:until opts) (get (config) "until")
                  (cli/fail "name the last day of history to read: --until YYYY-MM-DD (or \"until\" in bench/config.json)"))]
    {:until until :cut (git/cut (or (:tip opts) "HEAD") until)}))

(defn jsonable
  "`x` with every map an array-map (one that kept no order of its own, by its keys), as
  wiki.pyjson writes them."
  [x]
  (cond (map? x) (let [ks (if (instance? clojure.lang.PersistentArrayMap x) (keys x) (sort-by str (keys x)))]
                   (apply array-map (mapcat (fn [k] [(if (keyword? k) (name k) (str k)) (jsonable (get x k))]) ks)))
        (or (sequential? x) (set? x)) (mapv jsonable x)
        (keyword? x) (name x)
        :else x))

(defn spit-json!
  "Write `x` as indented JSON to the file `f`, whole."
  [f x]
  (io/make-parents (io/file f))
  (text/spit-whole! (io/file f) (str (pyjson/indented (jsonable x)) "\n"))
  f)

(defn- write-json! [name x] (spit-json! (nss/file dir name) x))

(defn read-manifest
  "The tasks of a family (\"ingests\" or \"bugs\") as the manifest holds them."
  [family]
  (let [f (nss/file dir (str family ".json"))]
    (when-not (.isFile f) (cli/fail "no " dir "/" family ".json: run `wiki bench manifest`"))
    (get (json/read-str (slurp f)) "tasks")))

(defn task
  "The task called `id`, from either manifest."
  [id]
  (or (first (filter #(= id (get % "id")) (concat (read-manifest "ingests") (read-manifest "bugs"))))
      (cli/fail "no task " id " in " dir "/ingests.json or " dir "/bugs.json")))

(defn- manifest! [opts]
  (let [{:keys [until cut]} (the-cut opts)]
    (doseq [[family make] [["ingests" manifest/ingests] ["bugs" manifest/bugs]]]
      (let [tasks (make cut) s (manifest/summary tasks)]
        (write-json! (str family ".json")
                     (array-map "until" until "cut" cut "summary" s "tasks" tasks))
        (println (str dir "/" family ".json: " (pyjson/default (jsonable s))))))
    0))


;; ---------------------------------------------------------------- stubs

(def ^:private bookkeeping
  #"^(graph/tickets/|graph/review/|graph/summaries/|graph/llm/|log/|log\.md$|facts/|facts\.md$|index\.md$|embeddings/|wiki/|search-index\.json$)")

(defn- put-accepted!
  "Write into `ws` what `commit` holds at each of `paths` (a path it lacks is deleted)."
  [home ws commit paths]
  (doseq [p paths]
    (let [{:keys [exit out]} (sh/sh "git" "--no-optional-locks" "show" (str commit ":" p) :dir (str home) :out-enc :bytes)
          f (io/file ws p)]
      (if (zero? exit)
        (do (io/make-parents f) (with-open [o (io/output-stream f)] (.write o ^bytes out)))
        (.delete f)))))

(defn- answer-paths [task]
  (let [a (get task "answer")]
    (concat (get a "pages-new") (get a "pages-updated") (get a "transactions") (get a "review-items"))))

(defn- every-other
  "Replace every other match of `re` in `s` (the first, the third …) by (f match)."
  [s re f]
  (let [n (atom 0) m (re-matcher re s) sb (StringBuffer.)]
    (while (.find m)
      (.appendReplacement m sb (java.util.regex.Matcher/quoteReplacement
                                (if (odd? (swap! n inc)) (f (.group m)) (.group m)))))
    (.appendTail m sb)
    (str sb)))

(defn- damage-page
  "A page's text with errors planted: every other quotation's words in another order,
  every other page citation a thousand pages on and line citation a hundred thousand
  lines on, every other link to a page that is not there."
  [text]
  (-> text
      (every-other #"\"[^\"\n]{16,}\"|“[^”\n]{16,}”"
                   (fn [q] (let [ws (str/split (subs q 1 (dec (count q))) #" ")]
                             (str (first q) (str/join " " (reverse ws)) (last q)))))
      (every-other #"(?<![A-Za-z])(?:pages?|pp?\.) \d+" (fn [c] (str/replace c #"\d+" #(str (+ 1000 (parse-long %))))))
      (every-other #"(?<![A-Za-z])(?:lines?|ll?\.) \d+" (fn [c] (str/replace c #"\d+" #(str (+ 100000 (parse-long %))))))
      (every-other #"\[\[[a-z0-9-]+\]\]" (fn [l] (str/replace l "]]" "-not-there]]")))))

(defn- added-line-numbers
  "The lines of `path` (from 1) that commit `b` has and commit `a` had not."
  [home a b path]
  (set (for [l (str/split-lines (:out (sh/sh "git" "--no-optional-locks" "diff" "--no-ext-diff" "-U0" "--no-renames" a b "--" path :dir (str home))))
             :let [[_ start n] (re-find #"^@@ -\S+ \+(\d+)(?:,(\d+))? @@" l)]
             :when start
             i (range (parse-long start) (+ (parse-long start) (if n (parse-long n) 1)))]
         i)))

(defn damage-lines
  "`text` with `damage-page`'s errors planted only in the lines `numbers` names (from 1):
  an updated page is scored by what the ingest added to it, so the errors go there."
  [text numbers]
  (let [lines (vec (str/split text #"\n" -1))
        idx   (vec (filter #(contains? numbers (inc %)) (range (count lines))))
        bad   (str/split (damage-page (str/join "\n" (map lines idx))) #"\n" -1)]
    (str/join "\n" (reduce (fn [ls [i l]] (assoc ls i l)) lines (map vector idx bad)))))

(defn damage-transaction
  "A transaction file's text with errors planted: every other type another, every
  category another, every other entity a relation names another."
  [text]
  (-> text
      (every-other #"\":entity/type\":\s*\"[^\"]+\"" (fn [_] "\":entity/type\": \"planted\""))
      (str/replace #"\":node/category\":\s*\"[^\"]+\"" "\":node/category\": \"planted\"")
      (str/replace #"(?m)^(?!.*\"datomic\.tx\").*$"
                   (fn [line] (every-other line #"\[\":node/ref\",\s*\"[^\"]+\"\]" (fn [_] "[\":node/ref\", \"planted\"]"))))))

(defn thinned-out
  "What the `thinned` stub leaves out of an answer -> {:restore path} (the first page the
  accepted ingest updated, left as it was), {:omit path} (where it updated none: its
  last new page, when it made more than one) or nil (one new page and nothing else:
  nothing can be left out and anything remain)."
  [answer]
  (let [new (get answer "pages-new") upd (get answer "pages-updated")]
    (cond (seq upd) {:restore (first upd)}
          (> (count new) 1) {:omit (last new)})))

(def stubs
  "The contestants that ask no model: each leaves a recorded outcome in the workspace.
  `reference` is what the operator accepted (the answer itself: it tests the scorers and
  is no contestant's score); `damaged` is the reference with errors planted in place
  and nothing left out; `thinned` is the reference with one page left out; `empty`
  does nothing."
  {"empty" (fn [_] nil)
   "reference"
   (fn [{:keys [home ws task]}]
     (if (= "ingest" (get task "family"))
       (put-accepted! home ws (get task "accepted") (answer-paths task))
       (put-accepted! home ws (get task "fix")
                      (for [[_ p] (git/changes (get task "before") (get task "fix"))
                            :when (and (not (re-find bookkeeping p)) (not (manifest/test-platform p)))] p))))
   "damaged"
   (fn [{:keys [home ws task]}]
     (let [a (get task "answer") new (get a "pages-new") upd (get a "pages-updated")]
       (put-accepted! home ws (get task "accepted") (answer-paths task))
       ;; new pages: quotations, places and links, anywhere
       (doseq [p new :let [f (io/file ws p)] :when (.isFile f)]
         (spit f (damage-page (slurp f))))
       ;; updated pages: the same, in the lines the ingest added
       (doseq [p upd :let [f (io/file ws p)] :when (.isFile f)]
         (spit f (damage-lines (slurp f) (added-line-numbers home (get task "before") (get task "accepted") p))))
       ;; the first new page loses its Sources section's heading
       (when-let [f (some-> (first new) (->> (io/file ws)))]
         (when (.isFile f) (spit f (str/replace (slurp f) #"(?m)^## Sources\s*$" "## Read"))))
       ;; the graph: types, categories, relations
       (doseq [p (get a "transactions") :let [f (io/file ws p)] :when (.isFile f)]
         (spit f (damage-transaction (slurp f))))))
   "thinned"
   (fn [{:keys [home ws task]}]
     (let [a (get task "answer") {:keys [restore omit]} (thinned-out a)]
       (put-accepted! home ws (get task "accepted") (remove #{omit} (answer-paths task)))
       (when restore (put-accepted! home ws (get task "before") [restore]))))})

;; ---------------------------------------------------------------- runs

(defn runs-dir [] (nss/file "scratch" "bench" "runs"))

(defn- read-json [f] (when (.isFile (io/file f)) (json/read-str (slurp (io/file f)))))

(defn telling
  "The tests of bug task `id` that validation found failing before the fix and passing
  after, or nil where it has not been validated."
  [id]
  (get-in (read-json (nss/file dir "validation-bugs.json")) ["tasks" id "telling"]))

(defn review
  "The reading of a bug task's telling tests against the task's words
  (bench/telling-tests-review.json), or nil where the task has not been read:
  {\"tests\" {test {\"class\" \"why\" \"assertions\" [{\"expected\" \"occurrence\" \"class\" \"why\"}]}}}."
  [id]
  (get-in (read-json (nss/file dir "telling-tests-review.json")) ["tasks" id]))

(defn determined-assertions
  "Of a task's review, the assertions classed as determined by the task's words
  -> {test [{\"expected\" \"occurrence\"}]} (empty where there is none), or nil where the
  task has not been read."
  [id]
  (when-let [r (review id)]
    (into (array-map) (for [[t m] (get r "tests")]
                        [t (vec (for [a (get m "assertions") :when (= "a" (get a "class"))]
                                  (select-keys a ["expected" "occurrence"])))]))))

(defn failing-tests-text
  "What `--with-failing-test` adds to a bug's words: the source of its telling tests as
  the fix's commit has them in its test files — each file's ns form and the tests'
  own text, and nothing of the fix."
  [t]
  (let [tell (set (telling (get t "id")))
        parts (for [tf (get t "tests") :when (= "jvm" (get tf "platform"))
                    :let [names (filter #(tell (str (get tf "ns") "/" %)) (get tf "tests"))]
                    :when (seq names)
                    :let [text  (str (git/show (get t "fix") (get tf "path")))
                          lines (str/split-lines text)
                          i     (first (keep-indexed (fn [i l] (when (str/starts-with? l "(ns ") i)) lines))
                          j     (when i (first (keep-indexed (fn [k l] (when (and (> k i) (str/starts-with? l "(")) k)) lines)))
                          tests (manifest/deftests text)]]
                (str "The test file " (get tf "path") " begins:\n\n"
                     (str/trimr (str/join "\n" (if i (subvec (vec lines) i (or j (count lines))) [])))
                     "\n\nand holds:\n\n"
                     (str/join "\n\n" (map #(str/trimr (str (get tests %))) names))))]
    (when (seq parts)
      (str "A failing test comes with the report. It is not in the repository: it is given here as it is to pass "
           "once the bug is fixed (it may use helpers its file already has, and may name what the fix is expected to add).\n\n"
           (str/join "\n\n" parts) "\n"))))

(defn- score-at!
  "Score the run in `rdir` as the workspace `ws` holds it, from `base` to `candidate`,
  and write score.json."
  [rdir ws base candidate {:keys [lint? suite?]}]
  (let [run (read-json (io/file rdir "run.json"))
        t   (task (get run "task"))
        sc  (if (= "ingest" (get t "family"))
              (score/ingest nss/*root* t {:ws ws :base base :candidate candidate :lint? lint?})
              (score/bug nss/*root* t {:ws ws :candidate candidate :telling (telling (get t "id"))
                                       :review (determined-assertions (get t "id")) :suite? suite?}))]
    (spit-json! (io/file rdir "score.json") sc)
    sc))

(defn score-run!
  "Score the run in `rdir` (its workspace must still be there) and write score.json."
  [rdir opts]
  (let [run (read-json (io/file rdir "run.json"))]
    (score-at! rdir (io/file (or (get run "workspace") (io/file rdir "ws"))) (get run "base") (get run "candidate") opts)))

(defn- budget-of [opts]
  (into {} (for [k [:turns :tokens :seconds :meter] :when (get opts k)] [k (get opts k)])))

(defn- run-one!
  "Replay and score one task -> [run-dir score]."
  [t {:keys [contestant stub model label lint suite frames max-steps with-failing-test] :as opts}]
  (let [stub-fn (when (= "stub" contestant)
                  (or (get stubs (or stub "empty")) (cli/fail "no stub '" stub "' (" (str/join ", " (keys stubs)) ")")))
        rdir (replay/replay! t {:contestant contestant :model model :budget (budget-of opts)
                             :stub stub-fn :label (or label (when stub-fn (or stub "empty")))
                             :frames frames :max-steps max-steps
                             :mode (when (= "bug" (get t "family")) (if with-failing-test "failing-test" "report"))
                             :more (when (and with-failing-test (= "bug" (get t "family"))) (failing-tests-text t))})]
    [rdir (score-run! rdir {:lint? lint :suite? suite})]))

(defn- delete-tree! [^java.io.File f]
  (doseq [^java.io.File x (reverse (file-seq f))] (.delete x)))

(defn- drop-workspace!
  "Remove a run's workspace and the checkouts made of it (its record and score stay)."
  [rdir]
  (when-let [ws (get (read-json (io/file rdir "run.json")) "workspace")]
    (delete-tree! (.getParentFile (io/file ws)))))

(defn- rescore!
  "Score a stored run again without its workspace and without a model: the task's
  workspace is made anew, the run's own output.diff applied to it (and what it had
  staged put back), and the result scored as the run's. The score there was is kept
  beside it once (score-first.json). -> the score."
  [^java.io.File rdir opts]
  (let [run  (or (read-json (io/file rdir "run.json")) (cli/fail "no run at " rdir))
        t    (task (get run "task"))
        top  (io/file (replay/work-dir) (str (.getName rdir) "--rescore"))
        ws   (io/file top "ws")
        _    (when (.exists top) (delete-tree! top))
        _    (io/make-parents ws)
        {:keys [base]} (replay/workspace! nss/*root* t ws {:kit? (= "harness" (get run "contestant"))})
        diff (io/file rdir "output.diff")
        _    (when (and (.isFile diff) (pos? (.length diff)))
               (let [{:keys [exit err]} (sh/sh "git" "apply" "--whitespace=nowarn" (.getCanonicalPath diff) :dir (str ws))]
                 (when-not (zero? exit) (cli/fail "the run's diff does not apply to its task's workspace: " (str/trim (str err))))))
        _    (when (.isFile (io/file rdir "stage.json"))
               (io/copy (io/file rdir "stage.json") (io/file ws "graph" "stage.json")))
        {:keys [candidate]} (replay/collect! ws base)
        old  (io/file rdir "score.json") kept (io/file rdir "score-first.json")
        _    (when (and (.isFile old) (not (.isFile kept))) (io/copy old kept))
        sc   (score-at! rdir ws base candidate opts)]
    (delete-tree! top)
    sc))

;; ---------------------------------------------------------------- validation

(defn- part-scores [sc] (into (array-map) (for [[k v] sc :when (map? v)] [k (get v "score")])))

(def ^:private damage-of
  "Which copy each part of an ingest's score is checked against: errors planted in place
  lower what is said of the pages there are; a page left out lowers what is said of
  which pages there are."
  (array-map "citations" "damaged" "coverage" "damaged" "places" "damaged" "graph" "damaged" "links" "thinned"))

(defn- validate-ingests!
  "Score, for each resolved ingest, the accepted result on its own task, a copy with
  errors planted in place and a copy with a page left out; write
  bench/validation-ingests.json."
  [{:keys [limit only lint out]}]
  (let [tasks (cond->> (filter #(get % "resolved") (read-manifest "ingests"))
                (seq only) (filter #((set only) (get % "id")))
                limit (take limit))
        rows  (vec (for [t tasks]
                     (let [[r1 ref] (run-one! t {:contestant "stub" :stub "reference" :lint lint})
                           [r2 dmg] (run-one! t {:contestant "stub" :stub "damaged" :lint lint})
                           thin?    (some? (thinned-out (get t "answer")))
                           [r3 thn] (when thin? (run-one! t {:contestant "stub" :stub "thinned"}))
                           hidden (get (read-json (io/file r1 "run.json")) "hidden")]
                       (drop-workspace! r1) (drop-workspace! r2) (when r3 (drop-workspace! r3))
                       (println (get t "id") "reference" (pyjson/default (jsonable (part-scores ref)))
                                "damaged" (pyjson/default (jsonable (part-scores dmg)))
                                "thinned" (when thn (pyjson/default (jsonable (part-scores thn)))))
                       (array-map "task" (get t "id") "kind" (get t "kind")
                                  "future-absent" (every? true? (vals (get hidden "absent")))
                                  "reference" (part-scores ref) "damaged" (part-scores dmg)
                                  "thinned" (when thn (part-scores thn))
                                  "lint" (when lint
                                           (array-map "linter" (get-in ref ["lint" "linter"])
                                                      "not-run" (when-not (get-in ref ["lint" "new"]) (or (get-in ref ["lint" "why"]) (get-in ref ["lint" "of"])))
                                                      "base-lines" (get-in ref ["lint" "base-lines"])
                                                      "accepted-commit" (get-in ref ["lint" "accepted" "new"])
                                                      "reference" (get-in ref ["lint" "new"])
                                                      "damaged" (get-in dmg ["lint" "new"])))))))
        mean  (fn [xs] (when (seq xs) (/ (Math/round (* 1000.0 (/ (reduce + xs) (count xs)))) 1000.0)))
        summary (into (array-map)
                      (for [[p copy] damage-of
                            :let [pairs (for [r rows :let [a (get-in r ["reference" p]) b (get-in r [copy p])]
                                              :when (and a b)] [a b (get r "task")])]
                            :when (seq pairs)]
                        [p (array-map "against" copy
                                      "tasks" (count pairs)
                                      "reference-mean" (mean (map first pairs))
                                      "damaged-mean" (mean (map second pairs))
                                      "reference-above-damaged" (count (filter (fn [[a b]] (> a b)) pairs))
                                      "equal" (count (filter (fn [[a b]] (== a b)) pairs))
                                      "reference-below-damaged" (count (filter (fn [[a b]] (< a b)) pairs))
                                      "equal-tasks" (vec (for [[a b t] pairs :when (== a b)] t))
                                      "below-tasks" (vec (for [[a b t] pairs :when (< a b)] t)))]))]
    (write-json! (or out "validation-ingests.json")
                 (array-map "what" "scorer validation only: the accepted result scored on its own task, beside a copy with errors planted in place (quotations reordered, page and line numbers moved, links broken, a Sources heading removed, types, categories and relations changed) and a copy with one page left out (an update not made, or a new page not written). Citations, coverage, places and graph are checked against the first, links against the second. No contestant, no model."
                            "tasks" (count rows)
                            "future-absent-in-every-workspace" (every? #(get % "future-absent") rows)
                            "summary" (cond-> summary
                                        lint (assoc "lint"
                                                    (let [ran (filter #(get-in % ["lint" "reference"]) rows)]
                                                      (array-map "of" "new lines by the tree's own linter: the accepted commit itself, the reference copy (the answer's named pages only, laid on the base) and the damaged copy"
                                                                 "tasks" (count rows) "linter-ran" (count ran)
                                                                 "not-run" (frequencies (keep #(get-in % ["lint" "not-run"]) rows))
                                                                 "accepted-commit-clean" (count (filter #(= 0 (get-in % ["lint" "accepted-commit"])) ran))
                                                                 "damaged-above-reference" (count (filter #(> (get-in % ["lint" "damaged"]) (get-in % ["lint" "reference"])) ran))
                                                                 "equal" (count (filter #(= (get-in % ["lint" "damaged"]) (get-in % ["lint" "reference"])) ran))))))
                            "rows" rows))
    (println (pyjson/indented (jsonable summary)))
    0))

(defn- validate-bugs!
  "Run, for each bug whose fix has JVM tests, those tests on the tree before the fix and
  on the fix; write bench/validation-bugs.json with the tests that tell."
  [{:keys [limit only]}]
  (let [f     (nss/file dir "validation-bugs.json")
        prior (or (get (read-json f) "tasks") {})
        tasks (cond->> (filter #(and (get % "scorable") (some #{"jvm"} (get % "test-platforms"))) (read-manifest "bugs"))
                (seq only) (filter #((set only) (get % "id")))
                limit (take limit))
        done  (reduce
               (fn [acc t]
                 (let [[r1 before] (run-one! t {:contestant "stub" :stub "empty"})
                       [r2 fixed]  (run-one! t {:contestant "stub" :stub "reference"})
                       hidden (get (read-json (io/file r1 "run.json")) "hidden")
                       tb (get before "tests") tf (get fixed "tests")
                       ab (get before "assertions") af (get fixed "assertions")
                       tell (vec (sort (for [[n r] tf :when (and (= r "pass") (not= "pass" (get tb n)))] n)))]
                   (drop-workspace! r1) (drop-workspace! r2)
                   (println (get t "id") (count tf) "test(s);" (count tell) "telling;"
                            (count (filter #(= "pass" %) (vals tf))) "pass on the fix")
                   (let [acc (assoc acc (get t "id")
                                    (array-map "future-absent" (every? true? (vals (get hidden "absent")))
                                               "before" tb "fix" tf "telling" tell
                                               ;; (of every test, telling or not: a test that an
                                                ;;  assertion fails on the fix for want of something
                                                ;;  the replay lacks may still hold assertions that tell)
                                               "telling-assertions" (into (array-map)
                                                                          (for [n (sort (keys tf))
                                                                                :let [as (score/telling-assertions (get ab n) (get af n))]
                                                                                :when (seq as)]
                                                                            [n as]))
                                               "why" (get fixed "why")
                                               "could-not-run" (vec (concat (get before "could-not-run") (get fixed "could-not-run")))))]
                     (spit-json! f (array-map "tasks" acc))
                     acc)))
               prior tasks)
        rows  (vals done)
        tests (mapcat #(vals (get % "fix")) rows)]
    (spit-json! f (array-map
                   "what" "scorer validation only: each bug's own tests run on the tree before its fix and on its fix. A test tells when it does not pass before and passes after. No contestant, no model."
                   "summary" (array-map "tasks" (count rows)
                                        "tasks-with-a-telling-test" (count (filter #(seq (get % "telling")) rows))
                                        "tasks-whose-fix-passes-every-test" (count (filter #(every? #{"pass"} (vals (get % "fix"))) rows))
                                        "tests" (count tests)
                                        "tests-passing-on-the-fix" (count (filter #{"pass"} tests))
                                        "tests-telling" (reduce + (map #(count (get % "telling")) rows))
                                        "future-absent-in-every-workspace" (every? #(get % "future-absent") rows))
                   "tasks" done))
    0))

;; ---------------------------------------------------------------- the draw and the board

(defn- draw!
  "A seeded draw of tasks: N ingests of a source (resolved, with an extraction to cite
  and a new page accepted) and N bugs whose JVM tests tell; written to bench/draws/."
  [{:keys [seed ingests bugs name]}]
  (let [seed (or seed 20261227)
        pick (fn [xs n salt] (let [l (java.util.ArrayList. ^java.util.Collection (vec (sort-by #(get % "id") xs)))]
                               (java.util.Collections/shuffle l (java.util.Random. (+ seed salt)))
                               (vec (take n l))))
        ing  (filter #(and (get % "resolved") (= "source" (get % "kind"))
                           (some (fn [d] (str/starts-with? d "source:")) (get % "documents"))
                           (seq (get-in % ["answer" "pages-new"])))
                     (read-manifest "ingests"))
        bug  (filter #(and (seq (telling (get % "id"))) (not (get % "wide")) (get % "one-chain")) (read-manifest "bugs"))
        out  (array-map "seed" seed
                        "how" "java.util.Collections/shuffle of the eligible tasks sorted by id, with java.util.Random(seed) for ingests and Random(seed+1) for bugs; the first N of each"
                        "eligible" {"ingests" (count ing) "bugs" (count bug)}
                        "ingests" (mapv #(get % "id") (pick ing (or ingests 10) 0))
                        "bugs" (mapv #(get % "id") (pick bug (or bugs 10) 1)))]
    (write-json! (str "draws/" (or name "first") ".json") out)
    (println (pyjson/indented (jsonable out)))
    0))

(defn- board-row
  "One stored run as the scoreboard holds it: its cost on both meters (from its
  requests, whenever it ran), why its budget stopped it, a bug's two verdicts with the
  classes of its telling tests, and the mode it was run in."
  [^java.io.File d]
  (when-let [run (read-json (io/file d "run.json"))]
    (let [sc   (read-json (io/file d "score.json"))
          reqs (or (read-json (io/file d "requests.json")) [])
          bug? (= "bug" (get run "family"))
          rev  (when bug? (review (get run "task")))
          budget (get run "budget")
          caps (fn [which] (replay/stopped (assoc budget "meter" which) reqs nil))]
      (array-map "task" (get run "task") "family" (get run "family")
                 "contestant" (get run "contestant") "label" (get run "label")
                 "kind" (if (= "stub" (get run "contestant")) "stub run (no model): machinery and scorer check only" "model run")
                 "model" (get run "model")
                 "mode" (when bug? (or (get run "mode") "report"))
                 "budget" (update budget "meter" #(or % "raw"))
                 "status" (get run "status") "cost" (get run "spent")
                 "meters" (replay/metering reqs)
                 "stop" (or (get run "stop") (replay/stopped budget reqs nil))
                 ;; (the same requests held to the same number on the other meter: what would have stopped the run)
                 "stop-on" (array-map "raw" (caps "raw") "charged" (caps "charged"))
                 "cap-reached" (boolean (or (get run "cap-reached")
                                            (some (fn [[spent cap]] (and (get-in run ["spent" spent]) (get budget cap)
                                                                         (>= (get-in run ["spent" spent]) (get budget cap))))
                                                  [["requests" "turns"] ["tokens" "tokens"] ["seconds" "seconds"]])))
                 "future-absent" (every? true? (vals (get-in run ["hidden" "absent"])))
                 "scores" (when sc (part-scores sc))
                 "solved" (get sc "solved")
                 "verdicts" (when bug?
                              (array-map "strict" (get sc "solved")
                                         "determined" (get sc "determined")))
                 "test-classes" (when rev
                                  (into (array-map) (for [[t m] (get rev "tests")]
                                                      [t (array-map "class" (get m "class")
                                                                    "result" (get-in sc ["tests" t])
                                                                    "determined-assertions" (count (filter #(= "a" (get % "class")) (get m "assertions")))
                                                                    "assertions-read" (count (get m "assertions")))])))
                 "score" (when sc (dissoc sc "assertions"))
                 "run" (.getPath d)))))

(defn- board-summary
  "The model runs of the board counted by family and contestant, with their
  denominators: what they spent on each meter, how many the same cap would have
  stopped on each, and a bug's two verdicts."
  [rows]
  (into (array-map)
        (for [[[family who] rs] (sort-by first (group-by (juxt #(get % "family") #(get % "contestant"))
                                                         (filter #(= "model run" (get % "kind")) rows)))
              :let [stop (fn [which why] (count (filter #(= why (get-in % ["stop-on" which "why"])) rs)))
                    det  (keep #(get-in % ["verdicts" "determined"]) rs)]]
          [(str family " / " who)
           (cond-> (array-map "runs" (count rs)
                              "requests" (reduce + (map #(get-in % ["meters" "requests"]) rs))
                              "raw" (reduce + (map #(get-in % ["meters" "raw"]) rs))
                              "charged" (reduce + (map #(get-in % ["meters" "charged"]) rs))
                              "kinds" (apply merge-with + (map #(get-in % ["meters" "kinds"]) rs))
                              "on-the-raw-meter" (array-map "cap reached" (stop "raw" "cap reached")
                                                            "one request larger than the cap" (stop "raw" "one request larger than the cap"))
                              "on-the-charged-meter" (array-map "cap reached" (stop "charged" "cap reached")
                                                                "one request larger than the cap" (stop "charged" "one request larger than the cap")))
             (= "bug" family)
             (assoc "solved-strict" (count (filter #(true? (get-in % ["verdicts" "strict"])) rs))
                    "decidable-from-the-report" (count (filter #(get % "decidable") det))
                    "solved-determined" (count (filter #(true? (get % "solved")) det))
                    "modes" (frequencies (map #(get % "mode") rs))))])))

(defn- board!
  "The scoreboard: every stored run with its score's parts, and the scorers' validation."
  [{:keys [out label]}]
  (let [rows (vec (for [^java.io.File d (sort (or (.listFiles (runs-dir)) []))
                        :let [row (board-row d)]
                        :when (and row (or (nil? label) (= label (get row "label"))))]
                    row))
        b (array-map "made" (str (java.time.Instant/now))
                     "note" "Each part of an ingest's score is reported apart; nothing adds them up. A bug has two verdicts: strict (every telling test of its fix passes) and determined (every telling assertion that the task's words determine passes; a task with none is not decidable from the report)."
                     "meters" (array-map "raw" "every token of every request's prompt and output, cached or not"
                                         "charged" "each kind of token by its weight, as a multiple of an uncached prompt token"
                                         "weights" replay/charge-weights)
                     "validation" (array-map "ingests" (dissoc (read-json (nss/file dir "validation-ingests.json")) "rows")
                                             "bugs" (get (read-json (nss/file dir "validation-bugs.json")) "summary"))
                     "manifests" (array-map "ingests" (get (read-json (nss/file dir "ingests.json")) "summary")
                                            "bugs" (get (read-json (nss/file dir "bugs.json")) "summary"))
                     "review" (when-let [r (read-json (nss/file dir "telling-tests-review.json"))] (get r "summary"))
                     "summary" (board-summary rows)
                     "runs" rows)
        f (io/file (or out (nss/file "scratch" "bench" "scoreboard.json")))]
    (spit-json! f b)
    (println (str f ": " (count rows) " run(s)"))
    0))

(def cli-spec
  "Structured CLI specification for `wiki bench`."
  (let [budget [{:long "--turns" :key :turns :arg "N" :type :long :doc "requests to the model at most (default 40)"}
                {:long "--tokens" :key :tokens :arg "N" :type :long :doc "tokens at most on the meter named (default 400000)"}
                {:long "--meter" :key :meter :arg "WHICH" :doc "the meter --tokens caps: raw (every token of every request's prompt and output, cached or not; the default) or charged (uncached prompt ×1, cache written ×1.25, cache read ×0.1, output ×5)"}
                {:long "--seconds" :key :seconds :arg "N" :type :long :doc "seconds on the clock at most (default 3600)"}]]
    {:doc "a benchmark from this knowledge base's history: logged ingests and fixed bug tickets replayed from the commit before, the frame harness against a plain agent"
     :subcommands
     [["manifest" {:doc "make the tasks from the history up to the cut: bench/ingests.json and bench/bugs.json (commits and paths only; no answer is copied)"
                   :positionals []
                   :options [{:long "--until" :key :until :arg "DAY" :doc "the last day of history read, YYYY-MM-DD (default: \"until\" of bench/config.json)"}
                             {:long "--tip" :key :tip :arg "REV" :doc "the line whose history is read (default HEAD)"}]}]
      ["run" {:doc "replay one task in a workspace that holds nothing after its commit, with one contestant under a budget, and score it; the run is kept under scratch/bench/runs/"
              :positionals [{:name "TASK" :required true :doc "a task's id (bench/ingests.json, bench/bugs.json)"}]
              :options (into [{:long "--contestant" :key :contestant :arg "WHO" :doc "stub (no model), plain (a plain agent) or harness (the frame harness); required"}
                              {:long "--model" :key :model :arg "ID" :doc "the model the contestant asks (a models.json id); required unless stub"}
                              {:long "--stub" :key :stub :arg "KIND" :doc "what the stub leaves: empty, reference (the accepted answer: a scorer check), damaged (the answer with errors planted in place) or thinned (the answer with one page left out)"}
                              {:long "--frames" :key :frames :arg "N" :type :long :doc "the harness: how many frames its entry tries (default 1)"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :doc "the harness: requests per slot at most (default 12)"}
                              {:long "--label" :key :label :arg "TEXT" :doc "a word added to the run's name"}
                              {:long "--with-failing-test" :key :with-failing-test :doc "a bug: add to the report the source of its telling tests as the fix's test files have them (never the fix); the run records the mode"}
                              {:long "--keep" :key :keep :doc "keep the workspace after scoring (a whole checkout; without, the run's diff, logs and score are what stays)"}
                              {:long "--lint" :key :lint :doc "an ingest: lint the base and the candidate by the tree's own linter, as the commit before the work has it (slow)"}
                              {:long "--suite" :key :suite :doc "a bug: also run the tree's own JVM suite"}]
                             budget)}]
      ["score" {:doc "score a stored run again (its workspace must still be there)"
                :positionals [{:name "RUN" :required true :doc "a run's directory name under scratch/bench/runs/"}]
                :options [{:long "--lint" :key :lint :doc "an ingest: lint the base and the candidate by the tree's own linter"}
                          {:long "--suite" :key :suite :doc "a bug: also run the tree's own JVM suite"}]}]
      ["rescore" {:doc "score stored runs again with no workspace and no model: the task's workspace made anew, the run's own diff applied to it; the earlier score is kept as score-first.json"
                  :positionals [{:name "RUN" :repeat true :doc "runs' directory names under scratch/bench/runs/ (none: every run of --label)"}]
                  :options [{:long "--lint" :key :lint :doc "an ingest: lint too, by the tree's own linter"}
                            {:long "--label" :key :label :arg "TEXT" :doc "every stored run with this label"}
                            {:long "--family" :key :family :arg "WHICH" :doc "with --label: only ingest or only bug runs"}]}]
      ["validate" {:doc "check the scorers on history itself, with no model: ingests — the accepted result and a copy with planted errors; bugs — each fix's tests before the fix and on it (which tests tell)"
                   :positionals [{:name "FAMILY" :required true :doc "ingests or bugs"}]
                   :options [{:long "--limit" :key :limit :arg "N" :type :long :doc "the first N tasks only"}
                             {:long "--task" :key :only :arg "ID" :repeat true :doc "this task only (repeatable)"}
                             {:long "--lint" :key :lint :doc "ingests: lint too, by each tree's own linter (slow)"}
                             {:long "--out" :key :out :arg "NAME" :doc "ingests: the file under bench/ to write (default validation-ingests.json)"}]}]
      ["draw" {:doc "a seeded draw of tasks for a round of runs, written to bench/draws/NAME.json"
               :positionals []
               :options [{:long "--seed" :key :seed :arg "N" :type :long :doc "the seed (default 20261227)"}
                         {:long "--ingests" :key :ingests :arg "N" :type :long :doc "how many ingests (default 10)"}
                         {:long "--bugs" :key :bugs :arg "N" :type :long :doc "how many bugs (default 10)"}
                         {:long "--name" :key :name :arg "NAME" :doc "the draw's name (default first)"}]}]
      ["board" {:doc "write the scoreboard from the stored runs and the validation: every run with each part of its score"
                :positionals []
                :options [{:long "--out" :key :out :arg "FILE" :doc "where to write it (default scratch/bench/scoreboard.json)"}
                          {:long "--label" :key :label :arg "TEXT" :doc "only the runs with this label"}]}]]}))

(defn run
  "wiki bench — see `cli-spec`."
  [args]
  (cli/handle!
   "bench" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "manifest" (manifest! opts)
       "run" (let [_ (when-not (:contestant opts) (cli/fail "say who runs it: --contestant stub, plain or harness"))
                   [rdir sc] (run-one! (task (first pos)) opts)
                   run (read-json (io/file rdir "run.json"))]
               ;; (a workspace is a whole checkout: kept only when asked; the run's diff, logs and score stay)
               (when-not (:keep opts) (drop-workspace! rdir))
               (println (str rdir))
               (println (str "status: " (get run "status") "; spent " (pyjson/default (jsonable (get run "spent")))))
               (println (pyjson/default (jsonable (if (contains? sc "solved")
                                                    (select-keys sc ["score" "solved" "tests"])
                                                    (part-scores sc)))))
               0)
       "rescore" (let [ds (if (seq pos)
                            (map #(io/file (runs-dir) %) pos)
                            (for [^java.io.File d (sort (or (.listFiles (runs-dir)) []))
                                  :let [r (read-json (io/file d "run.json"))]
                                  :when (and r (:label opts) (= (:label opts) (get r "label"))
                                             (or (nil? (:family opts)) (= (:family opts) (get r "family"))))]
                              d))]
                   (when (empty? ds) (cli/fail "name the runs to score again, or --label"))
                   (doseq [^java.io.File d ds]
                     (let [sc (try (rescore! d {:lint? (:lint opts)}) (catch clojure.lang.ExceptionInfo e {"failed" (ex-message e)}))]
                       (println (.getName d)
                                (pyjson/default (jsonable (cond (contains? sc "failed") sc
                                                                (contains? sc "solved") (select-keys sc ["solved" "determined" "tests"])
                                                                :else (part-scores sc)))))))
                   0)
       "score" (do (println (pyjson/indented (jsonable (score-run! (io/file (runs-dir) (first pos)) {:lint? (:lint opts) :suite? (:suite opts)})))) 0)
       "validate" (case (first pos)
                    "ingests" (validate-ingests! opts)
                    "bugs" (validate-bugs! opts)
                    (cli/fail "validate ingests, or validate bugs"))
       "draw" (draw! opts)
       "board" (board! opts)))))
