(ns wiki.bench.debug
  "The frame harness on a bug, for the benchmark (wiki.bench): the debugging family of
  stereotypes drafted under bench/stereotypes/ (ticket:b14ee3e6), laid over a throwaway
  knowledge base made for the run, with the scripts they name working on the replay's
  workspace — the code as it was before the fix.

  Nothing here is part of the program as it runs otherwise: the scripts (code-search,
  code-read, code-history, code-run, try-fix) and the script validator fix-edit are
  registered by `register!`, which only a replay calls, with the workspace they may
  touch. A world proposes: its `fix` slot holds exact edits, try-fix tries edits on a
  copy and discards it, and the edits reach the workspace only when the replay applies
  the chosen world's `fix` (`apply-edits!`)."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [wiki.bench.replay :as replay]
            [wiki.plugin :as plugin])
  (:import (java.io File)))

(def ^:private place "The replay the scripts work in: {:home :ws}." (atom nil))

(defn- ws ^File [] (or (:ws @place) (throw (ex-info "no replay is under way: the debugging scripts work only in one" {:wiki/error true}))))

(defn- inside ^File [path]
  (let [root (.getCanonicalFile (ws)) f (.getCanonicalFile (io/file root (str path)))]
    (when-not (or (= f root) (str/starts-with? (.getPath f) (str (.getPath root) File/separator)))
      (throw (ex-info (str "outside the code: " path) {:wiki/error true})))
    f))

(defn- as-edits [x]
  (let [x (if (string? x) (try (json/read-str x) (catch Exception _ nil)) x)]
    (if (map? x) [x] (vec (filter map? x)))))

(defn edit-fault
  "Why the edit {path old new} does not apply in `dir`, or nil: a new file (old empty)
  must not exist; otherwise old must occur exactly once."
  [^File dir {:strs [path old]}]
  (let [f (io/file dir (str path))]
    (cond (str/blank? (str path)) "an edit names no path"
          (str/starts-with? (str path) "raw/") (str path ": raw/ is never changed")
          (str/blank? (str old)) (when (.exists f) (str path " exists: give the passage it replaces as old"))
          (not (.isFile f)) (str "no file " path)
          :else (let [n (count (str/split (str (slurp f) "\u0000") (re-pattern (java.util.regex.Pattern/quote (str old))) -1))]
                  (when (not= 2 n) (str "old occurs " (dec n) " times in " path ", not once"))))))

(defn apply-edits!
  "Apply edits to the tree at `dir` -> [{\"path\" \"applied\" true|false \"why\"}]."
  [^File dir edits]
  (vec (for [{:strs [path old new] :as e} (as-edits edits)]
         (if-let [why (edit-fault dir e)]
           {"path" path "applied" false "why" why}
           (let [f (io/file dir (str path))]
             (io/make-parents f)
             (spit f (if (str/blank? (str old)) (str new)
                         (str/replace-first (slurp f) (str old) (java.util.regex.Matcher/quoteReplacement (str new)))))
             {"path" path "applied" true})))))

(defn- run-in [dir command seconds]
  (let [{:keys [exit out]} (replay/shell (:home @place) dir (str command) {:seconds seconds :limit 6000})]
    (str "exit " exit "\n" out)))

