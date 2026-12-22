(ns wiki.sync
  "The server's half of a native app's copy brought up to date by difference
  (co.fwoar.moldable.sync; ticket:6a22da5d; wiki page moldable-native).

  **A tree for each cut.** What a copy is sent is what its token may read of the graph:
  the snapshot as GET /graph.json serves it to that token (`wiki.server/whole-graph`, less
  the local state an operation of its own reads: wiki.restricted). The tree is made from
  that cut graph, so no hash it sends is over a fact the token may not read, and the trees
  are kept apart by cut: a copy is answered from, and walks, only trees made for the cut it
  reads.

  **Made from the present, kept in memory.** A tree is made from the snapshot the server
  serves (the store's present, as wiki.graph.present writes it) the first time a copy asks
  after it changed — under a second on this knowledge base — and kept with the last few
  made before it for the same cut, a leaf the same shared between them. Nothing of it is
  written: it is cheap beside what it is made of, and made again after a restart. A copy
  whose tree is among those kept is sent the difference in one answer (the fast path);
  another walks down the newest."
  (:require [clojure.data.json :as json]
            [co.fwoar.moldable.merkle :as merkle]
            [co.fwoar.moldable.sync :as sync]))

(def ^:private kept-trees
  "How many trees are kept for each cut: the newest and those made before it."
  8)

(defonce ^:private trees (atom {})) ; cut -> [made …], newest first

(defn- made-of
  "What is kept of `snapshot` ({:db :built :stats :schema :present}): its tree (sharing
  leaves with `like`'s), its schemas and their hash, its commit."
  [snapshot like]
  (let [meta (sync/meta-data snapshot)]
    {:built     (:built snapshot)
     :tree      (merkle/tree (:db snapshot) (:tree like))
     :meta      meta
     :meta-hash (sync/meta-hash meta)
     :commit    (get (:present snapshot) "head")
     :stats     (:stats snapshot)
     :whole     (delay (json/write-str (sync/snapshot-data snapshot) :escape-unicode false :escape-slash false))}))

(defn present
  "The tree of `snapshot` for `cut` (what of the graph its reader may not read: a set of
  operations), made where it is not kept -> [made earlier]: `earlier` the trees kept
  before it, newest first."
  [cut snapshot]
  (locking trees
    (let [all (get @trees cut)]
      (if-let [m (some #(when (= (:built snapshot) (:built %)) %) all)]
        [m (remove #(identical? m %) all)]
        (let [m (made-of snapshot (first all))]
          (swap! trees assoc cut (vec (take kept-trees (cons m all))))
          [m all])))))

(defn answer
  "GET /api/sync for a reader of `cut`, reading `snapshot`, asking `asked` ({:root :meta
  :commit :chunking :whole}) -> a ring response."
  [cut snapshot asked]
  (let [[now earlier] (present cut snapshot)
        {:keys [sync body mark]} (sync/answer now (map :tree earlier) asked)
        headers {"Content-Type" "application/json; charset=utf-8" "Cache-Control" "no-store"
                 "Graph-Sync" sync "Graph-Mark" mark}]
    {:status 200 :headers headers :body (if (= "whole" sync) @(:whole now) body)}))

(defn nodes
  "POST /api/sync-nodes for a reader of `cut`: the nodes asked for, of the tree kept for
  that cut whose root the body names -> a ring response."
  [cut body]
  (let [root (str (get body "root"))
        tree (some #(when (= root (:root (:tree %))) (:tree %)) (get @trees cut))
        {:keys [status body]} (sync/nodes tree body)]
    {:status status :headers {"Content-Type" "application/json; charset=utf-8" "Cache-Control" "no-store"} :body body}))

(defn forget!
  "Let every tree go (a test's, or a server's whose graph was remade)."
  []
  (reset! trees {}))
