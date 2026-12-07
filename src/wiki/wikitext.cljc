(ns wiki.wikitext
  "A federated wiki's page read as Markdown, for a port that draws no HTML: what
  the browser's script shows of it (the viewer's renderWikitext, over
  wtf_wikipedia) — headings, paragraphs and lists, with links inside the same
  wiki — and nothing of what that leaves out: templates, references, tables,
  files, categories, and the sections that only list sources.

  Portable, and written without regular expressions: plain string code reads
  alike on the JVM and in JavaScript."
  (:require [clojure.string :as str]
            [wiki.views :as views]))

(defn- at? [s i lit]
  (let [n (count lit)]
    (and (<= (+ i n) (count s)) (= lit (subs s i (+ i n))))))

(defn- lower-at? [s i lit]
  (let [n (count lit)]
    (and (<= (+ i n) (count s)) (= lit (str/lower-case (subs s i (+ i n)))))))

(defn- close-of
  "The index just past what opens at `i` with `open` and is closed by `close`,
  one inside another counted; nil where it is never closed."
  [s i open close]
  (let [n (count s) lo (count open) lc (count close)]
    (loop [j (+ i lo) depth 1]
      (cond (>= j n)        nil
            (at? s j close) (if (= depth 1) (+ j lc) (recur (+ j lc) (dec depth)))
            (at? s j open)  (recur (+ j lo) (inc depth))
            :else           (recur (inc j) depth)))))

(defn- find-lower
  "The index at or after `i` where `lit` (lower case) stands, whatever its case; -1 if nowhere."
  [s i lit]
  (let [n (count s)]
    (loop [j i]
      (cond (>= j n)            -1
            (lower-at? s j lit) j
            :else               (recur (inc j))))))

(def ^:private dropped-elements
  "Elements left out with what they hold."
  ["ref" "gallery" "timeline" "imagemap" "templatestyles"])

(defn- element-end
  "Where the element `tag` opening at `i` (a `<`) ends — past its closing tag, or
  past itself where it closes itself or is never closed; nil if `tag` is not what
  opens there."
  [s i tag]
  (let [after (+ i 1 (count tag))]
    (when (and (lower-at? s (inc i) tag)
               (< after (count s))
               (str/includes? " >/\n\t" (subs s after (inc after))))
      (let [gt (str/index-of s ">" i)]
        (cond (nil? gt)                      (count s)
              (= "/" (subs s (dec gt) gt))   (inc gt)
              :else (let [close (str "</" tag ">")
                          e     (find-lower s gt close)]
                      (if (neg? e) (inc gt) (+ e (count close)))))))))

