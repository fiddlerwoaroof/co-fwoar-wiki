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
            [wiki.cli :as cli]
            [wiki.journal :as journal]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.tickets :as tickets]
            [wiki.writes :as writes])
  (:import (java.io File RandomAccessFile)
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
   "question"      "anything else the operator should decide"
   ;; filed only by `frame write` of a generalizer's world, with its proposal (ticket:dc107616)
   "promotion"     "a change to a stereotype a generalizer world proposed: answer accept or reject"
   ;; filed by the consistency checker's cleanup (cleanup-validators, ticket:2e328aca)
   "stereotype"    "a stereotype whose worlds keep failing one of its validators: whether the stereotype, the validator or the worlds are at fault"})

(def graph-attrs
  "The attributes an item's file holds, in file order."
  [":node/title" ":review/question" ":review/detail" ":review/kind" ":review/promotion" ":review/about"
   ":review/revises"
   ":review/status" ":review/raised" ":review/answer" ":review/critique" ":review/resolved" ":review/resolution"])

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
    (writes/step! f)
    (spit tmp (str (pyjson/indented entity {:indent 1}) "\n"))
    (Files/move (.toPath tmp) (.toPath f)
                (into-array java.nio.file.CopyOption [StandardCopyOption/REPLACE_EXISTING]))
    entity))

(defn- locked
  "(f) run holding the lock on the review items: an item is read, changed and written
  whole, so of two replies or resolutions of one item at once (another thread of the
  server, another process's `wiki review`) the second would write the first's away. A
  file lock, as the tickets' is; in local state (.wiki-ingest), which git does not hold."
  [f]
  (let [lock (nss/file ".wiki-ingest" "review.lock")]
    (.mkdirs (.getParentFile lock))
    (locking locked
      (with-open [raf (RandomAccessFile. lock "rw")
                  _   (.lock (.getChannel raf))]
        (f)))))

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
  nothing but adds any new `about`. An item of kind promotion carries its proposal,
  `promotion` (JSON text, :review/promotion), and no other kind does: it is filed by
  `frame write` (wiki.frame-promote), not by hand; one that revises a promotion sent back
  with the operator's critique names it, `revises` (a review: ref, :review/revises)."
  [{:keys [question detail kind about promotion revises]}]
  (let [question (one-line question)
        kind     (or (not-empty kind) "question")]
    (when (= question "") (fail "a review item needs a question"))
    (when-not (kinds kind) (fail "unknown kind " kind " (known: " (str/join " " (sort (keys kinds))) ")"))
    (when (not= (= kind "promotion") (some? promotion))
      (fail (if promotion
              "only an item of kind promotion carries a promotion"
              "an item of kind promotion is filed by frame write --apply of a generalizer's world, with its proposal")))
    (when (and revises (not= kind "promotion")) (fail "only a promotion revises another"))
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
                                   (when (and (not old) promotion) {":review/promotion" promotion})
                                   (when (and (not old) revises) {":review/revises" [":node/ref" (str "review:" (bare-id revises))]})
                                   {":review/about" (mapv (fn [r] [":node/ref" r]) refs)}))))))

(defn reply!
  "The operator's answer to an item: recorded as a fact (so it can be cited)
  and linked from the item, which is now \"answered\" -> {:id :fact}."
  [id-or-ref text]
  (locked
   #(let [id   (bare-id id-or-ref)
          item (or (read-item id) (fail "no review item " id))
          text (one-line text)]
      (when (= text "") (fail "an empty reply"))
      (let [fact (journal/append-fact!
                  (str "In reply to review:" id " (" (get item ":review/question") "): " text))]
        (write! id (entity id (assoc item
                                     ":review/status" "answered"
                                     ":review/answer" (conj (vec (get item ":review/answer"))
                                                            [":node/ref" (str "facts#" fact)]))))
        {:id id :fact fact}))))

(defn unresolved
  "A check for `resolve!`: refuses (409) an item that is resolved already — what a
  resolution asked from a page is held to, since the page may show the item as it was."
  [item]
  (when (= "resolved" (get item ":review/status"))
    (throw (ex-info (str (get item ":node/ref") " is already resolved") {:status 409 :current "resolved"}))))

