package org.lwjgl.dragon.cursor;

import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.matcher.ElementMatchers;

public class DragonCursorAgent {
    public static void premain(String args, Instrumentation inst) {
        try {
            // The agent runs from the bootstrap loader (CursorAgentLoader appends the jar via
            // appendToBootstrapClassLoaderSearch). On Java 9+ that makes classes loadable but NOT
            // visible as resources, so Advice.to(X.class) fails with "Could not locate class file"
            // and the whole GLFW transform aborts. The JVM also appends every -javaagent jar to the
            // system class path, so read the advice bytecode through the system loader instead.
            ClassFileLocator locator = new ClassFileLocator.Compound(
                ClassFileLocator.ForClassLoader.of(DragonCursorAgent.class.getClassLoader()),
                ClassFileLocator.ForClassLoader.ofSystemLoader());
            new AgentBuilder.Default()
                .with(AgentBuilder.Listener.StreamWriting.toSystemOut().withErrorsOnly())
                // Hook LWJGL 3 (1.13+)
                .type(ElementMatchers.named("org.lwjgl.glfw.GLFW"))
                .transform((builder, typeDescription, classLoader, module, protectionDomain) -> builder
                    .visit(Advice.to(GlfwCreateWindowAdvice.class, locator).on(ElementMatchers.named("glfwCreateWindow")))
                    .visit(Advice.to(GlfwShowWindowAdvice.class, locator).on(ElementMatchers.named("glfwShowWindow")))
                    .visit(Advice.to(GlfwPollEventsAdvice.class, locator).on(ElementMatchers.named("glfwPollEvents")))
                    .visit(Advice.to(GlfwSetCursorAdvice.class, locator).on(ElementMatchers.named("glfwSetCursor")))
                    .visit(Advice.to(GlfwCreateStandardCursorAdvice.class, locator).on(ElementMatchers.named("glfwCreateStandardCursor")))
                    .visit(Advice.to(GlfwDestroyCursorAdvice.class, locator).on(ElementMatchers.named("glfwDestroyCursor")))
                )
                // Hook LWJGL 2 (1.12.2 and older) - Hook Mouse.create() instead of Display.create()
                .type(ElementMatchers.named("org.lwjgl.input.Mouse"))
                .transform((builder, typeDescription, classLoader, module, protectionDomain) -> builder
                    .visit(Advice.to(Lwjgl2MouseCreateAdvice.class, locator).on(ElementMatchers.named("create")))
                )
                .installOn(inst);
        } catch (Throwable t) { }
    }

