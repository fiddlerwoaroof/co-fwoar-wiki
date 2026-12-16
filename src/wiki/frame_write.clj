(ns wiki.frame-write
  "`frame write WORLD`: what a world's frame proposes, written as it proposed it — the
  deterministic part of applying a world ([[frame-store-harness-for-llm-agents]],
  [[facts#fda09020]], [[facts#6499c0bf]]). Each slot of the frame says what its fillers
  are (:slot/makes), and each kind is written one way:

    page    a new page: wiki/<ref>.md, its whole Markdown; never over a page that is
    edit    an exact replacement in a page: its \"old\" text, found there exactly once
            (edits of one page applied in order), replaced by its \"new\"
    graph   the graph's judgments, staged (the schema's attributes; a ref attribute's
            values made lookups)
    review  items filed in the review queue
    promotion  a change to a stereotype: filed in the review queue as kind promotion,
            its tx-data held on the item, never staged — the operator's answer decides,
            and `frame promote` acts on it (wiki.frame-promote, ticket:dc107616)

  Each item is checked by the validators of its kind's proposal prototype (and the
  slot's own of that kind) as of now, the ones the world's fill was checked by
  (wiki.frame/item-checker, ticket:58bf9027): a fatal one refuses it with the text the
  world was given; the others are said (a quotation not found in the extractions it
  cites). Behind them, the writer's own guards. Without --apply nothing is written: it
  says what would be, and what is wrong. A proposal may be left out by its ref (--skip).
  Once it is written, the world's stereotype's post-apply validators (:validator/when
  \"applied\") are run over the knowledge base as applied, printed, and their results
  staged on the world. What it does not do is the session's: to read the result, say
  what applying came to (:frame/applied) and commit."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.frame :as frame]
            [wiki.frame-promote :as promote]
            [wiki.frame-verify :as verify]
            [wiki.frame-proposals :as proposals]
            [wiki.graph.present :as present]
            [wiki.graph.stage :as stage]
            [wiki.graph.store :as store]
            [wiki.namespaces :as nss]
            [wiki.review :as review]
            [wiki.text :as text]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- parse [v]
  (if (string? v)
    (let [t (str/trim v)]
      (if (or (str/starts-with? t "[") (str/starts-with? t "{"))
        (try (json/read-str t) (catch Exception _ v))
        v))
    v))

(defn- items [v] (let [v (parse v)] (cond (sequential? v) (vec v) (map? v) [v] :else [])))

(def ^:private strip-ref proposals/strip-ref)

(def ^{:arglists '([schema item])} graph-item
  "One judgment as tx-data, by the schema (wiki.frame-proposals/graph-item)."
  proposals/graph-item)

(defn- rel [f]
  (let [root (.getCanonicalPath (io/file nss/*root*)) p (.getCanonicalPath (io/file f))]
    (if (str/starts-with? p (str root "/")) (subs p (inc (count root))) p)))

;; ------------------------------------------------------------------ the plan
;;
;; Each item is checked by the validators its slot runs on each item (its proposal
;; prototype's, ticket:58bf9027) as of now — the ones the world's fill was checked by —
;; and refused with the same texts where a fatal one fails; what is not fatal is said.
;; A last guard is the writer's own: never over a file, only a page of wiki/ edited,
;; an edit's old text there once — what holds even where the graph has no prototypes
;; or has not seen the files yet.

(defn- checked
  "Results of an item's validators -> {:problems the fatal ones' texts :warnings the
  rest that were violated, or could not be run}."
  [results]
  {:problems (vec (for [{:strs [outcome grade rows]} results
                        :when (and (= "violated" outcome) (= "fatal" grade))
                        row rows]
                    (str row)))
   :warnings (vec (concat
                   (for [{:strs [outcome grade rows message name]} results
                         :when (and (= "violated" outcome) (not= "fatal" grade))
                         row rows]
                     (str message " (" name "): " row))
                   (for [{:strs [outcome name why]} results :when (= "error" outcome)]
                     (str name " could not be checked: " why))))})

(defn- guarded
  "`problems`, or where there are none and `guard` is a text, [guard]."
  [problems guard]
  (if (and (empty? problems) guard) [guard] problems))

(defn- indexed
  "The items of a slot's fill with their places, from 1, those `skip` names left out."
  [slot skip ref-of]
  (for [[i it] (map-indexed vector (items (get slot "value")))
        :when (not (skip (ref-of it)))]
    [(inc i) it]))

(defn- checker [db instance slot] (frame/item-checker db instance slot (items (get slot "value"))))

(defn- page-steps [db instance slot skip]
  (let [check (checker db instance slot)]
    (for [[n {:strs [ref markdown] :as it}] (indexed slot skip #(strip-ref (get % "ref")))
          :let [ref (strip-ref ref)]]
      (let [{:keys [problems warnings]} (checked (check n {}))
            file (nss/file "wiki" (str ref ".md"))]
        {:kind "page" :ref ref :slot (get slot "name") :file file :text (str markdown) :item it
         :problems (guarded problems (cond (not (proposals/slug? ref)) (str "\"" ref "\" is no page's name: a lowercase slug")
                                           (.exists file) (str ref " is a page already: propose an edit to it instead")))
         :warnings warnings}))))

(defn- edit-steps
  "The edits, in order (a string replacement is literal: no $ or \\ is read in `new`);
  those of one page applied to what the earlier ones made of it, so each is checked
  against the text it will meet."
  [db instance slots skip]
  (let [texts   (atom {})
        text-of (fn [f] (get @texts f (proposals/on-disk f)))]
    (vec
     (for [slot slots
           :let [check (checker db instance slot)]
           [n {:strs [ref old new why]}] (indexed slot skip #(strip-ref (get % "ref")))
           :let [ref (strip-ref ref)]]
       (let [{:keys [problems warnings]} (checked (check n {:text-of text-of}))
             f    (frame/page-file ref)
             wiki (frame/wiki-page? f)
             prob (guarded problems
                           (cond (not wiki) (str "no page " ref " of wiki/ to edit")
                                 (or (str/blank? (str old)) (= old new)) (str "the edit of " ref " changes nothing")
                                 (not= 1 (proposals/occurrences (text-of f) (str old)))
                                 (str "\"old\" occurs " (proposals/occurrences (text-of f) (str old)) " times in " ref ", not once")))]
         (when (empty? prob) (swap! texts assoc f (str/replace-first (text-of f) (str old) (str new))))
         {:kind "edit" :ref ref :slot (get slot "name") :file (when f (io/file f)) :old (str old) :new (str new) :why why
          :problems prob :warnings warnings})))))

(defn- graph-steps [db instance slots skip]
  (let [schema (json/read-str (slurp (nss/file "graph" "schema.json")))]
    (vec (for [slot slots
               :let [check (checker db instance slot)]
               [n it] (indexed slot skip #(when (map? %) (strip-ref (get % "ref"))))
               :when (map? it)
               :let [ref (strip-ref (get it "ref"))]]
           (let [{:keys [item dropped]} (proposals/graph-item schema it)
                 {:keys [problems warnings]} (checked (check n {}))]
             {:kind "graph" :ref ref :slot (get slot "name") :item item :dropped dropped
              :problems (guarded problems (when-not item "nothing the schema takes"))
              :warnings warnings})))))

(defn- review-steps [db instance slots skip]
  (vec (for [slot slots
             :let [check (checker db instance slot)]
             [n {:strs [question kind about detail] :as it}]
             (indexed slot (fn [about] (some skip about))
                      #(when (map? %) (let [a (get % "about")] (mapv strip-ref (if (sequential? a) a (remove nil? [a]))))))
             :when (map? it)
             :let [about (mapv strip-ref (if (sequential? about) about (remove nil? [about])))]]
         (let [{:keys [problems warnings]} (checked (check n {}))
               kind (or (not-empty kind) "question")]
           {:kind "review" :slot (get slot "name") :question question :kind-of kind
            :about about :detail detail
            :problems (guarded problems (cond (str/blank? (str question)) "no question"
                                              (not (contains? review/kinds kind)) (str "unknown kind " kind)))
            :warnings warnings}))))

(defn- making-slots
  "The slots of a world's frame `fr` that say what they make and are filled, each with
  its validators as of now (the frame read live: the world's fills, under them)."
  [db fr]
  (let [live (into {} (for [s (get (frame/frame-map db (get fr "ref")) "slots")] [(get s "name") s]))]
    (for [s (get fr "slots") :when (and (get s "makes") (some? (get s "value")))]
      (assoc s "validators" (get-in live [(get s "name") "validators"])))))

(defn plan
  "What `frame write` would do for the world `ref`, in the graph `db` -> {:frame map
  :steps [step]}; each step's :problems, when there are any, keep it from being done.
  `corrected-by`, a verification of the world (wiki.frame-verify, ticket:c2cc05a7): its
  corrections are taken in the proposals' text first (`verify/corrected`: those that do
  not apply are said in :notes and left out), so every check below meets the corrected
  text, and its review items are filed with the world's."
  [db ref {:keys [skip corrected-by] :or {skip #{}}}]
  (let [fr0   (or (frame/world-map db ref) (frame/world-map db (str "frame:" ref))
                  (fail "no frame '" ref "' in the graph"))
        _     (when-not (= "instance" (get fr0 "kind")) (fail (get fr0 "ref") " is a stereotype, not a world's frame"))
        vref  (some-> corrected-by strip-ref)
        {fr :frame vnotes :notes} (if vref (verify/corrected db fr0 vref) {:frame fr0})
        slots (making-slots db fr)
        by    (group-by #(get % "makes") slots)
        inst  (get fr "ref")
        vrev  (when vref
                (filter #(= "review" (get % "makes"))
                        (making-slots db (or (frame/world-map db vref) (fail "no frame '" vref "' in the graph")))))]
    {:frame fr
     :notes (into (vec vnotes)
                  (for [k (distinct (map #(get % "makes") slots))
                        :when (not-any? frame/per-item? (mapcat #(get % "validators") (get by k)))]
                    (str "no proposal prototype of " k " in the graph: its items are checked by the writer's own guards alone"
                         " (frame import libs/wiki/resources/wiki/frame-proposals.json stages them)")))
     :steps (vec (concat (mapcat #(page-steps db inst % skip) (get by "page"))
                         (edit-steps db inst (get by "edit") skip)
                         (graph-steps db inst (get by "graph") skip)
                         (review-steps db inst (get by "review") skip)
                         (when vref (review-steps db vref vrev skip))
                         (promote/steps db fr skip)))}))

;; ------------------------------------------------------------------ doing it

(defn apply!
  "Do the steps that hold -> the steps done."
  [steps]
  (let [ok (filter #(empty? (:problems %)) steps)]
    (doseq [{:keys [file text]} (filter #(= "page" (:kind %)) ok)]
      (io/make-parents file)
      (text/spit-whole! file (if (str/ends-with? text "\n") text (str text "\n"))))
    (doseq [[f edits] (group-by :file (filter #(= "edit" (:kind %)) ok))]
      (text/spit-whole! f (reduce (fn [t {:keys [old new]}] (str/replace-first t old new))
                                  (slurp f) edits)))
    (when-let [xs (seq (keep :item (filter #(= "graph" (:kind %)) ok)))]
      (stage/add! xs))
    (doseq [{:keys [question kind-of about detail]} (filter #(= "review" (:kind %)) ok)]
      (review/add! {:question question :kind kind-of :about about :detail detail}))
    (doseq [step (filter #(= "promotion" (:kind %)) ok)]
      (promote/file! step))
    (vec ok)))

(defn- describe-step [{:keys [kind ref file text old new item dropped question about problems warnings] :as step}]
  (str (case kind
         "page"   (str "write " (rel file) " (" (count (remove str/blank? (str/split (str text) #"\s+"))) " words)")
         "edit"   (str "edit " (if file (rel file) ref) ": " (count old) " characters → " (count new))
         "graph"  (str "stage " ref ": " (str/join " " (rest (keys item))))
         "review" (str "file a review item about " (str/join ", " about) ": " question)
         "promotion" (promote/describe step))
       (apply str (for [p problems] (str "\n    NOT DONE: " p)))
       (when (empty? problems) (apply str (for [d dropped] (str "\n    left out: " d))))
       (apply str (for [w warnings] (str "\n    look at: " w)))))

(defn after-write
  "The knowledge base as applied: graph/db.json made again from what the checkout has now
  (nothing applied to a store: there is no new commit — the pages written are laid over
  it, or folded with the rest where there is no store; the stage laid over) -> its db."
  []
  (or (:db (present/ensure! {:apply? false :quiet? true})) (store/load-db)))

(defn check-applied!
  "Run the world's stereotype's post-apply validators over `db`, the knowledge base as
  applied, print them and stage their results on the world -> the results."
  [db world]
  (let [rs (frame/applied-checks db world)]
    (if (empty? rs)
      (println (str "no validator of its stereotype is run once " world " is applied"))
      (let [tx (frame/checks-tx db world rs)]
        (println (str "what was planned, checked over the knowledge base as applied (" (count rs) " validator(s); "
                      (count tx) " result(s) staged on the world):"))
        (print (frame/render-checks rs)) (flush)
        (when (seq tx) (stage/add! tx))
        (when-let [bad (seq (filter #(= "violated" (get % "outcome")) rs))]
          (println (str (count bad) " violated: correct what was written, or say on the world why not (:frame/applied); "
                        "cleanup checks again after the index is rebuilt (frame check " world " --when applied --record)")))))
    rs))

(defn run
  "`frame write WORLD [--apply] [--skip REF]… [--corrected-by VWORLD]`. With --apply, once it is written, the
  world's stereotype's post-apply validators are run over the knowledge base as applied
  (`check-applied!`). `db` and `reading` (the graph before, and a function giving it after
  the write) are graph/db.json and `after-write` unless given."
  [world {:keys [apply? skip db reading corrected-by] :or {reading after-write}}]
  (let [{:keys [frame steps notes]} (plan (or db (store/load-db) (fail "graph/db.json missing — run: wiki build-index"))
                                    world {:skip (set (map strip-ref skip)) :corrected-by corrected-by})
        bad (count (remove #(empty? (:problems %)) steps))]
    (println (str (get frame "ref") ": " (count steps) " step(s)" (when (pos? bad) (str ", " bad " not to be done"))
                  (if apply? "" " — a dry run: --apply does it")))
    (when-let [p (get frame "pin")] (println (frame/pin-text p)))
    (doseq [n notes] (println (str "note: " n)))
    (doseq [s steps] (println (str "- " (describe-step s))))
    (when (empty? steps)
      (println "nothing to write: no slot of this frame says what it makes (:slot/makes), or none is filled"))
    (when apply?
      (let [done (apply! steps)]
        (println (str "done: " (count done) " step(s)."))
        (check-applied! (reading) (get frame "ref"))
        (println (str "Now read what was written, say what applying came to "
                      "(:frame/applied on " (get frame "ref") ", staged), and clean up after the run."))))
    0))
