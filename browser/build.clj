(ns build
  "The program as a static site: wiki.server compiled to WebAssembly (GraalVM's Web Image),
  the pages that run it, and a knowledge base to start from.

    clojure -M:browser -m build OUT [KNOWLEDGE-BASE]

  needs GraalVM 25 (GRAALVM_HOME) and Binaryen's wasm-as on the PATH. OUT is what a static
  host serves, at any path. With no KNOWLEDGE-BASE it starts from what `wiki init` writes.
  See README.md."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File)
           (java.util.jar JarEntry JarFile JarOutputStream)
           (org.objectweb.asm ClassReader ClassVisitor ClassWriter MethodVisitor Opcodes)
           (org.objectweb.asm.commons ClassRemapper Remapper)))

(def ^:private host "wiki/browser/host/")

(def ^:private renamed
  "Classes of the JDK the program is given browser/java's in place of."
  (merge
   (into {} (for [c ["CountDownLatch" "LinkedBlockingQueue" "Executors"]] [(str "java/util/concurrent/" c) (str host c)]))
   (into {} (for [c ["FileChannel" "FileLock"]] [(str "java/nio/channels/" c) (str host c)]))
   {"java/nio/channels/spi/AbstractInterruptibleChannel" (str host "FileChannel") ; (whose close it is)
    "java/util/concurrent/locks/ReentrantLock" (str host "ReentrantLock")
    "java/io/RandomAccessFile" (str host "RandomAccessFile")
    "java/lang/ProcessBuilder" (str host "ProcessBuilder")
    "java/lang/ProcessHandle"  (str host "ProcessHandle")
    "javax/imageio/ImageIO"    (str host "ImageIO")}
   (into {} (for [c ["HttpClient" "HttpClient$Builder" "HttpRequest" "HttpRequest$Builder" "HttpRequest$BodyPublisher"
                     "HttpRequest$BodyPublishers" "HttpResponse" "HttpResponse$BodyHandler" "HttpResponse$BodyHandlers"]]
              [(str "java/net/http/" c) (str host c)]))))

(def ^:private calls
  "[method descriptor] -> [the class it is of (nil: any) and the static method called instead]."
  {["start" "()V"]     ["java/lang/Thread" "start" "(Ljava/lang/Thread;)V"]
   ["sleep" "(J)V"]    ["java/lang/Thread" "sleep" "(J)V"]
   ["ofVirtual" "()Ljava/lang/Thread$Builder$OfVirtual;"] ["java/lang/Thread" "ofVirtual" "()Ljava/lang/Thread$Builder$OfVirtual;"]
   ["wait" "()V"]      [nil "wait" "(Ljava/lang/Object;)V"]
   ["wait" "(J)V"]     [nil "wait" "(Ljava/lang/Object;J)V"]
   ["notify" "()V"]    [nil "notify" "(Ljava/lang/Object;)V"]
   ["notifyAll" "()V"] [nil "notifyAll" "(Ljava/lang/Object;)V"]})

(def ^:private exec-descriptor "([Ljava/lang/String;[Ljava/lang/String;Ljava/io/File;)Ljava/lang/Process;")

(def ^:private named
  "The JDK's classes the program looks up by a name written in it: the compiler is told of them."
  (atom (sorted-set)))