    public static class Lwjgl2MouseCreateAdvice {
        @Advice.OnMethodExit
        public static void onExit() {
            if (System.getProperty("dragon.cursor.lwjgl2.initialized") != null) return;

            try {
                String path = System.getProperty("dragon.cursor.image");
                if (path != null) {
                    java.io.File file = new java.io.File(path);
                    if (file.exists()) {
                        byte[] bytes = new byte[(int)file.length()];
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
                            int offset = 0;
                            while (offset < bytes.length) {
                                int read = fis.read(bytes, offset, bytes.length - offset);
                                if (read < 0) break;
                                offset += read;
                            }
                        }

                        int size = 64;
                        try { size = Integer.parseInt(System.getProperty("dragon.cursor.size", "64")); } catch(Exception e) {}

                        if (bytes.length >= 4 * size * size) {
                            Class<?> bufferUtilsClass = Class.forName("org.lwjgl.BufferUtils");
                            java.nio.IntBuffer intBuffer = (java.nio.IntBuffer) bufferUtilsClass.getMethod("createIntBuffer", int.class).invoke(null, bytes.length / 4);
                            for (int y = 0; y < size; y++) {
                                for (int x = 0; x < size; x++) {
                                    int srcIndex = (y * size + x) * 4;
                                    int destY = size - 1 - y;
                                    int destIndex = destY * size + x;

                                    int r = bytes[srcIndex] & 0xFF;
                                    int g = bytes[srcIndex + 1] & 0xFF;
                                    int b = bytes[srcIndex + 2] & 0xFF;
                                    int a = bytes[srcIndex + 3] & 0xFF;
                                    int argb = (a << 24) | (r << 16) | (g << 8) | b;
                                    intBuffer.put(destIndex, argb);
                                }
                            }

                            Class<?> cursorClass = Class.forName("org.lwjgl.input.Cursor");
                            Class<?> mouseClass = Class.forName("org.lwjgl.input.Mouse");

                            Object cursorObj = cursorClass.getConstructor(int.class, int.class, int.class, int.class, int.class, java.nio.IntBuffer.class, java.nio.IntBuffer.class)
                                                          .newInstance(size, size, 0, size - 1, 1, intBuffer, null);

                            mouseClass.getMethod("setNativeCursor", cursorClass).invoke(null, cursorObj);
                            System.setProperty("dragon.cursor.lwjgl2.initialized", "true");
                            if (intBuffer.capacity() < 0) System.out.println("keep-alive");
                        }
                    }
                }
            } catch (Throwable t) {
                try {
                    java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileWriter(System.getProperty("user.home") + "/dragon_cursor_error.txt", true));
                    pw.println("Lwjgl2MouseCreateAdvice Exception:");
                    t.printStackTrace(pw);
                    pw.close();
                } catch (Exception ex) {}
            }
        }
    }

    public static class GlfwCreateWindowAdvice {
        @Advice.OnMethodEnter
        public static void onEnter() {
            // Borderless: strip the OS title bar / frame on vanilla/Fabric/Quilt launches
            // (this agent runs on all non-Client launches). GLFW applies window hints at
            // creation time, so set GLFW_DECORATED=GLFW_FALSE right before the window is
            // made. Version-agnostic — org.lwjgl.glfw.GLFW is never obfuscated. Gated so
            // it can be disabled with -Dtrapgaint.borderless=false.
            if (!"false".equals(System.getProperty("trapgaint.borderless"))) {
                try {
                    Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW");
                    // GLFW_DECORATED = 0x00020005, GLFW_FALSE = 0
                    glfw.getMethod("glfwWindowHint", int.class, int.class)
                        .invoke(null, 0x00020005, 0);
                } catch (Throwable ignored) {}
            }
        }
        @Advice.OnMethodExit
        public static void onExit(@Advice.Return long windowHandle) {
            if (windowHandle == 0L) return;
            System.setProperty("dragon.cursor.window.handle", String.valueOf(windowHandle));
            if (System.getProperty("dragon.cursor.custom.handle") != null) return;

            try {
                int size = 64;
                try { size = Integer.parseInt(System.getProperty("dragon.cursor.size", "64")); } catch(Exception e) {}

                String path = System.getProperty("dragon.cursor.image");
                if (path != null) {
                    java.io.File file = new java.io.File(path);
                    if (file.exists()) {
                        byte[] bytes = new byte[(int)file.length()];
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
                            int offset = 0;
                            while (offset < bytes.length) {
                                int read = fis.read(bytes, offset, bytes.length - offset);
                                if (read < 0) break;
                                offset += read;
                            }
                        }

                        if (bytes.length >= 4 * size * size) {
                            Class<?> bufferUtilsClass = Class.forName("org.lwjgl.BufferUtils");
                            java.nio.ByteBuffer rgbaBuffer = (java.nio.ByteBuffer) bufferUtilsClass.getMethod("createByteBuffer", int.class).invoke(null, bytes.length);
                            rgbaBuffer.put(bytes);
                            rgbaBuffer.flip();

                            Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
                            Class<?> imageClass = Class.forName("org.lwjgl.glfw.GLFWImage");

                            Object imageObj = imageClass.getMethod("malloc").invoke(null);
                            imageClass.getMethod("set", int.class, int.class, java.nio.ByteBuffer.class).invoke(imageObj, size, size, rgbaBuffer);

                            long cursorHandle = (Long) glfwClass.getMethod("glfwCreateCursor", imageClass, int.class, int.class).invoke(null, imageObj, 0, 0);
                            if (cursorHandle != 0L) {
                                System.setProperty("dragon.cursor.custom.handle", String.valueOf(cursorHandle));
                                // Do NOT call glfwSetCursor here — on macOS the window isn't visible yet
                                // and the call silently fails. GlfwShowWindowAdvice will apply it.
                            }

                            try { imageClass.getMethod("free").invoke(imageObj); } catch (Exception e) { try { imageClass.getMethod("close").invoke(imageObj); } catch (Exception ignored) { } }
                            if (rgbaBuffer.capacity() < 0) System.out.println("keep-alive");
                        }
                    }
                }

                String pointerPath = System.getProperty("dragon.pointer.image");
                if (pointerPath != null) {
                    java.io.File file = new java.io.File(pointerPath);
                    if (file.exists()) {
                        byte[] bytes = new byte[(int)file.length()];
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
                            int offset = 0;
                            while (offset < bytes.length) {
                                int read = fis.read(bytes, offset, bytes.length - offset);
                                if (read < 0) break;
                                offset += read;
                            }
                        }

                        if (bytes.length >= 4 * size * size) {
                            Class<?> bufferUtilsClass = Class.forName("org.lwjgl.BufferUtils");
                            java.nio.ByteBuffer rgbaBuffer = (java.nio.ByteBuffer) bufferUtilsClass.getMethod("createByteBuffer", int.class).invoke(null, bytes.length);
                            rgbaBuffer.put(bytes);
                            rgbaBuffer.flip();

                            Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
                            Class<?> imageClass = Class.forName("org.lwjgl.glfw.GLFWImage");

                            Object imageObj = imageClass.getMethod("malloc").invoke(null);
                            imageClass.getMethod("set", int.class, int.class, java.nio.ByteBuffer.class).invoke(imageObj, size, size, rgbaBuffer);

                            long cursorHandle = (Long) glfwClass.getMethod("glfwCreateCursor", imageClass, int.class, int.class).invoke(null, imageObj, 0, 0);
                            if (cursorHandle != 0L) {
                                System.setProperty("dragon.cursor.pointer.handle", String.valueOf(cursorHandle));
                            }

                            try { imageClass.getMethod("free").invoke(imageObj); } catch (Exception e) { try { imageClass.getMethod("close").invoke(imageObj); } catch (Exception ignored) { } }
                            if (rgbaBuffer.capacity() < 0) System.out.println("keep-alive");
                        }
                    }
                }
            } catch (Throwable t) {
                try {
                    java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileWriter(System.getProperty("user.home") + "/dragon_cursor_error.txt", true));
                    pw.println("GlfwCreateWindowAdvice Exception:");
                    t.printStackTrace(pw);
                    pw.close();
                } catch (Exception ex) {}
            }
        }
    }

    public static class GlfwShowWindowAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.Argument(0) long windowHandle) {
            if (windowHandle == 0L) return;
            System.setProperty("dragon.cursor.window.handle", String.valueOf(windowHandle));

            try {
                // Check if cursors were already created by GlfwCreateWindowAdvice
                long customHandle = 0L;
                try { customHandle = Long.parseLong(System.getProperty("dragon.cursor.custom.handle", "0")); } catch (Throwable t) {}

                if (customHandle == 0L) {
                    // GlfwCreateWindowAdvice didn't create cursors — try here (window is now visible)
                    int size = 64;
                    try { size = Integer.parseInt(System.getProperty("dragon.cursor.size", "64")); } catch(Exception e) {}

                    String path = System.getProperty("dragon.cursor.image");
                    if (path != null) {
                        java.io.File file = new java.io.File(path);
                        if (file.exists()) {
                            byte[] bytes = new byte[(int)file.length()];
                            try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
                                int offset = 0;
                                while (offset < bytes.length) {
                                    int read = fis.read(bytes, offset, bytes.length - offset);
                                    if (read < 0) break;
                                    offset += read;
                                }
                            }

                            if (bytes.length >= 4 * size * size) {
                                Class<?> bufferUtilsClass = Class.forName("org.lwjgl.BufferUtils");
                                java.nio.ByteBuffer rgbaBuffer = (java.nio.ByteBuffer) bufferUtilsClass.getMethod("createByteBuffer", int.class).invoke(null, bytes.length);
                                rgbaBuffer.put(bytes);
                                rgbaBuffer.flip();

                                Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
                                Class<?> imageClass = Class.forName("org.lwjgl.glfw.GLFWImage");

                                Object imageObj = imageClass.getMethod("malloc").invoke(null);
                                imageClass.getMethod("set", int.class, int.class, java.nio.ByteBuffer.class).invoke(imageObj, size, size, rgbaBuffer);

                                long cursorHandleNew = (Long) glfwClass.getMethod("glfwCreateCursor", imageClass, int.class, int.class).invoke(null, imageObj, 0, 0);
                                if (cursorHandleNew != 0L) {
                                    System.setProperty("dragon.cursor.custom.handle", String.valueOf(cursorHandleNew));
                                    customHandle = cursorHandleNew;
                                    glfwClass.getMethod("glfwSetCursor", long.class, long.class).invoke(null, windowHandle, cursorHandleNew);
                                }

                                try { imageClass.getMethod("free").invoke(imageObj); } catch (Exception e) { try { imageClass.getMethod("close").invoke(imageObj); } catch (Exception ignored) { } }
                                if (rgbaBuffer.capacity() < 0) System.out.println("keep-alive");
                            }
                        }
                    }

                    String pointerPath = System.getProperty("dragon.pointer.image");
                    if (pointerPath != null) {
                        java.io.File file = new java.io.File(pointerPath);
                        if (file.exists()) {
                            byte[] bytes = new byte[(int)file.length()];
                            try (java.io.FileInputStream fis = new java.io.FileInputStream(file)) {
                                int offset = 0;
                                while (offset < bytes.length) {
                                    int read = fis.read(bytes, offset, bytes.length - offset);
                                    if (read < 0) break;
                                    offset += read;
                                }
                            }

                            if (bytes.length >= 4 * size * size) {
                                Class<?> bufferUtilsClass = Class.forName("org.lwjgl.BufferUtils");
                                java.nio.ByteBuffer rgbaBuffer = (java.nio.ByteBuffer) bufferUtilsClass.getMethod("createByteBuffer", int.class).invoke(null, bytes.length);
                                rgbaBuffer.put(bytes);
                                rgbaBuffer.flip();

                                Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
                                Class<?> imageClass = Class.forName("org.lwjgl.glfw.GLFWImage");

                                Object imageObj = imageClass.getMethod("malloc").invoke(null);
                                imageClass.getMethod("set", int.class, int.class, java.nio.ByteBuffer.class).invoke(imageObj, size, size, rgbaBuffer);

                                long cursorHandleNew = (Long) glfwClass.getMethod("glfwCreateCursor", imageClass, int.class, int.class).invoke(null, imageObj, 0, 0);
                                if (cursorHandleNew != 0L) {
                                    System.setProperty("dragon.cursor.pointer.handle", String.valueOf(cursorHandleNew));
                                }

                                try { imageClass.getMethod("free").invoke(imageObj); } catch (Exception e) { try { imageClass.getMethod("close").invoke(imageObj); } catch (Exception ignored) { } }
                                if (rgbaBuffer.capacity() < 0) System.out.println("keep-alive");
                            }
                        }
                    }
                } else {
                    // Cursors exist — just apply the custom cursor to the now-visible window
                    Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
                    glfwClass.getMethod("glfwSetCursor", long.class, long.class).invoke(null, windowHandle, customHandle);
                }
            } catch (Throwable t) {
                try {
                    java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileWriter(System.getProperty("user.home") + "/dragon_cursor_error.txt", true));
                    pw.println("GlfwShowWindowAdvice Exception:");
                    t.printStackTrace(pw);
                    pw.close();
                } catch (Exception ex) {}
            }
        }
    }

    public static class GlfwPollEventsAdvice {
        @Advice.OnMethodExit
        public static void onExit() {
            try {
                long windowHandle = Long.parseLong(System.getProperty("dragon.cursor.window.handle", "0"));
                long customHandle = Long.parseLong(System.getProperty("dragon.cursor.custom.handle", "0"));
                if (windowHandle == 0L || customHandle == 0L) return;

                int tick = Integer.parseInt(System.getProperty("dragon.cursor.apply.tick", "0"));
                if (tick > 20) return;
                System.setProperty("dragon.cursor.apply.tick", String.valueOf(tick + 1));

                Class<?> glfwClass = Class.forName("org.lwjgl.glfw.GLFW");
                glfwClass.getMethod("glfwSetCursor", long.class, long.class).invoke(null, windowHandle, customHandle);
            } catch (Throwable t) {
                try {
                    java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileWriter(System.getProperty("user.home") + "/dragon_cursor_error.txt", true));
                    pw.println("GlfwPollEventsAdvice Exception:");
                    t.printStackTrace(pw);
                    pw.close();
                } catch (Exception ex) {}
            }
        }
    }

    public static class GlfwSetCursorAdvice {
        @Advice.OnMethodEnter
        public static void onEnter(@Advice.Argument(0) long windowHandle, @Advice.Argument(value = 1, readOnly = false) long cursorHandle) {
            try {
                long customHandle = Long.parseLong(System.getProperty("dragon.cursor.custom.handle", "0"));
                long pointerHandle = Long.parseLong(System.getProperty("dragon.cursor.pointer.handle", "0"));
                long stdArrowHandle = Long.parseLong(System.getProperty("dragon.cursor.standard.arrow.handle", "0"));
                long stdHandHandle = Long.parseLong(System.getProperty("dragon.cursor.standard.hand.handle", "0"));

                if (cursorHandle == 0L && customHandle != 0L) {
                    cursorHandle = customHandle;
                } else if (stdArrowHandle != 0L && cursorHandle == stdArrowHandle && customHandle != 0L) {
                    cursorHandle = customHandle;
                } else if (stdHandHandle != 0L && cursorHandle == stdHandHandle && pointerHandle != 0L) {
                    cursorHandle = pointerHandle;
                }
            } catch (Throwable t) {
                try {
                    java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.FileWriter(System.getProperty("user.home") + "/dragon_cursor_error.txt", true));
                    pw.println("GlfwSetCursorAdvice Exception:");
                    t.printStackTrace(pw);
                    pw.close();
                } catch (Exception ex) {}
            }
        }
    }

    public static class GlfwCreateStandardCursorAdvice {
        @Advice.OnMethodExit
        public static void onExit(@Advice.Origin Class<?> glfwClass,
                                  @Advice.Argument(0) int shape,
                                  @Advice.Return(readOnly = false) long cursorHandle) {
            try {
                if (shape == 221188) { // GLFW_HAND_CURSOR
                    long originalHandle = cursorHandle;
                    if (originalHandle != 0L) System.setProperty("dragon.cursor.standard.hand.handle", String.valueOf(originalHandle));
                    long pointerHandle = Long.parseLong(System.getProperty("dragon.cursor.pointer.handle", "0"));
                    if (pointerHandle != 0L && pointerHandle != originalHandle) {
                        cursorHandle = pointerHandle;
                        destroyReplacedStandardCursor(glfwClass, originalHandle, pointerHandle);
                    }
                } else if (shape == 221185) { // GLFW_ARROW_CURSOR
                    long originalHandle = cursorHandle;
                    if (originalHandle != 0L) System.setProperty("dragon.cursor.standard.arrow.handle", String.valueOf(originalHandle));
                    long customHandle = Long.parseLong(System.getProperty("dragon.cursor.custom.handle", "0"));
                    if (customHandle != 0L && customHandle != originalHandle) {
                        cursorHandle = customHandle;
                        destroyReplacedStandardCursor(glfwClass, originalHandle, customHandle);
                    }
                }
            } catch (Throwable t) { }
        }
    }

    /** Release a native standard cursor immediately when its return value is replaced. */
    public static void destroyReplacedStandardCursor(Class<?> glfwClass,
                                                     long originalHandle,
                                                     long replacementHandle) {
        if (originalHandle == 0L || originalHandle == replacementHandle) return;
        try {
            glfwClass.getMethod("glfwDestroyCursor", long.class).invoke(null, originalHandle);
        } catch (Throwable ignored) { }
    }

    public static class GlfwDestroyCursorAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = Throwable.class)
        public static boolean onEnter(@Advice.Argument(0) long cursorHandle) {
            try {
                long customHandle = Long.parseLong(System.getProperty("dragon.cursor.custom.handle", "0"));
                long pointerHandle = Long.parseLong(System.getProperty("dragon.cursor.pointer.handle", "0"));
                if (cursorHandle != 0L && (cursorHandle == customHandle || cursorHandle == pointerHandle)) {
                    return true;
                }
            } catch (Throwable t) { }
            return false;
        }
    }
}
