(ns wiki.plugin
  "Extension points, and the plugins that use them.

  The program is meant to be redistributable: what is particular to one
  knowledge base — a command that fetches from the operator's own site, a model
  provider only they use — does not belong in src/wiki/. It goes in a *plugin*:
  a file under the knowledge base, loaded when the program starts on that root
  (co.fwoar.moldable.plugin has the loader):

    <root>/plugins/<name>.clj    runs in the server
    <root>/plugins/<name>.cljs   runs in the browser (compiled to <name>.js beside it:
                                 scripts/build-plugins.sh; the page adds it as a script)
    <root>/plugins/<name>.cljc   runs in both

  A plugin is ordinary code that registers what it adds:

      (ns plugins.hello
        (:require [wiki.plugin :as plugin]))

      (plugin/command! \"hello\"
        {:args \"[NAME]\"
         :doc  \"greet\"
         :run  (fn [[name]] (println \"hello,\" (or name \"world\")) 0)})

    command!   a `wiki <name>` command: {:run (fn [args] -> exit code) :args :doc}
    script!    a script a frame may name (wiki.frame): {:run (fn [{arg value}] -> a
               description of what it did, or {:description text :outputs [ref]}
               naming what it made or found) :doc :args [{:name :doc}]}; a world
               invokes it by name and sees only that description; with
               :violations (fn [{arg value}] -> [text]) it may also be a validator's
    validator! a function a frame's validator names (kind fn): {:run (fn [context]
               -> violations) :doc}
    provider!  a model provider (co.fwoar.moldable.models/provider!):
               {:api? (fn [api-base] -> bool) :chat-stream (fn [opts on-delta]) …}.
               A models.json entry reaches it by naming it (\"provider\": \"<id>\")
               or by an api_base its :api? accepts; else the default provider speaks.
    and, in either side, a component (co.fwoar.moldable.ui/register!), and in the
    browser an effect, or something added to what is drawn (co.fwoar.moldable.plugin.api).

  **The program's own model providers are plugins too**: the framework's
  (libs/moldable/resources/plugins/) — `anthropic` (Anthropic's API by its SDK)
  and `openrouter`, each loaded when the environment the program was started
  with holds its key (ANTHROPIC_API_KEY, OPENROUTER_API_KEY:
  co.fwoar.moldable.models/activate!). They are loaded the same way, before
  the knowledge base's. The program has no other: a provider for a model
  server of the operator's own is a plugin of the knowledge base.

  A plugin has the whole classpath and no sandbox: it is the operator's code,
  as trusted as the program. Nothing the server accepts from a client writes
  under plugins/ (edits go to wiki/ and annotations/, uploads to raw/).

  A plugin may not replace a command or provider of the program's own, or of
  another plugin; loading the same plugin again replaces its own registrations.
  A plugin that fails to load is reported and skipped: the program still runs."
  (:require [co.fwoar.moldable.models :as models]
            [co.fwoar.moldable.plugin :as plug]
            [wiki.cli :as cli]
            [wiki.env :as env]
            [wiki.namespaces :as nss]))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn command!
  "Register the command `wiki <name>`: {:run (fn [args] -> exit code) :doc ...}
  plus structured CLI spec keys (:options, :positionals, :subcommands, :usage)
  or legacy :args string."
  [name {:keys [run] :as spec}]
  (when-not (and (string? name) (re-matches #"[a-z][a-z0-9-]*" name)) (fail "a command's name is lower-case words joined by hyphens: " (pr-str name)))
  (when-not (ifn? run) (fail "the command " name " has no :run function"))
  (let [spec (assoc spec :args (or (:args spec) (cli/args-synopsis spec)))]
    (plug/register! :command name spec "command")))

(defn assets!
  "Register a directory of files the viewer is served over its own — a *theme*:
  {:dir (in the knowledge base: \"plugins/my_theme\") :doc}. A file there is
  served in place of the viewer's of the same path (theme.css, which the page
  reads last), and what the viewer has no file for is served beside it (fonts/).
  What a knowledge base may not hand on with the program — typefaces licensed to
  its operator — is kept this way: in the knowledge base, never in the program."
  [name {:keys [dir] :as spec}]
  (when-not (and (string? dir) (seq dir) (not (re-find #"(^|/)\.\.(/|$)|^/" dir)))
    (fail "a theme's :dir is a directory of the knowledge base: " (pr-str dir)))
  (plug/register! :assets name spec "theme"))

(defn asset-dirs
  "The directories registered with `assets!`, the last registered first (so a
  later plugin's file is the one served)."
  []
  (vec (for [a (reverse (plug/registered :assets))] (nss/file (:dir a)))))

(defn commands "Every command: name -> {:run :args :doc :plugin}." []
  (into {} (map (juxt :id identity)) (plug/registered :command)))

(defn script!
  "Register a script a frame may name (wiki.frame): a deterministic function a world
  invokes by name and never reads. {:doc what it does, as the world is told
  :args [{:name :doc :required? (default true)}] :run (fn [{name value}] -> text, a
  description of what the invocation did; or {:description text :outputs [ref]},
  the refs of what it made or found — a source it fetched or extracted — which the
  world's record keeps and its frame says it fetched, :frame/fetched)}. A world sees
  only the doc, the arguments and the description of each invocation. With :violations (fn [{name
  value}] -> [text], empty when it holds) a frame's validator of kind script may name
  it: it is run on each item of a fill, given the item's fields by the arguments'
  names."
  [name {:keys [run args doc] :as spec}]
  (when-not (and (string? name) (re-matches #"[a-z][a-z0-9-]*" name)) (fail "a script's name is lower-case words joined by hyphens: " (pr-str name)))
  (when-not (ifn? run) (fail "the script " name " has no :run function"))
  (when (or (not (string? doc)) (some #(not (string? (:name %))) args))
    (fail "the script " name " needs a :doc and a :name for each of its :args"))
  (plug/register! :script name spec "script"))

(defn scripts "Every script: name -> {:run :doc :args :plugin}." []
  (into {} (map (juxt :id identity)) (plug/registered :script)))

(defn validator!
  "Register a function a frame's validator may name (kind fn: wiki.frame, where Datalog
  cannot say what is checked). {:doc what it holds :run (fn [{:keys [db world slot
  slot-entity value read]}] -> the violations: texts or rows, empty when it holds; or
  {\"outcome\" \"n/a\" \"why\" text})}: `db` the reading, `world` the world's frame (an
  entity id), `slot` the slot as the frame reads it, `value` its fill, `read` the files
  the world read with read_page (nil where they are not known). With `:item? true` it
  is run on each item of a fill (what a proposal prototype names, wiki.frame-proposals):
  given besides :item, the item as the world gave it, and :n, its place from 1, it
  returns that item's violations (wiki.frame numbers them)."
  [name {:keys [run doc] :as spec}]
  (when-not (and (string? name) (re-matches #"[a-z][a-z0-9-]*" name)) (fail "a validator's name is lower-case words joined by hyphens: " (pr-str name)))
  (when-not (ifn? run) (fail "the validator " name " has no :run function"))
  (when-not (string? doc) (fail "the validator " name " needs a :doc"))
  (plug/register! :validator name spec "validator"))

(defn filler!
  "Register a function that fills a frame's slot from the slots it is asked after, so that
  no model is asked (:slot/computed names it; wiki.frame). {:doc what it makes :run (fn
  [{:keys [fills slots docs]}] -> the value)}: `fills`, slot name -> value, of the
  frame's slots filled so far; `slots`, the frame's slots in order as the harness lays
  them out (a slot a template made with its \"item\" and \"made_from\"); `docs` the
  task's data, [{:ref :raw}]. What it cannot make it throws, saying why."
  [name {:keys [run doc] :as spec}]
  (when-not (and (string? name) (re-matches #"[a-z][a-z0-9-]*" name)) (fail "a filler's name is lower-case words joined by hyphens: " (pr-str name)))
  (when-not (ifn? run) (fail "the filler " name " has no :run function"))
  (when-not (string? doc) (fail "the filler " name " needs a :doc"))
  (plug/register! :filler name spec "filler"))

(defn fillers "Every filler: name -> {:run :doc :plugin}." []
  (into {} (map (juxt :id identity)) (plug/registered :filler)))

(defn validators "Every validator function: name -> {:run :doc :plugin}." []
  (into {} (map (juxt :id identity)) (plug/registered :validator)))

(def ^{:doc "Register a model provider (co.fwoar.moldable.models/provider!)."} provider! models/provider!)
(def ^{:doc "Every provider, in registration order."} providers models/providers)
(def ^{:doc "The provider that speaks for a model (co.fwoar.moldable.models/provider-for)."} provider-for models/provider-for)

;; ----------------------------------------------------------------- loading

(def bundled
  "The program's own plugins: the framework's model providers
  (co.fwoar.moldable.models/bundled: anthropic, openrouter). A knowledge base's
  plugin may not take one of these names. The program has none besides: a
  provider for a server of the operator's own — a local llama.cpp — is the
  knowledge base's plugin."
  (mapv :name models/bundled))

(defn files
  "The knowledge base's plugin files that run in the server, <root>/plugins/*.clj
  and *.cljc, in name order."
  []
  (vec (keep :server (plug/sources (nss/file "plugins")))))

(defn load!
  "Load the program's own plugins and every plugin of the knowledge base (again,
  if already loaded) -> the knowledge base's: [{:name :file :browser? :error?}
  ...]. A plugin that throws is reported on stderr and skipped."
  []
  ;; the providers the environment has a key for (co.fwoar.moldable.models/activate!)
  (models/activate! (env/all))
  (plug/load-dir! (nss/file "plugins") (set bundled)))

(defn loaded "What `load!` last reported for this root." [] (plug/loaded (nss/file "plugins")))

(defn ensure-loaded!
  "Load the plugins unless this root's are loaded already."
  []
  (or (loaded) (load!)))

(defn browser-scripts
  "The knowledge base's plugins that run in the browser, as the page is told of
  them (GET /api/plugins): [{\"name\" \"script\"} ...], each bundle a script at
  /plugins/<name>.js."
  []
  (plug/browser-scripts (nss/file "plugins") "/plugins"))

(defn bundle "The bundle of the browser plugin called `name`, or nil." [name]
  (plug/bundle (nss/file "plugins") name))

(defn browser-plugins "The plugins that run in the browser, with the state of each bundle." []
  (plug/browser-plugins (nss/file "plugins")))

(defn run
  "wiki plugins — the program's own plugins and the knowledge base's, what each
  registered, then the model providers."
  [_args]
  (let [ps (ensure-loaded!)
        built (into {} (map (juxt :name :state)) (browser-plugins))
        show (fn [{:keys [name file error browser? inactive]}]
               (println (str name "  " file
                             (when browser?
                               (str "  (in the browser: " (case (built name)
                                                              :current "compiled"
                                                              :stale   "its bundle is stale — scripts/build-plugins.sh"
                                                              "not compiled — scripts/build-plugins.sh")
                                    ")"))))
               (cond
                 inactive (println (str "  not active: " inactive))
                 error    (println (str "  did not load: " error))
                 :else
                 (do (doseq [[cmd spec] (sort (commands)) :when (= name (:plugin spec))]
                       (println (str "  command   " cmd (when-let [d (:doc spec)] (str " — " d)))))
                     (doseq [p (providers) :when (= name (:plugin p))]
                       (println (str "  provider  " (:id p) (when-let [d (:doc p)] (str " — " d))))))))]
    (println "the program's own:")
    (run! show (plug/loaded :bundled))
    (println)
    (if (empty? ps)
      (println (str "no plugins of this knowledge base (" (nss/file "plugins") "/*.clj, *.cljs, *.cljc)"))
      (do (println "this knowledge base's:") (run! show ps)))
    (println)
    (println "model providers (a models.json entry names one, or one claims its api_base; else the default):")
    (doseq [p (providers)]
      (println (str "  " (:id p) (when (:default p) " (default)") "  [" (or (:plugin p) "the program") "]"
                    (when-let [d (:doc p)] (str "  " d)))))
    0))
