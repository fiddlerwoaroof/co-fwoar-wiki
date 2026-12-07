(ns wiki.bulk-highlight
  "Turn \\n\\n-delimited paragraphs into `kind: highlight` annotations, located by
  hybrid search across the corpus. Port of scripts/bulk_highlight.py.

      wiki bulk-highlight PARAGRAPHS.txt [--top N] [--threshold T]

  For each blank-line-delimited paragraph: hybrid-search (BM25 fused with the
  embeddings by RRF) for candidate pages, then locate the paragraph inside each
  candidate — an exact contiguous word-sequence match first (tolerant of
  punctuation and markup drift), falling back to a word alignment (difflib's
  matching blocks) for wording that has drifted further (OCR, rewrapped lines,
  smart quotes), accepted only above --threshold. Every match is shown for
  approval before anything is filed. Filing is wiki.edit/create-annotation!, the
  same code the viewer's highlight button runs, so marker-anchored (wiki page)
  and stand-off (source:/raw:/wp:) targets are both handled."
  (:require [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.edit :as edit]
            [wiki.embed :as e]
            [wiki.embeddings :as embeddings]
            [wiki.namespaces :as nss]
            [wiki.search :as search]
            [wiki.text :as text]))

(def ^:private word #"[A-Za-z0-9]+")
(def ^:private md-link #"\[([^\]]*)\]\([^)]*\)")
(def ^:private rrf-k 60)

(defn render-ish
  "A markdown file's visible text, closely enough for word matching: a link's URL
  is never visible in the rendered page, so a quote spanning `[text](url)` would
  otherwise need words the viewer's matcher can never find."
  [s]
  (str/replace s md-link "$1"))

(defn- candidate-pages
  "Ranked repo-relative paths for `query`, fusing lexical and semantic search."
  [query idx emb top]
  (let [lexical  (mapv first (take top (search/bm25 query idx)))
        semantic (if emb (first (embeddings/semantic-doc-ranking query (:manifest emb) (:chunks emb) top)) [])]
    (->> (embeddings/rrf [lexical semantic] [1.0 1.0] rrf-k)
         (sort-by (comp - second))
         (take top)
         (mapv first))))

;; ----------------------------------------------- difflib's matching blocks

(defn- longest-match
  "difflib.SequenceMatcher.find_longest_match without junk heuristics."
  [a b2j alo ahi blo bhi]
  (loop [i alo, j2len {}, best [alo blo 0]]
    (if (>= i ahi)
      best
      (let [[new best]
            (reduce (fn [[new best] j]
                      (if (or (< j blo) (>= j bhi))
                        [new best]
                        (let [k (inc (get j2len (dec j) 0))]
                          [(assoc new j k)
                           (if (> k (nth best 2)) [(- i k -1) (- j k -1) k] best)])))
                    [{} best]
                    (get b2j (nth a i) []))]
        (recur (inc i) new best)))))

(defn matching-blocks
  "difflib.SequenceMatcher(None, a, b, autojunk=False).get_matching_blocks(),
  without the final sentinel: [[i j size] ...] in order."
  [a b]
  (let [b2j (reduce (fn [m [j x]] (update m x (fnil conj []) j)) {} (map-indexed vector b))]
    (loop [queue [[0 (count a) 0 (count b)]], out []]
      (if (empty? queue)
        (sort out)
        (let [[alo ahi blo bhi] (peek queue)
              [i j k :as m] (longest-match a b2j alo ahi blo bhi)
              queue (pop queue)]
          (if (zero? k)
            (recur queue out)
            (recur (cond-> queue
                     (and (< alo i) (< blo j)) (conj [alo i blo j])
                     (and (< (+ i k) ahi) (< (+ j k) bhi)) (conj [(+ i k) ahi (+ j k) bhi]))
                   (conj out m))))))))

(defn fuzzy-locate
  "Best literal span of the target matching `paragraph` -> [quote start match-text], or nil.
  Exact word-sequence match first, then a word alignment above `threshold`."
  [paragraph target threshold markdown?]
  (let [match-text (if markdown? (render-ish target) target)
        words      (vec (re-seq word paragraph))]
    (when (seq words)
      (let [m (re-matcher (re-pattern (str/join "[^A-Za-z0-9]+" (map #(java.util.regex.Pattern/quote %) words)))
                          match-text)]
        (if (.find m)
          [(subs match-text (.start m) (.end m)) (.start m) match-text]
          (let [tm (re-matcher word match-text)
                spans (loop [acc []] (if (.find tm) (recur (conj acc [(.group tm) (.start tm) (.end tm)])) acc))]
            (when (seq spans)
              (let [blocks (remove #(zero? (nth % 2)) (matching-blocks (mapv first spans) words))]
                (when (and (seq blocks)
                           (>= (/ (double (reduce + (map #(nth % 2) blocks))) (count words)) threshold))
                  (let [[fa] (first blocks)
                        [la _ lk] (last blocks)
                        start (nth (nth spans fa) 1)
                        end   (nth (nth spans (+ la lk -1)) 2)]
                    [(subs match-text start end) start match-text]))))))))))

;; ------------------------------------------------------------- the command

(defn- clip [s n] (str (text/cp-take s n) (when (> (count s) n) "…")))

(defn- prompt [paragraph ref quote]
  (println (str "\n" (apply str (repeat 72 "="))))
  (println (str "paragraph: " (clip paragraph 200)))
  (println (str "  match in [[" ref "]]:"))
  (println (str "  \"" (clip quote 200) "\""))
  (print "  highlight this? [y]es / [n]ext candidate / [s]kip paragraph / [q]uit: ")
  (flush)
  (let [c (str/lower-case (str/trim (or (read-line) "q")))]
    (if (#{"y" "n" "s" "q"} c) c "n")))

(def cli-spec
  "Structured CLI specification for `wiki bulk-highlight`."
  {:doc "file highlights in bulk from \\n\\n-delimited text, located by hybrid search; asks before each"
   :positionals [{:name "PARAGRAPHS.txt" :required true :doc "blank-line-delimited paragraphs file"}]
   :options [{:long "--top" :arg "N" :type :long :default 8 :doc "candidate pages per paragraph"}
             {:long "--threshold" :arg "T" :type :double :default 0.7 :doc "minimum alignment ratio"}]})

(defn run
  "The bulk-highlight command. -> exit code."
  [args]
  (cli/handle!
   "bulk-highlight" cli-spec args
   (fn [{:keys [pos opts]}]
     (let [file       (first pos)
           top        (or (opts "--top") 8)
           threshold  (or (opts "--threshold") 0.7)
           paragraphs (->> (str/split (slurp file :encoding "UTF-8") #"\n\s*\n") (map str/trim) (remove str/blank?))]
       (if (empty? paragraphs)
         (do (binding [*out* *err*] (println "no paragraphs found (expected \\n\\n-delimited text)")) 1)
         (let [idx (search/load-index)
               emb (e/load-index)]
           (when-not emb
             (binding [*out* *err*] (println "no embeddings/ index — falling back to lexical-only search")))
           (loop [paras paragraphs, made 0, skipped 0]
             (if (empty? paras)
               (do (println (str "\ndone: " made " highlight(s) made, " skipped " skipped")) 0)
               (let [para (first paras)
                     outcome
                     (loop [paths (candidate-pages para idx emb top)]
                       (if (empty? paths)
                         :none
                         (let [path (first paths)
                               ref  (nss/ref-for-path path)
                               [ns local] (when ref (nss/split-ref ref))
                               f    (when ref (nss/file path))
                               found (when (and ref (:annotatable ns) (.isFile ^java.io.File f))
                                       (fuzzy-locate para (text/read-text f) threshold (nss/markdown-file? ns local)))]
                           (if-not found
                             (recur (rest paths))
                             (let [[quote start match-text] found
                                   c (prompt para ref quote)]
                               (case c
                                 "q" :quit
                                 "s" :skipped
                                 "n" (recur (rest paths))
                                 "y" (let [occ (if (:standoff ns) (edit/occurrence-at match-text quote start) 1)
                                           res (try (edit/create-annotation! ref quote "" occ "highlight")
                                                    (catch Exception ex (println (str "  -> failed: " (ex-message ex) " (trying next candidate)")) nil))]
                                       (if res
                                         (do (println (str "  -> highlighted as " (get res "id"))) :made)
                                         (recur (rest paths))))))))))]
                 (case outcome
                   :quit (do (println (str "\nstopped early: " made " highlight(s) made, " skipped " skipped")) 0)
                   :made (recur (rest paras) (inc made) skipped)
                   :skipped (recur (rest paras) made (inc skipped))
                   :none (do (println (str "\nno match found for: " (clip para 80)))
                             (recur (rest paras) made (inc skipped)))))))))))))
