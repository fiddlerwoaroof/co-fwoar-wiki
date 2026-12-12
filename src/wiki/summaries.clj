(ns wiki.summaries
  "Lazily generated one-paragraph summaries of wiki pages: what a link preview
  shows as the page's description.

  The fast local model writes a first-pass summary the first time a page is
  served (the operator's decision, facts#b6278581: the lazy summaries stay beside
  the rule that no model is asked unshown); `ensure!` reuses it while the page is
  unchanged (by content hash) or once a human has edited it. **A server started
  for a test asks nothing**: with WIKI_SUMMARIES=off in the environment
  `ensure-async!` does nothing (ticket:44aab663 — a browser test run once rewrote
  graph/summaries/ with a model's text). `wiki summaries stale` lists what is
  missing or out of date, `regen REF|--stale [--model ID]` writes on request. Each summary is scored by cosine similarity between
  the page's vector and the summary's, so the review queue lists the likeliest
  divergences first. Approving marks a row reviewed; editing replaces the text,
  pins it (never regenerated) and re-scores it.

  The summaries are committed like the rest of the knowledge base: one file per
  page, graph/summaries/<ref>.json, holding a single entity map in the graph's own
  vocabulary (`:node/ref`, `:summary/text`, `:summary/reviewed`, ...). The
  graph pipeline loads them, so a summary and its review state are graph facts
  (see the [[graph-store]] page), and git is their history and backup. A write
  replaces the one file, so concurrent edits of different pages never conflict.

  A row, as the commands and the server see it:
  {\"ref\" \"title\" \"summary\" \"content_hash\" \"model\" \"score\" \"reviewed\" 0|1
   \"edited\" 0|1 \"created_at\" \"updated_at\"} (times as ISO-8601 strings).

  Ports of scripts/summary_store.py and scripts/review_summaries.py."
  (:require [wiki.env :as env]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.ask :as ask]
            [wiki.cli :as cli]
            [wiki.embed :as e]
            [wiki.models :as models]
            [wiki.namespaces :as nss]
            [wiki.npy :as npy]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text])
  (:import (java.io File)
           (java.util.concurrent ConcurrentHashMap Semaphore)))

;; The summary doubles as the link-preview description (scrapers truncate it
;; themselves). The cap is a runaway guard, not a target.
(def max-summary-chars 2400)
(def ^:private system-prompt "You are a careful, precise summarizer.")
(def ^:private prompt
  (str "Summarize the text below in one paragraph of plain prose. Preserve the specific "
       "facts exactly as stated — names, dates, numbers, and technical terms — and the "
       "central claims, definitions, and the relationships between them. Cover every major "
       "point and omit nothing important, but add nothing that is not in the text. Output "
       "only the summary, with no headings, labels, or bullet lists."))

;; ---------------------------------------------------------------------- store

(def dir "Where the summary files live, under the knowledge-base root." "graph/summaries")

;; row field <-> graph attribute, in the order a file lists them
(def ^:private attrs
  [["title" ":summary/title"] ["summary" ":summary/text"] ["content_hash" ":summary/hash"]
   ["model" ":summary/model"] ["score" ":summary/score"] ["reviewed" ":summary/reviewed"]
   ["edited" ":summary/edited"] ["created_at" ":summary/created"] ["updated_at" ":summary/updated"]])
(def ^:private flag? #{"reviewed" "edited"})
(def graph-attrs "The attributes a summary file holds, in file order." (mapv second attrs))

(def on-change
  "Called with the ref after any summary file is written or deleted (the server
  sets it to rebuild the graph)."
  (atom nil))

(defn- file-of ^File [ref] (nss/file dir (str ref ".json")))

(defn- row-of [entity]
  (when-let [ref (get entity ":node/ref")]
    (into (array-map "ref" ref)
          (for [[f a] attrs
                :let [v (get entity a)]]
            [f (if (flag? f) (if v 1 0) v)]))))

