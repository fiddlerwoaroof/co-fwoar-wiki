(ns wiki.frame-collisions
  "Before a batch of worlds is applied: where their plans meet (ticket e8f60ae6).

  Every world's plan is made against the wiki as it is, so two worlds of a batch may
  edit the same page, and the second to be applied meets a page the first changed.
  `frame write` refuses an edit whose \"old\" text is not on its page exactly once — it
  never misapplies one — but the refusal is found only at apply. This check finds it
  before: for a set of worlds, each page more than one of them edits; whether the texts
  they replace overlap on the page as it is; and, tried in memory with what `frame
  write` itself does to a text (`wiki.frame-write/edited`), whether each world's edits
  still apply after the other's — so that a batch can be put in an order that works, or
  the worlds that cannot both be applied are known. It also lists a new page two worlds
  both propose (the second would be refused: the page exists), and an edit that does
  not apply to its page even alone.

  An addition (a part of a work adding to a page another part planned, or the wiki has:
  wiki.frame-work) is tried the same way, with what `frame write` makes one with
  (`wiki.frame-write/added`): against the page as it is, or — where the page is not
  written yet — as the world of the batch that plans it proposes it, and that world is
  put before the one that adds. The worlds of one work are taken in the order of their
  parts where nothing else decides.

  It reads the worlds' frames in the graph and the pages on disk, asks no model and
  writes nothing: `wiki frame collisions WORLD…`."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame :as frame]
            [wiki.frame-work :as work]
            [wiki.frame-proposals :as proposals]
            [wiki.frame-write :as frame-write]
            [wiki.graph.store :as store]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- items [v]
  (let [v (if (string? v) (try (json/read-str v) (catch Exception _ nil)) v)]
    (cond (sequential? v) (vec v) (map? v) [v] :else [])))

(defn proposed
  "What the world `ref` proposes to do to pages, from its frame in `db` -> {:world
  :edits [{:world :step :ref :old :new}] :additions [{:world :step :ref :markdown :under}]
  :pages [{:world :step :ref :markdown}] :reviews [{:world :step :question :about
  [ref]}]}: the items of its slots that make edits, additions, pages and review items,
  each step named as `frame write` names it (`<slot>#<n>`)."
  [db ref]
  (let [fr (or (frame/world-map db ref) (frame/world-map db (str "frame:" ref)) (fail "no frame '" ref "' in the graph"))
        w  (get fr "ref")
        of (fn [makes]
             (for [s (get fr "slots") :when (and (= makes (get s "makes")) (some? (get s "value")))
                   [i it] (map-indexed vector (items (get s "value"))) :when (map? it)]
               [(str (get s "name") "#" (inc i)) it]))]
    (when-not (= "instance" (get fr "kind")) (fail w " is a stereotype, not a world's frame"))
    {:world w
     :edits (vec (for [[step {:strs [ref old new]}] (of "edit")]
                   {:world w :step step :ref (proposals/strip-ref ref) :old (str old) :new (str new)}))
     :additions (vec (for [[step {:strs [ref markdown under]}] (of "addition")]
                       {:world w :step step :ref (proposals/strip-ref ref) :markdown (str markdown)
                        :under (when-not (str/blank? (str under)) (str under))}))
     :pages (vec (for [[step {:strs [ref markdown]}] (of "page")]
                   {:world w :step step :ref (proposals/strip-ref ref) :markdown (str markdown)}))
     :reviews (vec (for [[step {:strs [question about]}] (of "review")]
                     {:world w :step step :question (str question)
                      :about (mapv proposals/strip-ref (if (sequential? about) about (remove nil? [about])))}))}))

