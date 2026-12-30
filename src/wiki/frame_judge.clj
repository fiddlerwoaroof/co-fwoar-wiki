(ns wiki.frame-judge
  "The judge's fixed order (JDG-1, JDG-2 of [[frame-store-harness-spec]]; ticket:5f771056;
  [[frame-store-harness-for-llm-agents]], \"Judging\").

  **The judge compares summary frames, in a fixed order, and the model writes the
  reasons.** Each world's record is first made a summary frame (`summary-frame`): what it
  filled, which defaults it displaced, what it left open and what each open slot costs,
  the fatal and serious violations left unexcused, the excused ones, and the next steps
  with their total cost. The worlds are then ranked lexicographically (`rank-worlds`):

    1. no fatal violation left unexcused before any                    \"fatal\"
    2. fewer mandatory slots left open; of as many, more filled         \"mandatory_open\", \"mandatory_filled\"
    3. a lower cost of the next steps                                   \"cost\"
    4. fewer displaced defaults                                         \"displaced\"

  and worlds equal in every key are tied. The orchestrator's model is shown the ranking
  and the worlds' summaries, and chooses among the worlds tied at the top, writing why;
  a choice outside them (or of no world) is overruled for the first of those tied, and
  the overruling is recorded with its reasons. So the order is deterministic and the
  choice checkable after the fact: each world's summary frame is staged on its frame
  (:frame/summary) beside its verdict, and `frame judge TASK` ranks them again — from
  the summaries recorded and from the frames as the graph holds them now — and says
  whether the recorded choice agrees.

  The keys, as they are read from what a world records:

    - a **violation** is a deterministic validator's result violated; it is **excused**
      where its outcome is \"excused\" or it carries an excuse (the spec's §5.4,
      ticket:9f2a17e4: \"excuse\" in a result, :validation/excuse in the graph), and an
      excused one counts in no key;
    - a slot is **filled** where a fill settles it (any status but open);
    - a slot is **open** — a next step — where no fill settles it and it is mandatory or
      has no default to stand in for one (SCH-1: open is no filler and no default; a
      mandatory slot is open until filled, as `mandatory-open` has it);
    - the **cost of the next steps** is the sum, over the open slots, of each one's
      :slot/cost, and over the serious violations left unexcused, of the cost of the slot
      each is on (a patch is a step on that slot); an unset cost counts 10, dearer than
      any set one (0-9), as the agenda ranks an unset cost last; a violation of the
      frame's own counts 10;
    - a **displaced default** is a slot whose stereotype gives it a default and whose
      fill, observed or inferred, says something else (SEM-7: a default is displaced by
      any such filler). A fill with status default, or a slot left to its default, keeps
      it. Fewer is better: a frame that needed fewer overrides fits the task better."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame :as frame]
            [wiki.frame-parts :as parts]
            [wiki.graph.store :as store]))

(def unset-cost "What an open slot with no :slot/cost costs: dearer than any set one (0-9)." 10)

(defn- excused? [r]
  (or (= "excused" (get r "outcome")) (some? (get r "excuse"))))

(defn- violated? [r] (= "violated" (get r "outcome")))

(defn- as-text [v] (if (string? v) v (frame/canonical v)))

