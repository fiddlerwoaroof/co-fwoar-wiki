(ns wiki.ui.upload
  "Files a :files gadget holds, filed for ingest — what the ingest page's upload box
  does (the effect upload-files, wiki.ui.shell) and what the run-task page does with a
  file attached in place (the effect run-task, wiki.ui.task-run): each file is sent
  (POST /api/ingest-file), then the batch is filed in raw/ under the name given, with
  the note, committed and queued (POST /api/ingest). Both need the `ingest` operation;
  the server refuses them otherwise."
  (:require [co.fwoar.moldable.dom :as dom :refer [enc]]))

(defn file!
  "Send `files` ([File ...]) for ingest and file them as one upload, named `name`
  (else their own), with `note`; `say` (fn [text]) is told how far it has got -> a
  promise of the request filed (wiki.ingest/file!'s: its \"id\", \"paths\" ...),
  rejected with what could not be done. With `model` (the upload box's picker) the
  server begins the upload's ingest at once, up to its plan's approval, and the answer
  says the run (\"run\": {id} or {error}); without one it waits in the queue (the
  run-task page begins its own run on it)."
  [files {:keys [name note say model] :or {say (fn [_])}}]
  (let [batch (apply str (repeatedly 16 #(.toString (rand-int 16) 16)))]
    (-> (reduce (fn [sent file]
                  (.then sent
                         (fn [_]
                           (say (str "uploading " (.-name file) "…"))
                           (dom/fetch-json (str "/api/ingest-file?batch=" batch
                                                "&file=" (enc (.-name file)))
                                           {:method "POST" :body file}))))
                (js/Promise.resolve nil) files)
        (.then (fn [_]
                 (say "filing…")
                 (dom/post-json "/api/ingest" (cond-> {:batch batch :name (str name) :note (str note)}
                                                (seq model) (assoc :model model))))))))
