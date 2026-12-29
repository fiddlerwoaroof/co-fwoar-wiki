(ns wiki.embed
  "Shared embedding utilities for the wiki's semantic layer.

  The model is nomic-embed-text-v2-moe (768-dim, 512-token), served by a llama.cpp
  OpenAI-compatible server:

    POST /v1/embeddings  {model, input: [str ...]} -> {data: [{index, embedding}]}
    POST /tokenize       {content: str}            -> {tokens: [int ...]}
    POST /detokenize     {tokens: [int ...]}       -> {content: str}

  llama.cpp rejects (HTTP 400) an input over 512 tokens rather than truncating, so
  every text embedded is chunked to fit. nomic needs a task prefix on every input:
  \"search_document: \" for indexed text, \"search_query: \" for queries. Every input
  is Unicode-folded first, so the model sees one spelling regardless of ligatures
  and umlauts (hæc and haec tokenize disjointly).

  Embeddings live under embeddings/: doc.npy [n_docs, 768], chunks.npy
  [n_chunks, 768] (float32, L2-normalized) and manifest.json (parallel metadata).
  The endpoint and model are the knowledge base's (models.json, \"embed\"), or the
  environment's: EMBED_API_BASE, EMBED_MODEL.

  Port of scripts/embed_lib.py."
  (:refer-clojure :exclude [chunk])
  (:require [wiki.env :as env]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.fold :as fold]
            [wiki.namespaces :as nss]
            [wiki.npy :as npy]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Duration)))

(defn- configured
  "What the knowledge base's models.json says of its embedding server, under
  \"embed\": {\"api_base\" \"model\"} — where a server is a knowledge base's to name,
  not the program's."
  []
  (try (let [m (get (json/read-str (slurp (nss/file "models.json"))) "embed")] (when (map? m) m))
       (catch Exception _ nil)))

(defn- named-base []
  (or (env/get "EMBED_API_BASE") (not-empty (str (get (configured) "api_base")))))

(defn server?
  "Is an embedding server named? A knowledge base with none has search by words alone."
  []
  (some? (named-base)))

(defn api-base
  "The embedding server: $EMBED_API_BASE, else the knowledge base's (models.json,
  \"embed\": {\"api_base\"}). The program has none of its own: with neither, it says so."
  []
  (let [base (named-base)]
    (when-not base
      (throw (ex-info "no embedding server: set EMBED_API_BASE, or \"embed\": {\"api_base\": …} in models.json"
                      {:wiki/error true})))
    (text/rstrip-chars base "/")))
(defn model "The embedding model asked for: $EMBED_MODEL, else the knowledge base's (models.json, \"embed\": {\"model\"}), else nomic v2." []
  (or (env/get "EMBED_MODEL") (not-empty (str (get (configured) "model")))
      "nomic-ai/nomic-embed-text-v2-moe-GGUF:q8_0"))
(def doc-prefix "search_document: ")
(def query-prefix "search_query: ")
(def max-ctx 512)
(def dim 768)
(def safety 8) ; room for BOS/EOS + prefix rounding under max-ctx
(def stride-tokens 384) ; chunk-sliding's advance per window
(def min-final-chunk-tokens 128) ; a shorter trailing chunk is pure overlap

;; ----------------------------------------------------------------------- HTTP

(def ^:private client
  (delay (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 30)) .build)))

(def ^:dynamic *retry-delays*
  "How long (ms) to wait before asking the embedding server again, once for each
  further try, when a request is dropped, times out, or the server says it is not
  ready (502, 503, 504): a long build is not lost to one dropped connection
  (ticket:4a52e2a0)."
  [1000 5000 20000])

