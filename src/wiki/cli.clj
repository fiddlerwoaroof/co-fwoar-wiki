(ns wiki.cli
  "Declarative specs for `wiki <command>`, deterministic usage/help text, and one
  parser that turns argv into validated options, subcommands and positionals.

  Every command registered through `wiki.plugin/command!` may declare:
    :doc          one-line summary of the command
    :usage        optional synopsis override for multi-form grammars
    :options      [{:long \"--limit\" :short \"-n\" :arg \"N\" :type :long
                    :default 50 :repeat true :key :limit :doc \"...\"} ...]
    :positionals  [{:name \"REF\" :required true :repeat false :doc \"...\"} ...]
    :subcommands  [[\"list\" {:default? true :doc \"...\" :options [...] :positionals [...]}] ...]

  Legacy `:args` strings are still supported so older plugins keep working and
  still answer `--help` / `-h`."
  (:require [clojure.string :as str]))

(defn fail
  "Throw an expected CLI error carrying exit code 2 (or `code`)."
  ([msg] (fail 2 msg))
  ([code & parts]
   (throw (ex-info (apply str parts) {:wiki/error true :exit code}))))

(defn structured?
  "Does `spec` declare structured CLI metadata (:options, :positionals, or
  :subcommands) rather than only a legacy :args string?"
  [spec]
  (or (contains? spec :options)
      (contains? spec :positionals)
      (contains? spec :subcommands)))

(defn help-requested?
  "Is --help or -h present in `args` before any `--` end-of-options marker?"
  [args]
  (boolean
   (some #{"--help" "-h"}
         (take-while #(not= "--" %) args))))

(defn- opt-key [opt]
  (or (:key opt) (:long opt) (:short opt)))

(defn- opt-names [opt]
  (remove nil? [(:short opt) (:long opt)]))

(defn- opt-synopsis [{:keys [long short arg]}]
  (let [flag (or long short)]
    (if arg (str "[" flag " " arg "]") (str "[" flag "]"))))

(defn- pos-synopsis [{:keys [name required repeat]}]
  (cond
    (and required repeat) (str name "...")
    repeat                (str "[" name "...]")
    required              name
    :else                 (str "[" name "]")))

(defn- unit-synopsis
  "Build a synopsis string for a single command or subcommand node."
  [{:keys [usage options positionals subcommands]}]
  (cond
    usage usage
    (seq subcommands)
    (let [parts (for [[sub sub-spec] subcommands
                      :let [inner (str/trim (unit-synopsis sub-spec))
                            full  (cond-> sub (seq inner) (str " " inner))]]
                  (if (:default? sub-spec) (str "[" full "]") full))]
      (str/join " | " parts))
    :else
    (str/join " "
              (concat (map pos-synopsis positionals)
                      (map opt-synopsis options)))))

(defn args-synopsis
  "One-line argument synopsis for command listings (`wiki` / `wiki --help`)."
  [spec]
  (or (:usage spec)
      (when (structured? spec) (unit-synopsis spec))
      (:args spec)
      ""))

(defn- subcommand-entry [spec name]
  (first (filter #(= name (first %)) (:subcommands spec))))

(defn- format-options-section [options]
  (when (seq options)
    (let [rows (for [o options
                     :let [flags (str/join ", " (opt-names o))
                           lhs   (cond-> flags (:arg o) (str " " (:arg o)))]]
                 [lhs (or (:doc o) "") (when (contains? o :default) (str "(default: " (:default o) ")"))])
          width (apply max (map (comp count first) rows))]
      (apply str
             "\noptions:\n"
             (for [[lhs doc dflt] rows
                   :let [desc (str/trim (str doc (when dflt (str (when (seq doc) " ") dflt))))]]
               (if (seq desc)
                 (format (str "  %-" (+ width 2) "s%s\n") lhs desc)
                 (str "  " lhs "\n")))))))

(defn- format-positionals-section [positionals]
  (when (some #(seq (:doc %)) positionals)
    (let [width (apply max (map #(count (str (:name %))) positionals))]
      (apply str
             "\narguments:\n"
             (for [{:keys [name doc]} positionals :when (seq doc)]
               (format (str "  %-" (+ width 2) "s%s\n") name doc))))))

(defn- format-subcommands-section [subcommands]
  (when (seq subcommands)
    (let [width (apply max (map (comp count first) subcommands))]
      (apply str
             "\nsubcommands:\n"
             (for [[sub {:keys [doc default?]}] subcommands
                   :let [desc (str/trim (str (or doc "") (when default? " (default)")))]]
               (if (seq desc)
                 (format (str "  %-" (+ width 2) "s%s\n") sub desc)
                 (str "  " sub "\n")))))))

(defn command-help
  "Deterministic help text generated from `spec` (and optional `args` naming a
  subcommand)."
  ([cmd-name spec] (command-help cmd-name spec nil))
  ([cmd-name spec args]
   (let [sub-token (first (take-while #(not= "--" %) args))
         [sub-name sub-spec] (when sub-token (subcommand-entry spec sub-token))]
     (if sub-spec
       (let [syn  (str/trim (unit-synopsis sub-spec))
             head (str "usage: wiki " cmd-name " " sub-name (when (seq syn) (str " " syn)) "\n")
             doc  (when (seq (:doc sub-spec)) (str "\n" (:doc sub-spec) "\n"))]
         (str head
              doc
              (format-positionals-section (:positionals sub-spec))
              (format-options-section (:options sub-spec))))
       (let [syn  (str/trim (args-synopsis spec))
             head (str "usage: wiki " cmd-name (when (seq syn) (str " " syn)) "\n")
             doc  (when (seq (:doc spec)) (str "\n" (:doc spec) "\n"))]
         (str head
              doc
              (format-subcommands-section (:subcommands spec))
              (format-positionals-section (:positionals spec))
              (format-options-section (:options spec))))))))

(defn- coerce-value [flag opt raw usage-fn]
  (let [t (or (:type opt) (if (:arg opt) :string :flag))]
    (case t
      (:flag :string) raw
      :long   (or (parse-long (str raw))
                  (fail (str flag " expects an integer, got " (pr-str raw) "\n" (usage-fn))))
      :double (or (parse-double (str raw))
                  (fail (str flag " expects a number, got " (pr-str raw) "\n" (usage-fn))))
      raw)))

(defn- option-token?
  "True if `s` looks like a CLI option flag rather than stdin `\"-\"` or a
  negative number (`-5`, `-0.5`)."
  [s]
  (and (string? s)
       (str/starts-with? s "-")
       (not= s "-")
       (not (re-matches #"-(\d+(\.\d+)?|\.\d+)" s))))

(defn- parse-unit
  "Parse `args` against one command or subcommand spec."
  [unit args usage-fn]
  (let [options     (:options unit)
        positionals (:positionals unit)
        by-flag     (into {}
                          (for [o options
                                f (opt-names o)]
                            [f o]))
        defaults    (into {}
                          (for [o options
                                :when (contains? o :default)]
                            [(opt-key o) (:default o)]))
        [pos opts]
        (loop [xs (seq args) pos [] opts defaults]
          (if-not xs
            [pos opts]
            (let [a    (first xs)
                  more (next xs)]
              (if (= "--" a)
                [(into pos more) opts]
                (let [eq    (when (str/starts-with? a "--") (str/index-of a "="))
                      flag  (if eq (subs a 0 eq) a)
                      inline (when eq (subs a (inc eq)))
                      opt   (by-flag flag)]
                  (cond
                    opt
                    (let [k     (opt-key opt)
                          flag? (and (nil? (:arg opt)) (= :flag (or (:type opt) :flag)))]
                      (if flag?
                        (do (when (some? inline)
                              (fail (str flag " takes no value\n" (usage-fn))))
                            (recur more pos (assoc opts k true)))
                        (let [raw (if (some? inline)
                                    inline
                                    (or (first more)
                                        (fail (str flag " needs a value\n" (usage-fn)))))
                              val (coerce-value flag opt raw usage-fn)
                              rest-xs (if (some? inline) more (next more))]
                          (recur rest-xs
                                 pos
                                 (if (:repeat opt)
                                   (update opts k (fnil conj []) val)
                                   (assoc opts k val))))))

                    (option-token? a)
                    (fail (str "unknown option " flag "\n" (usage-fn)))

                    :else
                    (recur more (conj pos a) opts)))))))
        min-pos (count (filter :required positionals))
        max-pos (cond
                  (some :repeat positionals) nil
                  (contains? unit :positionals) (count positionals)
                  :else nil)]
    (when (< (count pos) min-pos)
      (let [missing (:name (nth positionals (count pos) {:name "argument"}))]
        (fail (str "missing " missing "\n" (usage-fn)))))
    (when (and (some? max-pos) (> (count pos) max-pos))
      (fail (str "unexpected argument " (nth pos max-pos) "\n" (usage-fn))))
    {:pos pos :opts opts}))

(defn parse
  "Parse `args` according to `spec` for command `cmd-name` -> {:sub :pos :opts}.
  Refuses unknown options and bad positional/value types with exit code 2."
  [cmd-name spec args]
  (let [subs (:subcommands spec)]
    (if (seq subs)
      (let [first-arg (first args)
            matched   (when first-arg (subcommand-entry spec first-arg))
            default   (first (filter #(:default? (second %)) subs))]
        (cond
          matched
          (let [[sub-name sub-spec] matched
                {:keys [pos opts]} (parse-unit sub-spec (rest args) #(command-help cmd-name spec [sub-name]))]
            {:sub sub-name :pos pos :opts opts})

          (and default (or (nil? first-arg) (option-token? first-arg)))
          (let [[sub-name sub-spec] default
                {:keys [pos opts]} (parse-unit sub-spec args #(command-help cmd-name spec [sub-name]))]
            {:sub sub-name :pos pos :opts opts})

          :else
          (fail (str (when first-arg (str "unknown subcommand " first-arg "\n"))
                     (command-help cmd-name spec)))))
      (assoc (parse-unit spec args #(command-help cmd-name spec)) :sub nil))))

(defn handle!
  "Process `--help`/`-h`, parse `args` using `spec`, and invoke `(f parsed)`."
  [cmd-name spec args f]
  (if (help-requested? args)
    (do (print (command-help cmd-name spec args))
        (flush)
        0)
    (f (parse cmd-name spec args))))
