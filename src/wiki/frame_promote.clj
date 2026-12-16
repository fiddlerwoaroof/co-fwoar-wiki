(ns wiki.frame-promote
  "Promotion: how a stereotype is changed by what a generalizer world proposes
  (ticket:dc107616; the spec's 8.2-8.3, refined by pins being commits, ticket:8d2ad4f4, and
  the changelog being computed, ticket:9fc5c1ac). A slot that makes promotion
  (:slot/makes) proposes changes to stereotypes, each as exact tx-data with the worlds it
  rests on; the harness recorded, as the world filled it, the stereotype as the world
  read it (:item/basis-commit, :item/basis-version — `wiki.frame/promotion-basis`).

  The gate, in two steps:

    frame write --apply   each promotion that holds is filed in the review queue, kind
                          promotion, its proposal held on the item (:review/promotion) —
                          never staged, never a graph/llm file. It holds when its tx-data
                          changes only the stereotype it names (`promotion-problems`), its
                          worlds are independent (the built-in validators `independent`,
                          a Datalog query, and `pinned-before`: EVD-1) and among its
                          task's data, the worlds it could read (`given`), it changes
                          something (its changelog, computed: the stereotype now and with
                          the tx-data laid over), and the stereotype has not moved since the
                          world read it (PRM-1).
    frame promote ITEM    once the operator has answered: an answer that begins with
                          \"accept\" (or yes) stages the tx-data citing the answer's fact,
                          for `stage commit` — if the stereotype has still not moved; one
                          that begins with \"reject\" (or no) stages nothing; either is
                          resolved with what was done. Any other answer is the operator's
                          critique (ticket:a189d573): recorded on the item (:review/critique),
                          which is resolved as sent back, and the command printed that runs
                          the generalizer again with the item among its data (`doc-for`
                          renders it) beside the worlds; its revised promotion says
                          \"revises\" (checked by the built-in validator revises) and is
                          filed as a new item citing the old (:review/revises). A dry run
                          unless --apply.

  Only the operator answers (PRM-3): nothing here records an answer."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame :as frame]
            [wiki.frame-changelog :as changelog]
            [wiki.graph.stage :as stage]
            [wiki.graph.store :as store]
            [wiki.review :as review]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- short-commit [c] (when c (subs c 0 (min 8 (count c)))))

;; ------------------------------------------------------------------ the basis

(defn moved
  "Why the stereotype has moved from `basis` (`frame/promotion-basis`'s map as recorded),
  being `now`, or nil where it has not: its fingerprint is another, or both name a
  commit and the commits differ."
  [basis now]
  (let [was (or (get basis "version") "absent") is (or (get now "version") "absent")
        bc  (get basis "commit") nc (get now "commit")]
    (cond (not= was is)
          (str "it was " (if (= "absent" was) "not there" (str "version " was)) " when the world read it, and is "
               (if (= "absent" is) "not there" (str "version " is)) " now")
          (and bc nc (not= bc nc))
          (str "it was read at commit " (short-commit bc) " and was last changed at " (short-commit nc) " since"))))

(defn- moved-text [target why]
  (str "the stereotype " target " changed since the promotion was composed (" why "): read it again"))

;; ------------------------------------------------------------------ the changelog

