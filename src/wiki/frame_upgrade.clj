(ns wiki.frame-upgrade
  "A world's frame judged in time, and upgraded to its stereotype's new version
  (ticket:29cd28f4; the spec's VER-4, VER-5 and §4.7; [[frame-store-harness-for-llm-agents]]).

  **A world is judged as of its then.** What a world proposed it proposed against the
  graph as it was when it ran, and a page it planned exists once the world is applied: a
  validator run at fill time judged as of now would find the world's own pages \"there
  already\". So a world's *then* is the parent of the commit that brought its frame (the
  commit of the transaction that first said it is a frame): the graph as of that commit,
  with the world's frame — its slots, their items, its task — laid over it as it is now.
  Not the pin's commit: that is the stereotype's moment, not the knowledge base's. A
  validator run at fill time is judged there; one run once the frame is applied
  (`applied`) as of now. Where the past cannot be read (no store with history), or the
  world's frame is not committed (it ran against the graph as it is), everything is
  judged as of now, and the result says so.

  **An upgrade reads, rebases and judges; it never fixes.** `upgrade` reads the world's
  stereotype at its pin and at TO (wiki.graph.temporal), their difference is the changelog
  (wiki.frame-changelog), and the world's frame is rebased onto the new version (VER-5) in
  a reading made for the purpose — never in the world's own fills, which stay as they
  were, nor its pin, which stays where it was:

    a fill of the world's own, the slot unchanged          kept
    a fill of its own, the slot's default/marker/validators
      changed                                               kept: a conflict, settled for
                                                            the world's filler, and said
    a fill it took as the default (status default), equal
      to the old default, the default changed               follows the new default
    no fill, the slot has a default                         inherits it (the new one)
    no fill, no default (a slot added, or never filled)     open
    a fill of a slot the new version lacks                  kept, as of a slot the version
                                                            lacks: a conflict, said

  The new version's validators then run over the rebased frame — fill-time ones as of the
  world's then, applied ones as of now — and what fails is proposed as a fix: a review item,
  a refine-page run of a page it wrote, a fill of a mandatory slot left open. **Proposed,
  never applied**: printed; with `--record`, an upgrade record is staged (`upgrade:<world>
  /<from>-<to>`: :upgrade/of, /from, /to, /version, /then, /outcome, /conflicts,
  /validations, /review) and the fixes graded serious or fatal filed as review items.

  The readings laid over are values on the JVM (datascript's, copied where the store's past
  cannot be written over), made by refs: an entity of one reading is laid over another by
  its :node/ref, never its number."
  (:require [clojure.data.json :as json]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame :as frame]
            [wiki.frame-parts :as parts]
            [wiki.frame-changelog :as changelog]
            [wiki.graph.said :as said]
            [wiki.graph.stage :as stage]
            [wiki.graph.temporal :as temporal]
            [wiki.namespaces :as nss]
            [wiki.review :as review]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- short-commit [c] (when c (subs c 0 (min 8 (count c)))))

