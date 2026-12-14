(ns wiki.frame-write
  "`frame write WORLD`: what a world's frame proposes, written as it proposed it — the
  deterministic part of applying a world ([[frame-store-harness-for-llm-agents]],
  [[facts#fda09020]], [[facts#6499c0bf]]). Each slot of the frame says what its fillers
  are (:slot/makes), and each kind is written one way:

    page    a new page: wiki/<ref>.md, its whole Markdown; never over a page that is
    edit    an exact replacement in a page: its \"old\" text, found there exactly once
            (edits of one page applied in order), replaced by its \"new\"
    graph   the graph's judgments, staged (the schema's attributes; a ref attribute's
            values made lookups; an attribute or a value the schema does not know,
            left out and said)
    review  items filed in the review queue
    promotion  a change to a stereotype: filed in the review queue as kind promotion,
            its tx-data held on the item, never staged — the operator's answer decides,
            and `frame promote` acts on it (wiki.frame-promote, ticket:dc107616)

  Every page and edit is checked against the extractions it cites (wiki.quotes).
  Without --apply nothing is written: it says what would be, and what is wrong. A
  proposal may be left out by its ref (--skip). Once it is written, the world's
  stereotype's post-apply validators (:validator/when \"applied\") are run over the
  knowledge base as applied, printed, and their results staged on the world. What it
  does not do is the session's: to read the result, say what applying came to
  (:frame/applied) and commit."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.frame :as frame]
            [wiki.frame-promote :as promote]
            [wiki.graph.present :as present]
            [wiki.graph.stage :as stage]
            [wiki.graph.store :as store]
            [wiki.namespaces :as nss]
            [wiki.quotes :as quotes]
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

(defn- strip-ref [r] (-> (str r) str/trim (str/replace #"^\[\[|\]\]$" "") (str/replace #"\|.*$" "") str/trim))

(defn- rel [f]
  (let [root (.getCanonicalPath (io/file nss/*root*)) p (.getCanonicalPath (io/file f))]
    (if (str/starts-with? p (str root "/")) (subs p (inc (count root))) p)))

;; ------------------------------------------------------------------ the plan

(defn- page-steps [slot skip]
  (for [{:strs [ref markdown] :as it} (items (get slot "value"))
        :let [ref (strip-ref ref)]
        :when (not (skip ref))]
    (let [probs (frame/item-problems (dissoc slot "reads") #{} it)]
      {:kind "page" :ref ref :slot (get slot "name")
       :file (nss/file "wiki" (str ref ".md")) :text (str markdown)
       :problems probs
       :unquoted (when (empty? probs) (quotes/unfound (str markdown)))})))

(defn- sources-of
  "The extractions cited by any of `texts`, as {name text}."
  [& texts]
  (into {} (for [n (distinct (mapcat quotes/cited-sources texts))] [n (slurp (nss/file "sources" n))])))

(defn- edit-steps
  "The edits, in order (a string replacement is literal: no $ or \\ is read in `new`); those of one page applied to what the earlier ones made of
  it, so each is checked against the text it will meet."
  [slots skip]
  (let [texts (atom {})]
    (vec
     (for [slot slots
           {:strs [ref old new why]} (items (get slot "value"))
           :let [ref (strip-ref ref)]
           :when (not (skip ref))]
       (let [f    (frame/page-file ref)
             cur  (when f (get @texts f (slurp f)))
             n    (if (and cur (seq (str old))) (count (re-seq (re-pattern (java.util.regex.Pattern/quote (str old))) cur)) 0)
             prob (cond (nil? f) (str "no page " ref)
                        (not (frame/wiki-page? f)) "not a page of the wiki: only wiki/ pages are edited"
                        (str/blank? (str old)) "no old text"
                        (= old new) "changes nothing"
                        (not= 1 n) (str "its old text occurs " n " times, not once"))]
         (when (and cur (nil? prob)) (swap! texts assoc f (str/replace-first cur (str old) (str new))))
         {:kind "edit" :ref ref :slot (get slot "name") :file (when f (io/file f)) :old (str old) :new (str new) :why why
          :problems (if prob [prob] [])
          :unquoted (when (nil? prob) (quotes/unfound (str new) (sources-of (str new) cur)))})))))

(def ^:private aliases
  "Keys a world wrote for an attribute without its namespace."
  {"type" ":entity/type" "category" ":node/category" "summary" ":node/summary" "aliases" ":entity/aliases"
   "year" ":work/year" "author" ":work/author" "authors" ":work/author" "about" ":rel/about"})

(defn graph-item
  "One judgment as tx-data in the LLM layer's form, by the schema -> {:item map-or-nil
  :dropped [text]}."
  [schema {:strs [ref other] :as it}]
  (let [ref   (strip-ref ref)
        pairs (concat (for [[k v] (dissoc it "ref" "other")] [(get aliases k k) v])
                      (when (map? other) (for [[k v] other] [k v])))
        out   (reduce
               (fn [acc [k v]]
                 (let [spec  (get schema k)
                       many? (= ":db.cardinality/many" (get spec ":db/cardinality"))
                       ref?  (= ":db.type/ref" (get spec ":db/valueType"))
                       vals  (remove #(or (nil? %) (and (string? %) (str/blank? %))) (if (sequential? v) v [v]))
                       known (get spec ":graph/values")
                       bad   (when known (remove (set known) vals))]
                   (cond
                     (not (str/starts-with? (str k) ":")) (update acc :dropped conj (str "\"" k "\" (not an attribute)"))
                     (nil? spec)        (update acc :dropped conj (str k " (not in the schema)"))
                     (#{"pipeline" "derived"} (get spec ":graph/layer")) (update acc :dropped conj (str k " (the " (get spec ":graph/layer") " layer's)"))
                     (empty? vals)      acc
                     (seq bad)          (update acc :dropped conj (str k " " (json/write-str (vec bad)) " (not one of " (str/join ", " known) ")"))
                     :else
                     (let [vals (if ref? (map #(if (string? %) [":node/ref" (strip-ref %)] %) vals) vals)]
                       (assoc-in acc [:item k] (if many? (vec vals) (first vals)))))))
               {:item (array-map ":node/ref" ref) :dropped []} pairs)]
    (if (and (seq ref) (> (count (:item out)) 1)) out (assoc out :item nil))))

(defn- graph-steps [slots skip]
  (let [schema (json/read-str (slurp (nss/file "graph" "schema.json")))]
    (vec (for [slot slots it (items (get slot "value"))
               :let [ref (strip-ref (get it "ref"))]
               :when (and (map? it) (not (skip ref)))]
           (let [{:keys [item dropped]} (graph-item schema it)]
             {:kind "graph" :ref ref :slot (get slot "name") :item item :dropped dropped
              :problems (if item [] ["nothing the schema takes"])})))))

(defn- review-steps [slots skip]
  (vec (for [slot slots {:strs [question kind about detail] :as it} (items (get slot "value"))
             :when (map? it)
             :let [about (mapv strip-ref (if (sequential? about) about (remove nil? [about])))]
             :when (not-any? skip about)]
         {:kind "review" :slot (get slot "name") :question question :kind-of (or kind "question")
          :about about :detail detail
          :problems (if (str/blank? (str question)) ["no question"] [])})))

(defn plan
  "What `frame write` would do for the world `ref`, in the graph `db` -> {:frame map
  :steps [step]}; each step's :problems, when there are any, keep it from being done."
  [db ref {:keys [skip] :or {skip #{}}}]
  (let [fr    (or (frame/world-map db ref) (frame/world-map db (str "frame:" ref))
                  (fail "no frame '" ref "' in the graph"))
        _     (when-not (= "instance" (get fr "kind")) (fail (get fr "ref") " is a stereotype, not a world's frame"))
        by    (group-by #(get % "makes") (filter #(and (get % "makes") (some? (get % "value"))) (get fr "slots")))]
    {:frame fr
     :steps (vec (concat (mapcat #(page-steps % skip) (get by "page"))
                         (edit-steps (get by "edit") skip)
                         (graph-steps (get by "graph") skip)
                         (review-steps (get by "review") skip)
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

(defn- describe-step [{:keys [kind ref file text old new item dropped question about problems unquoted] :as step}]
  (str (case kind
         "page"   (str "write " (rel file) " (" (count (remove str/blank? (str/split (str text) #"\s+"))) " words)")
         "edit"   (str "edit " (if file (rel file) ref) ": " (count old) " characters → " (count new))
         "graph"  (str "stage " ref ": " (str/join " " (rest (keys item))))
         "review" (str "file a review item about " (str/join ", " about) ": " question)
         "promotion" (promote/describe step))
       (apply str (for [p problems] (str "\n    NOT DONE: " p)))
       (apply str (for [d dropped] (str "\n    left out: " d)))
       (when (seq unquoted)
         (str "\n    quotations not found in the extractions it cites (look at them):"
              (apply str (for [q unquoted] (str "\n      \"" q "\"")))))))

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
  "`frame write WORLD [--apply] [--skip REF]…`. With --apply, once it is written, the
  world's stereotype's post-apply validators are run over the knowledge base as applied
  (`check-applied!`). `db` and `reading` (the graph before, and a function giving it after
  the write) are graph/db.json and `after-write` unless given."
  [world {:keys [apply? skip db reading] :or {reading after-write}}]
  (let [{:keys [frame steps]} (plan (or db (store/load-db) (fail "graph/db.json missing — run: wiki build-index"))
                                    world {:skip (set (map strip-ref skip))})
        bad (count (remove #(empty? (:problems %)) steps))]
    (println (str (get frame "ref") ": " (count steps) " step(s)" (when (pos? bad) (str ", " bad " not to be done"))
                  (if apply? "" " — a dry run: --apply does it")))
    (when-let [p (get frame "pin")] (println (frame/pin-text p)))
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
