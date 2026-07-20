package org.lwjgl.dragon.panorama;

import java.lang.instrument.Instrumentation;

public class AgentLoader {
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
                    AgentLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            inst.appendToBootstrapClassLoaderSearch(new java.util.jar.JarFile(jarFile));

            // Now load the actual agent logic using the Bootstrap classloader!
            // 'null' means Bootstrap ClassLoader.
            Class<?> agentClass = Class.forName("org.lwjgl.dragon.panorama.DragonPanoramaAgent", true, null);
            agentClass.getMethod("init", String.class, Instrumentation.class).invoke(null, agentArgs, inst);
        } catch (Throwable e) {
            e.printStackTrace();
        }
        // The panorama agent is attached on EVERY loader by the launcher, so the
        // nametag system rides along here to cover vanilla/forge/fabric/quilt on
        // launchers that predate the standalone nametag agent wiring. Install is
        // property-guarded against double-attach; absolute fail-open.
        try {
            Class<?> nt = Class.forName("org.trapgaint.nametag.NametagAgent", true, null);
            nt.getMethod("install", Instrumentation.class).invoke(null, inst);
        } catch (Throwable ignored) {
        }
    }

    /** Support dynamic attachment when the manifest advertises Agent-Class. */
    public static void agentmain(String agentArgs, Instrumentation inst) {
        premain(agentArgs, inst);
    }
}
