(ns wiki.tickets
  "Tickets: the work on a knowledge base (and on its tool), tracked in the knowledge base
  itself — what is to be done, what is being done, what was done and why.

  A ticket is one committed file, graph/tickets/<id>.json, holding a single entity map in
  the graph's own vocabulary, as a review item is (wiki.review): `:node/ref`
  \"ticket:<id>\", its title, `:ticket/status`, the pages it concerns, the tickets it
  waits on, the facts it was asked for in. The pipeline loads them, so the board is a
  query and a [[moldable-ui]] document (ui/tickets.edn) shows it.

  What the operator says of a ticket is a fact like any other the operator states: a
  ticket the operator files from a page (`file!`) cites the fact that records it, and a
  reply to one (`note!`) is linked from it. The LLM files the work it is asked for that
  outlasts a session (`add!`), starts it, and closes it saying what was done (`done!`) —
  the commits, the pages changed. A ticket is never deleted: closed, it is the record of
  why the work was done.

  Status: \"open\" -> \"doing\" -> \"done\", or \"dropped\" (saying why); reopened, open
  again."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.journal :as journal]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.security MessageDigest)
           (java.time LocalDate)))

(def dir "Where the tickets are kept, under the root." "graph/tickets")

(def kinds
  "What a ticket may be."
  {"feature" "something new to make"
   "bug"     "something that does not work as it should"
   "chore"   "upkeep: something to tidy, update or remove"
   "idea"    "something to think through before it is work"})

