(ns wiki.extract
  "Extract the documents in raw/ for sources/, as Markdown (sources/<same
  basename>.md):

    extract FILE [first [last]] [--all] [--text] [--glyphs PNG] [--glyph N=TEXT ...]
      .pdf            Markdown read from the PDF's fonts (wiki.pdf-markdown), one page
                      at a time, each preceded by `--- page N ---` (pages are 1-based
                      and inclusive); cite as [[source:<name>.md]] (page N). A glyph the
                      fonts give no character for is written `⟦?N⟧`: --glyphs PNG draws
                      them, each in its line, and --glyph 4=P says what one is.
                      --text: PDFBox's plain text, a line for each line
      .html / .htm    Markdown of the page's main content (headings, emphasis,
                      links, lists, quotes, tables; menus and footers left
                      out; --all keeps the whole body); save as
                      sources/<name>.md, cite by paragraph or line
      .webarchive     a Safari web archive (a binary property list): its main
                      resource, decoded by its text encoding, and, when it is
                      HTML, extracted as an .html file is; save as sources/<name>.md
      anything else   whatever Apache Tika can read: Word (.doc, .docx), RTF,
                      OpenDocument, EPUB, ...; Markdown too (Tika's XHTML through
                      the HTML path, whole body); save as sources/<name>.md

    pdf-render FILE OUTDIR [first [last]] [--scale N]
      render pages to <OUTDIR>/<basename>-page-NNN.png, for scanned PDFs with no
      text layer (to read them visually, or OCR them)

  An extraction made before PDFs were Markdown is sources/<name>.txt, and stays.

  PDFs go through PDFBox, HTML through jsoup (both arrive with Tika), everything
  else through Tika's auto-detecting parser. Unlike the scripts these replace,
  nothing here depends on the host: the Word path no longer needs macOS's textutil.

  The text is NOT the same, line for line, as what the Python extractors produced
  (pypdf, BeautifulSoup, textutil). Existing sources/ files are cited by page and
  line, so they must not be regenerated with this; use it for new documents.

  Replaces scripts/pdf_text.py, html_text.py, pdf_render.py and doc_text.sh."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.bplist :as bplist]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.pdf-markdown :as pdf-markdown]
            [wiki.plugin :as plugin]
            [wiki.text :as text])
  (:import (java.io File)
           (javax.imageio ImageIO)
           (org.apache.pdfbox Loader)
           (org.apache.pdfbox.pdmodel PDDocument)
           (org.apache.pdfbox.rendering PDFRenderer)
           (org.apache.pdfbox.text PDFTextStripper)
           (org.apache.tika.io TikaInputStream)
           (org.apache.tika.metadata Metadata)
           (org.apache.tika.parser AutoDetectParser ParseContext)
           (org.apache.tika.sax ToXMLContentHandler)
           (org.jsoup Jsoup)
           (org.jsoup.nodes Element Node TextNode)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(defn- existing ^File [path]
  (let [f (io/file path)]
    (when-not (.isFile f) (fail "no such file: " path))
    ;; a checkout without its large files holds a small text pointer instead
    (when (and (< (.length f) 1024) (str/starts-with? (slurp f) "version https://git-lfs"))
      (fail path " is a Git LFS pointer, not the document — fetch it first (git lfs pull)"))
    f))

(defn- extension [^File f]
  (let [n (.getName f) i (.lastIndexOf n ".")]
    (if (pos? i) (str/lower-case (subs n (inc i))) "")))

;; ------------------------------------------------------------------------ PDF

(defn pdf-pages
  "-> [[page-number text] ...] for pages first..last (1-based, inclusive)."
  ([f] (pdf-pages f 1 nil))
  ([^File f first-page last-page]
   (with-open [^PDDocument doc (Loader/loadPDF f)]
     (let [n (.getNumberOfPages doc)
           stripper (PDFTextStripper.)]
       (vec (for [p (range (max 1 first-page) (inc (min (or last-page n) n)))]
              (do (.setStartPage stripper p)
                  (.setEndPage stripper p)
                  [p (str/replace (.getText stripper doc) #"(?U)\s+\z" "")])))))))

(defn pdf-text
  "A PDF's pages as plain text, as PDFBox reads it: a glyph its font has no character
  for is lost, or another in its place. (`document-text` gives Markdown.)"
  [f first-page last-page]
  (apply str (for [[p s] (pdf-pages f first-page last-page)]
               (str "--- page " p " ---\n" s "\n"))))

(defn pdf-render!
  "Render pages to PNG files -> their paths. `scale` 1.0 is 72 dpi."
  [^File f ^File outdir first-page last-page scale]
  (.mkdirs outdir)
  (with-open [^PDDocument doc (Loader/loadPDF f)]
    (let [n (.getNumberOfPages doc)
          renderer (PDFRenderer. doc)
          stem (let [name (.getName f) i (.lastIndexOf name ".")] (if (pos? i) (subs name 0 i) name))]
      (vec (for [p (range (max 1 first-page) (inc (min (or last-page n) n)))
                 :let [out (io/file outdir (format "%s-page-%03d.png" stem p))]]
             (do (ImageIO/write (.renderImage renderer (int (dec p)) (float scale)) "png" out)
                 (str out)))))))

;; ------------------------------------------------------------- pages as images
;;
;; A page of a PDF, or an image file, as a model is shown it: a PNG whose long edge is
;; at most `max-edge` pixels, for a world that must see what an extraction garbled
;; (a figure, a table, an OCR's misreading; [[facts#9ab23d8f]]).

(def image-types
  "The image files a model may be shown, by extension."
  {"png" "image/png" "jpg" "image/jpeg" "jpeg" "image/jpeg" "gif" "image/gif" "webp" "image/webp"})

(defn image-type
  "The media type of an image file by its name, or nil."
  [name]
  (let [n (str/lower-case (str name)) i (.lastIndexOf n ".")]
    (when (pos? i) (get image-types (subs n (inc i))))))

(def max-edge "The long edge, in pixels, of an image a model is shown." 1568)

(defn pdf-page-count [^File f]
  (with-open [^PDDocument doc (Loader/loadPDF (existing (.getPath f)))] (.getNumberOfPages doc)))

(defn- png-bytes ^bytes [^java.awt.image.RenderedImage img]
  (let [out (java.io.ByteArrayOutputStream.)]
    (ImageIO/write img "png" out)
    (.toByteArray out)))

(defn pdf-page-image
  "Page `page` (from 1) of a PDF as a PNG, its long edge at most `max-edge` pixels (and
  at most three times 72 dpi) -> {:media \"image/png\" :bytes bytes :pages n}."
  [^File f page]
  (with-open [^PDDocument doc (Loader/loadPDF (existing (.getPath f)))]
    (let [n (.getNumberOfPages doc)]
      (when-not (<= 1 page n) (fail "no page " page ": the document has " n))
      (let [box   (.getMediaBox (.getPage doc (int (dec page))))
            edge  (max (.getWidth box) (.getHeight box))
            scale (min 3.0 (/ (double max-edge) (max 1.0 (double edge))))]
        {:media "image/png" :pages n
         :bytes (png-bytes (.renderImage (PDFRenderer. doc) (int (dec page)) (float scale)))}))))

(defn image-file
  "An image file as a model is shown it: scaled down to `max-edge` where it is larger
  (as PNG), else as it is -> {:media type :bytes bytes}."
  [^File f]
  (let [f     (existing (.getPath f))
        media (or (image-type (.getName f)) (fail (.getName f) " is not an image a model is shown (png, jpeg, gif, webp)"))
        img   (try (ImageIO/read f) (catch Exception _ nil))]
    (if (and img (> (max (.getWidth img) (.getHeight img)) max-edge))
      (let [k  (/ (double max-edge) (max (.getWidth img) (.getHeight img)))
            w  (max 1 (int (* k (.getWidth img)))) h (max 1 (int (* k (.getHeight img))))
            to (java.awt.image.BufferedImage. w h java.awt.image.BufferedImage/TYPE_INT_RGB)
            g  (.createGraphics to)]
        (.setRenderingHint g java.awt.RenderingHints/KEY_INTERPOLATION java.awt.RenderingHints/VALUE_INTERPOLATION_BILINEAR)
        (.drawImage g img 0 0 w h nil)
        (.dispose g)
        {:media "image/png" :bytes (png-bytes to)})
      {:media media :bytes (java.nio.file.Files/readAllBytes (.toPath f))})))

(defn data-url
  "An image as a data: URL, as OpenAI-shaped messages carry one."
  [{:keys [media bytes]}]
  (str "data:" media ";base64," (.encodeToString (java.util.Base64/getEncoder) ^bytes bytes)))

(declare extraction-paths)

(defn raw-of-source
  "The document of raw/ a source: ref was extracted from (the extraction's path,
  mirrored), or nil."
  [source-ref]
  (let [rel  (str/replace (str source-ref) #"^source:" "")
        i    (.lastIndexOf rel ".")
        stem (if (pos? i) (subs rel 0 i) rel)
        dir  (.getParentFile (nss/file "raw" stem))
        base (.getName (io/file stem))]
    (when (and dir (.isDirectory dir))
      (first (for [^File f (sort-by #(.getName ^File %) (.listFiles dir))
                   :let [n (.getName f) rrel (str (when-let [p (.getParent (io/file stem))] (str p "/")) n)]
                   :when (and (.isFile f) (str/starts-with? n (str base "."))
                              (some #{rel} (extraction-paths rrel)))]
               (str "raw:" rrel))))))

;; ----------------------------------------------------------------------- HTML
;;
;; HTML becomes Markdown: headings, paragraphs, emphasis, links, lists, block
;; quotes, preformatted text, tables and hard line breaks survive; site chrome
;; (menus, footers) is left behind by taking only the document's main content.

(def ^:private block-tags
  #{"address" "article" "aside" "blockquote" "center" "dd" "details" "div" "dl" "dt"
    "fieldset" "figcaption" "figure" "footer" "form" "h1" "h2" "h3" "h4" "h5" "h6"
    "header" "hr" "li" "main" "nav" "ol" "p" "pre" "section" "table" "tbody" "td"
    "tfoot" "th" "thead" "tr" "ul"})

(def ^:private dropped-tags #{"script" "style" "noscript" "template" "head" "svg" "button" "select" "input"})

(defn- block? [^Element el] (contains? block-tags (.normalName el)))

(defn- has-block?
  "Does an element contain a block element (an inline element, like the <font>
  of old pages, that wraps paragraphs is then a container)?"
  [^Element el]
  (boolean (some #(and (not (identical? % el)) (block? %)) (.getAllElements el))))

(defn- escape-inline [^String s]
  (str/replace s #"[\\`*_<]" #(str "\\" %)))

(def ^:private hard-break "\u0001")

(defn- emphasize
  "Wrap inline text in a marker, keeping its edge whitespace outside the marker."
  [mark ^String s]
  (if (str/blank? s)
    s
    (let [[_ lead core trail] (re-matches #"(?s)(\s*)(.*?)(\s*)" s)]
      (str lead mark core mark trail))))

(defn- absolute-url [^String href]
  (when (re-find #"^(https?|mailto):" href) href))

(defn- inline
  "An inline node as Markdown (whitespace not yet squeezed)."
  [^Node node]
  (cond
    (instance? TextNode node)
    (escape-inline (str/replace (.getWholeText ^TextNode node) #"(?U)\s+" " "))
    (not (instance? Element node)) "" ; comments, data
    :else
    (let [^Element el node
          inner #(apply str (map inline (.childNodes el)))]
      (case (.normalName el)
        "br"                                hard-break
        ("i" "em" "cite" "var" "dfn")       (emphasize "*" (inner))
        ("b" "strong")                      (emphasize "**" (inner))
        ("code" "kbd" "samp" "tt")          (let [t (.text el)] (if (str/blank? t) t (str "`" t "`")))
        ("sup" "sub")                       (let [t (str/trim (inner))]
                                              (if (= t "") "" (str "<" (.normalName el) ">" t "</" (.normalName el) ">")))
        "a"                                 (let [t (inner) url (absolute-url (.attr el "href"))]
                                              (if (and url (not (str/blank? t)))
                                                (let [[_ lead core trail] (re-matches #"(?s)(\s*)(.*?)(\s*)" t)]
                                                  (str lead "[" core "](" url ")" trail))
                                                t))
        "img"                               (let [url (absolute-url (.attr el "src"))]
                                              (if url (str "![" (escape-inline (.attr el "alt")) "](" url ")") ""))
        (if (contains? dropped-tags (.normalName el)) "" (inner))))))

(defn- escape-line-start
  "Escape what Markdown would read as block syntax at the start of a line: a
  numbered paragraph (\"2. The …\") is not a list item."
  [^String line]
  (-> line
      (str/replace #"^(\d+)([.)])(\s|$)" "$1\\\\$2$3")
      (str/replace #"^([#>+\-=])(\s|$)" "\\\\$1$2")))

(defn- paragraph
  "Inline Markdown -> a paragraph's text (nil when empty): whitespace squeezed,
  hard breaks kept inside it but not at its edges."
  [^String s]
  (let [s     (-> s
                  (str/replace #" {2,}" " ")
                  ;; adjacent runs of one style: `*a**b*` is not *a* *b*, so a marker
                  ;; closed and at once reopened is dropped
                  (str/replace #"(?<!\\)\*\*\*\*\*\*" "")
                  (str/replace #"(?<!\\)\*\*\*\*" ""))
        lines (->> (str/split s (re-pattern hard-break))
                   (map str/trim)
                   (drop-while str/blank?)
                   reverse (drop-while str/blank?) reverse
                   (remove str/blank?)
                   (map escape-line-start))]
    (when (seq lines) (str/join "\\\n" lines))))

(declare blocks)

(defn- prefix-lines [first-prefix rest-prefix ^String s]
  (let [[l & ls] (str/split-lines s)]
    (str/join "\n" (cons (str first-prefix l)
                         (map #(if (str/blank? %) "" (str rest-prefix %)) ls)))))

(defn- table [^Element el]
  (let [rows (for [^Element tr (.select el "tr")
                   :let [cells (mapv #(or (some-> (paragraph (inline %)) (str/replace "\\\n" " ") (str/replace "|" "\\|")) "")
                                     (.select tr "> th, > td"))]
                   :when (some seq cells)]
               cells)
        width (apply max 0 (map count rows))
        row   (fn [cells] (str "| " (str/join " | " (take width (concat cells (repeat "")))) " |"))]
    (when (seq rows)
      (str/join "\n" (concat [(row (first rows)) (row (repeat width "---"))] (map row (rest rows)))))))

(defn- block
  "One block element -> its Markdown blocks."
  [^Element el]
  (let [tag (.normalName el)]
    (cond
      (contains? dropped-tags tag) []
      (re-matches #"h[1-6]" tag)
      (if-let [t (paragraph (inline el))]
        [(str (apply str (repeat (parse-long (subs tag 1)) "#")) " " (str/replace t "\\\n" " "))]
        [])
      (and (= tag "p") (not (has-block? el))) (if-let [t (paragraph (inline el))] [t] [])
      (= tag "blockquote") (let [inner (str/join "\n\n" (blocks el))]
                             (if (str/blank? inner) [] [(prefix-lines "> " "> " (str/replace inner #"\n\n" "\n>\n"))]))
      (#{"ul" "ol"} tag)   (let [items (for [[i ^Element li] (map-indexed vector (.select el "> li"))
                                             :let [body (str/join "\n\n" (blocks li))]
                                             :when (not (str/blank? body))]
                                         (let [mark (if (= tag "ol") (str (inc i) ". ") "- ")]
                                           (prefix-lines mark (apply str (repeat (count mark) " ")) body)))]
                             (if (seq items) [(str/join "\n" items)] []))
      (= tag "pre")        (let [t (str/replace (.wholeText el) #"\n+\z" "")]
                             (if (str/blank? t) [] [(str "```\n" t "\n```")]))
      (= tag "hr")         ["---"]
      (= tag "table")      (if-let [t (table el)] [t] [])
      :else                (blocks el))))

(defn- blocks
  "A container's children -> Markdown blocks: runs of inline content become
  paragraphs, block elements (and inline ones wrapping blocks) recurse."
  [^Element el]
  (let [out (volatile! []) buf (StringBuilder.)
        flush! (fn []
                 (when-let [p (paragraph (str buf))] (vswap! out conj p))
                 (.setLength buf 0))]
    (doseq [^Node n (.childNodes el)]
      (if (and (instance? Element n) (or (block? n) (has-block? n)))
        (do (flush!) (vswap! out into (block n)))
        (.append buf (inline n))))
    (flush!)
    @out))

(defn- prose-length [^Element el]
  (reduce + (map #(count (.text ^Element %)) (.select el "p, pre, blockquote, li"))))

(defn main-content
  "The element holding the document proper. Start from <main> (or a lone
  <article>), else the body, and narrow one child at a time while a single child
  holds 80% of the prose and no sibling before it carries a top-level heading
  (a title above the article's own box is kept)."
  [^org.jsoup.nodes.Document doc]
  (let [body     (or (.body doc) doc)
        articles (.select body "article")
        start    (or (first (.select body "main, [role=main]"))
                     (when (= 1 (count articles)) (first articles))
                     body)]
    (loop [^Element el start]
      (let [total (prose-length el)
            kids  (vec (.children el))
            best  (when (seq kids) (apply max-key prose-length kids))]
        (if (and best (pos? total)
                 (>= (prose-length best) (* 0.8 total))
                 (not-any? #(seq (.select ^Element % "h1, h2")) (take-while #(not (identical? % best)) kids)))
          (recur best)
          el)))))

(def ^:private note-start
  ;; how a note begins, once escaped: "1\\. text", "(1) text", "[1] text"
  #"^(?:(\d+)\\\.|\((\d+)\)|\[(\d+)\])\s+(?s)(.*)")

(defn- note-number [block]
  (when-let [[_ a b c] (re-matches note-start block)] (parse-long (or a b c))))

(def ^:private note-marker
  ;; how the text refers to a note: a superscript N, [N] or (N)
  #"<sup>\[?(\d+)\]?</sup>|\[(\d+)\]|\((\d+)\)")

(defn footnotes
  "Markdown blocks with their notes made into footnotes, for a page whose notes
  are plain numbered text (one whose notes are linked is read by its anchors:
  `anchor-notes!`). The notes are the last run of blocks numbered 1, 2, 3, ...
  in order (\"1. Eph. iii, 9.\", \"(1) ...\", \"[1] ...\"; blocks between two
  notes continue the first, and blocks after the run, a copyright line say,
  stay as they are) — provided the text before the run refers to one of them
  as [N], (N) or a superscript N: a document's own numbered paragraphs are such
  a run too, and nothing refers to those. Each note becomes `[^N]: ...`, and
  the text before it refers to it as `[^N]`. Blocks without such a run come
  back unchanged."
  [blocks]
  (let [blocks (vec blocks)
        start  (last (keep-indexed (fn [i b] (when (= 1 (note-number b)) i)) blocks))
        refers? (fn [k] (some (fn [b] (some (fn [[_ a c d]] (<= 1 (parse-long (or a c d)) k))
                                            (re-seq note-marker b)))
                              (subvec blocks 0 start)))]
    (if-not start
      blocks
      (let [;; the run: note k+1 follows note k, other blocks continue the note before
            [notes end] (loop [i start, n 0, notes []]
                          (let [b (get blocks i)]
                            (cond
                              (nil? b)                           [notes i]
                              (= (inc n) (note-number b))        (recur (inc i) (inc n) (conj notes [(inc n) [b]]))
                              (and (seq notes) (< (inc i) (count blocks))
                                   (some #(= (+ n 1) (note-number %)) (subvec blocks (inc i))))
                              (recur (inc i) n (update-in notes [(dec (count notes)) 1] conj b))
                              :else                              [notes i])))
            k (count notes)]
        (if (or (< k 2) (not (refers? k)))
          blocks
          (let [refer   (fn [b] (str/replace b note-marker
                                             (fn [[m a c d]]
                                               (let [n (parse-long (or a c d))]
                                                 (if (<= 1 n k) (str "[^" n "]") m)))))
                defs    (for [[n [first-block & more]] notes
                              :let [[_ _ _ _ body] (re-matches note-start first-block)]]
                          (str/join "\n\n" (cons (str "[^" n "]: " body)
                                                   (map #(prefix-lines "    " "    " %) more))))]
            (vec (concat (map refer (subvec blocks 0 start)) defs (subvec blocks end)))))))))

(def ^:private mark-open "\uE000")
(def ^:private mark-close "\uE001")

(defn- anchor-name [^Element a]
  (let [n (.attr a "name")] (if (str/blank? n) (.attr a "id") n)))

(defn- unescape-fragment [^String s]
  (try (java.net.URLDecoder/decode s "UTF-8") (catch Exception _ s)))

(defn- anchor-target
  "The name an in-page link points at, or nil."
  [^Element a]
  (let [h (.attr a "href")]
    (when (and (str/starts-with? h "#") (> (count h) 1)) (unescape-fragment (subs h 1)))))

(defn- anchor-notes!
  "Find a page's notes by its own links, and mark them in the DOM -> how many
  (nil when there are fewer than two). A note is a pair of anchors that point at
  each other: the reference in the text (`<a name=\"-3\" href=\"#$3\">3</a>`,
  usually in a <sup>) and, after it, the note's number (`<a name=\"$3\"
  href=\"#-3\">3</a>`). Notes are numbered in the order they are printed; any
  other link to a note is a further reference to it. Each reference (with the
  <sup> that holds nothing else) and each note's number is replaced by a
  private marker, which `anchored-footnotes` turns into `[^N]` and `[^N]: `.
  Nothing is guessed from numbering, so a document's own numbered paragraphs
  are left alone.

  Two looser shapes are also read. A link written with the page's own address
  before the fragment (`href=\"http://…/article.htm#N_1_\"`, as a page saved
  from the web has it) points at an anchor of this page when the fragment names
  one. And where no note links back, the notes are the named anchors (not links
  themselves) that an earlier link points at — and a superscript that repeats a
  note's number at its start (`1. <sup>1</sup> text`) is dropped."
  [^Element root]
  (let [anchors (vec (.select root "a"))
        order   (java.util.IdentityHashMap.)
        _       (doseq [[i a] (map-indexed vector anchors)] (.put order a i))
        named   (into {} (for [^Element a anchors
                               :let [n (unescape-fragment (anchor-name a))]
                               :when (not (str/blank? n))]
                           [n a]))
        target  (fn [^Element a]
                  (or (anchor-target a)
                      (let [h (.attr a "href") i (str/index-of h "#")]
                        (when (and i (< (inc i) (count h)))
                          (let [frag (unescape-fragment (subs h (inc i)))] (when (named frag) frag))))))
        ;; the note anchors: each the later of two anchors naming each other
        mutual  (->> (for [[n ^Element a] named
                           :let [b (get named (target a))]
                           :when (and b (not (identical? a b))
                                      (= n (target b))
                                      (> (.get order a) (.get order b)))]
                       a)
                     (sort-by #(.get order %))
                     vec)
        ;; …or, where none links back, each named anchor an earlier link points at
        one-way (when (< (count mutual) 2)
                  (->> (for [[n ^Element a] named
                             :when (str/blank? (.attr a "href"))
                             :when (some (fn [^Element b] (and (= n (target b)) (< (.get order b) (.get order a)))) anchors)]
                         a)
                       (sort-by #(.get order %))
                       vec))
        notes   (if (>= (count one-way) 2) one-way mutual)]
    (when (>= (count notes) 2)
      (let [number (into {} (map-indexed (fn [i ^Element a] [(unescape-fragment (anchor-name a)) (inc i)]) notes))
            note?  (java.util.IdentityHashMap.)]
        (doseq [a notes] (.put note? a true))
        (doseq [^Element a anchors
                :when (not (.containsKey note? a))
                :let [n (number (target a))]
                :when n]
          (let [^Element sup (.parent a)
                host (if (and sup (= "sup" (.normalName sup)) (= (str/trim (.text sup)) (str/trim (.text a)))) sup a)]
            (.replaceWith host (TextNode. (str mark-open "r" n mark-close)))))
        ;; the number again, as a superscript, where a note's text begins: the first
        ;; <sup> after the note's anchor (and before the next note) that holds it alone
        (let [all  (vec (.getAllElements root))
              pos  (java.util.IdentityHashMap.)
              _    (doseq [[i e] (map-indexed vector all)] (.put pos e i))
              sups (filterv #(= "sup" (.normalName ^Element %)) all)]
          (doseq [[^Element a nxt] (map vector notes (concat (rest notes) [nil]))
                  :let [own (str/replace (.text a) #"[^0-9]" "")
                        from (.get pos a)
                        to   (if nxt (.get pos nxt) (count all))]
                  :when (seq own)]
            (when-let [^Element sup (first (filter #(let [p (.get pos %)]
                                                       (and (> p from) (< p to) (= own (str/trim (.text ^Element %)))))
                                                    sups))]
              (.remove sup))))
        (doseq [^Element a notes]
          (.replaceWith a (TextNode. (str mark-open "d" (number (unescape-fragment (anchor-name a))) mark-close))))
        (count notes)))))

(defn- anchored-footnotes
  "Markdown blocks holding `anchor-notes!`'s markers -> blocks with footnotes: a
  note's marker (with the emphasis and full stop around its number) begins
  `[^N]: `, and its text runs to the next note — several notes may share a
  block, separated by line breaks, and a block between two notes continues the
  first. Blocks after the last note stay as they are."
  [blocks]
  (let [def-re  (re-pattern (str "(?:\\\\\n)?(?:\\*\\*)?" mark-open "d(\\d+)" mark-close "(?:\\*\\*)?(?:\\\\?[.)])?\\s*"))
        ref-re  (re-pattern (str mark-open "r(\\d+)" mark-close))
        def?    #(boolean (re-find def-re %))
        last-def (last (keep-indexed (fn [i b] (when (def? b) i)) blocks))
        note    (fn [n body] (prefix-lines (str "[^" n "]: ") "    " (str/trim body)))
        split   (fn [b] ; a block with notes -> [text-before [n body]...]
                  (let [m (re-matcher def-re b)]
                    (loop [found [] ]
                      (if (.find m)
                        (recur (conj found [(.start m) (.end m) (.group m 1)]))
                        [(subs b 0 (ffirst found))
                         (map (fn [[_ e n] nxt] [n (subs b e (if nxt (first nxt) (count b)))])
                              found (concat (rest found) [nil]))]))))]
    (->> (loop [i 0, out []]
           (if-let [b (get blocks i)]
             (cond
               (def? b)
               (let [[before notes] (split b)]
                 (recur (inc i) (into (cond-> out (not (str/blank? before)) (conj (str/trim before)))
                                      (map (fn [[n body]] (note n body)) notes))))
               ;; a note whose number stands alone (its text in the next block, as a page
               ;; that sets each note's number apart has it): that block is its text
               (some->> (peek out) (re-matches #"\[\^\d+\]:\s*"))
               (recur (inc i) (conj (pop out) (str (str/trimr (peek out)) " " b)))
               ;; between two notes: more of the note before it
               (and last-def (< i last-def) (some-> (peek out) (str/starts-with? "[^")))
               (recur (inc i) (conj (pop out) (str (peek out) "\n\n" (prefix-lines "    " "    " b))))
               :else (recur (inc i) (conj out b)))
             out))
         (mapv #(str/replace % ref-re "[^$1]")))))

(defn html-markdown
  "HTML -> Markdown of its main content (main-content), or of the whole body
  when `all?`. Notes become Markdown footnotes: by the page's own links where
  it has them (`anchor-notes!`), else by their numbering (`footnotes`)."
  ([html] (html-markdown html false))
  ([^String html all?]
   (let [doc (Jsoup/parse html)]
     (.remove (.select doc (str/join ", " dropped-tags)))
     (let [^Element root (if all? (or (.body doc) doc) (main-content doc))
           linked (anchor-notes! root)
           bs     (vec (blocks root))]
       (str/join "\n\n" (if linked (anchored-footnotes bs) (footnotes bs)))))))

;; ----------------------------------------------------------------------- Tika

(defn tika-markdown
  "Markdown of any document Tika can parse (Word, RTF, OpenDocument, EPUB, ...):
  Tika's XHTML, which keeps headings, emphasis, lists and tables, through
  html-markdown."
  [^File f]
  (let [handler (ToXMLContentHandler.)]
    (with-open [in (TikaInputStream/get (.toPath f))]
      (.parse (AutoDetectParser.) in handler (Metadata.) (ParseContext.)))
    (html-markdown (str handler) true)))

;; ------------------------------------------------------------------- commands

(def extract-spec
  "Structured CLI specification for `wiki extract`."
  {:doc "text of a PDF (with page markers), HTML, Word or other document, for sources/"
   :positionals [{:name "FILE" :required true :doc "document file to extract"}
                 {:name "first" :type :long :doc "first PDF page (1-based)"}
                 {:name "last" :type :long :doc "last PDF page"}]
   :options [{:long "--all" :doc "for HTML, keep the whole body instead of main content"}
             {:long "--text" :doc "for a PDF, plain text instead of Markdown"}
             {:long "--glyphs" :arg "PNG" :doc "for a PDF, draw the glyphs its fonts give no character for (⟦?N⟧ in its text), and extract nothing"}
             {:long "--glyph" :arg "N=TEXT" :repeat true :doc "for a PDF, what the glyph ⟦?N⟧ is, as Markdown (4=P, 5=<sub>0</sub>)"}]})

(def render-spec
  "Structured CLI specification for `wiki pdf-render`."
  {:doc "render PDF pages to PNG, for scanned PDFs with no text layer"
   :positionals [{:name "FILE" :required true :doc "PDF file"}
                 {:name "OUTDIR" :required true :doc "directory for PNGs"}
                 {:name "first" :doc "first page (1-based)"}
                 {:name "last" :doc "last page"}]
   :options [{:long "--scale" :arg "N" :type :double :default 2.0 :doc "render scale"}]})

(defn- gunzipped
  "A gzipped document (`name.html.gz`) unpacked to a temporary file of its inner name
  (`name.html`), so it is extracted as that kind of document; deleted on exit."
  ^File [^File f]
  (let [inner (subs (.getName f) 0 (- (count (.getName f)) 3))
        dir   (.toFile (java.nio.file.Files/createTempDirectory "wiki-extract" (make-array java.nio.file.attribute.FileAttribute 0)))
        out   (File. dir inner)]
    (with-open [in (java.util.zip.GZIPInputStream. (io/input-stream f))]
      (io/copy in out))
    (.deleteOnExit out) (.deleteOnExit dir)
    out))

(defn webarchive-markdown
  "A Safari .webarchive (bytes) -> Markdown of its main resource: text/html goes
  through html-markdown, decoded by WebResourceTextEncodingName (default UTF-8);
  another text type is returned as it is."
  [^bytes bs all?]
  (let [main (get (bplist/parse bs) "WebMainResource")
        data (get main "WebResourceData")
        mime (str/trim (first (str/split (str/lower-case (str (get main "WebResourceMIMEType"))) #";" 2)))
        enc  (or (get main "WebResourceTextEncodingName") "UTF-8")]
    (when-not (bytes? data) (fail "no WebMainResource data in the web archive"))
    (when-not (str/starts-with? mime "text/") (when-not (= mime "application/xhtml+xml") (fail "web archive holds " mime ", not text")))
    (let [s (String. ^bytes data ^java.nio.charset.Charset (try (java.nio.charset.Charset/forName (str enc)) (catch Exception _ java.nio.charset.StandardCharsets/UTF_8)))]
      (if (#{"text/html" "application/xhtml+xml"} mime) (html-markdown s all?) s))))

(defn document-text
  "A document's text for sources/, exactly as `extract` prints it: a PDF's pages
  (first..last) as Markdown (`:text?`: as plain text), else Markdown and a newline. A
  gzipped file (`.gz`) is extracted as the document inside it. {:first-page :last-page
  :all? :text? :glyphs what a PDF's unnamed glyphs are, {N text}}"
  [^File f {:keys [first-page last-page all? text? glyphs]}]
  (let [f (if (= "gz" (extension f)) (gunzipped f) f)]
    (case (extension f)
      "pdf" (if text?
              (pdf-text f (or first-page 1) last-page)
              (pdf-markdown/markdown f (or first-page 1) last-page {:glyphs glyphs}))
      "webarchive" (str (webarchive-markdown (java.nio.file.Files/readAllBytes (.toPath f)) (boolean all?)) "\n")
      ("html" "htm") (str (html-markdown (text/read-text f) (boolean all?)) "\n")
      (str (tika-markdown f) "\n"))))

(defn- glyphs-said
  "What the glyphs are, as --glyph says it (N=TEXT, any number of them) -> {N text}."
  [said]
  (into {} (for [x (if (string? said) [said] said)
                 :let [[_ n t] (re-matches #"(?s)(\d+)=(.*)" x)]]
             (if n [(parse-long n) t] (fail "--glyph takes N=TEXT, not " (pr-str x))))))

(defn run
  "The extract command: FILE [first [last]] -> text on stdout. -> exit code. A gzipped
  file (`.gz`) is extracted as the document inside it."
  [args]
  (cli/handle!
   "extract" extract-spec args
   (fn [{:keys [pos opts]}]
     (let [[path first-page last-page] pos
           file (existing path)]
       (if-let [sheet (opts "--glyphs")]
         (if (= "pdf" (extension file))
           (let [glyphs (pdf-markdown/glyph-sheet! file (io/file sheet))]
             (if (empty? glyphs)
               (println "the fonts give a character for every glyph")
               (do (doseq [{:keys [n page times line]} glyphs]
                     (println (str n "  page " page ", " times " time(s): " line)))
                   (println (str "drawn in " sheet "; say what each is: extract " path " --glyph 1=… --glyph 2=…"))))
             0)
           (fail "--glyphs is of a PDF"))
         (do
           (print (document-text file {:first-page (some-> first-page parse-long)
                                       :last-page  (some-> last-page parse-long)
                                       :all?       (boolean (opts "--all"))
                                       :text?      (boolean (opts "--text"))
                                       :glyphs     (glyphs-said (opts "--glyph"))}))
           (flush)
           0))))))

(defn render
  "The pdf-render command: FILE OUTDIR [first [last]] [--scale N]. -> exit code."
  [args]
  (cli/handle!
   "pdf-render" render-spec args
   (fn [{:keys [pos opts]}]
     (let [[path outdir first-page last-page] pos
           scale (or (opts "--scale") 2.0)]
       (run! println (pdf-render! (existing path) (io/file outdir)
                                  (or (some-> first-page parse-long) 1) (some-> last-page parse-long) scale))
       0))))

;; ------------------------------------------------------- into sources/, once

(defn- strip-ext [^String n]
  (let [i (.lastIndexOf n ".")] (if (pos? i) (subs n 0 i) n)))

(defn extraction-paths
  "Where the extraction of a document under raw/ (its path under raw/) is in sources/,
  mirroring raw/'s folders: first the path `extract` writes, `<stem>.md` (a `.gz` is
  named for the document inside it), then `<stem>.txt`, under which an older extraction
  may already be (a PDF's, before they were Markdown; an HTML page extracted as text).
  -> [path under sources/ ...]."
  [raw-rel]
  (let [inner (if (str/ends-with? (str/lower-case raw-rel) ".gz") (subs raw-rel 0 (- (count raw-rel) 3)) raw-rel)
        stem  (strip-ext inner)]
    [(str stem ".md") (str stem ".txt")]))

(defn corrections-of
  "The corrections from page images filed beside the extraction at `source-rel` (its path
  under sources/): `<stem>.corrected.txt`, `<stem>.corrected-N.txt` (or .md), in order ->
  [path]."
  [source-rel]
  (let [stem (strip-ext source-rel)
        dir  (.getParentFile (nss/file "sources" source-rel))
        base (.getName (io/file stem))
        rx   (re-pattern (str "\\Q" base "\\E\\.corrected(?:-(\\d+))?\\.(?:txt|md)"))
        dirp (when-let [p (.getParent (io/file source-rel))] (str p "/"))]
    (if-not (and dir (.isDirectory dir))
      []
      (->> (.listFiles dir)
           (keep (fn [^File f] (when-let [[_ n] (re-matches rx (.getName f))]
                                 [(if n (parse-long n) 1) (str dirp (.getName f))])))
           (sort-by first)
           (mapv second)))))

(defn transcription-path
  "Where a transcription of the document of raw/ at `raw-rel` (its path under raw/) made
  from its page images is filed in sources/ ([[facts#9ab23d8f]], ticket:0f6e38a3) — a
  new file, never over one: where it has no extraction (a scan with no text layer, which
  `extract` refuses), `<stem>.txt`, where what reads its extraction finds it; where it
  has one, beside it and as it is, `<stem>.corrected.md` (or .txt), then
  `<stem>.corrected-2.md` …, the first not there — the extraction it corrects
  kept as it is, and everything that cites it still right. What it corrects is the
  latest of them: the last correction, else the extraction. -> {:path under sources/
  :corrects the path of what it corrects, or nil}."
  [raw-rel]
  (let [paths (extraction-paths raw-rel)
        found (first (filter #(.exists (nss/file "sources" %)) paths))
        stem  (strip-ext (first paths))
        ext   (if (and found (str/ends-with? found ".md")) ".md" ".txt")]
    (if-not found
      {:path (str stem ".txt") :corrects nil}
      {:path (first (for [n (iterate inc 1)
                          :let [p (str stem ".corrected" (when (> n 1) (str "-" n)) ext)]
                          :when (not (.exists (nss/file "sources" p)))]
                      p))
       :corrects (or (last (corrections-of found)) found)})))

(defn- raw-ref
  "A raw: ref, or a path under raw/ (`raw/x`, or relative to the root) -> the raw: ref,
  else nil."
  [arg]
  (let [a (text/strip (str arg))]
    (cond (str/starts-with? a "raw:") a
          (str/starts-with? a "raw/") (str "raw:" (subs a 4))
          :else nil)))

(defn- blank-pages?
  "Is an extraction no more than its page markers (a scan, with no text layer)?"
  [s]
  (str/blank? (str/replace s #"(?m)^--- page \d+ ---$" "")))

(defn extract-raw!
  "Extract a document of raw/ into sources/, unless its extraction is there already —
  an existing extraction is never regenerated (it is cited by page and line). `arg`
  is a raw: ref or a path under raw/; nothing else is extracted.
  -> {:raw raw-ref :source source-ref :file File :made? bool :pages n-or-nil}.
  A document that is UTF-8 text already has no extraction (it is read as it is):
  -> {:raw raw-ref :text? true}."
  [arg]
  (let [ref  (raw-ref arg)
        file (when ref (nss/readable-file ref))]
    (when-not (and ref (str/starts-with? ref "raw:"))
      (fail "only a document of raw/ is extracted (a raw: ref or a path under raw/), not " (pr-str (str arg))))
    (when-not (and file (.isFile ^File file))
      (fail "no document " ref " in raw/"))
    (let [rel (subs ref 4)]
      (if (text/read-text-strict (existing (.getPath ^File file)))
        {:raw ref :text? true}
        (let [paths (extraction-paths rel)
              found (first (filter #(.isFile (nss/file "sources" %)) paths))
              ;; a transcription from page images says so above its first marker
              pages (fn [s] (let [n (count (re-seq #"(?m)^--- page \d+ ---$" s))] (when (pos? n) n)))]
          (if found
            {:raw ref :source (str "source:" found) :file (nss/file "sources" found) :made? false
             :pages (pages (text/read-text (nss/file "sources" found)))
             :corrections (mapv #(str "source:" %) (corrections-of found))}
            (let [out (nss/file "sources" (first paths))
                  s   (document-text file {})]
              (when (blank-pages? s)
                (fail ref " has no text layer: transcribe it from its page images (the stereotype transcribe-pages; bin/wiki pdf-render renders them)"))
              (.mkdirs (.getParentFile out))
              ;; never over a file that appeared meanwhile
              (when (.exists out) (fail "sources/" (first paths) " appeared while " ref " was being extracted; not overwritten"))
              (text/spit-whole! out s)
              {:raw ref :source (str "source:" (first paths)) :file out :made? true :pages (pages s)
               :unread (count (distinct (re-seq #"⟦\?\d+⟧" (str/replace s #"(?s)^Extraction note:.*?\n\n" ""))))})))))))

(defn pages-text "\"1 page\", \"N pages\"." [n] (str n (if (= 1 n) " page" " pages")))

(defn describe-extraction
  "What `extract-raw!` did, as a script's description."
  [{:keys [raw source made? pages text? corrections unread]}]
  (let [cite (if pages (str "cite it as [[" source "]] (page N)") "cite it by heading, paragraph or line")]
    (cond
      text? (str raw " is UTF-8 text already: it has no extraction; read it as " raw " and cite it as [[" raw "]].")
      made? (str "Extracted " raw " into sources/ as [[" source "]]"
                 (when pages (str " (" (pages-text pages) ", each after a `--- page N ---` marker)"))
                 ". Read it with read_page; " cite "."
                 (when (pos? (or unread 0))
                   (str " The PDF's fonts give no character for " unread " of their glyphs, which are written `⟦?N⟧`:"
                        " see the page (view_page) before saying what one is.")))
      :else (str raw " is already in sources/ as [[" source "]]; it was not regenerated (an extraction"
                 " is never made again: it is cited by page and line). Read it with read_page; " cite "."
                 (when (seq corrections)
                   (str " It has been corrected from its page images: "
                        (str/join ", " (map #(str "[[" % "]]") corrections))
                        " (the last is the latest); read and cite the correction where it differs."))))))

(defn- extract-script
  "The script `extract`, as a frame's world runs it -> {:description :outputs [the
  source's ref, or the raw file's where it is text already]} (wiki.plugin/script!), or
  a text saying why it was not run."
  [{:strs [path]}]
  (try (let [{:keys [raw source text?] :as r} (extract-raw! path)]
         {:description (describe-extraction r) :outputs [(if text? raw source)]})
       (catch clojure.lang.ExceptionInfo e (str "not run: " (ex-message e)))))

;; the program's own script (registered as this namespace loads: no plugin's)
(plugin/script! "extract"
  {:doc  "Extract a document of raw/ (a PDF, an HTML page, a Word file, an EPUB …) into sources/, as `bin/wiki extract` does, mirroring raw/'s folders: sources/<name>.md, Markdown (of a PDF, a `--- page N ---` marker before each page, and `⟦?N⟧` for a glyph its fonts give no character for: view_page shows what it is). An extraction already in sources/ is used as it is, never made again. It answers with the source's ref. Only documents under raw/ are extracted."
   :args [{:name "path" :doc "the document: a raw: ref (raw:x.pdf) or a path under raw/ (raw/x.pdf)"}]
   :run  extract-script})
