package org.trapgaint.nametag;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

/**
 * TrapGaint Nametag Agent — prepends the launcher-selected nametag icon glyph
 * (a private-use char mapped to the icon PNG by a launcher-written resource
 * pack font provider) to in-game nametag text.
 *
 * Works on every loader and every version 1.14-26.x without mappings:
 * the nametag renderer is identified STRUCTURALLY — it is the only class that
 * both uses the 0.025F nametag scale constant and declares the
 * shouldShowName-shaped method (ref[,double]) -> boolean. Component
 * construction happens at runtime via reflection on live objects, so no
 * obfuscated names are ever needed. Fail-open everywhere: any miss leaves
 * vanilla behavior untouched.
 */
public final class NametagAgent {

    static final String HELPER = "org/trapgaint/nametag/NametagAgent";
    static final String GLYPH = "";
    static final String PACK_NAME = "trapgaint_nametag";

    private static volatile Instrumentation INST;
    private static volatile String scaleClassName; // internal name of hooked renderer base
    private static final java.util.Set<String> boolHookPending =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static final java.util.Set<String> boolProcessed =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    public static void premain(String agentArgs, Instrumentation inst) {
        install(inst);
    }

    /** Entry shared by the standalone -javaagent and the client agent (which
     *  chains here); a property guards double-install when both attach. */
    public static synchronized void install(Instrumentation inst) {
        if ("true".equals(System.getProperty("trapgaint.nametag.installed"))) return;
        System.setProperty("trapgaint.nametag.installed", "true");
        INST = inst;
        // Install the font resource pack first: only if that succeeds do we set
        // the glyph property that arms wrapComponent. Icon id comes from the
        // launcher (-Dtrapgaint.nametag.id) or ~/.trapgaint/nametag.txt.
        try {
            String iconId = iconId();
            if (!nametagVersionEligible()) {
                // Bitmap font providers do not exist on the pre-1.13 resource
                // system, and this agent intentionally starts at 1.14. Do not
                // leave an incompatible generated pack selected there.
                disableInOptions();
                System.clearProperty("trapgaint.nametag.char");
                debugLog("[TrapGaintNametag] unsupported before 1.14; disabled");
            } else if (!iconId.isEmpty() && installResourcePack(iconId)) {
                System.setProperty("trapgaint.nametag.char", GLYPH);
            } else if (iconId.isEmpty()) {
                // A previously selected icon may have left the generated pack
                // enabled.  Disable only our own entry when the selection is
                // explicitly cleared; leave the user's other packs untouched.
                disableInOptions();
                System.clearProperty("trapgaint.nametag.char");
            }
        } catch (Throwable t) {
            debugLog("[TrapGaintNametag] pack install failed (disabled): " + t);
        }
        debugLog("[TrapGaintNametag] agent loaded, icon char='" + iconChar() + "'");
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                    ProtectionDomain pd, byte[] buf) {
                try {
                    if (className == null) return null;
                    // Only Minecraft classes: obfuscated top-level (no package) or net/minecraft/
                    if (className.indexOf('/') >= 0 && !className.startsWith("net/minecraft/")) return null;
                    if (className.startsWith("org/trapgaint/")) return null;
                    // Fabric/Quilt Knot refuses to resolve our class from injected
                    // bytecode unless the jar is on the declared game classpath —
                    // transformed classes would crash with NoClassDefFoundError at
                    // render time. If not exposed, leave Knot classes untouched.
                    if (loaderBlocksAgent(loader)) return null;
                    if (boolHookPending.contains(className)) {
                        return transformBoolMethods(className, buf);
                    }
                    if (isLegacy114Renderer(className)) {
                        return transformLegacy114Renderer(className, buf);
                    }
                    if (isLegacy114BoolRenderer(className)) {
                        return transformLegacy114BoolRenderer(className, buf);
                    }
                    return transformIfNametagRenderer(className, buf);
                } catch (Throwable t) {
                    return null; // absolute fail-open
                }
            }
        }, true);
        // 1.14 has explicit per-patch and loader-namespace hooks below. It does
        // not set scaleClassName, so the modern recovery sweep is unnecessary.
        if (!isLegacy114Version()) startSubclassSweep();
    }

    /** Selected icon: launcher property first, then the file fallback used when
     *  the installed launcher predates the property wiring. */
    private static String iconId() {
        // Presence matters: a current launcher passes an explicit empty value
        // when the user clears the selection.  Only older launchers, which omit
        // the property entirely, may consult the compatibility file.
        String id = System.getProperty("trapgaint.nametag.id");
        if (id != null) return id.trim();
        try {
            java.io.File f = new java.io.File(System.getProperty("user.home"),
                ".trapgaint/nametag.txt");
            if (f.isFile()) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), "UTF-8"));
                String line = r.readLine();
                r.close();
                if (line != null && !line.trim().isEmpty()) return line.trim();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static boolean nametagVersionEligible() {
        try {
            String version = runningVersion();
            if (version == null || version.isEmpty()) return true;
            String[] parts = version.split("[.-]");
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > 1 || (major == 1 && minor >= 14);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Real game directory, parsed from --gameDir in sun.java.command since
     *  instance-isolated versions differ from the process cwd. Path values can
     *  contain spaces, so cut at the next " --" option. */
    private static java.io.File gameDir() {
        try {
            String cmd = System.getProperty("sun.java.command", "");
            int i = cmd.indexOf("--gameDir ");
            if (i >= 0) {
                String rest = cmd.substring(i + 10);
                int j = rest.indexOf(" --");
                String dir = (j >= 0 ? rest.substring(0, j) : rest).trim();
                if (!dir.isEmpty() && new java.io.File(dir).isDirectory()) {
                    return new java.io.File(dir);
                }
            }
        } catch (Throwable ignored) {}
        return new java.io.File(".");
    }

    // ==================== own-nametag (shouldShowName) side ====================

    // Vanilla never shows your own nametag. The shouldShowName overrides are
    // spread across renderer subclasses (per version, per obfuscation), so a
    // background sweep finds loaded subclasses of the hooked base renderer and
    // retransforms the ones declaring shouldShowName-shaped methods.
    private static void startSubclassSweep() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    for (int i = 0; i < 150; i++) { // ~10 minutes of the session
                        Thread.sleep(i < 30 ? 2000 : 5000);
                        sweepOnce();
                    }
                } catch (Throwable ignored) {}
            }
        }, "TrapGaintNametag-sweep");
        t.setDaemon(true);
        t.start();
    }

    /** Classes already checked as possible base renderers (self-heal phase). */
    private static final java.util.Set<String> baseProcessed =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static void sweepOnce() {
        try {
            Instrumentation inst = INST;
            if (inst == null || !inst.isRetransformClassesSupported()) return;
            Class<?>[] all = inst.getAllLoadedClasses();

            // Self-heal: if the base renderer never came through our transformer
            // (loaded before install, agent ordering, launcher quirk), find it
            // among loaded classes and retransform — the transformer then applies
            // the exact same load-time hooks from the original bytes.
            if (scaleClassName == null) {
                for (Class<?> c : all) {
                    if (scaleClassName != null) break;
                    if (c.isArray() || c.isPrimitive() || c.isInterface()) continue;
                    String n = c.getName();
                    // named jars, fabric/quilt intermediary (net.minecraft.class_NNNN),
                    // and short obfuscated top-level names
                    boolean candidate = n.startsWith("net.minecraft.")
                        || (n.indexOf('.') < 0 && n.length() <= 4);
                    if (!candidate || baseProcessed.contains(n)) continue;
                    Boolean declares = declaresBoolCandidate(c);
                    if (declares == null) continue;      // linkage hiccup: retry next sweep
                    baseProcessed.add(n);
                    if (!declares.booleanValue()) continue;
                    try { inst.retransformClasses(c); } catch (Throwable ignored) {}
                }
                if (scaleClassName != null) {
                    debugLog("[TrapGaintNametag] base renderer recovered by sweep: " + scaleClassName);
                }
            }

            String scn = scaleClassName;
            if (scn == null) return;
            String dotName = scn.replace('/', '.');
            Class<?> scale = null;
            for (Class<?> c : all) {
                if (c.getName().equals(dotName)) { scale = c; break; }
            }
            if (scale == null) return;
            for (Class<?> c : all) {
                if (c == scale) continue;
                String internal = c.getName().replace('.', '/');
                if (boolProcessed.contains(internal)) continue;
                boolean sub;
                try { sub = scale.isAssignableFrom(c); } catch (Throwable t) { continue; }
                if (!sub) continue;
                Boolean declares = declaresBoolCandidate(c);
                if (declares == null) continue;          // retry next sweep
                if (!declares.booleanValue()) {
                    boolProcessed.add(internal);
                    continue;
                }
                boolHookPending.add(internal);
                try {
                    inst.retransformClasses(c);
                    boolProcessed.add(internal);
                } catch (Throwable t) {
                    debugLog("[TrapGaintNametag] retransform failed " + c.getName() + ": " + t);
                }
            }
        } catch (Throwable ignored) {}
    }

    /** True when this classloader is Fabric/Quilt Knot AND our jar is not on
     *  the declared game classpath — injected calls would throw
     *  NoClassDefFoundError there ("hasn't been exposed to the game"). */
    private static volatile Boolean agentOnClassPath;
    private static boolean loaderBlocksAgent(ClassLoader loader) {
        try {
            if (loader == null) return false;
            String n = loader.getClass().getName();
            if (!n.contains(".knot.") && !n.contains("KnotClassLoader")) return false;
            Boolean exposed = agentOnClassPath;
            if (exposed == null) {
                String cp = System.getProperty("java.class.path", "").toLowerCase(java.util.Locale.ROOT);
                // The standalone jar is the normal path; the embedded client
                // agent carries the same helper classes for the custom loader.
                exposed = cp.contains("trapgaint-nametag-agent.jar")
                    || cp.contains("trapgaint-client-agent.jar");
                agentOnClassPath = exposed;
                if (!exposed.booleanValue()) {
                    debugLog("[TrapGaintNametag] Knot classloader without classpath exposure — "
                        + "skipping transforms (update the launcher for fabric/quilt icons)");
                }
            }
            return !exposed.booleanValue();
        } catch (Throwable t) {
            return false;
        }
    }

    /** true/false = definitive answer; null = reflection failed (linkage not
     *  ready yet) so the caller should retry on a later sweep. */
    private static Boolean declaresBoolCandidate(Class<?> c) {
        try {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class) continue;
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                if (m.isBridge() || m.isSynthetic()) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 2 && !pt[0].isPrimitive() && pt[1] == double.class) return Boolean.TRUE;
                if (pt.length == 1 && !pt[0].isPrimitive()
                    && !pt[0].getName().startsWith("java.")) return Boolean.TRUE;
            }
            return Boolean.FALSE;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Cache: is this entity/render-state class a player's? Class-name markers
     *  cover named jars; a GameProfile-returning method (authlib is never
     *  obfuscated) covers the rest. */
    private static final java.util.Map<Class<?>, Boolean> PLAYERISH =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Class<?>, Boolean>());

    // The render thread calls the hooked method entry (ntSubject) then its
    // return (ntResult) with nothing of ours in between, so a ThreadLocal is a
    // safe channel between the two straight-line injection points.
    private static final ThreadLocal<Object> NT_SUBJECT = new ThreadLocal<Object>();

    /** Injected at the ENTRY of a shouldShowName-shaped method. */
    public static void ntSubject(Object subject) {
        try { NT_SUBJECT.set(subject); } catch (Throwable ignored) {}
    }

    /** Injected before each IRETURN: forces only the configured local player's
     *  nametag visible while an icon is active. Other players keep vanilla's
     *  distance, sneak, invisibility and team visibility rules. Stack-only. */
    public static boolean ntResult(boolean original) {
        try {
            Object subject = NT_SUBJECT.get();
            if (original || subject == null) return original;
            if (iconChar().isEmpty()) return original;
            if (!"true".equals(System.getProperty("trapgaint.nametag.own", "true"))) return original;
            if (isLocalPlayer(subject, null)) {
                if (!ownLogged) {
                    ownLogged = true;
                    debugLog("[TrapGaintNametag] forcing local-player nametag visible");
                }
                return true;
            }
        } catch (Throwable ignored) {}
        finally {
            // Avoid retaining the last rendered entity for the lifetime of the
            // render thread, including early-return paths where vanilla already
            // chose to show the name.
            try { NT_SUBJECT.remove(); } catch (Throwable ignored) {}
        }
        return original;
    }

    private static volatile boolean ownLogged = false;

    // ==================== resource pack side ====================

    /**
     * Writes a folder resource pack into <cwd>/resourcepacks/ that maps the
     * private-use glyph to the selected icon PNG through a bitmap font provider
     * on minecraft:font/default (font jsons MERGE across packs, so vanilla
     * glyphs are untouched), then pre-enables the pack in options.txt. The
     * launcher always sets the game dir as the working directory.
     */
    private static boolean installResourcePack(String iconId) throws Exception {
        byte[] png = readOwnResource("nametag_assets/" + iconId + ".png");
        if (png == null) {
            debugLog("[TrapGaintNametag] unknown icon id: " + iconId);
            return false;
        }
        java.io.File base = gameDir();
        java.io.File packDir = new java.io.File(base, "resourcepacks/" + PACK_NAME);
        java.io.File fontDir = new java.io.File(packDir, "assets/minecraft/font");
        java.io.File texDir = new java.io.File(packDir, "assets/minecraft/textures/font");
        if (!fontDir.isDirectory() && !fontDir.mkdirs()) return false;
        if (!texDir.isDirectory() && !texDir.mkdirs()) return false;

        writeFile(new java.io.File(packDir, "pack.mcmeta"),
            ("{\"pack\":{\"pack_format\":" + packFormat()
                + ",\"description\":\"TrapGaint nametag icon\"}}").getBytes("UTF-8"));
        writeFile(new java.io.File(fontDir, "default.json"),
            ("{\"providers\":[{\"type\":\"bitmap\",\"file\":\"minecraft:font/" + PACK_NAME
                + ".png\",\"ascent\":7,\"height\":8,\"chars\":[\"\\uE000\"]}]}").getBytes("UTF-8"));
        writeFile(new java.io.File(texDir, PACK_NAME + ".png"), png);

        enableInOptions();
        debugLog("[TrapGaintNametag] pack installed with icon " + iconId);
        return true;
    }

    /** Resource-pack format for supported release lines.  Keeping this exact
     *  avoids the incompatible-pack warning and lets older versions select the
     *  generated pack on their first launch. */
    private static int packFormat() {
        try {
            String v = runningVersion();
            String[] p = v.split("[.-]");
            int major = p.length > 0 ? Integer.parseInt(p[0]) : 1;
            int minor = p.length > 1 ? Integer.parseInt(p[1]) : 21;
            int patch = p.length > 2 ? Integer.parseInt(p[2]) : 0;
            if (major >= 26) return 84;
            switch (minor) {
                case 13:
                case 14: return 4;
                case 15: return 5;
                case 16: return patch <= 1 ? 5 : 6;
                case 17: return 7;
                case 18: return 8;
                case 19: return patch < 3 ? 9 : (patch == 3 ? 12 : 13);
                case 20: return patch <= 1 ? 15 : (patch == 2 ? 18 : (patch <= 4 ? 22 : 32));
                case 21:
                    if (patch <= 1) return 34;
                    if (patch <= 3) return 42;
                    if (patch == 4) return 46;
                    if (patch == 5) return 55;
                    if (patch == 6) return 63;
                    if (patch <= 8) return 64;
                    if (patch <= 10) return 69;
                    return 75;
                default: return minor > 21 ? 84 : 34;
            }
        } catch (Throwable t) {
            return 34;
        }
    }

    private static String runningVersion() {
        String version = System.getProperty("trapgaint.mc.version", "");
        if (version.isEmpty()) version = System.getProperty("dragon.mc.version", "");
        return version;
    }

    /** Adds "file/<pack>" to the resourcePacks (and incompatibleResourcePacks,
     *  which pre-approves any format mismatch) lists in options.txt. */
    private static void enableInOptions() throws Exception {
        String entry = "\"file/" + PACK_NAME + "\"";
        java.io.File opts = new java.io.File(gameDir(), "options.txt");
        java.util.List<String> lines = new java.util.ArrayList<String>();
        if (opts.isFile()) {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(opts), "UTF-8"));
            String l;
            while ((l = r.readLine()) != null) lines.add(l);
            r.close();
        }
        // The incompatibleResourcePacks pre-approval is only safe on 1.20+.
        // On 1.13-1.19 vanilla, a pack that is COMPATIBLE but listed there hits
        // the "removed from incompatibility list because it's now compatible"
        // branch, which cleans the entry and SKIPS selecting the pack for that
        // launch — and since we re-add the entry each premain, the pack never
        // loads (glyph renders as the missing-texture box). Our pack_format
        // table is exact for <=1.19, so there we remove the entry instead.
        boolean legacySkipQuirk = false;
        try {
            String[] p = runningVersion().split("[.-]");
            legacySkipQuirk = p.length > 1 && Integer.parseInt(p[0]) == 1
                && Integer.parseInt(p[1]) <= 19;
        } catch (Throwable ignored) {}
        boolean foundRes = false, foundInc = false;
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            if (l.startsWith("resourcePacks:")) {
                foundRes = true;
                if (!l.contains(entry)) lines.set(i, appendToJsonList(l, entry));
            } else if (l.startsWith("incompatibleResourcePacks:")) {
                foundInc = true;
                if (legacySkipQuirk) {
                    if (l.contains(entry)) lines.set(i, removeFromJsonList(l, entry));
                } else if (!l.contains(entry)) {
                    lines.set(i, appendToJsonList(l, entry));
                }
            }
        }
        if (!foundRes) lines.add("resourcePacks:[\"vanilla\"," + entry + "]");
        if (!foundInc && !legacySkipQuirk) lines.add("incompatibleResourcePacks:[" + entry + "]");
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        writeFile(opts, sb.toString().getBytes("UTF-8"));
    }

    private static void disableInOptions() throws Exception {
        java.io.File opts = new java.io.File(gameDir(), "options.txt");
        if (!opts.isFile()) return;
        String entry = "\"file/" + PACK_NAME + "\"";
        java.util.List<String> lines = new java.util.ArrayList<String>();
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
            new java.io.FileInputStream(opts), "UTF-8"));
        String l;
        while ((l = r.readLine()) != null) lines.add(l);
        r.close();
        boolean changed = false;
        for (int i = 0; i < lines.size(); i++) {
            String before = lines.get(i);
            if (before.startsWith("resourcePacks:") || before.startsWith("incompatibleResourcePacks:")) {
                lines.set(i, removeFromJsonList(before, entry));
                changed |= !before.equals(lines.get(i));
            }
        }
        if (!changed) return;
        StringBuilder sb = new StringBuilder();
        for (String line : lines) sb.append(line).append('\n');
        writeFile(opts, sb.toString().getBytes("UTF-8"));
    }

    private static String removeFromJsonList(String line, String entry) {
        String out = line.replace("," + entry, "").replace(entry + ",", "").replace(entry, "");
        return out;
    }

    private static String appendToJsonList(String line, String entry) {
        int close = line.lastIndexOf(']');
        if (close < 0) return line;
        String before = line.substring(0, close).trim();
        boolean empty = before.endsWith("[");
        return line.substring(0, close) + (empty ? "" : ",") + entry + line.substring(close);
    }

    private static byte[] readOwnResource(String path) throws Exception {
        // On the bootstrap classloader (panorama ride-along) getClassLoader()
        // is null; the system loader delegates to bootstrap, so it finds the
        // appended jar's resources either way.
        ClassLoader cl = NametagAgent.class.getClassLoader();
        java.io.InputStream is = cl != null
            ? cl.getResourceAsStream(path)
            : ClassLoader.getSystemResourceAsStream(path);
        if (is == null) is = NametagAgent.class.getResourceAsStream("/" + path);
        if (is == null) return null;
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        is.close();
        return bos.toByteArray();
    }

    private static void writeFile(java.io.File f, byte[] data) throws Exception {
        java.io.FileOutputStream out = new java.io.FileOutputStream(f);
        out.write(data);
        out.close();
    }

    // ==================== bytecode side ====================

    private static boolean isLegacy114Version() {
        try {
            String[] parts = runningVersion().split("[.-]");
            return parts.length > 1 && Integer.parseInt(parts[0]) == 1
                && Integer.parseInt(parts[1]) == 14;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** official base/entity, living/entity and mob/entity class names. */
    private static String[] legacy114Layout() {
        String version = runningVersion();
        int patch = 0;
        try {
            String[] parts = version.split("[.-]");
            patch = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
        } catch (Throwable ignored) {}
        if (patch <= 0)
            return new String[] {"dpg", "aif", "dqe", "aio", "dqi", "aip"};
        if (patch <= 2)
            return new String[] {"dpj", "aii", "dqh", "air", "dql", "ais"};
        if (patch == 3)
            return new String[] {"dpn", "ail", "dql", "aiu", "dqp", "aiv"};
        if (patch >= 4)
            return new String[] {"dsb", "aio", "dsz", "aix", "dtd", "aiy"};
        return null;
    }

    private static String normalizedClassName(String className) {
        return className == null ? "" : className.replace('.', '/');
    }

    private static boolean isLegacy114BaseAlias(String className) {
        String n = normalizedClassName(className);
        return "net/minecraft/class_897".equals(n)
            || "net/minecraft/client/render/entity/EntityRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/EntityRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/Render".equals(n);
    }

    private static boolean isLegacy114LivingAlias(String className) {
        String n = normalizedClassName(className);
        return "net/minecraft/class_922".equals(n)
            || "net/minecraft/client/render/entity/LivingEntityRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/LivingEntityRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/LivingRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/RenderLivingBase".equals(n);
    }

    private static boolean isLegacy114MobAlias(String className) {
        String n = normalizedClassName(className);
        return "net/minecraft/class_927".equals(n)
            || "net/minecraft/client/render/entity/MobEntityRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/MobEntityRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/MobRenderer".equals(n)
            || "net/minecraft/client/renderer/entity/RenderLiving".equals(n);
    }

    private static boolean isLegacy114Renderer(String className) {
        if (!isLegacy114Version()) return false;
        String[] layout = legacy114Layout();
        String n = normalizedClassName(className);
        return (layout != null && layout[0].equals(n)) || isLegacy114BaseAlias(n);
    }

    private static boolean isLegacy114BoolRenderer(String className) {
        if (!isLegacy114Version()) return false;
        String[] layout = legacy114Layout();
        String n = normalizedClassName(className);
        return layout != null && (layout[0].equals(n) || layout[2].equals(n))
            || isLegacy114BaseAlias(n) || isLegacy114LivingAlias(n);
    }

    private static boolean isOneReferenceBoolean(String desc) {
        try {
            Type[] args = Type.getArgumentTypes(desc);
            return Type.BOOLEAN_TYPE.equals(Type.getReturnType(desc)) && args.length == 1
                && (args[0].getSort() == Type.OBJECT || args[0].getSort() == Type.ARRAY);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Local-variable slot containing the real player-name label, or -1.
     *  method_3923 (entity,String,DDD,int) also renders scoreboard text; the
     *  later method_3930 (entity,DDD,String,D) is the actual nametag line. */
    private static int legacy114LabelSlot(String className, int access, String desc) {
        if ((access & Opcodes.ACC_STATIC) != 0 || !isLegacy114Renderer(className)) return -1;
        try {
            Type[] args = Type.getArgumentTypes(desc);
            if (!Type.VOID_TYPE.equals(Type.getReturnType(desc)) || args.length != 6
                    || args[0].getSort() != Type.OBJECT) return -1;
            if (Type.DOUBLE_TYPE.equals(args[1]) && Type.DOUBLE_TYPE.equals(args[2])
                    && Type.DOUBLE_TYPE.equals(args[3]) && Type.getType(String.class).equals(args[4])
                    && Type.DOUBLE_TYPE.equals(args[5])) {
                return 8;
            }
        } catch (Throwable ignored) {
            return -1;
        }
        return -1;
    }

    private static boolean isLegacy114BoolMethod(String className, int access,
                                                   String name, String desc) {
        if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0
                || !isOneReferenceBoolean(desc)) return false;
        String[] layout = legacy114Layout();
        if (layout == null) return false;
        String n = normalizedClassName(className);

        // Mojang-obfuscated vanilla names and descriptors differ in every patch.
        if (layout[0].equals(n)) return "b".equals(name) && ("(L" + layout[1] + ";)Z").equals(desc);
        if (layout[2].equals(n)) return "a".equals(name) && ("(L" + layout[3] + ";)Z").equals(desc);
        // Fabric/Quilt intermediary, Yarn named, and Forge SRG/MCP namespaces.
        if (isLegacy114BaseAlias(n)) {
            return "method_3921".equals(name) || "hasLabel".equals(name)
                || "shouldShowName".equals(name) || "shouldRenderName".equals(name)
                || "func_177070_b".equals(name);
        }
        if (isLegacy114LivingAlias(n)) {
            return "method_4055".equals(name) || "hasLabel".equals(name)
                || "shouldShowName".equals(name) || "func_177070_b".equals(name);
        }
        return false;
    }

    /** The structural Component renderer fingerprint begins with 1.15.  Older
     *  1.8-1.13 classes contain unrelated 0.025 constants and would otherwise
     *  receive expensive no-op hooks.  An absent property is retained as an
     *  old-launcher compatibility mode; current launcher launches always pass it. */
    private static boolean modernRendererEligible() {
        try {
            String v = runningVersion();
            if (v == null || v.isEmpty()) return true;
            String[] p = v.split("[.-]");
            int major = Integer.parseInt(p[0]);
            int minor = p.length > 1 ? Integer.parseInt(p[1]) : 99;
            return major > 1 || (major == 1 && minor >= 15);
        } catch (Throwable t) {
            return true;
        }
    }

    /** 1.14.x renders labels as raw Strings in EntityRenderer instead of chat
     *  Components. Prefix the player label at the final draw method so both
     *  vanilla and renderer subclasses use the selected icon font glyph. */
    private static byte[] transformLegacy114Renderer(final String className, byte[] classfileBuffer) {
        ClassReader cr = new ClassReader(classfileBuffer);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        final boolean[] hooked = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                final int labelSlot = legacy114LabelSlot(className, access, desc);
                boolean isLabel = labelSlot >= 0;
                boolean isOwnName = isLegacy114BoolMethod(className, access, name, desc);
                if (isLabel || isOwnName) {
                    hooked[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            if (isLabel) {
                                super.visitVarInsn(Opcodes.ALOAD, labelSlot);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                    "wrapLegacyString",
                                    "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;", false);
                                super.visitVarInsn(Opcodes.ASTORE, labelSlot);
                            } else {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                    "ntSubject", "(Ljava/lang/Object;)V", false);
                            }
                        }
                        @Override public void visitInsn(int opcode) {
                            if (isOwnName && opcode == Opcodes.IRETURN) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                    "ntResult", "(Z)Z", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        if (!hooked[0]) return null;
        debugLog("[TrapGaintNametag] hooked 1.14.x string nametag renderer: " + className);
        return cw.toByteArray();
    }

    private static byte[] transformLegacy114BoolRenderer(final String className, byte[] classfileBuffer) {
        ClassReader cr = new ClassReader(classfileBuffer);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        final boolean[] hooked = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                boolean candidate = isLegacy114BoolMethod(className, access, name, desc);
                if (!candidate) return mv;
                hooked[0] = true;
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 1);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                            "ntSubject", "(Ljava/lang/Object;)V", false);
                    }
                    @Override public void visitInsn(int opcode) {
                        if (opcode == Opcodes.IRETURN) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                "ntResult", "(Z)Z", false);
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        };
        cr.accept(cv, 0);
        if (!hooked[0]) return null;
        debugLog("[TrapGaintNametag] hooked 1.14.x own-name renderer: " + className);
        return cw.toByteArray();
    }

    private static byte[] transformIfNametagRenderer(final String className, byte[] classfileBuffer) {
        if (!modernRendererEligible()) return null;
        // Patch class file version for older ASM (Java 25 = version 69, ASM supports up to 65)
        byte[] patched = classfileBuffer.clone();
        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
        if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }

        // --- pass 1: fingerprint. Track methods with the 0.025F ldc, plus
        // shouldShowName-shaped bool candidates (with the 32F/64F distance
        // constants that mark the legacy override bodies) ---
        final java.util.Set<String> scaleMethods = new java.util.HashSet<String>();
        final boolean[] hasShouldShow = {false};
        final boolean[] hasScaleField = {false};
        final boolean[] hasReferenceReturn = {false};
        final java.util.Map<String, boolean[]> boolCands = new java.util.HashMap<String, boolean[]>();
        ClassReader scan = new ClassReader(patched);
        scan.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public net.bytebuddy.jar.asm.FieldVisitor visitField(int access, String name,
                    String desc, String sig, Object value) {
                if (value instanceof Float && Math.abs(((Float) value) - 0.025F) < 1e-9) {
                    hasScaleField[0] = true;
                }
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, final String name, final String desc,
                                             String sig, String[] exc) {
                boolean concreteInstance = (access & (Opcodes.ACC_STATIC | Opcodes.ACC_BRIDGE
                    | Opcodes.ACC_SYNTHETIC)) == 0;
                if (concreteInstance && desc.matches("\\(L[^;]+;D?\\)Z")) {
                    hasShouldShow[0] = true;
                }
                if (concreteInstance
                        && desc.matches("\\(L[^;]+;\\)L[^;]+;")) {
                    hasReferenceReturn[0] = true;
                }
                final boolean[] flags;
                if (concreteInstance
                    && desc.matches("\\(L(?!java/)[^;]+;D?\\)Z")) {
                    flags = new boolean[2];
                    boolCands.put(name + desc, flags);
                } else {
                    flags = null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitLdcInsn(Object v) {
                        if (v instanceof Float) {
                            float f = (Float) v;
                            if (Math.abs(f - 0.025F) < 1e-9) scaleMethods.add(name + desc);
                            if (flags != null) {
                                if (f == 32.0F) flags[0] = true;
                                if (f == 64.0F) flags[1] = true;
                            }
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);

        // 1.21.10/1.21.11 moved 0.025F from method bytecode into a ConstantValue
        // field. Their getNameTag(entity)->Component call still needs wrapping,
        // even though no render method contains an LDC instruction anymore.
        if ((!hasScaleField[0] && scaleMethods.isEmpty()) || !hasShouldShow[0]) return null;
        if (scaleMethods.isEmpty() && !hasReferenceReturn[0]) return null;
        final java.util.Set<String> boolHooks = qualifyingBools(boolCands);

        // --- pass 2: transform ---
        ClassReader cr = new ClassReader(patched);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        final boolean[] hooked = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, final String name, final String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;

                // (a) getNameTag shape: one ref param -> ref return. The helper
                // type- and identity-gates at runtime, so shape cousins
                // (getRenderOffset, getTexture, etc.) pass through unchanged.
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_BRIDGE
                        | Opcodes.ACC_SYNTHETIC)) == 0
                        && desc.matches("\\(L[^;]+;\\)L[^;]+;")) {
                    final String retType = desc.substring(desc.indexOf(')') + 2, desc.length() - 1);
                    hooked[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                // returned Component is already on the stack;
                                // append the source entity from local slot 1.
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                    "wrapComponentResult",
                                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
                                super.visitTypeInsn(Opcodes.CHECKCAST, retType);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }

                // (c) shouldShowName-shaped methods: frame-proof own-name hook.
                // Entry stashes the subject (param live there); each IRETURN
                // filters through (Z)Z — stack-only, so obfuscated chop_frames
                // at return sites never see a dead-local read.
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_BRIDGE
                        | Opcodes.ACC_SYNTHETIC)) == 0
                        && boolHooks.contains(name + desc)) {
                    hooked[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                "ntSubject", "(Ljava/lang/Object;)V", false);
                        }
                        @Override public void visitInsn(int opcode) {
                            if (opcode == Opcodes.IRETURN) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                    "ntResult", "(Z)Z", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }

                // (b) renderNameTag/submitNameTag (has the 0.025F ldc). Two arg
                // layouts across versions:
                //   1.15.x: (entity, String, PoseStack, ...) — legacy labels
                //     are wrapped by wrapLegacyString.
                //   1.16-1.21.5: (entity, Component, PoseStack, ...) — the
                //     Component is slot 2; wrap it through the identity gate.
                //   1.21.9+/26.x stores the result in render-state fields, but
                //     getNameTag(entity)->Component is still called while that
                //     state is extracted and is already covered by hook (a).
                if (!isStatic && desc.endsWith(")V") && scaleMethods.contains(name + desc)) {
                    Type[] args = Type.getArgumentTypes(desc);
                    if (args.length >= 2 && args[0].getSort() == Type.OBJECT
                        && args[1].getSort() == Type.OBJECT) {
                        final String compType = args[1].getInternalName();
                        final boolean rawString = "java/lang/String".equals(compType);
                        hooked[0] = true;
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override public void visitCode() {
                                super.visitCode();
                                if (rawString) {
                                    super.visitVarInsn(Opcodes.ALOAD, 1);
                                    super.visitVarInsn(Opcodes.ALOAD, 2);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                        "wrapLegacyString",
                                        "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;", false);
                                } else {
                                    // Gate Component decoration to the configured
                                    // player before storing the rewritten argument.
                                    super.visitVarInsn(Opcodes.ALOAD, 2);
                                    super.visitVarInsn(Opcodes.ALOAD, 1);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                        "wrapComponentResult",
                                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
                                    super.visitTypeInsn(Opcodes.CHECKCAST, compType);
                                }
                                super.visitVarInsn(Opcodes.ASTORE, 2);
                            }
                        };
                    }
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        if (!hooked[0]) return null;

        byte[] result = cw.toByteArray();
        if (originalMajor > 65) {
            result[6] = (byte) ((originalMajor >> 8) & 0xFF);
            result[7] = (byte) (originalMajor & 0xFF);
        }
        // The first matching class is the renderer base (JVM class loading
        // initializes superclasses before subclasses).  Keeping that stable is
        // important: player/mob subclasses may also contain the scale constant,
        // but must not replace the base used by the recovery sweep.
        if (scaleClassName == null) scaleClassName = className;
        debugLog("[TrapGaintNametag] hooked nametag renderer: " + className
            + " (boolHooks=" + boolHooks.size() + ")");
        return result;
    }

    /** shouldShowName candidates for a class: prefer the (ref,double)->Z shape
     *  (modern overloads); else a UNIQUE (ref)->Z; else (ref)->Z bodies carrying
     *  both 32F and 64F distance constants (the legacy override fingerprint). */
    private static java.util.Set<String> qualifyingBools(java.util.Map<String, boolean[]> cands) {
        java.util.Set<String> refDouble = new java.util.HashSet<String>();
        java.util.Set<String> refOnly = new java.util.HashSet<String>();
        for (java.util.Map.Entry<String, boolean[]> e : cands.entrySet()) {
            if (e.getKey().endsWith(";D)Z")) refDouble.add(e.getKey());
            else refOnly.add(e.getKey());
        }
        if (!refDouble.isEmpty()) return refDouble;
        if (refOnly.size() == 1) return refOnly;
        java.util.Set<String> marked = new java.util.HashSet<String>();
        for (String k : refOnly) {
            boolean[] f = cands.get(k);
            if (f != null && f[0] && f[1]) marked.add(k);
        }
        return marked;
    }

    /** Retransform path for runtime-discovered renderer subclasses: hook only
     *  their shouldShowName-shaped methods. */
    private static byte[] transformBoolMethods(final String className, byte[] classfileBuffer) {
        byte[] patched = classfileBuffer.clone();
        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
        if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }

        final java.util.Map<String, boolean[]> boolCands = new java.util.HashMap<String, boolean[]>();
        ClassReader scan = new ClassReader(patched);
        scan.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, final String name, final String desc,
                                             String sig, String[] exc) {
                final boolean[] flags;
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_BRIDGE
                        | Opcodes.ACC_SYNTHETIC)) == 0
                    && desc.matches("\\(L(?!java/)[^;]+;D?\\)Z")) {
                    flags = new boolean[2];
                    boolCands.put(name + desc, flags);
                } else {
                    flags = null;
                }
                return flags == null ? null : new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitLdcInsn(Object v) {
                        if (v instanceof Float) {
                            float f = (Float) v;
                            if (f == 32.0F) flags[0] = true;
                            if (f == 64.0F) flags[1] = true;
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);

        final java.util.Set<String> boolHooks = qualifyingBools(boolCands);
        if (boolHooks.isEmpty()) return null;

        // Frame-proof injection: NO branches, NO local reads at returns.
        // Entry stashes the subject param (provably live there) in a
        // ThreadLocal; each IRETURN filters the result through a (Z)Z helper
        // that only touches the stack. Original stackmap frames survive
        // untouched (ASM shifts their offsets), so obfuscated chop_frames at
        // return sites — which broke an ALOAD-at-return — are irrelevant.
        ClassReader cr = new ClassReader(patched);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        final boolean[] hooked = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, final String name, final String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_BRIDGE
                        | Opcodes.ACC_SYNTHETIC)) == 0 && boolHooks.contains(name + desc)) {
                    hooked[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 1);   // subject param
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                "ntSubject", "(Ljava/lang/Object;)V", false);
                        }
                        @Override public void visitInsn(int opcode) {
                            if (opcode == Opcodes.IRETURN) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                    "ntResult", "(Z)Z", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        if (!hooked[0]) return null;

        byte[] result = cw.toByteArray();
        if (originalMajor > 65) {
            result[6] = (byte) ((originalMajor >> 8) & 0xFF);
            result[7] = (byte) (originalMajor & 0xFF);
        }
        debugLog("[TrapGaintNametag] own-name hook applied: " + className
            + " (" + boolHooks.size() + " methods)");
        return result;
    }

    // ==================== runtime side ====================

    private static String iconChar() {
        // A missing selection must leave the agent completely inert.  The old
        // fallback glyph armed injected calls even when no resource pack had
        // been installed, producing a missing-glyph square in vanilla fonts.
        return System.getProperty("trapgaint.nametag.char", "");
    }

    // Cached reflective strategy (resolved once per game).
    private static volatile java.lang.reflect.Method literalFactory; // static (String) -> Component
    private static volatile java.lang.reflect.Constructor<?> literalCtor; // 1.16-1.18 TextComponent(String)
    private static volatile boolean strategyBroken = false;

    /** Returns true if the object is a chat Component (named or obfuscated). */
    static boolean looksLikeComponent(Object o) {
        if (o == null) return false;
        // Rock-solid on 1.16-26.x, named or obfuscated: chat Component extends
        // com.mojang.brigadier.Message, and brigadier is never obfuscated.
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            if (implementsMessage(c)) return true;
        }
        return false;
    }

    /** Same test for a declared TYPE (fields declare the Component interface,
     *  which extends brigadier Message; getSuperclass on an interface is null,
     *  so walk it through implementsMessage directly). */
    static boolean looksLikeComponentClass(Class<?> t) {
        if (t == null || t.isPrimitive()) return false;
        if (t.getName().equals("com.mojang.brigadier.Message")) return true;
        for (Class<?> c = t; c != null; c = c.getSuperclass()) {
            if (implementsMessage(c)) return true;
        }
        return false;
    }

    private static boolean implementsMessage(Class<?> c) {
        // STRICT: brigadier Message only. A name-based "*Component*" shortcut
        // is a trap — ComponentContents etc. match the name but are not chat
        // components; wrapping one as the first sample made factory discovery
        // fail and permanently disabled the strategy before the real nametag
        // ever arrived (vanilla-only, since a named mob could render first).
        for (Class<?> i : c.getInterfaces()) {
            if (i.getName().equals("com.mojang.brigadier.Message")) return true;
            if (implementsMessage(i)) return true;
        }
        return false;
    }

    /** Builds a Component holding the icon glyph, using only live-object reflection. */
    private static Object makeIconComponent(Object sample, String text) throws Exception {
        if (literalFactory != null) return literalFactory.invoke(null, text);
        if (literalCtor != null) return literalCtor.newInstance(text);

        // Modern (1.19+): the Component interface (which extends the never-
        // obfuscated com.mojang.brigadier.Message) exposes static factories
        // (String) -> Component. A candidate is a REAL literal factory iff its
        // result implements Message and Message.getString() echoes the input —
        // this rejects ResourceLocation.parse and friends that share the shape.
        java.util.List<Class<?>> ifaces = new java.util.ArrayList<Class<?>>();
        collectInterfaces(sample.getClass(), ifaces);
        for (Class<?> iface : ifaces) {
            for (java.lang.reflect.Method m : iface.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 1 || pt[0] != String.class) continue;
                if (m.getReturnType() == String.class || m.getReturnType().isPrimitive()) continue;
                try {
                    Object r = m.invoke(null, "trapgaint_probe");
                    if (r == null || !looksLikeComponent(r)) continue;
                    if (!"trapgaint_probe".equals(messageGetString(r))) continue;
                    literalFactory = m;
                    return m.invoke(null, text);
                } catch (Throwable ignored) {}
            }
        }

        // Legacy (1.16-1.18): TextComponent(String) — the sample component's own
        // class (player names are TextComponents) has a (String) constructor.
        try {
            java.lang.reflect.Constructor<?> c = sample.getClass().getConstructor(String.class);
            Object r = c.newInstance("trapgaint_probe");
            if (looksLikeComponent(r) && "trapgaint_probe".equals(messageGetString(r))) {
                literalCtor = c;
                return c.newInstance(text);
            }
        } catch (Throwable ignored) {}
        throw new NoSuchMethodException("no component factory found");
    }

    private static void collectInterfaces(Class<?> c, java.util.List<Class<?>> out) {
        for (; c != null; c = c.getSuperclass()) {
            for (Class<?> i : c.getInterfaces()) {
                if (!out.contains(i)) { out.add(i); collectInterfaces0(i, out); }
            }
        }
    }

    private static void collectInterfaces0(Class<?> i, java.util.List<Class<?>> out) {
        for (Class<?> p : i.getInterfaces()) {
            if (!out.contains(p)) { out.add(p); collectInterfaces0(p, out); }
        }
    }

    /** Invokes com.mojang.brigadier.Message.getString() — un-obfuscated on every version. */
    private static String messageGetString(Object comp) {
        try {
            Class<?> msg = Class.forName("com.mojang.brigadier.Message", false,
                comp.getClass().getClassLoader());
            if (!msg.isInstance(comp)) return null;
            return (String) msg.getMethod("getString").invoke(comp);
        } catch (Throwable t) {
            return null;
        }
    }

    private static volatile String configuredPlayerName;

    private static String playerName() {
        String cached = configuredPlayerName;
        if (cached != null) return cached;
        String name = System.getProperty("trapgaint.player.name", "").trim();
        if (name.isEmpty()) {
            // Compatibility with launchers predating the explicit system property.
            try {
                String command = System.getProperty("sun.java.command", "");
                int start = command.indexOf("--username ");
                if (start >= 0) {
                    String rest = command.substring(start + "--username ".length());
                    int end = rest.indexOf(" --");
                    name = (end >= 0 ? rest.substring(0, end) : rest).trim();
                }
            } catch (Throwable ignored) {}
        }
        configuredPlayerName = name;
        return name;
    }

    private static String profileName(Object subject) {
        Object profile = profileObject(subject);
        if (profile == null) return null;
        try {
            for (String methodName : new String[] {"getName", "name"}) {
                try {
                    Object name = profile.getClass().getMethod(methodName).invoke(profile);
                    if (name instanceof String && !((String) name).isEmpty()) return (String) name;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String profileUuid(Object subject) {
        Object profile = profileObject(subject);
        if (profile == null) return null;
        try {
            // Authlib <= 6 exposes getId(), while authlib 7 records expose id().
            for (String methodName : new String[] {"getId", "id"}) {
                try {
                    Object id = profile.getClass().getMethod(methodName).invoke(profile);
                    if (id instanceof java.util.UUID) return id.toString();
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object profileObject(Object subject) {
        if (subject == null) return null;
        try {
            for (java.lang.reflect.Method method : subject.getClass().getMethods()) {
                if (method.getParameterCount() != 0 || !method.getReturnType().getName()
                        .equals("com.mojang.authlib.GameProfile")) continue;
                try {
                    Object profile = method.invoke(subject);
                    if (profile != null) return profile;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String normalizedUuid(String value) {
        return value == null ? "" : value.replace("-", "").trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isNameCharacter(char value) {
        return Character.isLetterOrDigit(value) || value == '_';
    }

    private static boolean isLocalLabel(String label) {
        String wanted = playerName();
        if (label == null || wanted.isEmpty()) return false;
        String haystack = label.toLowerCase(java.util.Locale.ROOT);
        String needle = wanted.toLowerCase(java.util.Locale.ROOT);
        int from = 0;
        while (true) {
            int at = haystack.indexOf(needle, from);
            if (at < 0) return false;
            int end = at + needle.length();
            boolean left = at == 0 || !isNameCharacter(haystack.charAt(at - 1));
            boolean right = end == haystack.length() || !isNameCharacter(haystack.charAt(end));
            if (left && right) return true;
            from = at + 1;
        }
    }

    private static boolean isLocalPlayer(Object subject, String label) {
        if (subject == null || !isPlayerish(subject)) return false;
        String wanted = playerName();
        if (wanted.isEmpty()) return false;
        String expectedUuid = normalizedUuid(System.getProperty("trapgaint.player.uuid", ""));
        String actualUuid = normalizedUuid(profileUuid(subject));
        if (!expectedUuid.isEmpty() && !actualUuid.isEmpty()) {
            return expectedUuid.equals(actualUuid);
        }
        String profile = profileName(subject);
        if (profile != null) return wanted.equalsIgnoreCase(profile);
        return isLocalLabel(label);
    }

    /** Stack-friendly helper used at Component-return sites: the original value
     *  is already on the operand stack, followed by the source entity/state. */
    public static Object wrapComponentResult(Object original, Object subject) {
        try {
            String label = looksLikeComponent(original) ? messageGetString(original) : null;
            if (!isLocalPlayer(subject, label)) return original;
            return wrapComponent(original);
        } catch (Throwable ignored) {
            return original;
        }
    }

    /**
     * Called from injected bytecode. Prepends the icon glyph component to a
     * nametag Component; returns the input unchanged for non-Components,
     * already-wrapped values, or any reflective failure.
     */
    public static Object wrapComponent(Object original) {
        try {
            if (original == null || strategyBroken) return original;
            if (!"true".equals(System.getProperty("trapgaint.nametag.enabled", "true"))) return original;
            if (!looksLikeComponent(original)) return original;
            String icon = iconChar();
            if (icon.isEmpty()) return original; // no nametag selected
            // Component.toString() is implementation-specific and some modern
            // versions omit literal contents.  Prefer the stable brigadier
            // Message text so a state-field hook plus render-argument hook cannot
            // prepend the icon twice.
            String origStr = messageGetString(original);
            if (origStr == null) origStr = String.valueOf(original);
            if (origStr.contains(icon)) return original; // already wrapped (double-hook guard)

            Object iconComp = makeIconComponent(original, icon + " ");
            // Attach the original as a sibling: the no-arg method returning
            // java.util.List on a Component is getSiblings() in every version.
            for (java.lang.reflect.Method m : iconComp.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && java.util.List.class.isAssignableFrom(m.getReturnType())
                    && !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                    try {
                        @SuppressWarnings("unchecked")
                        java.util.List<Object> siblings = (java.util.List<Object>) m.invoke(iconComp);
                        if (siblings != null && siblings.isEmpty()) {
                            siblings.add(original);
                            if (!loggedOnce) {
                                loggedOnce = true;
                                debugLog("[TrapGaintNametag] first nametag wrapped OK via "
                                    + iconComp.getClass().getName());
                            }
                            return iconComp;
                        }
                    } catch (Throwable ignored) {}
                }
            }
            return original;
        } catch (Throwable t) {
            // Don't kill the strategy on one bad sample (e.g. an exotic
            // Component subtype early in the session): factory discovery may
            // succeed with the next nametag that comes through. Only give up
            // after repeated distinct failures.
            if (++wrapFailures >= 20) strategyBroken = true;
            if (wrapFailures <= 3 || strategyBroken) {
                debugLog("[TrapGaintNametag] wrap failed (" + wrapFailures + "): " + t
                    + (strategyBroken ? " — disabled" : ""));
            }
            return original;
        }
    }

    private static volatile int wrapFailures = 0;
    private static volatile boolean loggedOnce = false;

    /** Raw-String equivalent of wrapComponent for Minecraft 1.14.x. */
    public static String wrapLegacyString(Object subject, String original) {
        try {
            if (original == null || original.isEmpty()) return original;
            if (!"true".equals(System.getProperty("trapgaint.nametag.enabled", "true"))) return original;
            String icon = iconChar();
            if (icon.isEmpty() || original.contains(icon) || !isLocalPlayer(subject, original)) return original;
            if (!loggedOnce) {
                loggedOnce = true;
                debugLog("[TrapGaintNametag] first 1.14.x nametag wrapped OK");
            }
            return icon + " " + original;
        } catch (Throwable ignored) {
            return original;
        }
    }

    private static boolean isPlayerish(Object subject) {
        if (subject == null) return false;
        Class<?> cls = subject.getClass();
        Boolean player = PLAYERISH.get(cls);
        if (player != null) return player.booleanValue();
        player = Boolean.FALSE;
        for (Class<?> k = cls; k != null && !player.booleanValue(); k = k.getSuperclass()) {
            String name = k.getSimpleName();
            if (name.contains("Player") || name.contains("Avatar")) player = Boolean.TRUE;
        }
        if (!player.booleanValue()) {
            for (java.lang.reflect.Method method : cls.getMethods()) {
                if (method.getParameterCount() == 0 && method.getReturnType().getName()
                        .equals("com.mojang.authlib.GameProfile")) {
                    player = Boolean.TRUE;
                    break;
                }
            }
        }
        PLAYERISH.put(cls, player);
        return player.booleanValue();
    }

    static void debugLog(String msg) {
        try {
            String stamp = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
            String home = System.getProperty("user.home");
            java.io.File f = new java.io.File(home, "trapgaint_debug.log");
            java.io.FileWriter fw = new java.io.FileWriter(f, true);
            fw.write("[" + stamp + "] " + msg + "\n");
            fw.close();
        } catch (Throwable ignored) {}
        System.err.println(msg);
    }

    private NametagAgent() {}

    /** Offline verification tool: pass class files; prints which ones the
     *  transformer would hook and verifies the output bytecode structure. */
    public static void main(String[] args) throws Exception {
        for (String path : args) {
            byte[] buf = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path));
            byte[] out = null;
            String className = new ClassReader(patchedCopy(buf)).getClassName();
            try {
                if (isLegacy114Renderer(className)) {
                    out = transformLegacy114Renderer(className, buf);
                } else if (isLegacy114BoolRenderer(className)) {
                    out = transformLegacy114BoolRenderer(className, buf);
                } else {
                    out = transformIfNametagRenderer(className, buf);
                }
            } catch (Throwable t) {
                System.out.println("ERROR " + path + ": " + t);
                continue;
            }
            if (out != null) {
                // sanity: result must re-parse cleanly
                new ClassReader(patchedCopy(out)).accept(
                    new ClassVisitor(Opcodes.ASM9) {}, 0);
                System.out.println("HOOKED " + path + " (" + buf.length + " -> " + out.length + " bytes)");
            } else {
                // not the base renderer: try the subclass own-name path
                byte[] b2 = transformBoolMethods(path, buf);
                if (b2 != null) {
                    new ClassReader(patchedCopy(b2)).accept(
                        new ClassVisitor(Opcodes.ASM9) {}, 0);
                    System.out.println("BOOLHOOK " + path + " (" + buf.length + " -> " + b2.length + " bytes)");
                    if (args.length > 1 && "--emit".equals(args[args.length - 1])) {
                        // handled by caller
                    }
                    java.nio.file.Files.write(java.nio.file.Paths.get(path + ".boolhooked"), b2);
                }
            }
        }
    }

    private static byte[] patchedCopy(byte[] b) {
        byte[] p = b.clone();
        int major = ((p[6] & 0xFF) << 8) | (p[7] & 0xFF);
        if (major > 65) { p[6] = 0; p[7] = 65; }
        return p;
    }
}
