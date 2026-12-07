(ns wiki.render
  "Server-side markdown rendering for the page shell.

  On a direct hit the server injects a wiki page's rendered HTML into the SPA
  shell's #article, so crawlers, curl and no-JS readers see real prose instead of
  an empty shell. The viewer re-renders #article authoritatively on load, so this
  output only has to be readable, not identical to the client's render — except
  for ```datalog blocks: those are rendered here in full (wiki.views/block) and
  the viewer adopts them on first load instead of querying again. Only wiki pages
  are rendered here.

  Wikilinks [[ref|label]] become links to clean URLs; annotation markers are
  stripped (the client re-applies them). Raw HTML in a page is escaped, bare URLs
  are linked, and tables and footnotes are supported.

  Port of scripts/render_page.py, on commonmark-java in place of markdown-it-py:
  the same document structure, text and links, but not byte-identical markup."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.text :as text]
            [wiki.views :as views])
  (:import (org.commonmark.ext.autolink AutolinkExtension)
           (org.commonmark.ext.footnotes FootnotesExtension)
           (org.commonmark.ext.gfm.tables TablesExtension)
           (org.commonmark.parser Parser)
           (org.commonmark.renderer.html HtmlRenderer)))

(def ^:private extensions
  [(TablesExtension/create) (AutolinkExtension/create) (FootnotesExtension/create)])

(def ^:private ^Parser parser
  (-> (Parser/builder) (.extensions extensions) .build))

(def ^:private ^HtmlRenderer renderer
  (-> (HtmlRenderer/builder) (.extensions extensions) (.escapeHtml true) .build))

(def ^:private fence
  ;; a fenced code block: its fence, info string and body
  #"(?ms)^(`{3,}|~{3,})[ \t]*([^\n]*)\n(.*?)\n?^\1[ \t]*$")

(defn query-fence?
  "A fence the viewer runs as a graph query (app.js's marked `code` renderer):
  ```datalog [view], or a view name alone (```table, ```graph, ```tree,
  ```timeline) when the block holds a query."
  [lang body]
  (boolean (or (re-find #"^datalog\b" lang)
               (and (re-find #"^(table|graph|tree|timeline)\b" lang)
                    (re-find #"^\s*\[\s*:find\b" body)))))

(defn render-markdown
  "Markdown (with wikilinks) -> HTML. `link` turns a wikilink's target and label
  into markdown; by default a link to the clean URL, which equals the ref (the
  SPA routes by pathname). `block`, if given, renders a graph-query fence
  (lang body -> HTML) in place of its code block."
  ([s] (render-markdown s (fn [target label] (str "[" label "](/" (str/replace target " " "%20") ")"))))
  ([s link] (render-markdown s link nil))
  ([s link block]
   (let [blocks (volatile! [])
         s (if-not block
             s
             (str/replace s fence
                          (fn [[whole _ lang body]]
                            (let [lang (str/trim lang)]
                              (if (query-fence? lang body)
                                (do (vswap! blocks conj (block lang body))
                                    (str "\n\nWIKIDLBLOCK" (dec (count @blocks)) "\n\n"))
                                whole)))))
         s (-> s
               (str/replace #"\[\[[<>]ann:[^\]]+\]\]" "")
               (str/replace #"\[\[([^\]]+)\]\]"
                            (fn [[_ inner]]
                              (let [[target label] (str/split (text/strip inner) #"\|" 2)
                                    target (text/strip target)
                                    label  (text/strip (or label ""))]
                                (link target (if (= label "") target label))))))
         html (.render renderer (.parse parser s))]
     (str/replace html #"<p>WIKIDLBLOCK(\d+)</p>"
                  (fn [[_ i]] (java.util.regex.Matcher/quoteReplacement (nth @blocks (parse-long i))))))))

(defn html-for-ref
  "Rendered #article HTML for a wiki ref, or nil if it isn't an existing wiki page.
  Its graph-query blocks are rendered against `snapshot` (wiki.web/load-snapshot,
  or a share's cut-down one; nil when the reader may not see the graph)."
  ([ref] (html-for-ref ref nil))
  ([ref snapshot]
   (let [ref (text/strip (or ref ""))]
     (when (and (not= ref "") (not (contains? nss/specials ref))
                (= "wiki" (:name (first (nss/split-ref ref)))))
       (let [f (nss/file "wiki" (str ref ".md"))]
         (when (.isFile f)
           (render-markdown (text/read-text f)
                            (fn [target label] (str "[" label "](/" (str/replace target " " "%20") ")"))
                            (fn [lang body] (views/block snapshot body lang ref)))))))))

(def cli-spec
  "Structured CLI specification for `wiki render-page`."
  {:doc "a wiki page's server-rendered article HTML"
   :usage "REF | --all"
   :positionals [{:name "REF" :doc "wiki page ref"}]
   :options [{:long "--all" :doc "render all wiki pages as JSON"}]})

(defn run
  "The render-page command: REF -> the page's article HTML on stdout; --all -> a
  JSON object of every wiki page's HTML by ref. -> exit code."
  [args]
  (cli/handle!
   "render-page" cli-spec args
   (fn [{:keys [pos opts]}]
     (if (opts "--all")
       (do (println (json/write-str
                     (into {} (for [^java.io.File f (.listFiles (nss/file "wiki"))
                                    :let [n (.getName f)]
                                    :when (str/ends-with? n ".md")
                                    :let [r (subs n 0 (- (count n) 3))]]
                                [r (html-for-ref r)]))))
           0)
       (let [ref (first pos)]
         (if-let [html (some-> ref html-for-ref)]
           (do (print html) (flush) 0)
           (do (binding [*out* *err*] (println (cli/command-help "render-page" cli-spec))) 1)))))))
