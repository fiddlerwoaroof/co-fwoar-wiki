(ns wiki.review
  "The review queue: questions the LLM could not settle from the sources, put
  to the operator.

  Linting or ingesting, the LLM meets things it must not decide by itself — a
  claim no source in the knowledge base supports, two sources that disagree, a
  transcription that looks wrong. Instead of guessing (or leaving a note in a
  log nobody rereads) it files an *item*: one committed file,
  graph/review/<id>.json, holding a single entity map in the graph's own
  vocabulary (`:node/ref` \"review:<id>\", `:review/question`, `:review/about`
  the pages concerned, `:review/status`). The pipeline loads them, so the queue
  is a query and a [[moldable-ui]] document (ui/review.edn) shows it.

  The operator answers in words. An answer is a fact like any other the
  operator states: `reply!` appends it to facts.md (so it has an id and can be
  cited) and links it from the item, whose status becomes \"answered\". The LLM
  then does what the answer says — corrects the page, citing the fact — and
  marks the item \"resolved\". An item is never deleted: with its answer it is
  the record of why a page says what it says.

  Status: \"open\" (waiting for the operator) -> \"answered\" (waiting for the
  LLM) -> \"resolved\"."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.journal :as journal]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.tickets :as tickets])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.security MessageDigest)
           (java.time LocalDate)))

(def dir "Where the items are kept, under the root." "graph/review")

(def kinds
  "What an item may be about."
  {"unsourced"     "a claim no source in the knowledge base supports"
   "contradiction" "two sources, or two pages, that disagree"
   "transcription" "a source that looks wrong as transcribed or extracted"
   "gap"           "something missing that only the operator can supply or decide"
   "question"      "anything else the operator should decide"})