(def ^:dynamic *request-timeout*
  "Seconds one request to the embedding server may take to be answered, or nil for
  the long default (a build's, 180 s). A query is asked under `query-timeout`."
  nil)

(def default-query-timeout "Seconds a query's embedding may take before it is given up." 5)

(defn query-timeout
  "Seconds a request that embeds a search query may wait for the server: $EMBED_QUERY_TIMEOUT
  (a positive number), else `default-query-timeout`."
  []
  (let [n (try (some-> (env/get "EMBED_QUERY_TIMEOUT") str/trim not-empty Double/parseDouble)
               (catch NumberFormatException _ nil))]
    (if (and n (pos? n)) n default-query-timeout)))

(defn- send-once
  "One request -> its response, or a throwable saying why there is none."
  [^HttpRequest req]
  (try (.send ^HttpClient @client req (HttpResponse$BodyHandlers/ofString StandardCharsets/UTF_8))
       (catch java.io.IOException e e)))

(defn- post
  "POST JSON; -> the parsed response. Throws ex-info with :status on an HTTP error."
  [path payload]
  (let [req  (-> (HttpRequest/newBuilder (URI/create (str (api-base) path)))
                 (.timeout (if *request-timeout*
                             (Duration/ofMillis (long (* 1000 *request-timeout*)))
                             (Duration/ofSeconds 180)))
                 (.header "Content-Type" "application/json")
                 (.POST (HttpRequest$BodyPublishers/ofString (json/write-str payload) StandardCharsets/UTF_8))
                 .build)
        why  (fn [r] (if (instance? Throwable r)
                       (or (ex-message r) (.getSimpleName (class r)))
                       (str "HTTP " (.statusCode ^java.net.http.HttpResponse r))))
        again? (fn [r] (or (instance? Throwable r)
                           (#{502 503 504} (.statusCode ^java.net.http.HttpResponse r))))
        resp (loop [r (send-once req) waits (seq *retry-delays*)]
               (if (and (again? r) waits)
                 (do (binding [*out* *err*]
                       (println (str "embedding server: " (why r) "; asking again in "
                                     (quot (long (first waits)) 1000) "s")))
                     (Thread/sleep (long (first waits)))
                     (recur (send-once req) (next waits)))
                 r))
        ^java.net.http.HttpResponse resp
        (if (instance? Throwable resp)
          (throw (ex-info (str "cannot reach the embedding server at " (api-base) " ("
                               (why resp) "); set EMBED_API_BASE")
                          {:wiki/error true} resp))
          resp)]
    (when (>= (.statusCode resp) 400)
      (throw (ex-info (str "embedding server: HTTP " (.statusCode resp) " for " path)
                      {:status (.statusCode resp)})))
    (json/read-str (.body resp))))

(defn tokenize-ids [s]
  (get (post "/tokenize" {"content" s}) "tokens" []))

(defn count-tokens
  "Exact token count from the server's tokenizer."
  [s]
  (count (tokenize-ids s)))

(defn- detokenize [ids]
  (get (post "/detokenize" {"tokens" ids}) "content"))

(def ^:private prefix-tokens (memoize count-tokens))

(defn chunk-token-budget
  "Tokens of body text a chunk may hold, given the prefix and safety margin."
  []
  (- max-ctx (prefix-tokens doc-prefix) safety))

(defn query-token-budget []
  (- max-ctx (prefix-tokens query-prefix) safety))

(defn- embed-raw
  "Embed pre-prefixed inputs -> seq of vectors of doubles; splits a batch on an
  HTTP error (e.g. one oversize input)."
  [inputs]
  (let [out (try (post "/v1/embeddings" {"model" (model) "input" inputs})
                 (catch clojure.lang.ExceptionInfo e
                   (if (and (:status (ex-data e)) (> (count inputs) 1)) ::split (throw e))))]
    (if (= out ::split)
      (let [mid (quot (count inputs) 2)]
        (concat (embed-raw (subvec inputs 0 mid)) (embed-raw (subvec inputs mid))))
      (map #(get % "embedding") (sort-by #(get % "index" 0) (get out "data"))))))

(defn embed
  "Embed texts (each folded and given `prefix`) -> an L2-normalized [n, dim] matrix."
  ([texts] (embed texts doc-prefix))
  ([texts prefix]
   (let [vecs (mapcat (fn [batch] (embed-raw (mapv #(str prefix (fold/fold %)) batch)))
                      (partition-all 32 texts))
         data (float-array (* dim (count texts)))]
     (doseq [[i v] (map-indexed vector vecs)
             [j x] (map-indexed vector v)]
       (aset data (+ (* (long i) dim) (long j)) (float x)))
     (npy/l2norm! (npy/matrix (count texts) dim data)))))

;; ------------------------------------------- chunking: structure-aware, no overlap

(defn- blocks
  "Split into blocks on blank lines."
  [s]
  (->> (str/split s #"\n" -1)
       (partition-by #(= "" (text/strip %)))
       (remove #(= "" (text/strip (first %))))
       (map #(str/join "\n" %))))

(defn- hard-split
  "Split an over-long block on sentence, then whitespace, boundaries."
  [s char-budget]
  (let [units (if (re-find #"(?U)[.!?]\s" s)
                (str/split s #"(?U)(?<=[.!?])\s+" -1)
                (re-seq #"(?U)\S+" s))
        [pieces cur]
        (reduce (fn [[pieces cur] u]
                  (let [cand (if (= cur "") u (text/strip (str cur " " u)))]
                    (if (and (> (text/cp-count cand) char-budget) (not= cur ""))
                      [(conj pieces cur) u]
                      [pieces cand])))
                [[] ""]
                units)]
    (cond-> pieces (not= cur "") (conj cur))))

(defn- fit
  "-> [[chunk n-tokens] ...] all within budget, halving anything over. Tokens are
  counted on the folded text — what `embed` actually sends."
  [s budget]
  (let [n (count-tokens (fold/fold s))
        words (vec (re-seq #"(?U)\S+" s))]
    (if (or (<= n budget) (<= (count words) 1))
      [[s n]] ; (a single huge token: let the server deal with it)
      (let [mid (quot (count words) 2)]
        (into (fit (str/join " " (subvec words 0 mid)) budget)
              (fit (str/join " " (subvec words mid)) budget))))))

(defn chunk
  "Pack a document into [[chunk-text n-tokens] ...], each within the token budget:
  greedy packing of blocks by a conservative char estimate (~3 chars/token), then
  an exact token check per chunk. Used for queries; documents use chunk-sliding."
  ([s] (chunk s (chunk-token-budget)))
  ([s budget]
   (let [char-budget (* budget 3)
         flush (fn [packed cur] (cond-> packed (seq cur) (conj (str/join "\n\n" cur))))
         [packed cur _]
         (reduce (fn [[packed cur cur-len] block]
                   (let [len (text/cp-count block)
                         [packed cur cur-len] (if (and (seq cur) (> (+ cur-len len) char-budget))
                                                [(flush packed cur) [] 0]
                                                [packed cur cur-len])]
                     (if (> len char-budget)
                       [(into (flush packed cur) (hard-split block char-budget)) [] 0]
                       [packed (conj cur block) (+ cur-len len 2)])))
                 [[] [] 0]
                 (blocks s))]
     (vec (mapcat #(fit % budget) (remove #(= "" (text/strip %)) (flush packed cur)))))))

(defn chunk-sliding
  "Pack a document into overlapping [[chunk-text n-tokens] ...] windows: exact
  token-id windows of `budget` tokens advancing `stride-tokens` each step, so no
  content sits at one chunk's edge without a neighbour giving it context. A
  trailing chunk under min-final-chunk-tokens is dropped (pure overlap)."
  [s budget]
  (let [ids (vec (tokenize-ids (fold/fold s)))
        n   (count ids)]
    (if (zero? n)
      []
      (let [out (loop [start 0, out []]
                  (let [end (min (+ start budget) n)
                        out (conj out [(detokenize (subvec ids start end)) (- end start)])]
                    (if (>= end n) out (recur (+ start stride-tokens) out))))]
        (if (and (> (count out) 1) (< (second (peek out)) min-final-chunk-tokens))
          (pop out)
          out)))))

(defn embed-query-multi
  "Embed a query as one or more vectors ([k, dim]): a long query (a whole page
  seeding review-mode retrieval) is chunked so all of it contributes."
  [s]
  ;; A query is asked of by someone waiting: each request is bounded and not asked
  ;; again, so a server that does not answer fails the search (which then goes
  ;; lexical) instead of holding it (ticket:6f452056).
  (binding [*request-timeout* (query-timeout)
            *retry-delays*    []]
    (let [chunks (mapv first (chunk s (query-token-budget)))]
      (embed (if (seq chunks) chunks [s]) query-prefix))))

(defn embed-query
  "Embed a query to a single L2-normalized vector; an over-length query is chunked
  and mean-pooled."
  ^floats [s]
  (let [{:keys [rows ^floats data] :as m} (embed-query-multi s)]
    (if (= 1 rows)
      (npy/row m 0)
      (let [mean (float-array dim)]
        (dotimes [i rows]
          (dotimes [j dim]
            (aset mean j (float (+ (aget mean j) (aget data (+ (* i dim) j)))))))
        (dotimes [j dim] (aset mean j (float (/ (aget mean j) (float rows)))))
        (:data (npy/l2norm! (npy/matrix 1 dim mean)))))))

;; ------------------------------------------------------------------- metadata

(defn preview
  ([s] (preview s 240))
  ([s length] (text/truncate (text/strip (text/squeeze s)) length)))

(defn heading-of
  "The first markdown heading a chunk falls under, if any."
  [s]
  (or (some (fn [line]
              (when (re-find #"(?U)^#{1,6}\s" line)
                (text/strip (str/replace line #"^#+" ""))))
            (str/split s #"\n" -1))
      ""))

(defn content-hash [^String s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" %) digest)) 0 16)))

(defn ref-of
  "Namespaced ref for a repo-relative path (falls back to the path)."
  [rel]
  (or (nss/ref-for-path rel) rel))

;; ---------------------------------------------------------------- persistence

(defn load-index
  "-> {:manifest :docs :chunks} (the manifest as parsed JSON, the two matrices),
  or nil when there is no embeddings/manifest.json."
  []
  (let [f (nss/file "embeddings" "manifest.json")]
    (when (.exists f)
      (let [mat (fn [name]
                  (let [m (nss/file "embeddings" name)]
                    (if (.exists m) (npy/load-matrix m) (npy/zeros 0 dim))))]
        {:manifest (json/read-str (slurp f))
         :docs     (mat "doc.npy")
         :chunks   (mat "chunks.npy")}))))

(defn save-index!
  "Write the index: the manifest and its two matrices. Each is written whole beside
  its place and the three are then moved in together, so a run stopped while it
  writes leaves the index it found (a build writes it more than once:
  ticket:4a52e2a0)."
  [manifest docs chunks]
  (.mkdirs (nss/file "embeddings"))
  (let [place   (fn [name] (nss/file "embeddings" name))
        beside  (fn [name] (nss/file "embeddings" (str "." name ".writing")))
        move!   (fn [name]
                  (let [from (.toPath ^java.io.File (beside name)) to (.toPath ^java.io.File (place name))
                        opts (fn [& o] (into-array java.nio.file.CopyOption o))]
                    (try (java.nio.file.Files/move from to (opts java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                                                 java.nio.file.StandardCopyOption/REPLACE_EXISTING))
                         (catch java.nio.file.AtomicMoveNotSupportedException _
                           (java.nio.file.Files/move from to (opts java.nio.file.StandardCopyOption/REPLACE_EXISTING))))))]
    (npy/save-matrix (beside "doc.npy") docs)
    (npy/save-matrix (beside "chunks.npy") chunks)
    (spit (beside "manifest.json") (str (pyjson/indented manifest) "\n"))
    (run! move! ["doc.npy" "chunks.npy" "manifest.json"])))
