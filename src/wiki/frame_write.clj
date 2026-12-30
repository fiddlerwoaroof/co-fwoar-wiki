(ns wiki.frame-write
  "`frame write WORLD`: what a world's frame proposes, written as it proposed it — the
  deterministic part of applying a world ([[frame-store-harness-for-llm-agents]],
  [[facts#fda09020]], [[facts#6499c0bf]]). Each slot of the frame says what its fillers
  are (:slot/makes), and each kind is written one way:

    page    a new page: wiki/<ref>.md, its whole Markdown; never over a page that is
    edit    an exact replacement in a page: its \"old\" text, found there exactly once
            (edits of one page applied in order), replaced by its \"new\"
    addition  paragraphs added to a page another world of the same work planned, or
            the wiki has for the work (wiki.frame-work): made once the page is there —
            under the heading it names, there exactly once, else before the page's See
            also and Sources — and the sources it cites listed in the page's Sources;
            refused, saying why, while the page is not written or its heading is gone
            (`added`)
    graph   the graph's judgments, staged (the schema's attributes; a ref attribute's
            values made lookups)
    review  items filed in the review queue
    source  a transcription from page images: a new file of sources/, where
            wiki.extract/transcription-path says, its text made of the item's pages
            (wiki.frame-transcribe/compose); never over a file — an extraction is
            cited by page and line, so a correction is filed beside it (ticket:0f6e38a3)
    promotion  a change to a stereotype: filed in the review queue as kind promotion,
            its tx-data held on the item, never staged — the operator's answer decides,
            and `frame promote` acts on it (wiki.frame-promote, ticket:dc107616)

  Each item is checked by the validators of its kind's proposal prototype (and the
  slot's own of that kind) as of now, the ones the world's fill was checked by
  (wiki.frame/item-checker, ticket:58bf9027): a fatal one refuses it with the text the
  world was given; the others are said (a quotation not found in the extractions it
  cites). Behind them, the writer's own guards. Without --apply nothing is written: it
  says what would be, and what is wrong. A step may be left out by its id, `<slot>#<n>`,
  or by the ref a proposal writes (--skip).

  The plan is what applying is permitted, not only what it shows (facts#a993e3fc,
  ticket:b6474c8d): each step needs acts on objects (`step-acts`), the steps that hold
  and are not skipped are made into a token allowing those acts and nothing else — never
  a path outside wiki/ but a new file of sources/, no code, nothing of raw/ (`caveats`, the library's `act`
  caveat) — and every write asks it first (`apply-steps!`). Recorded (`plan-tx`, each step
  a plan-step on the stage), the plan is shown, accepted or skipped step by step, and
  applied under the request's token narrowed to it by the apply view (`check!`,
  `apply-recorded!`: POST /api/frame-check, /api/frame-apply).
  Once it is written, the world's stereotype's post-apply validators (:validator/when
  \"applied\") are run over the knowledge base as applied, printed, and their results
  staged on the world. What it does not do is the session's: to read the result, say
  what applying came to (:frame/applied) and commit."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.cap :as cap]
            [wiki.frame :as frame]
            [wiki.frame-promote :as promote]
            [wiki.frame-verify :as verify]
            [wiki.frame-proposals :as proposals]
            [wiki.frame-transcribe :as transcribe]
            [wiki.graph.pipeline :as pipeline]
            [wiki.graph.present :as present]
            [wiki.graph.stage :as stage]
            [wiki.graph.store :as store]
            [wiki.namespaces :as nss]
            [wiki.review :as review]
            [wiki.text :as text]
            [wiki.writes :as writes]))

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
  "The items of a slot's fill with their places, from 1, those `skip` names left out:
  by what `by-ref?` says of the item (the ref it writes is skipped), or by the step's
  id — `<slot>#<n>`, the item's place in its slot's fill, stable for a given world — or
  the item's whole ref, `<world>/<slot>#<n>`."
  [instance slot skip by-ref?]
  (let [sn (get slot "name")]
    (for [[i it] (map-indexed vector (items (get slot "value")))
          :let [id (str sn "#" (inc i))]
          :when (not (or (by-ref? it) (skip id) (skip (str instance "/" id))))]
      [(inc i) it])))

(defn- by-ref [skip ref-of] (fn [it] (boolean (skip (ref-of it)))))

;; (a slot of one thing is checked as that thing, by its type: only the steps are a list)
(defn- checker [db instance slot]
  (let [v (parse (get slot "value"))]
    (frame/item-checker db instance slot (if (map? v) v (items v)))))