(defn register!
  "Register the debugging scripts for the replay whose workspace is `ws` (made from the
  knowledge base at `home`, which they never read)."
  [home workspace]
  (reset! place {:home home :ws (io/file workspace)})
  (plugin/script! "code-search"
    {:doc "Search the code for a regular expression (ripgrep), optionally under one path. Answers with the matching lines, file and line number first (the first 150)."
     :args [{:name "pattern" :doc "the regular expression"} {:name "path" :doc "a directory or file to search under" :required? false}]
     :run (fn [{:strs [pattern path]}]
            (:out (replay/shell (:home @place) (ws)
                                (str "rg -n --max-columns 240 -e " (pr-str (str pattern)) " "
                                     (when (seq (str path)) (pr-str (.getPath (inside path)))) " | head -150")
                                {:seconds 60})))})
  (plugin/script! "code-read"
    {:doc "Read a file of the code, with line numbers: 250 lines from the line given (from 1)."
     :args [{:name "path" :doc "the file, relative to the repository's root"} {:name "from" :doc "the first line to show (default 1)" :required? false}]
     :run (fn [{:strs [path from]}]
            (let [f (inside path)]
              (if-not (.isFile f) (str "no such file: " path)
                      (let [lines (str/split-lines (slurp f)) o (max 1 (or (some-> from str parse-long) 1))]
                        (str (str/join "\n" (map-indexed (fn [i l] (str (+ o i) "  " l)) (take 250 (drop (dec o) lines))))
                             "\n(" (count lines) " lines in all)")))))})
  (plugin/script! "code-history"
    {:doc "Read the code's history with git: kind log (the last 25 changes to a path), show (one commit's message and diff, for a path if given) or blame (who last changed each of 60 lines of a path, from a line)."
     :args [{:name "kind" :doc "log, show or blame"} {:name "path" :doc "the file or directory" :required? false}
            {:name "commit" :doc "for show: the commit" :required? false} {:name "from" :doc "for blame: the first line" :required? false}]
     :run (fn [{:strs [kind path commit from]}]
            (let [p (when (seq (str path)) (.getPath (inside path)))
                  o (max 1 (or (some-> from str parse-long) 1))
                  args (case (str kind)
                         "log" (concat ["log" "-25" "--format=%h %cs %s"] (when p ["--" p]))
                         "show" (concat ["show" "--stat" "-p" "--format=%h %cs %s%n%b" (str commit)] (when p ["--" p]))
                         "blame" ["blame" "-s" "-L" (str o "," (+ o 59)) "--" (str p)]
                         nil)]
              (if-not args "kind is log, show or blame"
                      (let [{:keys [out err]} (apply sh/sh "git" (concat args [:dir (str (ws))]))
                            t (str out err)]
                        (if (> (count t) 9000) (str (subs t 0 9000) "\n… (cut)") t)))))})
  (plugin/script! "code-run"
    {:doc "Run a shell command at the root of the code as it is (no network; five minutes at most). Answers with its exit code and output, cut if long. It changes nothing for good only if the command does not: to run with edits, use try-fix."
     :args [{:name "command" :doc "the shell command"}]
     :run (fn [{:strs [command]}] (run-in (ws) command 300))})
  (plugin/script! "try-fix"
    {:doc "Try edits without making them: a copy of the code is made, the edits applied to it, the command run there (five minutes at most), and the copy thrown away. Answers with which edits applied, the command's exit code and its output."
     :args [{:name "edits" :doc "the edits, a JSON list of {\"path\", \"old\", \"new\"} (old empty to add a file)"} {:name "command" :doc "the shell command to run in the copy"}]
     :run (fn [{:strs [edits command]}]
            (let [copy (io/file (.getParentFile (ws)) (str "try-" (System/nanoTime)))]
              (try
                (sh/sh "git" "worktree" "add" "-q" "--detach" (str copy) "HEAD" :dir (str (ws))
                       :env (assoc (into {} (System/getenv)) "GIT_LFS_SKIP_SMUDGE" "1"))
                (let [applied (apply-edits! copy edits)]
                  (str "edits: " (json/write-str applied) "\n"
                       (if (every? #(get % "applied") applied) (run-in copy command 300)
                           "not run: an edit did not apply")))
                (finally (sh/sh "git" "worktree" "remove" "--force" (str copy) :dir (str (ws)))))))})
  (plugin/script! "fix-edit"
    {:doc "Check one edit of a fix against the code: its file exists and its old text occurs there exactly once (or, for a new file, the file does not exist)."
     :args [{:name "path" :doc "the file"} {:name "old" :doc "the passage replaced" :required? false} {:name "new" :doc "what replaces it" :required? false}]
     :run (fn [e] (or (edit-fault (ws) e) "the edit applies"))
     :violations (fn [e] (if-let [why (edit-fault (ws) e)] [why] []))}))

