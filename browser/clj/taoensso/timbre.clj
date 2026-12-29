(ns taoensso.timbre "Logging in a page: a warning is printed to its console.")
(defn warn [& said] (binding [*out* *err*] (apply println "warning:" said)))
