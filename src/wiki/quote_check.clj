(ns wiki.quote-check
  "Whether every quotation on a page of wiki/ is in the source it cites, at the place it
  cites: `wiki quote-check`, and the quotation check of `check-links`.

  For each page: its quoted spans (double quotes straight and curly, « », blockquotes;
  nothing in code, mathematics, a heading or the Sources section), the citation that
  governs each ([[source:…]] or [[raw:…]] with its `(page N)`, `lines a–b`, `/ N /`
  or `¶N`), and a class:

    verbatim-at-place        in the cited source, at the cited place
    verbatim-no-place        in the cited source; the citation names no place
    verbatim-place-unchecked in the cited source; the place is one the checker cannot
                             resolve (§, an article, a heading)
    wrong-place              in the cited source, but elsewhere (the right place is given)
    other-source             not in the cited source, but in another the page cites
    near-match               the cited source has it with a difference, which is given and
                             named: initial-capital, case-or-punctuation, words — a
                             misquotation, or an extraction's fault — or extraction-damage
                             (the same words but for what the extraction did to them: a
                             ligature read as another sign, a hyphen kept in a word),
                             which is listed and does not fail
    translation-candidate    an English span whose cited passage is in another language
    translation-marked       the same, marked as translation (see `marks`)
    not-found                in no readable source the citation names
    title                    in quotation marks, but a name and no quotation: a work's or
                             a chapter's title, a heading named in a citation — only where
                             it is not found verbatim (a title that is, is verified)
    unreadable               the cited source cannot be read here (a PDF with no
                             extraction, a git-lfs pointer, a folder)
    uncheckable-citation     governed by a citation that is not a text of this checkout's
                             to compare with (a fact, an annotation, a federated page)
    no-citation-found        no citation governs it, though a source the page cites has it
    no-citation              no citation governs it

  Only what rendering changes is set aside when comparing: white space, line breaks, a
  word hyphenated at a line's end, the glyphs of quotes and dashes, ligatures, Markdown
  and HTML markup, the extraction's `--- page N ---` markers. Never case, never a word.
  An ellipsis or a bracketed insertion in a quotation divides it into parts, found in
  their order (brackets and braces that are the source's own are first compared as they
  stand). What an extraction sets inside a sentence is not the sentence's words: a page
  break with its running head and page number, a figure's caption, a footnote's mark and
  a page's footnotes, a transcript's time mark, a link's address — a quotation found in
  pieces on either side of one is found, and its record says what stood between
  (`:across`).

  A citation may name several places (`¶35, ¶43`): the words may stand at any of them.
  A footnote is a place (`note 65`, `a footnote`), and a footnote's words are also at the
  place of the paragraph that refers to it. A bare place (`(¶N)`, `(same section)`) is a
  place in the source its own block last linked before it, else the last cited above.

  How a translation is marked is the operator's ruling: the marks are data
  (`resources/wiki/quote-marks.json`, a knowledge base's lint/quote-marks.json), none
  chosen by the program.

  `check-links` fails on a finding that is not in the baseline (lint/quote-baseline.txt:
  the findings known when it was last written, by page and a hash of the span and its
  citation), so a new or changed quotation that cannot be verified is reported while the
  backlog is worked down."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.files :as files]
            [wiki.namespaces :as nss])
  (:import (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.security MessageDigest)
           (java.text Normalizer Normalizer$Form)
           (java.lang Character$UnicodeScript)
           (java.util HashMap)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------- what is compared

(def min-length "The shortest quoted span taken for a quotation, in characters." 16)
(def min-words "… and in words." 3)
(def near-ratio "The share of a span's words a passage must have, in order, to be a near match." 0.8)

(def failing
  "The classes `check-links` fails on (unless baselined). A quotation that no citation
  governs fails too (the operator's ruling, facts#31e0ef48): what stood so when the
  ruling was made is in the baseline, so only a new or a changed one fails."
  #{"wrong-place" "other-source" "near-match" "translation-candidate" "not-found"
    "no-citation" "no-citation-found"})

(def classes
  ["verbatim-at-place" "verbatim-no-place" "verbatim-place-unchecked" "wrong-place"
   "other-source" "near-match" "translation-candidate" "translation-marked" "not-found"
   "title" "unreadable" "uncheckable-citation" "no-citation-found" "no-citation"])

(defn- glyphs
  "The glyphs rendering chooses, made one: compatibility forms (ligatures, the no-break
  space), every quote mark, every dash; soft hyphens and zero-width marks gone."
  ^String [^String s]
  (-> (Normalizer/normalize s Normalizer$Form/NFKC)
      ;; a soft hyphen that ends a line is the hyphen of a word broken there
      (str/replace #"\u00AD(?=[ \t]*\n)" "-")
      (str/replace #"[\u00AD\u200B\u200C\u200D\uFEFF]" "")
      (str/replace #"[“”„‟«»‘’‚‛´′″\"]" "'")
      (str/replace #"[‐‑‒–—―−]" "-")
      ;; the digraphs a printer sets as one sort
      (str/replace "æ" "ae") (str/replace "œ" "oe") (str/replace "Æ" "Ae") (str/replace "Œ" "Oe")))

(defn- unmark
  "A text without its markup, line for line (no line break is added or removed): the
  extraction's page markers, a printed page's `/ N /`, HTML tags and entities, footnote
  references, links (their text kept), backslash escapes, emphasis and code marks."
  ^String [^String s]
  (-> s
      (str/replace #"(?m)^--- page \d+\b[^\n]{0,40}---[ \t]*$" "")
      (str/replace #"(?<![^\s])/ ?\d{1,4} ?/(?![^\s.,;:])" "")
      ;; an edition's line numbers set in the text ('[430a1]', '[15]') and the stroke that
      ;; marks its lines
      (str/replace #"\[\d{1,4}[ab]?\d{0,2}\]" "")
      (str/replace #"(?<=\s)/(?=\s)" "")
      (str/replace #"<!--[^\n]*?-->" "")
      ;; a footnote's mark set as a superscript, and a blockquote's '>' at a line's start
      (str/replace #"<sup>\s*(?:\[\d{1,3}\]\([^)\n]*\)|\d{1,3})\s*</sup>" "")
      (str/replace #"(?m)^[ \t]*>[ \t]?" "")
      (str/replace #"</?[A-Za-z][^<>\n]{0,400}>" "")
      (str/replace "&nbsp;" " ") (str/replace "&amp;" "&") (str/replace "&lt;" "<")
      (str/replace "&gt;" ">") (str/replace "&quot;" "\"") (str/replace "&#39;" "'")
      (str/replace #"\[\^[^\]\n]{1,40}\]" "")
      (str/replace #"\[\[(?:[^\]|\n]*\|)?([^\]\n]*)\]\]" "$1")
      ;; (a link's label may run over a line's end)
      (str/replace #"\[([^\]\n]*(?:\n[^\]\n]*)?)\]\((?:[^()\n]|\([^()\n]*\))*\)" "$1")
      (str/replace #"\\([\\`*_{}\[\]()#+\-.!<>|~$&\"'])" "$1")
      (str/replace #"[*`]" "")
      (str/replace #"(?<![\p{L}\p{N}])_+|_+(?![\p{L}\p{N}])" "")))

(defn- squeeze
  "A text as compared, with the line each of its characters stood on: white space made
  one space, and a word hyphenated at a line's end joined (`dehyphen?`) or its hyphen
  kept without the break ('well-\\nknown' is 'well-known' in one reading, 'wellknown'
  in the other: both are tried). -> {:text String :lines int-array (1-based)}"
  [^String s dehyphen?]
  (let [n   (.length s)
        sb  (StringBuilder. n)
        ^ints ls (int-array (inc n))
        put (fn [c line] (aset ls (.length sb) (int line)) (.append sb (char c)))]
    (loop [i 0, line 1, space? true]
      (if (>= i n)
        {:text (str/trimr (str sb)) :lines ls}
        (let [c (.charAt s i)]
          (cond
            (= c \newline) (do (when-not space? (put \space line)) (recur (inc i) (inc line) true))
            (Character/isWhitespace c) (do (when-not space? (put \space line)) (recur (inc i) line true))
            ;; a hyphen at a line's end, between a letter and a lower-case letter
            (and (= c \-) (pos? i) (Character/isLetter (.charAt s (dec i)))
                 (let [j (loop [j (inc i)] (if (and (< j n) (#{\space \tab} (.charAt s j))) (recur (inc j)) j))]
                   (and (< j n) (= \newline (.charAt s j))
                        (let [k (loop [k j] (if (and (< k n) (Character/isWhitespace (.charAt s k))) (recur (inc k)) k))]
                          (and (< k n) (Character/isLowerCase (.charAt s k)))))))
            (let [k     (loop [k (inc i)] (if (and (< k n) (Character/isWhitespace (.charAt s k))) (recur (inc k)) k))
                  lines (count (filter #(= \newline %) (subs s i k)))]
              (when-not dehyphen? (put \- line))
              (recur (long k) (long (+ line lines)) false))
            :else (do (put c line) (recur (inc i) line false))))))))

(defn compared
  "A span as it is compared (see `squeeze`), a string."
  ^String [s]
  (:text (squeeze (glyphs (unmark (str s))) true)))

(defn- loose-words
  "The words of a compared text in lower case, letters and digits only, with where each
  begins -> {:words [String] :starts int-array}."
  [^String t]
  (let [m (re-matcher #"[\p{L}\p{N}]+" t)]
    (loop [ws (transient []) ss (transient [])]
      (if (.find m)
        (recur (conj! ws (str/lower-case (.group m))) (conj! ss (.start m)))
        {:words (persistent! ws) :starts (int-array (persistent! ss))}))))

;; ---------------------------------------------------------------- language

(def ^:private stopwords
  {"en" #{"a" "i" "he" "she" "who" "am" "my" "you" "do" "into" "more" "than" "when" "if" "will" "can" "all"
          "would" "should" "must" "only" "such" "any" "every" "them" "him" "her" "our" "been" "had" "may" "shall"
          "does" "these" "those" "then" "between" "through" "because" "without" "one" "no" "so"
          "the" "of" "and" "to" "is" "that" "it" "for" "as" "with" "was" "be" "by" "not" "this" "are" "or"
          "from" "at" "which" "but" "have" "his" "they" "an" "on" "we" "what" "its" "their" "there" "has" "were"}
   "la" #{"et" "est" "non" "ad" "quod" "ut" "sed" "cum" "per" "ex" "qui" "quae" "enim" "autem" "sit" "sunt"
          "secundum" "quia" "hoc" "esse" "ab" "aut" "vel" "sicut" "etiam" "ergo" "nec" "si" "sic" "eius" "dicitur"
          "unde" "ideo" "igitur" "nisi" "quam" "ejus" "dicendum" "potest" "inter" "sive" "atque" "nam" "tamen"}
   "fr" #{"le" "les" "des" "et" "est" "que" "qui" "dans" "pour" "une" "du" "ne" "pas" "au" "ce" "il" "elle"
          "sur" "par" "plus" "nous" "mais" "avec" "sont" "cette" "être" "aux"}
   "de" #{"der" "die" "das" "und" "ist" "nicht" "ein" "eine" "zu" "den" "von" "mit" "auf" "für" "dem" "des"
          "sich" "als" "auch" "es" "wird" "sind" "dass" "oder"}
   "it" #{"il" "di" "che" "è" "per" "sono" "della" "con" "una" "dei" "nel" "gli" "più" "anche" "alla" "delle"}
   "es" #{"el" "que" "los" "se" "del" "las" "por" "con" "una" "su" "para" "es" "al" "lo" "como" "más" "pero"}})

(defn language
  "The language a text is mostly in, by its commonest words: \"en\", \"la\", \"fr\",
  \"de\", \"it\", \"es\", \"el\" (Greek script), or nil where the text does not say."
  [s]
  (let [s     (str s)
        words (map str/lower-case (re-seq #"\p{L}+" s))
        n     (count words)
        greek (count (filter #(= Character$UnicodeScript/GREEK (Character$UnicodeScript/of (int %)))
                             (filter #(Character/isLetter (char %)) s)))
        score (into {} (for [[l ws] stopwords] [l (count (filter ws words))]))
        [best b] (apply max-key val score)
        second-best (apply max (vals (dissoc score best)))]
    (cond
      (zero? n) nil
      (> greek (* 0.3 (count (filter #(Character/isLetter (char %)) s)))) "el"
      (and (>= b 2) (> b second-best) (>= (/ (double b) n) 0.08)) best
      ;; a few words: English where only English's commonest words are among them
      (and (<= n 12) (= "en" best) (>= b 1) (zero? second-best)) "en"
      :else nil)))

;; ---------------------------------------------------------------- the sources

(defn- text-of
  "A file's text where it is one: valid UTF-8 with no NUL, not a git-lfs pointer -> the
  string, or the reason it is not. An `extraction?` may hold a control character, a NUL
  among them, where a PDF's font named no character for a glyph (`facts#819f9af9`): with a
  few it is still a text, each read as the replacement sign, which no quotation matches."
  [^java.io.File f extraction?]
  (cond
    (not (.isFile f)) {:unreadable (if (.isDirectory f) "a folder" "no such file")}
    (> (.length f) 40000000) {:unreadable "too large"}
    :else
    (let [bytes (Files/readAllBytes (.toPath f))
          s     (String. bytes StandardCharsets/UTF_8)]
      (cond
        (str/starts-with? s "version https://git-lfs.github.com/spec") {:unreadable "a git-lfs pointer (git lfs pull)"}
        (let [head (subs s 0 (min 8000 (count s)))]
          (if extraction?
            (> (count (re-seq #"[\u0000-\u0008\u000E-\u001F]" head)) (max 8 (quot (count head) 50)))
            (str/includes? head "\u0000")))
        {:unreadable "not text"}
        ;; not UTF-8: a text in Windows-1252 (a spreadsheet's export) where no byte of its
        ;; head is a control character or one that encoding leaves undefined
        (> (count (re-seq #"\uFFFD" (subs s 0 (min 8000 (count s))))) 8)
        (let [w (String. bytes (java.nio.charset.Charset/forName "windows-1252"))]
          (if (re-find #"[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F\uFFFD]" (subs w 0 (min 8000 (count w))))
            {:unreadable "not text"}
            (-> w (str/replace "\r\n" "\n") (str/replace "\r" "\n"))))
        :else (-> s (str/replace "\r\n" "\n") (str/replace "\r" "\n")
                  (str/replace #"[\u0000-\u0008\u000E-\u001F]" "\uFFFD"))))))

(defn- extraction-of
  "The extraction of a raw file that is not text: sources/<the same path> as .txt or .md."
  [rel]
  (let [stem (str/replace rel #"\.[A-Za-z0-9]+$" "")]
    (first (for [cand [(str stem ".txt") (str stem ".md") (str (files/base-name stem) ".txt") (str (files/base-name stem) ".md")]
                 :when (.isFile (nss/file "sources" cand))]
             cand))))

(defn read-source
  "The text a citation's ref names: [ns rest] -> {:ref :text :read (what was read, where
  it is not the ref itself)} or {:ref :unreadable why}. `source:x` is sources/x; `raw:x`
  is raw/x where that is text, else its extraction."
  [[ns rest]]
  (let [ref (str ns ":" rest)]
    (case ns
      "source" (let [t (text-of (nss/file "sources" rest) true)]
                 (if (string? t) {:ref ref :text t} (assoc t :ref ref)))
      "raw" (let [t (text-of (nss/file "raw" rest) false)]
              (if (string? t)
                ;; a web page, a saved archive: its extraction is read beside it
                (cond-> {:ref ref :text t}
                  (and (not (re-find #"(?i)\.(md|txt|org|rst|wri|lisp|csv|json|py)$" rest)) (extraction-of rest))
                  (assoc :alt ["source" (extraction-of rest)]))
                (if-let [x (extraction-of rest)]
                  (let [tx (text-of (nss/file "sources" x) true)]
                    (if (string? tx) {:ref ref :text tx :read (str "source:" x)} (assoc tx :ref ref)))
                  (assoc t :ref ref))))
      {:ref ref :unreadable "not a text of this checkout"})))

(defn- marked-lines
  "Where each printed or extracted page begins: [[line n] …] for the lines matching `re`
  (its first group the number)."
  [lines re]
  (vec (keep-indexed (fn [i l] (when-let [[_ n] (re-find re l)] [(inc i) (parse-long n)])) lines)))

(declare seconds)

(defn- hread
  "A text as it is compared when neither its white space nor its hyphens can be trusted
  (an OCR's 'tru th', a real hyphen broken at a line's end beside a word divided there):
  no white space, no hyphen, and for each character what stood before it — nothing (0),
  a hyphen (1), or a hyphen at a line's end, which may be either (2) — with the line it
  stood on and where it stood in `s`. -> {:text :flags :lines :orig :clean}"
  [^String s]
  (let [n  (.length s)
        sb (StringBuilder. n)
        ^ints ls (int-array (inc n))
        ^ints og (int-array (inc n))
        ^bytes fl (byte-array (inc n))
        soft? (fn [i] ;; the hyphen at i ends a line inside a word
                (and (let [j (loop [j (dec i)] (if (and (>= j 0) (#{\space \tab} (.charAt s j))) (recur (dec j)) j))]
                       (and (>= j 0) (Character/isLetter (.charAt s j))))
                     (let [j (loop [j (inc i)] (if (and (< j n) (#{\space \tab} (.charAt s j))) (recur (inc j)) j))]
                       (and (< j n) (= \newline (.charAt s j))
                            (let [k (loop [k j] (if (and (< k n) (Character/isWhitespace (.charAt s k))) (recur (inc k)) k))]
                              (and (< k n) (Character/isLowerCase (.charAt s k))))))))]
    (loop [i 0, line 1, pend 0]
      (if (>= i n)
        {:text (str sb) :flags fl :lines ls :orig og :clean s}
        (let [c (.charAt s i)]
          (cond
            (= c \newline) (recur (inc i) (inc line) pend)
            (Character/isWhitespace c) (recur (inc i) line pend)
            (= c \-) (recur (inc i) line (if (and (zero? pend) (soft? i)) 2 1))
            :else (let [k (.length sb)]
                    (aset ls k (int line)) (aset og k (int i)) (aset fl k (byte pend))
                    (.append sb c)
                    (recur (inc i) line 0))))))))

(defn- lower
  "A reading with its letters in lower case, character for character."
  [{:keys [^String text] :as r}]
  (let [sb (StringBuilder. (count text))]
    (dotimes [i (count text)] (.append sb (Character/toLowerCase (.charAt text i))))
    (assoc r :text (str sb))))

(defn- furniture-keys
  "What a short line is known by among the lines a printer repeats (a running head, with
  its page's number): the line with its digits made one mark, and — an OCR reads a head
  a little differently on each page — its first and its last sixteen letters."
  [line]
  (let [l (str/trim line)]
    (when (<= 4 (count l) 80)
      (let [letters (str/lower-case (str/replace l #"[^\p{L}]" ""))]
        (cond-> [(str/replace l #"\d+" "#")]
          (>= (count letters) 16) (conj (str "^" (subs letters 0 16)) (str "$" (subs letters (- (count letters) 16)))))))))

(defn- notes-index
  "A source's footnotes: where each is defined and where it is referred to, by its
  number. Markdown's `[^n]: …` and `[^n]`; an HTML book's `<a id=\"fn04-2\">` and
  `<a id=\"tfn04-2\">`. -> {:defs {\"2\" [[from to] …]} :refs {\"2\" [line …]}}"
  [lines]
  (let [n     (count lines)
        heads (vec (keep-indexed
                    (fn [i l] (or (when-let [[_ id] (re-find #"^\[\^([^\]\s]+)\]:" l)] [(inc i) id])
                                  (when-let [[_ id] (re-find #"^\s*<a id=\"fn\d*-(\d+)\">" l)] [(inc i) (str (parse-long id))])))
                    lines))
        end   (fn [from next]
                ;; a note runs to the next note, a heading, a rule, or the file's end
                (let [stop (or (first (for [j (range from (min n (dec (or next (inc n)))))
                                            :when (re-find #"^(?:#{1,6}\s|-{4,}\s*$)" (lines j))]
                                        j))
                               (dec (or next (inc n))))]
                  (max from stop)))
        defs  (reduce (fn [m [[line id] [next _]]]
                        (let [r [line (end line next)]
                              ;; a note run into the one before it ('[^37]: Ibid.  38\. …')
                              more (when-let [k (parse-long id)]
                                     (for [[_ j] (re-seq #"\s(\d{1,3})\\?\.\s" (lines (dec line)))
                                           :when (= (parse-long j) (inc k))]
                                       j))]
                          (reduce (fn [m id] (update m id (fnil conj []) r)) m (cons id more))))
                      {} (map vector heads (concat (rest heads) [nil])))
        refs  (reduce (fn [m [line id]] (update m id (fnil conj []) line))
                      {}
                      (for [[i l] (map-indexed vector lines)
                            id (concat (map second (re-seq #"(?<!^)\[\^([^\]\s]+)\](?!:)" l))
                                       (map #(str (parse-long (second %))) (re-seq #"<a id=\"tfn\d*-(\d+)\">" l)))]
                        [(inc i) id]))]
    {:defs defs :refs refs}))

(defn index-source
  "A source's text made ready to be searched: both readings of it (`squeeze`), its
  lines, where its pages begin, and (when asked) its words."
  [{:keys [text] :as src}]
  (if-not text
    src
    (let [lines (str/split text #"\n" -1)
          clean (glyphs (unmark text))]
      (as-> (assoc src
             :raw-lines lines
             :a (squeeze clean true)
             :b (delay (squeeze clean false))
             ;; the last readings: white space and hyphens aside (exactly), then case too
             :h (delay (assoc (hread clean) :raw-lines lines
                              ;; the lines a printer repeats: a running head, a page's number
                              :furniture (delay (->> lines
                                                     (mapcat furniture-keys)
                                                     frequencies
                                                     (keep (fn [[l c]] (when (>= c 3) l)))
                                                     set))))
             :notes (delay (notes-index lines))
             :langs (atom {})
             :c (delay (let [{:keys [^String text ^ints lines]} (squeeze clean true)
                             sb (StringBuilder.) ls (int-array (inc (count text)))]
                         (dotimes [i (count text)]
                           (when-not (= \space (.charAt text i))
                             (aset ls (.length sb) (aget lines i))
                             (.append sb (.charAt text i))))
                         {:text (str sb) :lines ls}))
             :loose (delay (let [{:keys [text lines]} (squeeze clean true)
                                  {:keys [words] :as lw} (loose-words text)
                                  index (HashMap.)]
                              (dotimes [i (count words)]
                                (.put index (words i) (conj (or (.get index (words i)) []) i)))
                              (assoc lw :lines lines :index index)))
             :pages (marked-lines lines #"^--- page (\d+)\b.{0,40}---\s*$")
             :slashes (vec (for [[i l] (map-indexed vector lines)
                                 [_ n] (re-seq #"(?<![^\s])/ ?(\d{1,4}) ?/(?![^\s.,;:])" l)]
                             [(inc i) (parse-long n)]))
             :times (vec (for [[i l] (map-indexed vector lines)
                               [_ t] (re-seq #"\[(\d{1,2}:\d\d(?::\d\d)?)\]" l)]
                           [(inc i) (seconds t)]))
             :paras (delay (marked-lines lines #"^\s*(\d{1,4})\\?\.\s")))
        src (assoc src :lh (delay (lower @(:h src))))))))

(defn- unit-at
  "The numbered unit (page) a line is in, by `marks` [[line n] …] in order: the last
  mark at or before it."
  [marks line]
  (second (last (take-while #(<= (first %) line) marks))))

;; ---------------------------------------------------------------- finding

(defn- split-parts
  "A quotation's parts between its ellipses and bracketed insertions, as compared, the
  punctuation at their ends aside; parts too short to say anything are dropped unless
  they are all there is. `literal?`: only an ellipsis and the page's mathematics divide
  it — its brackets and braces are taken for the source's own."
  ([span] (split-parts span false))
  ([span literal?]
   (let [trim  (fn [^String p] (-> p (str/replace #"^[\s.,;:!?'()\-]+" "") (str/replace #"[\s.,;:!?'()\-]+$" "")))
         span  (-> (str span)
                   (str/replace #"\[\[(?:[^\]|]*\|)?([^\]]*)\]\]" "$1")
                   (str/replace #"\[([^\]]*)\]\((?:[^()]|\([^()]*\))*\)" "$1")
                   (str/replace #"\[\^[^\]]{1,40}\]" ""))
         parts (->> (str/split span (if literal?
                                      #"\[\s*(?:\.\s?\.\s?\.|…)\s*\]|\.\s?\.\s?\.|…|\$[^$\n]+\$"
                                      #"\[[^\]\n]{0,80}\]|\{[^}\n]{0,80}\}|\.\s?\.\s?\.|…|\$[^$\n]+\$"))
                    (map #(trim (compared %)))
                    (remove str/blank?))
         long  (filter #(>= (count %) 5) parts)]
     (vec (if (seq long) long parts)))))

(defn- part-variants
  "The ways a quotation's parts are read, in the order they are tried: its brackets and
  braces the source's own, then marks of what the page put in."
  [span]
  (vec (distinct [(split-parts span true) (split-parts span false)])))

(defn- needle
  "A part as the hyphen-free readings compare it: {:text :flags}."
  [part]
  (select-keys (hread (str part)) [:text :flags]))

(defn- spaced-needle
  "`needle`, saying also where the part has white space before a character (3): there
  the page wrote two words, and a hyphen the source has between them is the author's."
  [part]
  (let [s (str part) {:keys [^String text ^bytes flags ^ints orig]} (hread s)
        fl (java.util.Arrays/copyOf flags (alength flags))]
    (dotimes [k (count text)]
      (when (and (pos? k) (zero? (aget fl k)) (Character/isWhitespace (.charAt s (dec (aget orig k)))))
        (aset fl k (byte 3))))
    {:text text :flags fl}))

(defn- sub-needle [{:keys [^String text ^bytes flags]} k]
  {:text (subs text k) :flags (java.util.Arrays/copyOfRange flags (int k) (int (inc (count text))))})

(defn- flags-ok?
  "Do a needle's hyphens stand where the text's do, from `p`? A hyphen at a line's end
  in the text answers both a hyphen and none. `kept?`: so does a hyphen the text has
  inside a word where the needle has none (an extraction that kept a divided word's
  hyphen when it joined the lines: 'bio-logical')."
  [^bytes tf ^bytes nf p n kept?]
  (loop [i 1]
    (or (>= i n)
        (let [t (aget tf (+ (int p) i)) f (aget nf i)]
          ;; (3: white space in a needle that says so — no hyphen, and none to be kept)
          (and (or (= t 2) (= t f) (and (= t 0) (= f 3)) (and kept? (= t 1) (= f 0))) (recur (inc i)))))))

(defn- direct
  "A reading's finder of a needle as it stands: (find needle from limit) -> {:s :e}, the
  first place at or after `from` and not after `limit`."
  ([r] (direct r false))
  ([{:keys [^String text ^bytes flags]} kept?]
   (fn [{^String nt :text ^bytes nf :flags} from limit]
     (let [n    (count nt)
           ;; a search with a limit reads no further than it
           far  (min (count text) (+ (long limit) n))
           base (if (< far (count text)) (min (long from) far) 0)
           ^String hay (if (< far (count text)) (subs text base far) text)]
       (loop [from (int (- (long from) base))]
         (let [i (.indexOf hay nt from)]
           (cond
             (or (neg? i) (> (+ base i) limit)) nil
             (or (nil? flags) (flags-ok? flags nf (+ base i) n kept?)) {:s (+ base i) :e (+ base i n)}
             :else (recur (inc i)))))))))

(def ^:private stamp
  "A transcript's time mark, alone on its line or between words."
  #"\[?\d{1,2}:\d\d(?::\d\d)?\]?(?:\s*-+\s*\[?\d{1,2}:\d\d(?::\d\d)?\]?)?")

(defn- gap-kind
  "What stands between two pieces of a sentence in a source, where it is the source's
  apparatus and no word of the sentence: a footnote's mark set against a word, a time
  mark, a page's break with its running head and footnotes, a figure's caption — or nil.
  `e` is where the first piece ends in the reading, `q` where the next begins."
  [{:keys [^String clean ^ints orig ^ints lines raw-lines furniture]} e q]
  (let [i0   (inc (aget orig (dec (int e))))
        i1   (aget orig (int q))
        g    (subs clean i0 i1)
        l1   (aget lines (dec (int e)))
        l2   (aget lines (int q))
        prev (.charAt clean (dec i0))
        mark? (fn [^String t]
                (and (re-matches #"\d{1,3}" t)
                     (not (Character/isWhitespace (.charAt g 0)))
                     (or (Character/isLetter prev) (#{\. \, \; \: \! \? \' \)} prev))
                     ;; not the rest of a number ('2.5', '1,000')
                     (not (and (#{\. \,} prev) (> i0 1) (Character/isDigit (.charAt clean (- i0 2)))))))]
    (cond
      (str/blank? g) nil
      (neg? (.indexOf g "\n"))
      (let [t (str/trim g)]
        (cond
          (and (mark? t) (or (Character/isWhitespace (.charAt g (dec (count g))))
                             (not (Character/isLetterOrDigit (.charAt clean i1))))) "a footnote's mark"
          (re-matches stamp t) "a time mark"))
      :else
      (let [head  (str/trim (subs g 0 (.indexOf g "\n")))
            tail  (subs g (inc (.lastIndexOf g "\n")))
            inner (->> (subvec raw-lines (min (count raw-lines) l1) (max (min (count raw-lines) l1) (min (count raw-lines) (dec l2))))
                       (map str/trim) (remove str/blank?))
            near  (- l2 l1)]
        ;; the first piece ends its line (a divided word's hyphen, a footnote's mark aside)
        ;; and the next begins one
        (when (and (str/blank? tail) (seq inner) (or (#{"" "-"} head) (mark? head)))
          (cond
            (every? #(re-matches stamp %) inner) "a time mark"
            (and (<= near 80) (some #(re-find #"^--- page \d+\b|^\d{1,4}\s*-{6,}\s*$" %) inner)) "a page break"
            ;; (an extraction that marks a page 'page N' under a rule)
            (and (some #(re-matches #"page \d{1,4}" %) inner) (every? #(re-matches #"-{3,}|page \d{1,4}" %) inner)) "a page break"
            (every? (fn [l] (or (re-matches #"\d{1,4}" l)
                                (let [[exact & fuzzy] (furniture-keys l)]
                                  (or (@furniture exact)
                                      ;; a head read a little differently: by its letters, where it bears a page's number
                                      (and (re-find #"^\d{1,4}\b|\b\d{1,4}$" l) (some @furniture fuzzy))))))
                    inner) "a running head"
            (and (<= near 15) (re-find #"^(?:Figure|Fig\.|Table)\s*\d" (first inner))) "a figure's caption"
            (and (<= near 14) (re-find #"^(?:\d{1,2}(?=\p{Lu})|[*†‡∗])" (first inner))) "a page's footnotes"))))))

(defn- index-in
  "Where `needle` first begins in `text` at or after `at` and before `hi` (-1 if nowhere),
  reading no further than `hi`."
  [^String text ^String needle at hi]
  (let [at (long at) hi (min (count text) (long hi))]
    (cond
      (>= at hi) -1
      (= hi (count text)) (.indexOf text needle (int at))
      :else (let [i (.indexOf (subs text at hi) needle)] (if (neg? i) -1 (+ at i))))))

(defn- split-find
  "A needle found in pieces with the source's apparatus between them (`gap-kind`), in a
  hyphen-free reading -> {:s :e :across [what stood between …]} or nil. The break is
  looked for from the needle's beginning, then (a break after its first word) from its end."
  [{:keys [^String text ^bytes flags] :as r} {^String nt :text ^bytes nf :flags :as nd} from limit depth]
  (let [n (count nt) find (direct r) seed-n 8
        flag? (fn [ti ni] (or (zero? ni) (let [t (aget flags (int ti))] (or (= t 2) (= t (aget nf (int ni)))))))]
    (when (>= n 12)
      (or
       (let [seed (subs nt 0 seed-n)]
         (loop [at (long from), tries 0]
           (let [s (long (index-in text seed at (+ (long limit) seed-n)))]
             (when (and (>= s 0) (<= s limit) (< tries 40))
               (let [k   (loop [k 0]
                           (if (and (< k n) (< (+ s k) (count text)) (= (.charAt nt k) (.charAt text (+ s k))) (flag? (+ s k) k))
                             (recur (inc k))
                             k))
                     hit (cond
                           (= k n) {:s s :e (+ s n)}
                           (>= k seed-n)
                           (first (for [back (range 0 6)
                                        :let [k' (- k back)]
                                        :when (and (>= k' 6) (>= (- n k') 3))
                                        :let [tail (sub-needle nd k') e (+ s k') lim (+ e 6000)]
                                        m (concat (take 4 (take-while some? (iterate #(when % (find tail (inc (:s %)) lim)) (find tail e lim))))
                                                  (when (pos? depth) (some-> (split-find r tail e lim (dec depth)) vector)))
                                        :let [g (gap-kind r e (:s m))]
                                        :when g]
                                    {:s s :e (:e m) :across (into [g] (:across m))})))]
                 (or hit (recur (inc s) (inc tries))))))))
       ;; from its end: all of it after its first letters, and those nearest before
       (let [seed (subs nt seed-n)]
         (loop [at (long from), tries 0]
           (let [p (long (index-in text seed at (+ (long limit) n 6000)))]
             (when (and (>= p 0) (< tries 40))
               (let [end (+ p (- n seed-n))
                     k   (loop [k 0]
                           (if (and (< k n) (<= 0 (- end 1 k)) (= (.charAt nt (- n 1 k)) (.charAt text (- end 1 k)))
                                    (flag? (- end 1 k) (- n 1 k)))
                             (recur (inc k))
                             k))
                     hit (when (and (>= k seed-n) (< k n))
                           (first (for [back (range 0 6)
                                        :let [k' (- k back) m (- n k')]
                                        :when (and (>= k' 6) (>= m 2))
                                        :let [q    (- end k')
                                              head {:text (subs nt 0 m) :flags (java.util.Arrays/copyOfRange nf 0 (int (inc m)))}
                                              lo   (max 0 (- q 6000))
                                              win  (subs text lo q)
                                              hs   (loop [i (.lastIndexOf win ^String (:text head))]
                                                     (cond (neg? i) nil
                                                           (flags-ok? flags (:flags head) (+ lo i) m false) (+ lo i)
                                                           :else (recur (.lastIndexOf win ^String (:text head) (int (dec i))))))]
                                        :when (and hs (>= hs from) (<= hs limit))
                                        :let [g (gap-kind r (+ hs m) q)]
                                        :when g]
                                    {:s hs :e end :across [g]})))]
                 (or hit (recur (inc p) (inc tries))))))))))))

(defn- across
  "A hyphen-free reading's finder of a needle across the source's apparatus."
  [r]
  (fn [nd from limit] (split-find r nd from limit 3)))

(defn- occurrences-in
  "Where the needles stand in one reading of a source, in their order and near each
  other, by the finders (each tried in turn) ->
  [{:from line :to line :at [where each begins] :end where the last ends :across […]}]."
  [{:keys [^ints lines]} finds needles]
  (let [needles (remove #(str/blank? (:text %)) needles)
        every   (fn [find nd] (take 200 (take-while some? (iterate #(when % (find nd (inc (:s %)) Integer/MAX_VALUE))
                                                                   (find nd 0 Integer/MAX_VALUE)))))]
    (when (seq needles)
      (vec (distinct
            (for [m0 (mapcat #(every % (first needles)) finds)
                  :let [r (reduce (fn [acc nd]
                                    (if-let [m (some #(% nd (:e acc) (+ (:e acc) 6000)) finds)]
                                      (-> acc (assoc :e (:e m)) (update :at conj (:s m)) (update :across into (:across m)))
                                      (reduced nil)))
                                  {:e (:e m0) :at [(:s m0)] :across (vec (:across m0))}
                                  (rest needles))]
                  :when r]
              (cond-> {:from (aget lines (:s m0)) :to (aget lines (max (:s m0) (dec (:e r)))) :at (:at r) :end (:e r)}
                (seq (:across r)) (assoc :across (vec (distinct (:across r)))))))))))

(defn- plain [parts] (map #(hash-map :text %) parts))

(defn occurrences
  "Where a quotation's parts stand in an indexed source, word for word: as it reads
  (a word divided at a line's end joined, then not), then white space aside (an OCR's
  'par t ia l'), then hyphens at line ends each read either way, then across the
  source's apparatus (`gap-kind`: the occurrence says what it stood :across)."
  [src parts]
  (when (:a src)
    (let [out (fn [occ] (seq (distinct (map #(dissoc % :at :end) occ))))]
      (or (out (occurrences-in (:a src) [(direct (:a src))] (plain parts)))
          (out (occurrences-in @(:b src) [(direct @(:b src))] (plain parts)))
          ;; white space aside altogether: an OCR's 'par t ia l', a word run into the next
          (out (occurrences-in @(:c src) [(direct @(:c src))] (plain (map #(str/replace % " " "") parts))))
          (out (occurrences-in @(:h src) [(direct @(:h src)) (across @(:h src))] (map needle parts)))))))

(defn case-occurrences
  "Where a quotation's parts stand in a source but for their letters' case ->
  [{:from :to :text (the source's words) :difference \"initial-capital\" (only the
  first letter's) or \"case\"}]."
  [src parts]
  (when (:a src)
    (let [h    @(:h src)
          lh   @(:lh src)
          nds  (remove #(str/blank? (:text %)) (map needle parts))
          lnds (map #(update % :text (fn [t] (:text (lower {:text t})))) nds)
          same (fn [nd s] (or ((direct h) nd s s) ((across h) nd s s)))
          ^String clean (:clean h) ^ints orig (:orig h)]
      (vec (for [{:keys [at end] :as occ} (occurrences-in lh [(direct lh) (across lh)] lnds)
                 :let [s0   (first at)
                       ;; every part as it is but the first's first letter
                       rest-same? (and (or (= 1 (count (:text (first nds)))) (same (sub-needle (first nds) 1) (inc s0)))
                                       (every? (fn [[nd s]] (same nd s)) (map vector (rest nds) (rest at))))]]
             (-> (dissoc occ :at :end)
                 (assoc :text (str/trim (str/replace (subs clean (aget orig s0) (inc (aget orig (dec end)))) #"\s+" " "))
                        :difference (if rest-same? "initial-capital" "case-or-punctuation"))))))))

(defn- lcs
  "The longest common subsequence of two vectors of words -> the pairs [i j] matched."
  [a b]
  (let [n (count a) m (count b)
        ^"[[I" t (make-array Integer/TYPE (inc n) (inc m))
        at (fn [i j] (aget ^ints (aget t (int i)) (int j)))]
    (doseq [i (range (dec n) -1 -1) j (range (dec m) -1 -1)]
      (aset ^ints (aget t (int i)) (int j)
            (int (if (= (a i) (b j)) (inc (at (inc i) (inc j))) (max (at (inc i) j) (at i (inc j)))))))
    (loop [i 0 j 0 out []]
      (cond
        (or (= i n) (= j m)) out
        (= (a i) (b j)) (recur (inc i) (inc j) (conj out [i j]))
        (>= (at (inc i) j) (at i (inc j))) (recur (inc i) j out)
        :else (recur i (inc j) out)))))

(defn- word-diff
  "How the source's words differ from the span's: '… kept [-the span's-] {+the source's+} kept …'."
  [a b pairs]
  (let [ops (loop [i 0 j 0 ps pairs out []]
              (if-let [[pi pj] (first ps)]
                (recur (inc (long pi)) (inc (long pj)) (rest ps)
                       (-> out
                           (into (map #(vector :del %) (subvec a i pi)))
                           (into (map #(vector :add %) (subvec b j pj)))
                           (conj [:same (a pi)])))
                (-> out (into (map #(vector :del %) (subvec a i))) (into (map #(vector :add %) (subvec b j))))))
        runs (partition-by first ops)]
    (str/join " "
              (for [[idx run] (map-indexed vector runs)
                    :let [k (ffirst run) ws (map second run)]]
                (case k
                  :del (str "[-" (str/join " " ws) "-]")
                  :add (str "{+" (str/join " " ws) "+}")
                  :same (cond
                          (<= (count ws) 5) (str/join " " ws)
                          (zero? idx) (str "… " (str/join " " (take-last 2 ws)))
                          (= idx (dec (count runs))) (str (str/join " " (take 2 ws)) " …")
                          :else (str (str/join " " (take 2 ws)) " … " (str/join " " (take-last 2 ws)))))))))

(defn nearest
  "The passage of an indexed source nearest a span, by its words in order (case and
  punctuation aside) -> {:ratio :from :to :text :diff}, or nil where the source shares
  too little with it."
  [src span]
  (when (:a src)
    (let [{:keys [words ^ints starts ^ints lines ^HashMap index]} @(:loose src)
          ^String text (:text (:a src))
          sw (vec (take 400 (:words (loose-words (str/join " " (split-parts span))))))
          n  (count sw)]
      (when (and (>= n 3) (seq words))
        (let [rare  (->> (map-indexed vector sw)
                         (keep (fn [[i w]] (when-let [ps (.get index w)] [i (count ps) ps])))
                         (sort-by second) (take 8))
              votes (frequencies (for [[i _ ps] rare, p (take 60 ps)] (quot (max 0 (- p i)) 4)))
              cands (map #(* 4 (first %)) (take 6 (sort-by (comp - val) votes)))
              slack (+ 6 (quot n 4))
              best  (->> (for [c cands
                               :let [from (max 0 (- c slack))
                                     to   (min (count words) (+ c n slack))
                                     win  (subvec words from to)
                                     ps   (lcs sw win)]
                               :when (seq ps)]
                           {:ratio (/ (double (count ps)) n) :from from :pairs ps :win win})
                         (sort-by (comp - :ratio)) first)
              exact (when-let [[i _ ps] (first rare)]
                      (first (for [q (take 2000 ps)
                                   :let [p (- q i)]
                                   :when (and (>= p 0) (<= (+ p n) (count words)) (= sw (subvec words p (+ p n))))]
                               p)))
              best  (if exact {:ratio 1.0 :from exact :pairs (mapv #(vector % %) (range n)) :win (subvec words exact (+ exact n)) :exact true} best)]
          (when (and best (>= (:ratio best) 0.4))
            (let [{:keys [from pairs win ratio]} best
                  ;; the passage: from the first word matched to the last, and as many words
                  ;; beyond each as the span has unmatched there (a first or last word changed)
                  j0 (max 0 (- (second (first pairs)) (first (first pairs))))
                  j1 (min (dec (count win)) (+ (second (last pairs)) (- (dec n) (first (last pairs)))))
                  w0 (+ from j0) w1 (+ from j1)
                  c0 (aget starts w0)
                  c1 (+ (aget starts w1) (count (words w1)))]
              {:ratio ratio :exact (:exact best)
               :from (aget lines c0) :to (aget lines (dec c1))
               :text (subs text c0 (min (count text) c1))
               :diff (word-diff sw (subvec win j0 (inc j1)) (mapv (fn [[i j]] [i (- j j0)]) pairs))})))))))

;; ---------------------------------------------------------------- places

(defn- ranges
  "'12', '12–14', '3, 7-9' -> [[12 12]] …"
  [s]
  (vec (for [[_ a b] (re-seq #"(\d+)(?:\s*[–—-]\s*(\d+))?" (str s))
             :let [a (parse-long a) b (if b (parse-long b) a)]]
         ;; '131–5' is 131–135
         [a (if (< b a) (let [m (long (Math/pow 10 (count (str b))))] (+ (* (quot a m) m) b)) b)])))

(def ^:private number-list "\\d+(?:\\s*[–—-]\\s*\\d+)?(?:\\s*(?:,|and|&)\\s*\\d+(?:\\s*[–—-]\\s*\\d+)?)*")

(defn- seconds
  "'00:52:11' or '52:11' in seconds."
  [t]
  (reduce (fn [acc p] (+ (* 60 acc) (parse-long p))) 0 (str/split t #":")))

(defn- section-locator
  "A place named by its heading: '§13.9', '§ \"Types\"', 'ch. 12 §12.11', 'chapter
  introduction', 'a. 2 ad 3' (an article of a question and its part)."
  [tail]
  (when-let [whole (re-find #"(?i)^[\s,;:(]*(?:(?:ch\.|chapter|preface|§|a\.\s*\d)[^)\n]{0,90})" tail)]
    (let [tokens (vec (concat
                       (for [[_ ns t] (re-seq #"§+\s*(?:(\d+(?:\.\d+)*[A-Za-z]?(?:\s*(?:,|and|–|-)\s*\d+(?:\.\d+)+)*)|['\"“]([^'\"”]{3,80})['\"”])" whole)
                             tok (if ns (map #(hash-map :num %) (re-seq #"\d+(?:\.\d+)*[A-Za-z]?" ns)) [{:title t}])]
                         tok)
                       (for [[_ n part k] (re-seq #"\ba\.\s*(\d+)(?:\s*(co|s\.\s?c|ad|arg)\.?\s*(\d+)?)?" whole)]
                         {:article (parse-long n) :part (some-> part (str/replace #"[.\s]" ""))
                          :n (some-> k parse-long)})
                       ;; '§25.11–§25.13' names the sections between too
                       (for [[_ c a b] (re-seq #"§+\s*(\d+)\.(\d+)\s*[–—-]\s*§*\s*\1\.(\d+)" whole)
                             k (range (inc (parse-long a)) (parse-long b))
                             :when (< (- (parse-long b) (parse-long a)) 40)]
                         {:num (str c "." k)})
                       (when (re-find #"(?i)chapter introduction" whole) [{:intro true}])))]
      (when (seq tokens) {:kind :section :tokens tokens :text (str/trim whole)}))))

(declare locator*)

(defn- stamp-ranges
  "The seconds a time mark (or a span of two) names. A mark of two fields is minutes and
  seconds, or — beside a transcript marked in hours — hours and minutes: both are given."
  [a b]
  (let [b (or b a) two? #(= 1 (count (filter #{\:} %)))]
    (cond-> [[(seconds a) (seconds b)]]
      (and (two? a) (two? b)) (conj [(* 60 (seconds a)) (+ 59 (* 60 (seconds b)))]))))

(defn- scope
  "What of a citation's tail is the citation's own: its parenthesis where it opens with
  one, else up to the parenthesis that closes around it, the next one opened, a
  quotation, or the sentence's end."
  [^String tail]
  (let [t (str/replace tail #"^[\s,;:]+" "")]
    (if (str/starts-with? t "(")
      (loop [i 0 depth 0]
        (cond (>= i (count t)) t
              (= \( (.charAt t i)) (recur (inc i) (inc depth))
              (= \) (.charAt t i)) (if (= 1 depth) (subs t 0 (inc i)) (recur (inc i) (dec depth)))
              :else (recur (inc i) depth)))
      (or (re-find #"^[^()\"“”«»]*?(?=[()\"“”«»]|[.!?]\s|$)" t) t))))

(defn locator
  "The place a citation names, read from the text right after its link ->
  {:kind :page|:lines|:slash|:para|:section|:time|:note|:other, :ranges [[a b] …], :text
  what was read, :alts [the other places it names with it: '¶35, ¶43', 'page 5, note 18;
  page 10', '00:26:06, 00:38:23' …]}, or nil where it names none."
  [tail]
  (when-let [l (locator* tail)]
    (let [tail (str/replace (first (str/split (str tail) #"\[\[" 2)) #"\s+" " ")
          sc   (scope (subs tail 0 (min 200 (count tail))))
          alts (concat
                (for [[_ _ nums] (re-seq (re-pattern (str "\\b(pages?|pp?\\.)\\s*(" number-list ")")) sc)] {:kind :page :ranges (ranges nums)})
                (for [[_ _ nums] (re-seq (re-pattern (str "\\b(lines?|ll?\\.)\\s*(" number-list ")")) sc)] {:kind :lines :ranges (ranges nums)})
                (for [[_ _ nums] (re-seq (re-pattern (str "(¶+|\\bparas?\\.?|\\bparagraphs?)\\s*(" number-list ")")) sc)] {:kind :para :ranges (ranges nums)})
                (for [[_ a b] (re-seq #"(?<![\d:])(\d{1,2}:\d\d(?::\d\d)?)\]?(?:\s*[–—-]\s*\[?(\d{1,2}:\d\d(?::\d\d)?))?" sc)] {:kind :time :ranges (stamp-ranges a b)})
                (for [[_ nums] (re-seq (re-pattern (str "(?i)\\b(?:foot)?notes?\\s*(" number-list ")")) sc)] {:kind :note :ranges (ranges nums)}))
          alts (vec (distinct (remove #(= [(:kind %) (:ranges %)] [(:kind l) (:ranges l)]) alts)))]
      (cond-> (update l :text #(-> % (str/replace #"^[\s,;:(]+" "") (str/replace #"[\s,;:(]+$" "")))
        (seq alts) (assoc :alts alts)))))

(defn- locator*
  "`locator`'s first place, its :text as matched."
  [tail]
  (let [tail (str/replace (first (str/split (str tail) #"\[\[" 2)) #"\s+" " ")
        tail (subs tail 0 (min 140 (count tail)))
        lead "^[\\s,;:(]*(?:[^\\[\\]()\\n;]{0,60}?[,(]\\s*)?"
        ;; a word spelled out ('pages', 'lines') is a place after any words; an
        ;; abbreviation ('p.', 'l.') only after a comma or a parenthesis
        wide "^[\\s,;:(]*(?:[^\\[\\]()\\n;]{0,60}?[,(\\s]\\s*)?"
        hit  (fn [kind lead re] (when-let [[whole _ nums] (re-find (re-pattern (str lead re)) tail)]
                                  {:kind kind :ranges (ranges nums) :text (str/trim whole)}))]
    (or (hit :page lead (str "(pages?|pp?\\.|PDF pages?)\\s*(" number-list ")"))
        (hit :lines lead (str "(lines?|ll?\\.)\\s*(" number-list ")"))
        (hit :page wide (str "(pages?)\\s*(" number-list ")"))
        (hit :lines wide (str "(lines?)\\s*(" number-list ")"))
        (when-let [[whole n] (re-find #"^[\s,;:(]*/\s*(\d+)\s*/" tail)] {:kind :slash :ranges (ranges n) :text (str/trim whole)})
        (hit :para lead (str "(¶+|paras?\\.?|paragraphs?)\\s*(" number-list ")"))
        (section-locator tail)
        (when-let [[whole a b] (re-find #"^[\s,;:(]*(?:ep\.\s*\d+[,;]?\s*)?(?:lecture,\s*)?(?:at\s+)?\[?(\d{1,2}:\d\d(?::\d\d)?)\]?(?:\s*[–—-]\s*\[?(\d{1,2}:\d\d(?::\d\d)?))?" tail)]
          {:kind :time :ranges (stamp-ranges a b) :text (str/trim whole)})
        ;; a footnote: by its number, or 'a footnote' (any of the source's)
        (when-let [[whole nums] (re-find (re-pattern (str "(?i)" lead "(?:foot)?notes?\\s*(" number-list ")")) tail)]
          {:kind :note :ranges (ranges nums) :text (str/trim whole)})
        (when-let [whole (re-find #"(?i)^[\s,;:(]*(?:(?:in |which )?(?:a|the|its|one) footnote)\b" tail)]
          {:kind :note :ranges [] :text (str/trim whole)})
        (when-let [whole (re-find #"(?i)^[\s,;:(]*(?:§|a\.\s*\d|q\.\s*\d|qq\.|cap\.|c\.\s*\d|ch\.|chapter|sec\.|section|art\.|ad \d|co\.|arg\.|heading|under|book |lib\.|lect|prooem|proem|tr\.\s*\d|n\.\s*\d|nn\.|no\.\s*\d|(?:the )?(?:opening|closing|first|last|final) (?:paragraphs?|lines?|sentences?|section|pages?|words)\b)[^)\n]{0,50}" tail)]
          {:kind :other :text (str/trim whole)}))))

(defn- para-ranges
  "The lines of numbered paragraphs a..b of a source (a paragraph begins 'N.')."
  [src [a b]]
  (let [heads (marked-lines (:raw-lines src) #"^\s*#{1,6}\s.*?¶\s*(\d{1,4})\b")
        ;; where a work's sections are headed '¶ N', that is what ¶N names, and one with
        ;; no such heading is not looked for among the numbered lines
        marks (if (seq heads) heads @(:paras src))
        start (first (keep (fn [[l n]] (when (= n a) l)) marks))
        end   (first (keep (fn [[l n]] (when (and start (> n b) (> l start)) (dec l))) marks))]
    (when start [start (or end (count (:raw-lines src)))])))

(defn- section-ranges
  "The lines of the sections a locator's tokens name, by the source's Markdown headings:
  a section runs to the next heading of its level or above -> [[a b] …] (empty where the
  source has no such heading)."
  [src tokens]
  (let [lines (:raw-lines src)
        heads (vec (keep-indexed (fn [i l] (when-let [[_ h t] (re-matches #"\s*(#{1,6})\s+(.*)" l)]
                                             {:line (inc i) :level (count h) :text (compared t)}))
                                 lines))
        ;; a heading that bears a number of the book's own ('¶ 8.', '5.2', 'II.', 'Chapter 3')
        numbered? #(re-find #"(?i)^(?:\d|[IVX]+\.\s|.{0,12}[¶§]\s*\d|(?:chapter|part|book|appendix)\b)" (:text %))
        ;; a section runs to the next heading of its level or above; a numbered one, where a
        ;; later heading of its level is numbered too, to the next such (its unnumbered
        ;; sub-headings may stand at its own level: '### ¶ 7.' … '### A. The Concept of …')
        end   (fn [{:keys [line level] :as h} within]
                (let [after (filter #(and (> (:line %) line) (<= (:level %) level)) heads)
                      stop  (if (and (numbered? h) (some #(and (= level (:level %)) (numbered? %)) after))
                              (first (filter #(or (< (:level %) level) (numbered? %)) after))
                              (first after))]
                  (or (some-> stop :line dec) within (count lines))))
        find1 (fn [pred [lo hi]] (first (filter #(and (<= lo (:line %) hi) (pred (:text %))) heads)))
        every (fn [pred] (filter #(pred (:text %)) heads))
        all   [1 (count lines)]]
    (vec (mapcat
          (fn [{:keys [num title intro article part]}]
            (cond
              num (for [h (every #(re-find (re-pattern (str "(?<![\\d.])" (java.util.regex.Pattern/quote num) "(?![\\d]|\\.\\d)")) %))]
                    [(:line h) (end h nil)])
              ;; the heading of that title, else every heading that holds it
              title (let [t (str/lower-case (compared title))]
                      (for [h (or (seq (every #(= (str/lower-case %) t))) (every #(str/includes? (str/lower-case %) t)))]
                        [(:line h) (end h nil)]))
              intro (when-let [h (second heads)]
                      [[1 (max 1 (dec (:line (or (first (filter #(re-find #"^\d+\.\d+" (:text %)) heads)) h))))]])
              article (when-let [h (find1 #(re-find (re-pattern (str "(?i)^(?:# )?articulus " article "$")) %) all)]
                        (let [whole [(:line h) (end h nil)]
                              word  ({"co" "respondeo" "sc" "sed contra" "ad" "ad objectiones" "arg" "objectiones"} part)
                              sub   (when word (find1 #(str/starts-with? (str/lower-case %) word) whole))]
                          [(if sub [(:line sub) (end sub (second whole))] whole)]))))
          tokens))))

(declare at-place?)

(defn- at-place1
  "`at-place?` of one place (a locator without its :alts)."
  [src {:keys [kind ranges] :as loc} {:keys [from to]}]
  (let [overlap? (fn [[a b] lo hi] (and lo hi (<= a hi) (<= lo b)))]
    (case kind
      :lines (boolean (some #(overlap? % from to) ranges))
      :page (when (seq (:pages src))
              (boolean (some #(overlap? % (unit-at (:pages src) from) (unit-at (:pages src) to)) ranges)))
      ;; a line that holds the mark belongs to the page before it too
      :slash (when (seq (:slashes src))
               (let [hi (unit-at (:slashes src) to)
                     lo (or (unit-at (:slashes src) (dec from)) (some-> (unit-at (:slashes src) from) dec))]
                 (cond
                   (some #(overlap? % (or lo hi) hi) ranges) true
                   ;; a printed page's marks do not always run in the text's order (a
                   ;; chapter's verses stand before its commentary): a page beside the
                   ;; cited one is not said to be wrong
                   (and hi (some (fn [[a b]] (overlap? [(dec a) (inc b)] (or lo hi) hi)) ranges)) nil
                   :else false)))
      :para (let [rs (keep #(para-ranges src %) ranges)]
              (when (seq rs) (boolean (some #(overlap? % from to) rs))))
      :section (let [rs (section-ranges src (:tokens loc))]
                 (when (seq rs) (boolean (some #(overlap? % from to) rs))))
      ;; a transcript's time marks: the passage begins at the last mark before it
      :time (when (seq (:times src))
              (let [lo   (or (unit-at (:times src) from) 0)
                    next (first (keep (fn [[l t]] (when (> l to) t)) (:times src)))]
                (boolean (some #(overlap? % lo (if next (max lo (dec next)) Long/MAX_VALUE)) ranges))))
      ;; a footnote by its number; with none, any footnote of the source
      :note (let [defs (:defs @(:notes src))]
              (when (seq defs)
                (let [rs (if (seq ranges)
                           (for [[a b] ranges, k (range a (inc b)), r (defs (str k))] r)
                           (apply concat (vals defs)))]
                  (boolean (some #(overlap? % from to) rs)))))
      nil)))

(defn at-place?
  "Does an occurrence {:from :to} (lines) stand at the place a locator names in `src`
  — at any of the places it names, or in a footnote that one of them refers to (a
  footnote's text stands at the file's end, outside the paragraph that cites it)?
  -> true, false, or nil where the place cannot be resolved in this source."
  [src loc {:keys [from to] :as occ}]
  (let [places (cons loc (:alts loc))
        rs     (map #(at-place1 src % occ) places)]
    (cond
      (some true? rs) true
      ;; in a footnote whose mark stands at the place
      (and (some false? rs)
           (let [{:keys [defs refs]} @(:notes src)]
             (some (fn [[id rngs]]
                     (and (some (fn [[a b]] (and (<= a to) (<= from b))) rngs)
                          (some (fn [line] (some #(true? (at-place1 src % {:from line :to line}))
                                                 (remove #(= :note (:kind %)) places)))
                                (refs id))))
                   defs)))
      true
      :else (first rs))))

(defn place-of
  "An occurrence's place in words, in the source's own units: its page where the source
  has pages, and its lines."
  [src {:keys [from to]}]
  (let [lines (if (= from to) (str "line " from) (str "lines " from "–" to))
        unit  (fn [marks word] (when (seq marks)
                                 (let [a (unit-at marks from) b (unit-at marks to)]
                                   (when a (if (= a b) (str word a) (str word a "–" b))))))]
    (str/join ", " (remove nil? [(unit (:pages src) "page ") (unit (:slashes src) "/ ") lines]))))

(declare place-text)

(defn- language-at
  "The language of a source at a locator (`place-text`), worked out once for each place."
  [src loc]
  (let [k [(:kind loc) (:ranges loc) (:tokens loc)]]
    (if-let [cache (:langs src)]
      (let [hit (get @cache k ::none)]
        (if (= ::none hit)
          (let [l (language (place-text src loc))] (swap! cache assoc k l) l)
          hit))
      (language (place-text src loc)))))

(defn- place-text
  "The source's text at a locator (to tell its language), or the head of the source."
  [src {:keys [kind ranges tokens]}]
  (let [lines (:raw-lines src)
        pick  (fn [a b] (let [lo (min (count lines) (max 0 (dec a)))]
                          (str/join "\n" (subvec lines lo (max lo (min (count lines) b))))))
        start (fn [marks n] (first (keep (fn [[l k]] (when (= k n) l)) marks)))
        of    (fn [marks] (when-let [[a b] (first ranges)]
                            (when-let [s (start marks a)]
                              (pick s (or (first (keep (fn [[l k]] (when (and (> k b) (> l s)) l)) marks)) (+ s 80))))))
        t     (case kind
                :lines (when-let [[a b] (first ranges)]
                         (let [t (pick a b)] (if (>= (count (re-seq #"\p{L}+" t)) 12) t (pick (- a 3) (+ b 3)))))
                :page (of (:pages src))
                :slash (of (:slashes src))
                :para (when-let [[a b] (some-> (para-ranges src (first ranges)))] (pick a b))
                :section (when-let [[a b] (first (section-ranges src tokens))] (pick a (min b (+ a 80))))
                nil)]
    (if (and t (>= (count (re-seq #"\p{L}+" t)) 12))
      t
      (let [s (:text src)] (subs s 0 (min 20000 (count s)))))))

(defn place-lines
  "The lines of a source a locator names, where they can be told -> [[from to] …] (1-based,
  inclusive; every place it names, `:alts` included), or nil where the place cannot be
  resolved in this source (a place of a kind the source is not marked in, a place named
  in words)."
  [src loc]
  (let [n     (count (:raw-lines src))
        unit  (fn [marks [a b]]
                (when-let [s (first (keep (fn [[l k]] (when (<= a k b) l)) marks))]
                  [s (or (first (keep (fn [[l k]] (when (and (> k b) (> l s)) (dec l))) marks)) n)]))
        one   (fn [{:keys [kind ranges tokens]}]
                (case kind
                  :lines (for [[a b] ranges :when (<= a n)] [(max 1 a) (min n b)])
                  :page (keep #(unit (:pages src) %) ranges)
                  :slash (keep #(unit (:slashes src) %) ranges)
                  :para (keep #(para-ranges src %) ranges)
                  :section (section-ranges src tokens)
                  :time (for [[a b] ranges
                              :let [before (last (filter (fn [[_ t]] (<= t a)) (:times src)))
                                    after  (first (filter (fn [[_ t]] (> t b)) (:times src)))]
                              :when (and (seq (:times src)) (or before after))]
                          [(or (first before) 1) (if after (max (or (first before) 1) (dec (first after))) n)])
                  :note (let [defs (:defs @(:notes src))]
                          (for [[a b] ranges, k (range a (inc b)), r (defs (str k))] r))
                  nil))
        rs    (vec (distinct (mapcat one (cons loc (:alts loc)))))]
    (when (seq rs) rs)))

;; ---------------------------------------------------------------- the marks of a translation

(defn- kb-file ^java.io.File [name] (nss/file "lint" name))

(defn marks
  "The marks of a translation in force: the candidates of quote-marks.json that `chosen`
  names (the knowledge base's lint/quote-marks.json decides, else the program's file:
  none). -> {:chosen [mark …] :candidates [mark …]}"
  []
  (let [base (json/read-str (slurp (io/resource "wiki/quote-marks.json")))
        own  (let [f (kb-file "quote-marks.json")] (when (.isFile f) (json/read-str (slurp f))))
        ids  (set (get (or own base) "chosen"))
        cs   (into (vec (get base "candidates")) (get own "candidates"))]
    {:candidates cs :chosen (vec (filter #(ids (get % "id")) cs))}))

(defn- marked?
  "Is a span marked as translation by one of `chosen`? `before` and `after` are the
  block's text on either side of the span's quote marks; `open` the glyph that opened it."
  [chosen {:keys [before after open]}]
  (boolean (some (fn [m]
                   (case (get m "kind")
                     "after" (re-find (re-pattern (get m "pattern")) (str after))
                     "before" (re-find (re-pattern (get m "pattern")) (str before))
                     "quotes" (= open (get m "open"))
                     nil))
                 chosen)))

;; ---------------------------------------------------------------- the page

(def ^:private cite-link #"\[\[(source|raw|ann|wp|rldev|osdev|lm):([^\]|#\n]+)(?:#[^\]|\n]*)?(?:\|[^\]\n]*)?\]\]|\[\[(facts)#([^\]|\n]+)\]\]|(?<![\w:/\[.])(raw)/([A-Za-z0-9._/-]*[A-Za-z0-9])")

(defn- blank-out
  "`s` with every match of `re` made spaces (its line breaks kept), so that offsets stand."
  [s re]
  (str/replace s re (fn [m] (str/replace (if (string? m) m (first m)) #"[^\n]" " "))))

(defn- blocks
  "A page's blocks outside code, headings and the Sources section: paragraphs, each list
  item, each table row, each run of blockquote lines -> [{:line :text :quote?}]."
  [markdown]
  (let [lines (str/split (str markdown) #"\n" -1)]
    (loop [i 0, fence nil, sources? false, cur nil, out []]
      (let [flush (fn [] (if cur (conj out cur) out))]
        (if (>= i (count lines))
          (flush)
          (let [l (lines i) t (str/triml l)]
            (cond
              fence (recur (inc i) (when-not (and (str/starts-with? t fence) (str/blank? (str/replace t (re-pattern (str "^" fence "+")) ""))) fence)
                           sources? nil (flush))
              (re-find #"^(```+|~~~+)" t) (recur (inc i) (subs t 0 3) sources? nil (flush))
              (re-find #"^#{1,6}\s" t) (recur (inc i) nil
                                             (if (re-find #"^#{1,2}\s" t) (boolean (re-find #"(?i)^#{1,2}\s+(sources|references|bibliography)\s*$" t)) sources?)
                                             nil (flush))
              sources? (recur (inc i) nil true nil out)
              (str/blank? t) (recur (inc i) nil false nil (flush))
              (str/starts-with? t ">")
              (let [body (str/replace t #"^>\s?" "")]
                (if (:quote? cur)
                  (recur (inc i) nil false (update cur :text str "\n" body) out)
                  (recur (inc i) nil false {:line (inc i) :text body :quote? true} (flush))))
              (or (re-find #"^([-*+]|\d{1,3}[.)])\s" t) (str/starts-with? t "|") (:quote? cur) (nil? cur))
              (recur (inc i) nil false {:line (inc i) :text l} (flush))
              :else (recur (inc i) nil false (update cur :text str "\n" l) out))))))))

(defn citations
  "The citations of a block's text -> [{:start :end :ns :ref :locator}], in order."
  [^String text]
  (let [m (re-matcher cite-link text)]
    (loop [out []]
      (if (.find m)
        (let [ns  (or (.group m 1) (.group m 3) (.group m 5))
              ref (str/trim (or (.group m 2) (.group m 4) (.group m 6)))]
          (recur (conj out {:start (.start m) :end (.end m) :ns ns :ref ref
                            :locator (when (#{"source" "raw"} ns) (locator (subs text (.end m))))})))
        out))))

(defn- bare-locators
  "The places a block names with no link — '(line 3)', '(§13.9)', '(pages 4–5)',
  '(SOM §8.2; line 157)', '(\"its English\"; ad 2, line 153)', '(¶35, ¶43)', '(footnote
  2)', '(same section)', a reply named in prose ('Reply ad 3:'), 'a footnote says' — as
  citations of the source the block last linked before them, else of `default`, the
  source the page last cited before the block (`default-loc` its place)."
  [^String masked explicit default default-loc]
  (let [text?  #(#{"source" "raw"} (:ns %))
        source (fn [off] (or (some-> (last (filter #(and (text? %) (<= (:end %) off)) explicit)) (select-keys [:ns :ref]))
                             default))
        cite   (fn [off loc & [more]]
                 (when-let [d (and loc (source off))]
                   (merge d {:start off :end (inc off) :locator loc :inherited true} more)))
        ;; a parenthesis right after a link is that link's own place
        linked? (fn [off] (re-find #"\u0001[\s,;]*\(?$" (subs masked 0 off)))
        groups (let [m (re-matcher #"\(([^()\u0001]{1,400})\)" masked)]
                 (loop [out []]
                   (if (.find m)
                     (let [c (.group m 1)]
                       (recur (conj out
                                    ;; (one that names the wiki's own pages is left to the rule below)
                                    (when-not (or (linked? (.start m)) (str/includes? c "[["))
                                      (if (re-matches #"(?i)\s*(?:the )?same (?:section|place|page|pages|passage|paragraph|article|chapter|lines?)\s*" c)
                                        (cite (.start m) {:kind :other :text (str/trim c)} {:same true})
                                        (cite (.start m)
                                              (let [l (or (locator (str "(" c ")"))
                                                          ;; the place stands last, after a reference or the page's English
                                                          (some #(locator (str "(" % ")")) (reverse (str/split c #";"))))]
                                                ;; a parenthesis is taken for a citation only by a place
                                                ;; it names outright
                                                (when (and (or (not= :other (:kind l))
                                                               (re-find #"(?i)^(?:the )?(?:opening|closing|first|last|final) " (str (:text l))))
                                                           ;; 'l. 1' is as often a lectio as a line
                                                           (not (and (= :lines (:kind l)) (re-find #"(?<![\p{L}])ll?\.\s*\d" (str (:text l))))))
                                                  l))
                                              ;; 'a footnote says' governs what follows it
                                              (when (re-find #"(?i)^\(?\s*(?:in\s+|which\s+)?(?:a|the|its|one)\s+footnote\b" c) {:sentence-only true})))))))
                     out)))
        old    (let [m (re-matcher #"\((?=\s*(?:pages?\b|pp?\.|lines?\b|ll?\.|¶|§|/ ?\d|ch\.\s*\d|chapter\b|preface\b|a\.\s*\d|ep\.\s*\d|\d{1,2}:\d\d))|\((?=[^()\[\]\u0001]{0,40}?\b(?:lines?|pages?|pp?\.)\s*\d)|(?<=\b(?:at|on|in|from) )(?=(?:lines?|pages?) \d)|(?<![(\w¶])(?=¶\s*\d)|\((?=\s*\[\[[^\]\n]*\]\][,;]?\s+(?:a\.\s*\d|§|¶|pages?\b|pp?\.|lines?\b|ch\.\s*\d))" masked)]
                 (loop [out []]
                   (if (.find m)
                     (recur (conj out (when-not (linked? (.start m))
                                        (cite (.start m) (locator (str/replace (subs masked (.start m)) #"^\(\s*\[\[[^\]\n]*\]\][,;]?\s*" "("))))))
                     out)))
        depth  (fn [off] (reduce (fn [d c] (case c \( (inc d) \) (max 0 (dec d)) d)) 0 (subs masked 0 off)))
        prose  (concat
                ;; a reply or an objection of the article last cited: 'Reply ad 3:', '; ad 2,'
                (let [m (re-matcher #"(?<=^|[.;:] |Reply |Replies: )(ad|arg\.) (\d{1,2})(?=[,:]? )" masked)]
                  (loop [out []]
                    (if (.find m)
                      (recur (conj out (when (zero? (depth (.start m)))
                                         (cite (.start m) {:kind :section :text (str (.group m 1) " " (.group m 2))
                                                           :tokens [{:part (str/replace (.group m 1) "." "") :n (parse-long (.group m 2))}]}
                                               {:of-article true :sentence-only true}))))
                      out)))
                ;; 'a footnote says …': any footnote of the source
                (let [m (re-matcher #"(?i)\b(?:a|the|its|one)\s+footnote\b(?!\s*\d)" masked)]
                  (loop [out []]
                    (if (.find m)
                      (recur (conj out (cite (.start m) {:kind :note :ranges [] :text "a footnote"} {:sentence-only true})))
                      out))))
        all    (->> (concat groups old prose) (remove nil?) (sort-by :start)
                    (reduce (fn [out c] (if (some #(= (:start %) (:start c)) out) out (conj out c))) []))]
    ;; what takes its place from the citation before it
    (->> (sort-by :start (concat explicit all))
         (reduce (fn [out c]
                   (cond
                     (:same c) (let [p (or (last (filter :locator out)) (when default-loc (assoc default :locator default-loc)))]
                                 (cond-> out p (conj (merge (dissoc c :same) (select-keys p [:ns :ref :locator])))))
                     (:of-article c) (let [a (some #(some :article (:tokens (:locator %))) (reverse out))]
                                       (cond-> out a (conj (-> (dissoc c :of-article)
                                                               (update-in [:locator :tokens 0] assoc :article a)
                                                               (update-in [:locator :text] #(str "a. " a " " %))))))
                     :else (conj out c)))
                 [])
         (filterv :inherited))))

(defn- sentence-bounds
  "Where a block's sentences end (offsets), a parenthesis after a full stop belonging to
  the sentence before it."
  [^String masked]
  (let [m (re-matcher #"[.!?]['\"”’*_]*\s+(?=[\p{Lu}\"“‘*_\[])" masked)]
    (loop [out []] (if (.find m) (recur (conj out (.end m))) out))))

(defn- governing
  "The citations that govern a span [s e) of a block: the one it stands right after
  (with those that stand with it in one group), else the first after it in its sentence
  (with its group), else the last before it in its sentence, else the first after it in
  the block, else the last before it."
  [cites bounds ^String masked s e]
  (let [sent-start (or (last (filter #(<= % s) bounds)) 0)
        sent-end   (or (first (filter #(>= % e) bounds)) (count masked))
        near?      (fn [a b] ;; nothing but a few words between two citations
                     (let [gap (subs masked (min (:end a) (:start b)) (:start b))]
                       (and (< (count gap) 70) (not (re-find #"['\"“”«»]|[.!?]\)?\s+\p{Lu}" gap)))))
        group      (fn [c] ;; the citations that follow `c` in one group
                     (loop [g [c] more (drop-while #(<= (:start %) (:start c)) cites)]
                       (let [n (first more)]
                         (if (and n (near? (peek g) n)) (recur (conj g n) (rest more)) g))))
        group-back (fn [c] ;; … and those that stand before it in one
                     (loop [g (list c) more (reverse (take-while #(< (:start %) (:start c)) cites))]
                       (let [p (first more)]
                         (if (and p (near? p (first g))) (recur (conj g p) (rest more)) (vec g)))))
        ;; a place named in prose ('a footnote says', 'Reply ad 3:') governs only what
        ;; follows it in its sentence
        after      (remove :sentence-only (filter #(>= (:start %) e) cites))
        after*     after
        before     (filter #(<= (:end %) s) cites)
        before*    (remove :sentence-only before)]
    ;; -> [citations scope other-citations other-scope]: the other side's nearest is tried
    ;; where the first does not hold the words at its place
    (cond
      (and (seq before) (re-matches #"[\s,;:(§]*" (subs masked (:end (last before)) s)))
      [(group-back (last before)) "the citation it stands with"]
      (some #(< (:start %) sent-end) after)
      [(group (first after)) "sentence, after" (some-> (last before*) vector) "block, before"]
      (some #(>= (:start %) sent-start) before)
      [[(last before)] "sentence, before" (when (seq after*) (group (first after*))) "block, after"]
      (seq after*) [(group (first after*)) "block, after" (some-> (last before*) vector) "block, before"]
      (seq before*) [[(last before*)] "block, before"]
      :else [[] nil])))

(defn- mask
  "A block's text with what is not prose made spaces: code spans, mathematics, HTML
  comments; and every citation link made a run of U+0001 (so no quotation spans one)."
  [text]
  (-> text
      (blank-out #"<!--.*?-->")
      ;; (a code span may run over a line's end)
      (blank-out #"(`+)(?:[^`\n]|\n(?!\s*\n))+?\1(?!`)")
      (blank-out #"(`+)[^\n]*?\1")
      (blank-out #"\$\$[\s\S]*?\$\$")
      (blank-out #"(?<![\\\w$])\$(?=\S)[^$\n]*?(?<=\S)\$(?![\w$])")
      (str/replace cite-link (fn [m] (apply str (repeat (count (first m)) \u0001))))
      ;; a quotation mark in a link's label is a title's, not a quotation's
      (blank-out #"\[\[[^\]\n]*[\"“”«»][^\]\n]*\]\]")
      (blank-out #"\[[^\]\n]*[\"“”«»][^\]\n]*\]\([^)\n]*\)")))

(defn- inches
  "A block's text with its inch marks made primes: a straight double quote after a digit
  or a fraction (`½\" dice`, `9\" pan`) where no quotation is open — one that is open, it
  closes ('the IBM 704\"')."
  ^String [^String s]
  (let [sb (StringBuilder. s)]
    (loop [i 0, open? false]
      (if (>= i (.length s))
        (str sb)
        (if (= \" (.charAt s i))
          (if (and (not open?) (pos? i) (re-matches #"[\p{N}\u00BC-\u00BE\u2150-\u215E]" (str (.charAt s (dec i)))))
            (do (.setCharAt sb i \u2033) (recur (inc i) false))
            (recur (inc i) (not open?)))
          (recur (inc i) open?))))))

(defn- unpaired
  "A block's text with the straight double quotes that open nothing made primes: one
  followed by a space and standing right after a word or a stop closes a quotation that
  began in another block (a displayed equation or a list broke it), and pairing it with
  the next would take the prose between two quotations for one."
  ^String [^String s]
  (let [sb (StringBuilder. s) n (.length s)]
    (loop [i 0, open? false]
      (if (>= i n)
        (str sb)
        (if (= \" (.charAt s i))
          (if (and (not open?) (pos? i) (< (inc i) n)
                   (Character/isWhitespace (.charAt s (inc i)))
                   (not (Character/isWhitespace (.charAt s (dec i)))))
            (do (.setCharAt sb i \u2033) (recur (inc i) false))
            (recur (inc i) (not open?)))
          (recur (inc i) open?))))))

(defn- quoted
  "The quoted spans of a block of prose, each with the citations that govern it."
  [text ^String masked cites bounds line-of default]
  (let [strip (fn [c] (select-keys c [:ns :ref :locator :inherited]))
        m     (re-matcher #"\"([^\"]+)\"|“([^”]+)”|«([^»]+)»|‘([^’]{16,})’(?!\p{L})" masked)]
    (loop [out []]
      (if (.find m)
        (let [[g scope g2 scope2] (governing cites bounds masked (.start m) (.end m))
              ;; the block's other citations, the nearest first: one of them is the span's
              ;; where it, and not the first, holds the words at its place
              others (->> cites
                          (remove (set (concat g g2)))
                          (sort-by #(min (Math/abs (long (- (:start %) (.end m)))) (Math/abs (long (- (.start m) (:end %))))))
                          (take 8)
                          (map #(hash-map :governed [(strip %)] :scope "block, another citation")))]
          (recur (conj out
                       {:line (line-of (.start m))
                          ;; a heading named in a citation (§ \"Types\") is no quotation
                          :heading? (boolean (re-find #"§\s*$" (subs masked 0 (.start m))))
                          :span (subs text (inc (.start m)) (dec (.end m)))
                          :masked (subs masked (inc (.start m)) (dec (.end m)))
                          :kind "quote" :open (subs masked (.start m) (inc (.start m)))
                          :before (subs masked (max 0 (- (.start m) 80)) (.start m))
                          :after (subs masked (.end m) (min (count masked) (+ (.end m) 120)))
                          :governed (mapv strip g) :scope scope :default default
                          :others (vec (concat (when (seq g2) [{:governed (mapv strip g2) :scope scope2}]) others))})))
        out))))

(defn cited-blocks
  "A page's blocks of prose (outside code, headings and the Sources section), each with
  how its citations were read -> [{:line :text :quote? :default (the source the page last
  cited before it, else its first) :masked (`mask`) :explicit (its links) :cites (its
  links and the places it names without one, in order) :bounds (where its sentences
  end)}]. What `spans` reads the quotations from, and `wiki.claim-units` the claims."
  [markdown]
  (let [text?  #(#{"source" "raw"} (:ns %))
        first-cite (first (filter text? (citations (str markdown))))]
    (vec (for [{:keys [text default] :as b}
               (rest (reductions (fn [prev b]
                                   (assoc b :default (or (last (filter text? (citations (:text prev)))) (:default prev))))
                                 {:text "" :default (some-> first-cite (select-keys [:ns :ref]))}
                                 (blocks markdown)))
               :let [masked   (unpaired (inches (mask text)))
                     explicit (citations text)
                     bare     (bare-locators masked explicit (some-> default (select-keys [:ns :ref])) (:locator default))]]
           (assoc b :masked masked :explicit explicit
                  :cites (vec (sort-by :start (concat explicit bare)))
                  :bounds (sentence-bounds masked))))))

(defn spans
  "The quoted spans of a page with the citations that govern each ->
  [{:line :span :kind :governed [{:ns :ref :locator}] :scope :before :after :open}]."
  [markdown]
  (let [text?  #(#{"source" "raw"} (:ns %))
        bs (cited-blocks markdown)]
    (vec
     (for [[bi {:keys [line text quote? default explicit cites bounds] :as b}] (map-indexed vector bs)
           :let [^String masked (:masked b)
                 bare   (filterv :inherited cites)
                 line-of (fn [off] (+ line (count (filter #(= \newline %) (subs masked 0 off)))))
                 strip  (fn [c] (select-keys c [:ns :ref :locator :inherited :soft]))
                 ;; a blockquote's lines, with where each begins in the block
                 mlines (str/split masked #"\n" -1)
                 starts (reductions + 0 (map #(inc (count %)) mlines))
                 attr-i (when quote? (first (keep-indexed (fn [i l] (when (re-find #"^\s*(?:—|--|―)" l) i)) mlines)))
                 body-n (or attr-i (count mlines))
                 ;; the wiki's own remark set as a blockquote (it links the wiki's pages and
                 ;; quotes inside itself) is prose
                 remark? (and quote? (not-any? text? explicit)
                              (re-find #"\[\[" (str/join "\n" (take body-n mlines)))
                              (re-find #"[\"“«]" (str/join "\n" (take body-n mlines))))]
           found (if (and quote? (not remark?))
                   ;; a blockquote: its text without its citations — a link, a place in
                   ;; parentheses that closes a line — and without its attribution (from
                   ;; the line that opens with a dash)
                   (let [tlines (str/split text #"\n" -1)
                         close  (fn [c] ;; where a bare place's parenthesis ends, if it closes its line
                                  (when (and (:inherited c) (= \( (.charAt masked (:start c))))
                                    (let [e (.indexOf masked ")" (int (:start c)))
                                          eol (let [j (.indexOf masked "\n" (int (:start c)))] (if (neg? j) (count masked) j))]
                                      (when (and (>= e 0) (< e eol) (re-matches #"[\s.,;:'\"”’*_]*" (subs masked (inc e) eol)))
                                        (:start c)))))
                         cuts   (keep close cites)
                         body   (->> (map (fn [l ^String ml o]
                                            (subs l 0 (min (count l)
                                                           (let [i (.indexOf ml "\u0001")] (if (neg? i) (count l) i))
                                                           (or (first (for [c cuts :when (<= o c (+ o (count ml)))] (- c o))) (count l)))))
                                          (take body-n tlines) (take body-n mlines) starts)
                                     (str/join "\n") str/trim)
                         ;; quotation marks around the whole of it are the page's
                         body   (or (when-let [[_ inner] (re-matches #"(?s)[\"“«]\s*(.+?)\s*[\"”»][.,;:]?" body)]
                                      (when-not (re-find #"[\"“”«»]" inner) inner))
                                    body)
                         attr   (when attr-i (str/join " " (drop attr-i mlines)))
                         ;; the attribution's own place ('…, p. 8'), where it links no text
                         attr-c (when (and attr default (not-any? #(and (text? %) (>= (:start %) (nth starts attr-i))) explicit)
                                           (not-any? #(>= (:start %) (nth starts attr-i)) bare))
                                  (when-let [l (some #(locator (str "(" % ")")) (reverse (str/split attr #"[,;]")))]
                                    (when (not= :other (:kind l))
                                      ;; (a place in the work's own pages, as a bibliography gives it:
                                      ;; not said to be wrong where the extraction counts otherwise)
                                      (assoc (select-keys default [:ns :ref]) :inherited true :locator l :soft true))))
                         prev (when (pos? bi) (bs (dec bi)))
                         next (get bs (inc bi))
                         near (fn [b pick] (when (and b (not (:quote? b))) (some-> (seq (citations (:text b))) pick vector)))
                         [g scope] (cond (seq cites) [cites "in the blockquote"]
                                         attr-c [[attr-c] "the blockquote's attribution"]
                                         (near prev last) [(near prev last) "the block before"]
                                         (near next first) [(near next first) "the block after"]
                                         :else [[] nil])]
                     [{:line line :span body :kind "blockquote" :governed (mapv strip g) :scope scope :default default}])
                   (quoted text masked cites bounds line-of default))
           :let [span (str/trim (str/replace (:span found) #"\s+" " "))]
           :when (and (not (str/includes? (str (:masked found)) "\u0001"))
                      ;; a span that is one link is a title, not a quotation
                      (not (re-matches #"[*_]*\[\[[^\]]*\]\][*_]*[.,;:]?" span))
                      (not (re-matches #"[*_]*\[[^\]]*\]\([^)]*\)[*_]*[.,;:]?" span))
                      (>= (count span) min-length)
                      (>= (count (re-seq #"[\p{L}\p{N}]+" span)) min-words))]
       (-> found (assoc :span span) (dissoc :masked))))))

;; ---------------------------------------------------------------- classifying

(defn- cite-string
  "A citation as a record writes it: 'source:x.txt (page 3)'."
  [{:keys [ns ref locator inherited]}]
  (str ns (if (= ns "facts") "#" ":") ref (when (:text locator) (str " " (:text locator)))
       (when inherited " [the source last cited above]")))

(defn- sha12 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" %) d)) 0 12)))

(defn span-hash
  "What names a finding in the baseline: the span as compared and its citations."
  [page span governed]
  (sha12 (str page "\n" (compared span) "\n" (str/join ";" (map cite-string governed)))))

(defn failing?
  "Does a record fail `check-links` (unless baselined)? One of the failing classes — but
  a near match that differs only by the extraction's damage is listed, not failed; nor
  is one whose only difference is its first letter's case (a quotation begun in the
  middle of a sentence, or made to begin one: no misquotation, facts#31e0ef48). Any
  other difference of case or punctuation fails."
  [{:keys [class evidence]}]
  (boolean (and (failing class) (not (#{"extraction-damage" "initial-capital"} (:difference evidence))))))

(defn- damage
  "Is a span in a source but for the extraction's damage, and only that: a divided
  word's hyphen kept inside the word, or a ligature the extraction lost ('!ere' for
  'There', 'oF' for 'off', 'Eour' for 'flour') in the passage nearest it? -> the
  occurrence {:from :to :what}, or nil."
  [src variants near]
  (when (:a src)
    (let [h @(:h src)]
      (or (some (fn [parts] (some-> (first (occurrences-in h [(direct h true)] (map spaced-needle parts)))
                                    (select-keys [:from :to]) (assoc :what "a divided word's hyphen kept")))
                variants)
          (when near
            (let [lines (:raw-lines src)
                  lo    (max 0 (- (:from near) 3))
                  text  (str/join "\n" (subvec lines lo (min (count lines) (+ (:to near) 2))))
                  th    #(str/replace % #"!(?=\p{Ll})" "Th")
                  ff    #(str/replace % #"(?<=\p{Ll})F(?!\p{Lu})" "ff")
                  fl    #(str/replace % #"(?<![\p{L}])E(?=\p{Ll}{2})|(?<=\p{Ll})E(?=\p{Ll})" "fl")]
              (first (for [mend [(comp th ff fl) th (comp th ff)]
                           :let [t (mend text)]
                           :when (not= t text)
                           :let [mini (index-source {:text t})
                                 occ  (or (some #(first (occurrences mini %)) variants)
                                          ;; … and, besides, a capital: that is a difference of the page's
                                          (some #(first (case-occurrences mini %)) variants))]
                           :when occ]
                       {:from (+ lo (:from occ)) :to (+ lo (:to occ)) :what "a ligature the extraction lost"
                        :difference (:difference occ) :text (:text occ)}))))))))

(defn classify
  "One span's record. `source` answers an indexed source for [ns ref] (`index-source`);
  `page-cites` are all the page's citations; `chosen` the marks of a translation in force."
  [source page-cites chosen {:keys [span governed open] :as sp}]
  (let [variants (part-variants span)
        parts    (peek variants)
        occ-of   (fn [s] (some #(seq (occurrences s %)) variants))
        text?    #(#{"source" "raw"} (:ns %))
        srcs     (fn [cs] (vec (for [c (filter text? cs)
                                     :let [s (source [(:ns c) (:ref c)])]
                                     p (cond-> [[c s]]
                                         ;; where the extraction is read, a place is not a line of it
                                         (:alt s) (conj [(update c :locator #(when % (assoc (dissoc % :alts) :kind :other))) (source (:alt s))]))]
                                 p)))
        ;; a place named with no link is a place in whichever source of the page has the
        ;; words: the source last cited above first, then the others
        governed* (vec (mapcat (fn [c] (cond
                                         ;; an annotation is a note on a source: its anchors' pages are cited with it
                                         (= "ann" (:ns c))
                                         (cons c (let [f (nss/file "annotations" (str (:ref c) ".md"))]
                                                   (when (.isFile f)
                                                     (for [[_ ns ref] (re-seq #"(?m)^\s*-?\s*page:\s*(source|raw):(.+?)\s*$" (slurp f))]
                                                       {:ns ns :ref ref}))))
                                         (:inherited c)
                                         (cons c (for [o (distinct (map #(select-keys % [:ns :ref]) (filter text? page-cites)))
                                                       :when (not= o (select-keys c [:ns :ref]))]
                                                   (merge c o)))
                                         :else [c]))
                               governed))
        gov      (srcs governed*)
        gov-refs (set (map (fn [[c _]] [(:ns c) (:ref c)]) gov))
        others   (srcs (->> page-cites (filter text?) (remove #(gov-refs [(:ns %) (:ref %)]))
                            (map #(dissoc % :locator)) distinct))
        hits     (fn [pairs] (vec (for [[c s] pairs :let [occ (occ-of s)] :when (seq occ)] [c s occ])))
        where    (fn [[_ s occ]] {:source (:ref s) :read (:read s) :place (place-of s (first occ))
                                  :occurrences (count occ) :across (:across (first occ))})
        judge    (fn [c s o] (cond (nil? (:locator c)) :no-place
                                   :else (case (at-place? s (:locator c) o) true :at false (if (:soft c) :unchecked :wrong) :unchecked)))
        ;; the words but for their letters' case, in the sources that govern
        cased    (delay (vec (for [[c s] gov :when (:a s)
                                   o (some #(seq (case-occurrences s %)) variants)]
                               [c s o (judge c s o)])))
        case-ev  (fn [[_ s o _]]
                   {:class "near-match"
                    :evidence {:source (:ref s) :read (:read s) :place (place-of s o) :ratio 1.0 :nearest (:text o)
                               :across (:across o)
                               :diff (str "the same words, differing in " (if (= "initial-capital" (:difference o)) "the first letter's case" "case") ": " (:text o))
                               :difference (:difference o)}})
        only-quotes? (and (= open "‘") (not (marked? chosen sp)))
        in-gov   (hits gov)
        base     {:citation (mapv cite-string governed)}
        result
        (cond
          (empty? governed)
          (if-let [h (first (hits others))]
            {:class "no-citation-found" :evidence (where h)}
            ;; what it would be, were the source last cited above its citation
            (let [d (some-> (:default sp) (as-> c (source [(:ns c) (:ref c)])))
                  n (when (:a d) (nearest d span))]
              {:class "no-citation"
               :evidence (cond
                           (and n (>= (:ratio n) near-ratio))
                           {:likely "near-match" :source (:ref d) :place (place-of d n) :nearest (:text n) :diff (:diff n)}
                           (and (:a d) (= "en" (language span)) (not (#{"en" nil} (language-at d nil))))
                           {:likely "translation" :source (:ref d) :source-language (language-at d nil)}
                           :else nil)}))

          (seq in-gov)
          (let [judged (for [[c s occ] in-gov, o occ] [c s o (judge c s o)])
                best   (fn [k] (first (filter #(= k (nth % 3)) judged)))
                [c s o status] (or (best :at) (best :no-place) (best :unchecked) (best :wrong))
                ev     {:source (:ref s) :read (:read s) :place (place-of s o) :occurrences (count judged) :across (:across o)}]
            (case status
              :at {:class "verbatim-at-place" :evidence ev}
              :no-place {:class "verbatim-no-place" :evidence ev}
              :unchecked {:class "verbatim-place-unchecked" :evidence ev}
              :wrong (if-let [ch (first (filter #(= :at (nth % 3)) @cased))]
                       ;; at the cited place the source has the words with another capital:
                       ;; that is the passage quoted, not the one elsewhere
                       (case-ev ch)
                       ;; a place named with no link, found only in a source that is not the one
                       ;; last cited, and not at that place: the citation is of another source
                       (if (and (:inherited c) (not= [(:ns c) (:ref c)] ((juxt :ns :ref) (first governed*))))
                         {:class "other-source" :evidence ev}
                         {:class "wrong-place" :evidence (assoc ev :cited (:text (:locator c)))}))))

          (marked? chosen sp) {:class "translation-marked"}

          ;; governed only by what is no text here (a fact, a federated page)
          (empty? gov)
          {:class "uncheckable-citation" :evidence (some-> (first (hits others)) where)}

          ;; the cited source has the words, at the place, but for a capital: that, not
          ;; another source that has them
          (some #(not= :wrong (nth % 3)) @cased)
          (case-ev (or (first (filter #(= :at (nth % 3)) @cased)) (first (remove #(= :wrong (nth % 3)) @cased))))

          :else
          (if-let [h (first (hits others))]
            {:class "other-source" :evidence (where h)}
            (if (seq @cased)
              (case-ev (first @cased))
            (let [readable   (filter #(:a (second %)) gov)
                  unreadable (remove #(:a (second %)) gov)
                  nears      (->> (for [[c s] readable :let [n (nearest s span)] :when n] [c s n])
                                  (sort-by #(- (:ratio (nth % 2)))))
                  [_ ns n]   (first nears)
                  dmg        (some (fn [[_ s]] (when-let [d (damage s variants (when (= s ns) n))] [s d])) readable)
                  near-ev    (when n {:source (:ref ns) :read (:read ns) :place (place-of ns n)
                                      :ratio (/ (Math/round (* 100.0 (:ratio n))) 100.0)
                                      :nearest (:text n)
                                      :diff (if (:exact n) (str "the same words, differing in case or punctuation: " (:text n)) (:diff n))
                                      :difference (cond
                                                    (and (not (:exact n)) (re-find #"\{\+" (:diff n))
                                                         (not (re-find #"\[-" (:diff n)))
                                                         (every? #(re-matches #"[\d\s]*|(?:\d+[a-z]\d*\s*)+" (second %))
                                                                 (re-seq #"\{\+([^+]*)\+\}" (:diff n))))
                                                    "source-apparatus"
                                                    (not (:exact n)) "words"
                                                    (let [low #(str/lower-case (subs % 0 (min 1 (count %))))
                                                          p   (first parts) t (first (split-parts (:text n)))]
                                                      (and (= 1 (count parts)) p t (= (low p) (low t)) (= (subs p 1) (subs t 1))))
                                                    "initial-capital"
                                                    :else "case-or-punctuation")})
                  langs      (for [[c s] readable :let [l (language-at s (:locator c))] :when l] [l s])
                  [place-lang foreign] (first (remove #(= "en" (first %)) langs))
                  ;; English by its commonest words; or words the foreign source does not have
                  span-lang  (or (language span)
                                 (when foreign
                                   (let [ws (filter #(>= (count %) 3) (:words (loose-words (compared span))))
                                         ^HashMap index (:index @(:loose foreign))]
                                     (when (and (seq ws) (re-matches #"[\p{ASCII}‘’“”…–—]*" span)
                                                (not-any? #(and ((stopwords place-lang #{}) %) (not ((stopwords "en") %)))
                                                          (:words (loose-words (compared span))))
                                                (< (count (filter #(.get index %) ws)) (/ (count ws) 2.0)))
                                       "en"))))]
              (cond
                ;; the words, but for what the extraction did to them: listed, not failed
                dmg (let [[s d] dmg]
                      {:class "near-match"
                       :evidence {:source (:ref s) :read (:read s) :place (place-of s d) :ratio 1.0
                                  :nearest (:text d)
                                  :difference (or (:difference d) "extraction-damage")
                                  :diff (str "the same words, but for " (:what d) " in the extraction"
                                             (when (:difference d) (str ", and differing in " (if (= "initial-capital" (:difference d)) "the first letter's case" "case"))))}})
                (and n (>= (:ratio n) near-ratio)) {:class "near-match" :evidence near-ev}
                (and (= "en" span-lang) place-lang (not= "en" place-lang))
                {:class "translation-candidate"
                 :evidence {:source (:ref foreign) :span-language span-lang :source-language place-lang}}
                (and (empty? readable) (seq unreadable))
                {:class "unreadable" :evidence {:source (:ref (second (first unreadable))) :why (:unreadable (second (first unreadable)))}}
                :else {:class "not-found"
                       :evidence (cond-> (or near-ev {})
                                   (seq unreadable) (assoc :also-unreadable (mapv #(:ref (second %)) unreadable)))})))))]
    (cond-> (merge base result)
      ;; single curly quotes are taken for a quotation only where they are one: a span
      ;; in them that is not in its source is scare quotes or a gloss, and is left out
      (and only-quotes? (not (str/starts-with? (:class result) "verbatim"))) (assoc :class "skipped-single-quotes"))))

(defn- title?
  "Is a span set as a title — of a work, a chapter, a heading — and not as a sentence:
  every word but the small ones capitalised, and no sentence's punctuation?"
  [span]
  (let [span  (compared span)
        words (re-seq #"[\p{L}\p{N}][\p{L}\p{N}'-]*" span)
        small #{"a" "an" "the" "of" "and" "or" "nor" "but" "in" "on" "to" "for" "with" "from" "by" "at" "as" "is"
                "its" "into" "vs" "de" "la" "le" "du" "des" "et" "der" "die" "das" "und" "zur" "zum" "von" "nach" "über"}
        great (remove #(small (str/lower-case %)) words)]
    (boolean (and (<= 2 (count great)) (<= (count words) 18)
                  (Character/isUpperCase (.charAt ^String (first words) 0))
                  (every? #(let [c (.charAt ^String % 0)] (or (Character/isUpperCase c) (Character/isDigit c))) great)
                  (some #(Character/isUpperCase (.charAt ^String % 0)) (rest words))
                  (not (re-find #"[.!?;]\s+\S|[,;]$" span))))))

(defn check-text
  "The records of one page's text: `page` its ref, `source` as for `classify`."
  [page markdown source chosen]
  (let [all-cites (vec (distinct (map #(select-keys % [:ns :ref]) (citations (str markdown)))))]
    (vec (for [sp (spans markdown)
               :let [r  (classify source all-cites chosen sp)
                     ;; the nearest citation on the other side, where it is the one that
                     ;; holds the words at its place
                     [sp r] (or (when (or (failing? r)
                                          ;; 'a footnote says', of a source whose notes cannot be told apart
                                          (and (= "verbatim-place-unchecked" (:class r))
                                               (some #(= :note (:kind (:locator %))) (:governed sp))))
                                  (first (for [o (:others sp)
                                               :let [r2 (classify source all-cites chosen (merge sp o))]
                                               ;; (a citation that names no place mends only a quotation
                                               ;; found in no source of its own citation's: never a place
                                               ;; found wrong, or a difference, in the same source)
                                               :when (or (= "verbatim-at-place" (:class r2))
                                                         (and (= "verbatim-no-place" (:class r2))
                                                              (#{"other-source" "not-found"} (:class r))
                                                              (not (some #(= (:ref %) (:source (:evidence r2))) (:governed sp)))))]
                                           [(merge sp o) r2])))
                                [sp r])
                     ;; a title in quotation marks names a work; it does not quote one
                     r  (if (and (failing? r) (= "quote" (:kind sp)) (or (:heading? sp) (title? (:span sp)))) (assoc r :class "title") r)]
               :when (not= "skipped-single-quotes" (:class r))]
           (merge {:page page :line (:line sp) :kind (:kind sp) :span (:span sp) :scope (:scope sp)
                   :hash (span-hash page (:span sp) (:governed sp))}
                  r)))))

(defn source-cache
  "A function answering the indexed source of [ns ref], each read once (by whichever
  thread asks first)."
  []
  (let [cache (atom {})]
    (fn [k]
      @(or (@cache k)
           (get (swap! cache (fn [m] (if (m k) m (assoc m k (delay (index-source (read-source k))))))) k)))))

(defn pages
  "The pages to check: those named (refs or paths), else every page of wiki/."
  [named]
  (if (seq named)
    ;; (names a shell did not split — one argument holding several — are split here)
    (vec (for [arg named, n (re-seq #"\S+" (str arg))]
           (-> n (str/replace #"^(?:\./)?wiki/" "") (str/replace #"\.md$" ""))))
    (vec (sort (for [n (files/children "wiki") :when (str/ends-with? n ".md")] (files/stem n))))))

(defn check
  "Every record of the pages named (all of wiki/ without) -> [record …]."
  ([] (check nil))
  ([named]
   (let [source (source-cache) chosen (:chosen (marks))]
     ;; the pages side by side (each source still read and indexed once), in their order
     (vec (apply concat
                 (pmap (fn [p] (let [f (nss/file "wiki" (str p ".md"))]
                                 (when (.isFile f) (check-text p (slurp f) source chosen))))
                       (pages named)))))))

;; ---------------------------------------------------------------- the baseline

(defn- baseline-file ^java.io.File [] (kb-file "quote-baseline.txt"))

(defn read-baseline
  "The findings known and not yet mended -> #{[page hash]}."
  []
  (let [f (baseline-file)]
    (if (.isFile f)
      (set (for [l (str/split-lines (slurp f)) :when (and (not (str/blank? l)) (not (str/starts-with? l "#")))
                 :let [[page hash] (str/split l #"\t")]]
             [page hash]))
      #{})))

(defn baseline-text
  "The baseline's file for these records: a line a finding — page, hash, class, the
  span's beginning — in order, so that two sessions mending different pages merge."
  [records]
  (str "# Quotations known not to be verbatim at the place they cite (wiki quote-check --write-baseline).\n"
       "# check-links fails on a finding that is not here. A line goes when its quotation is mended; none is added by hand.\n"
       (str/join (for [r (sort-by (juxt :page :hash) (filter failing? records))]
                   (str (:page r) "\t" (:hash r) "\t" (:class r) "\t"
                        (str/replace (subs (:span r) 0 (min 60 (count (:span r)))) #"[\t\n]" " ") "\n")))))

(defn describe
  "A finding in one line."
  [{:keys [page line span class citation evidence]}]
  (let [short (if (> (count span) 90) (str (subs span 0 90) "…") span)]
    (str "wiki/" page ".md:" line ": " class ": \"" short "\""
         (when (seq citation) (str " — cites " (str/join "; " citation)))
         (case class
           "wrong-place" (str "; it is at " (:place evidence))
           "other-source" (str "; it is in " (:source evidence) ", " (:place evidence))
           "near-match" (str "; the source (" (:place evidence) ") has: " (:diff evidence))
           "translation-candidate" (str "; the source there is in '" (:source-language evidence) "': the wiki's own translation is not a quotation")
           "not-found" (when (:diff evidence) (str "; nearest (" (:place evidence) "): " (:diff evidence)))
           nil))))

(defn lint
  "What check-links says of the quotations -> {:problems [line …] :notes [line …]}: a
  problem is a failing finding the baseline does not hold."
  []
  (let [records  (check)
        base     (read-baseline)
        findings (filter failing? records)
        fresh    (remove #(base [(:page %) (:hash %)]) findings)
        known    (filter #(base [(:page %) (:hash %)]) findings)
        mended   (- (count base) (count known))]
    {:problems (mapv #(str "quotation: " (describe %)) fresh)
     :notes (cond-> []
              (seq records)
              (conj (str "quotations: " (count records) " quoted span(s) checked on " (count (distinct (map :page records)))
                         " page(s); " (count known) " known finding(s) in the baseline (lint/quote-baseline.txt) are not"
                         " failures — `wiki quote-check` lists them"))
              (pos? mended)
              (conj (str "quotations: " mended " baseline line(s) no longer found (mended, or the span changed):"
                         " `wiki quote-check --write-baseline` drops them")))}))

;; ---------------------------------------------------------------- the command

(def cli-spec
  "Structured CLI specification for `wiki quote-check`."
  {:doc "check every quotation of the pages (all of wiki/ without PAGE) against the source it cites, at the place it cites: lists what is not verbatim there; exits non-zero on a finding the baseline does not hold"
   :positionals [{:name "PAGE" :repeat true :doc "a page's ref or path"}]
   :options [{:long "--json" :doc "print every record (verbatim ones included) as JSON"}
             {:long "--all" :doc "list every record, not only the findings"}
             {:long "--write-baseline" :doc "write lint/quote-baseline.txt from the present findings (all pages)"}
             {:long "--marks" :doc "print the marks of a translation: the candidates and which are chosen"}]})

(defn- json-record [r]
  (into (sorted-map) (for [[k v] r :when (some? v)]
                       [(name k) (if (map? v) (into (sorted-map) (for [[a b] v :when (some? b)] [(name a) b])) v)])))

(defn summary
  "Counts by class of some records, as lines."
  [records]
  (let [by (frequencies (map :class records))]
    (for [c classes :when (by c)]
      (let [damaged (count (filter #(and (= c (:class %)) (failing c) (not (failing? %))) records))]
        (format "  %5d  %s%s%s" (by c) c (if (failing c) "  (fails)" "")
                (if (pos? damaged) (str "  (" damaged " of them extraction damage or a first capital: listed, not failing)") ""))))))

(defn run
  "quote-check [PAGE…] [--json] [--all] [--write-baseline] [--marks] -> exit code."
  [args]
  (cli/handle!
   "quote-check" cli-spec args
   (fn [{:keys [opts] positionals :pos}]
     (cond
       (opts "--marks")
       (let [{:keys [chosen candidates]} (marks)]
         (println (if (seq chosen) (str "chosen: " (str/join ", " (map #(get % "id") chosen))) "chosen: none (the operator has not ruled)"))
         (doseq [c candidates]
           (println (str "- " (get c "id") " (" (get c "kind") "): " (get c "example") "\n    renders: " (get c "renders") "\n    " (get c "doc"))))
         0)

       (opts "--write-baseline")
       (let [records (check)]
         (.mkdirs (.getParentFile (baseline-file)))
         (spit (baseline-file) (baseline-text records))
         (println (str "wrote lint/quote-baseline.txt: " (count (filter failing? records)) " finding(s)"))
         0)

       :else
       (let [;; an option that reached here inside a page's name ('PAGE --json', unsplit)
             words    (mapcat #(re-seq #"\S+" (str %)) positionals)
             opts     (reduce (fn [o w] (if (#{"--json" "--all"} w) (assoc o w true) o)) opts words)
             named    (remove #{"--json" "--all"} words)
             _        (doseq [p (pages named)]
                        (when-not (.isFile (nss/file "wiki" (str p ".md")))
                          (cli/fail (str "no such page: " p " (wiki/" p ".md)"))))
             records  (check (seq named))
             base     (read-baseline)
             findings (filter failing? records)
             fresh    (remove #(base [(:page %) (:hash %)]) findings)]
         (if (opts "--json")
           (println (json/write-str (mapv json-record records) :escape-unicode false :escape-slash false))
           (do (doseq [r (if (opts "--all") records findings)]
                 (println (str (describe r) (when (and (failing? r) (base [(:page r) (:hash r)])) " [baselined]"))))
               (println (str (count records) " quoted span(s) on " (count (distinct (map :page records))) " page(s):"))
               (run! println (summary records))
               (println (str (count findings) " finding(s), " (- (count findings) (count fresh)) " in the baseline, "
                             (count fresh) " new"))))
         (if (seq fresh) 1 0))))))
