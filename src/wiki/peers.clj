(ns wiki.peers
  "Who decides what, of what this wiki shares: the relation in the graph that says which
  peer is the authority for which facts (ticket:3a7f88b3, facts#c2c2ee85, facts#fabef58a).

    peer:<id>                    a peer, by the id of its own key (its public half)
    shared-list:<id>             a list kept on a room of the Worker (wiki.lists)
    authority:<list>/<over>      that of the list, what is `over` is decided by one peer:
                                 its grants and its name by this wiki, its claims by its room

  What is *on* a list no peer decides: the copies are brought together, and nothing is
  said of it here.

  **Derived, never asserted.** It is read from the lists this wiki keeps (.wiki-lists/),
  from which the statement it signs for each room is made too (wiki.lists/say!): to change who
  decides is to say so there. The attributes are the pipeline's, so a transaction filed or
  staged by hand that asserts one is refused, as any of the pipeline's is. It is local
  state, laid over a reading and in no commit and no store; and it is read only under
  `share`, and by no model (wiki.restricted).

  Of a list's file and the key's, only what is named here is taken: the links' tokens and
  the private key are never."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.namespaces :as nss])
  (:import (java.io File)))

(def dir "Where the lists are kept (wiki.lists): local state under the root, gitignored." ".wiki-lists")
(def key-file "This wiki's own key (wiki.lists)." ".wiki-home")

(def peer-attrs "A peer's attributes, in order." [":node/title"])
(def list-attrs "A list's attributes, in order." [":node/title" ":shared-list/status"])
(def authority-attrs "An authority's attributes, in order."
  [":node/title" ":authority/over" ":authority/of" ":authority/peer"])

(defn files "The files this is read from, the lists' and the key's." []
  (filter #(.isFile ^File %)
          (cons (nss/file key-file)
                (sort-by #(.getName ^File %)
                         (filter #(str/ends-with? (.getName ^File %) ".json") (.listFiles ^File (nss/file dir)))))))

(defn- taken [^File f ks]
  (try (select-keys (json/read-str (slurp f)) ks) (catch Exception _ nil)))

(defn graph-items
  "-> [peers lists authorities], each a vector of entity maps in the graph's vocabulary.
  None where `local?` is not (a commit's derivation)."
  [local?]
  (let [[home & others] (when local? (files))
        ;; (with no key there is no list: one is made with the first)
        home  (when (and home (= key-file (.getName ^File home))) (get (taken home ["id"]) "id"))
        lists (when home (keep #(let [l (taken % ["id" "name" "peer" "closed"])] (when (get l "id") l)) others))
        item  (fn [& kvs] (into (array-map) (for [[k v] (partition 2 kvs) :when (some? v)] [k v])))]
    (if (empty? lists)
      [[] [] []]
      [(into [(item ":node/ref" (str "peer:" home) ":node/title" "this wiki")]
             (for [{:strs [name peer]} lists :when peer]
               (item ":node/ref" (str "peer:" peer) ":node/title" (str "the room of " name))))
       (vec (for [{:strs [id name closed]} lists]
              (item ":node/ref" (str "shared-list:" id) ":node/title" name
                    ":shared-list/status" (if closed "closed" "open"))))
       (vec (for [{:strs [id name peer closed]} lists
                  [over decides] [["grants" home] ["name" home] ["claims" peer]]
                  :when (and decides (not closed))]
              (item ":node/ref" (str "authority:" id "/" over)
                    ":node/title" (str "the " over " of " name)
                    ":authority/over" over
                    ":authority/of" [":node/ref" (str "shared-list:" id)]
                    ":authority/peer" [":node/ref" (str "peer:" decides)])))])))
