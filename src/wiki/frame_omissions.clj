(ns wiki.frame-omissions
  "Deterministic validators of what an ingest world leaves out (ticket:aa09dd2d,
  [[facts#d932c477]]): an omission found by a check where a check can say it, beside the
  prose claims a verification judges. Datalog says what it can (a source page that does not
  cite the extraction of its document is the stereotype's query, `cites-extraction-query`);
  what lies inside a fill's JSON — a judgment's year — a function says, registered here as
  a fn validator the stereotype names (`work-year`). The authors of a work are another's
  (ticket:f80162ff).

  Loaded by wiki.frame for the validators it registers; it does not require wiki.frame."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.frame-proposals :as proposals]
            [wiki.plugin :as plugin]))

(defn- parse [v]
  (if (string? v)
    (let [t (str/trim v)]
      (if (or (str/starts-with? t "[") (str/starts-with? t "{"))
        (try (json/read-str t) (catch Exception _ v))
        v))
    v))

(defn- items [v] (let [v (parse v)] (cond (sequential? v) (vec v) (map? v) [v] :else [])))

(defn year-of
  "A year as a fill gives it — a number, or text holding one (\"c. 1950\", \"-350\") — or nil."
  [v]
  (cond
    (integer? v) v
    (number? v) (long v)
    (string? v) (some-> (re-find #"-?\d{1,4}" v) parse-long)
    :else nil))

(defn- typed? [judgment t]
  (let [v (get judgment ":entity/type")]
    (if (sequential? v) (some #{t} v) (= t v))))

(defn work-year-problems
  "Of a fill of judgments (`judgments`, a graph slot's items) when the world's identity
  (`identity`, its fill: {\"year\" … \"kind\" …}) dates the document: some judgment of a
  work asserts that year as :work/year — where a judgment types a page work, or identity
  says the document is one -> violations (texts), [] where it holds or there is no year."
  [identity judgments]
  (let [y     (year-of (get identity "year"))
        works (filter #(and (map? %) (typed? % "work")) judgments)
        dated (filter #(= y (year-of (get % ":work/year"))) works)]
    (cond
      (nil? y) []
      (seq dated) []
      ;; (a recipe or a source page dated is not a work: only a document identity calls one)
      (and (empty? works) (not= "work" (get identity "kind"))) []
      (empty? works)
      [(str "identity dates the document " y ", but no judgment types its page a work with :work/year " y
            " (give the source page's judgment \":entity/type\": \"work\" and \":work/year\": " y ")")]
      :else
      (vec (for [w works :let [r (proposals/strip-ref (get w "ref")) wy (get w ":work/year")]]
             (if (nil? wy)
               (str r ": no :work/year, though identity dates the document " y)
               (str r ": :work/year " wy ", though identity dates the document " y)))))))

(plugin/validator! "work-year"
  {:doc "Of an ingest's judgments: where its identity dates the document (a year), a judgment of the work asserts that year as :work/year. Needs the slot identity."
   :run (fn [{:keys [db world value]}]
          (if-not (and db world)
            {"outcome" "n/a" "why" "the world's frame is not in the graph here"}
            (let [ref  (:node/ref (d/entity db world))
                  idv  (some->> (d/entid db [:node/ref (str ref "/identity")]) (d/entity db) :slot/value parse)]
              (if-not (map? idv)
                {"outcome" "n/a" "why" "the world's frame has no fill of identity"}
                (work-year-problems idv (items value))))))})

(def cites-extraction-query
  "The validator `cites-extraction` of a source-page slot, as Datalog: its rows are the
  pages proposed, each with the extraction it does not cite, where the task's data is a
  document with an extraction in sources/ (:source/extracted-from) — the page must cite
  an extraction of it, by page or line, not the raw file alone. The query a stereotype's
  transaction gives the validator; here so that it is tested where it is written."
  (str "[:find ?ref ?xr :in $ ?w ?slot :where [?w :frame/task ?t] [?t :task/data ?d]"
       " [?x :source/extracted-from ?d] [?x :node/ref ?xr]"
       " [?i :item/of ?slot] [?i :item/names ?p] [?p :node/ref ?ref]"
       " (not-join [?i ?d] [?y :source/extracted-from ?d] [?i :item/cites ?y])]"))
