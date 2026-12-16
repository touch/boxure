package boxure;

import boxure.agent.BoxureAgent;
import boxure.agent.Runtime;
import clojure.lang.DynamicClassLoader;
import clojure.lang.RT;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.net.URL;
import java.util.regex.Pattern;

public class BoxureClassLoader extends DynamicClassLoader {

  public final static String ISOLATE =
    "clojure[./]lang[./]Agent.*"  // Separate Agent class, so its static pools are not the host's.

    // Clojure namespaces the box must load for itself. clojure.core stays shared.
    + "|clojure[./]main.*"
    + "|clojure[./]edn.*"
    + "|clojure[./]walk.*"
    + "|clojure[./]set.*"
    + "|clojure[./]tools.*"
    + "|clojure[./]data.*"
    + "|clojure[./]test.*"
    + "|clojure[./]template.*"
    + "|clojure[./]stacktrace.*"
    + "|clojure[./]pprint.*"
    + "|clojure[./]zip.*"
    + "|boxure[./]core.*"
    + "|leiningen[./]core.*"
    + "|cemerick[./]pomegranate.*"
    + "|dynapath.*"
    + "|useful.*"
    + "|classlojure[./]core.*"
    + "|pedantic.*"
    + "|compile__stub.*"
    // The host REPL already has a user namespace. Each box gets its own.
    + "|user([.$/_].*)?"
    ;

  private final boolean logging;
  private final Pattern isolatePattern;

  public BoxureClassLoader(final URL[] urls, final ClassLoader parent, final String userIsolate,
                           final boolean logging) {
    super(parent);
    if (urls != null) {
      for (URL url : urls) {
        addURL(url);
      }
    }
    this.logging = logging;
    this.isolatePattern = compileIsolate(userIsolate);
    addRuntimeClojure();
    BoxureAgent.ensureInstalled();
    Runtime.register(this, isolatePattern);
  }

  /**
   * Isolated names such as clojure.main are loaded by this loader only.
   * The boxed project often does not ship its own Clojure, so the jar that
   * defined the host runtime has to be on this classpath too. The classes
   * are still defined here, not reused from the host loader.
   */
  private void addRuntimeClojure() {
    java.security.ProtectionDomain domain = clojure.lang.RT.class.getProtectionDomain();
    if (domain == null || domain.getCodeSource() == null) {
      return;
    }
    URL location = domain.getCodeSource().getLocation();
    if (location == null) {
      return;
    }
    for (URL existing : getURLs()) {
      if (existing.sameFile(location)) {
        return;
      }
    }
    addURL(location);
  }

  private static Pattern compileIsolate(String userIsolate) {
    String pattern = ISOLATE;
    if (userIsolate != null && userIsolate.length() > 0) {
      pattern = pattern + "|" + userIsolate;
    }
    return Pattern.compile(pattern);
  }

  private boolean isolated(String name) {
    return isolatePattern.matcher(name).matches();
  }

  /**
   * 1. Return a class this loader, or this box's in-memory cache, already has.
   * 2. Isolated names are loaded from this loader only.
   * 3. Everything else is parent-first. A shared __init class is initialized
   *    with its defining loader as the context class loader, so its namespace
   *    is registered on that loader's context (the host) and this box sees it
   *    by delegation.
   */
  protected Class<?> loadClass(final String name, final boolean resolve)
      throws ClassNotFoundException {

    Class<?> clazz = findLoadedClass(name);
    if (clazz == null) {
      clazz = Runtime.findInMemoryClass(this, name);
    }
    if (clazz != null) {
      if (logging) log("[Boxure returning already loaded class: " + name + "]");
      if (resolve) resolveClass(clazz);
      return clazz;
    }

    if (isolated(name)) {
      try {
        final Class<?> isoClazz = findClass(name);
        if (logging) log("[Boxure loading class " + name + " in isolation]");
        if (resolve) resolveClass(isoClazz);
        return isoClazz;
      } catch (ClassNotFoundException cnfe) {
        if (logging) log("[Boxure could not load class " + name + " in isolation]");
        throw cnfe;
      }
    }

    try {
      if (logging) log("[Boxure loading class " + name + " by normal classloading.]");
      final Class<?> delegated = super.loadClass(name, false);
      if (this != delegated.getClassLoader() && name.endsWith(RT.LOADER_SUFFIX)) {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(delegated.getClassLoader());
        if (logging) log("  [initializing " + name + " on its defining loader]");
        try {
          Class.forName(name, true, delegated.getClassLoader());
        } finally {
          Thread.currentThread().setContextClassLoader(previous);
        }
      }
      if (resolve) resolveClass(delegated);
      return delegated;
    } catch (ClassNotFoundException cnfe) {
      if (logging) log("[Boxure could not load " + name + " by normal classloading]");
      throw cnfe;
    }
  }

  public URL getResource(String name) {
    if (isolated(name)) {
      final URL resource = findResource(name);
      if (logging) log("[Boxure loading resource " + name + " in isolation]");
      return resource;
    }
    if (logging) log("[Boxure loading resource " + name + " checking parent first]");
    return super.getResource(name);
  }

  public void close() throws java.io.IOException {
    Runtime.unregister(this);
    super.close();
  }

  private void log(final String msg) {
    if (logging) {
      try {
        System.out.println(msg);
      } catch (Exception e) {
        System.out.println(e.getMessage());
        e.printStackTrace();
        System.out.println(msg);
      }
    }
  }


  /** ThreadLocal clearing. **/

  private static Field threadLocalsField = null;
  private static Class threadLocalMapClass = null;
  private static Field tableField = null;
  private static Field referentField = null;
  private static Field entryField = null;

  static {
    try {
      threadLocalsField = Thread.class.getDeclaredField("threadLocals");
      threadLocalsField.setAccessible(true);
      threadLocalMapClass = Class.forName("java.lang.ThreadLocal$ThreadLocalMap");
      tableField = threadLocalMapClass.getDeclaredField("table");
      tableField.setAccessible(true);
      referentField = Reference.class.getDeclaredField("referent");
      referentField.setAccessible(true);
    } catch (Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  public static void gc() {
    Object obj = new Object();
    WeakReference ref = new WeakReference<Object>(obj);
    //noinspection UnusedAssignment
    obj = null;
    while(ref.get() != null) {
      System.gc();
    }
  }

  public static void cleanThreadLocals() {
    cleanThreadLocals(Thread.currentThread());
  }

  public static void cleanThreadLocals(Thread thread) {
    try {
      Object threadLocalTable = threadLocalsField.get(thread);

      if (threadLocalTable != null) {
        Object table = tableField.get(threadLocalTable);

        for (int i = 0; i < Array.getLength(table); i++) {
          Reference entry = (Reference) Array.get(table, i);
          if (entry != null) {
            ThreadLocal threadLocal = (ThreadLocal) referentField.get(entry);
            if (threadLocal != null) threadLocal.remove();

            if (entryField == null) {
              entryField = entry.getClass().getDeclaredField("value");
              entryField.setAccessible(true);
            }
            entry.clear();
            entryField.set(entry, null);
          }
        }
      }
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
