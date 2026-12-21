(ns wiki.peers
  "Who decides what, of what this wiki shares, and what its owner is shown of its lists:
  the relation in the graph that says which peer is the authority for which facts
  (ticket:3a7f88b3, facts#c2c2ee85, facts#fabef58a), and the lists themselves as the
  owner's moldable UI reads them (ticket:e4041171, facts#5ff2da5e).

    peer:<id>                    a peer, by the id of its own key (its public half)
    shared-list:<id>             a list kept on a room of the Worker (wiki.lists)
    authority:<list>/<over>      that of the list, what is `over` is decided by one peer:
                                 its grants and its name by this wiki, its claims by its room
    list-item:<list>/<h>         a thing on a list (not one taken off it)
    list-link:<list>/<h>         a link to a list: its role, whom it is for, until when —
                                 never its token, nor its address
    list-entry:<list>/<n>        a line of the record brought home (`wiki list log`):
                                 when, by which link, what was done. Claims are never in
                                 it: they are asked for, and shown once (wiki.lists/claims)

  (<h> is a digest of the item's or the grant's own id: an item's id is whatever an
  editor sent, and a grant's is the path of its address.)

  What is *on* a list no peer decides: the copies are brought together.

  **Derived, never asserted.** It is read from the lists this wiki keeps (.wiki-lists/),
  from which the statement it signs for each room is made too (wiki.lists/say!): to change who
  decides is to say so there. The attributes are the pipeline's, so a transaction filed or
  staged by hand that asserts one is refused, as any of the pipeline's is. It is local
  state, laid over a reading and in no commit and no store; and it is read only under
  `share`, and by no model (wiki.restricted).

  Of a list's file and the key's, only what is named here is taken: the links' tokens,
  the statement waiting to be sent and the private key are never."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.shared-list :as shared]
            [wiki.namespaces :as nss])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(def dir "Where the lists are kept (wiki.lists): local state under the root, gitignored." ".wiki-lists")
(def key-file "This wiki's own key (wiki.lists)." ".wiki-home")

(def peer-attrs "A peer's attributes, in order." [":node/title"])
(def list-attrs "A list's attributes, in order." [":node/title" ":shared-list/status" ":shared-list/unsent"])
(def authority-attrs "An authority's attributes, in order."
  [":node/title" ":authority/over" ":authority/of" ":authority/peer"])
(def item-attrs "An item's attributes, in order."
  [":node/title" ":shared-item/of" ":shared-item/position" ":shared-item/link" ":shared-item/note"])
(def link-attrs "A link's attributes, in order: never its token."
  [":node/title" ":shared-link/of" ":shared-link/role" ":shared-link/for" ":shared-link/until"
   ":shared-link/made" ":shared-link/own"])
(def entry-attrs "An entry's attributes, in order."
  [":node/title" ":shared-entry/of" ":shared-entry/at" ":shared-entry/by" ":shared-entry/did"])

;; --------------------------------------------- what is said of a list, here and in the graph

(defn plain
  "What somebody with a link wrote, safe to print or draw: no control character, which a
  terminal would obey."
  [x]
  (str/replace (str x) #"\p{Cntrl}" "?"))

(defn short-id "The beginning of an id, as the command line names a thing by." [id]
  (plain (subs (str id) 0 (min 8 (count (str id))))))

(defn- digest
  "16 hex digits of the SHA-256 of `x`: what a ref is made of where the id itself may not
  be in one."
  [x]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (str x) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (take 8 d)))))

(defn list-ref "The ref of the list `id`." [id] (str "shared-list:" id))
(defn item-ref "The ref of the item `item` of the list `id`." [id item] (str "shared-item:" id "/" (digest item)))
(defn link-ref "The ref of the grant `grant` of the list `id`." [id grant] (str "shared-link:" id "/" (digest grant)))

(defn link-title
  "What a link is, in words: whom it is for and what it may do — nothing of its address."
  [{:strs [role own] whose "for"}]
  (cond own                "this wiki's own"
        (= "claim" role)   "to claim, for everybody"
        (seq whose)        (str "to edit, for " (plain whose))
        :else              "to edit"))

(defn entry-lines
  "The record's entries (as brought home: wiki.lists/record!), a line for each thing done
  -> [{\"at\" \"link\" the grant's id, or nil where home did it, \"who\" as the command
  line says it, \"by\" as the UI does (no part of an id), \"did\" what}]."
  [grants entries]
  (let [by-id (into {} (map (juxt #(get % "id") identity)) grants)
        whose #(when-let [g (by-id %)] (if (get g "own") "this wiki" (get g "for")))]
    (for [{:strs [at link home narrowed did]} entries, {:strs [item was to statement] what "did"} did]
      {"at"   (str at)
       "link" (when-not home link)
       "who"  (if home "home" (str (short-id link) (some->> (whose link) (format " (%s)"))
                                   (when narrowed (str " " (plain (str/join "; " narrowed))))))
       "by"   (cond home "home" (by-id link) (str "a link " (link-title (by-id link))) :else "a link ended since")
       "did"  (str what " "
                   (cond statement (str "statement " statement)
                         :else (str (short-id item)
                                    (when (seq was) (str " was " (json/write-str (dissoc was "added") :escape-slash false)))
                                    (when (seq to) (str " now " (json/write-str (dissoc to "added") :escape-slash false))))))})))

;; ------------------------------------------------------------------ the graph

(defn files "The files this is read from: the key's, the lists' and their records." []
  (filter #(.isFile ^File %)
          (cons (nss/file key-file)
                (sort-by #(.getName ^File %)
                         (filter #(let [n (.getName ^File %)] (or (str/ends-with? n ".json") (str/ends-with? n ".log")))
                                 (.listFiles ^File (nss/file dir)))))))

(defn- taken [^File f ks]
  (try (select-keys (json/read-str (slurp f)) ks) (catch Exception _ nil)))

(defn- record-of
  "The record brought home of the list `id`, an entry a line; nothing where it does not read."
  [id]
  (let [f (File. (nss/file dir) (str id ".log"))]
    (if (.isFile f)
      (vec (keep #(try (json/read-str %) (catch Exception _ nil)) (remove str/blank? (str/split-lines (slurp f)))))
      [])))

(defn graph-items
  "-> [peers lists authorities items links entries], each a vector of entity maps in the
  graph's vocabulary. None where `local?` is not (a commit's derivation)."
  [local?]
  (let [[home & others] (when local? (files))
        ;; (with no key there is no list: one is made with the first)
        home  (when (and home (= key-file (.getName ^File home))) (get (taken home ["id"]) "id"))
        lists (when home
                (keep #(when (str/ends-with? (.getName ^File %) ".json")
                         (let [l (taken % ["id" "name" "peer" "closed" "list" "grants" "waiting"])]
                           (when (get l "id") l)))
                      others))
        item  (fn [& kvs] (into (array-map) (for [[k v] (partition 2 kvs) :when (some? v)] [k v])))
        of    (fn [id] [":node/ref" (list-ref id)])]
    (if (empty? lists)
      [[] [] [] [] [] []]
      [(into [(item ":node/ref" (str "peer:" home) ":node/title" "this wiki")]
             (for [{:strs [name peer]} lists :when peer]
               (item ":node/ref" (str "peer:" peer) ":node/title" (str "the room of " name))))
       (vec (for [{:strs [id name closed waiting]} lists]
              (item ":node/ref" (list-ref id) ":node/title" name
                    ":shared-list/status" (if closed "closed" "open")
                    ":shared-list/unsent" (when waiting true))))
       (vec (for [{:strs [id name peer closed]} lists
                  [over decides] [["grants" home] ["name" home] ["claims" peer]]
                  :when (and decides (not closed))]
              (item ":node/ref" (str "authority:" id "/" over)
                    ":node/title" (str "the " over " of " name)
                    ":authority/over" over
                    ":authority/of" (of id)
                    ":authority/peer" [":node/ref" (str "peer:" decides)])))
       (vec (for [{:strs [id list closed]} lists :when (not closed)
                  [n {:strs [title link note] :as i}] (map-indexed vector (shared/items list))]
              (item ":node/ref" (item-ref id (get i "id")) ":node/title" (plain title)
                    ":shared-item/of" (of id) ":shared-item/position" (inc n)
                    ":shared-item/link" (some-> link plain not-empty) ":shared-item/note" (some-> note plain not-empty))))
       (vec (for [{:strs [id grants closed]} lists :when (not closed)
                  {:strs [role until at own] :as g} grants]
              (item ":node/ref" (link-ref id (get g "id")) ":node/title" (link-title g)
                    ":shared-link/of" (of id) ":shared-link/role" role
                    ":shared-link/for" (some-> (get g "for") plain) ":shared-link/until" until
                    ":shared-link/made" at ":shared-link/own" (when own true))))
       (vec (for [{:strs [id grants]} lists
                  [n {:strs [at link by did]}] (map-indexed vector (entry-lines grants (record-of id)))]
              (item ":node/ref" (str "shared-entry:" id "/" (inc n))
                    ":node/title" (str by " " did)
                    ":shared-entry/of" (of id) ":shared-entry/at" at
                    ":shared-entry/by" (when (and link (some #(= link (get % "id")) grants)) [":node/ref" (link-ref id link)])
                    ":shared-entry/did" did)))])))
