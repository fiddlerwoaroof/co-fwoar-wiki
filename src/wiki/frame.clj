(ns wiki.frame
  "The frame harness: a task's worlds fill a stereotype frame's slots, as proposals,
  for the session that runs the harness to judge and apply ([[frame-store-harness-for-llm-agents]]).

  **The frames are in the graph** (the operator's decisions: stereotypes are Datalog
  transactions; the point is to transact against the live database and make the
  prototype features queries). A frame is a node `frame:<id>` with :frame/kind
  (stereotype or instance), its slots nodes `frame:<id>/<name>` with :slot/of it; an
  instance names its stereotype with :frame/prototype. What is not committed is staged
  (wiki.graph.stage, graph/stage.json) and laid over every reading; `frame import`
  stages a stereotype written as JSON, and `stage commit` files the stage as a
  transaction. **Inheritance is the frame rules** (wiki.frame-rules): a slot's value
  is the frame's own filler, else its prototype's, up the chain (KR's is-a); a default
  is a filler on the stereotype; a frame's version is the transaction that last changed
  it (`changed-in`). The harness reads every frame through them (`frame-map`), and a
  world's graph_query is given them. A world's frame is pinned to the commit of its
  stereotype's version, and read through to the stereotype as it was then (`world-map`,
  ticket:8d2ad4f4).

  A world is one conversation with a model, and its log is that conversation: the
  task's data, the stereotype, then for each slot the harness's question, the reads
  the world made and its fill (operator's decisions: the log carries the reads as well
  as the fills). It is only ever added to, so every request is the last one plus what
  happened since, and the prompt is laid out for the prefix cache, most shared first:

    1. the tools (the wiki's read tools and fill_slot, by name) and the one system
       prompt every role shares;
    2. the task's data — a breakpoint after it;
    3. the stereotype, written the same way every time — a breakpoint after it;
    4. the conversation so far, whose end is a moving breakpoint (`:cache-tail`);
    5. the question about the current slot.

  A world fills its frame in a reading of its own: the graph as it is (the stage laid
  over), with the world's task and instance transacted into it and each fill as it is
  made, so its queries see what it has filled. When it ends its frame is staged; the
  log is filed under scratch/frames/tasks/<task>/.

  **A world reads under a capability of its own** (`world-token`): `allow read,embed`
  and a `confine` caveat that keeps every other world's frame, slots and items, and
  every other task, from it — its own frame and task, the stereotypes and the
  committed pages, sources and raw documents it may read. Its tools read through the
  functions made from that token (wiki.cap/authority): read_page, view_page and
  search_wiki ask `may-read?` of each page, and graph_query runs over its reading cut
  down to what the token may read (wiki.share/cut-down, as a share's queries do), so
  no sibling's work, staged or committed, is seen. The token is held in memory only:
  never in a prompt, the log or the graph, which record its id at most. What the world
  was shown — the pages it read, viewed and was given as search hits — is its
  frame's :frame/saw (and the log's `saw`), the basis for judging how independent its
  proposals are.

  A run is one world: one frame tried on a task. The point of worlds is not to commit
  to a frame too early, so the invoking session runs the harness once for each
  candidate frame on the same task description (the operator's decision), or has the
  orchestrator pick, run and judge them; the task's id is made from its text and data,
  so its worlds are filed side by side and share the cache up to the stereotype.

  A world's model loop (`run-world`) drives it through steps an agent elsewhere drives
  too, over MCP (wiki.frame-world, ticket:b4dbca50): `open-world`, `next-slot` and
  `slot-question`, `world-read!`, `fill-slot!` — one implementation of the checks, the
  record and what is laid over the reading, whoever fills the frame."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.ask :as ask]
            [wiki.cap :as cap]
            [wiki.cli :as cli]
            [wiki.extract :as extract]
            [wiki.frame-changelog :as changelog]
            [wiki.frame-rules :as frame-rules]
            [wiki.graph.commands :as graph]
            [wiki.graph.core :as g]
            [wiki.graph.overlay :as overlay]
            [wiki.graph.pipeline :as pipeline]
            [wiki.graph.stage :as stage]
            [wiki.graph.store :as store]
            [wiki.graph.temporal :as temporal]
            [wiki.models :as models]
            [wiki.namespaces :as nss]
            [wiki.plugin :as plugin]
            [wiki.share :as share]
            ;; loaded for the script it registers, check-quotes, which a frame may name
            [wiki.quotes]
            [wiki.text :as text])
  (:import (java.security MessageDigest)))

(def spec
  "The harness's prompts and its tools (resources/wiki/frame.json)."
  (delay (json/read-str (slurp (io/resource "wiki/frame.json")))))

(defn rules
  "The frame rules, as Datalog (wiki.frame-rules)."
  []
  frame-rules/rules)

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- fill-in
  "A template with each {key} replaced by its value."
  [template m]
  (reduce-kv (fn [s k v] (str/replace s (str "{" (name k) "}") (str v))) template m))