(defn- strip
  "The text without what is never shown: comments, templates, tables, references."
  [s]
  (let [n (count s)]
    (loop [i 0 out (transient [])]
      (if (>= i n)
        (apply str (persistent! out))
        (let [skip (cond
                     (at? s i "<!--") (if-let [e (str/index-of s "-->" i)] (+ e 3) n)
                     (at? s i "{{")   (close-of s i "{{" "}}")
                     (at? s i "{|")   (close-of s i "{|" "|}")
                     (at? s i "<")    (some #(element-end s i %) dropped-elements))]
          (if skip
            (recur (long skip) out)
            (recur (inc i) (conj! out (subs s i (inc i))))))))))

(defn resolve-title
  "A link's target as a slug of the same wiki, read from the page it is on:
  [[/Child]] is under this page, [[../Sibling]] beside it; spaces are underscores."
  [target slug]
  (let [t (str/trim target)
        under (fn [s] (str/replace s " " "_"))]
    (cond
      (str/starts-with? t "/")
      (str slug "/" (under (str/trim (subs t 1))))

      (str/starts-with? t "../")
      (loop [parts (vec (str/split (str slug) #"/")) t t]
        (if (str/starts-with? t "../")
          (recur (if (seq parts) (pop parts) parts) (subs t 3))
          (let [t (str/trim t)]
            (str/join "/" (remove str/blank? (cond-> parts (seq t) (conj (under t))))))))

      :else (under t))))

(defn- run-of
  "How many of the line's first characters are among `chars`."
  [line chars]
  (let [n (count line)]
    (loop [k 0] (if (and (< k n) (str/includes? chars (subs line k (inc k)))) (recur (inc k)) k))))

(def ^:private special "\\`*_[]<>#~$|")

(defn- escaped [c] (if (str/includes? special c) (str "\\" c) c))

(defn- escape-text [s] (apply str (map #(escaped (str %)) s)))

(defn- upper-word? [s]
  (and (seq s) (every? #(str/includes? "ABCDEFGHIJKLMNOPQRSTUVWXYZ" (str %)) s)))

(declare inline)

(defn- wiki-link
  "[[target|label]] as a Markdown link inside the same wiki; a file or a category is nothing."
  [inner trail {:keys [ns slug] :as ctx}]
  (let [bar    (str/index-of inner "|")
        target (str/trim (if bar (subs inner 0 bar) inner))
        label  (when bar (str/trim (subs inner (inc bar))))
        colon  (str/index-of target ":")
        prefix (when (and colon (pos? colon)) (str/lower-case (str/trim (subs target 0 colon))))]
    (if (#{"file" "image" "category" "media"} prefix)
      ""
      (let [target (if (str/starts-with? target ":") (subs target 1) target)
            hash   (str/index-of target "#")
            page   (str/trim (if hash (subs target 0 hash) target))
            ;; letters set against a link are part of what it says: [[system]]s
            text   (str (inline (if (str/blank? label) (if (str/blank? page) target page) label)
                                (assoc ctx :in-link? true))
                        trail)]
        (cond (str/blank? text) ""
              (str/blank? page) text
              :else (str "[" text "](<" (views/href (str ns ":" (resolve-title page slug))) ">)"))))))

(defn- ext-link
  "[address label] as a Markdown link."
  [inner ctx]
  (let [sp    (str/index-of inner " ")
        url   (if sp (subs inner 0 sp) inner)
        url   (if (str/starts-with? url "//") (str "https:" url) url)
        label (when sp (str/trim (subs inner sp)))
        text  (if (str/blank? label) (escape-text url) (inline label (assoc ctx :in-link? true)))]
    (if (or (str/includes? url "<") (str/includes? url ">"))
      text
      (str "[" text "](<" url ">)"))))

(defn- tag-at
  "What an element's tag opening at `i` is -> [name end] (its name in lower case,
  without the slash of a closing one; the index past its `>`), or nil if no tag opens there."
  [s i]
  (let [n  (count s)
        j  (if (at? s (inc i) "/") (+ i 2) (inc i))
        letter? (fn [k] (and (< k n) (str/includes? "abcdefghijklmnopqrstuvwxyz" (str/lower-case (subs s k (inc k))))))
        k  (loop [k j] (if (letter? k) (recur (inc k)) k))
        gt (str/index-of s ">" i)]
    (when (and (> k j) gt (< (- gt i) 300))
      [(str/lower-case (subs s j k)) (inc gt)])))

(defn inline
  "A run of wikitext as Markdown: links, bold and italics, mathematics; other
  elements' tags left out, and what Markdown would read as its own escaped."
  [s {:keys [in-link?] :as ctx}]
  (let [n (count s)]
    (loop [i 0 out (transient [])]
      (if (>= i n)
        (apply str (persistent! out))
        (let [c (subs s i (inc i))]
          (cond
            (and (not in-link?) (at? s i "[["))
            (if-let [e (close-of s i "[[" "]]")]
              (let [past (+ e (run-of (subs s e (min n (+ e 40))) "abcdefghijklmnopqrstuvwxyz"))]
                (recur (long past) (conj! out (wiki-link (subs s (+ i 2) (- e 2)) (subs s e past) ctx))))
              (recur (+ i 2) (conj! out "\\[\\[")))

            (and (not in-link?) (or (at? s i "[http://") (at? s i "[https://") (at? s i "[//")))
            (if-let [e (str/index-of s "]" i)]
              (recur (inc e) (conj! out (ext-link (subs s (inc i) e) ctx)))
              (recur (inc i) (conj! out "\\[")))

            ;; emphasis left holding nothing (what it held was a template): nothing
            (at? s i "''''''") (recur (+ i (run-of (subs s i) "'")) out)
            (at? s i "'''''") (recur (+ i 5) (conj! out "***"))
            (at? s i "'''")   (recur (+ i 3) (conj! out "**"))
            (at? s i "''")    (recur (+ i 2) (conj! out "*"))
            (at? s i "&nbsp;") (recur (+ i 6) (conj! out " "))

            (= c "<")
            (if-let [[tag end] (tag-at s i)]
              (let [closing? (at? s (inc i) "/")
                    held     (fn [] (when-not closing?
                                      (let [e (find-lower s end (str "</" tag ">"))]
                                        (when-not (neg? e)
                                          [(subs s end e) (+ e (count tag) 3)]))))]
                (case tag
                  "math"   (if-let [[body past] (held)]
                             (recur (long past)
                                    (conj! out (if (or (str/includes? body "$") (str/includes? body "\n"))
                                                 (escape-text body)
                                                 (str "$" (str/trim body) "$"))))
                             (recur (long end) out))
                  "nowiki" (if-let [[body past] (held)]
                             (recur (long past) (conj! out (escape-text body)))
                             (recur (long end) out))
                  "br"     (recur (long end) (conj! out " "))
                  (recur (long end) out)))
              (recur (inc i) (conj! out "\\<")))

            ;; a switch of the wiki's own (__TOC__, __NOTOC__): not text
            (at? s i "__")
            (let [e (str/index-of s "__" (+ i 2))]
              (if (and e (upper-word? (subs s (+ i 2) e)))
                (recur (+ e 2) out)
                (recur (inc i) (conj! out "\\_"))))

            :else (recur (inc i) (conj! out (escaped c)))))))))

(defn- digit? [c] (str/includes? "0123456789" c))

(defn- escape-start
  "A block's text with its beginning kept from reading as a list or a rule."
  [s]
  (let [n      (count s)
        digits (loop [k 0] (if (and (< k n) (digit? (subs s k (inc k)))) (recur (inc k)) k))]
    (cond
      (zero? n) s
      (str/includes? "-+=" (subs s 0 1)) (str "\\" s)
      (and (pos? digits) (< digits n) (str/includes? ".)" (subs s digits (inc digits))))
      (str (subs s 0 digits) "\\" (subs s digits))
      :else s)))

(def ^:private skipped-sections
  "Sections that only list where the page's matter came from: not shown."
  #{"references" "external links" "further reading" "see also" "notes" "bibliography" "sources" "citations"})

(defn- heading
  "A heading line -> [level title], or nil: == Title == (the level its count of =)."
  [line]
  (let [open  (run-of line "=")
        close (run-of (apply str (reverse line)) "=")
        n     (count line)]
    (when (and (pos? open) (pos? close) (> n (+ open close)))
      (let [k (min open close)]
        [k (str/trim (subs line k (- n k)))]))))

(defn markdown
  "The page's wikitext as Markdown: `ns` the wiki's namespace and `slug` the page's,
  which its links are read against."
  [text ns slug]
  (let [ctx   {:ns ns :slug slug}
        lines (str/split (str/replace (strip (str text)) "\r" "") #"\n")
        flush (fn [{:keys [para items] :as st}]
                (let [p (escape-start (str/trim (inline (str/join " " para) ctx)))]
                  (cond-> (assoc st :para [] :items [] :depth 0)
                    (seq items)          (update :blocks conj (str/join "\n" items))
                    (not (str/blank? p)) (update :blocks conj p))))
        step  (fn [{:keys [skipping] :as st} raw]
                (let [line (str/trim raw)
                      head (heading line)
                      bullets (run-of line "*#")]
                  (cond
                    head
                    (let [[level title] head
                          st (flush st)]
                      (if (skipped-sections (str/lower-case title))
                        (assoc st :skipping true)
                        (let [t (str/trim (inline title ctx))]
                          (cond-> (assoc st :skipping false)
                            (not (str/blank? t))
                            (update :blocks conj (str (apply str (repeat (min 6 (max 2 level)) "#")) " " t))))))

                    skipping st
                    (str/blank? line) (flush st)
                    (str/starts-with? line "----") (flush st)

                    (pos? bullets)
                    (let [marks (run-of line "*#:;")
                          st    (if (seq (:para st)) (flush st) st)
                          d     (min bullets (inc (:depth st)))
                          item  (escape-start (str/trim (inline (subs line marks) ctx)))
                          mark  (if (= "#" (subs line (dec bullets) bullets)) "1." "-")]
                      (if (str/blank? item)
                        st
                        (-> st
                            (assoc :depth d)
                            (update :items conj (str (apply str (repeat (* 4 (dec d)) " ")) mark " " item)))))

                    ;; a definition's term or an indented line: a paragraph of its own
                    (pos? (run-of line ":;"))
                    (-> (flush st) (update :para conj (subs line (run-of line ":;"))) flush)

                    :else
                    (-> (if (seq (:items st)) (flush st) st)
                        (update :para conj line)))))
        done  (flush (reduce step {:blocks [] :para [] :items [] :depth 0 :skipping false} lines))]
    (str/join "\n\n" (:blocks done))))
