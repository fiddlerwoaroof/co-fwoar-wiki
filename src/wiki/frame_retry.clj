(ns wiki.frame-retry
  "A world restarted in place from what verification found (ticket:aa09dd2d,
  [[facts#d932c477]]: \"failures like 'no author' are things that we should handle with
  verifications and restart the world with specific instructions derived from the
  verification results\"; ticket:af120791, [[facts#07c27751]]).

  The findings of a verification (`findings`): each fault the verifying world found, placed
  on the slot and item of the world verified it is on (its \"slot\" and \"item\" where it
  names them, else the slot whose item proposes the page it is of), with the claim it is of,
  the source's words and the correction proposed; then each deterministic check of the
  world's frame that fails now (serious or fatal; `wiki.frame/check-world`). They are said to
  the world in the harness's words by one portable function (`wiki.frame-instructions`), so
  the session never paraphrases them.

  A retry (`retry!`), as a switch reopens a slot: the world opened again from its log (its
  record, its conversation) in a reading under a token of its own; each slot a finding is
  on reopened — its fill kept as a superseded fill, as a patch keeps one
  (`wiki.frame/reopen-slot!`); of a slot the program fills, the slots it is made of that
  hold what was found, in the parts it was found in (`wiki.frame/reopen-findings!`), each
  told its own findings; the world's own conversation taken up again with the
  instructions, verbatim, and the first slot reopened asked; the world fills again, every
  fill checked as any fill is; its frame staged; its log filed again; the retry an entity,
  `<world>/~retry-<n>` (:retry/*), its history. `retry-and-verify!` then verifies the world
  again (`wiki.frame-verify/verify!`) and, while the verification finds what corrections
  cannot settle, retries from it, up to a limit. A world is retried at most `max-retries`
  times, and never once it has been applied."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.cap :as cap]
            [wiki.frame :as frame]
            [wiki.frame-instructions :as instr]
            [wiki.frame-proposals :as proposals]
            [wiki.frame-verify :as verify]
            [wiki.graph.stage :as stage]
            [wiki.text :as text]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(def max-retries
  "How many times one world may be restarted from its verifications: enough to mend what
  was found, not enough to go round in circles."
  3)

(def default-limit "Rounds of retry and verification one command makes at most." 2)

(defn- lookup [ref] [":node/ref" ref])

(def ^:private strip-ref proposals/strip-ref)

(defn- items [v]
  (let [v (if (string? v) (try (json/read-str v) (catch Exception _ v)) v)]
    (cond (sequential? v) (vec v) (map? v) [v] :else [])))

(defn- number-of [x]
  (cond (integer? x) x
        (and (string? x) (re-matches #"\s*\d+\s*" x)) (parse-long (str/trim x))
        :else nil))

;; ------------------------------------------------------------------ the findings

(defn- slot-items
  "The items of the world `world`'s slots in `db`, by slot: {slot-name {ref n}} (each item
  that names a page, by its place in its slot from 1)."
  [db world]
  (reduce (fn [m [sn r n]] (update m sn assoc r n)) {}
          (d/q '[:find ?sn ?r ?o :in $ ?wr :where [?w :node/ref ?wr] [?s :slot/of ?w] [?s :slot/name ?sn]
                 [?i :item/of ?s] [?i :item/order ?o] [?i :item/names ?p] [?p :node/ref ?r]]
               db world)))

(defn place
  "Where a fault `f` (a verifying world's item) is in the world `world`: its own \"slot\"
  and \"item\" where it names them; else the slot and item that propose the page it is of
  as text (`wiki.frame-verify/proposed-in`), else any slot whose item names that page ->
  {\"slot\" \"item\" \"ref\"} (\"slot\" nil where it is on none)."
  [db world f]
  (let [r      (strip-ref (get f "ref"))
        by     (slot-items db world)
        given  (some-> (get f "slot") str str/trim not-empty)
        text   (first (filter #(= r (strip-ref (get (:item %) "ref"))) (verify/proposed-in db world)))
        any    (first (for [[sn m] (sort-by key by) :let [n (get m r)] :when n] [sn n]))]
    (cond
      given {"slot" given "item" (or (number-of (get f "item")) (get-in by [given r])) "ref" (not-empty r)}
      text  {"slot" (:slot text) "item" (:n text) "ref" r}
      any   {"slot" (first any) "item" (second any) "ref" r}
      :else {"slot" nil "item" nil "ref" (not-empty r)})))

(defn fault-findings
  "The faults of the verification `vref` of world `world`, as findings
  (wiki.frame-instructions): each placed (`place`), with its claim's words, the source,
  the place and the quote, and the correction the verification proposes for it."
  [db world vref]
  (let [claims (items (verify/slot-value db vref "claims"))
        corrs  (items (verify/slot-value db vref "corrections"))]
    (vec (for [[i f] (map-indexed vector (items (verify/slot-value db vref "faults")))
               :when (map? f)
               :let [n (inc i)
                     c (some->> (number-of (get f "claim")) dec (#(when (< -1 % (count claims)) (nth claims %))))
                     c (when (map? c) c)
                     k (first (filter #(and (map? %) (= n (number-of (get % "fault")))) corrs))]]
           (into (sorted-map)
                 (remove (comp nil? second))
                 (merge (place db world f)
                        {"from" "fault" "n" n "kind" (get f "kind") "what" (get f "what")
                         "claim" (get c "claim") "source" (some-> (get c "source") strip-ref not-empty)
                         "at" (get c "at") "quote" (not-empty (str (get c "quote" "")))
                         "verdict" (get c "verdict")
                         "correction" (when k {"old" (get k "old") "new" (get k "new")})}))))))

(defn- row-item
  "The item a check's row is of: a text `item n: …`, or a row whose first value is the
  ref an item of the slot names."
  [refs row]
  (if (string? row)
    (some-> (re-find #"^item (\d+): " row) second parse-long)
    (when (sequential? row) (get refs (strip-ref (first row))))))

(defn check-findings
  "The deterministic checks of the world `world`'s frame that fail now (violated, serious
  or fatal; an excused one is not), as findings: on its slot, on its item where every row
  is of one."
  [db world]
  (let [by (slot-items db world)]
    (vec (for [r (frame/check-world db world)
               :when (and (= "violated" (get r "outcome")) (#{"serious" "fatal"} (get r "grade")))
               :let [slot  (get r "slot")
                     refs  (get by slot {})
                     its   (distinct (map #(row-item refs %) (get r "rows")))
                     item  (when (and (= 1 (count its)) (first its)) (first its))
                     ref   (when item (some (fn [[k v]] (when (= v item) k)) refs))]]
           (into (sorted-map)
                 (remove (comp nil? second))
                 {"from" "check" "slot" slot "item" item "ref" ref "validator" (get r "name")
                  "grade" (get r "grade") "message" (get r "message") "rows" (vec (get r "rows"))})))))

(defn findings
  "What a restart of world `world` is told: the faults of its verification `vref` (none
  where it is nil), then its frame's checks that fail now."
  [db world vref]
  (into (if vref (fault-findings db world vref) []) (check-findings db world)))

(defn instructions
  "The findings as the instructions the world is given (`wiki.frame-instructions`, in the
  harness's words: resources/wiki/frame.json's \"retry\")."
  [vref fs]
  (instr/instructions (get @frame/spec "retry") {"verification" vref "findings" fs}))

;; ------------------------------------------------------------------ which verification

(defn- stem-order [ref]
  (let [[_ base n] (re-find #"/(.*?)(?:-(\d+))?$" (str ref))]
    [(str base) (or (some-> n parse-long) 1)]))

(defn latest-verification
  "The verification of `world` to restart it from: one that found something (a fault, or a
  verdict other than faithful) and that no retry was made from yet — the newest by its
  file's number, where there are several (verifications of a world filled again are of
  another task, its documents read anew, so no clock orders them; a retry's own
  verification is its :retry/verified-by) — or nil."
  [db world]
  (->> (verify/verifications db world)
       (filter #(or (seq (get % "faults")) (and (get % "verdict") (not= "faithful" (get % "verdict")))))
       (remove #(seq (get % "retried_by")))
       (sort-by #(stem-order (get % "ref")))
       last
       (#(get % "ref"))))

(defn retries
  "The retries of `world` in `db`, in order: [{\"ref\" \"n\" \"from\" \"reopened\" \"model\"
  \"verified_by\"}]."
  [db world]
  (vec (sort-by #(get % "n")
                (for [[r] (d/q '[:find ?r :in $ ?wr :where [?w :node/ref ?wr] [?x :retry/of ?w] [?x :node/ref ?r]] db world)
                      :let [e (d/entity db [:node/ref r])]]
                  (into (sorted-map) (remove (comp nil? second))
                        {"ref" r "n" (:retry/order e) "from" (some-> e :retry/from :node/ref)
                         "reopened" (some-> (:retry/reopened e) sort vec) "model" (:retry/model e)
                         "verified_by" (some-> e :retry/verified-by :node/ref)})))))

(defn- applied?
  "Has `world` been applied: a step of its plan done, or what applying came to said on it
  (:frame/applied, as cleanup and a session applying by hand say it)."
  [db world]
  (boolean (or (d/q '[:find ?s . :in $ ?wr :where [?w :node/ref ?wr] [?s :step/of ?w] [?s :step/outcome "done"]] db world)
               (d/q '[:find ?a . :in $ ?wr :where [?w :node/ref ?wr] [?w :frame/applied ?a]] db world))))

;; ------------------------------------------------------------------ the world opened again

(defn open-again
  "The world `world` opened again from its log (wiki.frame/world-log: its record, its
  task and documents) in a reading of `db` under a token of its own (wiki.frame/world-token,
  `token` narrowed where given, checked with `base`, as wiki.cap/authority takes it),
  delegating to its prototype in `db` now (else the stereotype its log names) -> [the
  world, as wiki.frame/open-world makes one, the conversation its log keeps, the log's
  record]. Its record's \"staged\" is begun empty: what it stages now is what is added.
  A retry (`resume`) and a resume (wiki.frame-resume) both open a world so."
  ([db world token] (open-again db world token nil))
  ([db world token base]
  (let [[id rec task] (frame/world-log world)
        e      (some->> (d/entid db [:node/ref world]) (d/entity db))
        proto  (or (some-> e :frame/prototype :node/ref) (get-in rec ["stereotype" "ref"]) (fail world " names no stereotype"))
        st     (or (frame/stereotype db proto) (fail "no stereotype " proto " in the graph"))
        docs   (mapv #(frame/doc-for % {:db db}) (or (get task "docs") (get task "data") []))
        wtoken (frame/world-token token world id (mapv :ref docs))
        authority (cap/authority wtoken base)
        rd     (frame/reading db (dissoc authority :id))
        stem   (second (re-matches #"frame:task-[^/]+/(.+)" world))
        dir    (io/file (frame/scratch) "tasks" id)]
    [{:st st :proto (atom st) :task (get task "text") :docs docs :task-text (frame/render-task (get task "text") docs)
      :images (vec (keep :image docs)) :id id :dir dir :stem stem :instance world :reading rd
      :narrow (frame/token-narrower wtoken base)
      :model (get rec "model")
      :record (atom (-> (apply dissoc rec ["messages" "complete" "mandatory_open" "unresolved" "orphaned" "error"
                                           "not_run" "task" "model" "stereotype" "stopped" "running" "pid" "opening" "mends"])
                        (assoc "staged" [] "token_id" (:id authority))
                        (update "fills" #(vec (or % [])))
                        (update "open" #(vec (or % [])))))}
     (vec (get rec "messages"))
     rec])))

(defn resume
  "The world `world` opened again from its log (`open-again`), to be restarted in its own
  conversation -> [the world, the conversation its log keeps]; refused where the log keeps
  none."
  ([db world token] (resume db world token nil))
  ([db world token base]
   (let [[w messages] (open-again db world token base)]
     (when-not (seq messages) (fail "the log of " world " keeps no conversation to take up again"))
     [w messages])))

;; ------------------------------------------------------------------ a retry

(defn plan
  "What a retry of `world` from its verification `from` (the newest that found something,
  where nil) would do, in `db`: -> {:from :n (its number) :findings :reopen (the slots the
  findings are on that its frame has) :instructions (the text it would be given)}. Refused
  where the world is applied, retried `max-retries` times, `from` is no verification of
  it, or nothing found is on a slot."
  [db world from]
  (let [e (some->> (d/entid db [:node/ref world]) (d/entity db))]
    (when-not (and e (= "instance" (:frame/kind e)))
      (fail "no world's frame " world " in the graph (a frame: ref, as orchestrate prints it)"))
    (when (applied? db world) (fail world " has been applied: a world applied is not restarted"))
    (let [n    (inc (count (retries db world)))
          _    (when (> n max-retries) (fail world " has been retried " max-retries " times: it is not restarted again"))
          from (or (some-> from str str/trim not-empty) (latest-verification db world))
          _    (when (and from (not (some #(= from (get % "ref")) (verify/verifications db world))))
                 (fail from " is no verification of " world " (frame show " world " lists them)"))
          fs   (findings db world from)
          st   (frame/with-made (frame/stereotype db (:node/ref (:frame/prototype e))) (frame/frame-map db world))
          has  (set (map #(get % "name") (get st "slots")))
          reopen (filterv has (instr/reopened fs))]
      (when (empty? fs) (fail "nothing to restart " world " for: " (if from (str from " found no fault, and ") "") "no check of its frame fails"))
      (when (empty? reopen) (fail "no finding is on a slot of " world "'s frame: nothing to reopen"))
      {:from from :n n :findings fs :reopen reopen :instructions (instructions from fs)})))

(defn retry-tx
  "A retry as tx-data: `<world>/~retry-<n>`, of the world, from the verification, the slots
  reopened, the instructions as given, the model."
  [world {:keys [from n reopen instructions]} model]
  [(into (array-map) (remove (comp nil? second))
         [[":node/ref" (str world "/~retry-" n)] [":retry/of" (lookup world)] [":retry/order" n]
          [":retry/from" (when from (lookup from))] [":retry/reopened" reopen]
          [":retry/instructions" instructions] [":retry/model" (some-> model str not-empty)]])])

(defn retry!
  "Restart world `world` in place from its verification `from` (`plan`): opened again
  (`resume`), the slots the findings are on reopened, its conversation taken up again with
  the instructions verbatim and the first reopened slot asked, run (wiki.frame/run-world,
  asking `conn`; `model` its name), its frame staged (unless `stage?` is false) with the
  retry's entity, its log filed again with the retry in its record (\"retries\").
  -> {:world the record :instance :n :from :reopen :instructions :tx (all it staged)
  :dir :stem}."
  [{:keys [world from conn model db max-steps token base stage? on-event plan-of]
    :or {max-steps 12 stage? true on-event (fn [_])}}]
  (when-not conn (fail "a retry asks the world's model: give --model"))
  (let [world (strip-ref world)
        p     (or plan-of (plan db world from))
        [w messages] (resume db world token base)
        why   (str "reopened by retry " (:n p) (when (:from p) (str " from " (:from p))) ": what was found is on it")
        rtx   (vec (mapcat (fn [n] (frame/reopen-findings! w n (filter #(= n (get % "slot")) (:findings p))
                                                                    #(instructions (:from p) %) {:why why "retry" (:n p)}))
                           (:reopen p)))
        etx   (retry-tx world p model)
        _     (frame/transact! (:reading w) etx)
        [i s] (or (frame/next-slot (frame/world-st w) @(:record w)) (fail "no slot of " world " is open after reopening"))
        ask   (str (:instructions p) "\n\n" (frame/slot-question w i s))
        rec   (frame/run-world w {:conn conn :max-steps max-steps :on-event on-event
                                  :messages (conj messages {"role" "user" "content" ask})})
        entry (into (sorted-map) (remove (comp nil? second))
                    {"n" (:n p) "from" (:from p) "reopened" (:reopen p) "model" model
                     "instructions" (:instructions p)})
        rec   (update rec "retries" (fnil conj []) entry)
        tx    (vec (concat rtx etx (get rec "staged")))]
    (when stage? (stage/add! tx))
    (frame/file-world! w rec)
    (assoc (select-keys p [:from :n :reopen :instructions])
           :world rec :instance world :tx tx :dir (:dir w) :stem (:stem w))))

(defn- settled?
  "Is what the verification `vref` found settled, so that no restart follows: its verdict
  faithful, or corrected (each fault has its correction, which frame write --corrected-by
  takes), and no check of the world's frame failing."
  [db world vref]
  (let [v (some #(when (= vref (get % "ref")) %) (verify/verifications db world))]
    (and (#{"faithful" "corrected"} (get v "verdict"))
         (empty? (check-findings db world)))))

(defn- note-verified!
  "The verification that followed a retry, said on the retry (staged) and in the world's
  log."
  [{:keys [dir stem instance n]} vref]
  (let [tx [{":node/ref" (str instance "/~retry-" n) ":retry/verified-by" (lookup vref)}]
        f  (io/file dir (str stem ".json"))]
    (stage/add! tx)
    (when (.isFile f)
      (let [rec (json/read-str (slurp f))]
        (text/spit-whole! f (with-out-str
                              (json/pprint (update rec "retries"
                                                   (fn [rs] (vec (for [r rs] (if (= n (get r "n")) (assoc r "verified_by" vref) r))))))))))
    tx))

(defn retry-and-verify!
  "Retry world `world` from `from` (`retry!`), verify it again (wiki.frame-verify/verify!),
  and while that verification leaves something unsettled (`settled?`), retry from it, up
  to `limit` rounds (and `max-retries` in all). Each reading is `db` with what was staged
  since laid over; everything is staged. -> {:rounds [{:retry (retry!'s) :verification ref :verdict
  :settled?}] :settled? bool}."
  [{:keys [world from conn model db limit] :or {limit default-limit} :as opts}]
  (let [world  (strip-ref world)
        staged (atom [])
        now    #(:db (frame/laid-over db @staged))]
    (loop [k 1 from from rounds []]
      (let [r     (retry! (assoc opts :world world :from from :db (now) :stage? true))
            _     (swap! staged into (:tx r))
            mark  (stage/mark)
            v     (verify/verify! {:conn conn :model model :world world :db (now) :token (:token opts) :base (:base opts)
                                   :max-steps (or (:max-steps opts) 12)})
            vref  (:instance v)
            ;; the verifying world's frame, as it was staged, laid over what follows
            _     (swap! staged into (stage/since mark))
            _     (swap! staged into (note-verified! r vref))
            db'   (now)
            ok    (settled? db' world vref)
            verdict (get (some #(when (= vref (get % "ref")) %) (verify/verifications db' world)) "verdict")
            rounds (conj rounds {:retry r :verification vref :verdict verdict :settled? ok})]
        (if (or ok (>= k limit) (>= (:n r) max-retries))
          {:rounds rounds :settled? ok}
          (recur (inc k) vref rounds))))))

;; ------------------------------------------------------------------ the command

(defn- show-plan [{:keys [from n reopen instructions]} world]
  (println (str "retry " n " of " world (if from (str " from " from) " from its failing checks")
                "; reopens " (str/join ", " reopen) "; the world is told:"))
  (println)
  (println instructions))

(defn run
  "`frame retry WORLD [--from VWORLD] [--model ID] [--limit N]`: with a model (`conn`),
  restart WORLD from what VWORLD found and verify it again, up to N rounds
  (`retry-and-verify!`); without, print what it would be told and which slots it would
  reopen (nothing is asked)."
  [world {:keys [from conn model limit max-steps db]}]
  (let [db (or db ((requiring-resolve 'wiki.graph.store/load-db)) (fail "graph/db.json missing — run: wiki build-index"))
        w  (strip-ref world)]
    (if-not conn
      (do (show-plan (plan db w from) w)
          (println "(nothing asked: --model ID restarts the world with these instructions, then verifies it again)")
          0)
      (let [{:keys [rounds settled?]} (retry-and-verify! {:world w :from from :conn conn :model model :db db
                                                          :limit (or limit default-limit) :max-steps (or max-steps 12)})]
        (doseq [{:keys [retry verification verdict]} rounds]
          (println (str "retry " (:n retry) (when (:from retry) (str " from " (:from retry))) ": reopened "
                        (str/join ", " (:reopen retry)) "; filled again: "
                        (str/join ", " (keep #(when ((set (:reopen retry)) (get % "slot")) (get % "slot")) (get-in retry [:world "fills"])))
                        (when-let [e (get-in retry [:world "error"])] (str "; error: " e))
                        "; verified again by " verification ": " (or verdict "no verdict"))))
        (println (if settled?
                   "settled: frame write takes the world (with --corrected-by its last verification, where it corrects)"
                   "not settled: frame show lists what is left; the review queue has what the sources do not settle"))
        (println "staged: stage commit files the retries with their verifications")
        0))))
