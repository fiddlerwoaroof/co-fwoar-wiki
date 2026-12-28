(ns wiki.forms
  "The forms a ref is answered in at its one address (ticket:65f104f2), and which of them a
  request is given. A ref has one address and one capability check: whoever may see it in
  the viewer may have its file, and what the graph says of it (facts#d0d96c43). What
  differs is only the form:

    :page   the viewer's page of it                           text/html
    :file   the file itself: a raw file's bytes, a source's   its own type
            text, a page's Markdown
    :graph  what the graph says of it, as JSON                application/json

  `choose` says which: `?source=true` asks for the file and nothing else — for what a
  browser asks for by itself, where nobody sets a header — and otherwise the request's
  Accept decides (facts#089bfdc6). The server (wiki.server) and the share edge mirror's
  Worker (wiki.edge.worker) both ask it, so a share reads the same from either."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.views :as views]))

(def source-query
  "What an address ends with to ask for the file: also how a share's sitemap names the
  file of a page it covers."
  "?source=true")

(def vary
  "The header every answer at a ref's address has: a cache may not give one form for
  another."
  {"Vary" "Accept"})

(defn file-address "The address, less its first slash, of a ref's file." [ref] (str ref source-query))

(defn split-address
  "`file-address` taken apart -> [ref true], or [address false] for any other."
  [address]
  (if (str/ends-with? address source-query)
    [(subs address 0 (- (count address) (count source-query))) true]
    [address false]))

(defn media-type "A Content-Type's type alone, lower case." [content-type]
  (str/lower-case (str/trim (first (str/split (str content-type) #";")))))

(defn- quality
  "A media range's q: 1 where it says none, 0 where what it says is no number."
  [params]
  (or (some (fn [p]
              (let [[k v] (str/split p #"=" 2)]
                (when (= "q" (str/lower-case (str/trim k)))
                  (min 1.0 (max 0.0 (or (parse-double (str/trim (str v))) 0.0))))))
            params)
      1.0))

(defn- ranges
  "An Accept header read -> [[type q] …]."
  [accept]
  (for [part (str/split (str accept) #",")
        :let [[type & params] (str/split part #";")
              type (str/lower-case (str/trim (str type)))]
        :when (seq type)]
    [type (quality params)]))

(defn- wanted
  "How much `ranges` want `type`: the q of the most exact range that names it, else 0."
  [ranges type]
  (let [family (str (first (str/split type #"/")) "/*")
        q      (fn [named] (some (fn [[t q]] (when (= t named) q)) ranges))]
    (or (q type) (q family) (q "*/*") 0.0)))

(defn choose
  "The form a request is given -> :page, :file or :graph.

    :accept   its Accept header (nil, or blank: anything)
    :source?  it says ?source=true
    :type     the Content-Type of the ref's file; nil where it has none the request may read

  The form most wanted, and of those wanted alike the page: so a browser opening an
  address, a preview's fetcher that takes anything (*/*), and one that takes nothing there
  is are all given the page; a stylesheet, an image or a PDF asked for as one is the file.
  A file of text is offered as text/plain too, whatever kind of text it is."
  [{:keys [accept source? type]}]
  (if source?
    :file
    (let [type   (when type (media-type type))
          rs     (ranges accept)
          offers (concat [[:page "text/html"]]
                         (when type [[:file type]])
                         (when (and type (str/starts-with? type "text/")) [[:file "text/plain"]])
                         [[:graph "application/json"]])
          scored (for [[form t] offers] [form (wanted rs t)])
          best   (reduce max 0.0 (map second scored))]
      (if (or (empty? rs) (zero? best))
        :page
        (some (fn [[form q]] (when (= q best) form)) scored)))))

(defn said
  "What `db` — the graph as the request may read it — says of `ref` -> {\"ref\" \"says\"
  {attribute [value …]} \"links\" {ref address}}, an entity as its ref; nil where it says
  nothing. \"links\" is the page's list of references (facts#f0fae971): each thing its text
  links to that this graph holds, with the address that opens it for this reader — under
  `base`, a share's (\"/s/<name>\"), or none."
  [db ref base]
  (when-let [e (when db (d/entid db [:node/ref (str ref)]))]
    (let [refs (set (for [[a m] (:schema db) :when (= :db.type/ref (:db/valueType m))] a))
          name-of (fn [a] (if (keyword? a) (subs (str a) 1) (str a)))
          value (fn [a v] (cond (refs a)     (:node/ref (d/entity db v))
                                (keyword? v) (name-of v)
                                :else        v))]
      {"ref"  (str ref)
       "says" (into (sorted-map)
                    (for [[a ds] (group-by :a (d/datoms db :eavt e))
                          :let [vs (sort-by str (remove nil? (map (fn [dt] (value a (:v dt))) ds)))]
                          :when (seq vs)]
                      [(name-of a) (vec vs)]))
       "links" (into (sorted-map)
                     (for [{v :v} (d/datoms db :eavt e :node/links-to)
                           :let [to (d/entity db v)]
                           :when (and (:node/ref to) (:node/exists to))]
                       [(:node/ref to) (str base (views/href (:node/ref to)))]))})))
