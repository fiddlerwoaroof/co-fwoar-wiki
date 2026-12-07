(ns wiki.search
  "BM25 search over search-index.json, with subword matching.

  Query tokens match exactly (weight 1.0), by prefix (0.6), or — when nothing else
  matches — by substring (0.35). Prefix expansion is a binary search over the
  sorted vocabulary (an implicit trie), so the index format stays plain.

  Port of scripts/search.py; the same ranking, scores and tie order."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.fold :as fold]
            [wiki.namespaces :as nss])
  (:import (java.util Collections LinkedHashMap)))

(def prefix-weight 0.6)
(def substring-weight 0.35)
(def max-expansions 60)

(defn load-index
  "-> the parsed index, with :vocab (the sorted terms) added."
  []
  (let [idx (json/read-str (slurp (nss/file "search-index.json")))]
    (assoc idx :vocab (vec (sort (keys (get idx "postings")))))))

(defn expand-term
  "Index terms matching one query token -> [[term weight] ...], in match order."
  [^String term vocab postings]
  (let [exact  (if (contains? postings term) [[term 1.0]] [])
        start  (let [i (Collections/binarySearch ^java.util.List vocab term)]
                 (if (neg? i) (- (inc i)) i))
        prefix (->> (subvec vocab start)
                    (take-while #(str/starts-with? % term))
                    (remove #(= % term))
                    (take (- max-expansions (count exact)))
                    (map (fn [v] [v prefix-weight])))
        out    (into exact prefix)]
    (if (and (empty? out) (>= (count term) 3))
      (->> vocab
           (filter #(str/includes? % term))
           (take max-expansions)
           (mapv (fn [v] [v substring-weight])))
      out)))

(defn bm25
  "Rank index docs for a query -> [[doc-path score] ...], best first."
  [query idx]
  (let [docs     (get idx "docs")
        postings (get idx "postings")
        n        (double (get idx "n_docs"))
        avgdl    (double (get idx "avgdl"))
        k1       (double (get idx "k1"))
        b        (double (get idx "b"))
        ;; insertion-ordered, so ties rank in the order docs were first scored
        scores   (LinkedHashMap.)]
    (doseq [q (fold/tokenize query) ; the same fold as the index builder
            [term weight] (expand-term q (:vocab idx) postings)
            :let [plist (get postings term)
                  df    (count plist)
                  idf   (Math/log (+ 1.0 (/ (+ (- n df) 0.5) (+ df 0.5))))]
            [doc f] (sort-by key plist)
            :let [f    (double f)
                  norm (* k1 (+ (- 1.0 b) (/ (* b (double (get-in docs [doc "len"]))) avgdl)))]]
      (.put scores doc
            (+ (double (.getOrDefault scores doc 0.0))
               (/ (* (* (* (double weight) idf) f) (+ k1 1.0)) (+ f norm)))))
    (vec (sort-by (fn [[_ s]] (- (double s))) (map (fn [e] [(key e) (val e)]) scores)))))

(def ^:private index-cache (atom nil))

(defn current-index
  "The parsed index, reloaded only when search-index.json changes; nil if missing."
  []
  (let [f (nss/file "search-index.json")]
    (when (.isFile f)
      (let [stamp [(str f) (.lastModified f) (.length f)]]
        (or (when (= stamp (:stamp @index-cache)) (:idx @index-cache))
            (let [idx (load-index)]
              (reset! index-cache {:stamp stamp :idx idx})
              idx))))))

(defn grant
  "`wiki/search` as a function a graph query may call (see
  wiki.graph.core/*granted*): BM25 over the search index, the same ranking as
  `wiki search`, giving [[path score] ...] best first — so a query can join text
  relevance to graph facts:

    [:find ?ref ?score :in $ ?q
     :where [(wiki/search ?q) [[?path ?score]]]
            [?e :node/path ?path] [?e :entity/type \"person\"] [?e :node/ref ?ref]]

  `(wiki/search ?q ?n)` caps the hits (default 50, at most 500). Hits the caller may
  not read (`may-read?`, ref -> bool, from its capability) are dropped first.
  Lexical only: it never calls the embedding server. `index`, when given, is the
  index to look in (a share's own, wiki.share/scoped-search-index) in place of
  the whole one."
  ([may-read?] (grant may-read? nil))
  ([may-read? index]
  {'wiki/search
   (fn search
     ([q] (search q 50))
     ([q n]
      (if-let [idx (or index (current-index))]
        (->> (bm25 (str q) idx)
             (filter #(may-read? (nss/ref-for-path (first %))))
             (take (max 1 (min 500 (long n))))
             (mapv (fn [[path score]] [path (double score)])))
        [])))}))

(def cli-spec
  "Structured CLI specification for `wiki search`."
  {:doc "BM25 search with subword matching over the search index"
   :positionals [{:name "QUERY" :required true :repeat true :doc "search terms"}]
   :options [{:short "-n" :long "--limit" :arg "N" :type :long :default 10 :doc "maximum hits"}]})

(defn run
  "The search command: search \"query terms\" [-n N]. -> exit code."
  [args]
  (cli/handle!
   "search" cli-spec args
   (fn [{:keys [pos opts]}]
     (let [query  (str/join " " pos)
           limit  (or (opts "--limit") 10)
           idx    (load-index)
           ranked (take limit (bm25 query idx))]
        (if (empty? ranked)
          (println "no results")
          (doseq [[doc score] ranked]
            (println (format "%7.3f  %s  (%s)" score doc (get-in idx ["docs" doc "title"])))))
        0))))