(defn- applied
  "`text` after `edits` — edits and additions (those with :markdown), a world's edits
  before its additions as `frame write` orders them — as `frame write` makes them ->
  {:text :refused #{step}}: an edit whose old text is not there exactly once, or an
  addition `added` does not make, is refused and the text left."
  [text edits]
  (reduce (fn [acc {:keys [step old new markdown under] :as e}]
            (if-let [t (if (contains? e :markdown)
                         (:text (frame-write/added (:text acc) markdown under))
                         (frame-write/edited (:text acc) old new))]
              (assoc acc :text t)
              (update acc :refused conj step)))
          {:text (str text) :refused #{}} (sort-by #(if (contains? % :markdown) 1 0) edits)))

(defn- span
  "Where an edit's old text stands in `text`, [from to), where it is there exactly once."
  [text {:keys [old] :as e}]
  (when (and (not (contains? e :markdown)) (= 1 (proposals/occurrences text old)))
    (let [i (.indexOf ^String text ^String old)] [i (+ i (count old))])))

(defn- order
  "The worlds in an order that satisfies every [before after], keeping the order given
  where nothing decides -> [world], or nil where the constraints make a cycle."
  [worlds constraints]
  (loop [left (vec worlds) out []]
    (if (empty? left)
      out
      (let [free (first (filter (fn [w] (not-any? (fn [[a b]] (and (= b w) (some #{a} left))) constraints)) left))]
        (when free (recur (vec (remove #{free} left)) (conj out free)))))))

(defn- task-of "The task a world's frame is of, by its ref (nil for another ref)." [world]
  (second (re-matches #"frame:task-([0-9a-f]+)/.*" (str world))))

(defn- apart?
  "May worlds `a` and `b` both be applied? Not two worlds of one task: they are the
  candidates the judge chooses between, and only the chosen one is applied."
  [a b]
  (let [ta (task-of a)] (not (and ta (= ta (task-of b))))))

(def review-likeness
  "How alike two review items' questions are, at least, to be reported as repeating one
  another: the share of their words (of four letters or more) that both have."
  0.3)

(defn- question-words [q]
  (set (filter #(>= (count %) 4) (re-seq #"[\p{L}\p{N}]+" (str/lower-case (str q))))))

(defn review-repeats
  "Review items of different worlds that repeat one another — report only: nothing is
  refused or changed by it (how many items a world may file is the operator's to
  say). Two items repeat where their questions are alike: of the words either has
  (those of four letters or more), the share both have is `review-likeness` or more —
  1 where the questions are the same but for case and punctuation. The bound is low on
  purpose: it was set where the parts of one work asked one question of the work in
  two wordings, and a pair listed that is not a repeat costs a glance. -> [{\"a\"
  {\"world\" \"step\" \"question\"} \"b\" {…} \"about\" [the refs both name] \"likeness\"
  0–1}], the most alike first."
  [proposals]
  (let [items (vec (mapcat :reviews proposals))
        said  (fn [{:keys [world step question]}] (array-map "world" world "step" step "question" question))]
    (vec (sort-by (juxt #(- (get % "likeness")) #(get-in % ["a" "world"]) #(get-in % ["a" "step"]))
                  (for [[i a] (map-indexed vector items) b (subvec items (inc i))
                        :when (and (not= (:world a) (:world b)) (apart? (:world a) (:world b)))
                        :let [wa (question-words (:question a)) wb (question-words (:question b))
                              both (count (filter wb wa)) either (count (into wa wb))
                              like (if (zero? either) 0.0 (/ (double both) either))
                              about (vec (sort (filter (set (:about b)) (distinct (:about a)))))]
                        :when (and (seq wa) (>= like review-likeness))]
                    (array-map "a" (said a) "b" (said b) "about" about
                               "likeness" (/ (Math/round (* 100.0 like)) 100.0)))))))

(defn collisions
  "Where the plans of several worlds meet. `proposals` are `proposed`'s maps, in the
  order the worlds were named; `text-of` gives a page's text now by its ref (nil where
  there is no such page); `works`, where given, are the works the worlds are parts of
  ([{:work ref :worlds [world], in the order of their parts}]). -> a JSON-shaped map:

    \"worlds\"        the worlds, as named
    \"pages\"         each page more than one world edits: {\"ref\", \"worlds\", \"pairs\"}, a
                    pair for every two of its worlds: {\"a\", \"b\", \"overlap\" (do texts
                    they replace overlap on the page as it is), \"a_then_b\", \"b_then_a\"
                    (the steps of the second that are refused after the first's, though
                    they apply to the page as it is — empty where that order works),
                    \"verdict\": independent (either order), ordered (one order only:
                    \"first\" says which world), or conflict (neither)}
    \"stale\"         each edit that does not apply to its page even alone: {\"world\",
                    \"step\", \"ref\", \"occurrences\" (of its old text; nil where there is no
                    page)}; an addition that does not: the same with \"why\" (the page is
                    not written and no world of the batch plans it; its heading is not
                    there once; the page holds it already)
    \"additions\"     each addition: {\"world\", \"step\", \"ref\", \"under\", \"after\" (the world
                    of the batch that plans its page, which is applied first; nil where
                    the page is written already)}
    \"works\"         the works the worlds are parts of, each with its worlds in the
                    order of their parts
    \"planned_twice\" each new page more than one world proposes: {\"ref\", \"worlds\"}
    \"order\"         the worlds in an order in which every `ordered` pair applies and
                    every addition comes after the world that plans its page — the
                    worlds of one work in the order of their parts where nothing else
                    decides — or nil where those orders contradict one another
    \"conflicts\"     how many pairs neither order applies
    \"reviews_repeated\" review items of different worlds that repeat one another
                    (`review-repeats`): report only

  Two worlds of one task are never a pair: they are candidates for the same work, of
  which one is applied."
  ([proposals text-of] (collisions proposals text-of nil))
  ([proposals text-of works]
  (let [worlds (mapv :world proposals)
        ;; a page not written yet is read as the world of the batch that plans it proposes it
        plans  (reduce (fn [m {:keys [ref world markdown]}] (if (contains? m ref) m (assoc m ref {:world world :text (str markdown)})))
                       {} (mapcat :pages proposals))
        on-disk text-of
        text-of (fn [ref] (or (on-disk ref) (get-in plans [ref :text])))
        adds   (vec (mapcat :additions proposals))
        waits  (fn [{:keys [ref world]}]
                 (let [p (get-in plans [ref :world])] (when (and p (not= p world) (nil? (on-disk ref)) (apart? p world)) p)))
        edits  (concat (mapcat :edits proposals) adds)
        by-ref (group-by :ref edits)
        refs   (sort (keys by-ref))
        alone  (into {} (for [ref refs :let [t (text-of ref)]]
                          [ref (into {} (for [[w es] (group-by :world (by-ref ref))]
                                          [w (if t (:refused (applied t es)) (set (map :step es)))]))]))
        stale  (vec (for [ref refs
                          {:keys [world step old markdown under] :as e} (by-ref ref)
                          :when (contains? (get-in alone [ref world]) step)
                          :let [t (text-of ref)]]
                      (if (contains? e :markdown)
                        (array-map "world" world "step" step "ref" ref "occurrences" nil
                                   "why" (cond (nil? t) "its page is not written, and no world named plans it"
                                               ;; (after the world's own edits of the page, as frame write makes it)
                                               :else (or (:why (frame-write/added (:text (applied t (remove #(contains? % :markdown)
                                                                                                           (filter #(= world (:world %)) (by-ref ref)))))
                                                                                  markdown under))
                                                         "it does not apply after the additions before it")))
                        (array-map "world" world "step" step "ref" ref
                                   "occurrences" (when t (proposals/occurrences t old))))))
        after  (fn [ref t x y]
                 ;; the steps of y refused after x's edits, that apply to the page as it is
                 (let [ex (filter #(= x (:world %)) (by-ref ref))
                       ey (filter #(= y (:world %)) (by-ref ref))]
                   (vec (sort (remove (get-in alone [ref y]) (:refused (applied (:text (applied t ex)) ey)))))))
        pages  (vec (for [ref refs
                          :let [ws (filterv (set (map :world (by-ref ref))) worlds) t (text-of ref)]
                          :when (and t (> (count ws) 1))]
                      (array-map
                       "ref" ref "worlds" ws
                       "pairs" (vec (for [[i a] (map-indexed vector ws) b (subvec ws (inc i)) :when (apart? a b)]
                                      (let [spans (fn [w] (keep #(span t %) (filter #(= w (:world %)) (by-ref ref))))
                                            over  (boolean (some (fn [[af at]] (some (fn [[bf bt]] (and (< af bt) (< bf at))) (spans b))) (spans a)))
                                            ab    (after ref t a b)
                                            ba    (after ref t b a)]
                                        (array-map "a" a "b" b "overlap" over "a_then_b" ab "b_then_a" ba
                                                   "verdict" (cond (and (empty? ab) (empty? ba)) "independent"
                                                                   (or (empty? ab) (empty? ba)) "ordered"
                                                                   :else "conflict")
                                                   "first" (cond (and (empty? ab) (seq ba)) a (and (empty? ba) (seq ab)) b))))))))
        pairs  (mapcat #(get % "pairs") pages)
        twice  (vec (for [[ref ps] (sort-by key (group-by :ref (mapcat :pages proposals)))
                          :let [ws (filterv (set (map :world ps)) worlds)]
                          :when (some (fn [a] (some #(and (not= a %) (apart? a %)) ws)) ws)]
                      (array-map "ref" ref "worlds" ws)))
        pages  (filterv #(seq (get % "pairs")) pages)
        works  (vec (for [{:keys [work] ws :worlds} works
                          :let [ws (filterv (set worlds) ws)] :when (seq ws)]
                      (array-map "work" work "worlds" ws)))
        ;; the worlds as named, those of one work in the order of their parts
        named  (reduce (fn [ord {ws "worlds"}]
                         (let [at (keep-indexed (fn [i w] (when (some #{w} ws) i)) ord)]
                           (reduce (fn [o [i w]] (assoc o i w)) ord (map vector at ws))))
                       worlds works)]
    (array-map "worlds" worlds "pages" pages "stale" stale "planned_twice" twice
               "additions" (vec (for [{:keys [world step ref under] :as a} adds]
                                  (array-map "world" world "step" step "ref" ref "under" under "after" (waits a))))
               "works" works
               "order" (order named (distinct (concat (for [{:strs [a b first verdict]} pairs :when (= "ordered" verdict)]
                                                        (if (= first a) [a b] [b a]))
                                                      (for [a adds :let [p (waits a)] :when p] [p (:world a)]))))
               "conflicts" (count (filter #(= "conflict" (get % "verdict")) pairs))
               "reviews_repeated" (review-repeats proposals)))))

(defn render
  "The collisions, as text."
  [{:strs [worlds pages stale planned_twice order conflicts reviews_repeated additions works]}]
  (str (count worlds) " world(s); " (count pages) " page(s) more than one of them edits; " conflicts " conflict(s)\n"
       (apply str (for [{:strs [ref pairs]} pages {:strs [a b overlap verdict first a_then_b b_then_a]} pairs]
                    (str "  " ref ": " a " and " b " — " verdict
                         (case verdict
                           "ordered"  (str ": apply " first " first (after the other, refused: "
                                           (str/join ", " (if (= first a) b_then_a a_then_b)) ")")
                           "conflict" (str ": whichever is applied second has steps refused (" (str/join ", " (distinct (concat a_then_b b_then_a))) ")")
                           "")
                         (when overlap "; the texts they replace overlap") "\n")))
       (apply str (for [{:strs [world step ref occurrences why]} stale]
                    (str "  " world " " step ": does not apply to " ref " as it is ("
                         (cond why why
                               (nil? occurrences) "no such page"
                               :else (str "its old text occurs " occurrences " times, not once")) ")\n")))
       (apply str (for [{:strs [world step ref after]} additions :when after]
                    (str "  " world " " step ": adds to " ref ", which " after " plans: apply that world first\n")))
       (apply str (for [{:strs [work worlds]} works :when (> (count worlds) 1)]
                    (str "  " work ": its parts' worlds, in order: " (str/join " " worlds) "\n")))
       (apply str (for [{:strs [ref worlds]} planned_twice]
                    (str "  " ref ": a new page " (count worlds) " worlds propose (" (str/join ", " worlds) "): only the first applied writes it\n")))
       (cond (nil? order) "no order applies every ordered pair: their orders contradict one another\n"
             (not= order worlds) (str "an order that applies: " (str/join " " order) "\n")
             :else "")
       (when (seq reviews_repeated)
         (str (count reviews_repeated) " pair(s) of review items that repeat one another (reported only):\n"
              (apply str (for [{:strs [a b about likeness]} reviews_repeated]
                           (str "  " (get a "world") " " (get a "step") " and " (get b "world") " " (get b "step")
                                (when (seq about) (str ", about " (str/join ", " about))) " (" likeness "): "
                                (get a "question") "\n")))))))

(defn works-of
  "The works in `db` that `worlds` are parts of -> [{:work ref :worlds [world], in the
  order of their parts}], by ref: the works' frames (instances of the stereotype work)
  whose parts name one of them."
  [db worlds]
  (let [named (set worlds)]
    (vec (for [ref (sort (d/q '[:find [?r ...] :in $ ?st :where [?p :node/ref ?st] [?f :frame/prototype ?p] [?f :node/ref ?r]]
                              db work/stereotype-ref))
               :let [ws (vec (keep #(named (get % "world")) (:parts (work/work-map db ref))))]
               :when (seq ws)]
           {:work ref :worlds ws}))))

(defn report
  "The collisions of `worlds` (their frames' refs) in `db`, the pages read as the
  working tree has them (`collisions`, with the works they are parts of)."
  [db worlds]
  (let [ps (mapv #(proposed db %) (distinct worlds))]
    (collisions ps
                (fn [ref] (let [f (frame/page-file ref)] (when (frame/wiki-page? f) (proposals/on-disk f))))
                (works-of db (map :world ps)))))

(defn waiting
  "The worlds in `db` whose plans wait to be applied -> their frames' refs, sorted:
  each world that is not applied and not retired and was either chosen for its task or
  recorded as a part of a work (wiki.frame-work)."
  [db]
  (vec (sort (d/q '[:find [?r ...]
                    :where [?f :frame/kind "instance"] [?f :frame/task _] [?f :node/ref ?r]
                    (not [?f :frame/applied _]) (not [?f :frame/retired true])
                    (or [?f :frame/verdict "chosen"]
                        [_ :item/world ?f])]
                  db))))

(defn said
  "Where the plans that wait meet, as a drawing is given it (wiki.ui's :collisions
  capability; GET /api/collisions): `report` of the worlds `waiting` in `db`, with
  \"tasks\": what each world's task asks, by the world's ref."
  [db]
  (let [worlds (waiting db)]
    (assoc (report db worlds)
           "tasks" (into (sorted-map)
                         (for [w worlds]
                           [w (str (d/q '[:find ?t . :in $ ?w :where [?f :node/ref ?w] [?f :frame/task ?k] [?k :task/text ?t]] db w))])))))

(defn run
  "wiki frame collisions WORLD… [--json] -> exit code: 0 where every world's edits and
  additions can be applied in some one order, 1 where a pair conflicts, an edit or an
  addition is stale, a page is proposed twice or no order serves."
  [worlds {:keys [json]}]
  (when (empty? worlds) (fail "which worlds: frame collisions WORLD…"))
  (let [db  (or (store/load-db) (fail "graph/db.json missing — run: wiki build-index"))
        out (report db worlds)]
    (if json
      (println (json/write-str out :escape-slash false :escape-unicode false))
      (print (render out)))
    (flush)
    (if (or (pos? (get out "conflicts")) (seq (get out "stale")) (seq (get out "planned_twice")) (nil? (get out "order"))) 1 0)))
