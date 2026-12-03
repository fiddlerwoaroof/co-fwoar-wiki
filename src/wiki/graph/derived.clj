(ns wiki.graph.derived
  "Corpus-wide files the viewer loads, answered by named Datalog queries over the
  graph snapshot (graph/db.json) instead of being written to disk by build-index.

    backlinks.json   {target-ref [wiki page refs that link to or cite it]}
    catalog.json     {\"version\" 3 \"n_docs\" n \"docs\" {path {\"title\" …}}}: every
                     document search covers (:node/indexed), with an annotation's
                     \"pages\", \"anchors\" and \"kind\" — the record search-index.json
                     extends with token lengths (wiki.index/build! reads it from here)

  The graph pipeline already parses every page's links (outside code spans, with
  refs canonicalised as the cached pages are named), so the viewer's \"cited by\"
  map is a query over :node/links-to and :node/cites, not a second scan of
  wiki/. Answers are cached per version of the snapshot; the server serves them at
  the old addresses, and share links cut `current` data down (wiki.share)."
  (:require [clojure.data.json :as json]
            [wiki.graph.core :as g]
            [wiki.graph.store :as store]
            [wiki.namespaces :as nss]))

(def queries
  "The named queries, as Datalog text (runnable as-is with `wiki graph-query`)."
  {:backlinks
   "[:find ?target ?source
 :where
 [?a :node/ns \"wiki\"]
 [?a :node/ref ?source]
 (or [?a :node/links-to ?b] [?a :node/cites ?b])
 [?b :node/ref ?target]
 [(not= ?source ?target)]
 [?b :node/ns ?ns]
 (not [(contains? #{\"fact\" \"ann\" \"special\"} ?ns)])]"

   :catalog
   "[:find ?path ?title
 :where
 [?e :node/indexed true]
 [?e :node/path ?path]
 [?e :node/title ?title]]"

   :annotation-kinds
   "[:find ?path ?kind
 :where
 [?e :node/indexed true]
 [?e :ann/kind ?kind]
 [?e :node/path ?path]]"

   ;; stand-off anchors, each its own entity (:anchor/of the annotation)
   :anchors
   "[:find ?path (pull ?a [:anchor/seq :anchor/page :anchor/quote :anchor/occurrence])
 :where
 [?a :anchor/of ?e]
 [?e :node/indexed true]
 [?e :node/path ?path]]"

   ;; where an annotation is anchored; for a marker-anchored one, the wiki page
   ;; holding its [[<ann:id]] markers
   :anchored-on
   "[:find ?path ?ref
 :where
 [?e :node/indexed true]
 [?e :ann/kind _]
 [?e :node/path ?path]
 [?e :ann/on ?p]
 [?p :node/ref ?ref]]"})

(defn backlinks
  "{target-ref [sorted source refs]} from a graph db, sorted by target."
  [db]
  (into (sorted-map)
        (map (fn [[t srcs]] [t (vec (sort srcs))]))
        (reduce (fn [m [t s]] (update m t (fnil conj #{}) s))
                {}
                (g/run-query db (:backlinks queries)))))

(defn catalog-docs
  "{path {\"title\" t}} for every document search covers; an annotation also gets
  \"kind\", \"anchors\" (its frontmatter anchors in order, each {page quote
  occurrence}) and \"pages\" (the anchors' pages, or — marker-anchored — the wiki
  page its markers are in)."
  [db]
  (let [q       #(g/run-query db (% queries))
        kinds   (into {} (q :annotation-kinds))
        anchors (reduce (fn [m [path a]] (update m path (fnil conj []) a)) {} (q :anchors))
        on      (reduce (fn [m [path ref]] (update m path (fnil conj []) ref)) {} (q :anchored-on))]
    (into (sorted-map)
          (for [[path title] (q :catalog)]
            [path
             (if-let [kind (kinds path)]
               (let [as (->> (get anchors path) (sort-by :anchor/seq)
                             (mapv (fn [a]
                                     (cond-> {}
                                       (contains? a :anchor/page)       (assoc "page" (:anchor/page a))
                                       (contains? a :anchor/quote)      (assoc "quote" (:anchor/quote a))
                                       (contains? a :anchor/occurrence) (assoc "occurrence" (:anchor/occurrence a))))))]
                 {"title" title
                  "kind" kind
                  "anchors" as
                  "pages" (if (seq as)
                            (vec (keep #(not-empty (get % "page")) as))
                            (vec (sort (get on path))))})
               {"title" title})]))))

(defn catalog
  "The viewer's boot catalog from a graph db."
  [db]
  (let [docs (catalog-docs db)]
    {"version" 3 "n_docs" (count docs) "docs" docs}))

(def files
  "Published path -> function of a graph db giving its data."
  {"backlinks.json" backlinks
   "catalog.json"   catalog})

(defn snapshot-file ^java.io.File [] (nss/file "graph" "db.json"))

(def ^:private cache (atom {}))

(defn- data
  "The data for `rel` (one of `files`) from the current snapshot, cached per
  version of the snapshot -> {:data :modified}, or nil with no snapshot."
  [rel]
  (let [f (snapshot-file)]
    (when (and (files rel) (.isFile f))
      (let [stamp [(str f) (.lastModified f) (.length f)]]
        (or (get-in @cache [rel stamp])
            (when-let [db (store/load-db)]
              (let [v {:data ((files rel) db) :modified (.lastModified f)}]
                (swap! cache assoc rel {stamp v}) ; keep only the current version
                v)))))))

(defn file
  "The JSON body for `rel` -> {:body :modified}, or nil if `rel` is not a derived
  file or there is no snapshot yet."
  [rel]
  (when-let [{d :data m :modified} (data rel)]
    {:body (json/write-str d :escape-unicode false :escape-slash false) :modified m}))

(defn current
  "`rel`'s data (one of `files`) from the current snapshot, or nil."
  [rel]
  (:data (data rel)))
