(ns wiki.ask-runs
  "Ask runs: each question put to the wiki's Query operation (wiki.ask) — from the
  viewer's Ask box, `wiki ask` or the MCP tool `ask_wiki` — recorded with its answer
  and its tool calls, as local state beside the ingest queue (facts#10c781c7).

  A run is one file, .wiki-ingest/asks/<id>.json, written whole when the run ends
  (`record`): {id question model via mode at ms status answer error seeds tool_calls},
  each tool call {id name arguments chars preview ms}. Nothing of the request's
  authority is in it — no token, no key, no server's address: the model is named
  as the run's meta event names it. The directory is gitignored: a run is never
  committed. Every run is kept (they are small); removing a file forgets one.

  The pipeline loads the runs (`graph-items`), so a run and each of its tool calls
  are objects of the graph — types ask-run and tool-call — laid over every reading
  as the ingest queue's requests are, and named in the snapshot's key
  (wiki.graph.present/local-state). They are read only under the `ask` operation:
  a reader whose capability may not ask is given the graph without them
  (`without`), a share never covers them (wiki.share), and a ref of theirs is a
  read only `ask` allows (wiki.server/read-authority).

  The program ships one invented run, wiki/ask-example.json, laid over with the
  rest: the example the views of a run show in a knowledge base that has asked
  nothing yet."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text])
  (:import (java.io File)
           (java.time OffsetDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def dir "Where the runs are kept: local state under the root, gitignored." ".wiki-ingest/asks")

(def kinds
  "The namespaces (and types) of what a run is in the graph: an Ask run and its tool
  calls, and a task run through the frame harness (wiki.task-runs), read under `ask` too."
  ["ask-run" "tool-call" "task-run"])

(defn ref?
  "Is `ref` a run's (an Ask run's, a task run's) or a tool call's? Such a ref is read
  only under `ask`."
  [ref]
  (let [ref (str ref)]
    (boolean (some #(str/starts-with? ref (str % ":")) kinds))))

;; ---------------------------------------------------------------- recording

(defn- now []
  (.format (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssxxx")
           (.truncatedTo (OffsetDateTime/now) ChronoUnit/SECONDS)))

(defn- run-id []
  (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 12))

(defn- ms-since [^long t0] (quot (- (System/nanoTime) t0) 1000000))

(defn- run-file ^File [id] (nss/file dir (str id ".json")))

(defn- write! [run]
  (let [f (run-file (get run "id"))]
    (.mkdirs (.getParentFile f))
    (text/spit-whole! f (str (pyjson/indented run {:indent 1}) "\n"))
    run))

(defn record
  "Record a run of the Query: -> {:emit (fn [event]) :finish! (fn [error])}. Each event
  the engine emits is passed to `emit` and noted; `finish!` (given the exception
  that ended the run, or nil) writes the run's file whole, once. `via` says where it
  was asked (ask box, command line, mcp tool)."
  [question via emit]
  (let [t0    (System/nanoTime)
        at    (now)
        state (atom {"model" nil "mode" nil "seeds" [] "calls" [] "answer" (StringBuilder.) "error" nil})
        open  (atom {}) ; tool call id -> the time it was asked
        done  (atom false)]
    {:emit
     (fn [ev]
       (case (get ev "type")
         "meta"        (swap! state assoc "model" (get ev "model") "mode" (get ev "mode")
                              "seeds" (vec (keep #(get % "ref") (get ev "candidates"))))
         "tool_call"   (do (swap! open assoc (get ev "id") (System/nanoTime))
                           (swap! state update "calls" conj
                                  (array-map "id" (str (get ev "id")) "name" (str (get ev "name"))
                                             "arguments" (let [a (get ev "arguments")] (if (map? a) a {})))))
         "tool_result" (let [id (get ev "id") t (get @open id)]
                         (swap! state update "calls"
                                (fn [calls]
                                  (let [i (last (keep-indexed (fn [i c] (when (= (str id) (get c "id")) i)) calls))]
                                    (if i
                                      (update calls i assoc "chars" (get ev "chars") "preview" (get ev "preview")
                                              "ms" (when t (ms-since t)))
                                      calls)))))
         "answer"      (.append ^StringBuilder (get @state "answer") (str (get ev "text")))
         "error"       (swap! state assoc "error" (str (get ev "message")))
         nil)
       (emit ev))
     :finish!
     (fn [^Throwable thrown]
       (when (compare-and-set! done false true)
         (let [s      @state
               answer (text/strip (str (get s "answer")))
               error  (or (get s "error") (when thrown (or (ex-message thrown) (str thrown))))]
           ;; (an array-map built whole, so the file's keys keep this order)
           (write!
            (apply array-map
                   (mapcat identity
                           (remove (fn [[_ v]] (or (nil? v) (= "" v) (= [] v)))
                                   [["id" (run-id)] ["question" (str question)] ["model" (get s "model")]
                                    ["via" (not-empty via)] ["mode" (get s "mode")] ["at" at] ["ms" (ms-since t0)]
                                    ["status" (cond error "failed" (seq answer) "answered" :else "unanswered")]
                                    ["answer" (not-empty answer)] ["error" error] ["seeds" (get s "seeds")]
                                    ["tool_calls" (mapv (fn [c] (apply array-map (mapcat identity (remove (comp nil? val) c))))
                                                        (get s "calls"))]])))))))}))

;; ---------------------------------------------------------------- reading

(defn- read-run [^File f]
  (try (let [r (json/read-str (slurp f))] (when (and (map? r) (string? (get r "id"))) r))
       (catch Exception _ nil)))

(defn example
  "The invented run the program ships (wiki/ask-example.json)."
  []
  (some-> (io/resource "wiki/ask-example.json") slurp json/read-str))

(defn runs
  "Every run recorded here, and the invented example, oldest first. With `local?` false,
  the example only: what a commit derives to holds the program's data, never the runs
  recorded here (local state, laid over the reading)."
  ([] (runs true))
  ([local?]
  (let [d (nss/file dir)]
    (->> (concat (keep identity [(example)])
                 (->> (when (and local? (.isDirectory d)) (.listFiles d))
                      (filter #(str/ends-with? (.getName ^File %) ".json"))
                      (keep read-run)))
         (sort-by (juxt #(str (get % "at" "")) #(get % "id")))
         vec))))

(def graph-attrs
  "The attributes a run has in the graph, in order."
  [":node/title" ":ask/question" ":ask/model" ":ask/via" ":ask/mode" ":ask/at" ":ask/ms" ":ask/status"
   ":ask/answer" ":ask/error" ":ask/seed" ":ask/call"])

(def call-attrs
  "The attributes a tool call has in the graph, in order."
  [":node/title" ":tool-call/name" ":tool-call/order" ":tool-call/arguments" ":tool-call/chars"
   ":tool-call/preview" ":tool-call/ms" ":tool-call/reads"])

(defn- one-line [s] (str/join " " (re-seq #"(?U)\S+" (str s))))

(defn- call-ref [run-id n] (format "tool-call:%s/%03d" run-id (long n)))

(defn- lookup [ref] [":node/ref" ref])

(defn- read-ref
  "The ref a read_page call read, as the engine's tools take it (brackets dropped)."
  [call]
  (when (= "read_page" (get call "name"))
    (some-> (get-in call ["arguments" "ref"]) str (str/replace #"^\[\[|\]\]$" "") text/strip not-empty)))

(defn graph-items
  "Every run, and each of its tool calls, as entity maps in the graph's vocabulary:
  [runs calls]. A run's ref is ask-run:<id>, its title its question; a tool call's is
  tool-call:<run id>/<nnn>, in the order it was asked. The pages a run was seeded
  with and the page a read_page call read are references, kept where they are nodes.
  With `local?` false, the invented example only (`runs`)."
  ([] (graph-items true))
  ([local?]
  (let [rs (runs local?)]
    [(vec (for [r rs
                :let [id (get r "id") calls (get r "tool_calls")]]
            (into (array-map ":node/ref" (str "ask-run:" id))
                  (remove (fn [[_ v]] (or (nil? v) (= "" v) (= [] v))))
                  [[":node/title"   (text/truncate (one-line (get r "question")) 120)]
                   [":ask/question" (some-> (get r "question") str)]
                   [":ask/model"    (some-> (get r "model") str)]
                   [":ask/via"      (get r "via")]
                   [":ask/mode"     (get r "mode")]
                   [":ask/at"       (get r "at")]
                   [":ask/ms"       (get r "ms")]
                   [":ask/status"   (get r "status")]
                   [":ask/answer"   (get r "answer")]
                   [":ask/error"    (get r "error")]
                   [":ask/seed"     (mapv lookup (filter string? (get r "seeds")))]
                   [":ask/call"     (vec (for [n (range (count calls))] (lookup (call-ref id (inc n)))))]])))
     (vec (for [r rs
                :let [id (get r "id")]
                [n c] (map-indexed vector (get r "tool_calls"))
                :let [args (get c "arguments") page (read-ref c)]]
            (into (array-map ":node/ref" (call-ref id (inc n)))
                  (remove (fn [[_ v]] (or (nil? v) (= "" v))))
                  [[":node/title"          (str (get c "name") (when page (str " " page)))]
                   [":tool-call/name"      (some-> (get c "name") str)]
                   [":tool-call/order"     (inc n)]
                   [":tool-call/arguments" (when (seq args) (pyjson/default args))]
                   [":tool-call/chars"     (get c "chars")]
                   [":tool-call/preview"   (get c "preview")]
                   [":tool-call/ms"        (get c "ms")]
                   [":tool-call/reads"     (when page (lookup page))]])))])))

;; ---------------------------------------------------------------- the cut

(def ^:private cuts (atom {}))

(defn without
  "`snapshot` ({:db :built …}) without the runs and their tool calls, nor anything
  that points at them: the graph a reader whose capability may not ask is given.
  Made once per version of the snapshot; nil without one."
  [snapshot]
  (when snapshot
    (let [k (:built snapshot)]
      (or (get @cuts k)
          (let [db   (:db snapshot)
                gone (set (map first (d/q '[:find ?e :in $ [?ns ...] :where [?e :node/ns ?ns]] db kinds)))
                v    (if (empty? gone)
                       snapshot
                       (let [ref? (set (for [[a m] (:schema db) :when (= :db.type/ref (:db/valueType m))] a))]
                         (assoc snapshot
                                :db (d/from-datoms (remove (fn [dt] (or (gone (:e dt)) (and (ref? (:a dt)) (gone (:v dt)))))
                                                           (d/datoms db :eavt))
                                                   (:schema db))
                                :built (str (:built snapshot) " (no ask runs)"))))]
            (swap! cuts #(assoc (if (> (count %) 4) {} %) k v))
            v)))))
