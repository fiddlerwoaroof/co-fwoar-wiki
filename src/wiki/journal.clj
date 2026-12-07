(ns wiki.journal
  "Appending to the knowledge base's two append-only records.

  facts.md — one fact per line, `<id> <iso timestamp>: prompt`, where <id> is a
  truncated SHA-256 of the fact content (`<iso>: prompt`). Citing by id rather
  than line number keeps citations stable across merges. A fact is exactly one
  line (newlines in the input collapse to spaces): facts.md merges line by line.

  log.md — the operations log, entries headed `## [YYYY-MM-DD] <op> | <title>`.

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

(defn- append! [^java.io.File f ^String entry separator]
  (let [existing (if (.exists f) (slurp f) "")
        existing (if (and (not= existing "") (not (str/ends-with? existing "\n")))
                   (str existing "\n")
                   existing)]
    (spit f (str existing separator entry))))

(defn append-fact!
  "Append a fact; -> its id. Throws on an empty fact."
  [prompt]
  (let [prompt (one-line prompt)]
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
  (let [title (one-line title)]
    (when (= title "")
      (throw (ex-info "empty title" {:wiki/error true})))
    (let [header (str "## [" (LocalDate/now) "] " op " | " title)
          body   (text/strip body)]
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
