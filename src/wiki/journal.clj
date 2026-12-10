(ns wiki.journal
  "Appending to the knowledge base's two append-only records.

  facts.md — one fact per line, `<id> <iso timestamp>: prompt`, where <id> is a
  truncated SHA-256 of the fact content (`<iso>: prompt`). Citing by id rather
  than line number keeps citations stable across merges. A fact is exactly one
  line (newlines in the input collapse to spaces): facts.md merges line by line.

  log.md — the operations log, entries headed `## [YYYY-MM-DD] <op> | <title>`.

  Both are drawn as Markdown, which passes raw HTML through: what is appended has
  its bare tags put in code spans (`protect`), and the lint reports any that a
  hand edit or a merge left bare.

  Ports of scripts/append_fact.py and scripts/append_log.py."
  (:require [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.text :as text])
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

(defn- append! [^java.io.File f ^String entry separator]
  (let [existing (if (.exists f) (slurp f) "")
        existing (if (and (not= existing "") (not (str/ends-with? existing "\n")))
                   (str existing "\n")
                   existing)]
    (spit f (str existing separator entry))))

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
      (append! (nss/file "facts.md") (str id " " body "\n") "")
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
    (let [header (str "## [" (LocalDate/now) "] " op " | " title)
          body   (protect (text/strip body))]
      (append! (nss/file "log.md") (str header (when (not= body "") (str "\n\n" body)) "\n") "\n")
      header)))

(defn- stdin-text []
  (if (System/console) "" (slurp *in*)))

(def fact-spec
  "Structured CLI specification for `wiki append-fact`."
  {:doc "append a timestamped fact to facts.md; prints its [[facts#id]]"
   :positionals [{:name "PROMPT" :repeat true :doc "prompt text (or read from stdin when omitted)"}]
   :options []})

(def log-spec
  "Structured CLI specification for `wiki append-log`."
  {:doc "append an entry to log.md (op: init, ingest, query, lint, schema)"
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