(defn- page-steps [db instance slot skip]
  (let [check (checker db instance slot)]
    (for [[n {:strs [ref markdown] :as it}] (indexed instance slot skip (by-ref skip #(strip-ref (get % "ref"))))
          :let [ref (strip-ref ref)]]
      (let [{:keys [problems warnings]} (checked (check n {}))
            file (nss/file "wiki" (str ref ".md"))]
        {:kind "page" :id (str (get slot "name") "#" n) :ref ref :slot (get slot "name") :file file :text (str markdown) :item it
         :problems (guarded problems (cond (not (proposals/slug? ref)) (str "\"" ref "\" is no page's name: a lowercase slug")
                                           (.exists file) (str ref " is a page already: propose an edit to it instead")))
         :warnings warnings}))))

(defn edited
  "A page's text `t` with one edit made as `frame write` makes it: `old` replaced by `new`,
  literally, where it occurs exactly once -> the new text, or nil where it does not (the
  edit is refused). What applied an edit and what replays it (wiki.frame-cleanup) both
  make it so."
  [t old new]
  (when (= 1 (proposals/occurrences (str t) (str old)))
    (str/replace-first (str t) (str old) (str new))))

(defn- edit-steps
  "The edits, in order (a string replacement is literal: no $ or \\ is read in `new`);
  those of one page applied to what the earlier ones made of it, so each is checked
  against the text it will meet (`texts`, an atom of {file text}: what the plan has made
  of each page so far)."
  [db instance slots skip texts]
  (let [text-of (fn [f] (get @texts f (proposals/on-disk f)))]
    (vec
     (for [slot slots
           :let [check (checker db instance slot)]
           [n {:strs [ref old new why]}] (indexed instance slot skip (by-ref skip #(strip-ref (get % "ref"))))
           :let [ref (strip-ref ref)]]
       (let [{:keys [problems warnings]} (checked (check n {:text-of text-of}))
             f    (frame/page-file ref)
             wiki (frame/wiki-page? f)
             prob (guarded problems
                           (cond (not wiki) (str "no page " ref " of wiki/ to edit")
                                 (or (str/blank? (str old)) (= old new)) (str "the edit of " ref " changes nothing")
                                 (not= 1 (proposals/occurrences (text-of f) (str old)))
                                 (str "\"old\" occurs " (proposals/occurrences (text-of f) (str old)) " times in " ref ", not once")))]
         (when (empty? prob) (swap! texts assoc f (edited (text-of f) old new)))
         {:kind "edit" :id (str (get slot "name") "#" n) :ref ref :slot (get slot "name") :file (when f (io/file f)) :old (str old) :new (str new) :why why
          :problems prob :warnings warnings})))))

(defn- md-headings
  "The headings of a Markdown text's `lines`, none in a fenced block -> [{:line index
  :level :text}]."
  [lines]
  (let [fenced (volatile! false)]
    (vec (keep-indexed (fn [i l]
                         (cond (re-find #"^\s*(```|~~~)" l) (do (vswap! fenced not) nil)
                               @fenced nil
                               :else (when-let [[_ h t] (re-matches #"(#{1,6})\s+(.*?)\s*#*\s*" l)]
                                       {:line i :level (count h) :text t})))
                       lines))))

(defn- heading-name [s] (str/lower-case (str/trim (str/replace (str s) #"^#+\s*|\s*#+$" ""))))

(def ^:private closing-sections "The sections a page ends with: an addition goes before them." #{"see also" "sources"})

(defn added
  "A page's text `t` with an addition made as `frame write` makes it -> {:text the new
  text}, or {:why} where it is not made. The paragraphs `markdown` are put at the end of
  the section under the heading `under` (its words, with or without its #s; the case of
  letters not compared), which the page must hold exactly once — else, where no heading
  is named, before the first of the page's closing sections (See also, Sources), or at
  its end. Each source the paragraphs cite ([[source:…]], [[raw:…]]) that the page's
  Sources section does not name is listed there. Not made where the paragraphs are
  blank, or the page holds them already (an addition is made once). What applies an
  addition, what tries a batch in memory (wiki.frame-collisions) and what replays it
  (wiki.frame-cleanup) all make it so."
  [t markdown under]
  (let [md    (str/trim (str markdown))
        t     (str t)
        lines (vec (str/split t #"\n" -1))
        lines (if (and (> (count lines) 1) (= "" (peek lines))) (pop lines) lines)
        heads (md-headings lines)
        end   (count lines)
        named (when-not (str/blank? (str under))
                (filterv #(= (heading-name under) (heading-name (:text %))) heads))]
    (cond
      (str/blank? md) {:why "it adds nothing: no paragraphs are given"}
      (str/includes? t md) {:why "the page holds these paragraphs already"}
      (and named (not= 1 (count named)))
      {:why (str "the heading \"" (str/trim (str under)) "\" is on the page " (count named) " times, not once")}
      :else
      (let [at     (if named
                     (let [{:keys [line level]} (first named)]
                       (or (some #(when (and (> (:line %) line) (<= (:level %) level)) (:line %)) heads) end))
                     (or (some #(when (closing-sections (heading-name (:text %))) (:line %)) heads) end))
            trim   (fn [ls] (loop [ls (vec ls)] (if (and (seq ls) (str/blank? (peek ls))) (recur (pop ls)) ls)))
            before (trim (subvec lines 0 at))
            after  (subvec lines at)
            lines  (vec (concat before (when (seq before) [""]) (str/split-lines md) (when (seq after) [""]) after))
            ;; the sources it cites that the page's Sources do not name
            heads  (md-headings lines)
            src    (first (filter #(= "sources" (heading-name (:text %))) heads))
            lines  (if-not src
                     lines
                     (let [stop  (or (some #(when (and (> (:line %) (:line src)) (<= (:level %) (:level src))) (:line %)) heads) (count lines))
                           have  (str/join "\n" (subvec lines (:line src) stop))
                           cited (distinct (map second (re-seq #"\[\[((?:source|raw):[^\]|#]+)" md)))
                           lack  (remove #(str/includes? have (str "[[" %)) cited)
                           body  (trim (subvec lines 0 stop))]
                       (if (empty? lack)
                         lines
                         (vec (concat body (map #(str "- [[" % "]]") lack) (when (< stop (count lines)) [""]) (subvec lines stop))))))]
        {:text (str (str/join "\n" lines) "\n")}))))

(defn- addition-steps
  "The additions, in order, each to what the edits and the additions before it made of
  its page (`texts`, as `edit-steps` leaves it): not to be done while the page is not
  written, or where `added` says why not."
  [db instance slots skip texts]
  (let [text-of (fn [f] (get @texts f (proposals/on-disk f)))]
    (vec
     (for [slot slots
           :let [check (checker db instance slot)]
           [n it] (indexed instance slot skip (by-ref skip #(when (map? %) (strip-ref (get % "ref")))))
           :let [{:strs [ref markdown under why]} (when (map? it) it)
                 ref (strip-ref ref)]]
       (let [{:keys [problems warnings]} (checked (check n {:text-of text-of}))
             f    (proposals/target-file ref)
             wiki (frame/wiki-page? f)
             t    (when wiki (text-of f))
             out  (when t (added t markdown under))
             prob (guarded problems
                           (cond (not wiki) (str "no page " ref " of wiki/ to add to")
                                 (nil? t) (str ref " is not written yet: an addition is made once its page is (apply the world that plans it first)")
                                 (:why out) (str "nothing is added to " ref ": " (:why out))))]
         (when (and (empty? prob) out) (swap! texts assoc f (:text out)))
         {:kind "addition" :id (str (get slot "name") "#" n) :ref ref :slot (get slot "name") :file (when f (io/file f))
          :markdown (str markdown) :under (when-not (str/blank? (str under)) (str under)) :why why
          :problems prob :warnings warnings})))))

(defn- graph-steps [db instance slots skip]
  (let [schema (json/read-str (slurp (nss/file "graph" "schema.json")))]
    (vec (for [slot slots
               :let [check (checker db instance slot)]
               [n it] (indexed instance slot skip (by-ref skip #(when (map? %) (strip-ref (get % "ref")))))
               :when (map? it)
               :let [ref (strip-ref (get it "ref"))]]
           (let [{:keys [item dropped]} (proposals/graph-item schema it)
                 {:keys [problems warnings]} (checked (check n {}))]
             {:kind "graph" :id (str (get slot "name") "#" n) :ref ref :slot (get slot "name") :item item :dropped dropped
              :problems (guarded problems (when-not item "nothing the schema takes"))
              :warnings warnings})))))

(defn- review-steps [db instance slots skip]
  (vec (for [slot slots
             :let [check (checker db instance slot)]
             [n {:strs [question kind about detail] :as it}]
             (indexed instance slot skip
                      (fn [it] (boolean (when (map? it)
                                          (let [a (get it "about")] (some skip (map strip-ref (if (sequential? a) a (remove nil? [a])))))))))
             :when (map? it)
             :let [about (mapv strip-ref (if (sequential? about) about (remove nil? [about])))]]
         (let [{:keys [problems warnings]} (checked (check n {}))
               kind (or (not-empty kind) "question")]
           {:kind "review" :id (str (get slot "name") "#" n) :slot (get slot "name") :question question :kind-of kind
            :about about :detail detail
            :problems (guarded problems (cond (str/blank? (str question)) "no question"
                                              (not (contains? review/kinds kind)) (str "unknown kind " kind)))
            :warnings warnings}))))

(defn- source-steps
  "The transcriptions from page images, each the new file of sources/ it is filed as,
  its text made of its pages (`transcribe/compose`)."
  [db instance slots skip]
  (vec (for [slot slots
             :let [check (checker db instance slot)]
             [n it] (indexed instance slot skip (by-ref skip #(when (map? %) (strip-ref (get % "ref")))))
             :let [path (when (map? it) (transcribe/source-path (get it "ref")))
                   file (when path (nss/file "sources" path))]]
         (let [{:keys [problems warnings]} (checked (check n {}))]
           {:kind "source" :id (str (get slot "name") "#" n) :ref (when path (str "source:" path)) :slot (get slot "name")
            :file file :item it
            :text (when (and file (map? it)) (transcribe/compose it (transcribe/old-text it) instance))
            :problems (guarded problems (cond (nil? path) "a transcription is filed under sources/ (its ref a source: ref)"
                                              (.exists ^java.io.File file) (str "sources/" path " exists: never written over")))
            :warnings warnings}))))

(defn- making-slots
  "The slots of a world's frame `fr` that say what they make and are filled, each with
  its validators as of now (the frame read live: the world's fills, under them)."
  [db fr]
  (let [live (into {} (for [s (get (frame/frame-map db (get fr "ref")) "slots")] [(get s "name") s]))]
    (for [s (get fr "slots") :when (and (get s "makes") (some? (get s "value")))]
      (assoc s "validators" (get-in live [(get s "name") "validators"])))))

;; A page a step links to must be there when the plan is applied (ticket:408609db): a page
;; of wiki/ now, or one a step of the plan makes. A link to any other — a page planned and
;; never written, as the world of task:683a5498a7b3 left aquinas-st-i-ii-q97, custom and
;; dispensation — keeps the step from being done, before anything is applied, where the
;; post-apply check (planned-exists) could only say so after.

(defn- wiki-links
  "The pages of wiki/ `text` links to (`[[ref]]`, `[[ref|label]]`, `[[ref#heading]]`: a link
  with no namespace, and not a special — the index, the journals), as the pipeline reads
  links (wiki.graph.pipeline/links-in)."
  [text]
  (vec (distinct (for [r (pipeline/links-in (str text))
                       :let [r (first (str/split (str r) #"#" 2))]
                       :when (and (seq r) (not (str/includes? r ":")) (not (contains? nss/specials r)))]
                   r))))

(defn dangling
  "The links of `step` (a page's whole text; an edit's new text, less what its old text linked
  to already; what an addition adds) to pages that are not in wiki/ and that no step makes (`made`, the refs the
  plan's page steps write) -> [ref]."
  [{:keys [kind ref text old new markdown]} made]
  (let [links (case kind
                "page" (wiki-links text)
                "edit" (remove (set (wiki-links old)) (wiki-links new))
                "addition" (wiki-links markdown)
                [])]
    (vec (for [r links :when (not (or (= r ref) (made r) (proposals/page-file r)))] r))))

(defn- dangling-problem [refs]
  (str "links " (str/join ", " (map #(str "[[" % "]]") refs))
       (if (= 1 (count refs)) ", a page" ", pages")
       " that wiki/ does not have and no step of the plan makes: write the page in a step, or leave the link out"))

(defn- held-to-links
  "Each step of `steps` with the links it would leave dangling (`dangling`) among its
  problems: the pages made are those of the page steps that are done or to be done."
  [steps made-already]
  (let [made (into (set made-already) (keep #(when (and (= "page" (:kind %)) (empty? (:problems %))) (:ref %)) steps))]
    (mapv (fn [s] (if-let [bad (seq (dangling s made))] (update s :problems (fnil conj []) (dangling-problem bad)) s)) steps)))

(defn- verified-id
  "The id of a step a verification `vref` adds to the world's plan (its review item `id`,
  `<slot>#<n>` of the verifying world): `verified-<its task>-<slot>#<n>`, never the id of
  a step of the world's own — the world's review_items#1 and its verification's once were
  one record, so a resumed world's applied review item settled the verification's
  (the Summa's resume; ticket:0c0ebf86), and one verification's never another's."
  [vref id]
  (let [task (second (re-find #"^frame:task-([^/]+)/" (str vref)))]
    (str "verified-" (or task (str/replace (strip-ref vref) #"[^A-Za-z0-9_-]" "-")) "-" id)))

(defn plan
  "What `frame write` would do for the world `ref`, in the graph `db` -> {:frame map
  :steps [step]}; each step's :problems, when there are any, keep it from being done.
  `corrected-by`, a verification of the world (wiki.frame-verify, ticket:c2cc05a7): its
  corrections are taken in the proposals' text first (`verify/corrected`: those that do
  not apply are said in :notes and left out), so every check below meets the corrected
  text, and its review items are filed with the world's.
  Each step has an :id, `<slot>#<n>` (its item's place in its slot's fill: stable for a
  given world), and its :world. `skip` leaves out a step by its id (or its item's whole
  ref), or by the ref it writes (a page's, an edit's, a judgment's, a review item's
  about, a promotion's stereotype). A page or an edit that links a page wiki/ lacks and no
  step makes is not to be done (`dangling`; a page a step of the plan already done made is
  in wiki/ by then)."
  [db ref {:keys [skip corrected-by] :or {skip #{}}}]
  (let [fr0   (or (frame/world-map db ref) (frame/world-map db (str "frame:" ref))
                  (fail "no frame '" ref "' in the graph"))
        _     (when-not (= "instance" (get fr0 "kind")) (fail (get fr0 "ref") " is a stereotype, not a world's frame"))
        vref  (some-> corrected-by strip-ref)
        {fr :frame vnotes :notes} (if vref (verify/corrected db fr0 vref) {:frame fr0})
        slots (making-slots db fr)
        by    (group-by #(get % "makes") slots)
        inst  (get fr "ref")
        texts (atom {})
        vrev  (when vref
                (filter #(= "review" (get % "makes"))
                        (making-slots db (or (frame/world-map db vref) (fail "no frame '" vref "' in the graph")))))]
    {:frame fr
     :notes (into (vec vnotes)
                  (for [k (distinct (map #(get % "makes") slots))
                        :when (not-any? frame/per-item? (mapcat #(get % "validators") (get by k)))]
                    (str "no proposal prototype of " k " in the graph: its items are checked by the writer's own guards alone"
                         " (frame import libs/wiki/resources/wiki/frame-proposals.json stages them)")))
     :steps (held-to-links
             (vec (for [s (concat (mapcat #(page-steps db inst % skip) (get by "page"))
                                  (edit-steps db inst (get by "edit") skip texts)
                                  (addition-steps db inst (get by "addition") skip texts)
                                  (graph-steps db inst (get by "graph") skip)
                                  (review-steps db inst (get by "review") skip)
                                  (source-steps db inst (get by "source") skip)
                                  ;; the verification's review items, by ids of their own: a step id of
                                  ;; the world's (`<slot>#<n>`, no world named) skips the world's step
                                  ;; only, never the verification's of the same slot and place
                                  (when vref
                                    (->> (review-steps db vref vrev (set (remove #(and (str/includes? % "#") (not (str/includes? % "/"))) skip)))
                                         (map #(assoc % :id (verified-id vref (:id %))))
                                         (remove #(contains? skip (:id %)))))
                                  (map #(assoc % :id (subs (str (:item %)) (inc (count inst)))) (promote/steps db fr skip)))]
                    (assoc s :world inst)))
             [])}))

;; ------------------------------------------------------------------ the capability
;;
;; The plan is what applying is permitted, not only what it shows (facts#a993e3fc): each
;; step says what doing it needs — an act on an object, as the `act` caveat lists it
;; (co.fwoar.moldable.cap) — and the steps accepted are made into a token that allows
;; those acts and nothing else. Every write below asks that token first, of the object it
;; is about to write; a step it does not cover is refused, and said. Nothing that is not
;; a page of wiki/, or a new file of sources/, is ever an act of a plan (no code, nothing
;; of raw/): such a step is left out of the token, so it is refused however it was
;; proposed.

(defn step-acts
  "What doing `step` needs -> [[act ref] ...]: write or edit the page's file (its path,
  wiki/<page>.md; an addition edits the page it adds to), stage judgments of a ref, file a review item about each ref it is
  about (the world, where it names none), promote a stereotype, file a transcription
  as a new file of sources/ (`transcribe`, its path sources/<name>)."
  [{:keys [kind file ref about world]}]
  (case kind
    "page"      [["write" (if file (rel file) (str "wiki/" ref ".md"))]]
    ("edit" "addition") [["edit" (if file (rel file) (str ref))]]
    "graph"     [["stage" (str ref)]]
    "review"    (if (seq about) (mapv #(vector "review" %) about) [["review" (str world)]])
    "promotion" [["promote" (str ref)]]
    "source"    [["transcribe" (if file (rel file) (str/replace-first (str ref) #"^source:" "sources/"))]]
    []))

(defn act-text "An act as a step's record and the caveat write it: act=ref." [[act ref]] (str act "=" ref))

(defn- act-of [t] (let [i (str/index-of (str t) "=")] (when i [(subs t 0 i) (subs t (inc i))])))

(defn uncoverable
  "Why the act [act ref] is never part of a plan's capability, or nil where it may be:
  a file written or edited is a page of wiki/ (its path wiki/….md, made canonical:
  nothing under libs/, src/, plugins/, scripts/ or raw/, no code); a transcription is a
  new text file of sources/ (sources/….txt, no file there now: an extraction is never
  written over, and nothing of raw/ ever is); a judgment is never staged on a frame (a
  stereotype changes only by a promotion)."
  [[act ref]]
  (let [ref (str ref)]
    (case act
      "transcribe" (cond (not (and (str/starts-with? ref "sources/") (str/ends-with? ref ".txt")
                                   (not (str/includes? ref "..")) (not (str/includes? ref "//"))))
                         (str ref " is not a new text file of sources/: a transcription is filed nowhere else (nothing of raw/, no code)")
                         (.exists (nss/file ref))
                         (str ref " exists: a plan never writes over a file of sources/ (an extraction is cited by page and line)"))
      ("write" "edit") (when-not (and (str/starts-with? ref "wiki/") (str/ends-with? ref ".md")
                                      (not (str/includes? ref "..")))
                         (str ref " is not a page of wiki/: a plan writes no other file (no code, nothing of raw/)"))
      "stage"   (when (or (str/blank? ref) (str/starts-with? ref "frame:"))
                  (str "a judgment of " (if (str/blank? ref) "nothing" ref) " is not staged: a frame changes only by a promotion"))
      ("review" "promote" "record") (when (str/blank? ref) (str "an act " act " of nothing"))
      (str "no act " act))))

(defn caveats
  "The capability the plan of `world` is made into, from its steps that hold (no
  :problems), or the acts given (`[[act ref] ...]`, a recorded plan's) -> {:caveats
  [`allow apply`, `act …`, a note] :acts the acts it allows :uncovered [[step-id act
  why]]}. A step with an act that cannot be covered (`uncoverable`) gives nothing; its
  others are left out with it. The world's own record (`record=<world>`: what applying
  came to, staged on the world) is always allowed."
  ([world steps] (caveats world steps nil))
  ([world steps given]
   (let [judged (for [s steps :when (empty? (:problems s))]
                  [s (keep (fn [a] (when-let [why (uncoverable a)] [(:id s) a why])) (step-acts s))])
         acts   (distinct (concat (or given (for [[s bad] judged :when (empty? bad) a (step-acts s)] a))
                                  [["record" world]]))
         acts   (remove uncoverable acts)]
     {:caveats ["allow apply"
                (str "act " (str/join "," (for [[a r] acts] (cap/act-item a r))))
                (str "note the plan of " world)]
      :acts (vec acts)
      :uncovered (vec (mapcat second judged))})))

(defn permitting
  "(fn [act ref]) asking a list of caveats alone (no token, no signature): what the plan
  allows, for a caller that holds no token — frame write's own steps, a test."
  [cvs]
  (fn [act ref] (cap/permits? {:caveats cvs} {:op "apply" :act (str act) :ref (str ref)})))

(defn minting
  "(fn [caveats]) -> (fn [act ref]): the capability `frame write --apply` is done under —
  a token minted with the knowledge base's root secret, carrying the plan's caveats (the
  command line holds the secret; the server narrows the request's token instead)."
  [cvs]
  (cap/acts (cap/mint cvs)))

;; ------------------------------------------------------------------ doing it

(defn- refusal
  "Why `step` is not done under `may?`, or nil: its first problem, else the first act
  the capability does not allow."
  [step may?]
  (or (first (:problems step))
      (some (fn [[a r]] (when-not (may? a r) (str "the capability it is applied under does not allow " a " " r)))
            (step-acts step))))

(defn- do-step!
  "Write one step; `texts` holds the pages edited so far. -> nil, or why it could not be
  done after all (the writer's guards, asked again as it writes)."
  [{:keys [kind file text old new item question kind-of about detail markdown under] :as step} texts]
  (case kind
    "page"   (if (.exists (io/file file))
               (str (rel file) " exists now: never written over")
               (do (io/make-parents file)
                   (text/spit-whole! file (if (str/ends-with? text "\n") text (str text "\n")))
                   nil))
    "edit"   (let [t (get @texts file (slurp file))
                   n (proposals/occurrences t old)]
               (if (not= 1 n)
                 (str "\"old\" occurs " n " times in " (rel file) " now, not once")
                 (do (swap! texts assoc file (edited t old new)) nil)))
    "addition" (let [t (get @texts file (proposals/on-disk file))
                     {:keys [why] new-text :text} (when t (added t markdown under))]
                 (cond (nil? t) (str (rel file) " is not written yet: an addition is made once its page is")
                       why (str "nothing is added to " (rel file) " now: " why)
                       :else (do (swap! texts assoc file new-text) nil)))
    "graph"  (do (when item (stage/add! [item])) nil)
    "review" (do (review/add! {:question question :kind kind-of :about about :detail detail}) nil)
    "promotion" (do (promote/file! step) nil)
    "source" (if (.exists (io/file file))
               (str (rel file) " exists now: never written over")
               (do (io/make-parents file) (text/spit-whole! file text) nil))
    (str "no step of kind " kind)))

(defn apply-steps!
  "Do the steps of a plan, each only where it holds and `may?` — (fn [act ref]), the
  capability the plan was made into — allows every act it needs -> {:done [step]
  :refused [[step why]]}. Edits of one page, then the additions to it, are made in order,
  each to what the earlier made of it, and written once."
  [steps may?]
  (let [texts (atom {})
        out   (reduce (fn [acc s]
                        (if-let [why (or (refusal s may?) (do-step! s texts))]
                          (update acc :refused conj [s why])
                          (update acc :done conj s)))
                      {:done [] :refused []} steps)]
    (doseq [[f t] @texts] (text/spit-whole! f t))
    out))

(defn apply!
  "Do the steps that hold -> the steps done: under the capability they themselves make
  (`caveats` of their own acts), or `may?` where it is given."
  ([steps] (apply! steps (permitting (:caveats (caveats (:world (first steps)) steps)))))
  ([steps may?] (:done (apply-steps! steps may?))))

(defn- describe-head
  "What a step does, in a line (a promotion's change log left out)."
  [{:keys [kind ref file text old new item question about markdown under] :as step}]
  (case kind
    "page"   (str "write " (rel file) " (" (count (remove str/blank? (str/split (str text) #"\s+"))) " words)")
    "edit"   (str "edit " (if file (rel file) ref) ": " (count old) " characters → " (count new))
    "addition" (str "add to " (if file (rel file) ref) (if under (str ", under \"" under "\"") ", before its closing sections") ": "
                    (count (remove str/blank? (str/split (str markdown) #"\s+"))) " words")
    "graph"  (str "stage " ref ": " (str/join " " (rest (keys item))))
    "review" (str "file a review item about " (str/join ", " about) ": " question)
    "promotion" (first (str/split-lines (promote/describe step)))
    "source" (let [ps (filter map? (get item "pages")) imgs (count (filter #(not= "extraction" (get % "from")) ps))]
               (str "file " (if file (rel file) ref) ", transcribed from page images (" (count ps) " page(s), "
                    imgs " from images" (when-let [c (get item "corrects")] (str "; corrects " (strip-ref c) ", kept as it is")) ")"))
    (str kind " " ref)))

(defn- describe-step [{:keys [kind id dropped problems warnings] :as step}]
  (str "[" id "] "
       (if (= "promotion" kind) (promote/describe step) (describe-head step))
       (apply str (for [p problems] (str "\n    NOT DONE: " p)))
       (when (empty? problems) (apply str (for [d dropped] (str "\n    left out: " d))))
       (apply str (for [w warnings] (str "\n    look at: " w)))))

;; ------------------------------------------------------------------ the record
;;
;; The plan recorded, so that it can be shown and decided on (the apply view): each step
;; an entity `<world>/<slot>#<n>!step` on the stage (:step/*, type plan-step) — what it
;; does, the acts it needs, its problems and warnings as checked, the reviewer's decision
;; (accepted, or skipped: the `change` command, `change!`), and what applying it came to.
;; A record is a judgment as of a commit, as a validation is; checking again records the
;; plan anew (a decision kept), and a step the plan no longer has is withdrawn.

(defn step-ref "The record of the step `id` of `world`." [world id] (str world "/" id "!step"))

(defn- head-commit []
  (let [{:keys [exit out]} (sh/sh "git" "--no-optional-locks" "rev-parse" "HEAD" :dir (str nss/*root*))]
    (when (zero? exit) (str/trim out))))

(defn recorded
  "The plan of `world` as `db` holds it -> [{:ref :id :order :kind :does :acts
  [[act ref]] :problems :warnings :decision :outcome :why}], in its order."
  [db world]
  (if-let [w (d/entid db [:node/ref world])]
    (->> (d/q '[:find [?s ...] :in $ ?w :where [?s :step/of ?w]] db w)
         (map #(d/entity db %))
         (map (fn [e] {:ref (:node/ref e) :id (:step/id e) :order (:step/order e) :kind (:step/kind e)
                       :does (:step/does e) :acts (vec (sort-by act-text (keep act-of (:step/acts e))))
                       :problems (vec (sort (:step/problem e))) :warnings (vec (sort (:step/warning e)))
                       :decision (:step/decision e) :outcome (:step/outcome e) :why (:step/why e)}))
         (sort-by (juxt #(or (:order %) 0) :id))
         vec)
    []))

(defn- many-tx
  "Retractions of what the record `e` holds of the many-valued `attr` that `now` does not."
  [ref e attr now]
  (vec (for [v (sort (get e (keyword (subs attr 1)))) :when (not (contains? (set now) v))]
         [":db/retract" [":node/ref" ref] attr v])))

(def settled-outcomes
  "What applying a step came to that is never planned again: done (a world resumed after part
  of its plan was applied is applied from where it was left, ticket:0c0ebf86, and nothing
  done is done again), or skipped (the reviewer's decision). A step refused is planned again
  when the plan is checked again: it was not applied, and checked as of now it may hold."
  #{"done" "skipped"})

(defn plan-tx
  "tx-data recording `steps` (a `plan`'s, nothing skipped) as the plan of `world` in `db`,
  checked at `commit`: each step's record, a decision already made kept (else accepted),
  its outcome planned, numbered after the steps applying has settled; a step recorded before
  that the plan no longer has, withdrawn — unless applying settled it (done, refused,
  skipped): that record stands, as what was done."
  [db world steps commit]
  (let [rec  (into {} (map (juxt :id identity)) (recorded db world))
        ids  (set (map :id steps))
        base (reduce max 0 (keep #(when (settled-outcomes (:outcome %)) (:order %)) (vals rec)))]
    (vec
     (concat
      (mapcat
       (fn [i {:keys [id problems warnings] :as s}]
         (let [ref  (step-ref world id)
               e    (some->> (d/entid db [:node/ref ref]) (d/entity db))
               acts (mapv act-text (step-acts s))
               iref (str world "/" id)]
           (concat
            (when e
              (concat (many-tx ref e ":step/acts" acts) (many-tx ref e ":step/problem" problems)
                      (many-tx ref e ":step/warning" warnings)
                      (when (:step/why e) [[":db/retract" [":node/ref" ref] ":step/why" (:step/why e)]])))
            [(apply array-map
                    (mapcat identity
                            (remove (comp nil? second)
                                    [[":node/ref" ref] [":step/of" [":node/ref" world]]
                                     [":step/item" (when (d/entid db [:node/ref iref]) [":node/ref" iref])]
                                     [":step/id" id] [":step/order" (+ base (inc i))] [":step/kind" (:kind s)] [":step/does" (describe-head s)]
                                     [":step/acts" (not-empty acts)] [":step/problem" (not-empty (vec problems))]
                                     [":step/warning" (not-empty (vec warnings))]
                                     [":step/decision" (or (get-in rec [id :decision]) "accepted")]
                                     [":step/outcome" "planned"] [":step/as-of" commit]])))])))
       (range) steps)
      (for [[id r] (sort-by key rec) :when (and (not (ids id)) (not= "withdrawn" (:outcome r)) (not (settled-outcomes (:outcome r))))]
        {":node/ref" (:ref r) ":step/outcome" "withdrawn"})))))

(defn- outcomes
  "tx-data recording what applying came to on the plan of `world`: each step `done`,
  each `refused` ([step why]) with its why, each step `skipped` (its decision so) — of
  the steps `has?` says are recorded; `commit` (where there is one) what it was done at."
  [world {:keys [done refused]} skipped commit has?]
  (let [one (fn [id & kvs] (cond-> (apply array-map ":node/ref" (step-ref world id) kvs)
                             commit (assoc ":step/as-of" commit)))]
    (vec (concat (for [s done :when (has? (:id s))] (one (:id s) ":step/outcome" "done"))
                 (for [[s why] refused :when (has? (:id s))] (one (:id s) ":step/outcome" "refused" ":step/why" (str why)))
                 (for [id (sort skipped) :when (has? id)] (one id ":step/decision" "skipped" ":step/outcome" "skipped"))))))

(defn outcome-tx
  "`apply-steps!`'s result `out` and the steps `skipped` (ids) as tx-data on the plan of
  `world` recorded in `db` (a step it has no record of is not recorded)."
  [db world out skipped commit]
  (outcomes world out skipped commit #(d/entid db [:node/ref (step-ref world %)])))

(defn staged-decision
  "What the stage says last of the decision on the step `ref`, or nil where it says
  nothing: what a change to it is compared with (`change!`), ahead of the graph as last
  built."
  [ref]
  (some #(when (and (map? %) (= ref (get % ":node/ref")) (contains? % ":step/decision"))
           (get % ":step/decision"))
        (rseq (vec (stage/items)))))

(defn change!
  "A view's change to a step of a plan (co.fwoar.moldable.change has checked it against
  the graph and held it to the moves of :step/decision): its decision, staged. Compared
  again with what the stage says of it last, under the stage's lock being taken by
  add!; nothing but a step's decision is changed from a view."
  [{:keys [ref attr old new]} _who]
  (when-not (and (= attr ":step/decision") (str/ends-with? (str ref) "!step"))
    (throw (ex-info (str attr " of " ref " is not changed from a view") {:status 400})))
  (let [last-staged (staged-decision ref)]
    (when (and last-staged (not= last-staged old))
      (throw (ex-info (str ref " is " last-staged ", not " old) {:status 409 :current last-staged})))
    (writes/step! (stage/file))
    (stage/add! [{":node/ref" ref ":step/decision" new}])
    {"ref" ref "attr" attr "new" new}))

;; ------------------------------------------------------------------ the apply view's routes

(defn- applied? [rec] (boolean (some #(= "done" (:outcome %)) rec)))

(defn- verified-by
  "The verification the apply view's plan is corrected by: the world's verification
  (wiki.frame-verify/verifications) that has a verdict, the last by ref where there are
  several; nil where there is none."
  [db world]
  (some-> (filter #(get % "verdict") (verify/verifications db world)) last (get "ref")))

(defn as-planned
  "The world's frame as its plan takes it (`plan`): its proposals with the corrections of
  the verification it is corrected by taken in their text (`verified-by`), else as it was
  filled -> the frame map, or nil where there is no such world. What was applied is this,
  not the world as it was filled: cleanup reads it so (wiki.frame-cleanup/the-run)."
  [db world]
  (when-let [fr (frame/world-map db world)]
    (if-let [vref (some-> (verified-by db world) strip-ref)]
      (:frame (verify/corrected db fr vref))
      fr)))

(defn check!
  "The apply view's Check (POST /api/frame-check): before the world is applied, its plan
  checked as of now and recorded (`plan-tx`, staged); once applied, the world's
  stereotype's post-apply validators run over `db` — the knowledge base as it now is —
  and their results staged on the world. -> what it came to, JSON-ready.

  A world applied in part whose plan has something left that could be applied — a step no
  apply has seen (a world resumed after its first steps were applied, its new fills new
  steps; ticket:0c0ebf86), or one refused before that holds now — has what is not done
  checked and recorded as the next steps of the same plan: the steps done stay done and
  are never planned again (\"done\" says how many), nor are those skipped."
  [db world]
  (let [rec     (recorded db world)
        by-id   (into {} (map (juxt :id identity)) rec)
        settled (set (keep #(when (settled-outcomes (:outcome %)) (:id %)) rec))
        rest    (when (applied? rec)
                  (:steps (plan db world {:skip settled :corrected-by (verified-by db world)})))
        fresh   (filter (fn [s] (let [r (by-id (:id s))]
                                  (or (nil? r) (= "withdrawn" (:outcome r))
                                      (and (= "refused" (:outcome r)) (empty? (:problems s))))))
                        rest)]
    (if (and (applied? rec) (empty? fresh))
      (let [rs (frame/applied-checks db world)
            tx (frame/checks-tx db world rs)]
        (when (seq tx) (stage/add! tx))
        {"world" world "checked" "applied" "validators" (count rs)
         "violated" (count (filter #(= "violated" (get % "outcome")) rs))})
      (let [steps (or rest (:steps (plan db world {:corrected-by (verified-by db world)})))
            tx    (plan-tx db world steps (head-commit))]
        (when (seq tx) (stage/add! tx))
        (cond-> {"world" world "checked" "plan" "steps" (count steps)
                 "not_to_be_done" (count (remove #(empty? (:problems %)) steps))}
          (applied? rec) (assoc "done" (count (filter #(= "done" (:outcome %)) rec))))))))

(defn check-cli
  "`frame write WORLD --check`: the apply view's Check (`check!`) from the command line, over
  graph/db.json (the graph and the stage as the command began), asking no model — a run's plan checked again from
  its fills, with its verification's corrections (the Summa's resume recorded 0 steps;
  ticket:0c0ebf86). Prints what it came to and the plan as recorded."
  [world]
  (let [world (strip-ref world)
        db    (or (store/load-db) (fail "graph/db.json missing — run: wiki build-index"))
        mark  (stage/mark)
        chk   (check! db world)
        db'   (:db (frame/laid-over db (stage/since mark)))
        rec   (recorded db' world)]
    (println (str world ": " (if (= "applied" (get chk "checked"))
                               (str "nothing is left to apply; " (get chk "validators" 0) " post-apply validator(s) run, "
                                    (get chk "violated" 0) " violated (staged)")
                               (str (get chk "steps") " step(s) recorded as the plan, " (get chk "not_to_be_done" 0) " not to be done"
                                    (when-let [d (get chk "done")] (str "; " d " done already")) " (staged)"))))
    (when-let [v (verified-by db' world)] (println (str "corrected by " v)))
    (doseq [{:keys [id outcome problems does]} rec]
      (println (str "- [" id "] " outcome (when does (str ": " does))
                    (apply str (for [p problems] (str "\n    NOT DONE: " p))))))
    0))

(defn apply-recorded!
  "The apply view's Apply (POST /api/frame-apply): the plan of `world` as it was recorded
  and decided on, applied. The capability is made of the recorded steps accepted — their
  acts, those that held when checked — and `derive` (fn [caveats]) -> (fn [act ref])
  makes it a token (the server: the request's own token narrowed by them); then the plan
  is made again as of now, the skipped steps left out, and each step done only as that
  token allows: a step not in the plan as checked, or with an act the recorded one did not
  have, is refused. What it came to is recorded on the steps (staged). Refused (409) when
  nothing is recorded or nothing recorded is left to apply. Only the steps recorded as
  planned are done: one done before (a world applied in part, then resumed) is never done
  again — what is applied is the rest, the next steps of the same plan. -> {\"done\" ids \"refused\"
  [[id why]] \"skipped\" ids}."
  [db world derive]
  (let [rec (recorded db world)]
    (when (empty? rec)
      (throw (ex-info (str "the plan of " world " is not checked: check it first (it is what applying may do)") {:status 409})))
    (when-not (some #(= "planned" (:outcome %)) rec)
      (throw (ex-info (str world " is applied already: nothing of its plan is left to apply") {:status 409})))
    (let [live    (filter #(= "planned" (:outcome %)) rec)
          settled (set (keep #(when (not= "planned" (:outcome %)) (:id %)) rec))
          skipped (set (keep #(when (= "skipped" (:decision %)) (:id %)) live))
          taken   (filter #(and (not= "skipped" (:decision %)) (empty? (:problems %))) live)
          cvs     (:caveats (caveats world nil (mapcat :acts taken)))
          may?    (derive cvs)
          known   (set (map :id live))
          {:keys [steps]} (plan db world {:skip (into skipped settled) :corrected-by (verified-by db world)})
          out     (apply-steps! (for [s steps]
                                  (if (known (:id s)) s
                                      (update s :problems conj "not in the plan as it was checked: check it again")))
                                may?)]
      (stage/add! (outcome-tx db world out skipped (head-commit)))
      {"world" world
       "done" (mapv :id (:done out))
       "refused" (mapv (fn [[s why]] [(:id s) why]) (:refused out))
       "skipped" (vec (sort skipped))})))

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
  "`frame write WORLD [--apply] [--record] [--skip STEP|REF]… [--corrected-by VWORLD]`. With --apply each step is
  done under the capability the plan is made into (`caveats`: its steps that hold, those
  skipped left out — `mint`, (fn [caveats]) -> (fn [act ref]), makes it a token; by
  default one minted with the root secret, `minting`), and once it is written the
  world's stereotype's post-apply validators are run over the knowledge base as applied
  (`check-applied!`). --record stages the plan's record (`plan-tx`; with --apply, what
  applying came to on each step) for the apply view. `db` and `reading` (the graph
  before, and a function giving it after the write) are graph/db.json and `after-write`
  unless given."
  [world {:keys [apply? record? skip db reading mint corrected-by] :or {reading after-write mint minting}}]
  (let [db0 (or db (store/load-db) (fail "graph/db.json missing — run: wiki build-index"))
        skip (set (map strip-ref skip))
        {:keys [frame steps notes]} (plan db0 world {:skip skip :corrected-by corrected-by})
        inst (get frame "ref")
        ;; what applying settled already (a world applied in part, resumed: ticket:0c0ebf86)
        ;; is said as it was recorded, and neither applied nor recorded again: its old text
        ;; is gone from the page, being applied, so checked now it would read NOT DONE
        outcome (into {} (keep #(when (settled-outcomes (:outcome %)) [(:id %) (:outcome %)])) (recorded db0 inst))
        settled (filterv #(outcome (:id %)) steps)
        steps (filterv #(not (outcome (:id %))) steps)
        bad (count (remove #(empty? (:problems %)) steps))
        {cvs :caveats :keys [acts uncovered]} (caveats inst steps)]
    (println (str inst ": " (count steps) " step(s)" (when (pos? bad) (str ", " bad " not to be done"))
                  (when (seq settled) (str ", besides " (count settled) " applied or skipped already"))
                  (when (seq skip) (str ", " (count skip) " left out by --skip"))
                  (if apply? "" " — a dry run: --apply does it")))
    (when-let [p (get frame "pin")] (println (frame/pin-text p)))
    (doseq [n notes] (println (str "note: " n)))
    (doseq [s settled] (println (str "- [" (:id s) "] " (describe-head s) " — " (outcome (:id s)) " already, as recorded")))
    (doseq [s steps] (println (str "- " (describe-step s))))
    (when (empty? steps)
      (println "nothing to write: no slot of this frame says what it makes (:slot/makes), or none is filled"))
    (println (str "the capability it is applied under: " (count acts) " act(s) — "
                  (str/join ", " (map act-text acts))))
    (doseq [[id a why] uncovered] (println (str "  not covered: [" id "] " (act-text a) " — " why)))
    ;; the plan as it is recorded: every step (the skipped too, recorded as skipped), with
    ;; the corrections taken that are applied (those given, else its verification's, as
    ;; the apply view's Check takes them), and worked out before anything is written — a
    ;; plan worked out after its own writing finds each step's work there already
    (when (and record? (not apply?))
      (let [n (stage/add! (plan-tx db0 inst (:steps (plan db0 inst {:skip (set (keys outcome)) :corrected-by (or corrected-by (verified-by db0 inst))})) (head-commit)))]
        (println (str "recorded the plan on the stage (" n " statement(s) staged): the apply view shows it"))))
    (when apply?
      (let [all (when record? (:steps (plan db0 inst {:skip (set (keys outcome)) :corrected-by (or corrected-by (verified-by db0 inst))})))
            {:keys [done refused] :as out} (apply-steps! steps (mint cvs))]
        (doseq [[s why] refused] (println (str "  refused: [" (:id s) "] " why)))
        (println (str "done: " (count done) " step(s)."))
        (when record?
          (let [planned (set (map :id steps))
                commit  (head-commit)]
            (stage/add! (concat (plan-tx db0 inst all commit)
                                (outcomes inst out (remove planned (map :id all)) commit (constantly true)))))
          (println "recorded what applying came to on each step (staged)"))
        (check-applied! (reading) inst)
        (println (str "Now read what was written, say what applying came to "
                      "(:frame/applied on " inst ", staged), and clean up after the run."))))
    0))
