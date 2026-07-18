package org.lwjgl.dragon.panorama;

import java.lang.instrument.Instrumentation;

public class AgentLoader {
    public static void premain(String agentArgs, Instrumentation inst) {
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
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
