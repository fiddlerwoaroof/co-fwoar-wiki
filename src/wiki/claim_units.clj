(ns wiki.claim-units
  "The cited claims of a page, each as a unit a reader can check: `wiki claims`.

  A quotation can be compared with its source by a program (`wiki.quote-check`); a claim
  — a sentence that asserts something and cites a source without quoting it — can only
  be read against it. This lists what there is to read, and reads nothing itself: for
  each citation of each sentence of a page, the sentence, the citation, the source's
  file, the place the citation names and the source's text at that place.

  A unit is one sentence with one of its citations (a sentence that cites three sources
  is three units: it is checked against each). The sentences of its block that cite
  nothing are given with the unit that governs them — those before a cited sentence with
  it (`:before`), those after the block's last citation with that (`:after`): a
  citation that closes a paragraph is often meant for all of it. Blockquotes are
  quotations and are not listed; nor is anything in code, a heading or the Sources
  section.

  How a citation and its place are read is `wiki.quote-check`'s (`cited-blocks`,
  `locator`, `place-lines`, `read-source`): a place named with no link is a place in the
  source last cited, as there. A unit's `:status` says what there is to check with:

    placed            the source's text at the place is given (`:source-text`, its lines)
    no-place          the citation names no place: the whole source is the place
    place-unresolved  it names one this source is not marked in (an article, a heading
                      in words, a page of a source with no page marks)
    unreadable        the source cannot be read here (a PDF with no extraction, a folder)

  A fact is placed at its line of the journal, an annotation at its file; a federated
  page names no place.

  A list item or a table row that cites nothing takes the citation of the line that
  introduces its list or table, else of a line after it that is a citation and nothing
  more (`:inherits`). A block that cites nothing and inherits nothing stands on the
  page's Sources: it is given the passages of those that share most of its words
  (`:candidates`, three at most), so that a reader has somewhere to look.

  Every unit has a `:class` the program can tell without reading: `framing` — the
  wiki's own synthesis, which asserts nothing of one place of a source (the page's lead
  paragraph, a 'See also' section's glosses, a sentence that relates wiki pages to one
  another and cites no text — any block that links pages and cites nothing in a section
  about how the page stands to others — a sentence about the page or the wiki itself); `listing` —
  a sentence saying the page's subject is listed in a list another page is about,
  checked here against that list's source (`:listing`); else `claim`."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.quote-check :as qc]))

(set! *warn-on-reflection* true)

(def max-lines "The most lines of a source given for one place." 60)
(def max-chars "… and the most characters." 6000)
(def lines-around "The lines given on either side of a place named by its lines." 3)

(def statuses ["placed" "no-place" "place-unresolved" "unreadable"])

(defn- excerpt
  "The lines [from to] of a source's lines, bounded -> {:lines [from to] :text
  :truncated}."
  [lines [from to]]
  (let [n    (count lines)
        from (max 1 (min n from))
        to   (max from (min n to))
        end  (min to (+ from (dec max-lines)))
        text (str/join "\n" (subvec lines (dec from) end))
        cut  (> (count text) max-chars)]
    (cond-> {:lines [from to] :text (if cut (subs text 0 max-chars) text)}
      (or cut (< end to)) (assoc :truncated true))))

