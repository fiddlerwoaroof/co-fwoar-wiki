(ns wiki.frame-transcribe
  "A transcription made from page images, as a world proposes it and `frame write` files
  it ([[facts#9ab23d8f]], ticket:0f6e38a3): a scan with no text layer transcribed, or a
  garbled extraction corrected, by a world that was shown the pages (view_page) — a
  proposal of kind `source` (:slot/makes), checked by the validators of its prototype
  (frame:proposal-source, libs/wiki/resources/wiki/frame-proposals.json), which are
  registered here, and the stereotype transcribe-pages
  (libs/wiki/resources/wiki/frame-transcribe-pages.json).

  An extraction in sources/ is never regenerated or written over: it is cited by page
  and line. So a transcription is always a new file, where `wiki.extract/transcription-path`
  says — the path `extract` would have written, where the document has no extraction (a
  scan, which `extract` refuses), else beside the extraction as `<stem>.corrected.txt`
  (`-2`, … for a later one); the extraction it corrects is kept, and what cites it
  still holds.

  A world does not write the file: it gives its pages, each transcribed from the page
  image (its text, or why it is illegible) or, in a correction, kept from what it
  corrects (`\"from\": \"extraction\"`, its text taken from there verbatim, never
  retyped); the file is made of them here (`compose`), the same text for the checks
  and for the writer: a statement above the first page that it was transcribed from
  the page images and of which pages, then each page under its `--- page N ---` marker,
  a page transcribed from its image opening with a line that says so (the viewer shows
  what is under the markers only)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.extract :as extract]
            [wiki.frame-proposals :as proposals]
            [wiki.namespaces :as nss]
            [wiki.plugin :as plugin]
            [wiki.text :as text]))

;; ------------------------------------------------------------------ pages

(def marker-rx #"(?m)^--- page (\d+) ---$")

(defn split-pages
  "An extraction's text split at its `--- page N ---` markers -> {n text}, each page's
  text as `extract` wrote it (from the line under its marker to the newline before the
  next marker); what is above the first marker is left out."
  [s]
  (let [s  (str s)
        ms (loop [m (re-matcher marker-rx s) out []]
             (if (.find m) (recur m (conj out [(parse-long (.group m 1)) (.start m) (.end m)])) out))]
    (into (sorted-map)
          (for [[[n _ end] nxt] (map vector ms (concat (rest ms) [nil]))
                :let [from (min (count s) (inc end))
                      to   (if nxt (second nxt) (count s))
                      body (subs s from (max from to))]]
            [n (if (str/ends-with? body "\n") (subs body 0 (dec (count body))) body)]))))

(defn source-path
  "A transcription's ref as a world writes it — source:x.txt, [[source:x.txt]] or
  sources/x.txt — as its path under sources/, or nil."
  [ref]
  (let [r (proposals/strip-ref ref)]
    (cond (str/starts-with? r "source:") (subs r 7)
          (str/starts-with? r "sources/") (subs r 8)
          :else nil)))

(defn raw-rel
  "The document a transcription is of — raw:x.pdf, [[raw:x.pdf]] or raw/x.pdf — as its
  path under raw/, or nil."
  [ref]
  (let [r (proposals/strip-ref ref)]
    (cond (str/starts-with? r "raw:") (subs r 4)
          (str/starts-with? r "raw/") (subs r 4)
          :else nil)))

(defn document-pages
  "How many pages the document of raw/ at `rel` has as images: a PDF's pages, 1 for an
  image file, nil for anything else (or a file that is not there)."
  [rel]
  (let [f (nss/file "raw" rel)]
    (when (.isFile f)
      (cond (str/ends-with? (str/lower-case rel) ".pdf") (extract/pdf-page-count f)
            (extract/image-type (.getName f)) 1
            :else nil))))

(defn- from-of [p] (let [f (get p "from")] (if (or (nil? f) (= "" f)) "image" (str f))))

(defn- illegible-of [p] (let [i (get p "illegible")] (when (and (string? i) (not (str/blank? i))) i)))

(def from-image-line "The line that opens a page transcribed from its image." "[transcribed from the page image]")

(defn- page-list [ns] (str/join ", " ns))

(defn compose
  "The file a transcription item `it` is filed as, its pages in order: a statement of
  what it is, then each page under its marker. A page from the extraction it corrects
  is that page's text as `old` (the corrected file's text) has it. `world`, the world
  that made it (named in the statement, where given)."
  [it old world]
  (let [rel    (raw-rel (get it "of"))
        corr   (some-> (get it "corrects") proposals/strip-ref)
        pages  (filter map? (let [ps (get it "pages")] (if (sequential? ps) ps [])))
        imgs   (keep #(when (= "image" (from-of %)) (get % "page")) pages)
        kept   (keep #(when (= "extraction" (from-of %)) (get % "page")) pages)
        oldp   (split-pages old)]
    (str "Transcribed from the page images of raw/" rel ", not extracted from a text layer"
         (when world (str ", by the world " world))
         ": " (if (= 1 (count imgs)) "page " "pages ") (page-list imgs) "."
         (when corr
           (str " It corrects " corr (when (seq kept) (str ", whose text it keeps unchanged on "
                                                           (if (= 1 (count kept)) "page " "pages ") (page-list kept)))
                "; " corr " is kept as it was, and what cites it still holds."))
         " [illegible] marks what could not be read, [?] a doubtful reading.\n"
         (apply str
                (for [p pages :let [n (get p "page")]]
                  (str "--- page " n " ---\n"
                       (if (= "extraction" (from-of p))
                         (get oldp n "")
                         (str from-image-line "\n"
                              (if-let [why (illegible-of p)]
                                (str "[illegible: " why "]")
                                (str/trim (str (get p "text"))))))
                       "\n"))))))

(defn old-text
  "The text of what a transcription item corrects (a source: ref), or nil."
  [it]
  (when-let [p (some-> (get it "corrects") source-path)]
    (let [f (nss/file "sources" p)] (when (.isFile f) (text/read-text f)))))

;; ------------------------------------------------------------------ the validators

(defn- item-fn!
  [name doc check]
  (plugin/validator! name {:doc doc :item? true :run (fn [{:keys [item] :as ctx}] (vec (check item ctx)))}))

(defn- shaped? [it] (and (map? it) (source-path (get it "ref")) (raw-rel (get it "of")) (sequential? (get it "pages"))))

(item-fn! "source-object" "Of a proposed transcription: an object with its \"ref\" (a source: ref), the document it is \"of\" (a raw: ref) and its \"pages\" (a list)."
  (fn [it _]
    (when-not (shaped? it)
      ["each item is an object with \"ref\" (source:…, where it is filed), \"of\" (raw:…, the document transcribed), \"corrects\" (source:…, or null) and \"pages\" (a list)"])))

(item-fn! "source-path" "Of a proposed transcription: it is filed where wiki.extract/transcription-path says — a new file under sources/, never over one: the extraction's own path where the document has none, else beside it as <stem>.corrected.txt."
  (fn [it _]
    (when (shaped? it)
      (let [p   (source-path (get it "ref"))
            rel (raw-rel (get it "of"))
            {:keys [path]} (extract/transcription-path rel)]
        (cond
          (or (str/includes? p "..") (str/includes? p "|"))
          [(str "source:" p " is no name for a file of sources/")]
          (.exists (nss/file "sources" p))
          [(str "source:" p " exists: an extraction is never written over (it is cited by page and line); file it as source:" path)]
          (not= p path)
          [(str "a transcription of raw:" rel " is filed as source:" path ", not source:" p)])))))

(item-fn! "source-document" "Of a proposed transcription: the document it is of is in raw/, a PDF or an image; it says what it corrects exactly when the document has an extraction (the latest correction, else the extraction)."
  (fn [it _]
    (when (shaped? it)
      (let [rel  (raw-rel (get it "of"))
            f    (nss/file "raw" rel)
            corr (some-> (get it "corrects") proposals/strip-ref not-empty)
            {:keys [corrects]} (extract/transcription-path rel)
            want (some->> corrects (str "source:"))]
        (cond
          (not (.isFile f)) [(str "no document raw:" rel " in raw/")]
          (nil? (document-pages rel)) [(str "raw:" rel " is neither a PDF nor an image (png, jpeg, gif, webp): it has no page images")]
          (and want (not= corr want)) [(str "raw:" rel " has an extraction: the transcription corrects " want " (give it as \"corrects\")")]
          (and (nil? want) corr) [(str "raw:" rel " has no extraction to correct: \"corrects\" is null")])))))

(item-fn! "source-pages" "Of a proposed transcription: every page of the document, from 1, once each and in order — none left out."
  (fn [it _]
    (when (shaped? it)
      (let [n  (document-pages (raw-rel (get it "of")))
            ps (map #(when (map? %) (get % "page")) (get it "pages"))]
        (when n
          (let [want (range 1 (inc n))]
            (cond
              (not-every? integer? ps) ["each page is an object with its \"page\", a number from 1"]
              (= ps want) nil
              :else (let [missing (remove (set ps) want)
                          extra   (remove (set want) ps)
                          dups    (for [[p c] (frequencies ps) :when (> c 1)] p)]
                      [(str "the document has " n (if (= 1 n) " page" " pages") ", each given once and in order"
                            (when (seq missing) (str "; missing: " (page-list missing)))
                            (when (seq extra) (str "; no such page: " (page-list extra)))
                            (when (seq dups) (str "; given twice: " (page-list (sort dups))))
                            (when (and (empty? missing) (empty? extra) (empty? dups)) "; they are out of order"))]))))))))

(item-fn! "source-page-text" "Of a proposed transcription: each page is transcribed from its image (its text, or why it is illegible) or kept from what it corrects (a page that has it); at least one is from its image."
  (fn [it _]
    (when (shaped? it)
      (let [ps   (filter map? (get it "pages"))
            old  (some-> (old-text it) split-pages)
            corr (some-> (get it "corrects") proposals/strip-ref not-empty)]
        (concat
         (for [p ps :let [n (get p "page") from (from-of p)]
               :let [why (cond
                           (not (#{"image" "extraction"} from))
                           (str "page " n ": \"from\" is image or extraction, not " from)
                           (and (= "image" from) (str/blank? (str (get p "text"))) (nil? (illegible-of p)))
                           (str "page " n ": give its text as the image shows it, or say why it is illegible (\"illegible\")")
                           (and (= "extraction" from) (nil? corr))
                           (str "page " n ": kept from the extraction, but the transcription corrects none")
                           (and (= "extraction" from) old (not (contains? old n)))
                           (str "page " n ": " corr " has no page " n " to keep"))]
               :when why]
           why)
         (when (and (seq ps) (not-any? #(= "image" (from-of %)) ps))
           ["no page is transcribed from its image: a correction transcribes at least the pages it corrects"]))))))

(defn viewed-key
  "A view_page argument's document, as a transcription's \"of\" names it: its path under
  raw/ (a source: ref, the document it was extracted from), or nil."
  [ref]
  (let [r (proposals/strip-ref ref)
        r (if (str/starts-with? r "source:") (or (extract/raw-of-source r) r) r)]
    (raw-rel r)))

(defn viewed-pages
  "The pages a world was shown with view_page, from its record's reads -> #{[raw-path
  page]} (an image file's, page 1)."
  [reads]
  (set (for [{:strs [tool arguments image]} reads
             :when (and (= "view_page" tool) (true? image))
             :let [rel (viewed-key (get arguments "ref"))
                   pg  (let [p (get arguments "page")]
                         (cond (number? p) (long p) (string? p) (or (parse-long (str/trim p)) 1) :else 1))]
             :when rel]
         [rel pg])))

(plugin/validator! "source-viewed"
  {:doc "Of a proposed transcription: every page it says is transcribed from its image was shown to the world with view_page."
   :item? true
   :run (fn [{:keys [item viewed]}]
          (cond
            (nil? viewed) {"outcome" "n/a" "why" "what the world was shown is not known here (its log is not filed here)"}
            (not (shaped? item)) []
            :else (let [rel (raw-rel (get item "of"))
                        unseen (for [p (filter map? (get item "pages"))
                                     :when (= "image" (from-of p))
                                     :when (not (contains? viewed [rel (get p "page")]))]
                                 (get p "page"))]
                    (when (seq unseen)
                      [(str "transcribed from images the world was not shown — view_page raw:" rel " page "
                            (page-list unseen) " first")]))))})

(item-fn! "source-text" "Of a proposed transcription: the file it is filed as says it was transcribed from the page images, and has a `--- page N ---` marker for each page, in order."
  (fn [it {:keys [db world]}]
    (when (shaped? it)
      (let [wref (when (and db world) (:node/ref (d/entity db world)))
            t    (compose it (old-text it) wref)
            ns   (keys (split-pages t))
            want (keep #(when (map? %) (get % "page")) (get it "pages"))]
        (concat
         (when-not (str/starts-with? t "Transcribed from the page images of raw/")
           ["the file does not say it was transcribed from the page images"])
         (when (not= ns want) ["the file's page markers are not its pages, in order"]))))))

;; ------------------------------------------------------------------ the world's script

(defn- page-sizes [old]
  (for [[n body] old] [n (count (str/trim body))]))

(defn plan-text
  "What the script transcription-plan says of the document `ref` (raw:…)."
  [ref]
  (let [rel (raw-rel ref)]
    (cond
      (nil? rel) (str "not run: give the document as a raw: ref, not " (pr-str (str ref)))
      (not (.isFile (nss/file "raw" rel))) (str "not run: no document raw:" rel " in raw/")
      :else
      (if-let [n (document-pages rel)]
        (let [{:keys [path corrects]} (extract/transcription-path rel)
              old   (when corrects (split-pages (text/read-text (nss/file "sources" corrects))))
              blank (for [[p c] (page-sizes old) :when (zero? c)] p)]
          (str "raw:" rel " has " (extract/pages-text n) " to see with view_page (from 1). "
               "File the transcription as source:" path
               (if corrects
                 (str ", correcting source:" corrects " (kept as it is: it is never written over); its pages hold "
                      (str/join ", " (for [[p c] (page-sizes old)] (str p ": " c " characters")))
                      (when (seq blank) (str " — blank: " (page-list blank)))
                      ". A page it has right may be kept (\"from\": \"extraction\": its text is taken from there as it is); "
                      "transcribe from its image every page it garbled.")
                 ": it has no extraction (no text layer), so every page is transcribed from its image.")
               " Each page: {\"page\": n, \"from\": \"image\", \"text\": what the image shows} — or \"illegible\": why, where nothing can be read."))
        (str "not run: raw:" rel " is neither a PDF nor an image (png, jpeg, gif, webp): it has no page images")))))

(plugin/script! "transcription-plan"
  {:doc "Say where a transcription of a scan, or a correction of a garbled extraction, from its page images is filed (a new file of sources/, never over one), how many pages the document has, and, where it has an extraction, what each of its pages holds."
   :args [{:name "path" :doc "the document: a raw: ref (raw:x.pdf, raw:x.jpg)"}]
   :run  (fn [{:strs [path]}] (plan-text path))})

(defn file-of "The file a transcription item is filed as (sources/<path>), or nil." [it]
  (some->> (get it "ref") source-path (nss/file "sources") io/file))
