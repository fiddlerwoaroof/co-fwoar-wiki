(ns wiki.log
  "The program's logging, in one place: Telemere's. Datahike (0.8) logs through trove,
  whose default is the console: it is sent to Telemere. The wiki's own namespaces that
  log with timbre do so through Telemere's appender, which is timbre's only one. The Java
  libraries (the parsers) log through slf4j, or log4j sent to it, whose provider is
  Telemere's (com.taoensso/telemere-slf4j); they say a great deal nobody here wants, so
  of theirs only errors are said. So what
  prints, and how, is Telemere's to say, and a level set there (`quietly`) holds for all
  of it.

  `route!` is called at an entry point (wiki.main/-main, dev/user.clj, a test runner),
  never when a namespace loads."
  (:require [taoensso.telemere :as tel]
            [taoensso.telemere.timbre :as tel-timbre]
            [taoensso.timbre :as timbre]
            [taoensso.trove :as trove]
            [taoensso.trove.telemere :as trove-telemere]))

(defn route!
  "Send trove's and timbre's logging to Telemere, and have Telemere say what is at
  `level` or above (default :info)."
  ([] (route! :info))
  ([level]
   (trove/set-log-fn! (trove-telemere/get-log-fn))
   ;; (timbre passes everything on: the level is Telemere's)
   (timbre/set-config! (assoc timbre/default-config
                              :min-level :trace
                              :appenders {:telemere (tel-timbre/timbre->telemere-appender)}))
   (tel/set-min-level! level)
   ;; (slf4j's signals, whatever the logger: only errors, or the level asked if higher)
   (tel/set-min-level! :slf4j "*" (if (#{:fatal :report} level) level :error))
   nil))

(defmacro quietly
  "Run `body` saying only what is at `level` or above (a store's libraries say every
  write at :debug)."
  [level & body]
  `(tel/with-min-level ~level ~@body))
