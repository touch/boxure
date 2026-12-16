package boxure.agent;

import clojure.lang.ISeq;
import clojure.lang.Namespace;
import clojure.lang.RT;
import clojure.lang.Symbol;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.SoftReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Per-classloader view of Clojure's namespace table and in-memory class cache.
 * Stock Clojure keeps both in static fields. The agent rewrites the methods
 * that touch those fields so they call here instead.
 *
 * A box context delegates to its parent for names that are not isolated, and
 * keeps isolated names to itself. The root context is the host.
 */
public final class Runtime {

    public static final class Context {
        final Context parent;
        final ClassLoader owner;
        final Pattern isolate;
        final ConcurrentHashMap<Symbol, Namespace> namespaces = new ConcurrentHashMap<Symbol, Namespace>();
        final ConcurrentHashMap<String, Reference<Class<?>>> classCache =
                new ConcurrentHashMap<String, Reference<Class<?>>>();
        final ReferenceQueue<Class<?>> classCacheQueue = new ReferenceQueue<Class<?>>();

        Context(Context parent, ClassLoader owner, Pattern isolate) {
            this.parent = parent;
            this.owner = owner;
            this.isolate = isolate;
        }

        boolean isolates(Symbol name) {
            return isolate != null && isolate.matcher(namespaceName(name)).matches();
        }
    }

    public static final Context ROOT = new Context(null, null, null);

    private static final ConcurrentHashMap<ClassLoader, Context> byLoader =
            new ConcurrentHashMap<ClassLoader, Context>();

    private static volatile boolean stockCaptured;
    private static Constructor<Namespace> namespaceConstructor;

    private Runtime() {}

    public static boolean stockCaptured() {
        return stockCaptured;
    }

    public static Context register(ClassLoader loader, Pattern isolate) {
        if (loader == null) {
            throw new IllegalArgumentException("loader is null");
        }
        Context context = new Context(ROOT, loader, isolate);
        byLoader.put(loader, context);
        return context;
    }

    public static void unregister(ClassLoader loader) {
        Context context = byLoader.remove(loader);
        if (context != null) {
            context.namespaces.clear();
            context.classCache.clear();
        }
    }

    public static Context contextOf(ClassLoader start) {
        for (ClassLoader loader = start; loader != null; loader = loader.getParent()) {
            Context found = byLoader.get(loader);
            if (found != null) {
                return found;
            }
        }
        return ROOT;
    }

    public static Context current() {
        return contextOf(Thread.currentThread().getContextClassLoader());
    }

    /**
     * Copy the host's already-initialized namespace table and class cache into
     * {@link #ROOT}. Call this before retransforming Clojure, while those static
     * fields are still the live ones.
     */
    @SuppressWarnings("unchecked")
    public static synchronized void captureStockState(Class<?> namespaceClass, Class<?> loaderClass) {
        if (stockCaptured) {
            return;
        }
        if (namespaceClass == null || loaderClass == null) {
            throw new IllegalStateException("Clojure is not loaded yet");
        }
        try {
            Field namespaces = namespaceClass.getDeclaredField("namespaces");
            namespaces.setAccessible(true);
            Map<Symbol, Namespace> stockNamespaces =
                    (Map<Symbol, Namespace>) namespaces.get(null);
            ROOT.namespaces.putAll(stockNamespaces);

            Field classCache = loaderClass.getDeclaredField("classCache");
            classCache.setAccessible(true);
            Map<String, Reference<Class<?>>> stockCache =
                    (Map<String, Reference<Class<?>>>) classCache.get(null);
            if (stockCache != null) {
                ROOT.classCache.putAll(stockCache);
            }
            stockCaptured = true;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Could not capture Clojure runtime state before installing the Boxure agent", e);
        }
    }

    public static Namespace findNamespace(Symbol name) {
        if (name == null) {
            return null;
        }
        if (isClojureCore(name)) {
            return RT.CLOJURE_NS;
        }
        for (Context context = current(); context != null; context = context.parent) {
            Namespace found = context.namespaces.get(name);
            if (found != null) {
                return found;
            }
            if (context.isolates(name)) {
                return null;
            }
        }
        return null;
    }

    public static Namespace findOrCreateNamespace(Symbol name) {
        Namespace found = findNamespace(name);
        if (found != null) {
            return found;
        }
        Context context = current();
        Namespace created = newNamespace(name);
        Namespace raced = context.namespaces.putIfAbsent(name, created);
        return raced == null ? created : raced;
    }

    public static Namespace removeNamespace(Symbol name) {
        if (name != null && isClojureCore(name)) {
            throw new IllegalArgumentException("Cannot remove clojure namespace");
        }
        if (name == null) {
            return null;
        }
        return current().namespaces.remove(name);
    }

    public static ISeq allNamespaces() {
        List<Context> chain = new ArrayList<Context>();
        for (Context context = current(); context != null; context = context.parent) {
            chain.add(context);
        }
        LinkedHashMap<Symbol, Namespace> all = new LinkedHashMap<Symbol, Namespace>();
        for (int i = chain.size() - 1; i >= 0; i--) {
            all.putAll(chain.get(i).namespaces);
        }
        if (RT.CLOJURE_NS != null) {
            all.put(RT.CLOJURE_NS.name, RT.CLOJURE_NS);
        }
        return RT.seq(all.values());
    }

    public static Class<?> findInMemoryClass(ClassLoader loader, String name) {
        if (name == null) {
            return null;
        }
        Context context = loader == null ? ROOT : contextOf(loader);
        drain(context);
        Reference<Class<?>> reference = context.classCache.get(name);
        if (reference == null) {
            return null;
        }
        Class<?> clazz = reference.get();
        if (clazz == null) {
            context.classCache.remove(name, reference);
        }
        return clazz;
    }

    public static void registerInMemoryClass(ClassLoader loader, String name, Class<?> clazz) {
        Context context = loader == null ? ROOT : contextOf(loader);
        drain(context);
        context.classCache.put(name, new SoftReference<Class<?>>(clazz, context.classCacheQueue));
    }

    private static boolean isClojureCore(Symbol name) {
        return RT.CLOJURE_NS != null && name.equals(RT.CLOJURE_NS.name);
    }

    private static String namespaceName(Symbol name) {
        String ns = name.getNamespace();
        if (ns == null || ns.length() == 0) {
            return name.getName();
        }
        return ns + "." + name.getName();
    }

    private static Namespace newNamespace(Symbol name) {
        try {
            if (namespaceConstructor == null) {
                Constructor<Namespace> ctor = Namespace.class.getDeclaredConstructor(Symbol.class);
                ctor.setAccessible(true);
                namespaceConstructor = ctor;
            }
            return namespaceConstructor.newInstance(name);
        } catch (Exception e) {
            throw new IllegalStateException("Could not create namespace " + name, e);
        }
    }

    private static void drain(Context context) {
        if (context.classCacheQueue.poll() == null) {
            return;
        }
        while (context.classCacheQueue.poll() != null) {
            // discard
        }
        for (Map.Entry<String, Reference<Class<?>>> entry : context.classCache.entrySet()) {
            Reference<Class<?>> value = entry.getValue();
            if (value != null && value.get() == null) {
                context.classCache.remove(entry.getKey(), value);
            }
        }
    }
}
