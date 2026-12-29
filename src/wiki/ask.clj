(ns wiki.ask
  "The wiki's Query operation (read-only), as a reusable engine.

  `ask` runs a query and reports its live session by calling `emit` with events
  (maps with string keys, ready to serialize), so any front end can render it:

    {\"type\" \"meta\"        \"model\" \"api_base\" \"mode\" \"schema\" [refs] \"candidates\" [...]}
    {\"type\" \"reasoning\"   \"text\"}        chain-of-thought chunk
    {\"type\" \"tool_call\"   \"id\" \"name\" \"arguments\"}
    {\"type\" \"tool_result\" \"id\" \"name\" \"chars\" \"preview\"}
    {\"type\" \"answer\"      \"text\"}        answer chunk (markdown)
    {\"type\" \"commentary\"  \"text\"}        a reviewer's working notes (review mode)
    {\"type\" \"metrics\"     token and cost totals}
    {\"type\" \"notice\"      \"message\"}     non-fatal (e.g. tools unsupported)
    {\"type\" \"error\"       \"message\"}
    {\"type\" \"done\"}

  Hybrid retrieval seeds a ranked candidate list (refs + snippets, not full bodies
  — pre-loading whole pages over-feeds the model and suppresses exploration); the
  conventions + catalog (index.md) form a constant, cacheable system prefix; the
  model then works through the wiki, reading what it needs with read_page /
  search_wiki / graph_query and following [[ref]] links, and synthesizes a cited
  answer. With a draft it runs in review mode: a deeper model grounds and improves
  the draft and delivers the finished page through the submit_answer tool.

  The chat backend is any OpenAI-compatible endpoint (tool calls need llama.cpp
  --jinja), from options or env: ASK_API_BASE, ASK_MODEL, ASK_API_KEY. The prompts
  and tool definitions are data, in resources/wiki/ask.json.

  Port of scripts/ask_lib.py and ask.py."
  (:require #_{:clj-kondo/ignore [:unused-namespace]}
            [co.fwoar.moldable.models :as providers]
            [wiki.restricted :as restricted]
            [wiki.env :as env]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.ask-runs :as runs]
            [wiki.cli :as cli]
            [wiki.embed :as e]
            [wiki.embeddings :as embeddings]
            [wiki.graph.commands :as graph]
            [wiki.graph.core :as g]
            [wiki.graph.store :as store]
            [wiki.models :as models]
            [wiki.namespaces :as nss]
            [wiki.plugin :as plugin]
            [wiki.pyjson :as pyjson]
            [wiki.search :as search]
            [wiki.text :as text]))

(def spec
  "Prompts and tool definitions (see resources/wiki/ask.json)."
  (delay (json/read-str (slurp (io/resource "wiki/ask.json")))))

(defn default-api-base
  "The model server asked where a call names none: $ASK_API_BASE, else nil — the
  program has no server of its own; a knowledge base's are in its models.json."
  []
  (env/get "ASK_API_BASE"))
(defn default-model [] (env/get "ASK_MODEL" "")) ; "" -> auto-detect
(defn default-api-key [] (env/get "ASK_API_KEY" ""))

;; read_page returns a character slice, not a whole page: ~10k chars covers most
;; wiki pages whole, and keeping each read small lets every tool result be replayed
;; across turns intact. max-read-chars caps any single slice.
(def default-read-chars 10000)
(def max-read-chars 40000)
(def graph-seeds 8)    ; top text-retrieved wiki pages whose graph neighbours are fused
(def graph-weight 0.5) ; RRF weight of the graph ranking (lexical/semantic are 1.0)
(def submit-nags 1)    ; re-prompts for a review model that stops without submit_answer

(defn- warn [& xs]
  (binding [*out* *err*] (println (apply str xs))))

;; ------------------------------------------------------------------ retrieval

(def ^:private file-cache (atom {}))

(defn cached
  "Load a derived value once per version of the file it comes from."
  [k ^java.io.File f load]
  (let [stamp [(.lastModified f) (.length f)]
        hit   (get @file-cache [k (str f)])]
    (if (= stamp (:stamp hit))
      (:value hit)
      (let [v (load)]
        (swap! file-cache assoc [k (str f)] {:stamp stamp :value v})
        v))))

(defn- ref-of [path] (or (nss/ref-for-path path) path))

(defn- snippet
  "A short teaser from a page body (first prose after the title), for the seed list."
  [path]
  (let [f (nss/file path)]
    (if-not (.isFile f)
      ""
      (let [body (reduce (fn [body line]
                           (let [s (text/strip line)]
                             (if (or (= s "") (str/starts-with? s "#") (str/starts-with? s "---"))
                               body
                               (let [body (conj body s)]
                                 (if (>= (count (mapcat #(re-seq #"(?U)\S+" %) body)) 40)
                                   (reduced body)
                                   body)))))
                         []
                         (text/splitlines (text/read-text f)))]
        (text/truncate (str/join " " (re-seq #"(?U)\S+" (str/join " " body))) 280)))))

(defn- rrf-order
  "Reciprocal Rank Fusion: each doc earns w/(k + rank) from each ranking."
  [rankings weights]
  (mapv first (sort-by (fn [[_ s]] (- (double s))) (embeddings/rrf rankings weights 60))))

(defn retrieve
  "Up to `top` retrieved docs as {\"path\" \"ref\" \"title\" \"heading\" \"snippet\"}.
  Hybrid (BM25 + embeddings, fused by rank) when the embedding index and server are
  both available, BM25 only otherwise; then a lighter graph ranking (wiki pages
  adjacent to the top text hits; ASK_GRAPH=0 disables it). With `prefer-wiki`,
  curated wiki pages are ordered ahead of raw/source/federated hits.

  Authority (from the caller's capability; the defaults are the operator's own CLI):
  `may-read?` (ref -> bool) drops every doc the caller may not read, before any is
  returned; `semantic?` false skips the embedding server.

  The result carries metadata {:lexical-only reason}: nil when the semantic
  ranking took part, else why it did not (\"skipped\" when `semantic?` is false,
  or the embedding error), so a caller can say its hits are BM25 only."
  [query top & {:keys [candidates prefer-wiki may-read? semantic?]
                :or {candidates 100 may-read? (constantly true) semantic? true}}]
  (let [idx      (cached :search (nss/file "search-index.json") search/load-index)
        lexical  (mapv first (take candidates (search/bm25 query idx)))
        semantic (when semantic?
                  (try
                   (let [f (nss/file "embeddings" "manifest.json")
                         {:keys [manifest chunks]} (or (when (.exists f) (cached :embeddings f e/load-index))
                                                       (throw (ex-info "no embeddings index" {})))
                         [paths best] (embeddings/semantic-doc-ranking query manifest chunks candidates)]
                     {:paths paths :best best
                      :meta (into {} (for [d (get manifest "docs")]
                                       [(get d "path") (select-keys d ["ref" "title"])]))})
                   (catch Exception exc ; embed server down / no index -> lexical only
                     (warn "[ask] semantic retrieval unavailable (" (ex-message exc) "); BM25 only")
                     {:error (ex-message exc)})))
        lexical-only (cond (not semantic?) "skipped"
                           (:error semantic) (:error semantic))
        semantic (when-not (:error semantic) semantic)
        rankings (cond-> [lexical] semantic (conj (:paths semantic)))
        weights  (vec (repeat (count rankings) 1.0))
        ranked   (rrf-order rankings weights)
        ranked   (if (= "0" (env/get "ASK_GRAPH"))
                   ranked
                   (let [seeds (->> ranked (filter #(str/starts-with? % "wiki/")) (map ref-of) (take graph-seeds))
                         near  (try
                                 (let [f (nss/file "graph" "db.json")]
                                   (when (and (seq seeds) (.exists f))
                                     (->> (g/neighbors (cached :graph f store/load-db)
                                                       (g/vocabulary (json/read-str (slurp (nss/file "graph" "schema.json"))))
                                                       (vec seeds))
                                          (take candidates)
                                          (mapv #(str "wiki/" (first %) ".md")))))
                                 (catch Exception _ nil))]
                     (if (seq near)
                       (rrf-order (conj rankings near) (conj weights graph-weight))
                       ranked)))
        ranked   (if prefer-wiki ; curated wiki pages first; sources reached via their links
                   (concat (filter #(str/starts-with? % "wiki/") ranked)
                           (remove #(str/starts-with? % "wiki/") ranked))
                   ranked)
        ranked   (filter #(may-read? (ref-of %)) ranked)]
    (with-meta
     (vec (for [path (take top ranked)
               :let [meta (merge (get-in idx ["docs" path]) (get (:meta semantic) path))]]
           (array-map "path" path
                      "ref" (or (not-empty (get meta "ref")) (ref-of path))
                      "title" (or (not-empty (get meta "title")) path)
                      "heading" (or (get-in semantic [:best path "heading"]) "")
                      "snippet" (snippet path))))
     {:lexical-only lexical-only})))

;; ----------------------------------------------------------------- the model
;;
;; Who speaks to a model is a provider (co.fwoar.moldable.models), and every
;; provider is a plugin: the program's own (local, anthropic, openrouter) and the
;; knowledge base's. They are loaded before the first call.

(defn count-tokens
  "How many tokens a text is to the model at an address (its provider's count,
  else a quarter of its characters)."
  [api-base api-key s]
  (plugin/ensure-loaded!)
  (providers/count-tokens api-base api-key s))

(defn detect-model
  "A model's id where none is given: the provider's guess, else a placeholder."
  [api-base api-key]
  (plugin/ensure-loaded!)
  (providers/detect-model api-base api-key))

(defn chat-stream
  "Stream a chat completion, calling `on-delta` with [kind payload] for kind in
  \"reasoning\" \"content\" \"toolcall\" \"usage\": spoken to by the model's provider
  (co.fwoar.moldable.models/chat-stream — named by its models.json entry, or
  claiming its api_base, or the default)."
  [opts on-delta]
  (plugin/ensure-loaded!)
  (providers/chat-stream opts on-delta))

(defn chat-once
  "Collect a single completion's text (no tools). Used for delegation (ask_gemma)."
  ([api-base model api-key messages] (chat-once api-base model api-key messages nil))
  ([api-base model api-key messages opts]
   (plugin/ensure-loaded!)
   (providers/chat-once api-base model api-key messages opts)))

;; Route a content stream into [channel text] pairs, pulling out inline
;; <think>…</think> (reasoning) and Gemma <|tool_call>…<|tool_call|> blocks. A
;; partial delimiter is carried across chunk boundaries, so a tag split between
;; deltas is never mis-emitted.
(def ^:private blocks
  {"<think>" ["</think>" "reasoning"]
   "<|tool_call>" ["<|tool_call|>" "toolcall"]})

(defn- holdback
  "Length of the longest suffix of s that could be the start of one of the tags."
  [^String s tags]
  (reduce max 0
          (for [^String tag tags
                k (range 1 (inc (min (count tag) (count s))))
                :when (str/starts-with? tag (subs s (- (count s) k)))]
            k)))

(defn route-stream
  "-> [[channel text] ...] for a chunk; `state` is an atom holding the carry and
  the open block, if any."
  [chunk state]
  (loop [^String s (str (:carry @state "") chunk), out []]
    (swap! state assoc :carry "")
    (if-let [^String closer (:closer @state)]
      (let [idx (.indexOf s closer)]
        (if (>= idx 0)
          (let [out (cond-> out (pos? idx) (conj [(:channel @state) (subs s 0 idx)]))]
            (swap! state assoc :closer nil :channel nil)
            (recur (subs s (+ idx (count closer))) out))
          (let [cut (- (count s) (holdback s [closer]))]
            (swap! state assoc :carry (subs s cut))
            (cond-> out (pos? cut) (conj [(:channel @state) (subs s 0 cut)])))))
      (let [[i op] (first (sort (for [op (keys blocks)
                                      :let [i (.indexOf s ^String op)]
                                      :when (>= i 0)]
                                  [i op])))]
        (if op
          (let [[closer channel] (blocks op)]
            (swap! state assoc :closer closer :channel channel)
            (recur (subs s (+ i (count op))) (cond-> out (pos? i) (conj ["content" (subs s 0 i)]))))
          (let [cut (- (count s) (holdback s (keys blocks)))]
            (swap! state assoc :carry (subs s cut))
            (cond-> out (pos? cut) (conj ["content" (subs s 0 cut)]))))))))

;; -------------------------------------------------------------------- prompts

(defn pinned-context
  "The always-on schema docs (conventions + catalog), read whole."
  [api-base api-key]
  (vec (for [[rel title] (get @spec "pinned_docs")
             :let [f (nss/file rel)
                   s (when (.isFile f) (text/strip (text/read-text f)))]
             :when (seq s)]
         {"path" rel "ref" rel "title" title "excerpt" s
          "tokens" (count-tokens api-base api-key s)})))

(defn render-system
  "The cacheable prefix: constant instructions + the constant schema docs."
  [schema review?]
  (str/join "\n"
            (concat [(get @spec (if review? "review_system_prompt" "system_prompt"))]
                    (when (seq schema)
                      (concat ["" "# Wiki conventions and catalog (reference)"]
                              (mapcat (fn [d] ["" (str "## " (get d "title")) "" (get d "excerpt")]) schema))))))

(defn heading-tag
  "` › heading` suffix for a seed entry — dropped when it just repeats the title."
  [d]
  (let [h (text/strip (or (get d "heading") ""))]
    (if (and (not= h "") (not= h (text/strip (get d "title" ""))))
      (str " › " h)
      "")))

(defn- candidate-block [candidates header]
  (concat [header ""]
          (mapcat (fn [d]
                    (cond-> [(str "- [[" (get d "ref") "]] — " (get d "title") (heading-tag d))]
                      (seq (get d "snippet")) (conj (str "    " (get d "snippet")))))
                  candidates)
          ["" (get @spec "namespace_legend")]))

(defn render-prompt [question candidates]
  (str/join "\n" (concat (candidate-block candidates (get @spec "prompt_header"))
                         ["" "# Question" question "" (get @spec "prompt_trailer")])))

(defn render-review-prompt
  "The user turn for review mode: question + seed pages + the draft to ground.
  `draft-ref` names the wiki page the draft is, when refining an existing page."
  [question candidates draft prior-model instruction draft-ref]
  (let [fill #(str/replace (get @spec %) "{ref}" draft-ref)]
    (str/join "\n"
              (concat (when (seq draft-ref)
                        [(fill "review_rewrite_heading") "" (fill "review_rewrite_intro") ""])
                      (candidate-block candidates (get @spec "review_header"))
                      ["" "# Question" question ""
                       (str "# Draft answer to review" (when (seq prior-model) (str " (produced by " prior-model ")")))
                       "" draft]
                      (when (seq (text/strip (or instruction "")))
                        ["" "# The operator's specific instructions for this review pass" "" (text/strip instruction)])
                      ["" (get @spec "review_trailer")]))))

;; ---------------------------------------------------------------------- tools

(defn- tool-name [t] (get-in t ["function" "name"]))

(defn build-tools
  "The tool set for a run: read_page/search_wiki/graph_query always; ask_gemma
  when a delegate backend is available; submit_answer in review mode. `allowed` (a
  model's `tools` list) restricts the set."
  [delegate review? allowed]
  (cond->> (concat (get @spec "tools")
                   (when delegate [(get @spec "ask_gemma_tool")])
                   (when review? [(get @spec "submit_tool")]))
    (some? allowed) (filter #((set allowed) (tool-name %)))
    true vec))

(defn parse-gemma-call
  "Parse a Gemma `call:NAME{arg:<|\"|>val<|\"|>, ...}` body into {\"name\" \"arguments\"}."
  [inner]
  (when-let [[_ name body] (re-find #"(?s)call:\s*([A-Za-z0-9_]+)\s*\{(.*)\}" (text/strip inner))]
    {"name" name
     "arguments" (into {} (for [[_ k quoted bare] (re-seq #"(?s)([A-Za-z0-9_]+)\s*:\s*(?:<\|\"\|>(.*?)<\|\"\|>|([^,}]+))" body)]
                            [k (if (some? quoted) quoted (text/strip (or bare "")))]))}))

(defn- unbracket [s] (text/strip-chars (text/strip (str s)) "[]"))

(defn same-ref?
  "True if two refs name the same page (normalizing brackets, namespace and case)."
  [a b]
  (let [a (unbracket a) b (unbracket b)]
    (or (= (str/lower-case a) (str/lower-case b))
        (let [pa (nss/resolve-rel a) pb (nss/resolve-rel b)]
          (boolean (and pa pb (= (str/lower-case pa) (str/lower-case pb))))))))

(defn- read-ref
  "-> [text nil] or [nil error-message], reading the page a ref names — if the
  caller's capability lets it read that page (`may-read?`)."
  [ref may-read?]
  (let [f   (nss/readable-file ref) ; a ref chosen by the model: inside its namespace
        err (fn [why] [nil (str "error: could not read page '" ref "': " why)])]
    (cond
      (not (may-read? ref)) (err "this capability does not allow reading it")
      (nil? f)          (err "[Errno 2] No such file or directory")
      (.isDirectory f)  (err "[Errno 21] Is a directory")
      (not (.isFile f)) (err "[Errno 2] No such file or directory")
      :else             (let [s (text/strip (text/read-text f))]
                          (if (= s "") [nil (str "error: page '" ref "' is empty")] [s nil])))))

(defn- int-arg [x default]
  (cond (integer? x) x
        (and (string? x) (re-matches #"\s*-?\d+\s*" x)) (parse-long (str/trim x))
        (and (float? x) (== x (Math/rint x))) (long x)
        :else default))

(defn- graph-for-a-model
  "The graph a model's queries are answered from (wiki.restricted/to-a-model), cut once
  per version of graph/db.json; nil without one."
  []
  (let [f (nss/file "graph" "db.json")]
    (when (.exists f) (cached :graph-for-a-model f #(restricted/to-a-model (store/load-db))))))

(defn execute-tool
  "Run a tool call and return a text result for the model (read-only). Every read
  is bounded by the caller's capability: `may-read?` per page, `may-graph?` for a
  graph query (which can't be filtered), `may-embed?` for semantic search. A graph
  query is answered from the graph the caller is given — `whole-graph`, (fn []) -> the
  snapshot as its capability reads it (wiki.server/graph-of: without the sensitive facts
  and the Ask runs its token does not open), less what no model reads — and only the
  operator's own command line, which gives none, from the graph's file."
  [name arguments {:keys [per-doc-chars delegate draft-ref may-read? may-graph? may-embed? whole-graph]
                   :or {may-read? (constantly true) may-graph? true may-embed? true}}]
  (case name
    "ask_gemma"
    (let [ref (unbracket (get arguments "ref" "")) prompt (text/strip (str (get arguments "prompt" "")))]
      (cond
        (not delegate) "error: delegation is unavailable"
        (or (= ref "") (= prompt "")) "error: ask_gemma needs both 'ref' and 'prompt'"
        :else
        (let [[page error] (read-ref ref may-read?)]
          (or error
              ;; the delegate answers one narrow question in a single shot, so it gets
              ;; a generous slice, capped so a huge source can't overrun its context
              (let [[page _ end total] (text/clip-words page 0 max-read-chars)
                    page (cond-> page (< end total) (str "\n\n[page truncated to " end " of " total " chars]"))
                    label (get delegate :label "fast model")]
                (try
                  (let [answer (chat-once (:api-base delegate) (:model delegate) (get delegate :api-key "")
                                          [{"role" "system" "content" (get @spec "delegate_system_prompt")}
                                           {"role" "user" "content" (str "# Wiki page: " ref "\n\n" page "\n\n# Question\n" prompt)}]
                                          {:provider (:provider delegate)})]
                    (if (= answer "")
                      (str "[" label "] (no answer)")
                      (str "[" label " on [[" ref "]]] " answer)))
                  (catch Exception exc
                    (str "error: delegate call failed: " (ex-message exc)))))))))

    "read_page"
    (let [ref (unbracket (get arguments "ref" ""))]
      (cond
        (= ref "") "error: missing 'ref'"
        (and (seq draft-ref) (same-ref? ref draft-ref))
        (str/replace (get @spec "self_read_refusal") "{ref}" draft-ref)
        :else
        (let [[page error] (read-ref ref may-read?)]
          (or error
              (let [offset (max 0 (int-arg (get arguments "offset") 0))
                    limit  (int-arg (get arguments "limit") per-doc-chars)
                    limit  (min (max 1 (if (zero? limit) per-doc-chars limit)) max-read-chars)
                    [body start end total] (text/clip-words page offset limit)]
                (cond
                  (= body "")
                  (str "[read_page [[" ref "]]: offset " offset " is at or past the end of the page ("
                       total " chars); nothing to read there.]")
                  (< end total)
                  (str body "\n\n[read_page [[" ref "]]: chars " start "–" end " of " total
                       ". More remains — continue with read_page(ref=\"" ref "\", offset=" end ").]")
                  :else
                  (str body "\n\n[read_page [[" ref "]]: chars " start "–" end " of " total "; end of page.]")))))))

    "search_wiki"
    (let [query (text/strip (str (get arguments "query" "")))]
      (if (= query "")
        "error: missing 'query'"
        (let [n    (int-arg (get arguments "n") 5)
              hits (retrieve query (max 1 (min (if (zero? n) 5 n) 10))
                             :may-read? may-read? :semantic? may-embed?)]
          (if (empty? hits)
            "no results"
            (str/join "\n" (for [h hits] (str "[[" (get h "ref") "]] — " (get h "title"))))))))

    "graph_query"
    (let [q (text/strip (str (get arguments "query" "")))
          inputs (get arguments "inputs")]
      (cond
        (= q "") "error: missing 'query'"
        (not may-graph?) "error: this capability does not allow querying the whole graph"
        :else
        (graph/query-text q (mapv str (cond (nil? inputs) [] (sequential? inputs) inputs :else [inputs])) 60
                          may-read? (if whole-graph
                                      (restricted/to-a-model (:db (whole-graph)))
                                      (graph-for-a-model)))))

    (str "error: unknown tool '" name "'")))

(defn- collect-calls
  "Assemble tool calls from server-parsed deltas, else from a raw <|tool_call> block."
  [server raw step]
  (let [calls (vec (for [[idx c] (sort-by key server)
                         :when (seq (:name c))]
                     (cond-> {"id" (or (not-empty (:id c)) (str "call_" step "_" idx))
                              "name" (:name c)
                              "arguments" (or (when (seq (text/strip (:args c)))
                                                (try (let [a (json/read-str (:args c))] (when (map? a) a))
                                                     (catch Exception _ nil)))
                                              {})}
                       (seq (:extra-content c)) (assoc "extra_content" (:extra-content c)))))]
    (if (and (empty? calls) (seq raw))
      (if-let [parsed (parse-gemma-call (apply str raw))]
        [(assoc parsed "id" (str "call_" step "_0"))]
        [])
      calls)))

;; ----------------------------------------------------------------------- loop

(defn- run-loop
  "The agentic loop. The last step disables tools to force an answer. In review
  mode the model's free text is commentary and the finished page arrives via
  submit_answer; a model that stops without submitting is nagged (with the tool
  forced) before giving up, and a hard cap on turns backstops one that neither
  submits nor stops."
  [{:keys [api-base model api-key temperature max-tokens max-tool-steps tools-enabled
           extra-body tools-spec review?] :as opts}
   messages emit]
  (let [answer-event (if review? "commentary" "answer")
        ;; a provider whose conversations may not change their tools (Anthropic:
        ;; thinking is bound to them): the tools stay as they began on every
        ;; step, and the last step is asked for in an appended message
        fixed?       (boolean (and tools-enabled (seq tools-spec)
                                   (:fixed-tools (do (plugin/ensure-loaded!) (plugin/provider-for opts)))))
        has-submit?  (boolean (some #(= "submit_answer" (tool-name %)) tools-spec))
        metrics      (atom {"prompt_tokens" 0 "completion_tokens" 0 "total_tokens" 0 "cost" 0.0 "calls" 0})
        seen-usage   (atom false)
        finish!      (fn []
                       (when @seen-usage
                         (emit (merge {"type" "metrics"}
                                      (update @metrics "cost" #(/ (Math/round (* (double %) 1e6)) 1e6)))))
                       (emit {"type" "done"}))
        hard-cap     (+ max-tool-steps submit-nags 2)]
    (loop [step 0, nags 0, messages messages]
      (let [final?  (>= step max-tool-steps)
            [tools tool-choice]
            (cond
              fixed? [tools-spec nil]
              (and tools-enabled (not final?)) [tools-spec nil]
              ;; the final step (or a submit-nag) in review mode: keep submit_answer, and
              ;; force it, so the model delivers the page instead of trailing off
              (and tools-enabled review? has-submit?)
              [[(get @spec "submit_tool")] {"type" "function" "function" {"name" "submit_answer"}}]
              :else [nil nil]) ; final step: force a plain prose answer
            router  (atom {})
            content (volatile! [])
            raw     (volatile! [])
            server  (volatile! {})
            usage   (volatile! nil)
            text!   (fn [s] (vswap! content conj s) (emit {"type" answer-event "text" s}))
            outcome
            (try
              (chat-stream
               {:api-base api-base :model model :api-key api-key :messages messages
                :provider (:provider opts)
                :temperature temperature :max-tokens max-tokens :tools tools
                :extra-body extra-body :tool-choice tool-choice}
               (fn [[kind payload]]
                 (case kind
                   "reasoning" (emit {"type" "reasoning" "text" payload})
                   ;; keep only the latest usage of this completion: some servers send
                   ;; a cumulative usage on every chunk, and summing those re-counts
                   "usage" (vreset! usage payload)
                   "toolcall" (doseq [tc payload]
                                (let [idx (get tc "index" 0)
                                      f   (get tc "function")
                                      ec  (get tc "extra_content")]
                                  (vswap! server update idx
                                          (fn [slot]
                                            (cond-> (or slot {:id "" :name "" :args ""})
                                              (seq (get tc "id"))        (assoc :id (get tc "id"))
                                              (seq (get f "name"))       (assoc :name (get f "name"))
                                              (seq (get f "arguments"))  (update :args str (get f "arguments"))
                                              (seq ec)                   (assoc :extra-content ec))))))
                   (doseq [[channel piece] (route-stream payload router)]
                     (case channel
                       "reasoning" (emit {"type" "reasoning" "text" piece})
                       "toolcall"  (vswap! raw conj piece)
                       (text! piece))))))
              (when (seq (:carry @router))
                (if (= "toolcall" (:channel @router))
                  (vswap! raw conj (:carry @router))
                  (text! (:carry @router))))
              :ok
              (catch Exception exc
                (if (and (:http-status (ex-data exc)) (some? tools) (not fixed?))
                  [:retry-without-tools (ex-message exc)]
                  (do (emit {"type" "error"
                             "message" (str "chat request to " api-base " failed: "
                                            (or (ex-message exc) (.getSimpleName (class exc))))})
                      :failed))))
            [outcome failure] (if (vector? outcome) outcome [outcome nil])]
        (case outcome
          :failed nil

          ;; Tool calls can break a backend (a server without --jinja, a provider that
          ;; rejects the tools param). Don't fail the query: retry tool-free from the
          ;; messages so far, which keep any tool results already gathered.
          :retry-without-tools
          (do (emit {"type" "notice"
                     "message" (str "tools failed (" failure "); answering without tools — set "
                                    "\"tools\": false for this model, or start llama-server with --jinja")})
              (run-loop (assoc opts :max-tool-steps 0 :tools-enabled false) messages emit))

          :ok
          (do
            (when-let [u @usage] ; one completion = one call; its final usage is the total
              (reset! seen-usage true)
              (let [n    (fn [k] (long (or (when (number? (get u k)) (get u k)) 0)))
                    cost (or (get u "cost") (get-in u ["cost_details" "upstream_inference_cost"]))]
                (swap! metrics #(-> %
                                    (update "calls" inc)
                                    (update "prompt_tokens" + (n "prompt_tokens"))
                                    (update "completion_tokens" + (n "completion_tokens"))
                                    (update "total_tokens" + (n "total_tokens"))
                                    (update "cost" + (if (number? cost) (double cost) 0.0))))))
            (let [said   (text/strip (apply str @content))
                  calls  (collect-calls @server @raw step)
                  submit (first (filter #(= "submit_answer" (get % "name")) calls))]
              (cond
                (empty? calls)
                (if (and review? has-submit? (< nags submit-nags) (< step hard-cap))
                  ;; a natural stop without submit_answer would lose the page: nag once,
                  ;; taking the forced-submit branch on the retry
                  (recur max-tool-steps (inc nags)
                         (conj messages
                               {"role" "assistant" "content" (not-empty said)}
                               {"role" "user" "content" (get @spec "submit_nag")}))
                  (finish!))

                ;; submit_answer is terminal: the finished page, apart from the commentary
                submit
                (let [md (text/strip (str (get-in submit ["arguments" "markdown"] "")))]
                  (when (not= md "") (emit {"type" "answer" "text" md}))
                  (finish!))

                :else
                ;; OpenAI-standard tool protocol: an assistant turn carrying tool_calls,
                ;; then one role:"tool" result per call. Content must be null (not "")
                ;; when tool_calls are present, or Anthropic-family models reject it.
                (let [messages
                      (reduce
                       (fn [messages c]
                         (emit {"type" "tool_call" "id" (get c "id") "name" (get c "name")
                                "arguments" (get c "arguments")})
                         (let [result (if (and fixed? final?)
                                        ;; asked to answer, it asked for more: not run
                                        (get @spec "no_more_tools")
                                        (execute-tool (get c "name") (get c "arguments") opts))]
                           (emit {"type" "tool_result" "id" (get c "id") "name" (get c "name")
                                  "chars" (text/cp-count result)
                                  "preview" (text/cp-take (str/replace result "\n" " ") 160)})
                           (conj messages {"role" "tool" "tool_call_id" (get c "id")
                                           "name" (get c "name") "content" result})))
                       (conj messages
                             {"role" "assistant" "content" (not-empty said)
                              "tool_calls" (vec (for [c calls]
                                                  (cond-> {"id" (get c "id") "type" "function"
                                                           "function" {"name" (get c "name")
                                                                       "arguments" (pyjson/default (get c "arguments"))}}
                                                    (seq (get c "extra_content"))
                                                    (assoc "extra_content" (get c "extra_content")))))})
                       calls)]
                  (if (> (inc step) hard-cap) ; backstop: a model that never submits or stops
                    (finish!)
                    (recur (inc step) nags
                           ;; the step that follows is the last: where the tools cannot be
                           ;; withdrawn to say so, a message says it (once, and it stays)
                           (cond-> messages
                             (and fixed? (= (inc step) max-tool-steps))
                             (conj {"role" "user"
                                    "content" (get @spec (if (and review? has-submit?) "last_step_review" "last_step"))})))))))))))))

(declare ask*)

(defn ask
  "Run the Query operation, calling `emit` with each event (see the namespace
  docstring). Options: :api-base :api-key :model :top :per-doc-chars :max-tokens
  :temperature :max-tool-steps :use-tools :use-schema :prefer-wiki, and for review
  mode :draft (the text to ground and improve), :draft-ref (the wiki page the draft
  is — named in the prompt, dropped from the seeds, and not re-read), :prior-model,
  :instruction; plus :extra-body, :delegate and :allowed-tools from the registry.
  The caller's authority bounds every read the engine makes on its behalf — the
  seeds, the catalog, and the model's tools: :may-read? (ref -> bool), :may-graph?
  and :may-embed? (default: everything, for the operator's own CLI; the server
  passes what the request's capability allows), and :whole-graph, (fn []) -> the graph
  as that capability reads it, which the model's graph queries are answered from.

  Every run is recorded (wiki.ask-runs): its question, the model, the answer and each
  tool call, written whole when it ends, as local state laid over the graph. :via
  says where it was asked (ask box, command line, mcp tool); :record? false records nothing."
  [question {:keys [via record?] :or {record? true} :as opts} emit]
  (if-not record?
    (ask* question opts emit)
    (let [{rec-emit :emit finish! :finish!} (runs/record question via emit)]
      (try (ask* question opts rec-emit)
           (finish! nil)
           (catch Throwable t (finish! t) (throw t))))))

(defn- ask*
  "The Query itself (`ask`), unrecorded."
  [question {:keys [api-base api-key model provider top per-doc-chars max-tokens temperature max-tool-steps
                    use-tools use-schema prefer-wiki draft prior-model instruction extra-body
                    delegate allowed-tools draft-ref may-read? may-graph? may-embed? whole-graph]
             :or {top 8 per-doc-chars default-read-chars max-tokens 8192 temperature 0.2
                  max-tool-steps 4 use-tools true use-schema true prefer-wiki true
                  may-read? (constantly true) may-graph? true may-embed? true}}
   emit]
  (let [api-base (or (not-empty api-base) (default-api-base)
                     (throw (ex-info "no model server: name a model of models.json, or set ASK_API_BASE" {:wiki/error true})))
        api-key  (if (nil? api-key) (default-api-key) api-key)
        review?  (boolean (seq (text/strip (or draft ""))))
        ;; the catalog (index.md) is a page like any other: only if the caller may read it
        schema   (if use-schema
                   (filterv #(or (not= "index.md" (get % "path")) (may-read? "index"))
                            (pinned-context api-base api-key))
                   [])
        ;; Seed retrieval from the topic. In review mode the question is often a bare
        ;; instruction, which would seed off "fix/improve" rather than the subject —
        ;; so seed from the draft (its ref + body), with the question appended.
        seed     (if review?
                   (str/join "\n" (filter seq [(or draft-ref "") draft question]))
                   question)
        candidates (cond->> (retrieve seed top :prefer-wiki prefer-wiki
                                      :may-read? may-read? :semantic? may-embed?)
                     ;; don't seed the page being rewritten — the model already has it
                     (seq draft-ref) (remove #(same-ref? (get % "ref") draft-ref))
                     true vec)]
    (if (empty? candidates)
      (emit {"type" "error" "message" "no relevant pages found (is the search index built?)"})
      (let [model (or (not-empty model) (not-empty (default-model)) (detect-model api-base api-key))]
        (emit {"type" "meta" "model" model "api_base" api-base
               "mode" (if review? "review" "answer") "prior_model" prior-model
               "schema" (mapv #(get % "ref") schema)
               "candidates" (mapv #(select-keys % ["ref" "title" "heading"]) candidates)})
        (run-loop {:api-base api-base :model model :api-key api-key :provider provider :temperature temperature
                   :max-tokens max-tokens :max-tool-steps max-tool-steps :per-doc-chars per-doc-chars
                   :tools-enabled use-tools :extra-body extra-body
                   :tools-spec (build-tools delegate review? allowed-tools)
                   :delegate delegate :review? review? :draft-ref draft-ref
                   :may-read? may-read? :may-graph? may-graph? :may-embed? may-embed?
                   :whole-graph whole-graph}
                  [{"role" "system" "content" (render-system schema review?)}
                   {"role" "user" "content" (if review?
                                               (render-review-prompt question candidates draft prior-model instruction draft-ref)
                                               (render-prompt question candidates))}]
                  emit)))))

;; ------------------------------------------------------------------------ CLI

(def ^:private value-flags
  [{:long "--model" :key :model :arg "ID" :doc "model id from models.json"}
   {:long "--draft" :key :draft :arg "REF|FILE" :doc "review/improve a draft page or file"}
   {:long "--instruction" :key :instruction :arg "T" :doc "review instruction"}
   {:long "--prior-model" :key :prior-model :arg "L" :doc "label of draft's author"}
   {:short "-n" :long "--top" :key :top :arg "N" :type :long :doc "seed candidate limit"}
   {:long "--per-doc-chars" :key :per-doc-chars :arg "C" :type :long :doc "max characters per read page"}
   {:long "--max-tool-steps" :key :max-tool-steps :arg "K" :type :long :doc "max tool-calling turns"}
   {:long "--max-tokens" :key :max-tokens :arg "M" :type :long :doc "max completion tokens"}
   {:long "--temperature" :key :temperature :arg "T" :type :double :doc "sampling temperature"}
   {:long "--api-base" :key :api-base :arg "URL" :doc "OpenAI-compatible base URL"}
   {:long "--api-key" :key :api-key :arg "K" :doc "API key override"}])

(def ^:private bool-flags
  [{:long "--list-models" :key :list-models :doc "list available models"}
   {:long "--no-tools" :key :no-tools :doc "answer from seed and catalog without tool calls"}
   {:long "--no-schema" :key :no-schema :doc "omit wiki schema/catalog prefix"}
   {:long "--no-stream" :key :no-stream :doc "wait for full response instead of streaming"}
   {:long "--hide-reasoning" :key :hide-reasoning :doc "do not print reasoning/commentary to stderr"}])

(def cli-spec
  "Structured CLI specification for `wiki ask`."
  {:doc "the Query operation: a model works through the wiki and streams a cited answer (read-only)"
   :positionals [{:name "QUESTION" :repeat true :doc "question to ask"}]
   :options (vec (concat value-flags bool-flags))})

(defn- parse-cli [args]
  (let [{:keys [pos opts]} (cli/parse "ask" cli-spec args)]
    (assoc opts :question pos)))

(defn- py-repr [v]
  (cond (string? v) (str "'" v "'") (nil? v) "None" (true? v) "True" (false? v) "False" :else (str v)))

(defn- load-draft
  "Load a draft from a wiki/namespaced ref or a literal file path -> [text ref];
  ref is the wiki ref when the draft is an existing page, else nil."
  [spec]
  (let [rel (nss/resolve-rel spec)
        f   (io/file spec)]
    (cond
      (and rel (.isFile (nss/file rel))) [(text/read-text (nss/file rel)) spec]
      (.isFile f)                        [(text/read-text f) nil]
      :else (throw (ex-info (str "--draft: could not load '" spec "' (tried as a wiki ref and a file path)")
                            {:wiki/error true})))))

(defn run
  "The ask command: \"question\" [--model ID] [--list-models] [--draft REF|FILE]
  [--instruction T] [--prior-model L] [-n N] [--per-doc-chars C] [--max-tool-steps K]
  [--max-tokens M] [--temperature T] [--api-base URL] [--api-key K] [--no-tools]
  [--no-schema] [--no-stream] [--hide-reasoning]. Reasoning, reviewer notes and the
  tool trace go to stderr; the answer to stdout. -> exit code."
  [args]
  (let [o        (parse-cli args)
        question (str/join " " (:question o))]
    (cond
      (:list-models o)
      (let [reg (models/payload)]
        (doseq [m (get reg "models")]
          (println (format "%s %-14s %-7s %s%s" (if (get m "available") "✓" "·") (get m "id") (get m "role")
                           (get m "label") (if (= (get m "id") (get reg "default")) "  (default)" "")))
          (when (seq (get m "note")) (println (str "    " (get m "note")))))
        0)

      (and (= question "") (not (:draft o)))
      (do (warn "usage: wiki ask \"question\" [options]: a question is required (or use --list-models)") 2)

      :else
      (let [num   (fn [k parse] (when-let [v (get o k)] (if (string? v) (parse v) v)))
            [draft draft-ref] (when (:draft o) (load-draft (:draft o)))
            opts  (cond-> (cond
                            (and (:model o) (models/model-id? (:model o))) (models/ask-options (:model o))
                            (:model o) {:model (:model o)}
                            :else {})
                    (:api-base o)                         (assoc :api-base (:api-base o))
                    (some? (:api-key o))                  (assoc :api-key (:api-key o))
                    (num :top parse-long)                 (assoc :top (num :top parse-long))
                    (num :per-doc-chars parse-long)       (assoc :per-doc-chars (num :per-doc-chars parse-long))
                    (num :max-tokens parse-long)          (assoc :max-tokens (num :max-tokens parse-long))
                    (num :temperature parse-double)       (assoc :temperature (num :temperature parse-double))
                    (num :max-tool-steps parse-long)      (assoc :max-tool-steps (num :max-tool-steps parse-long))
                    (:no-tools o)                         (assoc :use-tools false)
                    true                                  (assoc :use-schema (not (:no-schema o)))
                    draft                                 (assoc :draft draft :prior-model (or (:prior-model o) (:draft o)))
                    draft-ref                             (assoc :draft-ref draft-ref)
                    (and draft (:instruction o))          (assoc :instruction (:instruction o)))
            question (if (and draft (= question ""))
                       (str (if draft-ref
                              (str "Rewrite and improve the wiki page [[" draft-ref "]]")
                              "Review and improve this draft")
                            " for accuracy, grounding, and depth.")
                       question)
            dim?    (some? (System/console))
            section (atom nil)
            err!    (fn [s] (.print System/err ^String s) (.flush System/err))
            close!  (fn [] (when @section
                             (err! (str (when dim? "\u001b[0m") "\n"))
                             (reset! section nil)))
            stream! (fn [label s]
                      (when (and (not (:hide-reasoning o)) (seq s))
                        (when (not= @section label)
                          (close!)
                          (err! (str (when dim? "\u001b[2m") "[ask] " label ":\n"))
                          (reset! section label))
                        (err! s)))
            note!   (fn [s] (close!) (err! (str s "\n")))
            content! (fn [s] (close!) (print s) (flush))
            answer  (StringBuilder.)
            notes   (StringBuilder.)
            got?    (atom false)
            failed  (atom false)]
        (ask question (assoc opts :via "command line")
             (fn [ev]
               (case (get ev "type")
                 "meta" (do (note! (str "[ask] " (get ev "api_base") "  model=" (get ev "model")
                                        (when (= "review" (get ev "mode")) "  mode=review")
                                        (when (seq (get ev "prior_model")) (str " (draft from " (get ev "prior_model") ")"))))
                            (when (seq (get ev "schema"))
                              (note! (str "[ask] cached prefix: " (str/join ", " (get ev "schema")))))
                            (note! (str "[ask] seed candidates (" (count (get ev "candidates")) "):"))
                            (doseq [c (get ev "candidates")]
                              (note! (str "       [[" (get c "ref") "]]  " (get c "title") (heading-tag c)))))
                 "reasoning" (stream! "reasoning" (get ev "text"))
                 "commentary" (do (.append notes ^String (get ev "text"))
                                  (stream! "reviewer notes" (get ev "text")))
                 "tool_call" (note! (str "[ask] → " (get ev "name") "("
                                         (str/join ", " (for [[k v] (get ev "arguments")] (str k "=" (py-repr v)))) ")"))
                 "tool_result" (note! (str "[ask]   ↳ " (get ev "chars") " chars — " (get ev "preview") "…"))
                 "answer" (do (reset! got? true)
                              (if (:no-stream o) (.append answer ^String (get ev "text")) (content! (get ev "text"))))
                 "metrics" (let [bits (cond-> []
                                        (pos? (get ev "total_tokens" 0))
                                        (conj (str (get ev "total_tokens") " tok (" (get ev "prompt_tokens" 0) " in / "
                                                   (get ev "completion_tokens" 0) " out)"))
                                        (pos? (get ev "cost" 0)) (conj (format "$%.4f" (double (get ev "cost"))))
                                        (> (get ev "calls" 0) 1) (conj (str (get ev "calls") " calls")))]
                             (when (seq bits) (note! (str "[ask] metrics: " (str/join " · " bits)))))
                 "notice" (note! (str "[ask] " (get ev "message")))
                 "error" (do (note! (str "[ask] " (get ev "message"))) (reset! failed true))
                 nil)))
        (if @failed
          1
          (do
            ;; a review that produced no submit_answer left its result in the
            ;; commentary — promote it so stdout still gets an answer
            (cond
              (and (not @got?) (pos? (.length notes)))
              (do (note! "[ask] no submit_answer returned — using the model's reply as the answer:")
                  (content! (str notes)))
              (:no-stream o) (content! (str answer)))
            (content! "\n")
            0))))))