(defn summary-frame
  "A world's summary frame (JDG-1): of `st`, the stereotype it filled (its slots, as
  `frame-map` reads them: mandatory, cost, default), its `fills` ({slot status value})
  and its `validations` (results: name, grade, outcome, slot — nil for the frame's own —
  and an excuse where there is one). -> a map, every key in it: \"filled\",
  \"displaced\", \"open\" ([{slot cost mandatory}]), \"mandatory\", \"mandatory_filled\",
  \"mandatory_open\", \"fatal\" and \"serious\" (unexcused, [{slot name}]), \"excused\",
  \"next_steps\" ([{step slot cost}]) and \"cost\"."
  [st fills validations]
  (let [slots    (get st "slots")
        by-name  (into {} (map (juxt #(get % "name") identity)) slots)
        settled  (into {} (for [f fills :when (not= "open" (get f "status"))] [(get f "slot") f]))
        cost-of  (fn [sn] (if-let [s (by-name sn)] (or (get s "cost") unset-cost) unset-cost))
        mand     (filter #(true? (get % "mandatory")) slots)
        open     (vec (for [s slots
                            :let [n (get s "name")]
                            :when (and (not (settled n))
                                       (or (true? (get s "mandatory")) (nil? (get s "default"))))]
                        (cond-> {"slot" n "cost" (cost-of n)} (true? (get s "mandatory")) (assoc "mandatory" true))))
        brief    (fn [r] (cond-> {"name" (get r "name")} (get r "slot") (assoc "slot" (get r "slot"))))
        uniq     (fn [rs] (vec (distinct (map brief rs))))
        bad      (filter violated? validations)
        fatal    (uniq (filter #(and (= "fatal" (get % "grade")) (not (excused? %))) bad))
        serious  (uniq (filter #(and (= "serious" (get % "grade")) (not (excused? %))) bad))
        excused  (uniq (filter excused? validations))
        displaced (vec (for [s slots
                             :let [n (get s "name") f (settled n) dflt (get s "default")]
                             :when (and f (some? dflt) (#{"observed" "inferred"} (get f "status"))
                                        (not= (as-text dflt) (as-text (get f "value"))))]
                         n))
        steps    (into (vec (for [{:strs [slot cost]} open] {"step" (str "fill " slot) "slot" slot "cost" cost}))
                       (for [{:strs [slot name]} serious]
                         (cond-> {"step" (str "patch " (or slot "the frame") " (" name ")")
                                  "cost" (if slot (cost-of slot) unset-cost)}
                           slot (assoc "slot" slot))))]
    {"filled" (vec (for [s slots :let [n (get s "name")] :when (settled n)] n))
     "displaced" displaced
     "open" open
     "mandatory" (count mand)
     "mandatory_filled" (count (filter #(settled (get % "name")) mand))
     "mandatory_open" (vec (for [s mand :when (not (settled (get s "name")))] (get s "name")))
     "fatal" fatal
     "serious" serious
     "excused" excused
     "next_steps" steps
     "cost" (reduce + 0 (map #(get % "cost") steps))}))

(defn record-summary
  "The summary frame of a world's record (`run-world`'s: fills, validations) filling `st`,
  its templates as the slots they made; what was found in its parts is counted on the slot
  they fill."
  [st rec]
  (summary-frame (frame/laid-out st rec) (get rec "fills") (frame/all-validations rec)))

(defn summary-keys
  "A summary frame's keys, as the judge's order reads them."
  [s]
  {"fatal" (count (get s "fatal"))
   "mandatory_open" (count (get s "mandatory_open"))
   "mandatory_filled" (get s "mandatory_filled" 0)
   "cost" (get s "cost" 0)
   "displaced" (count (get s "displaced"))})

(defn- order-key
  "The keys as one vector compared lexicographically, the better first."
  [k]
  [(if (pos? (get k "fatal")) 1 0) (get k "mandatory_open") (- (get k "mandatory_filled")) (get k "cost") (get k "displaced")])

(defn rank-worlds
  "The worlds, each {:stem :summary}, in the judge's fixed order: -> [{:stem :summary
  :keys :rank}], the better first, worlds equal in every key given the same rank (1, 1,
  3 …) and kept in the order given."
  [worlds]
  (let [keyed  (map-indexed (fn [i w] (let [k (summary-keys (:summary w))] (assoc w :keys k ::order [(order-key k) i])))
                            worlds)
        sorted (sort-by ::order keyed)]
    (loop [[w & more] sorted i 1 prev nil rank 1 out []]
      (if-not w
        out
        (let [ok   (first (::order w))
              rank (if (= ok prev) rank i)]
          (recur more (inc i) ok rank (conj out (dissoc (assoc w :rank rank) ::order))))))))

(defn top
  "The stems of the worlds tied at the top of a ranking."
  [ranking]
  (mapv :stem (filter #(= 1 (:rank %)) ranking)))

(defn keys-text
  "A world's keys, in words."
  [{:strs [fatal mandatory_open mandatory_filled cost displaced]}]
  (str (if (pos? fatal) (str fatal " fatal unexcused") "no fatal unexcused")
       "; mandatory open " mandatory_open " (" mandatory_filled " filled)"
       "; next steps cost " cost
       "; displaced defaults " displaced))

(defn- names [xs f] (if (seq xs) (str/join ", " (map f xs)) "none"))

(defn ranking-text
  "A ranking as the judge is shown it and `frame judge` prints it: a line a world, its
  rank, keys and summary."
  [ranking]
  (apply str
         (for [{:keys [stem rank summary] k :keys} ranking]
           (str rank ". `" stem "`: " (keys-text k) ".\n"
                "   displaced: " (names (get summary "displaced") identity)
                "; next steps: " (names (get summary "next_steps") #(str (get % "step") " (" (get % "cost") ")"))
                (when (seq (get summary "excused")) (str "; excused: " (names (get summary "excused") #(get % "name"))))
                "\n"))))

(defn ranking-json
  "A ranking as JSON data: each world's stem, rank and keys."
  [ranking]
  (mapv (fn [{:keys [stem rank] k :keys}] {"world" stem "rank" rank "keys" k}) ranking))

(defn judge
  "Which world's frame to apply. `worlds` [{:stem :st :world}] — a world's record and
  the stereotype it filled — are ranked by the fixed order (`rank-worlds` over their
  summary frames); one world is chosen without asking; else the model (`conn`, asked as
  the orchestrator is: `wiki.frame/ask-json`, or `ask` (fn [conn task-text question]))
  is shown the ranking and chooses among those tied at the top, writing why. A choice
  outside them, or of no world, is overruled for the first of them, and said.
  -> {:choice stem :why text :runner-up stem-or-nil :ranking :summaries {stem summary}
  :overruled nil-or-text}."
  [{:keys [conn task-text worlds ask] :or {ask frame/ask-json}}]
  (let [worlds    (vec worlds)
        summaries (into {} (for [{:keys [stem st world]} worlds] [stem (record-summary st world)]))
        ranking   (rank-worlds (for [{:keys [stem]} worlds] {:stem stem :summary (summaries stem)}))
        tied      (top ranking)
        rank-of   (into {} (map (juxt :stem identity)) ranking)
        base      {:ranking ranking :summaries summaries}]
    (cond
      (= 1 (count worlds))
      (merge base {:choice (:stem (first worlds)) :why "the only world" :runner-up nil :overruled nil})

      (= 1 (count tied))
      (let [winner (first tied)
            runner (:stem (second ranking))]
        (merge base {:choice winner
                     :why (str "sole top-ranked world by the fixed order (" (keys-text (:keys (rank-of winner))) ")")
                     :runner-up runner
                     :overruled nil}))

      :else
      (let [sp      @frame/spec
            listed  (apply str (for [{:keys [stem st world]} worlds]
                                 (frame/fill-in (get sp "judge_world") {:stem stem :summary (frame/summary-md st world)})))
            answer  (ask conn task-text (frame/fill-in (get sp "judge_prompt")
                                                            {:ranking (ranking-text ranking)
                                                             :tied (str/join ", " (map #(str "`" % "`") tied))
                                                             :worlds listed}))
            said    (str (get answer "choice"))
            why     (str (get answer "why" ""))
            ok?     (some #{said} tied)
            choice  (if ok? said (first tied))
            overruled (when-not ok?
                        (str "the judge chose " (if (rank-of said) (str "`" said "`, ranked " (:rank (rank-of said)) " by the fixed order ("
                                                                         (keys-text (:keys (rank-of said))) ")")
                                                    (str "no world of this task (" (pr-str said) ")"))
                             "; overruled for `" choice "`, the first of those tied at the top ("
                             (keys-text (:keys (rank-of choice))) ")"))
            r       (str (get answer "runner_up"))
            runner  (when (and (rank-of r) (not= r choice)) r)]
        (merge base {:choice choice
                     :why (if overruled (str overruled ". The judge's reasons: " why) why)
                     :runner-up runner :overruled overruled})))))

(defn verdict-tx
  "A judgment as tx-data, on each world's frame (`worlds` [{:stem :instance}]): its
  verdict, why, and the summary frame it was ranked by (:frame/summary, canonical JSON)."
  [worlds {:keys [choice runner-up why ranking summaries]}]
  (let [rank-of (into {} (map (juxt :stem identity)) ranking)
        chosen  (rank-of choice)]
    (vec (for [{:keys [stem instance]} worlds
               :let [{:keys [rank] k :keys} (rank-of stem)]]
           (array-map ":node/ref" instance
                      ":frame/verdict" (cond (= stem choice) "chosen" (= stem runner-up) "runner-up" :else "passed-over")
                      ":frame/why" (if (= stem choice)
                                     why
                                     (str "the judge chose " choice
                                          (when chosen (str " (ranked " (:rank chosen) ")"))
                                          "; this world ranked " rank " by the fixed order: " (keys-text k)))
                      ":frame/summary" (frame/canonical (get summaries stem)))))))

;; ------------------------------------------------------------ judging again

(defn- task-ref [arg]
  (let [a (str/trim (str arg))] (if (str/starts-with? a "task:") a (str "task:" a))))

(defn- stem-of [ref] (subs ref (inc (str/last-index-of ref "/"))))

(defn task-frames
  "The worlds' frames of a task in the graph: their refs, in order."
  [db task]
  (vec (sort (map first (d/q '[:find ?r :in $ ?t :where [?te :node/ref ?t] [?f :frame/task ?te] [?f :node/ref ?r]]
                             db (task-ref task))))))

(defn graph-validations
  "The validations recorded on a world's frame and its slots: [{name grade outcome slot
  excuse}]."
  [db ref]
  (let [w (d/entid db [:node/ref ref])]
    (vec (when w
           (for [[v x] (concat (d/q '[:find ?v ?w :in $ ?w :where [?v :validation/of ?w]] db w)
                               (d/q '[:find ?v ?s :in $ ?w :where [?s :slot/of ?w] [?v :validation/of ?s]] db w))
                 :let [ve  (d/entity db v)
                       val (:validation/validator ve)
                       val (if (number? val) (d/entity db val) val)
                       se  (when (not= x w) (d/entity db x))]]
             (cond-> {"name" (:validator/name val) "grade" (:validator/grade val) "outcome" (:validation/outcome ve)}
               se (assoc "slot" (:slot/name se))
               (get ve :validation/excuse) (assoc "excuse" true)))))))

(defn- tree-validations
  "`graph-validations` of a world's frame and of the frames its slots are filled by, what was
  found in a part said of the slot it fills, as a record's are (wiki.frame/all-validations)."
  [db ref]
  (into (graph-validations db ref)
        (for [[sn part] (parts/parts db ref), v (tree-validations db part)] (assoc v "slot" sn))))

(defn graph-summary
  "A world's summary frame read from the graph now: its own fills (`world-map`), the
  stereotype it read through its pin (`pinned-stereotype`), its recorded validations."
  [db ref]
  (let [fr (frame/world-map db ref)
        st (frame/pinned-stereotype db ref)]
    (when (and fr st)
      (summary-frame (frame/with-made st fr)
                     (vec (for [s (get fr "slots") :when (contains? s "value")]
                            {"slot" (get s "name") "status" (or (get s "status") "inferred") "value" (get s "value")}))
                     (tree-validations db ref)))))

(defn recheck
  "A task's judgment ranked again, deterministically and without a model: -> {:task ref
  :worlds [{:ref :stem :verdict :why :recorded summary-or-nil :now summary}] :recorded
  ranking (from the summaries recorded, where every world has one) :now ranking (from
  the graph now) :choice stem-or-nil :agrees? (the choice among those tied at the top
  of the recorded ranking, else of the ranking now)}."
  [db task]
  (let [refs   (task-frames db task)
        worlds (vec (for [r refs :let [e (d/entity db [:node/ref r])]]
                      {:ref r :stem (stem-of r) :verdict (:frame/verdict e) :why (:frame/why e)
                       :recorded (some-> (:frame/summary e) json/read-str)
                       :now (graph-summary db r)}))
        rec    (when (and (seq worlds) (every? :recorded worlds))
                 (rank-worlds (for [w worlds] {:stem (:stem w) :summary (:recorded w)})))
        now    (rank-worlds (for [w worlds :when (:now w)] {:stem (:stem w) :summary (:now w)}))
        choice (some #(when (= "chosen" (:verdict %)) (:stem %)) worlds)]
    {:task (task-ref task) :worlds worlds :recorded rec :now now :choice choice
     :agrees? (boolean (and choice (some #{choice} (top (or rec now)))))}))

(defn render-recheck
  "A re-check as `frame judge` prints it."
  [{:keys [task worlds recorded now choice agrees?]}]
  (let [same? (and recorded (= (map (juxt :stem :rank) recorded) (map (juxt :stem :rank) now)))]
    (str "# The judgment of " task "\n\n"
         (count worlds) " world(s).\n"
         (if recorded
           (str "\n## Ranked by the summaries recorded with the verdicts\n\n" (ranking-text recorded))
           "\nNo summary was recorded with every verdict (judged before the fixed order): ranked by the graph now alone.\n")
         "\n## Ranked by the frames as the graph holds them now\n\n" (ranking-text now)
         (when recorded
           (str "\n" (if same? "The two rankings agree." "The rankings differ: the frames, their stereotype or their validations changed since the judgment.") "\n"))
         "\n## The verdict\n\n"
         (if-not choice
           "No world of this task was chosen.\n"
           (str "Chosen: `" choice "` — "
                (if agrees? "among those tied at the top: the choice agrees with the fixed order."
                    "not among those tied at the top: the choice does not agree with the fixed order.")
                "\n"
                (apply str (for [{:keys [stem verdict why]} worlds :when verdict]
                             (str "- `" stem "` " verdict ": " why "\n"))))))))

(defn run
  "wiki frame judge TASK: a judgment ranked again; exits 1 when the recorded choice
  does not agree with the fixed order."
  [task {:keys [json?]}]
  (let [db (or (store/load-db) (throw (ex-info "graph/db.json missing — run: wiki build-index" {:wiki/error true})))
        r  (recheck db task)]
    (when (empty? (:worlds r)) (throw (ex-info (str "no world's frame of " (:task r) " in the graph") {:wiki/error true})))
    (if json?
      (println (with-out-str (json/pprint {"task" (:task r) "choice" (:choice r) "agrees" (:agrees? r)
                                           "recorded" (some-> (:recorded r) ranking-json)
                                           "now" (ranking-json (:now r))})))
      (print (render-recheck r)))
    (flush)
    (if (or (nil? (:choice r)) (:agrees? r)) 0 1)))
