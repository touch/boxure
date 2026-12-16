package boxure.agent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Installs {@link ClojureTransformer} on the running JVM.
 *
 * {@code -javaagent} works when this jar and ASM are both visible to the agent
 * class loader. From a normal application classpath, {@link #ensureInstalled()}
 * attaches a thin agent (JDK 8 {@code tools.jar}) and rewrites Clojure from the
 * application class loader, so the rewritten methods and Boxure share one
 * {@link Runtime}.
 */
public final class BoxureAgent {

    private static volatile Instrumentation instrumentation;
    private static volatile boolean installed;

    private BoxureAgent() {}

    public static void premain(String args, Instrumentation inst) {
        agentmain(args, inst);
    }

    public static void agentmain(String args, Instrumentation inst) {
        instrumentation = inst;
        try {
            Class.forName("boxure.agent.ClojureTransformer");
            Class.forName("org.objectweb.asm.ClassReader");
            install(inst);
        } catch (ClassNotFoundException ignored) {
            // Thin attach jar. The application class loader finishes installation.
        }
    }

    public static boolean installed() {
        return installed || "true".equals(System.getProperty("boxure.agent.installed"));
    }

    public static void ensureInstalled() {
        if (installed()) {
            return;
        }
        synchronized (BoxureAgent.class) {
            if (installed()) {
                return;
            }
            Instrumentation inst = resolveInstrumentation();
            if (inst == null) {
                attachThinAgent();
                inst = resolveInstrumentation();
            }
            if (inst == null) {
                throw new IllegalStateException(
                        "Boxure could not get an Instrumentation instance. "
                                + "Start the JVM with -javaagent:boxure.jar, or run on a JDK 8 that has lib/tools.jar.");
            }
            install(inst);
        }
    }

    private static void install(Instrumentation inst) {
        if (installed()) {
            return;
        }
        Class<?> namespaceClass = findLoaded(inst, "clojure.lang.Namespace");
        Class<?> loaderClass = findLoaded(inst, "clojure.lang.DynamicClassLoader");
        boolean clojureLoaded = namespaceClass != null && loaderClass != null;
        if (clojureLoaded) {
            Runtime.captureStockState(namespaceClass, loaderClass);
        }
        inst.addTransformer(new ClojureTransformer(), true);
        if (clojureLoaded) {
            try {
                inst.retransformClasses(namespaceClass, loaderClass);
            } catch (Exception e) {
                throw new IllegalStateException("Could not retransform Clojure for Boxure isolation", e);
            }
        }
        System.setProperty("boxure.agent.installed", "true");
        installed = true;
    }

    private static Instrumentation resolveInstrumentation() {
        if (instrumentation != null) {
            return instrumentation;
        }
        try {
            Class<?> agentClass = ClassLoader.getSystemClassLoader().loadClass("boxure.agent.BoxureAgent");
            if (agentClass == BoxureAgent.class) {
                return instrumentation;
            }
            Field field = agentClass.getDeclaredField("instrumentation");
            field.setAccessible(true);
            return (Instrumentation) field.get(null);
        } catch (ClassNotFoundException e) {
            return null;
        } catch (Exception e) {
            throw new IllegalStateException("Could not read the attached Boxure agent", e);
        }
    }

    private static Class<?> findLoaded(Instrumentation inst, String name) {
        for (Class<?> clazz : inst.getAllLoadedClasses()) {
            if (name.equals(clazz.getName())) {
                return clazz;
            }
        }
        return null;
    }

    private static void attachThinAgent() {
        File tools = toolsJar();
        if (tools == null) {
            throw new IllegalStateException(
                    "JDK attach API not found (no tools.jar). Restart with -javaagent pointing at the Boxure jar.");
        }
        File agentJar = thinAgentJar();
        String pid = ManagementFactory.getRuntimeMXBean().getName();
        int at = pid.indexOf('@');
        if (at > 0) {
            pid = pid.substring(0, at);
        }
        try {
            URLClassLoader toolsLoader = new URLClassLoader(new URL[]{tools.toURI().toURL()},
                    ClassLoader.getSystemClassLoader());
            Class<?> vmClass = Class.forName("com.sun.tools.attach.VirtualMachine", true, toolsLoader);
            Method attach = vmClass.getMethod("attach", String.class);
            Object vm = attach.invoke(null, pid);
            try {
                vmClass.getMethod("loadAgent", String.class).invoke(vm, agentJar.getAbsolutePath());
            } finally {
                vmClass.getMethod("detach").invoke(vm);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not self-attach the Boxure agent", e);
        }
    }

    private static File toolsJar() {
        String home = System.getProperty("java.home");
        File[] candidates = new File[]{
                new File(home, "lib/tools.jar"),
                new File(home, "../lib/tools.jar"),
                new File(home, "../Classes/classes.jar")
        };
        for (File candidate : candidates) {
            if (candidate.isFile()) {
                return candidate;
            }
        }
        return null;
    }

    private static File thinAgentJar() {
        String resource = "boxure/agent/BoxureAgent.class";
        InputStream in = BoxureAgent.class.getClassLoader().getResourceAsStream(resource);
        if (in == null) {
            throw new IllegalStateException("Could not find " + resource + " on the classpath");
        }
        try {
            Manifest manifest = new Manifest();
            Attributes attributes = manifest.getMainAttributes();
            attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
            attributes.put(new Attributes.Name("Premain-Class"), "boxure.agent.BoxureAgent");
            attributes.put(new Attributes.Name("Agent-Class"), "boxure.agent.BoxureAgent");
            attributes.put(new Attributes.Name("Can-Redefine-Classes"), "true");
            attributes.put(new Attributes.Name("Can-Retransform-Classes"), "true");

            File jar = File.createTempFile("boxure-agent", ".jar");
            jar.deleteOnExit();
            JarOutputStream out = new JarOutputStream(new FileOutputStream(jar), manifest);
            try {
                out.putNextEntry(new JarEntry(resource));
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.closeEntry();
            } finally {
                out.close();
                in.close();
            }
            return jar;
        } catch (Exception e) {
            throw new IllegalStateException("Could not write the thin Boxure agent jar", e);
        }
    }
}
