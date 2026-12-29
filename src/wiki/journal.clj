(ns wiki.journal
  "Appending to the knowledge base's two append-only records, each kept a file a
  month (`facts/2026-12.md`, `log/2026-12.md`: wiki.namespaces/journals), so that
  no page of the viewer grows without end.

  facts/ — one fact per line, `<id> <iso timestamp>: prompt`, where <id> is a
  truncated SHA-256 of the fact content (`<iso>: prompt`). Citing by id rather
  than line number keeps citations stable across merges. A fact is exactly one
  line (newlines in the input collapse to spaces): the files merge line by line.
  A fact is filed under the month of its own timestamp.

  log/ — the operations log, entries headed `## [YYYY-MM-DD] <op> | <title>`.

  Both are drawn as Markdown, which passes raw HTML through: what is appended has
  its bare tags put in code spans (`protect`), and the lint reports any that a
  hand edit or a merge left bare.

  Ports of scripts/append_fact.py and scripts/append_log.py."
  (:require [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.text :as text]
            [wiki.writes :as writes])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time LocalDate OffsetDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def id-length 8) ; truncated sha256 hex; ample for this corpus
(def ops ["init" "ingest" "query" "lint" "schema"])

(defn- one-line
  "\" \".join(s.split()): collapse every run of whitespace to one space."
  [s]
  (str/join " " (re-seq #"(?U)\S+" s)))

(defn fact-id
  "Stable id for a fact: truncated SHA-256 of its `<iso>: prompt` content."
  [^String body]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes body StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" %) digest)) 0 id-length)))

;; ------------------------------------------------------------ markup in the text

(def ^:private tag
  "What Markdown hands to the browser as an element: an opening or closing tag,
  or a comment."
  #"</?[A-Za-z][A-Za-z0-9-]*(?:\s[^<>]*)?/?>|<!--[\s\S]*?-->")

(defn- spans
  "A line as [kind text] pieces: :code a code span with its backticks, :ticks a
  run of backticks that opens none, :text the rest."
  [^String line]
  (let [n   (count line)
        run (fn [j] (loop [m j] (if (and (< m n) (= \` (.charAt line m))) (recur (inc m)) m)))]
    (loop [i 0, out []]
      (let [tick (if (< i n) (.indexOf line "`" (int i)) -1)]
        (if (neg? tick)
          (cond-> out (< i n) (conj [:text (subs line i)]))
          (let [end   (run tick)
                width (- end tick)
                ;; a run of backticks opens a code span if a run as long closes it
                close (loop [j end]
                        (let [k (.indexOf line "`" (int j))]
                          (when-not (neg? k)
                            (let [e (run k)] (if (= width (- e k)) e (recur e))))))
                out   (cond-> out (< i tick) (conj [:text (subs line i tick)]))]
            (if close
              (recur (long close) (conj out [:code (subs line tick close)]))
              (recur (long end) (conj out [:ticks (subs line tick end)])))))))))

(defn- protect-line
  "A line with every tag outside its code spans put in one. The span's backticks
  are as many as no stray run on the line has, so that none pairs with them."
  [^String line]
  (let [pieces (spans line)
        stray  (set (for [[kind s] pieces :when (= :ticks kind)] (count s)))
        ticks  (apply str (repeat (first (remove stray (iterate inc 1))) "`"))]
    (apply str (for [[kind s] pieces]
                 (if (= :text kind)
                   (str/replace s tag (fn [m] (str ticks (if (string? m) m (first m)) ticks)))
                   s)))))

(defn protect
  "Text as it is safe to keep in facts.md or log.md: a tag written in the open
  (`<dialog>`, a placeholder like `<name>`) is put in a code span. Markdown
  passes raw HTML through, so one left bare becomes an element of the page — a
  placeholder vanishes, and an element that is never closed (a dialog) hides
  everything after it. What is already in a code span or a fenced block is left
  as it is, so protecting twice changes nothing."
  [^String s]
  (loop [[line & more] (str/split s #"\n" -1), fence nil, out []]
    (if (nil? line)
      (str/join "\n" out)
      (let [mark (second (re-find #"^ {0,3}(`{3,}|~{3,})" line))]
        (cond
          (and fence mark (str/starts-with? mark fence)) (recur more nil (conj out line))
          fence                                          (recur more fence (conj out line))
          mark                                           (recur more mark (conj out line))
          :else                                          (recur more nil (conj out (protect-line line))))))))

(defn- append!
  "Add `entry` to the end of the journal's file `f` (after `separator`, where the file
  holds anything): wiki.writes/append!, which locks the file while it is added to, and
  keeps the entry of a write sent with an id until the write is applied."
  [^java.io.File f ^String entry separator]
  (writes/append! f entry separator))

(defn append-fact!
  "Append a fact; -> its id. Throws on an empty fact."
  [prompt]
  (let [prompt (protect (one-line prompt))]
    (when (= prompt "")
      (throw (ex-info "empty fact" {:wiki/error true})))
    (let [stamp (.format (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssxxx")
                         (.truncatedTo (OffsetDateTime/now) ChronoUnit/SECONDS))
          body  (str stamp ": " prompt)
          id    (fact-id body)]
      ;; (the month the fact's own timestamp names: where a fact is follows from it)
      (append! (nss/file (nss/journal-file "facts" (subs stamp 0 7))) (str id " " body "\n") "")
      id)))

(defn append-log!
  "Append a log entry dated today; -> its header line."
  [op title body]
  (when-not (some #{op} ops)
    (throw (ex-info (str "op must be one of " (str/join ", " ops) " (got '" op "')")
                    {:wiki/error true})))
  (let [title (protect (one-line title))]
    (when (= title "")
      (throw (ex-info "empty title" {:wiki/error true})))
    (let [today  (str (LocalDate/now))
          header (str "## [" today "] " op " | " title)
          body   (protect (text/strip body))]
      (append! (nss/file (nss/journal-file "log" (subs today 0 7))) (str header (when (not= body "") (str "\n\n" body)) "\n") "\n")
      header)))

;; ------------------------------------------------- from one file to a file a month

(defn split!
  "Move what a knowledge base kept in one `facts.md` and one `log.md` into the
  journals' month files, and remove the two -> {file count-moved}. A fact goes to
  the month of its timestamp, a log entry to the month of its date; what a month's
  file already holds (appended since) stays after them. The old log's preamble —
  whatever stood before its first entry — is not an entry and is left out. Where
  neither old file is there, nothing is done."
  []
  (let [old-facts (nss/file "facts.md")
        old-log   (nss/file "log.md")
        facts     (when (.isFile old-facts)
                    (for [line (str/split-lines (slurp old-facts)) :when (not (str/blank? line))
                          :let [month (some-> (second (str/split line #" " 3)) (subs 0 7))]]
                      (do (when-not (and month (re-matches #"\d{4}-\d{2}" month))
                            (throw (ex-info (str "facts.md: no timestamp in: " (subs line 0 (min 60 (count line))))
                                            {:wiki/error true})))
                          [(nss/journal-file "facts" month) (str line "\n")])))
        entries   (when (.isFile old-log)
                    (->> (str/split-lines (slurp old-log))
                         (partition-by (let [n (volatile! 0)]
                                         (fn [line] (when (re-find #"^## \[\d{4}-\d{2}-\d{2}\]" line) (vswap! n inc)) @n)))
                         (keep (fn [lines]
                                 (when-let [[_ month] (re-find #"^## \[(\d{4}-\d{2})-\d{2}\]" (first lines))]
                                   [(nss/journal-file "log" month) (str (text/strip (str/join "\n" lines)) "\n")])))))
        write!    (fn [pieces separator]
                    (into {}
                          (for [[rel group] (group-by first pieces)]
                            (let [f     (nss/file rel)
                                  kept  (if (.isFile f) (slurp f) "")
                                  moved (str/join separator (map second group))]
                              (.mkdirs (.getParentFile f))
                              (spit f (str moved (when (not= kept "") separator) kept))
                              [rel (count group)]))))
        done      (merge (write! facts "") (write! entries "\n"))]
    (when (.isFile old-facts) (.delete old-facts))
    (when (.isFile old-log) (.delete old-log))
    done))

(def split-spec
  "Structured CLI specification for `wiki split-journals`."
  {:doc "move a single facts.md and log.md into a file a month under facts/ and log/ (once, for a knowledge base made before the journals were split)"
   :positionals []
   :options []})

(defn split-command
  "split-journals: prints each month's file and how many it was given. -> exit code."
  [args]
  (cli/handle!
   "split-journals" split-spec args
   (fn [_]
     (let [done (split!)]
       (doseq [[rel n] (sort done)] (println rel n))
       (when (empty? done) (println "nothing to move: no facts.md or log.md here"))
       0))))

(defn- stdin-text []
  (if (System/console) "" (slurp *in*)))

(def fact-spec
  "Structured CLI specification for `wiki append-fact`."
  {:doc "append a timestamped fact to this month's file under facts/; prints its [[facts#id]]"
   :positionals [{:name "PROMPT" :repeat true :doc "prompt text (or read from stdin when omitted)"}]
   :options []})

(def log-spec
  "Structured CLI specification for `wiki append-log`."
  {:doc "append an entry to this month's file under log/ (op: init, ingest, query, lint, schema)"
   :positionals [{:name "OP" :required true :doc "operation name"}
                 {:name "TITLE" :required true :doc "entry title"}
                 {:name "BODY" :doc "entry body (or read from stdin when omitted)"}]
   :options []})

(defn fact-command
  "append-fact \"the prompt, verbatim\" (or the prompt on stdin); prints the
  citable [[facts#<id>]]. -> exit code."
  [args]
  (cli/handle!
   "append-fact" fact-spec args
   (fn [{:keys [pos]}]
     (println (str "[[facts#" (append-fact! (if (seq pos) (str/join " " pos) (slurp *in*))) "]]"))
     0)))

(defn log-command
  "append-log <op> \"<title>\" [\"body\"] (or the body on stdin). -> exit code."
  [args]
  (cli/handle!
   "append-log" log-spec args
   (fn [{:keys [pos]}]
     (let [[op title body] pos]
       (println (append-log! op title (or body (stdin-text))))
       0))))
