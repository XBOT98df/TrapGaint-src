package org.trapgaint.nametag;

import java.lang.instrument.Instrumentation;

/**
 * Bootstraps the nametag agent the same way the other TrapGaint agents do:
 * append this jar to the bootstrap classloader and run the real agent from
 * there. Loading from BOOTSTRAP is not optional — the cursor/panorama agents
 * append their own shaded ASM copies to bootstrap, and a system-classloader
 * copy of this agent then resolves ASM across two loaders, which the JVM
 * rejects with a (silently swallowed) loader-constraint LinkageError inside
 * the transformer. One coherent loader for everything avoids that.
 */
public class NametagAgentLoader {
    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            if (System.getProperty("net.bytebuddy.experimental") == null) {
                System.setProperty("net.bytebuddy.experimental", "true");
            }
        } catch (Throwable ignored) {
        }
        try {
            java.io.File jarFile = new java.io.File(
                    NametagAgentLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            inst.appendToBootstrapClassLoaderSearch(new java.util.jar.JarFile(jarFile));
            Class<?> agentClass = Class.forName("org.trapgaint.nametag.NametagAgent", true, null);
            agentClass.getMethod("install", Instrumentation.class).invoke(null, inst);
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        premain(agentArgs, inst);
    }
}
