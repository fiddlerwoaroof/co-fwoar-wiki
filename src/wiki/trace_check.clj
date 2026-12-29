(ns wiki.trace-check
  "The `trace-check` command: a run of the real sync, checked as a behaviour of its
  specification (spec/sync; wiki page sync-spec).

  The code says each step it takes that the specification names
  (co.fwoar.moldable.trace): an event, {\"act\" \"ServeAsk\" …}. A trace is a file of them,
  one JSON object a line (spec/sync/TRACE.md says which keys each has) — a run in order, or,
  where its events say which log they are of (\"log\"), one log a process, whose order
  among themselves nothing recorded.

  The events are written here as a TLA+ module (constants: this TLC reads no JSON), and TLC
  is run on the trace specification of the module named (spec/sync/CatchUpTrace.tla,
  SyncWritesTrace.tla), which takes the module's own actions only as the events say. A
  trace is ACCEPTED when some behaviour of the specification takes every event of it, and
  REJECTED otherwise, with how far it could be taken and the events that could not be
  taken next. Several traces are checked by one run of TLC: starting it is most of what
  one costs.

  TLC is `tlc` on PATH (the flake's dev shell has it, as scripts/tlc.sh says): host-only."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

;; ------------------------------------------------------------------ reading a trace

(defn events
  "A trace's text (one JSON object a line) -> its events, maps with string keys."
  [text]
  (vec (for [line (str/split-lines text) :when (not (str/blank? line))]
         (json/read-str line))))

(defn text
  "Events (maps, their keys strings or keywords) -> a trace's text."
  [events]
  (apply str (for [e events] (str (json/write-str e :escape-slash false) "\n"))))

(defn- logs
  "A trace's events -> [[name events] …]: one log a process where the events say which
  log they are of, else the one log they are. (An event keeps its place in the trace as
  ::at.)"
  [events]
  (let [events (vec (map-indexed #(assoc %2 ::at %1) events))]
    (if (some #(contains? % "log") events)
      (do (when-let [e (first (remove #(contains? % "log") events))]
            (cli/fail (str "an event says no log in a trace whose others do: " (json/write-str (dissoc e ::at)))))
          (vec (for [l (distinct (map #(get % "log") events))]
                 [(str l) (filterv #(= l (get % "log")) events)])))
      [["" events]])))

;; ------------------------------------------------------------- events as TLA+ text

(defn- tla-str [s] (str "\"" (-> (str s) (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")) "\""))
(defn- tla-bool [x] (if x "TRUE" "FALSE"))
(defn- tla-set [xs] (str "{" (str/join ", " xs) "}"))
(defn- tla-seq [xs] (str "<<" (str/join ", " xs) ">>"))
(defn- tla-record [fields] (str "[" (str/join ", " (for [[k v] fields] (str k " |-> " v))) "]"))

(defn- numbered
  "The distinct values of `xs` that are not nil, numbered from 1 as they are met."
  [xs]
  (into {} (map-indexed (fn [i x] [x (inc i)]) (distinct (remove nil? xs)))))

(defn- client-names
  "The devices a trace's events name -> {label TLA+ name}."
  [events]
  (into {} (for [[c i] (numbered (map #(get % "c") events))] [c (str "c" i)])))

(defn- how-many [events pred] (count (filter pred events)))

(defmulti ^:private written
  "A trace's events for `module`, as its trace specification reads them ->
  {:event ((fn [index event]) -> TLA+ record text) :clients {label TLA+ name}
  :bounds {constant number}}
  — `:bounds` what the trace needs of the module's bounds."
  (fn [module _events] module))

(def ^:private cut-names ["full" "cut"])

(defn- two-cuts
  "What a trace of two cuts needs of CatchUp's model, whose Commit changes one key at a
  time, in turn, the narrow cut seeing only the first: read from the answers in the order
  the server gave them (`asks`: [index cut root], cut \"full\" or \"cut\") ->
  {:keys n :both #{index} :apart #{index}} — keys enough for the longest run of changes
  only the full cut's reader was shown; the answers that show a change the narrow cut's
  reader is shown too when next it asks (the last answer of new facts before that one: a
  change both see is one commit of the module's, and it must be made before the full
  cut's root is named); and the full cut's answers whose root the narrow cut's reader is
  never shown (the cuts' trees differ: something is withheld from the first)."
  [asks]
  (let [narrows (set (for [[_ cut root] asks :when (= "cut" cut)] root))]
    (loop [[[i cut root] & more] asks
           seen #{} narrow nil candidate nil run 0 longest 0 both #{}]
      (cond
        (nil? i)        {:keys  (+ 2 longest) :both both
                         :apart (set (for [[i cut root] asks :when (and (= "full" cut) (not (narrows root)))] i))}
        (= "full" cut)  (if (seen ["full" root])
                          (recur more seen narrow candidate run longest both)
                          (recur more (conj seen ["full" root]) narrow i (inc run) (max longest (inc run)) both))
        (= root narrow) (recur more seen narrow nil run longest both)
        :else           (recur more (conj seen ["cut" root]) root nil 0 longest
                               (cond-> both (and candidate narrow (not (seen ["cut" root]))) (conj candidate)))))))

(defmethod written "CatchUp" [_ events]
  (let [events  (vec events)
        clients (client-names events)
        roots   (numbered (mapcat #(concat [(get % "root") (get % "from")] (get % "kept")) events))
        metas   (numbered (mapcat #(vector (get % "meta") (get % "from-meta")) events))
        serves  (filter #(#{"ServeAsk" "ServeWant"} (get % "act")) events)
        ;; the cuts: the one that withholds least is the module's "full"
        ;; (a request refused was judged by none)
        cuts    (let [found (sort-by (juxt count identity)
                                     (distinct (map #(str (get % "cut")) (remove #(= "refused" (get % "reply")) serves))))]
                  (when (< (count cut-names) (count found))
                    (cli/fail (str "CatchUp has two cuts, and this trace's requests were judged by "
                                   (count found) " (" (str/join ", " (map pr-str found)) "): check them apart")))
                  (zipmap found cut-names))
        cut-of  #(get cuts (str (get % "cut")) "full")
        refused (how-many serves #(= "refused" (get % "reply")))
        {:keys [both apart] nkeys :keys}
        (two-cuts (when (< 1 (count cuts))
                    (for [[i e] (map-indexed vector events)
                          :when (and (= "ServeAsk" (get e "act")) (not= "refused" (get e "reply")))]
                      [i (cut-of e) (get e "root")])))]
    {:clients clients
     :bounds  {"NKeys"      nkeys
               "MaxCommits" (+ 2 (* nkeys (inc (count roots))))
               "MaxDeriv"   (inc (count metas))
               "MaxRewinds" (inc (how-many events #(= "ServeAsk" (get % "act"))))
               "MaxForgets" (how-many events #(= "Forget" (get % "act")))
               "MaxRecuts"  (+ (how-many events #(= "Recut" (get % "act"))) (if (< 1 (count cuts)) (count serves) 0))
               "MaxRevokes" (+ refused (how-many events #(= "Revoke" (get % "act"))))
               ;; one exchange at a time, one more for each a device gave up, and what was
               ;; answered and never received (an answer to a request that came twice)
               "MaxInFlight" (+ 1 (how-many events #(= "Timeout" (get % "act"))) (count serves))}
     :event   (fn [i e]
                (tla-record
                 [["act"   (tla-str (get e "act"))]
                  ["c"     (tla-str (get clients (get e "c") ""))]
                  ["cut"   (tla-str (cut-of e))]
                  ["root"  (get roots (get e "root") 0)]
                  ["meta"  (get metas (get e "meta") 0)]
                  ["from"  (get roots (get e "from") 0)]
                  ["fmeta" (get metas (get e "from-meta") 0)]
                  ["reply" (tla-str (let [r (get e "reply")] (if (= "difference" r) "diff" (or r ""))))]
                  ["taken" (tla-bool (get e "taken"))]
                  ["more"  (tla-bool (get e "more"))]
                  ["pin"   (tla-bool (contains? e "kept"))]
                  ["kept"  (tla-set (sort (distinct (map roots (get e "kept")))))]
                  ["both"  (tla-bool (contains? both i))]
                  ["apart" (tla-bool (contains? apart i))]]))}))

(defn- held
  "What the attribute holds through a trace of SyncWrites, as the numbers its trace
  specification has them by -> {:number (fn [value]) :sets {event place number} :count}:
  1 what it held at first — an event's \"start\" where one says it, else what the first
  change is made from — 2 something no event says, and from 3 the other values said, and
  one of its own for each change that does not say what it sets (`:sets`)."
  [events]
  (let [none   #(if (or (nil? %) (= "" %)) ::nothing %)
        change? #(or (= "Edit" (get % "act")) (and (= "Write" (get % "act")) (#{"set" "move"} (get % "kind"))))
        start  (if-let [e (first (filter #(contains? % "start") events))]
                 (get e "start")
                 (some #(when (contains? % "val") (or (get % "expect") (first (get % "from")))) events))
        said   (distinct (map none (mapcat (fn [e]
                                             (concat (when (contains? e "val") [(get e "val")])
                                                     (when (and (contains? e "val") (= "set" (get e "kind"))) [(get e "expect")])
                                                     (get e "from")))
                                           events)))
        labels (into {(none start) 1} (map-indexed (fn [i v] [v (+ 3 i)]) (remove #{(none start)} said)))
        sets   (into {} (map-indexed (fn [i e] [(::at e) (+ 3 (count labels) i)])
                                     (filter #(and (change? %) (not (contains? % "val"))) events)))]
    {:number #(get labels (none %) 0) :sets sets :count (+ 3 (count labels) (count sets))}))

(defmethod written "SyncWrites" [_ events]
  (let [clients (client-names events)
        ;; a write's id: its device, and its number among the writes that device made
        ids     (reduce (fn [ids e]
                          (let [c (get clients (get e "c")) id (get e "id")]
                            (if (and (= "Write" (get e "act")) c (not (contains? ids id)))
                              (assoc ids id [c (inc (count (filter #(= c (first %)) (vals ids))))])
                              ids)))
                        {} events)
        {:keys [number sets] n-values :count} (held events)
        ;; the writes that ask what cannot be done: the server said so of them
        void    (set (keep #(when (get % "void") (get % "id")) events))
        ;; the changes: what stays shown of a copy brought along is one of them, or nothing
        ;; the attribute knows of
        changes (set (keep #(when (and (= "Write" (get % "act")) (#{"set" "move"} (get % "kind"))) (get % "id")) events))
        handles (filter #(= "Handle" (get % "act")) events)
        refused (how-many handles #(= "refused" (get % "outcome")))
        ended   (+ refused (how-many events #(#{"Revoke" "Pair" "Modify" "Hear"} (get % "act")))
                   (apply max 0 (keep #(get % "p") events)))]
    {:clients clients
     :bounds  {"MaxWrites"   (apply max 1 (map second (vals ids)))
               "MaxEdits"    (+ (how-many events #(= "Edit" (get % "act")))
                                (how-many handles #(#{"conflict" "applied"} (get % "outcome"))))
               "MaxRemakes"  (how-many events #(= "Remake" (get % "act")))
               "MaxRevokes"  ended
               "MaxPairs"    ended
               "MaxInFlight" (inc (count events))
               "Values"      n-values}
     :event   (fn [_ e]
                (let [[c n] (get ids (get e "id") ["" 0])
                      write? (= "Write" (get e "act"))
                      val?   (contains? e "val")]
                  (tla-record
                   [["act"     (tla-str (get e "act"))]
                    ["c"       (tla-str (get clients (get e "c") ""))]
                    ["id"      (tla-seq [(tla-str c) n])]
                    ["kind"    (tla-str (cond (not (and write? (void (get e "id")))) (or (get e "kind") "")
                                              (changes (get e "id")) "barred"
                                              :else "void"))]
                    ["outcome" (tla-str (or (get e "outcome") ""))]
                    ["again"   (tla-bool (get e "again"))]
                    ["p"       (if-some [p (get e "p")] (inc p) 0)]
                    ["expect"  (tla-set (when (and write? val?)
                                          (sort (distinct (map number (or (get e "from") [(get e "expect")]))))))]
                    ["val"     (if val? (number (get e "val")) (get sets (::at e) 0))]
                    ["free"    (tla-bool (get e "redo"))]
                    ["keep"    (tla-bool (some changes (get e "kept")))]
                    ["asked"   (tla-bool (get e "asked"))]
                    ["gen"     (if-some [g (get e "gen")] (inc g) 0)]])))}))

(def ^:private models
  "What a trace's model gives each module's constants beside what the trace needs
  (`written`'s :bounds): the design, every switch on, and the trees wiki.sync keeps for a cut."
  {"CatchUp"    {"Fold" "TRUE" "MaxRemakes" 0 "Keep" 8 "Restricted" "<- Withheld"
                 "CheckBase" "TRUE" "VerifyNodes" "TRUE" "ServesNamedTree" "TRUE" "SameChecksMeta" "TRUE"
                 "CutTree" "TRUE" "TreesPerCut" "TRUE" "CheckEachRequest" "TRUE"}
   "SyncWrites" {"Kinds" "{\"set\"}" "Start" 1 "AllSaid" "FALSE" "MaxCrashes" 0
                 "Dedupe" "TRUE" "RecordInGit" "TRUE" "AccurateTimeouts" "TRUE" "AnswerAgain" "TRUE"
                 "RecordWithWrite" "TRUE" "CheckAtApply" "TRUE" "PairingIsNew" "TRUE" "TakeRefusal" "TRUE"
                 "NameRequired" "TRUE" "KeepDrafts" "TRUE" "LayPending" "TRUE" "HoldUnnamed" "FALSE"
                 "HoldRefresh" "TRUE" "GraphLags" "FALSE" "KeepOwn" "TRUE"}})

(defn- module-text
  "The TLA+ module `name` that holds `traces` ([[[log-name events] …] …]) for `module`'s
  trace specification, and its model -> {:tla :cfg :names}: `:names` what each trace's
  devices are called in it ({TLA+ name label})."
  [name module traces overrides]
  (let [each    (for [logs traces] (written module (sort-by ::at (mapcat second logs))))
        bounds  (cond-> (apply merge-with max (map :bounds each))
                  (= "SyncWrites" module) (update "Values" #(tla-set (range 1 (inc %)))))
        clients (sort (set (mapcat (comp vals :clients) each)))]
    {:names (mapv #(into {} (map (fn [[label c]] [c label])) (:clients %)) each)
     :tla (str "---- MODULE " name " ----\n"
               "EXTENDS " module "Trace\n"
               "TheClients == " (tla-set (map tla-str clients)) "\n"
               "TheTraces == <<\n"
               (str/join ",\n"
                         (for [[logs {:keys [event]}] (map vector traces each)]
                           (str "  <<\n"
                                (str/join ",\n" (for [[_ events] logs]
                                                  (str "    <<\n"
                                                       (str/join ",\n" (map #(str "      " (event (::at %) %)) events))
                                                       "\n    >>")))
                                "\n  >>")))
               "\n>>\n====\n")
     :cfg (str "SPECIFICATION TraceSpec\nCONSTANTS\n  Traces <- TheTraces\n  Clients <- TheClients\n"
               (apply str (for [[k v] (sort (merge (get models module) bounds overrides))]
                            ;; (a constant that is a definition of the trace module's)
                            (str "  " k (if (and (string? v) (str/starts-with? v "<-")) " " " = ") v "\n")))
               "CONSTRAINT Watched\n")}))

;; ------------------------------------------------------------------------- TLC

(defn tlc?
  "Is TLC there to run (`tlc` on PATH)?"
  []
  (zero? (.waitFor (.start (doto (ProcessBuilder. ["sh" "-c" "command -v tlc"])
                             (.redirectErrorStream true)
                             (.redirectOutput (java.lang.ProcessBuilder$Redirect/to (io/file "/dev/null"))))))))

(defn- run-tlc
  "TLC on `module`.tla with `module`.cfg in `dir` -> its output. One worker, a search by
  breadth: the trace specification counts on both. (Its own files, the standard modules it
  unpacks among them, stay in `dir`.)"
  [^File dir module]
  (let [out (io/file dir "tlc.out")
        p   (.start (doto (ProcessBuilder. ["sh" "-c"
                                            (str "JAVA_TOOL_OPTIONS=\"${JAVA_TOOL_OPTIONS:-} -Djava.io.tmpdir=$PWD\" "
                                                 "exec tlc -deadlock -workers 1 -metadir \"$PWD/states\" -config \"$1.cfg\" \"$1.tla\"")
                                            "tlc" module])
                      (.directory dir)
                      (.redirectErrorStream true)
                      (.redirectOutput out)))]
    (.waitFor p)
    (slurp out)))

(defn- said
  "TLC's output -> {:matched {trace [n positions]} :there {trace text} :done? :error}:
  how far each trace was matched (the last said is the furthest), what the specification's
  state was there, whether the search ended, and what TLC said went wrong."
  [out]
  (let [;; a value TLC prints over several lines goes on in lines that begin with a space
        blocks (reduce (fn [acc line]
                         (if (and (seq acc) (str/starts-with? line " "))
                           (update acc (dec (count acc)) str "\n" line)
                           (conj acc line)))
                       [] (str/split-lines out))
        ints   #(mapv parse-long (re-seq #"\d+" %))]
    (reduce (fn [acc block]
              (let [flat (str/replace block #"\s+" " ")]
                (cond
                  (str/starts-with? flat "<<\"matched\",")
                  (let [[t n & positions] (ints flat)] (assoc-in acc [:matched t] [n (vec positions)]))
                  (re-find #"^<< ?\"there\"," flat)
                  (let [[_ t there] (re-matches #"(?s)<< ?\"there\",\s*(\d+),\s*(.*?)\s*>>" block)]
                    (assoc-in acc [:there (parse-long t)] there))
                  (str/starts-with? flat "Model checking completed. No error has been found.")
                  (assoc acc :done? true)
                  (and (str/starts-with? flat "Error:") (not (:error acc)))
                  (assoc acc :error block)
                  :else acc)))
            {:matched {} :there {}} blocks)))

(defn check
  "Check `traces` (each a seq of events, maps with string keys) against `module`
  (\"CatchUp\" or \"SyncWrites\") in one run of TLC -> a result for each, in order:
  {:accepted? :events n :matched n :logs [{:name :events :matched :next event?} …]
  :there text? :devices {name label}} — `:next` the event of a log that could not be taken
  where the trace was taken furthest, `:there` the specification's state there, in which a
  device is called by `:devices`' names and a root or schema by the number of its first
  mention in the trace. `opts`: `:spec` the directory the specification is in (the knowledge
  base's spec/sync), `:model` constants to give the trace's model otherwise ({name text})."
  ([module traces] (check module traces nil))
  ([module traces {:keys [spec model]}]
   (when-not (contains? models module)
     (cli/fail (str "no trace specification for " module " (one of: " (str/join ", " (sort (keys models))) ")")))
   (let [spec   (io/file (or spec (nss/file "spec" "sync")))
         traces (mapv logs traces)
         {:keys [tla cfg names]} (module-text "Trace" module traces model)
         dir    (.toFile (Files/createTempDirectory "wiki-trace" (make-array FileAttribute 0)))]
     (try
       (doseq [m [module (str module "Trace")]]
         (let [f (io/file spec (str m ".tla"))]
           (when-not (.isFile f) (cli/fail (str "no " f)))
           (io/copy f (io/file dir (str m ".tla")))))
       (spit (io/file dir "Trace.tla") tla)
       (spit (io/file dir "Trace.cfg") cfg)
       (let [out (run-tlc dir "Trace")
             {:keys [matched there done? error]} (said out)]
         (when (or error (not done?))
           (throw (ex-info (str "TLC did not finish its search:\n" (or error out)) {:wiki/error true :exit 2 :tlc out})))
         (vec (for [[i logs] (map-indexed vector traces)
                    :let [[n positions] (get matched (inc i) [0 (vec (repeat (count logs) 0))])
                          total (reduce + (map (comp count second) logs))]]
                (cond-> {:accepted? (= n total) :events total :matched n :devices (nth names i)
                         :logs (vec (for [[[name events] at] (map vector logs positions)]
                                      (cond-> {:name name :events (count events) :matched at}
                                        (< at (count events)) (assoc :next (dissoc (nth events at) ::at)))))}
                  (and (< n total) (get there (inc i))) (assoc :there (get there (inc i)))))))
       (finally
         (doseq [^File f (reverse (file-seq dir))] (.delete f)))))))

;; --------------------------------------------------------------------- the command

(defn report
  "What `check` found of the trace `name`, as lines."
  [name {:keys [accepted? events matched logs there devices]}]
  (if accepted?
    [(str "ACCEPTED  " name "  (" events " event(s)" (when (< 1 (count logs)) (str ", " (count logs) " logs")) ")")]
    (concat
     [(str "REJECTED  " name "  (" matched " of " events " event(s) taken)")]
     (for [{:keys [name events matched next]} logs :when next]
       (str "  not taken: " (when (seq name) (str name " ")) "event " (inc matched) " of " events ": "
            (json/write-str next :escape-slash false)))
     (when there
       (cons (str "  the specification there"
                  (when (seq devices) (str " (" (str/join ", " (for [[c label] (sort devices)] (str c " is " label))) ")"))
                  ":")
             (map #(str "    " %) (str/split-lines there)))))))

(def cli-spec
  "Structured CLI specification for `wiki trace-check`."
  {:doc "check traces of the real sync (JSON lines: spec/sync/TRACE.md) as behaviours of a TLA+ module of spec/sync, with TLC: ACCEPTED, or REJECTED with how far the trace could be taken"
   :positionals [{:name "MODULE" :required true :doc "CatchUp (the copy brought up to date) or SyncWrites (the outbox)"}
                 {:name "FILE" :required true :repeat true :doc "a trace: one JSON event a line"}]
   :options [{:long "--rounds" :doc "CatchUp: take each round of a walk for a step of its own, not the one step the module has"}
             {:long "--complete" :doc "SyncWrites: the logs say every step there was (the simulator's do): nothing is supposed that they do not say"}]})

(defn run
  "wiki trace-check MODULE FILE… -> 0 where every trace is accepted, 1 where one is not,
  2 where nothing could be checked."
  [args]
  (cli/handle!
   "trace-check" cli-spec args
   (fn [{:keys [pos opts]}]
     (let [[module & files] pos]
       (when-not (tlc?)
         (cli/fail "tlc is not on PATH (TLC comes with the flake's dev shell: run this under `nix develop`, as scripts/tlc.sh does)"))
       (doseq [f files :when (not (.isFile (io/file f)))] (cli/fail (str "no such trace: " f)))
       (let [start   (System/nanoTime)
             results (check module (map #(events (slurp (io/file %))) files)
                            {:model (cond-> {}
                                      (and (= "CatchUp" module) (get opts "--rounds"))      (assoc "Fold" "FALSE")
                                      (and (= "SyncWrites" module) (get opts "--complete")) (assoc "AllSaid" "TRUE"))})]
         (doseq [[f r] (map vector files results) line (report f r)] (println line))
         (println (str (count files) " trace(s), " (reduce + (map :events results)) " event(s), "
                       (count (remove :accepted? results)) " rejected; "
                       (format "%.1f" (/ (- (System/nanoTime) start) 1e9)) " s"))
         (if (every? :accepted? results) 0 1))))))
