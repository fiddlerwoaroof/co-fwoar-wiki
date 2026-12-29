(ns nrepl.server "A browser takes no connections, so it has no nREPL server.")
(defn start-server [& _] (throw (UnsupportedOperationException. "no nREPL in a browser")))
