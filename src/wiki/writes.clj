(ns wiki.writes
  "Writes sent with an id, applied at most once (spec/sync/SyncWrites.tla; wiki page
  sync-spec). A native app keeps what is written while the server is away and sends it
  when it is back, again and again until it is answered; each write carries an id made
  on the device (the request header `Write-Id`), and here is what the server does with
  it: the write is applied once however often and in whatever order it arrives, and a
  write seen before is answered again with what it was answered the first time.

  Three things make that so.

  The record: `writes/<YYYY-MM>.jsonl`, a file a month, a line for each write that was
  applied or met a conflict — {\"id\" \"status\" \"outcome\" \"body\"}, the answer as it
  was given. It is in the checkout beside what the writes wrote and is committed with
  it, so it is there after a clone and after the graph's store is lost and made again;
  nothing of it is in the store. Append-only and `merge=union` (.gitattributes), as the
  journals are: two branches' records merge into both. An id on two lines is one write
  handled on two branches: applied on either, it is applied. A line holds the id and
  the route's own answer — no token, no endpoint, nothing of who sent it. A refusal
  (the device may not, or the request is malformed) is never recorded: only what is
  applied or in conflict is an id's outcome for good.

  The exclusion (`excluding`): one write at a time in a lane — the checkout's, in which
  every write that only writes files is; a route that does slow work (a git commit) has
  a lane of its own, so that it holds up no one else's write — in this server and, by a
  lock on a file, among servers on one checkout. Under it a write's authority is asked
  again, its id looked up, the write applied and its outcome recorded, so two requests
  with one id arriving together apply once.

  The journal (`.wiki-ingest/writes/undo/<lane>`, local state): applying a write and
  recording it are several files, and the server may stop between any two. Before a
  write with an id changes a file, what the file held is kept (`step!`, called by
  whatever writes a file of the checkout). What it adds to a journal of the knowledge
  base — a fact, a log entry: append-only, a line once written never taken back — is
  not added as the route asks (`append!`) but kept, and added when the route has
  answered: the last files written before the line in the record. So a write goes one
  of two ways from wherever the server stopped. Before the route's answer is kept, no
  journal holds anything of it: each file is put back as it was, and the write, sent
  again, is applied afresh. After it, the write goes forward: the entries not yet in
  their journals are added and the write is recorded as applied, with the answer it
  would have been given — unless something remains to be added and the authority the
  write came under has ended meanwhile (a device revoked while the server was down):
  nothing of a revoked device is applied after its revocation, so that write is put
  back like one whose answer was never kept. A journal found when a lane is next
  taken — at the start of a server, before anything is served — is settled so. A
  write the route refuses or fails is put back the same way, and its entries are
  never added. A file is put back only where it still holds what this write left in
  it: one that was changed since is left alone, and the write is then recorded as a
  conflict that names it (`left`) — it may be partly applied, and the device is told.

  What can neither be put back nor be left out — a git commit: a branch only grows —
  is done after that too (`later!`): the route names it, with the data it needs, and
  it is done when the route has answered and the journals hold their entries; one the
  server stopped before finishing is done as it starts again, by what is registered
  for its name (`later-kind!`), which may then find it done already.

  A write sent with no id has no record, and most have no journal: they are as they
  ever were. The slow ones — an upload filed, an answer filed, a UI saved, which no
  client sends with an id — are kept whole by a journal all the same (`whole!`)."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.trace :as trace]
            [wiki.namespaces :as nss])
  (:import (java.io File RandomAccessFile)
           (java.nio.channels FileChannel)
           (java.nio.file CopyOption Files OpenOption StandardCopyOption StandardOpenOption)
           (java.security DigestInputStream MessageDigest)
           (java.time YearMonth)))

(def id-header "The request header that carries a write's id." "write-id")

(def outcome-header "The response header that says what became of a write sent with an id." "Write-Outcome")

(def dir "Where the record is: a file a month, under the root, committed." "writes")

(def ^:private state "The exclusion's lock and the journal: local state, gitignored." ".wiki-ingest/writes")

(def ^:private ours-within
  "How long after a step was journalled (ms) a file it names can have been written by
  that step: a file written later than this was written by someone else."
  10000)

