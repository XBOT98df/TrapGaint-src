package org.lwjgl.dragon.cursor;

import java.lang.instrument.Instrumentation;

public class CursorAgentLoader {
    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            String jarPath = CursorAgentLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
            inst.appendToBootstrapClassLoaderSearch(new java.util.jar.JarFile(jarPath));

            Class<?> agentClass = Class.forName("org.lwjgl.dragon.cursor.DragonCursorAgent", true, null);
            agentClass.getMethod("premain", String.class, Instrumentation.class).invoke(null, agentArgs, inst);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
