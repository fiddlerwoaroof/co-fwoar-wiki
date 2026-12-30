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
  committed pages, sources and raw documents it may read, and the worlds' frames its
  task's data names, with their tasks (`data-owns`: a generalizer compares them), but
  never a sibling, another world of its own task. Its tools read through the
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
            [co.fwoar.moldable.value-types :as vt]
            [wiki.restricted :as restricted]
            [wiki.ask :as ask]
            [wiki.cap :as cap]
            [wiki.cleanups :as cleanups]
            [wiki.cli :as cli]
            [wiki.extract :as extract]
            [wiki.frame-changelog :as changelog]
            [wiki.frame-parts :as parts]
            [wiki.frame-proposals :as proposals]
            [wiki.frame-rules :as frame-rules]
            [wiki.graph.commands :as graph]
            [wiki.graph.checks :as checks]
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
            ;; … and the fillers and validators of a page written from an outline
            [wiki.frame-outline]
            ;; the verification stereotype's validators, and its findings (ticket:c2cc05a7)
            [wiki.frame-verify :as verify]
            [wiki.frame-transcribe :as transcribe]
            ;; the validators of what an ingest leaves out (ticket:aa09dd2d)
            [wiki.frame-omissions]
            [wiki.review :as review]
            [wiki.text :as text])
  (:import (java.security MessageDigest)
           (java.time LocalDate)))

(def spec
  "The harness's prompts and its tools (resources/wiki/frame.json)."
  (delay (json/read-str (slurp (io/resource "wiki/frame.json")))))

(defn rules
  "The frame rules, as Datalog (wiki.frame-rules)."
  []
  frame-rules/rules)

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn fill-in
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

(defn canonical
  "A JSON value with its objects' keys sorted, as text: the same value, the same bytes."
  [v]
  (cond (map? v)        (str "{" (str/join "," (for [k (sort (keys v))] (str (json/write-str (str k)) ":" (canonical (get v k))))) "}")
        (sequential? v) (str "[" (str/join "," (map canonical v)) "]")
        :else           (json/write-str v)))

(defn version
  "A fingerprint of what a frame says (its map, `frame-map`, without where it was read
  from): a world's file is named by it, and the same frame read anywhere has the same."
  [st]
  (subs (sha256 (canonical (dissoc (parts/base st) "ref" "changed_in" "pin"))) 0 12))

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

