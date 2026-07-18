package org.trapgaint.client.agent;

import java.lang.instrument.Instrumentation;

public class ClientAgentLoader {
    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            // File(URI) handles Windows drive-letter paths (file:/C:/...) and spaces;
            // toURI().getPath() yields "/C:/..." which File treats as drive-relative
            // on Windows, killing the agent before it can install.
            java.io.File jarFile = new java.io.File(
                    ClientAgentLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            inst.appendToBootstrapClassLoaderSearch(new java.util.jar.JarFile(jarFile));

            Class<?> agentClass = Class.forName("org.trapgaint.client.agent.TrapGaintClientAgent", true, null);
            agentClass.getMethod("init", String.class, Instrumentation.class).invoke(null, agentArgs, inst);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
