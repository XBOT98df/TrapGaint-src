package org.lwjgl.dragon.cursor;

import java.lang.instrument.Instrumentation;

public class CursorAgentLoader {
    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            if (System.getProperty("net.bytebuddy.experimental") == null) {
                System.setProperty("net.bytebuddy.experimental", "true");
            }
        } catch (Throwable ignored) {
        }
        try {
            // File(URI) handles Windows drive-letter paths (file:/C:/...) and spaces;
            // toURI().getPath() yields "/C:/..." which File treats as drive-relative
            // on Windows, killing the agent before it can install.
            java.io.File jarFile = new java.io.File(
                    CursorAgentLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            inst.appendToBootstrapClassLoaderSearch(new java.util.jar.JarFile(jarFile));

            Class<?> agentClass = Class.forName("org.lwjgl.dragon.cursor.DragonCursorAgent", true, null);
            agentClass.getMethod("premain", String.class, Instrumentation.class).invoke(null, agentArgs, inst);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    /** Support dynamic attachment when the manifest advertises Agent-Class. */
    public static void agentmain(String agentArgs, Instrumentation inst) {
        premain(agentArgs, inst);
    }
}
