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
  again; given back (`stop!`), open again.

  A ticket is also how agents keep out of each other's way: starting one names who takes
  it (`:ticket/assignee`) and is refused when it already has someone, or is already being
  done. The check and the write are made under a lock on the tickets' directory, so of two
  agents working in one checkout that start the same ticket at once, one gets it and the
  other is told who has it. (Checkouts on other branches meet only when merged: there the
  lock cannot reach.)"
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.journal :as journal]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.writes :as writes])
  (:import (java.io File RandomAccessFile)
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
   ":ticket/part-of" ":ticket/cites" ":ticket/opened" ":ticket/started" ":ticket/assignee" ":ticket/closed"
   ":ticket/note"
   ":ticket/outcome"])

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- held
  "Refuse because of where the ticket stands (someone has it, it is closed): a conflict
  (409) to a route that asked from a page, an error like any other to the command."
  [& msg]
  (throw (ex-info (apply str msg) {:wiki/error true :status 409})))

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
    (writes/step! f)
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

(defn- locked
  "(f) run holding the lock on the tickets' directory: a file lock, so it excludes other
  processes (another agent's `wiki ticket`) as well as other threads of this one."
  [f]
  (let [lock (nss/file dir ".lock")]
    (.mkdirs (.getParentFile lock))
    (locking locked
      (with-open [raf (RandomAccessFile. lock "rw")
                  _   (.lock (.getChannel raf))]
        (f)))))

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
    (locked
     (fn []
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
                                      ":ticket/cites" (merged-refs old ":ticket/cites" cites)}))))))))

(defn- moved!
  "Change a ticket, under the lock; `check` (fn [ticket]) may refuse by throwing."
  ([id-or-ref m] (moved! id-or-ref m nil))
  ([id-or-ref m check]
   (let [id (bare-id id-or-ref)]
     (locked (fn []
               (let [t (the-ticket id)]
                 (when check (check t))
                 (write! id (entity id (merge t m)))))))))