(defn resolve!
  "Mark an item done, saying what was done about it. `check` (fn [item]), where given,
  may refuse by throwing."
  ([id-or-ref resolution] (resolve! id-or-ref resolution nil))
  ([id-or-ref resolution check]
   (locked
    #(let [id   (bare-id id-or-ref)
           item (or (read-item id) (fail "no review item " id))]
       (when check (check item))
       (write! id (entity id (assoc item
                                    ":review/status" "resolved"
                                    ":review/resolved" (str (LocalDate/now))
                                    ":review/resolution" (one-line resolution))))))))

(defn- fact-line [id]
  (when-let [rel (nss/fact-rel id)]
    (some #(when (str/starts-with? % (str id " ")) %) (str/split-lines (slurp (nss/file rel))))))

(defn last-answer
  "The operator's last answer to the item `it` (its map) -> {:fact id :text the words,
  without the reply's preamble (nil where the fact cannot be read)}, or nil where it has
  none."
  [it]
  (when-let [fid (some-> (last (get it ":review/answer")) second (str/replace #"^facts#" ""))]
    (let [line   (fact-line fid)
          body   (when line (second (re-find #"^\S+ \S+?: (.*)$" line)))
          id     (str/replace (str (get it ":node/ref")) #"^review:" "")
          prefix (str "In reply to review:" id " (" (get it ":review/question") "): ")]
      {:fact fid
       :text (cond (nil? body) nil
                   (str/starts-with? body prefix) (subs body (count prefix))
                   :else body)})))

(defn send-back!
  "Resolve a promotion item whose answer neither accepted nor rejected it as sent back to
  the generalizer: the answer's fact (`fact`, an id) recorded as its critique
  (:review/critique), with `resolution` (ticket:a189d573)."
  [id-or-ref fact resolution]
  (let [id   (bare-id id-or-ref)
        item (or (read-item id) (fail "no review item " id))]
    (unresolved item)
    (write! id (entity id (assoc item
                                 ":review/critique" [":node/ref" (str "facts#" fact)]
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

(def cli-spec
  "Structured CLI specification for `wiki review`."
  {:doc "the review queue: questions for the operator that the sources do not settle"
   :subcommands
   [["list"    {:default? true
                :doc "list review items (open and answered by default)"
                :positionals []
                :options [{:long "--open" :doc "show open items"}
                          {:long "--answered" :doc "show answered items"}
                          {:long "--resolved" :doc "show resolved items"}
                          {:long "--all" :doc "show all items"}]}]
    ["add"     {:doc "raise a new review question"
                :positionals [{:name "QUESTION" :required true :doc "the question"}]
                :options [{:long "--about" :arg "REF" :repeat true :doc "related page ref"}
                          {:long "--kind" :arg "K" :doc "question kind"}
                          {:long "--detail" :arg "T" :doc "supporting context"}]}]
    ["show"    {:doc "show a review item"
                :positionals [{:name "ID" :required true}]
                :options []}]
    ["reply"   {:doc "record the operator's answer"
                :positionals [{:name "ID" :required true}
                              {:name "TEXT" :required true :doc "answer text"}]
                :options []}]
    ["resolve" {:doc "mark an item resolved"
                :positionals [{:name "ID" :required true}
                              {:name "RESOLUTION" :required true :doc "what was done"}]
                :options []}]]})

(defn command
  "wiki review — see `cli-spec`."
  [args]
  (cli/handle!
   "review" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "list"
       (let [want (cond (opts "--all")      nil
                        (opts "--answered") #{"answered"}
                        (opts "--resolved") #{"resolved"}
                        (opts "--open")     #{"open"}
                        :else #{"open" "answered"})
             es   (filter #(or (nil? want) (want (get % ":review/status"))) (items))]
         (doseq [e es] (print-item e) (println))
         (println (str (count es) " item(s)"
                       (when want (str " (" (str/join ", " (sort want)) ")")))))

       "add"
       (let [e (add! {:question (first pos)
                      :about    (opts "--about")
                      :kind     (opts "--kind")
                      :detail   (opts "--detail")})]
         (println (get e ":node/ref")))

       "show"    (print-item (or (read-item (first pos)) (fail "no review item " (first pos))))
       "reply"   (let [{:keys [fact]} (reply! (first pos) (second pos))]
                   (println (str "[[facts#" fact "]]")))
       "resolve" (do (resolve! (first pos) (second pos))
                     (println "resolved")))
     0)))
