(ns build
  (:refer-clojure :exclude [test])
  (:require [clojure.tools.build.api :as b]
            [deps-deploy.deps-deploy :as dd]))

(def lib 'boxure/boxure)
(def version "1.12.6-SNAPSHOT")
(def class-dir "target/classes")
(def jar-file (format "target/%s-%s.jar" (name lib) version))

(def basis (delay (b/create-basis {:project "deps.edn"})))

(def agent-manifest
  {"Premain-Class" "boxure.agent.BoxureAgent"
   "Agent-Class" "boxure.agent.BoxureAgent"
   "Can-Redefine-Classes" "true"
   "Can-Retransform-Classes" "true"})

(def reposilite-id "reposilite.onlinetouch.eu")

(defn clean [_]
  (b/delete {:path "target"}))

(defn compile-java [_]
  (b/javac {:src-dirs ["src-java"]
            :class-dir class-dir
            :basis @basis
            :javac-opts ["-source" "8" "-target" "8"]}))

(defn jar [_]
  (compile-java nil)
  (b/write-pom {:class-dir class-dir
                :lib lib
                :version version
                :basis @basis
                :src-dirs ["src"]})
  (b/copy-dir {:src-dirs ["src"]
               :target-dir class-dir})
  (b/jar {:class-dir class-dir
          :jar-file jar-file
          :manifest agent-manifest})
  (println "Wrote" jar-file))

(defn test
  "Compile the Java sources, then run clojure.test.
  Pass :ns to limit the run, for example :ns boxure.agent-test."
  [{:keys [ns]}]
  (compile-java nil)
  (let [test-basis (b/create-basis {:aliases [:test]})
        main-args (into ["-m" "cognitect.test-runner"]
                        (when ns ["-n" (str ns)]))
        cmd (b/java-command
             {:basis test-basis
              :main 'clojure.main
              :main-args main-args
              :java-opts ["-XX:+UseConcMarkSweepGC"
                          "-XX:+CMSClassUnloadingEnabled"
                          "-Dclojure.compiler.warn-on-reflection=true"]})
        {:keys [exit]} (b/process cmd)]
    (when-not (zero? exit)
      (throw (ex-info (str "Tests failed with exit code " exit) {:exit exit})))))

(defn deploy
  "Build the jar and publish it to Reposilite.
  deps-deploy reads the server password from ~/.m2/settings.xml when given
  the repository id. Its deploy function then ignores that result, so pass
  the resolved repository map."
  [_]
  (jar nil)
  (let [repository (:repository (@#'deps-deploy.deps-deploy/preprocess-options
                                 {:repository reposilite-id}))]
    (dd/deploy {:installer :remote
                :sign-releases? false
                :artifact jar-file
                :pom-file (b/pom-path {:lib lib :class-dir class-dir})
                :repository repository})))
