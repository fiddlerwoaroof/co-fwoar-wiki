(ns wiki.index
  "Build search-index.json: the BM25 index of wiki/, sources/, raw/ (text and
  markdown), the federated wiki caches, and annotations/. `corpus` is the one
  definition of that set; each document's record (title, annotation fields) comes
  from the graph, whose catalog query (wiki.graph.derived) the viewer loads at boot
  as catalog.json — so the index adds only token lengths and postings.

  Annotations are indexed like pages but carry \"pages\" (the namespaced refs they
  anchor to, from frontmatter anchors or [[<ann:id]] markers in a wiki page),
  \"anchors\" (so the viewer can place stand-off marks without parsing YAML) and
  \"kind\" (\"annotation\" or \"highlight\")."
  (:require [clojure.string :as str]
            [wiki.annotations :as ann]
            [wiki.files :as files]
            [wiki.fold :as fold]
            [wiki.graph.derived :as derived]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text]))

;; Markdown/text native to raw/ has no sources/ extraction — that layer exists
;; only to give PDFs/HTML/org files a textual form — so raw/ is indexed directly.
;; PDFs, HTML, org and images stay out: binary, or already extracted to sources/.
(def raw-text-suffixes #{".md" ".txt" ".markdown" ".text" ".rst"})

(def ^:private ann-marker #"\[\[[<>]ann:[^\]]+\]\]")

(defn strip-wikitext
  "Strip enough MediaWiki markup that tokenization sees prose, not syntax."
  [s]
  (let [s (loop [s s, n 0] ; peel nested {{templates}} inside-out
            (let [s' (str/replace s #"\{\{[^{}]*\}\}" " ")]
              (if (or (= s s') (= n 3)) s' (recur s' (inc n)))))]
    (-> s
        (str/replace #"<ref[^>/]*/>" " ")
        (str/replace #"(?s)<ref[^>]*>.*?</ref>" " ")
        (str/replace #"<[^>]+>" " ")
        (str/replace #"\[\[(?:File|Image|Category):[^\]]*\]\]" " ")
        (str/replace #"\[\[[^\]|]*\|([^\]]*)\]\]" "$1")
        (str/replace #"\[\[([^\]]*)\]\]" "$1")
        (str/replace #"(?U)\[\S+ ([^\]]*)\]" "$1") ; [http://... label]
        (str/replace "'''" "")
        (str/replace "''" ""))))

(defn raw-text-files
  "Text/markdown files under raw/ (recursive), skipping hidden paths and non-text
  suffixes, as paths relative to raw/. Shared with the embeddings builder so both
  cover the same set."
  []
  (filterv #(and (raw-text-suffixes (files/suffix (files/base-name %)))
                 (not (files/hidden? %)))
           (files/walk-files "raw")))

(defn corpus
  "The documents search covers, in corpus order: [{:rel path :text (delay text)}],
  `:text` being what is tokenized. The one definition of the corpus: the graph
  pipeline marks these documents :node/indexed, so the catalog (a query over the
  graph) and this index agree on the set by construction.

  wiki/ pages (annotation markers stripped); sources/ .txt/.md at any depth; raw/
  text and markdown (only what decodes as UTF-8 — read here, so the set is exact);
  the federated caches' .wikitext (markup stripped); annotations, on their note or,
  for a bare highlight, the highlighted text."
  []
  (let [wiki-names (filterv #(str/ends-with? % ".md") (files/children "wiki"))
        wiki-texts (delay (mapv #(text/read-text (nss/file "wiki" %)) wiki-names))]
    (vec
     (concat
      (for [name wiki-names]
        {:rel (str "wiki/" name)
         :text (delay (str/replace (text/read-text (nss/file "wiki" name)) ann-marker ""))})

      (for [r (files/walk-files "sources")
            :when (or (str/ends-with? r ".txt") (str/ends-with? r ".md"))]
        {:rel (str "sources/" r) :text (delay (text/read-text (nss/file "sources" r)))})

      (for [r (raw-text-files)
            :let [s (text/read-text-strict (nss/file "raw" r))]
            :when s] ; skip anything that isn't really decodable text
        {:rel (str "raw/" r) :text (delay s)})

      (for [ns (nss/federated)
            :let [dir (:directory ns)]
            r (files/walk-files dir)
            :when (str/ends-with? r ".wikitext")]
        {:rel (str dir "/" r) :text (delay (strip-wikitext (text/read-text (nss/file dir r))))})

      (for [name (files/children "annotations")
            :when (str/ends-with? name ".md")]
        {:rel (str "annotations/" name)
         ;; a highlight with no note is indexed on its highlighted text
         :text (delay (let [{:keys [anchors body]} (ann/read-annotation (nss/file "annotations" name))]
                        (ann/embeddable-text anchors body (files/stem name) @wiki-texts)))})))))

(defn build!
  "Write search-index.json: postings over `corpus`, and each document's record —
  its catalog entry from the graph (`db`, the snapshot; see
  wiki.graph.derived/catalog-docs: title, and for an annotation its pages, anchors
  and kind) plus its token length. The catalog is that same query, so the two
  never disagree. -> the number of documents indexed."
  [db]
  (let [meta     (derived/catalog-docs db)
        entries  (vec (for [{:keys [rel text]} (corpus)]
                        (let [m (or (get meta rel)
                                    (throw (ex-info (str "the graph has no catalog entry for " rel
                                                         " — the snapshot is stale: run wiki build-index")
                                                    {:wiki/error true})))
                              tokens (fold/tokenize @text)]
                          {:rel rel :doc (assoc m "len" (count tokens)) :counts (frequencies tokens)})))
        docs     (into {} (map (juxt :rel :doc)) entries)
        postings (persistent!
                  (reduce (fn [p {:keys [rel counts]}]
                            (reduce-kv (fn [p tok n]
                                         (assoc! p tok (assoc (get p tok {}) rel n)))
                                       p counts))
                          (transient {})
                          entries))
        n        (count docs)
        avgdl    (if (pos? n) (/ (double (reduce + (map #(get % "len") (vals docs)))) n) 0.0)]
    (text/spit-whole! (nss/file "search-index.json")
          (str (pyjson/sorted {"version" 3 "k1" 1.5 "b" 0.75 "n_docs" n "avgdl" avgdl
                               "docs" docs "postings" postings})
               "\n"))
    ;; catalog.json is a graph query now (wiki.graph.derived); a copy left by an
    ;; older build would only mislead
    (.delete (nss/file "catalog.json"))
    n))
