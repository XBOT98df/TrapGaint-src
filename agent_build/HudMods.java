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
        // dormant until mappings regen provides their data sources:
        "daycounter", "direction", "ping", "potions", "armor", "fullbright"
    };
    static final String[] MOD_NAMES = {
        "FPS", "CPS", "Keystrokes", "Coords", "Clock", "Memory",
        "Playtime", "Stopwatch", "Crosshair", "Zoom",
        "Speedometer", "Date", "Watermark", "Combo", "CPS Max", "Click Total",
        "Hide Bossbar", "Hide Sidebar",
        "Day Counter", "Direction", "Ping", "Potions", "Armor HUD", "Fullbright"
    };
    // Defaults for first run (before mods.properties exists)
    private static final boolean[] MOD_DEFAULTS = {
        true, true, false, true, false, false,
        false, false, false, true,
        false, false, false, false, false, false,
        false, false,
        false, false, false, false, false, false
    };

    private static boolean enabled(String id) {
        return "true".equals(System.getProperty("trapgaint.mod." + id));
    }

    // ======================= settings persistence =======================

    private static boolean settingsLoaded = false;

    // HUD editor: custom element positions as fractions of (gui size - element size),
    // so layouts survive resolution and gui-scale changes. Absent id = default spot.
    private static final java.util.HashMap<String, float[]> posMap =
        new java.util.HashMap<String, float[]>();
    private static String dragId = null;
    private static int dragDX = 0, dragDY = 0;
    private static boolean editLatch = false;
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
    }

    private static void saveSettings() {
        java.util.Properties p = new java.util.Properties();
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
    private static java.lang.reflect.Method mDrawString;   // GuiGraphics.drawString(Font,String,III) | Font.draw(PS,String,FFI)
    private static java.lang.reflect.Method mFontWidth;    // Font.width(String)
    private static Object fontObj;                         // Minecraft.font instance
    private static java.lang.reflect.Method mGuiW, mGuiH;  // Window.getGuiScaledWidth/Height
    private static java.lang.reflect.Method mGfxW, mGfxH;  // GuiGraphics.guiWidth/guiHeight (1.20+)
    private static java.lang.reflect.Field mGfxMouseX, mGfxMouseY; // 26.x extractor GUI-space cursor
    private static Object gfxForSize;                      // current-frame gfx for mGfxW/mGfxH
    private static Object windowObj;
    private static Object minecraftObj;

    private static Class<?> load(ClassLoader cl, String named) throws ClassNotFoundException {
        String obf = TrapGaintClientAgent.mc(named);
        try { return cl.loadClass(named.replace('/', '.')); }
        catch (ClassNotFoundException e) { return cl.loadClass(obf.replace('/', '.')); }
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
            java.lang.reflect.Method fillByShape = null;
            for (java.lang.reflect.Method m : gfx.getClass().getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 5 && pt[0] == int.class && pt[1] == int.class
                    && pt[2] == int.class && pt[3] == int.class && pt[4] == int.class
                    && m.getReturnType() == void.class) {
                    modernEra = true;
                    if (fillByShape == null) fillByShape = m;
                    if (m.getName().equals("fill") || m.getName().equals(fillName)) { mFill = m; break; }
                }
            }
            if (mFill == null) mFill = fillByShape;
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
                // Era B: gfx is a PoseStack. Font.draw(PoseStack, String, float, float, int)
                for (java.lang.reflect.Method m : fontClass.getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 5 && pt[0].isAssignableFrom(gfx.getClass()) && pt[1] == String.class
                        && pt[2] == float.class && pt[3] == float.class && pt[4] == int.class) {
                        mDrawString = m; break;
                    }
                }
                // GuiComponent.fill(PoseStack, int, int, int, int, int) — static
                Class<?> guiComp = load(cl, "net/minecraft/client/gui/GuiComponent");
                for (java.lang.reflect.Method m : guiComp.getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (java.lang.reflect.Modifier.isStatic(m.getModifiers()) && pt.length == 6
                        && pt[0].isAssignableFrom(gfx.getClass())
                        && pt[1] == int.class && pt[2] == int.class && pt[3] == int.class
                        && pt[4] == int.class && pt[5] == int.class) { mFill = m; break; }
                }
            }

            // Font.width(String)
            String wName = TrapGaintClientAgent.mm("net/minecraft/client/gui/Font", "width");
            for (java.lang.reflect.Method m : fontClass.getMethods()) {
                if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == String.class
                    && m.getReturnType() == int.class
                    && (m.getName().equals("width") || m.getName().equals(wName))) { mFontWidth = m; break; }
            }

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

            Class<?> root = entityRootOf(fPlayer.getType());
            if (root == null) { playerBroken = true; return; }
            for (java.lang.reflect.Field f : root.getDeclaredFields()) {
                if (isVec3(f.getType())) { fPosition = f; break; }
            }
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

    /** Walk the superclass chain; return the class declaring a Vec3-shaped field, or null. */
    private static Class<?> entityRootOf(Class<?> t) {
        int depth = 0;
        for (Class<?> c = t; c != null && c != Object.class && depth < 12; c = c.getSuperclass(), depth++) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (isVec3(f.getType())) return c;
            }
        }
        return null;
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

    /** id/text pairs for the text-box HUD elements, in default stack order. */
    private static java.util.ArrayList<String[]> hudEntries() {
        java.util.ArrayList<String[]> list = new java.util.ArrayList<String[]>();
        if (enabled("fps")) list.add(new String[] { "fps", "[" + fpsValue + " FPS]" });
        if (enabled("cps")) list.add(new String[] { "cps",
            "[" + cps(leftClicks) + " | " + cps(rightClicks) + " CPS]" });
        if (enabled("ping")) {
            String p = pingText();
            if (p != null) list.add(new String[] { "ping", p });
        }
        if (enabled("coords")) {
            double[] pos = playerPos();
            if (pos != null) list.add(new String[] { "coords",
                "XYZ: " + (int) Math.floor(pos[0]) + " "
                    + (int) Math.floor(pos[1]) + " " + (int) Math.floor(pos[2]) });
        }
        if (enabled("speed")) {
            double[] sp = playerPos();
            if (sp != null) list.add(new String[] { "speed", speedStr });
        }
        if (enabled("cpsmax")) list.add(new String[] { "cpsmax", "[Max " + maxCps + " CPS]" });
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
        return list;
    }

    /** Draw every HUD element at its custom or default spot. When {@code rects}
     *  is non-null (HUD editor), also records {id, x, y, w, h} for hit-testing. */
    private static void drawHudElements(Object gfx, long win, java.util.ArrayList<Object[]> rects) {
        int gw = guiWidth(), gh = guiHeight();
        int stackY = 4;
        for (String[] e : hudEntries()) {
            String id = e[0], s = e[1];
            int boxW = textWidth(s) + 6, boxH = 12;
            int x0, y0;
            float[] pp = posMap.get(id);
            if (pp == null) { x0 = gw - boxW - 3; y0 = stackY - 2; stackY += 14; }
            else {
                x0 = Math.round(pp[0] * (gw - boxW));
                y0 = Math.round(pp[1] * (gh - boxH));
            }
            fill(gfx, x0, y0, x0 + boxW, y0 + boxH, 0x6F000000);
            text(gfx, s, x0 + 3, y0 + 2, 0xFFFFFFFF);
            if (rects != null) rects.add(new Object[] { id, x0, y0, boxW, boxH });
        }
        if (enabled("keystrokes")) {
            int kw = 64, kh = 70;
            float[] kp = posMap.get("keystrokes");
            int bx = kp == null ? 8 : Math.round(kp[0] * (gw - kw));
            int by = kp == null ? gh - 78 : Math.round(kp[1] * (gh - kh));
            drawKeystrokes(gfx, win, bx, by);
            if (rects != null) rects.add(new Object[] { "keystrokes", bx, by, kw, kh });
        }
        if (enabled("crosshair")) drawCrosshair(gfx);
    }

    // Keystrokes cluster: W / ASD / LMB RMB / space bar at the given origin.
    private static void drawKeystrokes(Object gfx, long win, int bx, int by) {
        if (win == 0 || glfwBroken) return;
        boolean w = keyDown(win, 87), a = keyDown(win, 65), s = keyDown(win, 83), d = keyDown(win, 68);
        boolean sp = keyDown(win, 32);
        boolean l = mouseDown(win, 0), r = mouseDown(win, 1);
        key(gfx, bx + 22, by, 20, 20, "W", w);
        key(gfx, bx, by + 22, 20, 20, "A", a);
        key(gfx, bx + 22, by + 22, 20, 20, "S", s);
        key(gfx, bx + 44, by + 22, 20, 20, "D", d);
        key(gfx, bx, by + 44, 31, 14, "LMB", l);
        key(gfx, bx + 33, by + 44, 31, 14, "RMB", r);
        key(gfx, bx, by + 60, 64, 10, "", sp);
    }

    private static void key(Object gfx, int x, int y, int w, int h, String label, boolean down) {
        fill(gfx, x, y, x + w, y + h, down ? 0x8F555555 : 0x6F000000);
        if (label.length() > 0) {
            int tw = textWidth(label);
            text(gfx, label, x + (w - tw) / 2, y + (h - 8) / 2, 0xFFFFFFFF);
        }
    }

    private static void drawCrosshair(Object gfx) {
        int cx = guiWidth() / 2, cy = guiHeight() / 2;
        fill(gfx, cx - 5, cy, cx + 4, cy + 1, 0xFFFFFFFF);
        fill(gfx, cx, cy - 5, cx + 1, cy + 4, 0xFFFFFFFF);
    }

    // ---- dormant, mapping-driven sources (activate after mappings regen) ----

    private static String pingText() {
        // Needs ClientPacketListener.getPlayerInfo + PlayerInfo.getLatency mappings.
        return null;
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
            else ok = false; // dormant until mappings/events provide data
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
        String hint = "Drag elements to move them  |  ESC saves & exits";
        text(gfx, hint, (gw - textWidth(hint)) / 2, 18, 0xFFCCCCCC);

        // --- mouse handling (GLFW poll) ---
        if (win == 0 || glfwBroken) return;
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
