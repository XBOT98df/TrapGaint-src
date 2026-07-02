package org.trapgaint.client.agent;

import java.lang.instrument.Instrumentation;

public class ClientAgentLoader {
    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            String jarPath = ClientAgentLoader.class.getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
            inst.appendToBootstrapClassLoaderSearch(new java.util.jar.JarFile(jarPath));

            Class<?> agentClass = Class.forName("org.trapgaint.client.agent.TrapGaintClientAgent", true, null);
            agentClass.getMethod("init", String.class, Instrumentation.class).invoke(null, agentArgs, inst);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
