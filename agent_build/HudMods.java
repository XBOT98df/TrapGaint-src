package org.trapgaint.client.agent;

/**
 * TrapGaint HUD mods runtime (Lunar-style feature set, implemented independently).
 *
 * Called reflectively from bytecode injected into the vanilla Gui class:
 *   HudMods.render(Object gfx)   — once per frame, gfx = GuiGraphics (1.20+)
 *                                  or PoseStack (1.16-1.19.4)
 *
 * Design rules:
 *  - Java 8 source/bytecode only (agent loads on MC's Java 8 runtimes).
 *  - NEVER throw out of render(): every path fail-open — a broken mod must not
 *    take down the game HUD.
 *  - Drawing is reflection-based with shape-matched methods (like drawIcon in
 *    TrapGaintClientAgent), cached after first resolution. No compile-time MC deps.
 *  - Data access prefers real obfuscation mappings (mm/mc/mf) when present and
 *    falls back to structural heuristics (e.g. Vec3 = the only MC class with
 *    exactly 3 public final double fields). Mods whose data source cannot be
 *    resolved simply do not render and do not appear in the menu.
 *  - Settings persist to ~/.trapgaint/mods.properties.
 */
public final class HudMods {

    private HudMods() {}

    // ======================= mod registry =======================

    static final String[] MOD_IDS = {
        "fps", "cps", "keystrokes", "coords", "clock", "memory",
        "playtime", "stopwatch", "crosshair", "zoom",
        "speed", "date", "watermark", "combo", "cpsmax", "sessionclicks",
        "hidebossbar", "hidescoreboard",
        // world/player driven: each hides its card on a version that cannot feed it
        "daycounter", "direction", "compass", "ping", "potions", "armor", "fullbright",
        "darktheme"
    };
    static final String[] MOD_NAMES = {
        "FPS", "CPS", "Keystrokes", "Coords", "Clock", "Memory",
        "Playtime", "Stopwatch", "Crosshair", "Zoom",
        "Speedometer", "Date", "Watermark", "Combo", "CPS Max", "Click Total",
        "Hide Bossbar", "Hide Sidebar",
        "Day Counter", "Direction", "Compass", "Ping", "Potions", "Armor HUD", "Fullbright",
        "Dark Theme"
    };
    // Defaults for first run (before mods.properties exists)
    private static final boolean[] MOD_DEFAULTS = {
        true, true, false, true, false, false,
        false, false, false, true,
        false, false, false, false, false, false,
        false, false,
        false, false, false, false, false, false, false,
        false
    };

    private static boolean enabled(String id) {
        return "true".equals(System.getProperty("trapgaint.mod." + id));
    }

    // ======================= settings persistence =======================

    private static boolean settingsLoaded = false;

    /** Bumped when the default layout moves, so saved positions from the old one
     *  are dropped instead of pinning elements where nothing expects them. */
    private static final int LAYOUT_VERSION = 2;

    // HUD editor: custom element positions as fractions of (gui size - element size),
    // so layouts survive resolution and gui-scale changes. Absent id = default spot.
    private static final java.util.HashMap<String, float[]> posMap =
        new java.util.HashMap<String, float[]>();
    private static String dragId = null;
    private static int dragDX = 0, dragDY = 0;
    private static boolean editLatch = false;
    private static boolean resetLatch = false;
    private static boolean editorActive = false;

    // Vanilla HUD movement: pose stack reflection (resolved once) + push guard.
    private static java.lang.reflect.Method mPose, mPushPose, mPopPose, mTransFF, mTransFFF, mTransDDD;
    private static boolean poseBroken = false;
    private static final java.util.ArrayDeque<String> vanillaPushed = new java.util.ArrayDeque<String>();

    private static java.io.File settingsFile() {
        return new java.io.File(new java.io.File(System.getProperty("user.home"), ".trapgaint"),
            "mods.properties");
    }

    private static synchronized void loadSettings() {
        if (settingsLoaded) return;
        settingsLoaded = true;
        java.util.Properties p = new java.util.Properties();
        try {
            java.io.File f = settingsFile();
            if (f.isFile()) {
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                try { p.load(in); } finally { in.close(); }
            }
        } catch (Throwable t) {
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods settings load failed: " + t);
        }
        for (int i = 0; i < MOD_IDS.length; i++) {
            String v = p.getProperty("mod." + MOD_IDS[i]);
            if (v == null) v = MOD_DEFAULTS[i] ? "true" : "false";
            System.setProperty("trapgaint.mod." + MOD_IDS[i], v);
        }
        // custom HUD positions: pos.<id>=fx,fy
        for (java.util.Enumeration<?> en = p.propertyNames(); en.hasMoreElements();) {
            String k = (String) en.nextElement();
            if (!k.startsWith("pos.")) continue;
            try {
                String[] parts = p.getProperty(k).split(",");
                if (parts.length == 2) {
                    float fx = Float.parseFloat(parts[0]);
                    float fy = Float.parseFloat(parts[1]);
                    if (fx >= 0f && fx <= 1f && fy >= 0f && fy <= 1f) {
                        posMap.put(k.substring(4), new float[] { fx, fy });
                    }
                }
            } catch (Throwable ignored) {}
        }
        // Everything used to stack in one top-left column, so a position dragged
        // out of that column now lands on top of whatever the new corner layout
        // puts there — which is where the clock over the FPS came from. Retire
        // those positions once, keep the vanilla element moves, and stamp the
        // layout so this only happens on the first launch after the change.
        if (!String.valueOf(LAYOUT_VERSION).equals(p.getProperty("layout"))) {
            for (java.util.Iterator<String> it = posMap.keySet().iterator(); it.hasNext();) {
                if (!it.next().startsWith("v.")) it.remove();
            }
            saveSettings();
        }
    }

    private static void saveSettings() {
        java.util.Properties p = new java.util.Properties();
        p.setProperty("layout", String.valueOf(LAYOUT_VERSION));
        for (int i = 0; i < MOD_IDS.length; i++) {
            p.setProperty("mod." + MOD_IDS[i],
                enabled(MOD_IDS[i]) ? "true" : "false");
        }
        for (java.util.Map.Entry<String, float[]> e : posMap.entrySet()) {
            p.setProperty("pos." + e.getKey(), e.getValue()[0] + "," + e.getValue()[1]);
        }
        try {
            java.io.File f = settingsFile();
            f.getParentFile().mkdirs();
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            try { p.store(out, "TrapGaint HUD mods"); } finally { out.close(); }
        } catch (Throwable t) {
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods settings save failed: " + t);
        }
    }

    /** Toggle a mod by registry index (invoked from menu click handling). */
    public static void toggle(int idx) {
        try {
            if (idx < 0 || idx >= MOD_IDS.length) return;
            String key = "trapgaint.mod." + MOD_IDS[idx];
            boolean now = "true".equals(System.getProperty(key));
            System.setProperty(key, now ? "false" : "true");
            if (MOD_IDS[idx].equals("stopwatch") && !now) stopwatchStart = System.currentTimeMillis();
            saveSettings();
        } catch (Throwable ignored) {}
    }

    // ======================= reflection draw layer =======================

    // Resolved once per game classloader; volatile-safe single-thread (render thread only).
    private static boolean drawResolved = false;
    private static boolean drawBroken = false;
    private static boolean modernEra = false;              // true = GuiGraphics, false = PoseStack+Font
    private static java.lang.reflect.Method mFill;         // GuiGraphics.fill(IIIII) | GuiComponent.fill(PS,IIIII) static
    private static java.lang.reflect.Method mDrawString;   // GuiGraphics.drawString(Font,String,III) | Font.drawShadow(PS,String,FFI)
    private static java.lang.reflect.Method mDrawFlat;     // same, shadow off: drawString(...,Z) | Font.draw(PS,String,FFI)
    private static java.lang.reflect.Method mFontWidth;    // Font.width(String)
    private static Object fontObj;                         // Minecraft.font instance
    private static java.lang.reflect.Method mGuiW, mGuiH;  // Window.getGuiScaledWidth/Height
    private static java.lang.reflect.Method mGfxW, mGfxH;  // GuiGraphics.guiWidth/guiHeight (1.20+)
    private static java.lang.reflect.Field mGfxMouseX, mGfxMouseY; // 26.x extractor GUI-space cursor
    private static Object gfxForSize;                      // current-frame gfx for mGfxW/mGfxH
    private static Object windowObj;
    private static Object minecraftObj;

    /** Package-private: {@link AnimatedCape} resolves its texture classes the same way. */
    static Class<?> load(ClassLoader cl, String named) throws ClassNotFoundException {
        String obf = TrapGaintClientAgent.mc(named);
        try { return cl.loadClass(named.replace('/', '.')); }
        catch (ClassNotFoundException e) { return cl.loadClass(obf.replace('/', '.')); }
    }

    /** Chooses between methods that share one shape. The mapped or deobfuscated
     *  name comes first, because OptiFine patches the vanilla GUI classes and adds
     *  its own methods with identical shapes while getMethods() order is
     *  unspecified: on 1.19.4 a shape-only match handed back an outline helper
     *  instead of fill, so every HUD plate, border and crosshair drew as a hollow
     *  box that grew with its coordinates. When no name matches (a version with no
     *  mapping for it), take the lexicographically smallest name — obfuscation
     *  runs a, b, c... over the members the class declares itself, so the vanilla
     *  one sorts ahead of anything a patch appends. */
    static java.lang.reflect.Method pickShaped(
            java.util.List<java.lang.reflect.Method> cands, String mapped, String plain, String what) {
        java.lang.reflect.Method byShape = null;
        for (int i = 0; i < cands.size(); i++) {
            java.lang.reflect.Method m = cands.get(i);
            String n = m.getName();
            if (n.equals(plain) || n.equals(mapped)) return m;
            if (byShape == null || n.compareTo(byShape.getName()) < 0) byShape = m;
        }
        if (cands.size() > 1) TrapGaintClientAgent.debugLog("[TrapGaint] HudMods: " + what
            + " matched by shape only, " + cands.size() + " candidates, chose "
            + (byShape == null ? "none" : byShape.getName()));
        return byShape;
    }

