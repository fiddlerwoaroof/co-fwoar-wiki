(ns wiki.ahead
  "What a reader of a page is likely to open next, in the order worth fetching it ahead
  in: the ranking the wiki gives a port's fetch-ahead (co.fwoar.moldable-native: the
  framework fetches what a tree reaches, in the application's order).

  Pure and portable: a database value and refs in, refs out. The order is by the graph's
  structure, nearest first:

    1. the links in what is shown, in reading order (the port reads them off the tree);
    2. what else the page links to (:node/links-to);
    3. the pages that link to it;
    4. its neighbours by a relation the LLM layer asserted (an attribute named rel/…),
       outwards and then inwards;
    5. the other pages of its category in the index.

  Within a group that the graph gives no order, by ref. A ref is left out when it is the
  page itself, names a place in a journal (facts#id), or is not something the graph says
  exists."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]))

(defn- fetchable?
  "Whether `ref` is a page a port could ask for: not a place inside a journal."
  [ref]
  (and (string? ref) (not (str/blank? ref)) (not (str/includes? ref "#"))))

(defn- in-graph?
  [db ref]
  (true? (:node/exists (d/entity db [:node/ref ref]))))

(defn- relation-attrs
  "The schema's reference attributes named rel/…, in order."
  [db]
  (sort (for [[attr spec] (:schema db)
              :when (and (keyword? attr) (= "rel" (namespace attr))
                         (= :db.type/ref (:db/valueType spec)))]
          attr)))

(defn- out-refs [db eid attr]
  (sort (d/q '[:find [?r ...] :in $ ?e ?a :where [?e ?a ?t] [?t :node/ref ?r]] db eid attr)))

(defn- in-refs [db eid attr]
  (sort (d/q '[:find [?r ...] :in $ ?e ?a :where [?s ?a ?e] [?s :node/ref ?r]] db eid attr)))

(defn- category-refs [db eid]
  (sort (d/q '[:find [?r ...] :in $ ?e :where [?e :node/category ?c] [?o :node/category ?c] [?o :node/ref ?r]]
             db eid)))

(defn groups
  "The candidates for `ref` by group, in the order of the groups: [[group refs] …], each
  group's refs in its own order, unfiltered. `db` may be nil (no copy of the graph): only
  what is shown is then known."
  [db ref on-screen]
  (let [eid (when db (d/entid db [:node/ref ref]))]
    (cond-> [[:shown (vec on-screen)]]
      eid (into (let [rels (relation-attrs db)]
                  [[:links     (out-refs db eid :node/links-to)]
                   [:backlinks (in-refs db eid :node/links-to)]
                   [:related   (concat (mapcat #(out-refs db eid %) rels) (mapcat #(in-refs db eid %) rels))]
                   [:category  (category-refs db eid)]])))))

(defn reaches
  "The refs to fetch ahead of the page `ref`, the likeliest first, at most `limit`:
  `on-screen` (the refs linked in what is shown, in reading order) and then what the
  graph `db` says is near. -> [{\"ref\" r \"why\" group} …]."
  ([db ref on-screen] (reaches db ref on-screen 24))
  ([db ref on-screen limit]
   (let [ok? (fn [r] (and (fetchable? r) (not= r ref) (or (nil? db) (in-graph? db r))))]
     (->> (groups db ref on-screen)
          (mapcat (fn [[group refs]] (for [r refs :when (ok? r)] [r group])))
          (reduce (fn [[seen out] [r group]]
                    (if (seen r) [seen out] [(conj seen r) (conj out {"ref" r "why" (name group)})]))
                  [#{} []])
          second
          (take limit)
          vec))))

(def servers-own
  "The UIs whose drawing reads what only the server has — a search, the Ask runs, the
  share links, a folder's listing, what the vectors say is like what, the ingest queue:
  a port's copy never draws them as the server does, so its drawing of one is shown only
  when the server has not answered for a while (co.fwoar.moldable-native's local first)."
  #{"search" "ask" "asks" "answer" "run-task" "lists" "folder" "similar" "uncovered" "ingest"})

(defn copy-holds?
  "Whether a port's copy holds all a drawing of the UI `name` in `state` needs to be the
  server's: it is not one of `servers-own`, and the text of the page it shows (the slot
  \"page\") is at hand — `text`, (fn [ref]) -> the text or nil, the copy's."
  [name state text]
  (and (not (contains? servers-own name))
       (let [page (get state "page")]
         (or (not (string? page)) (str/blank? page) (string? (text page))))))
