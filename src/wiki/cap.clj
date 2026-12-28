(ns wiki.cap
  "Capabilities for the viewer server, as macaroons: bearer tokens that say what
  their holder may do, and that the holder can narrow without asking anyone.

  A token is an identifier, a list of caveats, and a signature. The signature is
  an HMAC chain: sig0 = HMAC(root-secret, id); sig(n) = HMAC(sig(n-1), caveat n).
  So only the holder of the root secret can mint a token, anyone holding a token
  can append a caveat (and recompute the signature from the one it carries), and
  nobody can remove one. Every caveat must hold for a request to be allowed, so
  caveats only ever restrict.

  Caveats (first-party; an unknown caveat fails closed):

    allow <op>[,<op>...]    the operation is one of these
    ns <name>[,<name>...]   for an edit, and for every page read on the token's
                            behalf by the MCP tools and Ask, the page's namespace
                            is one of these (`*` stands for all of them: a graph
                            query needs it, or no ns caveat at all)
    model <id>[,<id>...]    for Ask, the model id is one of these
    ref <ref>[,<ref>...]    the request is for one of these pages (a comma inside
                            a ref is written %2C). A token
                            carrying it is a share (wiki.share): the server gives
                            its session those pages and the viewer's data cut
                            down to them, and refuses everything else
    confine <prefixes> <owns>
                            the request is for a page, and one whose ref begins
                            with a prefix is an own or under one: a world's
                            reading (wiki.frame), kept from every other world's
                            frame and task (`confine frame:task-,task:
                            frame:task-<id>/<stem>,task:<id>`)
    act <act>=<ref>,...     the request does one of these acts to one of these
                            objects: the capability a world's plan is made into
                            (wiki.frame-write/caveats) — write=wiki/<page>.md,
                            edit=wiki/<page>.md, stage=<ref>, review=<ref>,
                            promote=<stereotype>, record=<world> — and nothing else
    mode <page|viewer>      always holds; how a share is shown (wiki.share)
    before <instant>        the time is before this (ISO-8601, e.g. 2026-12-31T00:00:00Z)
    note <text>             always holds; a label for humans

  Operations (wiki.access/routes says which address needs which):

    read      view pages, files, listings, the model list
    embed     use the embedding server (semantic search queries)
    fetch     fetch an uncached federated wiki page from its origin
    ask       run a Query on a model (spends tokens; see the model caveat)
    mcp       use the MCP endpoint; it grants no reads of its own — each tool
              call needs `read` for the pages it touches (ask_wiki also `ask`,
              semantic search `embed`; see wiki.server/read-authority)
    annotate  create, edit and trash annotations
    edit      save pages (see the ns caveat)
    file      file a Query answer as a wiki page
    share     make share links from the viewer (wiki.share)
    change    change one attribute of the object a view presents (always asked of
              the token narrowed to that object: co.fwoar.moldable.change)
    world     be a world over MCP (wiki.frame-world): open one on a task, fill its
              frame, read through its tools (each call also needs `mcp`); a world
              answers only the token that opened it (by its id), reads under that
              token narrowed to it (wiki.frame/world-token), and writes only
              proposals on the stage
    apply     apply a world's plan (wiki.frame-write: frame write --apply, the apply
              view): record it, then do its steps — each only as the token narrowed
              to the plan allows (`acts`, the `act` caveat), never more

  The root secret is $WIKI_SECRET (hex), else the hidden file .wiki-secret in the
  knowledge base, created on first use; the server never serves hidden files. A
  token is revoked by listing its identifier in .wiki-revoked; replacing the
  secret revokes them all.

  Tokens are bearer secrets: send them in an Authorization header or the session
  cookie, never in a URL (URLs end up in logs and histories). The one exception is
  made on purpose: a share link, whose name stands for a read-only, page-limited
  token (see wiki.share for how that exposure is bounded)."
  (:require [co.fwoar.moldable.cap :as cap]
            [co.fwoar.moldable.change :as change]
            [wiki.restricted :as restricted]
            [wiki.cli :as cli]
            [wiki.env :as env]
            [wiki.namespaces :as nss]
            [wiki.text :as text]))