(defn stereotypes
  "The drafts of the debugging family at `home`, the prototype first."
  [home]
  (sort-by #(if (get % "prototype") 1 0)
           (for [^File f (sort (.listFiles (io/file home "bench" "stereotypes"))) :when (str/ends-with? (.getName f) ".json")]
             (dissoc (json/read-str (slurp f)) "_comment"))))

(defn- wiki! [root & args]
  (let [out (java.io.StringWriter.)
        exit (binding [*out* out *err* out]
               (try ((requiring-resolve 'wiki.main/run) (into ["--root" (str root)] args))
                    (catch clojure.lang.ExceptionInfo e
                      (when (:bench/budget (ex-data e)) (throw e))
                      (println "failed:" (ex-message e)) 1)
                    (catch Exception e (println "failed:" (str e)) 1)))]
    {:exit exit :out (str out)}))

(defn harness-bug
  "The frame harness on a bug: a new knowledge base beside the workspace holding the
  debugging stereotypes, the entry phase run on the ticket's words (`frames` frames
  tried, 1 unless told), and the chosen world's `fix` applied to the workspace.
  -> {:status :steps :kb}."
  [{:keys [home ws model text frames max-steps]}]
  (let [kb (io/file (.getParentFile (io/file ws)) "kb")
        steps (atom [])
        step! (fn [& args] (let [r (apply wiki! kb args)] (swap! steps conj (assoc r :command (vec args))) r))
        tx-of (requiring-resolve 'wiki.frame/stereotype-tx)
        status
        (try
          (.mkdirs kb)
          (step! "init")
          (doseq [p ["models.json" "graph/schema.json" "graph/types.json"]]
            (io/make-parents (io/file kb p)) (io/copy (io/file home p) (io/file kb p)))
          (spit (io/file kb "graph" "llm" "9000-bench-debugging-family.json")
                (json/write-str (conj (vec (mapcat #(tx-of % nil) (stereotypes home)))
                                      {":db/id" "datomic.tx" ":tx/label" "the benchmark's kit: the debugging family, drafted"
                                       ":tx/date" (subs (str (java.time.Instant/now)) 0 10)})
                                :escape-slash false))
          (register! home ws)
          ;; (the snapshot is made after the kit is there: a file added later is not seen as a change)
          (.delete (io/file kb "graph" "db.json"))
          (step! "build-index" "--quiet")
          (let [r (step! "frame" "orchestrate" text "--model" model "--frames" (str (or frames 1))
                         "--max-steps" (str (or max-steps 12)))
                world (last (re-seq #"frame:task-([0-9a-f]+)/([A-Za-z0-9_.-]+)" (:out r)))]
            (cond (not (zero? (:exit r))) "entry failed"
                  (nil? world) "entry chose no world"
                  :else
                  (let [[_ task stem] world
                        rec (json/read-str (slurp (io/file kb "scratch" "frames" "tasks" task (str stem ".json"))))
                        fix (some #(when (= "fix" (get % "slot")) (get % "value")) (get rec "fills"))
                        applied (apply-edits! (io/file ws) fix)]
                    (swap! steps conj {:command ["apply the world's fix to the workspace"] :exit 0 :out (json/write-str applied)})
                    (cond (empty? applied) "the world proposed no fix"
                          (every? #(get % "applied") applied) "finished"
                          :else "a proposed edit did not apply"))))
          (catch clojure.lang.ExceptionInfo e
            (if (:bench/budget (ex-data e)) (str "budget: " (:bench/budget (ex-data e))) (throw e))))]
    {:status status :steps @steps :kb kb}))
