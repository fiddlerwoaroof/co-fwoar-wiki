(ns org.httpkit.server
  "http-kit's server as the program calls it, in a browser: there is no socket. `run-server`
  keeps the handler for wiki.browser to call, and a channel is the page's own.")

(defonce handler (atom nil))

(defn run-server [h _opts] (reset! handler h) (fn [& _] (reset! handler nil)))

(defn as-channel
  "The answer to `request` is written to its channel, which `on-open` is given."
  [request {:keys [on-open]}]
  (on-open (:async-channel request))
  {:body (:async-channel request)})

(defprotocol Channel
  (write! [ch data] "Send a head ({:status :headers}) or a piece of the body -> false where the reader has gone.")
  (end! [ch]))

(defn send! ([ch data] (write! ch data)) ([ch data _close?] (write! ch data)))
(defn close [ch] (end! ch) true)
