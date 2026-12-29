(ns wiki.edge.worker
  "The share edge mirror: a Cloudflare Worker that keeps a copy of each share link
  in R2, so /s/<name>/ stays readable while the laptop sleeps (wiki page
  share-edge-mirror).

    POST /sync {share, action: sync|revoke}   Authorization: Bearer <sync token>
         the laptop says a share is new, changed or revoked. The token
         (wiki.edge.macaroon) is the only auth in the protocol.
    GET  /s/<name>/...                         a mirrored share, from R2

  A sync pulls the share exactly as a visitor would, through the tunnel at
  ORIGIN: its sitemap, /s/<name>/api/sitemap, then every file the sitemap lists.
  R2 is namespaced by share:

    shares/<name>/meta.json       generation, mode, root, before, and the
                                  manifest (path -> {sha256, type}); written last
    shares/<name>/blobs/<sha256>  file contents

  Each share has a Durable Object (index.mjs exports the class; its methods call
  sync!, revoke! and alarm! here) that runs one sync at a time, folds notifications
  that arrive meanwhile into one more pass, and pages a large sync through alarms."
  (:require [co.fwoar.moldable.routes :as routes]
            [wiki.edge.lists :as lists]
            [wiki.edge.macaroon :as macaroon]
            [wiki.edge.query :as query]
            [wiki.forms :as forms]
            [wiki.headers :as headers]
            [wiki.namespaces :as nss]))

(def ^:private chunk-size
  "Files fetched per alarm: each costs a fetch and an R2 put, and a Worker
  invocation may make only so many subrequests."
  20)

(def ^:private origin-timeout-ms 8000)

(def name-re #"[A-Za-z0-9_-]{1,4096}")

;; ----------------------------------------------------------------- helpers

(defn- json-response
  ([status x] (json-response status x {}))
  ([status x headers]
   (js/Response. (js/JSON.stringify (clj->js x))
                 #js {:status status
                      ;; (wiki.headers: JSON's type is never guessed, and it runs nothing)
                      :headers (clj->js (merge {"Content-Type" "application/json; charset=utf-8"
                                                "Cache-Control" "no-store, no-transform"}
                                               (headers/guard {:type "application/json"})
                                               headers))})))

(defn- text-response [status text]
  (js/Response. text #js {:status status
                          :headers (clj->js (merge {"Content-Type" "text/plain; charset=utf-8"
                                                    "Cache-Control" "no-store, no-transform"}
                                                   (headers/guard {:type "text/plain"})))}))