;; The tokens themselves — their text, the signature chain, what a caveat means —
;; are the framework's (co.fwoar.moldable.cap). Here is what makes them the wiki's:
;; its operations, its prefix, and where its secret and revocations are kept.

(def ops ["read" "embed" "fetch" "ask" "mcp" "annotate" "edit" "file" "share" "design" "ingest" "pair" "change" "world" "apply"])
(def ^:private prefix "wk1_")

(def in-an-app
  "The operations a person using one of the apps meets, each with what it lets them do, in
  the order an app lists them. (The others are an agent's, or one step's of the server's.)"
  [["read" "Read pages"]
   ["ask" "Ask questions of a model"]
   ["annotate" "Annotate, reply and file tickets"]
   ["edit" "Edit pages"]
   ["change" "Change what a view offers to change"]
   ["design" "Design views"]
   ["share" "Share pages"]
   ["ingest" "Upload files for ingest"]
   ["apply" "Apply a task’s plan"]])

(defn secret
  "The root secret's bytes: $WIKI_SECRET, else .wiki-secret in the knowledge
  base, created (readable by its owner only) if it does not exist."
  ^bytes []
  (cap/file-secret (nss/file ".wiki-secret") (env/get "WIKI_SECRET")))

(defn revoked
  "The set of revoked token identifiers."
  []
  (cap/file-revoked (nss/file ".wiki-revoked")))

(defn- keeper
  "The wiki's keeper: its tokens, operations, secret and revocations — or, for a
  test, a secret and a set of revoked identifiers given."
  ([] {:prefix prefix :ops ops :secret secret :revoked revoked
       :revoke! (fn [id] (spit (nss/file ".wiki-revoked") (str id "\n") :append true))})
  ([root revoked-ids] {:prefix prefix :ops ops :secret (fn [] root) :revoked (fn [] revoked-ids)}))

(defn encode "A token's text, from its parts." [t] (cap/encode (keeper) t))

(defn decode
  "Token text -> {:id :caveats :sig}, or nil if it is not a token."
  [token]
  (cap/decode (keeper) token))

(defn mint
  "A new token carrying `caveats`, signed with the root secret."
  ([caveats] (cap/mint (keeper) caveats))
  ([^bytes root caveats] (cap/mint (keeper root #{}) caveats)))

(defn attenuate
  "The token narrowed by further caveats. Needs no secret: the new signature is
  derived from the one the token carries."
  [token caveats]
  (cap/attenuate (keeper) token caveats))

(def ^{:doc "A ref as it is written in a `ref` caveat (co.fwoar.moldable.cap/ref-item)."} ref-item cap/ref-item)
(def ^{:doc "What an `act` caveat lists for doing an act to a ref: act=ref (co.fwoar.moldable.cap/act-item)."} act-item cap/act-item)

(defn scoped?
  "Does `token`, narrowed to the operation `op` on the object `scope`, allow it
  there? Only the narrowed token is asked (co.fwoar.moldable.change)."
  [token op scope ctx]
  (change/permitted? (keeper) token op scope ctx))

(defn authentic?
  "Was this token minted with the root secret, with nothing altered or removed,
  and not revoked?"
  ([t] (cap/authentic? (keeper) t))
  ([^bytes root revoked-ids t] (cap/authentic? (keeper root revoked-ids) t)))

(def ^{:doc "Do a decoded token's caveats all hold for this request context?"} permits? cap/permits?)

(defn authority
  "What the engines that read on a token's behalf (wiki.ask/execute-tool, a world's
  tools) may read under `token`, as the server's read-authority says it for a
  request's: {:may-read? (fn [ref]) :may-graph? :may-embed? :id}. Each page is
  asked as a `read` of it (its namespace and ref in the context), what is
  restricted only under its own operation (wiki.restricted: an Ask run, `ask`); the whole graph only where no caveat keeps any page back; semantic search
  as `embed` of a request that reads nothing (the query's text: a `confine`
  caveat holds for it, its hits each a page asked as a read); `:id` is
  the token's identifier, which may be recorded where the token may not. A token
  that is not authentic may read nothing. `base` is what the request it reads for
  says of itself in every check: its :endpoint, for a token bound to one (a paired
  device's, and a world's narrowed from it)."
  ([token] (authority token nil))
  ([token base]
   (let [t  (decode token)
         ok (boolean (and t (authentic? t)))
         may (fn [op ctx] (boolean (and ok (permits? t (merge base ctx {:op op})))))]
     {:may-read?  (fn [ref]
                    (let [ref (text/strip (str ref))]
                      (if-let [op (restricted/operation ref)]
                        (may op nil)
                        (may "read" {:ns (:name (first (nss/split-ref ref))) :ref ref}))))
      :may-graph? (may "read" {:ns "*"})
      ;; the embedding of a query's text reads nothing (co.fwoar.moldable.cap:
      ;; :reads-nothing), so a confined token — a world's — may embed; every hit it
      ;; leads to is asked of :may-read? page by page
      :may-embed? (may "embed" {:reads-nothing true})
      :id         (:id t)})))

(defn acts
  "What a token made of a plan may do (the `act` caveat): (fn [act ref]) -> may it do
  `act` to `ref` — asked as the operation `apply`, of a token minted with the root
  secret (or `root`, for a test) and not revoked; `base` is what the request says of
  itself in every check (its :endpoint). A token that is not authentic may do nothing."
  ([token] (acts token nil))
  ([token base] (acts nil nil token base))
  ([root revoked-ids token base]
   (let [t  (decode token)
         ok (boolean (and t (if root (authentic? root revoked-ids t) (authentic? t))))]
     (fn [act ref]
       (boolean (and ok (permits? t (merge base {:op "apply" :act (str act) :ref (str ref)}))))))))

(defn revoke!
  "Revoke a token by its identifier (a token spent: a pairing token, used once)."
  [id]
  ((:revoke! (keeper)) id))

(defn allowed-ops
  "The operations a list of caveats leaves open (ignoring ns, model and time)."
  ([caveats] (allowed-ops caveats nil))
  ([caveats ctx] (cap/allowed-ops (keeper) caveats ctx)))

(def ^{:doc "\"30d\", \"12h\", \"45m\" -> an Instant that far from now; else an ISO instant."} expiry cap/expiry)

(def cli-spec
  "Structured CLI specification for `wiki cap`."
  {:doc "capability tokens (macaroons) for the server: mint, narrow, inspect, revoke"
   :subcommands
   [["mint"      {:doc "mint a new capability token"
                 :positionals []
                 :options [{:long "--allow" :arg "OPS" :doc "comma-separated operations"}
                           {:long "--ns" :arg "NAMES" :doc "allowed page namespaces"}
                           {:long "--model" :arg "IDS" :doc "allowed model ids"}
                           {:long "--ref" :arg "REFS" :doc "allowed page refs"}
                           {:long "--expires" :arg "WHEN" :doc "expiry interval or ISO instant"}
                           {:long "--note" :arg "TEXT" :doc "human-readable note"}]}]
    ["attenuate" {:doc "narrow an existing token (needs no root secret)"
                 :positionals [{:name "TOKEN" :required true}]
                 :options [{:long "--allow" :arg "OPS" :doc "comma-separated operations"}
                           {:long "--ns" :arg "NAMES" :doc "allowed page namespaces"}
                           {:long "--model" :arg "IDS" :doc "allowed model ids"}
                           {:long "--ref" :arg "REFS" :doc "allowed page refs"}
                           {:long "--expires" :arg "WHEN" :doc "expiry interval or ISO instant"}
                           {:long "--note" :arg "TEXT" :doc "human-readable note"}]}]
    ["inspect"   {:doc "show what a token allows"
                 :positionals [{:name "TOKEN" :required true}]
                 :options []}]
    ["revoke"    {:doc "add a token identifier to .wiki-revoked"
                 :positionals [{:name "TOKEN" :required true}]
                 :options []}]]})

(defn run
  "The cap command — see `cli-spec`. -> exit code."
  [args]
  (cli/handle!
   "cap" cli-spec args
   (fn [_]
     (cap/command (keeper) {:program "wiki cap" :place "this knowledge base"} args))))
