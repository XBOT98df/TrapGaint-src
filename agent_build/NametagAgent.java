package org.trapgaint.nametag;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

/**
 * TrapGaint Nametag Agent — prepends the launcher-selected nametag icon glyph
 * (a private-use char mapped to the icon PNG through a resource bridge) to
 * in-game nametag text.
 *
 * The glyph is only ever delivered through such a bridge — exactly like every
 * other client resource. No resource pack is generated and options.txt is
 * never enabled, so nothing shows up in Minecraft's pack picker. Two bridges
 * exist, and both answer the same two paths (font/default.json and
 * textures/font/trapgaint_nametag.png):
 *   - the client agent's, used whenever that agent runs this launch;
 *   - this agent's own, for vanilla/Forge/Fabric/Quilt launches without it:
 *     the vanilla resource pack's getResource/listResources are hooked and
 *     answered from memory (see the "own resource bridge" section).
 * With neither bridge live the icon simply stays off and vanilla nametags are
 * untouched.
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
    /** Reserved selection whose glyph is a user upload rather than a packaged
     *  asset; the launcher passes its file through CUSTOM_PATH_PROPERTY. */
    static final String CUSTOM_ID = "custom";
    static final String CUSTOM_PATH_PROPERTY = "trapgaint.nametag.custom";
    static final String SCALE_PROPERTY = "trapgaint.nametag.scale";
    /** The launcher normalizes uploads to a few KB, so anything near this is
     *  already a stale or hand-edited file rather than a real glyph. */
    private static final long MAX_CUSTOM_ICON_BYTES = 2L * 1024 * 1024;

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
        // Install the glyph through a resource bridge: only if one is live do we
        // set the glyph property that arms wrapComponent. Icon id comes from the
        // launcher (-Dtrapgaint.nametag.id) or ~/.trapgaint/nametag.txt; the
        // reserved id "custom" takes its PNG from -Dtrapgaint.nametag.custom.
        try {
            String iconId = iconId();
            // Earlier builds shipped the glyph as a generated resource pack.
            // Drop that leftover on every launch so no stale entry stays in the
            // pack picker or options.txt; the user's own packs are untouched.
            disableInOptions();
            removeGeneratedPack();
            if (isLegacyFontVersion()) {
                // 1.8-1.12 predate font providers entirely, so the glyph rides
                // the legacy unicode page instead. Same rule as every other
                // path: armed only once the game has read what we serve.
                System.clearProperty("trapgaint.nametag.char");
                removeInternalResources();
                if (!iconId.isEmpty() && !installLegacyBridge(iconId, inst)) {
                    debugLog("[TrapGaintNametag] legacy glyph unavailable; icon disabled");
                }
            } else if (!nametagVersionEligible()) {
                // 1.13 alone is left out: it dropped the legacy unicode pages
                // and its font format never shipped in a build to verify against.
                System.clearProperty("trapgaint.nametag.char");
                debugLog("[TrapGaintNametag] unsupported on " + runningVersion() + "; disabled");
            } else if (!iconId.isEmpty() && installInternalResources(iconId)) {
                System.setProperty("trapgaint.nametag.char", GLYPH);
            } else if (!iconId.isEmpty() && installOwnBridge(iconId, inst)) {
                // No client agent this launch: our own bridge serves the glyph
                // and arms it only once the game has actually read the merged
                // font definition through that bridge, so a bridge that never
                // gets asked leaves plain nametags instead of empty squares.
                System.clearProperty("trapgaint.nametag.char");
                removeInternalResources();
            } else {
                // Either the selection was cleared or no resource bridge is
                // available on this launch: leave vanilla nametags alone.
                removeInternalResources();
                System.clearProperty("trapgaint.nametag.char");
                if (!iconId.isEmpty()) {
                    debugLog("[TrapGaintNametag] no resource bridge available; icon disabled");
                }
            }
        } catch (Throwable t) {
            debugLog("[TrapGaintNametag] icon install failed (disabled): " + t);
        }
        debugLog("[TrapGaintNametag] agent loaded, icon=" + iconId()
            + " glyph=" + (iconChar().isEmpty() ? "pending bridge" : "armed"));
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
                    if (isLegacyFontVersion()) {
                        return transformLegacyRenderer(className, buf);
                    }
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
        installCapeAnimator(inst);
        // 1.14 has explicit per-patch and loader-namespace hooks below, and
        // 1.8-1.12 hook the base renderer plus its subclasses as they load
        // (superclasses always load first). Neither sets scaleClassName, so the
        // modern recovery sweep is unnecessary for both.
        if (!isLegacy114Version() && !isLegacyFontVersion()) startSubclassSweep();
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
    private static final ThreadLocal<Object> COMPONENT_SUBJECT = new ThreadLocal<Object>();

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

    // ==================== icon resource side ====================

    /** Installs the glyph through the client agent's built-in resource bridge —
     *  the only delivery path, so the implementation never reaches Minecraft's
     *  pack picker. Returns false when no bridge is present on this launch. */
    private static boolean installInternalResources(String iconId) throws Exception {
        String iconsDir = System.getProperty("trapgaint.icons.dir", "");
        if (iconsDir.isEmpty()) return false;
        byte[] png = readIcon(iconId);
        byte[] vanillaJson = readSystemResource(FONT_PATH);
        if (png == null || vanillaJson == null) return false;

        String merged = mergeFontProviders(new String(vanillaJson, "UTF-8"));
        if (merged == null) return false;

        java.io.File dir = new java.io.File(iconsDir);
        writeFile(new java.io.File(dir, PACK_NAME + ".png"), png);
        writeFile(new java.io.File(dir, PACK_NAME + "_default.json"), merged.getBytes("UTF-8"));
        System.setProperty("trapgaint.nametag.internal", "true");
        debugLog("[TrapGaintNametag] internal resources installed with icon " + iconId);
        return true;
    }

    /** Splices our bitmap provider into the vanilla font definition's providers
     *  array. Returns null when the document has no array to splice into. */
    private static String mergeFontProviders(String json) {
        int providers = json.indexOf("\"providers\"");
        int array = providers < 0 ? -1 : json.indexOf('[', providers);
        if (array < 0) return null;
        int next = array + 1;
        while (next < json.length() && Character.isWhitespace(json.charAt(next))) next++;
        float scale = nametagScale();
        int height = Math.min(9, Math.max(1, Math.round(8.0F * scale)));
        int ascent = Math.min(height, Math.max(1, Math.round(7.0F * scale)));
        String provider = "{\"type\":\"bitmap\",\"file\":\"minecraft:font/"
            + PACK_NAME + ".png\",\"ascent\":" + ascent + ",\"height\":" + height
            + ",\"chars\":[\"\\uE000\"]}";
        return json.substring(0, array + 1) + provider
            + (next < json.length() && json.charAt(next) == ']' ? "" : ",")
            + json.substring(array + 1);
    }

    private static float nametagScale() {
        try {
            int percent = Integer.parseInt(System.getProperty(SCALE_PROPERTY, "100").trim());
            percent = Math.max(20, Math.min(150, percent));
            // The UI's upper range must be visible in game, but applying 150%
            // literally would turn the normal 8px bitmap glyph into 12px and
            // draw it outside vanilla's y=-1..8 nametag background. Compress
            // only the enlargement range: 150% becomes 112.5% (9px), the
            // largest line box fully enclosed by that strip. Shrinks stay exact.
            float safePercent = percent <= 100
                ? percent : 100.0F + (percent - 100) * 0.25F;
            return safePercent / 100.0F;
        } catch (Throwable ignored) {
            return 1.0F;
        }
    }

    private static byte[] readSystemResource(String path) throws Exception {
        java.io.InputStream is = ClassLoader.getSystemResourceAsStream(path);
        if (is == null) return null;
        return readAll(is);
    }

    private static byte[] readAll(java.io.InputStream is) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        is.close();
        return bos.toByteArray();
    }

    private static void removeInternalResources() {
        System.clearProperty("trapgaint.nametag.internal");
        String iconsDir = System.getProperty("trapgaint.icons.dir", "");
        if (iconsDir.isEmpty()) return;
        try { new java.io.File(iconsDir, PACK_NAME + ".png").delete(); } catch (Throwable ignored) {}
        try { new java.io.File(iconsDir, PACK_NAME + "_default.json").delete(); } catch (Throwable ignored) {}
    }

    /** Deletes the folder resource pack older builds generated in
     *  <gameDir>/resourcepacks/. The glyph now rides the internal bridge only. */
    private static void removeGeneratedPack() {
        try {
            java.io.File packDir = new java.io.File(gameDir(), "resourcepacks/" + PACK_NAME);
            if (!packDir.exists()) return;
            java.nio.file.Path path = packDir.toPath();
            if (java.nio.file.Files.isSymbolicLink(path)) {
                java.nio.file.Files.deleteIfExists(path);
                return;
            }
            java.nio.file.Files.walkFileTree(path, new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                @Override public java.nio.file.FileVisitResult visitFile(
                        java.nio.file.Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                        throws java.io.IOException {
                    java.nio.file.Files.deleteIfExists(file);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult postVisitDirectory(
                        java.nio.file.Path dir, java.io.IOException error) throws java.io.IOException {
                    if (error != null) throw error;
                    java.nio.file.Files.deleteIfExists(dir);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (Throwable ignored) {}
    }

    private static String runningVersion() {
        String version = System.getProperty("trapgaint.mc.version", "");
        if (version.isEmpty()) version = System.getProperty("dragon.mc.version", "");
        return version;
    }

    /** Drops our own "file/<pack>" entry — and any incompatibility approval for
     *  it — from options.txt, so a pack generated by an older build no longer
     *  loads. Every other entry the user selected is left exactly as it is. */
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

    /** The PNG for a selection. Both bridges resolve icons through here so the
     *  two delivery paths cannot disagree about what a selection means. */
    private static byte[] readIcon(String iconId) throws Exception {
        if (CUSTOM_ID.equals(iconId)) {
            byte[] custom = readCustomIcon();
            if (custom == null) {
                debugLog("[TrapGaintNametag] custom icon unavailable; icon disabled");
            }
            return custom;
        }
        return readOwnResource("nametag_assets/" + iconId + ".png");
    }

    /** The uploaded glyph, read from the file the launcher points us at. Anything
     *  odd — property absent, file gone, not a PNG, implausible size — disables
     *  the icon instead of handing the texture loader something it chokes on. */
    private static byte[] readCustomIcon() {
        java.io.InputStream in = null;
        try {
            String path = System.getProperty(CUSTOM_PATH_PROPERTY, "").trim();
            if (path.isEmpty()) return null;
            java.io.File file = new java.io.File(path);
            if (!file.isFile()) return null;
            long size = file.length();
            if (size < 8 || size > MAX_CUSTOM_ICON_BYTES) return null;
            in = new java.io.FileInputStream(file);
            byte[] data = readAll(in);
            return isPng(data) ? data : null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean isPng(byte[] data) {
        if (data == null || data.length < 8) return false;
        return (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G'
            && data[4] == '\r' && data[5] == '\n' && data[6] == 0x1A && data[7] == '\n';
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
        return readAll(is);
    }

    private static void writeFile(java.io.File f, byte[] data) throws Exception {
        java.io.FileOutputStream out = new java.io.FileOutputStream(f);
        out.write(data);
        out.close();
    }

    // ==================== own resource bridge ====================

    // Used on launches without the client agent (vanilla/Forge/Fabric/Quilt).
    // Minecraft's own resource pack is hooked so it answers our two paths from
    // memory; nothing is written to disk and no pack is registered anywhere.
    // Everything here is inert unless the bridge is live.
    static final String FONT_PATH = "assets/minecraft/font/default.json";
    // Fabric and Quilt need this jar on the game classpath so Knot can resolve
    // the injected calls, and Knot then defines its OWN copy of this class from
    // that entry: the copy the game calls into is not the copy premain set up,
    // so the bridge's bytes are handed over through system properties, the one
    // store every classloader shares (base64 keeps them plain Strings, which
    // nothing that walks the property table can trip over).
    private static final String SHARED_ICON = "trapgaint.nametag.shared.icon";
    private static final String SHARED_FONT = "trapgaint.nametag.shared.font";

    private static volatile boolean ownBridge;
    private static volatile byte[] iconPng;
    private static volatile byte[] fontJson;      // merged definition, cached
    private static volatile boolean fontUnusable; // vanilla json had no providers array
    private static volatile boolean fontServed;   // game actually read our definition
    private static volatile boolean iconServed;   // game actually read our texture
    private static volatile boolean adoptChecked; // shared state looked up once
    /** The version's IoSupplier type, learned from any value the pack lists, so
     *  a font entry whose supplier hides its interfaces can still be replaced. */
    private static volatile Class<?> supplierIface;
    private static final java.util.Set<String> bridgeGaps =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static volatile ClassLoader gameLoader;
    private static volatile java.io.File gameArchive;
    /** Internal names of the vanilla pack class, learned from the builder. */
    private static final java.util.Set<String> packClassNames =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** Arms our own bridge: keeps the icon bytes and hooks the vanilla pack.
     *  Returns false when the selected icon cannot be resolved on this launch. */
    private static boolean installOwnBridge(String iconId, Instrumentation inst) {
        byte[] png;
        try {
            png = readIcon(iconId);
        } catch (Throwable t) {
            png = null;
        }
        if (png == null) return false;
        iconPng = png;
        ownBridge = true;
        publish(SHARED_ICON, png);
        System.setProperty("trapgaint.nametag.bridge", "true");
        installResourceBridge(inst);
        debugLog("[TrapGaintNametag] own resource bridge installed with icon " + iconId);
        return true;
    }

    private static void publish(String key, byte[] data) {
        if (data == null) return;
        try {
            System.setProperty(key, javaBase64().encodeToString(data));
        } catch (Throwable ignored) {}
    }

    private static byte[] shared(String key) {
        try {
            String encoded = System.getProperty(key);
            if (encoded == null || encoded.isEmpty()) return null;
            return javaBase64Decoder().decode(encoded);
        } catch (Throwable t) {
            return null;
        }
    }

    private static java.util.Base64.Encoder javaBase64() {
        return java.util.Base64.getEncoder();
    }

    private static java.util.Base64.Decoder javaBase64Decoder() {
        return java.util.Base64.getDecoder();
    }

    /** True in the copy premain set up, and in any other copy of this class the
     *  game's own loader defined for the injected calls: that one adopts the
     *  bytes the first copy published instead of serving nothing at all. */
    private static boolean bridgeLive() {
        if (ownBridge) return true;
        if (adoptChecked) return false;
        adoptChecked = true;
        // Only the own-bridge path publishes, so an empty slot means either no
        // bridge this launch (client agent, or icon off) or this copy is it.
        byte[] png = shared(SHARED_ICON);
        String how = "published bytes";
        if (png == null) {
            if (!"true".equals(System.getProperty("trapgaint.nametag.bridge"))) return false;
            // Publishing is the only shared channel, so if it ever fails the jar
            // is still on this loader's classpath — that is where it came from.
            // A custom glyph is a file rather than a jar entry, but readIcon
            // resolves either from this copy just as well.
            try {
                png = readIcon(iconId());
            } catch (Throwable ignored) {}
            if (png == null) return false;
            how = "its own copy of the jar";
        }
        iconPng = png;
        ownBridge = true;
        debugLog("[TrapGaintNametag] bridge state adopted from " + how
            + " by a second copy of this agent (loader "
            + describeLoader(NametagAgent.class.getClassLoader()) + ")");
        return true;
    }

    private static String describeLoader(ClassLoader loader) {
        return loader == null ? "bootstrap" : loader.getClass().getName();
    }

    /** Sets the glyph property once the game has actually read our merged font
     *  definition through the bridge — never merely because the vanilla document
     *  is readable. A glyph armed without its provider behind it renders as a
     *  missing-glyph square, which is worse than no icon at all, so proof of
     *  service is the gate. iconChar() reads the property per render and fonts
     *  load during the startup reload, so arming this late is still in time. */
    private static void armGlyph() {
        if (!bridgeLive()) return;
        if (GLYPH.equals(System.getProperty("trapgaint.nametag.char"))) return;
        if (mergedFontJson() == null) return;
        System.setProperty("trapgaint.nametag.char", GLYPH);
        debugLog("[TrapGaintNametag] glyph armed: game read the merged font through the bridge");
    }

    /** A fallback the game survives silently but the icon does not: without a
     *  line here the only symptom is a missing icon, with no trace anywhere. */
    private static void bridgeGap(String what) {
        if (!bridgeGaps.add(what)) return;
        debugLog("[TrapGaintNametag] bridge gap: " + what);
    }

    /** Vanilla font definition with our bitmap provider spliced in, or null
     *  while the vanilla document is still unreachable (retried on each call).
     *  The merged bytes are shared with every other copy of this class in the
     *  JVM, so whichever copy the game calls into serves the same document. */
    private static synchronized byte[] mergedFontJson() {
        if (fontJson != null) return fontJson;
        byte[] published = shared(SHARED_FONT);
        if (published != null) {
            fontJson = published;
            return fontJson;
        }
        if (fontUnusable) return null;
        byte[] vanilla = vanillaFontJson();
        if (vanilla == null) {
            bridgeGap("vanilla " + FONT_PATH + " unreadable");
            return null;
        }
        try {
            String merged = mergeFontProviders(new String(vanilla, "UTF-8"));
            if (merged == null) {
                fontUnusable = true;
                bridgeGap("vanilla font document has no providers array");
                return null;
            }
            fontJson = merged.getBytes("UTF-8");
            publish(SHARED_FONT, fontJson);
            return fontJson;
        } catch (Throwable t) {
            fontUnusable = true;
            debugLog("[TrapGaintNametag] font merge failed: " + t);
            return null;
        }
    }

    /** Reads a vanilla asset without going through the resource manager: the app
     *  classloader covers vanilla/Forge, the game classloader and the pack's own
     *  archive cover Fabric/Quilt, where the game jar is not on the system
     *  classpath. */
    private static byte[] vanillaFontJson() {
        return vanillaAsset(FONT_PATH);
    }

    private static byte[] vanillaAsset(String path) {
        try {
            byte[] fromSystem = readSystemResource(path);
            if (fromSystem != null) return fromSystem;
        } catch (Throwable ignored) {}
        ClassLoader[] loaders = {
            gameLoader,
            // In the copy Knot defined for the injected calls this IS the game
            // loader, and it is the only one that can see the game jar.
            NametagAgent.class.getClassLoader(),
            Thread.currentThread().getContextClassLoader(),
        };
        for (ClassLoader loader : loaders) {
            if (loader == null) continue;
            try {
                java.io.InputStream is = loader.getResourceAsStream(path);
                if (is != null) return readAll(is);
            } catch (Throwable ignored) {}
        }
        java.io.File archive = gameArchive;
        if (archive != null && archive.isFile()) {
            java.util.zip.ZipFile zip = null;
            try {
                zip = new java.util.zip.ZipFile(archive);
                java.util.zip.ZipEntry entry = zip.getEntry(path);
                if (entry != null) return readAll(zip.getInputStream(entry));
            } catch (Throwable ignored) {
            } finally {
                if (zip != null) {
                    try { zip.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    /** The two — and only two — resources this bridge answers. */
    private static byte[] overrideBytes(String path) {
        if (path == null || !bridgeLive()) return null;
        if (isLegacyFontVersion()) {
            // Exact tails, unlike the modern paths below: the resource manager
            // asks for the ".mcmeta" sibling of everything it reads, and handing
            // a PNG back for that would break the read it belongs to.
            if (path.endsWith(LEGACY_SIZES_PATH)) return legacyGlyphSizes();
            if (path.endsWith(LEGACY_PAGE_PATH)) return legacyGlyphPage();
            return null;
        }
        if (isFontPath(path)) return mergedFontJson();
        if (path.contains("textures/font/" + PACK_NAME + ".png")) return iconPng;
        return null;
    }

    private static boolean isFontPath(String path) {
        return path != null && path.contains("font/default.json");
    }

    /** Called where our bytes actually reach the game — the only proof the
     *  bridge is live. Reading the merged definition is what makes the glyph
     *  safe to draw; the icon request only follows once the provider that
     *  definition declares is already loading. */
    private static void served(String path) {
        if (isLegacyFontVersion()) {
            boolean sizes = path.endsWith(LEGACY_SIZES_PATH);
            if (sizes ? sizesServed : iconServed) return;
            if (sizes) sizesServed = true; else iconServed = true;
            debugLog("[TrapGaintNametag] bridge served "
                + (sizes ? "patched glyph widths" : "glyph page") + " for " + path);
            if (sizes) armLegacyGlyph();
            return;
        }
        boolean font = isFontPath(path);
        if (font ? fontServed : iconServed) return;
        if (font) {
            fontServed = true;
        } else {
            iconServed = true;
        }
        debugLog("[TrapGaintNametag] bridge served "
            + (font ? "merged font definition" : "icon texture") + " for " + path);
        if (font) armGlyph();
    }

    /** Injected into the vanilla pack's raw-InputStream getResource (1.14-1.18.2).
     *  null means "no override", so the game reads its own file. */
    public static java.io.InputStream ntStream(String path) {
        try {
            byte[] data = overrideBytes(path);
            if (data == null) return null;
            served(path);
            return new java.io.ByteArrayInputStream(data);
        } catch (Throwable t) {
            return null;
        }
    }

    /** The 1.14-1.18.2 resource manager asks hasResource() before it ever calls
     *  getResource(), and the icon path has no file behind it, so this has to
     *  answer for it — otherwise the texture is simply never requested. */
    public static boolean ntHasResource(String path) {
        try {
            return overrideBytes(path) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Same for 1.19.3+, where getResource hands back the version's IoSupplier.
     *  The interface arrives as a class constant loaded from the pack's own
     *  constant pool, so no class name has to be resolved by hand. */
    public static Object ntIoSupplier(String path, Class<?> iface) {
        try {
            byte[] data = overrideBytes(path);
            if (data == null) return null;
            if (iface == null) {
                bridgeGap("no IoSupplier type for " + path);
                return null;
            }
            if (supplierIface == null) supplierIface = iface;
            return supplierProxy(iface, data, path);
        } catch (Throwable t) {
            debugLog("[TrapGaintNametag] IoSupplier override failed: " + t);
            return null;
        }
    }

    /** Same, for bytecode emitted by earlier builds that passed the name. */
    public static Object ntIoSupplier(String path, String ifaceInternal) {
        Class<?> iface = loadIface(ifaceInternal);
        if (iface == null) bridgeGap("unresolvable IoSupplier " + ifaceInternal);
        return ntIoSupplier(path, iface);
    }

    /** Wraps the pack's listing callback so the default-font entry it reports
     *  during a resource reload carries our merged definition. 1.19.3+ enumerates
     *  fonts through the listing, not getResource, so this is the path that
     *  decides whether the icon exists at all. */
    public static Object ntResourceOutput(final Object output, Class<?> iface) {
        try {
            if (output == null || !bridgeLive()) return output;
            if (iface == null) {
                bridgeGap("no ResourceOutput type; listing left untouched");
                return output;
            }
            return java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(),
                new Class[]{iface}, new java.lang.reflect.InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args)
                            throws Throwable {
                        String name = method.getName();
                        boolean noArgs = args == null || args.length == 0;
                        if (name.equals("toString") && noArgs) return "trapgaint-nametag-output";
                        if (name.equals("hashCode") && noArgs) {
                            return Integer.valueOf(System.identityHashCode(proxy));
                        }
                        if (name.equals("equals") && args != null && args.length == 1) {
                            return Boolean.valueOf(proxy == args[0]);
                        }
                        if (args != null && args.length == 2 && args[0] != null && args[1] != null) {
                            if (supplierIface == null) supplierTypeOf(args[1]);
                            if (args[0].toString().contains("font/default.json")) {
                                substituteFontSupplier(args);
                            }
                        }
                        method.setAccessible(true);
                        return method.invoke(output, args);
                    }
                });
        } catch (Throwable t) {
            debugLog("[TrapGaintNametag] resource-output bridge failed: " + t);
            return output;
        }
    }

    /** Same, for bytecode emitted by earlier builds that passed the name. */
    public static Object ntResourceOutput(Object output, String ifaceInternal) {
        Class<?> iface = loadIface(ifaceInternal);
        if (iface == null) bridgeGap("unresolvable ResourceOutput " + ifaceInternal);
        return ntResourceOutput(output, iface);
    }

    /** Replaces the listed font supplier in place. The callback is a generic
     *  BiConsumer, so reflection reports Object for the value; the live lambda
     *  still implements the version's IoSupplier, so recover it from there. */
    private static void substituteFontSupplier(Object[] args) {
        try {
            byte[] data = mergedFontJson();
            if (data == null) {
                bridgeGap("merged font unavailable while listing " + args[0]);
                return;
            }
            Class<?> supplierType = supplierTypeOf(args[1]);
            if (supplierType == null) {
                bridgeGap("IoSupplier interface unavailable; using vanilla font");
                return;
            }
            args[1] = supplierProxy(supplierType, data, String.valueOf(args[0]));
            debugLog("[TrapGaintNametag] listed font entry " + args[0] + " replaced");
        } catch (Throwable t) {
            debugLog("[TrapGaintNametag] font listing override skipped: " + t);
        }
    }

    /** The most derived interface of a listed value that declares get(): the
     *  version's IoSupplier. A parent would fail the game's own cast, so the
     *  direct interface is preferred and remembered for later entries. */
    private static Class<?> supplierTypeOf(Object value) {
        if (value == null) return supplierIface;
        for (Class<?> c = value.getClass(); c != null; c = c.getSuperclass()) {
            for (Class<?> candidate : c.getInterfaces()) {
                Class<?> hit = getBearingIface(candidate);
                if (hit != null) {
                    supplierIface = hit;
                    return hit;
                }
            }
        }
        return supplierIface;
    }

    private static Class<?> getBearingIface(Class<?> iface) {
        if (!iface.isInterface()) return null;
        for (java.lang.reflect.Method m : iface.getMethods()) {
            if (m.getName().equals("get") && m.getParameterTypes().length == 0) return iface;
        }
        for (Class<?> parent : iface.getInterfaces()) {
            Class<?> hit = getBearingIface(parent);
            if (hit != null) return hit;
        }
        return null;
    }

    private static Object supplierProxy(Class<?> iface, final byte[] data, final String path) {
        return java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(),
            new Class[]{iface}, new java.lang.reflect.InvocationHandler() {
                @Override
                public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] a) {
                    String name = m.getName();
                    if (name.equals("get")) {
                        served(path);
                        return new java.io.ByteArrayInputStream(data);
                    }
                    if (name.equals("toString")) return "trapgaint-nametag-supplier";
                    if (name.equals("hashCode")) return Integer.valueOf(System.identityHashCode(proxy));
                    if (name.equals("equals")) {
                        return Boolean.valueOf(proxy == (a == null ? null : a[0]));
                    }
                    return null;
                }
            });
    }

    private static Class<?> loadIface(String internalName) {
        if (internalName == null) return null;
        String binary = internalName.replace('/', '.');
        ClassLoader[] loaders = {
            Thread.currentThread().getContextClassLoader(), gameLoader,
            NametagAgent.class.getClassLoader()
        };
        for (ClassLoader loader : loaders) {
            try {
                return Class.forName(binary, false, loader);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /** Hooks Minecraft's own resource pack, identified without mappings: it is
     *  the class carrying the ".mcassetsroot" marker that also declares a
     *  getResource/listResources shape. From 1.19.3 the marker moved to the
     *  pack BUILDER, so there the pack class is taken from the return type of
     *  the builder's build method and hooked when it loads. */
    private static void installResourceBridge(Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                    ProtectionDomain pd, byte[] buf) {
                try {
                    if (!ownBridge || className == null || buf == null) return null;
                    if (className.startsWith("org/trapgaint/")) return null;
                    // Obfuscated Minecraft classes have no package; named ones
                    // (26.x, Forge, MCP-mapped) live under net/minecraft/.
                    if (className.indexOf('/') >= 0 && !className.startsWith("net/minecraft/")) return null;
                    if (loaderBlocksAgent(loader)) return null;
                    boolean known = packClassNames.contains(className);
                    if (!known && !containsAssetsMarker(buf)) return null;
                    rememberGameSource(loader, pd);
                    int kind = known ? 1 : classifyPackCarrier(buf, className);
                    // Either way the game jar is reachable by now, so this is the
                    // point where a Fabric/Quilt launch can read the font — merge
                    // it here, off the reload's critical path. The glyph is armed
                    // later, only if the game actually reads what we merged.
                    mergedFontJson();
                    if (kind != 1) return null;
                    return transformVanillaPack(className, buf);
                } catch (Throwable t) {
                    debugLog("[TrapGaintNametag] resource bridge transform failed: " + t);
                    return null;
                }
            }
        }, true);
    }

    /** Where the vanilla assets live, captured from the marker-carrying class so
     *  the font definition stays readable on loaders that hide the game jar. */
    private static void rememberGameSource(ClassLoader loader, ProtectionDomain pd) {
        if (loader != null && gameLoader == null) gameLoader = loader;
        if (gameArchive != null || pd == null) return;
        try {
            java.security.CodeSource source = pd.getCodeSource();
            if (source == null || source.getLocation() == null) return;
            java.io.File file = new java.io.File(source.getLocation().toURI());
            if (file.isFile()) gameArchive = file;
        } catch (Throwable ignored) {}
    }

    /** Raw-bytes scan for the ".mcassetsroot" constant, cheap enough to run on
     *  every Minecraft class and independent of the constant-pool layout. */
    private static boolean containsAssetsMarker(byte[] buf) {
        return containsBytes(buf, MARKER);
    }

    private static boolean containsBytes(byte[] buf, byte[] marker) {
        int limit = buf.length - marker.length;
        outer:
        for (int i = 0; i <= limit; i++) {
            if (buf[i] != marker[0]) continue;
            for (int j = 1; j < marker.length; j++) {
                if (buf[i + j] != marker[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static final byte[] MARKER = {
        '.', 'm', 'c', 'a', 's', 's', 'e', 't', 's', 'r', 'o', 'o', 't'
    };

    /** 1 = the vanilla pack itself, 2 = its builder (pack names recorded),
     *  0 = neither. */
    private static int classifyPackCarrier(byte[] buf, final String className) {
        final boolean[] isPack = {false};
        final java.util.Set<String> candidates = new java.util.LinkedHashSet<String>();
        ClassReader cr = new ClassReader(patchedCopy(buf));
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                if ((access & Opcodes.ACC_STATIC) != 0 || name.equals("<init>")) return null;
                if (isRawStreamGetResource(desc) || isResourceListing(desc)) isPack[0] = true;
                // Builder shape: the build method is the only instance method
                // returning a foreign game class (self-returning setters, JDK and
                // library types excluded).
                Type ret = Type.getReturnType(desc);
                if (Type.getArgumentTypes(desc).length <= 1 && ret.getSort() == Type.OBJECT) {
                    String internal = ret.getInternalName();
                    if (!internal.equals(className) && internal.indexOf('$') < 0
                            && !internal.startsWith("java/") && !internal.startsWith("javax/")
                            && !internal.startsWith("com/") && !internal.startsWith("org/")) {
                        candidates.add(internal);
                    }
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (isPack[0]) return 1;
        if (candidates.isEmpty()) return 0;
        packClassNames.addAll(candidates);
        debugLog("[TrapGaintNametag] vanilla pack builder " + className + " -> " + candidates);
        retransformPackClasses(candidates);
        return 2;
    }

    /** Safety net for the (unexpected) case where the pack class was already
     *  loaded when its builder appeared; runs off-thread, never in a transform. */
    private static void retransformPackClasses(java.util.Set<String> names) {
        final Instrumentation inst = INST;
        if (inst == null || names.isEmpty()) return;
        final java.util.Set<String> targets = new java.util.HashSet<String>(names);
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    java.util.List<Class<?>> loaded = new java.util.ArrayList<Class<?>>();
                    for (Class<?> c : inst.getAllLoadedClasses()) {
                        if (targets.contains(c.getName().replace('.', '/'))
                                && inst.isModifiableClass(c)) {
                            loaded.add(c);
                        }
                    }
                    if (loaded.isEmpty()) return;
                    inst.retransformClasses(loaded.toArray(new Class<?>[loaded.size()]));
                    debugLog("[TrapGaintNametag] retransformed loaded vanilla pack " + loaded);
                } catch (Throwable t) {
                    debugLog("[TrapGaintNametag] pack retransform skipped: " + t);
                }
            }
        }, "TrapGaintNametag-pack");
        t.setDaemon(true);
        t.start();
    }

    /** getResource(PackType, ResourceLocation) on 1.14-1.18.2: a raw stream. */
    private static boolean isRawStreamGetResource(String desc) {
        return twoResourceArgs(desc)
            && Type.getReturnType(desc).getDescriptor().equals("Ljava/io/InputStream;");
    }

    /** Same method from 1.19.3 on, returning the version's IoSupplier. */
    private static boolean isIoSupplierGetResource(String desc) {
        if (!twoResourceArgs(desc)) return false;
        Type ret = Type.getReturnType(desc);
        // IoSupplier is a Minecraft interface, so any JDK return type here
        // (Optional, List, String, ...) means this is a different method.
        return ret.getSort() == Type.OBJECT && !ret.getInternalName().startsWith("java/");
    }

    private static boolean twoResourceArgs(String desc) {
        Type[] args = Type.getArgumentTypes(desc);
        return args.length == 2 && args[0].getSort() == Type.OBJECT
            && args[1].getSort() == Type.OBJECT
            && !args[1].getDescriptor().equals("Ljava/lang/String;");
    }

    /** hasResource(PackType, ResourceLocation) — only exists up to 1.18.2. */
    private static boolean isHasResourceQuery(String desc) {
        return twoResourceArgs(desc)
            && Type.getReturnType(desc).getSort() == Type.BOOLEAN;
    }

    /** listResources(PackType, namespace, path, ResourceOutput) — 1.19.3+. */
    private static boolean isResourceListing(String desc) {
        Type[] args = Type.getArgumentTypes(desc);
        return Type.getReturnType(desc).getSort() == Type.VOID && args.length == 4
            && args[0].getSort() == Type.OBJECT
            && args[1].getDescriptor().equals("Ljava/lang/String;")
            && args[2].getDescriptor().equals("Ljava/lang/String;")
            && args[3].getSort() == Type.OBJECT;
    }

    /** Injects the override into every getResource/listResources shape of the
     *  vanilla pack. Each hook is wrapped in a catch-all that falls through to
     *  vanilla, so a surprise shape can never break resource loading. */
    private static byte[] transformVanillaPack(final String className, byte[] buf) {
        byte[] patched = patchedCopy(buf);
        int originalMajor = ((buf[6] & 0xFF) << 8) | (buf[7] & 0xFF);
        ClassReader cr = new ClassReader(patched);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES) {
            @Override protected String getCommonSuperClass(String t1, String t2) {
                return "java/lang/Object";
            }
        };
        final boolean[] hooked = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                if ((access & Opcodes.ACC_STATIC) != 0 || name.equals("<init>")) return mv;
                if (isResourceListing(desc)) {
                    final String outputIface = Type.getArgumentTypes(desc)[3].getInternalName();
                    hooked[0] = true;
                    debugLog("[TrapGaintNametag] hooking " + className + "." + name + desc
                        + " (listing " + outputIface + ")");
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitCode() {
                            super.visitCode();
                            net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
                            net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
                            net.bytebuddy.jar.asm.Label handler = new net.bytebuddy.jar.asm.Label();
                            net.bytebuddy.jar.asm.Label after = new net.bytebuddy.jar.asm.Label();
                            // An exception escaping here would abort the whole
                            // resource reload, so the wrap keeps vanilla listing.
                            super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
                            super.visitLabel(tryStart);
                            super.visitVarInsn(Opcodes.ALOAD, 4);
                            // The interface as a class constant out of this class's
                            // own constant pool: resolved by the JVM through the
                            // loader that owns the pack, so no name lookup of ours
                            // can pick the wrong loader or come up empty.
                            super.visitLdcInsn(Type.getObjectType(outputIface));
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntResourceOutput",
                                "(Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;", false);
                            super.visitTypeInsn(Opcodes.CHECKCAST, outputIface);
                            super.visitVarInsn(Opcodes.ASTORE, 4);
                            super.visitLabel(tryEnd);
                            super.visitJumpInsn(Opcodes.GOTO, after);
                            super.visitLabel(handler);
                            super.visitInsn(Opcodes.POP);
                            super.visitLabel(after);
                        }
                    };
                }
                final boolean rawStream = isRawStreamGetResource(desc);
                final boolean hasQuery = !rawStream && isHasResourceQuery(desc);
                final boolean ioSupplier = !rawStream && !hasQuery && isIoSupplierGetResource(desc);
                if (!rawStream && !hasQuery && !ioSupplier) return mv;
                final String iface = Type.getReturnType(desc).getInternalName();
                hooked[0] = true;
                debugLog("[TrapGaintNametag] hooking " + className + "." + name + desc
                    + (rawStream ? " (raw stream)"
                        : hasQuery ? " (existence query)" : " (IoSupplier " + iface + ")"));
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override public void visitCode() {
                        super.visitCode();
                        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label handler = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label noOverride = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label after = new net.bytebuddy.jar.asm.Label();
                        super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
                        super.visitLabel(tryStart);
                        // Slot 2 is the resource id; its toString() is the path on
                        // every version, so no mapping is needed to read it.
                        super.visitVarInsn(Opcodes.ALOAD, 2);
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object",
                            "toString", "()Ljava/lang/String;", false);
                        if (hasQuery) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntHasResource",
                                "(Ljava/lang/String;)Z", false);
                            super.visitJumpInsn(Opcodes.IFEQ, noOverride);
                            super.visitInsn(Opcodes.ICONST_1);
                            super.visitInsn(Opcodes.IRETURN);
                            super.visitLabel(noOverride);
                        } else if (rawStream) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntStream",
                                "(Ljava/lang/String;)Ljava/io/InputStream;", false);
                            super.visitInsn(Opcodes.DUP);
                            super.visitJumpInsn(Opcodes.IFNULL, noOverride);
                            super.visitInsn(Opcodes.ARETURN);
                            super.visitLabel(noOverride);
                            super.visitInsn(Opcodes.POP);
                        } else {
                            super.visitLdcInsn(Type.getObjectType(iface));
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntIoSupplier",
                                "(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false);
                            super.visitInsn(Opcodes.DUP);
                            super.visitJumpInsn(Opcodes.IFNULL, noOverride);
                            super.visitTypeInsn(Opcodes.CHECKCAST, iface);
                            super.visitInsn(Opcodes.ARETURN);
                            super.visitLabel(noOverride);
                            super.visitInsn(Opcodes.POP);
                        }
                        super.visitLabel(tryEnd);
                        super.visitJumpInsn(Opcodes.GOTO, after);
                        super.visitLabel(handler);
                        super.visitInsn(Opcodes.POP);
                        super.visitLabel(after);
                    }
                };
            }
        };
        cr.accept(cv, ClassReader.SKIP_FRAMES);
        if (!hooked[0]) return null;
        byte[] result = cw.toByteArray();
        if (originalMajor > 65) {
            result[6] = (byte) ((originalMajor >> 8) & 0xFF);
            result[7] = (byte) (originalMajor & 0xFF);
        }
        debugLog("[TrapGaintNametag] vanilla pack " + className + " bridged");
        return result;
    }

    // ==================== legacy font bridge (1.8-1.12) ====================

    // Pre-1.13 has no font providers at all: private-use codepoints are drawn
    // from 256x256 "unicode page" textures, 16x16 cells of 16 texels, and their
    // widths come from a 65536-byte table with one byte per char (high nibble =
    // first column, low nibble = last, both inclusive). The bridge idea carries
    // over unchanged, it just answers a different pair of paths — the page our
    // glyph lives in, and that table with our entry patched into it. Both are
    // composed in memory; nothing is written and no pack is registered.
    /** Page 0xE0 covers U+E000..U+E0FF, so our glyph is its very first cell. */
    private static final String LEGACY_PAGE_PATH = "textures/font/unicode_page_e0.png";
    private static final String LEGACY_SIZES_PATH = "font/glyph_sizes.bin";
    private static final String LEGACY_SIZES_ASSET = "assets/minecraft/" + LEGACY_SIZES_PATH;
    private static final int GLYPH_CODEPOINT = 0xE000;
    private static final int GLYPH_TABLE_BYTES = 0x10000;
    private static final int PAGE_EDGE = 256;
    private static final int CELL_EDGE = 16;
    /** The game's own pack builds "/assets/<domain>/<path>" for its jar lookups
     *  while zip and folder packs join "assets" without the slashes, so this one
     *  constant picks it out on every 1.8-1.12 patch. */
    private static final byte[] LEGACY_MARKER = {'/', 'a', 's', 's', 'e', 't', 's', '/'};

    private static volatile Boolean legacyFont;
    private static volatile byte[] glyphPage;
    private static volatile byte[] glyphSizes;
    private static volatile int glyphColumns;      // texels the glyph occupies
    private static volatile boolean glyphUnusable; // icon could not be composed
    private static volatile boolean sizesServed;

    /** Version check for the legacy font system. Read from the property rather
     *  than kept as install state so a second copy of this class — the one
     *  Knot or LaunchWrapper defines for the injected calls — answers the same. */
    private static boolean isLegacyFontVersion() {
        Boolean cached = legacyFont;
        if (cached != null) return cached.booleanValue();
        boolean legacy = false;
        try {
            String v = runningVersion();
            if (v != null && !v.isEmpty()) {
                String[] p = v.split("[.-]");
                int major = Integer.parseInt(p[0]);
                int minor = p.length > 1 ? Integer.parseInt(p[1]) : 0;
                legacy = major == 1 && minor >= 8 && minor <= 12;
            }
        } catch (Throwable ignored) {}
        legacyFont = Boolean.valueOf(legacy);
        return legacy;
    }

    /** Arms the legacy bridge: keeps the icon bytes and hooks the game's own
     *  resource pack. Returns false when the icon cannot be resolved. */
    private static boolean installLegacyBridge(String iconId, Instrumentation inst) {
        byte[] png;
        try {
            png = readIcon(iconId);
        } catch (Throwable t) {
            png = null;
        }
        if (png == null) return false;
        iconPng = png;
        // The page is composed on first request instead of here: this runs in
        // premain, before the game has a display, and composing it means loading
        // Java2D. The game reads the widths during its startup resource reload,
        // by which point it has decoded plenty of PNGs of its own, and the
        // widths refuse to go out until the page behind them exists.
        ownBridge = true;
        publish(SHARED_ICON, png);
        System.setProperty("trapgaint.nametag.bridge", "true");
        installLegacyResourceBridge(inst);
        debugLog("[TrapGaintNametag] legacy font bridge installed with icon " + iconId
            + " (" + png.length + " bytes)");
        return true;
    }

    private static void installLegacyResourceBridge(Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                    ProtectionDomain pd, byte[] buf) {
                try {
                    if (!ownBridge || className == null || buf == null) return null;
                    if (className.startsWith("org/trapgaint/")) return null;
                    // Obfuscated Minecraft classes have no package; MCP-mapped
                    // Forge ones live under net/minecraft/.
                    if (className.indexOf('/') >= 0 && !className.startsWith("net/minecraft/")) return null;
                    if (loaderBlocksAgent(loader)) return null;
                    if (!containsBytes(buf, LEGACY_MARKER) || !isLegacyPackCarrier(buf)) return null;
                    rememberGameSource(loader, pd);
                    return transformLegacyPack(className, buf);
                } catch (Throwable t) {
                    debugLog("[TrapGaintNametag] legacy resource bridge transform failed: " + t);
                    return null;
                }
            }
        }, true);
    }

    /** The game's own pack, by shape: a one-argument resource getter handing back
     *  a raw stream, plus the existence query the resource manager asks first.
     *  The only other class carrying the marker (the translation store) declares
     *  neither. */
    private static boolean isLegacyPackCarrier(byte[] buf) {
        final boolean[] shapes = {false, false};
        ClassReader cr = new ClassReader(patchedCopy(buf));
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                if ((access & Opcodes.ACC_STATIC) == 0 && !name.equals("<init>")) {
                    if (isLegacyStreamGetter(desc)) shapes[0] = true;
                    else if (isLegacyExistsQuery(desc)) shapes[1] = true;
                }
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return shapes[0] && shapes[1];
    }

    /** getInputStream(ResourceLocation): one game object in, a raw stream out. */
    private static boolean isLegacyStreamGetter(String desc) {
        return oneGameObjectArg(desc)
            && Type.getReturnType(desc).getDescriptor().equals("Ljava/io/InputStream;");
    }

    /** resourceExists(ResourceLocation) — asked before every read, and our two
     *  paths have no file behind them, so this is what makes them exist. */
    private static boolean isLegacyExistsQuery(String desc) {
        return oneGameObjectArg(desc) && Type.getReturnType(desc).getSort() == Type.BOOLEAN;
    }

    private static boolean oneGameObjectArg(String desc) {
        Type[] args = Type.getArgumentTypes(desc);
        return args.length == 1 && args[0].getSort() == Type.OBJECT
            && !args[0].getInternalName().startsWith("java/");
    }

    /** Injects the override into the legacy pack's one-argument getters. Each
     *  hook is wrapped in a catch-all that falls through to vanilla, so a
     *  surprise shape can never break resource loading. */
    private static byte[] transformLegacyPack(final String className, byte[] buf) {
        int major = ((buf[6] & 0xFF) << 8) | (buf[7] & 0xFF);
        ClassReader cr = new ClassReader(patchedCopy(buf));
        // 1.8-1.12 class files (v50) carry no stack map frames and are verified
        // by inference, so the added branch needs nothing computed for it; only
        // a newer recompile would, and there frames must be rebuilt.
        ClassWriter cw = major <= 50 ? new ClassWriter(cr, ClassWriter.COMPUTE_MAXS)
            : new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES) {
                @Override protected String getCommonSuperClass(String t1, String t2) {
                    return "java/lang/Object";
                }
            };
        final boolean[] hooked = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                if ((access & Opcodes.ACC_STATIC) != 0 || name.equals("<init>")) return mv;
                final boolean query = isLegacyExistsQuery(desc);
                if (!query && !isLegacyStreamGetter(desc)) return mv;
                hooked[0] = true;
                debugLog("[TrapGaintNametag] hooking " + className + "." + name + desc
                    + (query ? " (legacy existence query)" : " (legacy stream)"));
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override public void visitCode() {
                        super.visitCode();
                        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label handler = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label noOverride = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label after = new net.bytebuddy.jar.asm.Label();
                        super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
                        super.visitLabel(tryStart);
                        // Slot 1 is the resource id; its toString() is the path
                        // on every version, so no mapping is needed to read it.
                        super.visitVarInsn(Opcodes.ALOAD, 1);
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object",
                            "toString", "()Ljava/lang/String;", false);
                        if (query) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntHasResource",
                                "(Ljava/lang/String;)Z", false);
                            super.visitJumpInsn(Opcodes.IFEQ, noOverride);
                            super.visitInsn(Opcodes.ICONST_1);
                            super.visitInsn(Opcodes.IRETURN);
                            super.visitLabel(noOverride);
                        } else {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntStream",
                                "(Ljava/lang/String;)Ljava/io/InputStream;", false);
                            super.visitInsn(Opcodes.DUP);
                            super.visitJumpInsn(Opcodes.IFNULL, noOverride);
                            super.visitInsn(Opcodes.ARETURN);
                            super.visitLabel(noOverride);
                            super.visitInsn(Opcodes.POP);
                        }
                        super.visitLabel(tryEnd);
                        super.visitJumpInsn(Opcodes.GOTO, after);
                        super.visitLabel(handler);
                        super.visitInsn(Opcodes.POP);
                        super.visitLabel(after);
                    }
                };
            }
        };
        cr.accept(cv, ClassReader.SKIP_FRAMES);
        if (!hooked[0]) return null;
        byte[] result = cw.toByteArray();
        if (major > 65) {
            result[6] = (byte) ((major >> 8) & 0xFF);
            result[7] = (byte) (major & 0xFF);
        }
        debugLog("[TrapGaintNametag] legacy pack " + className + " bridged");
        return result;
    }

    /** The 65536-byte width table with our codepoint's entry patched in, or
     *  null while the vanilla table is still unreachable (retried each call).
     *
     *  One byte per char: high nibble = first column drawn, low nibble = last,
     *  both inclusive. Only two spans are safe. getCharWidth() clamps a last
     *  column above 7 to the full cell while renderUnicodeChar() does not, so
     *  any end column in 8..14 advances the cursor by less than it draws and
     *  every label with the icon in it renders off-centre. So: end at
     *  columns-1 for anything up to half a cell, else take the whole cell. */
    private static synchronized byte[] legacyGlyphSizes() {
        if (glyphSizes != null) return glyphSizes;
        // A width without a page behind it draws the missing-texture checker,
        // so the page has to compose before the width is allowed out.
        if (legacyGlyphPage() == null) return null;
        byte[] vanilla = vanillaAsset(LEGACY_SIZES_ASSET);
        if (vanilla == null) {
            bridgeGap("vanilla " + LEGACY_SIZES_PATH + " unreadable");
            return null;
        }
        if (vanilla.length < GLYPH_TABLE_BYTES) {
            // Not latched: a truncated read can succeed on the next attempt.
            bridgeGap(LEGACY_SIZES_PATH + " is only " + vanilla.length + " bytes");
            return null;
        }
        byte[] table = vanilla.clone();
        int columns = Math.max(1, Math.min(CELL_EDGE, glyphColumns));
        table[GLYPH_CODEPOINT] = (byte) (columns <= CELL_EDGE / 2
            ? columns - 1 : CELL_EDGE - 1);
        glyphSizes = table;
        debugLog("[TrapGaintNametag] legacy glyph width entry 0x"
            + Integer.toHexString(table[GLYPH_CODEPOINT] & 0xFF)
            + " for " + columns + " texels");
        return glyphSizes;
    }

    /** The unicode page carrying the icon in cell (0,0), or null if the icon
     *  cannot be composed. 256x256 with 16x16 cells of 16 texels: the page is
     *  uploaded with GL_NEAREST on these versions, so a supersampled page would
     *  only alias — one texel per drawn pixel is exactly right. */
    private static synchronized byte[] legacyGlyphPage() {
        if (glyphPage != null) return glyphPage;
        if (glyphUnusable) return null;
        byte[] icon = iconPng != null ? iconPng : shared(SHARED_ICON);
        if (icon == null) {
            bridgeGap("legacy glyph has no icon to compose");
            return null;
        }
        try {
            BufferedImage src = readImage(icon);
            if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
                glyphUnusable = true;
                debugLog("[TrapGaintNametag] legacy glyph icon undecodable");
                return null;
            }
            // Cell texels are square on screen (16 columns = 8px, 16 rows =
            // 7.99px), so fitting in texel space preserves the aspect ratio.
            int targetEdge = Math.max(1, Math.min(CELL_EDGE, Math.round(CELL_EDGE * nametagScale())));
            int w = targetEdge, h = targetEdge;
            if (src.getWidth() >= src.getHeight()) {
                h = Math.max(1, Math.round(targetEdge * (float) src.getHeight() / src.getWidth()));
            } else {
                w = Math.max(1, Math.round(targetEdge * (float) src.getWidth() / src.getHeight()));
            }
            BufferedImage page = new BufferedImage(PAGE_EDGE, PAGE_EDGE,
                BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = page.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                // Narrow art starts at column 0 so its width entry ends where
                // the art does and no space trails it. Wider art has to take the
                // whole cell (the only other span the width clamp allows), so
                // there it is centred and the slack is split evenly instead.
                int x = w <= CELL_EDGE / 2 ? 0 : (CELL_EDGE - w) / 2;
                g.drawImage(halve(src, w, h), x, (CELL_EDGE - h) / 2, w, h, null);
            } finally {
                g.dispose();
            }
            byte[] encoded = writeImage(page);
            if (encoded == null) {
                glyphUnusable = true;
                debugLog("[TrapGaintNametag] legacy glyph page could not be encoded");
                return null;
            }
            glyphColumns = w;
            glyphPage = encoded;
            return glyphPage;
        } catch (Throwable t) {
            glyphUnusable = true;
            debugLog("[TrapGaintNametag] legacy glyph compose failed: " + t);
            return null;
        }
    }

    /** Halves repeatedly down to the last power-of-two step above the target.
     *  Java2D's bilinear filter samples 2x2 source texels regardless of the
     *  scale factor, so a 73x64 icon shrunk straight to 16 texels would drop
     *  most of its detail. Premultiplied alpha keeps transparent pixels from
     *  bleeding black into the edges as they are averaged. */
    private static BufferedImage halve(BufferedImage src, int w, int h) {
        BufferedImage cur = new BufferedImage(src.getWidth(), src.getHeight(),
            BufferedImage.TYPE_INT_ARGB_PRE);
        Graphics2D g0 = cur.createGraphics();
        try {
            g0.drawImage(src, 0, 0, null);
        } finally {
            g0.dispose();
        }
        while (cur.getWidth() >= w * 2 && cur.getHeight() >= h * 2) {
            int nw = Math.max(w, cur.getWidth() / 2);
            int nh = Math.max(h, cur.getHeight() / 2);
            BufferedImage next = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_ARGB_PRE);
            Graphics2D g = next.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(cur, 0, 0, nw, nh, null);
            } finally {
                g.dispose();
            }
            cur = next;
        }
        return cur;
    }

    /** ImageIO through explicit memory streams: the game shares the global
     *  ImageIO disk-cache setting, so this never touches it. */
    private static BufferedImage readImage(byte[] png) throws java.io.IOException {
        MemoryCacheImageInputStream in =
            new MemoryCacheImageInputStream(new java.io.ByteArrayInputStream(png));
        // read(ImageInputStream) closes the stream itself on every path but the
        // one where it finds no reader for the bytes, which is the only case
        // left to close here. Closing twice throws.
        BufferedImage image = ImageIO.read(in);
        if (image == null) in.close();
        return image;
    }

    private static byte[] writeImage(BufferedImage image) throws java.io.IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bytes);
        try {
            if (!ImageIO.write(image, "png", out)) return null;
            out.flush();
        } finally {
            out.close();
        }
        return bytes.toByteArray();
    }

    /** Same rule as armGlyph(): the glyph goes live only once the game has read
     *  what we serve. FontRenderer reads the width table once in its
     *  constructor, right after the resource reload, so arming when the table
     *  is served means the very first nametag already has the icon. */
    private static void armLegacyGlyph() {
        if (!bridgeLive()) return;
        if (GLYPH.equals(System.getProperty("trapgaint.nametag.char"))) return;
        if (legacyGlyphPage() == null) return;
        System.setProperty("trapgaint.nametag.char", GLYPH);
        debugLog("[TrapGaintNametag] glyph armed: game read the legacy glyph widths");
    }

    // ---------- legacy renderer hooks (1.8-1.12) ----------
    //
    // The modern fingerprint (the 0.025F scale constant plus a Component-shaped
    // label) does not exist here, so the renderer is identified by the one
    // method shape that only the label drawer has: (ref, String, double x3, int).
    // That is Render.renderLivingLabel, declared in exactly one class in the
    // 1.8.9 jar. From there:
    //   - the label is prefixed at renderOffsetLivingLabel, the (ref, double x3,
    //     String, float, double) forwarder every living entity's name goes
    //     through, wherever it is declared. Overrides that add a scoreboard line
    //     draw that line through the terminal label with a different string, so
    //     only the real name is touched, and wrapLegacyString ignores a label
    //     that already carries the icon, so a super chain cannot double up.
    //   - the own-name query is learned from the dispatch site instead of by
    //     shape: the base declares two (ref)->boolean methods and only one of
    //     them, canRenderName, is asked next to a label draw. The other is
    //     bindEntityTexture, which must not be touched.
    private static final byte[] LEGACY_LABEL_MARKER = {
        ';', 'L', 'j', 'a', 'v', 'a', '/', 'l', 'a', 'n', 'g', '/', 'S', 't',
        'r', 'i', 'n', 'g', ';', 'D', 'D', 'D', 'I', ')', 'V'
    };
    private static volatile String legacyBaseName;   // internal name of the label drawer
    private static volatile String legacyOwnMethod;  // name+desc of canRenderName
    private static final java.util.Set<String> legacyRenderers =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** renderOffsetLivingLabel: (ref, double, double, double, String, float,
     *  double) -> void, so the label sits at slot 8. */
    private static boolean isLegacyOffsetLabel(String desc) {
        Type[] a = Type.getArgumentTypes(desc);
        return Type.getReturnType(desc).getSort() == Type.VOID && a.length == 7
            && isGameObject(a[0])
            && a[1].getSort() == Type.DOUBLE && a[2].getSort() == Type.DOUBLE
            && a[3].getSort() == Type.DOUBLE && isStringType(a[4])
            && a[5].getSort() == Type.FLOAT && a[6].getSort() == Type.DOUBLE;
    }

    /** renderLivingLabel: (ref, String, double, double, double, int) -> void,
     *  so the label sits at slot 2. */
    private static boolean isLegacyLivingLabel(String desc) {
        Type[] a = Type.getArgumentTypes(desc);
        return Type.getReturnType(desc).getSort() == Type.VOID && a.length == 6
            && isGameObject(a[0]) && isStringType(a[1])
            && a[2].getSort() == Type.DOUBLE && a[3].getSort() == Type.DOUBLE
            && a[4].getSort() == Type.DOUBLE && a[5].getSort() == Type.INT;
    }

    private static int legacyLabelSlot(String desc) {
        if (isLegacyOffsetLabel(desc)) return 8;
        if (isLegacyLivingLabel(desc)) return 2;
        return -1;
    }

    /** Same (ref)->boolean shape the modern path looks for. */
    private static boolean isLegacyOwnShape(String desc) {
        return isLegacyExistsQuery(desc);
    }

    private static boolean isGameObject(Type t) {
        return t.getSort() == Type.OBJECT && !t.getInternalName().startsWith("java/");
    }

    private static boolean isStringType(Type t) {
        return t.getSort() == Type.OBJECT && t.getInternalName().equals("java/lang/String");
    }

    /** Hooks the label drawer and, as they load, its subclasses. No recovery
     *  sweep is needed: the JVM always loads a superclass before its subclass,
     *  so a set seeded with the base and extended whenever a class extends a
     *  member is already the full closure by the time anything renders. */
    private static byte[] transformLegacyRenderer(final String className, byte[] buf) {
        final boolean unclaimed = legacyBaseName == null;
        // Before the base is known nothing else can be a subclass of it, and the
        // base is the only class in the jar that declares the label descriptor.
        if (unclaimed && !containsBytes(buf, LEGACY_LABEL_MARKER)) return null;
        ClassReader cr = new ClassReader(patchedCopy(buf));
        if (!unclaimed && !legacyRenderers.contains(cr.getSuperName())) return null;

        // --- pass 1: what this class declares, plus (on the base) which
        // (ref)->boolean method the label draw is guarded by ---
        final java.util.Set<String> labels = new java.util.LinkedHashSet<String>();
        final String[] terminal = {null};
        final String[] ownName = {null};
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, final String name, final String desc,
                                             String sig, String[] exc) {
                if ((access & Opcodes.ACC_STATIC) != 0 || name.equals("<init>")) return null;
                if (isLegacyOffsetLabel(desc)) labels.add(name + desc);
                if (isLegacyLivingLabel(desc) && terminal[0] == null) terminal[0] = name + desc;
                if (!unclaimed) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    private String guard;
                    private boolean drawsLabel;
                    @Override public void visitMethodInsn(int op, String owner, String mName,
                                                          String mDesc, boolean itf) {
                        if (!className.equals(owner)) return;
                        if (legacyLabelSlot(mDesc) >= 0) drawsLabel = true;
                        else if (guard == null && isLegacyOwnShape(mDesc)) guard = mName + mDesc;
                    }
                    @Override public void visitEnd() {
                        if (drawsLabel && guard != null && ownName[0] == null) ownName[0] = guard;
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES
            | (unclaimed ? 0 : ClassReader.SKIP_CODE));

        if (unclaimed) {
            // The marker also appears in classes that merely call the label, so
            // the claim needs a declaration, not a constant-pool hit.
            if (terminal[0] == null) return null;
            synchronized (legacyRenderers) {
                if (legacyBaseName != null) return null; // another thread claimed it
                legacyOwnMethod = ownName[0];
                legacyRenderers.add(className);
                legacyBaseName = className;
            }
            debugLog("[TrapGaintNametag] legacy label renderer: " + className
                + " label=" + (labels.isEmpty() ? terminal[0] : labels.iterator().next())
                + " ownName=" + (ownName[0] == null ? "<none>" : ownName[0]));
        } else {
            legacyRenderers.add(className);
        }

        // The base draws non-living names through the terminal label directly,
        // but living ones (every player) always take the offset forwarder, so
        // that alone is hooked where it exists — the terminal label also carries
        // scoreboard lines, which must stay plain.
        final java.util.Set<String> labelHooks = labels.isEmpty() && unclaimed
            ? java.util.Collections.singleton(terminal[0]) : labels;
        final String own = legacyOwnMethod;

        // --- pass 2: inject. Bridges are hooked deliberately (they carry the
        // dispatched result), so only static methods are excluded. ---
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        final boolean[] hooked = {false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                if ((access & Opcodes.ACC_STATIC) != 0 || name.equals("<init>")) return mv;
                String key = name + desc;
                final int labelSlot = labelHooks.contains(key) ? legacyLabelSlot(desc) : -1;
                final boolean isOwn = own != null && own.equals(key);
                if (labelSlot < 0 && !isOwn) return mv;
                hooked[0] = true;
                debugLog("[TrapGaintNametag] hooking " + className + "." + key
                    + (labelSlot >= 0 ? " (legacy label, slot " + labelSlot + ")"
                                      : " (legacy own-name)"));
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 1);
                        if (labelSlot >= 0) {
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
                        if (isOwn && opcode == Opcodes.IRETURN) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                "ntResult", "(Z)Z", false);
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        };
        // accept(0) keeps the original frames: the entry prologue leaves the
        // stack empty and rewrites one local in place with the same type, and
        // ntResult consumes and returns the boolean already on the stack, so no
        // frame in either method changes shape.
        cr.accept(cv, 0);
        if (!hooked[0]) return null;
        return cw.toByteArray();
    }

    // ==================== animated cape ====================

    /** Entry for the injected TextureManager.register prologue. */
    public static void ntTextureRegistered(Object manager, Object id, Object texture,
                                           Class<?> dynamicTexture) {
        try {
            CapeAnimator.registered(manager, id, texture, dynamicTexture);
        } catch (Throwable ignored) {}
    }

    /** Entry for the injected TextureManager.tick prologue. */
    public static void ntTextureTick() {
        try {
            CapeAnimator.tick();
        } catch (Throwable ignored) {}
    }

    private static volatile boolean capeHooked;

    /** The id format TextureManager builds for textures registered by name, and
     *  the one constant that tells it apart from every other Minecraft class. */
    private static final byte[] DYNAMIC_TEXTURE_MARKER = {
        'd', 'y', 'n', 'a', 'm', 'i', 'c', '/', '%', 's', '_', '%', 'd'
    };

    /** 1.21.5 removed registration by name and the format string with it. The
     *  crash report section the rewritten manager pushes around every upload took
     *  its place as the one constant only the texture manager carries. */
    private static final byte[] UPLOAD_TEXTURE_MARKER = {
        'U', 'p', 'l', 'o', 'a', 'd', 'i', 'n', 'g', ' ', 't', 'e', 'x', 't', 'u', 'r', 'e'
    };

    /**
     * Animated GIF capes on the launches that get no client agent. Those already
     * receive the flattened cape and -Ddragon.cape.animated.path, so all that is
     * missing is a driver: TextureManager, identified by the markers above,
     * reports the textures it registers and its own tick to {@link CapeAnimator}.
     */
    private static void installCapeAnimator(Instrumentation inst) {
        String path = System.getProperty("dragon.cape.animated.path");
        if (path == null || path.trim().isEmpty()) return;
        if (!new java.io.File(path.trim()).isFile()) {
            debugLog("[TrapGaintCape] " + path.trim() + " is not a file; not hooking");
            return;
        }
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                    ProtectionDomain pd, byte[] buf) {
                try {
                    if (capeHooked || className == null || buf == null) return null;
                    if (className.startsWith("org/trapgaint/")) return null;
                    if (className.indexOf('/') >= 0 && !className.startsWith("net/minecraft/")) return null;
                    if (loaderBlocksAgent(loader)) return null;
                    if (!containsBytes(buf, DYNAMIC_TEXTURE_MARKER)
                        && !containsBytes(buf, UPLOAD_TEXTURE_MARKER)) return null;
                    return transformTextureManager(className, buf);
                } catch (Throwable t) {
                    debugLog("[TrapGaintCape] texture manager transform failed: " + t);
                    return null;
                }
            }
        }, true);
        debugLog("[TrapGaintCape] driver armed for " + path.trim());
    }

    /**
     * Hooks Minecraft's TextureManager, whose two classes {@link
     * #textureManagerClasses} names. register(ResourceLocation, AbstractTexture)
     * is then the public method taking that id type and returning void (boolean
     * before 1.13), and tick() the public no-argument void that is not close().
     *
     * Both filters earn their keep: every version also declares a private
     * register twin of the same shape, and from 1.21.5 on registerAndLoad shares
     * it too. Hooking that one as well costs nothing -- the animator only reads
     * the id -- while a private one would be reported as unreachable.
     */
    private static byte[] transformTextureManager(final String className, byte[] buf) {
        byte[] patched = patchedCopy(buf);
        int originalMajor = ((buf[6] & 0xFF) << 8) | (buf[7] & 0xFF);
        String[] classes = textureManagerClasses(patched);
        if (classes == null) return null;
        final String idType = classes[0];
        final String dynamicType = classes[1];
        ClassReader cr = new ClassReader(patched);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES) {
            @Override protected String getCommonSuperClass(String t1, String t2) {
                return "java/lang/Object";
            }
        };
        final boolean[] hooked = {false, false};
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, final String name, String desc,
                                             String sig, String[] exc) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                if ((access & Opcodes.ACC_STATIC) != 0 || (access & Opcodes.ACC_PUBLIC) == 0) return mv;
                if (name.equals("<init>")) return mv;
                Type[] args = Type.getArgumentTypes(desc);
                int ret = Type.getReturnType(desc).getSort();
                final boolean isRegister = args.length == 2
                    && args[0].getSort() == Type.OBJECT && args[1].getSort() == Type.OBJECT
                    && args[0].getInternalName().equals(idType)
                    && (ret == Type.VOID || ret == Type.BOOLEAN);
                final boolean isTick = args.length == 0 && ret == Type.VOID
                    && !name.equals("close");
                if (!isRegister && !isTick) return mv;
                hooked[isRegister ? 0 : 1] = true;
                debugLog("[TrapGaintCape] hooking " + className + "." + name + desc
                    + (isRegister ? " (register)" : " (tick)"));
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override public void visitCode() {
                        super.visitCode();
                        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label handler = new net.bytebuddy.jar.asm.Label();
                        net.bytebuddy.jar.asm.Label after = new net.bytebuddy.jar.asm.Label();
                        // A cape is cosmetic: nothing from here may reach the game.
                        super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
                        super.visitLabel(tryStart);
                        if (isRegister) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            // DynamicTexture as a class constant out of this
                            // class's own pool: resolved by the JVM through the
                            // loader that owns the game, so no name lookup of
                            // ours can pick the wrong loader or come up empty.
                            super.visitLdcInsn(Type.getObjectType(dynamicType));
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntTextureRegistered",
                                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                                    + "Ljava/lang/Class;)V", false);
                        } else {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "ntTextureTick",
                                "()V", false);
                        }
                        super.visitLabel(tryEnd);
                        super.visitJumpInsn(Opcodes.GOTO, after);
                        super.visitLabel(handler);
                        super.visitInsn(Opcodes.POP);
                        super.visitLabel(after);
                    }
                };
            }
        };
        cr.accept(cv, ClassReader.SKIP_FRAMES);
        if (!hooked[0] || !hooked[1]) {
            // Without both halves there is nothing to drive, so leave the class be.
            debugLog("[TrapGaintCape] " + className + " not hooked (register=" + hooked[0]
                + " tick=" + hooked[1] + ")");
            return null;
        }
        byte[] result = cw.toByteArray();
        if (originalMajor > 65) {
            result[6] = (byte) ((originalMajor >> 8) & 0xFF);
            result[7] = (byte) (originalMajor & 0xFF);
        }
        capeHooked = true;
        debugLog("[TrapGaintCape] " + className + " now drives the animated cape"
            + " (id " + idType + ", texture " + dynamicType + ")");
        return result;
    }

    /** {ResourceLocation, DynamicTexture} internal names, taken from the
     *  (String, DynamicTexture) -> ResourceLocation registration and confirmed by
     *  the (ResourceLocation, AbstractTexture) one that pairs with it; null when
     *  this class carries neither and so is not the texture manager.
     *
     *  1.21.5 deleted that first registration, so from there on the id is the one
     *  type the public two-argument registrations agree on and DynamicTexture is
     *  the one class the manager builds with a label of its own. */
    private static String[] textureManagerClasses(byte[] patched) {
        final java.util.Map<String, String> byId = new java.util.LinkedHashMap<String, String>();
        final java.util.Set<String> registerArgs = new java.util.HashSet<String>();
        final java.util.Set<String> labelled = new java.util.LinkedHashSet<String>();
        ClassReader cr = new ClassReader(patched);
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                                             String sig, String[] exc) {
                if ((access & Opcodes.ACC_STATIC) == 0 && !name.equals("<init>")) {
                    Type[] args = Type.getArgumentTypes(desc);
                    int ret = Type.getReturnType(desc).getSort();
                    if (args.length == 2 && args[1].getSort() == Type.OBJECT) {
                        if (args[0].getDescriptor().equals("Ljava/lang/String;")) {
                            if (ret == Type.OBJECT) {
                                byId.put(Type.getReturnType(desc).getInternalName(),
                                    args[1].getInternalName());
                            }
                        } else if ((access & Opcodes.ACC_PUBLIC) != 0
                                && args[0].getSort() == Type.OBJECT
                                && (ret == Type.VOID || ret == Type.BOOLEAN)) {
                            registerArgs.add(args[0].getInternalName());
                        }
                    }
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String md, boolean itf) {
                        // The label argument DynamicTexture gained in 1.21.5 is
                        // what now names it: nothing else the manager constructs
                        // is handed a name to report itself by.
                        if (opcode != Opcodes.INVOKESPECIAL || !method.equals("<init>")) return;
                        Type[] args = Type.getArgumentTypes(md);
                        if (args.length != 2 || args[1].getSort() != Type.OBJECT) return;
                        if (!args[0].getDescriptor().equals("Ljava/util/function/Supplier;")) return;
                        labelled.add(owner);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        String id = null;
        for (String candidate : byId.keySet()) {
            if (!registerArgs.contains(candidate)) continue;
            if (id != null) return null;                      // ambiguous: do not guess
            id = candidate;
        }
        if (id != null) return new String[]{id, byId.get(id)};
        if (registerArgs.size() != 1 || labelled.size() != 1) return null;
        return new String[]{registerArgs.iterator().next(), labelled.iterator().next()};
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
                        @Override public void visitCode() {
                            super.visitCode();
                            // Some 1.21.11 return targets use chop frames that no
                            // longer declare slot 1. Capture the subject while the
                            // argument is guaranteed live and keep returns stack-only.
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                "componentSubject", "(Ljava/lang/Object;)V", false);
                        }
                        @Override public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER,
                                    "wrapComponentFromSubject",
                                    "(Ljava/lang/Object;)Ljava/lang/Object;", false);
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

    /** Entry/return bridge for reference-return hooks whose return stack-map
     *  frames may chop the original argument locals (notably vanilla 1.21.11). */
    public static void componentSubject(Object subject) {
        try {
            if (subject == null) COMPONENT_SUBJECT.remove();
            else COMPONENT_SUBJECT.set(subject);
        } catch (Throwable ignored) {}
    }

    public static Object wrapComponentFromSubject(Object original) {
        Object subject = null;
        try {
            subject = COMPONENT_SUBJECT.get();
        } catch (Throwable ignored) {
        } finally {
            try { COMPONENT_SUBJECT.remove(); } catch (Throwable ignored) {}
        }
        return subject == null ? original : wrapComponentResult(original, subject);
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
            if (path.endsWith(".png")) {
                verifyGlyph(path, buf);
                continue;
            }
            byte[] out = null;
            String className = new ClassReader(patchedCopy(buf)).getClassName();
            try {
                if (isLegacyFontVersion()) {
                    out = transformLegacyRenderer(className, buf);
                    if (out == null && containsBytes(buf, LEGACY_MARKER)
                            && isLegacyPackCarrier(buf)) {
                        out = transformLegacyPack(className, buf);
                    }
                } else if (isLegacy114Renderer(className)) {
                    out = transformLegacy114Renderer(className, buf);
                } else if (isLegacy114BoolRenderer(className)) {
                    out = transformLegacy114BoolRenderer(className, buf);
                } else {
                    out = transformIfNametagRenderer(className, buf);
                }
            } catch (Throwable t) {
                System.out.println("ERROR " + path + ": " + t);
                t.printStackTrace();
                continue;
            }
            if (out != null) {
                // sanity: result must re-parse cleanly
                new ClassReader(patchedCopy(out)).accept(
                    new ClassVisitor(Opcodes.ASM9) {}, 0);
                System.out.println("HOOKED " + path + " (" + buf.length + " -> " + out.length + " bytes)");
                java.nio.file.Files.write(java.nio.file.Paths.get(path + ".hooked"), out);
            } else if (isLegacyFontVersion()) {
                System.out.println("SKIPPED " + path);
            } else {
                // not the base renderer: try the subclass own-name path
                byte[] b2 = transformBoolMethods(path, buf);
                if (b2 != null) {
                    new ClassReader(patchedCopy(b2)).accept(
                        new ClassVisitor(Opcodes.ASM9) {}, 0);
                    System.out.println("BOOLHOOK " + path + " (" + buf.length + " -> " + b2.length + " bytes)");
                    java.nio.file.Files.write(java.nio.file.Paths.get(path + ".boolhooked"), b2);
                }
            }
        }
    }

    /** Composes the legacy unicode page for an icon and reports the width entry
     *  the game would read, so both can be checked without launching. */
    private static void verifyGlyph(String path, byte[] png) throws Exception {
        glyphPage = null;
        glyphSizes = null;
        glyphUnusable = false;
        glyphColumns = 0;
        iconPng = png;
        byte[] page = legacyGlyphPage();
        if (page == null) {
            System.out.println("GLYPHFAIL " + path);
            return;
        }
        BufferedImage composed = readImage(page);
        System.out.println("GLYPH " + path + " page=" + composed.getWidth() + "x"
            + composed.getHeight() + " (" + page.length + " bytes) columns="
            + glyphColumns);
        byte[] table = legacyGlyphSizes();
        if (table == null) {
            System.out.println("  widths unavailable (vanilla glyph_sizes.bin not on the classpath)");
        } else {
            int entry = table[GLYPH_CODEPOINT] & 0xFF;
            System.out.println("  entry=0x" + Integer.toHexString(entry)
                + " start=" + (entry >> 4) + " end=" + (entry & 0xF)
                + " advance=" + (((entry & 0xF) + 1 - (entry >> 4)) / 2 + 1) + "px"
                + " table=" + table.length + " bytes");
        }
        java.nio.file.Files.write(java.nio.file.Paths.get(path + ".page.png"), page);
    }

    private static byte[] patchedCopy(byte[] b) {
        byte[] p = b.clone();
        int major = ((p[6] & 0xFF) << 8) | (p[7] & 0xFF);
        if (major > 65) { p[6] = 0; p[7] = 65; }
        return p;
    }
}
