(ns wiki.edge
  "Notifying the share edge mirror (wiki page share-edge-mirror): a Cloudflare
  Worker (src/wiki/edge/, edge/) that copies each share link into R2, so it stays
  readable while this machine sleeps.

    edge setup --worker URL      mint the sync base and record it, with the Worker's
                                 address, in the hidden file .wiki-edge
    edge base                    print the sync base, for
                                 `bin/wiki edge base | wrangler secret put SYNC_BASE`
    edge notify NAME... [--revoke] | --all
                                 tell the Worker a share is new or changed (it pulls
                                 /s/<name>/api/sitemap and the files listed), or
                                 revoked (it deletes its copy)

  The notification is the protocol's only auth: a POST to <worker>/sync carrying
  the sync base (a wiki.cap token with the one caveat `allow sync`, which this
  server grants nothing for) narrowed to `share <name>` and `before <now+15m>`.
  The Worker checks it from the base's signature, never the root secret.

  share creates and revokes notify on their own when .wiki-edge exists, and the
  server notifies every live share when it starts and after each rebuild; the
  Worker does nothing for a share whose sitemap has not changed."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.cap :as cap]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.file Files)
           (java.nio.file.attribute PosixFilePermissions)
           (java.time Duration Instant)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- config-file ^java.io.File [] (nss/file ".wiki-edge"))

(defn config
  "{\"worker\" url, \"base\" token} from .wiki-edge, or nil when the mirror is not
  set up."
  []
  (let [f (config-file)]
    (when (.isFile f)
      (let [c (json/read-str (slurp f))]
        (when (and (string? (get c "worker")) (string? (get c "base"))) c)))))

(defn- save-config! [c]
  (let [f (config-file)]
    (spit f (str (json/write-str c :escape-slash false) "\n"))
    (try (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString "rw-------"))
         (catch Exception _ nil))))

(def ^:private client
  (delay (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 10)) .build)))

(defonce ^{:doc "(fn [share-name]) -> the generation of the share's sitemap as the mirror
  would be answered it (its ETag), or nil when that cannot be said: set by a
  running server (wiki.server/start!). A notification carries it, so the mirror
  can tell an unchanged share without asking anything. nil from the command
  line, where no server is there to say: the mirror then asks, conditionally."}
  generation-of
  (atom nil))

(defn notify!
  "Tell the Worker about share `name` (`action` \"sync\" or \"revoke\") -> the HTTP
  status. A sync carries the share's current generation when it is known
  (`generation-of`). Throws when the mirror is not set up or the Worker cannot
  be reached."
  [name action]
  (let [{:strs [worker base]} (or (config) (fail "the edge mirror is not set up (wiki edge setup --worker URL)"))
        generation (when (= "sync" action)
                     (when-let [f @generation-of] (try (f name) (catch Exception _ nil))))
        token (cap/attenuate base [(str "share " name)
                                   (str "before " (.plus (Instant/now) (Duration/ofMinutes 15)))])
        req (-> (HttpRequest/newBuilder (URI/create (str (str/replace worker #"/+$" "") "/sync")))
                (.timeout (Duration/ofSeconds 30))
                (.header "Content-Type" "application/json")
                (.header "Authorization" (str "Bearer " token))
                (.POST (HttpRequest$BodyPublishers/ofString
                        (json/write-str (cond-> {"share" name "action" action}
                                          generation (assoc "generation" generation)))))
                .build)]
    (.statusCode (.send ^HttpClient @client req (HttpResponse$BodyHandlers/discarding)))))

(defn notify-async!
  "notify! in the background, when the mirror is set up; failures are reported on
  stderr, never thrown (the laptop works the same without the mirror)."
  [name action]
  (when (config)
    (future
      (try
        (let [status (notify! name action)]
          (when-not (<= 200 status 299)
            (binding [*out* *err*] (println (str "edge: " action " of a share answered HTTP " status)))))
        (catch Exception exc
          (binding [*out* *err*] (println (str "edge: could not notify the Worker: " (ex-message exc)))))))))

(defn- live-shares
  "Names of the shares that are recorded, authentic and unexpired."
  []
  (let [shares (requiring-resolve 'wiki.share/shares)
        scope  (requiring-resolve 'wiki.share/scope)]
    (sort (for [[n t] (shares) :when (scope t)] n))))

(defn notify-all-async!
  "Notify every live share, in the background (after a rebuild, on start)."
  []
  (when (config)
    (future
      (doseq [n (live-shares)]
        (try (notify! n "sync")
             (catch Exception exc
               (binding [*out* *err*] (println (str "edge: could not notify the Worker: " (ex-message exc))))))))))

(defn notify-all!
  "Notify every live share now, in turn -> {HTTP status (or :failed) how many}.
  Nothing is printed: a share's name is its permission."
  []
  (when-not (config) (fail "the edge mirror is not set up (wiki edge setup --worker URL)"))
  (frequencies (for [n (live-shares)]
                 (try (notify! n "sync") (catch Exception _ :failed)))))

(def cli-spec
  "Structured CLI specification for `wiki edge`."
  {:doc "the share edge mirror: a Cloudflare Worker that keeps share links readable while this machine sleeps"
   :subcommands
   [["setup"  {:doc "mint a sync base and record Worker configuration in .wiki-edge"
               :positionals []
               :options [{:long "--worker" :arg "URL" :doc "Worker HTTPS URL"}]}]
    ["base"   {:doc "print the sync base capability token"
               :positionals []
               :options []}]
    ["notify" {:doc "notify the Worker of updated or revoked shares"
               :positionals [{:name "NAME" :repeat true :doc "share name"}]
               :options [{:long "--revoke" :doc "revoke instead of sync"}
                         {:long "--all" :doc "notify all live shares"}]}]]})

(defn run
  "The edge command (see `cli-spec`). -> exit code."
  [args]
  (cli/handle!
   "edge" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "setup"
       (let [worker (opts "--worker")]
         (when-not (and worker (re-find #"^https?://" worker)) (fail "usage: wiki edge setup --worker https://…"))
         (save-config! {"worker" (str/replace worker #"/+$" "")
                        "base" (or (get (config) "base") (cap/mint ["allow sync" "note edge mirror sync base"]))})
         (binding [*out* *err*]
           (println "recorded in .wiki-edge; give the Worker its sync base with:")
           (println "  bin/wiki edge base | wrangler secret put SYNC_BASE -c edge/wrangler.toml"))
         0)

       "base"
       (do (println (get (or (config) (fail "the edge mirror is not set up (wiki edge setup --worker URL)")) "base"))
           0)

       "notify"
       (let [revoke? (opts "--revoke")
             names   (if (opts "--all") (live-shares) pos)]
         (when (empty? names) (fail "usage: wiki edge notify NAME... [--revoke] | --all"))
         (reduce (fn [code n]
                   (let [status (notify! n (if revoke? "revoke" "sync"))]
                     (println (str n ": HTTP " status))
                     (if (<= 200 status 299) code 1)))
                 0 names))))))
