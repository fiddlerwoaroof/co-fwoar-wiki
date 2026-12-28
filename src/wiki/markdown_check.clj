(ns wiki.markdown-check
  "The `markdown-check` command: co.fwoar.markdown measured against commonmark-java.

  co.fwoar.markdown is this program's own parser (one piece of portable code, so the
  server and the browser draw the same). commonmark-java is the reference it
  must not drift from: this draws every Markdown file of the knowledge base with
  both and compares their *structure* — how many of each element (headings,
  paragraphs, lists, tables, emphasis, links, code …) — and lists the files
  where they differ.

  Some differences are meant: co.fwoar.markdown knows LaTeX math, where commonmark
  sees emphasis inside a formula; a footnote may have several paragraphs; a
  note referred to twice gets one back-link, not two. Wikilinks are replaced by
  a word before comparing, since only one of the two knows them."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.markdown.wiki :as markdown]
            [wiki.namespaces :as nss]
            [wiki.text :as text])
  (:import (java.io File)
           (org.commonmark.ext.autolink AutolinkExtension)
           (org.commonmark.ext.footnotes FootnotesExtension)
           (org.commonmark.ext.gfm.tables TablesExtension)
           (org.commonmark.parser Parser)
           (org.commonmark.renderer.html HtmlRenderer)))

(def ^:private extensions [(TablesExtension/create) (FootnotesExtension/create) (AutolinkExtension/create)])
(def ^:private ^Parser parser (-> (Parser/builder) (.extensions extensions) .build))
(def ^:private ^HtmlRenderer renderer (-> (HtmlRenderer/builder) (.extensions extensions) .build))

(def ^:private elements
  #{"h1" "h2" "h3" "h4" "h5" "h6" "p" "ul" "ol" "li" "table" "tr" "td" "th" "blockquote"
    "pre" "code" "em" "strong" "a" "hr" "sup"})

(defn shape
  "HTML -> {element count}, for the elements Markdown makes."
  [html]
  (frequencies (for [[_ t] (re-seq #"<([a-z0-9]+)[ >]" html)
                     :let [t (case t "i" "em" "b" "strong" t)]
                     :when (elements t)]
                 t)))

(defn compare-text
  "Markdown text -> nil when both draw the same structure, else
  {element [commonmark's count, co.fwoar.markdown's count]} for those that differ."
  [s]
  (let [s (-> s
              (str/replace #"(?s)\A---\n.*?\n---\n" "")
              (str/replace #"\[\[[^\]]*\]\]" "WL"))
        a (shape (.render renderer (.parse parser s)))
        ;; co.fwoar.markdown draws footnotes as the viewer does (marked-footnote): under a
        ;; heading only a screen reader hears, each note with a link back for every
        ;; reference to it. commonmark-java has neither, so they are left out of the count.
        b (shape (-> (markdown/html (markdown/parse s))
                     (str/replace "<h2 id=\"footnote-label\" class=\"sr-only\">Footnotes</h2>" "")
                     (str/replace #"<a href=\"#footnote-ref-[^\"]*-[0-9]+\" data-footnote-backref[^>]*>↩<sup>[0-9]+</sup></a>" "")))]
    (when (not= a b)
      (into (sorted-map) (for [t elements :when (not= (get a t 0) (get b t 0))] [t [(get a t 0) (get b t 0)]])))))

(defn- markdown-files
  "The Markdown files under `dir` (of the knowledge base), leaving out any under a
  hidden folder — judged by the parts of the path below the root only, so a knowledge
  base that is itself under one (a worktree in .claude/worktrees/) is still read."
  [dir]
  (let [root (.toPath (.getCanonicalFile ^File nss/*root*))]
    (->> (file-seq (nss/file dir))
         (filter #(and (.isFile ^File %) (str/ends-with? (.getName ^File %) ".md")
                       (not (some (fn [part] (str/starts-with? (str part) "."))
                                  (.relativize root (.toPath (.getCanonicalFile ^File %)))))))
         (sort-by str))))

(def cli-spec
  "Structured CLI specification for `wiki markdown-check`."
  {:doc "compare the program's Markdown parser with commonmark-java on every Markdown file: the files whose structure differs"
   :positionals [{:name "DIR" :repeat true :doc "directories to scan (default: wiki sources raw)"}]
   :options []})

(defn run
  "wiki markdown-check [DIR ...] — default wiki, sources and raw. Exit code 0:
  it reports, it does not judge (some differences are meant)."
  [args]
  (cli/handle!
   "markdown-check" cli-spec args
   (fn [{:keys [pos]}]
     (let [root (str (.getPath (io/file (str nss/*root*))) "/")]
       (doseq [dir (or (seq pos) ["wiki" "sources" "raw"])]
         (let [files (markdown-files dir)
               diffs (for [^File f files
                           :let [d (try (compare-text (text/read-text f))
                                        (catch Exception e {"error" [(or (ex-message e) (str e)) ""]}))]
                           :when d]
                       [(str/replace-first (str f) root "") d])]
           (println (str dir ": " (count files) " Markdown file(s), " (- (count files) (count diffs))
                         " with the same structure from both"))
           (doseq [[f d] diffs]
             (println (str "  " f "  " (str/join ", " (for [[t [a b]] d] (str t " " a "→" b))))))))
       0))))