    private static void resolveDraw(Object gfx) {
        if (drawResolved || drawBroken) return;
        try {
            ClassLoader cl = gfx.getClass().getClassLoader();
            if (cl == null) cl = Thread.currentThread().getContextClassLoader();

            // Minecraft.getInstance()
            Class<?> mcClass = load(cl, "net/minecraft/client/Minecraft");
            java.lang.reflect.Method getInstance = null;
            String giName = TrapGaintClientAgent.mm("net/minecraft/client/Minecraft", "getInstance");
            for (java.lang.reflect.Method m : mcClass.getMethods()) {
                if ((m.getName().equals("getInstance") || m.getName().equals(giName))
                    && m.getParameterCount() == 0 && m.getReturnType() == mcClass
                    && java.lang.reflect.Modifier.isStatic(m.getModifiers())) { getInstance = m; break; }
            }
            if (getInstance == null) { drawBroken = true; return; }
            minecraftObj = getInstance.invoke(null);
            if (minecraftObj == null) return; // too early; retry next frame

            // Minecraft.font (mapped field name, else first Font-typed field)
            Class<?> fontClass = load(cl, "net/minecraft/client/gui/Font");
            String fontField = TrapGaintClientAgent.mf("net/minecraft/client/Minecraft", "font");
            for (java.lang.reflect.Field f : mcClass.getDeclaredFields()) {
                if (f.getType() == fontClass
                    && (f.getName().equals(fontField) || f.getName().equals("font") || fontObj == null)) {
                    f.setAccessible(true);
                    Object v = f.get(minecraftObj);
                    if (v != null) { fontObj = v; if (f.getName().equals(fontField) || f.getName().equals("font")) break; }
                }
            }
            if (fontObj == null) { drawBroken = true; return; }

            // Window + gui-scaled size
            String winField = TrapGaintClientAgent.mf("net/minecraft/client/Minecraft", "window");
            Class<?> winClass = load(cl, "com/mojang/blaze3d/platform/Window");
            for (java.lang.reflect.Field f : mcClass.getDeclaredFields()) {
                if (f.getType() == winClass) {
                    f.setAccessible(true);
                    windowObj = f.get(minecraftObj);
                    if (f.getName().equals(winField) || f.getName().equals("window")) break;
                }
            }
            if (windowObj != null) {
                String gw = TrapGaintClientAgent.mm("com/mojang/blaze3d/platform/Window", "getGuiScaledWidth");
                String gh = TrapGaintClientAgent.mm("com/mojang/blaze3d/platform/Window", "getGuiScaledHeight");
                for (java.lang.reflect.Method m : winClass.getMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == int.class) {
                        if (m.getName().equals("getGuiScaledWidth") || m.getName().equals(gw)) mGuiW = m;
                        if (m.getName().equals("getGuiScaledHeight") || m.getName().equals(gh)) mGuiH = m;
                    }
                }
            }

            // Era A: gfx has fill(int,int,int,int,int) => GuiGraphics (1.20+).
            // CAUTION: renderOutline(IIIII)V and fill(IIIII)V share one shape, and
            // drawCenteredString(Font,String,III) matches drawString's shape — picking
            // by shape alone grabs the wrong one (hollow boxes, shifted text). Prefer
            // the mapped/named method; fall back to shape only if no name matches.
            String fillName = TrapGaintClientAgent.mm("net/minecraft/client/gui/GuiGraphics", "fill");
            String dsName = TrapGaintClientAgent.mm("net/minecraft/client/gui/GuiGraphics", "drawString");
            java.util.List<java.lang.reflect.Method> fillCands =
                new java.util.ArrayList<java.lang.reflect.Method>();
            for (java.lang.reflect.Method m : gfx.getClass().getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 5 && pt[0] == int.class && pt[1] == int.class
                    && pt[2] == int.class && pt[3] == int.class && pt[4] == int.class
                    && m.getReturnType() == void.class) {
                    modernEra = true;
                    fillCands.add(m);
                }
            }
            mFill = pickShaped(fillCands, fillName, "fill", "GuiGraphics.fill");
            if (modernEra) {
                // drawString/text(Font, String, int, int, int) — never use a centered overload
                java.lang.reflect.Method dsByShape = null;
                java.lang.reflect.Method dsByMappedName = null;
                String centeredName = TrapGaintClientAgent.mm(
                    "net/minecraft/client/gui/GuiGraphics", "drawCenteredString");
                for (java.lang.reflect.Method m : gfx.getClass().getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 5 && pt[0].isAssignableFrom(fontClass) && pt[1] == String.class
                        && pt[2] == int.class && pt[3] == int.class && pt[4] == int.class) {
                        String methodName = m.getName();
                        if (methodName.equals("drawString") || methodName.equals("text")) {
                            mDrawString = m;
                            break;
                        }
                        if (dsByMappedName == null && methodName.equals(dsName)
                            && !methodName.equals(centeredName)) dsByMappedName = m;
                        if (dsByShape == null && methodName.indexOf("center") < 0) dsByShape = m;
                    }
                }
                if (mDrawString == null) mDrawString = dsByMappedName;
                if (mDrawString == null) mDrawString = dsByShape;
                // The 6-arg overload carries the shadow flag. Keystroke labels turn
                // dark on a light plate, where a drop shadow reads as a bold
                // double-strike, so they need a way to opt out of it.
                java.lang.reflect.Method flatByShape = null;
                for (java.lang.reflect.Method m : gfx.getClass().getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length != 6 || !pt[0].isAssignableFrom(fontClass) || pt[1] != String.class
                        || pt[2] != int.class || pt[3] != int.class || pt[4] != int.class
                        || pt[5] != boolean.class || m.getName().indexOf("center") >= 0) continue;
                    if (mDrawString != null && m.getName().equals(mDrawString.getName())) {
                        mDrawFlat = m; break;                 // the same method, one arg wider
                    }
                    if (flatByShape == null) flatByShape = m;
                }
                if (mDrawFlat == null) mDrawFlat = flatByShape;
                // guiWidth()/guiHeight() on GuiGraphics — more reliable than Window fields
                String gwName = TrapGaintClientAgent.mm("net/minecraft/client/gui/GuiGraphics", "guiWidth");
                String ghName = TrapGaintClientAgent.mm("net/minecraft/client/gui/GuiGraphics", "guiHeight");
                for (java.lang.reflect.Method m : gfx.getClass().getMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == int.class) {
                        if (m.getName().equals("guiWidth") || m.getName().equals(gwName)) mGfxW = m;
                        else if (m.getName().equals("guiHeight") || m.getName().equals(ghName)) mGfxH = m;
                    }
                }
                // 26.x constructs GuiGraphicsExtractor with mouse coordinates already
                // converted into GUI space. Prefer these over GLFW/window ratios so
                // clicks continue to line up when the GUI scale changes.
                try {
                    mGfxMouseX = gfx.getClass().getDeclaredField("mouseX");
                    mGfxMouseY = gfx.getClass().getDeclaredField("mouseY");
                    mGfxMouseX.setAccessible(true);
                    mGfxMouseY.setAccessible(true);
                } catch (Throwable ignored) {
                    mGfxMouseX = null;
                    mGfxMouseY = null;
                }
            } else {
                // Era B: gfx is a PoseStack. Font.draw(PoseStack,String,float,float,int)
                // and Font.drawShadow(...) share one shape. HUD text wants the shadowed
                // one (which is what the 1.20+ drawString above does by default) and
                // keystroke labels want the flat one, so keep both.
                String shName = TrapGaintClientAgent.mm("net/minecraft/client/gui/Font", "drawShadow");
                String drName = TrapGaintClientAgent.mm("net/minecraft/client/gui/Font", "draw");
                java.lang.reflect.Method anyShape = null;
                for (java.lang.reflect.Method m : fontClass.getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 5 && pt[0].isAssignableFrom(gfx.getClass()) && pt[1] == String.class
                        && pt[2] == float.class && pt[3] == float.class && pt[4] == int.class) {
                        String n = m.getName();
                        if (anyShape == null) anyShape = m;
                        if (n.equals("drawShadow") || n.equals(shName)) mDrawString = m;
                        else if (n.equals("draw") || n.equals(drName)) mDrawFlat = m;
                    }
                }
                if (mDrawString == null) mDrawString = anyShape;
                if (mDrawFlat == null) mDrawFlat = mDrawString;
                // GuiComponent.fill(PoseStack, int, int, int, int, int) — static.
                // OptiFine patches this class and adds a second public static method
                // with the very same shape that takes (x, y, width, height, argb) and
                // strokes an outline, so a shape-only match turned every plate, border
                // and crosshair into a hollow box on 1.19.4. Vanilla declares exactly
                // one static (PoseStack,int,int,int,int,int)V and the JVM forbids a
                // second method with the same name and descriptor, so name plus shape
                // identifies fill exactly.
                Class<?> guiComp = load(cl, "net/minecraft/client/gui/GuiComponent");
                String gcFill = TrapGaintClientAgent.mm("net/minecraft/client/gui/GuiComponent", "fill");
                java.util.List<java.lang.reflect.Method> gcFillCands =
                    new java.util.ArrayList<java.lang.reflect.Method>();
                for (java.lang.reflect.Method m : guiComp.getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (!java.lang.reflect.Modifier.isStatic(m.getModifiers()) || pt.length != 6
                        || !pt[0].isAssignableFrom(gfx.getClass())
                        || pt[1] != int.class || pt[2] != int.class || pt[3] != int.class
                        || pt[4] != int.class || pt[5] != int.class
                        || m.getReturnType() != void.class) continue;
                    gcFillCands.add(m);
                }
                mFill = pickShaped(gcFillCands, gcFill, "fill", "GuiComponent.fill");
            }

            // Font.width(String) — width() is overloaded over String, Component and
            // FormattedCharSequence, so a mapping that names the wrong overload used to
            // leave this null and every plate fell back to a 6px-per-character guess.
            // Only the String overload has this shape.
            String wName = TrapGaintClientAgent.mm("net/minecraft/client/gui/Font", "width");
            java.util.List<java.lang.reflect.Method> widthCands =
                new java.util.ArrayList<java.lang.reflect.Method>();
            for (java.lang.reflect.Method m : fontClass.getMethods()) {
                if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == String.class
                    && m.getReturnType() == int.class) widthCands.add(m);
            }
            mFontWidth = pickShaped(widthCands, wName, "width", "Font.width");

            if (mFill == null || mDrawString == null) {
                TrapGaintClientAgent.debugLog("[TrapGaint] HudMods: draw methods unresolved (era="
                    + (modernEra ? "GuiGraphics" : "PoseStack") + " gfx=" + gfx.getClass().getName() + ")");
                drawBroken = true;
                return;
            }
            drawResolved = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods draw layer ready, era="
                + (modernEra ? "GuiGraphics" : "PoseStack"));
        } catch (Throwable t) {
            drawBroken = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods resolveDraw failed: " + t);
        }
    }

    private static void fill(Object gfx, int x0, int y0, int x1, int y1, int argb) {
        try {
            if (modernEra) mFill.invoke(gfx, x0, y0, x1, y1, argb);
            else mFill.invoke(null, gfx, x0, y0, x1, y1, argb);
        } catch (Throwable ignored) {}
    }

    private static void text(Object gfx, String s, int x, int y, int argb) {
        try {
            if (modernEra) mDrawString.invoke(gfx, fontObj, s, x, y, argb);
            else mDrawString.invoke(fontObj, gfx, s, (float) x, (float) y, argb);
        } catch (Throwable ignored) {}
    }

    /** Text without the drop shadow. Keystroke labels always sit on a plate that
     *  supplies the contrast, and on the light pressed plate a shadow reads as a
     *  bold double-strike. Falls back to shadowed text if this version hides the
     *  flag-carrying overload. */
    private static void textFlat(Object gfx, String s, int x, int y, int argb) {
        if (mDrawFlat == null) { text(gfx, s, x, y, argb); return; }
        try {
            if (modernEra) mDrawFlat.invoke(gfx, fontObj, s, x, y, argb, Boolean.FALSE);
            else mDrawFlat.invoke(fontObj, gfx, s, (float) x, (float) y, argb);
        } catch (Throwable ignored) {}
    }

    private static int textWidth(String s) {
        try { if (mFontWidth != null) return (Integer) mFontWidth.invoke(fontObj, s); }
        catch (Throwable ignored) {}
        return s.length() * 6;
    }

    private static int guiWidth() {
        try {
            if (vGuiW > 0) return vGuiW; // normalized virtual canvas active
            if (mGfxW != null && gfxForSize != null) return (Integer) mGfxW.invoke(gfxForSize);
            if (mGuiW != null && windowObj != null) return (Integer) mGuiW.invoke(windowObj);
        } catch (Throwable ignored) {}
        return 480;
    }

    private static int guiHeight() {
        try {
            if (vGuiH > 0) return vGuiH; // normalized virtual canvas active
            if (mGfxH != null && gfxForSize != null) return (Integer) mGfxH.invoke(gfxForSize);
            if (mGuiH != null && windowObj != null) return (Integer) mGuiH.invoke(windowObj);
        } catch (Throwable ignored) {}
        return 270;
    }

    // ---- GUI-scale normalization (ALL versions) ----
    // Our overlay draws in gui units, so without correction its on-screen size
    // follows the GUI Scale video setting and differs between versions. Wrap the
    // drawing in a pose scale that re-normalizes to one fixed target — "GUI
    // scale 2" in SCREEN points (2 x HiDPI pixel ratio in framebuffer terms) —
    // and lay out against matching virtual dimensions. The overlay then has the
    // exact same size on every version and every GUI Scale setting. No-op when
    // the current scale already equals the target; fail-open on any miss.
    private static java.lang.reflect.Method mUiPoseM;                 // modern: gfx.pose()
    private static java.lang.reflect.Method mUiPush, mUiPop, mUiScFF, mUiScFFF;
    private static boolean normBroken = false, normLogged = false;
    private static final int[] fbWArr = new int[1], fbHArr = new int[1];
    private static int vGuiW = 0, vGuiH = 0;
    private static float normK = 1f;
    private static Object uiPoseObj = null;

    private static int realGuiWidth() {
        try {
            if (modernEra && mGfxW != null && gfxForSize != null) return (Integer) mGfxW.invoke(gfxForSize);
            if (mGuiW != null && windowObj != null) return (Integer) mGuiW.invoke(windowObj);
        } catch (Throwable ignored) {}
        return 0;
    }

    private static int realGuiHeight() {
        try {
            if (modernEra && mGfxH != null && gfxForSize != null) return (Integer) mGfxH.invoke(gfxForSize);
            if (mGuiH != null && windowObj != null) return (Integer) mGuiH.invoke(windowObj);
        } catch (Throwable ignored) {}
        return 0;
    }

    private static boolean beginUiNorm(Object gfx, long win) {
        if (normBroken || gfx == null || win == 0 || glfwBroken
            || mGetFramebufferSize == null) return false;
        try {
            mGetFramebufferSize.invoke(null, win, fbWArr, fbHArr);
            int realW = realGuiWidth();
            if (fbWArr[0] <= 0 || fbHArr[0] <= 0 || realW <= 0) return false;
            int mcScale = Math.max(1, Math.round(fbWArr[0] / (float) realW));
            int pixelRatio = 1;
            if (mGetWindowSize != null) {
                mGetWindowSize.invoke(null, win, winW, winH);
                if (winW[0] > 0) pixelRatio = Math.max(1, Math.round(fbWArr[0] / (float) winW[0]));
            }
            int target = 2 * pixelRatio;
            while (target > 1 && (fbWArr[0] / target < 320 || fbHArr[0] / target < 240)) target--;
            if (mcScale == target) { vGuiW = 0; vGuiH = 0; normK = 1f; return false; }
            // resolve the pose object + push/pop/scale (once)
            Object pose;
            if (modernEra) {
                if (mUiPoseM == null) {
                    String pn = TrapGaintClientAgent.mm("net/minecraft/client/gui/GuiGraphics", "pose");
                    for (java.lang.reflect.Method m : gfx.getClass().getMethods()) {
                        if (m.getParameterCount() == 0 && !m.getReturnType().isPrimitive()
                            && (m.getName().equals("pose") || m.getName().equals(pn)
                                || m.getReturnType().getName().equals("org.joml.Matrix3x2fStack"))) {
                            mUiPoseM = m;
                            break;
                        }
                    }
                    if (mUiPoseM == null) { normBroken = true; return false; }
                }
                pose = mUiPoseM.invoke(gfx);
            } else {
                pose = gfx; // 1.16-1.19: gfx IS the PoseStack
            }
            if (pose == null) return false;
            if (mUiPush == null) {
                Class<?> pc = pose.getClass();
                try {
                    mUiPush = pc.getMethod("pushMatrix");   // joml Matrix3x2fStack
                    mUiPop = pc.getMethod("popMatrix");
                } catch (NoSuchMethodException ignored) {}
                String pu = TrapGaintClientAgent.mm("com/mojang/blaze3d/vertex/PoseStack", "pushPose");
                String po = TrapGaintClientAgent.mm("com/mojang/blaze3d/vertex/PoseStack", "popPose");
                String sc = TrapGaintClientAgent.mm("com/mojang/blaze3d/vertex/PoseStack", "scale");
                for (java.lang.reflect.Method m : pc.getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    String n = m.getName();
                    if (pt.length == 0 && m.getReturnType() == void.class && mUiPush == null) {
                        // handled below by name to keep push/pop distinct
                    }
                    if (pt.length == 0 && m.getReturnType() == void.class) {
                        if (mUiPush == null && (n.equals("pushPose") || n.equals(pu))) mUiPush = m;
                        else if (mUiPop == null && (n.equals("popPose") || n.equals(po))) mUiPop = m;
                    } else if (n.equals("scale") || n.equals(sc)) {
                        if (pt.length == 2 && pt[0] == float.class && pt[1] == float.class) mUiScFF = m;
                        else if (pt.length == 3 && pt[0] == float.class && pt[1] == float.class
                                 && pt[2] == float.class) mUiScFFF = m;
                    }
                }
                if (mUiScFF == null && pc.getName().startsWith("org.joml")) {
                    // joml scale(float,float) lives on the Matrix3x2f superclass
                    for (java.lang.reflect.Method m : pc.getMethods()) {
                        Class<?>[] pt = m.getParameterTypes();
                        if (m.getName().equals("scale") && pt.length == 2
                            && pt[0] == float.class && pt[1] == float.class) { mUiScFF = m; break; }
                    }
                }
                if (mUiPush == null || mUiPop == null || (mUiScFF == null && mUiScFFF == null)) {
                    normBroken = true;
                    return false;
                }
            }
            float k = target / (float) mcScale;
            vGuiW = fbWArr[0] / target;
            vGuiH = fbHArr[0] / target;
            normK = k;
            mUiPush.invoke(pose);
            if (mUiScFF != null) mUiScFF.invoke(pose, k, k);
            else mUiScFFF.invoke(pose, k, k, 1f);
            uiPoseObj = pose;
            if (!normLogged) {
                normLogged = true;
                TrapGaintClientAgent.debugLog("[TrapGaint] HudMods scale normalize: mc="
                    + mcScale + " target=" + target + " era=" + (modernEra ? "modern" : "legacy"));
            }
            return true;
        } catch (Throwable t) {
            normBroken = true;
            return false;
        }
    }

    private static void endUiNorm() {
        try { if (uiPoseObj != null) mUiPop.invoke(uiPoseObj); } catch (Throwable ignored) {}
        uiPoseObj = null;
        vGuiW = 0;
        vGuiH = 0;
        normK = 1f;
    }

    // ======================= GLFW input polling =======================

    private static java.lang.reflect.Method mGetCurrentContext, mGetKey, mGetMouseButton, mGetCursorPos, mGetWindowSize;
    private static java.lang.reflect.Method mGetFramebufferSize;
    private static boolean glfwBroken = false;
    private static final double[] curX = new double[1], curY = new double[1];
    private static final int[] winW = new int[1], winH = new int[1];

    private static void resolveGlfw(ClassLoader cl) {
        if (mGetCurrentContext != null || glfwBroken) return;
        try {
            Class<?> glfw;
            try { glfw = cl.loadClass("org.lwjgl.glfw.GLFW"); }
            catch (ClassNotFoundException e) { glfw = Class.forName("org.lwjgl.glfw.GLFW"); }
            mGetCurrentContext = glfw.getMethod("glfwGetCurrentContext");
            mGetKey = glfw.getMethod("glfwGetKey", long.class, int.class);
            mGetMouseButton = glfw.getMethod("glfwGetMouseButton", long.class, int.class);
            mGetCursorPos = glfw.getMethod("glfwGetCursorPos", long.class, double[].class, double[].class);
            mGetWindowSize = glfw.getMethod("glfwGetWindowSize", long.class, int[].class, int[].class);
            try {
                mGetFramebufferSize = glfw.getMethod("glfwGetFramebufferSize",
                    long.class, int[].class, int[].class);
            } catch (Throwable optional) { /* legacy normalization simply stays off */ }
        } catch (Throwable t) {
            glfwBroken = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods GLFW resolve failed: " + t);
        }
    }

    private static long window() {
        try { if (mGetCurrentContext != null) return (Long) mGetCurrentContext.invoke(null); }
        catch (Throwable ignored) {}
        return 0L;
    }

    private static boolean keyDown(long win, int key) {
        try { return win != 0 && (Integer) mGetKey.invoke(null, win, key) == 1; }
        catch (Throwable ignored) { return false; }
    }

    private static boolean mouseDown(long win, int btn) {
        try { return win != 0 && (Integer) mGetMouseButton.invoke(null, win, btn) == 1; }
        catch (Throwable ignored) { return false; }
    }

    // ======================= mod state =======================

    private static final long START_MS = System.currentTimeMillis();

    // FPS: self-counted frames
    private static int frameCount = 0;
    private static long fpsWindowStart = 0;
    private static int fpsValue = 0;

    // CPS: click timestamp rings (polling edge-detect; MouseHandler events preferred when wired)
    private static final long[] leftClicks = new long[64];
    private static final long[] rightClicks = new long[64];
    private static int leftHead = 0, rightHead = 0;
    private static boolean lastLeft = false, lastRight = false;
    private static boolean cpsEventMode = false; // true once real events arrive

    // Stopwatch
    static long stopwatchStart = System.currentTimeMillis();

    // Cached per-second strings (avoid per-frame allocation)
    private static long cacheSecond = 0;
    private static String clockStr = "", memStr = "", playStr = "", dateStr = "";

    // Speedometer: horizontal blocks-per-second from player position deltas.
    private static double[] lastSpeedPos = null;
    private static long lastSpeedTime = 0;
    private static String speedStr = "0.0 BPS";

    /** Real click events forwarded from a MouseHandler hook (button, action). */
    public static void onMouseButton(int button, int action) {
        try {
            if (action != 1) return;
            cpsEventMode = true;
            recordClick(button == 1);
        } catch (Throwable ignored) {}
    }

    // session click stats (CPS Max / Click Total mods)
    private static long totalClicks = 0;
    private static int maxCps = 0;

    private static void recordClick(boolean right) {
        totalClicks++;
        long now = System.currentTimeMillis();
        if (right) { rightClicks[rightHead & 63] = now; rightHead++; }
        else       { leftClicks[leftHead & 63] = now; leftHead++; }
    }

    private static int cps(long[] ring) {
        long cutoff = System.currentTimeMillis() - 1000L;
        int n = 0;
        for (int i = 0; i < 64; i++) if (ring[i] >= cutoff) n++;
        return n;
    }

    // ======================= player data (mappings first, heuristics second) =======================

    private static boolean playerResolved = false, playerBroken = false;
    private static java.lang.reflect.Field fPlayer;    // Minecraft.player
    private static java.lang.reflect.Field fPosition;  // Entity.position (Vec3)
    private static java.lang.reflect.Field fVecX, fVecY, fVecZ;

    private static void resolvePlayer() {
        if (playerResolved || playerBroken || minecraftObj == null) return;
        try {
            Class<?> mcClass = minecraftObj.getClass();
            String mappedPlayer = TrapGaintClientAgent.mf("net/minecraft/client/Minecraft", "player");

            // Pass 1: mapped field name (post-mappings-regen path)
            for (java.lang.reflect.Field f : mcClass.getDeclaredFields()) {
                if (f.getName().equals(mappedPlayer) || f.getName().equals("player")) {
                    fPlayer = f; break;
                }
            }

            // Pass 2: structural — find the Entity root by its Vec3-typed field.
            // Vec3 is uniquely shaped: exactly 3 public final double fields.
            if (fPlayer == null) {
                for (java.lang.reflect.Field f : mcClass.getDeclaredFields()) {
                    Class<?> root = entityRootOf(f.getType());
                    // player is declared as a SUBCLASS (LocalPlayer); fields declared
                    // as the Entity root itself (cameraEntity) are skipped.
                    if (root != null && root != f.getType()) { fPlayer = f; break; }
                }
            }
            if (fPlayer == null) { playerBroken = true; return; }
            fPlayer.setAccessible(true);

            fPosition = positionFieldOf(fPlayer.getType());
            if (fPosition == null) { playerBroken = true; return; }
            fPosition.setAccessible(true);
            java.lang.reflect.Field[] xyz = vec3Fields(fPosition.getType());
            fVecX = xyz[0]; fVecY = xyz[1]; fVecZ = xyz[2];
            playerResolved = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods player resolver ready ("
                + fPlayer.getName() + "/" + fPosition.getName() + ")");
        } catch (Throwable t) {
            playerBroken = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods resolvePlayer failed: " + t);
        }
    }

    /** Entity.position out of a player class chain, made accessible so the
     *  offline probe can run it against real obfuscated jars. Skips statics
     *  (26.x keeps a DEFAULT_VEHICLE_ATTACHMENT Vec3 constant on the player
     *  class) and prefers the name where the runtime is deobfuscated;
     *  otherwise the first non-static Vec3 in Entity's declaration order,
     *  which is position — deltaMovement follows it. */
    static java.lang.reflect.Field positionFieldOf(Class<?> playerType) {
        Class<?> root = entityRootOf(playerType);
        if (root == null) return null;
        String mapped = TrapGaintClientAgent.mf("net/minecraft/world/entity/Entity", "position");
        java.lang.reflect.Field first = null;
        for (java.lang.reflect.Field f : root.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || !isVec3(f.getType())) continue;
            if (f.getName().equals("position") || f.getName().equals(mapped)) return f;
            if (first == null) first = f;
        }
        return first;
    }

    /** Walk the superclass chain and return the HIGHEST class declaring a
     *  Vec3-shaped instance field — Entity, which is where position lives.
     *  Stopping at the first match instead lands on a subclass that keeps a
     *  vector of its own (1.19.4's AbstractClientPlayer holds the previous
     *  tick's delta movement) and the HUD then reads a velocity as coordinates.
     *  Returns null when the chain has no such field. */
    private static Class<?> entityRootOf(Class<?> t) {
        Class<?> top = null;
        int depth = 0;
        for (Class<?> c = t; c != null && c != Object.class && depth < 12; c = c.getSuperclass(), depth++) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (isVec3(f.getType())) { top = c; break; }
            }
        }
        return top;
    }

    private static boolean isVec3(Class<?> t) {
        if (t.isPrimitive() || t.isArray() || t.getName().startsWith("java.")) return false;
        int pubFinalDoubles = 0, others = 0;
        for (java.lang.reflect.Field f : t.getDeclaredFields()) {
            int mod = f.getModifiers();
            if (java.lang.reflect.Modifier.isStatic(mod)) continue;
            if (f.getType() == double.class && java.lang.reflect.Modifier.isPublic(mod)
                && java.lang.reflect.Modifier.isFinal(mod)) pubFinalDoubles++;
            else others++;
        }
        return pubFinalDoubles == 3 && others == 0;
    }

    private static java.lang.reflect.Field[] vec3Fields(Class<?> vec3) {
        java.lang.reflect.Field[] out = new java.lang.reflect.Field[3];
        int i = 0;
        for (java.lang.reflect.Field f : vec3.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getType() == double.class && i < 3) {
                f.setAccessible(true);
                out[i++] = f;
            }
        }
        return out;
    }

    // Minecraft.screen — used to auto-close our overlay when a vanilla screen
    // (pause menu, inventory, chat) opens on top of it.
    private static java.lang.reflect.Field fScreen;
    private static boolean screenBroken = false;

    private static Object currentScreen() {
        if (screenBroken || minecraftObj == null) return null;
        try {
            if (fScreen == null) {
                ClassLoader cl = minecraftObj.getClass().getClassLoader();
                if (cl == null) cl = Thread.currentThread().getContextClassLoader();
                Class<?> screenClass = load(cl, "net/minecraft/client/gui/screens/Screen");
                for (java.lang.reflect.Field f : minecraftObj.getClass().getDeclaredFields()) {
                    if (f.getType() == screenClass) { f.setAccessible(true); fScreen = f; break; }
                }
                if (fScreen == null) { screenBroken = true; return null; }
            }
            return fScreen.get(minecraftObj);
        } catch (Throwable t) {
            screenBroken = true;
            return null;
        }
    }

    /** @return double[3] xyz or null when unavailable (menu hides Coords then). */
    private static double[] playerPos() {
        try {
            resolvePlayer();
            if (!playerResolved) return null;
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return null;
            Object vec = fPosition.get(player);
            if (vec == null) return null;
            return new double[]{ (Double) fVecX.get(vec), (Double) fVecY.get(vec), (Double) fVecZ.get(vec) };
        } catch (Throwable ignored) { return null; }
    }

    // ======================= render entry =======================

    /** Per-frame entry, invoked reflectively from the injected Gui hook. */
    public static void render(Object gfx) {
        try {
            if (gfx == null) return;
            gfxForSize = gfx;
            loadSettings();
            resolveDraw(gfx);
            if (!drawResolved) return;
            // Unrelated to the HUD, but this is the only per-frame render-thread callback
            // the agent owns, and the cape animation has to upload on that thread.
            AnimatedCape.tick(minecraftObj);
            resolveGlfw(gfx.getClass().getClassLoader() != null
                ? gfx.getClass().getClassLoader() : ClassLoader.getSystemClassLoader());

            long now = System.currentTimeMillis();
            long win = window();

            // --- frame accounting (FPS) ---
            frameCount++;
            if (fpsWindowStart == 0) fpsWindowStart = now;
            if (now - fpsWindowStart >= 1000) {
                fpsValue = (int) (frameCount * 1000L / (now - fpsWindowStart));
                frameCount = 0;
                fpsWindowStart = now;
            }

            // --- CPS polling fallback (until real MouseHandler events arrive) ---
            if (!cpsEventMode && win != 0 && !glfwBroken) {
                boolean l = mouseDown(win, 0), r = mouseDown(win, 1);
                if (l && !lastLeft) recordClick(false);
                if (r && !lastRight) recordClick(true);
                lastLeft = l; lastRight = r;
            }

            // --- Zoom key -> property consumed by the FOV hook ---
            if (enabled("zoom") && win != 0 && !glfwBroken && keyDown(win, 67 /* GLFW_KEY_C */)) {
                System.setProperty("trapgaint.zoom", "0.25");
            } else {
                System.setProperty("trapgaint.zoom", "1.0");
            }

            // --- per-second cached strings ---
            long sec = now / 1000L;
            if (sec != cacheSecond) {
                cacheSecond = sec;
                java.util.Calendar c = java.util.Calendar.getInstance();
                clockStr = String.format("%02d:%02d", c.get(java.util.Calendar.HOUR_OF_DAY),
                    c.get(java.util.Calendar.MINUTE));
                Runtime rt = Runtime.getRuntime();
                long used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                long max = rt.maxMemory() / (1024 * 1024);
                memStr = used + "/" + max + " MB";
                long up = (now - START_MS) / 1000L;
                playStr = (up / 3600) + "h " + ((up / 60) % 60) + "m";
                dateStr = String.format("%02d/%02d/%04d", c.get(java.util.Calendar.DAY_OF_MONTH),
                    c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.YEAR));
                dayStr = enabled("daycounter") ? dayText() : null;
            }

            // --- speedometer sampling (4x/sec) ---
            if (enabled("speed")) {
                double[] sp = playerPos();
                if (sp != null) {
                    if (lastSpeedPos != null && now - lastSpeedTime >= 250) {
                        double dx = sp[0] - lastSpeedPos[0], dz = sp[2] - lastSpeedPos[2];
                        double bps = Math.sqrt(dx * dx + dz * dz) * 1000.0 / (now - lastSpeedTime);
                        speedStr = String.format("%.1f BPS", bps);
                        lastSpeedPos = sp;
                        lastSpeedTime = now;
                    } else if (lastSpeedPos == null) {
                        lastSpeedPos = sp;
                        lastSpeedTime = now;
                    }
                } else {
                    lastSpeedPos = null;
                }
            }

            // --- CPS Max tracking ---
            if (enabled("cpsmax")) {
                int cur = cps(leftClicks);
                if (cur > maxCps) maxCps = cur;
            }

            // --- potion list sampling (4x/sec) ---
            if (!enabled("potions")) potionsStr = null;
            else if (now - potionsSampled >= 250) {
                potionsSampled = now;
                potionsStr = potionsText();
            }

            // --- brightness override (restores itself whenever a screen opens) ---
            if (enabled("fullbright") || gammaForced) applyFullbright();

            // --- dark UI theme ---
            // The theme is a multiplier the agent patched into the drawing
            // layer and the Screen hook switches on per screen; the HUD pass
            // owes it one sweep of the resource pack an earlier build of this
            // mod installed, and one reset, because the HUD draws before any
            // screen does and must never come out tinted.
            clearTint();

            // A vanilla screen (ESC menu, inventory, chat) takes priority: close our
            // overlay immediately so the two never stack.
            boolean menuOpen = !"false".equals(System.getProperty("trapgaint.modmenu", "false"));
            if (menuOpen && currentScreen() != null) {
                System.setProperty("trapgaint.modmenu", "false");
                menuOpen = false;
            }

            // Normalize our drawing scale on ALL versions so the overlay has one
            // constant size regardless of version or GUI Scale setting.
            boolean norm = beginUiNorm(gfx, win);
            try {
                // --- HUD elements (skip while a menu overlay is up) ---
                if (!menuOpen) {
                    drawHudElements(gfx, win, null);
                }

                // --- overlay screens (Java-rendered) ---
                String mstate = System.getProperty("trapgaint.modmenu", "false");
                if ("hudedit".equals(mstate)) {
                    if (!editorActive) { editorActive = true; editLatch = true; }
                    renderHudEditor(gfx, win);
                } else {
                    if (editorActive) { editorActive = false; dragId = null; saveSettings(); }
                    if ("mods".equals(mstate)) {
                        renderMenu(gfx, win);
                    } else {
                        menuClickLatch = true; // swallow the click that opened the panel
                    }
                }
            } finally {
                if (norm) endUiNorm();
            }
        } catch (Throwable t) {
            // absolute fail-open: log once, never break the HUD
            if (!renderErrorLogged) {
                renderErrorLogged = true;
                TrapGaintClientAgent.debugLog("[TrapGaint] HudMods.render error: " + t);
            }
        }
    }

    private static boolean renderErrorLogged = false;

    /** id/text pairs for the text-box HUD elements, in default stack order. A
     *  third slot carries an ARGB colour; without one the text is white. */
    private static java.util.ArrayList<String[]> hudEntries() {
        java.util.ArrayList<String[]> list = new java.util.ArrayList<String[]>();
        if (enabled("fps")) list.add(new String[] { "fps", fpsValue + " FPS" });
        if (enabled("cps")) list.add(new String[] { "cps",
            cps(leftClicks) + " | " + cps(rightClicks) + " CPS" });
        if (enabled("ping")) {
            int ms = ping();
            if (ms >= 0) list.add(new String[] { "ping", ms + " ms",
                String.valueOf(pingColor(ms)) });
        }
        if (enabled("coords")) {
            double[] pos = playerPos();
            if (pos != null) list.add(new String[] { "coords",
                "XYZ: " + (int) Math.floor(pos[0]) + " "
                    + (int) Math.floor(pos[1]) + " " + (int) Math.floor(pos[2]) });
        }
        if (enabled("direction")) {
            String facing = directionText();
            if (facing != null) list.add(new String[] { "direction", facing });
        }
        if (enabled("daycounter") && dayStr != null) list.add(new String[] { "daycounter", dayStr });
        if (enabled("speed")) {
            double[] sp = playerPos();
            if (sp != null) list.add(new String[] { "speed", speedStr });
        }
        if (enabled("cpsmax")) list.add(new String[] { "cpsmax", "Max " + maxCps + " CPS" });
        if (enabled("sessionclicks")) list.add(new String[] { "sessionclicks", totalClicks + " Clicks" });
        if (enabled("date")) list.add(new String[] { "date", dateStr });
        if (enabled("watermark"))
            list.add(new String[] { "watermark", System.getProperty("trapgaint.watermark.text", "TrapGaint") });
        if (enabled("clock")) list.add(new String[] { "clock", clockStr });
        if (enabled("memory")) list.add(new String[] { "memory", memStr });
        if (enabled("playtime")) list.add(new String[] { "playtime", playStr });
        if (enabled("stopwatch")) {
            long sw = (System.currentTimeMillis() - stopwatchStart) / 1000L;
            list.add(new String[] { "stopwatch", String.format("%02d:%02d", sw / 60, sw % 60) });
        }
        if (enabled("potions") && potionsStr != null)
            list.add(new String[] { "potions", potionsStr, String.valueOf(0xFFAADDFF) });
        return list;
    }

    private static int argbOf(String[] entry) {
        if (entry.length < 3 || entry[2] == null) return 0xFFFFFFFF;
        try { return Integer.parseInt(entry[2]); } catch (Throwable ignored) { return 0xFFFFFFFF; }
    }

    // ============================ HUD chrome ============================
    // One look for every element, matching Lunar's HUD: a rounded translucent
    // plate, 4x3 of padding, shadowed text, 3px between stacked elements. The
    // corners are faked by dropping the corner pixel and softening its diagonal
    // neighbour, so a 2px radius costs nothing but fill() calls and draws the
    // same on GuiGraphics (1.20+) and PoseStack (1.16-1.19) versions.
    private static final int HUD_BG = 0x80000000;
    private static final int PAD_X = 4, PAD_Y = 3, LINE_H = 9, GLYPH_H = 8, GUTTER = 3;

    /** The same colour at {@code k} of its alpha. */
    private static int fadeA(int argb, float k) {
        int a = Math.round(((argb >>> 24) & 0xFF) * k);
        if (a < 0) a = 0; else if (a > 255) a = 255;
        return (a << 24) | (argb & 0xFFFFFF);
    }

    /** Channel-wise blend: {@code t} 0 keeps {@code from}, 1 reaches {@code to}. */
    private static int mixColor(int from, int to, float t) {
        int out = 0;
        for (int shift = 24; shift >= 0; shift -= 8) {
            int a = (from >>> shift) & 0xFF, b = (to >>> shift) & 0xFF;
            out |= (a + Math.round((b - a) * t)) << shift;
        }
        return out;
    }

    /** Rounded background plate; falls back to a square fill when too small. */
    private static void plate(Object gfx, int x, int y, int w, int h, int argb) {
        if (w <= 0 || h <= 0) return;
        if (w < 6 || h < 6) { fill(gfx, x, y, x + w, y + h, argb); return; }
        fill(gfx, x + 2, y, x + w - 2, y + h, argb);              // body
        fill(gfx, x, y + 2, x + 2, y + h - 2, argb);              // left edge
        fill(gfx, x + w - 2, y + 2, x + w, y + h - 2, argb);      // right edge
        int soft = fadeA(argb, 0.55f);                            // corner pixels
        fill(gfx, x + 1, y + 1, x + 2, y + 2, soft);
        fill(gfx, x + w - 2, y + 1, x + w - 1, y + 2, soft);
        fill(gfx, x + 1, y + h - 2, x + 2, y + h - 1, soft);
        fill(gfx, x + w - 2, y + h - 2, x + w - 1, y + h - 1, soft);
    }

    /** The 1px hairline around a plate of the same box, tracing the same faked
     *  corners. Only the compass wears one; the stacked elements stay flat. */
    private static void plateOutline(Object gfx, int x, int y, int w, int h, int argb) {
        if (w < 6 || h < 6) return;
        fill(gfx, x + 2, y, x + w - 2, y + 1, argb);              // top
        fill(gfx, x + 2, y + h - 1, x + w - 2, y + h, argb);      // bottom
        fill(gfx, x, y + 2, x + 1, y + h - 2, argb);              // left
        fill(gfx, x + w - 1, y + 2, x + w, y + h - 2, argb);      // right
        fill(gfx, x + 1, y + 1, x + 2, y + 2, argb);              // corners
        fill(gfx, x + w - 2, y + 1, x + w - 1, y + 2, argb);
        fill(gfx, x + 1, y + h - 2, x + 2, y + h - 1, argb);
        fill(gfx, x + w - 2, y + h - 2, x + w - 1, y + h - 1, argb);
    }

    // ---------------------------- placement -----------------------------
    // Nothing lives in a single column: every element belongs to a corner, and
    // the elements sharing that corner stack away from it. Each list runs from
    // the corner outward, so a top anchor grows downward and a bottom anchor
    // grows upward, and a right anchor keeps its right edges flush.
    //
    // The grouping is by what the element tells you: performance top-left,
    // time top-right, input bottom-left with the keystrokes it belongs to,
    // world and gear bottom-right, and the compass over the crosshair.
    private static final int A_TL = 0, A_TR = 1, A_BL = 2, A_BR = 3, A_TC = 4;
    private static final String[][] ANCHOR_ORDER = {
        { "watermark", "fps", "memory", "ping" },
        { "potions", "clock", "date", "playtime", "stopwatch" },
        { "keystrokes", "cps", "cpsmax", "sessionclicks" },
        { "armor", "coords", "direction", "daycounter", "speed" },
        { "compass" }
    };
    private static final int EDGE = 4;         // margin kept to the screen border

    /** Draw every HUD element at its anchored or dragged spot. When {@code rects}
     *  is non-null (HUD editor), also records {id, x, y, w, h} for hit-testing. */
    private static void drawHudElements(Object gfx, long win, java.util.ArrayList<Object[]> rects) {
        int gw = guiWidth(), gh = guiHeight();
        java.util.LinkedHashMap<String, Object[]> boxes = hudBoxes(gfx, win);
        int[] used = new int[ANCHOR_ORDER.length];
        for (int a = 0; a < ANCHOR_ORDER.length; a++) {
            for (String id : ANCHOR_ORDER[a]) {
                Object[] box = boxes.remove(id);
                if (box != null) place(gfx, win, box, a, used, gw, gh, rects);
            }
        }
        // A future element that nobody gave an anchor still gets drawn.
        while (!boxes.isEmpty()) {
            Object[] box = boxes.values().iterator().next();
            boxes.remove(box[0]);
            place(gfx, win, box, A_TL, used, gw, gh, rects);
        }
        if (enabled("crosshair")) drawCrosshair(gfx);
    }
    /** Everything to draw this frame, keyed by id: {id, w, h, lines, argb}. A
     *  widget carries a null line array and is drawn by id instead. Measuring
     *  before placing is what lets a corner stack know its own height, and it
     *  keeps an element this version cannot feed out of the stack entirely. */
    private static java.util.LinkedHashMap<String, Object[]> hudBoxes(Object gfx, long win) {
        java.util.LinkedHashMap<String, Object[]> out =
            new java.util.LinkedHashMap<String, Object[]>();
        for (String[] e : hudEntries()) {
            // Only the potion list is multi-line, but sizing every element from
            // its lines keeps one layout path for all of them.
            String[] lines = e[1].indexOf('\n') < 0 ? new String[] { e[1] } : e[1].split("\n");
            int textW = 0;
            for (String line : lines) textW = Math.max(textW, textWidth(line));
            // A glyph is 8px tall inside a 9px line box, so the plate balances on
            // GLYPH_H and only the gaps between lines use the full line height.
            out.put(e[0], new Object[] { e[0],
                Integer.valueOf(textW + PAD_X * 2),
                Integer.valueOf(GLYPH_H + LINE_H * (lines.length - 1) + PAD_Y * 2),
                lines, Integer.valueOf(argbOf(e)) });
        }
        // The widgets know their own size, but each has to answer whether it has
        // anything to show before it takes a slot — and before the editor makes
        // it draggable.
        if (enabled("keystrokes") && win != 0 && !glfwBroken) widget(out, "keystrokes", KEYS_W, KEYS_H);
        if (enabled("armor")) {
            resolveArmor(gfx);
            if (armorResolved) widget(out, "armor", ARMOR_W, ARMOR_H);
        }
        if (enabled("compass") && !Double.isNaN(yawDegrees())) widget(out, "compass", COMPASS_W, COMPASS_H);
        return out;
    }

    private static void widget(java.util.LinkedHashMap<String, Object[]> out, String id, int w, int h) {
        out.put(id, new Object[] { id, Integer.valueOf(w), Integer.valueOf(h), null, null });
    }
    /** Put one measured element where its anchor says, unless it has been dragged,
     *  then draw it. {@code used} carries how much of each stack is spoken for. */
    private static void place(Object gfx, long win, Object[] box, int anchor, int[] used,
                              int gw, int gh, java.util.ArrayList<Object[]> rects) {
        String id = (String) box[0];
        int w = ((Integer) box[1]).intValue(), h = ((Integer) box[2]).intValue();
        int x, y;
        float[] pinned = posMap.get(id);
        if (pinned != null) {
            // A dragged element leaves its stack, so the rest of the corner
            // closes up instead of keeping a hole where it used to be.
            x = Math.round(pinned[0] * (gw - w));
            y = Math.round(pinned[1] * (gh - h));
        } else {
            boolean right = anchor == A_TR || anchor == A_BR;
            boolean bottom = anchor == A_BL || anchor == A_BR;
            x = anchor == A_TC ? (gw - w) / 2 : right ? gw - EDGE - w : EDGE;
            y = bottom ? gh - EDGE - h - used[anchor] : EDGE + used[anchor];
            used[anchor] += h + GUTTER;
        }
        String[] lines = (String[]) box[3];
        if (lines != null) {
            plate(gfx, x, y, w, h, HUD_BG);
            int argb = ((Integer) box[4]).intValue();
            // On the right half of the screen the lines hug the right edge, the
            // way Lunar's effect list does. Single-line elements are exactly
            // their text wide, so this only shows on the multi-line ones.
            boolean flush = x + w / 2 > gw / 2;
            for (int i = 0; i < lines.length; i++) {
                int tx = flush ? x + w - PAD_X - textWidth(lines[i]) : x + PAD_X;
                text(gfx, lines[i], tx, y + PAD_Y + LINE_H * i, argb);
            }
        } else if (id.equals("keystrokes")) {
            drawKeystrokes(gfx, win, x, y);
        } else if (id.equals("armor")) {
            drawArmor(gfx, x, y);
        } else if (id.equals("compass")) {
            drawCompass(gfx, x, y);
        }
        if (rects != null) {
            rects.add(new Object[] { id, Integer.valueOf(x), Integer.valueOf(y),
                Integer.valueOf(w), Integer.valueOf(h) });
        }
    }

    // Keystrokes cluster: W / ASD / LMB RMB / space bar at the given origin.
    // Lunar's look is a held cell flipping to white with dark text and fading
    // back when released; the mouse cells carry their own click rate under the
    // label, which is what the counter is for on a keystrokes overlay.
    static final int KEYS_W = 64, KEYS_H = 78;
    private static final int KEY_BG = 0x80000000, KEY_BG_DOWN = 0xE6FFFFFF;
    private static final int KEY_FG = 0xFFFFFFFF, KEY_FG_DOWN = 0xFF16171B;
    private static final long KEY_FADE = 140L;
    private static final boolean[] keyWas = new boolean[7];
    private static final long[] keyAt = new long[7];

    private static void drawKeystrokes(Object gfx, long win, int bx, int by) {
        if (win == 0 || glfwBroken) return;
        boolean w = keyDown(win, 87), a = keyDown(win, 65), s = keyDown(win, 83), d = keyDown(win, 68);
        boolean sp = keyDown(win, 32);
        boolean l = mouseDown(win, 0), r = mouseDown(win, 1);
        key(gfx, 0, bx + 22, by, 20, 20, "W", w);
        key(gfx, 1, bx, by + 22, 20, 20, "A", a);
        key(gfx, 2, bx + 22, by + 22, 20, 20, "S", s);
        key(gfx, 3, bx + 44, by + 22, 20, 20, "D", d);
        key(gfx, 4, bx, by + 44, 31, 22, "LMB\n" + cps(leftClicks), l);
        key(gfx, 5, bx + 33, by + 44, 31, 22, "RMB\n" + cps(rightClicks), r);
        key(gfx, 6, bx, by + 68, KEYS_W, 10, "", sp);
    }

    /** One keystroke cell. {@code cell} identifies it for the press fade, and
     *  the label may carry a second line, which the mouse cells use for CPS. */
    private static void key(Object gfx, int cell, int x, int y, int w, int h,
                            String label, boolean down) {
        long now = System.currentTimeMillis();
        if (keyWas[cell] != down) { keyWas[cell] = down; keyAt[cell] = now; }
        float p = Math.min(1f, (now - keyAt[cell]) / (float) KEY_FADE);
        float t = down ? p : 1f - p;
        plate(gfx, x, y, w, h, mixColor(KEY_BG, KEY_BG_DOWN, t));
        if (label.length() == 0) return;
        String[] lines = label.indexOf('\n') < 0 ? new String[] { label } : label.split("\n");
        int fg = mixColor(KEY_FG, KEY_FG_DOWN, t);
        int top = y + (h - (GLYPH_H + LINE_H * (lines.length - 1))) / 2;
        for (int i = 0; i < lines.length; i++) {
            textFlat(gfx, lines[i], x + (w - textWidth(lines[i])) / 2, top + LINE_H * i, fg);
        }
    }

    private static void drawCrosshair(Object gfx) {
        int cx = guiWidth() / 2, cy = guiHeight() / 2;
        fill(gfx, cx - 5, cy, cx + 4, cy + 1, 0xFFFFFFFF);
        fill(gfx, cx, cy - 5, cx + 1, cy + 4, 0xFFFFFFFF);
    }

    // ======================= Compass strip =======================
    // The navigation bar: a wide plate carrying a tick every 15 degrees of yaw,
    // scrolling under a fixed pointer with the live heading above it. Every 45th
    // degree is a compass point and wears its letter instead of a number, and
    // both ticks and labels fade towards the ends so the strip reads as a ribbon
    // that continues past its edges. Nearby players ride it as teal marks.
    static final int COMPASS_W = 220, COMPASS_H = 39;
    private static final int BAR_H = 26;                    // the plate; the rest is the readout
    private static final int TICK_STEP = 15;                // degrees between ticks
    private static final float DEG_PX = COMPASS_W / 120f;   // 120 degrees across the plate
    private static final int MARK_MAX = 5;                  // marks drawn, nearest first
    private static final String[] COMPASS_LETTER = { "S", "SW", "W", "NW", "N", "NE", "E", "SE" };
    private static final int TICK_MINOR = 0xFF98A2B3, TICK_MAJOR = 0xFFFFFFFF;
    private static final int LABEL_MINOR = 0xFFB8C1CE, LABEL_MAJOR = 0xFFFFFFFF;
    private static final int COMPASS_LINE = 0x40FFFFFF, COMPASS_EDGE = 0x33FFFFFF;
    private static final int MARK_TEAL = 0xFF3FE0A8;

    /** Draws the strip with its box at x,y. False when yaw is unavailable, so
     *  the caller can drop the editor hit box for this frame as well. */
    private static boolean drawCompass(Object gfx, int x, int y) {
        double yaw = yawDegrees();
        if (Double.isNaN(yaw)) return false;
        int by = y + COMPASS_H - BAR_H;                     // plate top
        int cx = x + COMPASS_W / 2;
        plate(gfx, x, by, COMPASS_W, BAR_H, HUD_BG);
        plateOutline(gfx, x, by, COMPASS_W, BAR_H, COMPASS_EDGE);

        // Baseline, drawn in chunks because a fill() takes one colour and this
        // line has to fade out with everything else standing on it.
        for (int px = x + 3; px < x + COMPASS_W - 3; px += 4) {
            int end = Math.min(px + 4, x + COMPASS_W - 3);
            fill(gfx, px, by + 13, end, by + 14, fadeA(COMPASS_LINE, edgeFade(px - cx)));
        }

        double first = Math.floor((yaw - 60.0) / TICK_STEP) * TICK_STEP;
        for (double t = first; t <= yaw + 60.0; t += TICK_STEP) {
            int px = cx + (int) Math.round((t - yaw) * DEG_PX);
            if (px < x + 3 || px >= x + COMPASS_W - 3) continue;
            int deg = (int) ((Math.round(t) % 360L + 360L) % 360L);
            boolean major = deg % 45 == 0;
            float k = edgeFade(px - cx);
            fill(gfx, px, by + (major ? 4 : 6), px + 1, by + 13,
                fadeA(major ? TICK_MAJOR : TICK_MINOR, k));
            String label = major ? COMPASS_LETTER[(deg / 45) % 8] : String.valueOf(deg);
            int lw = textWidth(label);
            if (px - lw / 2 < x + 2 || px + lw / 2 > x + COMPASS_W - 2) continue;
            text(gfx, label, px - lw / 2, by + 16, fadeA(major ? LABEL_MAJOR : LABEL_MINOR, k));
        }

        drawCompassMarks(gfx, x, by, cx, yaw);

        // Heading above the pointer, which aims down at whatever sits at centre.
        String heading = String.valueOf((int) (Math.round(yaw) % 360L));
        text(gfx, heading, cx - textWidth(heading) / 2, y, 0xFFFFFFFF);
        for (int i = 0; i < 4; i++) {
            fill(gfx, cx - 3 + i, y + 9 + i, cx + 4 - i, y + 10 + i, 0xF0FFFFFF);
        }
        return true;
    }

    /** Full brightness at the pointer down to a tenth at the ends, by distance
     *  from centre in pixels. */
    private static float edgeFade(int fromCenter) {
        float k = 1f - 0.85f * Math.abs(fromCenter) / (COMPASS_W / 2f);
        return k < 0.1f ? 0.1f : k;
    }

    /** Nearby players as marks on the strip: a teal stem where they stand,
     *  under their initial. Silent when the roster did not resolve. */
    private static void drawCompassMarks(Object gfx, int x, int by, int cx, double yaw) {
        java.util.ArrayList<Object[]> marks = compassMarks();
        if (marks == null || marks.isEmpty()) return;
        int drawn = 0, lastX = -999;                            // clear of any px, and of overflow
        for (Object[] mark : marks) {
            if (drawn >= MARK_MAX) break;
            double delta = ((Double) mark[1]).doubleValue() - yaw;
            while (delta > 180.0) delta -= 360.0;               // take the short way round
            while (delta < -180.0) delta += 360.0;
            if (Math.abs(delta) > 60.0) continue;               // behind the strip's ends
            int px = cx + (int) Math.round(delta * DEG_PX);
            if (px < x + 3 || px >= x + COMPASS_W - 3) continue;
            float k = Math.max(0.35f, edgeFade(px - cx));
            fill(gfx, px, by + 2, px + 1, by + 14, fadeA(MARK_TEAL, k));
            fill(gfx, px - 1, by + 2, px + 2, by + 3, fadeA(MARK_TEAL, k));
            drawn++;
            String initial = (String) mark[2];
            // Initials are chips above the plate, where this design puts heads.
            // Crowd them and they overlap, so the nearer player keeps the spot.
            if (initial == null || px - lastX < 11) continue;
            lastX = px;
            plate(gfx, px - 5, by - 11, 11, 11, fadeA(0xC8000000, k));
            text(gfx, initial, px - textWidth(initial) / 2, by - 9, fadeA(MARK_TEAL, k));
        }
    }

    // ======================= data sources (structure, not names) =======================
    // mappings.json only covers the render classes, so the mods below find their
    // data by shape. Each source keeps a *Resolved/*Broken pair: availableMods()
    // hides the card of a source this version does not expose instead of drawing
    // an empty element, and every read is wrapped so a mismatch stops at the mod.

    /** An instance field worth walking into: our own object type, not a JDK one. */
    private static boolean probeable(java.lang.reflect.Field field) {
        Class<?> type = field.getType();
        return !java.lang.reflect.Modifier.isStatic(field.getModifiers())
            && !type.isPrimitive() && !type.isArray()
            && !type.getName().startsWith("java.");
    }

    private static java.lang.reflect.Field firstIntField(Class<?> type) {
        for (java.lang.reflect.Field f : type.getDeclaredFields()) {
            if (f.getType() != int.class
                || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            return f;
        }
        return null;
    }

    /** The authlib profile behind a tab-list entry. authlib is never obfuscated,
     *  which is the one fixed point that makes PlayerInfo identifiable at all. */
    private static Object profileOf(Object subject) {
        if (subject == null) return null;
        try {
            for (java.lang.reflect.Method m : subject.getClass().getMethods()) {
                if (m.getParameterCount() != 0 || !m.getReturnType().getName()
                        .equals("com.mojang.authlib.GameProfile")) continue;
                try {
                    Object profile = m.invoke(subject);
                    if (profile != null) return profile;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** authlib 6 exposes getId()/getName(); the authlib 7 record exposes id()/name(). */
    private static String profileValue(Object profile, String a, String b) {
        if (profile == null) return "";
        for (String name : new String[] { a, b }) {
            try {
                Object value = profile.getClass().getMethod(name).invoke(profile);
                if (value != null) return String.valueOf(value);
            } catch (Throwable ignored) {}
        }
        return "";
    }
    private static String plainUuid(String value) {
        return value == null ? "" : value.replace("-", "").trim()
            .toLowerCase(java.util.Locale.ROOT);
    }

    private static String clockText(int seconds) {
        if (seconds < 0) seconds = 0;
        return String.format("%d:%02d", seconds / 60, seconds % 60);
    }

    // ---- Ping ----
    // Minecraft -> connection -> Map<UUID, PlayerInfo>. A tab-list entry is the
    // only client map value that hands out a GameProfile, and its first declared
    // int is the latency on every version (1.21.2 added tabListOrder after it).
    private static boolean pingResolved = false, pingBroken = false;
    private static java.lang.reflect.Field fConnection, fPlayerInfos, fLatency;
    private static long pingSampled = 0, pingProbed = 0;
    private static int pingAttempts = 0;
    private static int pingValue = -1;

    private static void resolvePing() {
        if (pingResolved || pingBroken || minecraftObj == null) return;
        long probe = System.currentTimeMillis();
        if (probe - pingProbed < 500) return;          // a scan reads every Minecraft field
        pingProbed = probe;
        if (++pingAttempts > 240) { pingBroken = true; return; }
        try {
            for (java.lang.reflect.Field owner : minecraftObj.getClass().getDeclaredFields()) {
                if (!probeable(owner)) continue;
                owner.setAccessible(true);
                Object connection = owner.get(minecraftObj);
                if (connection == null) continue;          // not joined to a world yet
                for (java.lang.reflect.Field map : connection.getClass().getDeclaredFields()) {
                    if (!java.util.Map.class.isAssignableFrom(map.getType())) continue;
                    if (!keyedByUuid(map)) continue;
                    map.setAccessible(true);
                    Object entries = map.get(connection);
                    if (!(entries instanceof java.util.Map)) continue;
                    for (Object info : ((java.util.Map<?, ?>) entries).values()) {
                        if (profileOf(info) == null) continue;
                        java.lang.reflect.Field latency = firstIntField(info.getClass());
                        if (latency == null) continue;
                        fConnection = owner;
                        fPlayerInfos = map;
                        fLatency = latency;
                        pingResolved = true;
                        TrapGaintClientAgent.debugLog("[TrapGaint] HudMods ping via "
                            + owner.getName() + "." + map.getName() + "/" + latency.getName());
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            pingBroken = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods ping unavailable: " + t);
        }
    }
    /** A raw Map is accepted; a generic one must be keyed by UUID like the tab list. */
    private static boolean keyedByUuid(java.lang.reflect.Field field) {
        try {
            java.lang.reflect.Type generic = field.getGenericType();
            if (!(generic instanceof java.lang.reflect.ParameterizedType)) return true;
            java.lang.reflect.Type[] args =
                ((java.lang.reflect.ParameterizedType) generic).getActualTypeArguments();
            return args.length != 2 || args[0] == java.util.UUID.class;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static int ping() {
        resolvePing();
        if (!pingResolved) return -1;
        long now = System.currentTimeMillis();
        if (now - pingSampled < 500) return pingValue;
        pingSampled = now;
        pingValue = -1;
        try {
            Object connection = fConnection.get(minecraftObj);
            if (connection == null) return -1;
            Object entries = fPlayerInfos.get(connection);
            if (!(entries instanceof java.util.Map)) return -1;
            String wantUuid = plainUuid(System.getProperty("trapgaint.player.uuid", ""));
            String wantName = System.getProperty("trapgaint.player.name", "").trim();
            Object only = null;
            int seen = 0;
            for (Object info : ((java.util.Map<?, ?>) entries).values()) {
                if (info == null) continue;
                seen++;
                only = info;
                Object profile = profileOf(info);
                if (profile == null) continue;
                if (!wantUuid.isEmpty()
                    && wantUuid.equals(plainUuid(profileValue(profile, "getId", "id")))) {
                    pingValue = fLatency.getInt(info);
                    return pingValue;
                }
                if (!wantName.isEmpty()
                    && wantName.equalsIgnoreCase(profileValue(profile, "getName", "name"))) {
                    pingValue = fLatency.getInt(info);
                    return pingValue;
                }
            }
            // An offline session may not match either identity, but then the tab
            // list holds exactly one player and that player is us.
            if (seen == 1 && only != null) pingValue = fLatency.getInt(only);
        } catch (Throwable ignored) {}
        return pingValue;
    }
    private static int pingColor(int ms) {
        if (ms <= 100) return 0xFF55FF55;
        if (ms <= 200) return 0xFFFFFF55;
        return 0xFFFF5555;
    }

    // ---- Day counter ----
    // The level is the only object hanging off the player that answers two
    // plausible tick counts (game time and day time). Day time is never ahead of
    // game time unless a command sets it, so the smaller reading is the day clock.
    private static boolean dayResolved = false, dayBroken = false;
    private static java.lang.reflect.Field fLevelField;
    private static java.lang.reflect.Method[] mClocks;
    private static long dayProbed = 0;
    private static int dayAttempts = 0;
    private static String dayStr = null;

    private static void resolveWorldTime() {
        if (dayResolved || dayBroken) return;
        resolvePlayer();
        if (!playerResolved) return;
        long now = System.currentTimeMillis();
        if (now - dayProbed < 500) return;             // probing invokes methods
        dayProbed = now;
        if (++dayAttempts > 240) { dayBroken = true; return; }
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return;
            for (Class<?> c = player.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (!probeable(f)) continue;
                    f.setAccessible(true);
                    Object value;
                    try { value = f.get(player); } catch (Throwable ignored) { continue; }
                    if (value == null) continue;
                    java.lang.reflect.Method[] clocks = tickClocks(value);
                    if (clocks == null) continue;
                    fLevelField = f;
                    mClocks = clocks;
                    dayResolved = true;
                    TrapGaintClientAgent.debugLog("[TrapGaint] HudMods day counter via "
                        + f.getName() + " (" + clocks.length + " clocks)");
                    return;
                }
            }
        } catch (Throwable t) {
            dayBroken = true;
        }
    }
    private static final long MAX_TICKS = 10000000000L;   // ~475k in-game days

    /** The no-arg long methods answering a plausible tick count, or null when
     *  fewer than two do — then this object is not a level. */
    private static java.lang.reflect.Method[] tickClocks(Object value) {
        java.util.ArrayList<java.lang.reflect.Method> found =
            new java.util.ArrayList<java.lang.reflect.Method>();
        try {
            for (java.lang.reflect.Method m : value.getClass().getMethods()) {
                if (m.getParameterCount() != 0 || m.getReturnType() != long.class) continue;
                if (m.getDeclaringClass() == Object.class) continue;
                long ticks;
                try { ticks = ((Long) m.invoke(value)).longValue(); }
                catch (Throwable ignored) { continue; }
                if (ticks < 0L || ticks > MAX_TICKS) continue;
                found.add(m);
            }
        } catch (Throwable ignored) {}
        if (found.size() < 2) return null;
        return found.toArray(new java.lang.reflect.Method[found.size()]);
    }

    private static String dayText() {
        resolveWorldTime();
        if (!dayResolved) return null;
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return null;
            Object level = fLevelField.get(player);
            if (level == null) return null;
            long best = -1L;
            for (java.lang.reflect.Method m : mClocks) {
                long ticks = ((Long) m.invoke(level)).longValue();
                if (ticks < 0L || ticks > MAX_TICKS) continue;
                if (best < 0L || ticks < best) best = ticks;
            }
            return best < 0L ? null : "Day " + (best / 24000L);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---- Direction ----
    // View and up are the entity's two unit-length (float)->Vec3 methods and a
    // single sample cannot tell them apart, so the raw yaw/pitch float pair is
    // used as the tiebreak: only the view vector can be rebuilt from two fields.
    private static boolean dirResolved = false, dirBroken = false;
    private static java.lang.reflect.Method mViewVector;
    private static long dirProbed = 0;
    private static int dirAttempts = 0;
    private static final String[] COMPASS =
        { "S (+Z)", "SW", "W (-X)", "NW", "N (-Z)", "NE", "E (+X)", "SE" };
    private static void resolveDirection() {
        if (dirResolved || dirBroken) return;
        resolvePlayer();
        if (!playerResolved || fPosition == null) return;
        long now = System.currentTimeMillis();
        if (now - dirProbed < 250) return;
        dirProbed = now;
        if (++dirAttempts > 240) { dirBroken = true; return; }
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return;
            Class<?> vec3 = fPosition.getType();
            java.util.ArrayList<java.lang.reflect.Method> methods =
                new java.util.ArrayList<java.lang.reflect.Method>();
            java.util.ArrayList<double[]> unit = new java.util.ArrayList<double[]>();
            for (java.lang.reflect.Method m : player.getClass().getMethods()) {
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 1 || params[0] != float.class
                    || m.getReturnType() != vec3) continue;
                double[] v;
                try { v = vector(m.invoke(player, Float.valueOf(1.0f))); }
                catch (Throwable ignored) { continue; }
                if (v == null) continue;
                double length = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
                if (Math.abs(length - 1.0) > 0.02) continue;   // a position, not a direction
                boolean duplicate = false;
                for (double[] seen : unit) {
                    if (Math.abs(seen[0] - v[0]) < 1.0E-6 && Math.abs(seen[1] - v[1]) < 1.0E-6
                        && Math.abs(seen[2] - v[2]) < 1.0E-6) { duplicate = true; break; }
                }
                if (duplicate) continue;
                methods.add(m);
                unit.add(v);
            }
            if (methods.isEmpty()) return;
            int view = methods.size() == 1 ? 0 : matchRotation(player, unit);
            if (view < 0) return;                              // retry on a later frame
            mViewVector = methods.get(view);
            dirResolved = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods direction via "
                + mViewVector.getName() + " of " + unit.size() + " candidates");
        } catch (Throwable t) {
            dirBroken = true;
        }
    }
    /** The candidate that some yaw/pitch float pair on the entity rebuilds, which
     *  is the view vector. -1 when no pair matches or two candidates match. */
    private static int matchRotation(Object player, java.util.ArrayList<double[]> unit) {
        java.util.ArrayList<Double> rots = new java.util.ArrayList<Double>();
        for (Class<?> c = player.getClass(); c != null && c != Object.class;
             c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (f.getType() != float.class
                    || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                try { rots.add(Double.valueOf(f.getFloat(player))); } catch (Throwable ignored) {}
            }
        }
        int winner = -1;
        for (int y = 0; y < rots.size(); y++) {
            for (int p = 0; p < rots.size(); p++) {
                if (p == y) continue;
                double yaw = Math.toRadians(rots.get(y).doubleValue());
                double pitch = Math.toRadians(rots.get(p).doubleValue());
                double ex = -Math.sin(yaw) * Math.cos(pitch);
                double ey = -Math.sin(pitch);
                double ez = Math.cos(yaw) * Math.cos(pitch);
                for (int i = 0; i < unit.size(); i++) {
                    double[] v = unit.get(i);
                    if (Math.abs(v[0] - ex) > 0.01 || Math.abs(v[1] - ey) > 0.01
                        || Math.abs(v[2] - ez) > 0.01) continue;
                    if (winner < 0) winner = i;
                    else if (winner != i) return -1;           // ambiguous this frame
                }
            }
        }
        return winner;
    }

    private static double[] vector(Object vec3) {
        try {
            if (vec3 == null || fVecX == null || fVecY == null || fVecZ == null) return null;
            return new double[] { ((Double) fVecX.get(vec3)).doubleValue(),
                ((Double) fVecY.get(vec3)).doubleValue(),
                ((Double) fVecZ.get(vec3)).doubleValue() };
        } catch (Throwable ignored) {
            return null;
        }
    }
    /** Where the player looks, in Minecraft yaw degrees: 0 is south (+Z) and the
     *  count runs 0-359 clockwise through west. NaN until the view vector
     *  resolves, which is also what hides both compass cards. */
    private static double yawDegrees() {
        resolveDirection();
        if (!dirResolved) return Double.NaN;
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return Double.NaN;
            double[] v = vector(mViewVector.invoke(player, Float.valueOf(1.0f)));
            if (v == null) return Double.NaN;
            return bearingOf(-v[0], v[2]);
        } catch (Throwable ignored) {
            return Double.NaN;
        }
    }

    /** The 0-359 yaw of a horizontal direction, given its components already in
     *  view-vector order (negated X, then Z). */
    private static double bearingOf(double negX, double z) {
        double deg = Math.toDegrees(Math.atan2(negX, z));
        return deg < 0.0 ? deg + 360.0 : deg;
    }

    private static String directionText() {
        double yaw = yawDegrees();
        if (Double.isNaN(yaw)) return null;
        return COMPASS[((int) Math.floor((yaw + 22.5) / 45.0)) % 8];
    }

    // ---- Compass markers ----
    // The other players on the strip. The level is identified by the shape of
    // its roster: the only collection hanging off the player that contains the
    // player itself. Names come from authlib's GameProfile, which keeps its real
    // class and method names in every mapping set because it is not Minecraft's.
    private static boolean markResolved = false, markBroken = false;
    private static java.lang.reflect.Field fMarkLevel;
    private static java.lang.reflect.Method mRoster, mProfile, mProfileName;
    private static long markProbed = 0;
    private static int markAttempts = 0;
    private static final double MARK_RANGE = 96.0;      // blocks

    private static void resolveMarkers() {
        if (markResolved || markBroken) return;
        resolvePlayer();
        if (!playerResolved || fPosition == null) return;
        long now = System.currentTimeMillis();
        if (now - markProbed < 500) return;              // probing invokes methods
        markProbed = now;
        if (++markAttempts > 240) { markBroken = true; return; }
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return;
            // The day counter already found the level on most versions; try that
            // field before walking every object hanging off the player.
            resolveWorldTime();
            if (fLevelField != null && acceptRoster(fLevelField, player)) return;
            for (Class<?> c = player.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (!probeable(f) || f == fLevelField) continue;
                    if (acceptRoster(f, player)) return;
                }
            }
        } catch (Throwable t) {
            markBroken = true;
        }
    }

    /** Take {@code field} as the level when its value answers a roster holding
     *  {@code self}, wiring the name reader at the same time. */
    private static boolean acceptRoster(java.lang.reflect.Field field, Object self) {
        field.setAccessible(true);
        Object value;
        try { value = field.get(self); } catch (Throwable ignored) { return false; }
        if (value == null) return false;
        java.lang.reflect.Method roster = rosterOf(value, self);
        if (roster == null) return false;
        fMarkLevel = field;
        mRoster = roster;
        resolveProfile(self);
        markResolved = true;
        TrapGaintClientAgent.debugLog("[TrapGaint] HudMods compass markers via "
            + field.getName() + "." + roster.getName() + "()"
            + (mProfileName == null ? " (no names)" : ""));
        return true;
    }

    /** The no-arg method on {@code level} answering a collection that holds
     *  {@code self} by identity, which only the player roster does. */
    private static java.lang.reflect.Method rosterOf(Object level, Object self) {
        try {
            for (java.lang.reflect.Method m : level.getClass().getMethods()) {
                if (m.getParameterCount() != 0 || m.getDeclaringClass() == Object.class
                    || !java.util.Collection.class.isAssignableFrom(m.getReturnType())) continue;
                Object out;
                try { out = m.invoke(level); } catch (Throwable ignored) { continue; }
                if (!(out instanceof java.util.Collection)) continue;
                for (Object o : (java.util.Collection<?>) out) if (o == self) return m;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** GameProfile getter on the player class plus its name getter. Optional: a
     *  marker without a name still draws, just without its initial. */
    private static void resolveProfile(Object player) {
        try {
            for (java.lang.reflect.Method m : player.getClass().getMethods()) {
                if (m.getParameterCount() != 0
                    || !m.getReturnType().getName().equals("com.mojang.authlib.GameProfile")) continue;
                for (java.lang.reflect.Method n : m.getReturnType().getMethods()) {
                    if (n.getParameterCount() == 0 && n.getReturnType() == String.class
                        && (n.getName().equals("getName") || n.getName().equals("name"))) {
                        mProfile = m;
                        mProfileName = n;
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Nearby players as {distance, bearing degrees, initial-or-null}, nearest
     *  first, or null when the roster never resolved. */
    private static java.util.ArrayList<Object[]> compassMarks() {
        resolveMarkers();
        if (!markResolved) return null;
        double[] self = playerPos();
        if (self == null) return null;
        java.util.ArrayList<Object[]> marks = new java.util.ArrayList<Object[]>();
        try {
            Object player = fPlayer.get(minecraftObj);
            Object level = player == null ? null : fMarkLevel.get(player);
            if (level == null) return marks;
            Object out = mRoster.invoke(level);
            if (!(out instanceof java.util.Collection)) return marks;
            for (Object other : (java.util.Collection<?>) out) {
                if (other == null || other == player) continue;
                if (!fPosition.getDeclaringClass().isInstance(other)) continue;
                double[] p = vector(fPosition.get(other));
                if (p == null) continue;
                double dx = p[0] - self[0], dz = p[2] - self[2];
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist < 0.5 || dist > MARK_RANGE) continue;
                marks.add(new Object[] { Double.valueOf(dist),
                    Double.valueOf(bearingOf(-dx, dz)), initialOf(other) });
            }
        } catch (Throwable ignored) {
            return marks;
        }
        java.util.Collections.sort(marks, new java.util.Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) {
                return ((Double) a[0]).compareTo((Double) b[0]);
            }
        });
        return marks;
    }

    /** First letter of a player's name, uppercased, or null. */
    private static String initialOf(Object entity) {
        if (mProfile == null || mProfileName == null
            || !mProfile.getDeclaringClass().isInstance(entity)) return null;
        try {
            Object profile = mProfile.invoke(entity);
            if (profile == null) return null;
            String name = (String) mProfileName.invoke(profile);
            if (name == null || name.length() == 0) return null;
            return name.substring(0, 1).toUpperCase();
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---- Potion effects ----
    // The effect map is the one Map on the player whose declared value type is a
    // Minecraft class with two ints (duration, amplifier) and a translation key:
    // "effect." on 1.13+, "potion." before it.
    private static boolean potionsResolved = false, potionsBroken = false;
    private static java.lang.reflect.Field fEffects;
    private static Class<?> effectClass;
    private static java.lang.reflect.Method mEffectId;
    private static java.lang.reflect.Field[] effectInts;
    private static long potionsSampled = 0, potionsProbed = 0;
    private static int potionsAttempts = 0;
    private static String potionsStr = null;
    private static final String[] ROMAN =
        { "", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X" };

    private static void resolvePotions() {
        if (potionsResolved || potionsBroken) return;
        resolvePlayer();
        if (!playerResolved) return;
        long probe = System.currentTimeMillis();
        if (probe - potionsProbed < 500) return;
        potionsProbed = probe;
        if (++potionsAttempts > 240) { potionsBroken = true; return; }
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return;
            for (Class<?> c = player.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (!java.util.Map.class.isAssignableFrom(f.getType())) continue;
                    Class<?> effect = mapValueType(f);
                    if (effect == null || effect.getName().startsWith("java.")) continue;
                    if (intFields(effect).length < 2 || !hasTextGetter(effect)) continue;
                    f.setAccessible(true);
                    fEffects = f;
                    potionsResolved = true;
                    TrapGaintClientAgent.debugLog("[TrapGaint] HudMods potions via "
                        + f.getName() + " of " + effect.getName());
                    return;
                }
            }
        } catch (Throwable t) {
            potionsBroken = true;
        }
    }
    private static Class<?> mapValueType(java.lang.reflect.Field field) {
        try {
            java.lang.reflect.Type generic = field.getGenericType();
            if (!(generic instanceof java.lang.reflect.ParameterizedType)) return null;
            java.lang.reflect.Type[] args =
                ((java.lang.reflect.ParameterizedType) generic).getActualTypeArguments();
            if (args.length != 2) return null;
            java.lang.reflect.Type value = args[1];
            if (value instanceof java.lang.reflect.ParameterizedType) {
                value = ((java.lang.reflect.ParameterizedType) value).getRawType();
            }
            return value instanceof Class ? (Class<?>) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static java.lang.reflect.Field[] intFields(Class<?> type) {
        java.util.ArrayList<java.lang.reflect.Field> found =
            new java.util.ArrayList<java.lang.reflect.Field>();
        for (java.lang.reflect.Field f : type.getDeclaredFields()) {
            if (f.getType() != int.class
                || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            found.add(f);
        }
        return found.toArray(new java.lang.reflect.Field[found.size()]);
    }

    private static boolean hasTextGetter(Class<?> type) {
        try {
            for (java.lang.reflect.Method m : type.getMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == String.class
                    && m.getDeclaringClass() != Object.class) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String potionsText() {
        resolvePotions();
        if (!potionsResolved) return null;
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return null;
            Object map = fEffects.get(player);
            if (!(map instanceof java.util.Map)) return null;
            StringBuilder out = new StringBuilder();
            int shown = 0;
            for (Object effect : ((java.util.Map<?, ?>) map).values()) {
                if (shown >= 5) break;
                if (effect == null) continue;
                String line = effectLine(effect);
                if (line == null) return null;
                if (out.length() > 0) out.append('\n');
                out.append(line);
                shown++;
            }
            return out.length() == 0 ? null : out.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }
    /** "Speed II 1:23" for one effect instance, or null when the map turned out
     *  not to hold effects at all (which retires the mod). */
    private static String effectLine(Object effect) throws Exception {
        if (effectClass == null || !effectClass.isInstance(effect)) {
            effectClass = null;
            mEffectId = null;
            for (java.lang.reflect.Method m : effect.getClass().getMethods()) {
                if (m.getParameterCount() != 0 || m.getReturnType() != String.class) continue;
                if (m.getDeclaringClass() == Object.class) continue;
                String text;
                try { text = String.valueOf(m.invoke(effect)); }
                catch (Throwable ignored) { continue; }
                if (!text.startsWith("effect.") && !text.startsWith("potion.")) continue;
                mEffectId = m;
                break;
            }
            if (mEffectId == null) {
                potionsResolved = false;
                potionsBroken = true;
                return null;
            }
            effectClass = effect.getClass();
            effectInts = intFields(effectClass);
        }
        int[] values = new int[effectInts.length];
        for (int i = 0; i < values.length; i++) values[i] = effectInts[i].getInt(effect);
        int at = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == -1) { at = i; break; }         // 1.19+ infinite duration
            if (values[i] > values[at]) at = i;
        }
        // Duration is the largest int on the instance and the amplifier is
        // declared right after it on every version that has one.
        int amplifier = at + 1 < values.length ? values[at + 1] : 0;
        String level = amplifier > 0 && amplifier < ROMAN.length ? " " + ROMAN[amplifier] : "";
        String time = values[at] < 0 ? "**:**" : clockText(values[at] / 20);
        return prettyEffect(String.valueOf(mEffectId.invoke(effect))) + level + " " + time;
    }

    /** "effect.minecraft.fire_resistance" -> "Fire Resistance", "potion.moveSpeed" -> "Move Speed". */
    private static String prettyEffect(String id) {
        String tail = id == null ? "" : id;
        int dot = tail.lastIndexOf('.');
        if (dot >= 0) tail = tail.substring(dot + 1);
        tail = tail.replace('_', ' ');
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < tail.length(); i++) {
            char ch = tail.charAt(i);
            if (i > 0 && Character.isUpperCase(ch)
                && !Character.isUpperCase(tail.charAt(i - 1))) out.append(' ');
            out.append(i == 0 ? Character.toUpperCase(ch) : ch);
        }
        return out.toString();
    }
    // ---- Armor HUD ----
    // The worn stacks are the size-4 stack container on the same object that
    // holds the 27+ slot main inventory. 1.21.2 moved equipment behind an
    // EntityEquipment map where that shape is gone, so the card hides there.
    private static boolean armorResolved = false, armorBroken = false;
    private static java.lang.reflect.Field fInventory, fArmorSlots;
    private static Object emptyStack;
    private static java.lang.reflect.Method mRenderItem, mRenderDecor;
    private static Object itemRenderer;
    private static boolean itemOnGfx = false;
    private static long armorProbed = 0;
    private static int armorAttempts = 0;

    private static void resolveArmor(Object gfx) {
        if (armorResolved || armorBroken) return;
        resolvePlayer();
        if (!playerResolved || fontObj == null) return;
        long probe = System.currentTimeMillis();
        if (probe - armorProbed < 500) return;
        armorProbed = probe;
        if (++armorAttempts > 240) { armorBroken = true; return; }
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return;
            for (Class<?> c = player.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (!probeable(f)) continue;
                    f.setAccessible(true);
                    Object holder;
                    try { holder = f.get(player); } catch (Throwable ignored) { continue; }
                    if (holder == null) continue;
                    java.lang.reflect.Field slots = armorSlotsOf(holder);
                    if (slots == null) continue;
                    Class<?> stack = stackClassOf(slots.get(holder));
                    if (stack == null) continue;
                    if (!resolveItemDraw(gfx, stack)) { armorBroken = true; return; }
                    fInventory = f;
                    fArmorSlots = slots;
                    emptyStack = staticSelf(stack);
                    armorResolved = true;
                    TrapGaintClientAgent.debugLog("[TrapGaint] HudMods armor via "
                        + f.getName() + "." + slots.getName() + " drawn by "
                        + mRenderItem.getName());
                    return;
                }
            }
        } catch (Throwable t) {
            armorBroken = true;
        }
    }
    /** The size-4 stack container of an object that also holds the main inventory.
     *  Lists and the 1.8-era ItemStack[] both count. */
    private static java.lang.reflect.Field armorSlotsOf(Object holder) {
        java.lang.reflect.Field armor = null;
        boolean main = false;
        for (java.lang.reflect.Field f : holder.getClass().getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            if (!java.util.List.class.isAssignableFrom(f.getType()) && !f.getType().isArray()) continue;
            f.setAccessible(true);
            Object value;
            try { value = f.get(holder); } catch (Throwable ignored) { continue; }
            int size = containerSize(value);
            if (size >= 27) main = true;
            else if (size == 4 && armor == null && stackClassOf(value) != null) armor = f;
        }
        return main ? armor : null;
    }

    private static int containerSize(Object container) {
        try {
            if (container instanceof java.util.List) return ((java.util.List<?>) container).size();
            if (container != null && container.getClass().isArray()) {
                return java.lang.reflect.Array.getLength(container);
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static Object elementAt(Object container, int index) {
        try {
            if (container instanceof java.util.List) return ((java.util.List<?>) container).get(index);
            if (container != null && container.getClass().isArray()) {
                return java.lang.reflect.Array.get(container, index);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** The one class every element of the container has, i.e. ItemStack. */
    private static Class<?> stackClassOf(Object container) {
        Class<?> type = null;
        int size = containerSize(container);
        if (size < 0) return null;
        for (int i = 0; i < size; i++) {
            Object element = elementAt(container, i);
            if (element == null) continue;
            if (type == null) type = element.getClass();
            else if (type != element.getClass()) return null;
        }
        if (type == null && container.getClass().isArray()) {
            type = container.getClass().getComponentType();     // 1.8 keeps nulls in the array
        }
        if (type == null || type.isPrimitive() || type.getName().startsWith("java.")) return null;
        return type;
    }
    /** ItemStack.EMPTY: a class' own static instance. Null before 1.11, where an
     *  empty armor slot simply holds null. */
    private static Object staticSelf(Class<?> type) {
        try {
            for (java.lang.reflect.Field f : type.getDeclaredFields()) {
                if (f.getType() != type
                    || !java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Object value = f.get(null);
                if (value != null) return value;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 1.20+ GuiGraphics draws items itself; 1.16-1.19 leaves it to the ItemRenderer. */
    private static boolean resolveItemDraw(Object gfx, Class<?> stack) {
        Class<?> font = fontObj.getClass();
        if (gfx != null) {
            java.lang.reflect.Method draw = itemMethod(gfx.getClass(), stack, null);
            if (draw != null) {
                mRenderItem = draw;
                mRenderDecor = itemMethod(gfx.getClass(), stack, font);
                itemRenderer = null;
                itemOnGfx = true;
                return true;
            }
        }
        for (java.lang.reflect.Field f : minecraftObj.getClass().getDeclaredFields()) {
            if (!probeable(f)) continue;
            f.setAccessible(true);
            Object candidate;
            try { candidate = f.get(minecraftObj); } catch (Throwable ignored) { continue; }
            if (candidate == null) continue;
            java.lang.reflect.Method draw = itemMethod(candidate.getClass(), stack, null);
            if (draw == null) continue;
            mRenderItem = draw;
            mRenderDecor = itemMethod(candidate.getClass(), stack, font);
            itemRenderer = candidate;
            itemOnGfx = false;
            return true;
        }
        return false;
    }

    /** (stack,int,int)->void, or (font,stack,int,int)->void when font is given. */
    private static java.lang.reflect.Method itemMethod(Class<?> owner, Class<?> stack, Class<?> font) {
        for (java.lang.reflect.Method m : owner.getMethods()) {
            if (m.getReturnType() != void.class) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (font == null && pt.length == 3 && pt[0] == stack
                && pt[1] == int.class && pt[2] == int.class) return m;
            if (font != null && pt.length == 4 && pt[0].isAssignableFrom(font) && pt[1] == stack
                && pt[2] == int.class && pt[3] == int.class) return m;
        }
        return null;
    }
    static final int ARMOR_W = 20, ARMOR_H = 72;

    /** @return false when this version does not expose the worn stacks, so the
     *  caller can leave the element out of the editor as well. */
    private static boolean drawArmor(Object gfx, int x, int y) {
        resolveArmor(gfx);
        if (!armorResolved) return false;
        plate(gfx, x, y, ARMOR_W, ARMOR_H, HUD_BG);
        try {
            Object player = fPlayer.get(minecraftObj);
            if (player == null) return true;               // between worlds; keep the slot
            Object container = fArmorSlots.get(fInventory.get(player));
            int size = containerSize(container);
            for (int slot = 0; slot < 4 && slot < size; slot++) {
                // The container runs feet first; a HUD reads head first.
                Object stack = elementAt(container, size - 1 - slot);
                if (stack == null || stack == emptyStack) continue;
                Integer ix = Integer.valueOf(x + 2), iy = Integer.valueOf(y + 2 + slot * 17);
                if (itemOnGfx) mRenderItem.invoke(gfx, stack, ix, iy);
                else mRenderItem.invoke(itemRenderer, stack, ix, iy);
                if (mRenderDecor == null) continue;
                if (itemOnGfx) mRenderDecor.invoke(gfx, fontObj, stack, ix, iy);
                else mRenderDecor.invoke(itemRenderer, fontObj, stack, ix, iy);
            }
        } catch (Throwable t) {
            armorResolved = false;
            armorBroken = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods armor draw failed: " + t);
        }
        return true;
    }

    // ---- Fullbright ----
    // 1.19+ keeps brightness in the OptionInstance whose caption prints
    // "options.gamma"; its value is the one non-final Object field on the
    // instance, and writing it skips the slider's 0..1 clamp. The original goes
    // back whenever a screen is open, so vanilla never saves our value to
    // options.txt (quitting always passes through the pause menu).
    private static final double FULLBRIGHT = 10.0;
    private static boolean gammaResolved = false, gammaBroken = false;
    private static Object gammaOption, gammaOriginal;
    private static java.lang.reflect.Field fGammaValue;
    private static boolean gammaForced = false;

    private static void resolveGamma() {
        if (gammaResolved || gammaBroken || minecraftObj == null) return;
        try {
            for (java.lang.reflect.Field holder : minecraftObj.getClass().getDeclaredFields()) {
                if (!probeable(holder)) continue;
                holder.setAccessible(true);
                Object options = holder.get(minecraftObj);
                if (options == null || !holdsOptions(options.getClass())) continue;
                if (findGamma(options)) return;
            }
            // Options exists from startup, so a complete scan without a match means
            // this version keeps brightness in a plain field (pre-1.19): stop here.
            gammaBroken = true;
        } catch (Throwable t) {
            gammaBroken = true;
        }
    }
    /** Options is the object that repeats one own type across a dozen fields. */
    private static boolean holdsOptions(Class<?> type) {
        java.util.HashMap<String, Integer> counts = new java.util.HashMap<String, Integer>();
        for (java.lang.reflect.Field f : type.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType().isPrimitive() || f.getType().getName().startsWith("java.")) continue;
            Integer seen = counts.get(f.getType().getName());
            int next = seen == null ? 1 : seen.intValue() + 1;
            if (next >= 10) return true;
            counts.put(f.getType().getName(), Integer.valueOf(next));
        }
        return false;
    }

    private static boolean findGamma(Object options) throws Exception {
        for (java.lang.reflect.Field field : options.getClass().getDeclaredFields()) {
            if (!probeable(field)) continue;
            field.setAccessible(true);
            Object option = field.get(options);
            if (option == null || !captioned(option, "options.gamma")) continue;
            java.lang.reflect.Field value = mutableObjectField(option.getClass());
            if (value == null) continue;
            gammaOption = option;
            fGammaValue = value;
            gammaResolved = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods fullbright via "
                + field.getName() + "." + value.getName());
            return true;
        }
        return false;
    }

    /** The caption component of an option prints its own translation key. */
    private static boolean captioned(Object option, String key) {
        for (java.lang.reflect.Field f : option.getClass().getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType().isPrimitive()) continue;
            try {
                f.setAccessible(true);
                Object value = f.get(option);
                if (value != null && String.valueOf(value).contains(key)) return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /** OptionInstance's `T value` erases to a non-final Object; every other field
     *  on it is final or concretely typed. */
    private static java.lang.reflect.Field mutableObjectField(Class<?> type) {
        for (java.lang.reflect.Field f : type.getDeclaredFields()) {
            int mods = f.getModifiers();
            if (java.lang.reflect.Modifier.isStatic(mods)
                || java.lang.reflect.Modifier.isFinal(mods)) continue;
            if (f.getType() != Object.class) continue;
            f.setAccessible(true);
            return f;
        }
        return null;
    }
    private static void applyFullbright() {
        resolveGamma();
        if (!gammaResolved) return;
        try {
            if (enabled("fullbright") && currentScreen() == null) {
                Object current = fGammaValue.get(gammaOption);
                if (!(current instanceof Double)) {   // not the brightness option after all
                    gammaResolved = false;
                    gammaBroken = true;
                    return;
                }
                if (!gammaForced) {
                    gammaOriginal = current;
                    gammaForced = true;
                }
                if (((Double) current).doubleValue() < FULLBRIGHT) {
                    fGammaValue.set(gammaOption, Double.valueOf(FULLBRIGHT));
                }
            } else if (gammaForced) {
                gammaForced = false;
                if (gammaOriginal != null) fGammaValue.set(gammaOption, gammaOriginal);
                gammaOriginal = null;
            }
        } catch (Throwable t) {
            gammaResolved = false;
            gammaBroken = true;
            TrapGaintClientAgent.debugLog("[TrapGaint] HudMods fullbright failed: " + t);
        }
    }

    // ---- Dark theme ----
    // Vanilla's UI chrome is one family of light textures - panels, buttons,
    // slots, tabs, scrollbars - and every one of them is drawn by a single
    // method inside the version's drawing layer. The agent patches that method
    // to run its colour through a multiplier it also generates, so switching
    // the theme on is one int write: the chrome darkens from that frame on
    // while text, item stacks, entities, the world and our own HUD keep their
    // own colours and stay readable. Nothing is installed, nothing reloads, and
    // nothing is painted over the screen, so there is no layer to mislayer.
    private static final String TINT_PROP = "trapgaint.guitint";   // patched class
    private static final String HOOK_PROP = "trapgaint.darkhook";  // Screen hook
    private static final int TINT_K = 104;    // 104/256 - 41% of vanilla brightness
    private static boolean tintProbed, tintBroken, tintHeld;
    private static java.lang.reflect.Field tintK;

    /** The card only shows where both halves landed: the multiplier in the
     *  drawing layer and the screen hook that switches it on. */
    private static boolean darkAvailable() {
        return !tintBroken && System.getProperty(TINT_PROP) != null
            && System.getProperty(HOOK_PROP) != null;
    }

    /** Screen.render entry, invoked reflectively from the injected hook: dim
     *  vanilla's chrome for the screen that is about to draw. */
    public static void screenEnter(Object gfx) {
        try {
            loadSettings();
            sweepLegacyPack();
            if (tintBroken) return;
            // Our own panel draws its own colours from the background pass on
            // 1.20+, and nothing of vanilla's is visible behind it.
            boolean ours = !"false".equals(System.getProperty("trapgaint.modmenu", "false"));
            if (!enabled("darktheme") || ours) { setTint(0); return; }
            resolveTint(gfx);
            setTint(TINT_K);
        } catch (Throwable ignored) {}
    }

    /** Screen.render exit: hand the drawing layer back at full brightness, so
     *  the HUD and anything drawn outside a screen are never touched. */
    public static void screenExit(Object gfx) {
        try { setTint(0); } catch (Throwable ignored) {}
    }

    /** The HUD pass's share of the theme: sweep the pack an older build left
     *  behind, and undo a tint a screen closed without unwinding. */
    static void clearTint() {
        try {
            sweepLegacyPack();
            if (tintHeld) setTint(0);
        } catch (Throwable ignored) {}
    }

    /** 0 turns the multiplier off; 1..256 scales every GUI texture colour. */
    private static void setTint(int k) {
        if (tintK == null || (k == 0 && !tintHeld)) return;
        try {
            tintK.setInt(null, k);
            tintHeld = k > 0;
        } catch (Throwable t) {
            tintBroken = true;
            tintHeld = false;
        }
    }

    /** Find the field the agent added, on the class the agent named. The name
     *  comes from the property rather than from gfx because the two are not
     *  always the same class: on 26.x the blits live in an extractor beside the
     *  graphics object the hook hands us. */
    private static void resolveTint(Object gfx) {
        if (tintProbed) return;
        tintProbed = true;
        try {
            String owner = System.getProperty(TINT_PROP);
            if (owner == null) { tintBroken = true; return; }
            ClassLoader cl = gfx != null ? gfx.getClass().getClassLoader()
                : minecraftObj != null ? minecraftObj.getClass().getClassLoader() : null;
            if (cl == null) cl = ClassLoader.getSystemClassLoader();
            java.lang.reflect.Field f = Class.forName(owner.replace('/', '.'), false, cl)
                .getDeclaredField("trapgaint$k");
            f.setAccessible(true);
            tintK = f;
        } catch (Throwable t) {
            tintBroken = true;
        }
    }

    /** The instance's resourcepacks folder, or null. Minecraft holds it, or the
     *  game directory holding options.txt, in a File or Path field; the launcher
     *  also always passes --gameDir, which covers a version that keeps neither.
     *  Never creates anything - the only caller is the legacy-pack sweep. */
    private static java.io.File resourcePackDir() {
        java.io.File game = null;
        try {
            for (java.lang.reflect.Field f : minecraftObj.getClass().getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                Class<?> type = f.getType();
                if (type != java.io.File.class
                    && !java.nio.file.Path.class.isAssignableFrom(type)) continue;
                f.setAccessible(true);
                Object value = f.get(minecraftObj);
                java.io.File dir = value instanceof java.io.File ? (java.io.File) value
                    : value instanceof java.nio.file.Path
                        ? ((java.nio.file.Path) value).toFile() : null;
                if (dir == null) continue;
                if (dir.getName().equals("resourcepacks")) return existing(dir);
                if (game == null && new java.io.File(dir, "options.txt").isFile()) game = dir;
            }
        } catch (Throwable ignored) {}
        if (game == null) game = gameDirArgument();
        return game == null ? null : existing(new java.io.File(game, "resourcepacks"));
    }

    private static java.io.File existing(java.io.File dir) {
        return dir.isDirectory() ? dir : null;
    }
    /** --gameDir off the JVM's own command line. Paths may contain spaces, so the
     *  value runs up to the next argument rather than the next space. */
    private static java.io.File gameDirArgument() {
        String command = System.getProperty("sun.java.command", "");
        int at = command.indexOf("--gameDir ");
        if (at < 0) return null;
        String rest = command.substring(at + "--gameDir ".length()).trim();
        int end = rest.indexOf(" --");
        java.io.File dir = new java.io.File(end < 0 ? rest : rest.substring(0, end));
        return dir.isDirectory() ? dir : null;
    }

    /** One-time cleanup after the build that shipped this theme as a resource
     *  pack: the file sat in Options -> Resource Packs as a selected, red
     *  (incompatible) entry. Vanilla drops a selection whose file is gone, so
     *  deleting the file is the whole job. */
    private static final String[] LEGACY_PACKS = {
        "trapgaint-dark-theme.zip",
        "trapgaint-icons.zip"
    };
    private static boolean legacySwept = false;
    private static int legacyTries = 0;

    private static void sweepLegacyPack() {
        if (legacySwept || minecraftObj == null) return;
        try {
            java.io.File dir = resourcePackDir();
            if (dir == null) {
                if (++legacyTries > 600) legacySwept = true;   // no such folder here
                return;
            }
            legacySwept = true;
            java.io.File[] files = dir.listFiles();
            if (files == null) return;
            for (java.io.File f : files) {
                for (String legacyPack : LEGACY_PACKS) {
                    // The prefix also catches a half-written .tmp-<hex> stage file.
                    if (f.getName().startsWith(legacyPack) && f.delete()) {
                        TrapGaintClientAgent.debugLog("[TrapGaint] removed stale pack " + f.getName());
                        removeLegacyPackFromOptions(legacyPack);
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            legacySwept = true;
        }
    }

    /** Removes only TrapGaint's old generated pack entry. User packs and their
     *  order stay untouched. */
    private static void removeLegacyPackFromOptions(String packName) {
        try {
            java.io.File game = gameDirArgument();
            if (game == null) return;
            java.io.File options = new java.io.File(game, "options.txt");
            if (!options.isFile()) return;

            String entry = "\"file/" + packName + "\"";
            java.util.List<String> lines = java.nio.file.Files.readAllLines(
                options.toPath(), java.nio.charset.StandardCharsets.UTF_8);
            boolean changed = false;
            for (int i = 0; i < lines.size(); i++) {
                String before = lines.get(i);
                if (before.startsWith("resourcePacks:")
                    || before.startsWith("incompatibleResourcePacks:")) {
                    String after = before.replace("," + entry, "")
                        .replace(entry + ",", "").replace(entry, "");
                    if (!before.equals(after)) {
                        lines.set(i, after);
                        changed = true;
                    }
                }
            }
            if (changed) {
                java.nio.file.Files.write(options.toPath(), lines,
                    java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Throwable ignored) {}
    }

    // ======================= Java-rendered mods panel =======================

    private static boolean menuClickLatch = true; // debounce clicks
    private static int menuPage = 0;
    private static final int CARDS_PER_PAGE = 12; // 4 x 3

    /** Registry indices of mods that can actually work right now. */
    private static int[] availableMods() {
        int n = 0;
        int[] tmp = new int[MOD_IDS.length];
        for (int i = 0; i < MOD_IDS.length; i++) {
            String id = MOD_IDS[i];
            boolean ok;
            if (id.equals("coords") || id.equals("speed")) { resolvePlayer(); ok = !playerBroken; }
            else if (id.equals("keystrokes") || id.equals("cps") || id.equals("zoom")) ok = !glfwBroken;
            else if (id.equals("fps") || id.equals("clock") || id.equals("memory")
                  || id.equals("playtime") || id.equals("stopwatch") || id.equals("crosshair")
                  || id.equals("date") || id.equals("watermark")
                  || id.equals("cpsmax") || id.equals("sessionclicks")) ok = true;
            else if (id.equals("hidebossbar"))
                ok = System.getProperty("trapgaint.vanillahide", "").contains("bossbar");
            else if (id.equals("hidescoreboard"))
                ok = System.getProperty("trapgaint.vanillahide", "").contains("scoreboard");
            else if (id.equals("ping")) { resolvePing(); ok = pingResolved; }
            else if (id.equals("daycounter")) { resolveWorldTime(); ok = dayResolved; }
            else if (id.equals("direction") || id.equals("compass")) {
                resolveDirection(); ok = dirResolved;       // both read the same yaw
            }
            else if (id.equals("potions")) { resolvePotions(); ok = potionsResolved; }
            else if (id.equals("armor")) { resolveArmor(gfxForSize); ok = armorResolved; }
            else if (id.equals("fullbright")) { resolveGamma(); ok = gammaResolved; }
            else if (id.equals("darktheme")) ok = darkAvailable();
            else ok = false;
            if (ok) tmp[n++] = i;
        }
        int[] out = new int[n];
        System.arraycopy(tmp, 0, out, 0, n);
        return out;
    }

    private static void outlineRect(Object gfx, int x0, int y0, int x1, int y1, int argb) {
        fill(gfx, x0, y0, x1, y0 + 1, argb);
        fill(gfx, x0, y1 - 1, x1, y1, argb);
        fill(gfx, x0, y0, x0 + 1, y1, argb);
        fill(gfx, x1 - 1, y0, x1, y1, argb);
    }

    /** Cursor position in gui coordinates, or null when unavailable. */
    private static int[] mouseGui(Object gfx, long win, int gw, int gh) {
        // Poll GLFW first. The TrapGaint overlay is not a vanilla Screen, so on
        // 26.x GuiGraphicsExtractor.mouseX/mouseY can remain pinned to the center
        // while Minecraft still considers the mouse grabbed. The center of our
        // grid is the Playtime card, which made every click toggle Playtime.
        // GLFW reports the live absolute cursor even for this custom overlay.
        if (mGetCursorPos != null && mGetWindowSize != null && win != 0) {
            try {
                mGetCursorPos.invoke(null, win, curX, curY);
                mGetWindowSize.invoke(null, win, winW, winH);
                if (winW[0] > 0 && winH[0] > 0) {
                    return new int[] {
                        (int) (curX[0] * gw / winW[0]),
                        (int) (curY[0] * gh / winH[0])
                    };
                }
            } catch (Throwable ignored) {}
        }

        // Fallback for environments where GLFW cursor polling is unavailable.
        if (gfx != null && mGfxMouseX != null && mGfxMouseY != null
                && mGfxMouseX.getDeclaringClass().isAssignableFrom(gfx.getClass())) {
            try {
                int mx = mGfxMouseX.getInt(gfx);
                int my = mGfxMouseY.getInt(gfx);

                // GuiGraphicsExtractor exposes the cursor in Minecraft's real GUI
                // coordinate space. beginUiNorm may be drawing this menu on a
                // different virtual canvas, so using those coordinates directly
                // shifts every hit box whenever the configured GUI scale differs
                // from our normalized target scale (notably on 26.x). Convert the
                // cursor to the same canvas used by renderMenu/renderHudEditor.
                int realW = realGuiWidth();
                int realH = realGuiHeight();
                if (realW > 0 && realH > 0 && gw > 0 && gh > 0
                        && (realW != gw || realH != gh)) {
                    mx = Math.round(mx * (gw / (float) realW));
                    my = Math.round(my * (gh / (float) realH));
                }
                return new int[] { mx, my };
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /** Default gui-space rect {x, y, w, h} of a movable vanilla element. */
    private static int[] vanillaRect(String id, int gw, int gh) {
        if (id.equals("hotbar")) return new int[] { (gw - 182) / 2, gh - 22, 182, 22 };
        if (id.equals("health")) return new int[] { gw / 2 - 91, gh - 39, 81, 9 };
        if (id.equals("food"))   return new int[] { gw / 2 + 10, gh - 39, 81, 9 };
        if (id.equals("xp"))     return new int[] { (gw - 182) / 2, gh - 29, 182, 5 };
        return null;
    }

    private static boolean resolvePose(Object gfx) {
        if (poseBroken) return false;
        if (mPose != null) return true;
        try {
            String poseName = TrapGaintClientAgent.mm("net/minecraft/client/gui/GuiGraphics", "pose");
            for (java.lang.reflect.Method m : gfx.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && !m.getReturnType().isPrimitive()
                    && (m.getName().equals("pose") || m.getName().equals(poseName))) { mPose = m; break; }
            }
            if (mPose == null) { poseBroken = true; return false; }
            Object pose = mPose.invoke(gfx);
            Class<?> pc = pose.getClass();
            // joml Matrix3x2fStack (1.21.6+/26.x)
            try {
                mPushPose = pc.getMethod("pushMatrix");
                mPopPose = pc.getMethod("popMatrix");
            } catch (NoSuchMethodException ignored) {}
            if (mPushPose == null) {
                // PoseStack (1.20-1.21.5)
                String pushName = TrapGaintClientAgent.mm("com/mojang/blaze3d/vertex/PoseStack", "pushPose");
                String popName = TrapGaintClientAgent.mm("com/mojang/blaze3d/vertex/PoseStack", "popPose");
                for (java.lang.reflect.Method m : pc.getMethods()) {
                    if (m.getParameterCount() != 0) continue;
                    if (m.getName().equals("pushPose") || m.getName().equals(pushName)) mPushPose = m;
                    else if (m.getName().equals("popPose") || m.getName().equals(popName)) mPopPose = m;
                }
            }
            String transName = TrapGaintClientAgent.mm("com/mojang/blaze3d/vertex/PoseStack", "translate");
            for (java.lang.reflect.Method m : pc.getMethods()) {
                if (!(m.getName().equals("translate") || m.getName().equals(transName))) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 2 && pt[0] == float.class && pt[1] == float.class) { mTransFF = m; break; }
                if (pt.length == 3 && pt[0] == float.class) mTransFFF = m;
                else if (pt.length == 3 && pt[0] == double.class) mTransDDD = m;
            }
            if (mPushPose == null || mPopPose == null
                || (mTransFF == null && mTransFFF == null && mTransDDD == null)) {
                poseBroken = true;
                return false;
            }
            return true;
        } catch (Throwable t) {
            poseBroken = true;
            return false;
        }
    }

    /** Called from injected bytecode at the START of a vanilla element's render
     *  method: pushes a pose translation when the user moved that element. */
    public static void vanillaPre(String id, Object gfx) {
        try {
            if (gfx == null || poseBroken || mGfxW == null || mGfxH == null) return;
            float[] pp = posMap.get("v." + id);
            if (pp == null) return;
            if (vanillaPushed.contains(id)) return; // nested render call: already shifted
            int gw = (Integer) mGfxW.invoke(gfx), gh = (Integer) mGfxH.invoke(gfx);
            if (gw <= 0 || gh <= 0) return;
            int[] def = vanillaRect(id, gw, gh);
            if (def == null) return;
            int tx = Math.round(pp[0] * (gw - def[2])) - def[0];
            int ty = Math.round(pp[1] * (gh - def[3])) - def[1];
            if (tx == 0 && ty == 0) return;
            if (!resolvePose(gfx)) return;
            Object pose = mPose.invoke(gfx);
            mPushPose.invoke(pose);
            if (mTransFF != null) mTransFF.invoke(pose, (float) tx, (float) ty);
            else if (mTransFFF != null) mTransFFF.invoke(pose, (float) tx, (float) ty, 0f);
            else mTransDDD.invoke(pose, (double) tx, (double) ty, 0d);
            vanillaPushed.push(id);
        } catch (Throwable t) {
            poseBroken = true;
        }
    }

    /** Called from injected bytecode at the START of a hideable vanilla element's
     *  render method: true means "skip rendering this element entirely". */
    public static Boolean vanillaHidden(String elem) {
        try {
            // The vanilla crosshair yields to our Crosshair mod directly —
            // two crosshairs must never stack.
            if (elem.equals("crosshair")) return Boolean.valueOf(enabled("crosshair"));
            return Boolean.valueOf(enabled("hide" + elem));
        } catch (Throwable t) {
            return Boolean.FALSE;
        }
    }

    /** Balances {@link #vanillaPre}: pops the translation at every method exit. */
    public static void vanillaPost(String id, Object gfx) {
        try {
            if (vanillaPushed.isEmpty() || !vanillaPushed.peek().equals(id)) return;
            Object pose = mPose.invoke(gfx);
            mPopPose.invoke(pose);
            vanillaPushed.pop();
        } catch (Throwable t) {
            poseBroken = true;
        }
    }

    /** HUD editor: drag TrapGaint HUD elements and hooked vanilla elements
     *  (hotbar, hearts, food, xp) anywhere. ESC saves and returns to settings. */
    private static void renderHudEditor(Object gfx, long win) {
        int gw = guiWidth(), gh = guiHeight();
        fill(gfx, 0, 0, gw, gh, 0x30000000);

        // live elements + editor hit-boxes
        java.util.ArrayList<Object[]> rects = new java.util.ArrayList<Object[]>();
        drawHudElements(gfx, win, rects);
        // movable vanilla elements (only those the agent actually hooked).
        // Vanilla renders in REAL gui coordinates while the editor draws on the
        // normalized virtual canvas — convert rects by the normalization factor
        // so the gold boxes line up with the actual elements at any GUI Scale.
        String vh = System.getProperty("trapgaint.vanillahud", "");
        if (!vh.isEmpty()) {
            int rgw = realGuiWidth(), rgh = realGuiHeight();
            if (rgw <= 0 || rgh <= 0) { rgw = gw; rgh = gh; }
            for (String vid : vh.split(",")) {
                int[] rr = vanillaRect(vid, rgw, rgh);
                if (rr == null) continue;
                int vw = Math.round(rr[2] / normK), vhh = Math.round(rr[3] / normK);
                int defX = Math.round(rr[0] / normK), defY = Math.round(rr[1] / normK);
                float[] pp = posMap.get("v." + vid);
                int x0 = pp == null ? defX : Math.round(pp[0] * (gw - vw));
                int y0 = pp == null ? defY : Math.round(pp[1] * (gh - vhh));
                rects.add(new Object[] { "v." + vid, x0, y0, vw, vhh });
            }
        }

        String title = "HUD EDITOR";
        text(gfx, title, (gw - textWidth(title)) / 2, 6, 0xFFFFFFFF);
        String hint = "Drag elements to move them  |  R resets to defaults  |  ESC saves & exits";
        text(gfx, hint, (gw - textWidth(hint)) / 2, 18, 0xFFCCCCCC);

        // --- mouse handling (GLFW poll) ---
        if (win == 0 || glfwBroken) return;

        // R drops every saved position, which is the only way back to the default
        // layout once elements have been dragged. Latched: saveSettings() writes a
        // file, so it must not run once per frame while the key is held.
        boolean rDown = keyDown(win, 82);
        if (rDown && !resetLatch) {
            posMap.clear();
            dragId = null;
            saveSettings();
        }
        resetLatch = rDown;
        int[] m = mouseGui(gfx, win, gw, gh);
        if (m == null) return;
        boolean down = mouseDown(win, 0);
        if (!down) {
            if (dragId != null) { dragId = null; saveSettings(); }
            editLatch = false;
            return;
        }
        if (dragId != null) {
            // continue drag: update the normalized position from the cursor
            for (Object[] r : rects) {
                if (dragId.equals(r[0])) {
                    int w = (Integer) r[3], h = (Integer) r[4];
                    if (gw - w > 0 && gh - h > 0) {
                        posMap.put(dragId, new float[] {
                            clamp01((m[0] - dragDX) / (float) (gw - w)),
                            clamp01((m[1] - dragDY) / (float) (gh - h)) });
                    }
                    break;
                }
            }
            return;
        }
        if (editLatch) return;
        editLatch = true;
        // start dragging the topmost element under the cursor
        for (int i = rects.size() - 1; i >= 0; i--) {
            Object[] r = rects.get(i);
            int x = (Integer) r[1], y = (Integer) r[2], w = (Integer) r[3], h = (Integer) r[4];
            if (m[0] >= x - 1 && m[0] < x + w + 1 && m[1] >= y - 1 && m[1] < y + h + 1) {
                dragId = (String) r[0];
                dragDX = m[0] - x;
                dragDY = m[1] - y;
                return;
            }
        }
    }

    private static void renderMenu(Object gfx, long win) {
        int gw = guiWidth(), gh = guiHeight();

        // light dim backdrop (panel itself stays transparent)
        fill(gfx, 0, 0, gw, gh, 0x30000000);

        int[] mods = availableMods();
        int pages = Math.max(1, (mods.length + CARDS_PER_PAGE - 1) / CARDS_PER_PAGE);
        if (menuPage >= pages) menuPage = pages - 1;

        // panel geometry (centered; wide, translucent, outlined)
        int cols = 4, cw = 144, chh = 78;
        int footerH = pages > 1 ? 20 : 0;
        int pw = cols * cw + 2, ph = 22 + 3 * chh + footerH;
        int px = (gw - pw) / 2, py = (gh - ph) / 2;
        String title = "TRAPGAINT MODS";
        text(gfx, title, px + (pw - textWidth(title)) / 2, py + 8, 0xFFFFFFFF);

        // cards: 4 cols x 3 rows, edge-to-edge (no gaps, shared outline borders)
        int gridX = px + 1;
        int gridY = py + 22;
        int start = menuPage * CARDS_PER_PAGE;
        for (int slot = 0; slot < CARDS_PER_PAGE && start + slot < mods.length; slot++) {
            int idx = mods[start + slot];
            int col = slot % cols, row = slot / cols;
            int cx = gridX + col * cw, cy = gridY + row * chh;
            boolean on = enabled(MOD_IDS[idx]);
            // transparent card body: outline + label only, red button below
            outlineRect(gfx, cx, cy, cx + cw, cy + chh, 0x35FFFFFF);
            String name = MOD_NAMES[idx];
            text(gfx, name, cx + (cw - textWidth(name)) / 2, cy + 22, 0xFFFFFFFF);
            // full-width RED toggle button, flush with card bottom
            int btnH = 16;
            int btnY = cy + chh - btnH;
            String state = on ? "ACTIVATED" : "ACTIVATE";
            fill(gfx, cx, btnY, cx + cw, cy + chh, on ? 0xFFD93025 : 0xC07A1B15);
            fill(gfx, cx, btnY, cx + cw, btnY + 1, 0x35FFFFFF);
            text(gfx, state, cx + (cw - textWidth(state)) / 2, btnY + 4, 0xFFFFFFFF);
        }

        if (pages > 1) {
            int pillW = 18, dotW = 4, dotGap = 6, indicatorH = 6;
            int indicatorW = pillW + (pages - 1) * (dotW + dotGap);
            int indicatorX = px + (pw - indicatorW) / 2;
            int indicatorY = py + ph - 13;
            for (int page = 0; page < pages; page++) {
                int width = page == menuPage ? pillW : dotW;
                int color = page == menuPage ? 0xFFFFFFFF : 0x88FFFFFF;
                if (page == menuPage) {
                    fill(gfx, indicatorX + 2, indicatorY,
                        indicatorX + width - 2, indicatorY + indicatorH, color);
                    fill(gfx, indicatorX, indicatorY + 2,
                        indicatorX + width, indicatorY + indicatorH - 2, color);
                } else {
                    fill(gfx, indicatorX + 1, indicatorY,
                        indicatorX + width - 1, indicatorY + indicatorH, color);
                    fill(gfx, indicatorX, indicatorY + 1,
                        indicatorX + width, indicatorY + indicatorH - 1, color);
                }
                indicatorX += width + dotGap;
            }
        }

        outlineRect(gfx, px, py, px + pw, py + ph, 0x35FFFFFF);

        // --- click handling (GLFW poll, edge-detected) ---
        if (win == 0 || glfwBroken || mGetMouseButton == null) return;
        boolean down = mouseDown(win, 0);
        if (!down) { menuClickLatch = false; return; }
        if (menuClickLatch) return;
        menuClickLatch = true;
        int[] cursor = mouseGui(gfx, win, gw, gh);
        if (cursor == null) return;
        int mx = cursor[0], my = cursor[1];

        // page indicator and footer fallback navigation
        if (pages > 1 && my >= py + ph - 16 && my <= py + ph - 2) {
            int pillW = 18, dotW = 4, dotGap = 6;
            int indicatorW = pillW + (pages - 1) * (dotW + dotGap);
            int indicatorX = px + (pw - indicatorW) / 2;
            for (int page = 0; page < pages; page++) {
                int width = page == menuPage ? pillW : dotW;
                if (mx >= indicatorX && mx < indicatorX + width) {
                    menuPage = page;
                    return;
                }
                indicatorX += width + dotGap;
            }
            if (mx < px + pw / 2 && mx >= px) { menuPage = (menuPage + pages - 1) % pages; return; }
            if (mx >= px + pw / 2 && mx < px + pw) { menuPage = (menuPage + 1) % pages; return; }
        }
        // cards (edge-to-edge grid)
        for (int slot = 0; slot < CARDS_PER_PAGE && start + slot < mods.length; slot++) {
            int col = slot % cols, row = slot / cols;
            int cx = gridX + col * cw, cy = gridY + row * chh;
            if (mx >= cx && mx < cx + cw && my >= cy && my < cy + chh) {
                toggle(mods[start + slot]);
                return;
            }
        }
    }
}