(defn- git-out [& args]
  (try (let [{:keys [exit out]} (apply sh/sh "git" "--no-optional-locks" (concat args [:dir (str nss/*root*)]))]
         (when (zero? exit) (not-empty (str/trim out))))
       (catch Exception _ nil)))

(defn- now? [at] (or (nil? at) (= "now" (str/trim (str at)))))

;; ------------------------------------------------------------ readings laid over

(defn- writable
  "`db` as a value that may be laid over: itself, or a copy in memory where it is a value
  of the past (which is read, never written over)."
  [db]
  (try (d/db-with db []) db
       (catch Exception _ (d/from-datoms (d/datoms db :eavt) (:schema db)))))

(defn- ref-attr? [db a] (= :db.type/ref (get-in (:schema db) [a :db/valueType])))
(defn- many? [db a] (= :db.cardinality/many (get-in (:schema db) [a :db/cardinality])))
(defn- ref-of [db e] (:v (first (d/datoms db :eavt e :node/ref))))

(defn- entity-maps
  "The entities `es` of `db` as maps by refs: [{:node/ref r, what is not a reference}
  {:node/ref r, its references as lookup refs}]. An entity with no :node/ref is left out,
  as is a reference to one."
  [db es]
  (for [e es
        :let [r (ref-of db e)]
        :when r
        :let [by (group-by :a (remove #(= :node/ref (:a %)) (d/datoms db :eavt e)))
              val (fn [a dts] (let [vs (vec (sort-by str (for [dt dts
                                                                :let [v (:v dt)]
                                                                :let [v (if (ref-attr? db a) (some->> (ref-of db v) (vector :node/ref)) v)]
                                                                :when (some? v)]
                                                            v)))]
                                (when (seq vs) (if (many? db a) vs (first vs)))))
              plain (into {:node/ref r} (for [[a dts] by :when (not (ref-attr? db a)) :let [v (val a dts)] :when (some? v)] [a v]))
              refs  (into {:node/ref r} (for [[a dts] by :when (ref-attr? db a) :let [v (val a dts)] :when (some? v)] [a v]))]]
    [plain refs]))

(defn- retractions
  "What `db` says of the entities `es` but their refs, retracted."
  [db es]
  (vec (for [e es dt (d/datoms db :eavt e) :when (not= :node/ref (:a dt))] [:db/retract e (:a dt) (:v dt)])))

(defn- lookups [m] (for [v (vals m) x (if (and (vector? v) (vector? (first v))) v [v]) :when (and (vector? x) (= :node/ref (first x)))] (second x)))

(defn- laid
  "`db` (writable) with the entity maps `pairs` (`entity-maps`) asserted over it: what
  they refer to and `db` has not minted first, as a page not yet written is (no
  :node/exists), then each map without its references, then its references."
  [db pairs]
  (let [mine   (set (map (comp :node/ref first) pairs))
        absent (sort (distinct (for [[_ refs] pairs r (lookups refs) :when (and (not (mine r)) (nil? (d/entid db [:node/ref r])))] r)))
        db     (d/db-with db (concat (for [r absent] {:node/ref r :node/exists false}) (map first pairs)))]
    (d/db-with db (for [[_ refs] pairs :when (next refs)] refs))))

(defn- replace-entities
  "`base` with the entities `base-es` of it said again as `src` says the entities `src-es`
  of it: what `base` said of them retracted, what `src` says asserted, by ref."
  [base base-es src src-es]
  (let [db (writable base)
        db (d/db-with db (retractions db base-es))]
    (laid db (entity-maps src src-es))))

(defn- chain-entities
  "The entities of the stereotype `proto` (a ref) and its prototypes in `db`: the frames,
  their slots, the validators of either."
  [db proto]
  (if-let [p (d/entid db [:node/ref proto])]
    (let [frames (set (map first (d/q '[:find ?f :in $ % ?p :where (frame-chain ?p ?f)] db (frame/rules) p)))
          slots  (set (for [f frames s (map first (d/q '[:find ?s :in $ ?f :where [?s :slot/of ?f]] db f))] s))
          vs     (set (for [x (concat frames slots) v (map first (d/q '[:find ?v :in $ ?x :where [?v :validator/of ?x]] db x))] v))]
      (vec (sort (concat frames slots vs))))
    []))

(defn- world-entities
  "The entities of a world's frame in `db`: the frame, its slots, their items, the
  validations of either, and its task."
  [db world]
  (if-let [w (d/entid db [:node/ref world])]
    (let [slots (set (map first (d/q '[:find ?s :in $ ?w :where [?s :slot/of ?w]] db w)))
          items (set (for [s slots i (map first (d/q '[:find ?i :in $ ?s :where [?i :item/of ?s]] db s))] i))
          vals  (set (for [x (cons w slots) c (map first (d/q '[:find ?c :in $ ?x :where [?c :validation/of ?x]] db x))] c))
          task  (set (map first (d/q '[:find ?t :in $ ?w :where [?w :frame/task ?t]] db w)))]
      (vec (sort (concat [w] slots items vals task))))
    []))

(defn- with-chain
  "`base` with the stereotype `proto`'s chain as `src` has it."
  [base src proto]
  (replace-entities base (chain-entities base proto) src (chain-entities src proto)))

(defn- with-world
  "`base` with the world's frame as `src` (the graph now) has it."
  [base src world]
  (replace-entities base (world-entities base world) src (world-entities src world)))

(defn- json-map
  "A JSON-shaped entity map (\":node/ref\", lookups [\":node/ref\" r]) as a keyword one."
  [m]
  (into {} (for [[k v] m]
             [(keyword (subs k 1))
              (cond (and (vector? v) (= ":node/ref" (first v))) [:node/ref (second v)]
                    (and (vector? v) (vector? (first v))) (mapv (fn [[_ r]] [:node/ref r]) v)
                    :else v)])))

(defn- split-map [db m]
  [(into {} (remove (fn [[a _]] (and (not= a :node/ref) (ref-attr? db a))) m))
   (into {} (filter (fn [[a _]] (or (= a :node/ref) (ref-attr? db a))) m))])

;; --------------------------------------------------------------- the world's then

(defn world-then
  "When a world ran, as a commit: the parent of the commit that brought its frame (the
  commit of the transaction that first said it is a frame, from the store that keeps
  history) -> {\"commit\" the then, \"world_commit\" the commit that brought it, :db the
  graph as of the then}, or {\"why\" it is judged as of now}."
  [world]
  (let [present (try (temporal/present) (catch clojure.lang.ExceptionInfo e e))]
    (if (instance? Exception present)
      {"why" (str "the past cannot be read here: " (ex-message present))}
      (let [w  (d/entid present [:node/ref world])
            tx (when w (:tx (first (d/datoms present :eavt w :frame/kind))))
            c  (when tx (said/commit-of (said/commits present) tx))
            p  (when c (git-out "rev-parse" "-q" "--verify" (str c "^")))]
        (cond
          (nil? w) {"why" "its frame is not committed: it ran against the graph as it is"}
          (nil? c) {"why" "the store names no commit that brought its frame"}
          (nil? p) {"why" (str "the commit that brought its frame, " (short-commit c) ", has no parent") "world_commit" c}
          :else
          (let [{pdb :db why :why} (try {:db (:db (temporal/as-of present p))}
                                        (catch clojure.lang.ExceptionInfo e {:why (ex-message e)}))]
            (if why
              {"why" (str "the graph as of " (short-commit p) " cannot be read: " why) "world_commit" c}
              {"commit" p "world_commit" c :db pdb})))))))

;; --------------------------------------------------------------- judged in time

(defn- merged
  "Results run over two readings — `fill` (fill-time validators) and `applied` — taken
  each from the reading of its time, said under \"as_of\"."
  [fill applied then-commit]
  (mapv (fn [a b]
          (if (= "skipped" (get a "outcome"))
            (assoc b "as_of" "now")
            (assoc a "as_of" (if then-commit "then" "now"))))
        fill applied))

(defn judge
  "Run a stereotype's validators over a world's frame, each as of its time: those run at
  fill time over `fill-db` (the graph as of the world's then, `then` its commit, nil: now),
  the applied ones over `now-db`; what a slot's type holds is what `now-db` says, as the
  stereotype is read now (a then from before the types would find nothing wrong). `opts`: check-world's (:stereotype, :st), :when (fill,
  applied or all; all unless given). -> [result, with \"as_of\" then or now]."
  [fill-db now-db world then {:keys [when] :as opts}]
  (let [o (assoc (dissoc opts :when) :types (frame/value-types now-db))]
    (case (or when "all")
      "fill"    (mapv #(assoc % "as_of" (if then "then" "now")) (frame/check-world fill-db world (assoc o :when "fill" :at then)))
      "applied" (mapv #(assoc % "as_of" "now") (frame/check-world now-db world (assoc o :when "applied")))
      "all"     (merged (frame/check-world fill-db world (assoc o :when "fill" :at then))
                        (frame/check-world now-db world (assoc o :when "applied"))
                        then)
      (fail "--when is fill, applied or all, not " when))))

(defn check-in-time
  "`frame check`: a world's frame judged by its stereotype as `db` (the graph now) has it
  (or `stereotype`'s), the fill-time validators as of the world's then (`world-then`)
  unless `now?`, the applied ones as of now. -> {:results :then {\"commit\" or \"why\"}}."
  [db world {:keys [now?] :as opts}]
  (let [fr   (frame/frame-map db world)
        _    (when-not (and fr (= "instance" (get fr "kind")))
               (fail "no world's frame '" world "' in the graph (a frame: ref, as orchestrate prints it)"))
        st   (frame/stereotype db (or (:stereotype opts) (get fr "prototype")
                                      (fail "the frame " world " names no stereotype")))
        then (if now? {"why" "asked to judge as of now"} (world-then world))
        fdb  (if-let [pdb (:db then)]
               (with-chain (with-world pdb db world) db (get st "ref"))
               db)]
    {:results (judge fdb db world (get then "commit") (assoc (dissoc opts :now? :stereotype) :st st))
     :then (dissoc then :db)}))

(defn- of-ref
  "What a result checked: the world's slot, or its frame."
  [world {:strs [slot]}]
  (if slot (str world "/" slot) world))

(defn check-tx
  "The results of a check as tx-data, each on what it checked, as a fill records them
  (wiki.frame/validation-tx), with the commit it was judged as of."
  [db world results then-commit]
  (vec (for [r results
             :let [of (of-ref world r)
                   of (if (d/entid db [:node/ref of]) of world)]
             m (frame/validation-tx of [r])]
         (cond-> m (and then-commit (= "then" (get r "as_of"))) (assoc ":validation/as-of" then-commit)))))

;; ------------------------------------------------------------------- the rebase

(def ^:private marker-fields
  "A slot's fields whose change is a change of what a filler must hold (its marker, the
  spec's VER-5): a world's own filler is then kept, and the conflict said."
  #{"default" "marker" "validators" "makes" "reads" "shape"})

(defn own-fills
  "A world's own fills in `db`: {slot name {\"value\" text \"status\" s}}."
  [db world]
  (into (sorted-map)
        (for [[n v st] (d/q '[:find ?n ?v ?st :in $ ?r
                              :where [?w :node/ref ?r] [?s :slot/of ?w] [?s :slot/name ?n] [?s :slot/value ?v]
                              [(get-else $ ?s :slot/status "observed") ?st]]
                            db world)]
          [n {"value" v "status" st}])))

(defn rebase
  "How a world's own fills `own` (`own-fills`), made against the stereotype `old` (its map
  at the pin), are rebased onto `new` (its map at TO), slot by slot in `new`'s order (a
  slot it lacks last; the slots a list made as their template says): [{\"name\" \"action\" \"value\" \"status\" \"why\" \"conflict\"}] — action
  kept, follows-default, inherits, added, open or orphaned (see the namespace)."
  [own old new]
  (let [;; a template stands for the slots it made that the world filled, each under its name
        made   (fn [t] (filter #(str/starts-with? % (str t ":")) (keys own)))
        of     (fn [n] (first (str/split n #":" 2)))
        spread (fn [st] (update st "slots" (fn [ss] (vec (mapcat (fn [s] (if (parts/template? s)
                                                                           (for [n (made (get s "name"))] (assoc s "name" n))
                                                                           [s])) ss)))))
        log    (changelog/changelog old new)
        [old new] (map spread [old new])
        by     (fn [st] (into {} (map (juxt #(get % "name") identity)) (get st "slots")))
        os     (by old)
        fields (into {} (for [{:strs [name changes]} (get log "changed")] [name (set (map #(get % "field") changes))]))
        names  (set (map #(get % "name") (get new "slots")))]
    (vec
     (concat
      (for [{n "name" d "default" :as _s} (get new "slots")
            :let [o    (os n)
                  f    (own n)
                  od   (get o "default")
                  chg  (fields (of n) #{})
                  mark (sort (filter marker-fields chg))]]
        (cond
          (and f (= "default" (get f "status")) (some? od) (= od (get f "value")) (some? d) (not= d od))
          {"name" n "action" "follows-default" "value" d "status" "default" "old" (get f "value")
           "why" "the world took the old default, and the default changed: it follows the new one"}

          (and f (nil? o))
          {"name" n "action" "kept" "value" (get f "value") "status" (get f "status")
           "why" "a fill of a slot the stereotype had not at the pin, kept"}

          (and f (seq mark))
          {"name" n "action" "kept" "value" (get f "value") "status" (get f "status") "conflict" true
           "why" (str "the world's own filler is kept over the new version's " (str/join ", " mark)
                      "; judged again by its validators")}

          f
          {"name" n "action" "kept" "value" (get f "value") "status" (get f "status")
           "why" (if (seq chg) (str "the slot's " (str/join ", " (sort chg)) " changed; the world's filler is kept")
                     "the slot is unchanged")}

          (nil? o)
          (if (some? d)
            {"name" n "action" "added" "value" d "status" "default" "why" "a slot the new version adds: its default"}
            {"name" n "action" "added" "open" true "why" "a slot the new version adds, with no default: open"})

          (some? d)
          (cond-> {"name" n "action" "inherits" "value" d "status" "default"
                   "why" (if (and (some? od) (not= od d)) "the world inherited the default: it takes the new one" "the world inherits the default")}
            (and (some? od) (not= od d)) (assoc "old" od))

          :else
          {"name" n "action" "open" "open" true "why" "never filled, and no default"}))
      (for [[n f] own :when (not (names n))]
        {"name" n "action" "orphaned" "value" (get f "value") "status" (get f "status") "conflict" true
         "why" "a fill of a slot the new version lacks: kept, as of a slot the version lacks"})))))

(defn conflict-lines
  "A rebase's conflicts, a line each, as the record keeps them."
  [plan]
  (vec (for [{:strs [name conflict why]} plan :when conflict] (str name ": " why))))

(defn- with-rebase
  "`db` (with the new version's chain and the world's frame in it) with the world's frame
  rebased by `plan`: each slot whose filler the rebase takes from a default given it as a
  fill of status default, with its items (wiki.frame/items-tx), in place of what the world
  filled. Only the reading changes: never the world's own fills."
  [db world plan new-st]
  (let [slots (into {} (map (juxt #(get % "name") identity)) (get new-st "slots"))
        take  (filter #(#{"follows-default" "inherits" "added"} (get % "action")) (filter #(some? (get % "value")) plan))]
    (if (empty? take)
      db
      (let [db  (writable db)
            old (vec (for [{n "name"} take
                           :let [s (d/entid db [:node/ref (str world "/" n)])]
                           :when s
                           e (cons s (map first (d/q '[:find ?i :in $ ?s :where [?i :item/of ?s]] db s)))]
                       e))
            db  (d/db-with db (retractions db old))
            ms  (for [{n "name" v "value"} take
                      :let [sref (str world "/" n)]
                      m (cons {":node/ref" sref ":slot/of" [":node/ref" world] ":slot/name" n
                               ":slot/value" v ":slot/status" "default"}
                              (frame/items-tx sref (slots n) v))]
                  (split-map db (json-map m)))]
        (laid db ms)))))

;; ------------------------------------------------------------------- the upgrade

(defn- read-at
  "The graph as of `at` (a commit, a day; nil or now: `db`) -> {:db :commit (nil: now)}."
  [db present at]
  (if (now? at)
    {:db db}
    (let [{pdb :db c :commit} (temporal/as-of present at)] {:db pdb :commit c})))

(defn- page-rows
  "The wiki pages a violated result's rows name, that exist now."
  [db rows]
  (vec (distinct (for [r rows x (if (sequential? r) r [r])
                       :when (and (string? x) (true? (:node/exists (d/entity db [:node/ref x])))
                                  (= "wiki" (:node/ns (d/entity db [:node/ref x]))))]
                   x))))

(defn fixes
  "What an upgrade's results ask to be fixed, proposed, never done: for each violated
  validator a review item, or — where its slot makes pages or edits and its rows name
  pages of the wiki — a refine-page run of each; for each mandatory slot the rebase leaves
  open, a fill. -> [{\"kind\" review|refine-page|fill \"grade\" \"slot\" \"validator\" \"question\"
  \"about\" \"detail\" (\"command\")}]."
  [db world to-short new-st plan results]
  (let [slots (into {} (map (juxt #(get % "name") identity)) (get new-st "slots"))]
    (vec
     (concat
      (for [{:strs [outcome grade slot name message rows]} results
            :when (= "violated" outcome)
            :let [makes (get-in slots [slot "makes"])
                  pages (page-rows db rows)
                  rows* (str/join "; " (map #(if (sequential? %) (str/join " " (map str %)) (str %)) rows))
                  base  {"grade" grade "slot" slot "validator" name "about" (vec (cons world pages))
                         "detail" (str "Upgraded to " to-short ", the new version's validator " name
                                       (when slot (str " of " slot)) " (" grade ") does not hold: " message
                                       (when (seq rows*) (str " — " rows*)))}]
            fix (if (and (#{"page" "edit"} makes) (seq pages))
                  (for [p pages]
                    (assoc base "kind" "refine-page" "about" [world p]
                           "question" (str "Refine " p " (written by " world "): " message " (" name ") does not hold of it under its stereotype's version " to-short "?")
                           "command" (str "bin/wiki frame run refine-page \"Refine " p ": " message "\" --data " p " --model ID")))
                  [(assoc base "kind" "review"
                          "question" (str "Fix " world " under its stereotype's version " to-short "? "
                                          message " (" name (when slot (str ", of " slot)) ") does not hold"
                                          (when (seq rows*) (str ": " rows*))))])]
        fix)
      (for [{n "name" open "open"} plan
            :when (and (true? open) (true? (get-in slots [n "mandatory"])))]
        {"kind" "fill" "grade" "serious" "slot" n "about" [world]
         "question" (str "Fill " n " of " world ": a mandatory slot of its stereotype's version " to-short " it leaves open?")
         "detail" (str "The rebase onto " to-short " leaves the mandatory slot " n " open ("
                       (get-in slots [n "question"]) "): fill it by hand, or run a new world.")})))))

(defn upgrade
  "Upgrade the world's frame `world` to its stereotype as of `to` (a commit, a day, nil or
  now), in readings made for the purpose; `db` the graph now (a command's). Fails, saying
  why, where the world has no pin or the past cannot be read here. -> {\"world\"
  \"stereotype\" \"from\" {\"commit\" \"version\"} \"to\" {\"commit\" \"version\" \"asked\"} \"then\"
  {\"commit\" or \"why\"} \"changelog\" \"rebase\" \"conflicts\" \"results\" \"fixes\" \"outcome\"}."
  [db world {:keys [to]}]
  (let [fr     (frame/frame-map db world)
        _      (when-not (and fr (= "instance" (get fr "kind")))
                 (fail "no world's frame '" world "' in the graph (a frame: ref, as orchestrate prints it)"))
        proto  (or (get fr "prototype") (fail "the frame " world " names no stereotype"))
        e      (d/entity db [:node/ref world])
        pin    (or (:frame/pinned-to e)
                   (fail world " has no commit to upgrade from: "
                         (if (:frame/pinned-version e)
                           "its stereotype was not committed when the world ran"
                           "made before worlds were pinned: no pin is recorded")))
        present (try (temporal/present)
                     (catch clojure.lang.ExceptionInfo x
                       (fail "frame upgrade reads the world's stereotype at its pin, which needs a store that keeps its history: "
                             (ex-message x))))
        old-db (:db (temporal/as-of present pin))
        old    (or (frame/frame-map old-db proto) (fail "the store holds no " proto " as of " (short-commit pin)))
        {to-db :db} (read-at db present to)
        new    (or (frame/frame-map to-db proto) (fail "no " proto (if (now? to) " in the graph" (str " as of " to))))
        to-c   (get (frame/pin-of new) "commit")
        log    (frame/world-changelog db world to)
        plan   (rebase (own-fills db world) old new)
        then   (world-then world)
        then-c (get then "commit")
        ;; the readings: the new version's chain, the world's frame, the rebase laid over
        fill-db (-> (if-let [pdb (:db then)] (with-world pdb db world) db)
                    (with-chain to-db proto)
                    (with-rebase world plan new))
        now-db  (-> (cond-> db (not (now? to)) (with-chain to-db proto))
                    (with-rebase world plan new))
        results (judge fill-db now-db world then-c {:st new})
        fx      (fixes db world (or (short-commit to-c) "now") new plan results)]
    {"world" world "stereotype" proto
     "from" {"commit" pin "version" (frame/version old)}
     "to" (cond-> {"version" (frame/version new) "asked" (if (now? to) "now" to)} to-c (assoc "commit" to-c))
     "then" (dissoc then :db)
     "changelog" log
     "rebase" plan
     "conflicts" (conflict-lines plan)
     "results" results
     "fixes" fx
     "outcome" (if (seq fx) "needs-fixing" "clean")}))

;; ------------------------------------------------------------------ the record

(defn upgrade-ref
  "An upgrade record's ref: upgrade:<world, without frame:>/<from>-<to>, each commit's
  first eight."
  [world from to]
  (str "upgrade:" (str/replace-first world #"^frame:" "") "/" (short-commit from) "-" (short-commit to)))

(def ^:private filed-grades #{"serious" "fatal"})

(defn record!
  "Record an upgrade (`upgrade`'s report): file its fixes graded serious or fatal as
  review items (wiki.review) and stage the record — the upgrade, with the commits named
  in full, its conflicts, its results as validations — for `stage commit` to file. Refused
  where the version upgraded to is not committed: the record names its commit. -> {:ref
  :review [ids] :staged n}."
  [db {:strs [world from to then conflicts results fixes outcome] :as _report}]
  (when-not (get to "commit")
    (fail "the version upgraded to is not committed (it is staged, or its file is not committed): "
          "an upgrade record names its commit — commit it first (stage commit), or upgrade --to a commit"))
  (let [uref  (upgrade-ref world (get from "commit") (get to "commit"))
        items (vec (for [{:strs [question detail kind about grade]} fixes
                         :when (filed-grades grade)]
                     (review/add! {:question question :detail detail :about about
                                   :kind (if (= "fill" kind) "gap" "question")})))
        rids  (mapv #(get % ":node/ref") items)
        vals  (vec (for [{:strs [ref name slot outcome rows why as_of]} results
                         :when (and ref (#{"holds" "violated" "n/a" "error"} outcome))
                         :let [of (if (and slot (d/entid db [:node/ref (str world "/" slot)])) (str world "/" slot) world)]]
                     (into (array-map)
                           (remove (comp nil? second))
                           [[":node/ref" (str uref "!" (or slot "frame") "!" name)]
                            [":validation/validator" [":node/ref" ref]] [":validation/of" [":node/ref" of]]
                            [":validation/outcome" outcome] [":validation/rows" (when (seq rows) (json/write-str rows))]
                            [":validation/why" why]
                            [":validation/as-of" (when (= "then" as_of) (get then "commit"))]])))
        rec   (into (array-map)
                    (remove (comp nil? second))
                    [[":node/ref" uref] [":upgrade/of" [":node/ref" world]]
                     [":upgrade/from" (get from "commit")] [":upgrade/to" (get to "commit")]
                     [":upgrade/version" (get to "version")] [":upgrade/then" (get then "commit")]
                     [":upgrade/outcome" outcome]
                     [":upgrade/conflicts" (not-empty conflicts)]])
        rec2  (into (array-map)
                    (remove (comp nil? second))
                    [[":node/ref" uref]
                     [":upgrade/validations" (not-empty (mapv #(vector ":node/ref" (get % ":node/ref")) vals))]
                     [":upgrade/review" (not-empty (mapv #(vector ":node/ref" %) rids))]])
        tx    (vec (concat [rec] vals (when (next rec2) [rec2])))]
    {:ref uref :review rids :staged (stage/add! tx) :tx tx}))

;; -------------------------------------------------------------------- as text

(defn- moment [{:strs [commit version asked]}]
  (str (if commit (str "commit " (short-commit commit)) (or asked "now"))
       (when version (str " (version " version ")"))))

(defn render
  "An upgrade's report as `frame upgrade` prints it."
  [{:strs [world from to then changelog rebase results fixes outcome]}]
  (str "# Upgrade of " world "\n\n"
       "From " (moment from) " to " (moment to) ". "
       (if-let [c (get then "commit")]
         (str "Validators run at fill time are judged as of " (short-commit c)
              ", the parent of the commit that brought the world's frame; applied ones as of now.\n")
         (str "Every validator is judged as of now: " (get then "why") ".\n"))
       "\n" (str/replace (changelog/render changelog) #"^# " "## ")
       "\n## The rebase\n\nThe world's own fills are not changed: the rebase is a reading made to judge them.\n\n"
       (apply str (for [{:strs [name action value status why conflict old]} rebase]
                    (str "- `" name "`: " action (when conflict " (conflict)") " — " why
                         (when (and (some? value) (#{"follows-default" "inherits" "added"} action))
                           (str " (" (pr-str value) (when old (str ", was " (pr-str old))) ", status " status ")"))
                         "\n")))
       "\n## The new version's validators\n\n"
       (apply str (for [{:strs [as_of] :as r} results]
                    (str "[" as_of "] " (frame/render-checks [r]))))
       "\n## Fixes proposed (none is applied)\n\n"
       (if (empty? fixes)
         "None: the new version finds nothing to fix.\n"
         (apply str (for [{:strs [kind grade question command]} fixes]
                      (str "- " kind " (" grade "): " question (when command (str "\n    " command)) "\n"))))
       "\nOutcome: " outcome ".\n"))

(defn run
  "`frame upgrade WORLD [--to COMMIT|now] [--record] [--json]`."
  [db world {:keys [to record? json?]}]
  (let [report (upgrade db world {:to to})]
    (if json?
      (println (with-out-str (json/pprint report)))
      (do (print (render report)) (flush)))
    (if record?
      (let [{:keys [ref review staged]} (record! db report)]
        (println (str "\nRecorded: " ref " staged (" staged " on the stage; stage commit files it)"
                      (when (seq review) (str "; review items filed: " (str/join ", " review))))))
      (println "\nA dry run: --record stages the upgrade record and files the fixes graded serious or fatal as review items."))
    0))
