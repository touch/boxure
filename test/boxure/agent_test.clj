;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.

(ns boxure.agent-test
  (:require [clojure.test :refer :all])
  (:import [boxure BoxureClassLoader]
           [boxure.agent BoxureAgent]
           [clojure.lang DynamicClassLoader Namespace RT Symbol]
           [java.lang.reflect Method]
           [java.net URL URLClassLoader]))

(defn- ns-names [namespaces]
  (set (map (fn [^Namespace namespace] (str (.name namespace))) namespaces)))

(defn- in-memory-class [loader class-name]
  (let [^Method method (.getDeclaredMethod DynamicClassLoader "findInMemoryClass"
                                           (into-array Class [String]))]
    (.setAccessible method true)
    (.invoke method nil (into-array Object [class-name]))))

(deftest partial-isolation
  (BoxureAgent/ensureInstalled)
  (is (BoxureAgent/installed))
  (is (contains? (ns-names (Namespace/all)) "clojure.test")
      "installing the agent must keep the host namespaces")

  (let [thread (Thread/currentThread)
        original (.getContextClassLoader thread)
        parent (.getClassLoader RT)
        empty-urls (make-array URL 0)
        box (URLClassLoader. empty-urls parent)
        other (URLClassLoader. empty-urls parent)
        child (DynamicClassLoader. box)
        isolated-sym (Symbol/intern "boxure.agent.isolated")
        shared-sym (Symbol/intern "boxure.agent.shared")]
    (boxure.agent.Runtime/register box (re-pattern "boxure\\.agent\\.isolated"))
    (boxure.agent.Runtime/register other (re-pattern "boxure\\.agent\\.isolated"))
    (try
      (let [shared (Namespace/findOrCreate shared-sym)]
        (.setContextClassLoader thread box)
        (is (identical? shared (Namespace/find shared-sym))
            "a namespace created on the host is visible inside the box")
        (is (identical? RT/CLOJURE_NS (Namespace/find (Symbol/intern "clojure.core"))))

        (let [isolated (Namespace/findOrCreate isolated-sym)]
          (.bindRoot (.intern ^Namespace isolated (Symbol/intern "marker")) :box)
          (is (contains? (ns-names (Namespace/all)) "boxure.agent.isolated"))
          (is (contains? (ns-names (Namespace/all)) "clojure.core"))

          (.setContextClassLoader thread other)
          (is (nil? (Namespace/find isolated-sym))
              "an isolated namespace stays in the box that created it")
          (is (not (contains? (ns-names (Namespace/all)) "boxure.agent.isolated")))
          (let [other-isolated (Namespace/findOrCreate isolated-sym)]
            (is (not (identical? isolated other-isolated)))
            (is (nil? (.findInternedVar other-isolated (Symbol/intern "marker")))))

          (.setContextClassLoader thread original)
          (is (nil? (Namespace/find isolated-sym))
              "the host does not see a namespace created inside a box")))

      (boxure.agent.Runtime/registerInMemoryClass child "boxure.agent.Fake" String)
      (.setContextClassLoader thread child)
      (is (identical? String (in-memory-class child "boxure.agent.Fake"))
          "DynamicClassLoader.findInMemoryClass reads the box cache")
      (.setContextClassLoader thread other)
      (is (nil? (in-memory-class other "boxure.agent.Fake"))
          "another box does not see classes defined in this one")
      (finally
        (.setContextClassLoader thread original)
        (boxure.agent.Runtime/unregister box)
        (boxure.agent.Runtime/unregister other)
        (Namespace/remove shared-sym)
        (Namespace/remove isolated-sym)))))

(deftest box-classloader-uses-parent-for-shared-classes
  (BoxureAgent/ensureInstalled)
  (let [parent (.getClassLoader RT)
        loader (BoxureClassLoader. (make-array URL 0) parent "" false)]
    (try
      (is (identical? clojure.lang.RT (.loadClass loader "clojure.lang.RT")))
      (let [main (.loadClass loader "clojure.main")]
        (is (not (identical? clojure.main main))
            "clojure.main is defined by the box, from the runtime jar")
        (is (identical? loader (.getClassLoader main))))
      (finally
        (.close loader)))))
