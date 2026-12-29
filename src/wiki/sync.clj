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
            [clojure.string :as str]
            [co.fwoar.moldable.merkle :as merkle]
            [co.fwoar.moldable.sync :as sync]
            [co.fwoar.moldable.trace :as trace]))

(def ^:private kept-trees
  "How many trees are kept for each cut: the newest and those made before it."
  8)

(defn- keeping
  "Of what was made for a cut, newest first, what is kept: the newest of each tree, of
  the last `kept-trees` trees. A graph built again with nothing changed makes no other
  tree, and takes no other's place (spec/sync, CatchUp: Keeping)."
  [made]
  (->> made
       (reduce (fn [[roots kept] m]
                 (let [root (:root (:tree m))]
                   (if (roots root) [roots kept] [(conj roots root) (conj kept m)])))
               [#{} []])
       second
       (take kept-trees)
       vec))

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
          (swap! trees assoc cut (keeping (cons m all)))
          [m all])))))

(defn- kept-roots
  "The roots of the trees kept for `cut` now, newest first (for the trace)."
  [cut]
  (vec (distinct (map (comp :root :tree) (get @trees cut)))))

(defn answer
  "GET /api/sync for a reader of `cut`, reading `snapshot`, asking `asked` ({:root :meta
  :commit :chunking :whole}) -> a ring response."
  [cut snapshot asked]
  (let [[now earlier] (present cut snapshot)
        {:keys [sync body mark]} (sync/answer now (map :tree earlier) asked)
        headers {"Content-Type" "application/json; charset=utf-8" "Cache-Control" "no-store"
                 "Graph-Sync" sync "Graph-Mark" mark}]
    ;; (spec/sync, CatchUp: the request's root is none where the whole is asked for, or
    ;; the copy chunks another way)
    (trace/emit! {:act "ServeAsk" :cut (str/join "+" cut)
                  :from (when (and (not (:whole asked)) (= merkle/chunking (:chunking asked))) (:root asked))
                  :from-meta (:meta asked)
                  :reply sync :root (:root (:tree now)) :meta (:meta-hash now) :kept (kept-roots cut)})
    {:status 200 :headers headers :body (if (= "whole" sync) @(:whole now) body)}))

(defn nodes
  "POST /api/sync-nodes for a reader of `cut`: the nodes asked for, of the tree kept for
  that cut whose root the body names -> a ring response."
  [cut body]
  (let [root (str (get body "root"))
        tree (some #(when (= root (:root (:tree %))) (:tree %)) (get @trees cut))
        {:keys [status body]} (sync/nodes tree body)]
    (trace/emit! {:act "ServeWant" :cut (str/join "+" cut) :root root
                  :reply (case (int status) 200 "nodes" 409 "gone" (str status))})
    {:status status :headers {"Content-Type" "application/json; charset=utf-8" "Cache-Control" "no-store"} :body body}))

(defn forget!
  "Let every tree go (a test's, or a server's whose graph was remade)."
  []
  (trace/emit! {:act "Forget"})
  (reset! trees {}))
