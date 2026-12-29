(ns wiki.write-effects
  "The wiki's commands' effects that write, each as the request it asks of the server
  (co.fwoar.moldable.outbox/request): the route and the body, said once for every side.
  The browser posts it at once (wiki.ui.shell); a native port's core hands it to the
  device's outbox (wiki.native), where it waits for the server if it must — so no port
  builds a body.

  An effect's arguments are plain here: an object's ref, a value's text. What a write
  cannot be made without (a reply with no text) is its \"lacks\": said, and nothing sent,
  by a side that does not leave the refusal to the server.

  Not here: an effect whose answer is what it is for and is shown once and never kept (a
  share link, a shared list's address), and an upload, whose files are the port's. Those
  need the server there, and say so when it is not."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.outbox :as outbox]
            [co.fwoar.moldable.platform :as platform]))

(defn- text [x] (if (nil? x) "" (str x)))

(defn- lacking
  "`request` with what it lacks, where `given` is blank."
  [request given why]
  (cond-> request (str/blank? (text given)) (assoc "lacks" why)))

;; what the reader typed in reply to an object, recorded as a fact
(defmethod outbox/request "reply" [[_ object said]]
  (lacking {"route" "reply" "body" {"object" object "text" said} "kind" "add" "about" (text object)
            "doc" (str "reply to " (text object))}
           said "write a reply first"))

;; a ticket filed from its sheet: its title and what it asks for
(defmethod outbox/request "file-ticket" [[_ title detail]]
  (lacking {"route" "ticket" "body" {"title" title "detail" detail} "kind" "add"
            "doc" (str "file a ticket: " (text title))}
           title "give the ticket a title"))

;; a ticket taken, done or dropped and a review item resolved: the object, and what was
;; said of the move — who takes it, what was done, why not. The server compares where the
;; object stands (a ticket someone has does not start). What the move sets — where the
;; object then stands, and what was said, as the attribute that holds it — is laid over
;; the device's copy as a change is, so that the device shows its own move at once and
;; what it writes next is written from there; over a status the move is made from only
;; (`from`), as the server makes it. (The day the server writes beside it is
;; the server's: nothing here has a clock.)
(doseq [[effect route doing lacks status from stands holds]
        [["start-ticket"   "ticket-start"   "start"   "say who takes it"           ":ticket/status" ["open"]             "doing"    ":ticket/assignee"]
         ["finish-ticket"  "ticket-done"    "close"   "say what was done"          ":ticket/status" ["open" "doing"]     "done"     ":ticket/outcome"]
         ["drop-ticket"    "ticket-drop"    "drop"    "say why it is dropped"      ":ticket/status" ["open" "doing"]     "dropped"  ":ticket/outcome"]
         ["resolve-review" "review-resolve" "resolve" "say what was done about it" ":review/status" ["open" "answered"]  "resolved" ":review/resolution"]]]
  (defmethod outbox/request effect [[_ object said]]
    (lacking {"route" route "body" {"object" object "text" said} "kind" "set" "about" (text object)
              "doc" (str doing " " (text object))
              "lays" [{"object" (text object) "attr" status "from" from "new" stands}
                      {"object" (text object) "attr" holds "new" said}]}
             said lacks)))

;; a note rewritten, and one moved to the trash
(defmethod outbox/request "rewrite-note" [[_ id note]]
  {"route" "edit-annotation" "body" {"id" id "note" note} "kind" "add" "about" (str "ann:" (text id))
   "doc" "rewrite a note"})

(defmethod outbox/request "trash-and-reload" [[_ id]]
  {"route" "trash-annotation" "body" {"id" id} "kind" "add" "about" (str "ann:" (text id))
   "doc" "move a note to the trash"})

(defn- passage
  "A passage of a page marked, with a note or as a highlight: its words found by the
  server (the first occurrence). It changes the page it marks (`alters`): a save of
  that page waits for it, and it for one."
  [kind [_ page words note]]
  {"route" "annotate"
   "body"  {"page" page "text" words "note" note "occurrence" 1 "kind" kind}
   "kind"  "add" "about" (text page) "alters" (text page)
   "doc"   (str (if (= "highlight" kind) "highlight" "annotate") " a passage of " (text page))})

(defmethod outbox/request "annotate" [effect] (passage "annotation" effect))
(defmethod outbox/request "highlight" [effect] (passage "highlight" effect))

;; a page's source written: what it was read with ({"mtime" "materialized"}: read, or as
;; JSON text) says what the save expects — a save over a change made meanwhile is refused,
;; and kept with the text it was read as ("text", where the editor says it), so that the
;; two can be settled.
;; It writes the whole page from that reading (`replaces`): the device's own unanswered
;; write to the page would be such a change, so the outbox queues no save behind one,
;; and nothing to the page behind a save
(defmethod outbox/request "save-page" [[_ ref source base]]
  (let [base  (if (map? base)
                base
                (let [read (try (platform/read-json (text base)) (catch #?(:clj Exception :cljs :default) _ nil))]
                  (if (map? read) read {})))
        mtime (get base "mtime")]
    {"route" "save-page"
     "body"  {"ref" ref "text" source "base_mtime" mtime "materialized" (get base "materialized")}
     "kind"  "set" "expect" mtime "expects" "base_mtime" "about" (text ref) "replaces" (text ref)
     "sets"  "text" "was" (get base "text")
     "doc"   (str "save " (text ref))}))
