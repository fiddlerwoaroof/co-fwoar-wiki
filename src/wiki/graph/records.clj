(ns wiki.graph.records
  "Rows of tabular raw data as graph entities.

  Most of the graph is about pages. A *record* is a thing with no page: a row of a
  CSV under raw/ — a wine in a cellar export, a bottle drunk, a purchase. A
  mapping, graph/records/<name>.json, says how rows become entities; the pipeline
  runs every mapping (deterministically: no judgment is involved, so this is
  pipeline-layer data, not the LLM's). A new kind of tabular data is a new mapping
  file, the attributes it uses added to graph/schema.json and its types to
  graph/types.json; no code.

      {\"tables\": [
        {\"file\": \"raw/wine-catalog/cellar.csv\",
         \"encoding\": \"windows-1252\",
         \"blank\": [\"\", \"Unknown\"],                 values that mean nothing
         \"replace\": {\"Vintage\": {\"1001\": \"NV\"}},     per column, before anything else
         \"entities\": [
           {\"ns\": \"wine\",                            its namespace, which is its type
            \"id\": \"{iWine}\",                         with ns, the ref: wine:5410065
            \"title\": \"{Vintage} {Wine}\",
            \"attrs\": {\":wine/producer\": \"Producer\",
                      \":wine/vintage\": {\"column\": \"Vintage\", \"as\": \"long\"},
                      \":drink/date\": {\"column\": \"Consumed\", \"as\": \"date\", \"format\": \"M/d/yyyy\"},
                      \":drink/wine\": {\"ref\": \"wine:{iWine}\"}}}]}]}

  Where the thing a row mentions has no id of its own — a producer, a region —
  its name is one: `\"slug\": true` on an entity slugs its id, and on a `ref`
  what follows the namespace, so `\"producer:{Producer}\"` is
  producer:stag-s-leap-wine-cellars from every row that names it.

  A row may make several entities (a purchase and the wine bought). Tables are
  read in order and an entity met again is added to: a later table's value for an
  attribute replaces an earlier one's, so the most authoritative table goes last.
  A value that is blank, or cannot be read as what `as` says (long, double, bool,
  date -> ISO), is left out. Every record says which files it came from
  (:record/from), and its :node/ns is the mapping's `ns` — which, the LLM layer
  having typed nothing, is its type (wiki.graph.core/primary-type).

  The reading of tables (CSV, and JSON: a file named .json, an array of objects)
  and the mapping itself are the moldable UI framework's
  (co.fwoar.moldable.import); here is what a record is written as in this graph,
  and where the files are."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.import :as import]
            [wiki.namespaces :as nss]
            [wiki.text :as text])
  (:import (java.io File)))

(def dir "graph/records")

(def parse-csv import/parse-csv)
(def slug import/slug)

(defn- rows-of
  "A table's rows as {column value} maps: replacements made, blank values left out."
  [{:strs [file encoding blank replace]}]
  (let [f (nss/file file)]
    (when (.isFile ^File f)
      ;; (kept while the table is unchanged, where a history is replayed)
      (text/kept f [:rows encoding blank replace]
                 #(:rows (import/table (slurp f :encoding (or encoding "UTF-8")) (import/kind-of file)
                                       {:blank blank :replace replace}))))))

(defn mappings
  "Every mapping file, by name -> {name mapping}; one that cannot be read is nil."
  []
  (let [d (nss/file dir)]
    (into (sorted-map)
          (for [^File f (when (.isDirectory ^File d) (.listFiles ^File d))
                :when (str/ends-with? (.getName f) ".json")]
            [(str/replace (.getName f) #"\.json$" "")
             (try (json/read-str (slurp f)) (catch Exception _ nil))]))))

(def ^:private shape
  "A record in this graph: a node named by its ref, of the namespace that is its
  type, that exists, and says which raw files it came from."
  {:ident  ":node/ref"
   :always (fn [ns] [[":node/ns" ns] [":node/exists" true]])
   :title  ":node/title"
   :from   (fn [files] [":record/from" (mapv (fn [r] [":node/ref" r]) files)])})

(defn entities
  "The records of every mapping -> [entity ...], JSON-shaped for
  graph/transactions.json (string keys, in a stable order; references as
  [\":node/ref\" ref]), one per ref, in the order first met."
  []
  (let [ms (mappings)]
    ;; (kept while the mappings and their tables are unchanged, where a history is
    ;; replayed: wiki.text/*kept*)
    (text/kept-all (into [(nss/file dir)]
                         (for [[_ mapping] ms, table (get mapping "tables") :when (string? (get table "file"))]
                           (nss/file (get table "file"))))
                   :records
                   #(import/entities
                     (for [[_ mapping] ms
                           table (get mapping "tables")
                           :let [file (get table "file")]]
                       {:rows     (rows-of table)
                        :entities (get table "entities")
                        :from     (when (string? file) (str "raw:" (str/replace file #"^raw/" "")))})
                     shape))))
