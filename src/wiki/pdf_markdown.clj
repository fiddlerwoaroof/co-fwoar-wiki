(ns wiki.pdf-markdown
  "A PDF as Markdown ([[facts#819f9af9]]): what its fonts say of the text, kept.

  A PDF has no headings, paragraphs or words, only glyphs set at places. PDFBox puts
  them in reading order, in lines; here each line keeps its glyphs with their fonts and
  places, and from those are read

    headings     lines set larger than the body, or wholly in bold; the level from the
                 number a heading has (2.1), else from its size
    paragraphs   a paragraph's lines joined, a word divided at a line's end made whole
                 (a hyphen the document writes elsewhere in that word is kept); a new
                 paragraph is an indented line, or one after more room than a line's
    lists        a line that begins with a bullet
    emphasis     bold and italic by the font's name; typewriter type as code
    <sup>, <sub> smaller type raised or lowered: a note's mark, an index
    tables       rows whose cells stand in the same columns
    notes        small type at a column's foot, put after the page's text, so that a
                 paragraph is not cut in two by it

  Each page follows its marker, `--- page N ---`, as in the plain text: a citation is by
  page. Running heads and page numbers are left out.

  **What a glyph is** is asked first of its name in the font (`u1D453` is 𝑓, `simequal`
  is ≃) and only then of the font's table of characters, which in many PDFs made by TeX
  is wrong without looking so: DBSP's `𝑓 : 𝐴 → 𝐵` was extracted as `5 : 𝐴 → 𝐵`. A glyph
  that neither names — in a bitmap font it is only a picture — is written `⟦?N⟧`, one
  number for each glyph of the document, never a control character or a guess. Whoever
  looks at the pages says once what each is (`:glyphs`, {N text}), and a statement above
  the first page says so; `glyph-sheet!` draws them, each in its line."
  (:require [clojure.string :as str])
  (:import (java.awt Color Font Graphics2D RenderingHints)
           (java.awt.image BufferedImage)
           (java.io File)
           (java.text Normalizer Normalizer$Form)
           (javax.imageio ImageIO)
           (org.apache.pdfbox Loader)
           (org.apache.pdfbox.pdmodel PDDocument PDPage)
           (org.apache.pdfbox.pdmodel.font PDFont PDSimpleFont PDType3Font)
           (org.apache.pdfbox.pdmodel.font.encoding GlyphList)
           (org.apache.pdfbox.rendering PDFRenderer)
           (org.apache.pdfbox.text PDFTextStripper TextPosition)
           (org.apache.pdfbox.util Matrix Vector)))

;; ---------------------------------------------------------------- what a glyph is

(def ^:private named
  "Glyphs that go by a name of TeX's fonts, not in Adobe's list."
  {"Q_u" "Qu" "T_h" "Th" "f_f" "ff" "f_i" "fi" "f_l" "fl" "f_f_i" "ffi" "f_f_l" "ffl" "c_t" "ct" "s_t" "st"
   "simequal" "≃" "square" "□" "squaresolid" "■" "shortrightarrow" "→" "shortleftarrow" "←"
   "mapsto" "↦" "turnstileleft" "⊢" "turnstileright" "⊣" "forces" "⊩" "satisfies" "⊨"
   "arrowdblright" "⇒" "arrowdblleft" "⇐" "arrowdblboth" "⇔" "arrowright" "→" "arrowleft" "←"
   "latticetop" "⊤" "perpendicular" "⊥" "logicalor" "∨" "logicaland" "∧" "unionmulti" "⊎"
   "intersectionsq" "⊓" "unionsq" "⊔" "subsetsqequal" "⊑" "supersetsqequal" "⊒"
   "llbracket" "⟦" "rrbracket" "⟧" "angbracketleft" "⟨" "angbracketright" "⟩"
   "bracelefttp" "⎧" "braceleftmid" "⎨" "braceleftbt" "⎩" "braceex" "⎪"
   "bracerighttp" "⎫" "bracerightmid" "⎬" "bracerightbt" "⎭"
   "parenlefttp" "⎛" "parenleftex" "⎜" "parenleftbt" "⎝"
   "parenrighttp" "⎞" "parenrightex" "⎟" "parenrightbt" "⎠"
   "summationtext" "∑" "summationdisplay" "∑" "producttext" "∏" "productdisplay" "∏"
   "integraltext" "∫" "integraldisplay" "∫"
   "radicalbig" "√" "radicalBig" "√" "radicalbigg" "√" "radicalBigg" "√"
   "parenleftbig" "(" "parenrightbig" ")" "parenleftBig" "(" "parenrightBig" ")"
   "parenleftbigg" "(" "parenrightbigg" ")" "parenleftBigg" "(" "parenrightBigg" ")"
   "bracketleftbig" "[" "bracketrightbig" "]" "bracketleftBig" "[" "bracketrightBig" "]"
   "bracketleftbigg" "[" "bracketrightbigg" "]" "bracketleftBigg" "[" "bracketrightBigg" "]"
   "braceleftbig" "{" "bracerightbig" "}" "braceleftBig" "{" "bracerightBig" "}"
   "braceleftbigg" "{" "bracerightbigg" "}" "braceleftBigg" "{" "bracerightBigg" "}"})