(def graph-attrs
  "The attributes an item's file holds, in file order."
  [":node/title" ":review/question" ":review/detail" ":review/kind" ":review/about"
   ":review/status" ":review/raised" ":review/answer" ":review/resolved" ":review/resolution"])

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- one-line [s] (str/join " " (re-seq #"(?U)\S+" (str s))))

(defn item-id
  "An item's id: a truncated SHA-256 of its question, so the same question
  filed twice is one item."
  [question]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String (one-line question) StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" %) digest)) 0 8)))

(defn- bare-id [id-or-ref]
  (let [id (str/replace (str id-or-ref) #"^review:" "")]
    (when-not (re-matches #"[0-9a-f]{8}" id) (fail "not a review item: " id-or-ref))
    id))

(defn- file-of ^File [id] (nss/file dir (str id ".json")))

(defn- write! [id entity]
  (let [f   (file-of id)
        tmp (File. (.getParentFile f) (str "." (.getName f) ".tmp"))]
    (.mkdirs (.getParentFile f))
    (spit tmp (str (pyjson/indented entity {:indent 1}) "\n"))
    (Files/move (.toPath tmp) (.toPath f)
                (into-array java.nio.file.CopyOption [StandardCopyOption/REPLACE_EXISTING]))
    entity))

(defn- entity
  "An item's entity map, keys in file order, empty values left out."
  [id m]
  (apply array-map ":node/ref" (str "review:" id)
         (mapcat (fn [a] (let [v (get m a)]
                           (when-not (or (nil? v) (= v "") (= v [])) [a v])))
                 graph-attrs)))

(defn read-item
  "The item with this id (or ref), or nil."
  [id-or-ref]
  (let [f (file-of (bare-id id-or-ref))]
    (when (.isFile f)
      (try (json/read-str (slurp f)) (catch Exception _ nil)))))

(defn items
  "Every item, oldest first."
  []
  (let [d (nss/file dir)]
    (->> (when (.isDirectory ^File d) (.listFiles ^File d))
         (filter #(str/ends-with? (.getName ^File %) ".json"))
         (keep #(try (json/read-str (slurp %)) (catch Exception _ nil)))
         (filter #(string? (get % ":node/ref")))
         (sort-by (juxt #(get % ":review/raised" "") #(get % ":node/ref")))
         vec)))

(defn- title-of [question]
  (let [q (one-line question)]
    (if (> (count q) 90) (str (subs q 0 89) "…") q)))

(defn add!
  "File a question for the operator -> its entity. `about` is the refs of the
  pages (or other things) concerned. Filing the same question again changes
  nothing but adds any new `about`."
  [{:keys [question detail kind about]}]
  (let [question (one-line question)
        kind     (or (not-empty kind) "question")]
    (when (= question "") (fail "a review item needs a question"))
    (when-not (kinds kind) (fail "unknown kind " kind " (known: " (str/join " " (sort (keys kinds))) ")"))
    (let [id   (item-id question)
          old  (read-item id)
          refs (vec (distinct (concat (map second (get old ":review/about"))
                                      about)))]
      (write! id (entity id (merge {":node/title"      (title-of question)
                                    ":review/question" question
                                    ":review/kind"     kind
                                    ":review/status"   "open"
                                    ":review/raised"   (str (LocalDate/now))}
                                   old
                                   (when (and (not old) (not-empty (one-line detail)))
                                     {":review/detail" (one-line detail)})
                                   {":review/about" (mapv (fn [r] [":node/ref" r]) refs)}))))))

(defn reply!
  "The operator's answer to an item: recorded as a fact (so it can be cited)
  and linked from the item, which is now \"answered\" -> {:id :fact}."
  [id-or-ref text]
  (let [id   (bare-id id-or-ref)
        item (or (read-item id) (fail "no review item " id))
        text (one-line text)]
    (when (= text "") (fail "an empty reply"))
    (let [fact (journal/append-fact!
                (str "In reply to review:" id " (" (get item ":review/question") "): " text))]
      (write! id (entity id (assoc item
                                   ":review/status" "answered"
                                   ":review/answer" (conj (vec (get item ":review/answer"))
                                                          [":node/ref" (str "facts#" fact)]))))
      {:id id :fact fact})))

(defn resolve!
  "Mark an item done, saying what was done about it."
  [id-or-ref resolution]
  (let [id   (bare-id id-or-ref)
        item (or (read-item id) (fail "no review item " id))]
    (write! id (entity id (assoc item
                                 ":review/status" "resolved"
                                 ":review/resolved" (str (LocalDate/now))
                                 ":review/resolution" (one-line resolution))))))

(defn reply-about!
  "What the operator says in reply to something shown: a fact. Of a review item
  it is that item's answer (`reply!`); of a ticket, a note on it (wiki.tickets);
  of anything else, a fact that names it -> {\"fact\" id \"cite\" \"[[facts#id]]\"}."
  [ref text]
  (let [ref  (str/trim (str ref))
        fact (cond
               (str/starts-with? ref "review:") (:fact (reply! ref text))
               (str/starts-with? ref "ticket:") (tickets/note! ref text)
               :else
               (do (when (= ref "") (fail "a reply is about something"))
                   (when (= (one-line text) "") (fail "an empty reply"))
                   (journal/append-fact! (str "About [[" ref "]]: " (one-line text)))))]
    {"fact" fact "cite" (str "[[facts#" fact "]]")}))

;; ---------------------------------------------------------------- the command

(defn- print-item [e]
  (println (str (get e ":node/ref") "  [" (get e ":review/status") ", " (get e ":review/kind") "]  "
                (get e ":review/raised")))
  (println (str "  " (get e ":review/question")))
  (when-let [d (get e ":review/detail")] (println (str "  — " d)))
  (when-let [a (seq (get e ":review/about"))] (println (str "  about: " (str/join " " (map second a)))))
  (when-let [a (seq (get e ":review/answer"))] (println (str "  answered by: " (str/join " " (map second a)))))
  (when-let [r (get e ":review/resolution")] (println (str "  resolved " (get e ":review/resolved") ": " r))))

(def usage
  "usage: wiki review [list [--open|--answered|--resolved|--all]] | add \"question\" [--about REF]... [--kind K] [--detail T] | show ID | reply ID \"text\" | resolve ID \"what was done\"")

(defn- options
  "Split args into [positional {flag [values]}] for valued and boolean flags,
  refusing unknown options (unless preceded by `--`)."
  ([args valued] (options args valued #{}))
  ([args valued flags]
   (loop [args args pos [] opts {}]
     (if-let [[a & more] (seq args)]
       (cond
         (= "--" a)             [(into pos more) opts]
         (valued a)             (do (when (empty? more) (fail a " needs a value"))
                                    (recur (rest more) pos (update opts a (fnil conj []) (first more))))
         (flags a)              (recur more pos (assoc opts a [true]))
         (str/starts-with? a "-") (fail "unknown option " a "\n" usage)
         :else                  (recur more (conj pos a) opts))
       [pos opts]))))

(defn command
  "wiki review [list [--open|--answered|--resolved|--all]] | add \"question\"
  [--about REF]... [--kind K] [--detail T] | show ID | reply ID \"text\" |
  resolve ID \"what was done\""
  [args]
  (let [[sub & more] args]
    (if (or (#{"--help" "-h"} sub) (some #{"--help" "-h"} more))
      (println usage)
      (case (or sub "list")
        "list"
        (let [[pos opts] (options more #{} #{"--all" "--answered" "--resolved" "--open"})
              _    (when (seq pos) (fail "unexpected argument " (first pos) "\n" usage))
              want (cond (opts "--all")      nil
                         (opts "--answered") #{"answered"}
                         (opts "--resolved") #{"resolved"}
                         (opts "--open")     #{"open"}
                         :else #{"open" "answered"})
              es   (filter #(or (nil? want) (want (get % ":review/status"))) (items))]
          (doseq [e es] (print-item e) (println))
          (println (str (count es) " item(s)"
                        (when want (str " (" (str/join ", " (sort want)) ")")))))

        "add"
        (let [[pos opts] (options more #{"--about" "--kind" "--detail"})
              _ (when (> (count pos) 1) (fail "unexpected argument " (second pos) "\n" usage))
              e (add! {:question (first pos)
                       :about    (opts "--about")
                       :kind     (first (opts "--kind"))
                       :detail   (first (opts "--detail"))})]
          (println (get e ":node/ref")))

        "show"  (print-item (or (read-item (first more)) (fail "no review item " (first more))))

        "reply" (let [{:keys [fact]} (reply! (first more) (second more))]
                  (println (str "[[facts#" fact "]]")))

        "resolve" (do (resolve! (first more) (or (second more) (fail "say what was done")))
                      (println "resolved"))

        (fail usage)))
    0))
