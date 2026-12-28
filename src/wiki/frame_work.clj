(ns wiki.frame-work
  "A work ingested in parts (ticket e8f60ae6): a document too long for one world, or a
  work of many files (the books of a treatise, the sections of a specification), each
  part a run of its own, with what the parts before it planned carried to it.

  Three things, each the harness's own kind:

  - **The splitter** — `split`, the script `split-document` (wiki.plugin/script!: a
    deterministic step of a task). It cuts a text at its own divisions — pages (`---
    page N ---`), then Markdown headings from the highest level down, then paragraphs —
    into parts under a bound of words, never inside a division it could keep whole. A
    part is the document's ref with its lines, `source:x.txt#lines=1-840`, which the
    task's data may name (wiki.frame/doc-for): the file is never copied or changed.

  - **The work's frame** — `frame:work-<id>`, an instance of the stereotype `work`
    (resources/wiki/frame-work.json), in the graph as any frame is: what the work is
    (`identity`), its parts (`parts`), and the pages the parts' worlds have planned so
    far (`planned`, each item naming its page: :item/names). No model fills it: `begin!`
    makes it and `record!` adds a part's chosen world to it, both as staged tx-data. A
    part's world is given it among its task's data, so it reads what was planned before
    it — and the validators of `ingest-part` ask the graph for the same.

  - **A part's stereotype** — `ingest-part` (resources/wiki/frame-ingest-part.json),
    whose prototype is `ingest-source`: every slot and validator inherited through the
    frame rules, a validator more on `planned_pages` (a page an earlier part planned is
    not planned again: Datalog, with its prose twin for a subject planned under another
    name) and a slot more, `additions` (what this part adds to a page an earlier part
    planned, as exact Markdown).

  `wiki frame work begin|show|record|run` are the commands; `run-parts` runs parts one
  after another or side by side."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame :as frame]
            [wiki.graph.stage :as stage]
            [wiki.graph.store :as store]
            [wiki.plugin :as plugin]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

;; ------------------------------------------------------------- the splitter

(def default-bound "The words a part holds at most, unless told." 12000)

(def ^:private page-marker #"^--- page (\d+) ---\s*$")
(def ^:private md-heading #"^(#{1,6})\s+\S.*$")

(defn- cut-levels
  "Where a text may be cut, coarsest first -> [[kind #{line index}] …]: at its page
  markers; at its Markdown headings, a level at a time (none inside a fenced block);
  at its paragraphs (a line after a blank one); at any line."
  [lines markdown?]
  (let [n      (count lines)
        pages  (set (keep-indexed (fn [i l] (when (re-find page-marker l) i)) lines))
        heads  (when (and markdown? (empty? pages))
                 (let [fenced (volatile! false)]
                   (reduce (fn [m [i l]]
                             (cond (re-find #"^\s*(```|~~~)" l) (do (vswap! fenced not) m)
                                   @fenced m
                                   :else (if-let [[_ h] (re-find md-heading l)] (update m (count h) (fnil conj #{}) i) m)))
                           (sorted-map) (map-indexed vector lines))))
        paras  (set (for [i (range 1 n) :when (and (str/blank? (lines (dec i))) (not (str/blank? (lines i))))] i))]
    (vec (concat (when (seq pages) [[:page pages]])
                 (for [[level at] heads] [[:heading level] at])
                 [[:paragraph paras] [:line (set (range n))]]))))

(defn- label-of
  "What a part is called: its pages, else its first heading, else how it begins."
  [lines from to]
  (let [mine  (subvec lines from to)
        pages (keep #(some-> (re-find page-marker %) second parse-long) mine)
        head  (first (keep #(when (re-find md-heading %) (str/trim (str/replace % #"^#+\s*" ""))) mine))
        begin (first (remove str/blank? mine))
        short (fn [s] (if (> (count s) 80) (str (subs s 0 77) "…") s))]
    (cond (seq pages) (if (= (first pages) (last pages)) (str "page " (first pages)) (str "pages " (first pages) "–" (last pages)))
          head        (short head)
          begin       (short (str/trim begin))
          :else       "")))

(defn split
  "The parts of a text under `bound` words -> [{:n 1.. :from line :to line (from 1,
  inclusive) :words n :label text}], which together are the whole text, in order. A
  text within the bound is one part. Else it is cut at its coarsest divisions
  (`cut-levels`), neighbours kept together while they fit; a division over the bound
  alone is cut at the next finer kind, and so on down to lines — so a part is over
  the bound only where one line is."
  [text {:keys [bound markdown?] :or {bound default-bound}}]
  (let [lines  (vec (str/split (str text) #"\n" -1))
        ;; the newline that ends the text is no line of its own
        lines  (if (and (> (count lines) 1) (= "" (peek lines))) (pop lines) lines)
        n      (count lines)
        counts (mapv #(count (re-seq #"\S+" %)) lines)
        sums   (vec (reductions + 0 counts))
        words  (fn [from to] (- (sums to) (sums from)))
        levels (cut-levels lines markdown?)
        pack   (fn [segs]
                 (reduce (fn [out [from to]]
                           (let [[pf _] (peek out)]
                             (if (and pf (<= (words pf to) bound)) (conj (pop out) [pf to]) (conj out [from to]))))
                         [] segs))
        cut    (fn cut [from to level]
                 (cond
                   (or (<= (words from to) bound) (<= (- to from) 1) (>= level (count levels))) [[from to]]
                   :else
                   (let [at (sort (filter #(< from % to) (second (levels level))))]
                     (if (empty? at)
                       (cut from to (inc level))
                       (pack (mapcat (fn [[a b]] (cut a b (inc level)))
                                     (partition 2 1 (concat [from] at [to]))))))))]
    (vec (map-indexed (fn [i [from to]]
                        {:n (inc i) :from (inc from) :to to :words (words from to) :label (label-of lines from to)})
                      (if (zero? n) [] (cut 0 n 0))))))

(def ^:private part-rx #"(.*)#lines=(\d+)-(\d+)")

(defn part-ref "The ref of lines `from`–`to` of the document `ref`." [ref from to] (str ref "#lines=" from "-" to))

(defn parse-part
  "A task's document as given -> [ref from to] where it names a part
  (`source:x.txt#lines=10-90`), else nil."
  [arg]
  (when-let [[_ ref from to] (re-matches part-rx (str/trim (str arg)))]
    [ref (parse-long from) (parse-long to)]))

(defn part-text
  "Lines `from`–`to` (from 1, inclusive) of `text` -> {:text :lines the text's count},
  or a failure where it has no such lines."
  [text from to]
  (let [lines (vec (str/split (str text) #"\n" -1))
        lines (if (and (> (count lines) 1) (= "" (peek lines))) (pop lines) lines)]
    (when-not (<= 1 from to (count lines))
      (fail "no lines " from "–" to " in a text of " (count lines) " lines"))
    {:text (str (str/join "\n" (subvec lines (dec from) to)) "\n") :lines (count lines)}))

(defn parts-of
  "The parts of the document `arg` (a ref or a path, as a task's data names one; a part
  itself is split within its lines) under `bound` words -> [{:data the part's ref, or
  the document's where it is one part; :of the document's ref; :how \"file\" where the
  part is the document, whole and as it was named, \"cut\" where it is lines of one;
  :words :label :from :to}]. Nothing is extracted and nothing written: a document of raw/ that is not text is
  read in the extraction it has."
  [arg bound]
  (let [[base from to] (or (parse-part arg) [arg nil nil])
        {:keys [ref text]} (frame/doc-for base {:extract? false})
        _      (when (str/blank? text) (fail "no text to split in " arg " (a document of raw/ that is not text is extracted first: bin/wiki extract)"))
        whole  (if from (:text (part-text text from to)) text)
        off    (if from (dec from) 0)
        parts  (split whole {:bound bound :markdown? (boolean (re-find #"(?i)\.md$" ref))})]
    (vec (for [{:keys [words label] f :from t :to} parts]
           {:data (if (and (= 1 (count parts)) (nil? from)) ref (part-ref ref (+ off f) (+ off t)))
            :of ref :how (if (and (= 1 (count parts)) (nil? from)) "file" "cut")
            :words words :label label :from (+ off f) :to (+ off t)}))))

(defn- bound-of [s]
  (if (str/blank? (str s))
    default-bound
    (or (some-> (re-matches #"\d+" (str/trim (str s))) parse-long (#(when (pos? %) %)))
        (fail "words is a whole number above 0, not " (pr-str s)))))

(plugin/script! "split-document"
  {:doc (str "Cut a document too long for one run into parts, at its own divisions: its pages (--- page N --- markers), "
             "else its Markdown headings from the highest level down, else its paragraphs — neighbours kept together while they "
             "fit under the bound. It answers with each part as a ref a task's data may name (the document's ref and the part's "
             "lines, source:x.txt#lines=1-840), its words and what it holds. Nothing is written: the document is not changed or copied.")
   :args [{:name "path" :doc "the document: a source: or raw: ref, or a path under the knowledge base"}
          {:name "words" :doc (str "the words a part holds at most (default " default-bound ")") :required? false}]
   :run  (fn [{:strs [path words]}]
           (let [bound (bound-of words)
                 parts (parts-of path bound)]
             {:description (str path ": " (count parts) " part(s) of at most " bound " words\n"
                                (apply str (for [[i {:keys [data words label]}] (map-indexed vector parts)]
                                             (str (inc i) ". " data " — " words " words — " label "\n"))))
              :outputs []}))})

;; ----------------------------------------------------------- the work's frame

(def stereotype-ref "The stereotype a work's frame is an instance of." "frame:work")
(def part-stereotype "The stereotype of a part's world." "ingest-part")

(defn shipped
  "The stereotypes the program ships for a work in parts, as JSON: `work` and
  `ingest-part` (`frame import` stages each)."
  []
  (mapv #(json/read-str (slurp (io/resource %))) ["wiki/frame-work.json" "wiki/frame-ingest-part.json"]))

(defn work-ref? "Is `ref` a work's frame?" [ref] (boolean (re-matches #"frame:work-[0-9a-f]+" (str/trim (str ref)))))

(defn work-id
  "A work's id: made from its title and the documents it is, so the same work begun
  again is the same frame."
  [title data]
  (frame/task-id (str title "\n" (str/join "\n" data))))

(defn- snapshot [] (or (store/load-db) (fail "graph/db.json missing — run: wiki build-index")))

(defn- slot-value [db work slot]
  (some-> (d/q '[:find ?v . :in $ ?w ?n :where [?f :node/ref ?w] [?s :slot/of ?f] [?s :slot/name ?n] [?s :slot/value ?v]]
               db work slot)
          json/read-str))

(defn work-map
  "A work's frame as its commands read it -> {:ref :title :page :data :bound :parts
  [{\"n\" \"data\" \"of\" \"how\" \"label\" \"words\" \"world\"}] :planned [{\"ref\" \"role\"
  \"why\" \"part\" \"world\" \"of\"}]}, or nil where the graph has no such frame. A part
  of a frame made before parts said how they came to be is read as cut where its data
  names lines."
  [db ref]
  (when-let [{:strs [title page data bound]} (and (work-ref? ref) (slot-value db ref "identity"))]
    {:ref ref :title title :page page :data data :bound bound
     :parts (mapv #(if (get % "how") % (assoc % "how" (if (parse-part (get % "data")) "cut" "file")))
                  (slot-value db ref "parts"))
     :planned (vec (slot-value db ref "planned"))}))

(defn source-page
  "The one source page of the document `doc` in a work's `planned`: the item of role
  source that is of it — the page the wiki has (seeded by `begin-tx`) or the one a part
  cut from the document planned — or nil."
  [planned doc]
  (first (filter #(and (= "source" (get % "role")) (= doc (get % "of"))) planned)))

(defn- stereotype-slots [db]
  (into {} (map (juxt #(get % "name") identity))
        (get (or (frame/frame-map db stereotype-ref)
                 (fail "no stereotype `work` in the graph: frame import libs/wiki/resources/wiki/frame-work.json stages it"
                       " (and frame-ingest-part.json, a part's)"))
             "slots")))

(defn- fills-tx
  "A work's fills as tx-data: each slot's node and its items (wiki.frame/fill-tx)."
  [db ref fills]
  (let [slots (stereotype-slots db)]
    (vec (mapcat (fn [[slot value]]
                   (frame/fill-tx {:conn (atom db)} ref {"slot" slot "status" "observed" "value" value} (slots slot)))
                 fills))))

(defn begin-tx
  "A work's frame as tx-data: an instance of `work`, its identity and its parts —
  each document of `data` a part, or as many as `split` makes of it under `bound` —
  each saying how it came to be (\"how\": file or cut) — and, as planned, only the page
  the wiki has for the whole (`page`): the source page of the one document the work is
  (role source, of that document: the parts cut from it add to it and plan no source page
  of their own), or of a work of several documents its page (role work).
  -> {:ref :tx :parts}."
  [db {:keys [title data page bound]}]
  (when (str/blank? (str title)) (fail "a work needs a title"))
  (when (empty? data) (fail "a work needs its documents: --data REF (repeatable), in the work's order"))
  (let [bound (or bound default-bound)
        ref   (str "frame:work-" (work-id title data))
        parts (vec (map-indexed (fn [i p] (array-map "n" (inc i) "data" (:data p) "of" (:of p) "how" (:how p)
                                                     "label" (:label p) "words" (:words p) "world" nil))
                                (mapcat #(parts-of % bound) data)))
        docs  (distinct (map #(get % "of") parts))
        sp    @frame/spec
        seed  (cond (str/blank? (str page)) []
                    (= 1 (count docs))
                    [(array-map "ref" page "role" "source" "why" (frame/fill-in (get sp "work_existing_source") {:of (first docs)})
                                "part" nil "world" nil "of" (first docs))]
                    :else
                    [(array-map "ref" page "role" "work" "why" (get sp "work_existing_work") "part" nil "world" nil)])]
    {:ref ref :parts parts
     :tx (into [(array-map ":node/ref" ref ":frame/kind" "instance" ":frame/prototype" [":node/ref" stereotype-ref]
                           ":frame/title" (str title " — a work in " (count parts) " part(s)"))]
               (fills-tx db ref [["identity" (array-map "title" title "page" page "data" (vec data) "bound" bound)]
                                 ["parts" parts]
                                 ["planned" seed]]))}))

(defn- planned-of
  "What a part's world plans, from its frame in `db`: the items of its planned_pages
  -> [{\"ref\" \"role\" \"why\"}]."
  [db world]
  (vec (for [{:strs [ref role why]} (slot-value db world "planned_pages")]
         (array-map "ref" ref "role" role "why" why))))

(defn record-tx
  "A part's chosen world added to its work's frame, as tx-data: the part names the
  world, and the pages the world plans are added to `planned`, each with its part and
  world. The work's own validators are then asked of the frame as it would be
  (wiki.frame/check-world over the tx laid on `db`): where one graded fatal is
  violated — a page planned by two parts — nothing is recorded, and the violations
  are the answer. -> {:tx :added [planned items] :violations [result]}."
  [db work n world]
  (let [{:keys [parts planned] :as w} (or (work-map db work) (fail "no work's frame " work " in the graph (frame work begin makes one)"))
        part  (or (first (filter #(= n (get % "n")) parts)) (fail work " has no part " n " (it has " (count parts) ")"))
        _     (when-let [was (get part "world")]
                (when (not= was world) (fail "part " n " of " work " is recorded already, with " was)))
        fr    (or (frame/frame-map db world) (fail "no world's frame " world " in the graph"))
        _     (when-not (some #{work} (map first (d/q '[:find ?r :in $ ?w :where [?f :node/ref ?w] [?f :frame/task ?t] [?t :task/data ?x] [?x :node/ref ?r]]
                                                         db world)))
                (fail world " was not run on " work ": its task's data does not name the work's frame"))
        _     (when (seq (frame/mandatory-open fr))
                (fail world " is incomplete: mandatory " (str/join ", " (frame/mandatory-open fr)) " open"))
        added (if (= world (get part "world"))
                []
                (mapv #(assoc % "part" n "world" world "of" (get part "of")) (planned-of db world)))
        parts' (mapv #(if (= n (get % "n")) (assoc % "world" world) %) parts)
        tx    (fills-tx db work [["parts" parts'] ["planned" (into planned added)]])
        after (:db (frame/laid-over db tx))
        bad   (filterv #(and (= "violated" (get % "outcome")) (= "fatal" (get % "grade"))) (frame/check-world after work))]
    {:tx (if (seq bad) [] tx) :added added :violations bad :work w}))

(defn document
  "A work's frame as a part's world reads it among its task's data: what the work is,
  its parts and which are done, and every page the parts before have planned — by
  ref, role and why — which it links and adds to, and never plans again."
  [{:keys [ref title page parts planned]}]
  (let [sp @frame/spec]
    (frame/fill-in (get sp "work_document")
                   {:ref ref :title title
                    :page (if page (frame/fill-in (get sp "work_page") {:page page}) "")
                    :parts (apply str (for [{:strs [n label words world how of]} parts]
                                        (frame/fill-in (get sp "work_part")
                                                       {:n n :label (str label) :words words
                                                        :how (if (= "cut" how)
                                                               (frame/fill-in (get sp "work_part_cut") {:of (str of)})
                                                               (get sp "work_part_file"))
                                                        :state (if world "planned" "not yet run")})))
                    :planned (if (seq planned)
                               (apply str (for [{:strs [ref role why part]} planned]
                                            (frame/fill-in (get sp (if part "work_planned" "work_planned_existing"))
                                                           {:ref ref :role (str role) :why (str why) :part part})))
                               (get sp "work_planned_none"))})))

(defn part-task
  "The task of part `n` of a work, in words, and its data: the part, then the work's
  frame. The words say how the part came to be: a file of its own has its source page;
  a part cut from a document has none — it adds to the document's one source page
  (`source-page`), or, where the document has none yet, plans it for the whole document.
  -> {:task :data}."
  [{:keys [ref title page parts planned]} n]
  (let [{:strs [data label how of]} (or (first (filter #(= n (get % "n")) parts)) (fail ref " has no part " n))
        sp     @frame/spec
        source (get (source-page planned of) "ref")]
    {:task (frame/fill-in (get sp "work_task")
                          {:n n :of (count parts) :title title :label (str label)
                           :how (cond (not= "cut" how) (get sp "work_task_file")
                                      source (frame/fill-in (get sp "work_task_cut") {:doc (str of) :source source})
                                      :else (frame/fill-in (get sp "work_task_cut_first") {:doc (str of)}))
                           :page (if (and page (not= page source)) (frame/fill-in (get sp "work_task_page") {:page page}) "")})
     :data [data ref]}))

;; ------------------------------------------------------------------ running parts
;;
;; Parts are run one after another, each given the work's frame as the ones before left
;; it; or, where the operator says the parts named do not need one another's plans
;; (--parallel K), up to K side by side. Run side by side, each is given the work's
;; frame as it stood when the run began, so two may want the same page. What settles
;; that is the validators, asked of the graph:
;;
;;   as a world fills   every fill a world of the run makes is made with the others held
;;                      off (one lock), its reading first brought up to the pages the
;;                      run's worlds have planned so far (the work's `planned`, laid over
;;                      it). So `not-planned-by-work` refuses the later of two fills that
;;                      plan one page — the harness answers it as any refused fill, and
;;                      the world plans again and adds to the page instead — and
;;                      `addition-to-planned` takes an addition to a page a world beside
;;                      it planned.
;;   as it is recorded  the worlds are recorded when all have ended, in the order of
;;                      their parts, each by `record-tx`: the work's own `planned-once`
;;                      is asked of the frame as it would be, and a world that would
;;                      plan a page twice (one that patched its plan after it filled it)
;;                      is not recorded.
;;   afterwards         each world recorded is checked again over the work as recorded:
;;                      an addition to a page planned by a world that did not finish (so
;;                      was not recorded) names a page nobody plans, and is said. `frame
;;                      write` refuses such an addition (its page is not written), and
;;                      `frame collisions` lists it.
;;
;; What a world of the run planned is never taken back while the run goes on (the list
;; the others are checked against only grows), so no world is checked against a list
;; that changed under it.

(defn- tokens [world]
  (let [calls (get world "calls") tot #(reduce + (map (fn [c] (get c % 0)) calls))]
    {"requests" (count calls) "prompt" (tot "prompt") "cache_read" (tot "cache_read")
     "cache_written" (tot "cache_written") "output" (tot "output")}))

(defn run-part
  "One world of `ingest-part` on part `n` of the work `w` (`work-map`'s, as `db` has
  it): its task and data (`part-task`), the stereotype's gates asked first. `opts`:
  :conn :model :max-steps, :around-fill (wiki.frame/fill-slot!), :log. -> run-task's
  result."
  [db w n {:keys [conn model max-steps around-fill log] :or {log (fn [_])}}]
  (let [{:keys [task data]} (part-task w n)
        st   (frame/stereotype db part-stereotype)
        docs (mapv #(frame/doc-for % {:log log :db db}) data)
        {:keys [applies? gates]} (frame/applies st task docs)]
    (when-not applies?
      (fail "stereotype '" part-stereotype "' does not apply: its gate "
            (str/join ", " (for [[g ok] gates :when (not ok)] (json/write-str g))) " fails"))
    (frame/run-task {:conn conn :model model :st st :task task :docs docs :db db
                     :max-steps (or max-steps 12) :around-fill around-fill})))

(defn- settle!
  "A part's run ended: its world recorded in the work (`record-tx` over `db`, staged)
  unless it is incomplete or the work's own validators refuse it. -> {:n :instance
  :tokens :recorded? :added :why :violations}."
  [db work n {:keys [instance world error]}]
  (let [open (seq (get world "mandatory_open"))
        err  (or error (get world "error"))
        out  {:n n :instance instance :tokens (tokens world) :filled (count (get world "fills"))}]
    (if (or open err)
      (assoc out :recorded? false
             :why (str "the world is incomplete" (when open (str ": mandatory " (str/join ", " open) " open"))
                       (when err (str "; error: " err))))
      (let [{:keys [tx added violations]} (record-tx db work n instance)]
        (if (seq violations)
          (assoc out :recorded? false :violations violations :why (str work " would break its own validators"))
          (do (stage/add! tx) (assoc out :recorded? true :added added)))))))

(defn run-parts
  "Run the parts `parts` (numbers) of `work`, a world of `ingest-part` each, and record
  them. `parallel` 1 (the default): one after another, each given the work's frame as
  the ones before left it, and recorded before the next begins. More: up to that many
  side by side, each given the work's frame as it stood when the run began, a fill held
  to what the others have planned by then, all recorded at the end in the order of
  their parts (see above). `db` is the graph the run reads (what is staged meanwhile is
  laid over it); `opts` as `run-part` takes them. -> [{:n :instance :tokens :recorded?
  :added :why :violations :dangling [violated results of the world, checked again over
  the work as recorded]}], in the order of the parts."
  [{:keys [db work parts parallel] :or {parallel 1} :as opts}]
  (let [fresh (fn [] (:db (frame/laid-over db (stage/items))))
        w0    (or (work-map db work) (fail "no work's frame " work " in the graph"))
        _     (when (empty? parts) (fail "which part: frame work run WORK N… --model ID"))
        _     (when (not= (count parts) (count (distinct parts))) (fail "a part is named twice: " (str/join " " parts)))
        _     (doseq [n parts
                      :let [p (or (first (filter #(= n (get % "n")) (:parts w0))) (fail work " has no part " n " (it has " (count (:parts w0)) ")"))]]
                (when-let [was (get p "world")] (fail "part " n " of " work " is recorded already, with " was)))
        opts  (select-keys opts [:conn :model :max-steps :log])]
    (if (or (<= parallel 1) (= 1 (count parts)))
      (reduce (fn [out n]
                (let [d (fresh)
                      r (run-part d (work-map d work) n opts)]
                  (conj out (settle! (fresh) work n r))))
              [] parts)
      (let [lock   (Object.)
            live   (atom (:planned w0))
            of     (into {} (map (juxt #(get % "n") #(get % "of"))) (:parts w0))
            around (fn [n]
                     (fn [w _args fill]
                       (locking lock
                         ;; what the run's worlds have planned so far, laid over this world's reading
                         (frame/transact! (:reading w) (fills-tx db work [["planned" @live]]))
                         (let [r (fill)]
                           (when (:filled? r)
                             (let [have (set (map #(get % "ref") @live))]
                               (swap! live into (for [p (planned-of @(:conn (:reading w)) (:instance w))
                                                      :when (not (have (get p "ref")))]
                                                  (assoc p "part" n "world" (:instance w) "of" (of n))))))
                           r))))
            pool   (java.util.concurrent.Executors/newFixedThreadPool (int (min parallel (count parts))))
            runs   (try (let [fs (mapv (fn [n]
                                         ;; (the root and the rest of what is bound here, bound in the pool's thread)
                                         (.submit pool ^Callable (bound-fn [] (try (run-part db w0 n (assoc opts :around-fill (around n)))
                                                                             (catch Exception e {:error (or (ex-message e) (str e))})))))
                                       parts)]
                          (mapv (fn [n f] [n (.get ^java.util.concurrent.Future f)]) parts fs))
                        (finally (.shutdown pool)))
            out    (reduce (fn [out [n r]] (conj out (settle! (fresh) work n r))) [] (sort-by first runs))
            final  (fresh)]
        (mapv (fn [{:keys [recorded? instance] :as o}]
                (if-not recorded?
                  o
                  (assoc o :dangling (filterv #(and (= "violated" (get % "outcome")) (= "fatal" (get % "grade")))
                                              (frame/check-world final instance)))))
              out)))))

;; ------------------------------------------------------------------ commands

(defn run
  "wiki frame work ACTION … — see wiki.frame/cli-spec. -> exit code."
  [[action & args] {:keys [data words page model max-steps json parallel]}]
  (plugin/ensure-loaded!)
  (case action
    "begin"
    (let [db (snapshot)
          {:keys [ref tx parts]} (begin-tx db {:title (first args) :data (vec data) :page page :bound (bound-of words)})]
      (when (work-map db ref) (fail ref " is begun already (frame work show " ref ")"))
      (stage/add! tx)
      (println (str ref ": " (count parts) " part(s), staged"))
      (doseq [{:strs [n data words label how]} parts] (println (str "  " n ". " data " — " words " words — " how " — " label)))
      0)

    "show"
    (let [w (or (work-map (snapshot) (first args)) (fail "no work's frame " (first args) " in the graph"))]
      (if json
        (println (json/write-str (array-map "ref" (:ref w) "title" (:title w) "page" (:page w) "data" (:data w)
                                            "bound" (:bound w) "parts" (:parts w) "planned" (:planned w))
                                 :escape-slash false :escape-unicode false))
        (print (document w)))
      (flush) 0)

    "record"
    (let [[work n world] args
          n  (or (some-> n parse-long) (fail "which part: frame work record WORK N WORLD"))
          {:keys [tx added violations]} (record-tx (snapshot) work n (or world (fail "which world: frame work record WORK N WORLD")))]
      (if (seq violations)
        (do (println (str "not recorded: " work " would break its own validators"))
            (print (frame/render-checks violations)) (flush) 1)
        (do (stage/add! tx)
            (println (str work " part " n ": " world " recorded; " (count added) " page(s) added to what is planned"
                          (when (seq added) (str " (" (str/join ", " (map #(get % "ref") added)) ")"))))
            0)))

    "run"
    (let [[work & ns] args
          ns  (mapv #(or (some-> % parse-long) (fail "which part: frame work run WORK N… --model ID (not " (pr-str %) ")")) ns)
          out (run-parts {:db (snapshot) :work work :parts ns :parallel (or parallel 1)
                          :conn (frame/connection model) :model model :max-steps max-steps
                          :log (fn [m] (binding [*out* *err*] (println m)))})]
      (doseq [{:keys [n instance tokens filled recorded? added why violations dangling]} out]
        (println (str "part " n ": " instance ": " filled " filled; " (json/write-str tokens)))
        (if recorded?
          (println (str "  recorded in " work "; planned: " (str/join ", " (map #(get % "ref") added))))
          (do (println (str "  not recorded: " why
                            (when-not (seq violations) " (frame work record WORK N WORLD records one by hand)")))
              (when (seq violations) (print (frame/render-checks violations)))))
        (when (seq dangling)
          (println "  checked again over the work as recorded, it does not hold (a page it adds to was planned by a part that was not recorded: run that part again, or leave the addition out when it is applied):")
          (print (frame/render-checks dangling))))
      (flush)
      (if (every? #(and (:recorded? %) (empty? (:dangling %))) out) 0 1))

    (fail "frame work: begin, show, record or run (not " (pr-str action) ")")))
