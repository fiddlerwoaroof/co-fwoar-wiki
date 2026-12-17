(ns wiki.list-page
  "The page of a shared list, as a moldable UI: the list a link was answered with is made a
  small graph, and a document over it is drawn by the framework's renderer, where the page is
  read. Portable: what draws it in a test draws it in the browser (wiki.ui.list, the script).

  Two documents (resources/wiki/lists/), for the two things a link may do (wiki.edge.lists),
  each with what its link allows and no more. **The one for who may edit says nothing of
  claims**, as its answers do not."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.shared-list :as shared]
            [co.fwoar.moldable.ui :as ui]))

(def schema
  "The small graph's attributes, as the graph's schema says its own."
  (into {":object/id"  {":db/unique" ":db.unique/identity"}
         ":entity/isa" {":db/cardinality" ":db.cardinality/many"}}
        (for [a ["object/type" "object/title" "item/order" "item/link" "item/host" "item/note" "item/claim"
                 "item/typed-title" "item/typed-link" "item/typed-note" "list/name" "list/empty" "list/gone"]]
          [(str ":" a) {}])))

(def ^:private empty-db
  (delay (deref (d/create-conn {:object/id  {:db/unique :db.unique/identity}
                                :entity/isa {:db/cardinality :db.cardinality/many}}))))

(defn- said "A field as text: \"\" where there is nothing in it." [x]
  (if (nil? x) "" (str/trim (str x))))

(defn- web-address
  "An address somebody typed, where it is one of the web's: nothing else is made a link."
  [x]
  (let [x (said x)]
    (when (or (str/starts-with? x "https://") (str/starts-with? x "http://")) x)))

(defn- host-of [address]
  (let [from (+ 2 (str/index-of address "//"))
        ends (keep #(str/index-of address % from) ["/" "?" "#"])]
    (subs address from (apply min (count address) ends))))

(defn snapshot
  "What the documents are drawn over, from what the room answered:
  {\"role\" \"title\" \"list\" \"claims\"}."
  [{:strs [role title list claims]}]
  (let [items (shared/items list)
        here  (into #{} (map #(get % "id")) items)
        gone  (count (for [[id claim] claims :when (and (get claim "mine") (not (here id)))] id))
        name  (or (not-empty (said title)) "A shared list")]
    {:schema schema
     :db (d/db-with
          @empty-db
          (into [(cond-> {:object/id "the list" :object/type "shared-list" :object/title name
                          :entity/isa ["shared-list" "entity"] :list/name name}
                   (empty? items) (assoc :list/empty "There is nothing on the list yet.")
                   (pos? gone) (assoc :list/gone (if (= 1 gone)
                                                   "Something you said you were getting has been taken off the list."
                                                   (str gone " things you said you were getting have been taken off the list."))))]
                (for [[n {:strs [id title link note]}] (map-indexed vector items)
                      :let [address (web-address link)]]
                  (cond-> {:object/id id :object/type "list-item" :entity/isa ["list-item" "entity"]
                           :object/title (or (not-empty (said title)) "(no name)") :item/order n
                           :item/typed-title (said title) :item/typed-link (said link) :item/typed-note (said note)}
                    address (assoc :item/link address :item/host (host-of address))
                    (seq (said note)) (assoc :item/note (said note))
                    (= role "claim") (assoc :item/claim (cond (get-in claims [id "mine"]) "mine" (get claims id) "theirs" :else "free"))))))}))

;; ---------------------------------------------------------------- commands

(def effects
  "What the page's commands do; the script that does it is wiki.ui.list's."
  {:list-add     {:doc "add a thing to the list" :arity 3}
   :list-change  {:doc "change one thing said of a thing on the list, from what it was" :arity 4}
   :list-remove  {:doc "take a thing off the list" :arity 1}
   :list-claim   {:doc "say that who is reading is getting a thing" :arity 1}
   :list-release {:doc "say that they are not, after all" :arity 1}})

(def ^:private item [:item :list-item])

(def commands
  "The commands of each role's page: what its link does not allow is not there to be run."
  {"edit"  {:add-item    {:doc "Add it to the list" :args [[:title :any] [:link :any] [:note :any]]
                          :do [[:list-add :title :link :note]]}
            :change-item {:doc "Change it" :unlisted true :args [item [:what :any] [:was :any] [:to :any]]
                          :do [[:list-change :item :what :was :to]]}
            :remove-item {:doc "Take it off the list" :confirm "Take this off the list, for everybody?" :args [item]
                          :do [[:list-remove :item]]}}
   "claim" {:claim-item   {:doc "I’m getting this" :args [item] :do [[:list-claim :item]]}
            :release-item {:doc "I’m not getting this after all" :args [item] :do [[:list-release :item]]}}})

;; ------------------------------------------------------------------ drawing

(defn page
  "What the room answered, drawn -> {\"title\" \"html\" \"state\" \"table\" \"tested\"}, as a store's
  drawing of a UI is. `texts`: {\"edit\" \"claim\" the documents', \"library\" {tag text}}."
  [texts {:strs [role] :as answer}]
  (let [doc     (assoc (ui/parse (get texts role)) :ui/commands (get commands role))
        library (into {} (for [[tag text] (get texts "library")] [(keyword tag) (ui/parse text)]))
        over    (snapshot answer)
        {:keys [html state]} (ui/render over doc {:library library})
        table   (ui/table doc (:db over) library)]
    {"title" (:list/name (d/entity (:db over) [:object/id "the list"]))
     "html" html "state" (ui/plain (or state {})) "table" table
     "tested" {"commands" (ui/enabled-commands over doc state library (ui/gadget-objects table [html]))}}))
