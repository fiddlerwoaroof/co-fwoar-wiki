(ns wiki.change
  "Who writes a view's change to an object (co.fwoar.moldable.change): by the kind of
  object, which a ref's prefix says. The framework checks a change against the graph
  and the schema; what the graph is built from is the wiki's, so the change is made
  there — in a ticket's file — and the graph is built again from it.

  A kind whose changes are written is added here, with `writer!`."
  (:require [clojure.string :as str]
            [wiki.tickets :as tickets]))

(defonce ^{:private true :doc "kind (a ref's prefix) -> (fn [change who])"} writers (atom {}))

(defn writer!
  "Say what writes a change to objects of a kind (`ticket`, for ticket:<id>): `f`
  is (fn [{:keys [ref attr old new]} who]) -> what is answered, and it compares
  with what it writes to once more before writing."
  [kind f]
  (swap! writers assoc kind f)
  nil)

(defn write!
  "Write a checked change, by `who` -> what its writer answers; refused (400) for a
  kind of object nothing writes."
  [{:keys [ref] :as change} who]
  (let [kind (first (str/split (str ref) #":" 2))]
    (if-let [f (and (str/includes? (str ref) ":") (get @writers kind))]
      (f change who)
      (throw (ex-info (str "nothing writes a change to " ref) {:status 400})))))

(defonce ^{:private true :doc "kind (a ref's prefix) -> (fn [ref attr])"} holders (atom {}))

(defn holder!
  "Say what holds the truth of objects of a kind — what their writer compares with and
  writes to: `f` is (fn [ref attr]) -> [value] (the one value the object holds of the
  attribute now, [nil] for nothing), or nil where it cannot say and the graph is asked."
  [kind f]
  (swap! holders assoc kind f)
  nil)

(defn held
  "What the object `ref` holds of `attr` now, as its kind's holder says -> [value], or
  nil. The graph a change is checked against is as it was last built: a change that
  follows another to the same object at once (a device's queued writes, sent one after
  the other) is compared with this, or it would meet the value before the first."
  [ref attr]
  (when-let [f (get @holders (first (str/split (str ref) #":" 2)))]
    (f ref attr)))

(writer! "ticket" tickets/change!)
;; a ticket's truth is its file
(holder! "ticket" (fn [ref attr] (when-let [t (tickets/read-ticket ref)] [(get t attr)])))
;; a step of a world's plan accepted or skipped from the apply view (its :step/decision,
;; staged: wiki.frame-write/change!) — the only change a view makes to a frame:… ref
(writer! "frame" (fn [change who] ((requiring-resolve 'wiki.frame-write/change!) change who)))
;; a step's decision is what the stage says of it last, where it says anything
(holder! "frame" (fn [ref attr]
                   (when (= attr ":step/decision")
                     (when-let [v ((requiring-resolve 'wiki.frame-write/staged-decision) ref)] [v]))))
