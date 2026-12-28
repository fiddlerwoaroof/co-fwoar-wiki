(ns wiki.graph.stage
  "The stage: a scratch transaction, facts staged on the graph before a commit (wiki
  page frame-store-harness-for-llm-agents, facts#f53c4373).

  It is one file, graph/stage.json, outside git: a JSON array of tx-data in the LLM
  layer's form (entity maps keyed by \":node/ref\", lookup refs as values), with no
  tx-metadata entity of its own. Nothing of it reaches a store: like a transaction file
  not committed, it is laid over every reading (wiki.graph.overlay, after the working
  tree's files), so what is staged is in the graph a command, the server or a world
  reads ([[facts#9278b8bc]]). Committing it files its statements as the next
  graph/llm/NNNN transaction, by the ordinary path, and empties it.

  Writes are serialized (a lock on graph/stage.lock, and within the JVM a monitor) and
  written whole, so worlds running at once can each add their frame."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.graph.draft :as draft]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text]
            [wiki.cli :as cli])
  (:import (java.nio.channels FileChannel)
           (java.nio.file OpenOption StandardOpenOption)
           (java.time LocalDate)))

(def rel "The stage's path in the knowledge base." "graph/stage.json")

(defn file ^java.io.File [] (nss/file "graph" "stage.json"))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- meta? [x] (and (map? x) (= "datomic.tx" (get x ":db/id"))))

(defn items
  "What is staged: the tx-data, JSON-shaped (`ordered`: key order kept), without the
  stage's own tx-metadata. [] when the stage is empty or absent."
  []
  (let [f (file)]
    (if (and (.isFile f) (pos? (.length f)))
      (let [data (draft/parse-changes (slurp f))]
        (when-not (sequential? data) (fail rel ": must be a JSON array of tx-data"))
        (vec (remove meta? data)))
      [])))

(defn staged-cites
  "What the stage cites already: the fact ids (\"facts#<id>\") staged beside its tx-data
  (`add!`'s :cites) — what asked for it, which `commit!` files with what it is given."
  []
  (let [f (file)]
    (if (and (.isFile f) (pos? (.length f)))
      (let [data (draft/parse-changes (slurp f))]
        (vec (distinct (mapcat #(get % ":tx/cites") (filter meta? (when (sequential? data) data))))))
      [])))

(defn- in-order
  "`x` with every map in it in an order of its own that does not hang on how it was made:
  an array-map keeps its order; any other map (one read from JSON, or one with more than
  eight keys) is given its entity's name first (\":db/id\", \":node/ref\") and the rest
  sorted. (A world's graph item, parsed, is such a map: pyjson writes only an order
  that is the map's own.)"
  [x]
  (cond
    (instance? clojure.lang.PersistentArrayMap x) (apply array-map (mapcat (fn [[k v]] [k (in-order v)]) x))
    (map? x) (let [first? #{":db/id" ":node/ref"}
                   ks (concat (filter #(contains? x %) [":db/id" ":node/ref"])
                              (sort (remove first? (keys x))))]
               (apply array-map (mapcat (fn [k] [k (in-order (get x k))]) ks)))
    (vector? x) (mapv in-order x)
    (sequential? x) (map in-order x)
    :else x))

(defn text-of
  "The stage's text as a transaction file would have it."
  [xs]
  (str "[\n" (str/join ",\n" (map (comp pyjson/ordered in-order) xs)) "\n]\n"))

(def ^:private monitor (Object.))

(defn- with-lock [f]
  (locking monitor
    (let [lock (nss/file "graph" "stage.lock")]
      (io/make-parents lock)
      (with-open [ch (FileChannel/open (.toPath lock)
                                       (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
        (let [l (.lock ch)]
          (try (f) (finally (.release l))))))))

(defn mark
  "What is staged now, to ask later what was staged since (`since`)."
  []
  (vec (remove meta? (items))))

(defn since
  "What is staged now that was not when `mark` was taken (`mark`'s), in its order: each
  item of `mark` still staged accounted for once, whatever its place. Never a count of
  items: another session's `commit!` files its own items and leaves the stage shorter
  meanwhile, and a count then drops what was staged since (the Summa's resume recorded a
  plan of 0 steps so, its new fills and its verification dropped; ticket:0c0ebf86)."
  [mark]
  (let [left (volatile! (frequencies mark))]
    (vec (remove (fn [x] (when (pos? (get @left x 0)) (vswap! left update x dec) true))
                 (remove meta? (items))))))

(defn add!
  "Stage tx-data (JSON-shaped items): appended to what is staged. Nothing is checked
  here; a reading reports what it could not apply, as for any transaction file. `cites`
  (fact ids, \"facts#<id>\"), where given, are what asked for it: kept on the stage's
  own tx-metadata and filed by `commit!` with what it is given. -> the count staged."
  ([xs] (add! xs nil))
  ([xs {new-cites :cites}]
   (with-lock
     #(let [all   (into (vec (items)) (remove meta? xs))
            cited (vec (distinct (concat (staged-cites) new-cites)))]
        ;; the stage's own tx-metadata last, so what it states is said to be the stage's
        (text/spit-whole! (file) (text-of (conj all (cond-> (array-map ":db/id" "datomic.tx" ":tx/label" "the stage")
                                                      (seq cited) (assoc ":tx/cites" cited)))))
        (count all)))))

(defn clear!
  "Empty the stage."
  []
  (with-lock #(let [f (file)] (when (.exists f) (io/delete-file f)) nil)))

(defn commit!
  "File what is staged as the next graph/llm transaction, with its metadata (`label`,
  `cites`: fact ids, with those staged beside it, `basis`: refs of the pages read), after a dry run over the graph
  as it is (`db`, the snapshot unless given); then empty the stage. With `only` (a
  predicate on an item) just the items it holds are filed, citing only what it is given,
  and the rest stay staged as they were (a run's cleanup files its own statements whatever
  else is staged; facts#000bbd4e). -> the file's path, relative to the root."
  [{:keys [label slug cites basis db only]}]
  (with-lock
    #(let [all   (items)
           xs    (if only (vec (filter only all)) all)
           rest* (if only (vec (remove only all)) [])
           cites (vec (distinct (concat (when-not only (staged-cites)) cites)))]
       (when (empty? xs) (fail (if only "nothing of what is asked for is staged" "nothing is staged")))
       (when (empty? cites) (fail "a commit of the stage cites what asked for it: --cite facts#ID"))
       (let [label (or label "staged facts")
             tx    (conj xs (array-map ":db/id" "datomic.tx" ":tx/label" label
                                       ":tx/date" (str (LocalDate/now)) ":tx/cites" (vec cites)
                                       ":tx/basis" (mapv (fn [r] [":node/ref" r]) basis)))
             rel   (str "graph/llm/" (format "%04d" (draft/next-number)) "-" (or slug (draft/slugify label)) ".json")
             [ok? report] (draft/dry-run rel tx db)]
         (binding [*out* *err*] (run! println report))
         (when-not ok? (fail "not committed: the dry run reported warnings or failed (see above); the stage is as it was"))
         (io/make-parents (nss/file rel))
         (spit (nss/file rel) (text-of tx))
         (if (seq rest*)
           (text/spit-whole! (file) (text-of (conj rest* (cond-> (array-map ":db/id" "datomic.tx" ":tx/label" "the stage")
                                                           (seq (staged-cites)) (assoc ":tx/cites" (vec (staged-cites)))))))
           (io/delete-file (file)))
         rel))))

;; ------------------------------------------------------------------------- the CLI

(def cli-spec
  "Structured CLI specification for `wiki stage`."
  {:doc "the stage: facts laid over the graph before a commit (graph/stage.json, outside git)"
   :subcommands
   [["show"   {:default? true :doc "print what is staged" :positionals [] :options []}]
    ["add"    {:doc "stage the tx-data of a JSON file (a JSON array, as a transaction file has it)"
               :positionals [{:name "FILE" :required true}] :options []}]
    ["commit" {:doc "file what is staged as the next graph/llm transaction, and empty the stage"
               :positionals []
               :options [{:long "--label" :key :label :arg "TEXT" :doc "the transaction's label"}
                         {:long "--slug" :key :slug :arg "SLUG" :doc "its file name's slug (from the label unless given)"}
                         {:long "--cite" :key :cite :arg "facts#ID" :repeat true :doc "what asked for it (repeatable; required)"}
                         {:long "--basis" :key :basis :arg "REF" :repeat true :doc "a page read for it (repeatable)"}]}]
    ["clear"  {:doc "empty the stage" :positionals [] :options []}]]})

(defn run
  "wiki stage — see `cli-spec`."
  [args]
  (cli/handle!
   "stage" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "show"   (let [xs (items)]
                  (if (empty? xs) (println "(nothing is staged)") (print (text-of xs)))
                  (flush) 0)
       "add"    (let [data (draft/parse-changes (slurp (first pos)))]
                  (println (str (count data) " item(s) staged; " (add! data) " on the stage — laid over the next reading"))
                  0)
       "commit" (let [cites (mapv #(str/replace % #"^\[\[|\]\]$" "") (:cite opts))]
                  ;; a stereotype is changed through a promotion the operator answered (ticket:dc107616): said, not refused
                  (doseq [w ((requiring-resolve 'wiki.frame-promote/unpromoted-warnings) (items) (concat (staged-cites) cites))]
                    (binding [*out* *err*] (println (str "warning: " w))))
                  (println (str "committed the stage as " (commit! {:label (:label opts) :slug (:slug opts)
                                                                    :cites cites :basis (:basis opts)})
                                " — commit it to git with the change"))
                  0)
       "clear"  (do (clear!) (println "the stage is empty") 0)))))
