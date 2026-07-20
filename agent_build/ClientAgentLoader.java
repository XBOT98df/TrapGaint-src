package org.trapgaint.client.agent;

import java.lang.instrument.Instrumentation;

public class ClientAgentLoader {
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
                    ClientAgentLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            inst.appendToBootstrapClassLoaderSearch(new java.util.jar.JarFile(jarFile));

            Class<?> agentClass = Class.forName("org.trapgaint.client.agent.TrapGaintClientAgent", true, null);
            agentClass.getMethod("init", String.class, Instrumentation.class).invoke(null, agentArgs, inst);
        } catch (Throwable e) {
            e.printStackTrace();
        }
        // Nametag icon support rides along in this jar so the installed launcher
        // (which predates the standalone nametag agent wiring) still gets it on
        // client-loader launches. Double-install is property-guarded.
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