(defn scratch
  "Where the worlds' logs are filed: scratch/frames/ (gitignored)."
  ^java.io.File []
  (io/file nss/*root* "scratch" "frames"))

(defn- sha256 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn- canonical
  "A JSON value with its objects' keys sorted, as text: the same value, the same bytes."
  [v]
  (cond (map? v)        (str "{" (str/join "," (for [k (sort (keys v))] (str (json/write-str (str k)) ":" (canonical (get v k))))) "}")
        (sequential? v) (str "[" (str/join "," (map canonical v)) "]")
        :else           (json/write-str v)))

(defn version
  "A fingerprint of what a frame says (its map, `frame-map`, without where it was read
  from): a world's file is named by it, and the same frame read anywhere has the same."
  [st]
  (subs (sha256 (canonical (dissoc st "ref" "changed_in" "pin"))) 0 12))

;; ---------------------------------------------------------------- the frames

(defn frame-ref "The ref of frame `id`." [id] (str "frame:" id))

(defn- id-of [ref] (if (str/starts-with? ref "frame:") (subs ref 6) ref))

(defn- attr-of
  "A frame's attribute `a` through the rules: its own, else its prototype's up the
  chain. -> its values (a set; one for an attribute of one value)."
  [db fe a]
  (set (map first (d/q '[:find ?v :in $ % ?f ?a :where (frame-attr ?f ?a ?v ?unused1)] db (rules) fe a))))

(defn changed-in
  "A frame's version: the transaction that last changed it, its slots or its
  prototypes' — said as the file it came from and the commit that has it, where one does
  ([[facts#79dc517b]]); with `own?`, the frame and its slots alone, not its prototypes.
  -> {\"tx\" n \"file\" path \"commit\" sha} or nil."
  ([db fe] (changed-in db fe false))
  ([db fe own?]
   (when-let [tx (ffirst (if own?
                           (d/q '[:find (max ?tx) :in $ ?p
                                  :where (or-join [?p ?tx] [?p _ _ ?tx] (and [?s :slot/of ?p] [?s _ _ ?tx]))
                                  [?tx :tx/file _]]
                                db fe)
                           (d/q '[:find (max ?tx) :in $ % ?f
                                  :where (frame-chain ?f ?p)
                                  (or-join [?p ?tx] [?p _ _ ?tx] (and [?s :slot/of ?p] [?s _ _ ?tx]))
                                  ;; what a file said, not what was derived from it
                                  [?tx :tx/file _]]
                                db (rules) fe)))]
     (let [t (d/entity db tx)]
       (cond-> {"tx" tx}
         (:tx/file t)   (assoc "file" (:tx/file t))
         (:tx/commit t) (assoc "commit" (:tx/commit t)))))))

(defn- chain
  "A frame's entity and its prototypes', nearest first."
  [db fe]
  (loop [f fe out []]
    (if (or (nil? f) (some #{f} out))
      out
      (recur (ffirst (d/q '[:find ?p :in $ ?f :where [?f :frame/prototype ?p]] db f)) (conj out f)))))

(defn- gates-of
  "A frame's gates, as canonical JSON: the gates of a kind are the nearest frame's in
  its chain that has one of that kind — its own, else its prototype's (as a slot's
  filler is) — so a sub-stereotype narrows its prototype with gates of kinds of its
  own and changes one of its prototype's by giving that kind again."
  [db fe]
  (let [kind (fn [g] (ffirst (json/read-str g)))]
    (sort (reduce (fn [acc gs]
                    (let [have (set (map kind acc))]
                      (into acc (remove #(have (kind %)) gs))))
                  []
                  (for [f (chain db fe)]
                    (sort (map first (d/q '[:find ?g :in $ ?f :where [?f :frame/gate ?g]] db f))))))))

(defn frame-map
  "A frame as the harness reads it, every attribute and slot through the frame rules
  (so an instance shows its stereotype's defaults where it has none of its own):
  {\"id\" \"ref\" \"kind\" \"title\" \"doc\" \"applies\" {\"text\" \"gates\"} \"evidence\"
  \"prototype\" \"scripts\" \"slots\" [{\"name\" \"question\" \"shape\" \"default\" \"marker\"
  \"reads\" \"makes\" \"evidence\" \"mandatory\" \"critical\" \"cost\" \"after\" \"value\" \"status\" \"from\"}]
  \"changed_in\"}, or nil when there is no such frame. The slots are in :slot/order;
  `agenda` ranks them as a world is asked them."
  [db ref]
  (when-let [fe (d/entid db [:node/ref ref])]
    (when (seq (attr-of db fe :frame/kind))
      (let [one    (fn [a] (first (sort (attr-of db fe a))))
            names  (map first (d/q '[:find ?n :in $ % ?f :where (frame-slot ?f ?n)] db (rules) fe))
            sattr  (fn [n a] (first (d/q '[:find ?v ?from :in $ % ?f ?n ?a :where (slot-attr ?f ?n ?a ?v ?from)]
                                         db (rules) fe n a)))
            sattrs (fn [n a] (vec (sort (map first (d/q '[:find ?v :in $ % ?f ?n ?a :where (slot-attr ?f ?n ?a ?v ?unused4)]
                                                        db (rules) fe n a)))))
            refof  (fn [e] (:node/ref (d/entity db e)))
            kind   (one :frame/kind)
            slots  (for [n names
                         :let [[v from] (sattr n :slot/value)
                               own?     (= from fe)
                               status   (when own? (first (sattr n :slot/status)))]]
                     (into (sorted-map)
                           (remove (comp nil? second))
                           {"name" n
                            "order" (first (sattr n :slot/order))
                            "question" (first (sattr n :slot/question))
                            "shape" (first (sattr n :slot/shape))
                            "marker" (first (sattr n :slot/marker))
                            "reads" (not-empty (sattrs n :slot/reads))
                            "makes" (first (sattr n :slot/makes))
                            "evidence" (first (sattr n :slot/evidence))
                            ;; the agenda's keys (SCH-2): unset, optional and unranked
                            "mandatory" (first (sattr n :slot/mandatory))
                            "critical" (first (sattr n :slot/critical))
                            "cost" (first (sattr n :slot/cost))
                            ;; the slots it is asked after (names; its own, else inherited)
                            "after" (not-empty (sattrs n :slot/after))
                            ;; a stereotype's own filler is its default; an instance's, a proposal
                            "default" (when (and v (or (not own?) (= kind "stereotype"))) v)
                            "value" (when (and v own? (not= kind "stereotype")) v)
                            "status" status
                            "from" (when (and v (not own?)) (refof from))}))
            proto  (first (attr-of db fe :frame/prototype))
            gates  (gates-of db fe)
            scripts (sort (map first (d/q '[:find ?s :in $ % ?f :where (frame-chain ?f ?p) [?p :frame/script ?s]]
                                          db (rules) fe)))
            ev     (one :frame/evidence)
            ;; the phase of a task's run it is for (its own, else its prototype's; entry at the top)
            phase  (or (d/q '[:find ?v . :in $ % ?f :where (frame-attr ?f :frame/phase ?v ?unused2)] db (rules) fe) "entry")
            order  (d/q '[:find ?v . :in $ % ?f :where (frame-attr ?f :frame/order ?v ?unused3)] db (rules) fe)]
        (into (sorted-map)
              (remove (comp nil? second))
              {"id" (id-of ref) "ref" ref "kind" kind
               "title" (one :frame/title) "doc" (one :frame/doc)
               "applies" (when (or (one :frame/applies) (seq gates))
                           (cond-> {}
                             (one :frame/applies) (assoc "text" (one :frame/applies))
                             (seq gates) (assoc "gates" (mapv json/read-str gates))))
               "evidence" (when ev (try (json/read-str ev) (catch Exception _ ev)))
               "prototype" (when proto (refof (if (map? proto) (:db/id proto) proto)))
               "scripts" (when (seq scripts) (vec scripts))
               "phase" (when (= kind "stereotype") phase)
               "order" (when (= kind "stereotype") order)
               "slots" (vec (sort-by (fn [s] [(or (get s "order") Long/MAX_VALUE) (get s "name")]) slots))
               "changed_in" (changed-in db fe)})))))

(defn stereotypes
  "The stereotypes in the graph (the stage laid over), by id."
  [db]
  (vec (sort-by #(get % "id")
                (keep #(frame-map db %)
                      (map first (d/q '[:find ?r :where [?f :frame/kind "stereotype"] [?f :node/ref ?r]] db))))))

(defn entry-stereotypes
  "The stereotypes of a run's entry phase: those the orchestrator picks among."
  [db]
  (filterv #(= "entry" (get % "phase")) (stereotypes db)))

(defn phases
  "What follows a world's frame: the apply stereotypes, then the cleanup ones, each phase
  in its order (`:frame/order`, then id). -> [{\"id\" \"phase\" \"title\"}]."
  [db]
  (vec (for [ph ["apply" "cleanup"]
             st (sort-by (juxt #(or (get % "order") Long/MAX_VALUE) #(get % "id"))
                         (filter #(= ph (get % "phase")) (stereotypes db)))]
         (select-keys st ["id" "phase" "title"]))))

(defn stereotype
  "The stereotype `id` (or a frame:<id> ref), read through the rules."
  [db id]
  (let [st (frame-map db (frame-ref (id-of id)))]
    (when-not (and st (= "stereotype" (get st "kind")))
      (fail "no stereotype '" id "' in the graph (frame stereotypes lists them; frame import stages one)"))
    (when-not (seq (get st "slots")) (fail "stereotype '" id "' has no slots"))
    st))

;; ------------------------------------------------------------------ the agenda
;;
;; A world is asked its frame's slots in the order the agenda ranks them (SCH-2 of
;; [[frame-store-harness-spec]], from Fahlman: ask mandatory, critical, cheap slots
;; first), lexicographically:
;;
;;   1. mandatory before optional                    :slot/mandatory
;;   2. of the mandatory, one with no default first  (a missing default mandates attention)
;;   3. higher critical first; an unset one last     :slot/critical, 0-9
;;   4. lower cost first; an unset one last          :slot/cost, 0-9
;;   5. the frame's own order                        :slot/order, then the name
;;
;; Every key is inherited through the frame rules. A stereotype that sets none of them
;; is asked in its :slot/order, as before them; key 2 is the mandatory slots' alone, so
;; a default on an optional slot moves nothing.
;;
;; Above the ranking stand the slots' dependencies (:slot/after, names of slots of the
;; same frame, ticket:19c2de3d): the agenda is a topological order, a slot never asked
;; before every slot it names, and among the slots whose dependencies are all asked the
;; ranking picks the next. So a mandatory slot waits for what it depends on. A frame
;; with no :slot/after is asked by its ranking alone, as before. A name the frame has no
;; slot for, or a cycle, is refused at import (`after-problems`); should one reach the
;; graph by another way, the agenda ignores the unknown name and breaks the cycle at
;; its best-ranked slot, so that every slot is still asked once.

(defn- ranked
  "The slots in the order of the ranking alone (keys 1-5)."
  [slots]
  (->> slots
       (map-indexed (fn [i s]
                      (let [m? (true? (get s "mandatory"))]
                        [[(if m? 0 1)
                          (if (and m? (some? (get s "default"))) 1 0)
                          (- (or (get s "critical") -1))
                          (or (get s "cost") 10)
                          i]
                         s])))
       (sort-by first)
       (mapv second)))

(defn agenda
  "The slots of a frame (`frame-map`'s) in the order a world is asked them: each after
  every slot it names in \"after\", and otherwise by the ranking."
  [st]
  (let [slots (ranked (get st "slots"))
        known (set (map #(get % "name") slots))
        deps  (fn [s] (filter known (get s "after")))]
    (loop [left slots asked #{} out []]
      (if (empty? left)
        out
        (let [s (or (first (filter #(every? asked (deps %)) left)) (first left))]
          (recur (vec (remove #(identical? s %) left)) (conj asked (get s "name")) (conj out s)))))))

(defn after-problems
  "What is wrong with the slots' dependencies (\"after\"), each slot a map with
  \"name\" and \"after\": a name no slot has (unless `unknown` is :own, when the slots
  are not all the frame's and a name outside them cannot be judged), a slot after
  itself, a cycle. -> messages."
  ([slots] (after-problems slots :all))
  ([slots unknown]
    (let [known (set (map #(get % "name") slots))
          deps  (into {} (map (juxt #(get % "name") #(set (get % "after")))) slots)
          cycle (fn [start]
                  ;; a path from start back to start, through deps, or nil
                  (loop [stack [[start [start]]] seen #{}]
                    (when-let [[n path] (peek stack)]
                      (let [stack (pop stack)
                            nexts (filter known (get deps n))]
                        (if-let [back (some #{start} nexts)]
                          (conj path back)
                          (recur (into stack (for [m nexts :when (not (seen m))] [m (conj path m)]))
                                 (conj seen n)))))))]
      (concat
       (for [{:strs [name after]} slots, a after :when (and (= :all unknown) (not (known a)))]
         (str "slot " name " is after " a ", which the frame has no slot for"))
       (for [{:strs [name after]} slots :when (some #{name} after)]
         (str "slot " name " is after itself"))
       (when-let [c (first (keep #(let [c (cycle %)] (when (> (count c) 2) c)) (sort known)))]
         [(str "the slots' dependencies make a cycle: " (str/join " -> " c))])))))

(defn mandatory-open
  "The mandatory slots a world left open: never filled, or filled with status open.
  `fills` are a world's record's fills; without them, `st` is an instance read through
  the rules and its own fillers are what it filled. -> slot names, in the agenda's order."
  ([fr] (vec (for [s (agenda fr)
                   :when (and (true? (get s "mandatory"))
                              (or (nil? (get s "value")) (= "open" (get s "status"))))]
               (get s "name"))))
  ([st fills]
   (let [settled (set (keep #(when (not= "open" (get % "status")) (get % "slot")) fills))]
     (vec (for [s (agenda st)
                :when (and (true? (get s "mandatory")) (not (settled (get s "name"))))]
            (get s "name"))))))

;; ------------------------------------------------------------------ the pins
;;
;; A world's frame records what its stereotype was when the world read it
;; (ticket:8d2ad4f4): the commit of the transaction that last changed the stereotype's
;; chain — its version ([[facts#79dc517b]]) — and its fingerprint (`version`). What the
;; frame inherits is read as of that commit, from a store that keeps its history
;; (wiki.graph.temporal), never from the stereotype as it is now: a stereotype changed
;; since does not change what an old world reads (the spec's SEM-4). Where the past
;; cannot be read — no store with history here, a pin the store cannot reach, a world
;; with no pin — the frame is read live and the reading says so (`world-map`'s "pin").

(defn- git-out [& args]
  (try (let [{:keys [exit out]} (apply sh/sh "git" "--no-optional-locks" (concat args [:dir (str nss/*root*)]))]
         (when (zero? exit) (not-empty (str/trim out))))
       (catch Exception _ nil)))

(defn- committed-in
  "The commit that brought the transaction file `file` in, where it is committed and the
  working tree holds it as committed (a committed file's statements never change): what
  a graph folded from the files, whose transactions name no commit, pins to."
  [file]
  (when (and file (str/starts-with? file "graph/llm/")
             (git-out "ls-files" "--error-unmatch" "--" file)
             (nil? (git-out "status" "--porcelain" "--" file)))
    (git-out "log" "--diff-filter=A" "--format=%H" "-1" "--" file)))

(defn pin-of
  "The pin a world's frame records for the stereotype `st` (as `frame-map` read it):
  {\"commit\" the commit of the transaction that last changed its chain, \"version\" its
  fingerprint}. No commit where that change is not committed (the stage, a file not yet
  committed): the world is then read live."
  [st]
  (let [{:strs [commit file]} (get st "changed_in")
        c (or commit (committed-in file))]
    (cond-> {"version" (version st)} c (assoc "commit" c))))

(def ^:private uncommitted
  "Why a world whose stereotype was not committed is read live."
  "its stereotype was not committed when the world ran, so it has no commit to be read at")

(defn- short-commit [c] (subs c 0 (min 8 (count c))))

(defn- at-commit
  "The graph as of `commit`, from the store that keeps its history -> {:db} or {:why}."
  [commit]
  (try {:db (:db (temporal/as-of (temporal/present) commit))}
       (catch clojure.lang.ExceptionInfo e {:why (ex-message e)})))

(def ^:private inherited-attrs
  "A frame map's keys an instance inherits, and the attributes that would make them its own."
  {"doc" [:frame/doc] "applies" [:frame/applies :frame/gate] "evidence" [:frame/evidence] "scripts" [:frame/script]})

(defn- through-pin
  "An instance's map read now (`live`), what it inherits taken instead from `st`, its
  stereotype's map as of the pin: its own fillers kept (a slot the stereotype then had
  not, too), every other slot and attribute the stereotype's then. `e` the instance's
  entity."
  [live st e]
  (let [mine   (into {} (for [s (get live "slots") :when (contains? s "value")] [(get s "name") s]))
        names  (set (map #(get % "name") (get st "slots")))
        slots  (concat
                (for [s (get st "slots") :let [m (mine (get s "name"))]]
                  (if m
                    (merge (dissoc s "default" "from" "status") (select-keys m ["value" "status"]))
                    (cond-> (dissoc s "status" "value")
                      (contains? s "default") (assoc "from" (or (get s "from") (get st "ref"))))))
                (for [[n m] mine :when (not (names n))] m))]
    (into (sorted-map)
          (remove (comp nil? second))
          (merge live
                 (into {} (for [[k attrs] inherited-attrs :when (not-any? #(seq (get e %)) attrs)] [k (get st k)]))
                 {"slots" (vec (sort-by (fn [s] [(or (get s "order") Long/MAX_VALUE) (get s "name")]) slots))}))))

(defn world-map
  "A frame as `frame-map` reads it, a world's frame read through its pin: what it
  inherits is its stereotype's chain as of the commit pinned, its own fillers over it.
  An instance's map says how it was read under \"pin\": {\"reading\" \"pin\" or \"live\",
  \"commit\" and \"version\" pinned (where they are), \"now\" the stereotype's version
  now, \"why\" (read live: why)}. It is read live, and says why, where the world has no
  pin (made before pins), no commit (its stereotype was not committed when it ran), or
  the past cannot be read here (no store with history), or the store's stereotype as of
  the commit is not the version pinned."
  [db ref]
  (when-let [fr (frame-map db ref)]
    (let [proto (get fr "prototype")]
      (if (or (not= "instance" (get fr "kind")) (nil? proto))
        fr
        (let [e      (d/entity db [:node/ref (get fr "ref")])
              commit (:frame/pinned-to e)
              pinned (:frame/pinned-version e)
              now    (some-> (frame-map db proto) version)
              said   (cond-> {} commit (assoc "commit" commit) pinned (assoc "version" pinned) now (assoc "now" now))
              live   (fn [why] (assoc fr "pin" (assoc said "reading" "live" "why" why)))]
          (cond
            (and (nil? commit) (nil? pinned)) (live "made before worlds were pinned: no pin is recorded")
            (nil? commit) (live uncommitted)
            :else
            (let [{pdb :db why :why} (at-commit commit)
                  st (when pdb (frame-map pdb proto))]
              (cond
                why        (live (str "the past cannot be read here: " why))
                (nil? st)  (live (str "the store holds no " proto " as of " (short-commit commit)))
                (and pinned (not= pinned (version st)))
                (live (str "the store's " proto " as of " (short-commit commit) " is version " (version st)
                           ", not the version pinned"))
                :else
                (assoc (through-pin fr st e)
                       "changed_in" (changed-in db (:db/id e) true)
                       "pin" (cond-> (assoc said "reading" "pin")
                               ;; how much it has changed since, for an upgrade (`frame changelog`)
                               (and now (not= now pinned))
                               (assoc "changes" (get (changelog/changelog st (frame-map db proto)) "count"))))))))))))

(defn pin-text
  "What a world's frame is pinned to and how it was read, in a sentence (a map's \"pin\")."
  [{:strs [reading commit version why now] :as p}]
  (str (cond commit  (str "Pinned to commit " (short-commit commit) " (its stereotype's version " version ")")
             version (str "Not pinned to a commit (its stereotype's version " version ")")
             :else   "Not pinned")
       (if (= "pin" reading) ": read at the pin" (str ": read live — " why))
       (cond (or (nil? now) (nil? version)) ""
             (= now version) "; the stereotype is still that version"
             (= "pin" reading) (str "; the stereotype has changed since (now version " now
                                    (when-let [n (get p "changes")]
                                      (str ": " n " change" (when (not= 1 n) "s") ", which frame changelog lists"))
                                    ")")
             :else (str "; the stereotype has changed since (now version " now
                        "): what this reading inherits is not what the world saw"))
       "."))

;; ------------------------------------------------------------- the changelog
;;
;; A stereotype's changelog (ticket:9fc5c1ac) is the difference between its readings at
;; two commits (wiki.frame-changelog), each read through the rules as of its commit from
;; the store that keeps history, as a world's pin is (`at-commit`); now is the graph as a
;; command reads it. Never stored: computed when asked.

(defn- now? [at] (or (nil? at) (= "now" (str/trim (str at)))))

(defn- read-at
  "`db` (the graph now) where `at` is now, else the graph as of the commit `at` names ->
  {:db :moment {\"commit\" \"asked\"}}. Fails, saying why, where the past cannot be read."
  [db at]
  (if (now? at)
    {:db db :moment {}}
    (let [{pdb :db c :asked why :why}
          (try (temporal/as-of (temporal/present) at)
               (catch clojure.lang.ExceptionInfo e {:why (ex-message e)}))]
      (when why (fail "the graph cannot be read as of " at ": " why))
      {:db pdb :moment {"commit" c "asked" at}})))

(defn- prototype-chain
  "The refs of the frames `ref` inherits from as read in `db`, nearest first."
  [db ref]
  (loop [r (get (frame-map db ref) "prototype") out []]
    (if (or (nil? r) (some #{r} out)) out (recur (get (frame-map db r) "prototype") (conj out r)))))

(defn- before-last-change
  "The commit a changelog of `st` (read at `to`) begins at by default: the parent of the
  commit of the transaction that last changed its chain (`pin-of`), so the changelog is
  what that change did; HEAD where the last change is not committed (read now: the stage,
  a file not yet committed). nil where that commit has no parent: before it, nothing."
  [st to]
  (let [c (get (pin-of st) "commit")]
    (cond
      c          (git-out "rev-parse" "-q" "--verify" (str c "^"))
      (now? to)  "HEAD"
      :else      (fail "the last change of " (get st "ref") " as of " to " names no commit: give FROM"))))

(defn stereotype-changelog
  "The changelog of the frame `ref` (a stereotype, or any frame) between two moments —
  `from` and `to`, each a commit, a day or \"now\" (`to` nil: now; `from` nil: before
  its last change, `before-last-change`) — read in `db`, the graph now: `changelog`'s map,
  each change marked with the frame of the chain it came from, and {\"ref\" \"from\" \"to\"}
  (each moment's commit, what was asked, the frame's version then, or \"absent\")."
  [db ref from to]
  (let [{tdb :db tm :moment} (read-at db to)
        new  (or (frame-map tdb ref) (fail "no frame " ref (if (now? to) " in the graph" (str " as of " to))))
        from (if (some? from) from (before-last-change new to))
        {fdb :db fm :moment} (when from (read-at db from))
        old  (when fdb (frame-map fdb ref))
        up   (distinct (concat (prototype-chain tdb ref) (when fdb (prototype-chain fdb ref))))
        said (fn [m fr] (merge m (if fr {"version" (version fr)} {"absent" true})))]
    (assoc (changelog/attribute (changelog/changelog old new) ref
                                (for [p up] [p (changelog/changelog (when fdb (frame-map fdb p)) (frame-map tdb p))]))
           "ref" ref
           "from" (if from (said fm old) {"asked" "before its first commit" "absent" true})
           "to" (said tm new))))

(defn world-changelog
  "The changelog of a world's stereotype from the commit its frame is pinned to to `to`
  (nil: now) — what an upgrade of the world reads (VER-4). `ref` the world's frame. Fails,
  saying why, where the world has no pin to begin at."
  [db ref to]
  (let [e      (d/entity db [:node/ref ref])
        proto  (get (frame-map db ref) "prototype")
        commit (:frame/pinned-to e)
        pinned (:frame/pinned-version e)]
    (cond
      (nil? proto)  (fail ref " names no stereotype")
      (nil? commit) (fail ref " has no commit to begin at: "
                          (if pinned uncommitted "made before worlds were pinned: no pin is recorded")
                          " (frame changelog " proto " FROM TO compares two commits)"))
    (let [log (stereotype-changelog db proto commit to)
          v   (get-in log ["from" "version"])]
      (cond-> (assoc log "world" ref)
        (and pinned v (not= v pinned))
        (assoc "note" (str "The store's " proto " as of the pin is version " v ", not the version pinned ("
                           pinned "): the changelog begins at what the store holds."))))))

(defn- lookup [ref] [":node/ref" ref])

(defn- ordered-map
  "An array-map of the pairs `xform` keeps, in order (key order is written out)."
  [xform pairs]
  (apply array-map (mapcat identity (sequence xform pairs))))

(defn- check-after!
  "Refuse a stereotype whose slots' dependencies name no slot of the frame or make a
  cycle: its own slots laid over its prototype's as `db` reads them (a slot that gives
  no \"after\" keeping its prototype's). Where the prototype's slots are not known (no
  `db`, or none there yet), a name outside its own slots is let by."
  [db id prototype slots]
  (let [inherited (when (and db prototype)
                    (get (frame-map db (frame-ref (id-of prototype))) "slots"))
        merged    (reduce (fn [m {:strs [name] :as s}]
                            (assoc m name (if (contains? s "after") s (merge (get m name) s))))
                          (into (sorted-map) (map (juxt #(get % "name") identity)) inherited)
                          slots)
        problems  (after-problems (vals merged) (if (and prototype (nil? inherited)) :own :all))]
    (when (seq problems)
      (fail "stereotype '" id "': " (str/join "; " problems)))))

(defn stereotype-tx
  "A stereotype written as JSON — {\"id\" \"title\" \"doc\" \"applies\" {\"text\" \"gates\"}
  \"evidence\" \"prototype\" \"scripts\" [names] \"phase\" \"order\" \"slots\" [{\"name\" \"question\" \"shape\"
  \"default\" \"marker\" \"reads\" [fields] \"makes\" \"evidence\" \"order\" \"mandatory\" true|false
  \"critical\" 0-9 \"cost\" 0-9 \"after\" [slot names]}]} — as tx-data in the LLM layer's form: the frame,
  then a node for each slot, its default its filler. -> JSON-shaped items.

  With `db`, a sub-stereotype's \"after\" is checked against its prototype's slots as
  `db` reads them (their dependencies inherited where it gives none); without, or where
  `db` has no such prototype, a name not among its own slots cannot be checked and is let
  by, but its own slots must still make no cycle."
  ([st] (stereotype-tx st nil))
  ([{:strs [id title doc applies evidence prototype scripts phase order slots]} db]
  (when (str/blank? (str id)) (fail "a stereotype needs an id"))
  (when-not (seq slots) (fail "stereotype '" id "' has no slots"))
  (when-let [dups (seq (for [[n c] (frequencies (map #(get % "name") slots)) :when (> c 1)] n))]
    (fail "stereotype '" id "' names a slot twice: " (str/join ", " dups)))
  (doseq [{:strs [name mandatory critical cost after]} slots]
    (when-not (or (nil? after) (and (sequential? after) (every? string? after)))
      (fail "stereotype '" id "', slot " name ": after is a list of slot names"))
    (when-not (or (nil? mandatory) (boolean? mandatory))
      (fail "stereotype '" id "', slot " name ": mandatory is true or false"))
    (doseq [[k v] [["critical" critical] ["cost" cost]]]
      (when-not (or (nil? v) (and (integer? v) (<= 0 v 9)))
        (fail "stereotype '" id "', slot " name ": " k " is a whole number from 0 to 9"))))
  (check-after! db id prototype slots)
  (let [ref (frame-ref id)]
    (into [(ordered-map
                 (remove (comp nil? second))
                 [[":node/ref" ref] [":frame/kind" "stereotype"] [":frame/title" title] [":frame/doc" doc]
                  [":frame/applies" (get applies "text")]
                  [":frame/gate" (when (seq (get applies "gates")) (mapv canonical (get applies "gates")))]
                  [":frame/evidence" (when evidence (canonical evidence))]
                  [":frame/script" (when (seq scripts) (vec scripts))]
                  [":frame/phase" phase]
                  [":frame/order" order]
                  [":frame/prototype" (when prototype (lookup (frame-ref (id-of prototype))))]])]
          (map-indexed (fn [i {:strs [name question shape default marker reads makes evidence order mandatory critical cost after]}]
                         (ordered-map
                               (remove (comp nil? second))
                               [[":node/ref" (str ref "/" name)] [":slot/of" (lookup ref)] [":slot/name" name]
                                ;; a sub-stereotype's slot keeps its prototype's place unless it says
                                ;; one; a slot new to it comes after the prototype's
                                [":slot/order" (or order (when-not prototype (inc i)))] [":slot/question" question] [":slot/shape" shape]
                                [":slot/value" (when (some? default) (if (string? default) default (canonical default)))]
                                [":slot/marker" marker]
                                [":slot/reads" (when (seq reads) (vec reads))] [":slot/makes" makes]
                                [":slot/evidence" evidence]
                                [":slot/mandatory" mandatory] [":slot/critical" critical] [":slot/cost" cost]
                                [":slot/after" (when (seq after) (vec after))]]))
                       slots)))))

;; ------------------------------------------------------------- when it applies

;; A stereotype says when it applies (the operator's decision): in words, under
;; "applies" "text", for whoever picks the frames, and by deterministic gates,
;; "applies" "gates", checked against the task — each gate a map of one kind:
;;
;;   {"data_min": n} {"data_max": n}      how many documents the task is given
;;   {"data_namespace": ["source" "raw"]} every document's ref in one of these
;;                                        namespaces ("wiki" for a page)
;;   {"data_suffix": [".md" ".txt"]}      every document's ref ending so
;;   {"task_mentions": ["ingest" "add"]}  the task's text has one of these words
;;   {"task_lacks": ["recipe"]}           the task's text has none of these words
;;
;; The gates of a frame are inherited by kind, as a slot's filler is: a frame's
;; own gates of a kind, else its prototype's of that kind, up the chain. A
;; sub-stereotype narrows its prototype with gates of new kinds, and changes one of
;; its prototype's by giving its kind again ({"data_min": 0} over {"data_min": 1}).
;;
;; A frame applies when every gate passes; a gate of a kind not known fails.

(defn- ref-namespace [ref]
  (let [i (str/index-of ref ":")] (if i (subs ref 0 i) "wiki")))

(defn- words [s] (set (remove str/blank? (str/split (str/lower-case (str s)) #"[^\p{L}\p{N}]+"))))

(defn gate-passes?
  "Does one gate pass for a task (its text) and its documents ([{:ref}])?"
  [gate task docs]
  (let [[kind arg] (first gate)
        refs (map :ref docs)]
    (and (= 1 (count gate))
         (case kind
           "data_min"       (>= (count refs) arg)
           "data_max"       (<= (count refs) arg)
           "data_namespace" (every? #(contains? (set arg) (ref-namespace %)) refs)
           "data_suffix"    (every? (fn [r] (some #(str/ends-with? r %) arg)) refs)
           "task_mentions"  (boolean (some (words task) (map str/lower-case arg)))
           "task_lacks"     (not (some (words task) (map str/lower-case arg)))
           false))))

(defn applies
  "How a stereotype's gates come out for a task: {:applies? bool :gates [[gate pass?] ...]
  :text the words for whoever picks}."
  [st task docs]
  (let [gs (vec (for [g (get-in st ["applies" "gates"])] [g (gate-passes? g task docs)]))]
    {:applies? (every? second gs) :gates gs :text (get-in st ["applies" "text"])}))

;; ------------------------------------------------------------------ the prompt

(defn render-scripts
  "The scripts a frame names, as its world is told of them: what each does and its
  arguments, from what registered it (wiki.plugin/script!) — never its code."
  [st]
  (let [sp @spec reg (plugin/scripts)]
    (when (seq (get st "scripts"))
      (apply str (get sp "scripts_header")
             (for [n (get st "scripts") :let [{:keys [doc args]} (get reg n)]]
               (if-not doc
                 (fill-in (get sp "script_missing") {:name n})
                 (str (fill-in (get sp "script_block") {:name n :doc doc})
                      (apply str (for [{a :name ad :doc req :required?} args]
                                   (fill-in (get sp "script_arg")
                                            {:name a :doc (str ad (when (false? req) " (optional)"))}))))))))))

(defn run-script
  "Invoke a script the frame `st` names, with a world's arguments -> the description
  of the invocation (what the script did, or why it was not run), as text."
  [st {:strs [script arguments]}]
  (let [{:keys [run args] :as reg} (get (plugin/scripts) script)
        given (cond (map? arguments) arguments
                    (string? arguments) (try (json/read-str arguments) (catch Exception _ nil))
                    (nil? arguments) {}
                    :else nil)
        names (set (map :name args))
        missing (when (map? given)
                  (for [{:keys [name required?]} args :when (not (false? required?))
                        :when (str/blank? (str (get given name)))] name))
        unknown (when (map? given) (remove names (keys given)))]
    (cond
      (not (some #{script} (get st "scripts")))
      (str "error: this frame names no script \"" script "\"; it names: " (str/join ", " (get st "scripts")))
      (nil? reg) (str "error: the script \"" script "\" is not available here")
      (not (map? given)) "error: give the arguments as an object, name -> value"
      (seq unknown) (str "error: \"" script "\" takes no argument " (str/join ", " unknown))
      (seq missing) (str "error: \"" script "\" needs " (str/join ", " missing))
      :else (try (str (run (into {} (for [[k v] given] [k (str v)]))))
                 (catch Exception e (str "error: " (or (ex-message e) (str e))))))))

(defn- after-text
  "What a slot's heading says of the slots it is asked after, or \"\"."
  [slot]
  (if-let [a (seq (get slot "after"))]
    (fill-in (get @spec "slot_after") {:slots (str/join ", " (map #(str "`" % "`") a))})
    ""))

(defn render-stereotype
  "The stereotype as the world reads it: the same bytes for the same version."
  [st]
  (let [sp @spec]
    (str
     (apply str
           (fill-in (get sp "stereotype_header")
                    {:id (get st "id") :version (version st) :title (get st "title") :doc (get st "doc")})
           (for [[i slot] (map-indexed vector (get st "slots"))]
             (str (fill-in (get sp "slot_block") {:n (inc i) :name (get slot "name")
                                                  :mandatory (str (if (true? (get slot "mandatory")) (get sp "slot_mandatory") "")
                                                                  (after-text slot))
                                                  :question (get slot "question") :shape (get slot "shape")})
                  (when-let [d (get slot "default")] (fill-in (get sp "slot_default") {:default d}))
                  (when-let [m (get slot "marker")] (fill-in (get sp "slot_marker") {:marker m}))
                  (when-let [t (get-in sp ["slot_makes" (get slot "makes")])] (fill-in t {}))
                  (when-let [r (seq (get slot "reads"))]
                    (fill-in (get sp "slot_reads") {:fields (str/join ", " (map #(str "`" % "`") r))}))
                  (when-let [e (get slot "evidence")] (fill-in (get sp "slot_evidence") {:evidence e})))))
     (render-scripts st)
     (get sp "rules_note"))))

(defn render-task
  "The task and its data: its text, then each document under its ref."
  [task docs]
  (let [sp @spec]
    (apply str (fill-in (get sp "task_header") {:task task})
           (for [{:keys [ref raw text image]} docs]
             (if image
               (fill-in (get sp "data_image_header") {:ref ref})
               (str (if raw
                      (fill-in (get sp "data_extracted_header") {:ref ref :raw raw})
                      (fill-in (get sp "data_header") {:ref ref}))
                    text "\n"))))))

(defn- slot-prompt
  "The question about `slot`, the `i`th the agenda asks; it is called by its number in
  the stereotype's text (which lists the slots in :slot/order, the same for every
  world of the stereotype). The first question says which frame is the world's."
  [st slot i instance]
  (let [n (inc (count (take-while #(not= (get slot "name") (get % "name")) (get st "slots"))))]
    (str (when (and instance (zero? i))
           (fill-in (get @spec "instance_note") {:instance instance :stereotype (get st "ref")}))
         (fill-in (get @spec "slot_prompt") {:n n :total (count (get st "slots"))
                                             :name (get slot "name") :question (get slot "question")}))))

(def ^:private breakpoint {"type" "ephemeral"})

(defn- image-part [url] {"type" "image_url" "image_url" {"url" url}})

(defn first-messages
  "A world's opening: the shared system prompt, then one user message whose parts
  are the task's data (its text, then any images it is given, as data: URLs) and the
  stereotype, each closed by a cache breakpoint, and the first slot's question after
  them."
  ([task-text stereotype-text first-question] (first-messages task-text [] stereotype-text first-question))
  ([task-text images stereotype-text first-question]
   (let [data (into [{"type" "text" "text" task-text}] (map image-part images))]
     [{"role" "system" "content" (get @spec "system_prompt")}
      {"role" "user" "content" (conj (update data (dec (count data)) assoc "cache_control" breakpoint)
                                     {"type" "text" "text" stereotype-text "cache_control" breakpoint}
                                     {"type" "text" "text" first-question})}])))

(defn- tool-name [t] (get-in t ["function" "name"]))

(defn tools
  "The tools every world has, the same for every slot and every frame, in one order:
  the wiki's read tools, fill_slot and run_script (which runs only what the frame
  names), so that worlds of different frames share the cache up to the stereotype."
  []
  (vec (sort-by tool-name (conj (vec (get @ask/spec "tools"))
                                 (get @spec "fill_tool") (get @spec "script_tool") (get @spec "view_tool")))))

;; ------------------------------------------------------------------- a world

(defn- assemble-calls
  "Tool calls from a stream's toolcall deltas (by index: an id, a name, the
  arguments' pieces)."
  [deltas]
  (let [by (reduce (fn [m {:strs [index id function]}]
                     (let [i (or index 0)]
                       (cond-> (update-in m [i :args] str (get function "arguments" ""))
                         (seq id) (assoc-in [i :id] id)
                         (seq (get function "name")) (assoc-in [i :name] (get function "name")))))
                   (sorted-map) deltas)]
    (vec (for [[i {:keys [id name args]}] by :when name]
           {"id" (or id (str "call_" i)) "type" "function"
            "function" {"name" name "arguments" (if (str/blank? args) "{}" args)}}))))

(defn- call-model
  "One request: -> {:message assistant-message :usage {...}}."
  [conn messages]
  (let [content (StringBuilder.) calls (atom []) usage (atom nil)]
    (ask/chat-stream (assoc conn :messages messages :tools (tools) :cache-tail true)
                     (fn [[kind payload]]
                       (case kind
                         "content"  (.append content (str payload))
                         "toolcall" (swap! calls into payload)
                         "usage"    (reset! usage payload)
                         nil)))
    (let [tool-calls (assemble-calls @calls)]
      {:message (cond-> {"role" "assistant" "content" (str content)}
                  (seq tool-calls) (assoc "tool_calls" tool-calls))
       :usage   (let [u @usage]
                  {"prompt" (get u "prompt_tokens" 0)
                   "cache_read" (get-in u ["prompt_tokens_details" "cached_tokens"] 0)
                   "cache_written" (get u "cache_creation_input_tokens" 0)
                   "output" (get u "completion_tokens" 0)})})))

(defn- arguments [call]
  (let [a (get-in call ["function" "arguments"])]
    (if (map? a) a (try (json/read-str (str a)) (catch Exception _ {})))))

(defn- parse-value
  "A fill's value: the JSON it holds, else its text."
  [v]
  (if (string? v)
    (let [t (str/trim v)]
      (if (or (str/starts-with? t "{") (str/starts-with? t "["))
        (try (json/read-str t) (catch Exception _ v))
        v))
    v))

(defn- read-json [rel] (json/read-str (slurp (nss/file rel))))

(defn reading
  "A world's reading: the graph `db` (the stage laid over it), on a connection that
  writes nothing (wiki.graph.overlay/laid), with what the world transacts laid over in
  turn, and what it may read of it: `authority` (wiki.cap/authority of its token;
  everything, without one). -> {:conn :vocab :namespaces :authority :cut}."
  ([db] (reading db nil))
  ([db authority]
   {:conn (overlay/laid db)
    :vocab (g/vocabulary (read-json "graph/schema.json"))
    :namespaces (read-json "namespaces.json")
    :authority (or authority {:may-read? (constantly true) :may-graph? true :may-embed? true})
    ;; the last cut made of the reading: [the db it was cut from, the cut]
    :cut (atom nil)}))

(def kept-apart
  "The refs a world's token keeps from it but for its own: every world's frame (and
  its slots and items, under it) and every task."
  ["frame:task-" "task:"])

(defn world-token
  "A world's capability: `parent` (a token its runner holds) narrowed, or one minted
  from the knowledge base's keeper (the root secret is read in this process, never
  shown) — `allow read,embed`, confined to `instance` and its task `task-id` among
  what `kept-apart` names, for a day."
  [parent instance task-id]
  (let [caveats ["allow read,embed"
                 (str "confine " (str/join "," (map cap/ref-item kept-apart)) " "
                      (str/join "," (map cap/ref-item [instance (str "task:" task-id)])))
                 (str "before " (cap/expiry "1d"))
                 (str "note a world's reading: " instance)]]
    (if parent (cap/attenuate parent caveats) (cap/mint caveats))))

(defn- visible-db
  "What a world's graph_query reads: its reading, cut down to what its token may read
  unless it may read the whole graph (the cut made again only when the reading has
  changed)."
  [{:keys [conn authority cut]}]
  (let [db @conn]
    (if (:may-graph? authority)
      db
      (let [[from made] @cut]
        (if (identical? from db)
          made
          (let [made (share/cut-down db (fn [ref] (boolean ((:may-read? authority) ref))))]
            (reset! cut [db made])
            made))))))

(defn transact!
  "Lay tx-data (JSON-shaped) over a world's reading, as a transaction file would be
  applied. -> its warnings."
  [{:keys [conn vocab namespaces]} items]
  (let [{:keys [warnings error]} (g/apply-llm! conn vocab namespaces
                                               {:file overlay/stage :committed nil
                                                :data (conj (vec items) {":db/id" "datomic.tx" ":tx/label" "a world's frame"})})]
    (cond-> (vec warnings) error (conj error))))

(defn- with-rules
  "A graph_query's inputs with the frame rules put first where its :in takes % and no
  rules were given."
  [q inputs]
  (let [qd  (try (edn/read-string q) (catch Exception _ nil))
        in  (when (vector? qd) (take-while #(not (keyword? %)) (rest (drop-while #(not= :in %) qd))))
        in  (remove #(and (symbol? %) (str/starts-with? (name %) "$")) in)]
    (if (and (= '% (first in))
             (not (and (string? (first inputs)) (re-find #"^\s*\[\s*\[" (first inputs)))))
      (into [frame-rules/text] inputs)
      (vec inputs))))

(defn- graph-read
  "A graph_query in a world's reading: its own frame's fills seen, the rules given,
  what its token may not read cut away."
  [{:keys [authority] :as rd} args]
  (let [q      (text/strip (str (get args "query" "")))
        inputs (let [i (get args "inputs")] (mapv str (cond (nil? i) [] (sequential? i) i :else [i])))]
    (if (= q "")
      "error: missing 'query'"
      (graph/query-text q (with-rules q inputs) 60 (:may-read? authority) (visible-db rd)))))

(declare as-items)

(defn- named-page
  "The page a \"ref\" names, as the graph names it — a ref, [[ref]],
  [[ref|label]] or a wiki/ path — or nil."
  [ref]
  (when (string? ref)
    (let [r (-> ref str/trim (str/replace #"^\[\[|\]\]$" "") (str/replace #"\|.*$" "") str/trim)
          r (if (and (str/starts-with? r "wiki/") (str/ends-with? r ".md")) (subs r 5 (- (count r) 3)) r)]
      (pipeline/canon r))))

(defn items-tx
  "The items of a fill of `slot` (a slot of `frame-map`) as tx-data, each an entity of its
  own, `<slot ref>#<n>` (n from 1, in the order filled), so Datalog sees what a world
  proposes ([[facts#106c167f]]): of the slot (:item/of), its place (:item/order), its JSON
  (:item/value); the page it names (:item/names, a node minted where there is none yet) —
  an object's \"ref\" (a page, an edit, a judgment), or the item itself where the slot's
  shape is `[ref]`; for a page, what its Markdown links to and cites as the pipeline reads
  a page (:item/links, :item/cites); for an edit, its old and new text. A value that is no
  list has no items, unless the slot says what it makes."
  [slot-ref slot value]
  (let [makes (get slot "makes")
        refs? (= "[ref]" (some-> (get slot "shape") str str/trim))
        v     (parse-value value)
        items (cond makes (as-items v) (sequential? v) (vec v) :else [])]
    (vec
     (map-indexed
      (fn [i it]
        (let [m     (when (map? it) it)
              names (named-page (if (and refs? (string? it)) it (get m "ref")))
              refs  (when (and names (= "page" makes) (string? (get m "markdown")))
                      (pipeline/page-refs (get m "markdown") names))
              old   (when (= "edit" makes) (get m "old"))
              new   (when (= "edit" makes) (get m "new"))]
          (ordered-map
           (remove (comp nil? second))
           [[":node/ref" (str slot-ref "#" (inc i))] [":item/of" (lookup slot-ref)] [":item/order" (inc i)]
            [":item/value" (canonical it)]
            [":item/names" (when names (lookup names))]
            [":item/links" (when (seq (:links refs)) (mapv lookup (:links refs)))]
            [":item/cites" (when (seq (:cites refs)) (mapv lookup (:cites refs)))]
            [":item/old" (when (some? old) (str old))]
            [":item/new" (when (some? new) (str new))]])))
      items))))

(defn fill-tx
  "A fill as tx-data: the instance's slot node, its value as text, its status, and the
  basis it names that the reading knows (the rest is kept in the world's log only); then
  its items, each an entity (`items-tx`), by what the frame says of the slot (`slot-map`,
  a slot of `frame-map`: what it makes, its shape)."
  ([reading instance fill] (fill-tx reading instance fill nil))
  ([{:keys [conn]} instance {:strs [slot status basis value]} slot-map]
   (let [db    @conn
         known (filter #(and (string? %) (d/entid db [:node/ref %])) basis)
         ref   (str instance "/" slot)]
     (into [(ordered-map
             (remove (comp nil? second))
             [[":node/ref" ref] [":slot/of" (lookup instance)] [":slot/name" slot]
              [":slot/value" (if (string? value) value (canonical value))]
              [":slot/status" status]
              [":slot/basis" (when (seq known) (mapv lookup known))]])]
           (items-tx ref slot-map value)))))

;; ------------------------------------------------------------ what a fill must hold
;;
;; A slot may say what its fillers are (:slot/makes) and which of their fields name
;; pages the world must have read (:slot/reads). The harness checks a fill against
;; them before it records it, and answers a fill that fails with what is wrong, so the
;; world reads what it lacks and fills again ([[facts#fda09020]], [[facts#6499c0bf]]):
;;
;;   reads  every page a named field names has been read with read_page in this world
;;   page   a new page: a "ref" no page has, its whole "markdown", with a Sources section
;;   edit   an exact replacement: "old" occurs once in the page "ref" names, "new" differs
;;
;; A list slot may be filled an item at a time (fill_slot's "more"), each item checked
;; as it comes, so a world reads before each page it writes and no one request has to
;; hold them all.

(def max-items "Items a list slot may be filled with, an item at a time." 60)

(defn page-file
  "The file a page reference names — a ref, [[ref]] or [[ref|label]], or a wiki/ path —
  canonical, or nil where it names no file."
  [ref]
  (let [r (-> (str ref) str/trim (str/replace #"^\[\[|\]\]$" "") (str/replace #"\|.*$" "") str/trim)
        r (if (and (str/starts-with? r "wiki/") (str/ends-with? r ".md")) (subs r 5 (- (count r) 3)) r)]
    (when-not (str/blank? r)
      (when-let [f (try (nss/readable-file r) (catch Exception _ nil))]
        (let [f (io/file f)] (when (.isFile f) (.getCanonicalPath f)))))))

(defn wiki-page?
  "Is `file` (canonical) a page of wiki/ — the only pages a proposal may edit (a
  federated cache, a source or a raw file is never written)?"
  [file]
  (and file (str/starts-with? (str file) (str (.getCanonicalPath (nss/file "wiki")) "/"))))

(defn- new-page-file
  "Where a new page `ref` would be written: wiki/<ref>.md, or nil when `ref` is no
  page's name (a namespace, a path, a space)."
  [ref]
  (let [r (str/trim (str ref))]
    (when (re-matches #"[a-z0-9][a-z0-9._-]*" r)
      (nss/file "wiki" (str r ".md")))))

(defn- as-items [v] (cond (sequential? v) (vec v) (nil? v) [] :else [v]))

(defn- refs-in [v] (filter #(and (string? %) (not (str/blank? %))) (if (sequential? v) v [v])))

(defn- occurrences [^String text ^String part]
  (if (= "" part) 0
      (loop [i 0 n 0] (let [j (.indexOf text part i)] (if (neg? j) n (recur (+ j (count part)) (inc n)))))))

(defn item-problems
  "What is wrong with one filler of `slot` (a map from `frame-map`) for a world that
  has read the files `read` (canonical paths) -> [text], empty when it holds."
  [slot read item]
  (let [m (when (map? item) item)]
    (vec
     (concat
      (for [field (get slot "reads")
            ref   (refs-in (get m field))
            :let  [f (page-file ref)]
            :when (and f (not (contains? read f)))]
        (str "read " ref " with read_page before naming it in " field))
      (case (get slot "makes")
        "page" (let [{:strs [ref markdown]} m f (new-page-file ref)]
                 (cond
                   (nil? m) ["each item is an object with \"ref\" and \"markdown\""]
                   (nil? f) [(str "\"" ref "\" is no page's name: a lowercase slug")]
                   (.exists f) [(str ref " is a page already: propose an edit to it instead")]
                   (str/blank? (str markdown)) [(str "give " ref "'s whole page as \"markdown\"")]
                   (not (re-find #"(?m)^## Sources\s*$" (str markdown))) [(str ref "'s page has no ## Sources section")]
                   :else []))
        "edit" (let [{:strs [ref old new]} m f (page-file ref)]
                 (cond
                   (nil? m) ["each item is an object with \"ref\", \"old\" and \"new\""]
                   (nil? f) [(str "no page " ref)]
                   (not (wiki-page? f)) [(str ref " is not a page of the wiki: only wiki/ pages are edited")]
                   (str/blank? (str old)) [(str "give the text of " ref " the edit replaces as \"old\"")]
                   (= old new) [(str "the edit of " ref " changes nothing")]
                   :else (let [n (occurrences (slurp f) (str old))]
                           (when (not= 1 n)
                             [(str "\"old\" occurs " n " times in " ref ", not once: quote it exactly, with enough around it to be unique")]))))
        [])))))

(defn fill-problems
  "What is wrong with a fill's value for `slot`: each item's problems, numbered when
  there are several."
  [slot read value]
  (let [items (if (or (get slot "makes") (sequential? value)) (as-items value) [value])]
    (vec (for [[i item] (map-indexed vector items)
               p (item-problems slot read item)]
           (if (> (count items) 1) (str "item " (inc i) ": " p) p)))))

(defn- read-files
  "The files a world has read with read_page, from its record's reads."
  [reads]
  (set (keep #(when (= "read_page" (get % "tool")) (page-file (get-in % ["arguments" "ref"]))) reads)))

(def max-images "Images a world is shown at most (view_page)." 40)

(defn- plain-ref
  "A ref as a world wrote it, without the brackets or a label."
  [ref]
  (-> (str ref) str/trim (str/replace #"^\[\[|\]\]$" "") (str/replace #"\|.*$" "") str/trim))

(defn view-page
  "What view_page shows: a page of a PDF, or an image file, given by a raw: ref, a
  source: ref (the document it was extracted from) or an image's ref -> {:what text
  :url data-url :ref the document's}, or {:error text}. `may-read?` is asked of the
  ref given and of the document shown."
  ([args] (view-page args (constantly true)))
  ([{:strs [ref page]} may-read?]
  (try
    (let [r     (plain-ref ref)
          r     (if (and (may-read? r) (str/starts-with? r "source:")) (or (extract/raw-of-source r) r) r)
          f     (when (may-read? r) (some-> (nss/readable-file r) io/file))
          name  (when f (str/lower-case (.getName f)))
          page  (when (some? page) (if (number? page) (long page) (parse-long (str/trim (str page)))))]
      (cond
        (not (and f (.isFile f))) {:error (str "error: no document " ref)}
        (str/ends-with? name ".pdf")
        (if-not page
          {:error (str "error: give the page of " r " to see (from 1, of " (extract/pdf-page-count f) ")")}
          (let [img (extract/pdf-page-image f page)]
            {:what (str "page " page " of " r " (of " (:pages img) ")") :url (extract/data-url img) :ref r}))
        (extract/image-type name) {:what r :url (extract/data-url (extract/image-file f)) :ref r}
        :else {:error (str "error: " r " is neither a PDF nor an image (png, jpeg, gif, webp)")}))
    (catch clojure.lang.ExceptionInfo e {:error (str "error: " (ex-message e))}))))

(defn- shown-refs
  "The refs a read tool's answer showed a world: the page read_page read, the hits
  search_wiki listed (none, for a refusal or an error)."
  [tool args result]
  (case tool
    "read_page"   (when-not (str/starts-with? (str result) "error:") [(plain-ref (get args "ref"))])
    "search_wiki" (keep #(second (re-find #"^\[\[(.+?)\]\] — " %)) (str/split-lines (str result)))
    nil))

(defn saw-tx
  "What a world was shown, on its frame: :frame/saw, the refs the reading knows (the
  rest is kept in the world's log only)."
  [{:keys [conn]} instance saw]
  (let [db    @conn
        known (filter #(d/entid db [:node/ref %]) (distinct saw))]
    (when (seq known)
      [(array-map ":node/ref" instance ":frame/saw" (mapv lookup known))])))

;; ------------------------------------------------------------- a world's steps
;;
;; A world is driven a step at a time — by the harness's own model loop (`run-world`),
;; or by an agent elsewhere over MCP (wiki.frame-world, ticket:b4dbca50): it is opened
;; (`open-world`), asked what to fill next (`next-slot`, `slot-question`), reads through
;; its tools (`world-read!`) and fills (`fill-slot!`, `give-up-slot!`). The steps are one
;; implementation for both: the same checks, the same record, the same tx-data laid over
;; the world's reading. A world `w` is a map: its stereotype :st, its frame :instance,
;; its :reading (whose :authority is what its token may read), the task's :task-text and
;; :images, and its :record, an atom of the record its log keeps.

(defn settled-slots
  "The slots a world's record has done with: filled, or given up (its \"open\")."
  [rec]
  (into (set (map #(get % "slot") (get rec "fills"))) (map #(get % "slot") (get rec "open"))))

(defn next-slot
  "The slot a world is asked now: the first of the agenda it has not done with ->
  [i slot] (`i` its place in the agenda), or nil once it has done with them all."
  [st rec]
  (let [done (settled-slots rec)]
    (first (keep-indexed (fn [i s] (when-not (done (get s "name")) [i s])) (agenda st)))))

(defn slot-question
  "The question about `slot`, the `i`th the agenda asks, as the world is asked it."
  [w i slot]
  (slot-prompt (:st w) slot i (:instance w)))

(defn- current-name [w] (some-> (next-slot (:st w) @(:record w)) second (get "name")))

(def fill-statuses "The statuses a fill may have." #{"observed" "inferred" "default" "open"})

(defn- record-fill!
  "Record a fill of `slot` in the world: its fill-tx laid over the reading, the fill in
  the record with the basis gathered for it. -> the tx-data."
  [{:keys [reading instance record]} slot status value step]
  (let [fill (cond-> {"slot" (get slot "name") "status" status
                      "basis" (vec (distinct (get-in @record ["pending" "basis"] []))) "value" value}
               step (assoc "step" step))
        tx   (fill-tx reading instance fill slot)
        warn (transact! reading tx)]
    (swap! record (fn [r] (-> r
                              (update "fills" conj (cond-> fill (seq warn) (assoc "warnings" warn)))
                              (update "staged" into tx)
                              (dissoc "pending"))))
    tx))

(defn fill-slot!
  "A fill of the slot the world is asked now (`args` as fill_slot takes them: slot,
  value, status, basis, more), checked as every fill is (`fill-problems`: what a slot
  makes and must have read; a list's items at most `max-items`) -> {:result the answer's
  text, :filled? true and :tx its tx-data where it was recorded, :more? where an item
  was kept for a list still being filled}. A fill refused records nothing."
  [w args step]
  (let [{:keys [st record]} w
        [_ slot]  (next-slot st @record)
        slot-name (get slot "name")]
    (cond
      (nil? slot) {:result "error: every slot of this frame has been filled or given up"}
      (not= slot-name (get args "slot"))
      {:result (str "error: the harness asked for slot \"" slot-name "\", not \"" (get args "slot") "\"")}
      (not (fill-statuses (get args "status" "inferred")))
      {:result (str "error: a fill's status is one of " (str/join ", " (sort fill-statuses))
                    ", not \"" (get args "status") "\"")}
      :else
      (let [value    (parse-value (get args "value"))
            more?    (contains? #{true "true"} (get args "more"))
            pending  (get @record "pending")
            items    (get pending "items" [])
            basis    (into (get pending "basis" []) (let [b (get args "basis")] (cond (sequential? b) b (nil? b) [] :else [b])))
            problems (fill-problems slot (read-files (get @record "reads")) value)
            n        (+ (count items) (count (as-items value)))]
        (cond
          (seq problems)
          {:result (fill-in (get @spec "fill_refused") {:problems (str/join "; " problems)})}
          (and more? (> n max-items))
          {:result (fill-in (get @spec "items_exhausted") {:max max-items})}
          more?
          (do (swap! record assoc "pending" {"items" (into items (as-items value)) "basis" basis})
              {:result (fill-in (get @spec "item_recorded") {:n n :name slot-name}) :more? true})
          :else
          (do (swap! record assoc "pending" {"items" items "basis" basis})
              {:result "recorded" :filled? true
               :tx (record-fill! w slot (get args "status" "inferred")
                                 (if (seq items) (into items (as-items value)) value) step)}))))))

(defn give-up-slot!
  "The slot the world is asked now, given up when it was not filled in `max-steps`:
  the items it recorded first are filled (inferred), and the slot is open. -> the
  tx-data of that fill, or nil."
  [w max-steps step]
  (let [{:keys [st record]} w
        [_ slot] (next-slot st @record)
        items    (get-in @record ["pending" "items"])
        tx       (when (seq items) (record-fill! w slot "inferred" items step))]
    (swap! record update "open" conj
           {"slot" (get slot "name")
            "why" (str "not filled in " max-steps " steps"
                       (when (seq items) (str " (" (count items) " items recorded before)")))})
    tx))

(defn images-shown
  "How many images a world has been shown: the task's, and those view_page showed."
  [w]
  (+ (count (:images w)) (count (filter #(true? (get % "image")) (get @(:record w) "reads")))))

(defn world-read!
  "One of a world's read tools (view_page, run_script, read_page, search_wiki,
  graph_query), under what its token may read, recorded under `slot` (the slot asked
  now unless given) -> {:result text, :image [what data-url] where view_page showed one,
  :saw the refs it showed the world that it had not been shown before}. `images?` false:
  the world is shown no images."
  [w name args {:keys [images? slot] :or {images? true}}]
  (let [{:keys [st record reading]} w
        slot-name (or slot (current-name w))
        authority (:authority reading)
        saw!      (fn [refs]
                    (let [before (set (get @record "saw"))]
                      (swap! record update "saw" #(vec (distinct (into % refs))))
                      (vec (distinct (remove before refs)))))]
    (cond
      (= name "view_page")
      (let [{:keys [what url error] viewed :ref}
            (cond (not images?) {:error (get @spec "images_refused")}
                  (>= (images-shown w) max-images) {:error (fill-in (get @spec "images_exhausted") {:max max-images})}
                  :else (view-page args (:may-read? authority)))]
        (swap! record update "reads" conj {"slot" slot-name "tool" name "arguments" args
                                           "chars" 0 "image" (boolean url)})
        (if url
          {:result (fill-in (get @spec "image_shown") {:what what}) :image [what url] :saw (saw! [viewed])}
          {:result error :saw []}))

      (= name "run_script")
      (let [r (run-script st args)]
        (swap! record update "scripts" conj {"slot" slot-name "script" (get args "script")
                                             "arguments" (get args "arguments") "description" r})
        {:result r :saw []})

      :else
      (let [r (if (= name "graph_query")
                (graph-read reading args)
                (ask/execute-tool name args (merge {:per-doc-chars 10000}
                                                   (select-keys authority [:may-read? :may-graph? :may-embed?]))))]
        (swap! record update "reads" conj {"slot" slot-name "tool" name "arguments" args "chars" (count r)})
        {:result r :saw (saw! (shown-refs name args r))}))))

(defn world-status
  "Where a world stands: \"complete\" (no mandatory slot open) and, where one is,
  \"mandatory_open\"."
  [w]
  (let [open (mandatory-open (:st w) (get @(:record w) "fills"))]
    (cond-> {"complete" (empty? open)} (seq open) (assoc "mandatory_open" open))))

(defn finish-world!
  "A world's end: what it was shown laid on its frame (`saw-tx`), and where it stands.
  -> its record."
  [{:keys [reading instance record] :as w}]
  (when-let [tx (saw-tx reading instance (get @record "saw"))]
    (let [warn (transact! reading tx)]
      (swap! record update "staged" into tx)
      (when (seq warn) (swap! record update "warnings" (fnil into []) warn))))
  (merge (dissoc @record "pending") (world-status w)))

(defn run-world
  "Fill every slot of world `w` (`open-world`'s) by asking the model `conn`, in the
  order the agenda ranks them, a step at a time. `on-first-call` is called once its
  first request has been answered (or has failed). -> the world's record, with the
  conversation; \"complete\" false and \"mandatory_open\" the names where a mandatory
  slot was left open."
  [w {:keys [conn max-steps on-first-call] :or {max-steps 12 on-first-call (fn [])}}]
  (let [{:keys [st task-text images record]} w
        messages (atom (first-messages task-text (vec images) (render-stereotype st)
                                       (let [[i slot] (next-slot st @record)] (slot-question w i slot))))
        first?   (atom true)
        ask!     (fn [slot-name]
                   (let [{:keys [message usage]}
                         (try (call-model conn @messages)
                              (finally (when @first? (reset! first? false) (on-first-call))))]
                     (swap! messages conj message)
                     (swap! record update "calls" conj (assoc usage "slot" slot-name))
                     message))]
    (try
      (loop []
        (when-let [[i slot] (next-slot st @record)]
          (let [slot-name (get slot "name")]
            (when (pos? i) (swap! messages conj {"role" "user" "content" (slot-question w i slot)}))
            (loop [step 1]
              (let [message (ask! slot-name)
                    calls   (get message "tool_calls")
                    filled  (atom false)
                    fresh   (atom false)
                    ;; the images this turn asked to see, given after its tool results
                    seen    (atom [])]
                (doseq [call calls
                        :let [name (tool-name call) args (arguments call)
                              result
                              (if (= name "fill_slot")
                                (if @filled
                                  "error: this slot is filled already; the harness will ask the next one"
                                  (let [{:keys [result filled? more?]} (fill-slot! w args step)]
                                    (when filled? (reset! filled true))
                                    (when more? (reset! fresh true))
                                    result))
                                (let [{:keys [result image]} (world-read! w name args {:images? (not (false? (:images conn)))
                                                                                       :slot slot-name})]
                                  (when image (swap! seen conj image))
                                  result))]]
                  (swap! messages conj {"role" "tool" "tool_call_id" (get call "id") "name" name "content" result}))
                ;; a tool's answer carries text only (OpenAI's shape): the images follow it
                (when (seq @seen)
                  (swap! messages conj
                         {"role" "user"
                          "content" (vec (mapcat (fn [[what url]]
                                                   [{"type" "text" "text" (fill-in (get @spec "image_note") {:what what})}
                                                    (image-part url)])
                                                 @seen))}))
                (cond
                  @filled nil
                  ;; an item recorded: the next has steps of its own
                  @fresh (recur 1)
                  (>= step max-steps) (give-up-slot! w max-steps step)
                  :else
                  ;; reads go on unprompted; a turn that called nothing is reminded,
                  ;; and the last step is said
                  (let [last? (= step (dec max-steps))]
                    (when (or last? (empty? calls))
                      (swap! messages conj
                             {"role" "user"
                              "content" (fill-in (get @spec (if last? "exhausted" "nag")) {:name slot-name})}))
                    (recur (inc step))))))
            (recur))))
      (catch Exception e
        (swap! record assoc "error" (or (ex-message e) (str e)))))
    (assoc (finish-world! w) "messages" @messages)))

;; -------------------------------------------------------------------- a task

(defn- without-images
  "A conversation as its log keeps it: each image's bytes replaced by a note of their
  size (the log is for reading; the page can be seen again)."
  [messages]
  (vec (for [m messages]
         (cond-> m
           (sequential? (get m "content"))
           (update "content" (fn [parts]
                               (vec (for [p parts]
                                      (if (= "image_url" (get p "type"))
                                        (assoc-in p ["image_url" "url"]
                                                  (str "(an image, " (count (get-in p ["image_url" "url"])) " characters of data: not kept in the log)"))
                                        p)))))))))

(defn doc-for
  "A document of the task's data, by ref or by a path under the knowledge base ->
  {:ref :text}. A document of raw/ that is not UTF-8 text is read in its extraction:
  the one in sources/ if there is one (never made again), else one `extract` makes now
  (wiki.extract/extract-raw!), unless `extract?` is false (`frame candidates`, which
  writes nothing: it is then named by the ref the extraction would have) -> {:ref the
  source's ref :raw the raw: ref :text the extraction's}. `log` is told what was
  extracted or found."
  ([arg] (doc-for arg {}))
  ([arg {:keys [extract? log] :or {extract? true log (fn [_])}}]
   (let [root  (.getCanonicalPath (io/file nss/*root*))
         f     (io/file arg)
         f     (if (.isAbsolute f) f (io/file nss/*root* arg))
         rel   (when (.isFile f)
                 (let [p (.getCanonicalPath f)]
                   (when (str/starts-with? p (str root "/")) (subs p (inc (count root))))))
         ref   (or (when rel (nss/ref-for-path rel)) arg)
         file  (nss/readable-file ref)
         _     (when-not (and file (.isFile (io/file file)))
                 (fail "no document " arg " (a ref, or a path under the knowledge base)"))
         image (when (extract/image-type (.getName (io/file file))) (extract/image-file (io/file file)))
         text  (when-not image (text/read-text-strict file))]
     (cond
       ;; an image is shown to the world as one ([[facts#9ab23d8f]])
       image {:ref ref :image (extract/data-url image) :text ""}

       text {:ref ref :text text}

       (not (str/starts-with? ref "raw:"))
       (fail arg " is not UTF-8 text, and not a document of raw/: extract it first (bin/wiki extract)")

       (not extract?)
       (let [found (first (filter #(.isFile (nss/file "sources" %)) (extract/extraction-paths (subs ref 4))))]
         {:ref (str "source:" (or found (first (extract/extraction-paths (subs ref 4))))) :raw ref
          :text (if found (text/read-text (nss/file "sources" found)) "")})

       :else
       (let [{:keys [source made? pages] :as x} (extract/extract-raw! ref)]
         (log (str (if made? "extracted " "the extraction of ") ref
                   (if made? " into sources/ as " " is in sources/ already, used as it is: ")
                   source (when pages (str " (" (extract/pages-text pages) ")"))))
         {:ref source :raw ref :text (text/read-text (:file x))})))))

(defn- pretty [v] (with-out-str (json/pprint v)))

(defn summary-md
  "A world's record as Markdown, for the judge to read."
  [st rec]
  (let [usage (get rec "calls")
        tot   (fn [k] (reduce + (map #(get % k 0) usage)))]
    (str "# World " (get rec "world") " — " (get st "title") " (" (get st "id") " " (version st) ")\n\n"
         (when-let [p (get rec "pin")] (str (pin-text p) "\n\n"))
         (when-let [e (get rec "error")] (str "**Stopped by an error:** " e "\n\n"))
         (count (get rec "fills")) " of " (count (get st "slots")) " slots filled; "
         (count (get rec "reads")) " reads; " (count (get rec "scripts")) " scripts run; " (count usage) " requests: "
         (tot "prompt") " prompt tokens, of them " (tot "cache_read") " read from the cache and "
         (tot "cache_written") " written to it; " (tot "output") " output.\n"
         (when-let [open (seq (mandatory-open st (get rec "fills")))]
           (fill-in (get @spec "incomplete") {:slots (str/join ", " (map #(str "`" % "`") open))}))
         (when (seq (get rec "scripts"))
           (str "\n## Scripts run\n\n"
                (apply str (for [{:strs [slot script arguments description]} (get rec "scripts")]
                             (str "- " script " " (json/write-str arguments) " (slot " slot "): " description "\n")))))
         (apply str
                (for [{:strs [slot status basis value]} (get rec "fills")]
                  (str "\n## " slot " (" status ")\n\n"
                       (when (seq basis) (str "Basis: " (str/join ", " basis) "\n\n"))
                       (if (string? value) value (str "```json\n" (pretty value) "```")) "\n")))
         (when (seq (get rec "open"))
           (str "\n## Open\n\n" (apply str (for [{:strs [slot why]} (get rec "open")] (str "- " slot ": " why "\n"))))))))

(defn task-id
  "A task's id: made from its text and its data, so every world run on the same
  task, whichever frame it instantiates, is filed beside the others."
  [task-text]
  (subs (sha256 task-text) 0 12))

(defn- world-file
  "Where a world of stereotype `st` is filed in `dir`: <id>-<version>, numbered on
  when that frame has been tried on the task before."
  [dir st]
  (let [base (str (get st "id") "-" (version st))]
    (first (for [n (iterate inc 1)
                 :let [stem (if (= n 1) base (str base "-" n))]
                 :when (not (.exists (io/file dir (str stem ".json"))))]
             stem))))

(defn worlds-of
  "The worlds filed for a task so far: their file stems, in order."
  [dir]
  (vec (sort (for [f (.listFiles (io/file dir)) :let [n (.getName ^java.io.File f)]
                   :when (and (str/ends-with? n ".json") (not= n "task.json")
                              (not (str/starts-with? n "judgment-")))]
               (subs n 0 (- (count n) 5))))))

(defn- snapshot
  "The graph as a command reads it (graph/db.json, the stage laid over)."
  []
  (or (store/load-db) (fail "graph/db.json missing — run: wiki build-index")))

(defn task-tx
  "The task as tx-data: its text and the documents it is about."
  [id task docs]
  [(ordered-map
         (remove (comp nil? second))
         [[":node/ref" (str "task:" id)] [":task/text" task]
          [":task/data" (when (seq docs) (mapv lookup (mapcat #(keep % [:ref :raw]) docs)))]])])

(defn instance-tx
  "A world's frame as tx-data: an instance of `st` for the task, filled by `model`,
  pinned to the stereotype as it read it (`pin-of`, unless `pin` is given)."
  ([instance st id model] (instance-tx instance st id model (pin-of st)))
  ([instance st id model {:strs [commit version]}]
   [(ordered-map
     (remove (comp nil? second))
     [[":node/ref" instance] [":frame/kind" "instance"] [":frame/prototype" (lookup (get st "ref"))]
      [":frame/task" (lookup (str "task:" id))] [":frame/model" (str model)]
      [":frame/title" (str (get st "title") " — a world's frame")]
      [":frame/pinned-to" commit] [":frame/pinned-version" version]])]))

(def ^:private world-files "The monitor a world's file is claimed under." (Object.))

(defn open-world
  "Open a world of stereotype `st` on a task: its task-id (from the task's text and
  data, `docs`), its file in the task's directory claimed (`world-file`), its frame
  `frame:task-<id>/<stem>`, its reading of `db` under the authority `authorize` gives
  for it ((fn [instance task-id]) -> wiki.cap/authority of its token), the task and its
  frame — pinned to the stereotype as it read it — laid over that reading, and its
  record begun. `model` is who fills it (a models.json id, or the agent elsewhere).
  -> the world (see `run-world`), with :id :dir :stem :opening (the opening's tx-data)
  and :pin."
  [{:keys [st task docs model db authorize]}]
  (let [task-text (render-task task docs)
        id        (task-id task-text)
        dir       (io/file (scratch) "tasks" id)
        _         (.mkdirs dir)
        stem      (locking world-files
                    (let [stem (world-file dir st)]
                      (spit (io/file dir (str stem ".json")) "{}")
                      stem))
        instance  (str "frame:task-" id "/" stem)
        authority (authorize instance id)
        rd        (reading (or db (snapshot)) (dissoc authority :id))
        pin       (pin-of st)
        opening   (into (task-tx id task docs) (instance-tx instance st id model pin))
        warnings  (transact! rd opening)]
    {:st st :task task :docs docs :task-text task-text :images (vec (keep :image docs))
     :id id :dir dir :stem stem :instance instance :reading rd :opening opening :pin pin :model model
     :record (atom (cond-> {"world" (get st "id") "fills" [] "open" [] "reads" [] "saw" [] "scripts" []
                            "calls" [] "staged" [] "instance" instance "token_id" (:id authority)
                            "pin" (if (get pin "commit") (assoc pin "reading" "pin")
                                      (assoc pin "reading" "live" "why" uncommitted))}
                     (seq warnings) (assoc "warnings" warnings)))}))

(defn file-world!
  "File a world's log under its task's directory: the task (once), the record `rec` as
  JSON (its conversation's images left out) and as Markdown for the judge."
  [{:keys [dir stem st task docs model]} rec]
  (when-not (.exists (io/file dir "task.json"))
    (spit (io/file dir "task.json")
          (with-out-str (json/pprint {"task" (.getName ^java.io.File dir) "text" task "data" (mapv :ref docs)}))))
  (text/spit-whole! (io/file dir (str stem ".json"))
                    (with-out-str (json/pprint (assoc (cond-> rec (get rec "messages") (update "messages" without-images))
                                                      "task" (.getName ^java.io.File dir) "model" model
                                                      "stereotype" {"ref" (get st "ref") "version" (version st)
                                                                    "changed_in" (get st "changed_in")}))))
  (text/spit-whole! (io/file dir (str stem ".md")) (summary-md st rec)))

(defn run-task
  "Run one world of stereotype `st` on a task: one frame tried. Worlds of other
  frames on the same task are other runs (the operator's decision: a task is not
  committed to one frame too early), filed beside it. The world fills its frame in a
  reading of `db` (the snapshot unless given), under a capability of its own
  (`world-token`: `token`, the runner's, narrowed — else one minted); when it ends the
  task, the frame and its fills are staged (unless `stage?` is false). -> {:dir :id
  :stem :world :instance}."
  [{:keys [conn model st task docs max-steps on-first-call db stage? token]
    :or {max-steps 12 on-first-call (fn []) stage? true}}]
  ;; the knowledge base's plugins, whose scripts a frame may name, before it is offered any
  (plugin/ensure-loaded!)
  (let [w   (open-world {:st st :task task :docs docs :model model :db db
                         :authorize (fn [instance id] (cap/authority (world-token token instance id)))})
        rec (run-world w {:conn conn :max-steps max-steps :on-first-call on-first-call})]
    (when stage? (stage/add! (into (:opening w) (get rec "staged"))))
    (file-world! w rec)
    {:dir (:dir w) :id (:id w) :stem (:stem w) :world rec :instance (:instance w)}))

;; --------------------------------------------------------------- orchestrator

(defn- ask-json
  "Ask the model a question with no tools, laid out as a world's opening is (the
  shared system prompt, then the task's data closed by a breakpoint) so that it
  shares the worlds' cache on the same model: -> the JSON object of its answer."
  [conn task-text question]
  (let [out (StringBuilder.)]
    (ask/chat-stream (assoc conn :messages [{"role" "system" "content" (get @spec "system_prompt")}
                                            {"role" "user" "content" [{"type" "text" "text" task-text "cache_control" breakpoint}
                                                                      {"type" "text" "text" question}]}])
                     (fn [[kind payload]] (when (= kind "content") (.append out (str payload)))))
    (let [t (str out) a (str/index-of t "{") b (str/last-index-of t "}")]
      (or (when (and a b (< a b)) (try (json/read-str (subs t a (inc b))) (catch Exception _ nil)))
          (fail "the orchestrator's model gave no JSON answer: " (subs t 0 (min 400 (count t))))))))

(defn pick
  "The frames to try: of the candidates whose gates pass, those the orchestrator's
  model finds most relevant, at most `n`; one candidate is taken without asking.
  -> {:frames [stereotype] :why text}."
  [{:keys [conn task-text candidates n]}]
  (if (<= (count candidates) 1)
    {:frames (vec candidates) :why "the only frame whose gates pass"}
    (let [sp     @spec
          listed (apply str (for [st candidates]
                              (fill-in (get sp "pick_candidate")
                                       {:id (get st "id") :title (get st "title") :doc (get st "doc")
                                        :when (or (get-in st ["applies" "text"]) "(not said)")})))
          answer (ask-json conn task-text (fill-in (get sp "pick_prompt") {:n n :candidates listed}))
          by-id  (into {} (map (juxt #(get % "id") identity) candidates))
          ids    (distinct (filter by-id (map str (get answer "frames"))))]
      (when (empty? ids) (fail "the orchestrator picked none of the candidates: " (json/write-str answer)))
      {:frames (mapv by-id (take n ids)) :why (str (get answer "why" ""))})))

(defn judge
  "Which world's frame to apply, as the orchestrator's model judges: -> {:choice stem
  :why text :runner-up stem-or-nil}. One world is chosen without asking."
  [{:keys [conn task-text worlds]}]
  (if (= 1 (count worlds))
    {:choice (:stem (first worlds)) :why "the only world" :runner-up nil}
    (let [sp      @spec
          stems   (set (map :stem worlds))
          listed  (apply str (for [{:keys [stem st world]} worlds]
                               (fill-in (get sp "judge_world") {:stem stem :summary (summary-md st world)})))
          answer  (ask-json conn task-text (fill-in (get sp "judge_prompt") {:worlds listed}))
          choice  (str (get answer "choice"))]
      (when-not (stems choice) (fail "the judge chose no world of this task: " (json/write-str answer)))
      {:choice choice :why (str (get answer "why" ""))
       :runner-up (let [r (get answer "runner_up")] (when (stems (str r)) (str r)))})))

(defn orchestrate
  "Pick the frames for a task, run a world of each, judge them: the orchestrator's
  model (`conn`) picks and judges, the worlds ask `world-conn`. The first world
  starts alone and the others once its first request is answered. The judgment is
  filed beside the worlds. -> {:dir :id :choice stem :ref ... }."
  [{:keys [conn model world-conn world-model task docs n max-steps log db] :or {n 3 max-steps 12 log (fn [_])}}]
  (plugin/ensure-loaded!)
  (let [db         (or db (snapshot))
        task-text  (render-task task docs)
        candidates (filterv #(:applies? (applies % task docs)) (entry-stereotypes db))
        _          (when (empty? candidates) (fail "no stereotype's gates pass for this task (see frame candidates)"))
        {:keys [frames] picked-why :why} (pick {:conn conn :task-text task-text :candidates candidates :n n})
        _          (log (str "picked " (str/join ", " (map #(get % "id") frames)) ": " picked-why))
        go         (fn [st on-first]
                     (future (let [r (run-task {:conn world-conn :model world-model :st st :task task :docs docs
                                                :max-steps max-steps :on-first-call on-first :db db})]
                               (log (str "world " (:stem r) ": " (count (get-in r [:world "fills"])) "/"
                                         (count (get st "slots")) " filled"
                                         (when-let [o (seq (get-in r [:world "mandatory_open"]))]
                                           (str "; incomplete: mandatory " (str/join ", " o) " open"))
                                         (when-let [e (get-in r [:world "error"])] (str "; error: " e))))
                               (assoc r :st st))))
        warm       (promise)
        first-w    (go (first frames) #(deliver warm true))
        _          (deref warm)
        runs       (into [@first-w] (map deref (doall (for [st (rest frames)] (go st (fn []))))))
        id         (:id (first runs))
        dir        (:dir (first runs))
        verdict    (judge {:conn conn :task-text task-text
                           :worlds (for [r runs] {:stem (:stem r) :st (:st r) :world (:world r)})})
        chosen     (first (filter #(= (:choice verdict) (:stem %)) runs))
        ref        (:instance chosen)]
    ;; the verdicts are facts about the worlds' frames, staged beside them
    (stage/add! (for [r runs]
                  (array-map ":node/ref" (:instance r)
                             ":frame/verdict" (cond (= r chosen) "chosen"
                                                    (= (:stem r) (:runner-up verdict)) "runner-up"
                                                    :else "passed-over")
                             ":frame/why" (if (= r chosen) (:why verdict) (str "the judge chose " (:choice verdict))))))
    (spit (io/file dir (str "judgment-" (:choice verdict) ".json"))
          (with-out-str (json/pprint {"task" id "orchestrator" model "world_model" world-model
                                      "picked" (mapv #(get % "id") frames) "picked_why" picked-why
                                      "worlds" (mapv :stem runs) "choice" (:choice verdict)
                                      "why" (:why verdict) "runner_up" (:runner-up verdict)})))
    (log (str "chose " (:choice verdict) ": " (:why verdict) " (its log: "
              (.getPath (io/file "scratch" "frames" "tasks" id (str (:choice verdict) ".md"))) ")"))
    {:dir dir :id id :choice (:choice verdict) :ref ref :picked frames :verdict verdict}))

(defn- connection
  "A models.json id -> the options a world or the orchestrator asks it with."
  [model]
  (when (str/blank? (str model))
    (fail "choose the model to ask: --model ID (one of: "
          (str/join ", " (keep #(get % "id") (get (models/load-models) "models"))) ")"))
  (let [conn (models/ask-options model)]
    (when (false? (:use-tools conn)) (fail "model '" model "' takes no tools"))
    (merge {:max-tokens 8000 :temperature 0.2}
           (into {} (remove (comp nil? second))
                 (select-keys conn [:api-base :model :api-key :provider :extra-body :max-tokens :temperature :images])))))

;; ------------------------------------------------------------------- the CLI

(defn render-frame
  "A frame as `frame show` prints it: a stereotype as a world reads it; an instance
  slot by slot, each its own filler or what it inherits and from where."
  [fr]
  (if (= "stereotype" (get fr "kind"))
    (render-stereotype fr)
    (str "# " (get fr "ref") " — " (get fr "title") "\n\n"
         "An instance of " (get fr "prototype")
         (when-let [{:strs [file commit]} (get fr "changed_in")]
           (str "; last changed by " file (when commit (str " at " (subs commit 0 (min 8 (count commit)))))))
         ".\n"
         (when-let [open (seq (mandatory-open fr))]
           (str "\n" (fill-in (get @spec "incomplete") {:slots (str/join ", " (map #(str "`" % "`") open))})))
         (when-let [p (get fr "pin")] (str "\n" (pin-text p) "\n"))
         (apply str
                (for [{:strs [name value status default from mandatory] :as slot} (get fr "slots")]
                  (str "\n## " name (when (true? mandatory) (get @spec "slot_mandatory")) (after-text slot)
                       (cond value (str " (" (or status "filled") ")\n\n" value)
                             default (str " (inherited from " from ")\n\n" default)
                             :else " (open)\n")
                       "\n")))
         (when (seq (get fr "then"))
           (str "\n## Then\n\nThe run is done when its proposals are applied and cleaned up after, in order:\n\n"
                (apply str (for [{:strs [id phase title]} (get fr "then")] (str "- " phase ": " id " — " title "\n"))))))))

(def cli-spec
  "Structured CLI specification for `wiki frame`."
  {:doc "the frame harness: a world fills one stereotype's slots as proposals for a task; run it once per candidate frame, and the session that runs it judges"
   :subcommands
   [["stereotypes" {:default? true
                    :doc "list the stereotypes in the graph (the stage laid over)"
                    :positionals [] :options []}]
    ["show"        {:doc "print a frame: a stereotype as a world reads it, an instance with what it fills and inherits"
                    :positionals [{:name "FRAME" :required true :doc "a stereotype id, or a frame: ref"}] :options []}]
    ["import"      {:doc "stage a stereotype written as JSON, as a transaction (stage commit files it)"
                    :positionals [{:name "FILE" :required true}] :options []}]
    ["candidates"  {:doc "the stereotypes that might suit a task: each with its words on when it applies and how its gates come out"
                    :positionals [{:name "TASK" :required true :doc "what the task is, in words"}]
                    :options [{:long "--data" :key :data :arg "DOC" :repeat true :doc "a document the task is about (repeatable)"}]}]
    ["orchestrate" {:doc "pick the frames for a task, run a world of each, judge them; prints the chosen world's frame"
                    :positionals [{:name "TASK" :required true :doc "what the task is, in words"}]
                    :options [{:long "--model" :key :model :arg "ID" :doc "the orchestrator's model, which picks and judges (a models.json id); required"}
                              {:long "--world-model" :key :world-model :arg "ID" :doc "the model the worlds ask (the orchestrator's unless given)"}
                              {:long "--data" :key :data :arg "DOC" :repeat true :doc "a document the task is about (repeatable)"}
                              {:long "--frames" :key :frames :arg "N" :type :long :default 3 :doc "how many frames to try at most"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]
    ["run"         {:doc "one world: fill stereotype ID for the task described; its frame is staged beside the task's other worlds"
                    :positionals [{:name "STEREOTYPE" :required true :doc "the frame to try (a stereotype id)"}
                                  {:name "TASK" :required true :doc "what the task is, in words"}]
                    :options [{:long "--model" :key :model :arg "ID" :doc "the model the world asks (a models.json id); required"}
                              {:long "--data" :key :data :arg "DOC" :repeat true :doc "a document the task is about: a source:, raw: or wiki ref, or a path (repeatable)"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]
    ["changelog"   {:doc "what changed in a stereotype between two commits, slot by slot (read through the rules, so a prototype's changes show); of a world, its stereotype from the world's pin to now"
                    :positionals [{:name "REF" :required true :doc "a stereotype id or frame: ref, or a world's frame"}
                                  {:name "FROM" :doc "a commit, a day or now (default: before the stereotype's last change; a world: its pin, and then the one argument is TO)"}
                                  {:name "TO" :doc "a commit, a day or now (default now)"}]
                    :options [{:long "--json" :key :json :doc "print the changelog as JSON"}]}]
    ["write"       {:doc "write what a world's frame proposes, as it proposed it: its new pages, its exact edits, its graph judgments (staged), its review items; each page's quotations checked against the extractions it cites. A dry run unless --apply"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref, as orchestrate prints it)"}]
                    :options [{:long "--apply" :key :apply :doc "do it (without it, say what would be done and what is wrong)"}
                              {:long "--skip" :key :skip :arg "REF" :repeat true :doc "leave out what a proposal of this ref would write (repeatable)"}]}]]})

(defn run
  "wiki frame — see `cli-spec`."
  [args]
  (cli/handle!
   "frame" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "write"
       ((requiring-resolve 'wiki.frame-write/run) (first pos) {:apply? (boolean (:apply opts)) :skip (:skip opts)})

       "changelog"
       (let [db  (snapshot)
             [arg a b] pos
             ref (if (frame-map db arg) arg (frame-ref (id-of arg)))
             fr  (or (frame-map db ref) (fail "no frame '" arg "' in the graph"))
             log (if (= "instance" (get fr "kind"))
                   (do (when b (fail "a world's changelog begins at its pin: give TO alone"))
                       (world-changelog db ref a))
                   (stereotype-changelog db ref a b))]
         (if (:json opts)
           (println (pretty log))
           (do (print (changelog/render log)) (flush)))
         0)

       "stereotypes"
       (let [ss (stereotypes (snapshot))]
         (doseq [s ss]
           (println (str (get s "id") "  " (version s) "  " (get s "title") " — " (count (get s "slots")) " slots"
                         (when-let [f (get-in s ["changed_in" "file"])] (str "  (" f ")")))))
         (when (empty? ss) (println "no stereotypes in the graph (frame import FILE stages one)"))
         0)

       "show"
       (let [db (snapshot) arg (first pos)
             fr (or (world-map db arg) (world-map db (frame-ref (id-of arg)))
                    (fail "no frame '" arg "' in the graph"))
             fr (cond-> fr (= "instance" (get fr "kind")) (assoc "then" (phases db)))]
         (print (render-frame fr)) (flush) 0)

       "import"
       (let [items (stereotype-tx (json/read-str (slurp (first pos))) (snapshot))]
         (println (str (count items) " item(s) staged (" (stage/add! items) " on the stage): "
                       (get (first items) ":node/ref") " — stage commit files it"))
         0)

       "candidates"
       (let [task (first pos)
             docs (mapv #(doc-for % {:extract? false}) (:data opts))
             rows (for [st (entry-stereotypes (snapshot))] [st (applies st task docs)])]
         (doseq [[st {:keys [applies? gates text]}] (sort-by (comp not :applies? second) rows)]
           (println (str (if applies? "applies  " "gated    ") (get st "id") "  " (version st) "  " (get st "title")))
           (when text (println (str "    when: " text)))
           (doseq [[g ok] gates] (println (str "    " (if ok "pass " "FAIL ") (json/write-str g)))))
         (when (empty? rows) (println "no stereotypes in the graph (frame import FILE stages one)"))
         0)

       "orchestrate"
       (let [model (:model opts)
             wm    (or (:world-model opts) model)
             conn  (connection model)
             wconn (if (= wm model) conn (connection wm))
             log   #(binding [*out* *err*] (println %))
             {:keys [ref]} (orchestrate {:conn conn :model model :world-conn wconn :world-model wm
                                         :task (first pos) :docs (mapv #(doc-for % {:log log}) (:data opts))
                                         :n (max 1 (:frames opts)) :max-steps (:max-steps opts)
                                         :log log})]
         (println ref)
         0)

       "run"
       (let [[sid task] pos
             model (:model opts)
             st    (stereotype (snapshot) sid)
             conn  (connection model)
             docs  (mapv #(doc-for % {:log (fn [m] (binding [*out* *err*] (println m)))}) (:data opts))
             {:keys [applies? gates]} (applies st task docs)
             _     (when-not applies?
                     (fail "stereotype '" sid "' does not apply to this task: its gate "
                           (str/join ", " (for [[g ok] gates :when (not ok)] (json/write-str g))) " fails"))
             {:keys [dir stem world instance]} (run-task {:conn conn :model model :st st :task task :docs docs
                                                             :max-steps (:max-steps opts)})
             calls (get world "calls")
             tot   #(reduce + (map (fn [c] (get c % 0)) calls))]
         (println (str instance ": " (count (get world "fills")) "/" (count (get st "slots"))
                       " filled, " (count (get world "reads")) " reads, " (count calls) " requests; prompt "
                       (tot "prompt") " (cache read " (tot "cache_read") ", written " (tot "cache_written") ")"
                       (when-let [o (seq (get world "mandatory_open"))] (str "; incomplete: mandatory " (str/join ", " o) " open"))
                       (when-let [e (get world "error")] (str "; error: " e))))
         (println (str "staged; its log " stem " in " (.getPath ^java.io.File dir) "; the task's worlds so far: "
                       (str/join ", " (worlds-of dir))))
         0)))))