(def ^:private no-character
  "What stands for no character of a text: a control, the replacement sign, private use."
  #"[\x00-\x08\x0B-\x1F\x7F-\x9F\uFFFD\uE000-\uF8FF]")

(defn glyph-character
  "The text of a glyph by its `name` in the font and the `mapped` text the font gives it;
  nil where neither says. `picture?`: the glyph is of a bitmap font, whose names and
  codes are only numbers."
  [name mapped picture?]
  (let [name (str name)
        base (str/replace name #"\..*$" "")]            ; a variant: `one.oldstyle`
    (or (when-let [[_ hex] (re-matches #"u(?:ni)?([0-9A-F]{4,6})" base)]
          (let [n (Integer/parseInt hex 16)]
            (when (and (Character/isValidCodePoint n) (not (<= 0xE000 n 0xF8FF)) (not (<= 0xD800 n 0xDFFF)))
              (String. (Character/toChars n)))))
        (named base)
        (when-not (or picture? (str/blank? base) (= ".notdef" name))
          (when-let [u (.toUnicode (GlyphList/getAdobeGlyphList) base)]
            ;; the name decides only where the font's table gives no character
            (when (or (nil? mapped) (re-find no-character mapped)) (when-not (re-find no-character u) u))))
        (when (and mapped (not= "" mapped) (not (re-find no-character mapped))
                   ;; a bitmap font's code read as a letter is a guess, but a font of
                   ;; whole ASCII (dvips's) is right: its text has words in it (`lines`)
                   (not (and picture? (re-matches #"[a-z]{0,2}\d+" base) (not (re-matches #"[\p{L}\p{N}\p{P}\p{S} ]+" mapped)))))
          mapped))))

(defn- blank-picture?
  "Does a bitmap font's glyph draw nothing (an advance, which some makers of PDFs set as
  a glyph)? Its drawing has neither an image nor a painted path."
  [^PDType3Font f code]
  (when-let [drawing (.getCharProc f (int code))]
    (not (re-find #"(?:^|\s)(?:BI|Do|sh|Tj|TJ|[fFsSbB]\*?)(?:\s|$)"
                  (String. (.toByteArray (.getContentStream drawing)) "ISO-8859-1")))))

(defn- glyph-of [^TextPosition t]
  (let [f    (.getFont t)
        code (first (.getCharacterCodes t))
        name (when (instance? PDSimpleFont f)
               (some-> (.getEncoding ^PDSimpleFont f) (.getName (int code))))]
    (or (when (and (instance? PDType3Font f) (blank-picture? f code)) "")
        (glyph-character name (.getUnicode t) (instance? PDType3Font f))
        [(.getName f) code])))

;; ---------------------------------------------------------------- the lines

(defn- face [^TextPosition t]
  (let [n (str/lower-case (str (.getName (.getFont t))))]
    (cond-> #{}
      (re-find #"bold|cmbx|cmb\d|sfbx|-medi|-bd|black|heavy|(?:libertine|biolinum)tz?b" n) (conj :bold)
      (re-find #"ital|obli|slanted|cmti|cmsl|sfti|-it\b|(?:libertine|biolinum)tz?b?i" n) (conj :italic)
      (re-find #"courier|mono|cmtt|sftt|inconsol|typewr|menlo|consol" n) (conj :code))))

(defn- size-of
  "The size a glyph is set in, in points: its matrix holds the font's size (PDFBox's own,
  `getFontSizeInPt`, is rounded)."
  [^TextPosition t]
  (abs (double (.getScalingFactorY (.getTextMatrix t)))))

(defn- unmapped
  "The place of a glyph its font has no character for, as PDFBox would give it (whose
  text is the replacement sign), or nil where the glyph has no width: nothing is seen."
  [^PDPage page ^Matrix matrix ^PDFont font code ^Vector displacement]
  (when (pos? (.getX displacement))
    (let [box  (.getCropBox page)
          at   (if (and (zero? (.getLowerLeftX box)) (zero? (.getLowerLeftY box)))
                 matrix
                 (Matrix/concatenate (Matrix/getTranslateInstance (- (.getLowerLeftX box)) (- (.getLowerLeftY box))) matrix))
          next (.multiply (Matrix/getTranslateInstance (.getX displacement) (.getY displacement)) ^Matrix at)
          high (abs (.getScalingFactorY ^Matrix at))]
      (TextPosition. (.getRotation page) (.getWidth box) (.getHeight box) at
                     (.getTranslateX next) (.getTranslateY next) (float (* 0.6 high))
                     (float (abs (- (.getTranslateX next) (.getTranslateX ^Matrix at)))) (float (* 0.25 high))
                     "\uFFFD" (int-array [code]) font (float high) (int high)))))

(defn- pages-of
  "The document's lines -> {page [[glyph …] …]}; a glyph is {:s text, or [font code] of
  one that is not known; :x :y :w :size :face}, or {:s \" \"} between words."
  [^PDDocument doc]
  (let [pages (atom (sorted-map)) line (atom []) page (atom 0)
        end!  (fn [] (when (seq @line)
                       (swap! pages update @page (fnil conj []) @line)
                       (reset! line [])))
        stripper
        (proxy [PDFTextStripper] []
          ;; a composite font's glyph with no character is passed over by PDFBox, as if
          ;; nothing stood there: it is given a place, and a mark (`glyph-of`)
          (showGlyph [matrix font code displacement]
            (let [^PDFTextStripper this this ^PDFont font font]
              (if (or (instance? PDSimpleFont font) (some? (.toUnicode font (int code) (GlyphList/getAdobeGlyphList))))
                (proxy-super showGlyph matrix font code displacement)
                (when-let [t (unmapped (.getCurrentPage this) matrix font code displacement)]
                  (.processTextPosition this t)))))
          (startPage [_] (reset! page (.getCurrentPageNo ^PDFTextStripper this)) (swap! pages assoc @page []))
          (endPage [_] (end!))
          (writeString
            ([_])
            ([_ positions]
             (doseq [^TextPosition t positions]
               (swap! line conj {:s (glyph-of t) :x (.getXDirAdj t) :y (.getYDirAdj t) :w (.getWidthDirAdj t)
                                 :size (size-of t) :face (face t)
                                 :picture? (instance? PDType3Font (.getFont t))}))))
          (writeWordSeparator [] (swap! line conj {:s " "}))
          (writeLineSeparator [] (end!)))]
    (.getText stripper doc)
    @pages))

(defn- plain [glyphs] (str/trim (apply str (map #(if (string? (:s %)) (:s %) "\uFFFD") glyphs))))

(defn- most
  "The value most of `xs` have (the first of equals), or nil."
  [xs]
  (when (seq xs)
    (let [counts (frequencies xs) n (apply max (vals counts))]
      (first (filter #(= n (counts %)) xs)))))

(defn- described
  "A line with what it is judged by: its size, its baseline and where it begins and ends."
  [glyphs]
  (let [glyphs (vec (drop-while #(= " " (:s %)) glyphs))
        set*   (remove #(or (nil? (:x %)) (and (string? (:s %)) (str/blank? (:s %)))) glyphs)
        sized  (or (seq (remove :picture? set*)) set*)]
    (when (seq (filter #(not= "" (:s %)) set*))
      (let [size (most (map #(/ (Math/round (* 10.0 (double (:size %)))) 10.0) sized))
            base (most (map #(Math/round (double (:y %))) (filter #(< (abs (- (:size %) size)) 0.6) sized)))]
        {:glyphs glyphs :text (plain glyphs) :size size
         :y      (double (or base (:y (first set*))))
         :x      (double (:x (first set*)))
         :end    (let [l (last set*)] (double (+ (:x l) (:w l))))
:picture? (every? :picture? set*)
         :bold?  (every? #(or (:picture? %) (contains? (:face %) :bold)) set*)
         :code?  (every? #(contains? (:face %) :code) set*)}))))

(defn- rejoined
  "Lines with those joined that PDFBox parted though they are one: a bitmap font's glyph
  stands off the baseline of its line, and is taken for a line of its own."
  [lines]
  (reduce (fn [out l]
            (let [p    (peek out)
                  room (when p (- (:x l) (:end p)))
                  down (when p (abs (- (:y l) (:y p))))]
              (if (and p (<= -2 room 14) (or (< down 1) (and (< down 10) (or (:picture? p) (:picture? l)))))
                (conj (pop out) (described (into (conj (:glyphs p) {:s " "}) (:glyphs l))))
                (conj out l))))
          [] lines))

(defn- body-size
  "The size most of the text is set in."
  [lines]
  (or (first (last (sort-by val (reduce (fn [m l] (update m (:size l) (fnil + 0) (count (:text l)))) {} lines)))) 10.0))

(defn- furniture
  "The running heads and feet: the first or last lines of pages that come again and again
  but for their numbers -> a predicate of a page's lines, by place."
  [pages]
  (let [shape  #(str/replace (:text %) #"\d+|\b[ivxlc]+\b" "#")
        edges  (fn [ls] (distinct (concat (take 2 ls) (take-last 2 ls))))
        counts (frequencies (mapcat (fn [ls] (distinct (map shape (edges ls)))) (vals pages)))
        often  (max 3 (quot (count pages) 4))]
    (fn [ls]
      (let [edge (set (edges ls))]
        (vec (remove #(and (edge %) (or (= "#" (str/trim (shape %)))
                                        (and (< (count (:text %)) 120) (>= (counts (shape %) 0) often))))
                     ls))))))

;; ---------------------------------------------------------------- what the lines make

(def ^:private caption #"^(?:Table|Figure|Fig\.|Listing|Algorithm)\s+[\dIVX]")

(def ^:private numbered #"^(\d{1,2}(?:\.\d{1,2}){0,4}|[A-Z](?:\.\d{1,2}){1,3})\.?\s+\p{Lu}")

(defn- bullet?
  "Does a line begin with a bullet? `bullets`: the unknown glyphs that only ever begin one."
  [bullets {:keys [glyphs]}]
  (let [[a b] glyphs]
    (and (or (contains? bullets (:s a)) (contains? #{"•" "●" "◦" "▪" "■" "‣" "∙" "➢"} (:s a)))
         (or (= " " (:s b)) (nil? b) (and (:x b) (> (- (:x b) (+ (:x a) (:w a))) 1.5))))))

(defn- bullet-glyphs
  "The unknown glyphs that are bullets: one that begins a line wherever it is set, with a
  gap after it, and is set more than once."
  [lines]
  (let [unknown (frequencies (for [l lines g (:glyphs l) :when (vector? (:s g))] (:s g)))
        leading (frequencies (for [{[a b] :glyphs} lines :when (and (vector? (:s a)) (= " " (:s b)))] (:s a)))]
    (set (for [[g n] unknown :when (and (> n 1) (= n (leading g)))] g))))

(defn- cells
  "A line's cells: its glyphs parted where the gap between them is wider than words have
  -> [{:x :glyphs} …]."
  [{:keys [glyphs size]}]
  (loop [[g & more] glyphs end nil cell [] out []]
    (let [close #(cond-> out (some :x cell) (conj {:x (:x (first (filter :x cell))) :glyphs cell}))]
      (cond (nil? g) (close)
            (nil? (:x g)) (recur more end (if (seq cell) (conj cell g) cell) out)
            (and end (> (- (:x g) end) (* 0.95 size))) (recur more (+ (:x g) (:w g)) [g] (close))
            :else (recur more (+ (:x g) (:w g)) (conj cell g) out)))))

(defn- table-at
  "The rows of a table that begins with these lines, or nil: three lines or more running
  with as many cells (three or more), each cell over the one above."
  [lines]
  (let [rows  (map cells lines)
        n     (count (first rows))
        over? (fn [a b] (every? true? (map #(< (abs (- (:x %1) (:x %2))) 40) a b)))]
    (when (>= n 3)
      (let [run (loop [[r & more] (rest rows) [l & ls] (rest lines) at (first lines) prev (first rows) out [(first rows)]]
                  (if (and r (= n (count r)) (over? prev r) (< 0 (- (:y l) (:y at)) (* 3 (:size l))))
                    (recur more ls l r (conj out r))
                    out))]
        (when (>= (count run) 3) run)))))

(defn- columns
  "Each line with the left edge of the column it stands in: a column ends where the next
  line is higher on the page (or beside), and its edge is where most of its lines begin."
  [lines]
  (let [parts (reduce (fn [out l]
                        (let [p (peek (peek out))]
                          (if (and p (>= (:y l) (- (:y p) 1.0)) (< (:x l) (+ (:end p) 40)) )
                            (conj (pop out) (conj (peek out) l))
                            (conj out [l]))))
                      [] lines)]
    (vec (mapcat (fn [ls]
                   (let [edge (->> ls (map #(Math/round (double (:x %)))) frequencies
                                   (sort-by (fn [[x n]] [(- n) x])) ffirst)
                         edge (or edge 0)]
                     (map #(assoc % :edge edge :column (first ls)) ls)))
                 parts))))

(defn- heading?
  [{:keys [body]} {:keys [text size bold? code?]}]
  (and (< (count text) 120) (not code?)
       (re-find #"\p{L}{2}" text)
       (re-find #"^[\p{Lu}\p{N}\p{Lo}“\"‘(§]" text)
       (not (re-find #"[,;]$" text)) (not (re-find caption text))
       (or (> size (* 1.12 body))
           (and bold? (>= size (* 0.97 body)) (not (re-find #"[.:]$" text)))
           (and bold? (re-find numbered text)))))

(defn- note?
  "Does a small line at the foot of a column begin a note (a mark, then its words)?"
  [{:keys [body]} {:keys [size text]}]
  (and (< size (* 0.94 body)) (some? (re-find #"^(?:\d{1,3}\s|[*†‡§]\s*)[\p{L}“(]" text))))

(def ^:private label
  "What an entry of a list with hanging lines begins with: [12], [Abc99], 3., (b)."
  #"^(?:\[[^\]\s]{1,12}\]|\(?(?:\d{1,3}|[a-zA-Z]|[ivx]{1,4})[.)])\s")

(defn- goes-on?
  "Does a line go on the paragraph before it? `same?`: it is in the same column; `in`: how
  far it stands from its column's edge."
  [{:keys [lines]} l same? in]
  (let [pl     (peek lines)
        ;; the lines of it in this line's column
        [a b]  (filter #(= (:column l) (:column %)) lines)
        left   (reduce min (:x l) (map :x (filter #(= (:column l) (:column %)) lines)))
        entry? (some? (re-find label (:text (first lines))))
        ends?  (some? (re-find #"[.:?!][”\"')\]]*$" (:text pl)))]
    (cond (and entry? (re-find label (:text l)) (or (not same?) (< (:x l) (+ 3 left)))) false
          ;; from one column into the next only in mid-sentence, or in an entry
          (not same?) (or entry? (and (< in (* 0.6 (:size l))) (or (not ends?) (< in 2))))
          ;; the second line: under the first, or left of it (which was indented), or
          ;; hanging from an entry's label; a caption's are centred
          (nil? b)    (or (< (:x l) (+ 3 (:x a))) entry? (some? (re-find caption (:text a))))
          ;; then as the second stands
          :else       (or (< (abs (- (:x l) (:x b))) 4) (some? (re-find caption (:text a)))))))

(defn- blocks
  "A page's lines as blocks -> [{:kind :heading|:item|:paragraph|:code|:table|:note :lines […]} …]."
  [{:keys [bullets body] :as doc} lines]
  (loop [lines (seq (columns lines)) out []]
    (if-not lines
      out
      (let [l     (first lines)
            prev  (peek out)
            pl    (peek (:lines prev))
            down  (when pl (- (:y l) (:y pl)))
            same? (and pl (= (:column l) (:column pl)))
            near? (and down (if same? (< 0 down (* 1.55 (max (:size l) (:size pl)))) true))
            size? (and pl (< (abs (- (:size l) (:size pl))) 0.7))
            in    (- (:x l) (:edge l))
            table (table-at lines)
            kind  (cond table :table
                        (heading? doc l) :heading
                        (bullet? bullets l) :item
                        (:code? l) :code
                        (note? doc l) :note
                        :else :paragraph)
            more? (and prev near?
                       (case kind
                         :table false
                         :item false
                         :note false
                         :heading (and (= :heading (:kind prev)) same? size? (= (:bold? l) (:bold? pl))
                                       (not (re-find numbered (:text l))))
                         :code (= :code (:kind prev))
                         (case (:kind prev)
                           :item (and size? (or (not same?) (> (:x l) (+ 2 (:x (first (:lines prev)))))))
                           :note size?
                           :paragraph
                           (and size? (goes-on? prev l same? in))
                           false)))]
        (cond table (recur (seq (drop (count table) lines)) (conj out {:kind :table :rows table :lines (vec (take (count table) lines))}))
              more? (recur (next lines) (conj (pop out) (update prev :lines conj l)))
              ;; after a note, a paragraph going on in the next column goes on from
              ;; before the note
              :else (let [before (last (remove #(= :note (:kind %)) out))
                          bl     (peek (:lines before))]
                      (if (and (= :paragraph kind) (= :note (:kind prev)) (= :paragraph (:kind before))
                               (not same?) (< in 2) (< (abs (- (:size l) (:size bl))) 0.7)
                               (not (re-find #"[.:?!]$" (:text bl))))
                        (let [i (last (keep-indexed (fn [i b] (when (identical? b before) i)) out))]
                          ;; (the notes passed over are put after it)
                          (recur (next lines)
                                 (conj (into (subvec out 0 i) (subvec out (inc i)))
                                       (update before :lines conj l))))
                        (recur (next lines) (conj out {:kind kind :lines [l] :body body})))))))))

;; ---------------------------------------------------------------- the words of a block

(defn- raised
  "Each glyph with :level, :sup or :sub, where it is set smaller than its line and off its
  baseline."
  [{:keys [glyphs size y]}]
  (map (fn [g]
         (if-not (and (:y g) (pos? (:size g)) (< (:size g) (* 0.86 size)))
           g
           (let [d (- y (:y g))]
             (cond (> d (* 0.12 size)) (assoc g :level :sup)
                   (< d (* -0.06 size)) (assoc g :level :sub)
                   :else g))))
       glyphs))

(defn- words-in [lines]
  (let [text (str/lower-case (str/join "\n" (map :text lines)))]
    {:hyphened (frequencies (for [w (re-seq #"\p{L}+(?:-\p{L}+)+" text)
                                  pair (partition 2 1 (str/split w #"-"))]
                              (str/join "-" pair)))
     :whole    (frequencies (re-seq #"\p{L}+" text))}))

(def ^:private compounding
  "Words that, after a whole word and a hyphen, are far oftener a compound's second part
  than a divided word's rest."
  #{"aware" "based" "bound" "centered" "dependent" "defined" "driven" "family" "free" "generated"
    "independent" "level" "like" "line" "mode" "order" "oriented" "purpose" "related" "safe" "scale"
    "side" "specific" "specified" "style" "supplied" "time" "to" "typed" "valued" "wide" "world"})

(defn- divided
  "How a line that ends in a hyphen goes on into the next: :joined, a divided word made
  whole; :kept, the hyphen the word's own; nil, not in the middle of a word."
  [{:keys [hyphened whole]} a b]
  (when-let [[_ inner x] (re-find #"(-?)(\p{L}+)[-‐\u00AD]$" a)]
    (when-let [y (re-find #"^\p{L}+" b)]
      (let [x (str/lower-case x) l (str/lower-case y)
            as-two (hyphened (str x "-" l) 0) as-one (whole (str x l) 0)]
        (cond (> as-two as-one) :kept
              (pos? as-one) :joined
              (Character/isUpperCase (.charAt ^String y 0)) :kept
              (and (compounding l) (> (count x) 3) (pos? (whole x 0))) :kept
              ;; the last word of more than one: denial-of-|service
              (and (= "-" inner) (<= (count x) 3)) :kept
              :else :joined)))))

(defn- closed-up
  "Glyphs without the space PDFBox puts after a bitmap font's, whose width it does not
  know, where the next glyph stands close: before a point, and between two of them."
  [glyphs]
  (loop [[a b c & more :as gs] (seq glyphs) out []]
    (cond (nil? a) out
          (and (vector? (:s a)) (= " " (:s b)) c
               (or (and (string? (:s c)) (re-find #"^[.,;:)\]?!-]" (:s c)))
                   (and (:picture? c) (:x c) (< (- (:x c) (:x a)) 9))))
          (recur (cons c more) (conj out a))
          :else (recur (next gs) (conj out a)))))

(defn- run-on
  "The lines' glyphs as one line's."
  [doc lines]
  (reduce (fn [out l]
            (let [gs (raised l)]
              (if (empty? out)
                (vec gs)
                (case (divided (:words doc) (plain out) (:text l))
                  :joined (into (vec (butlast (loop [o out] (if (= " " (:s (peek o))) (recur (pop o)) o)))) gs)
                  :kept   (into out gs)
                  (into (conj out {:s " "}) gs)))))
          [] lines))

(defn- escaped
  "Text that Markdown would read as marks, with them escaped."
  [s]
  (-> s
      (str/replace #"[\\`*]" #(str "\\" %))
      (str/replace #"(?<![\p{L}\p{N}])_|_(?![\p{L}\p{N}])" "\\\\_")
      (str/replace #"<(?=[A-Za-z/!?])" "\\\\<")
      (str/replace "[[" "\\[\\[")
      (str/replace "$" "\\$")))

(defn- composed
  "The letters as they are written: an accent on its letter, a ligature as its letters."
  [s]
  (Normalizer/normalize (str/replace s #"[\uFB00-\uFB06]" #(Normalizer/normalize % Normalizer$Form/NFKC)) Normalizer$Form/NFC))

(defn- marked
  "Glyphs as Markdown: emphasis, code, raised and lowered type. `without`: faces that say
  nothing here (the bold of a heading)."
  [{:keys [glyph-text]} glyphs without]
  (let [;; a space or a point takes the face of what is before it
        styled (loop [[g & more] glyphs was #{} out []]
                 (if-not g
                   out
                   (let [s     (if (string? (:s g)) (:s g) (glyph-text (:s g)))
                         raw?  (not (string? (:s g)))
                         f     (if (or (nil? (:x g)) (:picture? g)) was (reduce disj (:face g) without))
                         style {:face (if raw? #{} f) :level (when (and (:x g) (not raw?)) (:level g)) :raw? raw?}]
                     (recur more f (conj out [s style])))))]
    (->> (partition-by second (remove #(= "" (first %)) styled))
         (map (fn [run]
                (let [{:keys [face level raw?]} (second (first run))
                      [_ before words after] (re-matches #"(?s)(\s*)(.*?)(\s*)" (composed (apply str (map first run))))
                      letters? (re-find #"[\p{L}\p{N}]" words)
                      mark  (cond (not letters?) ""
                                  (and (face :bold) (face :italic)) "***"
                                  (face :bold) "**"
                                  (face :italic) "*"
                                  :else "")
                      words (cond (or raw? (= "" words)) words
                                  (and (face :code) letters? (not (str/includes? words "`"))) (str "`" words "`")
                                  :else (str mark (escaped words) mark))]
                  (str before (if (and level (not= "" words)) (str "<" (name level) ">" words "</" (name level) ">") words) after))))
         (apply str)
         ;; emphasis closed and opened again over nothing but a space
         (#(str/replace % #"(?<=\S)(\*{1,3})(\s+)\1(?=\S)" (fn [[whole m gap]] (if (= m "*") whole (str m gap m)))))
         (#(str/replace % #"[ \u00A0]{2,}" " "))
         str/trim)))

(defn- heading-level
  "1 for the title; a numbered heading by its number (2.1 is ###), another by the size
  numbered ones like it have, else by its size among the headings."
  [{:keys [title-size level-of]} {:keys [lines]}]
  (let [{:keys [text size]} (first lines)]
    (min 6 (if-let [[_ n] (re-find numbered text)]
             (+ 1 (count (str/split n #"\.")))
             (if (and title-size (>= size (- title-size 0.3))) 1 (level-of size))))))

(defn- block-markdown [doc {:keys [kind lines rows] :as block}]
  (let [text (fn [ls without] (marked doc (closed-up (run-on doc ls)) without))]
    (case kind
      :heading   (str (str/join (repeat (heading-level doc block) "#")) " " (text lines #{:bold}))
      :item      (let [[l & more] lines
                       l (update l :glyphs #(vec (drop-while (fn [g] (= " " (:s g))) (rest %))))]
                   (str "- " (text (cons (assoc l :text (plain (:glyphs l))) more) #{})))
      :code      (let [left (apply min (map :x lines))
                       wide (or (most (keep #(when (and (:w %) (pos? (:w %))) (Math/round (* 10.0 (double (:w %))))) (:glyphs (first lines)))) 50)]
                   (str "```\n"
                        (str/join "\n" (for [l lines]
                                         (str (str/join (repeat (Math/round (/ (* 10.0 (- (:x l) left)) wide)) " ")) (:text l))))
                        "\n```"))
      :table     (let [cell #(str/replace (marked doc (:glyphs %) #{}) "|" "\\|")
                       row  #(str "| " (str/join " | " (map cell %)) " |")]
                   (str/join "\n" (list* (row (first rows)) (str "|" (str/join (repeat (count (first rows)) " --- |"))) (map row (rest rows)))))
      ;; a paragraph that begins as a list, a heading or a rule would
      (str/replace (text lines #{}) #"^(#{1,6}\s|[-+]\s|>|\d{1,3}[.)]\s*$|---)" "\\\\$1"))))

;; ---------------------------------------------------------------- the document

(defn- read-document
  "What is read of the whole document before a page is written."
  [^PDDocument doc glyphs]
  (let [raw    (pages-of doc)
        lines  (into (sorted-map) (for [[p ls] raw] [p (rejoined (keep described ls))]))
        clean  (furniture lines)
        pages  (into (sorted-map) (for [[p ls] lines] [p (clean ls)]))
        all    (vec (mapcat val pages))
        body   (body-size all)
        doc*   {:body body :bullets (bullet-glyphs all)}
        heads  (filter #(heading? doc* %) all)
        level  (into {} (for [[size ls] (group-by :size (filter #(re-find numbered (:text %)) heads))]
                          [size (+ 1 (count (str/split (second (re-find numbered (:text (first ls)))) #"\.")))]))
        first* (filter #(heading? doc* %) (first (vals pages)))
        title  (some->> first* (map :size) seq (apply max))
        sizes  (vec (sort > (distinct (map :size heads))))
        ;; each unknown glyph has a number, in the order they are met
        order  (vec (distinct (for [l all g (:glyphs l) :when (and (vector? (:s g)) (not (contains? (:bullets doc*) (:s g))))] (:s g))))
        number (into {} (map-indexed (fn [i g] [g (inc i)]) order))]
    (assoc doc* :pages pages :words (words-in all) :unknown order
           :title-size (when (and title (> title (* 1.12 body))) title)
           :level-of (fn [size]
                       (or (some (fn [[s l]] (when (< (abs (- s size)) 0.4) l)) level)
                           (min 4 (+ 2 (count (filter #(and (> % (+ size 0.4)) (not= % title)) sizes))))))
           :glyph-text (fn [g] (or (get glyphs (number g)) (if (number g) (str "⟦?" (number g) "⟧") ""))))))

(defn- statement
  "What stands above the first page: the glyphs no font names, and what they were said to be."
  [{:keys [unknown]} glyphs]
  (when (seq unknown)
    (let [{known true open false} (group-by #(contains? glyphs %) (range 1 (inc (count unknown))))
          ;; numbers that follow one another, as a range
          spans  (reduce (fn [out n] (let [[from to] (peek out)] (if (and to (= n (inc to))) (conj (pop out) [from n]) (conj out [n n])))) [] open)]
      (str (str/join " "
                     (remove nil?
                             [(str "Extraction note: the fonts of this PDF give no character for " (count unknown) " of their glyphs.")
                              (when (seq known)
                                (str "Read from the page images: " (str/join ", " (for [n known] (str n " is " (get glyphs n)))) "."))
                              (when (seq open)
                                (str "Not read, and marked where they stand: "
                                     (str/join ", " (for [[from to] spans] (if (= from to) (str "⟦?" from "⟧") (str "⟦?" from "⟧ to ⟦?" to "⟧")))) "."))]))
           "\n\n"))))

(defn markdown
  "A PDF's pages, first to last (1-based, inclusive), as Markdown: what each is in the
  whole document, which is read to its end (a glyph's number, a heading's level). `:glyphs` {N text}
  says what the glyphs written ⟦?N⟧ are."
  ([f] (markdown f 1 nil {}))
  ([^File f first-page last-page {:keys [glyphs]}]
   (with-open [^PDDocument pdf (Loader/loadPDF f)]
     (let [doc (read-document pdf glyphs)]
       (str (statement doc glyphs)
            (apply str
                   (for [[p lines] (:pages doc)
                         :when (and (<= first-page p) (or (nil? last-page) (<= p last-page)))
                         :let [bs (blocks doc lines)
                               bs (concat (remove #(= :note (:kind %)) bs) (filter #(= :note (:kind %)) bs))
                               ms (remove str/blank? (map #(block-markdown doc %) bs))]]
                     (str "--- page " p " ---\n" (when (seq ms) (str "\n" (str/join "\n\n" ms) "\n")) "\n"))))))))

(defn unknown-glyphs
  "The glyphs of a PDF that no font names, in the order of their numbers -> [{:n :page
  :line the text of a line it stands in :times} …]."
  [^File f]
  (with-open [^PDDocument pdf (Loader/loadPDF f)]
    (let [{:keys [pages unknown glyph-text]} (read-document pdf {})
          at (for [[p ls] pages l ls g (:glyphs l) :when (vector? (:s g))] [(:s g) p l g])]
      (vec (map-indexed (fn [i u]
                          (let [mine (filter #(= u (first %)) at) [_ p l g] (first mine)]
                            {:n (inc i) :page p :times (count mine) :y (:y g) :x (:x g) :size (:size l)
                             :line (str/trim (apply str (map #(if (string? (:s %)) (:s %) (glyph-text (:s %))) (:glyphs l))))}))
                        unknown)))))

(defn glyph-sheet!
  "Draw the glyphs no font names to a PNG, a row for each: its number, and the line it is
  first set in cut from the page, a mark under the glyph -> what `unknown-glyphs` answers."
  [^File f ^File out]
  (let [glyphs (unknown-glyphs f) scale 3.0 row 84 width 1500]
    (when (seq glyphs)
      (with-open [^PDDocument pdf (Loader/loadPDF f)]
        (let [renderer (PDFRenderer. pdf)
              image    (memoize (fn [p] (.renderImage renderer (int (dec p)) (float scale))))
              sheet    (BufferedImage. width (* row (count glyphs)) BufferedImage/TYPE_INT_RGB)
              ^Graphics2D g (.createGraphics sheet)]
          (.setRenderingHint g RenderingHints/KEY_TEXT_ANTIALIASING RenderingHints/VALUE_TEXT_ANTIALIAS_ON)
          (.setColor g Color/WHITE) (.fillRect g 0 0 width (* row (count glyphs)))
          (.setFont g (Font. "SansSerif" Font/BOLD 26))
          (doseq [[i {:keys [n page x y]}] (map-indexed vector glyphs)
                  :let [^BufferedImage page-image (image page)
                        top  (* i row)
                        cx   (int (* scale x)) cy (int (* scale y))
                        wide (- width 120)
                        x0   (int (max 0 (min (- cx (quot wide 2)) (- (.getWidth page-image) wide))))
                        y0   (int (max 0 (- cy 46)))
                        w    (min wide (- (.getWidth page-image) x0))
                        h    (min 64 (- (.getHeight page-image) y0))]]
            (.setColor g Color/BLACK)
            (.drawString g (str n) (int 20) (int (+ top 50)))
            (.drawImage g (.getSubimage page-image x0 y0 w h) (int 110) (int (+ top 6)) nil)
            (.setColor g (Color. 200 30 30))
            (.fillRect g (int (+ 110 (- cx x0))) (int (+ top 66)) 26 4))
          (.dispose g)
          (ImageIO/write sheet "png" out))))
    glyphs))