(def graph-attrs
  "The attributes a ticket's file holds, in file order."
  [":node/title" ":ticket/detail" ":ticket/kind" ":ticket/status" ":ticket/about" ":ticket/after"
   ":ticket/part-of" ":ticket/cites" ":ticket/opened" ":ticket/started" ":ticket/closed" ":ticket/note"
   ":ticket/outcome"])

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- one-line [s] (str/join " " (re-seq #"(?U)\S+" (str s))))

(defn ticket-id
  "A ticket's id: a truncated SHA-256 of its title, so the same work filed twice is one
  ticket."
  [title]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String (one-line title) StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" %) digest)) 0 8)))

(defn- bare-id [id-or-ref]
  (let [id (str/replace (str id-or-ref) #"^ticket:" "")]
    (when-not (re-matches #"[0-9a-f]{8}" id) (fail "not a ticket: " id-or-ref))
    id))

(defn- ref-of [id-or-ref] (str "ticket:" (bare-id id-or-ref)))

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
  "A ticket's entity map, keys in file order, empty values left out."
  [id m]
  (apply array-map ":node/ref" (str "ticket:" id)
         (mapcat (fn [a] (let [v (get m a)]
                           (when-not (or (nil? v) (= v "") (= v [])) [a v])))
                 graph-attrs)))

(defn read-ticket
  "The ticket with this id (or ref), or nil."
  [id-or-ref]
  (let [f (file-of (bare-id id-or-ref))]
    (when (.isFile f)
      (try (json/read-str (slurp f)) (catch Exception _ nil)))))

(defn- the-ticket [id-or-ref]
  (or (read-ticket id-or-ref) (fail "no ticket " id-or-ref)))

(defn tickets
  "Every ticket, oldest first."
  []
  (let [d (nss/file dir)]
    (->> (when (.isDirectory ^File d) (.listFiles ^File d))
         (filter #(str/ends-with? (.getName ^File %) ".json"))
         (keep #(try (json/read-str (slurp %)) (catch Exception _ nil)))
         (filter #(string? (get % ":node/ref")))
         (sort-by (juxt #(get % ":ticket/opened" "") #(get % ":node/ref")))
         vec)))

(defn- refs [vs] (mapv (fn [r] [":node/ref" r]) vs))

(defn- merged-refs [old k more]
  (refs (distinct (concat (map second (get old k)) more))))

(defn add!
  "File a ticket -> its entity. `about` is the refs of the pages concerned, `after` the
  tickets it waits on, `part-of` the larger ticket it is part of, `cites` the facts it
  was asked for in. Filing the same title again changes nothing but adds what is new."
  [{:keys [title detail kind about after part-of cites]}]
  (let [title (one-line title)
        kind  (or (not-empty kind) "feature")]
    (when (= title "") (fail "a ticket needs a title"))
    (when-not (kinds kind) (fail "unknown kind " kind " (known: " (str/join " " (sort (keys kinds))) ")"))
    (doseq [t (concat after (when part-of [part-of]))] (the-ticket t))
    (let [id  (ticket-id title)
          old (read-ticket id)]
      (write! id (entity id (merge {":node/title"     title
                                    ":ticket/kind"    kind
                                    ":ticket/status"  "open"
                                    ":ticket/opened"  (str (LocalDate/now))}
                                   old
                                   (when (and (not old) (not-empty (one-line detail)))
                                     {":ticket/detail" (one-line detail)})
                                   (when part-of {":ticket/part-of" [":node/ref" (ref-of part-of)]})
                                   {":ticket/about" (merged-refs old ":ticket/about" about)
                                    ":ticket/after" (merged-refs old ":ticket/after" (map ref-of after))
                                    ":ticket/cites" (merged-refs old ":ticket/cites" cites)}))))))

(defn- moved! [id-or-ref m]
  (let [id (bare-id id-or-ref)]
    (write! id (entity id (merge (the-ticket id) m)))))

(defn start!
  "Work on a ticket begins."
  [id-or-ref]
  (moved! id-or-ref {":ticket/status" "doing" ":ticket/started" (str (LocalDate/now))}))

(defn done!
  "A ticket's work is done, saying what was done (its commits, the pages changed)."
  [id-or-ref outcome]
  (when (= (one-line outcome) "") (fail "say what was done"))
  (moved! id-or-ref {":ticket/status" "done" ":ticket/closed" (str (LocalDate/now)) ":ticket/outcome" (one-line outcome)}))

(defn drop!
  "A ticket will not be done, saying why."
  [id-or-ref why]
  (when (= (one-line why) "") (fail "say why it is dropped"))
  (moved! id-or-ref {":ticket/status" "dropped" ":ticket/closed" (str (LocalDate/now)) ":ticket/outcome" (one-line why)}))

(defn reopen!
  "A closed ticket is open again (what was said when it closed is kept until it closes
  again)."
  [id-or-ref]
  (moved! id-or-ref {":ticket/status" "open" ":ticket/closed" nil}))

(defn note!
  "What the operator says of a ticket: a fact, linked from it -> the fact's id."
  [id-or-ref text]
  (let [id     (bare-id id-or-ref)
        ticket (the-ticket id)
        text   (one-line text)]
    (when (= text "") (fail "an empty note"))
    (let [fact (journal/append-fact! (str "About ticket:" id " (" (get ticket ":node/title") "): " text))]
      (write! id (entity id (assoc ticket ":ticket/note"
                                   (conj (vec (get ticket ":ticket/note")) [":node/ref" (str "facts#" fact)]))))
      fact)))

(defn file!
  "A ticket the operator files (from a page): their words a fact, which the ticket
  cites -> {\"ticket\" ref \"fact\" id}."
  [title detail]
  (let [title  (one-line title)
        detail (one-line detail)]
    (when (= title "") (fail "a ticket needs a title"))
    (let [fact (journal/append-fact! (str "Ticket: " title (when (seq detail) (str " — " detail))))
          e    (add! {:title title :detail detail :cites [(str "facts#" fact)]})]
      {"ticket" (get e ":node/ref") "fact" fact})))

;; ---------------------------------------------------------------- the command

(defn- print-ticket [e]
  (println (str (get e ":node/ref") "  [" (get e ":ticket/status") ", " (get e ":ticket/kind") "]  "
                (get e ":ticket/opened")))
  (println (str "  " (get e ":node/title")))
  (when-let [d (get e ":ticket/detail")] (println (str "  — " d)))
  (when-let [p (get e ":ticket/part-of")] (println (str "  part of: " (second p))))
  (doseq [[label k] [["about" ":ticket/about"] ["after" ":ticket/after"] ["cites" ":ticket/cites"] ["notes" ":ticket/note"]]]
    (when-let [a (seq (get e k))] (println (str "  " label ": " (str/join " " (map second a))))))
  (when-let [o (get e ":ticket/outcome")] (println (str "  " (get e ":ticket/status") " " (get e ":ticket/closed") ": " o))))

(def usage
  (str "usage: wiki ticket [list [--open|--doing|--done|--all]] | add \"title\" [--kind K] [--about REF]..."
       " [--after ID]... [--part-of ID] [--cites facts#ID]... [--detail T] | show ID | start ID"
       " | done ID \"what was done\" | drop ID \"why\" | reopen ID"))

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
  "wiki ticket — see `usage`."
  [args]
  (let [[sub & more] args]
    (if (or (#{"--help" "-h"} sub) (some #{"--help" "-h"} more))
      (println usage)
      (case (or sub "list")
        "list"
        (let [[pos opts] (options more #{} #{"--all" "--done" "--doing" "--open"})
              _    (when (seq pos) (fail "unexpected argument " (first pos) "\n" usage))
              want (cond (opts "--all")   nil
                         (opts "--done")  #{"done" "dropped"}
                         (opts "--doing") #{"doing"}
                         (opts "--open")  #{"open"}
                         :else #{"open" "doing"})
              es   (filter #(or (nil? want) (want (get % ":ticket/status"))) (tickets))]
          (doseq [e es] (print-ticket e) (println))
          (println (str (count es) " ticket(s)" (when want (str " (" (str/join ", " (sort want)) ")")))))

        "add"
        (let [[pos opts] (options more #{"--about" "--kind" "--detail" "--after" "--part-of" "--cites"})
              _ (when (> (count pos) 1) (fail "unexpected argument " (second pos) "\n" usage))
              e (add! {:title   (first pos)
                       :about   (opts "--about")
                       :after   (opts "--after")
                       :part-of (first (opts "--part-of"))
                       :cites   (map #(if (str/starts-with? % "facts#") % (str "facts#" %)) (opts "--cites"))
                       :kind    (first (opts "--kind"))
                       :detail  (first (opts "--detail"))})]
          (println (get e ":node/ref")))

        "show"   (print-ticket (the-ticket (first more)))
        "start"  (do (start! (first more)) (println "doing"))
        "done"   (do (done! (first more) (second more)) (println "done"))
        "drop"   (do (drop! (first more) (second more)) (println "dropped"))
        "reopen" (do (reopen! (first more)) (println "open"))
        (fail usage)))
    0))
