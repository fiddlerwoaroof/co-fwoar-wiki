(ns wiki.fetch
  "Fetch raw wikitext for a federated MediaWiki page into its local cache:
  <dir>/<slug>.wikitext plus a <slug>.json metadata sidecar (title, url, revision,
  revised, fetched, slug, wiki), creating parent directories as needed (lm
  subpages nest). The viewer server calls `cache-page!` the first time a link to
  an uncached page is followed.

  The request identifies itself honestly — it does not impersonate a browser. The
  User-Agent is, in order: <NAME>_UA for that wiki (upper-cased namespace name),
  $WIKI_FETCH_UA, else a generic name. Set WIKI_FETCH_UA to a string carrying your
  contact, which the larger wikis ask automated clients for; none is built in.

  A wiki behind a Cloudflare challenge: a server-side fetch is blocked unless you
  supply a clearance cookie you solved in your own browser — set <NAME>_COOKIE to
  the Cookie header value and <NAME>_UA to that browser's exact User-Agent (the
  clearance is bound to both).

  Policy (AGENTS.md): the LLM does not fetch federated pages on its own during
  ingest — only when the operator explicitly asks.

  Port of scripts/fetch_wiki.py."
  (:require [wiki.env :as env]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text])
  (:import (java.net URI URLEncoder)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.time Duration Instant ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def default-user-agent "llm-wiki/0.1 (personal federated-wiki cache)")

(defn- fail [& msg]
  (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- headers
  "Request headers for a namespace, honoring the cookie/UA env overrides."
  [ns]
  (let [name (str/upper-case (:name ns))]
    (cond-> {"User-Agent" (or (env/get (str name "_UA"))
                              (env/get "WIKI_FETCH_UA")
                              default-user-agent)
             "Accept" "application/json"
             "Accept-Language" "en-US,en;q=0.9"}
      (env/get (str name "_COOKIE"))
      (assoc "Cookie" (env/get (str name "_COOKIE"))))))

(defn- form-encode [params]
  (str/join "&" (for [[k v] params]
                  (str (URLEncoder/encode (str k) StandardCharsets/UTF_8) "="
                       (URLEncoder/encode (str v) StandardCharsets/UTF_8)))))

(defn quote-path
  "urllib.parse.quote(s, safe=\"/\"): percent-encode everything but unreserved
  characters and the slash."
  [^String s]
  (apply str (for [b (.getBytes s StandardCharsets/UTF_8)
                   :let [c (char (bit-and b 0xff))]]
               (if (re-matches #"[A-Za-z0-9_.~/-]" (str c))
                 c
                 (format "%%%02X" (bit-and b 0xff))))))

(def ^:private client (delay (HttpClient/newHttpClient)))

(defn- api
  "Call a federated wiki's api.php (GET, or POST for large bodies)."
  [ns params post?]
  (let [query (form-encode (assoc params "format" "json"))
        b     (reduce (fn [b [k v]] (.header b k v))
                      (-> (HttpRequest/newBuilder
                           (URI/create (if post? (:api ns) (str (:api ns) "?" query))))
                          (.timeout (Duration/ofSeconds 60)))
                      (headers ns))
        req   (.build (if post?
                        (-> b
                            (.header "Content-Type" "application/x-www-form-urlencoded")
                            (.POST (HttpRequest$BodyPublishers/ofString query StandardCharsets/UTF_8)))
                        (.GET b)))
        resp  (.send ^HttpClient @client req (HttpResponse$BodyHandlers/ofString StandardCharsets/UTF_8))
        name  (str/upper-case (:name ns))]
    (cond
      (= 403 (.statusCode resp))
      (fail (:name ns) ": HTTP 403 — likely a Cloudflare challenge. Solve it in your browser, then set "
            name "_COOKIE (the cf_clearance cookie) and " name "_UA (your browser's exact User-Agent).")
      (>= (.statusCode resp) 400) (fail (:name ns) ": HTTP " (.statusCode resp))
      :else (json/read-str (.body resp)))))

(defn- expand-templates
  "Inline {{templates}} and {{:transclusions}}. Best-effort: on any error, the
  original wikitext — a raw page is better than none."
  [title wikitext ns]
  (try
    (or (not-empty (get-in (api ns {"action" "expandtemplates" "title" title "text" wikitext
                                    "prop" "wikitext" "formatversion" "2"}
                                true)
                           ["expandtemplates" "wikitext"]))
        wikitext)
    (catch Exception _ wikitext)))

(defn fetch-wikitext
  "-> {\"title\" \"url\" \"revision\" \"revised\" \"fetched\" \"wikitext\"} for a page title."
  [title ns]
  (let [data (api ns {"action" "query" "prop" "revisions" "rvprop" "content|ids|timestamp"
                      "rvslots" "main" "redirects" "1" "formatversion" "2" "titles" title}
                  false)
        page (get-in data ["query" "pages" 0])
        _    (when (or (nil? page) (get page "missing"))
               (fail (:name ns) ": page not found: " title))
        rev  (get-in page ["revisions" 0])
        raw  (get-in rev ["slots" "main" "content"])]
    (array-map
     "title"    (get page "title")
     "url"      (str/replace (:page_url ns) "{title}" (quote-path (str/replace (get page "title") " " "_")))
     "revision" (get rev "revid")
     "revised"  (get rev "timestamp")
     "fetched"  (.format (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss'+00:00'")
                         (.atOffset (.truncatedTo (Instant/now) ChronoUnit/SECONDS) ZoneOffset/UTC))
     ;; LM &c. build pages from transcluded subpages — inline them
     "wikitext" (if (:expand ns) (expand-templates (get page "title") raw ns) raw))))

(defn cache-page!
  "Fetch a page and store it under the slug it was requested by (so repeat
  lookups hit the cache even when the wiki redirects). -> the page info."
  [slug ns]
  (let [slug (str/replace (text/strip slug) " " "_")
        info (assoc (fetch-wikitext (str/replace slug "_" " ") ns) "slug" slug "wiki" (:name ns))
        rel  (or (nss/rel-path ns slug) (fail "bad slug: " slug))
        f    (nss/file rel)]
    (.mkdirs (.getParentFile f))
    (spit f (get info "wikitext"))
    (spit (nss/file (str (subs rel 0 (- (count rel) (count (:suffix ns)))) ".json"))
          (str (pyjson/indented (dissoc info "wikitext") {:indent 2 :ascii? true}) "\n"))
    info))

(def cli-spec
  "Structured CLI specification for `wiki fetch-wiki`."
  {:doc "fetch a federated wiki page into its local cache (only on the operator's request)"
   :positionals [{:name "wiki" :required true :doc "federated wiki name"}
                 {:name "title" :required true :repeat true :doc "page title or slug"}]
   :options []})

(defn run
  "The fetch-wiki command: <wiki> \"Page Title\" [more...]. -> exit code."
  [args]
  (cli/handle!
   "fetch-wiki" cli-spec args
   (fn [{:keys [pos]}]
     (let [[wiki & pages] pos
           ns (some-> wiki nss/by-name)]
       (when-not (:federated ns)
         (fail "unknown wiki '" wiki "'; federated wikis are: " (str/join ", " (map :name (nss/federated)))))
       (doseq [page pages]
         (let [info (cache-page! page ns)]
           (println (str (nss/rel-path ns (get info "slug")) "  (rev " (get info "revision") ")  [["
                         (:prefix ns) (get info "slug") "]]"))))
       0))))
