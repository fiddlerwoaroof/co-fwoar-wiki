(ns wiki.catalog
  "index.md, generated.

  The catalog of the wiki's pages is facts of the graph: each page's category
  (`:node/category`, one of the index's sections) and one-line summary
  (`:node/summary`), asserted by the LLM in the transaction of the ingest that
  writes or changes the page. index.md is those facts written out — a section a
  category, in the order the schema gives them; an entry a page, by ref, with its
  summary and the date the page last changed — so that it is there to be read
  first, as ever, by a person or a model, and nobody keeps it by hand."
  (:require [clojure.data.json :as json]
            [co.fwoar.moldable.db :as d]
            [wiki.namespaces :as nss]
            [wiki.text :as text]))

(def ^:private preamble
  (str "# Index\n\n"
       "Catalog of every page in `wiki/`. Each entry: a wiki link, a one-line summary, and the date\n"
       "the page last changed. Generated from the graph by `bin/wiki build-index` (each page's\n"
       "`:node/category` and `:node/summary`): it is not edited by hand.\n"))

(defn text
  "index.md's text, from a graph db."
  [db]
  (let [schema (json/read-str (slurp (nss/file "graph" "schema.json")))
        order  (get-in schema [":node/category" ":graph/values"])
        rows   (d/q '[:find ?ref ?category ?summary ?modified
                      :where
                      [?e :node/category ?category]
                      [?e :node/ns "wiki"]
                      [?e :node/exists true]
                      [?e :node/ref ?ref]
                      [(get-else $ ?e :node/summary "") ?summary]
                      [(get-else $ ?e :node/modified "") ?modified]]
                    db)
        groups (group-by second rows)]
    (str preamble
         (apply str
                (for [category (concat (filter groups order) (sort (remove (set order) (keys groups))))]
                  (str "\n## " category "\n\n"
                       (apply str
                              (for [[ref _ summary modified] (sort-by first (groups category))]
                                (str "- [[" ref "]]"
                                     (when (seq summary) (str " — " summary))
                                     (when (seq modified) (str " (" (subs modified 0 (min 10 (count modified))) ")"))
                                     "\n")))))))))

(defn sync!
  "Write index.md from the graph if it says anything else -> whether it changed."
  [db]
  (let [f    (nss/file "index.md")
        want (text db)]
    (if (and (.isFile f) (= want (slurp f :encoding "UTF-8")))
      false
      (do (text/spit-whole! f want) true))))
