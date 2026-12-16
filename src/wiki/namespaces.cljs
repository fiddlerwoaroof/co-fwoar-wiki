(ns wiki.namespaces
  "The namespaces on a side that has no files (the viewer, the share edge mirror's
  Worker, the native core): whoever draws binds the list it was sent. wiki.refs works
  everything out from it; the JVM's wiki.namespaces (the .clj beside this) reads the
  list from the knowledge base.")

(def ^:dynamic *namespaces*
  "The namespace registry (namespaces.json, keywordized). Must be bound before a ref
  is resolved."
  nil)

(defn all
  "Every namespace record, in namespaces.json order."
  []
  (or *namespaces*
      (throw (ex-info "wiki.namespaces/*namespaces* is not bound: load namespaces.json before resolving refs" {}))))
