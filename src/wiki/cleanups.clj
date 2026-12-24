(ns wiki.cleanups
  "What became of a world's cleanup (wiki.frame-cleanup), kept where a view can read it
  after the process that ran it has gone (ticket:d60ca528, facts#605e8b97): approving a
  plan begins its cleanup by itself, and the operator, who clicked once, is shown what
  that came to — done, or stopped and why, with Clean up again.

  A record is one file, .wiki-ingest/cleanups/<hash of the world>.json: {world status
  steps started ended pid}, status running, done, stopped (a step failed: the last
  step says why) or refused (it could not begin). It is written as cleanup begins, as
  each step ends and when it ends — by whatever runs it (the server's background job,
  `frame cleanup`, the script). A dry run writes none. The directory is local state,
  gitignored, as the task runs are; the pipeline reads it through the task runs
  (wiki.task-runs/graph-items: a run's :task-run/cleanup) and the ingest queue
  (wiki.ingest/state).

  A record that says running whose process (`pid`) is no longer alive was interrupted:
  `read-record` says it stopped, and why."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(def dir "Where the records are kept: local state under the root, gitignored." ".wiki-ingest/cleanups")

(defn- strip [world]
  (let [w (text/strip (str world))] (if (str/starts-with? w "[[") (subs w 2 (- (count w) 2)) w)))

(defn world-key "A world's ref as the record names it: frame:<…>." [world]
  (let [w (strip world)] (if (or (= "" w) (str/starts-with? w "frame:")) w (str "frame:" w))))

(defn- record-file ^File [world]
  (let [d (.digest (MessageDigest/getInstance "SHA-1") (.getBytes ^String (world-key world) StandardCharsets/UTF_8))]
    (nss/file dir (str (subs (apply str (map #(format "%02x" %) d)) 0 16) ".json"))))

(defn pid "This process's id." [] (.pid (java.lang.ProcessHandle/current)))

(defn alive?
  "Is the process `p` (an id) running — this one, or another still alive?"
  [p]
  (boolean (and (integer? p)
                (or (= p (pid))
                    (let [h (java.lang.ProcessHandle/of (long p))]
                      (and (.isPresent h) (.isAlive ^java.lang.ProcessHandle (.get h))))))))

(defn write!
  "Record where the cleanup of `world` stands: `rec` {\"status\" \"steps\" \"started\"
  \"ended\"} (the world and this process's pid added) -> the record written."
  [world rec]
  (let [rec (into (array-map "world" (world-key world))
                  (for [k ["status" "steps" "started" "ended"] :let [v (get rec k)] :when (some? v)] [k v]))
        rec (assoc rec "pid" (pid))
        f   (record-file world)]
    (.mkdirs (.getParentFile f))
    (text/spit-whole! f (str (pyjson/indented rec {:indent 1}) "\n"))
    rec))

(defn- settled
  "A record as it stands: one still running whose process has gone, stopped — its last
  step saying why."
  [rec]
  (if (and (= "running" (get rec "status")) (not (alive? (get rec "pid"))))
    (-> rec
        (assoc "status" "stopped")
        (update "steps" (fnil conj [])
                (array-map "n" 0 "name" "interrupted" "status" "fail"
                           "said" "the process running it stopped before it ended")))
    rec))

(defn read-record
  "The cleanup of `world` as last recorded, settled (`settled`), or nil where none ran."
  [world]
  (let [f (record-file world)]
    (when (.isFile f)
      (try (let [r (json/read-str (slurp f))] (when (map? r) (settled r)))
           (catch Exception _ nil)))))

(defn why
  "What a cleanup that did not end done came to, in a line: where it stopped and what
  that step said -> text, or nil for one running or done."
  [rec]
  (when (#{"stopped" "refused"} (get rec "status"))
    (let [{:strs [name said]} (peek (vec (get rec "steps")))]
      (str (if (= "refused" (get rec "status")) "cleanup could not begin" (str "cleanup stopped at " (or name "a step")))
           (when (seq (str said)) (str ": " said))))))