(defn- entity-of [row]
  ;; an array-map built whole: `into` would turn one past 8 keys into a hash-map
  (apply array-map ":node/ref" (get row "ref")
         (mapcat (fn [[f a]]
                   (let [v (get row f)]
                     (when (some? v) [a (if (flag? f) (boolean (and v (not= v 0))) v)])))
                 attrs)))

(defn- read-file [^File f]
  (try (row-of (json/read-str (slurp f)))
       (catch Exception e
         (binding [*out* *err*] (println "summaries: skipping" (.getName f) "-" (ex-message e)))
         nil)))

(defn get-summary [ref]
  (let [f (file-of ref)]
    (when (.isFile f) (read-file f))))

(defn all-summaries
  "Every row. order \"score\" lists the review queue worst-first (unreviewed first,
  then unscored, then lowest score); \"ref\" alphabetically; \"updated\" newest first."
  ([] (all-summaries "ref"))
  ([order]
   (let [d    (nss/file dir)
         rows (keep read-file (sort (filter #(str/ends-with? (.getName ^File %) ".json")
                                            (or (seq (.listFiles d)) []))))]
     (vec (case order
            ;; ties keep the order the rows were first written in
            "score" (sort-by (fn [r] [(get r "reviewed") (if (nil? (get r "score")) 0 1)
                                      (or (get r "score") 0.0) (or (get r "created_at") "") (get r "ref")])
                             rows)
            "updated" (sort-by (fn [r] [(get r "updated_at") (get r "ref")])
                               #(compare %2 %1) rows)
            (sort-by #(get % "ref") rows))))))

(defn- write-row! [row]
  (let [f   (file-of (get row "ref"))
        tmp (File. (.getParentFile f) (str (.getName f) ".tmp"))]
    (.mkdirs (.getParentFile f))
    ;; write then rename, so a reader never sees half a file
    (spit tmp (str (pyjson/indented (entity-of row) {:indent 1}) "\n"))
    (.renameTo tmp f)
    (when-let [cb @on-change] (cb (get row "ref")))))

(defn- put!
  "Set fields of a row (creating it); a nil value clears the field."
  [ref changes]
  (write-row! (merge (or (get-summary ref) {"ref" ref}) changes))
  nil)

(defn delete! [ref]
  (let [f (file-of ref)]
    (if (.isFile f)
      (do (.delete f)
          (when-let [cb @on-change] (cb ref))
          true)
      false)))

(defn- now [] (str (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS)))

;; ----------------------------------------------------------------- generation

(defn wiki-ref?
  "Only existing wiki pages get summaries."
  [ref]
  (let [ref (text/strip (or ref ""))]
    (boolean (and (not= ref "") (not (contains? nss/specials ref))
                  (= "wiki" (:name (first (nss/split-ref ref))))
                  (some-> (nss/resolve-rel ref) nss/file .isFile)))))

(defn clean
  "A summary is plain-prose metadata, but the model sometimes echoes the page's
  markdown or wraps its answer in quotes: flatten links and emphasis, trim, cap."
  [s]
  (let [s (-> (str/join " " (re-seq #"(?U)\S+" (or s "")))
              (str/replace #"\[\[(?:[^\]|]+\|)?([^\]]+)\]\]" "$1") ; [[ref|label]] -> label
              (str/replace #"\[([^\]]+)\]\([^)]+\)" "$1")          ; [text](url) -> text
              (str/replace #"[*_`]+" ""))
        s (-> s text/strip (text/strip-chars "\"") (text/strip-chars "'") text/strip)]
    (if (> (text/cp-count s) max-summary-chars)
      (str (str/replace (text/cp-take s (dec max-summary-chars)) #"(?U)\s+\z" "") "…")
      s)))

(defn- generate
  "-> [summary model-id] from the model named (a models.json id), else the
  summary model ($SUMMARY_MODEL, else the registry default). Only the content
  stream is kept: a reasoning model's thinking arrives separately, so max-tokens
  leaves room for both."
  [title body model-id]
  (let [m    (models/resolve-model (or (not-empty model-id) (env/get "SUMMARY_MODEL" "")))
        base (get m "api_base")
        key  (or (models/api-key m) "")
        model (or (not-empty (get m "model")) (ask/detect-model base key))
        parts (StringBuilder.)]
    (ask/chat-stream {:api-base base :model model :api-key key :temperature 1.0 :max-tokens 8192
                      :provider (not-empty (get m "provider"))
                      :messages [{"role" "system" "content" system-prompt}
                                 {"role" "user" "content" (str prompt "\n\nTitle: " title "\n\n" (text/cp-take body 12000))}]}
                     (fn [[kind piece]] (when (= kind "content") (.append parts ^String piece))))
    [(clean (str parts)) (or (not-empty (get m "id")) model)]))

(defn- embed-doc
  "One length-safe document vector: chunk, embed, token-weighted mean, renormalize."
  ^floats [s]
  (let [parts (or (seq (e/chunk s)) [[s 1]])
        vecs  (e/embed (mapv first parts))
        ^floats data (:data vecs)
        total (float (max 1.0 (double (reduce + (map second parts)))))
        out   (float-array e/dim)]
    (doseq [[i [_ tokens]] (map-indexed vector parts)]
      (dotimes [j e/dim]
        (aset out j (float (+ (aget out j) (float (* (aget data (+ (* (long i) e/dim) j)) (float tokens))))))))
    (dotimes [j e/dim] (aset out j (float (/ (aget out j) total))))
    (:data (npy/l2norm! (npy/matrix 1 e/dim out)))))

(defn- page-vector
  "The page's stored document vector when it has been embedded, else a fresh one."
  ^floats [ref s]
  (or (when-let [{:keys [manifest docs]} (e/load-index)]
        (when-let [i (first (keep-indexed (fn [i d] (when (= ref (get d "ref")) i)) (get manifest "docs")))]
          (npy/row docs i)))
      (embed-doc s)))

(defn- score
  "Cosine similarity of page and summary, or nil when the embedder is unavailable."
  [ref page summary]
  (try
    (let [^floats a (page-vector ref page) ^floats b (embed-doc summary)]
      (loop [j 0, s (float 0.0)]
        (if (< j e/dim) (recur (inc j) (float (+ s (float (* (aget a j) (aget b j)))))) (double s))))
    (catch Exception _ nil)))

(def ^:private locks (ConcurrentHashMap.))
;; Cap concurrent generations so a burst of crawler hits can't stampede the model.
;; (A delay: the environment is set by the entry point, after this is loaded.)
(def ^:private generating
  (delay (Semaphore. (or (some-> (env/get "SUMMARY_CONCURRENCY") parse-long) 2))))

(defn- page-text [ref] (text/read-text (nss/file (nss/resolve-rel ref))))

(defn ensure!
  "The summary row for a wiki ref, generating it if missing or stale. A row is
  reused when the page is unchanged or the row was human-edited. With
  :regenerate? false, whatever exists is returned without calling the model;
  :model names the models.json entry that writes it."
  ([ref] (ensure! ref {:regenerate? true}))
  ([ref {:keys [regenerate? model] :or {regenerate? true}}]
   (when (wiki-ref? ref)
     (let [page   (page-text ref)
           h      (e/content-hash page)
           fresh? (fn [row] (and row (or (= 1 (get row "edited")) (= h (get row "content_hash")))))
           row    (get-summary ref)]
       (cond
         (fresh? row) row
         (not regenerate?) row
         :else
         ;; one lock per ref, shared through `locks` (not local, whatever the linter thinks)
         #_{:clj-kondo/ignore [:locking-suspicious-lock]}
         (locking (.computeIfAbsent ^ConcurrentHashMap locks ref (fn [_] (Object.)))
           (let [row (get-summary ref)] ; re-check inside the lock
             (if (fresh? row)
               row
               (let [title (or (not-empty (e/heading-of page)) ref)
                     [summary model] (do (.acquire ^Semaphore @generating)
                                         (try (generate title page model)
                                              (finally (.release ^Semaphore @generating))))
                     t (now)]
                 (put! ref (cond-> {"title" title "summary" summary "content_hash" h "model" model
                                    "score" (score ref page summary) "reviewed" 0 "updated_at" t}
                             (nil? row) (assoc "edited" 0 "created_at" t)))
                 (get-summary ref))))))))))

(defn lazy?
  "May a page being served start its summary? Not where the environment says
  WIKI_SUMMARIES=off — what a test harness sets for the server it starts, so that a
  test run asks no model. Unset (the default), summaries are lazy as ever."
  []
  (not= "off" (some-> (env/get "WIKI_SUMMARIES") str/trim str/lower-case)))

(defn ensure-async!
  "Generate in the background, so a request is never blocked on the model. Does
  nothing where `lazy?` says no."
  [ref]
  (when (lazy?)
    (future (try (ensure! ref) (catch Exception _ nil)))))

(defn stale
  "The refs of wiki pages whose summary is missing or was written from another
  version of the page (and not pinned by a human edit), sorted: what `regen
  --stale` would write. Reads files only."
  []
  (let [d (nss/file "wiki")]
    (vec (sort (for [^File f (or (seq (.listFiles d)) [])
                     :let [n (.getName f)]
                     :when (and (.isFile f) (str/ends-with? n ".md"))
                     :let [ref (subs n 0 (- (count n) 3))
                           row (get-summary ref)]
                     :when (not (and row (or (= 1 (get row "edited"))
                                             (= (e/content-hash (page-text ref)) (get row "content_hash")))))]
                 ref)))))

(defn set-reviewed! [ref reviewed?]
  (if (get-summary ref)
    (do (put! ref {"reviewed" (if reviewed? 1 0) "updated_at" (now)}) true)
    false))

(defn set-summary!
  "A human edit: replace the text, re-score it, and pin it so it is never regenerated."
  [ref summary]
  (when (wiki-ref? ref)
    (let [page (page-text ref) summary (clean summary) t (now)]
      (put! ref (cond-> {"summary" summary "score" (score ref page summary) "edited" 1 "reviewed" 1 "updated_at" t}
                  (nil? (get-summary ref))
                  (assoc "title" (or (not-empty (e/heading-of page)) ref)
                         "content_hash" (e/content-hash page) "model" "human" "created_at" t)))
      (get-summary ref))))

;; ------------------------------------------------------------------------ CLI

(defn- fmt-score [s] (if (nil? s) "  —  " (format "%+.3f" (double s))))
(defn- py-str [v] (cond (nil? v) "None" :else (str v)))

(def cli-spec
  "Structured CLI specification for `wiki summaries`."
  {:doc "review the lazily generated page summaries used in link previews"
   :subcommands
   [["list"    {:doc "list summaries, worst cosine score first"
                :positionals []
                :options [{:long "--all" :doc "include reviewed summaries"}
                          {:long "--limit" :arg "N" :type :long :default 50 :doc "maximum entries"}]}]
    ["show"    {:doc "show a page's summary metadata and text"
                :positionals [{:name "REF" :required true}]
                :options []}]
    ["approve" {:doc "mark a summary reviewed"
                :positionals [{:name "REF" :required true}]
                :options []}]
    ["edit"    {:doc "set and pin a summary manually"
                :positionals [{:name "REF" :required true} {:name "TEXT" :required true}]
                :options []}]
    ["stale"   {:doc "list the pages whose summary is missing or older than the page (asks no model)"
                :positionals []
                :options []}]
    ["regen"   {:doc "delete and regenerate a page's summary (a request to a model), or with --stale every missing or stale one"
                :positionals [{:name "REF"}]
                :options [{:long "--stale" :doc "every page `summaries stale` lists, in place of REF"}
                          {:long "--model" :arg "ID" :doc "models.json id (default: $SUMMARY_MODEL, else the registry's default)"}]}]
    ["delete"  {:doc "delete a summary file"
                :positionals [{:name "REF" :required true}]
                :options []}]
    ["import"  {:doc "import summary rows from JSON"
                :positionals [{:name "FILE" :required true}]
                :options []}]]})

(defn run
  "The summaries command — see `cli-spec`. -> exit code."
  [args]
  (cli/handle!
   "summaries" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (let [ref     (first pos)
           missing (fn [] (str "no summary for '" ref "'"))
           fail    (fn [msg] (binding [*out* *err*] (println msg)) 1)]
       (case sub
         "list" (let [all?  (opts "--all")
                      limit (or (opts "--limit") 50)
                      rows  (take limit (cond->> (all-summaries "score") (not all?) (filter #(zero? (get % "reviewed")))))]
                  (if (empty? rows)
                    (println (if all? "no summaries yet." "nothing to review."))
                    (do (println (format "%7s  %3s %2s  ref" "score" "rev" "ed"))
                        (doseq [r rows]
                          (println (format "%7s  %3s  %s" (fmt-score (get r "score"))
                                           (str (if (= 1 (get r "reviewed")) "✓" " ") (if (= 1 (get r "edited")) " E" "  "))
                                           (get r "ref")))
                          (println (str "           " (text/cp-take (or (get r "summary") "") 100))))))
                  0)
         "show" (if-let [r (get-summary ref)]
                  (do (doseq [k ["ref" "title" "model" "score" "reviewed" "edited"]]
                        (println (format "%10s: %s" k (py-str (get r k)))))
                      (println (format "%10s: %s" "updated" (or (get r "updated_at") "—")))
                      (println (str "\n" (or (get r "summary") "")))
                      0)
                  (fail (missing)))
         "approve" (do (println (if (set-reviewed! ref true) "approved." (missing))) 0)
         "edit" (if-let [r (set-summary! ref (second pos))]
                  (do (println (str "saved (score " (fmt-score (get r "score")) ", pinned as edited).")) 0)
                  (fail (str "'" ref "' is not a wiki page")))
         "stale" (do (run! println (stale)) 0)
         "regen" (let [model (opts "--model")]
                   (cond
                     (opts "--stale")
                     (let [refs (stale)]
                       (doseq [r refs]
                         (let [row (ensure! r {:model model})]
                           (println (str r ": " (fmt-score (get row "score")) " (" (get row "model") ")"))))
                       (println (str "regenerated " (count refs) " summaries."))
                       0)
                     (nil? ref) (fail "summaries regen: give a REF, or --stale")
                     :else
                     (do (delete! ref)
                         (if-let [r (ensure! ref {:model model})]
                           (do (println (str "regenerated (score " (fmt-score (get r "score")) ", " (get r "model") "):\n\n" (get r "summary"))) 0)
                           (fail (str "'" ref "' is not a wiki page"))))))
         "delete" (do (println (if (delete! ref) "deleted." (missing))) 0)
         "import" (let [iso  (fn [t] (if (number? t) ; the old store's epoch seconds
                                       (str (.truncatedTo (java.time.Instant/ofEpochMilli (long (* 1000 (double t))))
                                                          java.time.temporal.ChronoUnit/SECONDS))
                                       t))
                        rows (json/read-str (slurp ref))]
                    (doseq [r rows]
                      (write-row! (-> (select-keys r (cons "ref" (map first attrs)))
                                      (update "created_at" iso)
                                      (update "updated_at" iso))))
                    (println (str "imported " (count rows) " summaries from " ref " into " dir "/"))
                    0))))))
