(ns wiki.headers
  "What an answer tells a browser about how far to trust it (ticket:9adb8810), said once:
  the server (wiki.server) and the share edge mirror's Worker (wiki.edge.worker) both
  answer by `guard` and `file`, so a page read at the mirror's address is held to what
  it is held to at the server's. The policy is data (`policy`); only the hashes of the
  frame's own inline scripts are not here — they are of the frame as the server wrote
  it, before any page was drawn into it, so the server takes them (wiki.server) and a
  share's sitemap carries them to the mirror (`scripts`): the Worker never takes a hash
  from a page it keeps, where a script the page's Markdown wrote stands beside the
  frame's."
  (:require [clojure.string :as str]))

(def policy
  "The policy, as data.

    :nosniff     every answer: its type is never guessed from its content
    :documents   the types of a file that is a document of its own — one a browser would
                 run as a page of this origin if it were opened here
    :scripts     the types a browser runs as a script when a page names the file
    :inert       what a knowledge-base file of a script's type is answered as: with
                 nosniff, nothing a page names runs it
    :file        a knowledge-base file that is a document: an origin of its own, where no
                 script runs
    :quiet       JSON and text (`:quiet-types`): they run nothing and are framed nowhere
    :viewer      a page of the viewer, directive by directive; `:hashes` is where the
                 frame's own inline scripts' hashes go"
  {:nosniff     {"X-Content-Type-Options" "nosniff"}
   :documents   #{"text/html" "image/svg+xml" "application/xml" "application/xhtml+xml" "text/xml"}
   :scripts     #{"text/javascript" "application/javascript" "application/x-javascript"
                  "text/ecmascript" "application/ecmascript" "application/wasm"}
   :inert       "text/plain; charset=utf-8"
   :file        "sandbox; default-src 'none'; img-src data:; style-src 'unsafe-inline'"
   :quiet       "default-src 'none'; frame-ancestors 'none'"
   :quiet-types #{"application/json" "text/plain" "text/markdown" ""}
   :viewer      [["default-src" "'self'"]
                 ["script-src" "'self'" :hashes]
                 ["script-src-attr" "'none'"]
                 ["style-src" "'self'" "'unsafe-inline'"]
                 ["img-src" "'self'" "data:" "blob:" "https:" "http:"]
                 ["media-src" "'self'" "data:" "blob:" "https:"]
                 ["font-src" "'self'" "data:"]
                 ["connect-src" "'self'"]
                 ["frame-src" "'self'" "blob:"]
                 ["worker-src" "'self'" "blob:"]
                 ["object-src" "'none'"]
                 ["base-uri" "'self'"]
                 ["form-action" "'self'"]
                 ["frame-ancestors" "'self'"]]})

(def csp "Content-Security-Policy")

(defn media-type
  "A Content-Type's type alone, lower case: no parameters."
  [content-type]
  (str/lower-case (str/trim (first (str/split (str content-type) #";")))))

(defn- hash-source?
  "Is `s` a hash source and nothing else ('sha256-…')? What is put in a policy from
  outside this file is only ever that."
  [s]
  (boolean (and (string? s) (re-matches #"'sha(256|384|512)-[A-Za-z0-9+/=_-]{20,120}'" s))))

(defn viewer-policy
  "The Content-Security-Policy of a page of the viewer: scripts only from the origin's
  own files and the frame's own inline ones, by their hashes (`hashes`: \"'sha256-…'\"
  each; anything else among them is left out) — so a `<script>` or an `onerror=` that a
  page's Markdown, a cached federated page or a drawing carries does not run (raw HTML
  is CommonMark's, and is still drawn); nothing is sent anywhere else. Styles written
  inline are allowed (the editor and the drawings write them); images may come from
  anywhere (pages show them)."
  [hashes]
  (str/join "; "
            (for [directive (:viewer policy)]
              (str/join " " (mapcat (fn [part] (if (= :hashes part) (filter hash-source? hashes) [part]))
                                    directive)))))

(defn file
  "The headers of a file of the knowledge base as it is answered -> a map to lay over the
  answer's own: its type is never guessed (nosniff); one that is a document of its own
  is sandboxed — given an origin of its own, where no script runs — so that nothing
  uploaded or cached runs as the viewer (its cookie, its capability); and one of a
  script's type is answered as text, so that no page can name it as its script (the
  viewer's policy allows the origin's own files: the knowledge base's are not the
  viewer's)."
  [content-type]
  (let [type (media-type content-type)]
    (cond-> (:nosniff policy)
      ((:documents policy) type) (assoc csp (:file policy))
      ((:scripts policy) type)   (assoc "Content-Type" (:inert policy)))))

(defn guard
  "The headers every answer is given -> a map to lay over the answer's own. `answer`:

    :type          its Content-Type
    :policy        the Content-Security-Policy it already says (a knowledge-base file's,
                   `file`): kept
    :scripts       the hashes of the frame's own inline scripts, for a page of the viewer
    :report-only?  the viewer's policy is only reported, not enforced (the viewer's
                   script being worked on)

  Its type is never guessed (nosniff); a page of the viewer runs only the viewer's
  scripts (`viewer-policy`); JSON and text run nothing."
  [{:keys [type scripts report-only?] own :policy}]
  (let [type (media-type type)]
    (cond-> (:nosniff policy)
      own (assoc csp own)
      (and (not own) (= "text/html" type))
      (assoc (if report-only? (str csp "-Report-Only") csp) (viewer-policy scripts))
      (and (not own) ((:quiet-types policy) type))
      (assoc csp (:quiet policy)))))

(defn answer
  "The headers of an answer that is one of a kept copy's (the share edge mirror's) -> a
  map to lay over its own: `file` for a file of the knowledge base (`:file?`, as the
  server that drew the copy said of it), and `guard` for all — what the server lays
  over the same answer in two steps."
  [{:keys [type file? scripts]}]
  (let [own (when file? (file type))]
    (merge (guard {:type (get own "Content-Type" type) :policy (get own csp) :scripts scripts})
           own)))