(defn- hex [buf]
  (.join (.map (js/Array.from (js/Uint8Array. buf)) #(.padStart (.toString % 16) 2 "0")) ""))

(defn- ^:async sha256-hex [buf]
  (hex (await (.digest js/crypto.subtle "SHA-256" buf))))

(defn- encode-path
  "A path's parts each as an address writes it: `:` left as it is (facts#bd34bce8)."
  [path]
  (.join (.map (.split path "/") routes/component) "/"))

(defn- share-url
  "Where the laptop serves `path` of a share; a sitemap names a page's file by the page's
  address and its query (wiki.forms/file-address)."
  [env name path]
  (let [[path file?] (forms/split-address path)]
    (str (.replace (.-ORIGIN env) (js/RegExp. "/+$") "") "/s/" (routes/component name) "/"
         (encode-path path) (when file? forms/source-query))))

(defn- prefix [name] (str "shares/" name "/"))
(defn- meta-key [name] (str (prefix name) "meta.json"))
(defn- blob-key [name sha] (str (prefix name) "blobs/" sha))

(def ^:private pull-header
  "Marks the Durable Object's pulls. A Durable Object's fetch arrives from outside
  the zone, so when ORIGIN is the hostname the Worker is routed on, its pulls land
  on the Worker's own route; the Worker passes marked requests to the tunnel. The
  mark grants nothing: the tunnel serves the same public share URLs to anyone."
  "X-Wiki-Edge-Pull")

(def ^:private hop-header
  "Set on the Worker's pass-through fetch, so that if Cloudflare ever routed it
  back into the Worker, the Worker answers 508 instead of looping."
  "X-Wiki-Edge-Hop")

(defn- ^:async origin-fetch
  "GET from the laptop through the tunnel, or nil when it does not answer. With
  `etag`, the request is conditional (If-None-Match): the laptop answers 304
  when what it has is that."
  ([url] (origin-fetch url nil))
  ([url etag]
   (try
     (await (js/fetch url #js {:signal (js/AbortSignal.timeout origin-timeout-ms)
                               :headers (if etag
                                          #js {"User-Agent" "wiki-share-edge" "X-Wiki-Edge-Pull" "1" "If-None-Match" etag}
                                          #js {"User-Agent" "wiki-share-edge" "X-Wiki-Edge-Pull" "1"})}))
     (catch :default _ nil))))

(defn- ^:async read-meta [env name]
  (when-let [obj (await (.get (.-BUCKET env) (meta-key name)))]
    (await (.json obj))))

(defn- spa-path?
  "The laptop's rule (wiki.namespaces/spa-path?): a namespaced or extensionless
  path is a viewer route, answered with the viewer's shell."
  [rel]
  (let [parts (.split rel "/")]
    (or (.includes (aget parts 0) ":")
        (not (.includes (aget parts (dec (.-length parts))) ".")))))

;; -------------------------------------------------------------------- sync

(defn- ^:async delete-keys [env ks]
  (loop [ks (vec ks)]
    (when (seq ks)
      (await (.delete (.-BUCKET env) (clj->js (take 1000 ks))))
      (recur (vec (drop 1000 ks))))))

(defn- ^:async delete-prefix
  "Delete every object under the share's prefix. Each pass lists from the start
  and deletes what it got, until nothing is left: no cursor is carried across
  deletions."
  [env name]
  (loop []
    (let [page (await (.list (.-BUCKET env) #js {:prefix (prefix name)}))
          ks   (map #(.-key %) (.-objects page))]
      (when (seq ks)
        (await (delete-keys env ks))
        (recur)))))

(defn- ^:async start-job
  "Fetch the share's sitemap and plan a sync -> the job to store, :current when
  the mirror already has this generation, or :offline."
  [env storage name]
  ;; the sitemap's ETag is its generation: asked for with the generation the
  ;; mirror holds, an unchanged share answers 304 — nothing drawn there, nothing
  ;; sent here
  (let [cur  (await (read-meta env name))
        resp (await (origin-fetch (share-url env name "api/sitemap")
                                  (when cur (str "\"" (.-generation cur) "\""))))]
    (cond
      (and resp cur (= 304 (.-status resp))) :current
      (not (and resp (.-ok resp))) :offline
      :else
      (let [sm   (await (.json resp))
            have (set (or (await (.get storage "have")) #js []))]
        (if (and cur (= (.-generation cur) (.-generation sm)))
          :current
          #js {:sitemap sm
               :todo (clj->js (vec (for [e (.-entries sm) :when (not (have (.-sha256 e)))]
                                     #js {:path (.-path e) :sha256 (.-sha256 e) :type (.-type e)})))})))))

(defn- ^:async fetch-entry!
  "Fetch one listed file and store it under its hash -> true, or false if the
  laptop did not answer or the file no longer matches the sitemap."
  [env name entry]
  (let [resp (await (origin-fetch (share-url env name (.-path entry))))]
    (if-not (and resp (.-ok resp))
      false
      (let [buf (await (.arrayBuffer resp))]
        (if (not= (await (sha256-hex buf)) (.-sha256 entry))
          false
          (do (await (.put (.-BUCKET env) (blob-key name (.-sha256 entry)) buf
                           #js {:httpMetadata #js {:contentType (.-type entry)}}))
              true))))))

(defn- ^:async commit!
  "All of the sitemap's files are in R2: write meta.json (which switches visitors
  to this generation), then drop blobs no longer listed."
  [env storage name sm]
  (let [manifest (js-obj)
        _ (doseq [e (.-entries sm)]
            ;; (`file`: the laptop says it is a file of the knowledge base, not the viewer's)
            (aset manifest (.-path e) (if (true? (.-file e))
                                        #js {:sha256 (.-sha256 e) :type (.-type e) :file true}
                                        #js {:sha256 (.-sha256 e) :type (.-type e)})))
        listed (set (map #(.-sha256 %) (.-entries sm)))
        have   (set (or (await (.get storage "have")) #js []))]
    (await (.put (.-BUCKET env) (meta-key name)
                 (js/JSON.stringify #js {:generation (.-generation sm) :mode (.-mode sm)
                                         :root (.-root sm) :before (.-before sm)
                                         :pages (.-pages sm) :manifest manifest
                                         ;; the hashes of the frame's own inline scripts, as
                                         ;; the laptop took them (wiki.headers): a page's policy
                                         :scripts (.-scripts sm)
                                         :synced (.toISOString (js/Date.))})
                 #js {:httpMetadata #js {:contentType "application/json"}}))
    (await (delete-keys env (for [sha have :when (not (listed sha))] (blob-key name sha))))
    (await (.put storage "have" (clj->js (vec listed))))))

(defn- ^:async fetch-batch!
  "Fetch `entries` in turn, recording each hash in `have` -> true, or false at
  the first that fails."
  [env storage name entries]
  (loop [es entries]
    (if (empty? es)
      true
      (if (await (fetch-entry! env name (first es)))
        (let [have (or (await (.get storage "have")) #js [])]
          (.push have (.-sha256 (first es)))
          (await (.put storage "have" have))
          (recur (rest es)))
        false))))

(defn ^:async alarm!
  "One step of the share's sync: start a job if one is wanted, fetch the next
  chunk of files, commit when none are left. Schedules itself until done."
  [ctx env]
  (let [storage (.-storage ctx)
        name    (await (.get storage "name"))
        job     (await (.get storage "job"))]
    (when name
      (if-not job
        (when (await (.get storage "wanted"))
          (await (.put storage "wanted" false))
          (let [j (await (start-job env storage name))]
            (when (object? j)
              (await (.put storage "job" j))
              (await (.setAlarm storage (js/Date.now))))))
        (let [todo (vec (.-todo job))
              batch (take chunk-size todo)
              ok? (await (fetch-batch! env storage name batch))]
          (cond
            ;; the laptop went away, or the share changed under us: drop the job;
            ;; the blobs already fetched stay, and the next notification resumes
            (not ok?)
            (do (await (.delete storage "job"))
                (when (await (.get storage "wanted")) (await (.setAlarm storage (+ (js/Date.now) 5000)))))

            (> (count todo) chunk-size)
            (do (set! (.-todo job) (clj->js (vec (drop chunk-size todo))))
                (await (.put storage "job" job))
                (await (.setAlarm storage (js/Date.now))))

            :else
            (do (await (commit! env storage name (.-sitemap job)))
                (await (.delete storage "job"))
                ;; a notification arrived during the job: look again
                (when (await (.get storage "wanted")) (await (.setAlarm storage (js/Date.now)))))))))))

(defn ^:async sync!
  "A notification that `name` is new or changed: mark a sync wanted and wake the
  object, unless a job is already running (it will look again when done). The
  laptop says which generation the share is at (`generation`, when it knows):
  if the mirror holds that one and nothing is under way, there is nothing to do,
  and nothing is asked of the laptop."
  [ctx env name generation]
  (let [storage (.-storage ctx)
        job     (await (.get storage "job"))
        cur     (when (and (string? generation) (not job) (not (await (.get storage "wanted"))))
                  (await (read-meta env name)))]
    (if (and cur (= generation (.-generation cur)))
      "current"
      (do (await (.put storage "name" name))
          (await (.put storage "wanted" true))
          (when-not job
            (await (.setAlarm storage (js/Date.now))))
          "queued"))))

(defn ^:async revoke!
  "A revoked share: delete meta.json first (R2 is consistent, so the link is dead
  from the next request), then everything else under its prefix."
  [ctx env name]
  (let [storage (.-storage ctx)]
    (await (.delete (.-BUCKET env) (meta-key name)))
    (await (.deleteAlarm storage))
    (await (.deleteAll storage))
    (await (delete-prefix env name))
    "revoked"))

;; ----------------------------------------------------------------- serving

(def ^:private sealed
  (merge {"Referrer-Policy" "no-referrer"
          "X-Robots-Tag" "noindex, nofollow"}
         forms/vary
         (:nosniff headers/policy)))

(defn- guarded
  "What a kept file tells a browser of how far to trust it (ticket:9adb8810) — the
  laptop's own policy, from the one definition both read (wiki.headers): a page of the
  viewer runs the viewer's scripts and the frame's own inline ones, by the hashes the
  laptop took of the frame and sent with the sitemap (`scripts` of meta.json; a mirror
  made before there were any allows no inline script until it is synced again); a file
  of the knowledge base that is a document is sandboxed; JSON and text run nothing.
  No hash is ever taken here from the page kept: the script a page's Markdown wrote
  stands in it beside the frame's."
  [meta entry]
  (headers/answer {:type    (.-type entry)
                   :file?   (true? (.-file entry))
                   :scripts (let [s (.-scripts meta)] (when (array? s) (filterv string? (js->clj s))))}))

(defn- redirect [location]
  (js/Response. nil #js {:status 302 :headers (clj->js (assoc sealed "Location" location))}))

(defn- ^:async serve-blob [env request name meta entry]
  (let [etag (str "\"" (.-sha256 entry) "\"")]
    (if (= etag (.get (.-headers request) "If-None-Match"))
      (js/Response. nil #js {:status 304 :headers (clj->js (merge sealed (guarded meta entry) {"ETag" etag}))})
      (if-let [obj (await (.get (.-BUCKET env) (blob-key name (.-sha256 entry))))]
        (js/Response. (when-not (= "HEAD" (.-method request)) (.-body obj))
                      #js {:status 200
                           :headers (clj->js (merge sealed
                                                    {"Content-Type" (.-type entry)
                                                     "ETag" etag
                                                     "Cache-Control" "no-cache, no-transform"}
                                                    (guarded meta entry)))})
        (text-response 404 "not found")))))

(defn- http-date [iso]
  (.toUTCString (js/Date. (or iso 0))))

(defn- head-or [request resp]
  (if (= "HEAD" (.-method request))
    (js/Response. nil #js {:status (.-status resp) :headers (.-headers resp)})
    resp))

(defn- ^:async serve-graph
  "GET /api/graph?fn=&args= from the share's graph.json (wiki.edge.query)."
  [env request name meta]
  (let [manifest (.-manifest meta)
        params   (.-searchParams (js/URL. (.-url request)))
        fname    (or (.get params "fn") "")
        args     (try (js->clj (js/JSON.parse (or (.get params "args") "[]"))) (catch :default _ ::bad))
        snapshot (await (query/load-blob env name manifest "graph.json" query/prepare-graph))
        nss      (await (query/load-blob env name manifest "namespaces.json" query/prepare-namespaces))
        idx      (await (query/load-blob env name manifest "search.json" query/prepare-search))]
    (if-not (vector? args)
      (json-response 400 {"error" "args must be a JSON array"})
      (let [{:keys [status body]} (query/graph snapshot nss idx fname args)]
        (head-or request
                 (json-response status body
                                (cond-> {"X-Wiki-Edge" "mirror"}
                                  (= fname "meta") (assoc "Last-Modified" (http-date (.-synced meta))))))))))

(defn- ^:async serve-search
  "GET /api/search?q=&mode=&n= from the share's search.json (wiki.edge.query)."
  [env request name meta]
  (let [params (.-searchParams (js/URL. (.-url request)))
        q      (.trim (or (.get params "q") ""))
        idx    (await (query/load-blob env name (.-manifest meta) "search.json" query/prepare-search))]
    (if (= q "")
      (json-response 400 {"error" "'q' is required"})
      (json-response 200 (query/search idx q (.get params "mode") (some-> (.get params "n") js/parseInt))
                     {"X-Wiki-Edge" "mirror"}))))

(declare serve-laptop-api)

(defn- ^:async serve-api
  "The viewer's API inside a mirrored share. Session and model list are fixed;
  search and graph queries are answered from the mirror when the share carries
  its graph.json and search.json, else go through to the laptop while it answers."
  [env request name rest meta]
  (case rest
    "api/session" (json-response 200 {"auth" true "signed_in" false "ops" ["read"]
                                      "share" {"root" (.-root meta) "pages" (.-pages meta)}})
    "api/models" (json-response 200 {"default" "" "models" []})
    (cond
      (and (= rest "api/graph") (aget (.-manifest meta) "graph.json"))
      (await (serve-graph env request name meta))

      (and (= rest "api/search") (aget (.-manifest meta) "search.json") (= "GET" (.-method request)))
      (await (serve-search env request name meta))

      :else
      (await (serve-laptop-api env request name rest)))))

(defn- ^:async serve-laptop-api
  "Any other API call: through to the laptop while it answers."
  [env request name rest]
  (if-not (= "GET" (.-method request))
      (json-response 403 {"error" "not available in a shared view"})
      (let [url  (str (share-url env name rest) (.-search (js/URL. (.-url request))))
            resp (await (origin-fetch url))]
        (if resp
          (js/Response. (.-body resp) #js {:status (.-status resp) :headers (.-headers resp)})
          (json-response 503 {"error" "the wiki is offline: search and graph queries need it"})))))

(defn- ^:async pass-through
  "The request answered by the laptop, through the tunnel: the same path and query
  under ORIGIN -> its response, or nil when it does not answer. A redirect is
  handed back, not followed: followed here, the visitor's address would stay
  where it was (a share's root would show the viewer's index, not the page the
  laptop sent it on to)."
  [env request]
  (let [url (js/URL. (.-url request))]
    (try
      (await (js/fetch (str (.replace (.-ORIGIN env) (js/RegExp. "/+$") "") (.-pathname url) (.-search url))
                       #js {:method (.-method request)
                            :redirect "manual"
                            :signal (js/AbortSignal.timeout origin-timeout-ms)
                            :headers #js {"User-Agent" "wiki-share-edge" "X-Wiki-Edge-Hop" "1"
                                          "Accept" (or (.get (.-headers request) "Accept") "*/*")
                                          "If-None-Match" (or (.get (.-headers request) "If-None-Match") "")}}))
      (catch :default _ nil))))

(defn- ^:async serve-said
  "What the share's graph says of `ref`, with the text of its `file` (its entry in the
  manifest, or nil) where that is text (wiki.forms/said), or not found."
  [env request name meta ref file]
  (let [snapshot (when (aget (.-manifest meta) "graph.json")
                   (await (query/load-blob env name (.-manifest meta) "graph.json" query/prepare-graph)))
        names    (await (query/load-blob env name (.-manifest meta) "namespaces.json" query/prepare-namespaces))
        ^js blob (when (and file (.startsWith (.-type file) "text/"))
                   (await (.get (.-BUCKET env) (blob-key name (.-sha256 file)))))
        source   (when blob (await (.text blob)))]
    (if-let [said (binding [nss/*namespaces* names]
                    (forms/said (:db snapshot) ref (str "/s/" name) {:source source}))]
      (head-or request (json-response 200 said sealed))
      (text-response 404 "not found"))))

(defn- ^:async serve-form
  "A page the share covers, in the form the request asks for (wiki.forms/choose, as the
  laptop asks it): the page, its file, or what the share's graph says of it."
  [env request name meta ref]
  (let [entry  #(aget (.-manifest meta) %)
        file   (entry (forms/file-address ref))
        form   (forms/choose {:accept  (.get (.-headers request) "Accept")
                              :source? (= "true" (.get (.-searchParams (js/URL. (.-url request))) "source"))
                              :type    (when file (.-type file))})]
    (case form
      :file  (if file (await (serve-blob env request name meta file)) (text-response 404 "not found"))
      :graph (await (serve-said env request name meta ref file))
      (await (serve-blob env request name meta (entry ref))))))

(defn- ^:async serve-share [env request name rest]
  (let [meta (await (read-meta env name))]
    (cond
      ;; not mirrored (yet): the laptop answers while it is awake, as before the
      ;; mirror existed
      (nil? meta)
      (or (await (pass-through env request)) (text-response 404 "not found"))

      (and (.-before meta) (>= (js/Date.now) (js/Date.parse (.-before meta))))
      (text-response 404 "not found")

      (nil? rest) (redirect (str "/s/" name "/"))

      :else
      (let [manifest (.-manifest meta)
            entry    #(aget manifest %)]
        (cond
          (and (= rest "") (= "page" (.-mode meta)))
          (if-let [e (entry "")] (await (serve-blob env request name meta e)) (text-response 404 "not found"))

          (= rest "") (redirect (str "/s/" name "/" (encode-path (.-root meta))))
          (.startsWith rest "api/") (await (serve-api env request name rest meta))
          (= "page" (.-mode meta)) (text-response 404 "not found")
          ;; (a file's entry is reached at its page's address, in its form)
          (second (forms/split-address rest)) (text-response 404 "not found")
          (and (entry rest) (or (entry (forms/file-address rest)) (.includes rest ":")))
          (await (serve-form env request name meta rest))
          (entry rest) (await (serve-blob env request name meta (entry rest)))
          ;; the file of what the share does not cover, or has none
          (and (spa-path? rest) (= "true" (.get (.-searchParams (js/URL. (.-url request))) "source")))
          (text-response 404 "not found")
          ;; the viewer's shell, for any route; the viewer renders the page itself
          (and (spa-path? rest) (entry "index")) (await (serve-blob env request name meta (entry "index")))
          :else (text-response 404 "not found"))))))

(defn- ^:async read-json [request]
  (try (await (.json request)) (catch :default _ nil)))

(defn- ^:async handle-sync [env request]
  (let [auth  (or (.get (.-headers request) "Authorization") "")
        token (second (re-matches #"(?i)Bearer\s+(\S+)" auth))
        body  (await (read-json request))
        share (some-> body .-share)
        action (or (some-> body .-action) "sync")]
    (cond
      (not (and (string? share) (re-matches name-re share)))
      (json-response 400 {"error" "body is {share, action}"})
      (not (#{"sync" "revoke"} action))
      (json-response 400 {"error" "action is sync or revoke"})
      :else
      (if-let [why (await (macaroon/check (.-SYNC_BASE env) token share))]
        (json-response 401 {"error" why})
        (let [ns   (.-SHARES env)
              stub (.get ns (.idFromName ns share))
              res  (await (if (= action "revoke")
                            (.revoke stub share)
                            (.sync stub share (let [g (.-generation body)] (when (string? g) g)))))]
          (json-response 202 {"share" share "result" res}))))))

;; shared lists (wiki.edge.lists)

(defn- bearer [request]
  (second (re-matches #"(?i)Bearer\s+(\S+)" (or (.get (.-headers request) "Authorization") ""))))

(defn- list-room [env id] (let [ns (.-LISTS env)] (.get ns (.idFromName ns id))))

(defn- ^:async handle-grants [env request id]
  (let [body   (await (read-json request))
        ;; the room first: what its statement says a link may do is what is so, and an
        ;; address that leads to it before or after opens nothing by itself
        ^js done (when body (await (.grants (list-room env id) id (.-said body) (.-sig body))))]
    (if (nil? done)
      (json-response 403 {"error" "not a later statement of this list's grants, signed by its home"})
      (do (await (js/Promise.all (.map (.-links done) #(.link (list-room env %) id))))
          (await (js/Promise.all (.map (.-ended done) #(.unlink (list-room env %)))))
          (json-response 200 {"list" id "grants" (count (.-links done))})))))

(defn- ^:async handle-peer [env request id]
  (let [body (await (read-json request))
        peer (when body (await (.peer (list-room env id) id (.-said body) (.-sig body))))]
    (if peer
      (json-response 200 {"list" id "peer" peer})
      (json-response 403 {"error" "not asked by this list's home just now"}))))

(defn- ^:async handle-log [env request id]
  (let [body (await (read-json request))
        ^js record (when body (await (.log (list-room env id) id (.-said body) (.-sig body))))]
    (if record
      (json-response 200 {"said" (.-said record) "sig" (.-sig record)})
      (json-response 403 {"error" "not a request for this list's record, signed by its home just now"}))))

(def ^:private list-page
  "The page of every link to a list: what it opens is asked for by its script (wiki.ui.list),
  which and its stylesheet are files of the Worker's (edge/dist/public/l/)."
  (str "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>A shared list</title>"
       "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
       "<link rel=\"stylesheet\" href=\"/l/ui.css\"><link rel=\"stylesheet\" href=\"/l/list.css\"></head>"
       "<body><main id=\"article\"><p>…</p></main><p id=\"list-says\" role=\"status\"></p>"
       "<noscript><p>This list needs JavaScript to be shown.</p></noscript>"
       "<script src=\"/l/list.js\"></script></body></html>"))

(defn- list-page-response [request]
  (js/Response. (when (= "GET" (.-method request)) list-page)
                #js {:headers #js {"Content-Type" "text/html; charset=utf-8"
                                   "Cache-Control" "no-cache"
                                   "Referrer-Policy" "no-referrer"
                                   "X-Robots-Tag" "noindex"
                                   "X-Content-Type-Options" "nosniff"
                                   ;; what is on a list was typed by strangers: no script but the page's own runs
                                   "Content-Security-Policy" (str "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                                                                  "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")}}))

(defn- ^:async handle-list [env request id]
  (let [text (await (.text request))
        body (try (js/JSON.parse text) (catch :default _ nil))
        token (bearer request)]
    (cond
      (> (count text) lists/most-characters) (json-response 413 {"error" "too much at once"})
      (or (nil? body) (array? body) (not (object? body))) (json-response 400 {"error" "the body is a request, as JSON"})
      :else
      (let [list (await (.leads (list-room env id)))]
        (if (nil? list)
          (json-response 404 {"status" 404 "error" "not found"})
          (let [answer (js/JSON.parse (await (.ask (list-room env list) id (or token "") text)))]
            (json-response (.-status answer) answer)))))))

(declare route)

(defn ^:async handle
  "The Worker's fetch handler."
  [request env _ctx]
  (try
    (await (route env request))
    (catch :default e
      (js/console.error e)
      (text-response 500 "error"))))

(defn- ^:async route [env request]
  (let [url  (js/URL. (.-url request))
        path (.-pathname url)
        m    (re-matches #"/s/([^/]+)(?:/(.*))?" path)
        list-path (re-matches #"/(lists|l)/([A-Za-z0-9_-]{16,100})" path)
        about-path (re-matches #"/lists/([A-Za-z0-9_-]{16,100})/(log|peer)" path)]
      (cond
        (and (= path "/sync") (= "POST" (.-method request)))
        (await (handle-sync env request))

        (and about-path (= "POST" (.-method request)))
        (let [[_ id what] about-path]
          (if (= what "log")
            (await (handle-log env request id))
            (await (handle-peer env request id))))

        (and list-path (= "POST" (.-method request)))
        (let [[_ kind id] list-path]
          (if (= kind "lists")
            (await (handle-grants env request id))
            (await (handle-list env request id))))

        (and list-path (= "l" (second list-path)) (#{"GET" "HEAD"} (.-method request)))
        (list-page-response request)

        (and m (#{"GET" "HEAD"} (.-method request)) (.get (.-headers request) hop-header))
        (text-response 508 "loop: a pass-through came back to the Worker")

        ;; the Durable Object pulling: straight to the tunnel
        (and m (#{"GET" "HEAD"} (.-method request)) (.get (.-headers request) pull-header))
        (or (await (pass-through env request)) (text-response 502 "the wiki did not answer"))

        (and m (#{"GET" "HEAD"} (.-method request)))
        (let [[_ name rest] m
              rest (some-> rest js/decodeURIComponent)]
          (if (re-matches name-re name)
            (await (serve-share env request name rest))
            (text-response 404 "not found")))

        :else (text-response 404 "not found"))))