(defn- shown [v]
  (let [t (str/join " " (re-seq #"\S+" (if (string? v) v (json/write-str v))))]
    (if (> (count t) 120) (str (subs t 0 119) "…") t)))

(defn changelog-lines
  "A changelog (`changelog/changelog`) as short lines, for an item's detail."
  [{:strs [frame added removed changed]}]
  (vec (concat
        (for [{:strs [field old new]} frame] (str field ": " (shown old) " → " (shown new)))
        (for [s added] (str "slot " (get s "name") " added"))
        (for [s removed] (str "slot " (get s "name") " removed"))
        (for [{:strs [name changes]} changed {:strs [field old new]} changes]
          (str "slot " name " " field ": " (shown old) " → " (shown new))))))

(defn promotion-changelog
  "What the tx-data would change of the stereotype `target`, read in `db` now and with it
  laid over -> {:log changelog :warnings [text]}."
  [db target tx]
  (let [{over :db warnings :warnings} (frame/laid-over db tx)]
    {:log (changelog/changelog (frame/frame-map db target) (frame/frame-map over target))
     :warnings warnings}))

;; ------------------------------------------------------------------ the gate

(defn- item-entity [db item-ref] (d/entity db [:node/ref item-ref]))

(defn steps
  "The promotions a world's frame `fr` (`frame/world-map`'s) proposes, in the graph `db`:
  for each item of a slot that makes promotion, a step {:kind \"promotion\" :ref the
  stereotype :slot :item the item's ref :change :tx :basis :evidence :changelog (lines)
  :problems}. `skip` leaves out the stereotypes it names, and the steps whose ids
  (`<slot>#<n>`, or the item's ref) it names."
  [db fr skip]
  (let [world (get fr "ref")
        w     (d/entid db [:node/ref world])]
    (vec
     (for [slot (get fr "slots")
           :when (and (= "promotion" (get slot "makes")) (some? (get slot "value")))
           :let [sref    (str world "/" (get slot "name"))
                 s       (d/entid db [:node/ref sref])
                 value   (get slot "value")
                 items   (let [v (if (string? value) (try (json/read-str value) (catch Exception _ value)) value)]
                           (cond (sequential? v) (vec v) (nil? v) [] :else [v]))
                 checks  (for [v (frame/builtin-validators slot)
                               :when (#{"independent" "given" "pinned-before" "revises"} (get v "name"))]
                           [v (frame/run-validator v {:db db :world w :slot-entity s :slot slot :value items})])]
           [i it] (map-indexed vector items)
           :let [target (when (map? it) (frame/promotion-target it))
                 id     (str (get slot "name") "#" (inc i))]
           ;; left out by the stereotype it changes, or by its step's id (slot#n, or
           ;; the item's whole ref: wiki.frame-write)
           :when (not (or (skip target) (skip id) (skip (str sref "#" (inc i)))))]
       (let [iref     (str sref "#" (inc i))
             e        (item-entity db iref)
             shape    (frame/promotion-problems it)
             tx       (when (empty? shape) (try (frame/promotion-tx it db) (catch clojure.lang.ExceptionInfo x (ex-message x))))
             basis    (when e (cond-> {"version" (:item/basis-version e)}
                                (:item/basis-commit e) (assoc "commit" (:item/basis-commit e))))
             why      (when (and basis (empty? shape)) (moved basis (frame/promotion-basis db target)))
             evidence (vec (sort (keep :node/ref (:item/evidence e))))
             indep    (vec (for [[v r] checks
                                 :let [o (get r "outcome")]
                                 p (case o
                                     "violated" (for [[ir what a b] (get r "rows") :when (= ir iref)]
                                                  (str (get v "name") ": " what (when (seq a) (str " — " a)) (when (seq b) (str ", " b))))
                                     ("holds" "n/a") []
                                     [(str (get v "name") ": " o (when-let [y (get r "why")] (str " — " y)))])]
                             p))
             {:keys [log warnings]} (when (vector? tx) (promotion-changelog db target tx))
             problems (vec (concat shape
                                   (when (string? tx) [tx])
                                   (when (and (empty? shape) (nil? (:item/basis-version e)))
                                     ["the harness recorded no basis for it (a world from before promotions, or its fill was not recorded): run the generalizer again"])
                                   (when why [(moved-text target why)])
                                   indep
                                   (when (seq warnings) (map #(str "its tx-data does not apply cleanly: " %) warnings))
                                   (when (and log (zero? (get log "count")))
                                     [(str "it changes nothing of " target)])))]
         {:kind "promotion" :ref target :slot (get slot "name") :item iref :world world
          :change (str (get it "change")) :tx (when (vector? tx) tx) :basis basis :evidence evidence
          :revises (frame/revised-item it)
          :changelog (when log (changelog-lines log)) :problems problems})))))

(defn- question [{:keys [ref item change]}]
  (str "Promote the change to " ref " proposed by " item ": " change "?"))

(defn- detail [{:keys [ref basis evidence changelog revises]}]
  (str (when revises
         (str "It revises " revises ", which the operator sent back with a critique (frame promote): "
              "the generalizer was given the critique and proposed again. "))
       "Composed against " ref " "
       (if (= "absent" (get basis "version"))
         "before there was one (a new stereotype)"
         (str "version " (get basis "version")
              (if-let [c (get basis "commit")] (str " (commit " (short-commit c) ")") " (not committed)")))
       ". It would make " (count changelog) " change" (when (not= 1 (count changelog)) "s") ": "
       (str/join "; " changelog)
       ". It rests on " (count evidence) " independent worlds: " (str/join ", " evidence)
       ". Answer accept to have its tx-data staged (frame promote), or reject; it is refused if " ref
       " changes before then."))

(defn proposal
  "What a promotion item holds of a step: the JSON of :review/promotion."
  [{:keys [ref basis tx evidence world item change revises]}]
  (json/write-str (apply array-map (concat ["stereotype" ref "basis" basis "tx" tx "evidence" evidence
                                            "world" world "item" item "change" change]
                                           (when revises ["revises" revises])))))

(defn file!
  "File a step that holds in the review queue, as kind promotion -> the item's entity."
  [step]
  (review/add! {:question (question step) :kind "promotion" :detail (detail step)
                :about (vec (distinct (concat [(:ref step) (:world step)] (:evidence step) (keep :revises [step]))))
                :promotion (proposal step) :revises (:revises step)}))

(defn describe
  "A step as `frame write` prints it (without its problems)."
  [{:keys [ref changelog evidence revises]}]
  (str "file a promotion of " ref " for the operator: " (count changelog) " change(s), on "
       (count evidence) " world(s)" (when revises (str ", revising " revises))
       (apply str (for [l changelog] (str "\n    " l)))))

;; ------------------------------------------------------------------ the answer

(defn verdict
  "How an answer's words are read: :accept where its first word is accept(ed), yes or
  approve(d); :reject where it is reject(ed), no or decline(d); else nil."
  [text]
  (let [w (some-> (re-find #"[\p{L}]+" (str/lower-case (str/trim (str text)))) str)]
    (cond (#{"accept" "accepted" "yes" "approve" "approved"} w) :accept
          (#{"reject" "rejected" "no" "decline" "declined"} w) :reject)))

(defn answer
  "The operator's last answer to the item `it` -> {:fact id :text the words :verdict},
  or nil where it has none."
  [it]
  (when-let [{:keys [text] :as a} (review/last-answer it)]
    (assoc a :verdict (verdict text))))

(defn- quoted [s] (str "\"" (str/replace (str s) #"[\\\"$`]" #(str "\\" %)) "\""))

(defn rerun-command
  "The command that runs the generalizer again over a promotion sent back (the item `ref`,
  its proposal `promo`): the worlds it rested on and the item, as its task's data. The
  model is the operator's to name (ticket:a189d573)."
  [ref promo]
  (let [st (get promo "stereotype")]
    (str "bin/wiki frame run generalize-frames "
         (quoted (str "Generalize again: revise the promotion of the stereotype " st " that the operator sent back in "
                      ref ", addressing their critique, from the worlds' frames it rested on."))
         (apply str (for [d (concat (get promo "evidence") [ref])] (str " --data " d)))
         " --model ID")))

(defn promote!
  "Act on the operator's answer to the promotion item `id`, in the graph `db`. -> {:outcome
  \"accepted\" | \"rejected\" | \"refused\" | \"sent back\" | \"waiting\" | \"unclear\"
  :message text :fact id :tx tx-data :command}; with `apply?`, an accepted one's tx-data is
  staged citing the answer's fact, accepted, rejected and refused ones are resolved saying
  so, and an answer that is neither is the operator's critique: recorded on the item
  (:review/critique), which is resolved as sent back, with `:command` the generalizer's
  rerun, the critique given as its data (ticket:a189d573)."
  [db id {:keys [apply?]}]
  (let [it    (or (review/read-item id) (fail "no review item " id))
        ref   (get it ":node/ref")
        _     (when-not (= "promotion" (get it ":review/kind")) (fail ref " is not a promotion (its kind is " (get it ":review/kind") ")"))
        promo (json/read-str (or (get it ":review/promotion") (fail ref " holds no proposal")))
        target (get promo "stereotype")
        status (get it ":review/status")]
    (cond
      (= "resolved" status) (fail ref " is resolved already: " (get it ":review/resolution"))
      (= "open" status) {:outcome "waiting" :message (str ref " has not been answered: the operator answers at /ui/review")}
      :else
      (let [{:keys [fact text verdict]} (or (answer it) (fail ref " is answered, but its answer cannot be read"))
            cite (str "[[facts#" fact "]]")
            done (fn [outcome message resolution]
                   (when apply? (review/resolve! id resolution))
                   {:outcome outcome :message message :fact fact})]
        (case verdict
          :reject (done "rejected" (str "rejected (" cite "): nothing staged")
                        (str "Rejected by the operator (" cite "): nothing staged."))
          :accept
          (let [tx  (get promo "tx")
                why (moved (get promo "basis") (frame/promotion-basis db target))
                {:keys [warnings]} (when-not why (promotion-changelog db target tx))]
            (cond
              why (done "refused" (moved-text target why)
                        (str "Accepted (" cite ") but refused: " (moved-text target why) " (the generalizer runs again over it). Nothing staged."))
              (seq warnings) (fail "the tx-data of " ref " does not apply cleanly now: " (str/join "; " warnings))
              :else
              (do (when apply? (stage/add! tx {:cites [(str "facts#" fact)]}))
                  (merge (done "accepted"
                               (str "accepted (" cite "): " (count tx) " statement(s) " (if apply? "staged" "to stage")
                                    ", citing it; stage commit files them")
                               (str "Accepted by the operator (" cite "): its " (count tx) " statement(s) staged, citing it, for stage commit."))
                         {:tx tx}))))
          (if (str/blank? (str text))
            {:outcome "unclear" :fact fact
             :message (str "the answer (" cite ") has no words to read: read it and act on it by hand")}
            (let [command (rerun-command ref promo)]
              (when apply? (review/send-back! id fact (str "Sent back to the generalizer with the operator's critique (" cite
                                                           "): neither accepted nor rejected. Its rerun: " command)))
              {:outcome "sent back" :fact fact :command command
               :message (str "the answer (" cite ") neither accepts nor rejects: a critique, "
                             (if apply? "recorded on " "to be recorded on ") ref
                             ", which is resolved as sent back to the generalizer. To have it propose again, given the critique "
                             "with the worlds the promotion rested on, run the command below (the model is the operator's to name)")})))))))

(defn run
  "`frame promote ITEM [--apply]`."
  [id {:keys [apply?]}]
  (let [db (or (store/load-db) (fail "graph/db.json missing — run: wiki build-index"))
        {:keys [outcome message command]} (promote! db id {:apply? apply?})]
    (println (str (str/replace (str id) #"^(?!review:)" "review:") ": " outcome " — " message
                  (when (and (not apply?) (#{"accepted" "rejected" "refused" "sent back"} outcome)) " (a dry run: --apply does it)")))
    (when command (println (str "  " command)))
    (if (#{"unclear"} outcome) 1 0)))

;; ------------------------------------------------------------------ the warning

(defn unpromoted-warnings
  "What `stage commit` says (and does not refuse) of tx-data `xs` cited by `cites` (fact
  refs): that it changes stereotypes and cites no operator's answer to a promotion."
  [xs cites]
  (let [refs    (for [x xs] (cond (map? x) (get x ":node/ref")
                                  (and (sequential? x) (sequential? (second x))) (second (second x))))
        touched (sort (distinct (for [r refs
                                      :when (and (string? r) (str/starts-with? r "frame:") (not (str/starts-with? r "frame:task-")))]
                                  (first (str/split r #"[/!]")))))
        answers (set (for [it (review/items) :when (= "promotion" (get it ":review/kind"))
                           [_ a] (get it ":review/answer")]
                       a))
        cited   (set (map #(str/replace (str %) #"^\[\[|\]\]$" "") cites))]
    (when (and (seq touched) (not-any? answers cited))
      [(str "this changes " (str/join ", " touched) " and cites no operator's answer to a promotion: "
            "a stereotype is changed through a generalizer's proposal, accepted at /ui/review and staged by frame promote "
            "(ticket:dc107616)")])))