(defn- fact-place
  "A fact's line of its journal -> {:file :lines :text}, or nil."
  [id]
  (when-let [rel (nss/fact-rel id)]
    (let [lines (str/split-lines (slurp (io/file nss/*root* rel)))
          head  (str id " ")]
      (first (keep-indexed (fn [i l] (when (str/starts-with? l head)
                                       {:file rel :lines [(inc i) (inc i)]
                                        :text (if (> (count l) max-chars) (subs l 0 max-chars) l)}))
                           lines)))))

(defn- lectio?
  "Is a place's `l. N` a lectio of a chapter or a book ('cap. 16 l. 3'), which the
  locator may read as a line?"
  [locator]
  (let [t (str (:text locator))]
    (boolean (and (re-find #"(?<![\p{L}])ll?\.\s*\d" t)
                  (re-find #"(?i)\bcap\.|\bc\.\s*\d|\blect|\blib\.|\bbook\b" t)))))

(defn- time-lines
  "The lines of every paragraph of a transcript that bears the time mark a locator
  names — a mark may stand more than once (two recordings in one file, a mark said
  again): each is given, where `quote-check` takes one. -> [[from to] …], or nil where no
  mark is exactly that time."
  [src locator]
  (let [marks (vec (:times src))
        n     (count (:raw-lines src))]
    (seq (distinct
          (for [loc (cons locator (:alts locator))
                :when (= :time (:kind loc))
                [a b] (:ranges loc)
                [l t] marks
                :when (= t a)]
            [l (or (some (fn [[l2 t2]] (when (and (> l2 l) (or (> t2 b) (< t2 a))) (dec l2))) marks) n)])))))

(defn- roman
  "'XXII' -> 22, or nil."
  [s]
  (let [v {\I 1 \V 5 \X 10 \L 50 \C 100}
        ns (map v (str/upper-case (str s)))]
    (when (and (seq ns) (every? some? ns))
      (reduce + (map (fn [a b] (if (and b (< a b)) (- a) a)) ns (concat (rest ns) [nil]))))))

(defn- extra-locator
  "A place `quote-check`'s locator does not read, for a citation it found none for: one
  in the link's own label ('[[raw:x.md|x.md:159-201]]', '|design-doc §6'), a span of
  printed pages ('/ 5–7 /'), a book and its numbered paragraph ('XXII.34–35', 'VI.1,
  VI.3': the paragraphs 34–35 of the file that is book XXII)."
  [^String text {:keys [start end]}]
  (let [link  (subs text start end)
        tail  (str/replace (subs text end (min (count text) (+ end 160))) #"\s+" " ")
        label (second (re-find #"\|([^\]]*)\]\]$" link))
        span  (fn [a b] (let [a (parse-long a) b (if b (parse-long b) a)] [a (max a b)]))]
    (or (when label
          (or (when-let [[whole a b] (re-find #":(\d+)(?:\s*[-–—]\s*(\d+))?\s*$" label)]
                {:kind :lines :ranges [(span a b)] :text (str "lines " (subs whole 1) " (the link's label)")})
              (when-let [l (qc/locator (str "(" label ")"))]
                (when (not= :other (:kind l)) (update l :text str " (the link's label)")))))
        (when-let [[whole a b] (re-find #"^[\s,;:(]*/\s*(\d+)\s*[–—-]\s*(\d+)\s*/" tail)]
          {:kind :slash :ranges [(span a b)] :text (str/trim (str/replace whole #"^[\s,;:(]+" ""))})
        (when-let [[whole _ a b] (re-find #"^[\s,;:(]*([IVXLC]+)\.(\d+)(?:\s*[–—-]\s*(\d+))?(?![\d.])" tail)]
          (when (roman (second (re-find #"([IVXLC]+)\." whole)))
            (let [more (for [[_ a b] (re-seq #"[,;]\s*[IVXLC]+\.(\d+)(?:\s*[–—-]\s*(\d+))?(?![\d.])"
                                             (or (re-find #"^[\s,;:(]*[IVXLC]+\.\d[^)\[]{0,80}" tail) ""))]
                         {:kind :para :ranges [(span a b)]})]
              (cond-> {:kind :para :ranges [(span a b)] :text (str/trim (str/replace whole #"^[\s,;:(]+" ""))}
                (seq more) (assoc :alts (vec more)))))))))

(defn- resolve-citation
  "What a citation gives a reader to check with: `source` answers the indexed source of
  [ns ref] (`qc/source-cache`). -> {:status :file :also (a saved page's extraction)
  :place :places [{:file :lines :text :truncated}] :why}"
  [source {:keys [ns ref locator]}]
  (case ns
    ("source" "raw")
    (let [src  (source [ns ref])
          locator (if (lectio? locator)
                    (update locator :alts (fn [as] (seq (remove #(= :lines (:kind %)) as))))
                    locator)
          file (cond (:read src) (str "sources/" (subs (:read src) (count "source:")))
                     (= ns "source") (str "sources/" ref)
                     :else (str "raw/" ref))
          base (cond-> {:file file}
                 (:text locator) (assoc :place (:text locator))
                 (:alt src) (assoc :also (str "sources/" (second (:alt src)))))]
      (cond
        (:unreadable src) (assoc base :status "unreadable" :why (:unreadable src))
        (nil? locator) (assoc base :status "no-place" :source-lines (count (:raw-lines src)))
        ;; 'cap. 16 l. 3' is a chapter's lectio, not the file's third line
        (and (lectio? locator) (= :lines (:kind locator)))
        (assoc base :status "place-unresolved" :source-lines (count (:raw-lines src)))
        :else
        ;; a saved web page is cited by the lines of its extraction as often as by its own:
        ;; the place is given in both
        (let [at     (fn [src file]
                       (for [[a b] (take 4 (or (time-lines src locator) (qc/place-lines src locator)))
                             :let [[a b] (if (= :lines (:kind locator)) [(- a lines-around) (+ b lines-around)] [a b])]]
                         (assoc (excerpt (:raw-lines src) [a b]) :file file)))
              places (vec (concat (at src file)
                                  (when (:alt src) (at (source (:alt src)) (:also base)))))]
          (if (seq places)
            (assoc base :status "placed" :places places)
            (assoc base :status "place-unresolved" :source-lines (count (:raw-lines src)))))))

    "facts"
    (if-let [p (fact-place ref)]
      {:status "placed" :file (:file p) :places [p]}
      {:status "unreadable" :why "no such fact"})

    "ann"
    (let [rel (str "annotations/" ref ".md")
          f   (io/file nss/*root* rel)]
      (if (.isFile f)
        (let [lines (str/split (slurp f) #"\n" -1)]
          {:status "placed" :file rel :places [(assoc (excerpt lines [1 (count lines)]) :file rel)]})
        {:status "unreadable" :file rel :why "no such file"}))

    ;; a federated page: its cache, where there is one
    (let [rel (some-> (nss/by-name ns) (nss/rel-path ref))]
      (if (and rel (.isFile (io/file nss/*root* rel)))
        {:status "no-place" :file rel}
        {:status "unreadable" :why "no cache of this federated page"}))))

(defn- cite-text
  "A citation as a unit writes it."
  [{:keys [ns ref locator inherited]}]
  (str ns (if (= ns "facts") "#" ":") ref
       (when (:text locator) (str " " (:text locator)))
       (when inherited " [the source last cited above]")))

(defn- prose-words
  "How many words of a sentence are its own: outside its quotations, its citations and
  the parentheses that hold them."
  [^String masked]
  (-> masked
      (str/replace #"\"[^\"]+\"|“[^”]+”|«[^»]+»" " ")
      (str/replace #"\([^()]*\u0001[^()]*\)" " ")
      (str/replace #"\u0001+" " ")
      (->> (re-seq #"[\p{L}\p{N}]+") count)))

(def ^:private always-abbreviated
  "Words whose full stop never ends a sentence."
  #{"st" "sts" "ss" "cf" "e.g" "i.e" "viz" "vs" "dr" "mr" "mrs" "ms" "fr" "prof" "bp" "ca" "fl"
    "ibid" "esp" "q" "qq" "a" "aa" "n" "nn" "p" "pp" "vol" "vols" "c" "cc" "ch" "chs" "d" "l" "ll"
    "v" "vv" "f" "ff"})

(def ^:private abbreviated-before-a-number
  "… and those whose full stop does not where a Roman numeral or a link follows ('art. II',
  'lib. IV'): each is also a word a sentence may end with."
  #{"ad" "art" "arts" "arg" "obj" "no" "nos" "fol" "ed" "eds" "trans" "tr" "op" "cit" "resp" "dist"
    "pt" "sec" "fig" "col" "bk" "par" "prol" "prooem" "ep" "hom" "serm" "tract" "cap" "capp" "lib"
    "lect" "s.c" "co" "ps"})

(defn- abbreviation-at?
  "Does the full stop before the sentence end `bound` of `masked` close an abbreviation
  ('St.', 'cf.', 'e.g.', 'q.', 'vol.', an initial) and not a sentence?"
  [^String masked bound]
  (let [before (subs masked 0 bound)
        after  (subs masked bound (min (count masked) (+ bound 12)))]
    (boolean
     (when-let [[_ w] (re-find #"(?<![\p{L}\p{N}.])((?:\p{L}\.)?\p{L}+)\.['\"”’*_]*\s+$" before)]
       (let [lw (str/lower-case w)]
         (or (always-abbreviated lw)
             (and (abbreviated-before-a-number lw) (re-find #"^(?:[IVXLC]+\b|\[\[)" after))
             ;; an initial ('T. S. Eliot'), a Roman numeral aside ('Part I. The …')
             (and (= 1 (count w)) (Character/isUpperCase (.charAt ^String w 0)) (not (#{"I" "V" "X"} w)))))))))

(defn- sentences
  "A block's sentences -> [{:start :end}], by where `bounds` says they end — less the
  ends that are an abbreviation's full stop."
  [^String masked bounds]
  (let [ends (concat (filter #(and (< % (count masked)) (not (abbreviation-at? masked %))) bounds) [(count masked)])]
    (mapv (fn [s e] {:start s :end e}) (cons 0 ends) ends)))

(defn- page-sources
  "The texts a page's Sources section lists -> [{:ns :ref}], in order (`also`: the other
  kinds of source to list with them)."
  ([markdown] (page-sources markdown #{}))
  ([markdown also]
   (let [lines (str/split (str markdown) #"\n" -1)
         from  (first (keep-indexed (fn [i l] (when (re-find #"(?i)^#{1,2}\s+(sources|references|bibliography)\s*$" (str/trim l)) i)) lines))]
     (when from
       (->> (qc/citations (str/join "\n" (take-while #(not (re-find #"^#{1,2}\s" %)) (drop (inc from) lines))))
            (filter #(or (#{"source" "raw"} (:ns %)) (also (:ns %))))
            (map #(select-keys % [:ns :ref]))
            distinct vec)))))

(def ^:dynamic *cache*
  "What one run of `units` works out once: the words of each source (`word-index`), the
  entries of each list (`list-entries`). An atom, or nil outside a run."
  nil)

(defn- cached [k f]
  (if-let [c *cache*]
    @(or (@c k) (get (swap! c (fn [m] (if (m k) m (assoc m k (delay (f)))))) k))
    (f)))

;; ---------------------------------------------------------------- candidates

(defn- words-of
  "The words a text is known by: its words of four letters or more and its numbers, in
  lower case, a link taken for its label."
  [s]
  (->> (-> (str s)
           (str/replace #"\[\[(?:[^\]|]*\|)([^\]]*)\]\]" " $1 ")
           (str/replace #"\[\[(?:[a-z]+:)?([^\]|#]*)[^\]]*\]\]" " $1 ")
           str/lower-case)
       (re-seq #"\p{L}{4,}|\p{N}{2,}")
       distinct))

(defn- word-index
  "A source's lines by the words they hold -> {:n lines :window (how many lines make a
  passage of some 1,500 characters) :at {word [line …]}}."
  [lines]
  (let [n     (count lines)
        chars (reduce + (map count lines))
        at    (persistent!
               (reduce (fn [m [i l]]
                         (reduce (fn [m w] (assoc! m w (conj (get m w []) i))) m
                                 (distinct (re-seq #"\p{L}{4,}|\p{N}{2,}" (str/lower-case l)))))
                       (transient {}) (map-indexed vector lines)))]
    {:n n :at at :window (max 1 (min 30 (long (Math/ceil (/ 1500.0 (max 1.0 (/ (double chars) (max 1 n))))))))}))

(defn- best-passages
  "The passages of a source that share most of `words`: the lines of each window, scored
  by the words it holds, a rare word for more -> [{:lines [a b] :score}], the best first."
  [{:keys [n at window]} words k]
  (let [half   (max 1 (quot window 2))
        scores (reduce (fn [m w]
                         (let [ls (at w)]
                           (if (or (nil? ls) (> (count ls) (max 20 (quot n 20))))
                             m
                             (let [wt (Math/log (+ 1.0 (/ (double n) (count ls))))]
                               (reduce (fn [m b] (update m b (fnil + 0.0) wt)) m
                                       (distinct (mapcat (fn [l] (let [b (quot l half)] (if (pos? b) [b (dec b)] [b]))) ls)))))))
                       {} words)]
    (->> scores
         (sort-by (fn [[b sc]] [(- sc) b]))
         ;; (two windows that overlap are one passage)
         (reduce (fn [out [b sc]] (if (some #(<= (Math/abs (long (- b (:b %)))) 1) out) out (conj out {:b b :score sc}))) [])
         (take k)
         (mapv (fn [{:keys [b score]}]
                 {:lines [(inc (* b half)) (min n (+ (* b half) window))] :score (/ (Math/round (* 10.0 score)) 10.0)})))))

(def candidate-lines "The most lines given of a candidate passage." 30)
(def candidate-chars "… and the most characters." 2500)

(defn- candidates
  "Where a block that cites nothing may stand: of the page's listed texts `srcs`
  [{:file :lines}], the three that share most of its words, each with its best passage
  (of one text alone, its three best passages); and of the facts the page lists, the two
  that share most."
  [text srcs facts]
  (let [words (words-of text)
        pass  (fn [{:keys [file lines]} k]
                (for [{:keys [score] [a b] :lines} (best-passages (cached [:words file] #(word-index lines)) words k)
                      ;; (a few common words shared say nothing: an English page on a Latin text)
                      :when (>= score 10.0)
                      :let [b    (min b (+ a (dec candidate-lines)))
                            t    (str/join "\n" (subvec lines (dec a) b))]]
                  {:file file :lines [a b] :score score
                   :text (if (> (count t) candidate-chars) (subs t 0 candidate-chars) t)}))
        texts (if (= 1 (count srcs))
                (pass (first srcs) 3)
                (->> srcs (keep #(first (pass % 1))) (sort-by (comp - :score)) (take 3)))
        ws    (set words)
        facts (->> facts
                   (keep (fn [{:keys [file lines text]}]
                           (let [sc (count (filter ws (words-of text)))]
                             (when (>= sc 3) {:file file :lines lines :score (double sc) :text text}))))
                   (sort-by (comp - :score))
                   (take 2))]
    (vec (concat texts facts))))

;; ---------------------------------------------------------------- lists

(defn- address
  "A web address as it is compared: no scheme, no 'www.', no doubled or closing slash."
  [s]
  (-> (str/lower-case (str s)) (str/replace #"^https?://" "") (str/replace #"^www\." "")
      (str/replace #"/{2,}" "/") (str/replace #"/+$" "")))

(defn- slug [s] (-> (str/lower-case (str s)) (str/replace #"[^\p{L}\p{N}]+" "-") (str/replace #"^-|-$" "")))

(defn- list-entries
  "The entries of a list's source — a numbered heading with an address under it: '###
  9.48 Title (2017-07-03) tags' -> [{:number :title :date :line :section (the headings
  it stands under, by name) :urls}]."
  [lines]
  (let [heads (vec (keep-indexed (fn [i l] (when-let [[_ h num t] (re-matches #"\s*(#{1,6})\s+(\d+(?:\.\d+)*)\.?\s+(.*)" l)]
                                             {:line (inc i) :level (count h) :number num :text (str/trim t)}))
                                 lines))
        urls  (fn [{:keys [line]}]
                (->> (subvec lines line (min (count lines) (+ line 3)))
                     (mapcat #(re-seq #"https?://[^\s\])>]+" %))
                     (map address) distinct vec))]
    (vec (for [h heads
               :let [us (urls h)]
               :when (seq us)
               :let [[_ title date] (or (re-matches #"(.*?)\s*\((\d{4}-\d\d-\d\d)\)[^()]*" (:text h)) [nil (:text h) nil])]]
           {:number (:number h) :line (:line h) :title (str/trim title) :date date :urls us
            :section (->> heads
                          (filter #(and (< (:line %) (:line h)) (< (:level %) (:level h))
                                        (str/starts-with? (:number h) (str (:number %) "."))))
                          (map :text) vec)}))))

(def ^:private listing-sentence
  #"(?i)^\W*Listed in (?:the operator's )?\[\[([^\]|:#]+)(?:\|[^\]]*)?\]\]")

(defn- listing
  "What a sentence saying 'Listed in [[list]] under *Section* (saved DATE)' is checked
  against: the entry of the list's source that is this page's — by an address the page
  gives, else by its title — with what the sentence says of it that the entry does not.
  -> {:list :file :entry :line :ok :problems :cited}, or {:list :ok false :problems} where
  the list has no one source or no entry is the page's."
  [sentence markdown source]
  (let [[_ ref] (re-find listing-sentence sentence)
        f      (nss/file "wiki" (str ref ".md"))
        listed (when (.isFile f) (page-sources (slurp f)))
        texts  (for [l listed :let [src (source [(:ns l) (:ref l)])] :when (:raw-lines src)]
                 {:file (cond (:read src) (str "sources/" (subs (:read src) (count "source:")))
                              (= "source" (:ns l)) (str "sources/" (:ref l))
                              :else (str "raw/" (:ref l)))
                  :src src})
        stem   (fn [f] (str/replace (last (str/split f #"/")) #"\.[A-Za-z0-9]+$" ""))
        ;; the list's own text: the one named as its page is, else the only one
        named  (filter #(= ref (stem (:file %))) texts)
        texts  (cond (seq named) named
                     (= 1 (count (distinct (map (comp stem :file) texts)))) texts)
        one    (or (first (filter #(str/starts-with? (:file %) "sources/") texts)) (first texts))]
    (if-not one
      {:list ref :ok false :problems ["the list has no one source to check against"]}
      (let [entries (cached [:list (:file one)] #(list-entries (:raw-lines (:src one))))
            page    (address markdown)
            pslug   (slug markdown)
            title   (some->> (re-find #"(?m)^#\s+(.+)$" (str markdown)) second slug)
            as      (some->> (re-find #"\bas [\"“]([^\"”]+)[\"”]" sentence) second slug)
            date    (second (re-find #"saved (\d{4}-\d\d-\d\d)" sentence))
            hits    (or (seq (filter (fn [e] (some #(str/includes? page %) (:urls e))) entries))
                        (seq (filter (fn [e] (some #(let [s (str/replace (slug %) #"-(?:html?|php|pdf|md|txt)$" "")]
                                                      (and (>= (count s) 12) (str/includes? pslug s)))
                                                   (:urls e)))
                                     entries))
                        (seq (filter (fn [e] (let [t (slug (:title e))] (and (seq t) (or (= t as) (= t title))))) entries)))
            e       (or (first (filter #(= date (:date %)) hits)) (first hits))]
        (if-not e
          {:list ref :file (:file one) :ok false :problems ["no entry of the list is this page's (by address or title)"]}
          (let [under    (some->> (re-find #"under \*([^*]+)\*" sentence) second)
                section  (str/join " / " (map #(str/replace % #"^\d+(?:\.\d+)*\s+" "") (:section e)))
                problems (cond-> []
                           (and date (not= date (:date e)))
                           (conj (str "saved " date ": the entry has " (or (:date e) "no date")))
                           (and (not date) (:date e) (re-find #"(?i)no saved date" sentence))
                           (conj (str "no saved date: the entry has " (:date e)))
                           (and under (not= (str/lower-case (str/replace under #"\s+" " ")) (str/lower-case section)))
                           (conj (str "under " under ": the entry stands under " section))
                           (and as (not= as (slug (:title e))))
                           (conj (str "as a title the entry does not bear: it is \"" (:title e) "\"")))]
            {:list ref :file (:file one) :entry (:number e) :line (:line e) :ok (empty? problems) :problems problems
             :excerpt (assoc (excerpt (:raw-lines (:src one)) [(:line e) (+ 3 (:line e))]) :file (:file one))
             :cited (boolean (some #(= (:file one) (str (if (= "source" (:ns %)) "sources/" "raw/") (:ref %)))
                                   (qc/citations sentence)))}))))))

;; ---------------------------------------------------------------- classes

(defn- headings
  "A page's headings outside code -> [{:line :level :text}]."
  [markdown]
  (loop [[l & more] (str/split (str markdown) #"\n" -1), i 1, fence nil, out []]
    (if (nil? l)
      out
      (let [t (str/triml l)]
        (cond
          fence (recur more (inc i) (when-not (str/starts-with? t fence) fence) out)
          (re-find #"^(```+|~~~+)" t) (recur more (inc i) (subs t 0 3) out)
          :else (recur more (inc i) nil
                       (if-let [[_ h text] (re-matches #"(#{1,6})\s+(.*)" t)]
                         (conj out {:line i :level (count h) :text (str/trim text)})
                         out)))))))

(def ^:private see-also #"(?i)^(?:see also|related(?: pages| topics| notes| concepts| reading)?)\s*$")

(def ^:private about-itself
  "A sentence about the page or the wiki, not about what a source says."
  #"(?i)\bthis (?:page|note|entry|knowledge base|source page|summary)\b|\b(?:the|this) wiki(?:'s)?\b|\bthe knowledge base\b|`ui/|\bshipped UIs?\b|\bshare links?\b|\bpage is written from\b|\b(?:has|have|gets?|given) (?:its|their) own page\b|\bis treated (?:separately )?(?:on|in|at|under) \[\[|\bsee \[\[|\b(?:sibling|companion|source) page\b|\bwas ingested\b|\bbin/wiki\b")

(def ^:private relating
  "A sentence that compares or relates wiki pages."
  #"(?i)\b(?:compare[sd]?|cf\.|contrasts?|unlike|likewise|similarly|parallels?|echoes|companion|counterparts?|complements?|related|relates|see also|whereas|differs?|builds on|extends|anticipates|taken up (?:in|by|on)|treated (?:in|on|at|separately)|discussed (?:in|on|at)|covered (?:in|on|by)|partner|continuous with|drawn out|mirrors?|mirror-image|antecedent|presupposes|application of|the same (?:move|conclusion|idea|point|doctrine|principle|argument|distinction))\b")

(def ^:private relating-section
  "A section whose business is how the page stands to others: there a block that links
  wiki pages and cites no text is framing whatever its words."
  #"(?i)^(?:how (?:it|this|they) stands?\b|relations? to\b|compar|parallels?\b|connections\b|in (?:the|this) wiki\b|elsewhere\b|cross-references\b)")

(defn- framing-sentence?
  "Is a sentence the wiki's own framing: about the page or the wiki itself, or one that
  relates wiki pages and cites no text?"
  [^String sentence]
  (boolean (or (re-find about-itself sentence)
               (and (re-find #"\[\[[^\]:|#]+(?:\|[^\]]*)?\]\]" sentence)
                    (not (re-find #"\[\[(?:source|raw|wp|rldev|osdev|lm|ann):|\[\[facts#" sentence))
                    (re-find relating sentence)))))

;; ---------------------------------------------------------------- the units

(defn- file-of
  "The file a listed source is read from, as a unit names it."
  [src {:keys [ns ref]}]
  (cond (:read src) (str "sources/" (subs (:read src) (count "source:")))
        (= ns "source") (str "sources/" ref)
        :else (str "raw/" ref)))

(defn- other-work
  "The wiki page a sentence links right before a place it names with no link of its own
  ('[[rerum-novarum]] ¶52', '([[aquinas-st-i-ii-q95]], a. 2)'): the place is that work's,
  not the source's last cited above. -> the page's ref, or nil."
  [^String text {:keys [start]} sentence explicit]
  (let [from  (max (:start sentence)
                   (or (some->> explicit (filter #(<= (:end %) start)) last :end) 0))
        gap   (subs text (min from start) start)
        links (re-seq #"\[\[([^\]:|#]+)(?:#[^\]|]*)?(?:\|[^\]]*)?\]\]" gap)]
    (or
     ;; '([[page]], a. 2)': the link opens the parenthesis the place stands in
     (second (re-find #"^\(\s*\[\[([^\]:|#]+)(?:#[^\]|]*)?(?:\|[^\]]*)?\]\]" (subs text start)))
     (when-let [[whole ref] (last links)]
       ;; nothing but a few words between the link and the place
       (let [after (subs gap (+ (str/last-index-of gap whole) (count whole)))]
         (when (and (<= (count after) 30) (not (re-find #"[.!?]\s|—" after)))
           ref))))))

(defn units-of
  "The units of one page's text: `page` its ref, `source` as for `resolve-citation`."
  [page markdown source]
  (let [listed (page-sources markdown)
        files  (vec (distinct (keep #(:file (resolve-citation source %)) listed)))
        ;; one text, where the files are one or a raw file and its extraction
        stem   (fn [f] (str/replace (last (str/split f #"/")) #"\.[A-Za-z0-9]+$" ""))
        sole   (when (and (seq files) (= 1 (count (distinct (map stem files)))))
                 (or (first (filter #(str/starts-with? % "sources/") files)) (first files)))
        srcs   (delay (vec (for [l listed :let [src (source [(:ns l) (:ref l)])] :when (:raw-lines src)]
                             {:file (file-of src l) :lines (:raw-lines src)})))
        ;; (a raw file and its extraction are one text: the extraction is searched)
        srcs1  (delay (if sole (vec (filter #(= sole (:file %)) @srcs)) @srcs))
        facts  (delay (vec (for [l (page-sources markdown #{"facts"}) :when (= "facts" (:ns l))
                                 :let [p (fact-place (:ref l))] :when p]
                             p)))
        heads  (headings markdown)
        title  (when (= 1 (:level (first heads))) (first heads))
        first-section (first (if title (rest heads) heads))
        section-of (fn [line] (last (filter #(< (:line %) line) heads)))
        bs     (vec (qc/cited-blocks markdown))
        item?  (fn [b] (boolean (and (not (:quote? b)) (re-find #"^\s*(?:(?:[-*+]|\d{1,3}[.)])\s|\|)" (:text b)))))
        end-line (fn [b] (+ (:line b) (count (filter #(= \newline %) (:text b)))))
        ;; two blocks with nothing between them but a blank line
        joined? (fn [a b] (and (<= (- (:line b) (end-line a)) 2)
                               (not-any? #(< (end-line a) (:line %) (:line b)) heads)))
        sents-of (fn [b] (sentences (:masked b) (:bounds b)))
        cites-in (fn [b {:keys [start end]}] (filterv #(and (<= start (:start %)) (< (:start %) end)) (:cites b)))
        lead   (first (filter #(and (not (:quote? %)) (not (item? %))
                                    (> (:line %) (or (:line title) 0))
                                    (or (nil? first-section) (< (:line %) (:line first-section))))
                              bs))
        ;; the citation an item or a row with none stands on
        inherited
        (fn [i]
          (let [start (loop [j i] (if (and (pos? j) (item? (bs (dec j))) (joined? (bs (dec j)) (bs j))) (recur (dec j)) j))
                end   (loop [j i] (if (and (< (inc j) (count bs)) (item? (bs (inc j))) (joined? (bs j) (bs (inc j)))) (recur (inc j)) j))
                intro (when (pos? start) (bs (dec start)))
                after (when (< (inc end) (count bs)) (bs (inc end)))]
            (or (when (and intro (not (:quote? intro)) (not (item? intro)) (joined? intro (bs start)) (seq (:cites intro)))
                  (let [last-s (peek (sents-of intro))
                        cs     (or (seq (cites-in intro last-s))
                                   (when (re-find #":\s*$" (:text intro)) [(peek (:cites intro))]))]
                    (when cs {:cites (vec cs) :from "the line that introduces it" :block intro})))
                (when (and after (not (:quote? after)) (not (item? after)) (joined? (bs end) after) (seq (:cites after))
                           (< (prose-words (:masked after)) 6))
                  {:cites (:cites after) :from "the citation after it" :block after}))))
        resolve (fn [^String text s explicit c]
                  ;; a place `quote-check` did not read; a place that is another work's
                  (let [c (if (and (nil? (:locator c)) (#{"source" "raw"} (:ns c)) (not (:inherited c)))
                            (if-let [l (extra-locator text c)] (assoc c :locator l) c)
                            c)
                        r (resolve-citation source c)
                        other (when (and (:inherited c) s) (other-work text c s explicit))
                        of    (when other
                                (let [f (nss/file "wiki" (str other ".md"))
                                      ls (when (.isFile f) (page-sources (slurp f)))
                                      fs (distinct (keep #(:file (resolve-citation source %)) ls))]
                                  {:listed ls :files fs}))]
                    (cond
                      (or (nil? other) (some #{(:file r)} (:files of))) (assoc r :citation (cite-text c))
                      ;; the work linked has one text: the place is read there
                      (= 1 (count (distinct (map stem (:files of)))))
                      (let [l (or (first (filter #(= "source" (:ns %)) (:listed of))) (first (:listed of)))]
                        (assoc (resolve-citation source (assoc l :locator (:locator c)))
                               :citation (str (:ns l) ":" (:ref l) " " (:text (:locator c)) " [the place is of [[" other "]], which the sentence links]")
                               :kind (:ns l)))
                      :else
                      {:status "place-unresolved" :place (:text (:locator c))
                       :why (str "the place is of [[" other "]], which the sentence links, not of the source last cited above")
                       :citation (str "[[" other "]] " (:text (:locator c)))})))]
    (vec
     (for [[i {:keys [line text quote?] :as b}] (map-indexed vector bs)
           :when (not quote?)
           :let [^String masked (:masked b)
                 explicit (:explicit b)
                 sents  (sents-of b)
                 words  (fn [{:keys [start end]}] (str/trim (str/replace (subs text start end) #"\s+" " ")))
                 lists  (set (keep-indexed (fn [k s] (when (re-find listing-sentence (words s)) k)) sents))
                 cited  (vec (keep-indexed (fn [k s] (when (and (not (lists k)) (seq (cites-in b s))) k)) sents))
                 line-of (fn [off] (+ line (count (filter #(= \newline %) (subs masked 0 off)))))
                 section (section-of line)
                 placed-class (cond (identical? b lead) "framing"
                                    (and section (re-find see-also (:text section))) "framing"
                                    (and section (re-find relating-section (:text section))
                                         (re-find #"\[\[[^\]:|#]+(?:\|[^\]]*)?\]\]" text)
                                         (not-any? #(#{"source" "raw" "wp" "rldev" "osdev" "lm" "ann" "facts"} (:ns %)) (:cites b)))
                                    "framing")
                 class-of (fn [ss] ;; of the sentences a unit is
                            (or placed-class
                                (when (and (seq ss) (>= (* 2 (count (filter framing-sentence? ss))) (count ss))) "framing")
                                "claim"))
                 own    (remove lists (range (count sents)))
                 own-text (if (seq lists) (str/join " " (map #(words (sents %)) own)) (str/trim (str/replace text #"\s+" " ")))
                 own-words (reduce + (map #(prose-words (subs masked (:start (sents %)) (:end (sents %)))) own))]
           u (concat
              ;; a sentence that says where the page's subject is listed
              (for [k (sort lists)
                    :let [s (sents k) w (words s)
                          l (listing w markdown source)]]
                (cond-> {:page page :line (line-of (:start s)) :claim w :kind "listing" :class "listing"
                         :listing (dissoc l :excerpt)
                         :citation (str "the list's source" (when (:entry l) (str " § " (:entry l))))
                         :status (if (:line l) "placed" "place-unresolved")}
                  (:file l) (assoc :file (:file l))
                  (:excerpt l) (assoc :places [(:excerpt l)])))
              (cond
                (seq cited)
                (for [[k j] (map-indexed vector cited)
                      :let [s      (sents j)
                            prev   (if (pos? k) (inc (cited (dec k))) 0)
                            before (remove str/blank? (map #(words (sents %)) (remove lists (range prev j))))
                            after  (when (= j (peek cited)) (remove str/blank? (map #(words (sents %)) (remove lists (range (inc j) (count sents))))))
                            m      (subs masked (:start s) (:end s))
                            quotes (count (filter #(>= (count %) qc/min-length) (re-seq #"\"[^\"]+\"|“[^”]+”|«[^»]+»" m)))
                            mine   (prose-words m)]
                      c (cites-in b s)]
                  (cond-> (merge {:page page :line (line-of (:start c)) :claim (words s) :kind (:ns c)
                                  :class (class-of [(words s)])}
                                 (resolve text s explicit c))
                    (seq before) (assoc :before (vec before))
                    (seq after) (assoc :after (vec after))
                    (pos? quotes) (assoc :quotes quotes)
                    ;; a sentence that is its quotation and little else asserts nothing of its own
                    (and (pos? quotes) (< mine 5)) (assoc :only-quotation true)))

                ;; an item or a row that cites nothing: the citation of its list's lead-in
                (and (item? b) (>= own-words 3) (inherited i))
                (let [{:keys [cites from]} (inherited i)
                      cs (vec (take 3 (reduce (fn [out c] (if (some #(= [(:ns %) (:ref %) (:locator %)] [(:ns c) (:ref c) (:locator c)]) out) out (conj out c))) [] cites)))
                      ib (:block (inherited i))
                      rs (mapv #(resolve (:text ib) nil (:explicit ib) %) cs)
                      r  (or (first (filter #(= "placed" (:status %)) rs)) (first rs))]
                  [(cond-> (merge {:page page :line line :claim own-text :kind (:ns (first cs)) :class (class-of (map #(words (sents %)) own))
                                   :inherits from}
                                  r
                                  {:citation (str/join "; " (distinct (map :citation rs)))})
                     (seq (mapcat :places rs)) (assoc :places (vec (take 6 (mapcat :places rs))))
                     (> (count (distinct (keep :file rs))) 1) (assoc :files (vec (distinct (keep :file rs)))))])

                ;; a block that cites nothing stands on the page's Sources: one unit, the
                ;; block, with the passages of those that share most of its words
                (>= own-words 8)
                (let [cls (class-of (map #(words (sents %)) own))
                      cs  (when (= "claim" cls) (candidates own-text @srcs1 @facts))]
                  [(cond-> {:page page :line line :claim own-text
                            :citation (if (seq listed)
                                        (str "the page's Sources: " (str/join "; " (map #(str (:ns %) ":" (:ref %)) listed)))
                                        "none: the page's Sources list no text")
                            :kind "uncited" :status "no-place" :block true :class cls}
                     (seq files) (assoc :files files)
                     sole (assoc :file sole)
                     (seq cs) (assoc :candidates cs))])))]
       u))))

(defn units
  "Every unit of the pages named (all of wiki/ without) -> [unit …]."
  ([] (units nil))
  ([named]
   (let [source (qc/source-cache)]
     (binding [*cache* (atom {})]
       (vec (apply concat
                 (pmap (fn [p] (let [f (nss/file "wiki" (str p ".md"))]
                                 (when (.isFile f) (units-of p (slurp f) source))))
                       (qc/pages named))))))))

(defn summary
  "Counts of some units, as lines: all, by what there is to check with, by the kind of
  source."
  [us]
  (let [by-status (frequencies (map :status us))
        by-kind   (frequencies (map (juxt :kind :status) us))]
    (concat
     [(str (count us) " unit(s) on " (count (distinct (map :page us))) " page(s)"
           (let [q (count (filter :only-quotation us))]
             (when (pos? q) (str " (" q " of them a quotation and little else)"))))]
     (for [s statuses :when (by-status s)] (format "  %6d  %s" (by-status s) s))
     ["by class:"]
     (for [[c n] (sort (frequencies (map :class us)))] (format "  %6d  %s" n c))
     (let [bl (filter :block us) ls (filter :listing us)]
       [(str "  " (count (filter :inherits us)) " item(s) or row(s) on the citation of their list's lead-in; "
             (count bl) " block(s) that cite nothing, " (count (filter :candidates bl)) " of them with candidate passages; "
             (count ls) " listing(s), " (count (filter (comp :ok :listing) ls)) " of them as the list has them")])
     ["by kind of source:"]
     (for [k (sort (distinct (map :kind us)))]
       (format "  %6d  %-7s %s" (count (filter #(= k (:kind %)) us)) k
               (str/join ", " (for [s statuses :when (by-kind [k s])] (str (by-kind [k s]) " " s))))))))

(defn describe
  "A unit as it is printed."
  [{:keys [page line claim citation status file files place places before after why only-quotation block
           inherits candidates listing] cls :class}]
  (str/join
   "\n"
   (concat
    [(str "wiki/" page ".md:" line ": " status "; " cls (when why (str " (" why ")")) (when only-quotation " [a quotation and little else]"))
     (str "  claim: " claim)]
    (for [b before] (str "  before, uncited: " b))
    (for [a after] (str "  after, uncited: " a))
    [(if block
       (str "  cites nothing itself; " citation (when (seq files) (str " -> " (str/join ", " files))))
       (str "  cites: " citation (when file (str " -> " file)) (when (and place (not= status "placed")) (str " (" place ")"))
            (when inherits (str " [none of its own: " inherits "]"))))]
    (when listing
      [(str "  listing: " (if (:ok listing) "as the list has it" (str "NOT as the list has it: " (str/join "; " (:problems listing))))
            (when (and (:ok listing) (not (:cited listing))) "; the sentence does not cite the list's source"))])
    (for [{:keys [lines text truncated file]} places]
      (str "  source " file ", lines " (first lines) "–" (second lines) (when truncated " (cut short)") ":\n"
           (str/join "\n" (map #(str "    | " %) (str/split-lines text)))))
    (for [{:keys [lines text file score]} candidates]
      (str "  candidate " file ", lines " (first lines) "–" (second lines) " (shares words: " score "):\n"
           (str/join "\n" (map #(str "    | " %) (str/split-lines text))))))))

(def cli-spec
  "Structured CLI specification for `wiki claims`."
  {:doc "list the cited claims of the pages (all of wiki/ without PAGE) as units to check by reading: each sentence with each of its citations, the source's file, the place cited and the source's text there; reads nothing itself"
   :positionals [{:name "PAGE" :repeat true :doc "a page's ref or path"}]
   :options [{:long "--json" :doc "print the units as JSON"}
             {:long "--count" :doc "print only the counts"}
             {:long "--uncited-listings" :doc "print the listings that are as their list has them and do not cite its source: page, line, the list's file, the entry"}]})

(defn- json-unit [u]
  (into (sorted-map) (for [[k v] u :when (some? v)] [(name k) v])))

(defn- unlisted
  "The pages of `us` whose listing is as the list has it and does not cite the list's
  source -> lines 'page<TAB>line<TAB>file<TAB>entry': what a mechanical fix adds."
  [us]
  (for [{:keys [page line listing]} us
        :when (and (:ok listing) (not (:cited listing)))]
    (str/join "\t" [page line (:file listing) (:entry listing)])))

(defn run
  "claims [PAGE…] [--json] [--count] [--uncited-listings] -> exit code."
  [args]
  (cli/handle!
   "claims" cli-spec args
   (fn [{:keys [opts] positionals :pos}]
     (let [words (mapcat #(re-seq #"\S+" (str %)) positionals)
           opts  (reduce (fn [o w] (if (#{"--json" "--count" "--uncited-listings"} w) (assoc o w true) o)) opts words)
           named (remove #{"--json" "--count" "--uncited-listings"} words)
           _     (doseq [p (qc/pages named)]
                   (when-not (.isFile (nss/file "wiki" (str p ".md")))
                     (cli/fail (str "no such page: " p " (wiki/" p ".md)"))))
           us    (units (seq named))]
       (cond
         (opts "--json") (println (json/write-str (mapv json-unit us) :escape-unicode false :escape-slash false))
         (opts "--count") (run! println (summary us))
         (opts "--uncited-listings") (run! println (unlisted us))
         :else (do (doseq [u us] (println (describe u)) (println))
                   (run! println (summary us))))
       0))))
