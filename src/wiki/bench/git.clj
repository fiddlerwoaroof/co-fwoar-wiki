(ns wiki.bench.git
  "The benchmark's reading of history (wiki.bench): git, asked from the knowledge base's
  root, and the cut — the commit that ends the history a session may read. Whoever
  builds tasks and scorers reads only the cut's ancestors; the history after it is held
  out for the judge, so every commit named here is checked against the cut before
  anything is read of it (`within!`)."
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [wiki.namespaces :as nss]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn run
  "git ARGS in `dir` -> {:exit :out :err}; never throws on a non-zero exit."
  [dir & args]
  (apply sh/sh "git" "--no-optional-locks" (concat args [:dir (str dir)])))

(defn out
  "git ARGS at the root -> its output, or a failure naming the command."
  [& args]
  (let [{:keys [exit out err]} (apply run nss/*root* args)]
    (when-not (zero? exit) (fail "git " (str/join " " args) ": " (str/trim (str err))))
    out))

(defn lines [& args] (vec (remove str/blank? (str/split-lines (apply out args)))))

(defn ok? [& args] (zero? (:exit (apply run nss/*root* args))))

(defn full "A revision's full hash, or nil." [rev]
  (let [{:keys [exit out]} (run nss/*root* "rev-parse" "-q" "--verify" (str rev "^{commit}"))]
    (when (zero? exit) (str/trim out))))

(defn cut
  "The newest commit of `tip`'s first-parent line committed on or before the day `until`
  (YYYY-MM-DD, in the commit's own offset): the last commit a working session may read."
  [tip until]
  (or (some (fn [l] (let [[h day] (str/split l #" ")] (when (<= (compare day until) 0) h)))
            (lines "log" "--first-parent" "--format=%H %cs" (str tip)))
      (fail "no commit of " tip "'s first-parent line is dated " until " or earlier")))

(defn ancestor? [a b] (ok? "merge-base" "--is-ancestor" (str a) (str b)))

(defn within!
  "`commit`, if it is the cut or an ancestor of it; else a failure: the history after the
  cut is not read."
  [cut commit]
  (if (ancestor? commit cut) commit (fail "commit " commit " is after the cut " cut ": held out, not read")))

(defn show
  "A file's text at a commit, or nil where the commit has none."
  [commit path]
  (let [{:keys [exit out]} (run nss/*root* "show" (str commit ":" path))]
    (when (zero? exit) out)))

(defn tree
  "The paths under `dir` at `commit` (recursive)."
  [commit dir]
  (let [{:keys [exit out]} (run nss/*root* "ls-tree" "-r" "--name-only" (str commit) "--" dir)]
    (if (zero? exit) (vec (remove str/blank? (str/split-lines out))) [])))

(defn changes
  "What differs from commit `a` to commit `b` -> [[status path]] (A, M, D; a rename is a
  deletion and an addition)."
  [a b & paths]
  (vec (for [l (apply lines "diff" "--name-status" "--no-renames" (str a) (str b) "--" paths)
             :let [[s p] (str/split l #"\t" 2)]]
         [s p])))

(defn parent "A commit's first parent, or nil for a root." [commit] (full (str commit "^")))

(defn info "A commit's {:hash :day :subject}." [commit]
  (let [[h d s] (str/split (str/trim-newline (out "show" "-s" "--format=%H%x09%cs%x09%s" (str commit))) #"\t" 3)]
    {:hash h :day d :subject s}))
