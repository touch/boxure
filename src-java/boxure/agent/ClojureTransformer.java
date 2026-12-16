package boxure.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/**
 * Replaces the Clojure methods that read the process-global namespace table
 * and the process-global in-memory class cache. The new bodies are straight
 * calls into {@link Runtime}, so partial isolation stays out of Clojure's sources.
 */
public final class ClojureTransformer implements ClassFileTransformer, Opcodes {

    private static final String NAMESPACE = "clojure/lang/Namespace";
    private static final String LOADER = "clojure/lang/DynamicClassLoader";
    private static final String RUNTIME = "boxure/agent/Runtime";
    private static final String SYMBOL = "clojure/lang/Symbol";
    private static final String NS_TYPE = "clojure/lang/Namespace";

    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (!NAMESPACE.equals(className) && !LOADER.equals(className)) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            Rewriter rewriter = new Rewriter(writer, className);
            reader.accept(rewriter, 0);
            int expected = NAMESPACE.equals(className) ? 4 : 4;
            if (rewriter.replaced != expected) {
                throw new IllegalStateException(className + ": rewrote " + rewriter.replaced
                        + " methods, expected " + expected
                        + ". This Clojure build does not match the methods the Boxure agent knows.");
            }
            return writer.toByteArray();
        } catch (RuntimeException e) {
            e.printStackTrace();
            throw e;
        }
    }

    private static final class Rewriter extends ClassVisitor {
        private final String className;
        private int replaced;

        Rewriter(ClassVisitor visitor, String className) {
            super(ASM9, visitor);
            this.className = className;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                         String[] exceptions) {
            if (NAMESPACE.equals(className) && isNamespaceTarget(name, descriptor)) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                emitNamespace(mv, name);
                replaced++;
                return null;
            }
            if (LOADER.equals(className) && isLoaderTarget(name, descriptor)) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                emitLoader(mv, name);
                replaced++;
                return null;
            }
            return super.visitMethod(access, name, descriptor, signature, exceptions);
        }
    }

    private static boolean isNamespaceTarget(String name, String descriptor) {
        if ("all".equals(name) && "()Lclojure/lang/ISeq;".equals(descriptor)) {
            return true;
        }
        return ("find".equals(name) || "findOrCreate".equals(name) || "remove".equals(name))
                && "(Lclojure/lang/Symbol;)Lclojure/lang/Namespace;".equals(descriptor);
    }

    private static boolean isLoaderTarget(String name, String descriptor) {
        if ("defineClass".equals(name)
                && "(Ljava/lang/String;[BLjava/lang/Object;)Ljava/lang/Class;".equals(descriptor)) {
            return true;
        }
        if ("findInMemoryClass".equals(name) && "(Ljava/lang/String;)Ljava/lang/Class;".equals(descriptor)) {
            return true;
        }
        if ("findClass".equals(name) && "(Ljava/lang/String;)Ljava/lang/Class;".equals(descriptor)) {
            return true;
        }
        return "loadClass".equals(name) && "(Ljava/lang/String;Z)Ljava/lang/Class;".equals(descriptor);
    }

    private static void emitNamespace(MethodVisitor mv, String name) {
        mv.visitCode();
        if ("all".equals(name)) {
            mv.visitMethodInsn(INVOKESTATIC, RUNTIME, "allNamespaces", "()Lclojure/lang/ISeq;", false);
            mv.visitInsn(ARETURN);
        } else {
            String method = "find".equals(name) ? "findNamespace"
                    : "findOrCreate".equals(name) ? "findOrCreateNamespace"
                    : "removeNamespace";
            mv.visitVarInsn(ALOAD, 0);
            mv.visitMethodInsn(INVOKESTATIC, RUNTIME, method,
                    "(L" + SYMBOL + ";)L" + NS_TYPE + ";", false);
            mv.visitInsn(ARETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitLoader(MethodVisitor mv, String name) {
        mv.visitCode();
        if ("defineClass".equals(name)) {
            emitDefineClass(mv);
        } else if ("findInMemoryClass".equals(name)) {
            emitFindInMemoryClass(mv);
        } else if ("findClass".equals(name)) {
            emitFindClass(mv);
        } else {
            emitLoadClass(mv);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitDefineClass(MethodVisitor mv) {
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitInsn(ARRAYLENGTH);
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/ClassLoader", "defineClass",
                "(Ljava/lang/String;[BII)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 4);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitMethodInsn(INVOKESTATIC, RUNTIME, "registerInMemoryClass",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;)V", false);
        mv.visitVarInsn(ALOAD, 4);
        mv.visitInsn(ARETURN);
    }

    private static void emitFindInMemoryClass(MethodVisitor mv) {
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Thread", "currentThread",
                "()Ljava/lang/Thread;", false);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Thread", "getContextClassLoader",
                "()Ljava/lang/ClassLoader;", false);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitMethodInsn(INVOKESTATIC, RUNTIME, "findInMemoryClass",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitInsn(ARETURN);
    }

    private static void emitFindClass(MethodVisitor mv) {
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESTATIC, RUNTIME, "findInMemoryClass",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 2);
        mv.visitVarInsn(ALOAD, 2);
        Label miss = new Label();
        mv.visitJumpInsn(IFNULL, miss);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitInsn(ARETURN);
        mv.visitLabel(miss);
        mv.visitFrame(F_FULL, 3,
                new Object[]{LOADER, "java/lang/String", "java/lang/Class"}, 0, null);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESPECIAL, "java/net/URLClassLoader", "findClass",
                "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitInsn(ARETURN);
    }

    private static void emitLoadClass(MethodVisitor mv) {
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/ClassLoader", "findLoadedClass",
                "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 3);

        Label afterLoad = new Label();
        mv.visitVarInsn(ALOAD, 3);
        mv.visitJumpInsn(IFNONNULL, afterLoad);

        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitMethodInsn(INVOKESTATIC, RUNTIME, "findInMemoryClass",
                "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 3);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitJumpInsn(IFNONNULL, afterLoad);

        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitInsn(ICONST_0);
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/ClassLoader", "loadClass",
                "(Ljava/lang/String;Z)Ljava/lang/Class;", false);
        mv.visitVarInsn(ASTORE, 3);

        mv.visitLabel(afterLoad);
        Object[] locals = new Object[]{LOADER, "java/lang/String", INTEGER, "java/lang/Class"};
        mv.visitFrame(F_FULL, 4, locals, 0, null);

        Label done = new Label();
        mv.visitVarInsn(ILOAD, 2);
        mv.visitJumpInsn(IFEQ, done);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/ClassLoader", "resolveClass",
                "(Ljava/lang/Class;)V", false);

        mv.visitLabel(done);
        mv.visitFrame(F_FULL, 4, locals, 0, null);
        mv.visitVarInsn(ALOAD, 3);
        mv.visitInsn(ARETURN);
    }
}
