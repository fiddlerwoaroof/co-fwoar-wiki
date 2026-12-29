(ns wiki.frame-cleanup
  "`frame cleanup WORLD`: what a session did by hand after applying a world, as one
  script ([[frame-store-harness-for-llm-agents]], ticket:a029553b; [[facts#a993e3fc]]).
  Once `frame write WORLD --apply` has written what the world proposed, cleanup does,
  in this order:

     1 fact         the request that started the run, recorded as a fact (one given,
                    one already recording it, else the task's words appended)
     2 applied      :frame/applied staged on the world: what was applied and what was
                    not, and the post-apply checks — generated, not judged
     3 transaction  the stage committed as the next graph/llm file, citing the fact,
                    its basis each page written or edited
     4 index        the graph applied (not by the server) and read, index.md and the
                    search index written again
     5 checks       the world's post-apply validators run again and recorded, filed as
                    a transaction of their own where they say anything new
     6 fixtures     whether the WikiKit fixtures are due: said, never written (they are
                    the code tree's, and written by the test alias)
     7 lint         check-links; a problem in the run's own work stops cleanup, the rest
                    is reported
     8 embeddings   the run's pages and sources embedded again, after checking the
                    server serves the model the index was made with and that a document
                    re-embedded keeps its vector (cosine above 0.95); one build at a time
     9 log          the log's entry: the fact, the pages, the transactions
    10 commit       the run's own files (its pages, sources, graph/llm files, review
                    items; raw/ never) in one commit, by wiki.edit/git-commit! — plumbing,
                    never the index or the worktree, merged into a HEAD that moved
                    ([[facts#051fbeed]])
    11 shared       facts/, log/, index.md, embeddings/, graph/summaries/ whole, in a
                    commit of their own
    12 queue        an item of the ingest queue a session took by hand for the run's
                    data, or one of the old queue naming the world, done; an upload a
                    task run took is done by this cleanup's own record (its state is
                    its run's, [[facts#605e8b97]]); none is fine

  What it comes to is recorded as it goes (wiki.cleanups): where a view of the world, or
  of the upload its run took, reads it after this process has gone — done, or stopped
  and why.

  Each step looks first at whether it is done, so a step is safe to run again and a
  second cleanup of the same world does nothing. A step that fails stops cleanup; what
  came before it stays done. Nothing is written that a session would have to undo:
  before the first step it is checked that something of the world was applied and that
  no page the run edited has changes it did not make. What else is staged is left staged:
  the run's statements alone are filed (facts#000bbd4e). `--dry-run` says what each step would do and writes nothing.

  It is the script `cleanup-run` (wiki.plugin/script!): a frame that names it has the
  authority to run it ([[facts#87706098]]), and POST /api/frame-cleanup runs it in the
  background for the command `frame-cleanup` (wiki.server)."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.catalog :as catalog]
            [wiki.cleanups :as cleanups]
            [wiki.edit :as edit]
            [wiki.embed :as e]
            [wiki.embeddings :as embeddings]
            [wiki.frame :as frame]
            [wiki.frame-proposals :as proposals]
            [wiki.frame-upgrade :as upgrade]
            [wiki.frame-write :as frame-write]
            [wiki.graph.pipeline :as pipeline]
            [wiki.graph.present :as present]
            [wiki.graph.stage :as stage]
            [wiki.graph.store :as store]
            [wiki.index :as index]
            [wiki.ingest :as ingest]
            [wiki.journal :as journal]
            [wiki.lint :as lint]
            [wiki.namespaces :as nss]
            [wiki.npy :as npy]
            [wiki.plugin :as plugin]
            [wiki.review :as review])
  (:import (java.io File StringWriter)
           (java.nio.channels FileChannel)
           (java.nio.file OpenOption StandardOpenOption)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

;; ------------------------------------------------------------------ git, read only

(defn- git
  "Run git at the root -> [exit output]."
  [& args]
  (try
    (let [p   (.start (doto (ProcessBuilder. ^java.util.List (vec (cons "git" args)))
                        (.directory (io/file nss/*root*))
                        (.redirectErrorStream true)))
          out (slurp (.getInputStream p))]
      [(.waitFor p) out])
    (catch java.io.IOException ex [1 (ex-message ex)])))

(defn- dirty
  "The paths among `rels` (files or directories) that differ from HEAD or are untracked:
  #{rel} of the files themselves."
  [rels]
  (if (empty? rels)
    #{}
    (let [[rc out] (apply git "status" "--porcelain=v1" "-z" "--untracked-files=all" "--" rels)]
      (if-not (zero? rc)
        #{}
        (set (for [entry (str/split out #"\u0000") :when (> (count entry) 3)] (subs entry 3)))))))

(defn- at-head "A file's text as HEAD has it, or nil." [rel]
  (let [[rc out] (git "show" (str "HEAD:" rel))] (when (zero? rc) out)))

;; ------------------------------------------------------------------ the run

(defn- parse [v]
  (if (string? v)
    (let [t (str/trim v)]
      (if (or (str/starts-with? t "[") (str/starts-with? t "{"))
        (try (json/read-str t) (catch Exception _ v))
        v))
    v))

(defn- items-of [v] (let [v (parse v)] (cond (sequential? v) (vec v) (map? v) [v] :else [])))

(defn- rel-of "A file's path under the root." [f]
  (let [root (.getCanonicalPath (io/file nss/*root*)) p (.getCanonicalPath (io/file f))]
    (when (str/starts-with? p (str root "/")) (subs p (inc (count root))))))

(defn- one-line [s] (str/join " " (re-seq #"(?U)\S+" (str s))))

(defn applied-text-of
  "What the world says applying came to (:frame/applied), in the graph or staged, or nil."
  [db world]
  (or (some #(when (and (map? %) (= world (get % ":node/ref"))) (get % ":frame/applied")) (stage/items))
      (when db (d/q '[:find ?a . :in $ ?w :where [?e :node/ref ?w] [?e :frame/applied ?a]] db world))))

(defn- chain
  "The world's stereotype and its prototypes, nearest first."
  [db st-ref]
  (loop [r st-ref out []]
    (if (or (nil? r) (some #{r} out)) out
        (recur (get (frame/frame-map db r) "prototype") (conj out r)))))

(def ^:private ops-by-stereotype
  "The log's op for a run, by a stereotype in the chain of the world's."
  [["frame:query-wiki" "query"] ["frame:lint-wiki" "lint"] ["frame:document-tooling-change" "schema"]])

(defn- edits-state
  "The edits with their :state: :applied where the page holds the new text (and not the old,
  unless the new holds it), or where a later edit of the same page that is applied has
  changed the new text again (edits of one page apply in order: an edit's text may be
  the next one's to replace); else :not-applied. Their :disk is dropped."
  [edits]
  (let [held (fn [{:keys [disk old new]}]
               (boolean (and disk (seq new) (str/includes? disk new)
                             (or (not (str/includes? disk old)) (str/includes? new old)))))]
    (loop [todo (reverse edits) later [] out ()]
      (if-let [e (first todo)]
        (let [ok (or (:done? e) (held e)
                     (boolean (some #(and (= (:rel %) (:rel e)) (:ok %) (seq (:new e)) (str/includes? (:new e) (:old %))) later)))]
          (recur (rest todo) (conj later (assoc e :ok ok))
                 (conj out (-> e (assoc :state (if ok :applied :not-applied)) (dissoc :disk :done?)))))
        (vec out)))))

(defn the-run
  "What cleanup knows of the world `world` in `db`: {:world :task (task:<id>) :id :text
  :data [ref] :stereotype :op :pages :edits :graph :reviews}, each proposal as the
  working tree has it now. A page is :written (its file is there, the run's: not in HEAD,
  changed from it, or the world's proposal as it is) or :not-written; an edit :applied
  (its page holds the new text) or :not-applied; an addition is among the edits
  (:addition? true, its :markdown and :under), applied where its page holds its
  paragraphs. A page or an edit corrected by the
  session after it was written is the run's still."
  [db world]
  ;; (the world as its plan took it — its verification's corrections in its text — for
  ;; that is what applying wrote; and an edit the recorded plan says was done is applied)
  (let [fr   (or (frame-write/as-planned db world) (fail "no world's frame '" world "' in the graph"))
        done (set (keep #(when (= "done" (:outcome %)) (:id %)) (frame-write/recorded db world)))
        _    (when-not (= "instance" (get fr "kind")) (fail world " is a stereotype, not a world's frame"))
        [task text] (or (first (d/q '[:find ?t ?x :in $ ?w :where [?e :node/ref ?w] [?e :frame/task ?te] [?te :node/ref ?t]
                                      [(get-else $ ?te :task/text "") ?x]] db world))
                        (fail world " has no task"))
        data (vec (sort (map first (d/q '[:find ?d :in $ ?t :where [?te :node/ref ?t] [?te :task/data ?de] [?de :node/ref ?d]] db task))))
        st   (get fr "prototype")
        ch   (set (chain db st))
        by   (group-by #(get % "makes") (filter #(and (get % "makes") (some? (get % "value"))) (get fr "slots")))
        its  (fn [kind] (mapcat #(items-of (get % "value")) (get by kind)))
        said (some? (applied-text-of db world))
        pages (vec (for [{:strs [ref markdown]} (its "page") :when (seq (str ref))
                         :let [ref (proposals/strip-ref ref) f (nss/file "wiki" (str ref ".md")) rel (str "wiki/" ref ".md")
                               disk (proposals/on-disk f) head (when disk (at-head rel))
                               want (let [m (str markdown)] (if (str/ends-with? m "\n") m (str m "\n")))]]
                     {:ref ref :rel rel
                      :state (cond (nil? disk) :not-written
                                   (or (nil? head) (not= head disk) (= disk want) said) :written
                                   :else :not-written)
                      :as-proposed? (= disk want)}))
        edits (edits-state (vec (for [s (get by "edit")
                                      [i {:strs [ref old new]}] (map-indexed vector (items-of (get s "value")))
                                      :when (seq (str ref))
                                      :let [ref (proposals/strip-ref ref) f (proposals/page-file ref)
                                            disk (proposals/on-disk f) old (str old) new (str new)
                                            id (str (get s "name") "#" (inc i))]]
                                  {:ref ref :rel (when f (rel-of f)) :old old :new new :disk disk :id id
                                   :done? (contains? done id)})))
        ;; an addition (wiki.frame-write/added) is an edit of the page it adds to: applied
        ;; where the plan says it was done or the page holds its paragraphs
        adds  (vec (for [s (get by "addition")
                         [i {:strs [ref markdown under]}] (map-indexed vector (items-of (get s "value")))
                         :when (seq (str ref))
                         :let [ref (proposals/strip-ref ref) f (proposals/page-file ref)
                               disk (proposals/on-disk f) md (str/trim (str markdown))
                               id (str (get s "name") "#" (inc i))]]
                     {:ref ref :rel (when f (rel-of f)) :markdown md :under under :id id :addition? true
                      :state (if (or (contains? done id) (and disk (seq md) (str/includes? disk md))) :applied :not-applied)}))
        edits (into edits adds)
        graph (vec (distinct (for [it (its "graph") :when (map? it) :let [r (proposals/strip-ref (get it "ref"))] :when (seq r)] r)))
        reviews (vec (for [{:strs [question]} (its "review") :when (not (str/blank? (str question)))
                           :let [id (review/item-id (one-line question)) rel (str "graph/review/" id ".json")]]
                       {:id id :rel rel :filed? (.isFile (nss/file rel))}))]
    {:world world :task task :id (subs task (count "task:")) :text text :data data
     :stereotype st :op (or (some (fn [[s op]] (when (ch s) op)) ops-by-stereotype) "ingest")
     :pages pages :edits edits :graph graph :reviews reviews}))

(defn- written-refs "The pages the run wrote or edited, in order." [{:keys [pages edits]}]
  (vec (distinct (concat (map :ref (filter #(= :written (:state %)) pages))
                         (map :ref (filter #(= :applied (:state %)) edits))))))

(defn- run-ref?
  "Is `ref` the run's: its task, a frame of its task (a world, a slot, an item, a
  result), or a page or a judgment it proposed?"
  [{:keys [id pages edits graph]} ref]
  (and (string? ref)
       (or (= ref (str "task:" id)) (str/starts-with? ref (str "frame:task-" id "/"))
           (contains? (set (concat (map :ref pages) (map :ref edits) graph)) ref))))

(defn- subject-of [item]
  (cond (map? item) (get item ":node/ref")
        (and (sequential? item) (sequential? (second item)) (= ":node/ref" (first (second item)))) (second (second item))))

(defn- run-item?
  "-> a predicate: is a staged item the run's (its subject one of the run's refs)? What else
  is staged is another's, and cleanup leaves it staged (facts#000bbd4e)."
  [run]
  (fn [item] (run-ref? run (subject-of item))))

(defn- run-sources
  "The sources the run's pages cite, or its task names, that are not in HEAD as they
  are: an extraction made for the run (sources/ is write-once)."
  [run]
  (let [cited (for [r (written-refs run)
                    :let [s (proposals/on-disk (nss/file "wiki" (str r ".md")))] :when s
                    c (:cites (pipeline/page-refs s r))]
                c)
        rels  (distinct (for [r (concat cited (:data run)) :when (str/starts-with? (str r) "source:")]
                          (str "sources/" (subs r (count "source:")))))]
    (vec (filter (dirty (vec (filter #(.isFile (nss/file %)) rels))) rels))))

(defn- mentions-run? [run rel]
  (let [s (proposals/on-disk (nss/file rel))]
    (and s (or (str/includes? s (str "\"task:" (:id run) "\"")) (str/includes? s (str "frame:task-" (:id run) "/"))))))

(defn run-files
  "The run's own files that are not in HEAD as they are: its pages written and edited, its
  sources, the graph/llm files and review items that name it or that it filed. Never a
  file of raw/ (an upload is committed as it is filed)."
  [run]
  (let [ds    (dirty ["wiki" "graph/llm" "graph/review"])
        pages (for [r (written-refs run) :let [p (first (keep #(when (= r (:ref %)) (:rel %)) (concat (:pages run) (:edits run))))]
                    :when (and p (ds p))] p)
        llm   (filter #(and (str/starts-with? % "graph/llm/") (mentions-run? run %)) ds)
        revs  (concat (filter ds (map :rel (:reviews run)))
                      (filter #(and (str/starts-with? % "graph/review/") (mentions-run? run %)) ds))]
    (vec (distinct (remove #(str/starts-with? % "raw/") (concat pages (run-sources run) (sort llm) (sort revs)))))))

(def shared-paths
  "What every session writes, committed whole in a commit of its own (AGENTS.md)."
  ["facts" "log" "index.md" "embeddings" "graph/summaries"])

(defn replayed
  "A page's text `head` with the run's applied edits of it (`edits`, in the plan's order)
  made again as `frame write` made them (wiki.frame-write/edited: each to what the ones
  before made, its old text there exactly once; an addition as wiki.frame-write/added
  makes one); an edit that would be refused leaves the text as it is."
  [head edits]
  (reduce (fn [t {:keys [old new addition? markdown under]}]
            (or (if addition? (:text (frame-write/added t markdown under)) (frame-write/edited t old new)) t))
          head edits))

(defn unaccounted
  "The first change of `disk` from `expected` (a page's text as the run's edits would make
  it), as a line each side -> {:line n :expected text :found text}, or nil where they are
  the same."
  [expected disk]
  (let [as (str/split-lines (str expected)) bs (str/split-lines (str disk))
        n  (or (first (keep-indexed (fn [i [a b]] (when (not= a b) i)) (map vector as bs)))
               (when (not= (count as) (count bs)) (min (count as) (count bs))))]
    (when (and n (not= expected disk))
      {:line (inc n) :expected (get as n "") :found (get bs n "")})))

(defn foreign-changes
  "The pages the run edited that hold changes besides its edits, each with the first such
  change (`unaccounted`): [[rel change]]. Compared with HEAD's text with the run's edits
  made again (`replayed`): a page not changed from HEAD has nothing to say."
  [{:keys [edits]}]
  (vec (for [[rel es] (group-by :rel (filter #(and (:rel %) (= :applied (:state %))) edits))
             :let [disk (proposals/on-disk (nss/file rel)) head (at-head rel)]
             :when (and disk head (not= disk head))
             :let [want (replayed head es)]
             :when (not= disk want)]
         [rel (unaccounted want disk)])))

(defn foreign-edits
  "The pages the run edited that hold changes besides its edits: [rel] (`foreign-changes`)."
  [run]
  (mapv first (foreign-changes run)))

;; ------------------------------------------------------------------ the fact

(defn statement
  "The request that started the run, as cleanup records it when none is given: the task's
  words, and what it is about."
  [{:keys [text data]}]
  (str text (when (seq data) (str " (data: " (str/join ", " data) ")"))))

(defn- facts-lines []
  (for [rel (nss/journal-files "facts")
        ln (str/split-lines (slurp (nss/file rel)))
        :let [[_ id prompt] (re-matches #"([0-9a-f]+) \S+?: (.*)" ln)] :when id]
    [id prompt]))

(defn find-fact
  "A fact that records the run's request already: its words, or a command that quotes the
  task's text -> its id, or nil."
  [run]
  (let [want (journal/protect (one-line (statement run)))
        quoted (str "\"" (journal/protect (one-line (:text run))) "\"")]
    (some (fn [[id p]] (when (or (= p want) (str/includes? p quoted)) id)) (facts-lines))))

(defn- fact-exists? [id] (some #(= id (first %)) (facts-lines)))

;; ------------------------------------------------------------------ what applying came to

(def applied-head "How what applying came to begins where cleanup generated it." "Applied, as frame cleanup found it (generated, not judged): ")

(defn applied-part
  "Of a generated :frame/applied (`applied-text`'s), what it says was applied — its post-apply
  checks and the judgments left out (those are said as staged, and the transaction step
  files them): what tells whether it still says what the knowledge base holds."
  [text]
  (let [t (str text) i (str/index-of t ". Post-apply checks:") t (if i (subs t 0 i) t)]
    (str/join "; " (remove #(str/starts-with? % "judgments: ") (str/split t #"; ")))))

(defn applied-text
  "What applying came to, generated: what of the world's proposals the knowledge base now
  holds and what it does not, and its post-apply checks' outcomes (`results`)."
  [run staged-refs results]
  (let [{:keys [pages edits graph reviews]} run
        refs  (fn [xs] (str/join ", " (distinct (map :ref xs))))
        w     (filter #(= :written (:state %)) pages)
        nw    (remove #(= :written (:state %)) pages)
        a     (filter #(= :applied (:state %)) edits)
        na    (remove #(= :applied (:state %)) edits)
        g     (filter staged-refs graph)
        f     (filter :filed? reviews)
        by    (group-by #(get % "outcome") results)
        part  (fn [label xs] (when (seq xs) (str label xs)))]
    (str applied-head
         (str/join "; " (remove nil? [(part "pages written: " (refs w))
                                      (when (some (complement :as-proposed?) w)
                                        (str "corrected after writing: " (refs (remove :as-proposed? w))))
                                      (part "edits made: " (when (seq a) (str (count a) " (" (refs a) ")")))
                                      (when (seq graph) (str "judgments: " (count g) " of " (count graph) " in the graph"))
                                      (when (seq reviews) (str "review items filed: " (count f) " of " (count reviews)))]))
         (when (or (seq nw) (seq na))
           (str ". Not applied: " (str/join "; " (remove nil? [(part "pages " (refs nw)) (part "edits of " (refs na))]))))
         ". Post-apply checks: "
         (if (empty? results) "none"
             (str/join ", " (for [o ["holds" "violated" "n/a" "error"] :let [rs (get by o)] :when (seq rs)]
                            (str (count rs) " " o (when (#{"violated" "error"} o)
                                                    (str " (" (str/join ", " (map #(get % "name") rs)) ")"))))))
         ".")))

;; ------------------------------------------------------------------ graph and index

(defn- reading [apply?]
  (or (:db (present/ensure! {:apply? apply? :quiet? true})) (store/load-db)))

(defn rebuild-index!
  "What `wiki build-index` does: the graph made the present (applied to the store unless
  `apply?` is false — the server lays over, never applies), index.md written from it, the
  search index where the graph or index.md changed, or it is missing. -> {:changed?
  (whether index.md or the search index now say anything else) :n documents indexed}."
  [apply?]
  (let [r       (present/ensure! {:apply? apply? :quiet? true})
        db      (or (:db r) (store/load-db))
        synced? (boolean (and db (catalog/sync! db)))
        db      (if synced? (do (present/ensure! {:apply? false :quiet? true}) (store/load-db)) db)]
    (when-not db (fail "no graph snapshot"))
    (if (or r synced? (not (.isFile (nss/file "search-index.json"))))
      (let [f (nss/file "search-index.json")
            before (when (.isFile f) (slurp f))
            n (index/build! db)]
        {:changed? (or synced? (not= before (slurp f))) :n n})
      {:changed? false})))

(defn- lookup? [v] (and (sequential? v) (= 2 (count v)) (= ":node/ref" (first v))))

(defn- holds?
  "Does the graph hold the datom [e k v] already (v a value, a lookup, or values)?"
  [db e k v]
  (let [a (keyword (subs k 1))
        one (fn [v] (let [v (if (lookup? v) (d/entid db [:node/ref (second v)]) v)]
                      (and (some? v) (some? (d/q '[:find ?e . :in $ ?e ?a ?v :where [?e ?a ?v]] db e a v)))))]
    (if (and (sequential? v) (not (lookup? v))) (every? one v) (one v))))

(defn said-already?
  "Does the graph hold everything this tx-data item says?"
  [db m]
  (boolean (when-let [e (and (map? m) (d/entid db [:node/ref (get m ":node/ref")]))]
             (every? (fn [[k v]] (or (= k ":node/ref") (holds? db e k v))) m))))

;; ------------------------------------------------------------------ embeddings

(def min-cosine "A document embedded again under the same model keeps its vector this closely." 0.95)

(defn served-models
  "The models the embedding server says it serves (GET /v1/models: each's id and aliases)."
  []
  (let [r (.send (java.net.http.HttpClient/newHttpClient)
                 (.build (doto (java.net.http.HttpRequest/newBuilder (java.net.URI/create (str (e/api-base) "/v1/models")))
                           (.timeout (java.time.Duration/ofSeconds 10))))
                 (java.net.http.HttpResponse$BodyHandlers/ofString))
        j (json/read-str (.body ^java.net.http.HttpResponse r))]
    (vec (distinct (concat (for [m (get j "data")] (get m "id"))
                           (mapcat #(get % "aliases") (get j "data"))
                           (for [m (get j "models")] (get m "model")))))))

(defn- vectors "path -> [hash doc-vector] of the index as it is (its documents' vectors only)." []
  (let [m (nss/file "embeddings" "manifest.json") v (nss/file "embeddings" "doc.npy")]
    (when (and (.isFile m) (.isFile v))
      (let [docs (npy/load-matrix v)]
        (into {} (map-indexed (fn [i dd] [(get dd "path") [(get dd "hash") (npy/row docs i)]])
                              (get (json/read-str (slurp m)) "docs")))))))

(defn- cosine [^floats a ^floats b]
  (let [n (min (alength a) (alength b))]
    (loop [i 0 s 0.0] (if (< i n) (recur (inc i) (+ s (* (aget a i) (aget b i)))) s))))

(def ^:private embed-monitor (Object.))

(defn- with-embed-lock
  "Run `f` holding the knowledge base's cleanup embedding lock (one build at a time across
  cleanups), or fail at once where another holds it."
  [f]
  (locking embed-monitor
    (let [[rc out] (git "rev-parse" "--git-path" "wiki-embeddings.lock")
          lock (if (zero? rc) (let [p (str/trim out)] (if (.isAbsolute (io/file p)) (io/file p) (io/file nss/*root* p)))
                   (nss/file "graph" "embeddings.lock"))]
      (io/make-parents lock)
      (with-open [ch (FileChannel/open (.toPath ^File lock) (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
        (if-let [l (.tryLock ch)]
          (try (f) (finally (.release l)))
          (fail "another cleanup is building the embeddings: one build at a time"))))))

(defn- quietly [f] (binding [*out* (StringWriter.)] (f)))

(defn embed-run!
  "Embed the documents `paths` again where they changed, after checking the model: the
  server must serve the one the index is made with, and a document embedded again keeps
  its vector (above `min-cosine`). On a failed check the index is put back as it was.
  -> text saying what was done."
  [paths]
  (let [docs    (embeddings/gather)
        now     (into {} (for [{:keys [path text]} docs] [path (e/content-hash text)]))
        before  (vectors)
        changed (vec (filter #(and (now %) (not= (now %) (first (get before %)))) paths))
        expect  (e/model)]
    (if (empty? changed)
      {:status :skipped :said (str "the index holds " (count paths) " document(s) of the run as they are")}
      (let [served (served-models)]
        (when-not (some #{expect} served)
          (fail "the embedding server serves " (str/join ", " served) ", not " expect ": nothing embedded"))
        (with-embed-lock
          (fn []
            (let [files  (for [n ["manifest.json" "doc.npy" "chunks.npy"] :let [f (nss/file "embeddings" n)] :when (.isFile f)] f)
                  saved  (into {} (for [^File f files] [f (java.nio.file.Files/readAllBytes (.toPath f))]))
                  restore! #(doseq [[^File f bs] saved] (java.nio.file.Files/write (.toPath f) ^bytes bs (make-array OpenOption 0)))
                  probe  (first (for [[p [h]] (sort-by key before)
                                      :when (and (not (some #{p} paths)) (= h (now p)) (str/starts-with? p "wiki/"))] p))]
              (try
                (when probe (quietly #(embeddings/build! ["--rebuild" probe])))
                (let [after1 (vectors)
                      pc     (when probe (cosine (second (get before probe)) (second (get after1 probe))))]
                  (when (and pc (< pc min-cosine))
                    (fail "the model serves other vectors: " probe ", unchanged, re-embedded at cosine "
                          (format "%.4f" pc) " (below " min-cosine "); the index is as it was"))
                  (quietly #(embeddings/build! changed))
                  (let [after (vectors)
                        drift (for [p changed :let [[_ old] (get before p) [_ new] (get after p)] :when (and old new)
                                    :let [c (cosine old new)] :when (< c min-cosine)]
                                (str p " (" (format "%.4f" c) ")"))]
                    {:status (if (seq drift) :warn :done)
                     :said (str "embedded " (count changed) " document(s) again (" (str/join ", " changed) ") under " expect
                                (if pc (str "; " probe ", unchanged, re-embedded at cosine " (format "%.4f" pc)) "; no unchanged document to compare")
                                (when (seq drift) (str "; edited past " min-cosine " of their old vector: " (str/join ", " drift))))}))
                (catch Throwable t (restore!) (throw t))))))))))

;; ------------------------------------------------------------------ the steps

(defn- tx-slug [run suffix] (str "task-" (:id run) suffix))

(defn- lint-lines-of
  "The lines of check-links about the run's work: naming one of its files or pages."
  [run files lines]
  (let [refs (written-refs run)
        word (fn [ln r] (re-find (re-pattern (str "(?<![\\w-])" (java.util.regex.Pattern/quote r) "(?![\\w-])")) ln))]
    (filter (fn [ln] (or (some #(str/includes? ln %) files) (some #(word ln %) refs))) lines)))

(defn- marker [run] (str "(frame cleanup of " (:world run) ")"))

(defn- logged? [run]
  (some #(str/includes? (slurp (nss/file %)) (marker run)) (nss/journal-files "log")))

(defn- commit-step [rels message dry?]
  (cond
    (empty? rels) {:status :skipped :said "nothing to commit"}
    dry? {:status :would :said (str "commit " (count rels) " path(s): " (str/join ", " rels))}
    (not (edit/git-repo?)) {:status :fail :said "not a git repository"}
    :else (let [[ok detail] (edit/git-commit! rels message)]
            (cond ok {:status :done :said (str "committed " (subs detail 0 (min 8 (count detail))) ": " (str/join ", " rels))}
                  (= "nothing to commit" detail) {:status :skipped :said "nothing to commit: HEAD has them as they are"}
                  :else {:status :fail :said detail}))))

(def queue-world-field
  "The field of an ingest queue request of the old queue that names the chosen world of a
  finished run, put there to await integration ([[facts#cfb3884a]]; no longer written: an
  upload's state is its run's, facts#605e8b97): the one place it is named here."
  "world")

(def steps
  "The steps, in order: [name what-it-does]."
  [["fact" "the request that started the run, as a fact"]
   ["applied" "what applying came to, staged on the world (:frame/applied)"]
   ["transaction" "the stage committed as a graph/llm transaction"]
   ["index" "the graph read, index.md and the search index written"]
   ["checks" "the post-apply validators recorded"]
   ["fixtures" "whether the WikiKit fixtures are due"]
   ["lint" "check-links"]
   ["embeddings" "the run's pages and sources embedded"]
   ["log" "the log's entry"]
   ["commit" "the run's own files committed"]
   ["shared" "the shared files committed"]
   ["queue" "the ingest queue's item for the run done"]])

(defn- step!
  "Do step `name` -> {:status :done|:skipped|:would|:warn|:fail :said text} (and what later
  steps need, in :ctx)."
  [name {:keys [world dry? apply? ctx] :as opts}]
  (let [db  (store/load-db)
        run (the-run db world)
        fact (:fact @ctx)]
    (case name
      "fact"
      (let [given (some-> (:fact opts) (str/replace #"^\[\[|\]\]$" "") (str/replace #"^facts#" ""))]
        (cond
          given (if (fact-exists? given)
                  (do (swap! ctx assoc :fact given) {:status :skipped :said (str "facts#" given ", as given")})
                  {:status :fail :said (str "no fact " given " in facts/")})
          (find-fact run) (let [id (find-fact run)]
                            (swap! ctx assoc :fact id)
                            {:status :skipped :said (str "facts#" id " records it already")})
          dry? {:status :would :said (str "record the fact: " (statement run))}
          :else (let [id (journal/append-fact! (statement run))]
                  (swap! ctx assoc :fact id)
                  {:status :done :said (str "recorded facts#" id ": " (statement run))})))

      "applied"
      ;; (said already — unless what was generated no longer says what the knowledge base
      ;; holds of the world: a world resumed after part of its plan was applied, the rest
      ;; applied since, is said again; what a session wrote by hand stands)
      (let [said (applied-text-of db world)
            gen? (and said (str/starts-with? said applied-head))
            now  (when (or (nil? said) gen?) (applied-part (applied-text run (set (keep subject-of (stage/items))) [])))]
        (if (and said (or (not gen?) (= now (applied-part said))))
          {:status :skipped :said (str world " says what applying came to already")}
          (let [rd   (if dry? db (frame-write/after-write))
                rs   (frame/applied-checks rd world)
                text (applied-text run (set (keep subject-of (stage/items))) rs)]
            (if dry?
              {:status :would :said (str "stage on " world ": " text)}
              (do (stage/add! [(array-map ":node/ref" world ":frame/applied" text)] {:cites (when fact [(str "facts#" fact)])})
                  {:status :done :said (str (when said "said again, the rest of its plan applied since: ") text)})))))

      "transaction"
      ;; only the run's own statements: what else is staged stays (facts#000bbd4e)
      (let [xs (filter (run-item? run) (stage/items))]
        (cond
          (empty? xs) {:status :skipped :said "nothing is staged"}
          dry? {:status :would :said (str "file the run's " (count xs) " staged item(s) as graph/llm, citing facts#" (or fact "?")
                                         ", its basis " (str/join ", " (written-refs run)))}
          :else (let [rel (stage/commit! {:label (str (:op run) ": " (one-line (:text run)) " (" (:task run) "), applied through the frame harness")
                                          :slug (tx-slug run "-applied") :cites [(str "facts#" fact)]
                                          :basis (written-refs run) :only (run-item? run)})]
                  (swap! ctx update :txs (fnil conj []) rel)
                  {:status :done :said (str "committed the run's staged statements as " rel)})))

      "index"
      (if dry?
        {:status :would :said "apply the graph, write index.md and the search index"}
        (let [{:keys [changed? n]} (rebuild-index! apply?)]
          (if changed?
            {:status :done :said (str "the graph read, index.md written; indexed " n " document(s)")}
            {:status :skipped :said "the graph, index.md and the search index are current"})))

      "checks"
      (let [{rs :results} (upgrade/check-in-time db world {:when "applied" :now? true})
            tx  (upgrade/check-tx db world rs nil)
            new (vec (remove #(said-already? db %) tx))]
        (cond
          (empty? rs) {:status :skipped :said "no validator of the world's stereotype is run once it is applied"}
          (empty? new) {:status :skipped :said (str (count rs) " result(s), as the graph has them")}
          dry? {:status :would :said (str "record " (count new) " result(s) and file them")}
          (some (run-item? run) (stage/items)) {:status :fail :said "something of the run was staged since the transaction"}
          :else (do (stage/add! new)
                    (let [rel (stage/commit! {:label (str (one-line (:text run)) " (" (:task run) "): the applied checks, recorded in cleanup")
                                              :slug (tx-slug run "-checked") :cites [(str "facts#" fact)] :basis []
                                              :only (let [mine (set new)] #(contains? mine %))})]
                      (swap! ctx update :txs (fnil conj []) rel)
                      (reading apply?)
                      {:status :done :said (str (count new) " result(s) recorded in " rel ": "
                                                (str/join ", " (for [[o n] (frequencies (map #(get % "outcome") rs))] (str n " " o))))}))))

      "fixtures"
      (if-let [due (seq (lint/stale-fixtures))]
        {:status :warn :said (str (first due) " — cleanup does not write them: they are the code tree's; the session writes"
                                  " them (clojure -M:test -m wiki.native-fixtures) and commits them with code")}
        {:status :skipped :said "not due"})

      "lint"
      (do (when-not dry? (reading apply?))
          (let [{:keys [lines]} (lint/check)
                mine (lint-lines-of run (run-files run) lines)
                others (remove (set mine) lines)]
            (cond
              dry? {:status :would :said (str "check-links (now: " (count lines) " line(s), " (count mine) " of them in the run's work)")}
              (seq mine) {:status :fail :said (str (count mine) " problem(s) in the run's work: " (str/join "; " mine))}
              (seq others) {:status :warn :said (str "nothing in the run's work; elsewhere " (count others) " line(s): "
                                                     (str/join "; " (take 8 others)) (when (> (count others) 8) "; …"))}
              :else {:status :done :said "ok"})))

      "embeddings"
      (let [paths (vec (concat (for [r (written-refs run)] (str "wiki/" r ".md")) (run-sources run)))]
        (cond (empty? paths) {:status :skipped :said "the run wrote no page"}
              (not (e/server?)) {:status :skipped :said "no embedding server is named (EMBED_API_BASE, or \"embed\" in models.json)"}
              dry? {:status :would :said (str "embed again where changed: " (str/join ", " paths))}
              :else (embed-run! paths)))

      "log"
      (if (logged? run)
        {:status :skipped :said "the log has its entry"}
        (let [txs  (sort (distinct (concat (:txs @ctx) (filter #(str/starts-with? % "graph/llm/") (run-files run)))))
              body (str (when fact (str "[[facts#" fact "]]: ")) (one-line (:text run)) " (" (:task run) "). The world "
                        (:world run) " (" (:stereotype run) "). "
                        (or (applied-text-of db world) "")
                        (when-let [ps (seq (written-refs run))] (str " Pages: " (str/join ", " (map #(str "[[" % "]]") ps)) "."))
                        (when (seq txs) (str " Transactions: " (str/join ", " txs) "."))
                        " " (marker run))
              title (str (one-line (:text run)) " (" (:task run) ")")]
          (if dry?
            {:status :would :said (str "append-log " (:op run) " | " title)}
            {:status :done :said (journal/append-log! (:op run) title body)})))

      "commit"
      (let [fs (run-files run)]
        (commit-step fs (str (str/capitalize (:op run)) ": " (one-line (:text run)) ", through the frame harness (" (:task run) ")\n\n"
                             "The world " world "; its pages, sources and transactions, committed by frame cleanup"
                             (when fact (str " (facts#" fact ")")) ".")
                     dry?))

      "shared"
      (let [fs (vec (filter (fn [p] (some #(or (= % p) (str/starts-with? % (str p "/"))) (dirty shared-paths))) shared-paths))]
        (commit-step fs (str "Facts, log, index, embeddings after " (:task run) " (frame cleanup)") dry?))

      "queue"
      ;; (an upload a task run took is done by this cleanup's own record — its state is its
      ;; run's, facts#605e8b97 — so nothing is written on it; one a session took by hand,
      ;; or an item of the old queue naming the world, is marked done)
      (let [data  (set (:data run))
            sts   (ingest/states)
            ran   (keep (fn [[r s]] (when (= world (some-> (:world s) proposals/strip-ref)) (get r "id"))) sts)
            rs    (for [[r s] sts
                        :when (and (not= "done" (:state s)) (nil? (:world s))
                                   (or (= world (some-> (get r queue-world-field) str proposals/strip-ref))
                                       (and (#{"filed" "taken"} (:state s))
                                            (some (fn [p] (data (nss/ref-for-path p))) (get r "paths")))))]
                    r)]
        (cond (and (empty? rs) (seq ran))
              {:status :skipped :said (str "the upload " (str/join ", " (map #(str "ingest:" %) ran))
                                           " is its run's: done when this cleanup is")}
              (empty? rs) {:status :skipped :said "no open item of the ingest queue is the run's"}
              dry? {:status :would :said (str "mark done: " (str/join ", " (map #(get % "id") rs)))}
              :else (do (doseq [r rs] (ingest/done! (get r "id")))
                        {:status :done :said (str "done: " (str/join ", " (map #(get % "id") rs)))}))))))

(defn preconditions
  "Why cleanup must not begin on `world`, or nil: nothing of it applied, or a page it
  edited holding changes it did not make. (What else is staged is no reason: cleanup
  files only the run's own statements and leaves the rest staged; facts#000bbd4e.)"
  [db world]
  (let [run (the-run db world)
        any (or (seq (written-refs run)) (some :filed? (:reviews run))
                (some (set (map subject-of (stage/items))) (:graph run)) (applied-text-of db world))]
    (cond
      (not any) (str "nothing of " world " is applied: frame write " world " --apply first")
      (seq (foreign-changes run))
      (str "a page the run edited has other changes too: "
           (str/join "; " (for [[rel {:keys [line expected found]}] (foreign-changes run)]
                            (str rel (when line (str " (line " line ": the run's edits make it \"" (one-line expected)
                                                     "\", the page has \"" (one-line found) "\")")))))
           " — commit them yourself first, and cleanup takes up the rest"))))

(defn cleanup!
  "Clean up after the world `world` was applied: each step in order, stopping at one that
  fails. Options: :dry-run? (say what would be done; write nothing), :fact (the id of the
  fact that records the request that started the run), :apply? (false where the graph's
  store is not to be applied: the server), :on-step (fn [step-result]) called as each
  ends. -> {:ok? :steps [{:n :name :status :said}]}."
  [world {:keys [dry-run? fact apply? on-step] :or {apply? true on-step (fn [_])}}]
  (let [world (proposals/strip-ref world)
        world (if (str/starts-with? world "frame:") world (str "frame:" world))
        ctx   (atom {})
        ;; (what it comes to is recorded as it goes, where a view reads it after this
        ;; process has gone — wiki.cleanups; a dry run records nothing)
        rec   (atom {"status" "running" "steps" [] "started" (str (java.time.Instant/now))})
        note! (fn [m] (when-not dry-run?
                        (let [r (swap! rec merge m)]
                          (try (cleanups/write! world r)
                               (catch Exception e
                                 (binding [*out* *err*] (println (str "cleanup of " world ": not recorded — " (ex-message e)))))))))
        say   (fn [r] (on-step r)
                (note! {"steps" (conj (get @rec "steps")
                                      (array-map "n" (:n r) "name" (:name r) "status" (name (:status r)) "said" (:said r)))})
                r)
        end   (fn [out] (note! {"status" (if (:ok? out) "done" "stopped") "ended" (str (java.time.Instant/now))}) out)]
    (note! {})
    (end
     (try
       (reading (and apply? (not dry-run?)))
       (if-let [why (preconditions (store/load-db) world)]
         {:ok? false :steps [(say {:n 0 :name "preconditions" :status :fail :said why})]}
         (loop [[[name] & more] steps n 1 out []]
           (if-not name
             {:ok? true :steps out}
             (let [r (try (step! name {:world world :dry? dry-run? :apply? apply? :ctx ctx :fact fact})
                          (catch clojure.lang.ExceptionInfo ex {:status :fail :said (ex-message ex)})
                          (catch Exception ex {:status :fail :said (str ex)}))
                   r (say (assoc (select-keys r [:status :said]) :n n :name name))]
               (if (= :fail (:status r))
                 {:ok? false :steps (conj out r)}
                 (recur more (inc n) (conj out r)))))))
       (catch Exception ex
         {:ok? false :steps [(say {:n 0 :name "error" :status :fail :said (or (ex-message ex) (str ex))})]})))))

(defn render
  "A step's line, as `frame cleanup` prints it."
  [{:keys [n name status said]}]
  (format "%2d %-11s %-7s %s" n name (clojure.core/name status) said))

(defn run
  "`frame cleanup WORLD [--dry-run] [--fact facts#ID]` -> exit code."
  [world {:keys [dry-run? fact]}]
  (let [{:keys [ok? steps]} (cleanup! world {:dry-run? dry-run? :fact fact :on-step #(do (println (render %)) (flush))})]
    (if ok?
      (println (if dry-run? "a dry run: nothing was written" "cleaned up"))
      (println (str "stopped at " (:name (peek steps)) "; every step is safe to run again — cleanup takes up where it stopped")))
    (if ok? 0 1)))

;; ------------------------------------------------------------------ the script

(plugin/script! "cleanup-run"
  {:doc  "Clean up after a world was applied (frame write --apply): record the run's request as a fact, say what applying came to on the world, file the stage as a transaction, rebuild the index, record the post-apply checks, check the lint, embed the run's pages again (the model checked first), log it, and commit the run's files and then the shared ones. Each step is skipped where it is done already; it stops at a step that fails. It answers with each step and what it did."
   :args [{:name "world" :doc "the world's frame (a frame: ref)"}
          {:name "fact" :doc "the fact recording the request that started the run (facts#ID)" :required? false}
          {:name "dry_run" :doc "\"true\" to say what would be done and write nothing" :required? false}]
   :run  (fn [{:strs [world fact dry_run]}]
           ;; (the graph laid over the store, never applied: a script may run in the server)
           (let [{:keys [ok? steps]} (cleanup! world {:fact (not-empty fact) :dry-run? (= "true" (str dry_run)) :apply? false})]
             (str (str/join "\n" (map render steps)) "\n"
                  (if ok? "cleaned up" (str "stopped at " (:name (peek steps)) "; safe to run again")))))})

;; ------------------------------------------------------------------ in the background

(defonce ^:private jobs (atom {}))

(declare start! job)

(defn after-apply!
  "What an apply wakes (ticket:99c6f1c2, facts#59149650): approving the plan is the only
  click of a run, so once a world's steps are applied (`out`, frame-write/apply-recorded!'s
  answer) its cleanup begins by itself — the run's fact, statements, index, checks, lint,
  embeddings, log and commits. Nothing is woken where no step was done. The approval
  carries the cleanup's authority: cleanup-run is a script, and a script acts as a
  capability (facts#87706098). -> the cleanup job as it begins, {\"refused\" why} where one
  could not begin (another running), or nil."
  [world out]
  (when (seq (get out "done"))
    (try (start! world {})
         (catch clojure.lang.ExceptionInfo e
           ;; (recorded, so that what Approve led to is shown where the world and its upload
           ;; are: it could not begin, and why — unless it is this world's own, going)
           (when-not (= "running" (get (job world) "status"))
             (let [now (str (java.time.Instant/now))]
               (cleanups/write! world {"status" "refused" "started" now "ended" now
                                       "steps" [(array-map "n" 0 "name" "begin" "status" "fail" "said" (ex-message e))]})))
           {"refused" (ex-message e)}))))

(defn job
  "The cleanup of `world` running or last run in this process — else as last recorded
  (wiki.cleanups: one run before this process began, or by another) — {\"world\"
  \"status\" running|done|stopped|refused \"steps\" [{n name status said}] \"started\"
  \"ended\"}, or nil."
  [world]
  (or (get @jobs (proposals/strip-ref world))
      (some-> (cleanups/read-record world) (update "world" proposals/strip-ref) (dissoc "pid"))))

(defonce ^:private changed (Object.))
;; whoever follows a cleanup waits on `changed`, woken by each change to the jobs (added
;; once: a watch under the same key replaces itself)
(add-watch jobs ::followers (fn [_ _ _ _] (locking changed (.notifyAll ^Object changed))))

(defn follow
  "Follow the cleanup of `world` (ticket:691155aa: a page follows it as Server-Sent
  Events, never asking again): `send!` is given each step it has done so far (after the
  `after`th), as {\"type\" \"step\" n name status said}, then each as it comes, and last
  {\"type\" \"end\" \"status\" done|stopped|refused}. -> nil, or false where no cleanup of it
  ran, in this process or as recorded (`job`)."
  [world after send!]
  (let [world (proposals/strip-ref world)]
    (if-not (job world)
      false
      (loop [i (or after 0)]
        (let [j     (job world)
              steps (vec (get j "steps"))]
          (doseq [st (subvec steps (min i (count steps)))] (send! (assoc st "type" "step")))
          (if (= "running" (get j "status"))
            (do (locking changed
                  (when (= (count steps) (count (get (job world) "steps")))
                    (when (= "running" (get (job world) "status"))
                      (.wait ^Object changed 1000))))
                (recur (count steps)))
            (do (send! {"type" "end" "status" (get j "status")}) nil)))))))

(defn start!
  "Run the cleanup of `world` on a thread of its own (embeddings take minutes), its progress
  readable as `job`. One cleanup at a time in a process: refused (409) while one runs.
  -> the job as it begins."
  [world opts]
  (let [world (proposals/strip-ref world)
        begun {"world" world "status" "running" "steps" [] "started" (str (java.time.Instant/now))}]
    (when (str/blank? world) (throw (ex-info "which world? give its frame: ref" {:status 400})))
    (let [[old _] (swap-vals! jobs (fn [js] (if (some #(= "running" (get % "status")) (vals js)) js (assoc js world begun))))]
      (when (some #(= "running" (get % "status")) (vals old))
        (throw (ex-info "a cleanup is running: one at a time" {:status 409}))))
    (let [root nss/*root*]
      (future
        (binding [nss/*root* root]
          (let [step (fn [r] (swap! jobs update-in [world "steps"] conj
                                    (array-map "n" (:n r) "name" (:name r) "status" (name (:status r)) "said" (:said r))))
                {:keys [ok?]} (try (cleanup! world (assoc opts :on-step step))
                                   (catch Throwable t (step {:n 0 :name "error" :status :fail :said (str t)}) {:ok? false}))]
            (swap! jobs update world assoc "status" (if ok? "done" "stopped") "ended" (str (java.time.Instant/now)))))))
    begun))