(defn valid-id?
  "Is `id` something a record's line can hold as an id: short, with no space?"
  [id]
  (boolean (and (string? id) (re-matches #"[A-Za-z0-9._:-]{1,128}" id))))

(defn outcome
  "What an answer's status says became of a write: \"applied\" (2xx), \"conflict\" (409:
  the route's compare failed), \"refused\" (any other 4xx: the device may not, or the
  request is malformed), or nil — a 5xx is no outcome, and the device sends again."
  [status]
  (cond (not (integer? status)) nil
        (<= 200 status 299)     "applied"
        (= 409 status)          "conflict"
        (<= 400 status 499)     "refused"
        :else                   nil))

(defn marked
  "The answer `resp` to a write sent with an id, saying its outcome in a header."
  [resp]
  (if-let [o (and (map? resp) (outcome (:status resp)))]
    (assoc-in resp [:headers outcome-header] o)
    resp))

;; ------------------------------------------------------------------ fault points

(def ^:dynamic *fault*
  "(fn [point]), called at each point between two steps of handling a write with an id:
  :begun (the journal is open, nothing is changed), [:step n] (the nth change of files
  is about to be made, what they held is kept), :applied (the route has answered,
  nothing says so), :answered (its answer is kept: from here the write goes forward),
  [:append n] (the nth entry is about to be added to its journal), :appended (they all
  are; nothing is recorded), [:later n] (the nth thing that follows is about to be
  done), :recorded (the outcome is in the record, the journal still
  there), :cleared (the journal is gone, nothing is answered yet). A test binds it to
  throw where the server is to stop; nothing else sets it."
  nil)

(defn- fault! [point] (when *fault* (*fault* point)))

;; ------------------------------------------------------------------ files

(defn- sha
  "The SHA-256 of a file's bytes in hex, or nil where there is no file."
  [^File f]
  (when (.isFile f)
    (let [digest (MessageDigest/getInstance "SHA-256")]
      (with-open [in (DigestInputStream. (io/input-stream f) digest)]
        (io/copy in (java.io.OutputStream/nullOutputStream)))
      (apply str (map #(format "%02x" %) (.digest digest))))))

(defn- append-line!
  "Add one line to the end of `f`, on a line of its own whatever `f` ends with, and
  have it on the disk before returning."
  [^File f ^String line]
  (io/make-parents f)
  (with-open [raf (RandomAccessFile. f "rw")
              _   (.lock (.getChannel raf))]
    (let [n   (.length raf)
          nl? (or (zero? n) (do (.seek raf (dec n)) (= 10 (.read raf))))]
      (.seek raf n)
      (.write raf (.getBytes (str (when-not nl? "\n") line "\n") "UTF-8"))
      (.force (.getChannel raf) true))))

(defn- lines-of
  "The lines of `f` that read as a JSON object (a line cut short is none)."
  [^File f]
  (keep (fn [line] (try (let [m (json/read-str line)] (when (map? m) m)) (catch Exception _ nil)))
        (str/split-lines (slurp f :encoding "UTF-8"))))

;; ------------------------------------------------------------------ the record

(defonce ^{:private true :doc "root -> {a month's file name -> {:stamp [length modified] :entries {id entry}}}"}
  records (atom {}))

(defn forget!
  "Forget what was read of the record: it is read again from its files when next asked
  (what a server that starts has: nothing)."
  []
  (reset! records {})
  nil)

(defn- root-key [] (.getAbsolutePath ^File nss/*root*))

(defn- better
  "Of two lines for one id (two branches' records merged), the one that stands: a
  write applied on either branch is applied."
  [a b]
  (cond (nil? a) b
        (nil? b) a
        (= "applied" (:outcome a)) a
        (= "applied" (:outcome b)) b
        :else a))

(defn- entries-of [^File f]
  (reduce (fn [m line]
            (let [id (get line "id")
                  e  {:status (get line "status") :outcome (get line "outcome") :body (get line "body")}]
              (if (and (string? id) (integer? (:status e)) (#{"applied" "conflict"} (:outcome e)))
                (update m id better e)
                m)))
          {} (lines-of f)))

(defn- month-entries
  "A month's entries, read again only when its file is not as it was last read."
  [^File f]
  (let [stamp [(.length f) (.lastModified f)]
        held  (get-in @records [(root-key) (.getName f)])]
    (if (= stamp (:stamp held))
      (:entries held)
      (let [entries (entries-of f)]
        (swap! records assoc-in [(root-key) (.getName f)] {:stamp stamp :entries entries})
        entries))))

(defn- record-files []
  (sort-by #(.getName ^File %)
           (filter #(re-matches #"\d{4}-\d{2}\.jsonl" (.getName ^File %))
                   (or (.listFiles (nss/file dir)) []))))

(defn recorded
  "What the record holds for a write's id -> {:status :outcome :body}, or nil."
  [id]
  (locking records
    (reduce better nil (keep #(get (month-entries %) id) (record-files)))))

(defn- record!
  "Add a write's outcome to this month's file -> the entry."
  [id status outcome body]
  (locking records ; (writes of two lanes are recorded in the one file)
    (let [f (nss/file dir (str (YearMonth/now) ".jsonl"))
          e {:status status :outcome outcome :body body}
          ;; (read first, if it was not: what is held of the file must be all of it)
          entries (if (.isFile f) (month-entries f) {})]
      (append-line! f (json/write-str (array-map "id" id "status" status "outcome" outcome "body" body)
                                      :escape-slash false :escape-unicode false))
      (swap! records assoc-in [(root-key) (.getName f)]
             {:stamp [(.length f) (.lastModified f)] :entries (update entries id better e)})
      e)))

;; ------------------------------------------------------------------ the journal

(def ^{:private true :dynamic true :doc "The lane this thread holds (`excluding`), or nil."} *lane* nil)

(def ^{:private true :dynamic true
       :doc "While a write with an id is being applied on this thread: an atom of {:n the
            steps journalled :k the files kept :open [{:k :file}], the files of the step
            being written, :appends [{:k :path :entry :separator}], the entries kept for
            the journals, :laters [{:k :kind :data :f}], what follows the answer}."}
  *journal* nil)

(defn- undo-file ^File [& parts] (apply nss/file state "undo" *lane* parts))

(defn- say! [m] (append-line! (undo-file "journal") (json/write-str m :escape-slash false)))

(defn- rel
  "A file's path as the journal names it: from the root where it is under it."
  [^File f]
  (let [root (.normalize (.toPath (.getAbsoluteFile ^File nss/*root*)))
        p    (.normalize (.toPath (.getAbsoluteFile f)))]
    (str (if (.startsWith p root) (.relativize root p) p))))

(defn written!
  "Say what the step being written left in its files: the step is done. The next
  step says it of the one before, and the route's answer of the last; what does
  something slow after writing a file (a git commit) says it itself, so that a file
  someone else changes meanwhile is never taken for this write's."
  []
  (when *journal*
    (doseq [{:keys [k file]} (:open @*journal*)]
      (say! {"seal" k "post" (sha file)}))
    (swap! *journal* dissoc :open))
  nil)

(defn step!
  "Called by whatever writes a file of the checkout, immediately before it changes
  `f` (writes it, moves another into its place, moves or deletes it; a move changes
  two, and names both). While a write with an id is being applied on this thread,
  what each file holds now is kept, so that the change can be undone if the write is
  not recorded; at any other time it does nothing."
  [f & more]
  (when *journal*
    (written!)
    (let [n (inc (:n @*journal*))]
      (doseq [f (cons f more)]
        (let [f   (io/file f)
              k   (inc (:k @*journal*))
              pre (sha f)]
          (when pre
            (io/make-parents (undo-file (str k)))
            (Files/copy (.toPath f) (.toPath (undo-file (str k)))
                        ^"[Ljava.nio.file.CopyOption;" (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING])))
          (say! {"file" k "path" (rel f) "pre" pre "mtime" (when pre (.lastModified f))})
          (swap! *journal* #(-> % (assoc :k k) (update :open (fnil conj []) {:k k :file f})))))
      (swap! *journal* assoc :n n)
      (fault! [:step n])))
  nil)

(defn moving!
  "Called immediately before the file `from` is moved to `to`, where nothing is: a step
  as `step!`'s, for a file that may be large and may go where only its owner writes
  (raw/). Nothing is copied: put back, the file is moved back, and only the file that
  was moved — `from` still there says it never was, and what is at `to` is then someone
  else's. The directory `to` is in goes with it where this step is what made it."
  [from to]
  (when *journal*
    (written!)
    (let [n (inc (:n @*journal*)) from (io/file from) to (io/file to)]
      (say! {"move" n "from" (rel from) "to" (rel to) "sha" (sha from)
             "made" (not (.exists (.getParentFile (.getAbsoluteFile to))))})
      (swap! *journal* assoc :n n)
      (fault! [:step n])))
  nil)

(defn- journalled
  "The journal as it was left -> {:id (nil: sent with none) :at (when it was last
  written) :files [{:k :path :pre :mtime, and :post where its step was sealed} or, of a
  file moved, {:from :to :sha :made}], the last first, :answer {\"status\" \"body\"}
  where the route's answer was kept (its body as what followed left it), :appends [{:k
  :path :entry :separator, and :from where adding it was begun}], :laters [{:k :kind
  :data :begun? :done?}], :pairing the name of the authority it came under, where it had
  one}, or nil."
  []
  (let [j (undo-file "journal")]
    (when (.isFile j)
      (let [lines (lines-of j)
            seals (into {} (for [l lines :when (contains? l "seal")] [(get l "seal") (get l "post")]))
            froms (into {} (for [l lines :when (contains? l "adding")] [(get l "adding") (get l "from")]))
            begun (set (keep #(get % "doing") lines))
            done  (into {} (for [l lines :when (contains? l "did")] [(get l "did") (get l "body")]))
            answer (some #(get % "answer") lines)]
        {:id      (some #(get % "id") lines)
         :pairing (some #(get % "pairing") lines)
         :at      (.lastModified j)
         :files   (reverse (for [l lines :when (or (contains? l "file") (contains? l "move")) :let [k (get l "file")]]
                             (if (contains? l "move")
                               {:from (get l "from") :to (get l "to") :sha (get l "sha") :made (get l "made")}
                               (cond-> {:k k :path (get l "path") :pre (get l "pre") :mtime (get l "mtime")}
                                 (contains? seals k) (assoc :post (get seals k))))))
         :answer  (cond-> answer (seq done) (assoc "body" (get done (apply max (keys done)))))
         :laters  (vec (for [l lines :when (contains? l "later") :let [k (get l "later")]]
                         {:k k :kind (get l "kind") :data (get l "data") :begun? (contains? begun k) :done? (contains? done k)}))
         :appends (vec (for [l lines :when (contains? l "append") :let [k (get l "append")]]
                         (cond-> {:k k :path (get l "path") :entry (get l "entry") :separator (get l "separator")}
                           (contains? froms k) (assoc :from (get froms k)))))}))))

;; ------------------------------------------------------------------ what is appended

(def ^:private appending (Object.))

(defn- append-now!
  "Add `entry` to the end of `f` (after `separator`, where the file holds anything).
  The file is locked while its end is read and the entry written: other threads of
  the server and other processes (a session's `wiki append-fact`) append to it too,
  and one that read the file before another wrote it would write the other's entry
  away."
  [^File f ^String entry separator]
  (io/make-parents f)
  (locking appending
    (with-open [raf (RandomAccessFile. f "rw")
                _   (.lock (.getChannel raf))]
      (let [n   (.length raf)
            nl? (or (zero? n) (do (.seek raf (dec n)) (= 10 (.read raf))))]
        (.seek raf n)
        (.write raf (.getBytes (str (when-not nl? "\n") (when (pos? n) separator) entry) "UTF-8"))))))

(defn append!
  "Add `entry` to the end of `f`, a file that is only ever added to (a journal's:
  wiki.journal), after `separator` where the file holds anything. While a write with
  an id is being applied on this thread the entry is only kept: it is added when the
  route has answered, the last thing written before the write is recorded — so a
  journal never holds a line of a write that was not applied, and none is ever taken
  back out of one."
  [f ^String entry separator]
  (if *journal*
    (let [a {:k (inc (count (:appends @*journal*))) :path (rel (io/file f)) :entry entry :separator separator}]
      (say! {"append" (:k a) "path" (:path a) "entry" entry "separator" separator})
      (swap! *journal* update :appends conj a))
    (append-now! (io/file f) entry separator))
  nil)

(defn- there?
  "Does `f` hold `entry` at or after its byte `from`?"
  [^File f from ^String entry]
  (and (.isFile f)
       (> (.length f) (long from))
       (with-open [raf (RandomAccessFile. f "r")]
         (let [bs (byte-array (- (.length raf) (long from)))]
           (.seek raf (long from))
           (.readFully raf bs)
           (str/includes? (String. bs "UTF-8") entry)))))

(defn- add-kept!
  "Add the entries a write kept (`append!`) to their files, in order: each unless it
  was begun (`:from`, the length its file had then) and is there."
  [appends]
  (doseq [{:keys [k path entry separator from]} appends
          :let [f (nss/file path)]]
    (when-not (and from (there? f from entry))
      (say! {"adding" k "from" (.length f)})
      (fault! [:append k])
      (append-now! f entry separator))))

;; ------------------------------------------------------------------ what follows

(defonce ^{:private true :doc "name -> (fn [data body]) -> the answer's body, as it is then"}
  later-kinds (atom {}))

(defn later-kind!
  "Say how what is named `kind` is done where the server stopped before it was: `f` is
  (fn [data body]) -> the body of the write's answer, `data` and `body` as `later!` was
  given them (JSON). It may have been done already, whole or in part."
  [kind f]
  (swap! later-kinds assoc kind f)
  nil)

(defn later!
  "Something a route does that cannot be put back, `kind` with its `data` (JSON), done
  once the write stands -> the body of the route's answer: (f data body), `f` what is
  registered for `kind` unless it is given (what only the request under way can do).
  While a write that is kept whole is being applied on this thread it is only kept, and
  `body` is answered as it is: it is done, in its turn, when the route has answered,
  and gives the answer its body then. At any other time it is done now."
  ([body kind data] (later! body kind data (get @later-kinds kind)))
  ([body kind data f]
   (if *journal*
     (let [k (inc (count (:laters @*journal*)))]
       (say! {"later" k "kind" kind "data" data})
       (swap! *journal* update :laters conj {:k k :kind kind :data data :f f})
       body)
     (f data body))))

(defn- follow!
  "Do what follows a write, in order: each that is not done -> the answer's body."
  [laters body]
  (reduce (fn [body {:keys [k kind data f done?]}]
            (if done?
              body
              (do (fault! [:later k])
                  (say! {"doing" k})
                  (let [body ((or f (get @later-kinds kind)) data body)]
                    (say! {"did" k "body" body})
                    body))))
          body laters))

(defn- move-back!
  "A file moved, where it was -> nil, or the path of what is there in its place."
  [{:keys [from to made] :as moved}]
  (let [f (nss/file from) t (nss/file to)]
    (cond
      (.exists f) nil ; (it never was moved)
      (not= (:sha moved) (sha t)) to
      :else (do (io/make-parents f)
                (Files/move (.toPath t) (.toPath f) (into-array CopyOption []))
                (when made (.delete (.getParentFile t))) ; (deleted only where it is empty)
                nil))))

(defn- put-back!
  "A file as it was before its step."
  [{:keys [k path pre mtime]}]
  (let [f (nss/file path)]
    (if (nil? pre)
      (.delete f)
      (let [tmp (File. (.getParentFile f) (str "." (.getName f) ".undo"))]
        (io/make-parents f)
        (Files/copy (.toPath (undo-file (str k))) (.toPath tmp)
                    ^"[Ljava.nio.file.CopyOption;" (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))
        (when mtime (.setLastModified tmp mtime))
        (Files/move (.toPath tmp) (.toPath f)
                    ^"[Ljava.nio.file.CopyOption;" (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))))

(defn- undo!
  "Put back every file the journal kept, the last first -> the paths that
  could not be: a file is put back only where it holds what its step left in it (a
  sealed step: exactly that; the step that was being written when the server stopped:
  whatever it holds, unless it was written later than that step could have), and only
  from a copy that is what was kept."
  [{:keys [at files]}]
  (vec (keep (fn [{:keys [k path pre] :as kept}]
               (if (:to kept)
                 (move-back! kept)
                 (let [f   (nss/file path)
                       now (sha f)]
                   (cond
                     (= now pre) nil
                     (and pre (not= pre (sha (undo-file (str k))))) path
                     (if (contains? kept :post)
                       (= now (:post kept))
                       (or (nil? now) (<= (.lastModified f) (+ at ours-within))))
                     (do (put-back! kept) nil)
                     :else path))))
             files)))

(defn- clear!
  "The journal and what it kept, gone."
  []
  (let [d (undo-file)]
    (doseq [^File f (reverse (file-seq d))] (.delete f))))

(defn- left-behind
  "The answer to a write that could not be put back: a conflict that says so."
  [paths]
  {:status 409
   :body   {"error" (str "the server could not finish this write and could not put back what it had written ("
                         (str/join ", " paths) " changed meanwhile): it may be partly applied — look before doing it again")
            "left"  paths}})

(defonce ^{:private true :doc "(fn [pairing]) -> does the authority of that name still stand?"}
  standing (atom (constantly true)))

(defn standing!
  "Say how it is known whether the authority a write came under still stands: `f` is
  (fn [pairing]) -> true or false, `pairing` the name `handle!` was given for the
  write. Asked of a write the server had begun when it stopped (`recover!`)."
  [f]
  (reset! standing f)
  nil)

(defn- forward?
  "Does a write whose answer was kept go forward? Where nothing remains to be added
  to a journal or done after it, it was applied, whole, before the server stopped —
  before anything that happened since. Where something remains it would be applied now:
  only under an authority that still stands. (One with an entry already in a journal,
  or with something that follows it begun, goes forward whatever: a journal's line and
  a commit are never taken back, and no route adds two.)"
  [{:keys [pairing appends laters]}]
  (let [added (filter (fn [{:keys [path entry from]}] (and from (there? (nss/file path) from entry))) appends)]
    (boolean (or (and (= (count added) (count appends)) (every? :done? laters))
                 (seq added)
                 (some :begun? laters)
                 (nil? pairing)
                 (@standing pairing)))))

(defn- recover!
  "Settle a write that was begun in this lane and never finished (the server stopped).
  One that was recorded was applied, and only its journal is left. One whose answer
  was kept goes forward (`forward?`): what it kept for the journals is added, where
  it is not there, what follows it is done, and it is recorded as applied. Any other is
  put back — no journal holds anything of it — and nothing is recorded: sent again it
  is handled afresh, and a device revoked meanwhile is refused. One sent with no id
  goes the same ways and is recorded nowhere: what of it could not be put back is said
  where the server says its errors."
  []
  (when-let [{:keys [id answer appends laters] :as j} (journalled)]
    (cond
      (and id (recorded id)) nil
      (and answer (forward? j))
      (let [_    (add-kept! appends)
            body (follow! laters (get answer "body"))]
        (when id (record! id (get answer "status") "applied" body))
        (trace/emit! (if id {:act "Handle" :id id :outcome "applied" :again false} {:act "Edit"})))
      :else
      (when-let [left (seq (undo! j))]
        (let [{:keys [status body]} (left-behind (vec left))]
          (if id
            (do (record! id status "conflict" body)
                (trace/emit! {:act "Handle" :id id :outcome "conflict" :again false}))
            (binding [*out* *err*] (println (get body "error")))))))
    (clear!)))

;; ------------------------------------------------------------------ the exclusion

(def lane "The lane of the writes that only write files of the checkout." "checkout")

(defonce ^{:private true :doc "lane -> what its threads wait on"} monitors (atom {}))

(defn excluding
  "(f), run while no other write of `lane` is: of this server's threads, and of another
  server's on the same checkout (a lock on a file). A write left begun in the lane by a
  server that stopped is settled first (`recover!`)."
  [lane f]
  (if (= lane *lane*)
    (f)
    (let [monitor (get (swap! monitors update lane #(or % (Object.))) lane)
          lock    (nss/file state (str lane ".lock"))]
      (locking monitor
        (io/make-parents lock)
        (with-open [ch (FileChannel/open (.toPath lock)
                                         (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
          (let [l (.lock ch)]
            (try (binding [*lane* lane]
                   (recover!)
                   (f))
                 (finally (.release l)))))))))

(defn settle!
  "Settle what a server that stopped left begun, in every lane: what a server does as
  it starts, before it serves anything."
  []
  (doseq [l (distinct (cons lane (for [^File d (.listFiles (nss/file state "undo")) :when (.isDirectory d)]
                                   (.getName d))))]
    (excluding l (fn [] nil))))

(defn plain!
  "A write sent with no id: (f) while no other write of `lane` is, and nothing else —
  no record, no journal -> its answer. One that is applied is said to the trace as the
  \"Edit\" it is to a device's writes: a change made at the server meanwhile."
  [lane f]
  (excluding lane
             (fn []
               (let [resp (f)]
                 (when (and (map? resp) (= "applied" (outcome (:status resp))))
                   (trace/emit! {:act "Edit"}))
                 resp))))

;; ------------------------------------------------------------------ a write kept whole

(defn refused!
  "A write sent with `id` that was refused for want of authority before its turn came
  (a device not paired): nothing is looked up or recorded -> the refusal `resp`."
  [id resp]
  (trace/emit! {:act "Handle" :id id :outcome "refused" :again false})
  resp)

(defn- answer
  "A recorded entry as the answer it was."
  [{:keys [status body]}]
  {:status  status
   :headers {"Content-Type" "application/json; charset=utf-8"}
   :body    (json/write-str body)})

(defn- body-of
  "What an answer's body says, where it is JSON."
  [resp]
  (let [b (:body resp)]
    (when (string? b) (try (json/read-str b) (catch Exception _ nil)))))

(defn- apply-whole!
  "Apply a write by `f`, (fn []) -> the route's answer, keeping in the lane's journal
  what it takes to put it back or to carry it through -> its answer. One the answer says
  is applied adds what it kept for the journals (`append!`) and does what follows it
  (`later!`); one that is not leaves nothing it wrote behind and does neither. The
  journal is left for whoever called to clear. `id` and `pairing` are as `handle!`'s."
  [id pairing f]
  (let [journal (atom {:n 0 :k 0 :appends [] :laters []})
        resp    (binding [*journal* journal]
                  (say! (let [p (pairing)] (cond-> {"id" id} p (assoc "pairing" p))))
                  (fault! :begun)
                  (let [resp (f)]
                    (fault! :applied)
                    (written!)
                    resp))]
    (if (= "applied" (outcome (:status resp)))
      ;; forward from here: the answer kept, then the journals' entries, then what follows
      (let [body (body-of resp)
            {:keys [appends laters]} @journal]
        (say! {"answer" {"status" (:status resp) "body" body}})
        (fault! :answered)
        (add-kept! appends)
        (fault! :appended)
        (if (seq laters)
          (assoc resp :body (json/write-str (follow! laters body)))
          resp))
      (if-let [left (seq (undo! (journalled)))]
        (answer (left-behind (vec left)))
        resp))))

(defn whole!
  "A write sent with no id that is kept whole: `plain!`, with a journal — wherever the
  server stops, all of it is there when it starts again or none of it. Nothing is
  recorded: sent again it is another write. `pairing` is as `handle!`'s."
  [lane pairing f]
  (plain! lane (fn []
                 (let [resp (apply-whole! nil pairing f)]
                   (clear!)
                   (fault! :cleared)
                   resp))))

(defn handle!
  "Handle a write sent with `id`, one step while no other write of `lane` is -> its
  answer. `admit` is (fn []) -> nil where the authority the request came under still
  stands, else the refusal to answer: asked first, and of a request it refuses nothing
  is looked up, applied or recorded. `pairing` is (fn []) -> the name of that
  authority, or nil for none: kept in the write's own journal (local state, gone when
  the write is settled) and nowhere else, so that a write the server had begun when
  it stopped is not finished for a device revoked since (`standing!`). A write whose
  id is in the record is answered again from it and nothing is applied. Any other is
  applied by `f`, (fn []) -> the route's answer, which asks the route's own authority
  again as it does for any request; what the answer's status says became of it
  (`outcome`) is recorded where it is applied or a conflict. One that is applied adds
  what it kept for the journals (`append!`) and is then recorded; one that is not
  leaves nothing it wrote behind and adds nothing. Each write handled is said to the
  trace (co.fwoar.moldable.trace: \"Handle\")."
  [id lane admit pairing f]
  (excluding
   lane
   (fn []
     (if-let [refusal (admit)]
       (do (trace/emit! {:act "Handle" :id id :outcome "refused" :again false})
           refusal)
       (if-let [e (recorded id)]
         (do (trace/emit! {:act "Handle" :id id :outcome (:outcome e) :again true})
             (answer e))
         (let [resp (apply-whole! id pairing f)
               said (outcome (:status resp))]
           (when (#{"applied" "conflict"} said)
             (record! id (:status resp) said (body-of resp)))
           (when said
             (trace/emit! (cond-> {:act "Handle" :id id :outcome said :again false}
                            ;; (refused for what it asks, whoever asks: SyncWrites' "void")
                            (= "refused" said) (assoc :void true))))
           (fault! :recorded)
           (clear!)
           (fault! :cleared)
           resp))))))
