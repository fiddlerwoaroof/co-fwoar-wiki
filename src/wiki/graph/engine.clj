(ns wiki.graph.engine
  "Which engine holds the graph on the JVM: the one switch, GRAPH_STORE (wiki page
  graph-store, \"One switch\"; ticket:df7bc9d9, facts#dc62f59f, facts#f39c8e0f).

    GRAPH_STORE=datahike     the checkout's Datahike store (wiki.graph.branches): its
                             value at the checkout's commit, with the rest of the checkout
                             laid over, is the present the server serves; the same store
                             is read for the past (wiki.graph.temporal). Commits are
                             applied to it (wiki.graph.present/ensure!). A clone with no
                             store yet folds the graph from the files until one is made
                             (build-index --make).
    GRAPH_STORE=datascript   no store: the present is folded from the files and kept in
                             graph/db.json, read into datascript in memory; the past is
                             refused.

  Unset, it is datahike where Datahike is on the classpath (this repository's deps.edn
  names it; the program's own library does not), else datascript. Any other value is
  refused (`check!`, which the entry points call). Read when asked, from wiki.env, so a
  REPL's `(env! {\"GRAPH_STORE\" …})` or `(load-env!)` takes effect at the next reading."
  (:require [clojure.java.io :as io]
            [wiki.env :as env]))

(def engines "The values GRAPH_STORE may have." {"datahike" :datahike "datascript" :datascript})

(defn datahike-loadable?
  "Is Datahike on the classpath?"
  []
  (boolean (io/resource "datahike/api.cljc")))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn engine
  "The engine GRAPH_STORE names, :datahike or :datascript (see the namespace). Throws on a
  value that names neither, and on datahike where Datahike is not on the classpath."
  []
  (if-let [v (env/get "GRAPH_STORE")]
    (let [e (or (engines v)
                (fail "GRAPH_STORE is " (pr-str v) ": it is datahike or datascript"))]
      (when (and (= :datahike e) (not (datahike-loadable?)))
        (fail "GRAPH_STORE is datahike, and Datahike is not on the classpath (this repository's "
              "deps.edn names it; elsewhere add org.replikativ/datahike, or say GRAPH_STORE=datascript)"))
      e)
    (if (datahike-loadable?) :datahike :datascript)))

(defn datahike?
  "Is the graph the checkout's Datahike store's (GRAPH_STORE=datahike, or unset where
  Datahike is on the classpath)?"
  []
  (= :datahike (engine)))

(defn check!
  "What an entry point calls once the environment is known: nil where GRAPH_STORE is good,
  else the message saying why not."
  []
  (try (engine) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(defn named
  "The engine's name, as GRAPH_STORE writes it."
  []
  (name (engine)))
