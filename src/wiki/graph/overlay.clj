(ns wiki.graph.overlay
  "What is not committed, seen without being transacted: a store's value with the rest of
  this checkout laid over it (wiki page graph-store).

  The store holds commits only. What a checkout has besides — entries of the line the store
  has not applied yet, transaction files written and not committed, pages edited and not
  committed — is laid over the value that is read (`db-with`), by the same code that would
  transact it: the ledger for graph/llm, the page-derived layer's difference for the files.
  Nothing is written, so the history is only ever of commits, and the value laid over is
  thrown away with the reading.

  **Its numbers are provisional.** An entity or a transaction the overlay makes is numbered
  after the store's last; when the work is committed and applied it may be numbered otherwise.
  Only what the store itself holds (`provisional?` false) is to be kept by a client."
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.db.schema :as schema]
            [wiki.graph.layer :as layer]
            [wiki.graph.ledger :as ledger]
            [wiki.graph.pipeline :as pipeline]
            [wiki.namespaces :as nss])
  (:import (java.security MessageDigest)
           (java.time OffsetDateTime ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def working-tree "The commit named by what the overlay lays over a store." "working-tree")

;; A connection that writes nothing: what the ledger and the layer transact is laid over
;; the value it began with. Where asked (`laid`'s `keep?`), what was laid is kept, in order
;; (`said`): laid again over the same value it makes the same one (`again`).
(deftype Laid [state said]
  clojure.lang.IDeref
  (deref [_] @state)
  co.fwoar.moldable.db.Connection
  (-transact! [_ tx-data]
    (let [before @state
          [after ops] (if said (d/with-worked before tx-data) [(d/db-with before tx-data) nil])
          tx     (:max-tx after)]
      (reset! state after)
      (when said (swap! said conj [:tx (vec ops)]))
      {:db-before before
       :db-after  after
       ;; (what it asserted; read only where someone asks)
       :tx-data   (if (= tx (:max-tx before)) () (filter #(= tx (:tx %)) (d/datoms after :eavt)))}))
  ;; (a schema edited and not committed, or not applied yet: wiki.graph.migrate)
  co.fwoar.moldable.db.schema.SchemaChange
  (-transact-schema! [_ schema tx-data]
    (let [before @state
          after  (schema/with before schema tx-data)
          tx     (:max-tx after)]
      (reset! state after)
      (when said (swap! said conj [:schema schema (vec tx-data)]))
      {:db-before before
       :db-after  after
       :tx-data   (if (= tx (:max-tx before)) () (filter #(= tx (:tx %)) (d/datoms after :eavt)))})))

(defn laid
  "A connection over `db` that writes nothing; with `keep?`, one that keeps what it was given
  (`said`)."
  ([db] (laid db false))
  ([db keep?] (Laid. (atom db) (when keep? (atom [])))))

(defn said "What a connection made by `laid` with `keep?` was given, in order." [^Laid conn] (some-> (.-said conn) deref))

(defn again
  "`db` with `said` (what a `laid` connection was given, `over`'s :said) laid over it once
  more: over the value it was first laid over, the same value — the same numbers — without
  deriving anything again."
  [db said]
  (reduce (fn [db [kind & args]]
            (case kind
              :tx     (d/db-with db (first args))
              :schema (schema/with db (first args) (second args))))
          db said))

(defn- git [& args]
  ;; (no optional locks: a `git status` that refreshes the index would make another
  ;; session's `git add` in the same checkout fail on index.lock)
  (let [{:keys [exit out err]} (apply sh/sh "git" "--no-optional-locks" "-c" "core.quotepath=false" (concat args [:dir (str nss/*root*)]))]
    (when-not (zero? exit) (throw (ex-info (str "git " (first args) ": " (str/trim err)) {:wiki/error true})))
    out))

(defn derived-from
  "Where the files are that the graph is derived from (wiki.graph.pipeline, the ledger):
  every namespace's directory as namespaces.json has them — the wiki, the sources, the
  federated caches … — and what has no namespace of its own (index.md is a page too)."
  []
  (vec (distinct (concat (keep :directory (nss/all))
                         ["wiki" "sources" "raw" "annotations" "facts" "log" "embeddings" "graph" "ui"
                          "namespaces.json" "index.md"]))))

(def stage
  "The stage's path: a scratch transaction outside git, laid over every reading after the
  working tree's transaction files (wiki.graph.stage)."
  "graph/stage.json")

(defn- staged?
  "Is anything staged? (an empty array is nothing)"
  []
  (let [f (nss/file stage)]
    (and (.isFile f) (not (re-matches #"(?s)\s*\[\s*\]\s*" (slurp f))))))

(defn dirty?
  "Does the working tree differ from HEAD in what the graph is derived from (a file changed,
  added or removed; ignored ones apart), or is anything staged? A file elsewhere — the
  program's own, a scratch file — is not a reason to derive the graph again."
  []
  (or (not (str/blank? (apply git "status" "--porcelain" "--" (derived-from))))
      (staged?)))

(defn- blob-hash
  "The name git gives a blob of these bytes."
  [^bytes bytes]
  (let [md (MessageDigest/getInstance "SHA-1")]
    (.update md (.getBytes (str "blob " (alength bytes) "\u0000") "UTF-8"))
    (.update md bytes)
    (apply str (map #(format "%02x" %) (.digest md)))))

(defn uncommitted
  "The transaction files of the working tree that are not what `line` last has of them,
  and the stage when anything is staged:
  {:entries [as the line's, under the commit `working-tree`] :texts {hash text}}. A file
  the working tree no longer has is not an entry: what it stated stands."
  [line]
  (let [last-of (into {} (map (juxt :file :hash)) line)
        now     (.format (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss'+00:00'")
                         (.truncatedTo (OffsetDateTime/now ZoneOffset/UTC) ChronoUnit/SECONDS))
        found   (for [file (pipeline/llm-files)
                      :let [bytes (java.nio.file.Files/readAllBytes (.toPath (nss/file file)))
                            hash  (blob-hash bytes)]
                      :when (not= hash (last-of file))]
                  [{:commit working-tree :date now :file file :hash hash} (String. bytes "UTF-8")])
        ;; the stage last, as if it were the newest file (nothing a commit has: always laid over)
        found   (cond-> (vec found)
                  (staged?) (conj (let [bytes (java.nio.file.Files/readAllBytes (.toPath (nss/file stage)))]
                                    [{:commit working-tree :date now :file stage :hash (blob-hash bytes)}
                                     (String. bytes "UTF-8")])))]
    {:entries (mapv first found)
     :texts   (into {} (map (fn [[e text]] [(:hash e) text])) found)}))

(defn over
  "`db` with the rest of this checkout laid over it: the entries of `line` it has not
  applied, the transaction files not committed, and the difference of the files as they are
  (`txs`, the pipeline's transactions of the working tree) from what it holds.
  -> {:db :entries n :asserted n :retracted n :removed n :warnings [strings] :said (what
  was laid, in order: `again`)}; :db is `db` itself where nothing differs. A store whose ledger has diverged from the line is an error,
  as it is for the ledger."
  [db {:keys [schema namespaces line txs]}]
  (let [conn (laid db true)
        {:keys [entries texts]} (uncommitted line)
        done (ledger/catch-up! conn {:schema schema :namespaces namespaces :line (into (vec line) entries) :texts texts})
        diff (layer/advance! conn {:schema schema :namespaces namespaces :txs txs :commit working-tree})
        after @conn]
    ;; (nothing transacted: the value itself. A schema not yet the store's is a transaction
    ;; too, though it may change no fact)
    {:db        (if (= (:max-tx after) (:max-tx db)) db after)
     :entries   (:applied done)
     :asserted  (:asserted diff)
     :retracted (:retracted diff)
     :removed   (:removed diff)
     :warnings  (into (vec (:warnings done)) (:warnings diff))
     :said      (said conn)}))

(defn provisional?
  "Is the entity or transaction number `n` of a value laid over `base` the overlay's own,
  and not the store's?"
  [base n]
  (let [tx0 0x20000000]
    (if (>= n tx0) (> n (:max-tx base)) (> n (:max-eid base)))))