(defn- method
  "`begins?`: the method is a compiled Clojure function's body, where a thread that has
  gone on for long lets another have its turn (Host.breathe)."
  [^MethodVisitor out begins?]
  (let [host-class (str host "Host")
        constant   (volatile! nil)]
    (proxy [MethodVisitor] [Opcodes/ASM9 out]
      (visitCode []
        (.visitCode out)
        (when begins? (.visitMethodInsn out Opcodes/INVOKESTATIC host-class "breathe" "()V" false)))
      (visitLdcInsn [v] (vreset! constant v) (.visitLdcInsn out v))
      (visitInsn [op]
        (condp = op
          Opcodes/MONITORENTER (.visitMethodInsn out Opcodes/INVOKESTATIC host-class "enter" "(Ljava/lang/Object;)V" false)
          Opcodes/MONITOREXIT  (.visitMethodInsn out Opcodes/INVOKESTATIC host-class "exit" "(Ljava/lang/Object;)V" false)
          (.visitInsn out op)))
      (visitMethodInsn [op owner name desc itf]
        (when (and (#{"classForName" "forName"} name) (string? @constant) (re-find #"^javax?\." @constant))
          (swap! named conj (let [n (str/replace @constant "." "/")] (str/replace (get renamed n n) "/" "."))))
        (let [[of to to-desc] (calls [name desc])]
          (cond
            (and to (or (nil? of) (= of owner)))
            (.visitMethodInsn out Opcodes/INVOKESTATIC host-class to to-desc false)
            (and (= owner "java/lang/Runtime") (= name "exec") (= desc exec-descriptor))
            (.visitMethodInsn out Opcodes/INVOKESTATIC (str host "ProcessBuilder") "exec"
                              (str "(Ljava/lang/Runtime;" (subs desc 1)) false)
            :else (.visitMethodInsn out op owner name desc itf)))))))

(def ^:private remapper
  (proxy [Remapper] [Opcodes/ASM9] (map [n] (get renamed n n))))

(defn- redirected
  "A class file whose threads, monitors, locks, processes and HTTP calls are browser/java's."
  ^bytes [^bytes class-file]
  (let [in  (ClassReader. class-file)
        out (ClassWriter. in 0)
        f?  (contains? #{"clojure/lang/AFunction" "clojure/lang/RestFn"} (.getSuperName in))]
    (.accept in (proxy [ClassVisitor] [Opcodes/ASM9 (ClassRemapper. out remapper)]
                  (visitMethod [access name desc signature exceptions]
                    (let [m (.visitMethod (ClassRemapper. out remapper) access name desc signature exceptions)]
                      (if (and (= "clojure/lang/Reflector" (.getClassName in)) (= "canAccess" name))
                        ;; (it asks the JDK whether its caller may call a method, and there are
                        ;; no callers to be asked for here: yes, as Clojure says on JDK 8)
                        (do (doto m .visitCode (.visitInsn Opcodes/ICONST_1) (.visitInsn Opcodes/IRETURN) (.visitMaxs 1 2) .visitEnd) nil)
                        (method m (and f? (contains? #{"invoke" "invokeStatic" "doInvoke"} name)))))))
             0)
    (.toByteArray out)))

(defn- redirect-all!
  "Every compiled class of `dir`, and of the jars that hold compiled Clojure, into `jar`."
  [^File dir jars ^File jar]
  (with-open [out (JarOutputStream. (io/output-stream jar))]
    (let [seen (volatile! #{})
          put! (fn [^String name ^bytes bs]
                 (when-not (@seen name)
                   (vswap! seen conj name)
                   (.putNextEntry out (JarEntry. name))
                   (.write out (redirected bs))
                   (.closeEntry out)))]
      (doseq [^File f (file-seq dir) :when (str/ends-with? (.getName f) ".class")]
        (put! (str (.relativize (.toURI dir) (.toURI f))) (java.nio.file.Files/readAllBytes (.toPath f))))
      (doseq [j jars]
        (with-open [in (JarFile. (io/file j))]
          (let [es (filter #(and (str/ends-with? (.getName ^JarEntry %) ".class") (not (str/includes? (.getName ^JarEntry %) "module-info")))
                           (enumeration-seq (.entries in)))]
            (when (some #(str/ends-with? (.getName ^JarEntry %) "__init.class") es)
              (doseq [^JarEntry e es] (put! (.getName e) (.readAllBytes (.getInputStream in e)))))))))))

(def ^:private at-build-time
  "Libraries whose classes are initialized while the image is built, beside every compiled
  Clojure namespace: what a namespace holds as it is loaded is made of them."
  ["org.commonmark" "org.nibor.autolink" "io.opentelemetry"])

(defn- command! [opts & command]
  (println "$" (str/join " " (map #(if (> (count %) 120) (str (subs % 0 120) "…") %) command)))
  (let [p (.start (doto (ProcessBuilder. ^java.util.List (vec command)) (.inheritIO) (.directory (io/file (:dir opts ".")))))]
    (when-not (zero? (.waitFor p)) (throw (ex-info (str (first command) " failed") {})))))

(defn- classpath [] (mapv #(.getAbsolutePath (io/file %)) (str/split (System/getProperty "java.class.path") (re-pattern File/pathSeparator))))

(defn- wasm! [^File target]
  (let [graal (or (System/getenv "GRAALVM_HOME") (throw (ex-info "GRAALVM_HOME names no GraalVM 25" {})))
        cp    (classpath)
        java  (io/file target "java")
        aot   (io/file target "classes")
        app   (io/file target "app.jar")]
    (command! {:dir "."} "rm" "-rf" (str java) (str aot))
    (.mkdirs java) (.mkdirs aot)
    (apply command! {} (str graal "/bin/javac") "-proc:none" "--add-modules" "org.graalvm.webimage.api" "-cp" (str/join File/pathSeparator cp) "-d" (str java)
           (map str (filter #(str/ends-with? (str %) ".java") (file-seq (io/file "browser/java")))))
    (let [cp (into [(str java) (str aot)] cp)]
      (command! {} (str graal "/bin/java") "-Xmx4g" "-cp" (str/join File/pathSeparator cp) "clojure.main" "-e"
            (str "(binding [*compile-path* " (pr-str (str aot)) "] (compile 'wiki.browser))"))
      (redirect-all! aot (filter #(str/ends-with? % ".jar") cp) app)
      (let [f (io/file target "config" "reflect-config.json")]
        (io/make-parents f)
        (spit f (json/write-str (for [n @named] {:name n}))))
      (command! {} (str graal "/bin/native-image") "--tool:svm-wasm" "-J-Xmx10g"
            "--features=clj_easy.graal_build_time.InitClojureClasses"
            (str "--initialize-at-build-time=" (str/join "," at-build-time))
            "-H:+UnlockExperimentalVMOptions"
            (str "-H:ConfigurationFileDirectories=" (.getAbsolutePath (io/file "browser/config")) "," (.getAbsolutePath (io/file target "config")))
            "-cp" (str/join File/pathSeparator (into [(str app) (str java)] (remove #{(str java) (str aot)}) cp))
            "-o" (str (io/file target "wiki")) "wiki.browser"))))

(defn- copy! [from ^File to]
  (io/make-parents to)
  (with-open [in (io/input-stream from)] (io/copy in to)))

(defn- latin1 "A file's bytes, a character each." [^File f]
  (String. (java.nio.file.Files/readAllBytes (.toPath f)) "ISO-8859-1"))

(defn- knowledge-base!
  "The files of the knowledge base at `dir` as the site starts with them (what git ignores
  as a secret, and git itself, left out) -> {path text}."
  [^File dir]
  (into (sorted-map)
        (for [^File f (file-seq dir) :when (.isFile f)
              :let [path (str (.relativize (.toURI dir) (.toURI f)))]
              :when (not (re-find #"^\.git/|^\.wiki-|^\.env|^\.nrepl-port|^\.cpcache/|^bin/" path))]
          [path (latin1 f)])))

(defn- site! [^File target ^File out kb]
  (let [graal (System/getenv "GRAALVM_HOME")
        kb    (or (some-> kb io/file)
                  ;; (a new one each time: what `wiki init` writes changes with the program)
                  (let [dir (.toFile (java.nio.file.Files/createTempDirectory (.toPath target) "kb" (make-array java.nio.file.attribute.FileAttribute 0)))]
                    (command! {:dir dir} (str graal "/bin/java") "-cp" (str/join File/pathSeparator (classpath)) "clojure.main"
                              "-m" "wiki.main" "build-index")
                    dir))]
    (doseq [^File f (.listFiles (io/file "browser/site"))] (copy! f (io/file out (.getName f))))
    (copy! (io/file target "wiki.js") (io/file out "wiki.js"))
    (copy! (io/file target "wiki.js.wasm") (io/file out "wiki.wasm"))
    (doseq [^File f (file-seq (io/file "resources/viewer"))
            :let [path (str (.relativize (.toURI (io/file "resources/viewer")) (.toURI f)))]
            :when (and (.isFile f) (re-find #"^(ui\.js|vendor/)" path))]
      (copy! f (io/file out "viewer" path)))
    (spit (io/file out "kb.json")
          (json/write-str (merge {"models.json" (latin1 (io/file "browser/models.json"))} (knowledge-base! kb))))
    (println "the site is" (str out) "—" (quot (reduce + (map #(.length ^File %) (file-seq out))) 1000000) "MB")))

(defn -main [out & [kb]]
  (let [target (doto (io/file "target/browser") .mkdirs)]
    (when-not (= "site" (System/getenv "ONLY")) (wasm! target))
    (site! target (io/file out) kb))
  (shutdown-agents))
