(ns wiki.frame-verify
  "Verification (ticket:c2cc05a7, [[facts#a993e3fc]]): a world of the stereotype
  `verify-world` reads an entry-phase world's proposed pages and edits against the
  extractions they cite, before the operator approves applying it
  ([[frame-store-harness-for-llm-agents]], \"Verifying a world\").

  The stereotype is data the program ships (resources/wiki/frame-verify-world.json,
  staged by `frame import`); it is of the apply phase, the first in its order, so a
  world's \"then\" names it before apply-world. Its world is given the world verified as
  its task's data (a frame: ref, which its token admits: `wiki.frame/data-owns`), and
  fills: the world (what it proposes), claims (each checked against the source it
  cites: holds, wrong or not_found, with the source's words), faults, corrections,
  review items and a verdict.

  A correction is an exact replacement in the verified world's proposed text — a page's
  \"markdown\", an edit's \"new\" — never a change to that world's frame: a verifying
  world proposes on its own frame only, and the world verified stays as it proposed.
  The correction is taken when the world is written (`frame write WORLD --corrected-by
  VWORLD`, `corrected`), checked again there as it was at fill time (`apply-corrections`,
  one implementation). Nothing is recorded on the verified world: its verifications
  are found from it (`verifications`: the worlds of verify-world whose task's data
  names it), so nothing stored beside it can go stale.

  This namespace is loaded by wiki.frame for the fn validators it registers; it does not
  require wiki.frame (what it runs of it, `verify!`, it resolves when run)."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame-proposals :as proposals]
            [wiki.frame-rules :as frame-rules]
            [wiki.graph.stage :as stage]
            [wiki.plugin :as plugin]
            [wiki.quotes :as quotes]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(def stereotype-id "The verification stereotype's id." "verify-world")

(def shipped-file "Where the program ships it, under its resources." "wiki/frame-verify-world.json")

(defn shipped "The verification stereotype as the program ships it, as JSON." []
  (json/read-str (slurp (io/resource shipped-file))))

(defn task-text
  "The task a verification of `world` is: the same words every time, so its worlds are
  filed beside each other under one task."
  [world]
  (str "Verify the world " world " against the sources its proposed pages and edits cite, before it is applied."))

(def verdicts "What a claim's verdict may be." #{"holds" "wrong" "not_found"})
(def fault-kinds "The kinds of fault." #{"misquotation" "misattribution" "omission" "overstatement" "wrong-citation" "other"})
(def outcomes "A verification's verdict." #{"faithful" "corrected" "doubtful"})

(def text-field
  "The field of a proposal a correction changes, by what its slot makes: a page's whole
  Markdown, an edit's new text. Nothing else a world proposes is verified as text."
  {"page" "markdown" "edit" "new"})

;; ------------------------------------------------------------------ reading fills

(defn- parse [v]
  (if (string? v)
    (let [t (str/trim v)]
      (if (or (str/starts-with? t "[") (str/starts-with? t "{"))
        (try (json/read-str t) (catch Exception _ v))
        v))
    v))

(defn- items [v] (let [v (parse v)] (cond (sequential? v) (vec v) (map? v) [v] :else [])))

(def ^:private strip-ref proposals/strip-ref)

(defn- number-of [x]
  (cond (integer? x) x
        (and (string? x) (re-matches #"\s*\d+\s*" x)) (parse-long (str/trim x))
        :else nil))

(defn slot-value
  "A frame's own fill of slot `slot`, parsed, or nil."
  [db ref slot]
  (when-let [e (d/entid db [:node/ref (str ref "/" slot)])]
    (some-> (:slot/value (d/entity db e)) parse)))

(defn- ref-of-entity [db e] (when e (:node/ref (d/entity db e))))

(defn verified-of
  "The world a verifying world (`w`, its entity) verifies: the world's frame its task's
  data names, or nil."
  [db w]
  (when (and db w)
    (first (sort (map first (d/q '[:find ?r :in $ ?w :where [?w :frame/task ?t] [?t :task/data ?x]
                                   [?x :frame/kind "instance"] [?x :node/ref ?r]]
                                 db w))))))

(defn proposed
  "The proposals of `slots` (each {\"name\" \"makes\" \"value\"}) that are text: each item
  of a slot that makes page or edit -> [{:slot :makes :n (from 1) :item}], in the
  slots' order."
  [slots]
  (vec (for [{:strs [name makes value]} slots
             :when (text-field makes)
             [i it] (map-indexed vector (items value))
             :when (map? it)]
         {:slot name :makes makes :n (inc i) :item it})))

(defn proposed-in
  "What the world `ref` proposes as text, in the graph `db` (`proposed` of its own fills,
  what each slot makes read through the frame rules)."
  [db ref]
  (proposed (for [[n v k] (sort (d/q '[:find ?n ?val ?k :in $ % ?r :where [?v :node/ref ?r] [?s :slot/of ?v]
                                       [?s :slot/name ?n] [?s :slot/value ?val] (slot-attr ?v ?n :slot/makes ?k ?unused)]
                                     db frame-rules/rules ref))]
              {"name" n "makes" k "value" v})))

;; ------------------------------------------------------------------ corrections

(defn- target
  "Where a correction `c` applies among `proposed`: -> {:at index} or {:problem text}."
  [proposed c]
  (if-not (map? c)
    {:problem "each correction is an object with \"ref\", \"old\" and \"new\""}
    (let [{:strs [ref slot old new]} c
          r     (strip-ref ref)
          old   (str old)
          cands (keep-indexed (fn [i {:keys [makes item] :as p}]
                                (when (and (= r (strip-ref (get item "ref")))
                                           (or (str/blank? (str slot)) (= slot (:slot p))))
                                  [i (proposals/occurrences (str (get item (text-field makes))) old)]))
                              proposed)
          total (reduce + (map second cands))]
      (cond
        (str/blank? r) {:problem "a correction names the proposed page it changes (\"ref\")"}
        (str/blank? old) {:problem (str "the correction of " r " gives no \"old\" text")}
        (= old (str new)) {:problem (str "the correction of " r " changes nothing")}
        (empty? cands) {:problem (str "the world verified proposes no page or edit " r
                                      (when-not (str/blank? (str slot)) (str " in " slot)))}
        (not= 1 total) {:problem (str "\"old\" occurs " total " times in what the world proposes of " r
                                      ", not once: quote it exactly, with enough around it to be unique")}
        :else {:at (ffirst (filter #(pos? (second %)) cands))}))))

(defn apply-corrections
  "Take `corrections` (a verifying world's items) over `proposed` (`proposed`'s), in
  order, each against the text the ones before it made -> {:proposed what they make of
  it, :results [{:n (from 1) :ref :problem (nil where it was taken) :slot (where it was)}]}. A string
  replacement is literal."
  [proposed corrections]
  (reduce (fn [{:keys [proposed results]} [i c]]
            (let [{:keys [at problem]} (target proposed c)
                  r (cond-> {:n (inc i) :ref (when (map? c) (strip-ref (get c "ref"))) :problem problem}
                      at (assoc :slot (:slot (nth proposed at))))]
              {:proposed (if at
                           (update-in proposed [at :item]
                                      (fn [it] (let [f (text-field (:makes (nth proposed at)))]
                                                 (assoc it f (str/replace-first (str (get it f)) (str (get c "old")) (str (get c "new")))))))
                           proposed)
               :results (conj results r)}))
          {:proposed (vec proposed) :results []}
          (map-indexed vector corrections)))

;; ------------------------------------------------------------------ verifications

(def ^:private verifications-query
  '[:find ?r :in $ % ?wr :where [?x :node/ref ?wr] [?t :task/data ?x] [?v :frame/task ?t]
    [?v :frame/kind "instance"] [?v :frame/prototype ?p] (frame-chain ?p ?s) [?s :node/ref "frame:verify-world"]
    [?v :node/ref ?r] (not [?v :frame/retired true])])

(defn verifications
  "The verifications of the world `world` in `db`: the worlds of verify-world (or a
  stereotype under it) whose task's data names it, retired ones left out, in order of
  ref -> [{\"ref\" \"verdict\" \"why\" \"claims\" \"held\" \"faults\" \"corrections\"
  \"review_items\" \"retried_by\"}] (the lists as the verifying world filled them; nil where it has no
  verdict yet; the retries of the world made from it, wiki.frame-retry). What the apply
  view shows beside the plan."
  [db world]
  (vec (for [r (sort (map first (d/q verifications-query db frame-rules/rules world)))]
         (let [v (slot-value db r "verdict")
               claims (items (slot-value db r "claims"))]
           {"ref" r
            "verdict" (when (map? v) (get v "verdict"))
            "why" (when (map? v) (get v "why"))
            "claims" (count claims)
            "held" (count (filter #(and (map? %) (= "holds" (get % "verdict"))) claims))
            "faults" (items (slot-value db r "faults"))
            "corrections" (items (slot-value db r "corrections"))
            "review_items" (items (slot-value db r "review_items"))
            ;; the retries of the world made from it (wiki.frame-retry): its findings acted on
            "retried_by" (vec (sort (map first (d/q '[:find ?x :in $ ?r :where [?v :node/ref ?r] [?e :retry/from ?v] [?e :node/ref ?x]] db r))))}))))

(defn render-verifications
  "`verifications` in words, as `frame show` of a world prints them (\"\" for none)."
  [db world]
  (let [vs (verifications db world)]
    (if (empty? vs)
      ""
      (apply str "\n## Verified\n\n"
             (for [{:strs [ref verdict why claims held faults corrections review_items retried_by]} vs]
               (str "- " ref ": " (or verdict "no verdict yet") " — " claims " claim(s) checked, " held " hold; "
                    (count faults) " fault(s), " (count corrections) " correction(s), " (count review_items) " review item(s)"
                    (when why (str ". " why))
                    "\n"
                    (apply str (for [[i {:strs [ref kind what]}] (map-indexed vector faults)]
                                 (str "  - fault " (inc i) " (" kind ") in " ref ": " what "\n")))
                    (when (seq corrections)
                      (str "  frame write " world " --corrected-by " ref " takes its corrections\n"))
                    (cond
                      (seq retried_by) (str "  retried from it: " (str/join ", " retried_by) "\n")
                      (seq faults) (str "  frame retry " world " --from " ref " --model ID restarts the world with what it found\n"))))))))

(defn corrected
  "The world's frame `fr` (as wiki.frame/world-map reads it) with the corrections of its
  verification `vref` taken in its proposals' text (`apply-corrections`) -> {:frame :notes
  [text] :taken n :refused n}. `vref` must be one of its `verifications`."
  [db fr vref]
  (let [w (get fr "ref")]
    (when-not (some #(= vref (get % "ref")) (verifications db w))
      (fail vref " is no verification of " w " (frame show " w " lists them)"))
    (let [corrs (items (slot-value db vref "corrections"))
          slots (get fr "slots")
          {:keys [proposed results]} (apply-corrections (proposed slots) corrs)
          by    (group-by :slot proposed)
          taken (remove :problem results)
          changed (set (keep :slot taken))]
      {:frame (assoc fr "slots" (mapv (fn [s] (if (changed (get s "name"))
                                                (assoc s "value" (mapv :item (get by (get s "name"))))
                                                s))
                                      slots))
       :taken (count taken) :refused (- (count results) (count taken))
       :notes (into [(str "corrected by " vref ": " (count taken) " of " (count results) " correction(s) taken")]
                    (for [{:keys [n problem]} results :when problem]
                      (str "correction " n " of " vref " not taken: " problem)))})))

;; ------------------------------------------------------------------ the validators
;;
;; The stereotype's deterministic validators that Datalog cannot say (a fill's JSON, an
;; extraction's text), registered as fn validators the stereotype names; its others are
;; Datalog (given-world, coverage) and prose.

(defn- item-fn!
  [name doc check]
  (plugin/validator! name {:doc doc :item? true :run (fn [{:keys [item] :as ctx}] (vec (check item ctx)))}))

(defn- world-ref [db w] (ref-of-entity db w))

(item-fn! "verify-claim"
  "Of a verification's claim: it names a page the world verified proposes, its verdict (holds, wrong, not_found), and for holds or wrong a source that exists and the source's words."
  (fn [it {:keys [db world]}]
    (if-not (map? it)
      ["each claim is an object with \"ref\", \"claim\", \"source\", \"verdict\" and \"quote\""]
      (let [{:strs [ref claim source verdict quote]} it
            v     (verified-of db world)
            refs  (when v (set (map #(strip-ref (get (:item %) "ref")) (proposed-in db v))))
            r     (strip-ref ref)
            held? (contains? #{"holds" "wrong"} verdict)]
        (concat
         (when (str/blank? r) ["a claim names the proposed page or edit it is of (\"ref\")"])
         (when (and refs (not (str/blank? r)) (not (refs r)))
           [(str r " is not a page or edit " v " proposes")])
         (when (str/blank? (str claim)) [(str "the claim of " r " says what it claims (\"claim\")")])
         (when-not (verdicts verdict) [(str "a claim's verdict is holds, wrong or not_found, not " (pr-str verdict))])
         (when (str/blank? (str source)) [(str "the claim of " r " names the source it was checked against (\"source\")")])
         (when (and held? (not (str/blank? (str source))) (nil? (proposals/page-file source)))
           [(str "no file " (strip-ref source) ": a claim whose source is not there is not_found")])
         (when (and held? (str/blank? (str quote)))
           [(str "give the source's words that decide the claim of " r " (\"quote\")")]))))))

(defn- quote-parts
  "A quotation's parts between ellipses, as compared (wiki.quotes/normalize): each long
  enough to say something, else the whole."
  [q]
  (let [ps (for [p (str/split (str q) #"\.\.\.|…") :let [p (quotes/normalize p)] :when (>= (count p) 10)] p)]
    (if (seq ps) (vec ps) (let [n (quotes/normalize q)] (if (str/blank? n) [] [n])))))

(item-fn! "verify-claim-quote"
  "Of a verification's claim judged holds or wrong: the source's words it gives are found in that source, compared as wiki.quotes compares (case, line breaks, punctuation aside)."
  (fn [it _]
    (when (and (map? it) (contains? #{"holds" "wrong"} (get it "verdict")) (not (str/blank? (str (get it "quote")))))
      (when-let [f (proposals/page-file (get it "source"))]
        (let [hay (quotes/normalize (slurp f))]
          (when (some #(not (str/includes? hay %)) (quote-parts (get it "quote")))
            [(str "\"" (get it "quote") "\" is not in " (strip-ref (get it "source")))]))))))

(defn- filled-slots
  "The names of the slots the world `ref` has filled, in `db`."
  [db ref]
  (set (map first (d/q '[:find ?n :in $ ?r :where [?w :node/ref ?r] [?s :slot/of ?w] [?s :slot/name ?n] [?s :slot/value _]] db ref))))

(plugin/validator! "verify-faults"
  {:doc "Of a verification's faults: every claim judged wrong or not_found is a fault (by its number), and every fault is of such a claim, of a known kind, and on a slot the world verified filled where it names one (\"slot\": what a restart of that world reopens, wiki.frame-retry)."
   :run (fn [{:keys [db world value]}]
          (let [claims (items (slot-value db (world-ref db world) "claims"))
                faults (items value)
                v      (verified-of db world)
                filled (when v (filled-slots db v))
                of     (set (keep #(when (map? %) (number-of (get % "claim"))) faults))]
            (concat
             (for [[i c] (map-indexed vector claims)
                   :when (and (map? c) (#{"wrong" "not_found"} (get c "verdict")) (not (of (inc i))))]
               (str "claim " (inc i) " (" (strip-ref (get c "ref")) ": " (get c "claim") ") is judged " (get c "verdict") " but is no fault"))
             (for [[j f] (map-indexed vector faults)
                   :let [n (when (map? f) (number-of (get f "claim")))
                         c (when (and n (<= 1 n (count claims))) (nth claims (dec n)))]
                   p (cond (not (map? f)) ["is not an object"]
                           (nil? c) ["names no claim (\"claim\": its number in claims, from 1)"]
                           (= "holds" (get c "verdict")) [(str "is of claim " n ", which holds")]
                           (not (fault-kinds (get f "kind"))) [(str "is of no known kind: " (pr-str (get f "kind")))]
                           (and filled (not (str/blank? (str (get f "slot" "")))) (not (filled (str (get f "slot")))))
                           [(str "is on slot " (pr-str (get f "slot")) ", which " v " has not filled")]
                           :else [])]
               (str "fault " (inc j) " " p)))))})

(item-fn! "verify-correction"
  "Of a verification's correction: its old text is found exactly once in the proposed text of the ref it names, after the corrections before it, and its new text differs; the fault it names is one."
  (fn [it {:keys [db world value n]}]
    (if-let [v (verified-of db world)]
      (let [prior  (take (dec (or n 1)) (items value))
            {:keys [proposed]} (apply-corrections (proposed-in db v) prior)
            faults (items (slot-value db (world-ref db world) "faults"))
            f      (when (map? it) (get it "fault"))]
        (concat (when-let [p (:problem (target proposed it))] [p])
                (when (and (some? f) (not (some-> (number-of f) (#(<= 1 % (count faults))))))
                  [(str "the correction names fault " (pr-str f) ", which faults does not have")])))
      {"outcome" "n/a" "why" "no world verified among the task's data"})))

(plugin/validator! "verify-verdict"
  {:doc "Of a verification's verdict: faithful with no fault, corrected with each fault corrected, doubtful with a fault left and a review item filed."
   :run (fn [{:keys [db world value]}]
          (let [ref     (world-ref db world)
                verdict (get (parse value) "verdict")
                faults  (items (slot-value db ref "faults"))
                fixed   (set (keep #(when (map? %) (number-of (get % "fault"))) (items (slot-value db ref "corrections"))))
                left    (remove fixed (range 1 (inc (count faults))))
                reviews (items (slot-value db ref "review_items"))]
            (cond
              (not (outcomes verdict)) [(str "the verdict is faithful, corrected or doubtful, not " (pr-str verdict))]
              (= "faithful" verdict) (when (seq faults) [(str (count faults) " fault(s) found: the verdict is not faithful")])
              (= "corrected" verdict) (cond (empty? faults) ["no fault found: the verdict is faithful"]
                                            (seq left) [(str "fault(s) " (str/join ", " left) " have no correction: corrected only when each has one")])
              :else (cond (empty? left) ["every fault has its correction: the verdict is corrected"]
                          (empty? reviews) ["a doubtful verdict leaves a fault to the operator: file it in review_items"]))))})

;; ------------------------------------------------------------------ running one

(defn verify!
  "Run a world of verify-world over the world `world` (a frame: ref): the same task
  every time (`task-text`), the world given as its data, the world loop as `frame run`
  runs it (wiki.frame/run-task: its token confined to its own frame and the world it
  verifies, its fills checked, its frame staged). `conn` and `model` as run-task takes
  them (a scripted provider in tests); `db` the graph (the snapshot unless given).
  -> run-task's result, with :verified the world."
  [{:keys [conn model world db max-steps token base on-first-call stage?]
    :or {max-steps 12 stage? true}}]
  (let [world-map  (requiring-resolve 'wiki.frame/world-map)
        stereotype (requiring-resolve 'wiki.frame/stereotype)
        doc-for    (requiring-resolve 'wiki.frame/doc-for)
        applies    (requiring-resolve 'wiki.frame/applies)
        run-task   (requiring-resolve 'wiki.frame/run-task)
        db         (or db ((requiring-resolve 'wiki.graph.store/load-db)) (fail "graph/db.json missing — run: wiki build-index"))
        world      (strip-ref world)
        fr         (world-map db world)
        _          (when-not (= "instance" (get fr "kind"))
                     (fail "no world's frame '" world "' in the graph (a frame: ref, as orchestrate prints it)"))
        st         (stereotype db stereotype-id)
        docs       [(doc-for world {:db db})]
        task       (task-text world)
        {ok :applies? gates :gates} (applies st task docs)]
    (when-not ok
      (fail "verify-world does not apply: its gate "
            (str/join ", " (for [[g pass] gates :when (not pass)] (json/write-str g))) " fails"))
    (assoc (run-task (cond-> {:conn conn :model model :st st :task task :docs docs :db db
                              :max-steps max-steps :token token :base base :stage? stage?}
                       on-first-call (assoc :on-first-call on-first-call)))
           :verified world)))

(defn- fill-of [rec slot]
  (some #(when (= slot (get % "slot")) (parse (get % "value"))) (reverse (get rec "fills"))))

(declare summary)

(defn unsettled
  "Why a verifying world's record is no pass, as text, or nil where it is one: it reached
  no verdict, it left a mandatory slot open (a verdict given over claims never settled says
  nothing of them), or it checked no claim of a world that proposes text (`text?`)
  (ticket:4da63d03)."
  [rec text?]
  (let [v    (fill-of rec "verdict")
        open (seq (get rec "mandatory_open"))
        left (when open (str " (mandatory " (str/join ", " open) " open)"))]
    (cond
      (not (and (map? v) (outcomes (get v "verdict")))) (str "left its verdict open" left)
      open (str "is incomplete" left)
      (and text? (empty? (items (fill-of rec "claims")))) "checked no claim of what the world proposes")))

(defn up-to-approval!
  "What follows a task's entry phase, up to the operator's approval (facts#2615f5f4: a
  run stops just before apply, for confirmation; ticket:251c2ca3): the world chosen
  (`world`) verified (`verify!`, asking `model`), then its plan checked and recorded
  with the verification's corrections (wiki.frame-write/check!), so what is shown next
  is the plan, ready to approve. Each reading is `db` with what was staged since `mark`
  (wiki.graph.stage/mark, taken when `db` was read) laid over — never a count of what was
  staged: another session's stage commit shortens the stage meanwhile. `emit` is told each part as it ends.
  -> {:verification ref :check (check!'s)}.

  A verification that reached no verdict is no pass (ticket:408609db): its provider refused
  it, it ended with its verdict or another mandatory slot open, or it checked no claim of
  the text the world proposes (`unsettled`). Then nothing is checked and the run stops, waiting
  for a resume (wiki.frame-resume): -> {:verification ref :stopped (a stop, wiki.frame/stop-of's,
  \"kind\" verification where nothing else stopped it)}, told as \"stopped\". `stop?` is asked
  first: a run halted already verifies nothing."
  [{:keys [conn model world db token base mark emit stop?] :or {emit (fn [_]) stop? (fn [] nil)}}]
  (let [world  (strip-ref world)
        now    #(:db ((requiring-resolve 'wiki.frame/laid-over) db (stage/since (or mark []))))
        stop!  (fn [vref st]
                 (let [st ((requiring-resolve 'wiki.frame/ordered) st "stage" "verifying" "world" world)]
                   (emit {"type" "stopped" "stopped" st "ref" world
                          "text" (str "stopped before the plan was checked: " ((requiring-resolve 'wiki.frame/stop-text) st))})
                   {:verification vref :stopped st}))]
    (if-let [halt (stop?)]
      (stop! nil halt)
      (let [_   (emit {"type" "verifying" "text" (str "verifying " world ": its claims read against the sources they cite")})
            v   (verify! {:conn conn :model model :world world :db (now) :token token :base base})
            rec (:world v)
            _   (emit {"type" "verified" "text" (str (:instance v) ": " (summary rec)) "ref" (:instance v)})]
        (if-let [why (unsettled rec (boolean (seq (proposed-in (now) world))))]
          (stop! (:instance v)
                 (or (get rec "stopped")
                     {"kind" "verification" "passes" "now" "error" (str (:instance v) " " why)}))
          (let [chk ((requiring-resolve 'wiki.frame-write/check!) (now) world)]
            (emit {"type" "checked" "ref" world
                   "text" (if (= "applied" (get chk "checked"))
                            ;; nothing left to plan: every step is done or skipped already
                            (str "the plan of " world ": nothing is left to apply — every step is done or skipped; "
                                 (get chk "validators" 0) " post-apply validator(s) run, " (get chk "violated" 0) " violated")
                            (str "the plan of " world ": " (or (get chk "steps") 0) " step(s)"
                                 (let [n (get chk "not_to_be_done" 0)] (when (pos? n) (str ", " n " not to be done")))
                                 (when-let [d (get chk "done")] (when (pos? d) (str "; " d " done already, before it stopped")))
                                 " — approve it to apply"))})
            {:verification (:instance v) :check chk}))))))

(defn summary
  "A verifying world's record in a line: its verdict and what it found."
  [rec]
  (let [v (fill-of rec "verdict") claims (items (fill-of rec "claims"))]
    (str (or (when (map? v) (get v "verdict")) "no verdict") "; "
         (count claims) " claim(s) checked, " (count (filter #(and (map? %) (= "holds" (get % "verdict"))) claims)) " hold; "
         (count (items (fill-of rec "faults"))) " fault(s), " (count (items (fill-of rec "corrections"))) " correction(s), "
         (count (items (fill-of rec "review_items"))) " review item(s)"
         (when-let [o (seq (get rec "mandatory_open"))] (str "; incomplete: mandatory " (str/join ", " o) " open"))
         (when-let [e (get rec "error")] (str "; error: " e)))))

(defn run
  "`frame verify WORLD [--model ID]`: with a model (its connection `conn`), run a
  verification of WORLD (`verify!`) and say what it found; without, list WORLD's
  verifications (nothing is asked)."
  [world {:keys [conn model max-steps]}]
  (if conn
    (let [{:keys [instance dir stem verified] rec :world} (verify! {:conn conn :model model :world world :max-steps max-steps})]
      (println (str instance ": " (summary rec)))
      (println (str "staged; its log " stem " in " (.getPath ^java.io.File dir)))
      (when (seq (items (fill-of rec "corrections")))
        (println (str "frame write " verified " --corrected-by " instance " writes the world with its corrections taken")))
      0)
    (let [db ((requiring-resolve 'wiki.graph.store/load-db))
          w  (strip-ref world)
          s  (render-verifications db w)]
      (if (str/blank? s)
        (println (str "no verification of " w " (frame verify " w " --model ID runs one)"))
        (print (str/triml s)))
      (flush)
      0)))
