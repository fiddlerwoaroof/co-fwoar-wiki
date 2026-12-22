(ns wiki.journal-months
  "The months of a journal — the log, the facts — and moving between them
  (facts#cfa487f0, facts#65006850). A journal's page is the journal itself (its
  ref, `log`: its newest month) or one month of it (`log:2026-11`); a month is
  one that holds an entry (the log: by an entry's :log/date) or a fact (the facts:
  by its :fact/time). Months may be missing (nothing was filed in them), so the
  month after another is the next that holds something, never the calendar's.

  `rules` is the rule set the journals' commands ask with (`[:rules :journal]`,
  registered by wiki.ui): whether there is a month newer or older than the one
  shown, and how many there are, answered in the store as a :when is. `step` is
  what the effect journal-step goes to, the same on every side: the wiki's graph
  function `journal-step` (GET /api/graph), the native core's offer of the same name."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]))

(def ^:private month-attribute
  "What a journal's months are read from, by the journal's name."
  {"log" :log/date "facts" :fact/time})

(def rules
  "The journals' rules. (A rule's result is its head's variables, so a month is
  one row however many entries it holds: two months are joined, not two entries.)

    (log-month ?m) (fact-month ?m)  a month (\"YYYY-MM\") of the journal
    (shown-month ?p ?pm)            the month a journal's page shows: its own, or
                                    for the journal itself (`log`, `facts`: its
                                    newest) \"9999-99\", after every month. ?p as
                                    a :when is given it: the page's entity, or its
                                    ref where it is none
    (log-later ?p ?m) (fact-later ?p ?m)
                                    a month after the one ?p shows
    (log-earlier ?p ?m) (fact-earlier ?p ?m)
                                    a month before the one ?p shows (for the
                                    newest: before another month)
    (log-up-to ?p ?m) (fact-up-to ?p ?m)
                                    a month no later than the one ?p shows: the
                                    greatest is the month shown (the newest, for
                                    the journal itself)"
  '[[(log-month ?m) [_ :log/date ?d] [(subs ?d 0 7) ?m]]
    [(fact-month ?m) [_ :fact/time ?t] [(subs ?t 0 7) ?m]]
    ;; (an entity's id is all digits; a ref that is no entity's is not)
    [(shown-ref ?p ?r) [(str ?p) ?s] [(re-pattern "^[0-9]+$") ?digits] (not [(re-find ?digits ?s)]) [(str ?s) ?r]]
    [(shown-ref ?p ?r) [(str ?p) ?s] [(re-pattern "^[0-9]+$") ?digits] [(re-find ?digits ?s)] [?p :node/ref ?r]]
    [(shown-month ?p ?pm) (shown-ref ?p ?r) [(re-pattern "[0-9]{4}-[0-9]{2}$") ?re] [(re-find ?re ?r) ?pm]]
    [(shown-month ?p ?pm) (shown-ref ?p ?r) [(re-pattern "^[a-z]+$") ?re] [(re-find ?re ?r)] [(str "9999-99") ?pm]]
    [(log-later ?p ?m) (log-month ?m) (shown-month ?p ?pm) [(compare ?pm ?m) ?c] [(neg? ?c)]]
    [(fact-later ?p ?m) (fact-month ?m) (shown-month ?p ?pm) [(compare ?pm ?m) ?c] [(neg? ?c)]]
    [(log-earlier ?p ?m) (log-month ?m) (log-month ?n) [(compare ?m ?n) ?a] [(neg? ?a)]
     (shown-month ?p ?pm) [(compare ?m ?pm) ?c] [(neg? ?c)]]
    [(fact-earlier ?p ?m) (fact-month ?m) (fact-month ?n) [(compare ?m ?n) ?a] [(neg? ?a)]
     (shown-month ?p ?pm) [(compare ?m ?pm) ?c] [(neg? ?c)]]
    [(log-up-to ?p ?m) (log-month ?m) (shown-month ?p ?pm) [(compare ?m ?pm) ?c] [(<= ?c 0)]]
    [(fact-up-to ?p ?m) (fact-month ?m) (shown-month ?p ?pm) [(compare ?m ?pm) ?c] [(<= ?c 0)]]])

(defn months
  "The months of `journal` (\"log\" or \"facts\") in the graph, newest first."
  [db journal]
  (if-let [attr (month-attribute (str journal))]
    (->> (d/q [:find '[?v ...] :where ['_ attr '?v]] db)
         (keep #(let [s (str %)] (when (re-matches #"[0-9]{4}-[0-9]{2}.*" s) (subs s 0 7))))
         distinct sort reverse vec)
    []))

(defn shown-month
  "The month a journal's page (`page`: `log`, `log:2026-11`) shows, of `months`
  (newest first): its own where it names one, else the newest."
  [months page]
  (let [named (second (str/split (str page) #":" 2))]
    (or (when (some #{named} months) named) (first months))))

(defn step
  "The page of the month after (`by` \"newer\") or before (\"older\") the one
  `page` shows, of `journal` in `db` -> its ref (`log:2026-10`), or nil at that end."
  [db journal page by]
  (let [ms    (months db journal)
        shown (shown-month ms page)
        at    (or (first (keep-indexed (fn [i m] (when (= m shown) i)) ms)) -1)
        to    (case (str by) "newer" (dec at) "older" (inc at) nil)]
    (when (and to (<= 0 at) (< -1 to (count ms)))
      (str journal ":" (nth ms to)))))