(defn start!
  "Work on a ticket begins, by `assignee` (who takes it: an agent's or a person's name).
  Refused when the ticket already has an assignee or is already being done — so two
  agents never take the same work — and when it is closed (reopen it first)."
  [id-or-ref assignee]
  (let [assignee (one-line assignee)]
    (when (= assignee "") (fail "say who takes it: start ID --as NAME"))
    (moved! id-or-ref
            {":ticket/status" "doing" ":ticket/started" (str (LocalDate/now)) ":ticket/assignee" assignee}
            (fn [t]
              (let [ref (get t ":node/ref") status (get t ":ticket/status") holder (get t ":ticket/assignee")]
                (cond
                  (#{"done" "dropped"} status) (held ref " is " status ": reopen it first")
                  (seq holder) (held ref " is already assigned to " holder
                                     (when (= status "doing") (str " (doing since " (get t ":ticket/started") ")")))
                  (= status "doing") (held ref " is already being done (since " (get t ":ticket/started")
                                           ", by no one named): stop it first")))))))

(defn stop!
  "Give a ticket back: it is open again and has no assignee. `assignee` must be who has
  it, unless `force?` (a ticket left by an agent that is gone)."
  [id-or-ref assignee force?]
  (moved! id-or-ref {":ticket/status" "open" ":ticket/started" nil ":ticket/assignee" nil}
          (fn [t]
            (let [ref (get t ":node/ref") holder (get t ":ticket/assignee")]
              (when-not (= "doing" (get t ":ticket/status")) (fail ref " is not being done"))
              (when-not (or force? (= (one-line assignee) (str holder)))
                (fail ref " is assigned to " (or (not-empty holder) "no one") ", not " (pr-str (one-line assignee))
                      " (--force gives it back anyway)"))))))

(defn still-open
  "A check for `done!` and `drop!`: refuses (409) a ticket that is closed already — what
  a closing asked from a page is held to, since the page may show a ticket as it was."
  [t]
  (let [status (get t ":ticket/status")]
    (when (#{"done" "dropped"} status)
      (throw (ex-info (str (get t ":node/ref") " is already " status) {:status 409 :current status})))))

(defn done!
  "A ticket's work is done, saying what was done (its commits, the pages changed).
  `check` (fn [ticket]), where given, may refuse by throwing: it is asked under the lock."
  ([id-or-ref outcome] (done! id-or-ref outcome nil))
  ([id-or-ref outcome check]
   (when (= (one-line outcome) "") (fail "say what was done"))
   (moved! id-or-ref
           {":ticket/status" "done" ":ticket/closed" (str (LocalDate/now)) ":ticket/outcome" (one-line outcome)}
           check)))

(defn drop!
  "A ticket will not be done, saying why. `check` as `done!`'s."
  ([id-or-ref why] (drop! id-or-ref why nil))
  ([id-or-ref why check]
   (when (= (one-line why) "") (fail "say why it is dropped"))
   (moved! id-or-ref
           {":ticket/status" "dropped" ":ticket/closed" (str (LocalDate/now)) ":ticket/outcome" (one-line why)}
           check)))

(defn reopen!
  "A closed ticket is open again (what was said when it closed is kept until it closes
  again)."
  [id-or-ref]
  (moved! id-or-ref {":ticket/status" "open" ":ticket/closed" nil ":ticket/started" nil ":ticket/assignee" nil}))

(defn change!
  "A view's change to a ticket (co.fwoar.moldable.change, which has checked it against
  the graph and held it to one of its status's moves, :graph/moves): its status from
  `old` to `new`, and what the move asks for with it (`with`: who takes it, starting
  it; what was done, or why not, closing it). What follows from where it now stands
  follows — the day it was started or closed, who has it (as `with` names, else
  `who`: whoever changed it from the page), and nothing of a closing left on one
  opened again. Compared again here, under the lock: the file is what another process
  may have changed since the graph was built — and, as `start!` does, a ticket someone
  has does not start."
  [{:keys [ref attr old new with]} who]
  (when-not (= attr ":ticket/status")
    (throw (ex-info (str attr " of a ticket is not changed from a view") {:status 400})))
  (let [today    (str (LocalDate/now))
        assignee (one-line (or (get with ":ticket/assignee") who))
        outcome  (one-line (get with ":ticket/outcome"))
        t (moved! ref
                  (case new
                    "open"  {":ticket/status" "open" ":ticket/closed" nil ":ticket/started" nil ":ticket/assignee" nil}
                    "doing" {":ticket/status" "doing" ":ticket/started" today ":ticket/assignee" assignee}
                    ("done" "dropped") (cond-> {":ticket/status" new ":ticket/closed" today}
                                         (seq outcome) (assoc ":ticket/outcome" outcome)))
                  (fn [t]
                    (let [current (get t ":ticket/status")
                          holder  (get t ":ticket/assignee")]
                      (when-not (= current old)
                        (throw (ex-info (str (get t ":node/ref") " is " current ", not " old)
                                        {:status 409 :current current})))
                      (when (and (= new "doing") (seq holder))
                        (held (get t ":node/ref") " is already assigned to " holder)))))]
    {"ref" (get t ":node/ref") "attr" attr "new" (get t ":ticket/status")}))

(defn note!
  "What the operator says of a ticket: a fact, linked from it -> the fact's id."
  [id-or-ref text]
  (let [id     (bare-id id-or-ref)
        ticket (the-ticket id)
        text   (one-line text)]
    (when (= text "") (fail "an empty note"))
    (let [fact (journal/append-fact! (str "About ticket:" id " (" (get ticket ":node/title") "): " text))]
      (locked (fn []
                (let [ticket (the-ticket id)]
                  (write! id (entity id (assoc ticket ":ticket/note"
                                               (conj (vec (get ticket ":ticket/note")) [":node/ref" (str "facts#" fact)])))))))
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
  (when-let [a (get e ":ticket/assignee")] (println (str "  assignee: " a (when-let [s (get e ":ticket/started")] (str " (since " s ")")))))
  (when-let [d (get e ":ticket/detail")] (println (str "  — " d)))
  (when-let [p (get e ":ticket/part-of")] (println (str "  part of: " (second p))))
  (doseq [[label k] [["about" ":ticket/about"] ["after" ":ticket/after"] ["cites" ":ticket/cites"] ["notes" ":ticket/note"]]]
    (when-let [a (seq (get e k))] (println (str "  " label ": " (str/join " " (map second a))))))
  (when-let [o (get e ":ticket/outcome")] (println (str "  " (get e ":ticket/status") " " (get e ":ticket/closed") ": " o))))

(def cli-spec
  "Structured CLI specification for `wiki ticket`."
  {:doc "tickets: the work on the knowledge base and its tool, tracked in it"
   :subcommands
   [["list"   {:default? true
               :doc "list tickets (open and in-progress by default)"
               :positionals []
               :options [{:long "--open" :doc "show only open tickets"}
                         {:long "--doing" :doc "show only in-progress tickets"}
                         {:long "--done" :doc "show done and dropped tickets"}
                         {:long "--all" :doc "show all tickets"}]}]
    ["add"    {:doc "open a new ticket"
               :positionals [{:name "TITLE" :required true :doc "short imperative title"}]
               :options [{:long "--kind" :arg "K" :doc "ticket kind"}
                         {:long "--about" :arg "REF" :repeat true :doc "related page ref"}
                         {:long "--after" :arg "ID" :repeat true :doc "dependency ticket id"}
                         {:long "--part-of" :arg "ID" :doc "parent ticket id"}
                         {:long "--cites" :arg "facts#ID" :repeat true :doc "supporting fact"}
                         {:long "--detail" :arg "TEXT" :doc "detailed description"}]}]
    ["show"   {:doc "show a ticket's full details"
               :positionals [{:name "ID" :required true}]
               :options []}]
    ["start"  {:doc "take a ticket: mark it doing, assigned to NAME; refused if it is already assigned"
               :positionals [{:name "ID" :required true}]
               :options [{:long "--as" :arg "NAME" :doc "who takes it (required)"}]}]
    ["stop"   {:doc "give a ticket back: open again, with no assignee"
               :positionals [{:name "ID" :required true}]
               :options [{:long "--as" :arg "NAME" :doc "who has it (required unless --force)"}
                         {:long "--force" :doc "give it back whoever has it"}]}]
    ["done"   {:doc "mark a ticket done with a closing outcome"
               :positionals [{:name "ID" :required true}
                             {:name "OUTCOME" :required true :doc "what was done"}]
               :options []}]
    ["drop"   {:doc "drop a ticket with a reason"
               :positionals [{:name "ID" :required true}
                             {:name "REASON" :required true :doc "why it was dropped"}]
               :options []}]
    ["reopen" {:doc "reopen a closed ticket"
               :positionals [{:name "ID" :required true}]
               :options []}]]})

(defn command
  "wiki ticket — see `cli-spec`."
  [args]
  (cli/handle!
   "ticket" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "list"
       (let [want (cond (opts "--all")   nil
                        (opts "--done")  #{"done" "dropped"}
                        (opts "--doing") #{"doing"}
                        (opts "--open")  #{"open"}
                        :else #{"open" "doing"})
             es   (filter #(or (nil? want) (want (get % ":ticket/status"))) (tickets))]
         (doseq [e es] (print-ticket e) (println))
         (println (str (count es) " ticket(s)" (when want (str " (" (str/join ", " (sort want)) ")")))))

       "add"
       (let [e (add! {:title   (first pos)
                      :about   (opts "--about")
                      :after   (opts "--after")
                      :part-of (opts "--part-of")
                      :cites   (map #(if (str/starts-with? % "facts#") % (str "facts#" %)) (opts "--cites"))
                      :kind    (opts "--kind")
                      :detail  (opts "--detail")})]
         (println (get e ":node/ref")))

       "show"   (print-ticket (the-ticket (first pos)))
       "start"  (do (start! (first pos) (opts "--as")) (println "doing"))
       "stop"   (do (stop! (first pos) (opts "--as") (opts "--force")) (println "open"))
       "done"   (do (done! (first pos) (second pos)) (println "done"))
       "drop"   (do (drop! (first pos) (second pos)) (println "dropped"))
       "reopen" (do (reopen! (first pos)) (println "open")))
     0)))
