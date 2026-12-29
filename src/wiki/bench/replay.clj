(ns wiki.bench.replay
  "Replaying one task of the benchmark (wiki.bench): a workspace that holds the
  knowledge base as it was at the commit before the work and nothing later, a
  contestant set to the task in it under a budget, and the run stored for inspection.

  **The future is hidden by construction**: the workspace is a repository of its own
  into which only the task's `before` commit was fetched, so it holds that commit's
  ancestors and no object made after it; `hidden` asks it for the accepting commit and
  the tip and records that it has neither. A contestant's shell runs under the
  system's sandbox, which refuses it the knowledge base the workspace was made from
  and the network (`sandboxed`); its file tools answer only inside the workspace.

  **A contestant** is a function of the task, the workspace and the budget: `stub`
  (no model: a recorded outcome, for proving the machinery and the scorers), `plain`
  (one conversation of a model with file and shell tools and the task's words) and
  `harness` (the frame harness of today, pointed at the workspace: entry, apply). Both
  that ask a model ask it through `wiki.ask/chat-stream`, which the run meters: every
  request is counted against the budget before it is sent and recorded with its usage,
  so the two are held to the same cap by the same count.

  A run is a directory under scratch/bench/runs/: run.json (task, contestant, model,
  budget, usage, status), task.txt (what the contestant was told), requests.json (each
  request's usage), transcript.json (a plain agent's conversation; the harness's worlds'
  logs are copied beside it), output.diff, and the workspace itself (`ws/`), left as the
  contestant left it, its work committed."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [wiki.ask :as ask]
            [wiki.bench.git :as git]
            [wiki.namespaces :as nss])
  (:import (java.io File)
           (java.time Instant)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(def default-budget
  "The cap a run is held to unless told otherwise: requests to the model, tokens on the
  meter named (`:meter`: \"raw\", every token of each request's prompt and output, cached
  or not; or \"charged\", `charged`), and seconds on the clock."
  {:turns 40 :tokens 400000 :seconds 3600 :meter "raw"})

;; ---------------------------------------------------------------- the workspace

(defn- bytes-at
  "A file's bytes at a commit of the repository at `home`, or nil."
  ^bytes [home commit path]
  (let [{:keys [exit out]} (sh/sh "git" "--no-optional-locks" "show" (str commit ":" path) :dir (str home) :out-enc :bytes)]
    (when (zero? exit) out)))

(defn- put! [^File ws path ^bytes b]
  (let [f (io/file ws path)]
    (io/make-parents f)
    (with-open [o (io/output-stream f)] (.write o b))))

(defn- g! [dir & args]
  (let [{:keys [exit out err]} (apply sh/sh "git" (concat args [:dir (str dir) :env (merge (into {} (System/getenv))
                                                                                             {"GIT_LFS_SKIP_SMUDGE" "1"})]))]
    (when-not (zero? exit) (fail "git " (str/join " " args) " in " dir ": " (str/trim (str err))))
    out))

(defn hidden
  "What the workspace `ws` knows of the commits a contestant must not see -> {commit
  true|false} (true: it holds no such object), with how many commits it holds."
  [ws commits]
  {"commits-held" (count (str/split-lines (g! ws "rev-list" "--all")))
   "absent" (into (sorted-map)
                  (for [c commits :when c]
                    [c (not (zero? (:exit (sh/sh "git" "cat-file" "-e" (str c "^{commit}") :dir (str ws)))))]))})

(defn harness-kit
  "Today's stereotypes as one transaction: every statement the knowledge base at `home`
  makes of a stereotype frame (and of the proposal prototypes), in the order its
  transaction files make them — and nothing of a task's worlds or of a page."
  [home]
  (let [kit? (fn [m] (when-let [r (and (map? m) (get m ":node/ref"))]
                       (and (string? r) (re-find #"^(frame:(?!task-)|proposal:)" r))))]
    (conj (vec (for [^File f (sort-by #(.getName ^File %) (.listFiles (io/file home "graph" "llm")))
                     :when (str/ends-with? (.getName f) ".json")
                     m (try (json/read-str (slurp f)) (catch Exception _ nil))
                     :when (kit? m)]
                 m))
          {":db/id" "datomic.tx" ":tx/label" "the benchmark's kit: the frame harness's stereotypes as they are today"
           ":tx/date" (subs (str (Instant/now)) 0 10)})))

(defn- copy-tree! [^File from ^File to]
  (doseq [^File f (file-seq from) :when (.isFile f)]
    (let [rel (subs (.getPath f) (inc (count (.getPath from))))]
      (io/make-parents (io/file to rel))
      (io/copy f (io/file to rel)))))

(defn- lfs-object
  "The object a git-lfs pointer file names, as the repository at `home` holds it in its
  own store, or nil: `f` is no pointer. One the store does not hold is refused, saying how
  to fetch it."
  ^File [home ^File f commit]
  (when (< (.length f) 1024)
    (when-let [[_ oid] (re-find #"(?s)\Aversion https://git-lfs\.github\.com/spec/v1\n.*?oid sha256:([0-9a-f]{64})" (slurp f))]
      (let [git-dir (str/trim (g! home "rev-parse" "--path-format=absolute" "--git-common-dir"))
            object  (io/file git-dir "lfs" "objects" (subs oid 0 2) (subs oid 2 4) oid)]
        (when-not (.isFile object)
          (fail "the vectors of " commit " (embeddings/" (.getName f) ") are not in this repository's git-lfs store; fetch them: "
                "git lfs fetch origin " commit " -I 'embeddings/*'"))
        object))))

(defn- vectors!
  "Put the `before` commit's own vectors in the workspace, where the checkout left git-lfs
  pointers (it is made with no smudge): without them the harness's search has words only."
  [home ^File ws before]
  (doseq [^File f (.listFiles (io/file ws "embeddings"))
          :let [object (when (.isFile f) (lfs-object home f before))]
          :when object]
    (io/copy object f)))

(defn workspace!
  "Make the workspace of `task` at `ws` from the repository at `home`: the `before`
  commit and its past, the task's inputs laid over it (an ingest's documents, as the
  accepting commit holds them), and for an ingest that commit's own vectors (not git-lfs's
  pointers to them) and today's vocabulary, models and plugins
  (with `kit?`, today's stereotypes too), committed as the base a contestant's work is
  measured from. -> {:ws :base :hidden}."
  [home task ^File ws {:keys [kit?]}]
  (when (.exists ws) (fail "the workspace " ws " exists already"))
  (.mkdirs ws)
  (let [before (get task "before") ingest? (= "ingest" (get task "family"))]
    (g! ws "init" "-q")
    (g! ws "config" "user.name" "bench")
    (g! ws "config" "user.email" "bench@localhost")
    (g! ws "config" "commit.gpgsign" "false")
    (g! ws "-c" "protocol.file.allow=always" "fetch" "-q" "--no-tags" (str home) before)
    (g! ws "checkout" "-q" "--detach" "FETCH_HEAD")
    ;; (FETCH_HEAD names where the commit came from)
    (.delete (io/file ws ".git" "FETCH_HEAD"))
    (spit (io/file ws ".git" "info" "exclude") "scratch/\n.cpcache/\ngraph/db.json\ngraph/stage.json\nsearch-index.json\ntarget/\n.clj-kondo/.cache/\n")
    (when ingest?
      (vectors! home ws before)
      (doseq [p (get task "inputs")] (when-let [b (bytes-at home (get task "accepted") p)] (put! ws p b)))
      (doseq [p ["graph/schema.json" "graph/types.json" "models.json"]]
        (when (.isFile (io/file home p)) (io/make-parents (io/file ws p)) (io/copy (io/file home p) (io/file ws p))))
      (when (.isDirectory (io/file home "plugins"))
        (doseq [^File f (reverse (file-seq (io/file ws "plugins")))] (.delete f))
        (copy-tree! (io/file home "plugins") (io/file ws "plugins")))
      (when kit?
        (let [f (io/file ws "graph" "llm" "9000-bench-harness-kit.json")]
          (io/make-parents f)
          (spit f (json/write-str (harness-kit home) :escape-slash false)))))
    (g! ws "add" "-A")
    (g! ws "commit" "-q" "--allow-empty" "-m" "the task: the knowledge base before the work, with the task's inputs")
    {:ws ws
     :base (str/trim (g! ws "rev-parse" "HEAD"))
     :hidden (hidden ws [(get task "accepted") (get task "fix") (git/full "HEAD")])}))

;; ---------------------------------------------------------------- the sandbox

(defn- hidden-roots
  "The directories a contestant must not read: the knowledge base at `home` and, where
  it is a worktree, the repository it belongs to (its other checkouts with it)."
  [home]
  (let [{:keys [exit out]} (sh/sh "git" "rev-parse" "--path-format=absolute" "--git-common-dir" :dir (str home))
        common (when (zero? exit) (.getParentFile (io/file (str/trim out))))]
    (distinct (map #(.getCanonicalPath ^File %) (remove nil? [(io/file home) common])))))

(defn sandboxed
  "The command line that runs `argv` where it can read neither `home` (the knowledge base
  the workspace was made from, and the repository it is a checkout of: the future) nor
  the network, but can use the workspace `ws` — the system's sandbox where there is one
  (macOS), else the command as it is. (The directories above the workspace may be
  named, not listed or read: git looks at them to find its repository.)"
  [home ws argv]
  (if (.canExecute (io/file "/usr/bin/sandbox-exec"))
    (let [ws (.getCanonicalFile (io/file ws))
          above (take-while some? (rest (iterate #(.getParentFile ^File %) ws)))]
      (into ["/usr/bin/sandbox-exec" "-p"
             (str "(version 1)(allow default)(deny network*)"
                  (apply str (for [r (hidden-roots home)] (str "(deny file-read* file-write* (subpath \"" r "\"))")))
                  "(allow file-read-metadata " (apply str (for [^File d above] (str "(literal \"" (.getPath d) "\")"))) ")"
                  "(allow file-read* file-write* (subpath \"" (.getPath ws) "\"))")]
            argv))
    (vec argv)))

(defn sandbox? [] (.canExecute (io/file "/usr/bin/sandbox-exec")))

(defn shell
  "Run a shell command in `ws` under the sandbox, for `seconds` at most -> {:exit :out}
  (output and errors together, cut to `limit` characters)."
  [home ws command {:keys [seconds limit] :or {seconds 300 limit 12000}}]
  (let [pb   (doto (ProcessBuilder. ^java.util.List (sandboxed home ws ["/bin/sh" "-c" command]))
               (.directory (io/file ws))
               (.redirectErrorStream true))
        _    (doto (.environment pb) (.remove "ANTHROPIC_API_KEY") (.remove "OPENROUTER_API_KEY")
                   (.put "GIT_LFS_SKIP_SMUDGE" "1"))
        p    (.start pb)
        out  (future (slurp (.getInputStream p)))
        done (.waitFor p (long seconds) java.util.concurrent.TimeUnit/SECONDS)]
    (when-not done (.destroyForcibly (.toHandle p)) (doseq [h (iterator-seq (.iterator (.descendants (.toHandle p))))] (.destroyForcibly ^java.lang.ProcessHandle h)))
    (let [o (str (deref out 5000 ""))
          o (if (> (count o) limit) (str (subs o 0 (quot limit 2)) "\n… (" (- (count o) limit) " characters left out) …\n" (subs o (- (count o) (quot limit 2)))) o)]
      {:exit (if done (.exitValue p) -1)
       :out (if done o (str o "\n(stopped after " seconds " s)"))})))

;; ---------------------------------------------------------------- the meter

(def charge-weights
  "What a token of each kind weighs on the charged meter, as a multiple of a prompt token
  that the cache neither gave nor kept. Weights only: nothing here is a price."
  (array-map "uncached" 1.0 "cache_written" 1.25 "cache_read" 0.1 "output" 5.0))

(def meters
  "The meters a cap of tokens may be read on."
  #{"raw" "charged"})

(defn kinds
  "A recorded request's tokens by kind -> {\"uncached\" \"cache_written\" \"cache_read\"
  \"output\"}. (A request records its prompt whole, what the cache gave and kept
  included: what is left of it is the uncached part.)"
  [r]
  (let [read (long (get r "cache_read" 0)) written (long (get r "cache_written" 0))]
    (array-map "uncached" (max 0 (- (long (get r "prompt" 0)) read written))
               "cache_written" written "cache_read" read "output" (long (get r "output" 0)))))

(defn raw
  "The raw meter of recorded requests: every token, cached or not."
  [requests]
  (reduce + 0 (for [r requests v (vals (kinds r))] v)))

(defn charged
  "The charged-equivalent meter of recorded requests: each kind of token by its weight
  (`charge-weights`), rounded up to a whole token."
  [requests]
  (long (Math/ceil (- (reduce + 0.0 (for [r requests [k v] (kinds r)] (* (double (get charge-weights k)) v))) 1e-9))))

(defn metering
  "Both meters of recorded requests, with the tokens of each kind and the largest
  request on each meter -> a map for a run's record."
  [requests]
  (array-map "requests" (count requests)
             "raw" (raw requests) "charged" (charged requests)
             "kinds" (into (array-map) (for [k (keys charge-weights)] [k (reduce + 0 (map #(get (kinds %) k) requests))]))
             "largest-request" (array-map "raw" (reduce max 0 (map #(raw [%]) requests))
                                          "charged" (reduce max 0 (map #(charged [%]) requests)))))

(def chars-per-token
  "How many characters of a request's text are counted as one token when its size is
  estimated before it is sent. Chosen so that the estimate is never more than the count
  the provider gives: a request is refused unsent only where it is certainly too large."
  4)

(defn estimate
  "A request's prompt in tokens at least, counted here before it is sent: the characters
  of its messages (their text, their tool calls' names and arguments), by
  `chars-per-token`. The tools' definitions and the provider's framing are left out, so
  it errs low. nil where the request has no messages to count."
  [opts]
  (when-let [ms (seq (:messages opts))]
    (let [text (fn text [c] (cond (string? c) (count c)
                                  (map? c) (reduce + 0 (map text (vals c)))
                                  (sequential? c) (reduce + 0 (map text c))
                                  :else 0))]
      (quot (reduce + 0 (for [m ms] (+ (text (get m "content")) (text (get m "tool_calls"))))) chars-per-token))))

(defn meter
  "A meter for a run under `budget`: {:requests (atom [...]) :stop (atom nil) :spent (fn [])
  :check! (fn [request]) :record! (fn [usage ms])}. `check!` fails once the budget is
  spent (\"cap reached\"), and before a request whose prompt alone, by `estimate`, is
  more than the cap of tokens (\"one request larger than the cap\"); the first refusal
  is kept in :stop."
  [budget]
  (let [requests (atom []) stop (atom nil) began (System/currentTimeMillis)
        which (or (:meter budget) "raw")
        _     (when-not (meters which) (fail "no meter '" which "' (raw, charged)"))
        total (fn [] (if (= "charged" which) (charged @requests) (raw @requests)))
        refuse! (fn [kind why extra]
                  (swap! stop #(or % (merge (array-map "why" kind "cap" why) extra)))
                  (throw (ex-info (str "the run's budget is spent: " why) {:bench/budget why :bench/stop kind :wiki/error true})))]
    {:requests requests
     :stop stop
     :spent (fn [] (let [m (metering @requests)]
                     {"requests" (count @requests) "tokens" (get m "raw") "charged" (get m "charged")
                      "prompt" (reduce + (map #(get % "prompt" 0) @requests))
                      "output" (get-in m ["kinds" "output"])
                      "uncached" (get-in m ["kinds" "uncached"])
                      "cache_read" (get-in m ["kinds" "cache_read"])
                      "cache_written" (get-in m ["kinds" "cache_written"])
                      "seconds" (quot (- (System/currentTimeMillis) began) 1000)}))
     :check! (fn [request]
               (let [why (cond (>= (count @requests) (:turns budget)) (str (:turns budget) " requests")
                               (>= (total) (:tokens budget)) (str (:tokens budget) " tokens (" which ")")
                               (>= (- (System/currentTimeMillis) began) (* 1000 (:seconds budget))) (str (:seconds budget) " seconds"))
                     est (estimate request)]
                 (cond why (refuse! "cap reached" why nil)
                       ;; (alone: with nothing of it in the cache, each token of the prompt weighs 1 on either meter)
                       (and est (> est (:tokens budget)))
                       (refuse! "one request larger than the cap"
                                (str "a request of " est " tokens at least, by a local count; the cap is " (:tokens budget) " (" which ")")
                                {"estimate" est "refused-unsent" true}))))
     :record! (fn [usage ms]
                (swap! requests conj {"n" (inc (count @requests)) "ms" ms
                                      "prompt" (get usage "prompt_tokens" 0)
                                      "output" (get usage "completion_tokens" 0)
                                      "cache_read" (get-in usage ["prompt_tokens_details" "cached_tokens"] 0)
                                      "cache_written" (get usage "cache_creation_input_tokens" 0)}))}))

(defn stopped
  "Why a run's budget stopped it, from its record -> nil, or {\"why\" \"cap reached\" |
  \"one request larger than the cap\" …}. A run made before requests were counted
  ahead says nothing of itself: one of its requests that alone met the cap on the meter
  (it was sent) is found in `requests`."
  [budget requests stop]
  (let [which (or (get budget "meter") "raw") cap (get budget "tokens")
        size  (fn [r] (if (= "charged" which) (charged [r]) (raw [r])))
        total (if (= "charged" which) (charged requests) (raw requests))
        big   (when cap (first (filter #(>= (size %) cap) requests)))]
    (cond stop stop
          big (array-map "why" "one request larger than the cap" "cap" (str cap " tokens (" which ")")
                         "request" (get big "n") "tokens" (size big) "refused-unsent" false)
          (and cap (>= total cap)) (array-map "why" "cap reached" "cap" (str cap " tokens (" which ")"))
          (and (get budget "turns") (>= (count requests) (get budget "turns")))
          (array-map "why" "cap reached" "cap" (str (get budget "turns") " requests")))))

(defn metered
  "Call `f` with every request to a model (`wiki.ask/chat-stream`) counted by meter `m`:
  refused once the budget is spent or where it alone is larger than the cap, its usage
  recorded when it is answered."
  [m f]
  (let [real ask/chat-stream]
    (with-redefs [ask/chat-stream
                  (fn [opts on-delta]
                    ((:check! m) opts)
                    (let [t (System/currentTimeMillis) usage (atom nil)]
                      (try (real opts (fn [[kind payload :as d]] (when (= kind "usage") (reset! usage payload)) (on-delta d)))
                           (finally ((:record! m) @usage (- (System/currentTimeMillis) t))))))]
      (f))))

;; ---------------------------------------------------------------- the task's words

(defn task-text
  "What a contestant is told: the task in words, with nothing of its answer. An ingest
  is told its documents and the log's title for it; a bug its ticket's title and detail
  as they were when it was opened."
  [home task]
  (if (= "ingest" (get task "family"))
    (str "Ingest into this knowledge base: " (get task "title") "\n\n"
         (if (seq (get task "documents"))
           (str "The documents: " (str/join ", " (get task "documents")) "\n")
           "No new document comes with this task: it works what the knowledge base already holds.\n"))
    (let [id (str/replace (get task "ticket") #"^ticket:" "")
          t  (some-> (bytes-at home (get task "fix") (str "graph/tickets/" id ".json")) (String. "UTF-8") json/read-str)]
      (str "Fix this bug in the repository.\n\n" (get task "title") "\n\n" (get t ":ticket/detail" "") "\n"))))

;; ---------------------------------------------------------------- the plain agent

(def ^:private plain-tools
  (vec (for [[n d props req]
             [["read_file" "Read a file of the repository (a path relative to its root). Long files come in parts: give offset (a line, from 1) and limit (lines)."
               {"path" {"type" "string"} "offset" {"type" "integer"} "limit" {"type" "integer"}} ["path"]]
              ["write_file" "Write a file (a path relative to the repository's root), replacing what is there."
               {"path" {"type" "string"} "content" {"type" "string"}} ["path" "content"]]
              ["edit_file" "Replace one exact passage of a file with another. `old` must occur exactly once."
               {"path" {"type" "string"} "old" {"type" "string"} "new" {"type" "string"}} ["path" "old" "new"]]
              ["list_dir" "List a directory of the repository."
               {"path" {"type" "string"}} ["path"]]
              ["search" "Search the repository's files for a regular expression (ripgrep); optionally under one path."
               {"pattern" {"type" "string"} "path" {"type" "string"}} ["pattern"]]
              ["run" "Run a shell command at the repository's root (no network). Its output comes back, cut if long."
               {"command" {"type" "string"}} ["command"]]]]
         {"type" "function"
          "function" {"name" n "description" d
                      "parameters" {"type" "object" "properties" props "required" req}}})))

(defn- inside
  "The file `path` names inside `ws`, or a failure."
  ^File [^File ws path]
  (let [root (.getCanonicalFile ws) f (.getCanonicalFile (io/file ws (str path)))]
    (when-not (or (= f root) (str/starts-with? (.getPath f) (str (.getPath root) File/separator)))
      (throw (ex-info (str "outside the repository: " path) {:tool true})))
    f))

(defn- plain-tool
  "Answer one tool call of the plain agent."
  [home ^File ws name {:strs [path content old new pattern command offset limit]}]
  (try
    (case name
      "read_file" (let [f (inside ws path)]
                    (if-not (.isFile f) (str "no such file: " path)
                            (let [lines (str/split-lines (slurp f)) o (max 1 (or offset 1)) n (or limit 400)
                                  part (take n (drop (dec o) lines))]
                              (str (str/join "\n" part)
                                   (when (> (count lines) (+ (dec o) n))
                                     (str "\n… (lines " o "–" (+ (dec o) (count part)) " of " (count lines) "; ask for more with offset)"))))))
      "write_file" (let [f (inside ws path)] (io/make-parents f) (spit f (str content)) (str "written: " path))
      "edit_file" (let [f (inside ws path) t (if (.isFile f) (slurp f) "")
                        n (count (re-seq (java.util.regex.Pattern/compile (java.util.regex.Pattern/quote (str old))) t))]
                    (cond (str/blank? (str old)) "error: old is empty"
                          (not= n 1) (str "error: old occurs " n " times in " path "; it must occur exactly once")
                          :else (do (spit f (str/replace-first t (str old) (java.util.regex.Matcher/quoteReplacement (str new))))
                                    (str "edited: " path))))
      "list_dir" (let [f (inside ws (or path "."))]
                   (if-not (.isDirectory f) (str "no such directory: " path)
                           (str/join "\n" (sort (for [^File c (.listFiles f) :when (not= ".git" (.getName c))]
                                                  (str (.getName c) (when (.isDirectory c) "/")))))))
      "search" (:out (shell home ws (str "rg -n --max-columns 300 -e " (pr-str (str pattern)) " "
                                         (when (seq (str path)) (pr-str (str (inside ws path)))) " | head -200")
                            {:seconds 60}))
      "run" (let [{:keys [exit out]} (shell home ws (str command) {})] (str "exit " exit "\n" out))
      (str "error: no tool " name))
    (catch clojure.lang.ExceptionInfo e (str "error: " (ex-message e)))
    (catch Exception e (str "error: " (.getMessage e)))))

(defn- assemble-calls [deltas]
  (let [by (reduce (fn [m {:strs [index id function]}]
                     (let [i (or index 0)]
                       (cond-> (update-in m [i :args] str (get function "arguments" ""))
                         (seq id) (assoc-in [i :id] id)
                         (seq (get function "name")) (assoc-in [i :name] (get function "name")))))
                   (sorted-map) deltas)]
    (vec (for [[i {:keys [id name args]}] by :when name]
           {"id" (or id (str "call_" i)) "type" "function"
            "function" {"name" name "arguments" (if (str/blank? args) "{}" args)}}))))

(defn- ask-once [conn messages tools]
  (let [content (StringBuilder.) calls (atom [])]
    (ask/chat-stream (assoc conn :messages messages :tools tools :cache-tail true)
                     (fn [[kind payload]]
                       (case kind
                         "content"  (.append content (str payload))
                         "toolcall" (swap! calls into payload)
                         nil)))
    (let [cs (assemble-calls @calls)]
      (cond-> {"role" "assistant" "content" (str content)} (seq cs) (assoc "tool_calls" cs)))))

(def ^:private plain-system
  "You are a software agent working alone in a checkout of a repository: a knowledge base (a wiki an LLM maintains) and the tool it is kept with. Its rules are in AGENTS.md at its root: read that first and follow it. You have tools to read, search, write and edit its files and to run shell commands in it. There is no network and nobody to ask: decide and do the work. Do not commit: leave your work in the working tree. When the task is done, answer with a short account of what you did and call no tool.")

(defn plain
  "The plain agent: one conversation of the model `conn` with the task's words and the
  tools, until it answers without a tool call or the budget is spent. `save!` is given
  the conversation after every turn (so a run cut off can be read, and taken up again).
  -> {:status :messages}."
  [{:keys [home ws conn text save!]}]
  (loop [messages [{"role" "system" "content" plain-system} {"role" "user" "content" text}]]
    (let [reply (try (ask-once conn messages plain-tools)
                     (catch clojure.lang.ExceptionInfo e
                       (if (:bench/budget (ex-data e)) {:stop (str "budget: " (:bench/budget (ex-data e)))} (throw e))))]
      (if (:stop reply)
        {:status (:stop reply) :messages messages}
        (let [messages (conj messages reply)
              calls (get reply "tool_calls")
              messages (into messages
                             (for [c calls
                                   :let [args (try (json/read-str (get-in c ["function" "arguments"])) (catch Exception _ {}))]]
                               {"role" "tool" "tool_call_id" (get c "id")
                                "content" (plain-tool home ws (get-in c ["function" "name"]) args)}))]
          (save! messages)
          (if (seq calls) (recur messages) {:status "finished" :messages messages}))))))

;; ---------------------------------------------------------------- the harness

(defn- wiki!
  "Run a command of today's program on the knowledge base at `ws`, in this process
  -> {:exit :out}."
  [ws & args]
  (let [out (java.io.StringWriter.)
        exit (binding [*out* out *err* out]
               (try ((requiring-resolve 'wiki.main/run) (into ["--root" (str ws)] args))
                    (catch clojure.lang.ExceptionInfo e
                      (when (:bench/budget (ex-data e)) (throw e))
                      (println "failed:" (ex-message e)) 1)
                    (catch Exception e (println "failed:" (str e)) 1)))]
    {:exit exit :out (str out)}))

(defn document-words
  "How many words the text documents of a task hold in the workspace `ws`: what decides
  whether one world can be given them. (One with no text of its own, a PDF, counts none:
  the harness gives a world its extraction or its pages.)"
  [ws documents]
  (reduce + 0
          (for [d documents
                :let [[ns ref] (str/split d #":" 2)
                      f (io/file ws (get {"raw" "raw" "source" "sources"} ns ns) (str ref))]
                :when (and (.isFile f) (re-find #"(?i)\.(md|markdown|txt|text|org|rst)$" (str ref)))]
            (count (re-seq #"\S+" (slurp f))))))

(defn- apply-world!
  "A world's plan applied as `harness-ingest` applies it: dry, then for good, then the
  index. -> did it apply?"
  [step! world]
  (step! "frame" "write" world)
  (let [w (step! "frame" "write" world "--apply")]
    (step! "build-index" "--quiet")
    (zero? (:exit w))))

(defn- ingest-whole
  "One world (or the chosen of `frames`) given the documents whole."
  [step! {:keys [model text documents frames max-steps]}]
  (let [r (apply step! "frame" "orchestrate" text "--model" model "--frames" (str (or frames 1))
                 "--max-steps" (str (or max-steps 12))
                 (mapcat (fn [d] ["--data" d]) documents))
        world (last (re-seq #"frame:task-[0-9a-f]+/[A-Za-z0-9_.-]+" (:out r)))]
    (cond (not (zero? (:exit r))) "entry failed"
          (nil? world) "entry chose no world"
          (apply-world! step! world) "finished"
          :else "apply failed")))

(defn- ingest-in-parts
  "The documents a part at a time, as the harness takes what is too long for one world
  (`frame work`, wiki.frame-work): the work begun, then each part's world run and applied
  before the next is run, so that a part is planned over the pages the ones before it
  left. A part that fails is passed over; the status says how many were applied."
  [step! {:keys [model text documents max-steps]}]
  (let [title (let [l (str/trim (first (str/split-lines (str/trim text))))] (subs l 0 (min 120 (count l))))
        b     (apply step! "frame" "work" "begin" title (mapcat (fn [d] ["--data" d]) documents))
        [_ work n] (re-find #"(frame:work-[0-9a-f]+): (\d+) part" (:out b))]
    (if (nil? work)
      "entry failed"
      (let [n    (parse-long n)
            done (count
                  (filter (fn [i]
                            (let [r (step! "frame" "work" "run" work (str i) "--model" model
                                           "--max-steps" (str (or max-steps 12)))
                                  world (second (re-find (re-pattern (str "part " i ": (frame:task-\\S+): ")) (:out r)))]
                              ;; (a world left incomplete is not recorded, and nothing of it is applied)
                              (boolean (and world (re-find #"(?m)^  recorded in " (:out r))
                                            (apply-world! step! world)))))
                          (range 1 (inc n))))]
        (cond (= done n) "finished"
              (zero? done) "no part applied"
              :else (str done " of " n " parts applied"))))))

(defn harness-ingest
  "The frame harness on an ingest: entry (`frame orchestrate`, one frame tried unless
  `frames` says more), then apply (`frame write`, dry and then for good: every proposal
  the harness itself does not refuse — no session stands between), then the index.
  Documents of more words than one world is given (wiki.frame-work/default-bound) are
  ingested a part at a time, as the harness's own rule for them is: before, each request
  carried them whole, and one alone could pass the cap.
  -> {:status :steps [{:command :exit :out}]}."
  [{:keys [ws documents] :as opts}]
  (let [steps (atom [])
        step! (fn [& args] (let [r (apply wiki! ws args)] (swap! steps conj (assoc r :command (vec args))) r))
        long? (> (document-words ws documents) @(requiring-resolve 'wiki.frame-work/default-bound))
        status (try
                 (step! "build-index" "--quiet")
                 ((if long? ingest-in-parts ingest-whole) step! opts)
                 (catch clojure.lang.ExceptionInfo e
                   (if (:bench/budget (ex-data e)) (str "budget: " (:bench/budget (ex-data e))) (throw e))))]
    {:status status :steps @steps}))

;; ---------------------------------------------------------------- a run

(defn work-dir
  "Where workspaces are made unless told otherwise: outside the repository, under the
  system's temporary directory."
  []
  (io/file (System/getProperty "java.io.tmpdir") "wiki-bench"))

(defn- stamp [] (str/replace (subs (str (Instant/now)) 0 19) #"[:-]" ""))

(defn spit-json [f x] (io/make-parents (io/file f)) (spit (io/file f) (with-out-str (json/pprint x :escape-slash false))))

(defn collect!
  "Commit what the contestant left in the workspace and -> {:candidate commit :diff text
  :changed [[status path]]} against the base."
  [ws base]
  (g! ws "add" "-A")
  (g! ws "commit" "-q" "--allow-empty" "-m" "the contestant's work")
  {:candidate (str/trim (g! ws "rev-parse" "HEAD"))
   :diff (g! ws "diff" "--no-ext-diff" "--no-renames" base "HEAD")
   :changed (vec (for [l (str/split-lines (g! ws "diff" "--no-ext-diff" "--name-status" "--no-renames" base "HEAD")) :when (seq l)]
                   (str/split l #"\t" 2)))})

(defn replay!
  "Replay `task` with a contestant -> the run's directory. `opts`: :contestant (\"stub\",
  \"plain\", \"harness\"), :model (a models.json id; required unless stub), :budget,
  :stub (for the stub: a function of {:home :ws :task} that leaves an outcome in the
  workspace), :label, and the harness's :frames and :max-steps."
  [task {:keys [contestant model budget stub label] :as opts}]
  (let [home   nss/*root*
        budget (merge default-budget budget)
        id     (str (get task "id") "--" contestant (when label (str "-" label)) "--" (stamp))
        dir    (io/file home "scratch" "bench" "runs" id)
        ;; (outside the repository, so that nothing above the workspace is a checkout of it)
        ws     (io/file (or (:work opts) (work-dir)) id "ws")
        _      (io/make-parents ws)
        _      (when (and (not= "stub" contestant) (str/blank? (str model)))
                 (fail "name the model both contestants ask: --model ID (a models.json id)"))
        _      (.mkdirs dir)
        {:keys [base hidden]} (workspace! home task ws {:kit? (= "harness" contestant)})
        _      (when-not (every? true? (vals (get hidden "absent")))
                 (fail "the workspace holds a commit it must not: " (pr-str hidden)))
        ;; (a log entry may name a pattern of files, not a file: only what the workspace holds
        ;;  is a document of the task, for both contestants)
        task   (update task "documents"
                       (fn [ds] (vec (filter (fn [d] (let [[ns ref] (str/split d #":" 2)]
                                                       (and (seq ref)
                                                            (.exists (io/file ws ({"raw" "raw" "source" "sources"} ns ns) ref)))))
                                             ds))))
        ;; (a bug's words, and with them — where the run was asked for it — its failing tests)
        text   (str (task-text home task) (when (seq (:more opts)) (str "\n" (:more opts))))
        m      (meter budget)
        began  (str (Instant/now))
        _      (spit (io/file dir "task.txt") text)
        result (try
                 (metered m
                          (fn []
                            (case contestant
                              "stub"    (do (stub {:home home :ws ws :task task}) {:status "finished"})
                              "plain"   (let [conn ((requiring-resolve 'wiki.frame/connection) model)]
                                          (plain {:home home :ws ws :conn conn :text text
                                                  :save! #(spit-json (io/file dir "transcript.json") %)}))
                              "harness" (try (if (= "bug" (get task "family"))
                                               ((requiring-resolve 'wiki.bench.debug/harness-bug)
                                                (merge opts {:home home :ws ws :model model :text text}))
                                               (harness-ingest (merge opts {:ws ws :model model :text text
                                                                            :documents (get task "documents")})))
                                             (finally (alter-var-root #'nss/*root* (constantly home))))
                              (fail "no contestant '" contestant "' (stub, plain, harness)"))))
                 (catch Exception e {:status (str "error: " (or (ex-message e) (str e)))}))
        _      (alter-var-root #'nss/*root* (constantly home))
        {:keys [candidate diff changed]} (collect! ws base)]
    (when-let [steps (:steps result)] (spit-json (io/file dir "harness-steps.json") steps))
    (doseq [at [ws (:kb result)] :when (and at (.isDirectory (io/file at "scratch" "frames")))]
      (copy-tree! (io/file at "scratch" "frames") (io/file dir "frames")))
    (when (.isFile (io/file ws "graph" "stage.json"))
      (io/copy (io/file ws "graph" "stage.json") (io/file dir "stage.json")))
    (spit (io/file dir "output.diff") diff)
    (spit-json (io/file dir "requests.json") @(:requests m))
    (spit-json (io/file dir "run.json")
               (array-map "run" id "task" (get task "id") "family" (get task "family") "contestant" contestant
                          "label" label "model" (when (not= "stub" contestant) model)
                          "budget" {"turns" (:turns budget) "tokens" (:tokens budget) "seconds" (:seconds budget)
                                    "meter" (:meter budget)}
                          "mode" (:mode opts)
                          "status" (:status result)
                          ;; (a harness's world is told its budget is spent and ends itself: the
                          ;;  run's status is then the harness's, and this says the cap was met)
                          "cap-reached" (let [sp ((:spent m))]
                                          (boolean (or @(:stop m)
                                                       (>= (get sp "requests") (:turns budget))
                                                       (>= (get sp (if (= "charged" (:meter budget)) "charged" "tokens")) (:tokens budget))
                                                       (>= (get sp "seconds") (:seconds budget)))))
                          "stop" (stopped {"turns" (:turns budget) "tokens" (:tokens budget) "meter" (:meter budget)}
                                          @(:requests m) @(:stop m))
                          "metering" (metering @(:requests m))
                          "began" began "ended" (str (Instant/now))
                          "spent" ((:spent m)) "workspace" (.getPath ws) "base" base "candidate" candidate
                          "files-changed" (count changed) "hidden" hidden "sandbox" (sandbox?)
                          "before" (get task "before")))
    dir))