(defn- validator-maps
  "Validators as the harness reads them, from rows [name entity] -> [{\"name\" \"kind\"
  \"grade\" \"message\" \"prose\" \"query\" \"script\" \"when\" \"ref\" \"from\"}], by name;
  \"from\" is the frame whose slot (or which) it is a validator of."
  [db rows]
  (vec (sort-by #(get % "name")
                (for [[_ v] rows
                      :let [e (d/entity db v)
                            from (or (d/q '[:find ?r . :in $ ?v :where [?v :validator/of ?s] [?s :slot/of ?f] [?f :node/ref ?r]] db v)
                                     (d/q '[:find ?r . :in $ ?v :where [?v :validator/of ?f] [?f :frame/kind ?k] [?f :node/ref ?r]] db v))]]
                  (into (sorted-map)
                        (remove (comp nil? second))
                        {"name" (:validator/name e) "kind" (:validator/kind e) "grade" (:validator/grade e)
                         "message" (:validator/message e) "prose" (:validator/prose e) "query" (:validator/query e)
                         "script" (:validator/script e) "when" (:validator/when e) "ref" (:node/ref e) "from" from
                         "over" (:validator/over e)
                         "needs" (not-empty (vec (sort (:validator/needs e))))})))))

(defn- links-of
  "A frame's difference pointers or refinement links (`kind` :diff or :refine), its own
  and its prototypes', the nearest frame's where two lead to the same stereotype, and
  none that leads to the frame itself (a sub-stereotype a prototype points to):
  [{\"ref\" \"to\" \"why\" \"when\" \"rank\" \"from\"}], pointers in the order of their
  targets, links by rank then target."
  [db fe kind]
  (let [[from-a to-a why-a when-a rank-a] (case kind
                                            :diff [:diff/from :diff/to :diff/why :diff/when nil]
                                            :refine [:refine/from :refine/to :refine/why :refine/when :refine/rank])
        refof (fn [x] (when x (:node/ref (d/entity db (if (number? x) x (:db/id x))))))
        self  (refof fe)
        ;; a pointer inherited from a prototype never leads a frame to itself
        links (reduce (fn [acc f]
                        (let [have (conj (set (map #(get % "to") acc)) self)]
                          (into acc
                                (for [l (sort (map first (d/q [:find '?l :in '$ '?f :where ['?l from-a '?f]] db f)))
                                      :let [e (d/entity db l) to (refof (get e to-a))]
                                      :when (and to (not (have to)))]
                                  (into (sorted-map) (remove (comp nil? second))
                                        {"ref" (:node/ref e) "to" to "why" (get e why-a) "when" (get e when-a)
                                         "rank" (when rank-a (get e rank-a)) "from" (refof f)})))))
                      [] (chain db fe))]
    (not-empty (vec (sort-by (juxt #(or (get % "rank") Long/MAX_VALUE) #(get % "to")) links)))))

(defn value-types
  "The types of values the graph `db` declares, as data (co.fwoar.moldable.value-types)."
  [db]
  (vt/types-of (into {} (for [[k q] vt/queries] [k (d/q q db)]))))

(defn- type-validators
  "The validators a slot has by the type its fills are (`expr`, ticket:247384d5): that a
  fill is of its type (\"of-type\": its structure, made from the declaration), and those
  declared of each type found inside it, run on every value of that type (\"of_type\"
  names it), called `<type>-<name>`."
  [db types expr]
  (let [inside (loop [[t & more] [(:type (vt/expression expr))] seen []]
                 (cond (nil? t) seen
                       (some #{t} seen) (recur more seen)
                       :else (recur (concat more (:isa (get types t))
                                            (mapcat (fn [n] (map #(:type (vt/expression (:type %))) (:fields (get types n)))) (vt/supertypes types t)))
                                    (conj seen t))))]
    (into [(sorted-map "name" "of-type" "kind" "fn" "script" "of-type" "grade" "fatal" "builtin" true
                       "message" (str "the value is of its type, " expr))]
          (for [t (sort inside)
                v (validator-maps db (d/q '[:find ?vn ?v :in $ ?t :where [?ty :type/name ?t] [?v :validator/of ?ty] [?v :validator/name ?vn]] db t))]
            (assoc v "name" (str t "-" (get v "name")) "of_type" t)))))

(def ^:private part-attrs
  "The attributes of a slot that is made for the items of a list, filled by a sub-frame or
  computed (ticket:38742847)."
  [:slot/each :slot/depth :slot/only :slot/frame :slot/computed :slot/made-from])

(defn- part-slots
  "The names of the slots of the frame `fe` that any of `part-attrs` is said of: the rest,
  which are most, are not asked for them."
  [db fe]
  (set (map first (d/q '[:find ?n :in $ % ?f [?a ...] :where (frame-chain ?f ?p) [?s :slot/of ?p] [?s ?a ?unused1] [?s :slot/name ?n]]
                       db (rules) fe part-attrs))))

(defn frame-map
  "A frame as the harness reads it, every attribute and slot through the frame rules
  (so an instance shows its stereotype's defaults where it has none of its own):
  {\"id\" \"ref\" \"kind\" \"title\" \"doc\" \"applies\" {\"text\" \"gates\"} \"evidence\"
  \"prototype\" \"takes\" \"yields\" \"fills\" \"scripts\" \"slots\" [{\"name\" \"question\" \"shape\" \"default\" \"marker\"
  \"reads\" \"makes\" \"evidence\" \"mandatory\" \"critical\" \"cost\" \"after\" \"value\" \"status\" \"from\"
  \"validators\", and of one made, delegated or computed \"each\" \"depth\" \"only\" \"frame\"
  \"computed\" \"made_from\" \"for\" \"retired\"}] \"validators\" \"differs\" \"refines\" (`links-of`) \"changed_in\"}, or nil when
  there is no such frame. The slots
  are in :slot/order; `agenda` ranks them as a world is asked them. A slot's validators
  and the frame's are its own and inherited, by name (the rules' slot-validator and
  frame-validator); a slot that makes a kind of proposal has besides its proposal
  prototype's, those none of its own overrides by name (item-validator)."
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
            types  (delay (value-types db))
            parted (part-slots db fe)
            typed  (into {} (d/q '[:find ?n ?t :in $ % ?f :where (frame-slot ?f ?n) (slot-type ?f ?n ?t)] db (rules) fe))
            ;; what a slot is made for, filled by or computed from: a slot made from a template
            ;; inherits none of what made it
            parted-map (fn [n]
                         (let [own  (some->> (d/q '[:find ?s . :in $ ?f ?n :where [?s :slot/of ?f] [?s :slot/name ?n]] db fe n) (d/entity db))
                               made (:slot/made-from own)]
                           (if made
                             {"made_from" made "for" (:node/ref (:slot/for own)) "retired" (when (:slot/retired own) true)}
                             {"each" (not-empty (sattrs n :slot/each))
                              "depth" (first (sattr n :slot/depth))
                              "only" (some-> (first (sattr n :slot/only)) json/read-str)
                              "frame" (some-> (first (sattr n :slot/frame)) refof)
                              "computed" (first (sattr n :slot/computed))})))
            slots  (for [n names
                         :let [[v from] (sattr n :slot/value)
                               own?     (= from fe)
                               status   (when own? (first (sattr n :slot/status)))]]
                     (into (sorted-map)
                           (remove (comp nil? second))
                           (merge (when (parted n) (parted-map n))
                           {"name" n
                            "order" (first (sattr n :slot/order))
                            "question" (first (sattr n :slot/question))
                            "shape" (first (sattr n :slot/shape))
                            ;; the type its filler is, and the JSON Schema made of it (ticket:247384d5)
                            "type" (typed n)
                            "schema" (when-let [t (typed n)] (vt/json-schema @types t))
                            "marker" (first (sattr n :slot/marker))
                            "reads" (not-empty (sattrs n :slot/reads))
                            "makes" (first (sattr n :slot/makes))
                            "evidence" (first (sattr n :slot/evidence))
                            ;; the agenda's keys (SCH-2): unset, optional and unranked
                            "mandatory" (first (sattr n :slot/mandatory))
                            "critical" (first (sattr n :slot/critical))
                            "cost" (first (sattr n :slot/cost))
                            "tier" (first (sattr n :slot/tier))
                            ;; the slots it is asked after (names; its own, else inherited)
                            "after" (not-empty (sattrs n :slot/after))
                            ;; its own and inherited, by name, then its proposal prototype's
                            ;; that none of them overrides (item-validator)
                            "validators" (not-empty (into (validator-maps db (concat (d/q '[:find ?vn ?v :in $ % ?f ?n :where (slot-validator ?f ?n ?vn ?v)]
                                                                                    db (rules) fe n)
                                                                               (d/q '[:find ?vn ?v :in $ % ?f ?n :where (item-validator ?f ?n ?vn ?v)]
                                                                                    db (rules) fe n)))
                                                     (when-let [t (typed n)] (type-validators db @types t))))
                            ;; a stereotype's own filler is its default; an instance's, a proposal
                            "default" (when (and v (or (not own?) (= kind "stereotype"))) v)
                            "value" (when (and v own? (not= kind "stereotype")) v)
                            "status" (or status (when (and (parted n) (= kind "instance")) (first (sattr n :slot/status))))
                            "from" (when (and v (not own?)) (refof from))})))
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
               "model" (one :frame/model) "draft_model" (one :frame/draft-model)
               "applies" (when (or (one :frame/applies) (seq gates))
                           (cond-> {}
                             (one :frame/applies) (assoc "text" (one :frame/applies))
                             (seq gates) (assoc "gates" (mapv json/read-str gates))))
               "evidence" (when ev (try (json/read-str ev) (catch Exception _ ev)))
               "prototype" (when proto (refof (if (map? proto) (:db/id proto) proto)))
               "scripts" (when (seq scripts) (vec scripts))
               ;; of a frame run as a part of another: the slot given its item, the slot that is its result
               "takes" (one :frame/takes) "yields" (one :frame/yields)
               "fills" (some-> (first (attr-of db fe :frame/fills)) refof)
               "phase" (when (= kind "stereotype") phase)
               "order" (when (= kind "stereotype") order)
               "slots" (vec (sort-by (fn [s] [(or (get s "order") Long/MAX_VALUE) (get s "name")]) slots))
               "validators" (not-empty (validator-maps db (d/q '[:find ?vn ?v :in $ % ?f :where (frame-validator ?f ?vn ?v)]
                                                             db (rules) fe)))
               ;; where a world that finds it does not fit may switch, and what a world
               ;; that fits may propose as a follow-up (ticket:9f2a17e4)
               "differs" (links-of db fe :diff)
               "refines" (links-of db fe :refine)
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

(defn named-stereotypes
  "The stereotypes a run may be begun with where it is named (--frame): the entry ones, and
  those on trial, which nothing picks by itself."
  [db]
  (filterv #(#{"entry" "trial"} (get % "phase")) (stereotypes db)))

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

(defn- deps-of
  "The names of the slots `s` is asked after: its \"after\", and those whose items it is
  made for (its \"each\", but itself)."
  [s]
  (distinct (concat (get s "after") (remove #{(get s "name")} (get s "each")))))

(defn agenda
  "The slots of a frame (`frame-map`'s) in the order a world is asked them: each after
  every slot it names in \"after\", and otherwise by the ranking."
  [st]
  (let [slots (ranked (get st "slots"))
        known (set (map #(get % "name") slots))
        deps  (fn [s] (filter known (deps-of s)))]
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
          deps  (into {} (map (juxt #(get % "name") #(set (deps-of %)))) slots)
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
       (for [{:strs [name each]} slots, a each :when (and (= :all unknown) (not (known a)))]
         (str "slot " name " is made for each item of " a ", which the frame has no slot for"))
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
                              (not (parts/template? s)) (not (get s "retired"))
                              ;; (what the program computed of a part's slots is said by its status alone)
                              (or (and (nil? (get s "value")) (nil? (when (get s "computed") (get s "status"))))
                                  (= "open" (get s "status"))))]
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
  {"doc" [:frame/doc] "applies" [:frame/applies :frame/gate] "evidence" [:frame/evidence] "scripts" [:frame/script]
   ;; an instance has no validators of its own: they are all its stereotype's
   "validators" []})

(defn- through-pin
  "An instance's map read now (`live`), what it inherits taken instead from `st`, its
  stereotype's map as of the pin: its own fillers kept (a slot the stereotype then had
  not, too), every other slot and attribute the stereotype's then. `e` the instance's
  entity."
  [live st e]
  (let [mine   (into {} (for [s (get live "slots") :when (or (contains? s "value") (and (get s "computed") (get s "status")))]
                          [(get s "name") s]))
        names  (set (map #(get % "name") (get st "slots")))
        by     (into {} (map (juxt #(get % "name") identity)) (get st "slots"))
        ;; the slots its templates made: each the template's as of the pin, with its own filler
        made   (for [s (get live "slots") :let [t (by (get s "made_from"))] :when t]
                 (merge (dissoc t "each" "depth" "only" "default" "from" "status")
                        (select-keys s ["name" "made_from" "for" "retired" "value" "status"])))
        slots  (concat
                (for [s (get st "slots") :let [m (mine (get s "name"))]]
                  (if m
                    (merge (dissoc s "default" "from" "status") (select-keys m ["value" "status"]))
                    (cond-> (dissoc s "status" "value")
                      (contains? s "default") (assoc "from" (or (get s "from") (get st "ref"))))))
                made
                (for [[n m] mine :when (not (or (names n) (names (get m "made_from"))))] m))]
    (into (sorted-map)
          (remove (comp nil? second))
          (merge live
                 (into {} (for [[k attrs] inherited-attrs :when (not-any? #(seq (get e %)) attrs)] [k (get st k)]))
                 {"slots" (vec (sort-by (fn [s] [(or (get s "order") Long/MAX_VALUE) (get s "name")]) slots))}))))

(defn- switch-history
  "The switches of the world's frame `e` (an entity) in `db`, in order: [{\"n\" \"from\"
  \"to\" \"via\" \"why\"}] (`switch-world!`)."
  [db e]
  (let [refof (fn [x] (some-> x :node/ref))]
    (vec (sort-by #(get % "n")
                  (for [[s] (d/q '[:find ?s :in $ ?w :where [?s :switch/of ?w]] db (:db/id e))
                        :let [x (d/entity db s)]]
                    (into (sorted-map) (remove (comp nil? second))
                          {"n" (:switch/order x) "from" (refof (:switch/from x)) "to" (refof (:switch/to x))
                           "via" (refof (:switch/via x)) "why" (:switch/why x)}))))))

(defn- with-history
  "An instance's map (`fr`) with its switches (\"switches\", where it has any) and each
  own slot the stereotype it delegates to lacks (`names`, that stereotype's slot names)
  marked \"orphaned\": a fill kept from a frame it switched from."
  [db fr names]
  (let [e  (d/entity db [:node/ref (get fr "ref")])
        sw (switch-history db e)
        names (set names)]
    (cond-> (update fr "slots" (fn [ss] (mapv #(if (and (contains? % "value") (not (names (get % "name"))) (not (names (get % "made_from"))))
                                                (assoc % "orphaned" true) %)
                                             ss)))
      (seq sw) (assoc "switches" sw))))

(defn world-map
  "A frame as `frame-map` reads it, a world's frame read through its pin: what it
  inherits is its stereotype's chain as of the commit pinned, its own fillers over it.
  An instance's map says how it was read under \"pin\": {\"reading\" \"pin\" or \"live\",
  \"commit\" and \"version\" pinned (where they are), \"now\" the stereotype's version
  now, \"why\" (read live: why)}. It is read live, and says why, where the world has no
  pin (made before pins), no commit (its stereotype was not committed when it ran), or
  the past cannot be read here (no store with history), or the store's stereotype as of
  the commit is not the version pinned. A world that switched (`switch-world!`) is read
  through the stereotype it switched to, its prototype now, and its map says so:
  \"switches\" [{\"n\" \"from\" \"to\" \"via\" \"why\"}], and a slot it filled that the
  stereotype lacks \"orphaned\"."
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
              live   (fn [why] (with-history db (assoc fr "pin" (assoc said "reading" "live" "why" why))
                                 (map #(get % "name") (get (frame-map db proto) "slots"))))]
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
                (assoc (with-history db (through-pin fr st e) (map #(get % "name") (get st "slots")))
                       "changed_in" (changed-in db (:db/id e) true)
                       "pin" (cond-> (assoc said "reading" "pin")
                               ;; how much it has changed since, for an upgrade (`frame changelog`)
                               (and now (not= now pinned))
                               (assoc "changes" (get (changelog/changelog st (frame-map db proto)) "count"))))))))))))

(defn pinned-stereotype
  "The stereotype a world's frame `ref` read, as its pin reads it: its stereotype's map
  as of the commit pinned, where the store keeps that past and it is the version pinned;
  else the stereotype as it is now. nil for no instance frame."
  [db ref]
  (when-let [fr (frame-map db ref)]
    (when-let [proto (when (= "instance" (get fr "kind")) (get fr "prototype"))]
      (let [e      (d/entity db [:node/ref ref])
            commit (:frame/pinned-to e)
            then   (when commit
                     (let [{pdb :db} (at-commit commit)
                           st (when pdb (frame-map pdb proto))]
                       (when (and st (or (nil? (:frame/pinned-version e)) (= (:frame/pinned-version e) (version st))))
                         st)))]
        (or then (frame-map db proto))))))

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
                            (assoc m name (merge (select-keys (get m name) ["after" "each" "depth" "frame"]) s)))
                          (into (sorted-map) (map (juxt #(get % "name") identity)) inherited)
                          slots)
        problems  (after-problems (vals merged) (if (and prototype (nil? inherited)) :own :all))]
    (when (seq problems)
      (fail "stereotype '" id "': " (str/join "; " problems)))
    (doseq [{:strs [name each depth frame default] :as s} (vals merged)
            :let [self (some #{name} each) bad #(fail "stereotype '" id "', slot " name ": " %)]]
      (when (and self (nil? depth)) (bad "it is made for its own items: say how many levels (depth)"))
      (when (and self (= [name] (vec each))) (bad "it is made for its own items alone: name the slot it begins from too"))
      (when (and depth (not self)) (bad "depth is of a slot made for its own items (each names itself)"))
      (when (and self frame) (bad "a slot filled by sub-frames is not made for its own items"))
      (when (and (parts/template? s) (some? default)) (bad "a slot made for each item of a list has no default")))))

(def validator-kinds
  "How a validator decides: prose for a model's judgment, else deterministically."
  #{"prose" "datalog" "script" "fn"})

(def deterministic-kinds "The validators the harness runs." #{"datalog" "script" "fn"})

(def grades "A validator's grades, least first." ["trivial" "serious" "fatal"])

(def off-grade
  "The grade that switches a validator off: a sub-stereotype gives it to a validator of an
  inherited one's name (overriding it, as any validator of the same name does), and the
  inherited one is never run, shown to a world or recorded; `frame check` reports it off
  (ticket:32562602). A stereotype cannot switch off what it does not inherit."
  "off")

(defn off? "Is validator `v` switched off?" [v] (= off-grade (get v "grade")))

(defn- query-in
  "The inputs a query's :in names ($ where it names none)."
  [qd]
  (let [in (when (some #{:in} qd) (take-while #(not (keyword? %)) (rest (drop-while #(not= :in %) qd))))]
    (if (seq in) (vec in) '[$])))

(defn- validator-tx
  "A validator written as JSON — {\"name\" \"kind\" \"grade\" \"message\" \"prose\" \"query\"
  \"script\" \"when\" \"needs\" [slot names]} — of the node `of` (a slot's ref or a frame's), as
  tx-data."
  [where of {:strs [name kind grade message prose query script needs over] at "when"}]
  (let [bad (fn [& m] (apply fail where ", validator " name ": " m))
        off (= off-grade grade)]
    (when-not (and (string? name) (re-matches #"[a-z][a-z0-9-]*" name)) (fail where ": a validator's name is lower-case words joined by hyphens: " (pr-str name)))
    (when-not (or off (validator-kinds kind)) (bad "kind is one of " (str/join ", " (sort validator-kinds))))
    (when-not (or off (some #{grade} grades)) (bad "grade is one of " (str/join ", " (conj grades off-grade))))
    (when (and off (or kind prose query script needs at over))
      (bad "a validator switched off (grade off) says only its name, and why in its message"))
    (when (and (not off) (str/blank? (str message))) (bad "it needs a message, what it holds in words"))
    (when-not (or (nil? at) (#{"fill" "applied"} at)) (bad "when is fill or applied"))
    (when-not (or (nil? over) (and (= "judged" over) (= "datalog" kind))) (bad "over is judged, and only a datalog validator's"))
    (when-not (or (nil? needs) (and (sequential? needs) (every? string? needs))) (bad "needs is a list of slot names"))
    (case (if off "off" kind)
      "off" nil
      "prose" (when (str/blank? (str prose)) (bad "a prose validator needs its prose"))
      "datalog" (let [qd (try (edn/read-string (str query)) (catch Exception _ nil))]
                  (when-not (and (vector? qd) (= :find (first qd)))
                    (bad "a datalog validator's query is EDN text, [:find ... :in $ ?w :where ...]"))
                  (when-let [odd (seq (remove '#{$ % ?w ?slot ?item} (query-in qd)))]
                    (bad "its query takes " (str/join " " odd) "; a validator is given $, %, ?w, ?slot and ?item")))
      (when (str/blank? (str script)) (bad "a " kind " validator names its " kind " (\"script\")")))
    (ordered-map
     (remove (comp nil? second))
     [[":node/ref" (str of "!" name)] [":validator/of" (lookup of)] [":validator/name" name]
      [":validator/kind" kind] [":validator/grade" grade] [":validator/message" message]
      [":validator/prose" prose] [":validator/query" query] [":validator/script" script] [":validator/when" at]
      [":validator/over" over]
      [":validator/needs" (when (seq needs) (vec needs))]])))

(defn- condition-problem
  "What is wrong with a link's condition `when` (EDN text of a Datalog query taking $, %
  and ?w, whose rows say it holds), or nil: unset is no problem where `optional?`."
  [condition optional?]
  (if (nil? condition)
    (when-not optional? "it needs its condition, \"when\": a Datalog query whose rows say it holds")
    (let [qd (try (edn/read-string (str condition)) (catch Exception _ nil))]
      (cond
        (not (and (vector? qd) (= :find (first qd)))) "its \"when\" is EDN text, [:find ... :in $ % ?w :where ...]"
        (seq (remove '#{$ % ?w} (query-in qd))) (str "its \"when\" takes " (str/join " " (remove '#{$ % ?w} (query-in qd)))
                                                     "; a condition is given $, % and ?w")))))

(defn- links-tx
  "A stereotype's difference pointers (\"differs\": [{\"to\" \"why\" \"when\"}]) and refinement
  links (\"refines\": [{\"to\" \"why\" \"when\" \"rank\"}]) as tx-data: each an entity of its
  own, `<ref>>diff:<to>` or `<ref>>refine:<to>` (the spec's 4.5; ticket:9f2a17e4). A
  pointer needs its label (why) and may have a condition; a link needs its condition."
  [id ref differs refines]
  (let [bad (fn [what to & m] (apply fail "stereotype '" id "', " what " to " (pr-str to) ": " m))
        one (fn [what {:strs [to why rank] condition "when"}]
              (when (str/blank? (str to)) (fail "stereotype '" id "': a " what " names the stereotype it is \"to\""))
              (when (= (id-of (str to)) id) (bad what to "a frame does not point to itself"))
              (when (str/blank? (str why)) (bad what to "it needs its why, the difference in words"))
              (when-let [p (condition-problem condition (= what "difference pointer"))] (bad what to p))
              (when-not (or (nil? rank) (integer? rank)) (bad what to "rank is a whole number")))
        dups (fn [what xs] (when-let [d (seq (for [[t c] (frequencies (map #(id-of (str (get % "to"))) xs)) :when (> c 1)] t))]
                             (fail "stereotype '" id "' has two " what "s to " (str/join ", " d))))]
    (dups "difference pointer" differs)
    (dups "refinement link" refines)
    (concat
     (for [{:strs [to why] condition "when" :as l} differs
           :let [_ (one "difference pointer" l) t (frame-ref (id-of (str to)))]]
       (ordered-map (remove (comp nil? second))
                    [[":node/ref" (str ref ">diff:" (id-of t))] [":diff/from" (lookup ref)] [":diff/to" (lookup t)]
                     [":diff/why" why] [":diff/when" condition]]))
     (for [{:strs [to why rank] condition "when" :as l} refines
           :let [_ (one "refinement link" l) t (frame-ref (id-of (str to)))]]
       (ordered-map (remove (comp nil? second))
                    [[":node/ref" (str ref ">refine:" (id-of t))] [":refine/from" (lookup ref)] [":refine/to" (lookup t)]
                     [":refine/why" why] [":refine/when" condition] [":refine/rank" rank]])))))

(defn- validators-tx [where of vs]
  (when-let [dups (seq (for [[n c] (frequencies (map #(get % "name") vs)) :when (> c 1)] n))]
    (fail where " names a validator twice: " (str/join ", " dups)))
  (map #(validator-tx where of %) vs))

(defn stereotype-tx
  "A stereotype written as JSON — {\"id\" \"title\" \"doc\" \"applies\" {\"text\" \"gates\"}
  \"evidence\" \"prototype\" \"scripts\" [names] \"phase\" \"order\" \"slots\" [{\"name\" \"question\" \"shape\" \"type\"
  \"default\" \"marker\" \"reads\" [fields] \"makes\" \"evidence\" \"order\" \"mandatory\" true|false
  \"critical\" 0-9 \"cost\" 0-9 \"after\" [slot names] \"each\" [slot names] \"depth\" n \"only\"
  {field value} \"frame\" stereotype \"computed\" filler \"validators\" [validator]}] \"takes\"
  \"yields\" (slot names) \"validators\" [validator]} — as tx-data in the LLM layer's form: the frame, then a node for each slot,
  its default its filler, then each validator a node of its own, `<slot or frame
  ref>!<name>` (`validator-tx`), then its difference pointers and refinement links
  (\"differs\", \"refines\": `links-tx`). -> JSON-shaped items.

  With `db`, a sub-stereotype's \"after\" is checked against its prototype's slots as
  `db` reads them (their dependencies inherited where it gives none); without, or where
  `db` has no such prototype, a name not among its own slots cannot be checked and is let
  by, but its own slots must still make no cycle."
  ([st] (stereotype-tx st nil))
  ([{:strs [id title doc applies evidence prototype scripts phase order takes yields slots validators differs refines]} db]
  (when (str/blank? (str id)) (fail "a stereotype needs an id"))
  (when-not (seq slots) (fail "stereotype '" id "' has no slots"))
  (when-let [dups (seq (for [[n c] (frequencies (map #(get % "name") slots)) :when (> c 1)] n))]
    (fail "stereotype '" id "' names a slot twice: " (str/join ", " dups)))
  (doseq [{:strs [name each depth only frame computed]} slots
          :let [bad #(fail "stereotype '" id "', slot " name ": " %)]]
    (when-not (or (nil? each) (and (sequential? each) (seq each) (every? string? each))) (bad "each is a list of slot names"))
    (when-not (or (nil? depth) (and (integer? depth) (pos? depth))) (bad "depth is a whole number from 1"))
    (when-not (or (nil? only) (map? only)) (bad "only is an object of an item's fields"))
    (when (and frame computed) (bad "it is filled by a sub-frame or computed, not both")))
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
                  [":frame/takes" takes] [":frame/yields" yields]
                  [":frame/prototype" (when prototype (lookup (frame-ref (id-of prototype))))]])]
          (concat
           (map-indexed (fn [i {:strs [name question shape type default marker reads makes evidence order mandatory critical cost tier after
                                          each depth only frame computed]}]
                         (when (and (some? tier) (not (#{"draft" "main"} tier)))
                           (fail "stereotype '" id "', slot " name ": tier is \"draft\" or \"main\", not " (pr-str tier)))
                         (ordered-map
                               (remove (comp nil? second))
                               [[":node/ref" (str ref "/" name)] [":slot/of" (lookup ref)] [":slot/name" name]
                                ;; a sub-stereotype's slot keeps its prototype's place unless it says
                                ;; one; a slot new to it comes after the prototype's
                                [":slot/order" (or order (when-not prototype (inc i)))] [":slot/question" question] [":slot/shape" shape]
                                [":slot/type" type]
                                [":slot/value" (when (some? default) (if (string? default) default (canonical default)))]
                                [":slot/marker" marker]
                                [":slot/reads" (when (seq reads) (vec reads))] [":slot/makes" makes]
                                [":slot/evidence" evidence]
                                [":slot/mandatory" mandatory] [":slot/critical" critical] [":slot/cost" cost]
                                [":slot/tier" tier]
                                [":slot/after" (when (seq after) (vec after))]
                                [":slot/each" (when (seq each) (vec each))] [":slot/depth" depth]
                                [":slot/only" (when only (canonical only))]
                                [":slot/frame" (when frame (lookup (frame-ref (id-of frame))))]
                                [":slot/computed" computed]]))
                       slots)
           (mapcat (fn [{:strs [name validators]}]
                     (validators-tx (str "stereotype '" id "', slot " name) (str ref "/" name) validators))
                   slots)
           (validators-tx (str "stereotype '" id "'") ref validators)
           (links-tx id ref differs refines))))))

;; ------------------------------------------------------------ proposal prototypes
;;
;; What each item of a kind of proposal must hold is a frame of its own, a proposal
;; prototype (:frame/kind proposal, :frame/proposes the kind a slot makes): its
;; validators are inherited, through the frame rules (slot-proposal, item-validator),
;; by every slot that makes that kind, for each item it makes; a stereotype's slot
;; overrides one by giving a validator of the same name ([[facts#106c167f]],
;; ticket:58bf9027). The program ships them (resources/wiki/frame-proposals.json);
;; `frame import` stages them as a transaction, as it does a stereotype.

(def proposal-kinds "The kinds of proposal a slot makes (:slot/makes)." #{"page" "edit" "addition" "graph" "review" "promotion" "source"})

(defn shipped-proposals
  "The proposal prototypes the program ships, as JSON (resources/wiki/frame-proposals.json)."
  []
  (json/read-str (slurp (io/resource "wiki/frame-proposals.json"))))

(defn proposal-tx
  "Proposal prototypes written as JSON — {\"proposals\" [{\"id\" \"proposes\" \"title\"
  \"doc\" \"prototype\" \"validators\" [validator]}]} — as tx-data in the LLM layer's form:
  each a frame of kind proposal, `frame:<id>`, then each of its validators a node of its
  own, `frame:<id>!<name>` (`validator-tx`). -> JSON-shaped items."
  ([] (proposal-tx (shipped-proposals)))
  ([{:strs [proposals]}]
   (when-not (seq proposals) (fail "no proposal prototypes (\"proposals\": [...])"))
   (when-let [dups (seq (for [[n c] (frequencies (map #(get % "id") proposals)) :when (> c 1)] n))]
     (fail "proposal prototypes named twice: " (str/join ", " dups)))
   (vec
    (mapcat
     (fn [{:strs [id proposes title doc prototype validators]}]
       (let [where (str "proposal prototype '" id "'")
             ref   (frame-ref (id-of (str id)))]
         (when (str/blank? (str id)) (fail "a proposal prototype needs an id"))
         (when-not (proposal-kinds proposes)
           (fail where ": proposes one of " (str/join ", " (sort proposal-kinds))))
         (cons (ordered-map
                (remove (comp nil? second))
                [[":node/ref" ref] [":frame/kind" "proposal"] [":frame/proposes" proposes]
                 [":frame/title" title] [":frame/doc" doc]
                 [":frame/prototype" (when prototype (lookup (frame-ref (id-of prototype))))]])
               (validators-tx where ref validators))))
     proposals))))

(defn proposal-prototypes
  "The proposal prototypes in the graph: {kind [their refs]}."
  [db]
  (reduce (fn [m [k r]] (update m k (fnil conj []) r)) (sorted-map)
          (sort (d/q '[:find ?k ?r :where [?p :frame/proposes ?k] [?p :node/ref ?r]] db))))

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
;;   {"mentions": ["recipe" "dish"]}      the task's text, or the head of one of its
;;                                        documents (frontmatter, title, opening:
;;                                        head-chars), has one of these words
;;   {"lacks": ["recipe"]}                neither has any of them
;;
;; "mentions" and "lacks" are for what the data is, which the task's words may not say
;; ("Ingest this" with a recipe given; ticket:430d5c61).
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

(def head-chars
  "How much of a document's beginning a \"mentions\" or \"lacks\" gate reads: its
  frontmatter, title and opening, where what kind of document it is is said."
  1500)

(defn- said
  "The words of a task's text and of the heads of its documents."
  [task docs]
  ;; (a reduce: `apply into` with two documents takes the first's words for a transducer)
  (reduce into (words task) (for [{:keys [text]} docs :when text]
                              (words (subs text 0 (min head-chars (count text)))))))

(defn gate-passes?
  "Does one gate pass for a task (its text) and its documents ([{:ref :text}])?"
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
           "mentions"       (boolean (some (said task docs) (map str/lower-case arg)))
           "lacks"          (not (some (said task docs) (map str/lower-case arg)))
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

(defn- script-outputs
  "The refs a script's answer names as what it made or found (its :outputs), as the
  graph names them."
  [outs]
  (vec (distinct (keep #(when (and (string? %) (not (str/blank? %))) (pipeline/canon (str/trim %)))
                       (if (sequential? outs) outs [outs])))))

(defn invoke-script
  "Invoke a script the frame `st` names, with a world's arguments -> {:description
  what the script did, or why it was not run, as text; :outputs the refs of what it
  made or found, where it names them (wiki.plugin/script!: a :run that answers
  {:description :outputs})}."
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
        unknown (when (map? given) (remove names (keys given)))
        out (cond
            (not (some #{script} (get st "scripts")))
            (str "error: this frame names no script \"" script "\"; it names: " (str/join ", " (get st "scripts")))
            (nil? reg) (str "error: the script \"" script "\" is not available here")
            (not (map? given)) "error: give the arguments as an object, name -> value"
            (seq unknown) (str "error: \"" script "\" takes no argument " (str/join ", " unknown))
            (seq missing) (str "error: \"" script "\" needs " (str/join ", " missing))
            :else (try (let [r (run (into {} (for [[k v] given] [k (str v)])))]
                         (if (map? r)
                           {:description (str (or (:description r) (get r "description")))
                            :outputs (script-outputs (or (:outputs r) (get r "outputs")))}
                           {:description (str r) :outputs []}))
                       (catch Exception e {:description (str "error: " (or (ex-message e) (str e))) :outputs []})))]
    (if (string? out) {:description out :outputs []} out)))

(defn run-script
  "Invoke a script the frame `st` names, with a world's arguments -> the description
  of the invocation (what the script did, or why it was not run), as text."
  [st args]
  (:description (invoke-script st args)))

(defn- after-text
  "What a slot's heading says of the slots it is asked after, or \"\"."
  [slot]
  (if-let [a (seq (get slot "after"))]
    (fill-in (get @spec "slot_after") {:slots (str/join ", " (map #(str "`" % "`") a))})
    ""))

(defn- render-validator
  "A validator as the world is told of it: what it holds and its grade (a prose one's
  text, to apply itself); never its query or its code."
  [sp {:strs [kind grade message prose]}]
  (let [g (get-in sp ["grade_text" grade] grade)]
    (if (= "prose" kind)
      (fill-in (get sp "slot_validator_prose") {:grade g :message message :prose prose})
      (fill-in (get sp "slot_validator") {:grade g :message message}))))

(defn- part-text
  "What the stereotype says of a slot that is made for each item of a list, filled by a
  sub-frame or computed; nothing of any other."
  [sp slot]
  (let [{:strs [each depth only frame computed name]} slot
        of (str (str/join ", " (map #(str "`" % "`") (remove #{name} each)))
                (when only (str " (those with " (str/join ", " (for [[k v] (sort only)] (str k " " (if (sequential? v) (str/join " or " v) v)))) ")")))]
    (cond
      computed (fill-in (get sp "slot_computed") {})
      (and frame (seq each)) (fill-in (get sp "slot_frame_each") {:each of :frame frame})
      frame    (fill-in (get sp "slot_frame") {:frame frame})
      (seq each) (str (fill-in (get sp "slot_each") {:each of})
                      (when depth (fill-in (get sp "slot_depth") {:depth depth})))
      :else "")))

(defn render-stereotype
  "The stereotype as the world reads it: the same bytes for the same version."
  [st]
  (let [sp @spec st (parts/base st)]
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
                  (apply str (for [v (get slot "validators") :when (and (not (off? v)) (not= "applied" (get v "when")))] (render-validator sp v)))
                  (part-text sp slot)
                  (when-let [t (get-in sp ["slot_makes" (get slot "makes")])] (fill-in t {}))
                  (when-let [r (seq (get slot "reads"))]
                    (fill-in (get sp "slot_reads") {:fields (str/join ", " (map #(str "`" % "`") r))}))
                  (when-let [e (get slot "evidence")] (fill-in (get sp "slot_evidence") {:evidence e})))))
     (when-let [vs (seq (remove #(or (off? %) (= "applied" (get % "when"))) (get st "validators")))]
       (apply str (get sp "frame_validators")
              (for [{:strs [grade message prose kind]} vs]
                (fill-in (get sp "frame_validator") {:grade (get-in sp ["grade_text" grade] grade)
                                                     :message (if (= "prose" kind) (str message ": " prose) message)}))))
     (when-let [ps (seq (get st "differs"))]
       (apply str (get sp "differs_header")
              (for [{:strs [to why] condition "when"} ps]
                (fill-in (get sp "differs_line") {:to to :why why :when (if condition (get sp "differs_when") "")}))))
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

(def ^:private brief-doc-chars
  "Maximum characters of a single document included in `render-task-brief` for
  orchestrator selection (`pick`) and tie-breaking (`judge`)."
  2000)

(defn- doc-outline
  "A compact structural summary of a long document for `render-task-brief`: word and
  line counts, plus page count for PDF extractions with `--- page N ---` markers or
  top-level `#`/`##` Markdown headings (a PDF extraction without page markers or plain
  text without Markdown headings falls back to word and line counts)."
  [text]
  (let [lines    (str/split-lines text)
        words    (count (re-seq #"\S+" text))
        pages    (count (re-seq #"(?m)^---\s*page\s+\d+\s*---$" text))
        headings (when (zero? pages)
                   (->> lines
                        (filter #(re-matches #"^#{1,2}\s+\S.*" %))
                        (take 12)
                        vec))]
    (str "(" words " words, " (count lines) " lines"
         (when (pos? pages) (str ", " pages " pages"))
         ")"
         (when (seq headings)
           (str "\nHeadings:\n" (str/join "\n" (map #(str "- " %) headings)))))))

(defn render-task-brief
  "A bounded rendering of the task and its documents for orchestrator `pick` and
  `judge` calls, so large documents never blow up selection/judging prompts. Short
  documents (at most `max-chars` characters) are included verbatim; longer ones show
  their size, outline/headings, and opening excerpt."
  ([task docs] (render-task-brief task docs brief-doc-chars))
  ([task docs max-chars]
   (let [sp @spec]
     (apply str (fill-in (get sp "task_header") {:task task})
            (for [{:keys [ref raw text image]} docs]
              (if image
                (fill-in (get sp "data_image_header") {:ref ref})
                (let [hdr (if raw
                            (fill-in (get sp "data_extracted_header") {:ref ref :raw raw})
                            (fill-in (get sp "data_header") {:ref ref}))]
                  (if (<= (count (str text)) max-chars)
                    (str hdr text "\n")
                    (str hdr (doc-outline text) "\n\n"
                         (subs text 0 max-chars)
                         "\n… [truncated for selection/judging; full document is given to the world]\n")))))))))

(def loop-tools
  "The names of a world's own tools as the harness's model loop gives them (`tools`),
  under the keys its messages name them by ({fill_tool} &c. in frame.json): what a
  world's question or answer tells it to call. A world driven otherwise names its own
  (:tool-names; over MCP, wiki.frame-world's), so it is told to call the tool it has
  (ticket:ef514889)."
  {:fill_tool "fill_slot" :patch_tool "patch_slot" :excuse_tool "excuse" :switch_tool "switch_frame"
   :finish_step "call no more tools"})

(defn tool-names
  "The names world `w` calls its own tools by (`loop-tools`, over them its :tool-names)."
  [w]
  (merge loop-tools (:tool-names w)))

(defn- say
  "A message of frame.json, `k`, filled in with `m` and the names of world `w`'s tools."
  [w k m]
  (fill-in (get @spec k) (merge (tool-names w) m)))

(declare fill-tool-name tool-prefix)

(defn- slot-prompt
  "The question about `slot`, the `i`th the agenda asks; it is called by its number in
  the stereotype's text (which lists the slots in :slot/order, the same for every
  world of the stereotype). The first question says which frame is the world's. It
  names the fill tool of `names` (`tool-names`), a typed slot's own under `prefix`
  (`tool-prefix`). A slot made from a template is called by its template's number."
  [st slot i instance names prefix]
  (let [st (parts/base st)
        n  (inc (count (take-while #(not= (or (get slot "made_from") (get slot "name")) (get % "name")) (get st "slots"))))]
    (str (when (and instance (zero? i))
           (fill-in (get @spec "instance_note") {:instance instance :stereotype (get st "ref")}))
         (fill-in (get @spec "slot_prompt") (merge names (when-let [own (and (= "fill_slot" (:fill_tool names)) (fill-tool-name prefix slot))]
                                                           {:fill_tool own})
                                                         {:n n :total (count (get st "slots"))
                                                          :name (get slot "name") :question (get slot "question")})))))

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

(defn render-settled-fills
  "A compact, byte-stable rendering of the fills settled so far (and pages already
  read), for per-slot non-chat execution ([[facts#8c312a93]], [[facts#0c788e10]]):
  each slot sees the frame's validated state rather than an ever-growing chat
  transcript of earlier tool chatter. The mode-specific guidance lives here so the
  shared `system_prompt` stays accurate and byte-identical across both modes."
  ([rec] (render-settled-fills rec nil))
  ([rec instance]
   (let [fills (get rec "fills")
         reads (distinct (keep #(get % "ref") (get rec "reads")))]
     (str "# Frame state so far (per-slot mode)\n\n"
          "Each slot is asked as a self-contained question over the task data, the stereotype, "
          "and the validated fills settled so far (not an open-ended chat): earlier slots' "
          "reads and tool chatter are not carried forward, so read any page you need for this slot.\n\n"
          (when instance (str "Frame: `" instance "`\n\n"))
          (apply str
                 (for [{:strs [slot status value basis]} fills]
                   (str "## `" slot "` (" (or status "inferred") ")\n"
                        (when (seq basis) (str "Basis: " (str/join ", " basis) "\n"))
                        (if (string? value) value (canonical value))
                        "\n\n")))
          (when (seq reads)
            (str "Pages already read in earlier slots: " (str/join ", " reads) "\n"))))))

(declare world-st slot-question)

(defn slot-messages
  "The self-contained messages for asking one slot `slot` in non-chat mode: the shared
  cached prefix (system prompt, task data + images, stereotype), then the settled frame
  state so far (closed by a cache breakpoint), then this slot's question."
  [w i slot]
  (let [{:keys [task-text images record instance]} w
        data    (into [{"type" "text" "text" task-text}] (map image-part (vec images)))
        ;; the slots made from one template are all given the same settled fills, so that they
        ;; share the cache and none rests on another's answer (`:settled`)
        settled (render-settled-fills (or (:settled w) @record) instance)
        q       (slot-question w i slot)]
    [{"role" "system" "content" (get @spec "system_prompt")}
     {"role" "user"
      ;; (the settled fills are always sent: they carry the per-slot mode's guidance)
      "content" (conj (update data (dec (count data)) assoc "cache_control" breakpoint)
                      {"type" "text" "text" (str (render-stereotype (world-st w)) (:context w)) "cache_control" breakpoint}
                      {"type" "text" "text" settled "cache_control" breakpoint}
                      {"type" "text" "text" q})}]))

(defn- tool-name [t] (get-in t ["function" "name"]))

(defn- fill-tool-name
  "The tool that fills `slot` by its type's schema, or nil where it says no type or is not
  asked of the model. One made from a template has its template's. `prefix`: nil, or the id
  of the stereotype of a sub-frame, whose slots' names are its own (`tool-prefix`)."
  [prefix slot]
  (when (and (get slot "schema") (not (parts/program-run? slot)))
    (str "fill_" (when prefix (str prefix "_")) (or (get slot "made_from") (get slot "name")))))

(defn- fill-tool-of
  "fill_slot for one slot, its value's schema its type's; nil where it says no type."
  [prefix slot]
  (when-let [n (fill-tool-name prefix slot)]
    (-> (get @spec "fill_tool")
        (assoc-in ["function" "name"] n)
        (assoc-in ["function" "description"] (fill-in (get @spec "fill_typed") {:name (get slot "name") :question (get slot "question")}))
        (update-in ["function" "parameters" "properties"] #(-> % (dissoc "slot") (assoc "value" (get slot "schema"))))
        (assoc-in ["function" "parameters" "required"] ["value" "status" "basis"]))))

(defn tools
  "The tools every world has, the same for every slot and every frame, in one order:
  the wiki's read tools, fill_slot, patch_slot, excuse, switch_frame and run_script
  (which runs only what the frame names), so that worlds of different frames share the
  cache up to the stereotype.

  With a stereotype `st` whose slots say their types, a tool besides for each of those,
  `fill_<slot>`, whose value is the JSON Schema of the slot's type (`fill-tool-of`): the
  provider generates the fill by it, where fill_slot takes any text. They are the same
  for every slot asked of one stereotype, so its worlds share the cache; a world of
  another stereotype does not share its tools. `subs`, the stereotypes of the sub-frames
  its slots name (`sub-stereotypes`), have theirs beside them, `fill_<id>_<slot>`: a frame
  and all its parts are given one list, so that every request of the tree shares the cache."
  ([] (tools nil))
  ([st] (tools st nil))
  ([st subs]
   (vec (sort-by tool-name (into (conj (vec (get @ask/spec "tools"))
                                       (get @spec "fill_tool") (get @spec "script_tool") (get @spec "view_tool")
                                       (get @spec "patch_tool") (get @spec "excuse_tool") (get @spec "switch_tool"))
                                 (concat (keep #(fill-tool-of nil %) (get (parts/base st) "slots"))
                                         (for [sub subs slot (get sub "slots") :let [t (fill-tool-of (get sub "id") slot)] :when t] t)))))))

;; ------------------------------------------------------------------- a world stopped
;;
;; A world whose run ends on a provider's error, a cancel or a server stop is stopped, not
;; finished (ticket:0c0ebf86, ticket:408609db; the spec's 6.3): it is not judged incomplete,
;; and its record says why it stopped — `stop-of`: {"kind" provider|cancel|server|error
;; "error" the words "passes" now|soon|later|no "until" a date "at" when}. Whether it
;; passes is what a resume can count on: now (nothing to wait for: a cancel, a server stopped),
;; soon (a 5xx, a rate limit, a timeout: ask again in a while), later (a usage limit, until
;; the date the provider names), no (a refusal that will not pass by itself: a key refused, a
;; request the provider will not take). A stop that will not pass soon ends the whole run at
;; once: every other world of it stops at its next request, and nothing more is asked of
;; that provider (`halts-run?`).

(def ^:dynamic *stop*
  "What stops a run from outside, asked before each request a world makes: (fn []) -> a
  stop (`stop-of`'s) or nil. A task run binds it to its cancel (wiki.task-runs/cancel!);
  the futures a run starts convey it."
  (fn [] nil))

(defn- now-text []
  (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssxxx")
           (.truncatedTo (java.time.OffsetDateTime/now) java.time.temporal.ChronoUnit/SECONDS)))

(defn stop-of
  "Why a world's run stopped, from what ended it: an exception (a provider's error, or
  one that carries a stop as ex-data ::stop) or its words -> {\"kind\" \"error\" \"passes\"
  \"until\" \"status\" \"at\"}, those that apply."
  [e]
  (let [data   (when (instance? clojure.lang.IExceptionInfo e) (ex-data e))
        given  (::stop data)
        msg    (if (instance? Throwable e) (or (ex-message e) (str e)) (str e))
        status (or (:http-status data)
                   (some-> (re-find #"(?i)\b(?:API error|HTTP Error|status(?: code)?)[: ]+(\d{3})\b" msg) second parse-long))
        until  (some-> (re-find #"(?i)regain access on (\d{4}-\d{2}-\d{2})" msg) second)
        limit? (re-find #"(?i)usage limit|credit balance|insufficient credit|quota" msg)
        slow?  (or (instance? java.net.http.HttpTimeoutException e) (instance? java.net.SocketTimeoutException e)
                   (instance? java.net.ConnectException e) (re-find #"(?i)timed? ?out|overloaded|connection (?:reset|refused)" msg))
        provider? (or status limit? slow? (re-find #"(?i)\bAPI\b|provider|model" msg))]
    (if given
      (merge {"at" (now-text)} given)
      (into (array-map)
            (remove (comp nil? second))
            [["kind" (if provider? "provider" "error")]
             ["error" msg]
             ["status" status]
             ["passes" (cond (or limit? until) "later"
                             (or slow? (= 429 status) (and status (>= status 500))) "soon"
                             :else "no")]
             ["until" until]
             ["at" (now-text)]]))))

(defn halts-run?
  "Does stop `s` end the whole run at once — a refusal that will not pass soon, or a cancel
  of the run? (Every world of a run asks the same provider: asking it again for the
  others, or for a verification, is asking for the same refusal.)"
  [s]
  (boolean (or (#{"later" "no"} (get s "passes")) (= "cancel" (get s "kind")))))

(defn stop-text
  "A stop in a line: what stopped it and whether it passes."
  [s]
  (when s
    (str (case (get s "kind")
           "cancel" "cancelled"
           "server" "the server stopped while it ran"
           "verification" "its verification reached no verdict"
           "incomplete" "the world chosen is incomplete"
           "provider" "the model's provider refused it"
           "stopped")
         (when-let [e (not-empty (str (get s "error")))] (str ": " e))
         (case (get s "passes")
           "now" " (nothing to wait for: resume it)"
           "soon" " (it should pass: resume it in a while)"
           "later" (str " (it passes " (if-let [u (get s "until")] (str "on " u) "later") ": resume it then, or with another model)")
           "no" " (it will not pass by itself: resume it with another model, or once it is mended)"
           ""))))

;; ------------------------------------------------------------------- a world

(defn- assemble-calls
  "Tool calls from a stream's toolcall deltas (by index: an id, a name, the
  arguments' pieces, and any provider extra_content such as Gemini thought_signature)."
  [deltas]
  (let [by (reduce (fn [m {:strs [index id function extra_content]}]
                     (let [i (or index 0)]
                       (cond-> (update-in m [i :args] str (get function "arguments" ""))
                         (seq id) (assoc-in [i :id] id)
                         (seq (get function "name")) (assoc-in [i :name] (get function "name"))
                         (seq extra_content) (assoc-in [i :extra-content] extra_content))))
                   (sorted-map) deltas)]
    (vec (for [[i {:keys [id name args extra-content]}] by :when name]
           (cond-> {"id" (or id (str "call_" i)) "type" "function"
                    "function" {"name" name "arguments" (if (str/blank? args) "{}" args)}}
             (seq extra-content) (assoc "extra_content" extra-content))))))

(defn- call-model
  "One request: -> {:message assistant-message :usage {...}}."
  [conn messages tools]
  (let [content (StringBuilder.) calls (atom []) usage (atom nil)]
    (ask/chat-stream (assoc conn :messages messages :tools tools :cache-tail true)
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
    :namespaces (nss/all-json)
    :authority (or authority {:may-read? (constantly true) :may-graph? true :may-embed? true})
    ;; the last cut made of the reading: [the db it was cut from, the cut]
    :cut (atom nil)}))

(def kept-apart
  "The refs a world's token keeps from it but for its own and what its task's data
  names (`data-owns`): every world's frame (and its slots and items, under it) and
  every task."
  ["frame:task-" "task:"])

(defn world-of-ref
  "A world's frame ref, frame:task-<id>/<stem> -> the id of its task, or nil for any
  other ref (a slot or item under a frame is not a frame)."
  [ref]
  (second (re-matches #"frame:task-([^/\s]+)/[^/\s]+" (str/trim (str ref)))))

(defn data-owns
  "What a world of task `task-id` is given to read, of what `kept-apart` keeps from it,
  because its task is about it (the spec's staged visibility, 9; ticket:f15982e3): each
  world's frame named among the task's `data` (refs) and that world's task — the frame's
  slots, items and validations with it, as they are under its ref. Never a world of its
  own task: a sibling stays kept apart, whatever the data says."
  [task-id data]
  (vec (distinct (mapcat (fn [r]
                           (let [r (str/trim (str r))
                                 t (world-of-ref r)]
                             (when (and t (not= t task-id)) [r (str "task:" t)])))
                         data))))

(defn world-token
  "A world's capability: `parent` (a token its runner holds) narrowed, or one minted
  from the knowledge base's keeper (the root secret is read in this process, never
  shown) — `allow read,embed`, confined to `instance` and its task `task-id` among
  what `kept-apart` names, and to the worlds' frames its task's `data` names
  (`data-owns`), for a day."
  ([parent instance task-id] (world-token parent instance task-id nil))
  ([parent instance task-id data]
  (let [caveats ["allow read,embed"
                 (str "confine " (str/join "," (map cap/ref-item kept-apart)) " "
                      (str/join "," (map cap/ref-item (into [instance (str "task:" task-id)] (data-owns task-id data)))))
                 (str "before " (cap/expiry "1d"))
                 (str "note a world's reading: " instance)]]
    (if parent (cap/attenuate parent caveats) (cap/mint caveats)))))

(defn- visible-db
  "What a world's graph_query reads: its reading, cut down to what its token may read
  unless it may read the whole graph, and to what any model may (wiki.restricted) — the
  cut made again only when the reading has changed."
  [{:keys [conn authority cut]}]
  (let [db @conn
        [from made] @cut]
    (if (identical? from db)
      made
      (let [made (restricted/to-a-model
                  (if (:may-graph? authority)
                    db
                    (share/cut-down db (fn [ref] (boolean ((:may-read? authority) ref))))))]
        (reset! cut [db made])
        made))))

(defn transact!
  "Lay tx-data (JSON-shaped) over a world's reading, as a transaction file would be
  applied. -> its warnings."
  [{:keys [conn vocab namespaces]} items]
  (let [{:keys [warnings error]} (g/apply-llm! conn vocab namespaces
                                               {:file overlay/stage :committed nil
                                                :data (conj (vec items) {":db/id" "datomic.tx" ":tx/label" "a world's frame"})})]
    (cond-> (vec warnings) error (conj error))))

(defn laid-over
  "`db` with tx-data (JSON-shaped, as a transaction file has it) laid over, on a
  connection that writes nothing -> {:db :warnings}: what a proposal would make of the
  graph."
  [db tx]
  (let [rd (reading db)
        warnings (transact! rd tx)]
    {:db @(:conn rd) :warnings warnings}))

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

;; ------------------------------------------------------------- promotions
;;
;; A slot that makes promotion (the generalizer's: ticket:dc107616, the spec's 8.2-8.3)
;; proposes changes to stereotypes. Each item names one stereotype, gives the change as
;; exact tx-data (or a whole stereotype, as `frame import` takes it) and the worlds it
;; rests on. The harness records, as the item is filled, the stereotype as the world
;; read it (`promotion-basis`: the commit it pins to and its fingerprint) — what the
;; promotion was composed against, and is refused when it has moved from. `frame write`
;; files a promotion in the review queue (wiki.frame-promote), never in the graph.

(defn promotion-target
  "The stereotype a promotion item names, as a frame: ref, or nil."
  [item]
  (let [r (some-> (get item "stereotype") str str/trim (str/replace #"^\[\[|\]\]$" "") (str/replace #"\|.*$" "") str/trim)]
    (when-not (str/blank? r)
      (if (str/starts-with? r "frame:") r (str "frame:" r)))))

(defn revised-item
  "The promotion a promotion item says it revises — its \"revises\", a review item sent
  back with the operator's critique (ticket:a189d573) — as a review: ref, or nil (also
  where it is not a review item's ref: `promotion-problems` says so)."
  [item]
  (let [r (some-> (get item "revises") str str/trim (str/replace #"^\[\[|\]\]$" "") str/trim)]
    (when (and r (re-matches #"(review:)?[0-9a-f]{8}" r))
      (if (str/starts-with? r "review:") r (str "review:" r)))))

(defn promotion-basis
  "The stereotype `target` as `db` reads it, for a promotion's basis: `pin-of`'s
  {\"commit\" \"version\"}, or {} where there is no such stereotype (a new one)."
  [db target]
  (let [st (frame-map db target)]
    (if (and st (= "stereotype" (get st "kind"))) (pin-of st) {})))

(defn promotion-tx
  "A promotion item's tx-data: its \"tx\", or its \"import\" made tx-data as `frame
  import` makes it (`db`, where given, checks a sub-stereotype's dependencies)."
  [item db]
  (if-let [imp (get item "import")]
    (stereotype-tx imp db)
    (vec (get item "tx"))))

(defn- in-scope?
  "Is `ref` the stereotype `target` or a part of it: a slot (<target>/<slot>), a
  validator (<target>/<slot>!<name>, <target>!<name>)?"
  [target ref]
  (and (string? ref)
       (or (= ref target) (str/starts-with? ref (str target "/")) (str/starts-with? ref (str target "!")))))

(defn- llm-attribute-problem
  "What is wrong with `a` as an attribute a promotion may state, by the schema, or nil."
  [schema a]
  (let [spec (get schema a)]
    (cond (not (str/starts-with? (str a) ":")) (str "\"" a "\" is not an attribute")
          (nil? spec) (str a " is not in the schema")
          (not= "llm" (get spec ":graph/layer" "llm")) (str a " is the " (get spec ":graph/layer") " layer's, not the llm layer's"))))

(defn promotion-problems
  "What is wrong with one item of a slot that makes promotion -> [text]: its shape, and
  that its tx-data changes only the stereotype it names (the frame, its slots, its
  validators), in the llm layer's attributes."
  [item]
  (let [m      (when (map? item) item)
        target (when m (promotion-target m))
        tx     (get m "tx")
        imp    (get m "import")]
    (cond
      (nil? m) ["each item is an object with \"stereotype\", \"change\", \"tx\" (or \"import\") and \"frames\""]
      (nil? target) ["name the stereotype the promotion changes as \"stereotype\" (a frame: ref)"]
      (str/starts-with? target "frame:task-") [(str target " is a world's frame, not a stereotype")]
      (str/blank? (str (get m "change"))) [(str "say what the promotion of " target " changes, and why, as \"change\"")]
      (not (sequential? (get m "frames"))) [(str "name the worlds' frames the promotion of " target " rests on as \"frames\", a list")]
      (= (nil? tx) (nil? imp)) [(str "give the promotion of " target " as \"tx\" (exact tx-data) or as \"import\" (a whole stereotype), one of them")]
      (and (some? (get m "revises")) (nil? (revised-item m)))
      [(str "\"revises\" names the promotion sent back that this one revises, as its review item's ref (review:<id>), not " (pr-str (get m "revises")))]
      imp (let [made (try (stereotype-tx imp nil) (catch clojure.lang.ExceptionInfo e (ex-message e)))]
            (cond (string? made) [made]
                  (not= target (frame-ref (id-of (str (get imp "id"))))) [(str "the stereotype imported is " (frame-ref (id-of (str (get imp "id")))) ", not " target)]
                  :else []))
      (not (and (sequential? tx) (seq tx))) [(str "the promotion of " target "'s \"tx\" is a list of tx-data, not empty")]
      :else
      (let [schema (json/read-str (slurp (nss/file "graph" "schema.json")))]
        (vec (for [[i x] (map-indexed vector tx)
                   p (cond
                       (map? x)
                       (let [r (get x ":node/ref")]
                         (if-not (in-scope? target r)
                           [(str "statement " (inc i) " is of " (or r "no :node/ref") ", not of " target " or its slots and validators")]
                           (keep #(llm-attribute-problem schema %) (remove #{":node/ref"} (keys x)))))
                       (and (sequential? x) (= ":db/retract" (first x)) (= 4 (count x)))
                       (let [[_ [k r] a] x]
                         (cond (not (and (= ":node/ref" k) (in-scope? target r)))
                               [(str "retraction " (inc i) " is not of " target " or its slots and validators")]
                               :else (keep identity [(llm-attribute-problem schema a)])))
                       :else [(str "statement " (inc i) " is neither an entity map nor [\":db/retract\", [\":node/ref\", ref], attribute, value]")])]
               p))))))

(def independence-query
  "The built-in validator `independent` of a slot that makes promotion (EVD-1, as the
  graph can say it): its rows are the items whose evidence does not hold — fewer than two
  worlds cited; a ref that is no world's frame; the generalizer's own world; two worlds
  of one task; one world shown (:frame/saw) a page another proposed as new — each row
  [item, why, world, other world]."
  (str "[:find ?ir ?why ?ar ?br :in $ % ?w ?slot :where [?i :item/of ?slot] [?i :node/ref ?ir]"
       " (or-join [?i ?w ?why ?ar ?br]"
       "  (and (not-join [?i] [?i :item/evidence ?a1] [?i :item/evidence ?b1] [(not= ?a1 ?b1)])"
       "       [(ground \"fewer than two worlds are cited\") ?why] [(ground \"\") ?ar] [(ground \"\") ?br])"
       "  (and [?i :item/evidence ?a] (not [?a :frame/kind \"instance\"]) [?a :node/ref ?ar]"
       "       [(ground \"not a world's frame\") ?why] [(ground \"\") ?br])"
       "  (and [?i :item/evidence ?w] [?w :node/ref ?ar] [(ground \"the proposing world's own frame\") ?why] [(ground \"\") ?br])"
       "  (and [?i :item/evidence ?a] [?i :item/evidence ?b] [(not= ?a ?b)] [?a :frame/task ?t] [?b :frame/task ?t]"
       "       [?a :node/ref ?ar] [?b :node/ref ?br] [(compare ?ar ?br) ?c] [(neg? ?c)] [(ground \"of the same task\") ?why])"
       "  (and [?i :item/evidence ?a] [?i :item/evidence ?b] [(not= ?a ?b)] [?a :frame/saw ?x]"
       "       [?bs :slot/of ?b] [?bi :item/of ?bs] [?bi :item/names ?x] [?bs :slot/name ?bn]"
       "       (slot-attr ?b ?bn :slot/makes \"page\" ?unused)"
       "       [?a :node/ref ?ar] [?b :node/ref ?br] [(ground \"was shown a page the other proposed\") ?why]))]"))

(def given-query
  "The built-in validator `given` of a slot that makes promotion (ticket:f15982e3): its
  rows are the items citing a world's frame that is not among the task's data — what
  the proposing world could not have read, its token confining it to the worlds its
  task names (`data-owns`) — each row [item, why, world, \"\"]. The proposing world's
  own frame is `independent`'s to refuse."
  (str "[:find ?ir ?why ?ar ?br :in $ % ?w ?slot :where [?i :item/of ?slot] [?i :node/ref ?ir]"
       " [?i :item/evidence ?a] [?a :frame/kind \"instance\"] [(not= ?a ?w)] [?w :frame/task ?t]"
       " (not [?t :task/data ?a]) [?a :node/ref ?ar]"
       " [(ground \"not among the task's data: the world could not read it\") ?why] [(ground \"\") ?br]]"))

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
  shape is `[ref]` (or begins so); for a page, what its Markdown links to and cites as the pipeline reads
  a page (:item/links, :item/cites); for an edit, its old and new text; for a promotion,
  the stereotype it changes (:item/names), the worlds it rests on (:item/evidence) and
  the role it gives the page (:item/role: its \"role\"), the document it is of
  (:item/document: its \"of\", a source: or raw: ref) and, of a part of a work, how it came
  to be (:item/how: file or cut; wiki.frame-work), and of a work's planned page the
  world that planned it (:item/world: its \"world\");
  the stereotype as the world read it (:item/basis-commit, :item/basis-version: `basis`,
  (fn [target]) -> `promotion-basis`'s map, where given) and the promotion sent back it
  revises (:item/revises: `revised-item`). A value that is no list has
  no items, unless the slot says what it makes."
  ([slot-ref slot value] (items-tx slot-ref slot value nil))
  ([slot-ref slot value basis]
  (let [makes (get slot "makes")
        refs? (str/starts-with? (str (some-> (get slot "shape") str str/trim)) "[ref]")
        v     (parse-value value)
        items (cond makes (as-items v) (sequential? v) (vec v) :else [])]
    (vec
     (map-indexed
      (fn [i it]
        (let [m     (when (map? it) it)
              promo (when (and m (= "promotion" makes)) (promotion-target m))
              names (if (= "promotion" makes)
                      promo
                      (named-page (if (and refs? (string? it)) it (get m "ref"))))
              ev    (when promo (vec (distinct (keep named-page (as-items (get m "frames"))))))
              bs    (when (and promo basis) (basis promo))
              rv    (when promo (revised-item m))
              refs  (when (and names (= "page" makes) (string? (get m "markdown")))
                      (pipeline/page-refs (get m "markdown") names))
              old   (when (= "edit" makes) (get m "old"))
              new   (when (= "edit" makes) (get m "new"))
              ;; the document it is of: a source: or raw: ref, a part's lines left off
              doc   (when-let [[_ d] (and (string? (get m "of")) (re-matches #"((?:source|raw):[^#]+)(?:#lines=\d+-\d+)?" (str/trim (get m "of"))))]
                      d)]
          (ordered-map
           (remove (comp nil? second))
           [[":node/ref" (str slot-ref "#" (inc i))] [":item/of" (lookup slot-ref)] [":item/order" (inc i)]
            [":item/value" (canonical it)]
            [":item/names" (when names (lookup names))]
            [":item/role" (when (and (string? (get m "role")) (not (str/blank? (get m "role")))) (str/trim (get m "role")))]
            [":item/how" (when (#{"file" "cut"} (get m "how")) (get m "how"))]
            ;; (of a part of a work: what the part is called — its pages, its heading)
            [":item/label" (when (and (get m "how") (string? (get m "label")) (not (str/blank? (get m "label")))) (get m "label"))]
            [":item/document" (when doc (lookup doc))]
            [":item/world" (when (and (string? (get m "world")) (world-of-ref (get m "world"))) (lookup (str/trim (get m "world"))))]
            [":item/links" (when (seq (:links refs)) (mapv lookup (:links refs)))]
            [":item/cites" (when (seq (:cites refs)) (mapv lookup (:cites refs)))]
            [":item/old" (when (some? old) (str old))]
            [":item/new" (when (some? new) (str new))]
            [":item/evidence" (when (seq ev) (mapv lookup ev))]
            [":item/basis-commit" (get bs "commit")]
            [":item/basis-version" (when bs (or (get bs "version") "absent"))]
            [":item/revises" (when rv (lookup rv))]])))
      items)))))

(defn fill-tx
  "A fill as tx-data: the instance's slot node, its value as text, its status, where it
  was carried over from (its \"carried\": {\"world\" \"slot\"}), and the basis it names that the reading knows (the rest is kept in the world's log only); then
  its items, each an entity (`items-tx`), by what the frame says of the slot (`slot-map`,
  a slot of `frame-map`: what it makes, its shape)."
  ([reading instance fill] (fill-tx reading instance fill nil))
  ([{:keys [conn]} instance {:strs [slot status basis value carried]} slot-map]
   (let [db    @conn
         known (filter #(and (string? %) (d/entid db [:node/ref %])) basis)
         ref   (str instance "/" slot)]
     (into [(ordered-map
             (remove (comp nil? second))
             [[":node/ref" ref] [":slot/of" (lookup instance)] [":slot/name" slot]
              [":slot/made-from" (get slot-map "made_from")]
              [":slot/for" (when-let [[s n] (get slot-map "source")] (lookup (str instance "/" s "#" n)))]
              [":slot/value" (if (string? value) value (canonical value))]
              [":slot/status" status]
              [":slot/basis" (when (seq known) (mapv lookup known))]
              ;; a fill carried over from another world of the task (`carry-over!`)
              [":slot/carried-from" (when carried (lookup (str (get carried "world") "/" (get carried "slot"))))]])]
           (items-tx ref slot-map value #(promotion-basis db %))))))

;; ------------------------------------------------------------ what a fill must hold
;;
;; A slot may say what its fillers are (:slot/makes) and which of their fields name
;; pages the world must have read (:slot/reads). The harness checks a fill against
;; them before it records it, and answers a fill that fails with what is wrong, so the
;; world reads what it lacks and fills again ([[facts#fda09020]], [[facts#6499c0bf]]):
;;
;;   reads  every page a named field names has been read with read_page in this world
;;          (a built-in validator)
;;   makes  each item is what its proposal prototype says a proposal of that kind holds
;;          (frame:proposal-page, -edit, -graph, -review: their validators, inherited
;;          by the slot through the frame rules, item-validator; ticket:58bf9027) —
;;          a page: a "ref" no page has, a slug, its whole "markdown" with a Sources
;;          section; an edit: "old" once in the page of wiki/ "ref" names, "new"
;;          differs; a judgment: only the schema's LLM attributes and values; a
;;          review item: a question, a kind the queue knows
;;
;; A list slot may be filled an item at a time (fill_slot's "more"), each item checked
;; as it comes, so a world reads before each page it writes and no one request has to
;; hold them all.

(def max-items "Items a list slot may be filled with, an item at a time." 60)

(def ^{:arglists '([ref])} page-file
  "The file a page reference names (wiki.frame-proposals/page-file)."
  proposals/page-file)

(def ^{:arglists '([file])} wiki-page?
  "Is `file` a page of wiki/ (wiki.frame-proposals/wiki-page?)?"
  proposals/wiki-page?)

(defn- as-items [v] (cond (sequential? v) (vec v) (nil? v) [] :else [v]))

(defn- refs-in [v] (filter #(and (string? %) (not (str/blank? %))) (if (sequential? v) v [v])))

(defn- reads-problems
  "What is wrong with one filler of `slot` by its :slot/reads, for a world that has read
  the files `read` (canonical paths)."
  [slot read item]
  (let [m (when (map? item) item)]
    (for [field (get slot "reads")
          ref   (refs-in (get m field))
          :let  [f (page-file ref)]
          :when (and f (not (contains? read f)))]
      (str "read " ref " with read_page before naming it in " field))))

(defn- fill-items
  "A fill's value as the items it is checked as."
  [slot value]
  (if (or (get slot "makes") (sequential? value)) (as-items value) [value]))

(defn- numbered
  "`problems` (item -> [text]) of each item, numbered when there are several."
  [items problems]
  (vec (for [[i item] (map-indexed vector items)
             p (problems item)]
         (if (> (count items) 1) (str "item " (inc i) ": " p) p))))

(defn- read-files
  "The files a world has read with read_page, from its record's reads."
  [reads]
  (set (keep #(when (= "read_page" (get % "tool")) (page-file (get-in % ["arguments" "ref"]))) reads)))

;; ------------------------------------------------------------------ validators
;;
;; Wherever the harness validates, a validator may be of three kinds ([[facts#d7502551]]):
;; prose, applied by a model's judgment; a Datalog query over the graph, the kind
;; preferred; or a script or a Clojure function, where Datalog cannot say it. A
;; validator is an entity (`<slot or frame ref>!<name>`, :validator/of what it checks),
;; graded trivial, serious or fatal, inherited through the frame rules by name.
;;
;;   datalog  its query's rows are the violations; none, it holds. It is given what its
;;            :in names: $ the reading, % the frame rules, ?w the world's frame, ?slot
;;            the world's slot it checks. One :validator/over judged reads the
;;            reading with the world's judgments laid over too (`judged`): what the
;;            graph would hold once the world is applied (ticket:f80162ff).
;;   script   a script (wiki.plugin/script!) with :violations, run on each item of the
;;            fill, given the item's fields by its arguments' names.
;;   fn       a function (wiki.plugin/validator!), given the reading, the world, the
;;            slot, its fill and what the world read.
;;   prose    shown to the world in its slot's text; never run by the harness.
;;
;; A slot's :slot/reads is a validator too, built in (kind fn, fatal: "reads"). What
;; a slot makes (:slot/makes) is checked by its proposal prototype's validators, run
;; on each item (a datalog one whose query takes ?item, a fn one registered :item?, a
;; script): those and "reads" are run on each part of a fill as it comes, a fatal one
;; refusing it, and again with the others when the fill is whole. The others are run
;; when the fill is whole, over the reading with the fill laid over: a fatal violation
;; refuses it; a serious or trivial one is recorded and told to the world. Each result
;; is recorded on what it checked (:validation/*, `<slot ref>!<name>`), staged with the
;; world's frame. `check-world` runs them again over any world's frame, in a reading given
;; it (wiki.frame-upgrade/check-in-time judges each as of its time; `frame upgrade` the new
;; version's over a frame rebased onto it).

(def ^:private builtin-messages
  {"reads" "every page named in the fields the slot reads has been read with read_page"
   "independent" "a promotion rests on independent worlds: at least two, of different tasks, neither shown a page the other proposed, not the proposing world"
   "given" "every world a promotion cites is among its task's data: the worlds the proposing world was given to read"
   "pinned-before" "a promotion's worlds were pinned to its stereotype's commit or an earlier one"
   "revises" "a promotion that revises another names one among its task's data: a promotion of the same stereotype, sent back with the operator's critique"})

(defn builtin-validators
  "The validators a slot has built in, by what it says of its fillers: \"reads\" (its
  :slot/reads), kind fn, fatal; and of a slot that makes promotion, \"independent\"
  (kind datalog, `independence-query`) and \"pinned-before\" (kind fn), fatal, the
  evidence rule (EVD-1; ticket:dc107616), and \"given\" (kind datalog, `given-query`),
  fatal: the worlds cited are the task's data (ticket:f15982e3). What each item a slot
  makes must hold is its proposal prototype's validators, among the slot's own
  (`frame-map`; ticket:58bf9027)."
  [slot]
  (vec (concat
        (when (seq (get slot "reads"))
          [{"name" "reads" "kind" "fn" "script" "reads" "grade" "fatal" "builtin" true
            "message" (builtin-messages "reads")}])
        (when (= "promotion" (get slot "makes"))
          [{"name" "independent" "kind" "datalog" "query" independence-query "grade" "fatal" "builtin" true
            "message" (builtin-messages "independent")}
           {"name" "given" "kind" "datalog" "query" given-query "grade" "fatal" "builtin" true
            "message" (builtin-messages "given")}
           {"name" "pinned-before" "kind" "fn" "script" "pinned-before" "grade" "fatal" "builtin" true
            "message" (builtin-messages "pinned-before")}
           {"name" "revises" "kind" "fn" "script" "revises" "grade" "fatal" "builtin" true
            "message" (builtin-messages "revises")}]))))

(plugin/validator! "reads"
  {:doc "Of a slot with :slot/reads: every page a named field of an item names has been read with read_page."
   :run (fn [{:keys [slot value read]}]
          (if (nil? read)
            {"outcome" "n/a" "why" "what the world read is not known here (its log is not filed here)"}
            (numbered (fill-items slot value) #(reads-problems slot read %))))})

(plugin/validator! "promotion-shape"
  {:doc "Of a proposed promotion: its shape, and that its tx-data changes only the stereotype it names, in the llm layer's attributes (`promotion-problems`)."
   :item? true
   :run (fn [{:keys [item]}] (promotion-problems item))})

(defn- row-of
  "A violation as JSON: a text, or a Datalog row with its values as JSON values."
  [r]
  (if (sequential? r)
    (mapv #(if (or (string? %) (number? %) (boolean? %) (nil? %)) % (str %)) r)
    r))

(defn- violations [rows]
  (let [rows (vec (sort-by canonical (map row-of rows)))]
    (if (seq rows) {"outcome" "violated" "rows" rows} {"outcome" "holds"})))

(defn ancestor?
  "Is commit `a` the commit `b` or one before it, in this repository's history? nil
  where git cannot say (a commit it does not have)."
  [a b]
  (or (= a b)
      (try (let [{:keys [exit]} (sh/sh "git" "--no-optional-locks" "merge-base" "--is-ancestor" a b :dir (str nss/*root*))]
             (case exit 0 true 1 false nil))
           (catch Exception _ nil))))

(plugin/validator! "pinned-before"
  {:doc "Of a slot that makes promotion: every world a promotion rests on was pinned to the commit of the stereotype the promotion was composed against, or an earlier one (EVD-1). A world or a basis with no commit is not judged."
   :run (fn [{:keys [db slot-entity]}]
          (if-not (and db slot-entity)
            {"outcome" "n/a" "why" "the world's fill is not in the graph here"}
            (violations
             (for [[ir basis w wr] (d/q '[:find ?ir ?b ?a ?ar :in $ ?slot
                                          :where [?i :item/of ?slot] [?i :node/ref ?ir] [?i :item/basis-commit ?b]
                                          [?i :item/evidence ?a] [?a :node/ref ?ar]]
                                        db slot-entity)
                   :let [pin (:frame/pinned-to (d/entity db w))]
                   :when (and pin (false? (ancestor? pin basis)))]
               [ir (str "pinned to " (short-commit pin) ", after the basis " (short-commit basis)) wr ""]))))})

(defn sent-back
  "The promotion sent back that the review item `ref` holds, as its file has it (the
  queue's own record, which `frame promote` writes before the graph is built again), else
  as `db` has it -> {:kind :stereotype :critique (a fact ref)}, or nil where there is no
  such item."
  [db ref]
  (let [f  (try (review/read-item ref) (catch clojure.lang.ExceptionInfo _ nil))
        e  (when-not f (d/entity db [:node/ref ref]))
        it (cond f {:kind (get f ":review/kind") :promotion (get f ":review/promotion")
                    :critique (second (get f ":review/critique"))}
                 (:review/kind e) {:kind (:review/kind e) :promotion (:review/promotion e)
                                   :critique (:node/ref (:review/critique e))})]
    (when it
      (assoc (dissoc it :promotion)
             :stereotype (some-> (:promotion it) (#(try (json/read-str %) (catch Exception _ nil))) (get "stereotype"))))))

(plugin/validator! "revises"
  {:doc "Of a slot that makes promotion: a promotion that revises another (its \"revises\", :item/revises) names a review item among its task's data, of kind promotion, of the same stereotype, sent back with the operator's critique (:review/critique; ticket:a189d573)."
   :run (fn [{:keys [db world slot-entity]}]
          (if-not (and db slot-entity)
            {"outcome" "n/a" "why" "the world's fill is not in the graph here"}
            (violations
             (for [[ir r names] (d/q '[:find ?ir ?rr ?nr :in $ ?slot
                                       :where [?i :item/of ?slot] [?i :node/ref ?ir] [?i :item/revises ?r]
                                       [?r :node/ref ?rr] [?i :item/names ?n] [?n :node/ref ?nr]]
                                     db slot-entity)
                   :let [given (when world (set (keep :node/ref (some-> (d/entity db world) :frame/task :task/data))))
                         {:keys [kind stereotype critique]} (sent-back db r)
                         why (cond (and world (not (contains? given r))) "not among the task's data: the world could not read it"
                                   (nil? kind) "no such review item"
                                   (not= "promotion" kind) (str "not a promotion (its kind is " kind ")")
                                   (nil? critique) "not sent back with a critique"
                                   (not= names stereotype) (str "a promotion of " stereotype ", not of " names))]
                   :when why]
               [ir why r ""]))))})

(defn- row-text [r] (if (sequential? r) (str/join " " (map str r)) (str r)))

(defn per-item?
  "Is `v` run on each item of a fill, not on the fill as a whole: a datalog validator
  whose query takes ?item, a fn one registered :item? (wiki.plugin/validator!). A
  script is always given an item at a time (and numbers its own)."
  [v]
  (case (get v "kind")
    "datalog" (boolean (some #{'?item} (try (query-in (edn/read-string (str (get v "query")))) (catch Exception _ nil))))
    "fn"      (boolean (:item? (get (plugin/validators) (get v "script"))))
    false))

(defn- on-items
  "Run `one` — (fn [item item-entity ctx] -> rows, or a result map where it cannot be
  run) — on each item of the fill (`ctx`'s :only, from 1: that one alone) -> a result:
  violated, its rows texts in the items' order, numbered where there are several;
  else n/a or error where an item could not be checked; else holds."
  [{:keys [db slot-entity slot value only] :as ctx} one]
  (let [items    (fill-items slot value)
        sref     (when (and db slot-entity) (:node/ref (d/entity db slot-entity)))
        idx      (if only (filter #(< % (count items)) [(dec only)]) (range (count items)))
        several? (and (nil? only) (> (count items) 1))
        outs     (vec (for [i idx :let [it (nth items i)]]
                        [i (one it (when sref (d/entid db [:node/ref (str sref "#" (inc i))]))
                                (assoc ctx :item it :n (inc i)))]))
        rows     (vec (for [[i r] outs :when (not (map? r)) row r]
                        (let [t (row-text row)] (if several? (str "item " (inc i) ": " t) t))))]
    (cond
      (seq rows) {"outcome" "violated" "rows" rows}
      :else (or (some (fn [[_ r]] (when (and (map? r) (not= "holds" (get r "outcome"))) r)) outs)
                {"outcome" "holds"}))))

(defn judgments
  "The judgments world `w` (an entity) proposes in `db`: every item of its slots that
  make graph, as `frame write` would stage each (wiki.frame-proposals/graph-item, by the
  schema the graph holds) — what the schema does not take of one left out (the slot's
  proposal prototype refuses that) — as tx-data."
  [db w]
  (let [schema (proposals/graph-schema db)]
    (vec (for [[_ _ v] (sort-by (juxt second last) (d/q '[:find ?i ?o ?v :in $ % ?w
                                    :where [?s :slot/of ?w] [?s :slot/name ?n]
                                    (slot-attr ?w ?n :slot/makes ?mk ?from) [(= ?mk "graph")]
                                    [?i :item/of ?s] [?i :item/order ?o] [?i :item/value ?v]]
                                  db (rules) w))
               :let [it (try (json/read-str v) (catch Exception _ nil))
                     m  (when (map? it) (:item (proposals/graph-item schema it)))]
               :when m]
           m))))

(defn judged
  "`db` with world `w`'s judgments laid over (`judgments`): the graph as it would be
  once the world is applied, for a datalog validator :validator/over judged
  (ticket:f80162ff). `db` itself where the world proposes none."
  [db w]
  (let [tx (judgments db w)]
    (if (seq tx) (:db (laid-over db tx)) db)))

(defn- typed-value
  "A fill of `slot` as its type reads it: a list's value given as one item is that item."
  [slot value]
  (if (and (:list? (vt/expression (get slot "type"))) (some? value) (not (sequential? value))) [value] value))

(plugin/validator! "of-type"
  {:doc "Of a slot that says its type (:slot/type): the fill is of it — its fields, its choices, what each holds (co.fwoar.moldable.value-types/problems)."
   :run (fn [{:keys [db slot value types]}]
          (let [types (or types (when db (value-types db)))]
            (cond
              (nil? types) {"outcome" "n/a" "why" "the types are not at hand here"}
              (not (vt/declared? types (get slot "type"))) {"outcome" "n/a" "why" (str "the graph it is judged over does not say what a " (get slot "type") " holds")}
              :else
              (let [ps (vt/problems types (get slot "type") (typed-value slot value))]
                (if (seq ps)
                  {"outcome" "violated" "rows" (vec (for [{:keys [path says]} ps] (str/trim (str path " " says))))}
                  {"outcome" "holds"})))))})

(defn there-or-planned?
  "Is `ref` a page there is in `db`, or one the world `w` plans or writes?"
  [db w ref]
  (boolean
   (or (d/q '[:find ?p . :in $ ?r :where [?p :node/ref ?r] [?p :node/exists true]] db ref)
       ;; (a part of a frame may link to what the frame it is part of plans)
       (some
        (fn [w]
         (d/q '[:find ?p . :in $ % ?w ?r
                :where [?p :node/ref ?r] [?i :item/names ?p] [?i :item/of ?s] [?s :slot/of ?w]
                (or-join [?w ?s ?i] [?i :item/role ?role]
                         (and [?s :slot/name ?n] (slot-attr ?w ?n :slot/makes ?mk ?from) [(= ?mk "page")]))]
              db (rules) w ref))
        (when w (parts/within db w))))))

(plugin/validator! "links-there"
  {:doc "Of a page's Markdown (the type page-markdown): every wiki page it links to is there, or is one the same frame plans or writes (facts#32d0d086). A link into another namespace, and one to a special page, is the link check's."
   :run (fn [{:keys [db world value]}]
          (vec (for [l (:links (pipeline/page-refs value "a page"))
                     :let [r (first (str/split (str l) #"#"))]
                     :when (not (or (str/blank? r) (str/includes? r ":") (#{"index" "log" "facts"} r) (there-or-planned? db world r)))]
                 (str "links to " r ", which is no page and is not planned"))))})

(declare run-validator)

(defn- run-on-type
  "Run `v`, a validator of the type its \"of_type\" names, on every value of that type (or
  under it) the fill holds: a datalog one is given ?value, a fn one :value. Its
  violations are texts, each with where in the fill the value is."
  [v {:keys [db world slot value] :as ctx}]
  (if-not (and db world)
    {"outcome" "n/a" "why" "the graph is not at hand here"}
    (let [types (or (:types ctx) (value-types db))
          found (filter #(vt/under? types (:type %) (get v "of_type")) (vt/parts types (get slot "type") (typed-value slot value)))
          bare  (fn [p] (if (vt/under? types (:type p) "reference") (proposals/strip-ref (:value p)) (:value p)))
          run   (if (= "datalog" (get v "kind"))
                  (let [qd (edn/read-string (str (get v "query"))) in (query-in qd)]
                    (when-let [odd (seq (remove '#{$ % ?w ?slot ?value} in))]
                      (fail "its query takes " (str/join " " odd) "; a type's validator is given $, %, ?w, ?slot and ?value"))
                    (fn [x] (apply d/q qd (map {'$ db '% (rules) '?w world '?slot (:slot-entity ctx) '?value x} in))))
                  (let [{:keys [run]} (get (plugin/validators) (get v "script"))]
                    (when-not run (fail "no validator function " (get v "script")))
                    (fn [x] (run (assoc ctx :value x)))))
          rows  (vec (for [p found
                           row (sort-by canonical (map #(if (sequential? %) (vec %) %) (run (bare p))))]
                       (str/trim (str (:path p) " " (if (sequential? row) (str/join " " (map str row)) row)))))]
      (cond (seq rows)     {"outcome" "violated" "rows" rows}
            (empty? found) {"outcome" "n/a" "why" (str "it holds no " (get v "of_type"))}
            :else          {"outcome" "holds"}))))

(defn run-validator
  "Run one deterministic validator `v` (a map, as `frame-map` reads it) over a fill.
  `ctx`: {:db the reading :world the world's frame (an entity) :slot-entity the world's
  slot :slot the slot's map :value the fill :read the files the world read (nil: not
  known) :only an item's place (from 1), to check that item alone :types the types of
  values, where they are not to be `db`'s own; and what a fn
  validator is given besides (:text-of)}. A validator run on each item (`per-item?`) is
  given ?item, the item's entity (`<slot ref>#<n>`; a fn one, :item and :n), its
  violations texts numbered by item where there are several. A datalog validator
  :validator/over judged reads `db` with the world's judgments laid over (`judged`).
  -> {\"outcome\"
  holds|violated|n/a|error \"rows\" \"why\"}."
  [v {:keys [db world slot-entity slot value] :as ctx}]
  (try
    (if (off? v)
      {"outcome" "off" "why" (str "switched off by " (or (get v "from") "its frame"))}
    (if (get v "of_type")
      (run-on-type v ctx)
    (if-let [lacks (when (and db world)
                     (seq (remove #(d/q '[:find ?s . :in $ ?w ?n :where [?s :slot/of ?w] [?s :slot/name ?n]] db world %)
                                  (get v "needs"))))]
      {"outcome" "n/a" "why" (str "the world's frame has no fill of " (str/join ", " lacks))}
    (case (get v "kind")
      "datalog"
      (let [qd   (edn/read-string (str (get v "query")))
            in   (query-in qd)
            db   (if (and db world (= "judged" (get v "over"))) (judged db world) db)
            bind {'$ db '% (rules) '?w world '?slot slot-entity}
            item? (some #{'?item} in)]
        (cond
          (seq (remove '#{$ % ?w ?slot ?item} in))
          {"outcome" "error" "why" (str "its query takes " (str/join " " (remove '#{$ % ?w ?slot ?item} in)) "; a validator is given $, %, ?w, ?slot and ?item")}
          (some #(nil? (bind %)) (remove #{'?item} in))
          {"outcome" "n/a" "why" "what its query is given is not in the frame"}
          item?
          (on-items ctx (fn [_ e _]
                          (if (nil? e)
                            {"outcome" "n/a" "why" "the item is not in the graph"}
                            (sort-by canonical (map row-of (apply d/q qd (map (assoc bind '?item e) in)))))))
          :else (violations (apply d/q qd (map bind in)))))

      "script"
      (let [{:keys [args] check :violations} (get (plugin/scripts) (get v "script"))]
        (if-not check
          {"outcome" "error" "why" (str "no script " (get v "script") " that gives violations")}
          (let [items   (fill-items slot value)
                needed  (map :name (remove #(false? (:required? %)) args))
                checked (atom 0)
                rows    (vec (for [[i it] (map-indexed vector items)
                                   :when (or (nil? (:only ctx)) (= (inc i) (:only ctx)))
                                   :when (map? it)
                                   :let  [given (into {} (for [{n :name} args :when (some? (get it n))] [n (str (get it n))]))]
                                   :when (every? #(contains? given %) needed)
                                   :let  [_ (swap! checked inc)]
                                   p     (check given)]
                               (if (and (nil? (:only ctx)) (> (count items) 1)) (str "item " (inc i) ": " p) p)))]
            (if (zero? @checked)
              {"outcome" "n/a" "why" (str "no item gives " (str/join ", " needed))}
              (violations rows)))))

      "fn"
      (let [{:keys [run item?]} (get (plugin/validators) (get v "script"))]
        (cond
          (not run) {"outcome" "error" "why" (str "no validator function " (get v "script"))}
          item? (on-items ctx (fn [_ _ c] (let [r (run c)] (if (map? r) r (vec r)))))
          :else (let [r (run ctx)] (if (map? r) r (violations r)))))

      {"outcome" "unjudged" "why" "a prose validator: a model's to judge"}))))
    (catch Exception e {"outcome" "error" "why" (or (ex-message e) (str e))})))

(defn- result [v r]
  (merge (select-keys v ["name" "kind" "grade" "message" "ref" "builtin"]) r))

(defn- runs-at? [v at]
  (and (not (off? v)) (deterministic-kinds (get v "kind")) (= at (or (get v "when") "fill"))))

(defn violation-text
  "A violated result, as the world is told of it."
  [{:strs [message name rows]}]
  (str message " (" name "): "
       (str/join ", " (map #(if (sequential? %) (str/join " " (map str %)) (str %)) rows))))

(defn- trial
  "The reading with tx-data laid over it, in a connection of its own: what a fill would
  make of the graph, before it is recorded."
  [{:keys [conn] :as rd} tx]
  (let [c (overlay/laid @conn)]
    (transact! (assoc rd :conn c) tx)
    @c))

(defn slot-checks
  "Run the validators of `slot` (its own, from the frame; not the built-in ones) that are
  run at fill time over `db`, the reading with the world's fill of it laid over."
  [db instance slot value]
  (let [w (d/entid db [:node/ref instance])
        s (d/entid db [:node/ref (str instance "/" (get slot "name"))])]
    (vec (for [v (get slot "validators") :when (runs-at? v "fill")]
           (result v (run-validator v {:db db :world w :slot-entity s :slot slot :value value}))))))

(defn frame-checks
  "Run a frame's own validators (`st`'s, of the frame as a whole) over the world's
  frame `instance` in `db`."
  [db instance st]
  (let [w (d/entid db [:node/ref instance])]
    (vec (for [v (get st "validators") :when (runs-at? v "fill")]
           (result v (run-validator v {:db db :world w}))))))

(defn validation-tx
  "Results as tx-data, on what they checked (`of`, a world's slot or frame): one
  :validation/* entity each, `<of>!<name>`. Only a validator that is an entity (not a
  built-in one) has its results recorded."
  [of results]
  (vec (for [{:strs [ref name outcome rows why]} results
             :when (and ref (#{"holds" "violated" "n/a" "error"} outcome))]
         (ordered-map
          (remove (comp nil? second))
          [[":node/ref" (str of "!" name)] [":validation/validator" (lookup ref)] [":validation/of" (lookup of)]
           [":validation/outcome" outcome] [":validation/rows" (when (seq rows) (canonical rows))]
           [":validation/why" why]]))))

(defn- fatal? [r] (and (= "violated" (get r "outcome")) (= "fatal" (get r "grade"))))

(defn- item-context
  "What the validators run on each item of `value`, a fill of the world's slot `slot`,
  are given: the reading `rd` with the fill laid over (its items entities, `items-tx`),
  the world, its slot, the fill. Without a reading: the slot and the fill alone (a
  datalog validator is then not applicable)."
  [rd instance slot value]
  (let [sn (get slot "name")
        db (when rd (trial rd (fill-tx rd instance {"slot" sn "status" "inferred" "value" value} slot)))]
    (cond-> {:slot slot :value value}
      db (assoc :db db :world (d/entid db [:node/ref instance])
                :slot-entity (d/entid db [:node/ref (str instance "/" sn)])))))

(defn- by-type?
  "Is `v` one a slot has by its type (`type-validators`)?"
  [v]
  (or (get v "of_type") (= "of-type" (get v "script"))))

(defn- item-validators
  "The validators of `slot` run on each part of a fill as it comes: its proposal
  prototype's (and any of its own run on each item) and its type's, so that a part that
  could never be part of a right fill is refused as it is given."
  [slot]
  (filterv #(and (or (per-item? %) (by-type? %)) (runs-at? % "fill")) (get slot "validators")))

(defn- part-problems
  "What one part of a fill is refused for, item by item: the built-in validators'
  violations, and the fatal ones of the validators run on each item (`item-validators`:
  its proposal prototype's), over the reading with the part laid over."
  [{:keys [reading instance record]} slot read value]
  (let [vs   (item-validators slot)
        ;; :viewed, the pages view_page showed it (a transcription's are checked against them)
        ctx  (cond-> (assoc (item-context (when (seq vs) reading) instance slot value) :read read)
               record (assoc :viewed (transcribe/viewed-pages (get @record "reads"))))
        ;; the built-in ones as they were run on a part: given no reading (the promotion's
        ;; evidence rule is judged on the whole fill's record, by check and by frame write)
        rows (concat (for [v (builtin-validators slot) row (get (run-validator v {:slot slot :value value :read read}) "rows")] row)
                     (for [v vs :let [r (result v (run-validator v ctx))] :when (fatal? r) row (get r "rows")] row))
        item (fn [t] (or (some-> (re-find #"^item (\d+): " t) second parse-long) 0))]
    (vec (sort-by item rows))))

(defn item-checker
  "What `frame write` asks of each item it would write, as of now: the validators of the
  world's slot `slot` (as `frame-map` reads it now) run on each item, over `db` with the
  world's fill `value` laid over — the validators the world's fill was checked by, one
  implementation. -> (fn [n extra] -> [result]) for item n (from 1), `extra` given to a
  fn validator (:text-of)."
  [db instance slot value]
  (let [vs  (item-validators slot)
        ctx (item-context (when (seq vs) (reading db)) instance slot value)]
    (fn [n extra]
      (vec (for [v vs] (result v (run-validator v (merge ctx extra {:only n}))))))))

(defn- logged-reads
  "A world's reads, from its log, where it is filed here."
  [instance]
  (when-let [[_ id stem] (re-matches #"frame:task-([^/]+)/(.+)" (str instance))]
    (let [f (io/file (scratch) "tasks" id (str stem ".json"))]
      (when (.isFile f)
        (try (vec (get (json/read-str (slurp f)) "reads")) (catch Exception _ nil))))))


(defn text-at
  "A file's text as the commit `commit` has it, or nil where it has none: what a check
  judging as of that commit reads for a page (the built-in `makes`)."
  [commit]
  (let [root (str (.getCanonicalPath (io/file nss/*root*)) "/")]
    (fn [f]
      (let [path (.getCanonicalPath (io/file f))]
        (when (str/starts-with? path root)
          (let [{:keys [exit out]} (sh/sh "git" "--no-optional-locks" "show" (str commit ":" (subs path (count root)))
                                          :dir (str nss/*root*))]
            (when (zero? exit) out)))))))

(defn with-made
  "The stereotype `st` with its templates' slots as the world's frame `fr` (`frame-map`) has
  them: for each template the slots it made, less those retired, each with the item it was
  made for (\"item\") as the list it came from holds it now. A template that made none stays."
  [st fr]
  (let [by (into {} (map (juxt #(get % "name") identity)) (get fr "slots"))
        item (fn [s]
               (when-let [[_ source n] (re-matches #"(?s).*/([^/#]+)#(\d+)" (str (get s "for")))]
                 {"source" [source (parse-long n)]
                  "item" (nth (parts/items (parse-value (get-in by [source "value"]))) (dec (parse-long n)) nil)}))]
    (update st "slots"
            (fn [slots]
              (vec (mapcat (fn [slot]
                             (or (when (parts/template? slot)
                                   (seq (for [s (get fr "slots") :when (and (= (get slot "name") (get s "made_from")) (not (get s "retired")))]
                                          (merge (dissoc slot "each" "depth" "only") (item s) {"name" (get s "name") "made_from" (get slot "name")}))))
                                 [slot]))
                           slots))))))

(defn check-world
  "Run a stereotype's deterministic validators over a world's frame in the reading `db`
  (the graph as a command has it, now, or another reading made for the purpose): the
  world's own stereotype as `db` has it (not as pinned) unless `stereotype` names
  another, or `st` gives one's map as read elsewhere — what an upgrade of a stereotype
  is evaluated by, over earlier worlds. `when` is fill (the default) or applied. `at`, a
  commit `db` is the graph as of: a page the built-in `makes` reads is read as that
  commit has it, not the working tree. `types`, the types of values a slot's type is
  read by where `db` is the graph of a time before they were declared (they are the
  stereotype's, and go with it). A validator of a slot the world's frame has no
  fill of (an old world, a slot added since) is not applicable, never holds; a prose one
  is unjudged; one run at another time is skipped. -> [result with \"slot\" (nil for the
  frame's own)]."
  ([db world] (check-world db world {}))
  ([db world {st-id :stereotype st-map :st at :when commit :at types :types :or {at "fill"}}]
   (let [fr (frame-map db world)
         _  (when-not (and fr (= "instance" (get fr "kind")))
              (fail "no world's frame '" world "' in the graph (a frame: ref, as orchestrate prints it)"))
         st (or st-map
                (stereotype db (or st-id (get fr "prototype")
                                   (fail "the frame " world " names no stereotype"))))
         st (with-made st fr)
         w  (d/entid db [:node/ref world])
         logged (logged-reads world)
         read (some-> logged read-files)
         viewed (some-> logged transcribe/viewed-pages)
         text-of (when commit (text-at commit))
         ;; a violation the world excused stays excused while it is the same violation
         ;; (its rows those the excuse was given for)
         excused (fn [slot v r]
                   (let [e (some->> (d/entid db [:node/ref (str world (when slot (str "/" (get slot "name"))) "!" (get v "name"))])
                                    (d/entity db))]
                     (if (and (= "violated" (get r "outcome")) e (= "excused" (:validation/outcome e))
                              (or (nil? (:validation/rows e)) (= (:validation/rows e) (canonical (get r "rows")))))
                       (cond-> (assoc r "outcome" "excused" "excuse" (:validation/why e))
                         (:validation/excuse e) (assoc "excuse_kind" (:validation/excuse e)))
                       r)))
         one (fn [v slot ctx]
               (assoc (excused slot v (result v (cond
                                  (off? v) (run-validator v nil)
                                  (not (deterministic-kinds (get v "kind"))) {"outcome" "unjudged" "why" "a prose validator: a model's to judge"}
                                  (not (runs-at? v at)) {"outcome" "skipped" "why" (str "run when " (or (get v "when") "fill") ", not " at)}
                                  (nil? ctx) {"outcome" "n/a" "why" (str "the world's frame has no fill of " (get slot "name"))}
                                  :else (run-validator v ctx))))
                      "slot" (get slot "name")))]
     (vec (concat
           (for [slot (get st "slots")
                 :let [s   (d/q '[:find ?s . :in $ ?w ?n :where [?s :slot/of ?w] [?s :slot/name ?n]] db w (get slot "name"))
                       ctx (when s (cond-> {:db db :world w :slot-entity s :slot slot :read read
                                                :value (parse-value (:slot/value (d/entity db s)))}
                                         viewed (assoc :viewed viewed)
                                         text-of (assoc :text-of text-of)
                                         types (assoc :types types)))]
                 v (concat (builtin-validators slot) (get slot "validators"))]
             (one v slot ctx))
           (for [v (get st "validators")]
             (one v nil {:db db :world w})))))))

;; Post-apply validators (:validator/when "applied", ticket:f7830d62): whether what a
;; world planned happened. A stereotype says what its success is; once the session has
;; applied the world (`frame write --apply`) they are run over the knowledge base as it
;; then is — the pages written folded into the reading, the stage laid over — and again
;; in cleanup, once the index is rebuilt (`frame check WORLD --when applied --record`).
;; Their results are recorded on the world, staged, as the fill-time ones are.

(defn applied-checks
  "Run the world's stereotype's validators that are run once it is applied over `db`, the
  knowledge base as applied (`check-world` with :when \"applied\": only those, not the
  fill-time ones or the built-in ones). -> [result with \"slot\"]."
  ([db world] (applied-checks db world {}))
  ([db world opts]
   (filterv #(and (not (get % "builtin")) (not (#{"skipped" "unjudged" "off"} (get % "outcome"))))
            (check-world db world (assoc opts :when "applied")))))

(defn checks-tx
  "`check-world`'s results as tx-data on what they checked: a slot's on the world's slot
  (`<world>/<slot>`), the frame's on the world. A result of a slot the world's frame has
  no fill of is not recorded: there is nothing to record it on, and it is n/a."
  [db world results]
  (vec (mapcat (fn [[slot rs]]
                 (let [of (if slot (str world "/" slot) world)]
                   (when (d/entid db [:node/ref of]) (validation-tx of rs))))
               (sort-by (comp str key) (group-by #(get % "slot") results)))))

(defn render-checks
  "Results as `frame check` prints them."
  [results]
  (apply str
         (for [{:strs [outcome grade slot name kind message rows why excuse]} results]
           (str (format "%-9s %-8s " outcome grade) (or slot "(frame)") " " name " (" (or kind "-") "): " (or message "")
                (when why (str " — " why)) (when excuse (str " — the world's excuse: " excuse)) "\n"
                (apply str (for [r rows] (str "    - " (if (sequential? r) (str/join " " (map str r)) r) "\n")))))))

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

(defn fetched-tx
  "What a world's script made or found (`outs`, refs: the outputs its invocation's
  record names), on its frame: :frame/fetched — part of the task's data for the checks
  that ask what a page cites (ticket:2b5eab95). A ref the reading does not know yet
  (a source fetched just now) is minted, as an item's citations are."
  [instance outs]
  (when (and instance (seq outs))
    [(array-map ":node/ref" instance ":frame/fetched" (mapv lookup (distinct outs)))]))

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
;; the world's reading. A world `w` is a map: its stereotype :st (the one it was opened
;; in), :proto (an atom of the stereotype its frame delegates to now: a switch re-points
;; it, `switch-world!`; read it with `world-st`), its frame :instance, its :reading
;; (whose :authority is what its token may read), the task's :task-text and :images, and
;; its :record, an atom of the record its log keeps.

(defn world-st
  "The stereotype world `w`'s frame delegates to now (its prototype): the one a switch
  re-pointed it to (`switch-world!`), else the one it was opened in; its templates replaced
  by the slots they make of what the world has filled (wiki.frame-parts/layout)."
  [w]
  (let [st (if-let [p (:proto w)] @p (:st w))]
    (if-let [rec (:record w)] (parts/layout st @rec) st)))

(defn laid-out
  "The stereotype `st` with its templates replaced by the slots they make by a world's
  record `rec` (wiki.frame-parts/layout): how a world's log is read against it."
  [st rec]
  (parts/layout st rec))

(defn settled-slots
  "The slots a world's record has done with: filled, or given up (its \"open\")."
  [rec]
  (into (set (map #(get % "slot") (get rec "fills"))) (map #(get % "slot") (get rec "open"))))

(defn next-slot
  "The slot a world is asked now: the first of the agenda of `st` (the stereotype its
  frame delegates to now, `world-st`) it has not done with -> [i slot] (`i` its place in
  the agenda), or nil once it has done with them all. After a switch the agenda is the
  target's: its slots the world has filled are done with, the rest are asked."
  [st rec]
  (let [done (settled-slots rec)]
    (first (keep-indexed (fn [i s] (when-not (or (done (get s "name")) (get s "waits")) [i s]))
                         (agenda (parts/layout st rec))))))

(defn- asked-slot
  "The slot world `w` is asked now: the one it is given to answer (:asked: of several asked
  side by side), else its agenda's next -> [i slot] or nil."
  [w]
  (if-let [n (:asked w)]
    (first (keep-indexed (fn [i s] (when (= n (get s "name")) [i s])) (agenda (world-st w))))
    (next-slot (world-st w) @(:record w))))

(defn- pending-path
  "Where in a world's record the items kept for the slot asked now are: each slot asked
  side by side has its own."
  [w]
  (if-let [n (:asked w)] ["pendings" n] ["pending"]))

(defn- drop-pending [rec w]
  (if-let [n (:asked w)] (update rec "pendings" dissoc n) (dissoc rec "pending")))

(defn- tree-lock
  "What the frame of world `w` and its parts are changed under: they share one reading."
  [w]
  (or (:lock w) (:record w)))

(defn- holding [lock f] (locking lock (f)))

(defmacro ^:private in-tree
  "`body` with the frame of world `w` and its parts held (`tree-lock`)."
  [w & body]
  `(holding (tree-lock ~w) (fn [] ~@body)))

(defn- tool-prefix
  "What the typed fill tools of world `w` are named by: nothing, or its stereotype's id
  where it is a part of another frame."
  [w]
  (when (:parent w) (get (parts/base (world-st w)) "id")))

(defn synthesis-slot?
  "Is `slot` a main-tier (synthesis) slot? If the stereotype declares `:slot/tier`
  (\"main\" or \"draft\"), that decides; otherwise any slot with `:slot/makes` (page,
  edit, addition, promotion, source, etc.) is main-tier and all other slots are draft.
  No slot names are hard-coded here: a stereotype controls its own tiering via the
  graph schema."
  [slot]
  (case (get slot "tier")
    "main"  true
    "draft" false
    (boolean (seq (get slot "makes")))))

(defn slot-question
  "The question about `slot`, the `i`th the agenda asks, as the world is asked it."
  [w i slot]
  (if (parts/program-run? slot)
    (fill-in (get @spec "program_question") {:name (get slot "name")})
    (str (when-let [t (some-> (:record w) deref (get-in ["instructions" (get slot "name")]))]
           (str/replace (get @spec "instructions_note") "{text}" t))
         (slot-prompt (world-st w) slot i (:instance w) (tool-names w) (tool-prefix w))
         ;; (the item put in last, so that nothing in it is read as a placeholder)
         (when-let [t (get slot "made_from")]
           (let [[source n] (get slot "source")
                 item       (get slot "item")]
             (-> (fill-in (get @spec "made_note")
                          {:count (count (filter #(= t (get % "made_from")) (get (world-st w) "slots")))
                           :source source :n n :path (str "`" (subs (get slot "name") (inc (count t))) "`")})
                 (str/replace "{item}" (if (string? item) item (canonical item)))))))))

(defn- current-name [w] (some-> (asked-slot w) second (get "name")))

(def fill-statuses "The statuses a fill may have." #{"observed" "inferred" "default" "open"})

(defn- pending-fill
  "The fill of `slot` the world would record: its value, status and step, with the
  basis gathered for it."
  [{:keys [record] :as w} slot status value step]
  (cond-> {"slot" (get slot "name") "status" status
           "basis" (vec (distinct (get-in @record (conj (pending-path w) "basis") []))) "value" value}
    step (assoc "step" step)))

(defn- fill-checks
  "The slot's own validators run at fill time, over the reading with `fill` laid over
  (`slot-checks`), or [] where the slot has none."
  [{:keys [reading instance]} slot fill]
  (if (and reading (some #(runs-at? % "fill") (get slot "validators")))
    (slot-checks (trial reading (fill-tx reading instance fill slot)) instance slot (get fill "value"))
    []))

(defn- stored-tx
  "A fill's tx-data as it is stored: of a slot of a part that the program computed only that
  it was filled, for its value is its parent's slot's, and is made of the others."
  [w slot tx]
  (if (and (:parent w) (get slot "computed"))
    [(dissoc (first tx) ":slot/value" ":slot/basis")]
    tx))

(declare reconcile!)

(defn- record-fill!
  "Record `fill` of `slot` in the world (`pending-fill`'s): its fill-tx and the
  validators' `results` laid over the reading, the fill and the results in the record.
  A slot made for the items of this one follows it (`reconcile!`). -> the tx-data."
  [{:keys [reading instance record] :as w} slot fill results]
  (let [tx   (into (stored-tx w slot (fill-tx reading instance fill slot))
                   (validation-tx (str instance "/" (get slot "name")) results))
        warn (transact! reading tx)]
    (swap! record (fn [r] (cond-> (-> r
                                      (update "fills" conj (cond-> fill (seq warn) (assoc "warnings" warn)))
                                      (update "staged" into tx)
                                      (drop-pending w))
                            (get-in r ["instructions" (get slot "name")]) (update "instructions" dissoc (get slot "name"))
                            (seq results)
                            (update "validations" (fnil into []) (map #(assoc % "slot" (get slot "name")) results)))))
    (into tx (:tx (reconcile! w)))))

(declare links-note)

(declare fill-slot!*)

(defn fill-slot!
  "A fill of the slot the world is asked now (`args` as fill_slot takes them: slot,
  value, status, basis, more), checked as every fill is (`part-problems`: what a slot
  makes and must have read; a list's items at most `max-items`) -> {:result the answer's
  text, :filled? true and :tx its tx-data where it was recorded, :more? where an item
  was kept for a list still being filled}. A fill refused records nothing. A world run
  beside others that share what they are checked against (the parts of a work run side
  by side, wiki.frame-work) has an :around-fill — (fn [w args fill]) — which is given
  the fill to make as a function of no arguments: it brings the world's reading up to
  what the others have recorded before the fill is checked, and holds the others off
  while it is."
  [w args step]
  (in-tree w
    (if-let [around (:around-fill w)]
      (around w args #(fill-slot!* w args step))
      (fill-slot!* w args step))))

(defn- fill-slot!*
  [w args step]
  (let [{:keys [record]} w
        [_ slot]  (asked-slot w)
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
            pending  (get-in @record (pending-path w))
            items    (get pending "items" [])
            basis    (into (get pending "basis" []) (let [b (get args "basis")] (cond (sequential? b) b (nil? b) [] :else [b])))
            ;; the built-in validators (reads) and the item validators (its proposal prototype's), on each part as it comes
            problems (part-problems w slot (read-files (get @record "reads")) value)
            n        (+ (count items) (count (as-items value)))]
        (cond
          (seq problems)
          {:result (fill-in (get @spec "fill_refused") {:problems (str/join "; " problems)})}
          (and more? (> n max-items))
          {:result (fill-in (get @spec "items_exhausted") {:max max-items})}
          more?
          (do (swap! record assoc-in (pending-path w) {"items" (into items (as-items value)) "basis" basis})
              {:result (fill-in (get @spec "item_recorded") {:n n :name slot-name}) :more? true})
          :else
          (do (swap! record assoc-in (pending-path w) {"items" items "basis" basis})
              (let [fill    (pending-fill w slot (get args "status" "inferred")
                                          (if (seq items) (into items (as-items value)) value) step)
                    ;; the slot's own validators, over the reading with the fill laid over
                    results (fill-checks w slot fill)
                    fatal   (filter fatal? results)
                    noted   (filter #(= "violated" (get % "outcome")) results)]
                (if (seq fatal)
                  {:result (fill-in (get @spec "fill_refused") {:problems (str/join "; " (map violation-text fatal))})}
                  (let [tx (record-fill! w slot fill results)]
                    {:result (str (if (seq noted)
                                    (fill-in (get @spec "fill_noted") {:problems (str/join "; " (map violation-text noted))})
                                    "recorded")
                                  ;; a refinement its fills now propose, a pointer it could now follow
                                  (links-note w))
                     :filled? true
                     :tx tx})))))))))

(defn give-up-current!
  "The slot the world is asked now, given up, `why` (the reason its record keeps):
  the items it recorded first are filled (inferred), and the slot is open. -> the
  tx-data of that fill, or nil (nil too where no slot is asked)."
  [w why step]
  (let [{:keys [record]} w
        [_ slot] (asked-slot w)]
    (when slot
      (in-tree w
      (let [items (get-in @record (conj (pending-path w) "items"))
            tx    (when (seq items)
                    (let [fill (pending-fill w slot "inferred" items step)]
                      (record-fill! w slot fill (fill-checks w slot fill))))]
        (swap! record (fn [r] (-> r
                                  (drop-pending w)
                                  (update "open" conj
                                          {"slot" (get slot "name")
                                           "why" (str why (when (seq items) (str " (" (count items) " items recorded before)")))}))))
        ;; (a list given up makes no slots)
        (into (vec tx) (:tx (reconcile! w))))))))

(defn give-up-slot!
  "The slot the world is asked now, given up when it was not filled in `max-steps`
  (`give-up-current!`). -> the tx-data of the fill of its items, or nil."
  [w max-steps step]
  (give-up-current! w (str "not filled in " max-steps " steps") step))

;; ------------------------------------------------------- fills carried over
;;
;; A world begun after another world of the same task — of a refinement taken up
;; (`frame refine`, SEM-15) — begins with the other's fills (`carry-over!`). (A switch
;; no longer begins another world: the world re-points its own prototype and goes on,
;; its fills its own, `switch-world!`; ticket:5ab01786, [[facts#5c25a844]].)
;;
;;   which    a fill of a slot the new frame has by the same name. The name is the
;;            terminal ("a slot of a prototype and one of its instance with the same name
;;            are the same terminal"); whether its value fits the new slot is what the
;;            new frame's validators say, so no other test of shape is made
;;   checked  as a fill is, by the new frame: the built-in validators and its item
;;            validators (`part-problems`, against what the old world read), then the
;;            slot's own over the reading with the fill laid over (`fill-checks`). A
;;            fatal violation keeps it from being carried: the slot stays open and is
;;            asked, and the world is told why. A serious or trivial one is recorded,
;;            as on any fill
;;   marked   its status stays the old fill's (how the filler was got: observed,
;;            inferred ...); where it was got is :slot/carried-from, the old world's
;;            slot, and the record's fill "carried"
;;   read     the old world's read_page reads and what it was shown come with them
;;            (each read marked "carried_from"), for the fills rest on them: a later
;;            check of what a slot must have read, and :frame/saw, say so
;;   told     the world's opening names the slots carried and from which world, and
;;            those refused and why; it may patch a carried fill as any of its own
;;   judged   a carried fill is the world's own for the judge: the world's frame holds
;;            it, the world could patch it and did not
;;
;; The old world's record and frame are not touched.

(defn carry-over!
  "Begin world `w` with the fills of another world of its task, `from` ({:instance its
  frame, :record its record, :why how the two are related, as the opening says it}):
  each fill of a slot `w`'s frame has by the same name, in `w`'s agenda order, checked by
  `w`'s validators as a fill is and recorded (`record-fill!`, marked \"carried\"), unless a
  fatal one is violated. -> {:carried [{\"slot\" \"from\"}] :refused [{\"slot\" \"from\" \"why\"}]},
  also kept in the record (\"carried\", \"carry_refused\", \"carried_from\")."
  [{:keys [record] :as w} {:keys [instance why] old :record}]
  (let [old-fills (into {} (map (juxt #(get % "slot") identity)) (get old "fills"))]
    (swap! record (fn [r] (-> r
                              (assoc "carried_from" (cond-> {"world" instance} why (assoc "why" why)))
                              (update "reads" into (for [x (get old "reads") :when (= "read_page" (get x "tool"))]
                                                     (assoc x "carried_from" instance)))
                              (update "saw" #(vec (distinct (into (vec %) (get old "saw"))))))))
    ;; (each slot of the agenda as it then is: a list carried over makes slots)
    (loop [tried #{}]
      (when-let [slot (first (remove #(or (tried (get % "name")) (get % "waits")) (agenda (world-st w))))]
        (let [n (get slot "name") of (old-fills n)]
      (when of
      (let [fill     (-> (select-keys of ["slot" "status" "basis" "value"])
                         (update "basis" #(vec (or % [])))
                         (assoc "carried" {"world" instance "slot" n}))
            problems (part-problems w slot (read-files (get @record "reads")) (get fill "value"))
            results  (when (empty? problems) (fill-checks w slot fill))
            fatal    (filter fatal? results)]
        (if (or (seq problems) (seq fatal))
          (swap! record update "carry_refused" (fnil conj [])
                 {"slot" n "from" instance "why" (str/join "; " (concat problems (map violation-text fatal)))})
          (do (record-fill! w slot fill results)
              (swap! record update "carried" (fnil conj []) {"slot" n "from" instance})))))
          (recur (conj tried n)))))
    {:carried (vec (get @record "carried")) :refused (vec (get @record "carry_refused"))}))

(defn carry-note
  "What a world's opening says of the fills carried into it (`carry-over!`), or nil;
  `names` the world's tools (`tool-names`)."
  ([rec] (carry-note rec loop-tools))
  ([rec names]
  (let [{:strs [carried carry_refused carried_from]} rec]
    (when carried_from
      (str (fill-in (get @spec "carried_note")
                    (merge names
                    {:from (get carried_from "world")
                     :why (or (get carried_from "why") "another world of this task")
                     :slots (if (seq carried) (str/join ", " (map #(str "`" (get % "slot") "`") carried)) "none")}))
           (when (seq carry_refused)
             (fill-in (get @spec "carry_refused_note")
                      {:slots (str/join "; " (map #(str "`" (get % "slot") "` (" (get % "why") ")") carry_refused))})))))))

(defn opening-question
  "The first question a world is asked: which frame is its own, what was carried into it
  (`carry-note`), then the slot asked now — the agenda's first, unless fills were carried
  over. nil when nothing is left to ask."
  [w]
  (when-let [[i slot] (next-slot (world-st w) @(:record w))]
    (str (when (pos? i)
           (fill-in (get @spec "instance_note") {:instance (:instance w) :stereotype (get (world-st w) "ref")}))
         (carry-note @(:record w) (tool-names w))
         (slot-question w i slot))))

;; ------------------------------------------------- patch, excuse, switch, refine
;;
;; What a world may do besides fill the slot it is asked (the spec's 5.4; ticket:9f2a17e4,
;; ticket:32562602):
;;
;;   patch   fill again a slot it filled (`patch-slot!`): the new fill supersedes the old,
;;           which is kept beside the slot (`<slot ref>~<n>`, :superseded/*, its items
;;           `<slot ref>~<n>#<k>`); the slot's validators are run again over the new fill,
;;           and so are those of the other slots filled that need it (:validator/needs).
;;           A world that changes its mind — a page planned that it will not write — is
;;           no longer refused until its steps run out
;;   excuse  explain a serious or trivial violation recorded on it (`excuse!`): the result
;;           is excused (:validation/outcome), its rows kept, its why the world's words; a
;;           fatal one is never excused, for the harness refused the fill it was found in —
;;           a patch or a switch is the way on
;;   switch  say its frame does not fit (`switch-world!`), and go on in one that does: it
;;           follows a difference pointer of its stereotype whose condition holds
;;           (:switch/via), or switches to the stereotype it names that no pointer leads
;;           to (a candidate pointer for the generalizer, SEM-17). In the same world: its
;;           prototype re-pointed and re-pinned, its fills kept and judged again by the
;;           target (a fatal violation reopens a slot; a slot the target lacks is
;;           orphaned), the switch an entity of its own (:switch/*), and the agenda the
;;           target's, asked in the same conversation (prototype delegation: ticket:5ab01786,
;;           [[facts#5c25a844]]). Naming none where no pointer holds keeps the complaint and
;;           the world goes on in its frame
;;   refine  nothing the world does: a refinement link of its stereotype whose condition
;;           holds over its fills is proposed as a follow-up when it ends (:frame/refinement),
;;           never switched to by itself
;;
;; A condition (a pointer's :diff/when, a link's :refine/when) is a Datalog query given $,
;; % and ?w, as a validator is; its rows say it holds — validators' kin.

(def excuse-kinds
  "The kinds of misfit an excuse names (similarity-network; the spec's 4.8)."
  #{"occlusion" "functional-variant" "broken" "parasitic-context"})

(defn condition-holds?
  "Does a link's condition (`when`, EDN text: $ % ?w) hold over the world's frame
  `instance` in `db`? A link with none holds; one that cannot be run does not."
  [db instance condition]
  (if (str/blank? (str condition))
    true
    (try
      (let [qd   (edn/read-string (str condition))
            bind {'$ db '% (rules) '?w (d/entid db [:node/ref instance])}
            in   (query-in qd)]
        (boolean (and (every? #(some? (bind %)) in) (seq (apply d/q qd (map bind in))))))
      (catch Exception _ false))))

(defn holding-links
  "The links of `kind` (\"differs\" or \"refines\") of the world's stereotype whose condition
  holds over its frame as `db` reads it."
  [db instance st kind]
  (filterv #(condition-holds? db instance (get % "when")) (get st kind)))

(defn- links-note
  "What a world is told of the links that hold now and it was not told of before (and
  they are marked told): a refinement its fills would propose, a pointer it could follow."
  [{:keys [reading instance record] :as w}]
  (when reading
    (let [st    (world-st w)
          db    @(:conn reading)
          told  (set (get @record "told"))
          fresh (fn [k] (remove #(told (get % "ref")) (holding-links db instance st k)))
          rs    (fresh "refines")
          ;; a pointer with no condition is in the stereotype's text already; one whose
          ;; difference now matches the fills is news
          ps    (filter #(get % "when") (fresh "differs"))]
      (when (or (seq rs) (seq ps))
        (swap! record update "told" (fnil into []) (map #(get % "ref") (concat rs ps)))
        (str (apply str (for [{:strs [to why]} rs] (fill-in (get @spec "refine_note") {:to to :why why})))
             (apply str (for [{:strs [to why]} ps] (say w "differs_note" {:to to :why why}))))))))

(defn- held-facts
  "What entity `ref` holds in `db` of the llm layer, its name apart: {attr #{value}}, a
  reference as its lookup ref."
  [db vocab ref]
  (if-let [e (d/entid db [:node/ref ref])]
    (reduce (fn [m dt]
              (let [a (:a dt)]
                (if (and (= "llm" (get (:layer vocab) a)) (not= a :node/ref))
                  (update m a (fnil conj #{}) (if (contains? (:refs vocab) a)
                                                (lookup (:node/ref (d/entity db (:v dt))))
                                                (:v dt)))
                  m)))
            {} (d/datoms db :eavt e))
    {}))

(defn- stale-tx
  "Retractions of what `db` holds of the entities `tx` describes (its maps, by
  :node/ref) that the maps do not say again, so that the tx-data replaces each whole; and
  of every fact of the llm layer of `emptied` (refs). -> [[\":db/retract\" lookup attr value]]."
  [db vocab tx emptied]
  (let [many? (fn [a] (= :db.cardinality/many (get-in (:ds vocab) [a :db/cardinality])))
        said  (fn [m] (into {} (for [[k v] m :when (not= k ":node/ref") :let [a (keyword (subs k 1))]]
                                 [a (if (and (many? a) (sequential? v)) (set v) #{v})])))
        out   (fn [ref keep]
                (for [[a vs] (sort-by (comp str key) (held-facts db vocab ref))
                      v (sort-by canonical vs)
                      :let [k (get keep a)]
                      :when (or (nil? k) (and (many? a) (not (k v))))]
                  [":db/retract" (lookup ref) (str a) v]))]
    (vec (concat
          (for [m tx :when (and (map? m) (get m ":node/ref")) r (out (get m ":node/ref") (said m))] r)
          (for [ref emptied r (out ref {})] r)))))

(defn- fill-of [rec slot-name] (first (filter #(= slot-name (get % "slot")) (get rec "fills"))))

(defn- dependents
  "The slots filled in `rec` (but `slot-name`) whose validators run at fill time need
  `slot-name` -> [slot map]."
  [st rec slot-name]
  (let [filled (set (map #(get % "slot") (get rec "fills")))]
    (filterv (fn [s] (and (filled (get s "name")) (not= slot-name (get s "name"))
                          (some #(and (runs-at? % "fill") (some #{slot-name} (get % "needs"))) (get s "validators"))))
             (get st "slots"))))

(defn patch-tx
  "A patch of the world's slot `slot` (a slot map), filled before with `old` (a record's
  fill), by `new`, the `n`th patch of it, as tx-data: the old fill kept as a superseded
  fill (`<slot ref>~<n>`, its items under it), the new one in the slot's place
  (`fill-tx`), and what the slot and its items held that the new fill does not say
  retracted (an item beyond the new fill's emptied)."
  [{:keys [conn vocab] :as rd} instance slot old new n why]
  (let [db    @conn
        sref  (str instance "/" (get slot "name"))
        kept  (str sref "~" n)
        oldv  (get old "value")
        fill  (fill-tx rd instance new slot)
        count-items (fn [v] (count (items-tx sref slot v)))
        emptied (for [k (range (inc (count-items (get new "value"))) (inc (count-items oldv)))] (str sref "#" k))]
    (vec (concat
          [(ordered-map
            (remove (comp nil? second))
            [[":node/ref" kept] [":superseded/of" (lookup sref)] [":superseded/order" n]
             [":superseded/value" (if (string? oldv) oldv (canonical oldv))]
             [":superseded/status" (get old "status")] [":superseded/why" why]])]
          (items-tx kept slot oldv)
          (stale-tx db vocab fill emptied)
          fill))))

(defn- rejudged-tx
  "Results of validators run again (`validation-tx`), with what their last results said
  that these do not retracted."
  [{:keys [conn vocab]} of results]
  (let [tx (validation-tx of results)]
    (into (stale-tx @conn vocab tx nil) tx)))

(declare patch-slot!*)

(defn patch-slot!
  "patch_slot: fill again a slot the world has filled (`args`: slot, value, status, basis,
  why), checked as a fill is (`part-problems`, then the slot's own validators over the
  reading with the patch laid over; a fatal one refuses it); recorded, the old fill kept
  as superseded, and the validators of the other slots filled that need this one judged
  again (what they find is told, never refused). A list other slots are made for, filled
  again, changes them (`reconcile!`), and the answer says how. -> {:result :patched? :tx}."
  [w args step]
  (in-tree w (patch-slot!* w args step)))

(defn- patch-slot!*
  [w args step]
  (let [{:keys [record reading instance]} w
        st        (world-st w)
        slot-name (str (get args "slot"))
        slot      (first (filter #(= slot-name (get % "name")) (get st "slots")))
        old       (fill-of @record slot-name)
        status    (get args "status" "inferred")
        why       (str/trim (str (or (get args "why") "")))]
    (cond
      (nil? slot) {:result (str "error: the frame has no slot \"" slot-name "\""
                                (when (fill-of @record slot-name) " (its fill is orphaned: the frame it switched to lacks the slot)"))}
      (nil? old) {:result (say w "patch_unfilled" {:name slot-name})}
      (parts/program-run? slot) {:result (str "error: slot \"" slot-name "\" is filled by the harness: patch the slots it is made of")}
      (not (fill-statuses status))
      {:result (str "error: a fill's status is one of " (str/join ", " (sort fill-statuses)) ", not \"" status "\"")}
      (str/blank? why) {:result "error: a patch says why the fill was wrong (\"why\")"}
      :else
      (let [value    (parse-value (get args "value"))
            basis    (vec (distinct (let [b (get args "basis")] (cond (sequential? b) b (nil? b) [] :else [b]))))
            problems (part-problems w slot (read-files (get @record "reads")) value)]
        (if (seq problems)
          {:result (fill-in (get @spec "fill_refused") {:problems (str/join "; " problems)})}
          (let [n       (inc (count (filter #(= slot-name (get % "slot")) (get @record "patches"))))
                fill    (cond-> {"slot" slot-name "status" status "basis" basis "value" value "patched" n}
                          step (assoc "step" step))
                tx      (when reading (patch-tx reading instance slot old fill n why))
                trialdb (when reading (trial reading tx))
                own     (if (and trialdb (some #(runs-at? % "fill") (get slot "validators")))
                          (slot-checks trialdb instance slot value) [])
                fatal   (filter fatal? own)]
            (if (seq fatal)
              {:result (fill-in (get @spec "fill_refused") {:problems (str/join "; " (map violation-text fatal))})}
              (let [deps    (dependents st @record slot-name)
                    again   (when trialdb
                              (vec (for [s deps
                                         :let [v (get (fill-of @record (get s "name")) "value")]]
                                     [s (slot-checks trialdb instance s v)])))
                    vtx     (when reading
                              (into (rejudged-tx (assoc reading :conn (atom trialdb)) (str instance "/" slot-name) own)
                                    (mapcat (fn [[s rs]] (rejudged-tx (assoc reading :conn (atom trialdb))
                                                                      (str instance "/" (get s "name")) rs))
                                            again)))
                    all-tx  (into (vec tx) vtx)
                    warn    (when reading (transact! reading all-tx))
                    redone  (into #{slot-name} (map #(get (first %) "name") again))
                    results (concat (map #(assoc % "slot" slot-name) own)
                                    (for [[s rs] again r rs] (assoc r "slot" (get s "name"))))]
                (swap! record (fn [r]
                                (-> r
                                    (update "fills" (fn [fs] (mapv #(if (= slot-name (get % "slot"))
                                                                      (cond-> fill (seq warn) (assoc "warnings" warn))
                                                                      %)
                                                                   fs)))
                                    (update "patches" (fnil conj []) (cond-> {"slot" slot-name "n" n "why" why "superseded" old}
                                                                       step (assoc "step" step)))
                                    (update "staged" into all-tx)
                                    (update "validations" (fn [vs] (into (vec (remove #(redone (get % "slot")) vs)) results))))))
                (let [noted (filter #(= "violated" (get % "outcome")) results)
                      {:keys [tx note]} (reconcile! w)]
                  {:result (str (if (seq noted)
                                  (fill-in (get @spec "patch_noted") {:problems (str/join "; " (map #(str (get % "slot") ": " (violation-text %)) noted))})
                                  "patched")
                                note
                                (links-note w))
                   :patched? true
                   :tx (into all-tx tx)})))))))))

(defn excuse!
  "excuse: explain a violation recorded on the world (`args`: validator, the name; slot,
  where it is a slot's — left out, the one violated by that name; why; kind, one of
  `excuse-kinds`, where it is one). Only a serious or trivial violation of a validator
  that is an entity is excused; its result becomes excused, its rows kept. -> {:result
  :excused? :tx}."
  [w args]
  (let [{:keys [record reading instance]} w
        vname (str (get args "validator"))
        slot  (some-> (get args "slot") str str/trim not-empty)
        why   (str/trim (str (or (get args "why") "")))
        kind  (some-> (get args "kind") str str/trim not-empty)
        found (filter #(and (= vname (get % "name")) (or (nil? slot) (= slot (get % "slot")))
                            (#{"violated" "excused"} (get % "outcome")))
                      (get @record "validations"))
        [v & more] found]
    (cond
      (str/blank? why) {:result "error: an excuse says why the misfit is no fault of the fill (\"why\")"}
      (and kind (not (excuse-kinds kind)))
      {:result (str "error: an excuse's kind is one of " (str/join ", " (sort excuse-kinds)) ", or left out")}
      (nil? v) {:result (fill-in (get @spec "excuse_none") {:name vname})}
      (seq more) {:result (str "error: \"" vname "\" was violated on more than one slot: say which (\"slot\")")}
      (= "excused" (get v "outcome")) {:result (str "error: \"" vname "\" is excused already")}
      (= "fatal" (get v "grade")) {:result (get @spec "excuse_fatal")}
      (nil? (get v "ref")) {:result (str "error: \"" vname "\" is built in: it cannot be excused")}
      :else
      (let [of (if (get v "slot") (str instance "/" (get v "slot")) instance)
            tx [(ordered-map (remove (comp nil? second))
                             [[":node/ref" (str of "!" vname)] [":validation/outcome" "excused"]
                              [":validation/why" why] [":validation/excuse" kind]])]
            warn (when reading (transact! reading tx))]
        (swap! record (fn [r] (-> r
                                  (update "validations" (fn [vs] (mapv #(if (identical? % v)
                                                                          (cond-> (assoc % "outcome" "excused" "excuse" why)
                                                                            kind (assoc "excuse_kind" kind))
                                                                          %)
                                                                       vs)))
                                  (update "staged" into tx)
                                  (cond-> (seq warn) (update "warnings" (fnil into []) warn)))))
        {:result "excused" :excused? true :tx tx}))))

(def max-switches
  "How many times one world may switch (a complaint that led nowhere counts too): enough
  to find the frame that fits, not enough to go round in circles."
  3)

(defn- refs-under
  "The refs of the entities that `attr` points at `ref` with, in `db`."
  [db attr ref]
  (vec (sort (map first (d/q [:find '?r :in '$ '?s :where ['?se :node/ref '?s] ['?x attr '?se] ['?x :node/ref '?r]] db ref)))))

(defn- revalidate-tx
  "A slot's (`sref`'s) validators' `results` as tx-data, with what results of others —
  validators the frame it now delegates to lacks — said retracted."
  [{:keys [conn vocab]} sref results]
  (let [db  @conn
        tx  (validation-tx sref results)
        now (set (map #(get % ":node/ref") tx))]
    (into (stale-tx db vocab tx (remove now (refs-under db :validation/of sref))) tx)))

(defn- reopen-tx
  "The world's slot `slot-name`, filled with `old`, reopened by a switch: the old fill kept
  as a superseded fill, the `n`th (`<slot ref>~<n>`, its items under it, as a patch keeps
  one; `old-slot` the slot as the frame it was made in read it), and what the slot held —
  its value, status, basis, where it was carried from, its items, its validations —
  retracted; its name stays, so that it is asked again."
  [{:keys [conn vocab]} instance slot-name old-slot old n why]
  (let [db   @conn
        sref (str instance "/" slot-name)
        kept (str sref "~" n)
        oldv (get old "value")]
    (vec (concat
          [(ordered-map
            (remove (comp nil? second))
            [[":node/ref" kept] [":superseded/of" (lookup sref)] [":superseded/order" n]
             [":superseded/value" (if (string? oldv) oldv (canonical oldv))]
             [":superseded/status" (get old "status")] [":superseded/why" why]])]
          (items-tx kept old-slot oldv)
          (stale-tx db vocab [(into {":node/ref" sref ":slot/of" (lookup instance) ":slot/name" slot-name}
                                    (remove (comp nil? second))
                                    ;; (a slot made from a template stays what it was made from and for)
                                    (let [e (d/entity db [:node/ref sref])]
                                      {":slot/made-from" (:slot/made-from e)
                                       ":slot/for" (some-> e :slot/for :node/ref lookup)}))]
                    (concat (refs-under db :item/of sref) (refs-under db :validation/of sref)))))))

(defn reopen-slot!
  "Reopen world `w`'s slot `sn`, so that it is asked again: its fill (the record's) kept
  as a superseded fill (`reopen-tx`, numbered on from the slot's patches; `old-slot` the
  slot as the frame it was made in read it), laid over the reading, and the record's fill,
  its validations and a giving up of the slot removed; the patch entry the record keeps
  says `why`, with `extra` (what reopened it: a switch's number, a retry's). A slot the
  world gave up and never filled is only taken off the record's open. -> the tx-data."
  [{:keys [record reading instance]} sn old-slot why extra]
  (let [fill (first (filter #(= sn (get % "slot")) (get @record "fills")))
        ;; (what the program computed of a part's slots was never stored: nothing is kept of it)
        kept? (or (nil? fill) (some? (:slot/value (d/entity @(:conn reading) [:node/ref (str instance "/" sn)]))))
        pn   (inc (count (filter #(= sn (get % "slot")) (get @record "patches"))))
        tx   (cond (nil? fill) []
                   kept?       (reopen-tx reading instance sn old-slot fill pn why)
                   :else       [[":db/retract" (lookup (str instance "/" sn)) ":slot/status" (get fill "status")]])]
    (when (seq tx) (transact! reading tx))
    (swap! record (fn [r] (cond-> (-> r
                                      (update "fills" (fn [fs] (vec (remove #(= sn (get % "slot")) fs))))
                                      (update "open" (fn [os] (vec (remove #(= sn (get % "slot")) os))))
                                      (update "validations" (fn [vs] (vec (remove #(= sn (get % "slot")) vs)))))
                            (and fill kept?) (update "patches" (fnil conj []) (merge {"slot" sn "n" pn "why" why "superseded" fill} extra)))))
    tx))

(defn- slot-names [st] (mapv #(get % "name") (get st "slots")))

(defn- switch-target
  "Where a switch goes: the stereotype named (`to`, a frame: ref), or the first pointer of
  `st` whose condition holds over the world's frame — to `to` where one is named ->
  {:to ref-or-nil :via pointer-or-nil :target frame-map-or-nil :refused text-or-nil}."
  [db instance st to]
  (let [held   (if db (holding-links db instance st "differs") [])
        via    (first (filter #(or (nil? to) (= to (get % "to"))) held))
        to     (or to (get via "to"))
        target (when (and to db) (frame-map db to))]
    {:to to :via via :target target
     :refused (cond
                (nil? to) nil
                (nil? db) "error: a world with no reading cannot switch"
                (not= "stereotype" (get target "kind")) (str "error: no stereotype " to " (leave \"to\" out where you know of none)")
                (= to (get st "ref")) "error: this frame delegates to that stereotype already: name another, or go on"
                (not= "entry" (get target "phase")) (str "error: " to " is a stereotype of the " (get target "phase") " phase, not a frame a task is worked in")
                (empty? (get target "slots")) (str "error: " to " has no slots"))}))

(defn- rejudge-kept!
  "A switch's second half: each fill of the world's record judged again by the frame it
  now delegates to, `target`, in the reading where the prototype has changed — the
  built-in validators and its item validators, then the slot's own run at fill time. A
  fill of a slot `target` lacks is orphaned (it stays; its validations go); one a fatal
  violation is found in is reopened (`reopen-tx`); the rest are kept, their validations
  replaced by the target's. `old-st` the frame the fills were made in, `n` the switch's
  number. Each step's tx-data is laid over the reading as it is made. -> {:kept :reopened
  [{\"slot\" \"why\"}] :orphaned :tx}."
  [{:keys [record reading instance] :as w} old-st target n]
  (let [by     (fn [st] (into {} (map (juxt #(get % "name") identity)) (get st "slots")))
        ;; (with the slots its templates make of what is filled)
        target (parts/layout target @record)
        tslots (by target)
        oslots (by old-st)
        reads  (read-files (get @record "reads"))
        order  (into {} (map-indexed (fn [i s] [(get s "name") i])) (agenda target))
        fills  (sort-by #(get order (get % "slot") Long/MAX_VALUE) (get @record "fills"))
        out    (atom {:kept [] :reopened [] :orphaned [] :tx []})
        lay!   (fn [tx] (transact! reading tx) (swap! out update :tx into tx))]
    (doseq [{sn "slot" :as fill} fills
            :let [slot (tslots sn) sref (str instance "/" sn)]]
      (if (nil? slot)
        (do (lay! (stale-tx @(:conn reading) (:vocab reading) [] (refs-under @(:conn reading) :validation/of sref)))
            (swap! record update "validations" (fn [vs] (vec (remove #(= sn (get % "slot")) vs))))
            (swap! out update :orphaned conj sn))
        (let [problems (part-problems w slot reads (get fill "value"))
              results  (when (empty? problems) (fill-checks w slot fill))
              fatal    (concat problems (map violation-text (filter fatal? results)))]
          (if (seq fatal)
            (let [why (str "the frame switched to " (get target "ref") ", whose checks refuse it: " (str/join "; " fatal))]
              (swap! out update :tx into (reopen-slot! w sn (or (oslots sn) slot) why {"switch" n}))
              (swap! out update :reopened conj {"slot" sn "why" (str/join "; " fatal)}))
            (do (lay! (revalidate-tx reading sref results))
                (swap! record update "validations"
                       (fn [vs] (into (vec (remove #(= sn (get % "slot")) vs)) (map #(assoc % "slot" sn) results))))
                (swap! out update :kept conj sn))))))
    @out))

(defn- names-text [xs] (if (seq xs) (str/join ", " (map #(str "`" % "`") xs)) "none"))

(defn switch-world!
  "switch_frame: the world says its frame does not fit (`args`: why, the complaint; to, a
  stereotype that would, where it names one) — and goes on in the one that does
  ([[facts#5c25a844]]: the world updates its prototype pointer and continues in the new
  frame; prototype delegation, as in Self). It follows the first pointer of its frame's
  stereotype to `to` (any, where it names none) whose condition holds; a stereotype named
  that no pointer leads to is switched to too, the switch kept as a candidate pointer for
  the generalizer (SEM-17). In the same world:

    the prototype   :frame/prototype re-pointed to the target, the pin to the target's
                    version (:frame/pinned-to, :frame/pinned-version) — staged, as every
                    fact of a world is; the reading the world works in sees it at once
    its fills       kept on its own slots, judged again by the target (`rejudge-kept!`):
                    a fatal violation reopens the slot (its fill kept as superseded), a
                    slot the target lacks is orphaned (it stays, no longer asked or judged)
    the history     a switch entity, `<world>/~switch-<n>` (:switch/of, /order, /from, /to,
                    /why, /via, /kept, /reopened, /orphaned), and the record's \"switches\"
    the agenda      the target's: what it asks next is asked in the same conversation

  With no stereotype named and no pointer holding, there is nowhere to go: the complaint is
  kept (a switch entity with no :switch/to, a candidate pointer) and the world goes on in
  its frame. -> {:result :switched? :complained? :tx}."
  [w args]
  (let [{:keys [record reading instance]} w
        st   (world-st w)
        why  (str/trim (str (or (get args "why") "")))
        to   (some-> (get args "to") str str/trim not-empty id-of frame-ref)
        db   (when reading @(:conn reading))
        n    (inc (count (get @record "switches")))
        {:keys [to via target refused]} (switch-target db instance st to)
        from (get st "ref")
        entity (fn [extra]
                 [(ordered-map (remove (comp nil? second))
                               (into [[":node/ref" (str instance "/~switch-" n)] [":switch/of" (lookup instance)]
                                      [":switch/order" n] [":switch/from" (lookup from)] [":switch/why" why]]
                                     extra))])]
    (cond
      (str/blank? why) {:result "error: a switch says why the frame does not fit (\"why\"): it is the complaint the world leaves"}
      (> n max-switches) {:result (fill-in (get @spec "switches_exhausted") {:max max-switches})}
      refused {:result refused}

      (nil? to)
      (let [tx   (entity [])
            warn (when reading (transact! reading tx))]
        (swap! record (fn [r] (-> r
                                  (update "switches" (fnil conj []) {"n" n "from" from "why" why "candidate" true})
                                  (update "staged" into tx)
                                  (cond-> (seq warn) (update "warnings" (fnil into []) warn)))))
        {:result (say w "switch_nowhere" {}) :complained? true :tx tx})

      :else
      (let [pin   (pin-of target)
            e     (d/entity db [:node/ref instance])
            old-c (:frame/pinned-to e)
            ;; the delegation re-pointed: a new fact replaces the prototype and the pin
            ;; (card one); a pin with no commit retracts the old one
            ptx   (into (if (and old-c (not= old-c (get pin "commit")))
                          [[":db/retract" (lookup instance) ":frame/pinned-to" old-c]] [])
                        [(ordered-map (remove (comp nil? second))
                                      [[":node/ref" instance] [":frame/prototype" (lookup to)]
                                       [":frame/pinned-to" (get pin "commit")] [":frame/pinned-version" (get pin "version")]])])
            warn  (transact! reading ptx)
            _     (swap! record dissoc "pending")
            {:keys [kept reopened orphaned] jtx :tx} (rejudge-kept! w st target n)
            stx   (entity [[":switch/to" (lookup to)] [":switch/via" (when via (lookup (get via "ref")))]
                           [":switch/kept" (not-empty kept)] [":switch/reopened" (not-empty (mapv #(get % "slot") reopened))]
                           [":switch/orphaned" (not-empty orphaned)]])
            warn  (into (vec warn) (transact! reading stx))
            tx    (vec (concat ptx jtx stx))
            sw    (into (sorted-map) (remove (comp nil? second))
                        {"n" n "from" from "to" to "via" (get via "ref") "why" why "label" (get via "why")
                         "candidate" (nil? via) "kept" kept "reopened" reopened "orphaned" orphaned
                         "version" (get pin "version")})]
        (reset! (:proto w) target)
        (reconcile! w)
        (swap! record (fn [r] (-> r
                                  (assoc "world" (get target "id")
                                         "pin" (if (get pin "commit") (assoc pin "reading" "pin")
                                                   (assoc pin "reading" "live" "why" uncommitted)))
                                  (update "switches" (fnil conj []) sw)
                                  (update "staged" into tx)
                                  (cond-> (seq warn) (update "warnings" (fnil into []) warn)))))
        ;; the frame's text and what is asked next put in last, so that nothing in them
        ;; is read as a placeholder
        {:result (-> (fill-in (get @spec (if via "switched" "switched_candidate"))
                              {:to to :from from :why (or (get via "why") "") :version (get pin "version")
                               :kept (names-text kept)
                               :reopened (if (seq reopened)
                                           (str/join "; " (map #(str "`" (get % "slot") "` (" (get % "why") ")") reopened))
                                           "none")
                               :orphaned (names-text orphaned)})
                     (str/replace "{next}" (if-let [[_ s] (next-slot target @record)]
                                             (fill-in (get @spec "switched_next") {:name (get s "name")})
                                             (say w "switched_done" {})))
                     (str/replace "{frame}" (render-stereotype target)))
         :switched? true :tx tx}))))

(defn switches
  "The switches of the worlds in `db` — from the stereotype `st-ref` where given (a frame:
  ref): [{\"world\" \"n\" \"from\" \"to\" \"via\" \"why\" \"candidate\"}], a candidate being a
  switch no pointer led — what the generalizer reads to propose a pointer (SEM-17); one
  with no \"to\" a complaint that led nowhere (the world went on in its frame). How often a
  pointer is followed is the count of these that name it (SEM-16). A switch is an entity
  of its world (:switch/*); a world that switched before switches were made in place
  (ticket:5ab01786) said so on its frame (:frame/complaint, it ended), read here as its
  one switch."
  [db st-ref]
  (let [one (fn [x a] (d/q [:find '?r '. :in '$ '?w :where ['?w a '?x] ['?x :node/ref '?r]] db x))
        new (for [[s n c] (d/q '[:find ?s ?n ?c :where [?s :switch/of _] [?s :switch/order ?n] [?s :switch/why ?c]] db)
                  :let [via (one s :switch/via) to (one s :switch/to)]]
              {"world" (one s :switch/of) "n" n "from" (one s :switch/from) "to" to "via" via "why" c
               "candidate" (nil? via)})
        old (for [[w r c] (d/q '[:find ?w ?r ?c :where [?w :frame/complaint ?c] [?w :node/ref ?r]] db)
                  :let [via (one w :frame/switched-via)]]
              {"world" r "n" 1 "from" (one w :frame/prototype) "to" (one w :frame/switched-to) "via" via "why" c
               "candidate" (nil? via) "ended" true})]
    (vec (sort-by (juxt #(get % "world") #(get % "n"))
                  (for [s (concat new old) :when (or (nil? st-ref) (= st-ref (get s "from")))]
                    (into (sorted-map) (remove (comp nil? second)) s))))))

(defn refinements-tx
  "The refinement links of the world's stereotype whose condition holds over its frame,
  on the frame (:frame/refinement) -> [links tx-data], or nil."
  [db instance st]
  (when-let [ls (seq (holding-links db instance st "refines"))]
    [(vec ls) [(array-map ":node/ref" instance ":frame/refinement" (mapv #(lookup (get % "ref")) ls))]]))

(defn images-shown
  "How many images a world has been shown: the task's, and those view_page showed."
  [w]
  (+ (count (:images w)) (count (filter #(true? (get % "image")) (get @(:record w) "reads")))))

(declare render-frame snapshot)

(defn- parts-text
  "The frames that fill the slots of the world's frame `ref`, as `frame show` lists them; nil
  where it has none."
  [db ref]
  (when-let [ps (seq (parts/parts db ref))]
    (str "\n## Parts\n\nThe frames that fill its slots, each shown by its own ref:\n\n"
         (apply str (for [[slot part] ps]
                      (str "- " slot ": " part
                           (when-let [open (seq (mandatory-open (world-map db part)))]
                             (str " (open: " (str/join ", " open) ")")) "\n"))))))

(defn- frame-page
  "read_page of a frame: ref in a world's reading (`rd`), where its token may read it —
  its own, a stereotype, a world's frame its task's data names (`data-owns`): the frame
  as `frame show` prints it, through its pin, from the reading cut down to what the
  token may read. nil for any other ref, or one it may not read (read_page then answers
  as for a page: the refusal)."
  [{:keys [authority] :as rd} ref]
  (let [r (plain-ref ref)]
    (when (and (string? r) (str/starts-with? r "frame:") ((:may-read? authority) r))
      (some-> (world-map (visible-db rd) r) render-frame))))

(defn world-read!
  "One of a world's read tools (view_page, run_script, read_page, search_wiki,
  graph_query), under what its token may read, recorded under `slot` (the slot asked
  now unless given) -> {:result text, :image [what data-url] where view_page showed one,
  :saw the refs it showed the world that it had not been shown before}. `images?` false:
  the world is shown no images."
  [w name args {:keys [images? slot] :or {images? true}}]
  (let [{:keys [record reading instance]} w
        st        (world-st w)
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
      (let [{r :description outs :outputs} (invoke-script st args)]
        (swap! record update "scripts" conj (cond-> {"slot" slot-name "script" (get args "script")
                                                     "arguments" (get args "arguments") "description" r}
                                              (seq outs) (assoc "outputs" outs)))
        ;; what it made or found is the world's as its task's data is (ticket:2b5eab95)
        (when-let [tx (when reading (fetched-tx instance outs))]
          (in-tree w
            (let [warn (transact! reading tx)]
              (swap! record update "staged" into tx)
              (when (seq warn) (swap! record update "warnings" (fnil into []) warn)))))
        {:result r :saw []})

      :else
      (let [r (cond
                (= name "graph_query") (graph-read reading args)
                :else (or (when (= name "read_page") (frame-page reading (get args "ref")))
                          (ask/execute-tool name args (merge {:per-doc-chars 10000}
                                                             (select-keys authority [:may-read? :may-graph? :may-embed?])))))]
        (swap! record update "reads" conj {"slot" slot-name "tool" name "arguments" args "chars" (count r)})
        {:result r :saw (saw! (shown-refs name args r))}))))

(defn unresolved
  "The serious violations recorded on a world that it has neither patched away nor
  excused (SEM-12: a world patches, excuses or switches): [{\"slot\" \"validator\"}]."
  [rec]
  (vec (for [{:strs [outcome grade slot name]} (get rec "validations")
             :when (and (= "violated" outcome) (= "serious" grade))]
         (cond-> {"validator" name} slot (assoc "slot" slot)))))

(declare all-validations)

(defn world-status
  "Where a world stands: \"complete\" (no mandatory slot of the frame it delegates to now
  open) and, where there are, \"mandatory_open\", \"unresolved\" (its serious violations
  neither patched away nor excused), \"switches\" (`switch-world!`: a world that switched
  is a world of its final stereotype, judged as any) and \"orphaned\" (its fills of slots
  that stereotype lacks)."
  [w]
  (let [rec  @(:record w)
        st   (world-st w)
        open (mandatory-open st (get rec "fills"))
        un   (unresolved {"validations" (all-validations rec)})
        orph (vec (remove (set (slot-names st)) (map #(get % "slot") (get rec "fills"))))]
    (cond-> {"complete" (empty? open)}
      (seq open) (assoc "mandatory_open" open)
      (seq un) (assoc "unresolved" un)
      (seq (get rec "switches")) (assoc "switches" (get rec "switches"))
      (seq orph) (assoc "orphaned" orph))))

(defn finish-world!
  "A world's end: what it was shown laid on its frame (`saw-tx`), and where it stands.
  -> its record."
  [{:keys [reading instance record] :as w}]
  (let [st (world-st w)]
  (in-tree w
  ;; the frame's own validators, over the whole of it
  (when (and reading (some #(runs-at? % "fill") (get st "validators")))
    (let [results (frame-checks @(:conn reading) instance st)
          tx      (validation-tx instance results)
          warn    (transact! reading tx)]
      (swap! record update "validations" (fnil into []) results)
      (swap! record update "staged" into tx)
      (when (seq warn) (swap! record update "warnings" (fnil into []) warn))))
  (when-let [tx (saw-tx reading instance (get @record "saw"))]
    (let [warn (transact! reading tx)]
      (swap! record update "staged" into tx)
      (when (seq warn) (swap! record update "warnings" (fnil into []) warn))))
  ;; the refinements its fills propose (of the frame it delegates to at its end)
  (when-let [[ls tx] (when reading (refinements-tx @(:conn reading) instance st))]
    (let [warn (transact! reading tx)]
      (swap! record assoc "refinements" (mapv #(select-keys % ["ref" "to" "why" "rank"]) ls))
      (swap! record update "staged" into tx)
      (when (seq warn) (swap! record update "warnings" (fnil into []) warn)))))
  (merge (dissoc @record "pending" "pendings") (world-status w))))

;; ------------------------------------------------- what a slot holds, told
;;
;; A step a world takes is told with what the slot now holds (ticket:b756d11e), shaped
;; by what the slot makes, from its fill's value and items as they are staged (the same
;; items `items-tx` makes of it) — never from the model's text:
;;
;;   a value    a short one in full: text, or a map's attributes (an identity's title,
;;              authors, year); a long text cut, its length said
;;   items      a list's, by their refs or names (planned pages, review questions); a
;;              page's ref, title and length with its whole Markdown; an edit's page and
;;              the sizes old -> new; a judgment's ref and attributes; a review item's
;;              question; a promotion's stereotype; a transcription's file and pages
;;   checks     the slot's validations that held, were violated or were excused
;;   why        a switch's: the complaint the world left
;;
;; The run-task page draws it (wiki.task-run-ui/holds-html).

(def ^:private short-text "How long a value is shown in full, in characters." 400)

(defn- shown-text [v] (text/truncate (if (string? v) v (canonical v)) short-text))

(defn- shown-attrs
  "A map's attributes as pairs [name value-as-text], `drop` left out, sorted."
  [m drop]
  (vec (for [k (sort (map str (keys m))) :when (not (contains? drop k))]
         [k (shown-text (get m k))])))

(defn- page-title [m]
  (or (not-empty (str/trim (str (or (get m "title") ""))))
      (some #(when (str/starts-with? % "# ") (str/trim (subs % 2))) (str/split-lines (str (get m "markdown") "")))))

(defn- item-shown
  "One item of a fill, as a step's event shows it, by what its slot `makes`."
  [makes it]
  (let [m   (when (map? it) it)
        ref (some-> (or (get m "ref") (get m ":node/ref")) str not-empty)]
    (cond
      (nil? m)            {"text" (shown-text it)}
      (= "page" makes)    (let [md (str (or (get m "markdown") ""))]
                            (cond-> {"ref" ref "chars" (count md) "markdown" md}
                              (page-title m) (assoc "title" (page-title m))))
      (= "edit" makes)    {"ref" ref "old" (count (str (or (get m "old") ""))) "new" (count (str (or (get m "new") "")))}
      (= "graph" makes)   {"ref" ref "attrs" (shown-attrs m #{"ref" ":node/ref"})}
      (= "review" makes)  (cond-> {"text" (shown-text (or (get m "question") ""))}
                            (get m "kind")  (assoc "kind" (str (get m "kind")))
                            (get m "about") (assoc "about" (mapv str (as-items (get m "about")))))
      (= "promotion" makes) {"ref" (promotion-target m)}
      (= "source" makes)  {"ref" ref "pages" (count (filter map? (as-items (get m "pages"))))}
      :else               (let [named (some #(some-> (get m %) str not-empty) ["ref" "name" "title" "slug" "question"])]
                            (if named {"ref" named} {"text" (shown-text m)})))))

(defn items-shown
  "Items of a fill of `slot` (a slot of `frame-map`), as a step's event shows them."
  [slot items]
  (mapv #(item-shown (get slot "makes") %) items))

(defn- checks-shown
  "The validations of slot `sn` in a world's record that held, were violated or were
  excused: their name, outcome, grade and why (an excuse's, or what was violated)."
  [rec sn]
  (vec (for [v (get rec "validations")
             :when (and (= sn (get v "slot")) (contains? #{"holds" "violated" "excused"} (get v "outcome")))]
         (into (array-map)
               (remove (comp nil? second))
               [["name" (some-> (get v "name") str)] ["outcome" (get v "outcome")] ["grade" (get v "grade")]
                ["why" (case (get v "outcome")
                         "excused"  (some-> (get v "excuse") str)
                         "violated" (violation-text v)
                         nil)]]))))

(defn fill-shown
  "What a fill of `slot` holds as a step's event shows it, from its value as staged
  ({\"makes\" what the slot makes, \"items\" or \"value\" (text) or \"attrs\" (a map's)})."
  [slot value]
  (let [makes (get slot "makes")
        v     (parse-value value)
        items (cond makes (as-items v) (sequential? v) (vec v) :else nil)]
    (cond-> {}
      makes          (assoc "makes" makes)
      items          (assoc "items" (items-shown slot items))
      (and (nil? items) (map? v)) (assoc "attrs" (shown-attrs v #{}))
      (and (nil? items) (not (map? v)) (some? v))
      (assoc "value" (shown-text v) "chars" (count (if (string? v) v (canonical v)))))))

(defn- slot-named [w sn] (first (filter #(= sn (get % "name")) (get (world-st w) "slots"))))

(defn slot-holds
  "What a step `action` of world `w` on slot `sn` is told with: what the slot holds now
  (`fill-shown` of its fill as recorded), the checks it met, and a switch's why."
  [w action sn]
  (let [rec  @(:record w)
        fill (fill-of rec sn)
        slot (or (slot-named w sn) {"name" sn})]
    (case action
      "switched" (cond-> {} (get (last (get rec "switches")) "why") (assoc "why" (get (last (get rec "switches")) "why")))
      (cond-> (if fill (fill-shown slot (get fill "value")) {})
        fill                       (assoc "status" (get fill "status"))
        (seq (checks-shown rec sn)) (assoc "checks" (checks-shown rec sn))))))

(defn- root-of
  "The world `w` is a part of, or a part of a part of; one that is none's, itself."
  [w]
  (if-let [p (:parent w)] (recur p) w))

(defn slot-event
  "What a world, or a part of it — then the world's, its slot named by the path to it,
  `<slot>/<part>/<slot>` — tells of a step it took (run-world's `on-event`): {\"type\" \"slot\"
  \"world\" its stem \"instance\" its frame \"slot\" \"action\" filled|item|patched|excused|switched
  \"text\" a line saying so}, and `extra` (a switch's \"to\"; what the slot holds,
  \"holds\": `slot-holds`)."
  [w action slot-name extra]
  (merge {"type" "slot" "world" (:stem w) "instance" (:instance (root-of w)) "slot" (str (:path w) slot-name) "action" action
          "text" (str "world " (:stem w) ": " (:path w) slot-name " "
                      (case action
                        "filled" "filled" "item" "an item kept" "patched" "patched" "excused" "a violation excused"
                        "switched" (str "-> switched to " (get extra "to"))
                        action))}
         extra))

(declare run-world)

;; ------------------------------------------------- slots made, and frames within a frame
;;
;; A slot may be made for the items of a list, filled by a frame of its own, or computed
;; (ticket:38742847, facts#d80f909a, facts#b20e2eed; wiki.frame-parts):
;;
;;   made       a template (:slot/each) makes a slot for each item of the slots it names,
;;              computed from the fills whenever the agenda is asked (`world-st`). What is
;;              recorded of a slot made is what it was made from and for, once, so that
;;              the graph shows it before it is filled
;;   a list filled again (a patch, a retry) is followed by `reconcile!`: the slot of an item
;;              still there keeps its fill; of one that changed is asked again, its fill
;;              kept as superseded; of one gone is retired, its fill kept so too; one new
;;              is asked. The answer to the patch says which
;;   computed   (:slot/computed) a registered function of the slots it is asked after
;;              (wiki.plugin/filler!), checked as any fill, and made again whenever one of
;;              them changes. Refused, the slots it is made of are asked once more with
;;              what was wrong (`mend!`); refused again, it is left open
;;   a part     (:slot/frame) an instance under the slot, `<slot ref>/<key>`, one for each
;;              item where the slot has :slot/each. It is a world map like its parent's,
;;              on the same reading and under the same lock, but
;;                its token      the parent's narrowed further (`narrowed`): it reads what
;;                               its parent may, but no frame of a world but its own
;;                its record     kept in its parent's, under \"subs\"; what it stages, the
;;                               requests it makes, its reads and what it was shown are
;;                               its parent's as they happen (`child-world!`), so one
;;                               log, one cost, one stage and one checkpoint hold the tree
;;                its result     the fill of its :frame/yields, put in its parent's slot
;;                               by the parent's own checks (`collect!`): what applies a
;;                               world, verifies or judges it reads the parent's slot
;;              A part left incomplete leaves its parent's slot open, so a parent is
;;              complete only when the parts of its mandatory slots are

(def max-mends
  "How many times what a computed slot or a slot of parts is made of is asked again because
  the slot was refused, before it is left open."
  1)

(def max-nesting "How deep frames may be parts of one another." 4)

(defn- slot-of [st n] (first (filter #(= n (get % "name")) (get st "slots"))))

(defn- deps-hash
  "A fingerprint of the fills the computed slot `slot` is made of."
  [st rec slot]
  (let [by (into {} (map (juxt #(get % "slot") #(get % "value"))) (get rec "fills"))]
    (subs (sha256 (canonical (vec (for [d (deps-of (slot-of st (get slot "name")))] [d (by d)])))) 0 12)))

(defn- sub-items
  "The parts the slot `slot` of world `w` is filled by, in order -> [{:key :item}]: one for
  each item of the slots its \"each\" names, or the one there is."
  [w slot]
  (if (empty? (get slot "each"))
    [{:key (id-of (get slot "frame"))}]
    (let [n  (get slot "name")
          st (update (parts/base (world-st w)) "slots" (fn [ss] (mapv #(if (= n (get % "name")) (dissoc % "frame") %) ss)))]
      (vec (for [{:keys [name item]} (get-in (parts/made st @(:record w)) [n :made])]
             {:key (subs name (inc (count n))) :item item})))))

(defn- reopen-within!
  "Reopen world `w`'s slot `n` (`reopen-slot!`), what it stages in the record's. -> its tx."
  [w n why extra]
  (let [st (world-st w)
        s  (or (slot-of st n) (slot-of (parts/base st) (first (str/split n #":" 2))) {"name" n})
        tx (reopen-slot! w n s why extra)]
    (swap! (:record w) update "staged" into tx)
    tx))

(defn- reconcile-once!
  "One pass of `reconcile!` -> {:tx :said}, or nil where nothing changed."
  [{:keys [record reading instance] :as w}]
  (let [rec    @record
        st     (world-st w)
        laid   (parts/made (parts/base st) rec)
        prev   (get rec "made" {})
        now    (into (array-map) (for [[t {:keys [ready? made]}] laid :when ready?, m made]
                                   [(:name m) {"template" t "item" (:item m) "for" (str instance "/" (:source m) "#" (:n m))}]))
        filled (set (map #(get % "slot") (get rec "fills")))
        done   (settled-slots rec)
        sref   #(str instance "/" %)
        fresh  (remove prev (keys now))
        moved  (filter #(and (prev %) (not= (now %) (prev %))) (keys now))
        other  (filter #(not= (get (now %) "item") (get (prev %) "item")) moved)
        gone   (for [[n {t "template"}] (sort-by key prev) :when (and (get-in laid [t :ready?]) (not (now n)))] n)
        ;; a slot of parts whose items are no longer those it was filled from
        parted (for [s (get st "slots") :let [n (get s "name") was (get-in rec ["collected" n])]
                     :when (and (get s "frame") was (done n) (every? done (deps-of s))
                                (not= was (mapv (fn [{:keys [key item]}] [key item]) (sub-items w s))))]
                 n)
        ;; a computed slot one of whose fills has changed
        stale  (for [s (get st "slots") :let [n (get s "name") was (get-in rec ["computed_of" n])]
                     :when (and (get s "computed") was (filled n) (not= was (deps-hash st rec s)))]
                 n)]
    (when (or (seq fresh) (seq moved) (seq gone) (seq parted) (seq stale))
      (let [back   (filter (set (get rec "retired")) fresh)
            maps   (vec (concat (for [n back] [":db/retract" (lookup (sref n)) ":slot/retired" true])
                                (for [n (concat fresh moved) :let [m (now n)]]
                                  (array-map ":node/ref" (sref n) ":slot/of" (lookup instance) ":slot/name" n
                                             ":slot/made-from" (get m "template") ":slot/for" (lookup (get m "for"))))))
            _      (when (seq maps) (transact! reading maps))
            _      (swap! record update "staged" into maps)
            again  (concat other parted stale)
            tx1    (vec (mapcat #(when (done %) (reopen-within! w % "what it was made for changed" {"list" true})) again))
            tx2    (vec (mapcat #(when (done %) (reopen-within! w % "the list no longer has its item" {"list" true})) gone))
            retire (vec (for [n gone] (array-map ":node/ref" (sref n) ":slot/retired" true)))
            _      (when (seq retire) (transact! reading retire))]
        (swap! record (fn [r] (-> r
                                  (update "staged" into retire)
                                  (assoc "made" (merge (apply dissoc prev gone) now))
                                  (assoc "retired" (vec (concat (remove (set back) (get r "retired")) gone))))))
        {:tx (vec (concat maps tx1 tx2 retire))
         :said (concat (for [n fresh] (str "`" n "` is new"))
                       (for [n again :when (done n)] (str "`" n "` is to be filled again"))
                       (for [n gone] (str "`" n "` is retired" (when (filled n) ", its fill kept as superseded"))))}))))

(defn- reconcile!
  "Bring what world `w`'s slots are made of up to its fills, after one was made, patched or
  given up: the slots its templates make recorded, those whose item changed reopened, those
  whose item is gone retired, and a slot of parts or a computed one whose fills changed
  reopened (see above). -> {:tx, also in the record's \"staged\", :note what a patch is
  answered with}; nil for a frame that has none of them."
  [{:keys [reading] :as w}]
  (when (and reading (not (parts/plain? (world-st w))))
    (loop [k 0 tx [] said []]
      (if-let [r (when (< k 50) (reconcile-once! w))]
        (recur (inc k) (into tx (:tx r)) (into said (:said r)))
        {:tx tx :note (when (seq said) (str/replace (get @spec "list_changed") "{changes}" (str/join "; " said)))}))))

(defn sub-stereotypes
  "The stereotypes of the frames that are parts of one of `st`, and of theirs, as `db` has
  them, by id."
  [db st]
  (loop [todo [st] seen #{} out []]
    (if-let [s (first todo)]
      (let [refs (remove seen (distinct (keep #(get % "frame") (get (parts/base s) "slots"))))
            subs (keep #(frame-map db %) refs)]
        (recur (into (vec (rest todo)) subs) (into seen refs) (into out subs)))
      (vec (sort-by #(get % "id") out)))))

(defn- world-tools
  "The tools a request of world `w` is given: one list for the frame it is a part of and
  all its parts, so that they share the cache."
  [w]
  (let [root (root-of w)
        st   (parts/base (world-st root))]
    (if (or (nil? (:reading root)) (not-any? #(get % "frame") (get st "slots")))
      (tools st)
      (let [k [(get st "ref") (version st)]
            kits (or (:kits root) (atom {}))]
        (or (get @kits k)
            (get (swap! kits assoc k (tools st (sub-stereotypes @(:conn (:reading root)) st))) k))))))

(defn- narrowed
  "What the part `instance` of world `w` may read: its parent's authority narrowed, never
  more — by its token narrowed once more to the part's own frame among the worlds' (:narrow,
  where the runner holds the token), and in any case by asking the parent's authority first."
  [w instance]
  (let [{:keys [may-read?] :as parent} (:authority (:reading w))
        own   (when-let [narrow (:narrow w)] (narrow instance))
        ours? (fn [ref] (let [r (str ref)] (or (not (str/starts-with? r "frame:task-")) (= r instance) (str/starts-with? r (str instance "/")))))]
    (assoc parent
           :may-read? (fn [ref] (boolean (and (may-read? ref) (ours? ref) (or (nil? own) ((:may-read? own) ref)))))
           :may-graph? false
           :may-embed? (boolean (and (:may-embed? parent) (or (nil? own) (:may-embed? own)))))))

(defn token-narrower
  "How the parts of a world that reads under `token` are given theirs: (fn [instance]) -> the
  authority (wiki.cap/authority) of `token` confined, among the worlds' frames, to
  `instance`."
  [token base]
  (fn [instance]
    (cap/authority (cap/attenuate token [(str "confine frame:task- " (cap/ref-item instance))]) base)))

(defn- part-context
  "What a part of the slot `slot` of world `w` is told of its parent: the fills of the slots
  that slot is asked after. The same for every part of the slot."
  [w slot]
  (let [fills (into {} (map (juxt #(get % "slot") identity)) (get @(:record w) "fills"))]
    (-> (fill-in (get @spec "part_context") {:slot (get slot "name") :parent (:instance w)})
        (str/replace "{fills}"
                     (apply str (for [n (deps-of slot) :let [f (fills n)] :when f]
                                  (str "## `" n "` (" (get f "status") ")\n"
                                       (if (string? (get f "value")) (get f "value") (canonical (get f "value"))) "\n\n")))))))

(defn- flow!
  "What changed in a part's record (`old` to `new`), in its parent's: the record itself under
  \"subs\", and what it adds to what is staged, asked, read, run and shown."
  [w sn k record old new]
  (let [more  (fn [key] (let [o (count (get old key)) xs (get new key)] (when (> (count xs) o) (subvec (vec xs) o))))
        named (fn [xs] (mapv #(assoc % "slot" (str sn "/" k "/" (get % "slot"))) xs))
        delta (into {} (for [key ["staged" "warnings"] :let [m (more key)] :when m] [key m]))
        delta (into delta (for [key ["calls" "reads" "scripts"] :let [m (more key)] :when m] [key (named m)]))
        shown (more "saw")]
    (swap! (:record w)
           (fn [r]
             (let [r (reduce (fn [r [key m]] (update r key (fnil into []) m)) r delta)
                   r (cond-> r shown (update "saw" #(vec (distinct (into (vec %) shown)))))]
               ;; (read again here: of two changes at once the later is what is kept)
               (assoc-in r ["subs" sn k] (dissoc @record "staged" "calls")))))))

(defn- child-world!
  "The part `it` ({:key :item}) of world `w`'s slot `slot`, opened — its frame an instance
  of the slot's stereotype that :frame/fills the slot, given its item — or taken up from
  its parent's record where it was opened before."
  [w slot {:keys [key item]}]
  (in-tree w
    (let [sn    (get slot "name")
          sref  (str (:instance w) "/" sn)
          db    @(:conn (:reading w))
          _     (when (> (count (take-while some? (iterate :parent w))) max-nesting)
                  (fail "frames are parts of one another more than " max-nesting " deep at " sref))
          st    (or (frame-map db (get slot "frame")) (fail "no stereotype " (get slot "frame") " in the graph, which fills " sref))
          had   (get-in @(:record w) ["subs" sn key])
          gone  (count (filter #(= key (get % "key")) (get-in @(:record w) ["retired_subs" sn])))
          ref   (or (get had "instance") (str sref "/" key (when (pos? gone) (str "~" (inc gone)))))
          pin   (pin-of st)
          record (atom (if had
                         (assoc had "staged" [] "calls" [])
                         {"world" (get st "id") "instance" ref "item" item "fills" [] "open" [] "reads" [] "saw" [] "scripts" []
                          "calls" [] "staged" []
                          "pin" (if (get pin "commit") (assoc pin "reading" "pin") (assoc pin "reading" "live" "why" uncommitted))}))
          c     (-> (select-keys w [:task :docs :task-text :images :id :dir :stem :model :draft-model :tool-names
                                    :halt :permits :kits :frozen :narrow])
                    (assoc :st st :proto (atom st) :instance ref :record record :parent w :lock (tree-lock w)
                           :path (str (:path w) sn "/" (when (seq (get slot "each")) (str key "/")))
                           :context (part-context w slot)
                           :reading (assoc (:reading w) :authority (narrowed w ref) :cut (atom nil)))
                    (cond-> (:around-fill w) (assoc :around-fill (fn [_ args fill] ((:around-fill w) w args fill)))))]
      (add-watch record ::flows (fn [_ _ old new] (flow! w sn key record old new)))
      (when-not had
        (let [tx [(array-map ":node/ref" sref ":slot/of" (lookup (:instance w)) ":slot/name" sn)
                  (ordered-map (remove (comp nil? second))
                               [[":node/ref" ref] [":frame/kind" "instance"] [":frame/prototype" (lookup (get st "ref"))]
                                [":frame/fills" (lookup sref)] [":frame/model" (some-> (:model w) str)]
                                [":frame/title" (str (get st "title") " — a part of a world's frame")]
                                [":frame/pinned-to" (get pin "commit")] [":frame/pinned-version" (get pin "version")]])]]
          (transact! (:reading c) tx)
          (swap! record update "staged" into tx)
          (when-let [t (and (some? item) (slot-of st (get st "takes")))]
            (record-fill! c t {"slot" (get t "name") "status" "observed" "basis" [] "value" item} []))))
      c)))

(defn- prepare-parts!
  "The parts of world `w`'s slot `slot` (`sub-items`), those opened before for an item that
  is gone or has changed retired: the frame kept, :frame/retired, and left out of what the
  slot is filled with."
  [w slot]
  (in-tree w
    (let [sn    (get slot "name")
          items (sub-items w slot)
          of    (into {} (map (juxt :key identity)) items)
          stale (for [[k sub] (get-in @(:record w) ["subs" sn])
                      :when (not (and (contains? of k) (= (:item (of k)) (get sub "item"))))]
                  [k sub])
          tx    (vec (for [[_ sub] stale] (array-map ":node/ref" (get sub "instance") ":frame/retired" true)))]
      (when (seq tx)
        (transact! (:reading w) tx)
        (swap! (:record w) (fn [r] (-> r
                                       (update "staged" into tx)
                                       (update-in ["subs" sn] #(apply dissoc % (map first stale)))
                                       (update-in ["retired_subs" sn] (fnil into []) (for [[k sub] stale] (assoc sub "key" k)))))))
      items)))

(defn- close-part!
  "A part ended: where it stands (`fin`, `finish-world!`'s) kept in its record."
  [c fin]
  (swap! (:record c) (fn [r] (merge (dissoc r "mandatory_open" "unresolved")
                                    (select-keys fin ["complete" "mandatory_open" "unresolved"])
                                    {"ended" true}))))

(defn- at-fault
  "Of the slots `names`, those whose fill has one of `needles` (words found at fault: a
  quotation, a claim, the text an edit replaces) — all of them where none does."
  [rec names needles]
  (let [flat  (fn [s] (str/replace (str s) #"\s+" " "))
        ns    (remove #(< (count %) 8) (map (comp str/trim flat) needles))
        text  (into {} (map (juxt #(get % "slot") #(let [v (get % "value")] (flat (if (string? v) v (str/join "\n" (filter string? (tree-seq coll? seq v))))))))
                    (get rec "fills"))
        held  (filter (fn [n] (some #(str/includes? (get text n "") %) ns)) names)]
    (vec (if (seq held) held names))))

(defn- quoted-in [s] (map second (re-seq #"[\"“`]([^\"”`]{8,})[\"”`]" (str s))))

(defn- reopen-made-of!
  "Ask again what world `w`'s slot `n` is made of, told `text`, what was wrong with it: the
  slot itself where the model answers it; else, of the slots it is computed from, those at
  fault (`at-fault`, by `needles` and what `text` quotes); of a slot of parts, in each part
  what its result is made of. -> the names reopened (with their part's)."
  [w n text needles extra]
  (let [st   (world-st w)
        slot (slot-of st n)
        why  "what it says was refused, or found at fault"
        need (concat needles (quoted-in text))]
    (cond
      (nil? slot) []
      (get slot "frame")
      (vec (for [it  (sub-items w slot)
                 :when (get-in @(:record w) ["subs" n (:key it)])
                 :let [c (child-world! w slot it)]
                 r   (reopen-made-of! c (get (parts/base (world-st c)) "yields") text needles extra)]
             (str n "/" (:key it) "/" r)))
      :else
      (let [names (if (get slot "computed")
                    (at-fault @(:record w)
                              (let [filled (set (map #(get % "slot") (get @(:record w) "fills")))]
                                (for [d (deps-of slot) :let [s (slot-of st d)]
                                      :when (and (filled d) (not (parts/program-run? s)) (not= d (get (parts/base st) "takes")))]
                                  d))
                              need)
                    [n])]
        (in-tree w
          (doseq [d names]
            (reopen-within! w d why extra)
            (swap! (:record w) assoc-in ["instructions" d] text))
          (when (seq names) (swap! (:record w) dissoc "complete" "ended" "mandatory_open"))
          (reconcile! w))
        (vec names)))))

(defn- mend!
  "Slot `n` of world `w`, which the program fills, was refused for `text`: have what it is
  made of (`again!`, (fn [] names reopened)) asked again, once; past that, leave it open.
  -> whether it is asked again."
  [w n text again!]
  (let [tried (get-in @(:record w) ["mends" n] 0)
        names (when (< tried max-mends) (again!))]
    (swap! (:record w) #(-> % (assoc-in ["mends" n] (inc tried)) (drop-pending (assoc w :asked n))))
    (if (seq names)
      true
      (do (give-up-current! (assoc w :asked n) (str "what it is made of was refused: " text) nil) false))))

(defn- refusal [r] (str/replace (str (:result r)) #"^error: (?:not recorded: )?" ""))

(defn- compute!
  "Fill world `w`'s computed slot `slot` by the function it names, from the fills of its
  frame, checked as any fill. -> whether it was filled."
  [w slot]
  (let [n     (get slot "name")
        aw    (assoc w :asked n)
        st    (world-st w)
        rec   @(:record w)
        {:keys [run]} (get (plugin/fillers) (get slot "computed"))
        made  (try
                (when-not run (fail "no filler " (get slot "computed") " is registered"))
                {:value (run {:fills (into {} (map (juxt #(get % "slot") #(get % "value"))) (get rec "fills"))
                              :slots (get st "slots") :docs (mapv #(select-keys % [:ref :raw]) (:docs w))})}
                (catch clojure.lang.ExceptionInfo e {:result (ex-message e)}))
        basis (vec (distinct (mapcat #(get % "basis") (filter #(some #{(get % "slot")} (deps-of slot)) (get rec "fills")))))
        _     (swap! (:record w) assoc-in ["computed_of" n] (deps-hash st rec slot))
        r     (if (contains? made :value)
                (fill-slot! aw {"slot" n "value" (:value made) "status" "inferred" "basis" basis} nil)
                made)]
    (or (boolean (:filled? r))
        (do (mend! w n (refusal r) #(reopen-made-of! w n (refusal r) nil {"mend" true})) false))))

(defn- collect!
  "Fill world `w`'s slot `slot` with what its parts `items` came to, by the slot's own
  checks: their results in order, one list where there is a part for each item. Where a part
  is incomplete the slot is left open, saying which. -> :filled, :open, or :again where it
  was refused and parts of it are asked again."
  [w slot items]
  (let [n      (get slot "name")
        aw     (assoc w :asked n)
        each?  (seq (get slot "each"))
        subs   (for [{:keys [key]} items] [key (get-in @(:record w) ["subs" n key])])
        undone (remove #(true? (get (second %) "complete")) subs)
        value  (fn [sub] (get (fill-of sub (get (frame-map @(:conn (:reading w)) (get slot "frame")) "yields")) "value"))
        listed (fn [v] (if (sequential? v) (vec v) [v]))]
    (swap! (:record w) assoc-in ["collected" n] (mapv (fn [{:keys [key item]}] [key item]) items))
    (if (seq undone)
      (do (give-up-current! aw (str "its part" (when (next undone) "s") " "
                                    (str/join ", " (for [[k sub] undone]
                                                     (str "`" k "` (mandatory " (str/join ", " (get sub "mandatory_open")) " open)")))
                                    " incomplete") nil)
          :open)
      (let [values (mapv (comp value second) subs)
            v      (if each? (vec (mapcat listed values)) (first values))
            basis  (vec (distinct (mapcat #(mapcat (fn [f] (get f "basis")) (get (second %) "fills")) subs)))
            r      (fill-slot! aw {"slot" n "value" v "status" "inferred" "basis" basis} nil)]
        (if (:filled? r)
          :filled
          ;; refused: the parts whose items the refusal numbers or names, else all of them
          (let [text  (refusal r)
                nums  (set (map (comp parse-long second) (re-seq #"item (\d+)" text)))
                ends  (reductions + (map (comp count listed) values))
                bad   (keep identity (map (fn [it end v] (when (some #(and (<= % end) (> % (- end (count (listed v))))) nums) it)) items ends values))
                named (filter #(let [r (get (:item %) "ref")] (and (string? r) (str/includes? text r))) items)
                these (or (seq bad) (seq named) items)]
            (if (mend! w n text
                       (fn [] (vec (mapcat (fn [it] (let [c (child-world! w slot it)]
                                                      (reopen-made-of! c (get (parts/base (world-st c)) "yields") text nil {"mend" true})))
                                           these))))
              :again :open)))))))

(defn focus!
  "Bring world `w` to a slot the model is to answer: what the program fills is filled, a
  part is opened, ended and collected as its turn comes. -> the world that is asked now, `w`
  or a part of it (its next slot by `next-slot`); `w` where nothing is left. For a world
  driven a call at a time (wiki.frame-world); the harness's own loop runs parts itself."
  [w]
  (loop []
    (let [[_ slot] (next-slot (world-st w) @(:record w))]
      (cond
        (get slot "computed") (do (compute! w slot) (recur))
        (get slot "frame")
        (let [items (prepare-parts! w slot)
              left  (first (remove #(get-in @(:record w) ["subs" (get slot "name") (:key %) "ended"]) items))]
          (if (nil? left)
            (do (collect! w slot items) (recur))
            (let [c (child-world! w slot left) f (focus! c)]
              (if (next-slot (world-st f) @(:record f))
                f
                (do (close-part! c (finish-world! c)) (recur))))))
        :else w))))

(defn asking
  "The world that is asked now as the record has it (`focus!` having been run): `w`, or the
  part of it whose turn it is. Nothing is written."
  [w]
  (let [[_ slot] (next-slot (world-st w) @(:record w))
        n (get slot "name")
        left (when (get slot "frame")
               (first (filter #(when-let [sub (get-in @(:record w) ["subs" n (:key %)])] (not (get sub "ended"))) (sub-items w slot))))]
    (if left (recur (child-world! w slot left)) w)))

(defn all-validations
  "The validations of a world's record and of its parts', a part's said of the slot it fills."
  [rec]
  (into (vec (get rec "validations"))
        (for [[sn subs] (get rec "subs"), [k sub] subs, v (all-validations sub)]
          (assoc v "slot" sn "part" k))))

(defn reopen-findings!
  "Reopen world `w`'s slot `n` for a retry from `findings` (each a map: \"item\", and what
  it quotes or replaces): the slot itself where the model answers it. Of one the program
  fills, what it is made of that is at fault — in the parts whose items the findings
  number, else in all — each told `(say findings)`, the text of its own findings.
  `extra` is kept with each fill superseded. -> the tx-data, which is not in the record's
  \"staged\"."
  [w n findings say extra]
  (let [slot (slot-of (world-st w) n)]
    (if-not (parts/program-run? slot)
      (let [tx (reopen-slot! w n slot (:why extra) (dissoc extra :why))
            n0 (count (get @(:record w) "staged"))]
        (reconcile! w)
        (let [more (vec (drop n0 (get @(:record w) "staged")))]
          (swap! (:record w) update "staged" #(vec (take n0 %)))
          (into (vec tx) more)))
      (let [n0      (count (get @(:record w) "staged"))
            needles (fn [fs] (mapcat (fn [f] (concat [(get f "quote") (get f "claim") (get-in f ["correction" "old"])]
                                                     (mapcat quoted-in (filter string? (get f "rows"))))) fs))
            extra   (dissoc extra :why)]
        (swap! (:record w) update "mends" dissoc n)
        (if (get slot "computed")
          (reopen-made-of! w n (say findings) (remove nil? (needles findings)) extra)
          (let [yields (get (frame-map @(:conn (:reading w)) (get slot "frame")) "yields")
                items  (sub-items w slot)
                size   (fn [{:keys [key]}] (let [v (get (fill-of (get-in @(:record w) ["subs" n key]) yields) "value")] (if (sequential? v) (count v) 1)))
                ends   (reductions + (map size items))
                of     (fn [f] (when-let [i (get f "item")] (first (keep (fn [[it end]] (when (<= i end) it)) (map vector items ends)))))
                by     (group-by of findings)]
            (doseq [it items
                    :let [fs (concat (get by it) (get by nil))]
                    :when (and (seq fs) (get-in @(:record w) ["subs" n (:key it)]))]
              (let [c (child-world! w slot it)]
                (reopen-made-of! c yields (say fs) (remove nil? (needles fs)) extra)))
            (reopen-within! w n "what it is made of is asked again" extra)))
        (let [tx (vec (drop n0 (get @(:record w) "staged")))]
          (swap! (:record w) update "staged" #(vec (take n0 %)))
          tx)))))

(defn- side-by-side
  "Run `f` — (fn [x signal]) — on each of `xs`: one after another, or, where the run may ask
  several requests at a time (`parallel` over 1), side by side, the first alone until it
  calls `signal`, its first request answered, so that the others find the cache written.
  What stops one stops the rest at their next request (:halt), and is thrown once all have
  ended."
  [w parallel xs f]
  (if (or (<= parallel 1) (< (count xs) 2))
    (doseq [x xs] (f x (fn [])))
    (let [go  (promise)
          run (fn [i x]
                (future
                  (when (pos? i) @go)
                  (try (f x (if (zero? i) #(deliver go true) (fn []))) nil
                       (catch Throwable e
                         (some-> (:halt w) (compare-and-set! nil (stop-of e)))
                         e)
                       (finally (when (zero? i) (deliver go true))))))
          errs (mapv deref (doall (map-indexed run xs)))]
      (when-let [e (first (remove nil? errs))] (throw e)))))

(defn- run-parts!
  "Run the parts of world `w`'s slot `slot` that are not complete, by `opts` (`run-world`'s),
  each a world asked slot by slot from its own state, and fill the slot with what they
  came to (`collect!`)."
  [w slot {:keys [parallel on-first-call] :or {parallel 1 on-first-call (fn [])} :as opts}]
  (loop []
    (let [items (prepare-parts! w slot)]
      (side-by-side w parallel items
                    (fn [it signal]
                      (let [c (child-world! w slot it)]
                        (when-not (true? (get @(:record c) "complete"))
                          (swap! (:record c) #(assoc (dissoc % "stopped" "error" "ended" "mends") "open" []))
                          (let [fin (run-world c (assoc opts :messages nil :per-slot? true :stop-before nil
                                                        :on-first-call (fn [] (signal) (on-first-call))))]
                            (if-let [st (get fin "stopped")]
                              (throw (ex-info (str (get st "error")) {::stop st}))
                              (close-part! c fin)))))))
      (when (= :again (collect! w slot items)) (recur)))))

(defn- filled-since
  "What a conversation is told of the slots the program filled since it was last asked
  (`names`), or \"\": the pages an item names, or the beginning of the value."
  [w names]
  (let [rec @(:record w)]
    (if-let [fs (seq (keep #(fill-of rec %) names))]
      (str/replace (get @spec "program_filled") "{slots}"
                   (str/join "\n" (for [{:strs [slot value]} fs]
                                    (str "- `" slot "`: "
                                         (if-let [refs (when (sequential? value) (seq (keep #(when (map? %) (get % "ref")) value)))]
                                           (str (count value) " item(s): " (str/join ", " (distinct refs)))
                                           (text/truncate (if (string? value) value (canonical value)) 240))))))
      "")))

(defn run-world
  "Fill every slot of world `w` (`open-world`'s) by asking the model `conn`, in the
  order the agenda ranks them, a step at a time. `on-first-call` is called once its
  first request has been answered (or has failed). `on-event` is told of each slot
  filled, item kept, patch, excuse and switch as it is made (`slot-event`). -> the
  world's record, with the conversation; \"complete\" false and \"mandatory_open\" the
  names where a mandatory slot was left open. `messages`, where given, is a conversation
  taken up again (a world restarted in place, wiki.frame-retry; one resumed,
  wiki.frame-resume): its last message asks the slot asked now, so that slot is not asked
  again.

  A run that ends on an error — the provider's, or a stop asked for (`stop?`, (fn []) ->
  a stop or nil, asked before each request, and `*stop*`) — leaves the world stopped: its
  record's \"stopped\" says why (`stop-of`), its \"error\" the words, and it is not finished.
  `checkpoint` (fn [messages]), where given, is told the conversation each time a slot is
  done with, so that a run the server stops in the middle of can be taken up again.
  A slot a sub-frame or the program fills is filled by the loop itself, and the slots one
  template makes are asked, in per-slot mode, from the same settled state; `parallel` (1
  unless given) is how many requests the world and its parts may have at a time, those
  slots and the parts of one slot being asked side by side (`run-parts!`, `side-by-side`).
  `frozen` (the world's :frozen), slots whose proposals were applied: never patched, and a
  world with any is never switched.

  In `:per-slot? true` mode, each slot is asked from a self-contained `slot-messages`
  request; the shared prefix (system prompt, task data, stereotype) is stored once under
  `\"slot_prefix\"`, and each slot's own settled-state note, question, and turns are
  stored under `\"slot_traces\"` (avoiding repeating the document per slot), while
  `\"messages\"` keeps a flattened run archive (one system message plus each slot's
  question, assistant turns, and tool results)."
  [w {:keys [conn draft-conn max-steps on-first-call on-event messages stop? stop-before checkpoint per-slot? parallel]
      :or {max-steps 12 on-first-call (fn []) on-event (fn [_]) stop? (fn [] nil) checkpoint (fn [_]) per-slot? false parallel 1}
      :as opts}]
  (let [{:keys [task-text images record frozen]} w
        ;; Per-slot non-chat execution (facts#8c312a93, facts#0c788e10): when enabled
        ;; (`:per-slot? true` / `--per-slot`), each slot is asked as a self-contained
        ;; question over the shared cached prefix + settled frame state, discarding
        ;; earlier tool chatter while keeping per-slot traces in `slot_traces`.
        isolated? (boolean per-slot?)
        ;; what the frame and its parts share: the stop of one, the requests at a time, the
        ;; tools once made
        w         (if (:parent w)
                    w
                    (assoc w :halt (atom nil) :kits (or (:kits w) (atom {}))
                           :permits (when (> parallel 1) (java.util.concurrent.Semaphore. (int parallel)))))
        run-opts  (assoc opts :max-steps max-steps :on-event on-event :stop? stop? :parallel parallel)
        ;; (each step told with what the slot holds now, as staged: slot-holds)
        told!    (fn [w action slot-name extra]
                   (on-event (slot-event w action slot-name (merge {"holds" (slot-holds w action slot-name)} extra))))
        ;; (a slot the program fills is not asked, whatever conversation is taken up)
        asked    (atom (boolean (and (seq messages) (not (get @record "probed"))
                                     (not (some-> (next-slot (world-st w) @record) second parts/program-run?)))))
        _        (when (get @record "probed") (swap! record dissoc "probed"))
        ;; Full archived log of the run (one system message + every slot's turns) for
        ;; human inspection, checkpointing, and backward-compatible tooling.
        messages (atom (if (seq messages)
                         (vec messages)
                         (first-messages task-text (vec images) (render-stereotype (world-st w)) (or (opening-question w) ""))))
        first?   (atom true)
        ;; the slots the program filled since the conversation was last asked one
        since    (atom [])
        locked   (fn [f] (in-tree w (f)))
        ;; a switch in the last turn: the next slot is asked though it is the agenda's first
        resumed  (atom false)
        ask!     (fn [slot req-msgs archive answered]
                   (when-let [st (or (stop?) (*stop*) (some-> (:halt w) deref))]
                     (throw (ex-info (str "stopped: " (stop-text st)) {::stop st})))
                   (let [slot-name (get slot "name")
                         draft?    (boolean (and draft-conn (not (synthesis-slot? slot))))
                         use-conn  (if draft? draft-conn conn)
                         {:keys [message usage]}
                         (try (if-let [^java.util.concurrent.Semaphore p (:permits w)]
                                (do (.acquire p) (try (call-model use-conn @req-msgs (world-tools w)) (finally (.release p))))
                                (call-model use-conn @req-msgs (world-tools w)))
                              (finally (when (compare-and-set! first? true false) (on-first-call)) (answered)))]
                     (swap! req-msgs conj message)
                     (when (not= req-msgs archive) (swap! archive conj message))
                     (swap! record update "calls" conj
                            (cond-> (assoc usage "slot" slot-name)
                              draft-conn (assoc "tier" (if draft? "draft" "main"))))
                     message))
        ;; one slot asked until it is filled or given up; `batch?`: one of several asked side
        ;; by side, each a world map of its own that says which it answers (:asked)
        ask-slot! (fn [w i slot batch? answered]
            (let [slot-name (get slot "name")
                  q-text    (str (when-not isolated? (let [ns @since] (reset! since []) (filled-since w ns)))
                                 (slot-question w i slot))
                  ;; of several asked side by side, each keeps its turns together in the archive
                  archive   (if batch? (atom []) messages)
                  _         (when (or batch? (and (not @asked) (or (pos? i) @resumed)))
                              (swap! archive conj {"role" "user" "content" q-text}))
                  ;; In per-slot mode, each slot starts from a fresh frame-state prompt
                  ;; (shared cached prefix + settled fills + this slot's question) so
                  ;; earlier slots' tool chatter is never re-sent as chat history.
                  req-msgs  (if isolated?
                              (atom (slot-messages w i slot))
                              messages)
                  _         (when (and isolated? (nil? (:parent w)) (nil? (get @record "slot_prefix")))
                              (let [[sys usr] @req-msgs]
                                (swap! record assoc "slot_prefix"
                                       [sys (update usr "content" #(vec (drop-last 2 %)))])))
                  slot-trace (fn []
                               {"settled"  (render-settled-fills (or (:settled w) @record) (:instance w))
                                "question" q-text
                                "turns"    (vec (drop 2 @req-msgs))})
                  add-msg!  (fn [m]
                              (swap! req-msgs conj m)
                              (when (not= req-msgs archive) (swap! archive conj m)))]
              (reset! asked false)
              (reset! resumed false)
              (try
              (loop [step 1]
                (let [message (ask! slot req-msgs archive answered)
                      calls   (get message "tool_calls")
                      filled  (atom false)
                      switched (atom false)
                      fresh   (atom false)
                      ;; the images this turn asked to see, given after its tool results
                      seen    (atom [])]
                  (doseq [call calls
                          :let [called (tool-name call)
                                ;; a typed slot's own tool: fill_slot, of the slot it names
                                ;; (several made from one template share it: the one asked, where it is theirs)
                                own    (some #(when (= called (fill-tool-name (tool-prefix w) %)) (get % "name")) (cons slot (get (world-st w) "slots")))
                                name   (if own "fill_slot" called)
                                args   (cond-> (arguments call) own (assoc "slot" own))
                                result
                                (case name
                                  "fill_slot"
                                  (cond
                                    @switched (get @spec "switched_this_turn")
                                    @filled "error: this slot is filled already; the harness will ask the next one"
                                    :else
                                    (let [kept   (count (get-in @record (conj (pending-path w) "items")))
                                          {:keys [result filled? more?]} (fill-slot! w args step)]
                                      (when filled?
                                        (reset! filled true)
                                        (told! w "filled" slot-name nil))
                                      ;; (an item kept: the items this call added, as they will be staged)
                                      (when more? (reset! fresh true)
                                        (told! w "item" slot-name
                                               {"holds" (cond-> {"items" (items-shown slot (drop kept (get-in @record (conj (pending-path w) "items"))))}
                                                          (get slot "makes") (assoc "makes" (get slot "makes")))}))
                                      result))
                                  "patch_slot" (cond
                                                 batch? (get @spec "part_no_patch")
                                                 (contains? (set frozen) (str (get args "slot")))
                                                 (fill-in (get @spec "resume_frozen") {:slot (str (get args "slot"))})
                                                 :else
                                                 (let [{:keys [result patched?]} (patch-slot! w args step)]
                                                   (when patched? (told! w "patched" (str (get args "slot")) nil))
                                                   result))
                                  "excuse" (let [{:keys [result excused?]} (locked #(excuse! w args))]
                                             (when excused? (told! w "excused" (str (or (get args "slot") slot-name)) nil))
                                             result)
                                  ;; a switch re-points the frame: the slot asked now ends,
                                  ;; and the next is the new frame's, asked in this conversation
                                  "switch_frame" (cond
                                                   (or batch? (:parent w)) (get @spec "part_no_switch")
                                                   (seq frozen) (fill-in (get @spec "resume_frozen") {:slot "any"})
                                                   :else
                                                   (let [{:keys [result switched?]} (locked #(switch-world! w args))]
                                                     (when switched?
                                                       (reset! filled true) (reset! switched true) (reset! resumed true)
                                                       (told! w "switched" slot-name {"to" (get (world-st w) "ref")}))
                                                     result))
                                  (let [{:keys [result image]} (world-read! w name args {:images? (not (false? (:images conn)))
                                                                                         :slot slot-name})]
                                    (when image (swap! seen conj image))
                                    result))]]
                    (add-msg! {"role" "tool" "tool_call_id" (get call "id") "name" name "content" result}))
                  ;; a tool's answer carries text only (OpenAI's shape): the images follow it
                  (when (seq @seen)
                    (add-msg!
                     {"role" "user"
                      "content" (vec (mapcat (fn [[what url]]
                                               [{"type" "text" "text" (fill-in (get @spec "image_note") {:what what})}
                                                (image-part url)])
                                             @seen))}))
                  (cond
                    @filled (do (when isolated?
                                  (swap! record assoc-in ["slot_traces" slot-name] (slot-trace)))
                                (checkpoint @messages))
                    ;; an item recorded: the next has steps of its own
                    @fresh (recur 1)
                    (>= step max-steps) (do (give-up-slot! w max-steps step)
                                            (when isolated?
                                              (swap! record assoc-in ["slot_traces" slot-name] (slot-trace)))
                                            (checkpoint @messages))
                    :else
                    ;; reads go on unprompted; a turn that called nothing is reminded,
                    ;; and the last step is said
                    (let [last? (= step (dec max-steps))]
                      (when (or last? (empty? calls))
                        (add-msg!
                         {"role" "user"
                          "content" (say w (if last? "exhausted" "nag") {:name slot-name})}))
                      (recur (inc step))))))
                (finally (when batch? (swap! messages into @archive))))))]
    (try
      (loop []
        (when-let [[i slot] (next-slot (world-st w) @record)]
          (cond
            (and stop-before (stop-before slot)) (swap! record assoc "probed" true)

            (parts/program-run? slot)
            (let [n (get slot "name")]
              (reset! resumed true)
              (if (get slot "computed") (compute! w slot) (run-parts! w slot run-opts))
              (when (fill-of @record n) (swap! since conj n) (told! w "filled" n nil))
              (checkpoint @messages)
              (recur))

            ;; the slots one template makes that can be asked now, from one settled state
            (and isolated? (get slot "made_from"))
            (let [st    (world-st w)
                  rec   @record
                  done  (settled-slots rec)
                  these (filterv (fn [[_ s]] (and (= (get slot "made_from") (get s "made_from")) (not (done (get s "name")))
                                                  (every? done (deps-of s))))
                                 (map-indexed vector (agenda st)))]
              (reset! resumed true)
              (reset! asked false)
              (side-by-side w parallel these
                            (fn [[i s] signal] (ask-slot! (assoc w :asked (get s "name") :settled rec) i s true signal)))
              (recur))

            :else (do (ask-slot! w i slot false (fn [])) (recur)))))
      (catch Exception e
        ;; (stopped, not finished: why, and whether it passes)
        (let [st (stop-of e)]
          (some-> (:halt w) (compare-and-set! nil st))
          (swap! record assoc "error" (or (get st "error") (ex-message e) (str e)) "stopped" st))))
    (assoc (if (get @record "probed") @record (finish-world! w)) "messages" @messages)))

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

(defn critique-document
  "A promotion sent back with the operator's critique (the review item `ref`), as the
  generalizer that runs again reads it among its task's data: what to do with it, the
  item's question and detail, the operator's words and the proposal as filed
  (ticket:a189d573)."
  [ref]
  (let [it    (or (review/read-item ref) (fail "no review item " ref))
        promo (some-> (get it ":review/promotion") json/read-str)
        fact  (some-> (get it ":review/critique") second (str/replace #"^facts#" ""))
        _     (when-not (and promo fact)
                (fail ref " is not a promotion sent back with the operator's critique (frame promote --apply sends one back)"))
        answers (vec (get it ":review/answer"))
        i     (.indexOf ^java.util.List (mapv second answers) (str "facts#" fact))
        words (when (>= i 0) (:text (review/last-answer (assoc it ":review/answer" (subvec answers 0 (inc i))))))]
    (fill-in (get @spec "critique_document")
             {:ref (get it ":node/ref") :stereotype (get promo "stereotype")
              :question (get it ":review/question") :detail (str (get it ":review/detail"))
              :fact fact :critique (str words) :item (str (get promo "item")) :world (str (get promo "world"))
              :proposal (str/trim (with-out-str (json/pprint promo :escape-slash false :escape-unicode false)))})))

(defn doc-for
  "A document of the task's data, by ref or by a path under the knowledge base ->
  {:ref :text}. A document of raw/ that is not UTF-8 text is read in its extraction:
  the one in sources/ if there is one (never made again), else one `extract` makes now
  (wiki.extract/extract-raw!), unless `extract?` is false (`frame candidates`, which
  writes nothing: it is then named by the ref the extraction would have) -> {:ref the
  source's ref :raw the raw: ref :text the extraction's}. `log` is told what was
  extracted or found. A frame: ref is a frame of the graph (`db`, the snapshot unless
  given): a world's frame given as data (a generalizer's, which compares worlds:
  ticket:f15982e3) -> {:ref :frame true :text the frame as `frame show` prints it,
  through its pin}; its world's token may read it (`data-owns`). A review: ref is a
  promotion sent back with the operator's critique, given to the generalizer that runs
  again (ticket:a189d573) -> {:ref :review true :text `critique-document`}. A work's
  frame (frame:work-<id>, wiki.frame-work) is read as its parts' worlds read it: what the
  work is and what was planned so far (-> :work true). A document's ref with lines,
  `REF#lines=A-B`, is that part of it (wiki.frame-work/split cuts a long one so): the
  document read as it would be whole, then only those lines, under a line saying which
  they are -> the same map, its :ref the document's, with :part {:from :to :lines} and
  :given, the argument as it is given again."
  ([arg] (doc-for arg {}))
  ([arg {:keys [extract? log db] :or {extract? true log (fn [_])} :as opts}]
   (cond
     (str/starts-with? (str/trim (str arg)) "frame:")
     (let [ref (str/trim (str arg))
           db  (or db (snapshot))
           fr  (or (world-map db ref) (fail "no frame " ref " in the graph"))]
       ;; a work's frame (wiki.frame-work) is read as what its parts have planned so far
       (if-let [work ((requiring-resolve 'wiki.frame-work/work-map) db ref)]
         {:ref ref :frame true :work true :text ((requiring-resolve 'wiki.frame-work/document) work)}
         {:ref ref :frame true :text (str (render-frame fr) (parts-text db ref))}))

     (str/starts-with? (str/trim (str arg)) "review:")
     {:ref (str/trim (str arg)) :review true :text (critique-document (str/trim (str arg)))}

     ;; a part of a document, its lines (wiki.frame-work: `source:x.txt#lines=1-840`): the
     ;; document read as below, then cut to them — its ref the document's still
     ((requiring-resolve 'wiki.frame-work/parse-part) arg)
     (let [[base from to] ((requiring-resolve 'wiki.frame-work/parse-part) arg)
           {:keys [ref text] :as doc} (doc-for base opts)
           _    (when (or (:image doc) (:frame doc) (:review doc)) (fail arg ": only a document that is text has lines"))
           {part :text n :lines} ((requiring-resolve 'wiki.frame-work/part-text) text from to)]
       (assoc doc
              :given (str (or (:raw doc) ref) "#lines=" from "-" to)
              :part {:from from :to to :lines n}
              :text (str (fill-in (get @spec "data_part") {:ref ref :from from :to to :lines n}) part)))

     :else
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
         {:ref source :raw ref :text (text/read-text (:file x))}))))))

(defn- pretty [v] (with-out-str (json/pprint v)))

(defn summary-md
  "A world's record as Markdown, for the judge to read: `st` the stereotype its frame
  delegates to (after a switch, the one it switched to)."
  [st rec]
  (let [usage (get rec "calls")
        tot   (fn [k] (reduce + (map #(get % k 0) usage)))
        names (set (slot-names st))
        sws   (get rec "switches")]
    (str "# World " (get rec "world") " — " (get st "title") " (" (get st "id") " " (version st) ")\n\n"
         (when-let [p (get rec "pin")] (str (pin-text p) "\n\n"))
         (when-let [e (get rec "error")] (str "**Stopped by an error:** " e "\n\n"))
         (when-let [ss (seq (filter #(get % "to") sws))]
           (str "**Switched** from " (get (first ss) "from") ": the world found its frame does not fit, and went on in "
                (get st "ref") " (its prototype re-pointed; the fills below are the world's own).\n\n"))
         (count (filter #(names (get % "slot")) (get rec "fills"))) " of " (count (get st "slots")) " slots filled; "
         (count (get rec "reads")) " reads; " (count (get rec "scripts")) " scripts run; " (count usage) " requests: "
         (tot "prompt") " prompt tokens, of them " (tot "cache_read") " read from the cache and "
         (tot "cache_written") " written to it; " (tot "output") " output.\n"
         (when-let [open (seq (mandatory-open st (get rec "fills")))]
           (fill-in (get @spec "incomplete") {:slots (str/join ", " (map #(str "`" % "`") open))}))
         (when-let [vs (seq (filter #(#{"violated" "error"} (get % "outcome")) (get rec "validations")))]
           (str "\n## Checks that did not hold\n\n"
                (apply str (for [v vs]
                             (str "- " (get v "grade") ", " (or (get v "slot") "the frame") ": "
                                  (if (= "error" (get v "outcome")) (str (get v "name") " could not be run: " (get v "why")) (violation-text v))
                                  "\n")))))
         (when-let [vs (seq (filter #(= "excused" (get % "outcome")) (get rec "validations")))]
           (str "\n## Excused\n\n"
                (apply str (for [v vs]
                             (str "- " (get v "grade") ", " (or (get v "slot") "the frame") ": " (violation-text v)
                                  " — excused" (when-let [k (get v "excuse_kind")] (str " (" k ")")) ": " (get v "excuse") "\n")))))
         (when (seq sws)
           (str "\n## Switches\n\n"
                (apply str (for [{:strs [n from to via label why kept reopened orphaned]} sws]
                             (str n ". " from " -> " (or to "nowhere (no stereotype named, no pointer held: it went on in its frame)")
                                  (cond (nil? to) ", a candidate pointer"
                                        via (str ", by the difference pointer " via " (" label ")")
                                        :else ", named by the world: no pointer leads there, a candidate pointer")
                                  ": " why
                                  (when to (str "; kept " (names-text kept)
                                                "; reopened " (if (seq reopened) (names-text (map #(get % "slot") reopened)) "none")
                                                "; orphaned " (names-text orphaned)))
                                  "\n")))))
         (when-let [ps (seq (get rec "patches"))]
           (str "\n## Patched\n\n"
                (apply str (for [{:strs [slot n why superseded]} ps]
                             (str "- " slot " (patch " n "): " why "; it was (" (get superseded "status") "): "
                                  (let [v (get superseded "value")] (if (string? v) v (json/write-str v))) "\n")))))
         (when-let [{:strs [world why]} (get rec "carried_from")]
           (str "\n## Carried over\n\nThe world began with fills of " world (when why (str ", " why)) ": "
                (if-let [cs (seq (get rec "carried"))] (str/join ", " (map #(get % "slot") cs)) "none") ".\n"
                (apply str (for [{:strs [slot why]} (get rec "carry_refused")]
                             (str "- not carried, " slot ": " why "\n")))))
         (when (get rec "not_run")
           "\n**Not run:** no model was asked; the slots not carried over are open.\n")
         (when-let [rs (seq (get rec "refinements"))]
           (str "\n## Refinements proposed\n\n"
                (apply str (for [{:strs [to why]} rs] (str "- " to ": " why "\n")))))
         (when (seq (get rec "scripts"))
           (str "\n## Scripts run\n\n"
                (apply str (for [{:strs [slot script arguments description]} (get rec "scripts")]
                             (str "- " script " " (json/write-str arguments) " (slot " slot "): " description "\n")))))
         (apply str
                (for [{:strs [slot status basis value patched carried]} (get rec "fills")]
                  (str "\n## " slot " (" status (when-not (names slot) ", orphaned: a slot the frame lacks")
                       (when carried (str ", carried from " (get carried "world")))
                       (when patched (str ", patched " (if (= 1 patched) "once" (str patched " times")))) ")\n\n"
                       (when (seq basis) (str "Basis: " (str/join ", " basis) "\n\n"))
                       (if (string? value) value (str "```json\n" (pretty value) "```")) "\n")))
         (when-let [ps (seq (for [[sn subs] (sort-by key (get rec "subs")) [k sub] (sort-by key subs)] [sn k sub]))]
           (str "\n## Parts\n\n"
                (apply str (for [[sn k sub] ps]
                             (str "- " sn ", " k " (" (get sub "world") "): " (count (get sub "fills")) " slots filled"
                                  (when-not (true? (get sub "complete")) ", incomplete")
                                  (when-let [os (seq (get sub "open"))]
                                    (str "; open: " (str/join "; " (map #(str (get % "slot") " (" (get % "why") ")") os)))) "\n")))))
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
  "A world's frame as tx-data: an instance of `st` for the task, filled by `model` (and
  optionally `draft-model` for non-synthesis slots), pinned to the stereotype as it read
  it (`pin-of`, unless `pin` is given)."
  ([instance st id model] (instance-tx instance st id model (pin-of st) nil))
  ([instance st id model pin] (instance-tx instance st id model pin nil))
  ([instance st id model {:strs [commit version]} draft-model]
   [(ordered-map
     (remove (comp nil? second))
     [[":node/ref" instance] [":frame/kind" "instance"] [":frame/prototype" (lookup (get st "ref"))]
      [":frame/task" (lookup (str "task:" id))] [":frame/model" (str model)]
      [":frame/draft-model" (when (seq (str draft-model)) (str draft-model))]
      [":frame/title" (str (get st "title") " — a world's frame")]
      [":frame/pinned-to" commit] [":frame/pinned-version" version]])]))

(def ^:private world-files "The monitor a world's file is claimed under." (Object.))

(defn open-world
  "Open a world of stereotype `st` on a task: its task-id (from the task's text and
  data, `docs`), its file in the task's directory claimed (`world-file`), its frame
  `frame:task-<id>/<stem>`, its reading of `db` under the authority `authorize` gives
  for it ((fn [instance task-id data-refs]) -> wiki.cap/authority of its token), the task and its
  frame — pinned to the stereotype as it read it — laid over that reading, and its
  record begun. `model` is who fills it (a models.json id, or the agent elsewhere), and
  optional `draft-model` is recorded on `:frame/draft-model` when tiered.
  -> the world (see `run-world`), with :id :dir :stem :opening (the opening's tx-data)
  and :pin."
  [{:keys [st task docs model draft-model db authorize]}]
  (let [task-text (render-task task docs)
        id        (task-id task-text)
        dir       (io/file (scratch) "tasks" id)
        _         (.mkdirs dir)
        stem      (locking world-files
                    (let [stem (world-file dir st)]
                      (spit (io/file dir (str stem ".json")) "{}")
                      stem))
        instance  (str "frame:task-" id "/" stem)
        authority (authorize instance id (mapv :ref docs))
        rd        (reading (or db (snapshot)) (dissoc authority :id :narrow))
        pin       (pin-of st)
        opening   (into (task-tx id task docs) (instance-tx instance st id model pin draft-model))
        warnings  (transact! rd opening)]
    {:st st :proto (atom st) :task task :docs docs :task-text task-text :images (vec (keep :image docs))
     ;; how a part of it is given a capability of its own (`narrowed`), where the runner holds its token
     :narrow (:narrow authority)
     :id id :dir dir :stem stem :instance instance :reading rd :opening opening :pin pin :model model :draft-model draft-model
     :record (atom (cond-> {"world" (get st "id") "fills" [] "open" [] "reads" [] "saw" [] "scripts" []
                            "calls" [] "staged" [] "instance" instance "token_id" (:id authority)
                            "pin" (if (get pin "commit") (assoc pin "reading" "pin")
                                      (assoc pin "reading" "live" "why" uncommitted))}
                     (seq (str draft-model)) (assoc "draft_model" (str draft-model))
                     (seq warnings) (assoc "warnings" warnings)))}))

(defn file-world!
  "File a world's log under its task's directory: the task (once), the record `rec` as
  JSON (its conversation's images left out) and as Markdown for the judge, under the
  stereotype its frame delegates to now (`world-st`)."
  [{:keys [dir stem task docs model] :as w} rec]
  (let [st (world-st w)]
  (when-not (.exists (io/file dir "task.json"))
    (spit (io/file dir "task.json")
          (with-out-str (json/pprint {"task" (.getName ^java.io.File dir) "text" task "data" (mapv :ref docs)
                                      ;; each as `doc-for` is given it again (frame refine): a raw document by its raw: ref
                                      ;; (a part of one, by its lines: wiki.frame-work)
                                      "docs" (mapv #(or (:given %) (:raw %) (:ref %)) docs)}))))
  (text/spit-whole! (io/file dir (str stem ".json"))
                    (with-out-str (json/pprint (assoc (cond-> rec (get rec "messages") (update "messages" without-images))
                                                      "task" (.getName ^java.io.File dir) "model" model
                                                      "stereotype" {"ref" (get st "ref") "version" (version st)
                                                                    "changed_in" (get st "changed_in")}))))
  (text/spit-whole! (io/file dir (str stem ".md")) (summary-md st rec))))

(defn checkpoint!
  "A world's log filed as it stands in the middle of its run (`file-world!`): its record so
  far, its conversation `messages`, the tx-data it opened with (\"opening\": staged with what
  it staged so far when a resume finds it not staged) and \"running\" with this process's
  id — a log that says running whose process has gone is of a world the server stopped."
  [w messages]
  (try
    (in-tree w
    (file-world! w (assoc @(:record w) "messages" messages "running" true "pid" (cleanups/pid)
                          "opening" (:opening w))))
    (catch Exception e
      (binding [*out* *err*] (println (str "world " (:instance w) ": its checkpoint not filed — " (ex-message e)))))))

(defn run-task
  "Run one world of stereotype `st` on a task: one frame tried. Worlds of other
  frames on the same task are other runs (the operator's decision: a task is not
  committed to one frame too early), filed beside it. The world fills its frame in a
  reading of `db` (the snapshot unless given), under a capability of its own
  (`world-token`: `token`, the runner's, narrowed — else one minted; `base`, what the
  request the runner holds the token for says of itself in every check — its :endpoint,
  where the token is a paired device's, which a narrowed token still names (ticket:51aba31c),
  as wiki.cap/authority takes it); when it ends the
  task, the frame and its fills are staged (unless `stage?` is false). `carry`, another
  world of the task ({:instance :record :why}), has its fills carried over before the
  world is asked anything (`carry-over!`). With no `conn` no model is asked: the world
  is begun (its carried fills), ended where it stands and filed, its other slots open
  (\"not_run\"). `on-event` is told the world has begun ({\"type\" \"world\"}) and each
  step it takes (run-world's). `around-fill` is put around each fill it makes
  (`fill-slot!`). -> {:dir :id :stem :world :instance :st}, :st the
  stereotype its frame delegates to at its end (another than `st` where it switched).

  Its log is filed as it goes, a checkpoint each time a slot is done with (`checkpoint!`:
  the record so far, its conversation, \"running\" and this process), so that a world the
  server stopped in the middle of is stopped, not lost, and can be resumed
  (wiki.frame-resume). `stop?` is run-world's."
  [{:keys [conn draft-conn model draft-model st task docs max-steps on-first-call db stage? token base carry on-event stop? stop-before around-fill per-slot? parallel]
    :or {max-steps 12 on-first-call (fn []) stage? true on-event (fn [_]) stop? (fn [] nil) per-slot? false parallel 1}}]
  ;; the knowledge base's plugins, whose scripts a frame may name, before it is offered any
  (plugin/ensure-loaded!)
  (let [w   (cond-> (open-world {:st st :task task :docs docs :model model :draft-model draft-model :db db
                                 :authorize (fn [instance id data]
                                              (let [t (world-token token instance id data)]
                                                (assoc (cap/authority t base) :narrow (token-narrower t base))))})
              around-fill (assoc :around-fill around-fill))
        _   (on-event {"type" "world" "world" (:stem w) "instance" (:instance w) "stereotype" (get st "ref")
                       "text" (str "world " (:stem w) " begun, of " (get st "ref"))})
        _   (when carry (carry-over! w carry))
        rec (if conn
              (run-world w {:conn conn :draft-conn draft-conn :max-steps max-steps :on-first-call on-first-call
                            :on-event on-event :stop? stop? :stop-before stop-before :per-slot? per-slot? :parallel parallel
                            :checkpoint #(checkpoint! w %)})
              (do (on-first-call) (assoc (finish-world! w) "not_run" true)))]
    (if (get rec "probed")
      ;; A probed world is checkpointed as running (with its pid and opening tx-data),
      ;; never marked stopped while live — so the resume UI never offers an in-flight
      ;; probe, while a mid-probe server crash is detected by dead pid and resumed
      ;; cleanly (including staging its opening statements).
      (checkpoint! w (get rec "messages"))
      (do (when stage? (stage/add! (into (:opening w) (get rec "staged"))))
          (file-world! w rec)))
    (cond-> {:dir (:dir w) :id (:id w) :stem (:stem w) :world rec :instance (:instance w) :st (world-st w)}
      (get rec "probed") (assoc :w w))))

(defn finalize-probed!
  "Finish, stage, and file a probed world: when `conn` is supplied, resume and complete
  the winning probed world; otherwise record the losing world with its probe-loss reason
  (so it reads as \"lost at probe\", not as a failed or resumable world)."
  [{:keys [w world]} {:keys [conn draft-conn max-steps on-event stop? stage? per-slot? parallel lost-to]
                      :or {parallel 1 max-steps 12 on-event (fn [_]) stop? (fn [] nil) stage? true per-slot? false}}]
  (let [rec (if conn
              (do (swap! (:record w) dissoc "stopped")
                  (run-world w {:conn conn :draft-conn draft-conn :max-steps max-steps :on-event on-event
                                :messages (get world "messages") :stop? stop? :per-slot? per-slot? :parallel parallel
                                :checkpoint #(checkpoint! w %)}))
              (-> (finish-world! w)
                  (assoc "messages" (get world "messages")
                         "probe_lost" true
                         "stopped" {"kind" "probe" "passes" "no"
                                    "error" (if lost-to
                                              (str "lost at probe: " lost-to " was chosen to complete synthesis")
                                              "stopped at probe")})))]
    (when stage? (stage/add! (into (:opening w) (get rec "staged"))))
    (file-world! w rec)
    {:dir (:dir w) :id (:id w) :stem (:stem w) :world rec :instance (:instance w) :st (world-st w)}))

;; ------------------------------------------------------- a refinement taken up
;;
;; A world that fits proposes the refinements whose condition holds over its fills
;; (:frame/refinement); nothing takes one up by itself. `frame refine WORLD TO` does, for
;; the operator or the session (SEM-15): a world of the more specific stereotype, on the
;; same task, pinned at its version now, begun with the world's fills carried over
;; (`carry-over!`), staged; and the world refined marked :frame/refined-to the new one.
;; The spec says "in the same world", and a switch now is (`switch-world!`); a refinement
;; is taken up after the world has ended, by a command with no world in memory to go on
;; in, so it is still a new world of the task that the old one names. Without a model nothing is asked: the new world is begun and filed,
;; its other slots open. With one (--model) it is run, as `frame run` runs a world.

(defn world-log
  "A world's log and its task's, as the harness filed them: frame:task-<id>/<stem> ->
  [id record task]."
  [ref]
  (let [[_ id stem] (or (re-matches #"frame:task-([^/\s]+)/([^/\s]+)" ref)
                        (fail "not a world's frame: " ref " (frame:task-<id>/<stem>)"))
        f (io/file (scratch) "tasks" id (str stem ".json"))
        t (io/file (scratch) "tasks" id "task.json")]
    (when-not (.isFile f) (fail "no log of " ref " under " (.getPath (io/file (scratch) "tasks" id))))
    (when-not (.isFile t) (fail "no task.json beside " ref "'s log"))
    [id (json/read-str (slurp f)) (json/read-str (slurp t))]))

(defn refine-world
  "Take up the refinement of world `world` (its frame's ref) to stereotype `to`: the link
  of its stereotype to `to` must hold over its fills in `db` (the snapshot unless given)
  now, and the world must not have been refined before (one that switched is refined
  from the stereotype it switched to, its prototype now). A world of `to` on
  the world's task (read again from the task's log: its text and documents, which must
  make the same task), begun with the world's fills carried over, run with `conn` where
  given (`model` its name) and else only begun; staged unless `stage?` is false, with the
  mark on the world refined (:frame/refined-to). -> run-task's result with :link and
  :mark (that mark's tx-data)."
  [{:keys [world to conn model max-steps db token base stage?] :or {max-steps 12 stage? true}}]
  (let [db     (or db (snapshot))
        world  (str/trim (str world))
        e      (some->> (d/entid db [:node/ref world]) (d/entity db))
        _      (when-not (and e (= "instance" (:frame/kind e))) (fail "no world's frame " world " in the graph"))
        _      (when-let [r (:frame/refined-to e)] (fail world " was refined already, to " (:node/ref r)))
        _      (when (:frame/complaint e) (fail world " switched and ended (before switches were made in place): it is not refined"))
        proto  (or (some-> e :frame/prototype :node/ref) (fail world " names no stereotype"))
        old-st (or (frame-map db proto) (fail "no stereotype " proto " in the graph"))
        to-ref (frame-ref (id-of (str/trim (str to))))
        held   (holding-links db world old-st "refines")
        link   (first (filter #(= to-ref (get % "to")) held))
        _      (when-not link
                 (fail "no refinement link of " proto " to " to-ref " holds over " world "'s fills"
                       (if (seq held) (str " (those that hold: " (str/join ", " (map #(get % "to") held)) ")") " (none holds)")))
        st     (stereotype db to-ref)
        [id rec task] (world-log world)
        text   (get task "text")
        docs   (mapv #(doc-for % {:db db}) (or (get task "docs") (get task "data") []))
        _      (when-not (= id (task-id (render-task text docs)))
                 (fail "the task's documents read differently now than when " world " was run: its refinement would be another task"))
        r      (run-task {:conn conn :model (or model "none") :st st :task text :docs docs :db db
                          :max-steps max-steps :token token :base base :stage? stage?
                          :carry {:instance world :record rec
                                  :why (str "which this frame refines (" (get link "why") ")")}})
        mark   [(array-map ":node/ref" world ":frame/refined-to" (lookup (:instance r)))]]
    (when stage? (stage/add! mark))
    (assoc r :link link :mark mark)))

;; --------------------------------------------------------------- orchestrator

(defn ask-json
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
  "Which world's frame to apply: ranked by the fixed order (JDG-2), the orchestrator's
  model choosing among those tied at the top and writing the reasons
  (wiki.frame-judge/judge). -> {:choice stem :why text :runner-up stem-or-nil :ranking
  :summaries :overruled}."
  [opts]
  ((requiring-resolve 'wiki.frame-judge/judge) opts))

(def printed-kinds
  "The kinds of orchestrator event the command line prints, a line each: the pick, each
  world done, the choice."
  #{"pick" "world-done" "chosen"})

(defn printed-event
  "An orchestrator's `on-event` that gives `log` the line of each event the command line
  prints (`printed-kinds`), and passes over the rest."
  [log]
  (fn [ev] (when (printed-kinds (get ev "type")) (log (get ev "text")))))

(declare judgeable? world-done-event no-world-to-judge choose!)

(defn orchestrate
  "Pick the frames for a task, run a world of each, judge them: the orchestrator's
  model (`conn`) picks and judges, the worlds ask `world-conn`. The first world
  starts alone and the others once its first request is answered. The judgment is
  filed beside the worlds. Given `start` (stereotype ids), those are the first worlds and
  nothing is picked: each must be a candidate (an entry stereotype whose gates pass) —
  as a test of a switch, a world started where it does not fit. A world that switches
  goes on in the stereotype it switched to (`switch-world!`): no other world is started
  for it, and it is judged as a world of its final stereotype. Each thing done is an
  event (a map: \"type\", \"text\" a line saying it, and what it names) given to
  `on-event`: the pick (\"pick\": \"frames\", \"why\"), each world begun (\"world\") and each
  step it takes (\"slot\": run-world's), each world done (\"world-done\": \"filled\" of
  \"slots\"), the judge's choice (\"chosen\": \"choice\", \"ref\", \"why\"). Without one, the
  lines the command line prints (`printed-event`) are given to `log`. `token` is the
  capability the worlds' are narrowed from (run-task's). -> {:dir :id :choice stem :ref ... }.

  Only a world that finished complete is judged (ticket:408609db): one stopped (`stop-of`) or
  incomplete is never chosen. A world stopped by a refusal that will not pass soon
  (`halts-run?`) stops every other world of the run at its next request. Where no world is
  left to judge, the run stops: -> {:dir :id :stopped (the stop, with the worlds' states)
  :runs} and no choice (\"stopped\", an event, says so)."
  [{:keys [conn draft-conn model draft-model world-conn world-model task docs n max-steps log db start on-event token base probe? per-slot? parallel]
    :or {n 3 max-steps 12 log (fn [_]) per-slot? false parallel 1}}]
  (plugin/ensure-loaded!)
  (let [emit!      (or on-event (printed-event log))
        db         (or db (snapshot))
        brief-text (render-task-brief task docs)
        orch-conn  (or draft-conn conn)
        candidates (filterv #(:applies? (applies % task docs)) (if (seq start) (named-stereotypes db) (entry-stereotypes db)))
        _          (when (empty? candidates) (fail "no stereotype's gates pass for this task (see frame candidates)"))
        {:keys [frames] picked-why :why}
        (if (seq start)
          (let [by-id (into {} (map (juxt #(get % "id") identity)) candidates)]
            (when-let [no (seq (remove by-id (map id-of start)))]
              (fail "not a candidate for this task (neither an entry stereotype nor one on trial, or its gates fail): " (str/join ", " no)))
            {:frames (mapv (comp by-id id-of) (distinct start)) :why "named by --frame, not picked"})
          (pick {:conn orch-conn :task-text brief-text :candidates candidates :n n}))
        _          (emit! {"type" "pick" "frames" (mapv #(get % "id") frames) "why" picked-why
                               "text" (str "picked " (str/join ", " (map #(get % "id") frames)) ": " picked-why)})
        probing?   (boolean (and probe? (> (count frames) 1)))
        ;; (a stop that ends the whole run: the first world refused for good stops the rest)
        halt       (atom nil)
        go         (fn [st on-first]
                     (future (let [r   (run-task (cond-> {:conn world-conn :draft-conn draft-conn :model world-model
                                                          :draft-model draft-model
                                                          :st st :task task :docs docs
                                                          :max-steps max-steps :on-first-call on-first :db db
                                                          :on-event emit! :token token :base base :stop? #(deref halt)
                                                          :per-slot? per-slot? :parallel parallel}
                                                   probing? (assoc :stop-before synthesis-slot?)))
                                   fin (or (:st r) st)
                                   stop (get-in r [:world "stopped"])
                                   _    (when (and stop (halts-run? stop) (not= "run" (get stop "by")))
                                          (compare-and-set! halt nil (assoc stop "by" "run" "world" (:instance r))))
                                   filled (count (filter (set (slot-names fin)) (map #(get % "slot") (get-in r [:world "fills"]))))]
                               (when-not (get-in r [:world "probed"])
                                 (emit! (world-done-event r fin filled)))
                               (assoc r :st fin))))
        warm       (promise)
        first-w    (go (first frames) #(deliver warm true))
        _          (deref warm)
        ;; a world that switched went on in the stereotype it switched to: it is a world
        ;; of that one now, and no other world is started for it (ticket:5ab01786)
        raw-runs   (into [@first-w] (map deref (doall (for [st (rest frames)] (go st (fn []))))))
        [runs probe-verdict]
        (if (and probing? (some #(get-in % [:world "probed"]) raw-runs))
          (let [live (filterv #(nil? (get-in % [:world "stopped"])) raw-runs)]
            (if (empty? live)
              [(mapv #(if (:w %) (finalize-probed! % {}) %) raw-runs) nil]
              (let [;; Scope probe judging to the diagnostic slots the probe stage was
                    ;; allowed to fill, so stereotypes with more main-tier synthesis slots
                    ;; are not penalized by their shape.
                    probe-st (fn [st] (update st "slots" #(vec (remove synthesis-slot? %))))
                    v        (judge {:conn orch-conn :task-text brief-text
                                     :worlds (for [r live] {:stem (:stem r) :st (probe-st (:st r)) :world (:world r)})})
                    winner (:choice v)
                    done-runs
                    (mapv (fn [r]
                            (if-not (:w r)
                              r
                              (let [done (if (= (:stem r) winner)
                                           (finalize-probed! r {:conn world-conn :draft-conn draft-conn
                                                                :max-steps max-steps :on-event emit!
                                                                :stop? #(deref halt) :per-slot? per-slot? :parallel parallel})
                                           (finalize-probed! r {:lost-to winner}))
                                    fin  (:st done)
                                    filled (count (filter (set (slot-names fin))
                                                          (map #(get % "slot") (get-in done [:world "fills"]))))]
                                (emit! (world-done-event done fin filled))
                                done)))
                          raw-runs)]
                [done-runs v])))
          [raw-runs nil])
        id         (:id (first runs))
        dir        (:dir (first runs))]
    (if-let [stopped (no-world-to-judge runs @halt)]
      (do (emit! {"type" "stopped" "task" id "stopped" stopped "text" (str "stopped: " (get stopped "why"))})
          {:dir dir :id id :stopped stopped :picked frames :runs runs})
      ;; (a stop that halted the run is passed on: what follows asks nothing of that provider)
      (cond-> (choose! {:conn orch-conn :model model :world-model world-model :task-text brief-text :frames frames :picked-why picked-why
                        :runs (filterv judgeable? runs) :all runs :id id :dir dir :emit! emit!
                        :probe-verdict probe-verdict})
        @halt (assoc :halt @halt)))))

(defn judgeable?
  "May a world's run (run-task's) be judged: it finished, complete — neither stopped nor
  with a mandatory slot open (ticket:408609db)."
  [r]
  (and (nil? (get-in r [:world "stopped"])) (true? (get-in r [:world "complete"]))))

(defn world-done-event
  "The event a world's end is told with: how much it filled, and whether it stopped (and
  why) or is incomplete."
  [r fin filled]
  (let [stop (get-in r [:world "stopped"])]
    {"type" "world-done" "world" (:stem r) "instance" (:instance r) "stereotype" (get fin "ref")
     "filled" filled "slots" (count (get fin "slots"))
     "state" (cond stop "stopped" (true? (get-in r [:world "complete"])) "complete" :else "incomplete")
     "text" (str "world " (:stem r) ": "
                 (when-let [sw (seq (filter #(get % "to") (get-in r [:world "switches"])))]
                   (str "switched " (str/join ", then " (map #(str (get % "from") " -> " (get % "to")) sw)) "; "))
                 filled "/" (count (get fin "slots")) " filled"
                 (if stop
                   (str "; stopped, " (stop-text stop)
                        (when-let [o (seq (get-in r [:world "mandatory_open"]))]
                          (str "; still open, mandatory: " (str/join ", " o))))
                   (str (when-let [o (seq (get-in r [:world "mandatory_open"]))]
                          (str "; incomplete: mandatory " (str/join ", " o) " open"))
                        (when-let [e (get-in r [:world "error"])] (str "; error: " e)))))}))

(defn ordered
  "The map `m` in its order with the keys and values `kvs` after it (a key of `m` among
  them takes the new value, in its new place), as an array map of any size: what pyjson
  writes in order. A stop is six keys and more are said of it as it goes up; assoc or merge
  past eight makes a hash map, which pyjson refuses (the Summa's resume; ticket:0c0ebf86)."
  [m & kvs]
  (apply array-map (concat (mapcat identity (apply dissoc m (take-nth 2 kvs))) kvs)))

(defn no-world-to-judge
  "Where no world of `runs` may be judged (`judgeable?`), the stop of the run: why, and each
  world's state -> a stop, or nil where one may be. `halt` the stop that ended the run."
  [runs halt]
  (when-not (some judgeable? runs)
    (let [stopped (filter #(get-in % [:world "stopped"]) runs)
          first-stop (or halt (get-in (first stopped) [:world "stopped"]))]
      (into (array-map)
            (remove (comp nil? second))
            [["kind" (if first-stop (get first-stop "kind" "provider") "incomplete")]
             ["error" (get first-stop "error")]
             ["passes" (if first-stop (get first-stop "passes") "now")]
             ["until" (get first-stop "until")]
             ["at" (or (get first-stop "at") (now-text))]
             ["stage" "worlds"]
             ["why" (if first-stop
                      (stop-text first-stop)
                      (str "no world finished complete: "
                           (str/join "; " (for [r runs] (str (:stem r) " left mandatory " (str/join ", " (get-in r [:world "mandatory_open"])) " open")))))]
             ["worlds" (vec (for [r runs]
                              (array-map "instance" (:instance r)
                                         "state" (cond (get-in r [:world "stopped"]) "stopped"
                                                       (true? (get-in r [:world "complete"])) "complete" :else "incomplete"))))]]))))

(defn choose!
  "Judge the worlds `runs` (those that may be: `judgeable?`) and file the judgment: the
  verdicts staged on each world's frame, the judgment beside the worlds' logs, the choice
  told (\"chosen\"). `all`, every world of the run, is named in the judgment's file. When
  `probe-verdict` is given (two-stage probe mode already judged the candidates and only
  the winner completed synthesis), it is reused without asking the judge model a second
  time, with the winner's final summary frame updated.
  -> {:dir :id :choice :ref :picked :verdict}."
  [{:keys [conn model world-model task-text frames picked-why runs all id dir emit! probe-verdict]}]
  (let [all        (or all runs)
        verdict    (if (and probe-verdict (= 1 (count runs)) (= (:choice probe-verdict) (:stem (first runs))))
                     (let [rec-sum  (requiring-resolve 'wiki.frame-judge/record-summary)
                           rank-w   (requiring-resolve 'wiki.frame-judge/rank-worlds)
                           summaries (into {} (for [r all] [(:stem r) (rec-sum (:st r) (:world r))]))
                           ranking   (rank-w (for [r all] {:stem (:stem r) :summary (summaries (:stem r))}))]
                       (assoc probe-verdict
                              :summaries summaries
                              :ranking ranking
                              :why (str "chosen at probe (" (:why probe-verdict) ") and completed synthesis")))
                     (judge {:conn conn :task-text task-text
                             :worlds (for [r runs] {:stem (:stem r) :st (:st r) :world (:world r)})}))
        chosen     (first (filter #(= (:choice verdict) (:stem %)) runs))
        ref        (:instance chosen)
        scored     (if probe-verdict all runs)]
    ;; the verdicts are facts about the worlds' frames, staged beside them, each with
    ;; the summary frame it was ranked by (`frame judge TASK` ranks them again)
    (stage/add! ((requiring-resolve 'wiki.frame-judge/verdict-tx)
                 (for [r scored] {:stem (:stem r) :instance (:instance r)}) verdict))
    (spit (io/file dir (str "judgment-" (:choice verdict) ".json"))
          (with-out-str (json/pprint {"task" id "orchestrator" model "world_model" world-model
                                      "picked" (mapv #(get % "id") frames) "picked_why" picked-why
                                      "switched" (into {} (for [r all :let [to (get (:st r) "ref")]
                                                                :when (seq (filter #(get % "to") (get-in r [:world "switches"])))]
                                                            [(:stem r) to]))
                                      "worlds" (mapv :stem all) "choice" (:choice verdict)
                                      "why" (:why verdict) "runner_up" (:runner-up verdict)
                                      "overruled" (:overruled verdict)
                                      "ranking" ((requiring-resolve 'wiki.frame-judge/ranking-json) (:ranking verdict))})))
    (emit! {"type" "chosen" "choice" (:choice verdict) "ref" ref "why" (:why verdict) "task" id
            "text" (str "chose " (:choice verdict) ": " (:why verdict) " (its log: "
                        (.getPath (io/file "scratch" "frames" "tasks" id (str (:choice verdict) ".md"))) ")")})
    {:dir dir :id id :choice (:choice verdict) :ref ref :picked frames :verdict verdict}))

(defn connection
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

;; ---------------------------------------------------------------- the workers
;;
;; The workers are cleanup stereotypes (ticket:2e328aca; spec 8.1 refined by the phases,
;; facts#afebb807), and what they find is a health check (wiki.graph.checks:
;; worlds-to-retire, failing-validators) or a review item, never a change to a
;; stereotype. The pruner retires: a retirement is a fact, :frame/retired, staged here
;; and committed by `stage commit`; nothing is deleted, the worlds' logs stay, and a
;; listing leaves a retired world out by default.

(defn retired?
  "Is the world's frame `ref` retired?"
  [db ref]
  (true? (some-> (d/entid db [:node/ref ref]) (->> (d/entity db)) :frame/retired)))

(defn retire-candidates
  "The worlds to retire whose task is `older-than` days older than `today` (\"YYYY-MM-DD\",
  the clock's unless given): the health check's query (checks/retirable-query) at that
  cutoff -> [{:world :task :date}]."
  [db {:keys [older-than today] :or {older-than checks/retire-days}}]
  (let [today (or today (str (LocalDate/now)))]
    (checks/retirable db (or (checks/days-before today older-than) (fail "not a date: " today)))))

(defn retire-tx
  "The retirements of `candidates` as tx-data: :frame/retired true on each world's frame."
  [candidates]
  (mapv (fn [{:keys [world]}] (array-map ":node/ref" world ":frame/retired" true)) candidates))

(defn task-worlds
  "The worlds of the task `task-ref`, by ref, each {\"ref\" \"stereotype\" \"verdict\"
  \"applied\" \"retired\"}; a retired one only when `retired?`."
  [db task-ref {:keys [retired?]}]
  (vec (for [[w] (sort (d/q '[:find ?r :in $ ?t :where [?te :node/ref ?t] [?w :frame/task ?te] [?w :node/ref ?r]] db task-ref))
             :let [e (d/entity db [:node/ref w])]
             :when (or retired? (not (true? (:frame/retired e))))]
         (into (sorted-map) (remove (comp nil? second))
               {"ref" w "stereotype" (some-> e :frame/prototype :node/ref) "verdict" (:frame/verdict e)
                "applied" (some? (:frame/applied e)) "retired" (when (true? (:frame/retired e)) true)}))))

(defn render-task-worlds
  "A task as `frame show task:<id>` prints it: its text, then its worlds."
  [db task-ref {:keys [retired?] :as opts}]
  (let [t      (d/entity db [:node/ref task-ref])
        shown  (task-worlds db task-ref opts)
        hidden (- (count (task-worlds db task-ref {:retired? true})) (count shown))]
    (str "# " task-ref "\n\n" (:task/text t) "\n\n## Worlds\n\n"
         (if (seq shown)
           (apply str (for [{:strs [ref stereotype verdict applied retired]} shown]
                        (str "- " ref " (" (or stereotype "no stereotype") "): " (or verdict "not judged")
                             (when applied ", applied") (when retired ", retired") "\n")))
           "none\n")
         (when (and (pos? hidden) (not retired?))
           (str "\n" hidden " retired world(s) left out (--retired shows them).\n")))))

;; ------------------------------------------------------------------- the CLI

(defn render-frame
  "A frame as `frame show` prints it: a stereotype as a world reads it; an instance
  slot by slot, each its own filler or what it inherits and from where."
  [fr]
  (if (= "stereotype" (get fr "kind"))
    (render-stereotype fr)
    (str "# " (get fr "ref") " — " (get fr "title") "\n\n"
         "An instance of " (get fr "prototype")
         (when-let [m (get fr "model")]
           (str ", filled by " m
                (when-let [dm (get fr "draft_model")] (str " (draft model: " dm ")"))))
         (when-let [{:strs [file commit]} (get fr "changed_in")]
           (str "; last changed by " file (when commit (str " at " (subs commit 0 (min 8 (count commit)))))))
         ".\n"
         (when-let [ss (seq (get fr "switches"))]
           (apply str "\n" (for [{:strs [n from to via why]} ss]
                              (str "Switch " n ": " (if to (str "from " from " to " to) (str "a complaint of " from ", which led nowhere"))
                                   (cond (nil? to) "" via (str " (by " via ")") :else " (a candidate pointer)")
                                   " — " why "\n"))))
         (when-let [open (seq (mandatory-open fr))]
           (str "\n" (fill-in (get @spec "incomplete") {:slots (str/join ", " (map #(str "`" % "`") open))})))
         (when-let [p (get fr "pin")] (str "\n" (pin-text p) "\n"))
         (apply str
                (for [{:strs [name value status default from mandatory orphaned retired] :as slot} (get fr "slots")]
                  (str "\n## " name (when (true? mandatory) (get @spec "slot_mandatory")) (after-text slot)
                       (cond value (str " (" (or status "filled") (when orphaned ", orphaned: a slot of a frame it switched from") ")\n\n" value)
                             default (str " (inherited from " from ")\n\n" default)
                             retired " (retired: the list it was made from no longer has its item)\n"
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
    ["show"        {:doc "print a frame: a stereotype as a world reads it, an instance with what it fills and inherits; of a task (task:<id>), its worlds, a retired one left out"
                    :positionals [{:name "FRAME" :required true :doc "a stereotype id, a frame: ref, or a task: ref"}]
                    :options [{:long "--retired" :key :retired :doc "of a task: list its retired worlds too"}]}]
    ["retire"      {:doc "the pruner: the unchosen worlds of tasks judged or applied, whose task is older than DAYS, retired — :frame/retired true staged for stage commit, nothing deleted (their logs under scratch/frames/ stay). A dry run unless --stage"
                    :positionals []
                    :options [{:long "--older-than" :key :older-than :arg "DAYS" :type :long :default 30 :doc "how old a task is, in days, before its unchosen worlds are retired"}
                              {:long "--stage" :key :stage :doc "stage the retirements (without it, list what would be retired)"}]}]
    ["import"      {:doc "stage a stereotype written as JSON, or proposal prototypes ({\"proposals\": [...]}, as libs/wiki/resources/wiki/frame-proposals.json ships them), as a transaction (stage commit files it)"
                    :positionals [{:name "FILE" :required true}] :options []}]
    ["candidates"  {:doc "the stereotypes that might suit a task: each with its words on when it applies and how its gates come out"
                    :positionals [{:name "TASK" :required true :doc "what the task is, in words"}]
                    :options [{:long "--data" :key :data :arg "DOC" :repeat true :doc "a document the task is about (repeatable)"}]}]
    ["orchestrate" {:doc "pick the frames for a task, run a world of each, judge them; prints the chosen world's frame"
                    :positionals [{:name "TASK" :required true :doc "what the task is, in words"}]
                    :options [{:long "--model" :key :model :arg "ID" :doc "the orchestrator's model, which picks and judges (a models.json id); required"}
                              {:long "--world-model" :key :world-model :arg "ID" :doc "the model the worlds ask (the orchestrator's unless given)"}
                              {:long "--draft-model" :key :draft-model :arg "ID" :doc "fast/cheap model for pick, tie-breaking judge, and non-synthesis slots (a models.json id; recorded on :frame/draft-model)"}
                              {:long "--probe" :key :probe :doc "two-stage trial dives when trying multiple frames: run only diagnostic slots first, judge early, and finish synthesis slots only on the winner"}
                              {:long "--per-slot" :key :per-slot :doc "non-chat per-slot Q&A mode: ask each slot from the shared cached prefix plus settled frame state, discarding earlier slots' tool chatter"}
                              {:long "--parallel" :key :parallel :arg "K" :type :long :default 1 :doc "how many requests a world may have at a time: the slots made from one list, and the frames that are parts of one slot, are asked side by side"}
                              {:long "--data" :key :data :arg "DOC" :repeat true :doc "a document the task is about (repeatable)"}
                              {:long "--frames" :key :frames :arg "N" :type :long :default 3 :doc "how many frames to try at most"}
                              {:long "--frame" :key :frame :arg "ID" :repeat true :doc "start a world of this stereotype instead of picking (repeatable; each must pass its gates): a world that finds it does not fit switches in place and goes on in the stereotype it switches to"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]
    ["run"         {:doc "one world: fill stereotype ID for the task described; its frame is staged beside the task's other worlds"
                    :positionals [{:name "STEREOTYPE" :required true :doc "the frame to try (a stereotype id)"}
                                  {:name "TASK" :required true :doc "what the task is, in words"}]
                    :options [{:long "--model" :key :model :arg "ID" :doc "the model the world asks (a models.json id); required"}
                              {:long "--draft-model" :key :draft-model :arg "ID" :doc "fast/cheap model for non-synthesis slots (metadata, triage, discovery)"}
                              {:long "--per-slot" :key :per-slot :doc "non-chat per-slot Q&A mode: ask each slot from the shared cached prefix plus settled frame state, discarding earlier slots' tool chatter"}
                              {:long "--parallel" :key :parallel :arg "K" :type :long :default 1 :doc "how many requests a world may have at a time: the slots made from one list, and the frames that are parts of one slot, are asked side by side"}
                              {:long "--data" :key :data :arg "DOC" :repeat true :doc "a document the task is about: a source:, raw: or wiki ref, a world's frame (frame:task-…/…, which the world may then read), a promotion sent back with the operator's critique (review:<id>, for the generalizer), or a path (repeatable)"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]
    ["refine"      {:doc "take up a refinement proposed for a world (SEM-15): its stereotype's refinement link to TO must hold over its fills; a world of TO on the same task is begun with the world's fills carried over (each slot TO has by the same name, checked again by TO's validators: a fatal violation leaves the slot open), staged, and the world marked :frame/refined-to it. Without --model no model is asked: the new world is begun and filed, its other slots open"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref)"}
                                  {:name "TO" :required true :doc "the more specific stereotype its refinement link leads to (an id or frame: ref)"}]
                    :options [{:long "--model" :key :model :arg "ID" :doc "run the new world, asking this model (a models.json id); without it, nothing is asked"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]
    ["changelog"   {:doc "what changed in a stereotype between two commits, slot by slot (read through the rules, so a prototype's changes show); of a world, its stereotype from the world's pin to now"
                    :positionals [{:name "REF" :required true :doc "a stereotype id or frame: ref, or a world's frame"}
                                  {:name "FROM" :doc "a commit, a day or now (default: before the stereotype's last change; a world: its pin, and then the one argument is TO)"}
                                  {:name "TO" :doc "a commit, a day or now (default now)"}]
                    :options [{:long "--json" :key :json :doc "print the changelog as JSON"}]}]
    ["judge"       {:doc "rank a task's worlds again by the judge's fixed order (no unexcused fatal; fewer mandatory slots open; lower cost of next steps; fewer displaced defaults), from the summary frames recorded with the verdicts and from the frames as the graph holds them now — no model asked — and say whether the recorded choice is among those tied at the top. Exits 1 when it is not"
                    :positionals [{:name "TASK" :required true :doc "a task's id, or task:<id>"}]
                    :options [{:long "--json" :key :json :doc "print the rankings and the agreement as JSON"}]}]
    ["check"       {:doc "run a stereotype's deterministic validators over a world's frame (its own stereotype as it is now, unless --stereotype): those run at fill time as of the world's then (the parent of the commit that brought its frame, where a store with history can read it), the applied ones as of now; each outcome — holds, violated with its rows, n/a where the frame has no fill of the slot, unjudged for prose. Exits 1 when a fatal one is violated"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref)"}]
                    :options [{:long "--stereotype" :key :stereotype :arg "ID" :doc "the stereotype whose validators to run (the world's own unless given)"}
                              {:long "--when" :key :when :arg "WHEN" :default "all" :doc "the validators run at this time: fill, applied or all (the default)"}
                              {:long "--now" :key :now :doc "judge every validator as of now, the world's then not read"}
                              {:long "--record" :key :record :doc "stage the results, each on what it checked (:validation/*, with the commit it was judged as of)"}]}]
    ["switches"    {:doc "the switches of worlds whose stereotype did not fit (each world went on in the one it switched to): each with its complaint, where it switched to, and the difference pointer it followed — or none, a candidate pointer for the generalizer (SEM-17)"
                    :positionals [{:name "STEREOTYPE" :doc "only the worlds of this stereotype (an id or frame: ref)"}] :options []}]
    ["promote"     {:doc "act on the operator's answer to a promotion (a review item frame write filed): an answer beginning accept stages its tx-data citing the answer, unless the stereotype has changed since; one beginning reject stages nothing; either is resolved; any other is the operator's critique, recorded on the item, which is resolved as sent back, and the command printed that runs the generalizer again with it as data. A dry run unless --apply"
                    :positionals [{:name "ITEM" :required true :doc "the review item (review:<id>)"}]
                    :options [{:long "--apply" :key :apply :doc "do it: stage (or record the critique), and resolve the item"}]}]
    ["upgrade"     {:doc "upgrade a world's frame to its stereotype's new version, in a reading made for the purpose: the stereotype at the world's pin and at TO, their changelog, the world's frame rebased (its own fillers kept; a slot added open or its default; a filler taken as the old default follows the new one; a fill of a slot removed kept), the new version's validators run over it (fill-time ones as of the world's then, applied ones as of now), and the fixes they ask for proposed, never applied. The world's fills and pin are not changed. A dry run unless --record"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref)"}]
                    :options [{:long "--to" :key :to :arg "COMMIT" :default "now" :doc "the version to upgrade to: a commit, a day or now (the default)"}
                              {:long "--record" :key :record :doc "stage the upgrade record and file the fixes graded serious or fatal as review items"}
                              {:long "--json" :key :json :doc "print the report as JSON"}]}]
    ["cleanup"     {:doc "clean up after a world was applied (frame write --apply), in order: the run's request as a fact, :frame/applied staged (what was applied and not, the post-apply checks: generated), the stage committed, the index, the post-apply checks recorded, whether the WikiKit fixtures are due (said), check-links, the run's pages embedded (the model checked first), the log, the run's files committed, then the shared ones, the ingest queue's request done; each step skipped where it is done, every one safe to run again; it stops at a step that fails (wiki.frame-cleanup)"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref)"}]
                    :options [{:long "--dry-run" :key :dry-run :doc "say what each step would do, and write nothing"}
                              {:long "--fact" :key :fact :arg "facts#ID" :doc "the fact recording the request that started the run (else one quoting the task's text, else the task's words recorded)"}]}]
    ["write"       {:doc "write what a world's frame proposes, as it proposed it: its new pages, its exact edits, its graph judgments (staged), its review items, its promotions (filed in the review queue, never staged); each page's quotations checked against the extractions it cites. Each step is done only as the capability the plan is made into allows (its acts: these pages of wiki/ written or edited, these refs' judgments staged, review items about these, nothing else — never code, never raw/). A dry run unless --apply"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref, as orchestrate prints it)"}]
                    :options [{:long "--apply" :key :apply :doc "do it (without it, say what would be done and what is wrong)"}
                              {:long "--record" :key :record :doc "stage the plan's record (each step a plan-step: what it does, its acts, its checks) for the apply view; with --apply, what applying came to on each step"}
                              {:long "--skip" :key :skip :arg "STEP|REF" :repeat true :doc "leave out a step, by its id (slot#n, as the plan prints it in brackets) or by the ref a proposal would write (repeatable): the capability it is applied under is narrower by its acts"}
                              {:long "--corrected-by" :key :corrected-by :arg "VWORLD" :doc "a verification of WORLD (frame verify): its corrections taken in the proposals' text before they are checked and written, each checked again, and its review items filed with the rest"}
                              {:long "--check" :key :check :doc "the apply view's Check, by hand, asking no model: the plan checked as of now with its verification's corrections and recorded (staged) — a world applied in part has the steps not done recorded as the next of the same plan, those done kept done — then the plan printed as recorded"}]}]
    ["collisions"  {:doc "before a batch of worlds is applied, where their plans meet (wiki.frame-collisions): each page more than one of the worlds edits, whether the texts they replace overlap on the page as it is, and — tried in memory, as frame write makes an edit — whether each world's edits still apply after the other's: independent (either order), ordered (one order only, and which world first) or conflict (neither); an edit that does not apply to its page even alone; a new page two worlds both propose; and an order of the worlds in which every ordered pair applies. Reads the worlds' frames and the pages, asks no model, writes nothing; exit 1 where something cannot be applied as planned"
                    :positionals [{:name "WORLD" :required true :repeat true :doc "the worlds' frames (frame:task-<id>/<stereotype>-<version>), in the order they would be applied"}]
                    :options [{:long "--json" :key :json :doc "the collisions as JSON: worlds, pages (ref, worlds, pairs: a, b, overlap, a_then_b, b_then_a, verdict, first), stale, planned_twice, order, conflicts"}]}]
    ["work"        {:doc "a work ingested in parts (wiki.frame-work): begin TITLE --data DOC… makes the work's frame, frame:work-<id>, staged — each document a part, one over the bound cut at its own pages, headings or paragraphs into parts under it (the script split-document; nothing is written or copied: a part is the document's ref and its lines); show WORK prints the frame as a part's world reads it (its parts, the pages planned so far); run WORK N… --model ID runs a world of ingest-part on each part N, given the part and the work's frame as its data, and records it — one after another, each after the one before is recorded, or with --parallel K up to K side by side, each given the work's frame as it stood when the run began: a page one of them has planned is refused the others as they fill (they add to it instead), and what the work's own validator refuses is not recorded; record WORK N WORLD adds a world's planned pages to the work's frame — refused by the frame's own validators where a page would be planned twice. Entry phase only: a part's world is applied as any world is"
                    :positionals [{:name "ACTION" :required true :doc "begin, show, run or record"}
                                  {:name "WORK" :doc "begin: the work's title; else the work's frame (frame:work-<id>)"}
                                  {:name "N" :doc "run, record: the part's number, from 1"}
                                  {:name "WORLD" :repeat true :doc "record: the world's frame chosen for the part; run: more parts' numbers"}]
                    :options [{:long "--data" :key :data :arg "DOC" :repeat true :doc "begin: a document of the work, in the work's order (repeatable): a source: or raw: ref, or a path"}
                              {:long "--words" :key :words :arg "N" :doc "begin: the words a part holds at most (default 12000)"}
                              {:long "--page" :key :page :arg "REF" :doc "begin: the wiki page of the whole work, where it has one"}
                              {:long "--model" :key :model :arg "ID" :doc "run: the model the part's world asks (a models.json id); required"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "run: requests per slot at most"}
                              {:long "--parallel" :key :parallel :arg "K" :type :long :default 1 :doc "run: how many of the parts named are run side by side at most (default 1: one after another)"}
                              {:long "--json" :key :json :doc "show: the work's frame as JSON"}]}]
    ["retry"       {:doc "restart a world in place from what its verification found (ticket:aa09dd2d): each fault, placed on the slot and item it is on, and each check of its frame that fails, said to the world as instructions (wiki.frame-instructions); those slots reopened, their fills kept as superseded; the world's own conversation taken up again with the instructions verbatim; it fills them again, each fill checked; staged, the retry recorded on the world (<world>/~retry-<n>); then verified again, and retried from that verification while it leaves a fault no correction settles, up to --limit rounds (3 retries of a world in all). Without --model nothing is asked: the instructions and the slots it would reopen are printed"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref)"}]
                    :options [{:long "--from" :key :from :arg "VWORLD" :doc "the verification to restart from (frame verify's; the newest that found something, unless given)"}
                              {:long "--model" :key :model :arg "ID" :doc "the model the world and its verification ask (a models.json id); without it, nothing is asked"}
                              {:long "--limit" :key :limit :arg "N" :type :long :default 2 :doc "rounds of retry and verification at most"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]
    ["resume"      {:doc "resume a world, or a task run, that stopped (ticket:0c0ebf86): a provider refused it, it was cancelled, the server stopped while it ran, its verification reached no verdict, or it ended with mandatory slots open. Only the agenda's open slots are asked, in a new conversation that is told what the world had filled; a task run that names the world takes up where it stopped, under its own id — the world, then the judge, then the verification and the plan check, up to your approval. A world applied in part keeps its filled slots as they are, and what it fills now is planned as the next steps of the same plan (nothing applied is redone). Without --model nothing is asked: where the world stands, why it stopped, what it would be asked and told, and what follows"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame (a frame: ref), or a task run (task-run:<id>)"}]
                    :options [{:long "--model" :key :model :arg "ID" :doc "the model the world, the judge and the verification ask (a models.json id); without it, nothing is asked"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]
    ["verify"      {:doc "verify a world before it is applied: a world of verify-world (the apply phase's first) given WORLD as its data reads its proposed pages and edits against the extractions they cite — claims checked, faults, exact corrections, review items, a verdict — staged as a world of its own task, WORLD left as it is (its findings are found from WORLD: frame show lists them; frame write --corrected-by takes them). Without --model nothing is asked: WORLD's verifications are listed"
                    :positionals [{:name "WORLD" :required true :doc "the world's frame to verify (a frame: ref)"}]
                    :options [{:long "--model" :key :model :arg "ID" :doc "the model the verifying world asks (a models.json id); without it, list the verifications"}
                              {:long "--max-steps" :key :max-steps :arg "N" :type :long :default 12 :doc "requests per slot at most"}]}]]})

(defn run
  "wiki frame — see `cli-spec`."
  [args]
  (cli/handle!
   "frame" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "cleanup"
       ((requiring-resolve 'wiki.frame-cleanup/run) (first pos) {:dry-run? (boolean (:dry-run opts)) :fact (:fact opts)})

       "write"
       (if (:check opts)
         ((requiring-resolve 'wiki.frame-write/check-cli) (first pos))
         ((requiring-resolve 'wiki.frame-write/run) (first pos) {:apply? (boolean (:apply opts)) :record? (boolean (:record opts)) :skip (:skip opts)
                                                                :corrected-by (:corrected-by opts)}))

       "work"
       ((requiring-resolve 'wiki.frame-work/run) pos opts)

       "collisions"
       ((requiring-resolve 'wiki.frame-collisions/run) pos opts)

       "retry"
       ((requiring-resolve 'wiki.frame-retry/run) (first pos)
        {:from (:from opts) :model (:model opts) :conn (when (:model opts) (connection (:model opts)))
         :limit (:limit opts) :max-steps (:max-steps opts)})

       "resume"
       ((requiring-resolve 'wiki.frame-resume/run) (first pos)
        {:model (:model opts) :conn (when (:model opts) (connection (:model opts))) :max-steps (:max-steps opts)})

       "verify"
       (verify/run (first pos) {:conn (when (:model opts) (connection (:model opts))) :model (:model opts)
                                :max-steps (:max-steps opts)})

       "judge"
       ((requiring-resolve 'wiki.frame-judge/run) (first pos) {:json? (boolean (:json opts))})

       "promote"
       ((requiring-resolve 'wiki.frame-promote/run) (first pos) {:apply? (boolean (:apply opts))})

       "refine"
       (let [[w to] pos
             model (:model opts)
             {:keys [instance world dir stem]}
             (refine-world {:world w :to to :model model :conn (when model (connection model))
                            :max-steps (:max-steps opts)})]
         (println (str instance ": " (count (get world "carried")) " fill(s) carried over from " w
                       (when-let [c (seq (get world "carried"))] (str " (" (str/join ", " (map #(get % "slot") c)) ")"))
                       (if (get world "not_run") "; not run (no --model)" (str "; " (count (get world "fills")) " filled in all"))
                       (when-let [o (seq (get world "mandatory_open"))] (str "; mandatory open: " (str/join ", " o)))))
         (doseq [{:strs [slot why]} (get world "carry_refused")]
           (println (str "  not carried, " slot ": " why)))
         (println (str "staged, with " w " marked refined to it; its log " stem " in " (.getPath ^java.io.File dir)))
         0)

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

       "check"
       (let [db   (snapshot)
             w    (first pos)
             {rs :results then :then} ((requiring-resolve 'wiki.frame-upgrade/check-in-time)
                                       db w {:stereotype (:stereotype opts) :when (:when opts) :now? (boolean (:now opts))})]
         (println (if-let [c (get then "commit")]
                    (str "Fill-time validators judged as of " (short-commit c) " (the world's then); applied ones as of now.")
                    (str "Judged as of now: " (get then "why") ".")))
         (doseq [r rs] (print (str "[" (get r "as_of") "] " (render-checks [r]))))
         (when (:record opts)
           (when (:stereotype opts) (fail "--record records the world's own stereotype's results: leave out --stereotype"))
           (let [tx ((requiring-resolve 'wiki.frame-upgrade/check-tx) db w rs (get then "commit"))]
             (println (str (count tx) " result(s) staged (" (stage/add! tx) " on the stage): stage commit files them"))))
         (flush)
         (if (some fatal? rs) 1 0))

       "switches"
       (let [sw (switches (snapshot) (some-> (first pos) id-of frame-ref))]
         (doseq [{:strs [world n from to via why candidate ended]} sw]
           (println (str world " #" n "  " from " -> " (or to "(none named: it went on in its frame)")
                         (if candidate "  candidate pointer" (str "  via " via))
                         (when ended "  (it ended: before switches were made in place)")))
           (println (str "    " why)))
         (when (empty? sw) (println "no world has switched"))
         0)

       "upgrade"
       ((requiring-resolve 'wiki.frame-upgrade/run) (snapshot) (first pos)
        {:to (:to opts) :record? (boolean (:record opts)) :json? (boolean (:json opts))})

       "stereotypes"
       (let [ss (stereotypes (snapshot))]
         (doseq [s ss]
           (println (str (get s "id") "  " (version s) "  " (get s "title") " — " (count (get s "slots")) " slots"
                         (when-let [f (get-in s ["changed_in" "file"])] (str "  (" f ")")))))
         (when (empty? ss) (println "no stereotypes in the graph (frame import FILE stages one)"))
         0)

       "retire"
       (let [db   (snapshot)
             days (:older-than opts)
             cs   (retire-candidates db {:older-than days})]
         (doseq [{:keys [world task date]} cs]
           (println (str world "  of " task " (" date ")")))
         (cond
           (empty? cs) (println (str "no worlds to retire (none unchosen of a judged or applied task older than " days " days)"))
           (:stage opts) (println (str (count cs) " retirement(s) staged (" (stage/add! (retire-tx cs)) " on the stage): stage commit --cite facts#ID files them"))
           :else (println (str (count cs) " world(s) to retire: --stage stages their retirement")))
         0)

       "show"
       (let [db (snapshot) arg (first pos)]
         (if (str/starts-with? arg "task:")
           (do (when-not (d/entid db [:node/ref arg]) (fail "no task '" arg "' in the graph"))
               (print (render-task-worlds db arg {:retired? (boolean (:retired opts))})) (flush) 0)
           (let [fr (or (world-map db arg) (world-map db (frame-ref (id-of arg)))
                        (fail "no frame '" arg "' in the graph"))
                 fr (cond-> fr (= "instance" (get fr "kind")) (assoc "then" (phases db)))]
             (print (render-frame fr))
             (some-> (parts-text db (get fr "ref")) print)
             (when (= "instance" (get fr "kind")) (print (verify/render-verifications db (get fr "ref"))))
             (flush) 0)))

       "import"
       (let [j     (json/read-str (slurp (first pos)))
             items (if (and (map? j) (contains? j "proposals")) (proposal-tx j) (stereotype-tx j (snapshot)))]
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
             dm    (:draft-model opts)
             conn  (connection model)
             wconn (if (= wm model) conn (connection wm))
             dconn (when dm (connection dm))
             log   #(binding [*out* *err*] (println %))
             {:keys [ref]} (orchestrate {:conn conn :draft-conn dconn :model model :draft-model dm
                                         :world-conn wconn :world-model wm
                                         :probe? (boolean (:probe opts)) :per-slot? (boolean (:per-slot opts)) :parallel (max 1 (:parallel opts))
                                         :task (first pos) :docs (mapv #(doc-for % {:log log}) (:data opts))
                                         :n (max 1 (:frames opts)) :max-steps (:max-steps opts)
                                         :start (seq (:frame opts)) :on-event (printed-event log)})]
         (println ref)
         0)

       "run"
       (let [[sid task] pos
             model (:model opts)
             dm    (:draft-model opts)
             st    (stereotype (snapshot) sid)
             conn  (connection model)
             dconn (when dm (connection dm))
             docs  (mapv #(doc-for % {:log (fn [m] (binding [*out* *err*] (println m)))}) (:data opts))
             {:keys [applies? gates]} (applies st task docs)
             _     (when-not applies?
                     (fail "stereotype '" sid "' does not apply to this task: its gate "
                           (str/join ", " (for [[g ok] gates :when (not ok)] (json/write-str g))) " fails"))
             {:keys [dir stem world instance] fin :st} (run-task {:conn conn :draft-conn dconn :model model :draft-model dm
                                                                  :st st :task task :docs docs
                                                                  :max-steps (:max-steps opts) :per-slot? (boolean (:per-slot opts))
                                                                  :parallel (max 1 (:parallel opts))})
             calls (get world "calls")
             tot   #(reduce + (map (fn [c] (get c % 0)) calls))]
         (println (str instance ": "
                       (when (not= (get fin "ref") (get st "ref")) (str "switched to " (get fin "ref") "; "))
                       (count (filter (set (slot-names fin)) (map #(get % "slot") (get world "fills")))) "/" (count (get fin "slots"))
                       " filled, " (count (get world "reads")) " reads, " (count calls) " requests; prompt "
                       (tot "prompt") " (cache read " (tot "cache_read") ", written " (tot "cache_written") ")"
                       (when-let [o (seq (get world "mandatory_open"))] (str "; incomplete: mandatory " (str/join ", " o) " open"))
                       (when-let [e (get world "error")] (str "; error: " e))))
         (println (str "staged; its log " stem " in " (.getPath ^java.io.File dir) "; the task's worlds so far: "
                       (str/join ", " (worlds-of dir))))
         0)))))
