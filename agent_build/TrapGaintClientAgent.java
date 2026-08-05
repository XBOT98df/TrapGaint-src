package org.trapgaint.client.agent;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.pool.TypePool;

import java.lang.instrument.Instrumentation;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class TrapGaintClientAgent {

    private static final Set<String> TITLE_SCREEN_CLASSES = new HashSet<>(Arrays.asList(
        // Modern (1.19.4+)
        "net.minecraft.client.gui.screens.TitleScreen",
        // Fabric intermediary
        "net.minecraft.client.gui.screen.TitleScreen",
        "net.minecraft.client.gui.screen.MainMenuScreen",
        "net.minecraft.client.gui.GuiMainMenu",
        // Intermediary class names (various MC versions)
        "net.minecraft.class_442",
        // Obfuscated names (1.8 - 1.20+)
        "doy", "fow", "fol", "bxf", "blp", "enb", "fnn", "fqq", "frw",
        "ave", "avn", "axd", "bcx", "bdl", "bef", "bgx", "bhf",
        // 1.8.x-1.12 obfuscated (the launcher supplies the version so the
        // resolver below can disambiguate names that Mojang reused)
        "bxq", "bxp", "ayb", "aya", "bfi", "bff", "bfg", "bga",
        "bht", "bhv", "blp", "blr",
        "amu", "ane", "anf", "bcf", "bib", "bjb", "bnk", "bnn",
        // 1.13-1.16 obfuscated
        "dnk", "dnr", "dnh", "dtg", "dth",
        // 1.17+ obfuscated
        "ect", "ecu", "eeh", "eei"
    ));

    private static final Set<String> LOGO_DRAWER_CLASSES = new HashSet<>(Arrays.asList(
        "net.minecraft.client.gui.LogoDrawer",
        "net.minecraft.class_6320",
        // NOTE: RotatingCubeMapRenderer (26.x panorama) deliberately NOT listed here.
        // It is the panorama background, not the Mojang/Minecraft logo. Suppressing it
        // blanks the title-screen panorama (black home screen on 1.14.4-1.21).
        "net.minecraft.client.gui.GuiTitleScreen"
    ));

    private static final Set<String> SPLASH_TEXT_CLASSES = new HashSet<>(Arrays.asList(
        "net.minecraft.client.gui.screen.SplashTextRenderer",
        "net.minecraft.class_4274",
        "net.minecraft.client.gui.components.SplashRenderer"
    ));

    private static final Set<String> LOADING_OVERLAY_CLASSES = new HashSet<>(Arrays.asList(
        "net.minecraft.client.gui.screens.LoadingOverlay",
        "net.minecraft.client.gui.screen.SplashOverlay",
        "net.minecraft.client.gui.ResourceLoadProgressGui",
        "net.minecraft.class_425",
        "net.minecraft.class_3363"
    ));

    // === Mapping system for vanilla MC obfuscated names ===
    private static final Map<String,String> classMap = new HashMap<>();
    private static final Map<String,String> methodMap = new HashMap<>();
    private static final Map<String,String> fieldMap = new HashMap<>();
    private static final Map<String,String> reverseClassMap = new HashMap<>();
    private static boolean vanillaMode = false;
    // True only when real obfuscation mappings were loaded for this version.
    // Distinguishes "deobfuscated runtime, identity-mapped" from "obfuscated
    // runtime with no mappings" (which silently does nothing).
    private static boolean mappingsLoaded = false;
    static int mcVersionNum = 0; // 1.21.2 → 12102, 1.8.9 → 10809

    // Fabric intermediary → Mojang official name aliases
    private static final String[][] FABRIC_ALIASES = {
        {"net/minecraft/resources/Identifier", "net/minecraft/resources/ResourceLocation"},
        {"net/minecraft/client/gui/screen/TitleScreen", "net/minecraft/client/gui/screens/TitleScreen"},
        {"net/minecraft/client/gui/screen/SplashOverlay", "net/minecraft/client/gui/screens/LoadingOverlay"},
        {"net/minecraft/client/gui/screen/Screen", "net/minecraft/client/gui/screens/Screen"},
    };

    static String mc(String named) {
        if (!vanillaMode) return named;
        String mapped = classMap.get(named);
        if (mapped != null) return mapped;
        for (String[] alias : FABRIC_ALIASES) {
            if (alias[0].equals(named)) {
                mapped = classMap.get(alias[1]);
                if (mapped != null) return mapped;
            } else if (alias[1].equals(named)) {
                mapped = classMap.get(alias[0]);
                if (mapped != null) return mapped;
            }
        }
        return named;
    }

    static String mm(String namedClass, String namedMethod) {
        if (!vanillaMode) return namedMethod;
        String key = namedClass + "." + namedMethod;
        String mapped = methodMap.get(key);
        if (mapped != null) return mapped;
        for (String[] alias : FABRIC_ALIASES) {
            if (alias[0].equals(namedClass)) {
                mapped = methodMap.get(alias[1] + "." + namedMethod);
                if (mapped != null) return mapped;
            } else if (alias[1].equals(namedClass)) {
                mapped = methodMap.get(alias[0] + "." + namedMethod);
                if (mapped != null) return mapped;
            }
        }
        return namedMethod;
    }

    static String mmGsm(String namedMethod) {
        String u = mm("com/mojang/blaze3d/platform/GlStateManager", "_" + namedMethod);
        if (!u.equals("_" + namedMethod)) return u;
        return mm("com/mojang/blaze3d/platform/GlStateManager", namedMethod);
    }

    static String mf(String namedClass, String namedField) {
        if (!vanillaMode) return namedField;
        String key = namedClass + "." + namedField;
        String mapped = fieldMap.get(key);
        if (mapped != null) return mapped;
        for (String[] alias : FABRIC_ALIASES) {
            if (alias[0].equals(namedClass)) {
                mapped = fieldMap.get(alias[1] + "." + namedField);
                if (mapped != null) return mapped;
            } else if (alias[1].equals(namedClass)) {
                mapped = fieldMap.get(alias[0] + "." + namedField);
                if (mapped != null) return mapped;
            }
        }
        return namedField;
    }

    static String md(String desc) {
        if (!vanillaMode || desc == null) return desc;
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < desc.length()) {
            if (desc.charAt(i) == 'L') {
                int semi = desc.indexOf(';', i);
                if (semi > 0) {
                    String cls = desc.substring(i + 1, semi);
                    sb.append('L').append(mc(cls)).append(';');
                    i = semi + 1;
                } else {
                    sb.append(desc.charAt(i++));
                }
            } else {
                sb.append(desc.charAt(i++));
            }
        }
        return sb.toString();
    }

    static boolean isNamedClass(String loadedName, String namedClass) {
        if (loadedName.equals(namedClass) || loadedName.equals(namedClass.replace('.', '/'))) return true;
        if (!vanillaMode) return false;
        String obf = mc(namedClass.replace('.', '/'));
        return loadedName.equals(obf) || loadedName.replace('/', '.').equals(obf.replace('/', '.'));
    }

    /**
     * True if these class bytes carry this ASCII literal. Used to recognise a game
     * class by a log message it owns when no mapping for it exists. Scans the raw
     * buffer rather than parsing the constant pool: a false positive from a
     * coincidental byte run is only possible for text this specific if the class
     * really does mention it.
     */
    static boolean containsAscii(byte[] buf, String needle) {
        if (buf == null || needle == null || needle.length() == 0) return false;
        if (buf.length < needle.length()) return false;
        byte[] pattern = new byte[needle.length()];
        for (int i = 0; i < needle.length(); i++) pattern[i] = (byte) needle.charAt(i);
        int last = buf.length - pattern.length;
        outer:
        for (int i = 0; i <= last; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (buf[i + j] != pattern[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static boolean isScreenInternalName(String internalName) {
        if (internalName == null) return false;
        return isNamedClass(internalName, "net/minecraft/client/gui/screens/Screen")
            || isNamedClass(internalName, "net/minecraft/client/gui/screen/Screen")
            || isNamedClass(internalName, "net/minecraft/client/gui/GuiScreen")
            // Fabric intermediary names used by the runtime jars.
            || internalName.equals("net/minecraft/class_437")
            || internalName.equals("net/minecraft/client/gui/screen/Screen")
            || internalName.equals("net/minecraft/client/gui/screens/Screen");
    }

    private static boolean isMinecraftClientClassName(String className) {
        if (className == null) return false;
        return isNamedClass(className, "net/minecraft/client/Minecraft")
            || className.equals("net/minecraft/class_310")
            || className.equals("net/minecraft/client/Minecraft");
    }

    public static boolean isTitleScreenObject(Object screen) {
        try {
            Class<?> type = screen == null ? null : screen.getClass();
            while (type != null) {
                if (isTitleScreenClassName(type.getName().replace('.', '/'))) {
                    return true;
                }
                type = type.getSuperclass();
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** Keep the title-screen guard in sync with Minecraft.setScreen(), not just render(). */
    public static void updateTitleScreenState(Object screen) {
        System.setProperty("trapgaint.client.inTitleScreen",
            Boolean.toString(isTitleScreenObject(screen)));
    }

    static int parseVersionNum(String ver) {
        if (ver == null || ver.isEmpty()) return 0;
        // Strip snapshot prefix like "26w01a" → treat as high number
        if (ver.matches("\\d{2}w\\d{2}[a-z]")) return 99999;
        String[] parts = ver.split("\\.");
        try {
            int major = parts.length > 0 ? Integer.parseInt(parts[0]) : 0;
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            int patch = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
            return major * 10000 + minor * 100 + patch;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Exact title-screen classes for the old obfuscated client jars. These names
     * are not safe to treat as global candidates because Mojang reuses short
     * names for unrelated classes between versions.
     */
    private static boolean isLegacyTitleClass(String className) {
        if (className == null || mcVersionNum >= 11400) return false;
        String normalized = className.replace('.', '/');
        if (mcVersionNum == 10800) return normalized.equals("bxq");
        if (mcVersionNum == 10801) return normalized.equals("bxp");
        if (mcVersionNum >= 10802 && mcVersionNum <= 10803) return normalized.equals("ayb");
        if (mcVersionNum >= 10804 && mcVersionNum <= 10899) return normalized.equals("aya");
        if (mcVersionNum == 10900) return normalized.equals("bfi");
        if (mcVersionNum >= 10901 && mcVersionNum <= 10902) return normalized.equals("bff");
        if (mcVersionNum >= 10903 && mcVersionNum <= 10999) return normalized.equals("bfg");
        if (mcVersionNum >= 11000 && mcVersionNum <= 11099) return normalized.equals("bga");
        if (mcVersionNum == 11100) return normalized.equals("bht");
        if (mcVersionNum >= 11101 && mcVersionNum <= 11199) return normalized.equals("bhv");
        if (mcVersionNum == 11200) return normalized.equals("blp");
        if (mcVersionNum >= 11201 && mcVersionNum <= 11299) return normalized.equals("blr");
        return false;
    }

    private static boolean isTitleScreenClassName(String className) {
        if (className == null) return false;
        return className.endsWith("TitleScreen")
            || className.endsWith("MainMenuScreen")
            || className.endsWith("GuiMainMenu")
            || isNamedClass(className.replace('.', '/'),
                "net/minecraft/client/gui/screens/TitleScreen")
            || isLegacyTitleClass(className)
            || (!mappingsLoaded && TITLE_SCREEN_CLASSES.contains(className));
    }

    private static boolean isLoadingOverlayClassName(String className) {
        if (className == null) return false;
        return LOADING_OVERLAY_CLASSES.contains(className)
            || className.contains("SplashOverlay")
            || className.contains("LoadingOverlay")
            || className.endsWith("ResourceLoadProgressGui")
            || isNamedClass(className.replace('.', '/'),
                "net/minecraft/client/gui/screens/LoadingOverlay");
    }

    private static void loadMappings(String version) {
        if (version == null || version.isEmpty()) return;
        try {
            java.io.InputStream is = ClassLoader.getSystemResourceAsStream("trapgaint_assets/mappings/mappings.json");
            if (is == null) { debugLog("[TrapGaint] No mappings.json found in JAR"); }
            boolean foundInJson = false;
            if (is != null) {
                String json = new String(readAllBytesCompat(is), java.nio.charset.StandardCharsets.UTF_8);
                is.close();
                String vKey = "\"" + version + "\":{";
                int vIdx = json.indexOf(vKey);
                if (vIdx >= 0) {
                    int vStart = vIdx + vKey.length();
                    int depth = 1, vEnd = vStart;
                    while (vEnd < json.length() && depth > 0) {
                        char c = json.charAt(vEnd);
                        if (c == '{') depth++;
                        else if (c == '}') depth--;
                        vEnd++;
                    }
                    String vBlock = json.substring(vStart, vEnd - 1);
                    parseMappingSection(vBlock, "classes", classMap);
                    parseMappingSection(vBlock, "methods", methodMap);
                    parseMappingSection(vBlock, "fields", fieldMap);
                    foundInJson = true;
                }
            }
            if (!foundInJson) {
                loadLegacyMappings(version);
            }

            for (Map.Entry<String,String> e : classMap.entrySet()) {
                reverseClassMap.put(e.getValue(), e.getKey());
            }

            for (String[] alias : FABRIC_ALIASES) {
                if (classMap.containsKey(alias[1]) && !classMap.containsKey(alias[0]))
                    classMap.put(alias[0], classMap.get(alias[1]));
                if (classMap.containsKey(alias[0]) && !classMap.containsKey(alias[1]))
                    classMap.put(alias[1], classMap.get(alias[0]));
            }

            // vanillaMode stays on so deobfuscated runtimes (clean class names,
            // e.g. modern dev/mojmap clients) still resolve via the identity path.
            vanillaMode = true;
            mappingsLoaded = !classMap.isEmpty();

            // Correctness guard: an obfuscated-range version (< 1.21.x boundary the
            // bundled mappings cover) that loaded ZERO mappings will silently no-op,
            // because mc()/mm()/mf() would emit clean names that never match the
            // obfuscated runtime. Surface it loudly instead of failing silently.
            int vn = parseVersionNum(version);
            if (!mappingsLoaded && vn > 0 && vn < 30000) {
                debugLog("[TrapGaint] WARNING: no obfuscation mappings for " + version
                    + " (num=" + vn + "). Client features will NOT apply on this"
                    + " obfuscated runtime. Add this version to mappings.json.");
            }

            debugLog("[TrapGaint] Loaded mappings for " + version + ": " +
                classMap.size() + " classes, " + methodMap.size() + " methods, " + fieldMap.size()
                + " fields, mappingsLoaded=" + mappingsLoaded);
        } catch (Exception e) {
            debugLog("[TrapGaint] loadMappings failed: " + e);
        }
    }

    private static void loadLegacyMappings(String version) {
        int vn = parseVersionNum(version);
        if (vn >= 11300 && vn <= 11302) {
            // 1.13 - 1.13.2 (MCP-sourced, varies by subversion)
            String mc, fr, gui, gs, gm, rl, dt, tm, gsm, at;
            if (vn == 11302) {
                mc="cft"; fr="cgk"; gui="cgm"; gs="ckd"; gm="cki"; rl="pc"; dt="ddb"; tm="ddn"; gsm="cua"; at="dda";
            } else if (vn == 11301) {
                mc="cfs"; fr="cgj"; gui="cgl"; gs="ckc"; gm="ckh"; rl="pc"; dt="dda"; tm="ddm"; gsm="ctz"; at="dcz";
            } else {
                mc="cfi"; fr="cfz"; gui="cgb"; gs="cjs"; gm="cjx"; rl="pc"; dt="dcr"; tm="ddd"; gsm="ctp"; at="dcq";
            }
            putLegacyClasses(mc, fr, gui, gs, gm, rl, dt, tm, gsm, at);
            putLegacyMethods_113(mc, fr, gui, gs, rl, dt, tm, gsm);
        } else if (vn >= 11200 && vn <= 11202) {
            // 1.12 - 1.12.2
            putLegacyClasses("bib", "bip", "bir", "blk", "blr", "nf", "cdg", "cdr", "bus", "cdf");
            putLegacyMethods_112("bib", "bip", "bir", "blk", "nf", "cdg", "cdr", "bus");
        } else if (vn >= 10800 && vn <= 10809) {
            // 1.8 - 1.8.9
            putLegacyClasses("ave", "avn", "avp", "axu", "aya", "jy", "blz", "bmj", "bfl", "bly");
            putLegacyMethods_18("ave", "avn", "avp", "axu", "jy", "blz", "bmj", "bfl");
        } else {
            debugLog("[TrapGaint] No legacy mappings for version " + version);
        }
    }

    private static void putLegacyClasses(String mc, String fr, String gui, String gs, String gm,
                                          String rl, String dt, String tm, String gsm, String at) {
        classMap.put("net/minecraft/client/Minecraft", mc);
        classMap.put("net/minecraft/client/gui/Font", fr);
        classMap.put("net/minecraft/client/gui/FontRenderer", fr);
        classMap.put("net/minecraft/client/gui/Gui", gui);
        classMap.put("net/minecraft/client/gui/screens/Screen", gs);
        classMap.put("net/minecraft/client/gui/GuiScreen", gs);
        classMap.put("net/minecraft/client/gui/screens/TitleScreen", gm);
        classMap.put("net/minecraft/client/gui/GuiMainMenu", gm);
        classMap.put("net/minecraft/resources/ResourceLocation", rl);
        classMap.put("net/minecraft/resources/Identifier", rl);
        classMap.put("net/minecraft/util/ResourceLocation", rl);
        classMap.put("net/minecraft/client/renderer/texture/DynamicTexture", dt);
        classMap.put("net/minecraft/client/renderer/texture/TextureManager", tm);
        classMap.put("net/minecraft/client/renderer/GlStateManager", gsm);
        classMap.put("com/mojang/blaze3d/platform/GlStateManager", gsm);
        classMap.put("net/minecraft/client/renderer/texture/AbstractTexture", at);
    }

    private static void putLegacyMethods_18(String mc, String fr, String gui, String gs,
                                             String rl, String dt, String tm, String gsm) {
        methodMap.put("net/minecraft/client/Minecraft.getInstance", "A");
        methodMap.put("net/minecraft/client/Minecraft.getMinecraft", "A");
        methodMap.put("net/minecraft/client/Minecraft.getTextureManager", "P");
        methodMap.put("net/minecraft/client/gui/Gui.drawRect", "a");
        methodMap.put("net/minecraft/client/gui/Gui.fill", "a");
        methodMap.put("net/minecraft/client/gui/Gui.drawCenteredString", "a");
        methodMap.put("net/minecraft/client/gui/Gui.drawString", "c");
        methodMap.put("net/minecraft/client/gui/Gui.render", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.drawStringWithShadow", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.drawString", "a");
        methodMap.put("net/minecraft/client/gui/Font.drawShadow", "a");
        methodMap.put("net/minecraft/client/gui/Font.draw", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.getStringWidth", "a");
        methodMap.put("net/minecraft/client/gui/Font.width", "a");
        methodMap.put("net/minecraft/client/gui/screens/Screen.render", "a");
        methodMap.put("net/minecraft/client/gui/GuiScreen.drawScreen", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.bindTexture", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.bind", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.getDynamicTextureLocation", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.register", "a");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.pushMatrix", "E");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.pushMatrix", "E");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.popMatrix", "F");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.popMatrix", "F");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.scale", "a");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.scaled", "a");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.enableBlend", "l");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.enableBlend", "l");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.disableBlend", "k");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.disableBlend", "k");
        fieldMap.put("net/minecraft/client/Minecraft.font", "k");
        fieldMap.put("net/minecraft/client/Minecraft.fontRenderer", "k");
        fieldMap.put("net/minecraft/client/gui/screens/Screen.width", "l");
        fieldMap.put("net/minecraft/client/gui/screens/Screen.height", "m");
    }

    private static void putLegacyMethods_112(String mc, String fr, String gui, String gs,
                                              String rl, String dt, String tm, String gsm) {
        methodMap.put("net/minecraft/client/Minecraft.getInstance", "z");
        methodMap.put("net/minecraft/client/Minecraft.getMinecraft", "z");
        methodMap.put("net/minecraft/client/Minecraft.getTextureManager", "N");
        methodMap.put("net/minecraft/client/gui/Gui.drawRect", "a");
        methodMap.put("net/minecraft/client/gui/Gui.fill", "a");
        methodMap.put("net/minecraft/client/gui/Gui.drawCenteredString", "a");
        methodMap.put("net/minecraft/client/gui/Gui.drawString", "c");
        methodMap.put("net/minecraft/client/gui/Gui.render", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.drawStringWithShadow", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.drawString", "a");
        methodMap.put("net/minecraft/client/gui/Font.drawShadow", "a");
        methodMap.put("net/minecraft/client/gui/Font.draw", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.getStringWidth", "a");
        methodMap.put("net/minecraft/client/gui/Font.width", "a");
        methodMap.put("net/minecraft/client/gui/screens/Screen.render", "a");
        methodMap.put("net/minecraft/client/gui/GuiScreen.drawScreen", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.bindTexture", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.bind", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.getDynamicTextureLocation", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.register", "a");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.pushMatrix", "G");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.pushMatrix", "G");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.popMatrix", "H");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.popMatrix", "H");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.scale", "a");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.scaled", "a");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.enableBlend", "m");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.enableBlend", "m");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.disableBlend", "l");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.disableBlend", "l");
        fieldMap.put("net/minecraft/client/Minecraft.font", "k");
        fieldMap.put("net/minecraft/client/Minecraft.fontRenderer", "k");
        fieldMap.put("net/minecraft/client/gui/screens/Screen.width", "l");
        fieldMap.put("net/minecraft/client/gui/screens/Screen.height", "m");
    }

    private static void putLegacyMethods_113(String mc, String fr, String gui, String gs,
                                              String rl, String dt, String tm, String gsm) {
        methodMap.put("net/minecraft/client/Minecraft.getInstance", "s");
        methodMap.put("net/minecraft/client/Minecraft.getMinecraft", "s");
        methodMap.put("net/minecraft/client/Minecraft.getTextureManager", "E");
        methodMap.put("net/minecraft/client/gui/Gui.drawRect", "a");
        methodMap.put("net/minecraft/client/gui/Gui.fill", "a");
        methodMap.put("net/minecraft/client/gui/Gui.drawCenteredString", "a");
        methodMap.put("net/minecraft/client/gui/Gui.drawString", "c");
        methodMap.put("net/minecraft/client/gui/Gui.render", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.drawStringWithShadow", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.drawString", "a");
        methodMap.put("net/minecraft/client/gui/Font.drawShadow", "a");
        methodMap.put("net/minecraft/client/gui/Font.draw", "a");
        methodMap.put("net/minecraft/client/gui/FontRenderer.getStringWidth", "a");
        methodMap.put("net/minecraft/client/gui/Font.width", "a");
        methodMap.put("net/minecraft/client/gui/screens/Screen.render", "a");
        methodMap.put("net/minecraft/client/gui/GuiScreen.drawScreen", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.bindTexture", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.bind", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.getDynamicTextureLocation", "a");
        methodMap.put("net/minecraft/client/renderer/texture/TextureManager.register", "a");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.pushMatrix", "G");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.pushMatrix", "G");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.popMatrix", "H");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.popMatrix", "H");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.scale", "a");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.scaled", "a");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.enableBlend", "m");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.enableBlend", "m");
        methodMap.put("net/minecraft/client/renderer/GlStateManager.disableBlend", "l");
        methodMap.put("com/mojang/blaze3d/platform/GlStateManager.disableBlend", "l");
        fieldMap.put("net/minecraft/client/Minecraft.font", "k");
        fieldMap.put("net/minecraft/client/Minecraft.fontRenderer", "k");
        fieldMap.put("net/minecraft/client/gui/screens/Screen.width", "l");
        fieldMap.put("net/minecraft/client/gui/screens/Screen.height", "m");
    }

    private static void parseMappingSection(String block, String section, Map<String,String> map) {
        String key = "\"" + section + "\":{";
        int idx = block.indexOf(key);
        if (idx < 0) return;
        int start = idx + key.length();
        int end = block.indexOf('}', start);
        if (end < 0) return;
        String content = block.substring(start, end);
        int i = 0;
        while (i < content.length()) {
            int q1 = content.indexOf('"', i);
            if (q1 < 0) break;
            int q2 = content.indexOf('"', q1 + 1);
            if (q2 < 0) break;
            String k = content.substring(q1 + 1, q2);
            int q3 = content.indexOf('"', q2 + 1);
            if (q3 < 0) break;
            int q4 = content.indexOf('"', q3 + 1);
            if (q4 < 0) break;
            String v = content.substring(q3 + 1, q4);
            map.put(k, v);
            i = q4 + 1;
        }
    }

    public static void init(String agentArgs, Instrumentation inst) {
        // Magenta/pink theme for Client loader
        System.setProperty("trapgaint.client.r", "255");
        System.setProperty("trapgaint.client.g", "0");
        System.setProperty("trapgaint.client.b", "170");
        System.setProperty("trapgaint.client.active", "true");

        // Load obfuscation mappings for vanilla MC
        String mcVersion = System.getProperty("trapgaint.mc.version");
        if (mcVersion != null && !mcVersion.isEmpty()) {
            mcVersionNum = parseVersionNum(mcVersion);
            loadMappings(mcVersion);
            debugLog("[TrapGaint] MC version: " + mcVersion + " num=" + mcVersionNum + " vanillaMode=" + vanillaMode);
        }

        // Extract panorama PNGs to temp dir so they can be loaded via FileInputStream
        // Uses trapgaint_assets/panorama/ path to avoid conflict with vanilla MC resources
        try {
            java.io.File tmpDir = new java.io.File(System.getProperty("java.io.tmpdir"), "trapgaint_panorama");
            tmpDir.mkdirs();
            for (int i = 0; i < 6; i++) {
                String name = "panorama_" + i + ".png";
                String resPath = "trapgaint_assets/panorama/" + name;
                java.io.File outFile = new java.io.File(tmpDir, name);
                if (copyBundledResourceIfChanged(resPath, outFile)) {
                    debugLog("[TrapGaint] Refreshed " + name + " at " + outFile.getAbsolutePath());
                } else if (!outFile.isFile()) {
                    debugLog("[TrapGaint] Panorama resource not found: " + resPath);
                }
            }
            System.setProperty("trapgaint.panorama.dir", tmpDir.getAbsolutePath());
            debugLog("[TrapGaint] Panorama dir: " + tmpDir.getAbsolutePath());
        } catch (Exception e) {
            debugLog("[TrapGaint] Failed to extract panorama files: " + e);
        }

        // Extract icon PNGs to temp dir for DynamicTexture registration
        try {
            java.io.File iconDir = new java.io.File(System.getProperty("java.io.tmpdir"), "trapgaint_icons");
            iconDir.mkdirs();
            String[] iconNames = {"armour-hud", "co-ordinate", "cps", "keystroke", "ping", "portion", "new-dragon", "capsule", "font-ascii", "font-accented", "font-nonlatin"};
            boolean dragonChanged = false;
            for (String iconName : iconNames) {
                String resPath = "trapgaint_assets/icons/" + iconName + ".png";
                java.io.File outFile = new java.io.File(iconDir, iconName + ".png");
                boolean changed = copyBundledResourceIfChanged(resPath, outFile);
                if ("new-dragon".equals(iconName)) dragonChanged = changed;
                if (changed) {
                    debugLog("[TrapGaint] Refreshed icon " + iconName);
                } else if (!outFile.isFile()) {
                    debugLog("[TrapGaint] Icon resource not found: " + resPath);
                }
            }
            // Fully transparent texture used to blank the title-screen MINECRAFT logo and
            // "Java Edition" banner on 1.14.4-1.19.3, where they are inline blits in
            // TitleScreen.render (no LogoRenderer class to suppress). GL samples
            // normalized UVs, so a 16x16 all-transparent image works for any blit size.
            java.io.File transparent = new java.io.File(iconDir, "transparent.png");
            if (!transparent.isFile()) {
                java.awt.image.BufferedImage blank =
                    new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                javax.imageio.ImageIO.write(blank, "png", transparent);
            }

            // Repack the dragon into the vanilla Mojang-logo split-atlas layout.
            // The loading screen blits mojangstudios.png as TWO tiles: the texture's
            // TOP half (v 0..0.5) is drawn to the LEFT on-screen tile and the BOTTOM
            // half (v 0.5..1) to the RIGHT tile, each tile ~2:1, forming one ~4:1 logo.
            // A flat image gets its own halves spread apart (the gap you'd otherwise
            // see), so we pre-slice: LEFT half of the dragon -> texture top region,
            // RIGHT half -> texture bottom region, so it reassembles whole in-game.
            java.io.File mojangLogo = new java.io.File(iconDir, "mojang-logo.png");
            java.io.File menuDragon = new java.io.File(iconDir, "menu-dragon.png");
            if (dragonChanged || !mojangLogo.isFile() || !menuDragon.isFile()) {
                buildMojangLogo(iconDir);
            }

            // Pre-scale the dragon for the Right Shift menu. The hub draws it at
            // HUB_LOGO_UNITS square, which lands anywhere from ~90 to ~370 physical
            // pixels depending on resolution and GUI scale, and DynamicTexture
            // samples nearest-neighbor with no mipmaps — every non-1:1 ratio either
            // drops texel rows or blocks up. iconsNeedRegister() rewrites
            // menu-dragon.png to the exact draw size once the game reports its
            // framebuffer; it downscales from menu-dragon-src.png rather than the
            // 3840x3840 original so the refit costs milliseconds, not a full decode
            // of a 56MB image on the render thread. 280 stays the default for the
            // first frame and for runtimes where the framebuffer size is unavailable.
            try {
                java.io.File dragonSrc = new java.io.File(iconDir, "new-dragon.png");
                java.io.File menuMid = new java.io.File(iconDir, "menu-dragon-src.png");
                if (dragonSrc.isFile()
                        && (dragonChanged || !menuDragon.isFile() || !menuMid.isFile())) {
                    java.awt.image.BufferedImage full = javax.imageio.ImageIO.read(dragonSrc);
                    if (full != null) {
                        int mid = Math.min(1024, Math.max(full.getWidth(), 280));
                        javax.imageio.ImageIO.write(highQualityScale(full, mid, mid), "png", menuMid);
                        javax.imageio.ImageIO.write(highQualityScale(full, 280, 280), "png", menuDragon);
                        debugLog("[TrapGaint] menu-dragon: " + full.getWidth() + "x" + full.getHeight()
                            + " -> " + mid + " (refit source) + 280 (default)");
                    }
                }
            } catch (Throwable t) {
                debugLog("[TrapGaint] menu-dragon scale failed: " + t);
            }

            System.setProperty("trapgaint.icons.dir", iconDir.getAbsolutePath());
            debugLog("[TrapGaint] Icons dir: " + iconDir.getAbsolutePath());
        } catch (Exception e) {
            debugLog("[TrapGaint] Failed to extract icon files: " + e);
        }

        // Dump Identifier class methods for API discovery
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                // This visitor is a troubleshooting aid, not a runtime feature.
                // Running it unconditionally walks and logs hundreds of members on
                // every launch (and can make the debug log grow by megabytes).
                if (!discoveryEnabled()) {
                    return null;
                }
                if (className != null && (isNamedClass(className, "net/minecraft/resources/Identifier")
                        || isNamedClass(className, "net/minecraft/resources/ResourceLocation")
                        || isNamedClass(className, "net/minecraft/client/Minecraft")
                        || className.contains("DynamicTexture")
                        || className.contains("TextureManager")
                        || className.contains("MultiPackResourceManager")
                        || className.contains("VanillaPackResources")
                        || isNamedClass(className, "net/minecraft/client/renderer/texture/DynamicTexture")
                        || isNamedClass(className, "net/minecraft/client/renderer/texture/TextureManager"))) {
                    try {
                        byte[] patched = classfileBuffer.clone();
                        int major = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                        if (major > 65) { patched[6] = 0; patched[7] = 65; }
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                        String tag = className.contains("Identifier") ? "Identifier" :
                                     className.contains("Minecraft") ? "Minecraft" :
                                     className.contains("DynamicTexture") ? "DynTex" :
                                     className.contains("MultiPack") ? "MultiPack" :
                                     className.contains("VanillaPack") ? "VanillaPack" : "TexMgr";
                        cr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9) {
                            @Override
                            public net.bytebuddy.jar.asm.FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                                if (tag.equals("Minecraft") || tag.equals("TexMgr") || tag.equals("DynTex") || tag.equals("MultiPack") || tag.equals("VanillaPack"))
                                    debugLog("[TrapGaint] " + tag + " field: " + name + " " + desc + " access=" + access);
                                return null;
                            }
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                                debugLog("[TrapGaint] " + tag + " method: " + name + desc + " access=" + access);
                                return null;
                            }
                        }, 0);
                    } catch (Throwable t) {
                        debugLog("[TrapGaint] " + className + " dump failed: " + t);
                    }
                }
                return null;
            }
        });

        // Track the active screen at the durable Minecraft.setScreen(Screen) boundary.
        // Keyboard callbacks run between render calls, so render-only state can otherwise
        // briefly report that the title screen is inactive and allow the menu to open there.
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (!isMinecraftClientClassName(className)) return null;
                    byte[] patched = classfileBuffer.clone();
                    int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                    if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                    net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                    // Entry-only injection does not alter control flow. Preserve the game's
                    // existing frames (especially Screen-typed locals) and only update max stack.
                    net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(
                        cr, net.bytebuddy.jar.asm.ClassWriter.COMPUTE_MAXS);
                    final boolean[] transformed = {false};
                    net.bytebuddy.jar.asm.ClassVisitor cv =
                        new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String desc,
                                                             String sig, String[] exc) {
                                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                                net.bytebuddy.jar.asm.Type[] args =
                                    net.bytebuddy.jar.asm.Type.getArgumentTypes(desc);
                                boolean screenSetter = (access & Opcodes.ACC_STATIC) == 0
                                    && !name.startsWith("<")
                                    && net.bytebuddy.jar.asm.Type.getReturnType(desc).getSort()
                                        == net.bytebuddy.jar.asm.Type.VOID
                                    && args.length == 1
                                    && args[0].getSort() == net.bytebuddy.jar.asm.Type.OBJECT
                                    && isScreenInternalName(args[0].getInternalName());
                                if (!screenSetter) return mv;

                                transformed[0] = true;
                                debugLog("[TrapGaint] Hooking Minecraft screen setter: "
                                    + name + desc);
                                return new MethodVisitor(Opcodes.ASM9, mv) {
                                    @Override
                                    public void visitCode() {
                                        super.visitCode();
                                        super.visitVarInsn(Opcodes.ALOAD, 1);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "org/trapgaint/client/agent/TrapGaintClientAgent",
                                            "updateTitleScreenState", "(Ljava/lang/Object;)V", false);
                                    }
                                };
                            }
                        };
                    cr.accept(cv, 0);
                    if (transformed[0]) {
                        byte[] result = cw.toByteArray();
                        if (originalMajor > 65) {
                            result[6] = (byte)((originalMajor >> 8) & 0xFF);
                            result[7] = (byte)(originalMajor & 0xFF);
                        }
                        return result;
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] Minecraft screen-state transform FAILED: " + e);
                }
                return null;
            }
        });

        new AgentBuilder.Default()
            .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
            .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
            .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
            .disableClassFormatChanges()
            // The visitor below only edits title and loading screens. Matching
            // every JVM class made Byte Buddy run a no-op transformation pipeline
            // across Minecraft, its loaders, and every library during startup.
            .type(new ElementMatcher<TypeDescription>() {
                @Override
                public boolean matches(TypeDescription type) {
                    String name = type.getName();
                    return isTitleScreenClassName(name) || isLoadingOverlayClassName(name);
                }
            })
            .transform((builder, typeDescription, classLoader, module, protectionDomain) -> {
                String className = typeDescription.getName();
                // The bare obfuscated names in TITLE_SCREEN_CLASSES ("amu", "doy", ...)
                // are per-VERSION: the same short name is reused for unrelated classes
                // in other versions (on 1.21.10 "amu" is a registry class used during
                // world creation — gutting it NPE'd world load). Only consult them when
                // no mappings are loaded (pre-1.14 era); with mappings, isNamedClass
                // resolves the current version's TitleScreen exactly.
                final boolean isTitleScreen = isTitleScreenClassName(className);

                if (isTitleScreen) {
                    debugLog("[TrapGaint] TitleScreen logo/splash suppression transform: " + className);
                    return builder.visit(new AsmVisitorWrapper.AbstractBase() {
                        @Override
                        public int mergeWriter(int flags) { return flags; }
                        @Override
                        public int mergeReader(int flags) { return flags; }
                        @Override
                        public ClassVisitor wrap(TypeDescription instrumentedType, ClassVisitor classVisitor,
                                                 Implementation.Context implementationContext, TypePool typePool,
                                                 FieldList<FieldDescription.InDefinedShape> fields,
                                                 MethodList<?> methods, int writerFlags, int readerFlags) {
                            final String selfInternal = instrumentedType.getInternalName();
                            final String splashFieldObf = mf("net/minecraft/client/gui/screens/TitleScreen", "splash");
                            return new ClassVisitor(Opcodes.ASM9, classVisitor) {
                                @Override
                                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                                 String signature, String[] exceptions) {
                                    MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                                    if (name.equals("<clinit>")) {
                                        return new MethodVisitor(Opcodes.ASM9, mv) {
                                            @Override
                                            public void visitLdcInsn(Object value) {
                                                if (value instanceof String) {
                                                    String s = (String) value;
                                                    if (isMojangCopyright(s)
                                                            || "title.credits".equals(s)
                                                            || "menu.modded".equals(s)) {
                                                        super.visitLdcInsn("");
                                                        return;
                                                    }
                                                }
                                                super.visitLdcInsn(value);
                                            }
                                        };
                                    }

                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        private final boolean isLegacyRender =
                                            isLegacyTitleClass(selfInternal)
                                            && name.equals("a")
                                            && descriptor.equals("(IIF)V");

                                        @Override
                                        public void visitMethodInsn(int opcode, String owner, String n, String d, boolean isItf) {
                                            // 1.8-1.9 draw the vanilla logo inline in TitleScreen.render
                                            // as an instance six-int blit. Remove only that self-call;
                                            // panorama rendering uses different descriptors and remains intact.
                                            if (isLegacyRender
                                                    && opcode != Opcodes.INVOKESTATIC
                                                    && owner.equals(selfInternal)
                                                    && n.equals("b")
                                                    && d.equals("(IIIIII)V")) {
                                                debugLog("[TrapGaint] Suppressing legacy title logo blit: "
                                                    + owner + "." + n + d);
                                                popArgs(d);
                                                super.visitInsn(Opcodes.POP); // receiver
                                                return;
                                            }
                                            // The legacy title screen also draws its version, copyright,
                                            // and splash text through self-owned raw-String helpers.
                                            if (isLegacyRender
                                                    && owner.equals(selfInternal)
                                                    && d.endsWith("Ljava/lang/String;III)V")) {
                                                debugLog("[TrapGaint] Suppressing legacy title text draw: "
                                                    + owner + "." + n + d);
                                                popArgs(d);
                                                if (opcode != Opcodes.INVOKESTATIC) {
                                                    super.visitInsn(Opcodes.POP);
                                                }
                                                return;
                                            }
                                            // Suppress LogoDrawer.draw / logo rendering calls
                                            if (isLogoDrawCall(owner, n, d)) {
                                                debugLog("[TrapGaint] Suppressing logo call: " + owner + "." + n + d);
                                                popArgs(d);
                                                if (opcode != Opcodes.INVOKESTATIC) {
                                                    super.visitInsn(Opcodes.POP); // pop 'this'/receiver
                                                }
                                                return;
                                            }
                                            // Suppress SplashTextRenderer.render calls
                                            if (isSplashRenderCall(owner, n, d)) {
                                                debugLog("[TrapGaint] Suppressing splash call: " + owner + "." + n + d);
                                                popArgs(d);
                                                if (opcode != Opcodes.INVOKESTATIC) {
                                                    super.visitInsn(Opcodes.POP);
                                                }
                                                return;
                                            }
                                            // Suppress TitleScreen's inline raw-String draws: the bottom-left
                                            // version line, bottom-right copyright, and rotated splash text on
                                            // 1.14.4-1.19.x. Modern (1.20+) versions pass Component objects,
                                            // so the String descriptor never matches there.
                                            if (isTitleTextDrawCall(selfInternal, owner, n, d)) {
                                                debugLog("[TrapGaint] Suppressing title text draw: " + owner + "." + n + d);
                                                popArgs(d);
                                                if (opcode != Opcodes.INVOKESTATIC) {
                                                    super.visitInsn(Opcodes.POP);
                                                }
                                                return;
                                            }
                                            super.visitMethodInsn(opcode, owner, n, d, isItf);
                                        }

                                        @Override
                                        public void visitFieldInsn(int opcode, String owner, String n, String d) {
                                            // Null out TitleScreen.splash reads so the yellow splash text never
                                            // draws (1.14.4-1.19.x render it inline behind a null check; on
                                            // 1.20+ the SplashRenderer-typed field is likewise null-checked).
                                            if (opcode == Opcodes.GETFIELD && owner.equals(selfInternal)
                                                    && d.startsWith("L")
                                                    && (n.equals(splashFieldObf) || n.equals("splash") || n.equals("splashRenderer"))) {
                                                super.visitInsn(Opcodes.POP);
                                                super.visitInsn(Opcodes.ACONST_NULL);
                                                return;
                                            }
                                            super.visitFieldInsn(opcode, owner, n, d);
                                        }

                                        @Override
                                        public void visitInvokeDynamicInsn(String n, String d, net.bytebuddy.jar.asm.Handle bsm, Object... bsmArgs) {
                                            super.visitInvokeDynamicInsn(n, d, bsm, bsmArgs);
                                        }

                                        @Override
                                        public void visitLdcInsn(Object value) {
                                            if (value instanceof String) {
                                                String s = (String) value;
                                                if ("Copyright Mojang AB. Do not distribute!".equals(s)
                                                    || "title.credits".equals(s)
                                                    || "menu.modded".equals(s)
                                                    || (s.startsWith("Minecraft ") && s.length() < 30)) {
                                                    super.visitLdcInsn("");
                                                    return;
                                                }
                                            }
                                            super.visitLdcInsn(value);
                                        }

                                        private void popArgs(String desc) {
                                            int argSlots = countArgSlots(desc);
                                            for (int i = 0; i < argSlots; i++) {
                                                super.visitInsn(Opcodes.POP);
                                            }
                                        }
                                    };
                                }
                            };
                        }
                    });
                }

                final boolean isSplashOverlay = isLoadingOverlayClassName(className);

                if (isSplashOverlay) {
                    debugLog("[TrapGaint] Transforming LoadingOverlay: " + className);
                    return builder.visit(new AsmVisitorWrapper.AbstractBase() {
                        @Override
                        public int mergeWriter(int flags) { return flags; }
                        @Override
                        public int mergeReader(int flags) { return flags; }
                        @Override
                        public ClassVisitor wrap(TypeDescription instrumentedType, ClassVisitor classVisitor,
                                                 Implementation.Context implementationContext, TypePool typePool,
                                                 FieldList<FieldDescription.InDefinedShape> fields,
                                                 MethodList<?> methods, int writerFlags, int readerFlags) {
                            return new ClassVisitor(Opcodes.ASM9, classVisitor) {
                                @Override
                                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                                 String signature, String[] exceptions) {
                                    MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                                    final boolean isNotClinit = !name.equals("<clinit>");

                                    // Suppress the progress bar: LoadingOverlay's private
                                    // void drawProgressBar(<ctx>, int, int, int, int, float)
                                    // — descriptor (L<ctx>;IIIIF)V, uniform 1.16.5-1.21.11.
                                    // Replace the body with a single RETURN. We write it
                                    // eagerly and return a NON-chained no-op visitor so the
                                    // original instructions AND their StackMapTable frames are
                                    // dropped (this visitor preserves frames, so we must not
                                    // leave stale ones). maxLocals must still cover the params.
                                    boolean isLegacyProgress = mcVersionNum >= 11400
                                            && mcVersionNum < 11600
                                            && descriptor.equals("(IIIIFF)V");
                                    if ((access & Opcodes.ACC_STATIC) == 0
                                            && ((descriptor.startsWith("(L")
                                                    && descriptor.endsWith(";IIIIF)V"))
                                                || isLegacyProgress)) {
                                        debugLog("[TrapGaint] Suppressing LoadingOverlay progress bar: " + name + descriptor);
                                        net.bytebuddy.jar.asm.Type[] pt =
                                            net.bytebuddy.jar.asm.Type.getArgumentTypes(descriptor);
                                        int locals = 1; // 'this' (non-static)
                                        for (net.bytebuddy.jar.asm.Type t : pt) locals += t.getSize();
                                        mv.visitCode();
                                        mv.visitInsn(Opcodes.RETURN);
                                        mv.visitMaxs(0, locals);
                                        mv.visitEnd();
                                        return new MethodVisitor(Opcodes.ASM9) {};
                                    }

                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        private int state = 0;

                                        private void flush() {
                                            if (state > 0) {
                                                if (state > 1) { super.visitIntInsn(Opcodes.SIPUSH, 239); }
                                                if (state > 2) { super.visitIntInsn(Opcodes.BIPUSH, 50); }
                                                state = 0;
                                            }
                                        }

                                        @Override
                                        public void visitIntInsn(int opcode, int operand) {
                                            if (state == 0 && opcode == Opcodes.SIPUSH && operand == 255) {
                                                state = 1;
                                                super.visitIntInsn(opcode, operand);
                                            } else if (state == 1 && opcode == Opcodes.SIPUSH && operand == 239) {
                                                state = 2;
                                            } else if (state == 2 && opcode == Opcodes.BIPUSH && operand == 50) {
                                                state = 3;
                                            } else if (state == 3 && opcode == Opcodes.BIPUSH && operand == 61) {
                                                state = 0;
                                                pushInt(0);
                                                pushInt(0);
                                                pushInt(0);
                                            } else {
                                                flush();
                                                super.visitIntInsn(opcode, operand);
                                            }
                                        }

                                        @Override
                                        public void visitInsn(int opcode) {
                                            flush();
                                            if (opcode == Opcodes.ICONST_M1 && isNotClinit) {
                                                super.visitLdcInsn(0xFF000000);
                                                return;
                                            }
                                            super.visitInsn(opcode);
                                        }

                                        @Override
                                        public void visitLdcInsn(Object value) {
                                            flush();
                                            if (value instanceof Integer) {
                                                int i = (Integer) value;
                                                if (i == -1101251) { super.visitLdcInsn(0xFF000000); return; }
                                                else if (i == 15675965) { super.visitLdcInsn(0); return; }
                                                else if (i == 16777215 && isNotClinit) { super.visitLdcInsn(0); return; }
                                            } else if (value instanceof Float) {
                                                float f = (Float) value;
                                                if (Math.abs(f - (239.0f / 255.0f)) < 0.001f) { super.visitLdcInsn(0.0f); return; }
                                                else if (Math.abs(f - (50.0f / 255.0f)) < 0.001f) { super.visitLdcInsn(0.0f); return; }
                                                else if (Math.abs(f - (61.0f / 255.0f)) < 0.001f) { super.visitLdcInsn(0.0f); return; }
                                            }
                                            super.visitLdcInsn(value);
                                        }

                                        @Override public void visitVarInsn(int opcode, int var) { flush(); super.visitVarInsn(opcode, var); }
                                        @Override public void visitTypeInsn(int opcode, String type) { flush(); super.visitTypeInsn(opcode, type); }
                                        @Override public void visitFieldInsn(int opcode, String owner, String n, String d) { flush(); super.visitFieldInsn(opcode, owner, n, d); }
                                        @Override
                                        public void visitMethodInsn(int opcode, String owner, String n, String d, boolean isItf) {
                                            flush();
                                            // 1.14-1.15 draw the Mojang Studios logo inline via
                                            // LoadingOverlay.blit(int,int,int,int,int,int).
                                            if (mcVersionNum >= 11400 && mcVersionNum < 11600
                                                    && opcode != Opcodes.INVOKESTATIC
                                                    && d.equals("(IIIIII)V")
                                                    && (n.equals("blit") || n.equals("a") || n.equals("b"))) {
                                                debugLog("[TrapGaint] Suppressing legacy LoadingOverlay logo blit: "
                                                    + owner + "." + n + d);
                                                popArgs(d);
                                                super.visitInsn(Opcodes.POP); // receiver
                                                return;
                                            }
                                            // The Mojang loading-screen logo is swapped to new-dragon.png via the
                                            // version-agnostic resource-manager hook (tryFontOverride), not here.
                                            super.visitMethodInsn(opcode, owner, n, d, isItf);
                                        }

                                        private void popArgs(String desc) {
                                            int argSlots = countArgSlots(desc);
                                            for (int i = 0; i < argSlots; i++) {
                                                super.visitInsn(Opcodes.POP);
                                            }
                                        }
                                        @Override public void visitInvokeDynamicInsn(String n, String d, net.bytebuddy.jar.asm.Handle bsm, Object... bsmArgs) { flush(); super.visitInvokeDynamicInsn(n, d, bsm, bsmArgs); }
                                        @Override public void visitJumpInsn(int opcode, net.bytebuddy.jar.asm.Label label) { flush(); super.visitJumpInsn(opcode, label); }
                                        @Override public void visitLabel(net.bytebuddy.jar.asm.Label label) { flush(); super.visitLabel(label); }
                                        @Override public void visitIincInsn(int var, int increment) { flush(); super.visitIincInsn(var, increment); }
                                        @Override public void visitTableSwitchInsn(int min, int max, net.bytebuddy.jar.asm.Label dflt, net.bytebuddy.jar.asm.Label... labels) { flush(); super.visitTableSwitchInsn(min, max, dflt, labels); }
                                        @Override public void visitLookupSwitchInsn(net.bytebuddy.jar.asm.Label dflt, int[] keys, net.bytebuddy.jar.asm.Label[] labels) { flush(); super.visitLookupSwitchInsn(dflt, keys, labels); }
                                        @Override public void visitMultiANewArrayInsn(String d, int numDimensions) { flush(); super.visitMultiANewArrayInsn(d, numDimensions); }

                                        private void pushInt(int val) {
                                            if (val >= -1 && val <= 5) super.visitInsn(Opcodes.ICONST_0 + val);
                                            else if (val >= Byte.MIN_VALUE && val <= Byte.MAX_VALUE) super.visitIntInsn(Opcodes.BIPUSH, val);
                                            else if (val >= Short.MIN_VALUE && val <= Short.MAX_VALUE) super.visitIntInsn(Opcodes.SIPUSH, val);
                                            else super.visitLdcInsn(val);
                                        }
                                    };
                                }
                            };
                        }
                    });
                }

                return builder;
            })
            .installOn(inst);

        // Raw ClassFileTransformer for CubeMapTexture (bypasses ByteBuddy type pool)
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    // Panorama reverted to vanilla on all versions: custom CubeMapTexture
                    // face swap (26.x path) disabled so MC loads its own panorama faces.
                    if (true) return null;
                    if (className != null && (className.contains("CubeMapTexture")
                        || isNamedClass(className, "net/minecraft/client/renderer/texture/CubeMapTexture"))) {
                        debugLog("[TrapGaint] Transforming CubeMapTexture: " + className);
                        // Patch class file version for older ASM (Java 25 = version 69, ASM only supports up to 65)
                        byte[] patched = classfileBuffer.clone();
                        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                        if (originalMajor > 65) {
                            patched[6] = 0;
                            patched[7] = 65;
                        }
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                        net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr, net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                            @Override
                            protected String getCommonSuperClass(String type1, String type2) {
                                return "java/lang/Object";
                            }
                        };
                        final String cubeMapClassName = className;
                        final String[] textureContentsOwner = {null};
                        final String[] textureContentsLoadDesc = {null};

                        final String obfLoadContents = mm("net/minecraft/client/renderer/texture/CubeMapTexture", "loadContents");
                        final String obfTcClass = mc("net/minecraft/client/renderer/texture/TextureContents");
                        final String obfTcLoad = mm("net/minecraft/client/renderer/texture/TextureContents", "load");

                        net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                             String signature, String[] exceptions) {
                                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                                if (name.equals("loadContents") || name.equals("method_4536") || name.equals(obfLoadContents)) {
                                    debugLog("[TrapGaint] Found loadContents method in CubeMapTexture: " + name);
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        @Override
                                        public void visitMethodInsn(int opcode, String owner, String n,
                                                                     String d, boolean isItf) {
                                            if (opcode == Opcodes.INVOKESTATIC
                                                && (n.equals("load") || n.equals(obfTcLoad))
                                                && (owner.contains("TextureContents") || owner.equals(obfTcClass))) {
                                                textureContentsOwner[0] = owner;
                                                textureContentsLoadDesc[0] = d;
                                                debugLog("[TrapGaint] Redirecting TextureContents.load → trapgaint$loadFace, owner=" + owner + " desc=" + d);
                                                super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                                    cubeMapClassName,
                                                    "trapgaint$loadFace",
                                                    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                                                    false);
                                                super.visitTypeInsn(Opcodes.CHECKCAST, owner);
                                                return;
                                            }
                                            super.visitMethodInsn(opcode, owner, n, d, isItf);
                                        }
                                    };
                                }
                                return mv;
                            }

                            @Override
                            public void visitEnd() {
                                if (textureContentsOwner[0] != null) {
                                    debugLog("[TrapGaint] Injecting trapgaint$loadFace method into CubeMapTexture");
                                    generateLoadFaceMethod(cv, cubeMapClassName, textureContentsOwner[0], textureContentsLoadDesc[0]);
                                }
                                super.visitEnd();
                            }
                        };
                        cr.accept(cv, 0);
                        debugLog("[TrapGaint] CubeMapTexture transformation complete, tcOwner=" + textureContentsOwner[0]);
                        byte[] result = cw.toByteArray();
                        // Restore original class file version
                        if (originalMajor > 65) {
                            result[6] = (byte) ((originalMajor >> 8) & 0xFF);
                            result[7] = (byte) (originalMajor & 0xFF);
                        }
                        return result;
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] CubeMapTexture transformation FAILED: " + e);
                }
                return null;
            }
        });

        // ---------------------------------------------------------------------
        // Panorama face swap for MC 1.14.4-1.21 (pre-26.x panorama API).
        //
        // 26.x swaps the panorama via CubeMapTexture->TextureContents.load (handled
        // above). For 1.14.4-1.21 the panorama uses the older CubeMap class, whose 6
        // faces are plain ResourceLocations decoded lazily through SimpleTexture (or,
        // on 1.21+, TextureContents) via NativeImage.read(InputStream). We intercept
        // that single decode call: just before NativeImage.read runs, we swap the
        // InputStream for our custom panorama file when the ResourceLocation names a
        // panorama face. Stack-neutral (InputStream -> InputStream), fail-open.
        //
        // Gated on mappingsLoaded so deobfuscated runtimes (26.x, dev/mojmap) keep
        // using their own working path and are not double-hooked.
        // ---------------------------------------------------------------------
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    // Panorama reverted to vanilla on all versions: 1.14.4-1.21 face swap
                    // (SimpleTexture/TextureContents decode rewrite) disabled.
                    if (true) return null;
                    if (className == null || !mappingsLoaded) return null;

                    String simpleTexture = mc("net/minecraft/client/renderer/texture/SimpleTexture");
                    String textureContents = mc("net/minecraft/client/renderer/texture/TextureContents");
                    String nativeImage = mc("com/mojang/blaze3d/platform/NativeImage");

                    // Match SimpleTexture (and its inner $a loader) for 1.14.4-1.20.x,
                    // or TextureContents for 1.21+. Also match by clean name for safety.
                    boolean isSimple = className.equals(simpleTexture)
                        || className.startsWith(simpleTexture + "$")
                        || className.contains("SimpleTexture");
                    boolean isTexContents = (textureContents != null && !textureContents.contains("/")
                            ? false
                            : (className.equals(textureContents) || className.startsWith(textureContents + "$")))
                        || className.contains("TextureContents");
                    if (!isSimple && !isTexContents) return null;
                    // NativeImage obf must be known to match the decode call.
                    if (nativeImage == null) return null;

                    final String niObf = nativeImage;
                    final String readDescSuffix = ")L" + niObf + ";"; // (Ljava/io/InputStream;)L<NI>;
                    final boolean[] hooked = {false};

                    byte[] patched = classfileBuffer.clone();
                    int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                    if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }

                    net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                    // COMPUTE_MAXS only: our edit is frame-neutral, so existing frames stay valid.
                    net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                        net.bytebuddy.jar.asm.ClassWriter.COMPUTE_MAXS);
                    final String hookClassName = className;

                    net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                        @Override
                        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                         String signature, String[] exceptions) {
                            MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                            // The face-load method takes (ResourceManager, ResourceLocation) and returns
                            // a texture/contents object. We don't rely on the obf method name; we locate
                            // it by the presence of the NativeImage.read call inside, and compute the RL
                            // parameter slot from the descriptor (2nd object param).
                            final int rlSlot = resourceLocationSlot(access, descriptor);
                            if (rlSlot < 0) return mv;
                            return new MethodVisitor(Opcodes.ASM9, mv) {
                                @Override
                                public void visitMethodInsn(int opcode, String owner, String n, String d, boolean isItf) {
                                    if (!hooked[0]
                                            && opcode == Opcodes.INVOKESTATIC
                                            && owner.equals(niObf)
                                            && d.startsWith("(Ljava/io/InputStream;")
                                            && d.endsWith(readDescSuffix)) {
                                        // Stack top: ..., InputStream. Push RL, call pickFaceStream,
                                        // leaving ..., InputStream (possibly swapped). Then the original
                                        // NativeImage.read runs on the (possibly new) stream.
                                        super.visitVarInsn(Opcodes.ALOAD, rlSlot);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "org/trapgaint/client/agent/TrapGaintClientAgent",
                                            "pickFaceStream",
                                            "(Ljava/io/InputStream;Ljava/lang/Object;)Ljava/io/InputStream;",
                                            false);
                                        hooked[0] = true;
                                        debugLog("[TrapGaint] Panorama: rewrote decode call -> pickFaceStream in "
                                            + hookClassName + "." + n + d);
                                    }
                                    super.visitMethodInsn(opcode, owner, n, d, isItf);
                                }
                            };
                        }
                    };
                    cr.accept(cv, 0);
                    if (!hooked[0]) return null; // no decode site here; leave class untouched
                    byte[] result = cw.toByteArray();
                    if (originalMajor > 65) {
                        result[6] = (byte) ((originalMajor >> 8) & 0xFF);
                        result[7] = (byte) (originalMajor & 0xFF);
                    }
                    debugLog("[TrapGaint] Panorama face-swap transform applied to " + className);
                    return result;
                } catch (Throwable e) {
                    debugLog("[TrapGaint] Panorama face-swap transform FAILED for " + className + ": " + e);
                }
                return null;
            }
        });

        // Raw ClassFileTransformer for KeyboardHandler (mod menu toggle via Right Shift)
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (className != null && (className.endsWith("KeyboardHandler")
                        || isNamedClass(className, "net/minecraft/client/KeyboardHandler"))) {
                        debugLog("[TrapGaint] Transforming KeyboardHandler: " + className);
                        byte[] patched = classfileBuffer.clone();
                        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                        if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                        net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                            net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                            @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
                        };
                        final boolean[] transformed = {false};
                        net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                                if (desc.equals("(JIIII)V")) {
                                    final boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
                                    final int keyIdx = isStatic ? 2 : 3;
                                    final int actionIdx = isStatic ? 4 : 5;
                                    final int windowIdx = isStatic ? 0 : 1;
                                    debugLog("[TrapGaint] Injecting mod menu handler into: " + name + desc + " static=" + isStatic + " keyIdx=" + keyIdx);
                                    transformed[0] = true;
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        @Override
                                        public void visitCode() {
                                            super.visitCode();
                                            net.bytebuddy.jar.asm.Label skip = new net.bytebuddy.jar.asm.Label();

                                            // --- Check for Right Shift (344) press ---
                                            net.bytebuddy.jar.asm.Label checkMenuBlock = new net.bytebuddy.jar.asm.Label();
                                            super.visitVarInsn(Opcodes.ILOAD, keyIdx);
                                            super.visitIntInsn(Opcodes.SIPUSH, 344);
                                            super.visitJumpInsn(Opcodes.IF_ICMPNE, checkMenuBlock);
                                            super.visitVarInsn(Opcodes.ILOAD, actionIdx);
                                            super.visitInsn(Opcodes.ICONST_1);
                                            super.visitJumpInsn(Opcodes.IF_ICMPNE, checkMenuBlock);

                                            // Skip if on title screen
                                            super.visitLdcInsn("trapgaint.client.inTitleScreen");
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitLdcInsn("true");
                                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                                                "(Ljava/lang/Object;)Z", false);
                                            super.visitJumpInsn(Opcodes.IFNE, checkMenuBlock);

                                            // Right Shift pressed — check current state
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                                                "(Ljava/lang/Object;)Z", false);
                                            net.bytebuddy.jar.asm.Label closeMenu = new net.bytebuddy.jar.asm.Label();
                                            super.visitJumpInsn(Opcodes.IFEQ, closeMenu);

                                            // Currently closed -> OPEN hub
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("hub");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitInsn(Opcodes.POP);
                                            // Save window handle for click detection
                                            super.visitLdcInsn("trapgaint.glfw.window");
                                            super.visitVarInsn(Opcodes.LLOAD, windowIdx);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf",
                                                "(J)Ljava/lang/String;", false);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitInsn(Opcodes.POP);
                                            // Show cursor: GLFW.glfwSetInputMode(window, GLFW_CURSOR, GLFW_CURSOR_NORMAL)
                                            super.visitVarInsn(Opcodes.LLOAD, windowIdx);
                                            super.visitLdcInsn(0x00033001); // GLFW_CURSOR
                                            super.visitLdcInsn(0x00034001); // GLFW_CURSOR_NORMAL
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/glfw/GLFW",
                                                "glfwSetInputMode", "(JII)V", false);
                                            super.visitInsn(Opcodes.RETURN);

                                            // Currently open -> CLOSE menu
                                            super.visitLabel(closeMenu);
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitInsn(Opcodes.POP);
                                            // Hide cursor: GLFW.glfwSetInputMode(window, GLFW_CURSOR, GLFW_CURSOR_DISABLED)
                                            super.visitVarInsn(Opcodes.LLOAD, windowIdx);
                                            super.visitLdcInsn(0x00033001); // GLFW_CURSOR
                                            super.visitLdcInsn(0x00034003); // GLFW_CURSOR_DISABLED
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/glfw/GLFW",
                                                "glfwSetInputMode", "(JII)V", false);
                                            super.visitInsn(Opcodes.RETURN);

                                            // --- Not Right Shift: check if menu is open ---
                                            super.visitLabel(checkMenuBlock);
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                                                "(Ljava/lang/Object;)Z", false);
                                            super.visitJumpInsn(Opcodes.IFNE, skip); // menu closed, let key through

                                            // Menu IS open. Check for Escape press.
                                            super.visitVarInsn(Opcodes.ILOAD, keyIdx);
                                            super.visitIntInsn(Opcodes.SIPUSH, 256); // GLFW_KEY_ESCAPE
                                            net.bytebuddy.jar.asm.Label maybeBlock = new net.bytebuddy.jar.asm.Label();
                                            super.visitJumpInsn(Opcodes.IF_ICMPNE, maybeBlock);
                                            super.visitVarInsn(Opcodes.ILOAD, actionIdx);
                                            super.visitInsn(Opcodes.ICONST_1);
                                            super.visitJumpInsn(Opcodes.IF_ICMPNE, maybeBlock);
                                            // Escape pressed while open: in the HUD editor, go back
                                            // to the mods panel (positions auto-save on exit; cursor
                                            // stays visible). Anywhere else: close the menu.
                                            net.bytebuddy.jar.asm.Label escClose = new net.bytebuddy.jar.asm.Label();
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitLdcInsn("hudedit");
                                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                                                "(Ljava/lang/Object;)Z", false);
                                            super.visitJumpInsn(Opcodes.IFEQ, escClose);
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("mods");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitInsn(Opcodes.POP);
                                            super.visitInsn(Opcodes.RETURN); // consume Escape, stay in overlay
                                            super.visitLabel(escClose);
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitInsn(Opcodes.POP);
                                            // Hide cursor
                                            super.visitVarInsn(Opcodes.LLOAD, windowIdx);
                                            super.visitLdcInsn(0x00033001);
                                            super.visitLdcInsn(0x00034003);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/glfw/GLFW",
                                                "glfwSetInputMode", "(JII)V", false);
                                            super.visitInsn(Opcodes.RETURN); // consume Escape

                                            // Not Escape: allow key releases through, block presses/repeats
                                            super.visitLabel(maybeBlock);
                                            super.visitVarInsn(Opcodes.ILOAD, actionIdx);
                                            super.visitJumpInsn(Opcodes.IFEQ, skip); // action==0 (RELEASE) -> let through
                                            super.visitInsn(Opcodes.RETURN); // block press/repeat

                                            super.visitLabel(skip);
                                        }
                                    };
                                }
                                return mv;
                            }
                        };
                        cr.accept(cv, 0);
                        if (transformed[0]) {
                            byte[] result = cw.toByteArray();
                            if (originalMajor > 65) {
                                result[6] = (byte)((originalMajor >> 8) & 0xFF);
                                result[7] = (byte)(originalMajor & 0xFF);
                            }
                            return result;
                        }
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] KeyboardHandler transform FAILED: " + e);
                }
                return null;
            }
        });

        // Diagnostic: dump GuiGraphicsExtractor methods to understand MC 26.1.2 rendering API
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (!discoveryEnabled()) return null;
                    if (className != null && className.contains("GuiGraphicsExtractor")) {
                        debugLog("[TrapGaint] === GuiGraphicsExtractor dump: " + className + " ===");
                        byte[] patched = classfileBuffer.clone();
                        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                        if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                        cr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(int version, int access, String name, String sig, String superName, String[] interfaces) {
                                debugLog("[TrapGaint] GGE extends: " + superName + " interfaces: " + java.util.Arrays.toString(interfaces));
                            }
                            @Override
                            public net.bytebuddy.jar.asm.FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                                debugLog("[TrapGaint] GGE field: " + name + " " + desc);
                                return null;
                            }
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                                debugLog("[TrapGaint] GGE method: " + name + desc + " access=" + access);
                                return null;
                            }
                        }, net.bytebuddy.jar.asm.ClassReader.SKIP_CODE | net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
                        debugLog("[TrapGaint] === End GuiGraphicsExtractor dump ===");
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] GuiGraphicsExtractor dump FAILED: " + e);
                }
                return null;
            }
        });

        // Dump RenderPipelines to find the right pipeline for blit
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (!discoveryEnabled()) return null;
                    if (className != null && (className.equals("net/minecraft/client/renderer/RenderPipelines")
                            || className.equals("com/mojang/blaze3d/pipeline/RenderPipeline")
                            || className.equals("com/mojang/blaze3d/pipeline/RenderPipelines")
                            || (className.contains("Pipeline") && !className.contains("$")))) {
                        debugLog("[TrapGaint] === Pipeline dump: " + className + " ===");
                        byte[] patched = classfileBuffer.clone();
                        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                        if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                        cr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9) {
                            @Override
                            public net.bytebuddy.jar.asm.FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                                if ((access & Opcodes.ACC_STATIC) != 0)
                                    debugLog("[TrapGaint] PL field: " + name + " " + desc + " access=" + access + " in " + className);
                                return null;
                            }
                        }, net.bytebuddy.jar.asm.ClassReader.SKIP_CODE | net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
                        debugLog("[TrapGaint] === End Pipeline dump ===");
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] Pipeline dump FAILED: " + e);
                }
                return null;
            }
        });

        // Raw ClassFileTransformer for Screen (mod menu overlay rendering)
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                return screenTransform(className, classfileBuffer);
            }
        });

        // Raw ClassFileTransformer for the version's GUI drawing layer (Dark
        // Theme). Every piece of vanilla UI chrome - panel, button, slot, tab,
        // scrollbar - is a texture drawn by one method in there, and each era
        // carries that draw's colour differently, so the descriptor's tail picks
        // the rule: a trailing int (1.21.2+) goes through trapgaint$tint, a
        // trailing r,g,b,a (1.19.4-1.21.1) through trapgaint$dim, and the plain
        // blit that carries no colour at all (1.17+) is bracketed with the
        // shader colour, the only knob it has. Text, item stacks, entities and
        // flat fills never reach these methods, so they keep full brightness.
        // Nothing changes until HudMods writes the multiplier field added here,
        // which it only does while a vanilla screen is drawing.
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                return tintTransform(className, classfileBuffer);
            }
        });

        // Raw ClassFileTransformer for net.minecraft.client.main.Main — rewrites the
        // --versionType launch argument to "release" before the game reads it, so
        // vanilla never renders the bottom-left "Minecraft <ver>/<type>" watermark.
        // Main is never obfuscated on any version (1.8-26.x), so one literal class
        // match covers everything. Fail-open like every other transformer.
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (!"net/minecraft/client/main/Main".equals(className)) return null;
                    // Patch class file version for older ASM (Java 25 = version 69, ASM
                    // supports up to 65); restored on the written bytes below.
                    byte[] patched = classfileBuffer.clone();
                    int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                    if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                    net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                    net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                        net.bytebuddy.jar.asm.ClassWriter.COMPUTE_MAXS);
                    final boolean[] hooked = {false};
                    net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                        @Override
                        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                            MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                            if (name.equals("main") && desc.equals("([Ljava/lang/String;)V")
                                && (access & Opcodes.ACC_STATIC) != 0) {
                                hooked[0] = true;
                                // Two-instruction prologue: load the args array and hand it to the
                                // agent, which mutates --versionType in place before main() parses
                                // it. No branches or frames — matches the codebase's direct-call
                                // pattern (game classes on the classpath resolve the agent class).
                                return new MethodVisitor(Opcodes.ASM9, mv) {
                                    @Override
                                    public void visitCode() {
                                        super.visitCode();
                                        visitVarInsn(Opcodes.ALOAD, 0);
                                        visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "org/trapgaint/client/agent/TrapGaintClientAgent",
                                            "fixVersionTypeArgs", "([Ljava/lang/String;)V", false);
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
                    debugLog("[TrapGaint] versionType arg fix injected into Main");
                    return result;
                } catch (Throwable e) {
                    debugLog("[TrapGaint] Main versionType transform FAILED: " + e);
                    return null;
                }
            }
        });

        // Raw ClassFileTransformer for GameRenderer — Zoom mod. Multiplies the FOV
        // return value by 0.25 while trapgaint.zoom == "0.25" (set per-frame by
        // HudMods when the zoom key is held). The FOV method is matched by SHAPE —
        // (Camera-like ref, float, boolean) -> double|float — so no per-version
        // method mapping is needed. Fail-open: no match, no transform, no crash.
        if (mcVersionNum >= 11400) {
            inst.addTransformer(new ClassFileTransformer() {
                @Override
                public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                        ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                    try {
                        if (className == null) return null;
                        // 1.14-1.21: FOV lives in GameRenderer as (CameraLike, float, boolean) -> double|float.
                        // 26.x+: FOV moved to Camera.calculateFov(float) -> float (named jars).
                        final boolean isCamera = className.equals("net/minecraft/client/Camera");
                        if (!isCamera
                            && !(className.endsWith("/GameRenderer") && className.contains("client/renderer"))
                            && !isNamedClass(className, "net/minecraft/client/renderer/GameRenderer")) return null;
                        byte[] patched = classfileBuffer.clone();
                        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                        if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                        net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                            net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                            @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
                        };
                        final boolean[] hooked = {false};
                        net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                                boolean match;
                                if (isCamera) {
                                    // 26.x named: calculateFov(float) -> float (NOT calculateHudFov)
                                    match = !hooked[0] && name.equals("calculateFov") && desc.equals("(F)F");
                                } else {
                                    match = !hooked[0] && desc.matches("\\(L[^;]+;FZ\\)[DF]");
                                }
                                if (match) {
                                    hooked[0] = true;
                                    final boolean retDouble = desc.endsWith(")D");
                                    debugLog("[TrapGaint] Zoom hook on GameRenderer." + name + desc);
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        @Override
                                        public void visitInsn(int opcode) {
                                            if ((retDouble && opcode == Opcodes.DRETURN)
                                                || (!retDouble && opcode == Opcodes.FRETURN)) {
                                                // stack: fov value
                                                super.visitLdcInsn("trapgaint.zoom");
                                                super.visitLdcInsn("1.0");
                                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System",
                                                    "getProperty",
                                                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                                super.visitLdcInsn("0.25");
                                                super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String",
                                                    "equals", "(Ljava/lang/Object;)Z", false);
                                                net.bytebuddy.jar.asm.Label noZoom = new net.bytebuddy.jar.asm.Label();
                                                super.visitJumpInsn(Opcodes.IFEQ, noZoom);
                                                if (retDouble) {
                                                    super.visitLdcInsn(0.25d);
                                                    super.visitInsn(Opcodes.DMUL);
                                                } else {
                                                    super.visitLdcInsn(0.25f);
                                                    super.visitInsn(Opcodes.FMUL);
                                                }
                                                super.visitLabel(noZoom);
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
                            result[6] = (byte)((originalMajor >> 8) & 0xFF);
                            result[7] = (byte)(originalMajor & 0xFF);
                        }
                        debugLog("[TrapGaint] Zoom FOV transform complete: " + className);
                        return result;
                    } catch (Throwable t) {
                        debugLog("[TrapGaint] Zoom FOV transform FAILED: " + t);
                        return null;
                    }
                }
            });
        }

        // Raw ClassFileTransformer for MouseHandler — forwards button press events to
        // HudMods.onMouseButton for exact CPS counting (polling fallback misses
        // sub-frame taps). Reflective via system classloader, own try/catch, fail-open.
        if (mcVersionNum >= 11400) {
            inst.addTransformer(new ClassFileTransformer() {
                @Override
                public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                        ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                    try {
                        if (className == null) return null;
                        if (!className.endsWith("/MouseHandler")
                            && !isNamedClass(className, "net/minecraft/client/MouseHandler")) return null;
                        final String obfOnButton = mm("net/minecraft/client/MouseHandler", "onButton");
                        byte[] patched = classfileBuffer.clone();
                        int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                        if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                        net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                            net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                            @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
                        };
                        final boolean[] hooked = {false};
                        net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                                MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                                // onButton(long window, int button, int action, int mods) —
                                // named jars (26.x) route the GLFW callback through
                                // lambda$setup$N with the same descriptor.
                                if (!hooked[0] && desc.equals("(JIII)V")
                                    && (name.equals("onButton") || name.equals(obfOnButton)
                                        || name.startsWith("lambda$"))) {
                                    hooked[0] = true;
                                    final boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
                                    final int btnIdx = isStatic ? 2 : 3;
                                    final int actIdx = isStatic ? 3 : 4;
                                    debugLog("[TrapGaint] CPS hook on MouseHandler." + name + desc);
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        @Override
                                        public void visitCode() {
                                            super.visitCode();
                                            net.bytebuddy.jar.asm.Label t0 = new net.bytebuddy.jar.asm.Label();
                                            net.bytebuddy.jar.asm.Label t1 = new net.bytebuddy.jar.asm.Label();
                                            net.bytebuddy.jar.asm.Label h = new net.bytebuddy.jar.asm.Label();
                                            net.bytebuddy.jar.asm.Label after = new net.bytebuddy.jar.asm.Label();
                                            super.visitTryCatchBlock(t0, t1, h, "java/lang/Throwable");
                                            super.visitLabel(t0);
                                            super.visitLdcInsn("org.trapgaint.client.agent.HudMods");
                                            super.visitInsn(Opcodes.ICONST_1);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader",
                                                "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class",
                                                "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false);
                                            super.visitLdcInsn("onMouseButton");
                                            super.visitInsn(Opcodes.ICONST_2);
                                            super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
                                            super.visitInsn(Opcodes.DUP);
                                            super.visitInsn(Opcodes.ICONST_0);
                                            super.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Integer",
                                                "TYPE", "Ljava/lang/Class;");
                                            super.visitInsn(Opcodes.AASTORE);
                                            super.visitInsn(Opcodes.DUP);
                                            super.visitInsn(Opcodes.ICONST_1);
                                            super.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Integer",
                                                "TYPE", "Ljava/lang/Class;");
                                            super.visitInsn(Opcodes.AASTORE);
                                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class",
                                                "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
                                            super.visitInsn(Opcodes.ACONST_NULL);
                                            super.visitInsn(Opcodes.ICONST_2);
                                            super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                                            super.visitInsn(Opcodes.DUP);
                                            super.visitInsn(Opcodes.ICONST_0);
                                            super.visitVarInsn(Opcodes.ILOAD, btnIdx);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer",
                                                "valueOf", "(I)Ljava/lang/Integer;", false);
                                            super.visitInsn(Opcodes.AASTORE);
                                            super.visitInsn(Opcodes.DUP);
                                            super.visitInsn(Opcodes.ICONST_1);
                                            super.visitVarInsn(Opcodes.ILOAD, actIdx);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer",
                                                "valueOf", "(I)Ljava/lang/Integer;", false);
                                            super.visitInsn(Opcodes.AASTORE);
                                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method",
                                                "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
                                            super.visitInsn(Opcodes.POP);
                                            super.visitLabel(t1);
                                            super.visitJumpInsn(Opcodes.GOTO, after);
                                            super.visitLabel(h);
                                            super.visitInsn(Opcodes.POP);
                                            super.visitLabel(after);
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
                            result[6] = (byte)((originalMajor >> 8) & 0xFF);
                            result[7] = (byte)(originalMajor & 0xFF);
                        }
                        debugLog("[TrapGaint] CPS MouseHandler transform complete: " + className);
                        return result;
                    } catch (Throwable t) {
                        debugLog("[TrapGaint] CPS MouseHandler transform FAILED: " + t);
                        return null;
                    }
                }
            });
        }

        // Raw ClassFileTransformer for Gui (HUD) — renders mod menu overlay every frame, even without a Screen
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (className == null) return null;
                    // Match net/minecraft/client/gui/Gui (the HUD class)
                    if (!(className.endsWith("/Gui") && className.contains("client/gui"))
                        && !isNamedClass(className, "net/minecraft/client/gui/Gui")
                        && !(mcVersionNum < 11400 && (className.endsWith("/GuiIngame") || className.endsWith("/GuiOverlay")
                            || isNamedClass(className, "net/minecraft/client/gui/GuiIngame")))) return null;
                    debugLog("[TrapGaint] Transforming Gui (HUD) for mod menu overlay: " + className);
                    byte[] patched = classfileBuffer.clone();
                    int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                    if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                    net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                    net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                        net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                        @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
                    };
                    final String guiClass = className;
                    final String[] ggeType = {null};
                    final boolean[] injected = {false};
                    final String[] vanillaHooked = {null};
                    final String[] vanillaHiddenEls = {null};

                    // Pre-scan for vanilla-move targets on OBFUSCATED jars, where method
                    // names carry no meaning: the hotbar renderer is the only method
                    // reading the static field assigned from the "hud/hotbar" sprite
                    // string in <clinit>; the status-bars renderer is the method pushing
                    // >=2 of the profiler markers "health"/"food"/"armor"/"air".
                    final java.util.Set<String> preHotbar = new java.util.HashSet<String>();
                    final java.util.Set<String> preHealth = new java.util.HashSet<String>();
                    if (mcVersionNum >= 12000) {
                        try {
                            net.bytebuddy.jar.asm.ClassReader preCr = new net.bytebuddy.jar.asm.ClassReader(patched);
                            final String[] hotbarField = {null};
                            preCr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9) {
                                @Override
                                public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                                    if (!n.equals("<clinit>")) return null;
                                    return new MethodVisitor(Opcodes.ASM9) {
                                        private Object lastLdc;
                                        @Override public void visitLdcInsn(Object v) { lastLdc = v; }
                                        @Override public void visitFieldInsn(int op, String owner, String fn, String fd) {
                                            if (op == Opcodes.PUTSTATIC && owner.equals(guiClass)
                                                && "hud/hotbar".equals(lastLdc)) hotbarField[0] = fn;
                                        }
                                    };
                                }
                            }, net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
                            preCr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9) {
                                @Override
                                public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                                    if ((a & Opcodes.ACC_STATIC) != 0 || n.startsWith("<")) return null;
                                    final String key = n + " " + d;
                                    return new MethodVisitor(Opcodes.ASM9) {
                                        private int statusStrings = 0;
                                        @Override public void visitFieldInsn(int op, String o, String fn, String fd) {
                                            if (op == Opcodes.GETSTATIC && o.equals(guiClass)
                                                && fn.equals(hotbarField[0])) preHotbar.add(key);
                                        }
                                        @Override public void visitLdcInsn(Object v) {
                                            if ("health".equals(v) || "food".equals(v)
                                                || "armor".equals(v) || "air".equals(v)) {
                                                if (++statusStrings >= 2) preHealth.add(key);
                                            }
                                        }
                                    };
                                }
                            }, net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
                        } catch (Throwable pre) {
                            debugLog("[TrapGaint] Vanilla-move pre-scan failed: " + pre);
                        }
                    }
                    net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                        @Override
                        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                            MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                            if (discoveryEnabled()) {
                                debugLog("[TrapGaint] Gui method: " + name + desc + " access=" + access);
                            }
                            if (!injected[0] && (access & Opcodes.ACC_STATIC) == 0) {
                                boolean matched = false;
                                if (mcVersionNum >= 12000) {
                                    // 1.20+: find first non-static method with GuiGraphics param
                                    if (desc.contains("GuiGraphicsExtractor") || desc.contains("GuiGraphics")
                                         || desc.contains("L" + mc("net/minecraft/client/gui/GuiGraphics") + ";")) {
                                        int lIdx = desc.indexOf('L');
                                        int semiIdx = desc.indexOf(';');
                                        if (lIdx >= 0 && semiIdx > lIdx) {
                                            ggeType[0] = desc.substring(lIdx + 1, semiIdx);
                                            matched = true;
                                        }
                                    }
                                } else if (mcVersionNum >= 11700) {
                                    // 1.17-1.19.4: HUD render is Gui.render(PoseStack, float). The
                                    // obfuscated Gui class has many overloaded methods named "a" with
                                    // shape (L...;F)V, so "first a(L...;F)V" is unreliable. Match the
                                    // UNIQUE render method by obf name + exact PoseStack descriptor.
                                    String obfRender = mm("net/minecraft/client/gui/Gui", "render");
                                    String poseStack = mc("com/mojang/blaze3d/vertex/PoseStack");
                                    boolean nameOk = name.equals("render") || name.equals(obfRender);
                                    boolean psMapped = poseStack != null && poseStack.indexOf('/') < 0;
                                    if (nameOk && psMapped && desc.equals("(L" + poseStack + ";F)V")) {
                                        ggeType[0] = poseStack;
                                        matched = true;
                                    } else if (nameOk && !psMapped && desc.startsWith("(L") && desc.endsWith("F)V")) {
                                        // Fallback only when PoseStack is unmapped (e.g. deobf runtime).
                                        int lIdx = desc.indexOf('L');
                                        int semiIdx = desc.indexOf(';');
                                        if (lIdx >= 0 && semiIdx > lIdx) {
                                            ggeType[0] = desc.substring(lIdx + 1, semiIdx);
                                            matched = true;
                                        }
                                    }
                                } else if (mcVersionNum >= 11400) {
                                    // 1.14-1.16: match render/renderGameOverlay with float param
                                    String obfRender = mm("net/minecraft/client/gui/Gui", "render");
                                    if ((name.equals("render") || name.equals("renderGameOverlay") || name.equals(obfRender))) {
                                        if (desc.startsWith("(L") && desc.endsWith("F)V")) {
                                            int lIdx = desc.indexOf('L');
                                            int semiIdx = desc.indexOf(';');
                                            if (lIdx >= 0 && semiIdx > lIdx) {
                                                ggeType[0] = desc.substring(lIdx + 1, semiIdx);
                                            }
                                        } else if (desc.equals("(F)V")) {
                                            ggeType[0] = "java/lang/Object";
                                        }
                                        matched = ggeType[0] != null;
                                    }
                                } else {
                                    // 1.8-1.13: match renderGameOverlay or obfuscated render
                                    String obfRender = mm("net/minecraft/client/gui/Gui", "render");
                                    if ((name.equals("renderGameOverlay") || name.equals("render") || name.equals(obfRender) || name.equals("a")) &&
                                        desc.equals("(F)V")) {
                                        ggeType[0] = "java/lang/Object";
                                        matched = true;
                                    }
                                }
                                if (matched) {
                                    injected[0] = true;
                                    debugLog("[TrapGaint] Hooking Gui." + name + " for mod menu, gg=" + ggeType[0]);
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        private net.bytebuddy.jar.asm.Label hubSkipLabel = new net.bytebuddy.jar.asm.Label();
                                        private boolean labelPlaced = false;
                                        @Override
                                        public void visitCode() {
                                            super.visitCode();
                                            super.visitLdcInsn("trapgaint.modmenu");
                                            super.visitLdcInsn("false");
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
                                                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                            super.visitLdcInsn("hub");
                                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                                                "(Ljava/lang/Object;)Z", false);
                                            super.visitJumpInsn(Opcodes.IFNE, hubSkipLabel);
                                        }
                                        @Override
                                        public void visitInsn(int opcode) {
                                            if (opcode == Opcodes.RETURN) {
                                                if (!labelPlaced) {
                                                    super.visitLabel(hubSkipLabel);
                                                    labelPlaced = true;
                                                }
                                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                                if (mcVersionNum >= 11600 && !ggeType[0].equals("java/lang/Object")) {
                                                    super.visitVarInsn(Opcodes.ALOAD, 1);
                                                } else {
                                                    super.visitInsn(Opcodes.ACONST_NULL);
                                                }
                                                super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, guiClass,
                                                    "trapgaint$renderModMenu", "(Ljava/lang/Object;)V", false);
                                            }
                                            super.visitInsn(opcode);
                                        }
                                    };
                                }
                            }
                            // Hideable vanilla elements (Hide Bossbar / Hide Sidebar mods, and the
                            // vanilla crosshair whenever the custom Crosshair mod is on): early-
                            // return from the element's render method when hidden.
                            if ((access & Opcodes.ACC_STATIC) == 0 && desc.startsWith("(L")
                                && desc.endsWith(")V") && !name.startsWith("lambda$")
                                && mcVersionNum >= 11600) {
                                String hideElem = null;
                                int semiH = desc.indexOf(';');
                                String p1h = semiH > 2 ? desc.substring(2, semiH) : "";
                                boolean guiParamH = p1h.contains("GuiGraphics") || p1h.contains("PoseStack");
                                if (!guiParamH) {
                                    String mgg = mc("net/minecraft/client/gui/GuiGraphics");
                                    String mps = mc("com/mojang/blaze3d/vertex/PoseStack");
                                    guiParamH = (mgg != null && p1h.equals(mgg))
                                        || (mps != null && p1h.equals(mps));
                                }
                                if (name.contains("BossOverlay")) hideElem = "bossbar";
                                else if (name.contains("ScoreboardSidebar")) hideElem = "scoreboard";
                                else if (name.contains("Crosshair")
                                    || (guiParamH && name.equals(mm("net/minecraft/client/gui/Gui", "renderCrosshair")))) {
                                    hideElem = "crosshair";
                                }
                                if (hideElem != null) {
                                    final String he = hideElem;
                                    if (vanillaHiddenEls[0] == null) vanillaHiddenEls[0] = he;
                                    else if (!vanillaHiddenEls[0].contains(he)) vanillaHiddenEls[0] += "," + he;
                                    debugLog("[TrapGaint] Vanilla-hide hook: Gui." + name + " -> " + he);
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        @Override
                                        public void visitCode() {
                                            super.visitCode();
                                            emitVanillaHiddenCheck(this, he);
                                        }
                                    };
                                }
                            }
                            // Vanilla HUD movement: wrap per-element render/extract methods with a
                            // reflective HudMods pose translate. Matches by real name (26.x named
                            // jars), mapped obf name, or the structural pre-scan (obf jars).
                            if ((access & Opcodes.ACC_STATIC) == 0 && desc.startsWith("(L")
                                && mcVersionNum >= 12000) {
                                int semi = desc.indexOf(';');
                                String p1 = semi > 2 ? desc.substring(2, semi) : "";
                                boolean gfxParam = p1.contains("GuiGraphics");
                                if (!gfxParam) {
                                    String mappedGG = mc("net/minecraft/client/gui/GuiGraphics");
                                    gfxParam = mappedGG != null && p1.equals(mappedGG);
                                }
                                String velem = null;
                                if (gfxParam) {
                                    String preKey = name + " " + desc;
                                    if (name.contains("HotbarAndDecorations") || name.contains("ItemHotbar")
                                        || name.equals("renderHotbar")
                                        || name.equals(mm("net/minecraft/client/gui/Gui", "renderHotbar"))
                                        || preHotbar.contains(preKey)) velem = "hotbar";
                                    else if (name.contains("PlayerHealth")
                                        || name.equals(mm("net/minecraft/client/gui/Gui", "renderPlayerHealth"))
                                        || preHealth.contains(preKey)) velem = "health";
                                    else if (name.contains("extractFood") || name.equals("renderFood")) velem = "food";
                                    else if (name.contains("ExperienceBar")) velem = "xp";
                                }
                                if (velem != null) {
                                    final String ve = velem;
                                    if (vanillaHooked[0] == null) vanillaHooked[0] = ve;
                                    else if (!vanillaHooked[0].contains(ve)) vanillaHooked[0] += "," + ve;
                                    debugLog("[TrapGaint] Vanilla-move hook: Gui." + name + " -> " + ve);
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        @Override
                                        public void visitCode() {
                                            super.visitCode();
                                            emitVanillaMoveCall(this, "vanillaPre", ve);
                                        }
                                        @Override
                                        public void visitInsn(int opcode) {
                                            if (opcode == Opcodes.RETURN) {
                                                emitVanillaMoveCall(this, "vanillaPost", ve);
                                            }
                                            super.visitInsn(opcode);
                                        }
                                    };
                                }
                            }
                            return mv;
                        }
                        @Override
                        public void visitEnd() {
                            if (injected[0] && ggeType[0] != null) {
                                String ft = mc("net/minecraft/client/gui/Font");
                                generateRegIconMethod(cv, guiClass, ggeType[0]);
                                generateRegFontTexMethod(cv, guiClass);
                                generateModMenuMethod(cv, guiClass, ggeType[0], ft, true);
                            }
                            super.visitEnd();
                        }
                    };
                    cr.accept(cv, 0);
                    if (injected[0]) {
                        if (vanillaHooked[0] != null) {
                            System.setProperty("trapgaint.vanillahud", vanillaHooked[0]);
                            debugLog("[TrapGaint] Vanilla-move elements: " + vanillaHooked[0]);
                        }
                        if (vanillaHiddenEls[0] != null) {
                            System.setProperty("trapgaint.vanillahide", vanillaHiddenEls[0]);
                            debugLog("[TrapGaint] Vanilla-hide elements: " + vanillaHiddenEls[0]);
                        }
                        byte[] result = cw.toByteArray();
                        if (originalMajor > 65) {
                            result[6] = (byte)((originalMajor >> 8) & 0xFF);
                            result[7] = (byte)(originalMajor & 0xFF);
                        }
                        debugLog("[TrapGaint] Gui mod menu injection complete");
                        return result;
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] Gui mod menu transform FAILED: " + e);
                    e.printStackTrace(System.err);
                }
                return null;
            }
        });

        // Raw ClassFileTransformer for MultiPackResourceManager — intercept font texture loading
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (className == null) return null;
                    if (!className.contains("MultiPackResourceManager")
                        && !isNamedClass(className, "net/minecraft/server/packs/resources/MultiPackResourceManager")) return null;
                    debugLog("[TrapGaint] Transforming MultiPackResourceManager: " + className);
                    byte[] patched = classfileBuffer.clone();
                    int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                    if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                    net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                    net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                        net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                        @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
                    };
                    final boolean[] transformed = {false};
                    final String mprClass = className;
                    net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                        @Override
                        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                            MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                            if (discoveryEnabled()) {
                                debugLog("[TrapGaint] MultiPack method: " + name + desc + " access=" + access);
                            }
                            // Hook getResource(ResourceLocation/Identifier) -> Optional<Resource>
                            boolean isGetResource = !name.equals("<init>") && desc.contains("Optional") &&
                                (desc.contains("Identifier") || desc.contains("ResourceLocation") ||
                                 desc.contains("L" + mc("net/minecraft/resources/Identifier") + ";") ||
                                 desc.contains("L" + mc("net/minecraft/resources/ResourceLocation") + ";"));
                            if (isGetResource) {
                                debugLog("[TrapGaint] Hooking MultiPack." + name + desc + " for font override");
                                transformed[0] = true;
                                return new MethodVisitor(Opcodes.ASM9, mv) {
                                    @Override
                                    public void visitCode() {
                                        super.visitCode();
                                        net.bytebuddy.jar.asm.Label skipOverride = new net.bytebuddy.jar.asm.Label();
                                        net.bytebuddy.jar.asm.Label tryCatchStart = new net.bytebuddy.jar.asm.Label();
                                        net.bytebuddy.jar.asm.Label tryCatchEnd = new net.bytebuddy.jar.asm.Label();
                                        net.bytebuddy.jar.asm.Label tryCatchHandler = new net.bytebuddy.jar.asm.Label();
                                        super.visitTryCatchBlock(tryCatchStart, tryCatchEnd, tryCatchHandler, "java/lang/Throwable");

                                        super.visitLabel(tryCatchStart);

                                        // Use toString() on Identifier (always works regardless of mappings)
                                        // then call tryFontOverride via system classloader reflection
                                        super.visitLdcInsn("org.trapgaint.client.agent.TrapGaintClientAgent");
                                        super.visitInsn(Opcodes.ICONST_1);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader",
                                            "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class",
                                            "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false);

                                        super.visitLdcInsn("tryFontOverride");
                                        super.visitInsn(Opcodes.ICONST_1);
                                        super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
                                        super.visitInsn(Opcodes.DUP);
                                        super.visitInsn(Opcodes.ICONST_0);
                                        super.visitLdcInsn(net.bytebuddy.jar.asm.Type.getType("Ljava/lang/String;"));
                                        super.visitInsn(Opcodes.AASTORE);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class",
                                            "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);

                                        super.visitInsn(Opcodes.ACONST_NULL);
                                        super.visitInsn(Opcodes.ICONST_1);
                                        super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                                        super.visitInsn(Opcodes.DUP);
                                        super.visitInsn(Opcodes.ICONST_0);
                                        // Use toString() instead of getPath() — works regardless of Fabric mappings
                                        super.visitVarInsn(Opcodes.ALOAD, 1);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object",
                                            "toString", "()Ljava/lang/String;", false);
                                        super.visitInsn(Opcodes.AASTORE);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method",
                                            "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);

                                        super.visitTypeInsn(Opcodes.CHECKCAST, "java/util/Optional");
                                        super.visitInsn(Opcodes.DUP);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/Optional", "isPresent",
                                            "()Z", false);
                                        super.visitJumpInsn(Opcodes.IFEQ, skipOverride);
                                        super.visitInsn(Opcodes.ARETURN);

                                        super.visitLabel(skipOverride);
                                        super.visitInsn(Opcodes.POP);
                                        super.visitLabel(tryCatchEnd);
                                        net.bytebuddy.jar.asm.Label afterCatch = new net.bytebuddy.jar.asm.Label();
                                        super.visitJumpInsn(Opcodes.GOTO, afterCatch);

                                        // Catch handler — log the error so we can debug
                                        super.visitLabel(tryCatchHandler);
                                        // Stack has Throwable; print it
                                        super.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
                                        super.visitInsn(Opcodes.SWAP);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object",
                                            "toString", "()Ljava/lang/String;", false);
                                        // Prepend tag
                                        super.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
                                        super.visitInsn(Opcodes.DUP);
                                        super.visitLdcInsn("[TrapGaint] getResource hook error: ");
                                        super.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder",
                                            "<init>", "(Ljava/lang/String;)V", false);
                                        super.visitInsn(Opcodes.SWAP);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder",
                                            "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder",
                                            "toString", "()Ljava/lang/String;", false);
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream",
                                            "println", "(Ljava/lang/String;)V", false);
                                        super.visitLabel(afterCatch);
                                    }
                                };
                            }
                            return mv;
                        }
                    };
                    cr.accept(cv, net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
                    if (transformed[0]) {
                        byte[] result = cw.toByteArray();
                        if (originalMajor > 65) {
                            result[6] = (byte)((originalMajor >> 8) & 0xFF);
                            result[7] = (byte)(originalMajor & 0xFF);
                        }
                        debugLog("[TrapGaint] MultiPackResourceManager font override injection complete");
                        return result;
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] MultiPackResourceManager transform FAILED: " + e);
                    e.printStackTrace(System.err);
                }
                return null;
            }
        });

        // Raw ClassFileTransformer for VanillaPackResources — legacy resource override
        // (1.14-1.18.2). MultiPackResourceManager only exists from 1.18.2 on; before
        // that, everything (LoadingOverlay's Mojang logo, fonts, title textures) reads
        // through VanillaPackResources.getResource(PackType, ResourceLocation) which
        // returns a raw InputStream. Hook every method with that exact shape and return
        // the override stream when one applies. On modern versions the same-named
        // methods return IoSupplier, so the shape never matches and this is a no-op.
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (className == null) return null;
                    boolean named = className.contains("VanillaPackResources")
                        || isNamedClass(className, "net/minecraft/server/packs/VanillaPackResources");
                    // 1.14/1.15 have no mapping entry for this class, so the test above can
                    // never match there and the bridge would be dead on those versions. The
                    // vanilla pack is still unmistakable: it is the one pack that reads the
                    // asset-root marker out of the jar. The scan is confined to that era, so
                    // every other version takes exactly the path it took before.
                    final boolean byMarker = !named
                        && mcVersionNum >= 11400 && mcVersionNum < 11600
                        && containsAscii(classfileBuffer, "Couldn't find .mcassetsroot");
                    if (!named && !byMarker) return null;
                    // Recognised by shape instead of by name: claim the nametag glyph only.
                    // The logo and font replacements are cut for the 1.16+ texture layouts
                    // (mojang.png is a different size and split on 1.14/1.15), so serving
                    // them off a structural match would repaint those screens wrong.
                    final boolean nametagOnly = byMarker;
                    String rlInternal = mc("net/minecraft/resources/ResourceLocation");
                    debugLog("[TrapGaint] Transforming VanillaPackResources: " + className
                        + (nametagOnly ? " (matched by asset-root marker, nametag resources only)" : ""));
                    byte[] patched = classfileBuffer.clone();
                    int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                    if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                    net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                    net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                        net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                        @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
                    };
                    final boolean[] transformed = {false};
                    net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                        @Override
                        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                            MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                            // getResource(PackType, ResourceLocation) — two shapes across eras:
                            //  1.16-1.18.2: returns a raw InputStream  (Labk;Lvk;)Ljava/io/InputStream;
                            //  1.19.4+    : returns an IoSupplier<InputStream>  (L..;L..;)L<iosupplier>;
                            // Both take exactly (SomeObject, ResourceLocation).
                            net.bytebuddy.jar.asm.Type[] argT =
                                net.bytebuddy.jar.asm.Type.getArgumentTypes(desc);
                            net.bytebuddy.jar.asm.Type retT =
                                net.bytebuddy.jar.asm.Type.getReturnType(desc);
                            boolean resourceListing = (access & Opcodes.ACC_STATIC) == 0
                                && !name.equals("<init>")
                                && retT.getSort() == net.bytebuddy.jar.asm.Type.VOID
                                && argT.length == 4
                                && argT[1].getDescriptor().equals("Ljava/lang/String;")
                                && argT[2].getDescriptor().equals("Ljava/lang/String;")
                                && argT[3].getSort() == net.bytebuddy.jar.asm.Type.OBJECT;
                            if (resourceListing) {
                                final String outputIface = argT[3].getInternalName();
                                debugLog("[TrapGaint] Hooking VanillaPackResources." + name + desc
                                    + " (resource listing " + outputIface + ")");
                                transformed[0] = true;
                                return new MethodVisitor(Opcodes.ASM9, mv) {
                                    @Override public void visitCode() {
                                        super.visitCode();
                                        super.visitVarInsn(Opcodes.ALOAD, 4);
                                        super.visitLdcInsn(outputIface);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "org/trapgaint/client/agent/TrapGaintClientAgent",
                                            "wrapResourceOutput",
                                            "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
                                        super.visitTypeInsn(Opcodes.CHECKCAST, outputIface);
                                        super.visitVarInsn(Opcodes.ASTORE, 4);
                                    }
                                };
                            }
                            // Arg 2 must be the resource-id class. Its NAME differs by era:
                            // obf versions map ResourceLocation via mc(); 26.x is unobfuscated
                            // but RENAMED the class to Identifier, so with empty mappings the
                            // mc() literal never matches — accept both named forms explicitly.
                            String rlDesc = argT.length == 2 ? argT[1].getDescriptor() : "";
                            boolean rlOk = ("L" + rlInternal + ";").equals(rlDesc)
                                || "Lnet/minecraft/resources/ResourceLocation;".equals(rlDesc)
                                || "Lnet/minecraft/resources/Identifier;".equals(rlDesc);
                            boolean shapeOk = (access & Opcodes.ACC_STATIC) == 0
                                && !name.equals("<init>")
                                && argT.length == 2
                                && desc.startsWith("(L")
                                && rlOk;
                            final boolean rawStream = shapeOk
                                && retT.getDescriptor().equals("Ljava/io/InputStream;");
                            // IoSupplier return: an object type that is NOT InputStream/Optional/List.
                            final boolean ioSupplier = shapeOk
                                && retT.getSort() == net.bytebuddy.jar.asm.Type.OBJECT
                                && !retT.getInternalName().equals("java/io/InputStream")
                                && !retT.getInternalName().equals("java/util/Optional")
                                && !retT.getInternalName().equals("java/util/List");
                            // hasResource(PackType, ResourceLocation) -> boolean, which only
                            // exists up to 1.19.2. There the resource manager asks it BEFORE
                            // getResource, so a path the vanilla jar does not carry is never
                            // fetched: the nametag glyph texture stayed missing and the font
                            // provider declaring it was dropped, however well getResource
                            // was hooked. Answering the query is what makes it reachable.
                            final boolean existsQuery = shapeOk
                                && retT.getSort() == net.bytebuddy.jar.asm.Type.BOOLEAN;
                            if (!rawStream && !ioSupplier && !existsQuery) return mv;
                            // The IoSupplier era starts at 1.19.3, long after the marker match
                            // is possible, so a structural match never has to serve this shape.
                            if (nametagOnly && ioSupplier) return mv;
                            final String iface = ioSupplier ? retT.getInternalName() : "";
                            debugLog("[TrapGaint] Hooking VanillaPackResources." + name + desc
                                + (rawStream ? " (raw InputStream)"
                                    : existsQuery ? " (existence query)"
                                    : " (IoSupplier " + iface + ")"));
                            transformed[0] = true;
                            return new MethodVisitor(Opcodes.ASM9, mv) {
                                @Override
                                public void visitCode() {
                                    super.visitCode();
                                    net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
                                    net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
                                    net.bytebuddy.jar.asm.Label handler = new net.bytebuddy.jar.asm.Label();
                                    net.bytebuddy.jar.asm.Label noOverride = new net.bytebuddy.jar.asm.Label();
                                    net.bytebuddy.jar.asm.Label after = new net.bytebuddy.jar.asm.Label();
                                    super.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
                                    super.visitLabel(tryStart);
                                    // The agent lives on the bootstrap classloader, so the game
                                    // class can link against it directly. arg 2 is the ResourceLocation.
                                    super.visitVarInsn(Opcodes.ALOAD, 2);
                                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object",
                                        "toString", "()Ljava/lang/String;", false);
                                    if (rawStream) {
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "org/trapgaint/client/agent/TrapGaintClientAgent",
                                            nametagOnly ? "tryNametagStreamOverride" : "tryStreamOverride",
                                            "(Ljava/lang/String;)Ljava/io/InputStream;", false);
                                        super.visitInsn(Opcodes.DUP);
                                        super.visitJumpInsn(Opcodes.IFNULL, noOverride);
                                        super.visitInsn(Opcodes.ARETURN);
                                    } else if (existsQuery) {
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "org/trapgaint/client/agent/TrapGaintClientAgent",
                                            nametagOnly ? "hasNametagOverride" : "hasStreamOverride",
                                            "(Ljava/lang/String;)Z", false);
                                        super.visitJumpInsn(Opcodes.IFEQ, noOverride);
                                        super.visitInsn(Opcodes.ICONST_1);
                                        super.visitInsn(Opcodes.IRETURN);
                                    } else {
                                        super.visitLdcInsn(iface);
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "org/trapgaint/client/agent/TrapGaintClientAgent",
                                            "tryIoSupplierOverride",
                                            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", false);
                                        super.visitInsn(Opcodes.DUP);
                                        super.visitJumpInsn(Opcodes.IFNULL, noOverride);
                                        super.visitTypeInsn(Opcodes.CHECKCAST, iface);
                                        super.visitInsn(Opcodes.ARETURN);
                                    }
                                    super.visitLabel(noOverride);
                                    // The two returning branches leave their candidate on the
                                    // stack for the null test; the boolean one consumes its own.
                                    if (!existsQuery) super.visitInsn(Opcodes.POP);
                                    super.visitLabel(tryEnd);
                                    super.visitJumpInsn(Opcodes.GOTO, after);
                                    super.visitLabel(handler);
                                    super.visitInsn(Opcodes.POP);
                                    super.visitLabel(after);
                                }
                            };
                        }
                    };
                    cr.accept(cv, net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
                    if (transformed[0]) {
                        byte[] result = cw.toByteArray();
                        if (originalMajor > 65) {
                            result[6] = (byte)((originalMajor >> 8) & 0xFF);
                            result[7] = (byte)(originalMajor & 0xFF);
                        }
                        debugLog("[TrapGaint] VanillaPackResources resource override injection complete");
                        return result;
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] VanillaPackResources transform FAILED: " + e);
                    e.printStackTrace(System.err);
                }
                return null;
            }
        });

        // Raw ClassFileTransformer for MouseHandler — block camera rotation when mod menu is open
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                try {
                    if (className == null) return null;
                    if (!(className.contains("MouseHandler") && className.contains("client"))
                        && !isNamedClass(className, "net/minecraft/client/MouseHandler")) return null;
                    debugLog("[TrapGaint] Transforming MouseHandler: " + className);
                    byte[] patched = classfileBuffer.clone();
                    int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
                    if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
                    net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
                    net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                        net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                        @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
                    };
                    final boolean[] transformed = {false};
                    net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                        @Override
                        public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                            MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                            if (discoveryEnabled()) {
                                debugLog("[TrapGaint] MouseHandler method: " + name + desc);
                            }
                            // Hook cursor position callback (JDD)V and mouse button callback (JIII)V
                            if (desc.equals("(JDD)V") || desc.equals("(JIII)V")) {
                                final boolean mouseButtonCallback = desc.equals("(JIII)V");
                                final int actionIdx = (access & Opcodes.ACC_STATIC) == 0 ? 4 : 3;
                                debugLog("[TrapGaint] Hooking MouseHandler." + name + desc
                                    + " static=" + ((access & Opcodes.ACC_STATIC) != 0));
                                transformed[0] = true;
                                return new MethodVisitor(Opcodes.ASM9, mv) {
                                    @Override
                                    public void visitCode() {
                                        super.visitCode();
                                        net.bytebuddy.jar.asm.Label skip = new net.bytebuddy.jar.asm.Label();
                                        super.visitLdcInsn("trapgaint.modmenu");
                                        super.visitLdcInsn("false");
                                        super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
                                            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
                                        super.visitLdcInsn("false");
                                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                                            "(Ljava/lang/Object;)Z", false);
                                        super.visitJumpInsn(Opcodes.IFNE, skip);
                                        // Keep releases flowing so a button held before the menu
                                        // opened cannot remain logically pressed after it closes.
                                        if (mouseButtonCallback) {
                                            super.visitVarInsn(Opcodes.ILOAD, actionIdx);
                                            super.visitJumpInsn(Opcodes.IFEQ, skip);
                                        }
                                        super.visitInsn(Opcodes.RETURN);
                                        super.visitLabel(skip);
                                    }
                                };
                            }
                            return mv;
                        }
                    };
                    cr.accept(cv, 0);
                    if (transformed[0]) {
                        byte[] result = cw.toByteArray();
                        if (originalMajor > 65) {
                            result[6] = (byte)((originalMajor >> 8) & 0xFF);
                            result[7] = (byte)(originalMajor & 0xFF);
                        }
                        debugLog("[TrapGaint] MouseHandler transform complete");
                        return result;
                    }
                } catch (Throwable e) {
                    debugLog("[TrapGaint] MouseHandler transform FAILED: " + e);
                }
                return null;
            }
        });

        // Second transformer: Advice-based hooks for draw methods to hide version text
        String obfTitleScreen = mc("net/minecraft/client/gui/screens/TitleScreen").replace('/', '.');
        new AgentBuilder.Default()
            .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
            .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
            .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
            .disableClassFormatChanges()
            .type(ElementMatchers.nameEndsWith("TitleScreen")
                .or(ElementMatchers.named("net.minecraft.class_442"))
                .or(ElementMatchers.named("net.minecraft.class_332"))
                .or(ElementMatchers.nameContains("GuiGraphics"))
                .or(ElementMatchers.nameContains("DrawContext"))
                .or(ElementMatchers.nameEndsWith("Font"))
                .or(ElementMatchers.nameEndsWith("FontRenderer"))
                .or(ElementMatchers.nameEndsWith("GuiMainMenu"))
                .or(ElementMatchers.named(obfTitleScreen)))
            .transform(new AgentBuilder.Transformer.ForAdvice()
                .advice(
                    ElementMatchers.named("method_25394").or(ElementMatchers.named("render")).or(ElementMatchers.named("extractRenderState"))
                        .or(ElementMatchers.named(mm("net/minecraft/client/gui/screens/TitleScreen", "render"))),
                    "org.trapgaint.client.agent.TrapGaintClientAgent$TitleScreenRenderAdvice"
                )
                .advice(
                    ElementMatchers.nameStartsWith("method_").or(ElementMatchers.nameStartsWith("draw")).or(ElementMatchers.nameStartsWith("m_")).or(ElementMatchers.named("text")),
                    "org.trapgaint.client.agent.TrapGaintClientAgent$DrawTextHideAdvice"
                )
                .advice(
                    ElementMatchers.nameStartsWith("method_").or(ElementMatchers.nameStartsWith("draw")).or(ElementMatchers.nameStartsWith("m_")).or(ElementMatchers.named("text")),
                    "org.trapgaint.client.agent.TrapGaintClientAgent$DrawTextHideAdviceFloat"
                )
            )
            .installOn(inst);

        // Third transformer: intercept glClearColor, memPut*, and splash overlay color method
        String obfLoadingOverlay = mc("net/minecraft/client/gui/screens/LoadingOverlay").replace('/', '.');
        new AgentBuilder.Default()
            .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
            .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
            .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
            .disableClassFormatChanges()
            .type(ElementMatchers.nameStartsWith("org.lwjgl.")
                .or(ElementMatchers.nameEndsWith("SplashOverlay"))
                .or(ElementMatchers.nameEndsWith("LoadingOverlay"))
                .or(ElementMatchers.nameContains("SplashOverlay"))
                .or(ElementMatchers.nameContains("LoadingOverlay"))
                .or(ElementMatchers.named("net.minecraft.class_425"))
                .or(ElementMatchers.named("net.minecraft.class_3363"))
                .or(ElementMatchers.named(obfLoadingOverlay)))
            .transform(new AgentBuilder.Transformer.ForAdvice()
                .advice(
                    ElementMatchers.named("glClearColor"),
                    "org.trapgaint.client.agent.TrapGaintClientAgent$GlClearColorAdvice"
                )
                .advice(
                    ElementMatchers.named("memPutByte").and(ElementMatchers.takesArguments(byte.class)),
                    "org.trapgaint.client.agent.TrapGaintClientAgent$MemPutByteAdvice"
                )
                .advice(
                    ElementMatchers.named("memPutInt").and(ElementMatchers.takesArguments(int.class)),
                    "org.trapgaint.client.agent.TrapGaintClientAgent$MemPutIntAdvice"
                )
                .advice(
                    ElementMatchers.named("method_35733")
                        .or(ElementMatchers.named("getBrandArgb"))
                        .or(ElementMatchers.named("m_232525_"))
                        .or(ElementMatchers.named(mm("net/minecraft/client/gui/screens/LoadingOverlay", "getBrandArgb"))),
                    "org.trapgaint.client.agent.TrapGaintClientAgent$SplashColorAdvice"
                )
            )
            .installOn(inst);

        // Raw ClassFileTransformer for LWJGL's GLFW. This is a RAW ASM transform (no
        // ByteBuddy Advice / no ClassFileLocator), so unlike the Advice-based GLFW
        // block below it installs reliably under -javaagent on the bootstrap loader.
        // Two patches:
        //  1) Borderless (all platforms, gated by -Dtrapgaint.borderless): prepend
        //     glfwWindowHint(GLFW_DECORATED, GLFW_FALSE) to glfwCreateWindow's Java
        //     body, so the OS title bar / frame is stripped. GLFW applies hints at
        //     creation time, so setting it at the top of the wrapper is correct.
        //  2) macOS only: neutralize glfwSetWindowIcon, which raises error 65548
        //     ("Regular windows do not have icons") that LWJGL turns into a crash.
        // org.lwjgl.glfw.GLFW is NEVER obfuscated, so name matching works on every
        // MC version (1.8 LWJGL2 lacks these methods, so it's simply skipped).
        final boolean borderless = !"false".equals(System.getProperty("trapgaint.borderless"));
        final boolean isMac = System.getProperty("os.name", "").toLowerCase().contains("mac");
        if (borderless || isMac) {
            inst.addTransformer(new ClassFileTransformer() {
                @Override
                public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                        ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                    if (className == null) return null;
                    if (!className.equals("org/lwjgl/glfw/GLFW")) return null;
                    try {
                        net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(classfileBuffer);
                        // COMPUTE_MAXS recomputes max stack/locals (needed because we
                        // prepend to glfwCreateWindow); it leaves StackMapTable frames
                        // untouched, which stays valid since we only add balanced,
                        // straight-line code at method entry (no new locals/branches).
                        net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                            net.bytebuddy.jar.asm.ClassWriter.COMPUTE_MAXS);
                        final boolean[] patchedAny = {false};
                        cr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                            @Override
                            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                                boolean isNative = (access & Opcodes.ACC_NATIVE) != 0;

                                // (1) glfwCreateWindow(...) — prepend the borderless hint.
                                if (borderless && name.equals("glfwCreateWindow") && !isNative) {
                                    patchedAny[0] = true;
                                    MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                                    return new MethodVisitor(Opcodes.ASM9, mv) {
                                        @Override
                                        public void visitCode() {
                                            super.visitCode();
                                            // glfwWindowHint(GLFW_DECORATED=0x00020005, GLFW_FALSE=0)
                                            super.visitLdcInsn(0x00020005);
                                            super.visitInsn(Opcodes.ICONST_0);
                                            super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                                "org/lwjgl/glfw/GLFW", "glfwWindowHint", "(II)V", false);
                                        }
                                    };
                                }

                                // (2) glfwSetWindowIcon(long, GLFWImage.Buffer) -> void:
                                // replace body with a single RETURN (macOS only).
                                if (isMac && name.equals("glfwSetWindowIcon")) {
                                    patchedAny[0] = true;
                                    MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                                    mv.visitCode();
                                    mv.visitInsn(Opcodes.RETURN);
                                    net.bytebuddy.jar.asm.Type[] argTypes =
                                        net.bytebuddy.jar.asm.Type.getArgumentTypes(descriptor);
                                    int locals = ((access & Opcodes.ACC_STATIC) == 0) ? 1 : 0;
                                    for (net.bytebuddy.jar.asm.Type t : argTypes) locals += t.getSize();
                                    mv.visitMaxs(0, locals);
                                    mv.visitEnd();
                                    return new MethodVisitor(Opcodes.ASM9) {};
                                }
                                return super.visitMethod(access, name, descriptor, signature, exceptions);
                            }
                        }, 0);
                        if (patchedAny[0]) {
                            debugLog("[TrapGaint] Patched GLFW (borderless=" + borderless + ", macIconFix=" + isMac + ")");
                            return cw.toByteArray();
                        }
                        return null;
                    } catch (Exception e) {
                        debugLog("[TrapGaint] Failed to patch GLFW: " + e.getMessage());
                        return null;
                    }
                }
            });
        }

        // NOTE: The former fourth/fifth ByteBuddy transformers (GLFW / LWJGL2 Display
        // advice) were removed: without a ClassFileLocator they never installed
        // ("Could not locate class file" on every version), and their functionality
        // is fully covered by the raw KeyboardHandler + GLFW transformers above.
    }

    private static void generateLoadFaceMethod(net.bytebuddy.jar.asm.ClassVisitor cv,
                                                String cubeMapClassName, String textureContentsOwner,
                                                String loadDescriptor) {
        // Parse parameter types from loadDescriptor for CHECKCAST in fallback
        String param1Type = null, param2Type = null;
        if (loadDescriptor != null) {
            int p1Start = loadDescriptor.indexOf('L') + 1;
            int p1End = loadDescriptor.indexOf(';');
            param1Type = loadDescriptor.substring(p1Start, p1End);
            int p2Start = loadDescriptor.indexOf('L', p1End) + 1;
            int p2End = loadDescriptor.indexOf(';', p2Start);
            param2Type = loadDescriptor.substring(p2Start, p2End);
            debugLog("[TrapGaint] Load descriptor: " + loadDescriptor + " param1=" + param1Type + " param2=" + param2Type);
        }

        MethodVisitor mv = cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$loadFace",
            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
            null,
            new String[]{"java/lang/Exception"});
        mv.visitCode();

        net.bytebuddy.jar.asm.Label fallback = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label catchStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label catchHandler = new net.bytebuddy.jar.asm.Label();

        mv.visitTryCatchBlock(catchStart, fallback, catchHandler, "java/lang/Throwable");
        mv.visitLabel(catchStart);

        // String locStr = String.valueOf(identifier)
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf",
            "(Ljava/lang/Object;)Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 2);

        // if (!locStr.contains("panorama")) goto fallback
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitLdcInsn("panorama");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "contains",
            "(Ljava/lang/CharSequence;)Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, fallback);

        // Extract filename from identifier string
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitLdcInsn("panorama");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "lastIndexOf",
            "(Ljava/lang/String;)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 3);

        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "substring",
            "(I)Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 4);

        // Trim filename to end at ".png"
        net.bytebuddy.jar.asm.Label afterTrim = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitLdcInsn(".png");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "contains",
            "(Ljava/lang/CharSequence;)Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, afterTrim);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitLdcInsn(".png");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "indexOf",
            "(Ljava/lang/String;)I", false);
        mv.visitInsn(Opcodes.ICONST_4);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "substring",
            "(II)Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 4);
        mv.visitLabel(afterTrim);

        // Build file path: System.getProperty("trapgaint.panorama.dir") + File.separator + filename
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "()V", false);
        mv.visitLdcInsn("trapgaint.panorama.dir");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitLdcInsn("/");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitVarInsn(Opcodes.ALOAD, 4); // filename (e.g., "panorama_1.png")
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 5); // filePath

        // Check panorama dir is set
        mv.visitLdcInsn("trapgaint.panorama.dir");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitJumpInsn(Opcodes.IFNULL, fallback);

        // Check file exists: new File(filePath).exists()
        mv.visitTypeInsn(Opcodes.NEW, "java/io/File");
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 5);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/File", "exists",
            "()Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, fallback);

        // InputStream is = new FileInputStream(filePath)
        mv.visitTypeInsn(Opcodes.NEW, "java/io/FileInputStream");
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 5);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/FileInputStream", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ASTORE, 6); // is (FileInputStream)

        // Debug: print resource path
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("[TrapGaint] Loading panorama from file: ");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 5);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println",
            "(Ljava/lang/String;)V", false);

        // DIRECT CALL (no reflection): NativeImage image = NativeImage.read(is)
        mv.visitVarInsn(Opcodes.ALOAD, 6);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/NativeImage"),
            mm("com/mojang/blaze3d/platform/NativeImage", "read"),
            md("(Ljava/io/InputStream;)Lcom/mojang/blaze3d/platform/NativeImage;"), false);
        mv.visitVarInsn(Opcodes.ASTORE, 7);

        // Debug: print image dimensions
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("[TrapGaint] NativeImage loaded: ");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 7);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/Object;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println",
            "(Ljava/lang/String;)V", false);

        // DIRECT CALL: new TextureContents(image, null)
        mv.visitTypeInsn(Opcodes.NEW, textureContentsOwner);
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 7);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, textureContentsOwner, "<init>",
            md("(Lcom/mojang/blaze3d/platform/NativeImage;Lnet/minecraft/client/resources/metadata/texture/TextureMetadataSection;)V"),
            false);
        mv.visitInsn(Opcodes.ARETURN);

        // Fallback: direct call to TextureContents.load(manager, identifier)
        mv.visitLabel(fallback);
        final String fParam1 = param1Type, fParam2 = param2Type;
        final String fLoadDesc = loadDescriptor;
        generateFallbackCall(mv, textureContentsOwner, fParam1, fParam2, fLoadDesc);

        // Exception handler - log and fallback
        mv.visitLabel(catchHandler);
        mv.visitVarInsn(Opcodes.ASTORE, 8);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitLdcInsn("[TrapGaint] Error in trapgaint$loadFace, falling back");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 8);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Throwable", "printStackTrace",
            "(Ljava/io/PrintStream;)V", false);
        generateFallbackCall(mv, textureContentsOwner, fParam1, fParam2, fLoadDesc);

        mv.visitMaxs(10, 10);
        mv.visitEnd();
    }

    /**
     * Compute the local-variable slot of the ResourceLocation argument in a
     * SimpleTexture/TextureContents face-load method. These methods have the shape
     * (ResourceManager, ResourceLocation) — i.e. exactly two object reference params,
     * the 2nd being the ResourceLocation. We return the slot of that 2nd object param,
     * accounting for the implicit 'this' slot on non-static methods and the width of
     * preceding primitive params. Returns -1 if the descriptor doesn't have at least
     * two object params (so we skip the method).
     */
    private static int resourceLocationSlot(int access, String descriptor) {
        boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
        int slot = isStatic ? 0 : 1;
        int objParamsSeen = 0;
        int secondObjSlot = -1;
        int i = descriptor.indexOf('(') + 1;
        int end = descriptor.indexOf(')');
        while (i < end) {
            char c = descriptor.charAt(i);
            int width = 1;
            boolean isObject = false;
            if (c == 'L') {
                isObject = true;
                i = descriptor.indexOf(';', i) + 1;
            } else if (c == '[') {
                isObject = true;
                while (descriptor.charAt(i) == '[') i++;
                if (descriptor.charAt(i) == 'L') i = descriptor.indexOf(';', i) + 1;
                else i++;
            } else if (c == 'J' || c == 'D') {
                width = 2;
                i++;
            } else {
                i++;
            }
            if (isObject) {
                objParamsSeen++;
                if (objParamsSeen == 2) { secondObjSlot = slot; }
            }
            slot += width;
        }
        return objParamsSeen >= 2 ? secondObjSlot : -1;
    }

    /**
     * Panorama face swap for MC 1.14.4-1.21 (older API than 26.x's CubeMapTexture/TextureContents path).
     *
     * Called from inside the (obfuscated) SimpleTexture / TextureContents image-load method, immediately
     * before the vanilla {@code NativeImage.read(InputStream)} decode. We receive the original InputStream
     * plus the ResourceLocation being loaded. If the location names a panorama face and we have a custom
     * PNG for it, we return a FileInputStream over the custom file; otherwise we return the original stream
     * untouched. Stack-neutral at the call site (InputStream in, InputStream out) and fail-open: any error
     * returns the original stream so the vanilla title screen never breaks.
     */
    public static java.io.InputStream pickFaceStream(java.io.InputStream original, Object loc) {
        try {
            if (loc == null) return original;
            String s = loc.toString();
            if (s == null || s.indexOf("panorama") < 0) return original;

            // Extract "panorama_N.png" (or "panorama_N") from the location string.
            int idx = s.lastIndexOf("panorama");
            String name = s.substring(idx);
            int dot = name.indexOf(".png");
            if (dot >= 0) name = name.substring(0, dot + 4);
            else {
                // No extension in the RL (path-only id like ".../panorama_0"); append .png
                // Trim any trailing non-filename chars just in case.
                int end = name.length();
                while (end > 0 && !Character.isDigit(name.charAt(end - 1))) end--;
                name = name.substring(0, end) + ".png";
            }
            if (!name.matches("panorama_[0-5]\\.png")) return original;

            String dir = System.getProperty("trapgaint.panorama.dir");
            if (dir == null) return original;
            java.io.File f = new java.io.File(dir, name);
            if (!f.exists()) return original;

            // Swap to the custom file; close the original stream we are replacing.
            try { if (original != null) original.close(); } catch (Throwable ignored) {}
            debugLog("[TrapGaint] pickFaceStream: serving custom " + name + " for " + s);
            return new java.io.FileInputStream(f);
        } catch (Throwable t) {
            debugLog("[TrapGaint] pickFaceStream error, using vanilla: " + t);
            return original;
        }
    }

    private static void generateFallbackCall(MethodVisitor mv, String textureContentsOwner,
                                              String param1Type, String param2Type, String loadDescriptor) {
        if (param1Type != null && param2Type != null && loadDescriptor != null) {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitTypeInsn(Opcodes.CHECKCAST, param1Type);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitTypeInsn(Opcodes.CHECKCAST, param2Type);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, textureContentsOwner, "load",
                loadDescriptor, false);
            mv.visitInsn(Opcodes.ARETURN);
        } else {
            mv.visitTypeInsn(Opcodes.NEW, "java/lang/RuntimeException");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn("No load descriptor captured");
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/RuntimeException", "<init>",
                "(Ljava/lang/String;)V", false);
            mv.visitInsn(Opcodes.ATHROW);
        }
    }

    /** Emits: try { if (HudMods.vanillaHidden(elem)) return; } catch (Throwable) {} —
     *  the early-return guard that hides a vanilla element when its mod is on. */
    private static void emitVanillaHiddenCheck(MethodVisitor mv, String elem) {
        net.bytebuddy.jar.asm.Label t = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label te = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label cat = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label cont = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(t, te, cat, "java/lang/Throwable");
        mv.visitLabel(t);
        mv.visitLdcInsn("org.trapgaint.client.agent.HudMods");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader",
            "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class",
            "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false);
        mv.visitLdcInsn("vanillaHidden");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLdcInsn(net.bytebuddy.jar.asm.Type.getType("Ljava/lang/String;"));
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class",
            "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLdcInsn(elem);
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method",
            "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Boolean");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean",
            "booleanValue", "()Z", false);
        mv.visitLabel(te);
        mv.visitJumpInsn(Opcodes.IFEQ, cont);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitLabel(cat);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(cont);
    }

    /** Emits: try { HudMods.<method>(elem, arg1); } catch (Throwable ignored) {} —
     *  the reflective vanilla-HUD pose shift around an element's render method. */
    private static void emitVanillaMoveCall(MethodVisitor mv, String method, String elem) {
        net.bytebuddy.jar.asm.Label t = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label te = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label cat = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label after = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(t, te, cat, "java/lang/Throwable");
        mv.visitLabel(t);
        mv.visitLdcInsn("org.trapgaint.client.agent.HudMods");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader",
            "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class",
            "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false);
        mv.visitLdcInsn(method);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLdcInsn(net.bytebuddy.jar.asm.Type.getType("Ljava/lang/String;"));
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitLdcInsn(net.bytebuddy.jar.asm.Type.getType("Ljava/lang/Object;"));
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class",
            "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLdcInsn(elem);
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method",
            "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(te);
        mv.visitJumpInsn(Opcodes.GOTO, after);
        mv.visitLabel(cat);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(after);
    }

    private static void generateRegIconMethod(net.bytebuddy.jar.asm.ClassVisitor cv,
            String guiClass, String ggeType) {
        MethodVisitor mv = cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$regIcon", "(Ljava/lang/Object;ILjava/lang/String;)V", null, null);
        mv.visitCode();

        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label catchHandler = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label done = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, "java/lang/Throwable");

        mv.visitLabel(tryStart);

        // String dir = System.getProperty("trapgaint.icons.dir")
        mv.visitLdcInsn("trapgaint.icons.dir");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 3);
        mv.visitVarInsn(Opcodes.ALOAD, 3);
        mv.visitJumpInsn(Opcodes.IFNULL, done);

        // String filePath = dir + "/" + iconName + ".png"
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitLdcInsn("/");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitLdcInsn(".png");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 4);

        if (mcVersionNum >= 11400) {
            // 1.14+: NativeImage img = NativeImage.read(new FileInputStream(filePath))
            mv.visitTypeInsn(Opcodes.NEW, "java/io/FileInputStream");
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/FileInputStream", "<init>",
                "(Ljava/lang/String;)V", false);
            mv.visitVarInsn(Opcodes.ASTORE, 5);
            mv.visitVarInsn(Opcodes.ALOAD, 5);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/NativeImage"),
                mm("com/mojang/blaze3d/platform/NativeImage", "read"),
                md("(Ljava/io/InputStream;)Lcom/mojang/blaze3d/platform/NativeImage;"), false);
            mv.visitVarInsn(Opcodes.ASTORE, 6);
            mv.visitVarInsn(Opcodes.ALOAD, 5);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/FileInputStream", "close", "()V", false);

            // int w = img.getWidth(), h = img.getHeight()
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/platform/NativeImage"),
                mm("com/mojang/blaze3d/platform/NativeImage", "getWidth"),
                "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/platform/NativeImage"),
                mm("com/mojang/blaze3d/platform/NativeImage", "getHeight"),
                "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 8);
        } else {
            // 1.8-1.13: BufferedImage img = ImageIO.read(new File(filePath))
            mv.visitTypeInsn(Opcodes.NEW, "java/io/File");
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "javax/imageio/ImageIO", "read",
                "(Ljava/io/File;)Ljava/awt/image/BufferedImage;", false);
            mv.visitVarInsn(Opcodes.ASTORE, 6);

            // int w = img.getWidth(), h = img.getHeight()
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/awt/image/BufferedImage", "getWidth", "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/awt/image/BufferedImage", "getHeight", "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 8);
        }
        if (mcVersionNum >= 12100) {
            // 1.21+: DynamicTexture dt = new DynamicTexture(iconName, w, h, false)
            mv.visitTypeInsn(Opcodes.NEW, mc("net/minecraft/client/renderer/texture/DynamicTexture"));
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            mv.visitVarInsn(Opcodes.ILOAD, 8);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"), "<init>",
                "(Ljava/lang/String;IIZ)V", false);
        } else if (mcVersionNum >= 11400) {
            // 1.14-1.20: DynamicTexture dt = new DynamicTexture(nativeImage)
            mv.visitTypeInsn(Opcodes.NEW, mc("net/minecraft/client/renderer/texture/DynamicTexture"));
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 6); // NativeImage
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"), "<init>",
                md("(Lcom/mojang/blaze3d/platform/NativeImage;)V"), false);
        } else {
            // 1.8-1.13: DynamicTexture dt = new DynamicTexture(BufferedImage)
            // Read file as BufferedImage instead of NativeImage
            mv.visitTypeInsn(Opcodes.NEW, mc("net/minecraft/client/renderer/texture/DynamicTexture"));
            mv.visitInsn(Opcodes.DUP);
            mv.visitTypeInsn(Opcodes.NEW, "java/io/File");
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 4); // filePath
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "javax/imageio/ImageIO", "read",
                "(Ljava/io/File;)Ljava/awt/image/BufferedImage;", false);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"), "<init>",
                "(Ljava/awt/image/BufferedImage;)V", false);
        }
        mv.visitVarInsn(Opcodes.ASTORE, 9);

        if (mcVersionNum >= 12100) {
            // 1.21+: dt.setPixels(img); dt.upload()
            mv.visitVarInsn(Opcodes.ALOAD, 9);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"),
                mm("net/minecraft/client/renderer/texture/DynamicTexture", "setPixels"),
                md("(Lcom/mojang/blaze3d/platform/NativeImage;)V"), false);
            mv.visitVarInsn(Opcodes.ALOAD, 9);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"),
                mm("net/minecraft/client/renderer/texture/DynamicTexture", "upload"),
                "()V", false);
        } else if (mcVersionNum >= 11400) {
            // 1.14-1.20: upload() only — NativeImage was passed to constructor
            mv.visitVarInsn(Opcodes.ALOAD, 9);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"),
                mm("net/minecraft/client/renderer/texture/DynamicTexture", "upload"),
                "()V", false);
        }
        // 1.8-1.13: BufferedImage constructor handles everything

        // Identifier/ResourceLocation id = create("trapgaint:" + iconName)
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("trapgaint:");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        emitResourceLocationCreate(mv);
        mv.visitVarInsn(Opcodes.ASTORE, 10);

        // textureManager.register(id, dt)
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.CHECKCAST, mc("net/minecraft/client/renderer/texture/TextureManager"));
        mv.visitVarInsn(Opcodes.ALOAD, 10);
        mv.visitVarInsn(Opcodes.ALOAD, 9);
        if (mcVersionNum >= 11500) {
            // 1.15+: register(ResourceLocation, AbstractTexture) returns void
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/TextureManager"),
                mm("net/minecraft/client/renderer/texture/TextureManager", "register"),
                md("(Lnet/minecraft/resources/Identifier;Lnet/minecraft/client/renderer/texture/AbstractTexture;)V"), false);
        } else if (mcVersionNum >= 11400) {
            // 1.14.x: register(ResourceLocation, TextureObject) returns boolean — POP result
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/TextureManager"),
                mm("net/minecraft/client/renderer/texture/TextureManager", "register"),
                "(L" + mc("net/minecraft/resources/ResourceLocation") + ";L"
                    + mc("net/minecraft/client/renderer/texture/TextureObject") + ";)Z", false);
            mv.visitInsn(Opcodes.POP);
        } else {
            // 1.8-1.13: TextureManager uses loadTexture or registerTexture
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/TextureManager"),
                mm("net/minecraft/client/renderer/texture/TextureManager", "register"),
                md("(Lnet/minecraft/resources/ResourceLocation;Lnet/minecraft/client/renderer/texture/AbstractTexture;)V"), false);
        }

        // System.setProperty("trapgaint.icon." + idx, id.toString())
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("trapgaint.icon.");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(I)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ALOAD, 10);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/resources/Identifier"), "toString",
            "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);

        // Store texture size for blit
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("trapgaint.icon.");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(I)Ljava/lang/StringBuilder;", false);
        mv.visitLdcInsn(".size");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ILOAD, 7);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf",
            "(I)Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);

        // Debug log
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("[TrapGaint] Registered icon ");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitLdcInsn(" ");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitVarInsn(Opcodes.ILOAD, 7);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(I)Ljava/lang/StringBuilder;", false);
        mv.visitLdcInsn("x");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitVarInsn(Opcodes.ILOAD, 8);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(I)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println",
            "(Ljava/lang/String;)V", false);

        // Filtering pass, emitted last so a failure here can never stop the
        // registration above: the logo cannot always be sized to match the draw
        // exactly, and GL_NEAREST turns any mismatch into dropped texel rows.
        mv.visitVarInsn(Opcodes.ALOAD, 9);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
            "org/trapgaint/client/agent/TrapGaintClientAgent", "smoothIcon",
            "(Ljava/lang/Object;I)V", false);

        mv.visitLabel(tryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, done);

        mv.visitLabel(catchHandler);
        mv.visitVarInsn(Opcodes.ASTORE, 11);
        mv.visitVarInsn(Opcodes.ALOAD, 11);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Throwable", "printStackTrace",
            "(Ljava/io/PrintStream;)V", false);

        mv.visitLabel(done);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(10, 12);
        mv.visitEnd();
    }

    // Generates: public static void trapgaint$regFontTex(Object texMgr, String fileName, String mcPath)
    // Reads font PNG from icons dir, creates DynamicTexture, registers at the given MC identifier path
    private static void generateRegFontTexMethod(net.bytebuddy.jar.asm.ClassVisitor cv,
            String guiClass) {
        MethodVisitor mv = cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$regFontTex", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V", null, null);
        mv.visitCode();

        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label catchHandler = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label done = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, "java/lang/Throwable");

        mv.visitLabel(tryStart);

        // String dir = System.getProperty("trapgaint.icons.dir")
        mv.visitLdcInsn("trapgaint.icons.dir");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 3);
        mv.visitVarInsn(Opcodes.ALOAD, 3);
        mv.visitJumpInsn(Opcodes.IFNULL, done);

        // String filePath = dir + "/" + fileName + ".png"
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitLdcInsn("/");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitVarInsn(Opcodes.ALOAD, 1); // fileName
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitLdcInsn(".png");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 4);

        if (mcVersionNum >= 11400) {
            // 1.14+: NativeImage img = NativeImage.read(new FileInputStream(filePath))
            mv.visitTypeInsn(Opcodes.NEW, "java/io/FileInputStream");
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/FileInputStream", "<init>",
                "(Ljava/lang/String;)V", false);
            mv.visitVarInsn(Opcodes.ASTORE, 5);
            mv.visitVarInsn(Opcodes.ALOAD, 5);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/NativeImage"),
                mm("com/mojang/blaze3d/platform/NativeImage", "read"),
                md("(Ljava/io/InputStream;)Lcom/mojang/blaze3d/platform/NativeImage;"), false);
            mv.visitVarInsn(Opcodes.ASTORE, 6);
            mv.visitVarInsn(Opcodes.ALOAD, 5);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/FileInputStream", "close", "()V", false);

            // int w = img.getWidth(), h = img.getHeight()
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/platform/NativeImage"),
                mm("com/mojang/blaze3d/platform/NativeImage", "getWidth"),
                "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/platform/NativeImage"),
                mm("com/mojang/blaze3d/platform/NativeImage", "getHeight"),
                "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 8);
        } else {
            // 1.8-1.13: BufferedImage img = ImageIO.read(new File(filePath))
            mv.visitTypeInsn(Opcodes.NEW, "java/io/File");
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/io/File", "<init>", "(Ljava/lang/String;)V", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "javax/imageio/ImageIO", "read",
                "(Ljava/io/File;)Ljava/awt/image/BufferedImage;", false);
            mv.visitVarInsn(Opcodes.ASTORE, 6);

            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/awt/image/BufferedImage", "getWidth", "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/awt/image/BufferedImage", "getHeight", "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 8);
        }

        // DynamicTexture creation — version-branched
        if (mcVersionNum >= 12100) {
            mv.visitTypeInsn(Opcodes.NEW, mc("net/minecraft/client/renderer/texture/DynamicTexture"));
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            mv.visitVarInsn(Opcodes.ILOAD, 8);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"), "<init>",
                "(Ljava/lang/String;IIZ)V", false);
        } else if (mcVersionNum >= 11400) {
            mv.visitTypeInsn(Opcodes.NEW, mc("net/minecraft/client/renderer/texture/DynamicTexture"));
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"), "<init>",
                md("(Lcom/mojang/blaze3d/platform/NativeImage;)V"), false);
        } else {
            mv.visitTypeInsn(Opcodes.NEW, mc("net/minecraft/client/renderer/texture/DynamicTexture"));
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"), "<init>",
                "(Ljava/awt/image/BufferedImage;)V", false);
        }
        mv.visitVarInsn(Opcodes.ASTORE, 9);

        if (mcVersionNum >= 12100) {
            mv.visitVarInsn(Opcodes.ALOAD, 9);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"),
                mm("net/minecraft/client/renderer/texture/DynamicTexture", "setPixels"),
                md("(Lcom/mojang/blaze3d/platform/NativeImage;)V"), false);
            mv.visitVarInsn(Opcodes.ALOAD, 9);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"),
                mm("net/minecraft/client/renderer/texture/DynamicTexture", "upload"),
                "()V", false);
        } else if (mcVersionNum >= 11400) {
            mv.visitVarInsn(Opcodes.ALOAD, 9);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/DynamicTexture"),
                mm("net/minecraft/client/renderer/texture/DynamicTexture", "upload"),
                "()V", false);
        }

        // Identifier/ResourceLocation id = create(mcPath)
        mv.visitVarInsn(Opcodes.ALOAD, 2); // mcPath
        emitResourceLocationCreate(mv);
        mv.visitVarInsn(Opcodes.ASTORE, 10);

        // textureManager.register(id, dt)
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.CHECKCAST, mc("net/minecraft/client/renderer/texture/TextureManager"));
        mv.visitVarInsn(Opcodes.ALOAD, 10);
        mv.visitVarInsn(Opcodes.ALOAD, 9);
        if (mcVersionNum >= 11400) {
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/TextureManager"),
                mm("net/minecraft/client/renderer/texture/TextureManager", "register"),
                md("(Lnet/minecraft/resources/Identifier;Lnet/minecraft/client/renderer/texture/AbstractTexture;)V"), false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/TextureManager"),
                mm("net/minecraft/client/renderer/texture/TextureManager", "register"),
                md("(Lnet/minecraft/resources/ResourceLocation;Lnet/minecraft/client/renderer/texture/AbstractTexture;)V"), false);
        }

        // Debug log
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("[TrapGaint] Registered font texture: ");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println",
            "(Ljava/lang/String;)V", false);

        mv.visitLabel(tryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, done);

        mv.visitLabel(catchHandler);
        mv.visitVarInsn(Opcodes.ASTORE, 11);
        mv.visitVarInsn(Opcodes.ALOAD, 11);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Throwable", "printStackTrace",
            "(Ljava/io/PrintStream;)V", false);

        mv.visitLabel(done);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(10, 12);
        mv.visitEnd();
    }

    private static void pushOffset(MethodVisitor mv, int baseSlot, int offset) {
        mv.visitVarInsn(Opcodes.ILOAD, baseSlot);
        if (offset != 0) {
            if (offset >= -128 && offset <= 127) mv.visitIntInsn(Opcodes.BIPUSH, offset);
            else mv.visitIntInsn(Opcodes.SIPUSH, offset);
            mv.visitInsn(Opcodes.IADD);
        }
    }

    /** Pushes a blit's width/height operand: the value of a local when slot >= 0, the
     *  compile-time constant otherwise. The hub's icons are all fixed sizes, but the
     *  title logo is cut to fit whatever room the buttons leave, so its size is only
     *  known per frame. */
    private static void pushDim(MethodVisitor mv, int slot, int constant) {
        if (slot >= 0) {
            mv.visitVarInsn(Opcodes.ILOAD, slot);
            return;
        }
        if (constant >= -128 && constant <= 127) mv.visitIntInsn(Opcodes.BIPUSH, constant);
        else mv.visitIntInsn(Opcodes.SIPUSH, constant);
    }

    private static void emitFill(MethodVisitor mv, String ggeType,
            int x1, int y1, int x2, int y2, int color) {
        if (mcVersionNum >= 12000) {
            // 1.20+: gg.fill(x1, y1, x2, y2, color) — INVOKEVIRTUAL
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            pushOffset(mv, 6, x1);
            pushOffset(mv, 7, y1);
            pushOffset(mv, 6, x2);
            pushOffset(mv, 7, y2);
            mv.visitLdcInsn(color);
            String name = mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "fill") : "fill";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ggeType, name, "(IIIII)V", false);
        } else if (mcVersionNum >= 11600) {
            // 1.16-1.19: GuiComponent.fill(poseStack, x1, y1, x2, y2, color) — INVOKESTATIC
            mv.visitVarInsn(Opcodes.ALOAD, 2); // poseStack
            pushOffset(mv, 6, x1);
            pushOffset(mv, 7, y1);
            pushOffset(mv, 6, x2);
            pushOffset(mv, 7, y2);
            mv.visitLdcInsn(color);
            String guiComp = mc("net/minecraft/client/gui/GuiComponent");
            String name = mm("net/minecraft/client/gui/GuiComponent", "fill");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, guiComp, name,
                "(L" + ggeType + ";IIIII)V", false);
        } else if (mcVersionNum >= 11400) {
            // 1.14-1.15: AbstractGui.fill(x1, y1, x2, y2, color) — INVOKESTATIC, no pose stack
            pushOffset(mv, 6, x1);
            pushOffset(mv, 7, y1);
            pushOffset(mv, 6, x2);
            pushOffset(mv, 7, y2);
            mv.visitLdcInsn(color);
            String guiComp = mc("net/minecraft/client/gui/GuiComponent");
            String name = mm("net/minecraft/client/gui/GuiComponent", "fill");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, guiComp, name, "(IIIII)V", false);
        } else {
            // 1.8-1.13: Gui.drawRect(x1, y1, x2, y2, color) — INVOKESTATIC
            pushOffset(mv, 6, x1);
            pushOffset(mv, 7, y1);
            pushOffset(mv, 6, x2);
            pushOffset(mv, 7, y2);
            mv.visitLdcInsn(color);
            String gui = mc("net/minecraft/client/gui/Gui");
            String name = mm("net/minecraft/client/gui/Gui", "drawRect");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, gui, name, "(IIIII)V", false);
        }
    }

    private static void emitText(MethodVisitor mv, String ggeType, String fontType,
            String text, int x, int y, int color) {
        if (mcVersionNum >= 12000) {
            // 1.20+: gg.drawString(font, text, x, y, color) — INVOKEVIRTUAL
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ALOAD, 3);
            mv.visitLdcInsn(text);
            pushOffset(mv, 6, x);
            pushOffset(mv, 7, y);
            mv.visitLdcInsn(color);
            // Discriminate by mappingsLoaded, NOT vanillaMode: on unobfuscated 26.x
            // runtimes vanillaMode is still true but no mappings load, so mm() returns
            // the literal "drawString" — which does not exist on GuiGraphicsExtractor
            // (26.x renamed it to text/centeredText) -> NoSuchMethodError, menu labels
            // crash every frame. Obfuscated runtimes (mappings loaded) use the obf name.
            String name = mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "drawString") : "text";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ggeType, name,
                "(L" + fontType + ";Ljava/lang/String;III)V", false);
        } else if (mcVersionNum >= 11600) {
            // 1.16-1.19: font.draw(poseStack, text, x, y, color) — INVOKEVIRTUAL on Font, returns int
            mv.visitVarInsn(Opcodes.ALOAD, 3); // font
            mv.visitVarInsn(Opcodes.ALOAD, 2); // poseStack
            mv.visitLdcInsn(text);
            pushOffset(mv, 6, x);
            mv.visitInsn(Opcodes.I2F);
            pushOffset(mv, 7, y);
            mv.visitInsn(Opcodes.I2F);
            mv.visitLdcInsn(color);
            String name = mm("net/minecraft/client/gui/Font", "draw");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, fontType, name,
                "(L" + ggeType + ";Ljava/lang/String;FFI)I", false);
            mv.visitInsn(Opcodes.POP); // discard return value
        } else if (mcVersionNum >= 11400) {
            // 1.14-1.15: font.drawString(text, x, y, color) — INVOKEVIRTUAL on Font
            mv.visitVarInsn(Opcodes.ALOAD, 3); // font
            mv.visitLdcInsn(text);
            pushOffset(mv, 6, x);
            pushOffset(mv, 7, y);
            mv.visitLdcInsn(color);
            String name = mm("net/minecraft/client/gui/Font", "drawShadow");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, fontType, name,
                "(Ljava/lang/String;FFI)I", false);
            mv.visitInsn(Opcodes.POP);
        } else {
            // 1.8-1.13: fontRenderer.drawStringWithShadow(text, x, y, color)
            mv.visitVarInsn(Opcodes.ALOAD, 3); // fontRenderer
            mv.visitLdcInsn(text);
            pushOffset(mv, 6, x);
            mv.visitInsn(Opcodes.I2F);
            pushOffset(mv, 7, y);
            mv.visitInsn(Opcodes.I2F);
            mv.visitLdcInsn(color);
            String name = mm("net/minecraft/client/gui/FontRenderer", "drawStringWithShadow");
            if (name.equals("drawStringWithShadow")) name = mm("net/minecraft/client/gui/Font", "drawShadow");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, fontType, name,
                "(Ljava/lang/String;FFI)I", false);
            mv.visitInsn(Opcodes.POP);
        }
    }

    private static void emitCenteredText(MethodVisitor mv, String ggeType, String fontType,
            String text, int centerX, int y, int color) {
        if (mcVersionNum >= 12000) {
            // 1.20+: gg.drawCenteredString(font, text, centerX, y, color)
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ALOAD, 3);
            mv.visitLdcInsn(text);
            pushOffset(mv, 6, centerX);
            pushOffset(mv, 7, y);
            mv.visitLdcInsn(color);
            // Same mappingsLoaded discriminator as emitText: 26.x unobfuscated runtimes
            // renamed drawCenteredString -> centeredText (this exact call was the
            // NoSuchMethodError in the 26.1.2 production log).
            String name = mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "drawCenteredString") : "centeredText";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ggeType, name,
                "(L" + fontType + ";Ljava/lang/String;III)V", false);
        } else if (mcVersionNum >= 11600) {
            // 1.16-1.19: GuiComponent.drawCenteredString(poseStack, font, text, centerX, y, color)
            mv.visitVarInsn(Opcodes.ALOAD, 2); // poseStack
            mv.visitVarInsn(Opcodes.ALOAD, 3); // font
            mv.visitLdcInsn(text);
            pushOffset(mv, 6, centerX);
            pushOffset(mv, 7, y);
            mv.visitLdcInsn(color);
            String guiComp = mc("net/minecraft/client/gui/GuiComponent");
            String name = mm("net/minecraft/client/gui/GuiComponent", "drawCenteredString");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, guiComp, name,
                "(L" + ggeType + ";L" + fontType + ";Ljava/lang/String;III)V", false);
        } else if (mcVersionNum >= 11400) {
            // 1.14-1.15: drawCenteredString is an INSTANCE method on GuiComponent here
            // (it only became static in 1.16). To stay independent of that and of the
            // class hierarchy, compute the centered x manually and draw via Font.drawShadow:
            //   font.drawShadow(text, centerX - font.width(text)/2.0f, y, color)
            String widthName = mm("net/minecraft/client/gui/Font", "width");
            String shadowName = mm("net/minecraft/client/gui/Font", "drawShadow");
            mv.visitVarInsn(Opcodes.ALOAD, 3); // font (objectref for drawShadow)
            mv.visitLdcInsn(text);             // arg1: text
            // arg2: x = centerX - font.width(text)/2.0f
            pushOffset(mv, 6, centerX);
            mv.visitInsn(Opcodes.I2F);
            mv.visitVarInsn(Opcodes.ALOAD, 3); // font
            mv.visitLdcInsn(text);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, fontType, widthName,
                "(Ljava/lang/String;)I", false);
            mv.visitInsn(Opcodes.I2F);
            mv.visitInsn(Opcodes.FCONST_2);
            mv.visitInsn(Opcodes.FDIV);
            mv.visitInsn(Opcodes.FSUB);
            // arg3: y
            pushOffset(mv, 7, y);
            mv.visitInsn(Opcodes.I2F);
            // arg4: color
            mv.visitLdcInsn(color);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, fontType, shadowName,
                "(Ljava/lang/String;FFI)I", false);
            mv.visitInsn(Opcodes.POP);
        } else {
            // 1.8-1.13: Gui.drawCenteredString(fontRenderer, text, centerX, y, color) — INVOKESTATIC
            mv.visitVarInsn(Opcodes.ALOAD, 3); // fontRenderer
            mv.visitLdcInsn(text);
            pushOffset(mv, 6, centerX);
            pushOffset(mv, 7, y);
            mv.visitLdcInsn(color);
            String gui = mc("net/minecraft/client/gui/Gui");
            String name = mm("net/minecraft/client/gui/Gui", "drawCenteredString");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, gui, name,
                "(L" + fontType + ";Ljava/lang/String;III)V", false);
        }
    }

    private static void emitIcon(MethodVisitor mv, String ggeType,
            String iconPath, int x, int y, int w, int h) {
        if (mcVersionNum >= 12000) {
            // 1.20+: gg.blit(Identifier, x, y, w, h, u, v, uw, vh) — INVOKEVIRTUAL
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitLdcInsn(iconPath);
            emitResourceLocationCreate(mv);
            pushOffset(mv, 6, x);
            pushOffset(mv, 7, y);
            pushDim(mv, -1, w);
            pushDim(mv, -1, h);
            mv.visitInsn(Opcodes.FCONST_0);
            mv.visitInsn(Opcodes.FCONST_0);
            mv.visitInsn(Opcodes.FCONST_1);
            mv.visitInsn(Opcodes.FCONST_1);
            String blitName = mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "blit") : "blit";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ggeType, blitName,
                md("(Lnet/minecraft/resources/Identifier;IIIIFFFF)V"), false);
        } else {
            // 1.8-1.19: bind texture then blit statically (simplified — skip for now, icons only work 1.20+)
            // For pre-1.20, icon rendering is a no-op to avoid crashes
        }
    }

    private static volatile java.util.function.Function GUI_TEXTURED_FUNCTION;

    /** Resolves the GUI_TEXTURED Function used by GuiGraphics in 1.21.2-1.21.5.
     *  Mojang changed this parameter to RenderPipeline in 1.21.6. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static java.util.function.Function guiTexturedFunction(Object guiGraphics, Object id) {
        java.util.function.Function cached = GUI_TEXTURED_FUNCTION;
        if (cached != null) return cached;
        if (guiGraphics == null || id == null) return null;
        try {
            Class<?> renderType = null;
            for (java.lang.reflect.Method method : guiGraphics.getClass().getMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length != 10 || params[0] != java.util.function.Function.class
                        || !params[1].isInstance(id)) continue;
                java.lang.reflect.Type generic = method.getGenericParameterTypes()[0];
                if (generic instanceof java.lang.reflect.ParameterizedType) {
                    java.lang.reflect.Type[] typeArgs =
                        ((java.lang.reflect.ParameterizedType) generic).getActualTypeArguments();
                    if (typeArgs.length == 2 && typeArgs[1] instanceof Class) {
                        renderType = (Class<?>) typeArgs[1];
                        break;
                    }
                }
            }
            if (renderType == null) return null;
            for (java.lang.reflect.Field field : renderType.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())
                        || !java.util.function.Function.class.isAssignableFrom(field.getType())) continue;
                field.setAccessible(true);
                Object value = field.get(null);
                if (!(value instanceof java.util.function.Function)) continue;
                Object rendered;
                try {
                    rendered = ((java.util.function.Function) value).apply(id);
                } catch (Throwable ignored) {
                    continue;
                }
                String description = String.valueOf(rendered).toLowerCase(java.util.Locale.ROOT);
                if (description.contains("gui_textured") || description.contains("gui textured")) {
                    GUI_TEXTURED_FUNCTION = (java.util.function.Function) value;
                    debugLog("[TrapGaint] Resolved 1.21.2-1.21.5 GUI textured function: "
                        + renderType.getName() + "." + field.getName());
                    return GUI_TEXTURED_FUNCTION;
                }
            }
        } catch (Throwable t) {
            debugLog("[TrapGaint] GUI textured function resolution failed: " + t);
        }
        return null;
    }

    private static void emitIconFromProperty(MethodVisitor mv, String ggeType,
            String propName, int x, int y, int w, int h) {
        emitIconFromProperty(mv, ggeType, propName, x, y, w, h, -1, -1);
    }

    /** Blits the PNG named by a system property. x/y always come from locals 6/7 plus
     *  the constant offset given here; w/h are constants unless wSlot/hSlot name a
     *  local holding the size (the title logo, which is re-cut per window size). */
    private static void emitIconFromProperty(MethodVisitor mv, String ggeType,
            String propName, int x, int y, int w, int h, int wSlot, int hSlot) {
        net.bytebuddy.jar.asm.Label skipIcon = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label skipFunctionIcon = new net.bytebuddy.jar.asm.Label();
        mv.visitLdcInsn(propName);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.DUP);
        mv.visitJumpInsn(Opcodes.IFNULL, skipIcon);
        mv.visitVarInsn(Opcodes.ASTORE, 10);

        if (mcVersionNum >= 12106) {
            // 1.21.6+: blit(RenderPipeline, Identifier, x, y, uOffset, vOffset, w, h, texW, texH)
            mv.visitVarInsn(Opcodes.ALOAD, 2); // GGE
            mv.visitFieldInsn(Opcodes.GETSTATIC, mc("net/minecraft/client/renderer/RenderPipelines"),
                mf("net/minecraft/client/renderer/RenderPipelines", "GUI_TEXTURED"),
                "Lcom/mojang/blaze3d/pipeline/RenderPipeline;");
            mv.visitVarInsn(Opcodes.ALOAD, 10);
            emitResourceLocationCreate(mv);
            pushOffset(mv, 6, x);
            pushOffset(mv, 7, y);
            mv.visitInsn(Opcodes.FCONST_0);
            mv.visitInsn(Opcodes.FCONST_0);
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            String blitName2 = mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "blit") : "blit";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ggeType, blitName2,
                md("(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIFFIIII)V"), false);
        } else if (mcVersionNum >= 12102) {
            // 1.21.2-1.21.5: blit(Function<Identifier, RenderType>, Identifier, ...)
            // The RenderType class and guiTextured method are obfuscated per release;
            // resolve Minecraft's own Function from the live generic method signature.
            mv.visitVarInsn(Opcodes.ALOAD, 10);
            emitResourceLocationCreate(mv);
            mv.visitVarInsn(Opcodes.ASTORE, 12);
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ALOAD, 12);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/trapgaint/client/agent/TrapGaintClientAgent",
                "guiTexturedFunction",
                "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/function/Function;", false);
            mv.visitVarInsn(Opcodes.ASTORE, 13);
            mv.visitVarInsn(Opcodes.ALOAD, 13);
            mv.visitJumpInsn(Opcodes.IFNULL, skipFunctionIcon);
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ALOAD, 13);
            mv.visitVarInsn(Opcodes.ALOAD, 12);
            pushOffset(mv, 6, x);
            pushOffset(mv, 7, y);
            mv.visitInsn(Opcodes.FCONST_0);
            mv.visitInsn(Opcodes.FCONST_0);
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            String blitName2 = mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "blit") : "blit";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ggeType, blitName2,
                md("(Ljava/util/function/Function;Lnet/minecraft/resources/Identifier;IIFFIIII)V"), false);
        } else if (mcVersionNum >= 12000) {
            // 1.20-1.21.1: gg.blit(Identifier, x, y, u, v, w, h, texW, texH)
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ALOAD, 10);
            emitResourceLocationCreate(mv);
            pushOffset(mv, 6, x);
            pushOffset(mv, 7, y);
            mv.visitInsn(Opcodes.FCONST_0);
            mv.visitInsn(Opcodes.FCONST_0);
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            String blitName = mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "blit") : "blit";
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ggeType, blitName,
                md("(Lnet/minecraft/resources/Identifier;IIFFIIII)V"), false);
        } else if (mcVersionNum >= 11700) {
            // 1.17-1.19: RenderSystem.setShaderTexture(0, id) then GuiComponent.blit(pose, x, y, u, v, w, h, texW, texH)
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ALOAD, 10);
            emitResourceLocationCreate(mv);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/systems/RenderSystem"),
                mm("com/mojang/blaze3d/systems/RenderSystem", "setShaderTexture"),
                md("(ILnet/minecraft/resources/ResourceLocation;)V"), false);
            mv.visitVarInsn(Opcodes.ALOAD, 2); // poseStack
            pushOffset(mv, 6, x);
            pushOffset(mv, 7, y);
            mv.visitInsn(Opcodes.FCONST_0); // u (float)
            mv.visitInsn(Opcodes.FCONST_0); // v (float)
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            pushDim(mv, wSlot, w);
            pushDim(mv, hSlot, h);
            String guiComp = mc("net/minecraft/client/gui/GuiComponent");
            String name = mm("net/minecraft/client/gui/GuiComponent", "blit");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, guiComp, name,
                "(L" + ggeType + ";IIFFIIII)V", false);
        } else {
            // 1.8-1.16: mc.getTextureManager().bindTexture(id) then Gui.drawModalRect...
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/client/Minecraft"),
                mm("net/minecraft/client/Minecraft", "getInstance"),
                md("()Lnet/minecraft/client/Minecraft;"), false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/Minecraft"),
                mm("net/minecraft/client/Minecraft", "getTextureManager"),
                md("()Lnet/minecraft/client/renderer/texture/TextureManager;"), false);
            mv.visitVarInsn(Opcodes.ALOAD, 10);
            emitResourceLocationCreate(mv);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/renderer/texture/TextureManager"),
                mcVersionNum >= 11400
                    ? mm("net/minecraft/client/renderer/texture/TextureManager", "bind")
                    : mm("net/minecraft/client/renderer/texture/TextureManager", "bindTexture"),
                md("(Lnet/minecraft/resources/ResourceLocation;)V"), false);
            if (mcVersionNum >= 11600) {
                // 1.16: AbstractGui.blit(matrixStack, x, y, u, v, w, h, texW, texH)
                mv.visitVarInsn(Opcodes.ALOAD, 2); // matrixStack
                pushOffset(mv, 6, x);
                pushOffset(mv, 7, y);
                mv.visitInsn(Opcodes.FCONST_0); // u (float)
                mv.visitInsn(Opcodes.FCONST_0); // v (float)
                pushDim(mv, wSlot, w);
                pushDim(mv, hSlot, h);
                pushDim(mv, wSlot, w);
                pushDim(mv, hSlot, h);
                String guiComp = mc("net/minecraft/client/gui/GuiComponent");
                String name = mm("net/minecraft/client/gui/GuiComponent", "blit");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, guiComp, name,
                    "(L" + ggeType + ";IIFFIIII)V", false);
            } else if (mcVersionNum >= 11400) {
                // 1.14-1.15: GuiComponent.blit(x, y, u, v, w, h, texW, texH) — no PoseStack
                // Enable alpha blending with the standard func so the PNG's transparent
                // areas show through instead of rendering as a black box behind the logo.
                if (mcVersionNum >= 11500) {
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/mojang/blaze3d/systems/RenderSystem",
                        "enableBlend", "()V", false);
                    mv.visitIntInsn(Opcodes.SIPUSH, 770); // GL_SRC_ALPHA
                    mv.visitIntInsn(Opcodes.SIPUSH, 771); // GL_ONE_MINUS_SRC_ALPHA
                    mv.visitInsn(Opcodes.ICONST_1);       // GL_ONE
                    mv.visitIntInsn(Opcodes.SIPUSH, 771); // GL_ONE_MINUS_SRC_ALPHA
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/mojang/blaze3d/systems/RenderSystem",
                        "blendFuncSeparate", "(IIII)V", false);
                } else {
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/GlStateManager"),
                        "enableBlend", "()V", false);
                    mv.visitIntInsn(Opcodes.SIPUSH, 770);
                    mv.visitIntInsn(Opcodes.SIPUSH, 771);
                    mv.visitInsn(Opcodes.ICONST_1);
                    mv.visitIntInsn(Opcodes.SIPUSH, 771);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/GlStateManager"),
                        "blendFuncSeparate", "(IIII)V", false);
                }
                // Reset GL color to white first; the dark fill() calls leave the current
                // color non-white, and blit here multiplies the texture by it → black icon.
                mv.visitInsn(Opcodes.FCONST_1);
                mv.visitInsn(Opcodes.FCONST_1);
                mv.visitInsn(Opcodes.FCONST_1);
                mv.visitInsn(Opcodes.FCONST_1);
                if (mcVersionNum >= 11500) {
                    // 1.15: RenderSystem.color4f(1,1,1,1)
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/mojang/blaze3d/systems/RenderSystem",
                        "color4f", "(FFFF)V", false);
                } else {
                    // 1.14: GlStateManager.color4f(1,1,1,1)
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/GlStateManager"),
                        "color4f", "(FFFF)V", false);
                }
                pushOffset(mv, 6, x);
                pushOffset(mv, 7, y);
                mv.visitInsn(Opcodes.FCONST_0); // u
                mv.visitInsn(Opcodes.FCONST_0); // v
                pushDim(mv, wSlot, w);
                pushDim(mv, hSlot, h);
                pushDim(mv, wSlot, w);
                pushDim(mv, hSlot, h);
                String guiComp2 = mc("net/minecraft/client/gui/GuiComponent");
                String name2 = mm("net/minecraft/client/gui/GuiComponent", "blit");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, guiComp2, name2, "(IIFFIIII)V", false);
            } else {
                // 1.8-1.13: Gui.drawModalRectWithCustomSizedTexture(x, y, u, v, w, h, texW, texH)
                pushOffset(mv, 6, x);
                pushOffset(mv, 7, y);
                mv.visitInsn(Opcodes.FCONST_0); // u
                mv.visitInsn(Opcodes.FCONST_0); // v
                pushDim(mv, wSlot, w);
                pushDim(mv, hSlot, h);
                pushDim(mv, wSlot, w);
                mv.visitInsn(Opcodes.I2F);
                pushDim(mv, hSlot, h);
                mv.visitInsn(Opcodes.I2F);
                String gui = mc("net/minecraft/client/gui/Gui");
                String drawName = mm("net/minecraft/client/gui/Gui", "drawModalRectWithCustomSizedTexture");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, gui, drawName, "(IIFFIIFF)V", false);
            }
        }

        net.bytebuddy.jar.asm.Label afterIcon = new net.bytebuddy.jar.asm.Label();
        mv.visitJumpInsn(Opcodes.GOTO, afterIcon);
        mv.visitLabel(skipFunctionIcon);
        mv.visitJumpInsn(Opcodes.GOTO, afterIcon);
        mv.visitLabel(skipIcon);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(afterIcon);
    }

    private static void emitResourceLocationCreate(MethodVisitor mv) {
        if (mcVersionNum >= 12100) {
            // 1.21+: Identifier.parse(string) — static method
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/resources/Identifier"),
                mm("net/minecraft/resources/Identifier", "parse"),
                md("(Ljava/lang/String;)Lnet/minecraft/resources/Identifier;"), false);
        } else {
            // 1.8-1.20: new ResourceLocation(string) — constructor
            String rlClass = mc("net/minecraft/resources/ResourceLocation");
            mv.visitTypeInsn(Opcodes.NEW, rlClass);
            mv.visitInsn(Opcodes.DUP_X1);
            mv.visitInsn(Opcodes.SWAP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, rlClass, "<init>", "(Ljava/lang/String;)V", false);
        }
    }

    private static void emitCard(MethodVisitor mv, String ggeType, String fontType,
            String modName, String iconName, int cardIdx, boolean defaultEnabled,
            int cx, int cy, int cw, int ch, int iconW, int iconH) {
        // Card border outline (subtle white)
        emitFill(mv, ggeType, cx, cy, cx + cw, cy + 1, 0x22FFFFFF);
        emitFill(mv, ggeType, cx, cy + ch - 1, cx + cw, cy + ch, 0x22FFFFFF);
        emitFill(mv, ggeType, cx, cy + 1, cx + 1, cy + ch - 1, 0x22FFFFFF);
        emitFill(mv, ggeType, cx + cw - 1, cy + 1, cx + cw, cy + ch - 1, 0x22FFFFFF);
        // Card background (transparent glass with slight blur tint)
        emitFill(mv, ggeType, cx + 1, cy + 1, cx + cw - 1, cy + ch - 1, 0x40000000);
        // Mod name at top (centered)
        emitCenteredText(mv, ggeType, fontType, modName, cx + cw / 2, cy + 6, 0xFFFFFFFF);
        // Icon (centered in middle area)
        if (iconName != null) {
            int iconX = cx + (cw - iconW) / 2;
            int iconY = cy + 20 + (ch - 50 - iconH) / 2;
            String iconProp = "trapgaint.icon." + cardIdx;
            emitIconFromProperty(mv, ggeType, iconProp, iconX, iconY, iconW, iconH);
        }
        // Enabled/Disabled toggle at bottom
        mv.visitLdcInsn("trapgaint.mod." + cardIdx);
        mv.visitLdcInsn(defaultEnabled ? "true" : "false");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitLdcInsn("true");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
            "(Ljava/lang/Object;)Z", false);
        mv.visitVarInsn(Opcodes.ISTORE, 10);
        int by1 = cy + ch - 20, by2 = cy + ch - 4;
        net.bytebuddy.jar.asm.Label dis = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label end = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ILOAD, 10);
        mv.visitJumpInsn(Opcodes.IFEQ, dis);
        emitFill(mv, ggeType, cx + 3, by1, cx + cw - 3, by2, 0xDD27AE60);
        emitCenteredText(mv, ggeType, fontType, "ENABLED", cx + cw / 2, by1 + 3, 0xFFFFFFFF);
        mv.visitJumpInsn(Opcodes.GOTO, end);
        mv.visitLabel(dis);
        emitFill(mv, ggeType, cx + 3, by1, cx + cw - 3, by2, 0xDDE74C3C);
        emitCenteredText(mv, ggeType, fontType, "DISABLED", cx + cw / 2, by1 + 3, 0xFFFFFFFF);
        mv.visitLabel(end);
    }

    /** Emit `HudMods.<method>(arg1)` reflectively through the system class loader
     *  (HudMods lives on the app class path, the game does not), wrapped in its own
     *  catch-all: a HudMods failure must never take down a vanilla render. */
    private static void emitHudModsCall(MethodVisitor mv, String method) {
        net.bytebuddy.jar.asm.Label hudTry = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label hudTryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label hudCatch = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label afterHud = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(hudTry, hudTryEnd, hudCatch, "java/lang/Throwable");
        mv.visitLabel(hudTry);
        mv.visitLdcInsn("org.trapgaint.client.agent.HudMods");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader",
            "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class",
            "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", false);
        mv.visitLdcInsn(method);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLdcInsn(net.bytebuddy.jar.asm.Type.getType("Ljava/lang/Object;"));
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class",
            "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitInsn(Opcodes.AASTORE);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Method",
            "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(hudTryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, afterHud);
        mv.visitLabel(hudCatch);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(afterHud);
    }

    /** Published by screenTransform when the base Screen of a wrapperless era
     *  (1.17-1.18) was bracketed: the class every direct subclass extends, and
     *  the render override to bracket in each of them. The JVM always loads a
     *  superclass first, so these are set before any subclass can reach
     *  darkOverrideTransform. */
    static volatile String darkOverrideOwner;
    static volatile String darkOverrideName;
    static volatile String darkOverrideDesc;

    /** 1.17-1.18 only: bracket a direct Screen subclass's render override, so
     *  what it paints before super.render() - for a container screen the whole
     *  panel texture - is tinted too. The hook methods are inherited from the
     *  base. Nesting with the base bracket is harmless: enter sets the same
     *  multiplier twice, and the inner exit only costs the labels and the
     *  tooltip, drawn after super.render(), their tint. */
    static byte[] darkOverrideTransform(String className, byte[] classfileBuffer) {
        try {
            final String base = darkOverrideOwner;
            if (base == null || className == null || className.equals(base)) return null;
            final net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(classfileBuffer);
            if (!base.equals(cr.getSuperName())) return null;
            final String owner = className;
            final boolean[] bracketed = {false};
            net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
            };
            net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                    MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                    if ((access & Opcodes.ACC_STATIC) != 0 || (access & Opcodes.ACC_ABSTRACT) != 0
                        || !name.equals(darkOverrideName) || !desc.equals(darkOverrideDesc)) return mv;
                    bracketed[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner,
                                "trapgaint$darkEnter", "(Ljava/lang/Object;)V", false);
                        }
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner,
                                    "trapgaint$darkExit", "(Ljava/lang/Object;)V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
            };
            cr.accept(cv, 0);
            if (!bracketed[0]) return null;
            debugLog("[TrapGaint] Dark theme bracket added to " + className + "." + darkOverrideName);
            return cw.toByteArray();
        } catch (Throwable e) {
            debugLog("[TrapGaint] Dark theme override bracket FAILED: " + e);
        }
        return null;
    }

    /** The Screen half of the mod menu and the Dark Theme: injects the mod
     *  menu overlay hook into the Screen base (and the title screen), and
     *  brackets the per-frame screen render entry with trapgaint$darkEnter/
     *  darkExit so the drawing-layer multiplier is only on while vanilla
     *  paints a screen. Every other class is offered to darkOverrideTransform.
     *  Returns null - the transformer contract for "left alone" - on any
     *  failure. Package-private so the offline test can hand it a real class
     *  from a real jar. */
    static byte[] screenTransform(String className, byte[] classfileBuffer) {
        try {
            if (className == null) return null;
            boolean isScreenBase = (className.endsWith("/Screen") && className.contains("gui/screen"))
                || isNamedClass(className, "net/minecraft/client/gui/screens/Screen");
            boolean isTitleScreen = (className.contains("TitleScreen") && className.contains("gui/screen"))
                || isNamedClass(className, "net/minecraft/client/gui/screens/TitleScreen");
            if (!isScreenBase && !isTitleScreen) return darkOverrideTransform(className, classfileBuffer);
            final boolean isBase = isScreenBase;
            debugLog("[TrapGaint] Transforming " + (isBase ? "Screen" : "TitleScreen") + " for mod menu: " + className);
            byte[] patched = classfileBuffer.clone();
            int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
            if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
            net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);
            net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
            };
            final String screenClass = className;
            final String[] ggeType = {null};
            final String[] fontFieldType = {null};
            final boolean[] injected = {false};
            final boolean[] veiled = {false};
            // The title logo is a third hook, on Screen.render: TitleScreen overrides
            // the background pass the mod menu hooks without calling super on 1.20+,
            // so that one never fires there, while render() reaches super on every era.
            final boolean[] titled = {false};
            final String[] titleGg = {null};
            // The dark bracket goes on the outermost per-frame screen entry.
            // Since 1.19.3 that is not render() but a wrapper the game
            // renderer calls - renderWithTooltip, and in 26.x
            // extractRenderStateWithTooltipAndSubtitles - which no container
            // screen overrides. render() they DO override, and the panel
            // texture is drawn there before super.render(), where a bracket
            // on the base method cannot see it. The wrapper is found by
            // shape: the one render-shaped method of this class that calls
            // render on it. 1.17-1.18 have no wrapper, so render itself is
            // bracketed here and every direct subclass override gets a
            // bracket of its own as it loads (darkOverrideTransform).
            final String obfScreenRender = mm("net/minecraft/client/gui/screens/Screen", "render");
            final String[] darkName = {null}, darkDesc = {null};
            if (isBase && mcVersionNum >= 11600) {
                final String[] renderName = {null}, renderDesc = {null};
                cr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int access, final String name, final String desc, String sig, String[] exc) {
                        if ((access & Opcodes.ACC_STATIC) != 0
                            || !desc.startsWith("(L") || !desc.endsWith("IIF)V")) return null;
                        boolean isRender = name.equals("render") || name.equals(obfScreenRender)
                            || name.equals("extractRenderState");
                        if (isRender) {
                            renderName[0] = name;
                            renderDesc[0] = desc;
                            return null;
                        }
                        if (darkName[0] != null) return null;
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitMethodInsn(int op, String owner, String n, String d, boolean itf) {
                                if (op == Opcodes.INVOKEVIRTUAL && owner.equals(screenClass) && d.equals(desc)
                                    && (n.equals("render") || n.equals(obfScreenRender)
                                        || n.equals("extractRenderState"))) {
                                    darkName[0] = name;
                                    darkDesc[0] = desc;
                                }
                            }
                        };
                    }
                }, net.bytebuddy.jar.asm.ClassReader.SKIP_DEBUG | net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
                if (darkName[0] == null && renderName[0] != null) {
                    darkName[0] = renderName[0];
                    darkDesc[0] = renderDesc[0];
                    darkOverrideName = renderName[0];
                    darkOverrideDesc = renderDesc[0];
                    darkOverrideOwner = screenClass;
                }
            }
            net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public net.bytebuddy.jar.asm.FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                    if (name.equals("font") && desc.startsWith("L") && desc.endsWith(";")) {
                        fontFieldType[0] = desc.substring(1, desc.length() - 1);
                    }
                    return super.visitField(access, name, desc, sig, value);
                }
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exc) {
                    MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                    if ((access & Opcodes.ACC_STATIC) != 0) return mv;
                    // The Dark Theme brackets the per-frame entry the
                    // pre-scan above picked: the multiplier patched into
                    // the drawing layer goes on before vanilla paints a
                    // screen and off again after, so nothing drawn outside
                    // a screen is ever tinted. That is NOT where the mod
                    // menu goes on 1.20+, which is the background pass,
                    // before any widget is drawn - hence a hook of its
                    // own. Both may still land on the same method
                    // (1.16-1.18), so the two are tracked separately and
                    // emitted in draw order.
                    boolean veilHere = false;
                    if (!veiled[0] && isBase
                        && name.equals(darkName[0]) && desc.equals(darkDesc[0])) {
                        veilHere = true;
                        veiled[0] = true;
                        debugLog("[TrapGaint] Hooking Screen." + name + desc + " for the dark theme");
                    }
                    boolean menuHere = false;
                    if (!injected[0]) {
                        boolean matched = false;
                        if (mcVersionNum >= 12000) {
                            // 1.20+: match renderBackground/extractBackground with GuiGraphics param
                            String obfRenderBg = mm("net/minecraft/client/gui/screens/Screen", "renderBackground");
                            if ((name.equals("extractBackground") || name.equals("renderBackground") || name.equals(obfRenderBg)) &&
                                desc.endsWith("IIF)V") &&
                                (desc.contains("GuiGraphicsExtractor") || desc.contains("GuiGraphics")
                                 || desc.contains("L" + mc("net/minecraft/client/gui/GuiGraphics") + ";"))) {
                                int lIdx = desc.indexOf('L');
                                int semiIdx = desc.indexOf(';');
                                if (lIdx >= 0 && semiIdx > lIdx) {
                                    ggeType[0] = desc.substring(lIdx + 1, semiIdx);
                                    matched = true;
                                }
                            }
                        } else if (mcVersionNum >= 11700) {
                            // 1.17-1.19: match render(PoseStack, int, int, float)
                            String obfRender = mm("net/minecraft/client/gui/screens/Screen", "render");
                            if ((name.equals("render") || name.equals(obfRender)) && desc.endsWith("IIF)V") && desc.startsWith("(L")) {
                                int lIdx = desc.indexOf('L');
                                int semiIdx = desc.indexOf(';');
                                if (lIdx >= 0 && semiIdx > lIdx) {
                                    ggeType[0] = desc.substring(lIdx + 1, semiIdx);
                                    matched = true;
                                }
                            }
                        } else if (mcVersionNum >= 11400) {
                            // 1.14-1.16: match render with possible MatrixStack param or just (IIF)V
                            String obfRender = mm("net/minecraft/client/gui/screens/Screen", "render");
                            if ((name.equals("render") || name.equals(obfRender)) && desc.endsWith("IIF)V")) {
                                if (desc.startsWith("(L")) {
                                    int lIdx = desc.indexOf('L');
                                    int semiIdx = desc.indexOf(';');
                                    if (lIdx >= 0 && semiIdx > lIdx) {
                                        ggeType[0] = desc.substring(lIdx + 1, semiIdx);
                                    }
                                } else {
                                    ggeType[0] = "java/lang/Object";
                                }
                                matched = true;
                            }
                        } else {
                            // 1.8-1.13: match drawScreen or obfuscated render with (IIF)V
                            String obfRender = mm("net/minecraft/client/gui/screens/Screen", "render");
                            String obfDrawScreen = mm("net/minecraft/client/gui/GuiScreen", "drawScreen");
                            if ((name.equals("drawScreen") || name.equals("render") || name.equals(obfRender) || name.equals(obfDrawScreen)) &&
                                desc.equals("(IIF)V")) {
                                ggeType[0] = "java/lang/Object";
                                matched = true;
                            }
                        }
                        if (matched) {
                            injected[0] = true;
                            menuHere = true;
                            debugLog("[TrapGaint] Hooking Screen." + name + " gg=" + ggeType[0]);
                        }
                    }
                    // The title logo draws at the end of render(), where the panorama
                    // and the buttons are already down and the vanilla logo has been
                    // suppressed. Pre-1.20 that is the same method the mod menu hooks;
                    // from 1.20 it is a different one, so it is matched separately.
                    boolean titleHere = false;
                    if (!titled[0] && isBase) {
                        String obfRender2 = mm("net/minecraft/client/gui/screens/Screen", "render");
                        String obfDraw2 = mm("net/minecraft/client/gui/GuiScreen", "drawScreen");
                        boolean nameOk = name.equals("render") || name.equals(obfRender2)
                            || name.equals("drawScreen") || name.equals(obfDraw2)
                            // 26.x has no render(): the per-screen pass that
                            // TitleScreen still calls through with super is
                            // extractRenderState, which takes the extractor in
                            // render()'s place and keeps the same tail.
                            || name.equals("extractRenderState");
                        if (nameOk && desc.endsWith("IIF)V")
                            && (desc.startsWith("(L") || desc.equals("(IIF)V"))) {
                            if (desc.startsWith("(L")) {
                                int lIdx = desc.indexOf('L'), semiIdx = desc.indexOf(';');
                                titleGg[0] = lIdx >= 0 && semiIdx > lIdx
                                    ? desc.substring(lIdx + 1, semiIdx) : "java/lang/Object";
                            } else {
                                titleGg[0] = "java/lang/Object";
                            }
                            titled[0] = true;
                            titleHere = true;
                            debugLog("[TrapGaint] Hooking Screen." + name + desc
                                + " for the title logo gg=" + titleGg[0]);
                        }
                    }
                    if (!veilHere && !menuHere && !titleHere) return mv;
                    final boolean doVeil = veilHere, doMenu = menuHere, doTitle = titleHere;
                    final String ggType = ggeType[0] != null ? ggeType[0] : titleGg[0];
                    final String titleGgType = titleGg[0];
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            if (doVeil) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, screenClass,
                                    "trapgaint$darkEnter", "(Ljava/lang/Object;)V", false);
                            }
                        }
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                if (doVeil) {
                                    super.visitVarInsn(Opcodes.ALOAD, 0);
                                    super.visitVarInsn(Opcodes.ALOAD, 1);
                                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, screenClass,
                                        "trapgaint$darkExit", "(Ljava/lang/Object;)V", false);
                                }
                                // After darkExit so the dark theme's multiplier is off
                                // (the logo is not part of the tinted menu), before the
                                // hub so its backdrop covers the logo when it is open.
                                if (doTitle) {
                                    super.visitVarInsn(Opcodes.ALOAD, 0);
                                    if (mcVersionNum >= 11600
                                        && !titleGgType.equals("java/lang/Object")) {
                                        super.visitVarInsn(Opcodes.ALOAD, 1);
                                    } else {
                                        super.visitInsn(Opcodes.ACONST_NULL);
                                    }
                                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, screenClass,
                                        "trapgaint$titleFrame", "(Ljava/lang/Object;)V", false);
                                }
                                if (doMenu) {
                                    super.visitVarInsn(Opcodes.ALOAD, 0);
                                    if (mcVersionNum >= 11600 && !ggType.equals("java/lang/Object")) {
                                        super.visitVarInsn(Opcodes.ALOAD, 1);
                                    } else {
                                        super.visitInsn(Opcodes.ACONST_NULL);
                                    }
                                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, screenClass,
                                        "trapgaint$renderModMenu", "(Ljava/lang/Object;)V", false);
                                }
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                @Override
                public void visitEnd() {
                    if (injected[0] && ggeType[0] != null && isBase) {
                        String ft = fontFieldType[0] != null ? fontFieldType[0] : mc("net/minecraft/client/gui/Font");
                        generateModMenuMethod(cv, screenClass, ggeType[0], ft, false);
                    }
                    if (titled[0] && titleGg[0] != null && isBase) {
                        generateTitleMethod(cv, screenClass, titleGg[0]);
                    }
                    // The hub's copy of the renderer calls both of these on the Screen
                    // it lives in, and the title logo needs regIcon for slot 8; only
                    // the Gui class ever had them generated, so a hub opened on the
                    // title screen used to die on NoSuchMethodError.
                    if (isBase && (injected[0] || titled[0])) {
                        generateRegIconMethod(cv, screenClass,
                            ggeType[0] != null ? ggeType[0] : titleGg[0]);
                        generateRegFontTexMethod(cv, screenClass);
                    }
                    if (veiled[0] && isBase) generateDarkHooks(cv, screenClass);
                    super.visitEnd();
                }
            };
            cr.accept(cv, 0);
            if (injected[0] || veiled[0] || titled[0]) {
                byte[] result = cw.toByteArray();
                if (originalMajor > 65) {
                    result[6] = (byte)((originalMajor >> 8) & 0xFF);
                    result[7] = (byte)(originalMajor & 0xFF);
                }
                // Half of what decides whether the Dark Theme card appears:
                // the multiplier has a switch. The other half is the
                // drawing layer actually carrying one (trapgaint.guitint).
                if (veiled[0]) System.setProperty("trapgaint.darkhook", "render");
                debugLog("[TrapGaint] Screen mod menu injection complete");
                return result;
            }
        } catch (Throwable e) {
            debugLog("[TrapGaint] Screen mod menu transform FAILED: " + e);
        }
        return null;
    }

    /** Multiply the colour of the version's innermost GUI texture blit by a field
     *  this adds, so HudMods can dim vanilla chrome without drawing anything.
     *  Returns null - the transformer contract for "left alone" - for any class
     *  that is not the drawing layer, any version older than 1.17 (no shader
     *  colour to bracket), and any failure. Package-private so the offline test
     *  can hand it a real class from a real jar. */
    static byte[] tintTransform(String className, byte[] classfileBuffer) {
        try {
            if (className == null || mcVersionNum < 11700) return null;
            if (!isGuiDrawClass(className)) return null;
            byte[] patched = classfileBuffer.clone();
            int originalMajor = ((patched[6] & 0xFF) << 8) | (patched[7] & 0xFF);
            if (originalMajor > 65) { patched[6] = 0; patched[7] = 65; }
            final net.bytebuddy.jar.asm.ClassReader cr = new net.bytebuddy.jar.asm.ClassReader(patched);

            // Pass one: which methods carry a colour, and in what form.
            final java.util.Set<String> intColour = new java.util.HashSet<String>();
            final java.util.Set<String> rgbColour = new java.util.HashSet<String>();
            final java.util.Set<String> noColour = new java.util.HashSet<String>();
            final boolean[] viewBlit = {false};
            cr.accept(new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc,
                                                 String sig, String[] exc) {
                    if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
                        && blitShape(desc)) {
                        String key = name + desc;
                        if (desc.endsWith("FFFFI)V")) {
                            intColour.add(key);
                            if (desc.indexOf(GPU_TEXTURE_VIEW) >= 0) viewBlit[0] = true;
                        } else if (desc.endsWith("FFFFFFFF)V")) {
                            rgbColour.add(key);
                        } else {
                            noColour.add(key);
                        }
                    }
                    return null;
                }
            }, net.bytebuddy.jar.asm.ClassReader.SKIP_CODE
             | net.bytebuddy.jar.asm.ClassReader.SKIP_DEBUG
             | net.bytebuddy.jar.asm.ClassReader.SKIP_FRAMES);
            if (!intColour.isEmpty()) {
                // 1.21.6+ has an outer blit that resolves a texture and hands its
                // colour to the inner one. Only the inner ones may multiply, or
                // the tint squares itself.
                if (viewBlit[0]) {
                    java.util.Iterator<String> it = intColour.iterator();
                    while (it.hasNext()) if (it.next().indexOf(GPU_TEXTURE_VIEW) < 0) it.remove();
                }
                // Where the blit carries its own colour, that is the only rule
                // that applies.
                rgbColour.clear();
                noColour.clear();
            }
            if (intColour.isEmpty() && rgbColour.isEmpty() && noColour.isEmpty()) return null;

            // Pass two: multiply the colour on the way in.
            net.bytebuddy.jar.asm.ClassWriter cw = new net.bytebuddy.jar.asm.ClassWriter(cr,
                net.bytebuddy.jar.asm.ClassWriter.COMPUTE_FRAMES) {
                @Override protected String getCommonSuperClass(String t1, String t2) { return "java/lang/Object"; }
            };
            final String owner = className;
            net.bytebuddy.jar.asm.ClassVisitor cv = new net.bytebuddy.jar.asm.ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc,
                                                 String sig, String[] exc) {
                    MethodVisitor mv = super.visitMethod(access, name, desc, sig, exc);
                    String key = name + desc;
                    final int mode = intColour.contains(key) ? 1
                        : rgbColour.contains(key) ? 2
                        : noColour.contains(key) ? 3 : 0;
                    if (mode == 0 || mv == null) return mv;
                    debugLog("[TrapGaint] Dark theme rule " + mode + " on " + name + desc);
                    // One slot past the last argument: the colour sits just below it.
                    final int end = ((access & Opcodes.ACC_STATIC) != 0 ? 0 : 1) + argSlots(desc);
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            if (mode == 1) {
                                super.visitVarInsn(Opcodes.ILOAD, end - 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, owner,
                                    "trapgaint$tint", "(I)I", false);
                                super.visitVarInsn(Opcodes.ISTORE, end - 1);
                            } else if (mode == 2) {
                                for (int s = end - 4; s <= end - 2; s++) {   // r,g,b; alpha stays
                                    super.visitVarInsn(Opcodes.FLOAD, s);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, owner,
                                        "trapgaint$dim", "(F)F", false);
                                    super.visitVarInsn(Opcodes.FSTORE, s);
                                }
                            } else {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, owner,
                                    "trapgaint$push", "()V", false);
                            }
                        }
                        @Override
                        public void visitInsn(int opcode) {
                            if (mode == 3 && (opcode == Opcodes.RETURN || opcode == Opcodes.ATHROW)) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, owner,
                                    "trapgaint$pop", "()V", false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                @Override
                public void visitEnd() {
                    generateTintHelpers(this, owner, !intColour.isEmpty(),
                        !rgbColour.isEmpty(), !noColour.isEmpty());
                    super.visitEnd();
                }
            };
            cr.accept(cv, 0);
            byte[] result = cw.toByteArray();
            if (originalMajor > 65) {
                result[6] = (byte)((originalMajor >> 8) & 0xFF);
                result[7] = (byte)(originalMajor & 0xFF);
            }
            // The other half of the Dark Theme card's gate, and where HudMods
            // learns which class holds the switch: on 26.x the blits live beside
            // the graphics object, not on it.
            System.setProperty("trapgaint.guitint", className);
            debugLog("[TrapGaint] Dark theme multiplier installed in " + className);
            return result;
        } catch (Throwable e) {
            debugLog("[TrapGaint] Dark theme transform FAILED: " + e);
        }
        return null;
    }

    /** The one blaze3d type that never gets obfuscated and only the innermost
     *  1.21.6+ blits take: how the outer, already-tinted blit is told apart. */
    private static final String GPU_TEXTURE_VIEW = "Lcom/mojang/blaze3d/textures/GpuTextureView;";

    /** The class that owns every GUI texture draw, under each name it has had.
     *  26.x moved the draws out of GuiGraphics into an extractor beside it and
     *  ships them unobfuscated, so a literal match covers that one. */
    private static boolean isGuiDrawClass(String className) {
        return isNamedClass(className, "net/minecraft/client/gui/GuiGraphics")
            || isNamedClass(className, "net/minecraft/client/gui/GuiGraphicsExtractor")
            || isNamedClass(className, "net/minecraft/client/gui/GuiComponent")
            || isNamedClass(className, "net/minecraft/client/gui/DrawableHelper")
            || className.equals("net/minecraft/class_332");
    }

    /** Slots the arguments of this descriptor occupy, so the trailing colour can
     *  be found by counting back from the end. */
    private static int argSlots(String desc) {
        int slots = 0;
        for (net.bytebuddy.jar.asm.Type t : net.bytebuddy.jar.asm.Type.getArgumentTypes(desc)) {
            slots += t.getSize();
        }
        return slots;
    }

    /** True for the innermost blit of one of the three eras: a void method whose
     *  arguments end in a colour - a single packed int, or r,g,b,a - or, where
     *  the blit has no colour argument at all, in the plain u,v run. The leading
     *  object and the argument count are what keep particle packets and feature
     *  renderers, which share those tails, out. */
    private static boolean blitShape(String desc) {
        if (desc == null || !desc.startsWith("(L") || !desc.endsWith(")V")) return false;
        int slots = argSlots(desc);
        if (desc.endsWith("FFFFI)V")) {
            return slots >= 9
                && (desc.startsWith("(Lcom/mojang/blaze3d/pipeline/RenderPipeline;")
                    || desc.startsWith("(Ljava/util/function/Function;"));
        }
        if (desc.endsWith("FFFFFFFF)V")) return slots >= 13;
        if (desc.endsWith("IIIIIFFFF)V")) return slots >= 10;
        return false;
    }

    /** Adds the Dark Theme's switch and whichever multipliers the injected blits
     *  call. All of it is arithmetic on the class's own static field, so a
     *  patched blit never reaches across class loaders and cannot throw; the
     *  shader-colour pair, the only one that touches game code, carries its own
     *  catch-all. trapgaint$k is 0 when the theme is off. */
    private static void generateTintHelpers(net.bytebuddy.jar.asm.ClassVisitor cv, String owner,
                                            boolean intColour, boolean rgbColour, boolean shader) {
        net.bytebuddy.jar.asm.FieldVisitor fv = cv.visitField(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, "trapgaint$k", "I", null, null);
        if (fv != null) fv.visitEnd();
        if (intColour) emitTintInt(cv, owner);
        if (rgbColour) emitTintFloat(cv, owner);
        if (shader) emitTintShader(cv, owner);
    }

    /** trapgaint$tint(argb): scales r, g and b by k/256 and leaves alpha alone.
     *  Each channel is masked after the shift, so even a nonsense k cannot bleed
     *  one channel into the next. */
    private static void emitTintInt(net.bytebuddy.jar.asm.ClassVisitor cv, String owner) {
        MethodVisitor mv = cv.visitMethod(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$tint", "(I)I", null, null);
        mv.visitCode();
        net.bytebuddy.jar.asm.Label on = new net.bytebuddy.jar.asm.Label();
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "trapgaint$k", "I");
        mv.visitVarInsn(Opcodes.ISTORE, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IFGT, on);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(on);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitLdcInsn(Integer.valueOf(0xFF000000));
        mv.visitInsn(Opcodes.IAND);
        for (int shift = 16; shift >= 0; shift -= 8) {
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            if (shift > 0) {
                mv.visitIntInsn(Opcodes.BIPUSH, shift);
                mv.visitInsn(Opcodes.IUSHR);
            }
            mv.visitIntInsn(Opcodes.SIPUSH, 255);
            mv.visitInsn(Opcodes.IAND);
            mv.visitVarInsn(Opcodes.ILOAD, 1);
            mv.visitInsn(Opcodes.IMUL);
            mv.visitIntInsn(Opcodes.BIPUSH, 8);
            mv.visitInsn(Opcodes.ISHR);
            mv.visitIntInsn(Opcodes.SIPUSH, 255);
            mv.visitInsn(Opcodes.IAND);
            if (shift > 0) {
                mv.visitIntInsn(Opcodes.BIPUSH, shift);
                mv.visitInsn(Opcodes.ISHL);
            }
            mv.visitInsn(Opcodes.IOR);
        }
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(4, 2);
        mv.visitEnd();
    }

    /** trapgaint$dim(v): one channel of a float colour, scaled by k/256. */
    private static void emitTintFloat(net.bytebuddy.jar.asm.ClassVisitor cv, String owner) {
        MethodVisitor mv = cv.visitMethod(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$dim", "(F)F", null, null);
        mv.visitCode();
        net.bytebuddy.jar.asm.Label on = new net.bytebuddy.jar.asm.Label();
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "trapgaint$k", "I");
        mv.visitVarInsn(Opcodes.ISTORE, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IFGT, on);
        mv.visitVarInsn(Opcodes.FLOAD, 0);
        mv.visitInsn(Opcodes.FRETURN);
        mv.visitLabel(on);
        mv.visitVarInsn(Opcodes.FLOAD, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitInsn(Opcodes.I2F);
        mv.visitLdcInsn(Float.valueOf(256.0F));
        mv.visitInsn(Opcodes.FDIV);
        mv.visitInsn(Opcodes.FMUL);
        mv.visitInsn(Opcodes.FRETURN);
        mv.visitMaxs(3, 2);
        mv.visitEnd();
    }

    private static final String RENDER_SYSTEM = "com/mojang/blaze3d/systems/RenderSystem";

    /** trapgaint$push/pop: for the eras whose plain blit carries no colour of its
     *  own, the shader colour is the only knob, so the pair brackets that one
     *  method - multiply what is already set on the way in, put it back on the
     *  way out. Nothing else of vanilla's, text included, is inside the bracket.
     *  These two are the only generated code that calls game code, so both carry
     *  a catch-all: a version without a shader colour must cost the blit nothing
     *  beyond the failed lookup. */
    private static void emitTintShader(net.bytebuddy.jar.asm.ClassVisitor cv, String owner) {
        final String[] saves = {"trapgaint$sr", "trapgaint$sg", "trapgaint$sb", "trapgaint$sa"};
        for (int i = 0; i < saves.length; i++) {
            net.bytebuddy.jar.asm.FieldVisitor fv = cv.visitField(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, saves[i], "F", null, null);
            if (fv != null) fv.visitEnd();
        }
        net.bytebuddy.jar.asm.FieldVisitor heldF = cv.visitField(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, "trapgaint$held", "Z", null, null);
        if (heldF != null) heldF.visitEnd();
        MethodVisitor mv = cv.visitMethod(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$push", "()V", null, null);
        mv.visitCode();
        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label handler = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label done = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
        mv.visitLabel(tryStart);
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "trapgaint$k", "I");
        mv.visitVarInsn(Opcodes.ISTORE, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitJumpInsn(Opcodes.IFLE, done);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, RENDER_SYSTEM, "getShaderColor", "()[F", false);
        mv.visitVarInsn(Opcodes.ASTORE, 1);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitJumpInsn(Opcodes.IFNULL, done);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitInsn(Opcodes.ARRAYLENGTH);
        mv.visitInsn(Opcodes.ICONST_4);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, done);
        for (int i = 0; i < 4; i++) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitInsn(Opcodes.ICONST_0 + i);
            mv.visitInsn(Opcodes.FALOAD);
            mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, saves[i], "F");
        }
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "trapgaint$held", "Z");
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.I2F);
        mv.visitLdcInsn(Float.valueOf(256.0F));
        mv.visitInsn(Opcodes.FDIV);
        mv.visitVarInsn(Opcodes.FSTORE, 2);
        for (int i = 0; i < 3; i++) {
            mv.visitFieldInsn(Opcodes.GETSTATIC, owner, saves[i], "F");
            mv.visitVarInsn(Opcodes.FLOAD, 2);
            mv.visitInsn(Opcodes.FMUL);
        }
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, saves[3], "F");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, RENDER_SYSTEM, "setShaderColor", "(FFFF)V", false);
        mv.visitLabel(tryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, done);
        mv.visitLabel(handler);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(done);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(5, 3);
        mv.visitEnd();
        mv = cv.visitMethod(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$pop", "()V", null, null);
        mv.visitCode();
        net.bytebuddy.jar.asm.Label pTry = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label pTryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label pHandler = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label pDone = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(pTry, pTryEnd, pHandler, "java/lang/Throwable");
        mv.visitLabel(pTry);
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "trapgaint$held", "Z");
        mv.visitJumpInsn(Opcodes.IFEQ, pDone);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "trapgaint$held", "Z");
        for (int i = 0; i < 4; i++) mv.visitFieldInsn(Opcodes.GETSTATIC, owner, saves[i], "F");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, RENDER_SYSTEM, "setShaderColor", "(FFFF)V", false);
        mv.visitLabel(pTryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, pDone);
        mv.visitLabel(pHandler);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(pDone);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(4, 1);
        mv.visitEnd();
    }

    /** Two one-line siblings of trapgaint$renderModMenu, one at each end of
     *  Screen.render: HudMods switches the Dark Theme multiplier on for the
     *  screen about to draw and off again when it is done. */
    private static void generateDarkHooks(net.bytebuddy.jar.asm.ClassVisitor cv, String screenClass) {
        debugLog("[TrapGaint] Generating trapgaint$darkEnter/darkExit in " + screenClass);
        String[][] hooks = {{"trapgaint$darkEnter", "screenEnter"}, {"trapgaint$darkExit", "screenExit"}};
        for (String[] hook : hooks) {
            MethodVisitor mv = cv.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
                hook[0], "(Ljava/lang/Object;)V", null, null);
            mv.visitCode();
            emitHudModsCall(mv, hook[1]);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(6, 2);
            mv.visitEnd();
        }
    }

    /** Generates: public void trapgaint$titleFrame(Object gg) on the base Screen.
     *  Called at the end of Screen.render - which TitleScreen reaches through
     *  super.render on every era, unlike the background pass the hub hooks - it hands
     *  the screen to titleFrame() for the button restack and blits the dragon logo into
     *  the room that leaves. Screen.render runs for every screen in the game, so the
     *  Java side decides whether this is the title screen, and the whole body is
     *  wrapped so nothing here can break an ordinary menu. */
    private static void generateTitleMethod(net.bytebuddy.jar.asm.ClassVisitor cv,
            String screenClass, String guiGraphicsType) {
        debugLog("[TrapGaint] Generating trapgaint$titleFrame in " + screenClass
            + " gg=" + guiGraphicsType);
        MethodVisitor mv = cv.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$titleFrame", "(Ljava/lang/Object;)V", null, null);
        mv.visitCode();
        String g = guiGraphicsType;
        String agent = "org/trapgaint/client/agent/TrapGaintClientAgent";
        boolean glState = mcVersionNum >= 11500 && mcVersionNum < 12000;
        net.bytebuddy.jar.asm.Label done = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label catchHandler = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label afterReg = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label stateTry = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label stateEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label stateCatch = new net.bytebuddy.jar.asm.Label();
        // The GL-state block's handler is registered first so it wins over the outer
        // one: a missing RenderSystem method must not cost us the draw.
        if (glState) mv.visitTryCatchBlock(stateTry, stateEnd, stateCatch, "java/lang/Throwable");
        mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, "java/lang/Throwable");

        // local 3 = the dark theme's multiplier while the logo draws, set before the
        // try begins so the handler always finds it defined.
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 3);

        mv.visitLabel(tryStart);
        // local 2 = the GuiGraphics/PoseStack the emitters draw through, or null
        if (mcVersionNum >= 11600 && !g.equals("java/lang/Object")) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitTypeInsn(Opcodes.CHECKCAST, g);
            mv.visitVarInsn(Opcodes.ASTORE, 2);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, 2);
        }
        emitGuiSize(mv, g);

        // local 11 = titleFrame(this, guiWidth, guiHeight): the logo's edge in GUI
        // units, 0 for "not the title screen" or "no room".
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleFrame",
            "(Ljava/lang/Object;II)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 11);
        mv.visitVarInsn(Opcodes.ILOAD, 11);
        mv.visitJumpInsn(Opcodes.IFLE, done);

        // The dark theme dims every GUI texture for the whole screen pass, and this
        // draw happens inside it: without parking the multiplier the logo comes out
        // as dark as the chrome the theme is there to dim. It goes back on straight
        // after the blit - and in the handler - so the rest of the frame is tinted.
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleTintOff",
            "(Ljava/lang/Object;)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 3);

        // (Re)upload title-dragon.png whenever the Java side has just cut a new one.
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleIconNeedRegister", "()Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, afterReg);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/client/Minecraft"),
            mm("net/minecraft/client/Minecraft", "getInstance"),
            md("()Lnet/minecraft/client/Minecraft;"), false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/Minecraft"),
            mm("net/minecraft/client/Minecraft", "getTextureManager"),
            md("()Lnet/minecraft/client/renderer/texture/TextureManager;"), false);
        mv.visitVarInsn(Opcodes.ASTORE, 10);
        mv.visitVarInsn(Opcodes.ALOAD, 10);
        mv.visitIntInsn(Opcodes.BIPUSH, TITLE_LOGO_IDX);
        mv.visitLdcInsn(TITLE_LOGO_NAME);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, screenClass, "trapgaint$regIcon",
            "(Ljava/lang/Object;ILjava/lang/String;)V", false);
        mv.visitLabel(afterReg);

        // locals 6/7 = where the logo goes, which is what pushOffset() reads.
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleLogoX", "()I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 6);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleLogoY", "()I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 7);

        // 1.15-1.19 blit straight through GL state the last vanilla draw left behind:
        // without this the logo comes out as a black box (blending off) or tinted by
        // whatever colour was set last. 1.20+ GuiGraphics sets its own state, and the
        // 1.14 branch of the emitter does this itself.
        if (glState) {
            net.bytebuddy.jar.asm.Label afterState = new net.bytebuddy.jar.asm.Label();
            String rs = "com/mojang/blaze3d/systems/RenderSystem";
            mv.visitLabel(stateTry);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, rs, "enableBlend", "()V", false);
            mv.visitIntInsn(Opcodes.SIPUSH, 770);   // GL_SRC_ALPHA
            mv.visitIntInsn(Opcodes.SIPUSH, 771);   // GL_ONE_MINUS_SRC_ALPHA
            mv.visitInsn(Opcodes.ICONST_1);         // GL_ONE
            mv.visitIntInsn(Opcodes.SIPUSH, 771);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, rs, "blendFuncSeparate", "(IIII)V", false);
            mv.visitInsn(Opcodes.FCONST_1);
            mv.visitInsn(Opcodes.FCONST_1);
            mv.visitInsn(Opcodes.FCONST_1);
            mv.visitInsn(Opcodes.FCONST_1);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, rs,
                mcVersionNum >= 11700 ? "setShaderColor" : "color4f", "(FFFF)V", false);
            mv.visitLabel(stateEnd);
            mv.visitJumpInsn(Opcodes.GOTO, afterState);
            mv.visitLabel(stateCatch);
            mv.visitInsn(Opcodes.POP);
            mv.visitLabel(afterState);
        }

        // The logo itself: square, sized by local 11, from locals 6/7.
        emitIconFromProperty(mv, g, "trapgaint.icon." + TITLE_LOGO_IDX, 0, 0, 0, 0, 11, 11);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleTintOn", "(I)V", false);

        mv.visitLabel(tryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, done);
        mv.visitLabel(catchHandler);
        mv.visitVarInsn(Opcodes.ASTORE, 14);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleTintOn", "(I)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 14);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, agent, "titleDrawFailed",
            "(Ljava/lang/Throwable;)V", false);
        mv.visitLabel(done);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(12, 15);
        mv.visitEnd();
    }

    /** Emits guiWidth into local 4 and guiHeight into local 5, which every generated
     *  renderer takes its coordinates from. Each era answers differently: 1.20+ asks
     *  the GuiGraphics it was handed, 1.14-1.19 the Window, older builds read
     *  Minecraft's display fields. */
    private static void emitGuiSize(MethodVisitor mv, String g) {
        if (mcVersionNum >= 12000) {
            // 1.20+: gg.guiWidth() / gg.guiHeight()
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, g,
                mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "guiWidth") : "guiWidth", "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 4);
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, g,
                mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "guiHeight") : "guiHeight", "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 5);
        } else if (mcVersionNum >= 11400) {
            // 1.14-1.19: Minecraft.getInstance().<window>.getGuiScaledWidth()/Height()
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/client/Minecraft"),
                mm("net/minecraft/client/Minecraft", "getInstance"),
                md("()Lnet/minecraft/client/Minecraft;"), false);
            if (mcVersionNum >= 11500) {
                // 1.15+: getWindow() method
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/Minecraft"),
                    mm("net/minecraft/client/Minecraft", "getWindow"),
                    md("()Lcom/mojang/blaze3d/platform/Window;"), false);
            } else {
                // 1.14.x: public 'window' field (no getter exists yet)
                mv.visitFieldInsn(Opcodes.GETFIELD, mc("net/minecraft/client/Minecraft"),
                    mf("net/minecraft/client/Minecraft", "window"),
                    "L" + mc("com/mojang/blaze3d/platform/Window") + ";");
            }
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/platform/Window"),
                mm("com/mojang/blaze3d/platform/Window", "getGuiScaledWidth"), "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 4);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/platform/Window"),
                mm("com/mojang/blaze3d/platform/Window", "getGuiScaledHeight"), "()I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 5);
        } else {
            // 1.8-1.13: Use ScaledResolution or fixed fallback via GLFW
            // Get framebuffer width/height via GLFW and compute scaled dimensions
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/client/Minecraft"),
                mm("net/minecraft/client/Minecraft", "getInstance"),
                md("()Lnet/minecraft/client/Minecraft;"), false);
            mv.visitFieldInsn(Opcodes.GETFIELD, mc("net/minecraft/client/Minecraft"),
                mf("net/minecraft/client/Minecraft", "displayWidth") != null ?
                    mf("net/minecraft/client/Minecraft", "displayWidth") : "displayWidth", "I");
            mv.visitVarInsn(Opcodes.ISTORE, 4);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/client/Minecraft"),
                mm("net/minecraft/client/Minecraft", "getInstance"),
                md("()Lnet/minecraft/client/Minecraft;"), false);
            mv.visitFieldInsn(Opcodes.GETFIELD, mc("net/minecraft/client/Minecraft"),
                mf("net/minecraft/client/Minecraft", "displayHeight") != null ?
                    mf("net/minecraft/client/Minecraft", "displayHeight") : "displayHeight", "I");
            mv.visitVarInsn(Opcodes.ISTORE, 5);
        }
    }

    private static void generateModMenuMethod(net.bytebuddy.jar.asm.ClassVisitor cv,
            String screenClass, String guiGraphicsType, String fontType, boolean hudBridge) {
        debugLog("[TrapGaint] Generating trapgaint$renderModMenu in " + screenClass
            + " hudBridge=" + hudBridge);
        MethodVisitor mv = cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
            "trapgaint$renderModMenu", "(Ljava/lang/Object;)V", null, null);
        mv.visitCode();

        // === HUD mods bridge (Gui class only, modern eras) ===
        // Runs EVERY frame, before the menu-closed early-return: HudMods renders the
        // HUD elements (FPS/CPS/Keystrokes/...) and, when trapgaint.modmenu == "mods",
        // the Java-side mods panel. Own try/catch: a HudMods failure must never take
        // down the vanilla HUD render.
        if (hudBridge && mcVersionNum >= 11600) {
            emitHudModsCall(mv, "render");
        }

        net.bytebuddy.jar.asm.Label done = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label tryStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label tryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label catchHandler = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label scaleTryStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label scaleTryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label scaleCatch = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label clickTryStart = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label clickTryEnd = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label clickCatch = new net.bytebuddy.jar.asm.Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, "java/lang/Throwable");
        mv.visitTryCatchBlock(scaleTryStart, scaleTryEnd, scaleCatch, "java/lang/Throwable");
        mv.visitTryCatchBlock(clickTryStart, clickTryEnd, clickCatch, "java/lang/Throwable");

        mv.visitLdcInsn("trapgaint.modmenu");
        mv.visitLdcInsn("false");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitLdcInsn("false");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
            "(Ljava/lang/Object;)Z", false);
        mv.visitJumpInsn(Opcodes.IFNE, done);

        mv.visitLabel(tryStart);

        String g = guiGraphicsType;
        String f = fontType;

        // local 8 = poseStack (null initially), local 9 = scaleFlag (0 initially)
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, 8);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 9);

        // local 2 = gge/poseStack/null (cast), local 3 = font
        if (mcVersionNum >= 11600 && !g.equals("java/lang/Object")) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitTypeInsn(Opcodes.CHECKCAST, g);
            mv.visitVarInsn(Opcodes.ASTORE, 2);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, 2);
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/client/Minecraft"),
            mm("net/minecraft/client/Minecraft", "getInstance"),
            md("()Lnet/minecraft/client/Minecraft;"), false);
        mv.visitFieldInsn(Opcodes.GETFIELD, mc("net/minecraft/client/Minecraft"),
            mf("net/minecraft/client/Minecraft", "font"),
            "L" + f + ";");
        mv.visitVarInsn(Opcodes.ASTORE, 3);

        // local 4 = guiWidth, local 5 = guiHeight
        emitGuiSize(mv, g);

        // === PoseStack scaling: normalize to virtual 960-wide coordinate space ===
        net.bytebuddy.jar.asm.Label afterScale = new net.bytebuddy.jar.asm.Label();
        mv.visitLabel(scaleTryStart);

        if (mcVersionNum >= 12106) {
            // 1.21.6+: poseStack = gge.pose() -> Matrix3x2fStack
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, g,
                mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "pose") : "pose",
                "()Lorg/joml/Matrix3x2fStack;", false);
            mv.visitVarInsn(Opcodes.ASTORE, 8);
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/joml/Matrix3x2fStack", "pushMatrix",
                "()Lorg/joml/Matrix3x2fStack;", false);
            mv.visitInsn(Opcodes.POP);
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitVarInsn(Opcodes.ILOAD, 4);
            mv.visitInsn(Opcodes.I2F);
            mv.visitLdcInsn(960.0f);
            mv.visitInsn(Opcodes.FDIV);
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/joml/Matrix3x2f", "scale",
                "(FF)Lorg/joml/Matrix3x2f;", false);
            mv.visitInsn(Opcodes.POP);
        } else if (mcVersionNum >= 12000) {
            // 1.20-1.21.5: poseStack = gge.pose() -> PoseStack
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, g,
                mappingsLoaded ? mm("net/minecraft/client/gui/GuiGraphics", "pose") : "pose",
                md("()Lcom/mojang/blaze3d/vertex/PoseStack;"), false);
            mv.visitVarInsn(Opcodes.ASTORE, 8);
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/vertex/PoseStack"),
                mm("com/mojang/blaze3d/vertex/PoseStack", "pushPose"), "()V", false);
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitVarInsn(Opcodes.ILOAD, 4);
            mv.visitInsn(Opcodes.I2F);
            mv.visitLdcInsn(960.0f);
            mv.visitInsn(Opcodes.FDIV);
            mv.visitInsn(Opcodes.DUP);
            mv.visitInsn(Opcodes.FCONST_1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/vertex/PoseStack"),
                mm("com/mojang/blaze3d/vertex/PoseStack", "scale"), "(FFF)V", false);
        } else if (mcVersionNum >= 11600) {
            // 1.16-1.19: PoseStack is the method param (local 2)
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitVarInsn(Opcodes.ASTORE, 8);
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/vertex/PoseStack"),
                mm("com/mojang/blaze3d/vertex/PoseStack", "pushPose"), "()V", false);
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitVarInsn(Opcodes.ILOAD, 4);
            mv.visitInsn(Opcodes.I2F);
            mv.visitLdcInsn(960.0f);
            mv.visitInsn(Opcodes.FDIV);
            mv.visitInsn(Opcodes.DUP);
            mv.visitInsn(Opcodes.FCONST_1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/vertex/PoseStack"),
                mm("com/mojang/blaze3d/vertex/PoseStack", "scale"), "(FFF)V", false);
        } else {
            // 1.8-1.15: GlStateManager.pushMatrix(), GlStateManager.scale(s, s, 1)
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/GlStateManager"),
                mmGsm("pushMatrix"), "()V", false);
            mv.visitVarInsn(Opcodes.ILOAD, 4);
            mv.visitInsn(Opcodes.I2D);
            mv.visitLdcInsn(960.0);
            mv.visitInsn(Opcodes.DDIV);
            mv.visitInsn(Opcodes.DUP2);
            mv.visitInsn(Opcodes.DCONST_1);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/GlStateManager"),
                mmGsm("scaled"), "(DDD)V", false);
        }

        // scaleFlag = 1
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitVarInsn(Opcodes.ISTORE, 9);

        // menuX = 240 (centered 480-wide panel in 960-wide virtual space)
        mv.visitIntInsn(Opcodes.SIPUSH, 240);
        mv.visitVarInsn(Opcodes.ISTORE, 6);

        // virtualHeight = guiHeight * 960 / guiWidth
        // menuY = (virtualHeight - 250) / 2
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitIntInsn(Opcodes.SIPUSH, 960);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitIntInsn(Opcodes.SIPUSH, 250);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 7);

        mv.visitLabel(scaleTryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, afterScale);

        // Fallback: no scaling, use fixed GUI pixel coords
        mv.visitLabel(scaleCatch);
        mv.visitInsn(Opcodes.POP);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitIntInsn(Opcodes.SIPUSH, 480);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 6);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitIntInsn(Opcodes.SIPUSH, 250);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 7);

        mv.visitLabel(afterScale);

        // === Icon registration ===
        // Runs after the scale block on purpose: iconsNeedRegister() has to know
        // whether the 960-wide virtual space is active (local 9) to work out how
        // many physical pixels the hub logo covers, and it resizes the logo PNG
        // to that before the textures are read below.
        net.bytebuddy.jar.asm.Label afterIconReg = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 9);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
            "org/trapgaint/client/agent/TrapGaintClientAgent", "iconsNeedRegister",
            "(Ljava/lang/Object;II)Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, afterIconReg);
        // Get TextureManager
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("net/minecraft/client/Minecraft"),
            mm("net/minecraft/client/Minecraft", "getInstance"),
            md("()Lnet/minecraft/client/Minecraft;"), false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("net/minecraft/client/Minecraft"),
            mm("net/minecraft/client/Minecraft", "getTextureManager"),
            md("()Lnet/minecraft/client/renderer/texture/TextureManager;"), false);
        mv.visitVarInsn(Opcodes.ASTORE, 10);
        // Register each icon
        // Index 6 (the hub logo) uses menu-dragon.png, which iconsNeedRegister()
        // keeps at the logo's real on-screen pixel size: DynamicTexture samples
        // nearest-neighbor with no mipmaps, so anything other than 1:1 either
        // aliases (downscale) or blocks up (upscale).
        String[] iconNames = {"armour-hud", "portion", "ping", "cps", "keystroke", "co-ordinate", "menu-dragon", "capsule"};
        for (int i = 0; i < iconNames.length; i++) {
            mv.visitVarInsn(Opcodes.ALOAD, 10);
            mv.visitIntInsn(Opcodes.BIPUSH, i);
            mv.visitLdcInsn(iconNames[i]);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, screenClass, "trapgaint$regIcon",
                "(Ljava/lang/Object;ILjava/lang/String;)V", false);
        }
        // Register font texture overrides
        String[][] fontTextures = {
            {"font-ascii", "minecraft:textures/font/ascii.png"},
            {"font-accented", "minecraft:textures/font/accented.png"},
            {"font-nonlatin", "minecraft:textures/font/nonlatin_european.png"}
        };
        for (String[] ft2 : fontTextures) {
            mv.visitVarInsn(Opcodes.ALOAD, 10);
            mv.visitLdcInsn(ft2[0]);
            mv.visitLdcInsn(ft2[1]);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, screenClass, "trapgaint$regFontTex",
                "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)V", false);
        }
        // Set loaded flag
        mv.visitLdcInsn("trapgaint.icons.loaded");
        mv.visitLdcInsn("true");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(afterIconReg);

        // nextStratum() only exists on 1.21.6+ (GUI strata rewrite) and unobf 26.x.
        // On 1.21-1.21.5 the mapping is absent, so mm() would fall back to the literal
        // name and emit a call that doesn't exist on the obf class (NoSuchMethodError
        // when the menu opens). Gate on the mapping actually resolving, not version.
        String nsName = mappingsLoaded
            ? methodMap.get("net/minecraft/client/gui/GuiGraphics.nextStratum")
            : "nextStratum";
        String ebName = mappingsLoaded
            ? methodMap.get("com/mojang/blaze3d/systems/RenderSystem.enableBlend")
            : "enableBlend";
        if (mcVersionNum >= 12100 && nsName != null) {
            // 1.21.6+/26.x: nextStratum() — advance render layer
            mv.visitVarInsn(Opcodes.ALOAD, 2);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, g, nsName, "()V", false);
        } else if (mcVersionNum >= 11500) {
            if (ebName != null) {
                // 1.15-1.21.4: RenderSystem.enableBlend() + defaultBlendFunc()
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/systems/RenderSystem"),
                    ebName, "()V", false);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/systems/RenderSystem"),
                    mm("com/mojang/blaze3d/systems/RenderSystem", "defaultBlendFunc"), "()V", false);
            }
            // else: 1.21.5 — no nextStratum yet and enableBlend was removed with the
            // RenderPipeline rework; GuiGraphics manages blend state itself, emit nothing.
        } else {
            // 1.8-1.14: GlStateManager.enableBlend()
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/GlStateManager"),
                mmGsm("enableBlend"), "()V", false);
        }

        // ======= CLICK DETECTION (isolated try-catch) =======
        net.bytebuddy.jar.asm.Label afterClick = new net.bytebuddy.jar.asm.Label();
        mv.visitLabel(clickTryStart);

        // Get GLFW window handle
        mv.visitLdcInsn("trapgaint.glfw.window");
        mv.visitLdcInsn("0");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "parseLong",
            "(Ljava/lang/String;)J", false);
        mv.visitVarInsn(Opcodes.LSTORE, 11);

        // Skip if no window
        mv.visitVarInsn(Opcodes.LLOAD, 11);
        mv.visitInsn(Opcodes.LCONST_0);
        mv.visitInsn(Opcodes.LCMP);
        mv.visitJumpInsn(Opcodes.IFEQ, clickTryEnd);

        // Get mouse button state: GLFW.glfwGetMouseButton(window, 0)
        mv.visitVarInsn(Opcodes.LLOAD, 11);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/glfw/GLFW", "glfwGetMouseButton",
            "(JI)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 13);

        // Read previous button state
        mv.visitLdcInsn("trapgaint.lmb");
        mv.visitLdcInsn("0");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 14);

        // Update button state property
        mv.visitLdcInsn("trapgaint.lmb");
        mv.visitVarInsn(Opcodes.ILOAD, 13);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf",
            "(I)Ljava/lang/String;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);

        // Detect press transition: lmb==1 && prev=="0"
        mv.visitVarInsn(Opcodes.ILOAD, 13);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, clickTryEnd);
        mv.visitVarInsn(Opcodes.ALOAD, 14);
        mv.visitLdcInsn("0");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
            "(Ljava/lang/Object;)Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, clickTryEnd);

        // --- CLICK DETECTED: get cursor position ---
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/BufferUtils", "createDoubleBuffer",
            "(I)Ljava/nio/DoubleBuffer;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 15);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/BufferUtils", "createDoubleBuffer",
            "(I)Ljava/nio/DoubleBuffer;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 16);
        mv.visitVarInsn(Opcodes.LLOAD, 11);
        mv.visitVarInsn(Opcodes.ALOAD, 15);
        mv.visitVarInsn(Opcodes.ALOAD, 16);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/glfw/GLFW", "glfwGetCursorPos",
            "(JLjava/nio/DoubleBuffer;Ljava/nio/DoubleBuffer;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 15);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/DoubleBuffer", "get", "(I)D", false);
        mv.visitVarInsn(Opcodes.DSTORE, 17);
        mv.visitVarInsn(Opcodes.ALOAD, 16);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/DoubleBuffer", "get", "(I)D", false);
        mv.visitVarInsn(Opcodes.DSTORE, 19);

        // Get window size for coordinate conversion
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/BufferUtils", "createIntBuffer",
            "(I)Ljava/nio/IntBuffer;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 21);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/BufferUtils", "createIntBuffer",
            "(I)Ljava/nio/IntBuffer;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 22);
        mv.visitVarInsn(Opcodes.LLOAD, 11);
        mv.visitVarInsn(Opcodes.ALOAD, 21);
        mv.visitVarInsn(Opcodes.ALOAD, 22);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/lwjgl/glfw/GLFW", "glfwGetWindowSize",
            "(JLjava/nio/IntBuffer;Ljava/nio/IntBuffer;)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 21);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/IntBuffer", "get", "(I)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 23);
        mv.visitVarInsn(Opcodes.ALOAD, 22);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/IntBuffer", "get", "(I)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 24);

        // Convert cursor to GUI coordinates: mouseX = (int)(rawX * guiWidth / winW)
        mv.visitVarInsn(Opcodes.DLOAD, 17);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitInsn(Opcodes.I2D);
        mv.visitInsn(Opcodes.DMUL);
        mv.visitVarInsn(Opcodes.ILOAD, 23);
        mv.visitInsn(Opcodes.I2D);
        mv.visitInsn(Opcodes.DDIV);
        mv.visitInsn(Opcodes.D2I);
        mv.visitVarInsn(Opcodes.ISTORE, 25);
        mv.visitVarInsn(Opcodes.DLOAD, 19);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitInsn(Opcodes.I2D);
        mv.visitInsn(Opcodes.DMUL);
        mv.visitVarInsn(Opcodes.ILOAD, 24);
        mv.visitInsn(Opcodes.I2D);
        mv.visitInsn(Opcodes.DDIV);
        mv.visitInsn(Opcodes.D2I);
        mv.visitVarInsn(Opcodes.ISTORE, 26);

        // If scaled, convert GUI coords to virtual coords (divide by scale = multiply by 960/guiW)
        net.bytebuddy.jar.asm.Label skipVC = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ILOAD, 9);
        mv.visitJumpInsn(Opcodes.IFEQ, skipVC);
        mv.visitVarInsn(Opcodes.ILOAD, 25);
        mv.visitIntInsn(Opcodes.SIPUSH, 960);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 25);
        mv.visitVarInsn(Opcodes.ILOAD, 26);
        mv.visitIntInsn(Opcodes.SIPUSH, 960);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 26);
        mv.visitLabel(skipVC);

        // ======= HUB CLICK DETECTION =======
        net.bytebuddy.jar.asm.Label notHubClick = new net.bytebuddy.jar.asm.Label();
        mv.visitLdcInsn("trapgaint.modmenu");
        mv.visitLdcInsn("false");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitLdcInsn("hub");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
            "(Ljava/lang/Object;)Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, notHubClick);

        // Hub: check click on "TRAPGAINT SETTINGS" button (175,118)-(305,142)
        mv.visitVarInsn(Opcodes.ILOAD, 25);
        mv.visitVarInsn(Opcodes.ILOAD, 6);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitVarInsn(Opcodes.ISTORE, 27);
        mv.visitVarInsn(Opcodes.ILOAD, 26);
        mv.visitVarInsn(Opcodes.ILOAD, 7);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitVarInsn(Opcodes.ISTORE, 28);
        // Check "TRAPGAINT SETTINGS" button
        net.bytebuddy.jar.asm.Label checkHudBtn = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ILOAD, 27);
        mv.visitIntInsn(Opcodes.SIPUSH, 175);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, checkHudBtn);
        mv.visitVarInsn(Opcodes.ILOAD, 27);
        mv.visitIntInsn(Opcodes.SIPUSH, 305);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, checkHudBtn);
        mv.visitVarInsn(Opcodes.ILOAD, 28);
        mv.visitIntInsn(Opcodes.SIPUSH, 118);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, checkHudBtn);
        mv.visitVarInsn(Opcodes.ILOAD, 28);
        mv.visitIntInsn(Opcodes.SIPUSH, 142);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, checkHudBtn);
        // Click on TRAPGAINT SETTINGS — switch to mods view
        mv.visitLdcInsn("trapgaint.modmenu");
        mv.visitLdcInsn("mods");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitJumpInsn(Opcodes.GOTO, clickTryEnd);
        // Check "HUD EDITOR" button (175,146)-(305,170)
        mv.visitLabel(checkHudBtn);
        mv.visitVarInsn(Opcodes.ILOAD, 27);
        mv.visitIntInsn(Opcodes.SIPUSH, 175);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, clickTryEnd);
        mv.visitVarInsn(Opcodes.ILOAD, 27);
        mv.visitIntInsn(Opcodes.SIPUSH, 305);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, clickTryEnd);
        mv.visitVarInsn(Opcodes.ILOAD, 28);
        mv.visitIntInsn(Opcodes.SIPUSH, 146);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, clickTryEnd);
        mv.visitVarInsn(Opcodes.ILOAD, 28);
        mv.visitIntInsn(Opcodes.SIPUSH, 170);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, clickTryEnd);
        // Click on HUD EDITOR — open the draggable HUD editor overlay
        mv.visitLdcInsn("trapgaint.modmenu");
        mv.visitLdcInsn("hudedit");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitJumpInsn(Opcodes.GOTO, clickTryEnd);

        mv.visitLabel(notHubClick);

        // Modern versions (>=1.16): mods-panel clicks are handled Java-side by
        // HudMods.renderMenu via GLFW polling — the ASM grid below stays legacy-only.
        if (mcVersionNum < 11600) {
        // ======= MODS CLICK DETECTION =======
        // Hit test: relative to card grid origin (menuX+0, menuY+26)
        mv.visitVarInsn(Opcodes.ILOAD, 25);
        mv.visitVarInsn(Opcodes.ILOAD, 6);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitVarInsn(Opcodes.ISTORE, 27);
        mv.visitVarInsn(Opcodes.ILOAD, 26);
        mv.visitVarInsn(Opcodes.ILOAD, 7);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitIntInsn(Opcodes.BIPUSH, 26);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitVarInsn(Opcodes.ISTORE, 28);

        // Bounds check
        mv.visitVarInsn(Opcodes.ILOAD, 27);
        mv.visitJumpInsn(Opcodes.IFLT, clickTryEnd);
        mv.visitVarInsn(Opcodes.ILOAD, 28);
        mv.visitJumpInsn(Opcodes.IFLT, clickTryEnd);

        // col = relX / 160 (cardW=160, no gap), row = relY / 112 (cardH=112, no gap)
        mv.visitVarInsn(Opcodes.ILOAD, 27);
        mv.visitIntInsn(Opcodes.SIPUSH, 160);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 29);
        mv.visitVarInsn(Opcodes.ILOAD, 28);
        mv.visitIntInsn(Opcodes.BIPUSH, 112);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitVarInsn(Opcodes.ISTORE, 30);

        // Check col < 3 && row < 2
        mv.visitVarInsn(Opcodes.ILOAD, 29);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, clickTryEnd);
        mv.visitVarInsn(Opcodes.ILOAD, 30);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, clickTryEnd);

        // Check within card (no gaps, so any position in cell is valid)
        mv.visitVarInsn(Opcodes.ILOAD, 27);
        mv.visitVarInsn(Opcodes.ILOAD, 29);
        mv.visitIntInsn(Opcodes.SIPUSH, 160);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitIntInsn(Opcodes.SIPUSH, 160);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, clickTryEnd);
        mv.visitVarInsn(Opcodes.ILOAD, 28);
        mv.visitVarInsn(Opcodes.ILOAD, 30);
        mv.visitIntInsn(Opcodes.BIPUSH, 112);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitIntInsn(Opcodes.BIPUSH, 112);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, clickTryEnd);

        // Card index = map grid position to actual card index
        // Grid: 0→1, 1→0, 2→2, 3→5, 4→3, 5→4
        mv.visitVarInsn(Opcodes.ILOAD, 30);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitVarInsn(Opcodes.ILOAD, 29);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ISTORE, 31);
        mv.visitVarInsn(Opcodes.ILOAD, 31);
        mv.visitIntInsn(Opcodes.BIPUSH, 6);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, clickTryEnd);

        // Map grid index to card property index
        net.bytebuddy.jar.asm.Label map0 = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label map1 = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label map2 = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label map3 = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label map4 = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label map5 = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label mapDone = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ILOAD, 31);
        mv.visitTableSwitchInsn(0, 5, clickTryEnd, map0, map1, map2, map3, map4, map5);
        mv.visitLabel(map0); mv.visitInsn(Opcodes.ICONST_1); mv.visitJumpInsn(Opcodes.GOTO, mapDone);
        mv.visitLabel(map1); mv.visitInsn(Opcodes.ICONST_0); mv.visitJumpInsn(Opcodes.GOTO, mapDone);
        mv.visitLabel(map2); mv.visitInsn(Opcodes.ICONST_2); mv.visitJumpInsn(Opcodes.GOTO, mapDone);
        mv.visitLabel(map3); mv.visitInsn(Opcodes.ICONST_5); mv.visitJumpInsn(Opcodes.GOTO, mapDone);
        mv.visitLabel(map4); mv.visitInsn(Opcodes.ICONST_3); mv.visitJumpInsn(Opcodes.GOTO, mapDone);
        mv.visitLabel(map5); mv.visitInsn(Opcodes.ICONST_4); mv.visitJumpInsn(Opcodes.GOTO, mapDone);
        mv.visitLabel(mapDone);
        mv.visitVarInsn(Opcodes.ISTORE, 31);

        // Build property name: "trapgaint.mod." + cardIdx
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("trapgaint.mod.");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>",
            "(Ljava/lang/String;)V", false);
        mv.visitVarInsn(Opcodes.ILOAD, 31);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(I)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
            "()Ljava/lang/String;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 32);

        // Default: "true" for idx 0,1,2,5 — "false" for idx 3,4
        net.bytebuddy.jar.asm.Label defFalse = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label afterDef = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ILOAD, 31);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, defFalse);
        mv.visitVarInsn(Opcodes.ILOAD, 31);
        mv.visitInsn(Opcodes.ICONST_4);
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, defFalse);
        mv.visitLdcInsn("true");
        mv.visitJumpInsn(Opcodes.GOTO, afterDef);
        mv.visitLabel(defFalse);
        mv.visitLdcInsn("false");
        mv.visitLabel(afterDef);
        mv.visitVarInsn(Opcodes.ASTORE, 33);

        // Get current value and toggle
        mv.visitVarInsn(Opcodes.ALOAD, 32);
        mv.visitVarInsn(Opcodes.ALOAD, 33);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitLdcInsn("true");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
            "(Ljava/lang/Object;)Z", false);
        net.bytebuddy.jar.asm.Label setTrue = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label afterToggle = new net.bytebuddy.jar.asm.Label();
        mv.visitJumpInsn(Opcodes.IFEQ, setTrue);
        mv.visitVarInsn(Opcodes.ALOAD, 32);
        mv.visitLdcInsn("false");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitJumpInsn(Opcodes.GOTO, afterToggle);
        mv.visitLabel(setTrue);
        mv.visitVarInsn(Opcodes.ALOAD, 32);
        mv.visitLdcInsn("true");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(afterToggle);
        } // end legacy-only mods click detection

        mv.visitLabel(clickTryEnd);
        mv.visitJumpInsn(Opcodes.GOTO, afterClick);
        mv.visitLabel(clickCatch);
        mv.visitInsn(Opcodes.POP);
        mv.visitLabel(afterClick);

        // ======= STATE BRANCH: hub vs mods =======
        net.bytebuddy.jar.asm.Label notHubRender = new net.bytebuddy.jar.asm.Label();
        net.bytebuddy.jar.asm.Label afterRender = new net.bytebuddy.jar.asm.Label();
        mv.visitLdcInsn("trapgaint.modmenu");
        mv.visitLdcInsn("false");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        mv.visitLdcInsn("hub");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
            "(Ljava/lang/Object;)Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, notHubRender);

        // ======= HUB SCREEN RENDERING =======
        // Light dim backdrop, matching HudMods.renderMenu (0x30000000): the
        // buttons below are wireframes, so the world has to stay readable.
        emitFill(mv, g, -500, -500, 980, 1000, 0x30000000);
        // Dragon logo — centered (HUB_LOGO_UNITS square, iconsNeedRegister sizes
        // the texture to whatever that is in physical pixels)
        emitIconFromProperty(mv, g, "trapgaint.icon.6",
            240 - HUB_LOGO_UNITS / 2, 40, HUB_LOGO_UNITS, HUB_LOGO_UNITS);
        // "TRAPGAINT SETTINGS" — transparent body, 1px 0x35FFFFFF outline, the
        // same wireframe card the mods menu draws with outlineRect().
        emitFill(mv, g, 175, 118, 305, 119, 0x35FFFFFF);
        emitFill(mv, g, 175, 141, 305, 142, 0x35FFFFFF);
        emitFill(mv, g, 175, 119, 176, 141, 0x35FFFFFF);
        emitFill(mv, g, 304, 119, 305, 141, 0x35FFFFFF);
        // Button text
        emitCenteredText(mv, g, f, "TRAPGAINT SETTINGS", 240, 126, 0xFFFFFFFF);
        // "HUD EDITOR" button — same style, below
        emitFill(mv, g, 175, 146, 305, 147, 0x35FFFFFF);
        emitFill(mv, g, 175, 169, 305, 170, 0x35FFFFFF);
        emitFill(mv, g, 175, 147, 176, 169, 0x35FFFFFF);
        emitFill(mv, g, 304, 147, 305, 169, 0x35FFFFFF);
        emitCenteredText(mv, g, f, "HUD EDITOR", 240, 154, 0xFFFFFFFF);

        mv.visitJumpInsn(Opcodes.GOTO, afterRender);
        mv.visitLabel(notHubRender);

        // Modern versions (>=1.16): the mods panel is rendered Java-side by
        // HudMods.renderMenu (paged grid, all Phase-1 mods). ASM panel is legacy-only.
        if (mcVersionNum < 11600) {
        // ======= MODS PANEL RENDERING =======
        // Blur-like overlay
        emitFill(mv, g, -500, -500, 980, 1000, 0x55000000);
        // Header bar — transparent with black tint
        emitFill(mv, g, 0, 0, 480, 26, 0x88000000);

        // Category tabs in header — centered
        // ALL tab (selected)
        emitFill(mv, g, 111, 5, 151, 21, 0xFF5B7CFA);
        emitCenteredText(mv, g, f, "ALL", 131, 9, 0xFFFFFFFF);
        // NEW tab
        emitFill(mv, g, 155, 5, 195, 21, 0x88000000);
        emitFill(mv, g, 155, 5, 195, 6, 0x22FFFFFF);
        emitFill(mv, g, 155, 20, 195, 21, 0x22FFFFFF);
        emitFill(mv, g, 155, 6, 156, 20, 0x22FFFFFF);
        emitFill(mv, g, 194, 6, 195, 20, 0x22FFFFFF);
        emitCenteredText(mv, g, f, "NEW", 175, 9, 0xFFCCCCCC);
        // HUD tab
        emitFill(mv, g, 199, 5, 239, 21, 0x88000000);
        emitFill(mv, g, 199, 5, 239, 6, 0x22FFFFFF);
        emitFill(mv, g, 199, 20, 239, 21, 0x22FFFFFF);
        emitFill(mv, g, 199, 6, 200, 20, 0x22FFFFFF);
        emitFill(mv, g, 238, 6, 239, 20, 0x22FFFFFF);
        emitCenteredText(mv, g, f, "HUD", 219, 9, 0xFFCCCCCC);
        // SERVER tab
        emitFill(mv, g, 243, 5, 297, 21, 0x88000000);
        emitFill(mv, g, 243, 5, 297, 6, 0x22FFFFFF);
        emitFill(mv, g, 243, 20, 297, 21, 0x22FFFFFF);
        emitFill(mv, g, 243, 6, 244, 20, 0x22FFFFFF);
        emitFill(mv, g, 296, 6, 297, 20, 0x22FFFFFF);
        emitCenteredText(mv, g, f, "SERVER", 270, 9, 0xFFCCCCCC);
        // MECHANIC tab
        emitFill(mv, g, 301, 5, 369, 21, 0x88000000);
        emitFill(mv, g, 301, 5, 369, 6, 0x22FFFFFF);
        emitFill(mv, g, 301, 20, 369, 21, 0x22FFFFFF);
        emitFill(mv, g, 301, 6, 302, 20, 0x22FFFFFF);
        emitFill(mv, g, 368, 6, 369, 20, 0x22FFFFFF);
        emitCenteredText(mv, g, f, "MECHANIC", 335, 9, 0xFFCCCCCC);

        // Body — no background, cards fill it
        // Card grid: 3x2, no gaps, origin=(0, 26), cardW=160, cardH=112
        // Icon indices: 0=armour-hud, 1=portion, 2=ping, 3=cps, 4=keystroke, 5=co-ordinate
        emitCard(mv, g, f, "Panorama", "portion", 1, true, 0, 26, 160, 112, 68, 38);
        emitCard(mv, g, f, "HUD", "armour-hud", 0, true, 160, 26, 160, 112, 70, 38);
        emitCard(mv, g, f, "Chat", "ping", 2, true, 320, 26, 160, 112, 40, 40);
        emitCard(mv, g, f, "Minimap", "co-ordinate", 5, true, 0, 138, 160, 112, 40, 40);
        emitCard(mv, g, f, "FPS", "cps", 3, false, 160, 138, 160, 112, 40, 40);
        emitCard(mv, g, f, "Coords", "keystroke", 4, false, 320, 138, 160, 112, 40, 40);
        } // end legacy-only mods panel rendering

        mv.visitLabel(afterRender);

        // Pop PoseStack if scaled
        net.bytebuddy.jar.asm.Label skipPop = new net.bytebuddy.jar.asm.Label();
        mv.visitVarInsn(Opcodes.ILOAD, 9);
        mv.visitJumpInsn(Opcodes.IFEQ, skipPop);
        if (mcVersionNum >= 12106) {
            // 1.21.6+: Matrix3x2fStack.popMatrix()
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/joml/Matrix3x2fStack", "popMatrix",
                "()Lorg/joml/Matrix3x2fStack;", false);
            mv.visitInsn(Opcodes.POP);
        } else if (mcVersionNum >= 11600) {
            // 1.16-1.21.5: PoseStack.popPose()
            mv.visitVarInsn(Opcodes.ALOAD, 8);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, mc("com/mojang/blaze3d/vertex/PoseStack"),
                mm("com/mojang/blaze3d/vertex/PoseStack", "popPose"), "()V", false);
        } else {
            // 1.8-1.15: GlStateManager.popMatrix()
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, mc("com/mojang/blaze3d/platform/GlStateManager"),
                mmGsm("popMatrix"), "()V", false);
        }
        mv.visitLabel(skipPop);

        mv.visitLabel(tryEnd);
        mv.visitLabel(done);
        mv.visitInsn(Opcodes.RETURN);

        mv.visitLabel(catchHandler);
        mv.visitVarInsn(Opcodes.ASTORE, 11);
        mv.visitVarInsn(Opcodes.ALOAD, 11);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "err", "Ljava/io/PrintStream;");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Throwable", "printStackTrace",
            "(Ljava/io/PrintStream;)V", false);
        mv.visitInsn(Opcodes.RETURN);

        mv.visitMaxs(10, 35);
        mv.visitEnd();
    }

    // Java 8-compatible replacement for InputStream.readAllBytes() (Java 9+).
    // The agent must load on every MC runtime (Java 8 for 1.8-1.16.5, Java 16/17
    // for 1.17-1.20.4, Java 21 for 1.20.5+), so it is compiled to Java 8 bytecode
    // and must not reference post-8 JDK APIs.
    private static byte[] readAllBytesCompat(java.io.InputStream is) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /**
     * Copy one bundled image to the temp cache only when its JAR entry changed.
     * JarEntry CRC/size metadata avoids decoding and rewriting roughly 20 MB of
     * panorama/icon PNGs on every launch. Returns true when a fresh copy was made.
     */
    private static boolean copyBundledResourceIfChanged(String resourcePath, java.io.File output)
            throws java.io.IOException {
        java.net.URL url = ClassLoader.getSystemResource(resourcePath);
        if (url == null) url = TrapGaintClientAgent.class.getResource("/" + resourcePath);
        if (url == null) return false;

        String stamp = resourceStamp(url);
        java.io.File stampFile = new java.io.File(output.getPath() + ".stamp");
        if (output.isFile() && stamp.equals(readTextFile(stampFile))) return false;

        java.net.URLConnection connection = url.openConnection();
        connection.setUseCaches(false);
        java.io.InputStream input = connection.getInputStream();
        byte[] data;
        try {
            data = readAllBytesCompat(input);
        } finally {
            input.close();
        }

        java.io.File parent = output.getParentFile();
        if (parent != null) parent.mkdirs();
        java.io.File temporary = new java.io.File(output.getPath() + ".tmp-"
            + Long.toHexString(System.nanoTime()));
        java.io.FileOutputStream out = new java.io.FileOutputStream(temporary);
        try {
            out.write(data);
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (output.exists() && !temporary.renameTo(output)) {
            // Unix rename replaces atomically; Windows requires the old file to
            // be removed first. A failed replacement must never leave a partial
            // destination behind.
            if (!output.delete() || !temporary.renameTo(output)) {
                temporary.delete();
                throw new java.io.IOException("could not replace " + output);
            }
        } else if (!output.exists() && !temporary.renameTo(output)) {
            temporary.delete();
            throw new java.io.IOException("could not install " + output);
        }
        writeTextFile(stampFile, stamp);
        return true;
    }

    private static String resourceStamp(java.net.URL url) throws java.io.IOException {
        java.net.URLConnection connection = url.openConnection();
        connection.setUseCaches(false);
        if (connection instanceof java.net.JarURLConnection) {
            java.util.jar.JarEntry entry =
                ((java.net.JarURLConnection) connection).getJarEntry();
            if (entry != null) {
                // CRC and size identify the payload; ZIP timestamps change on
                // every rebuild and would force a needless multi-megabyte copy.
                return "jar|" + entry.getCrc() + "|" + entry.getSize();
            }
        }
        return url.toExternalForm() + "|" + connection.getContentLengthLong()
            + "|" + connection.getLastModified();
    }

    private static String readTextFile(java.io.File file) {
        if (!file.isFile()) return "";
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            try {
                return new String(readAllBytesCompat(in), "UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeTextFile(java.io.File file, String text) throws java.io.IOException {
        java.io.FileOutputStream out = new java.io.FileOutputStream(file);
        try {
            out.write(text.getBytes("UTF-8"));
            out.getFD().sync();
        } finally {
            out.close();
        }
    }

    /** Called from bytecode injected at the start of Main.main: forces the
     *  --versionType launch argument to "release" so vanilla never renders the
     *  bottom-left "Minecraft <ver>/<type>" watermark in-game. */
    public static void fixVersionTypeArgs(String[] args) {
        try {
            if (args == null) return;
            for (int i = 0; i < args.length - 1; i++) {
                if ("--versionType".equals(args[i]) && !"release".equals(args[i + 1])) {
                    debugLog("[TrapGaint] versionType '" + args[i + 1] + "' -> 'release'");
                    args[i + 1] = "release";
                }
            }
        } catch (Throwable ignored) {}
    }

    static void debugLog(String msg) {
        try {
            String home = System.getProperty("user.home");
            java.io.File f = new java.io.File(home, "trapgaint_debug.log");
            java.io.FileWriter fw = new java.io.FileWriter(f, true);
            fw.write(msg + "\n");
            fw.close();
            System.err.println(msg);
        } catch (Exception ignored) {}
    }

    private static boolean discoveryEnabled() {
        return "true".equals(System.getProperty("trapgaint.debug.discovery"));
    }

    private static boolean isLogoDrawCall(String owner, String name, String desc) {
        // IMPORTANT: the panorama renderer (PanoramaRenderer / RotatingCubeMapRenderer)
        // is intentionally NOT treated as a logo. On 1.14.4-1.21 the TitleScreen calls
        // panorama.render(...) directly inside its own render method, so suppressing it
        // here blanks the whole title background (black home screen). The panorama is
        // re-skinned via pickFaceStream / loadFace, so we must let it render normally.
        // Only the actual Mojang/Minecraft logo (LogoRenderer/LogoDrawer) is suppressed.
        if (isNamedClass(owner, "net/minecraft/client/gui/components/LogoRenderer")) {
            String logoRender = mm("net/minecraft/client/gui/components/LogoRenderer", "renderLogo");
            if ((name.equals("renderLogo") || name.equals(logoRender)) && desc.endsWith(")V")) {
                return true;
            }
        }
        if (name.equals("draw") || name.equals("method_32682") || name.equals("m_232529_") || name.equals("render") || name.equals("renderLogo")) {
            if (LOGO_DRAWER_CLASSES.stream().anyMatch(c -> owner.replace('/', '.').equals(c) || owner.equals(c.replace('.', '/')))) {
                return true;
            }
            if (desc.contains("IF)V") || desc.contains("IIF)V")) {
                if (owner.contains("LogoDrawer") || owner.contains("LogoRenderer") || owner.contains("class_6320")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * True for TitleScreen's inline text-draw helper calls on 1.14.4-1.19.x:
     * drawString/drawCenteredString taking a raw String, e.g.
     * 1.14.4  drawString:(Lcyu;Ljava/lang/String;III)V           (names unobfuscated)
     * 1.16.5  b:(Ldfm;Ldku;Ljava/lang/String;III)V  INVOKESTATIC on the TitleScreen itself
     * 1.19.4  b:(Lehe;Lenp;Ljava/lang/String;III)V
     * These draw the bottom-left version line, bottom-right copyright, and splash.
     * Modern (1.20+) TitleScreens pass Component objects, so the String descriptor
     * never matches and this is a no-op there.
     */
    private static boolean isTitleTextDrawCall(String selfInternal, String owner, String name, String desc) {
        if (!desc.endsWith("Ljava/lang/String;III)V")) return false;
        // The draw helper lives on GuiComponent pre-1.20 and on GuiGraphics from 1.20
        // on (1.21.10+ moved the version line to GuiGraphics.drawString(String,...));
        // Screen delegates to both. Accept the call on any of them, plus static
        // helpers on the TitleScreen class itself (1.16.x compiles them as INVOKESTATIC).
        if (!(owner.equals(selfInternal)
                || owner.equals(mc("net/minecraft/client/gui/GuiComponent"))
                || owner.equals(mc("net/minecraft/client/gui/GuiGraphics"))
                || owner.equals(mc("net/minecraft/client/gui/screens/Screen")))) return false;
        return name.equals("drawString") || name.equals("drawCenteredString")
            || name.equals(mm("net/minecraft/client/gui/GuiComponent", "drawString"))
            || name.equals(mm("net/minecraft/client/gui/GuiComponent", "drawCenteredString"))
            || name.equals(mm("net/minecraft/client/gui/GuiGraphics", "drawString"))
            || name.equals(mm("net/minecraft/client/gui/GuiGraphics", "drawCenteredString"));
    }

    private static boolean isSplashRenderCall(String owner, String name, String desc) {
        if (isNamedClass(owner, "net/minecraft/client/gui/components/SplashRenderer")) {
            String splashRender = mm("net/minecraft/client/gui/components/SplashRenderer", "render");
            if (name.equals("render") || name.equals(splashRender)) return true;
        }
        if (name.equals("render") || name.equals("method_19826") || name.equals("m_232527_")) {
            if (SPLASH_TEXT_CLASSES.stream().anyMatch(c -> owner.replace('/', '.').equals(c) || owner.equals(c.replace('.', '/')))) {
                return true;
            }
            if (owner.contains("SplashText") || owner.contains("SplashRenderer") || owner.contains("class_4274")) {
                return true;
            }
        }
        return false;
    }

    private static int countArgSlots(String desc) {
        int count = 0;
        int i = 1; // skip '('
        while (i < desc.length() && desc.charAt(i) != ')') {
            char c = desc.charAt(i);
            if (c == 'L') {
                count++;
                while (i < desc.length() && desc.charAt(i) != ';') i++;
                i++;
            } else if (c == '[') {
                i++;
                if (i < desc.length() && desc.charAt(i) == 'L') {
                    count++;
                    while (i < desc.length() && desc.charAt(i) != ';') i++;
                    i++;
                } else {
                    count++;
                    i++;
                }
            } else if (c == 'D' || c == 'J') {
                count += 2; // long/double take 2 slots
                i++;
            } else {
                count++;
                i++;
            }
        }
        return count;
    }

    /**
     * Maps a resource path to the override file (inside trapgaint.icons.dir) that
     * should replace it, or null for no override. Shared by the modern
     * MultiPackResourceManager hook (tryFontOverride) and the legacy
     * VanillaPackResources hook (tryStreamOverride).
     */
    static String resolveResourceOverride(String path) {
        return resolveResourceOverride(path, false);
    }

    /**
     * nametagOnly stops the answer at the nametag glyph resources. The
     * VanillaPackResources hook sets it on 1.14/1.15, where the pack class is
     * recognised by a marker string instead of by name: the logo and font
     * replacements are cut for the 1.16+ texture layouts, so serving them off a
     * structural match would repaint those screens wrong. The glyph texture is
     * self-describing (its own font provider states its size), so it is safe on
     * any version that can read a bitmap provider at all.
     */
    static String resolveResourceOverride(String path, boolean nametagOnly) {
        if (path == null) return null;
        // A .mcmeta sibling is a separate resource the game parses as JSON, so an
        // image would fail the very texture it describes. Only the resource itself
        // is ours to answer for; vanilla keeps its own metadata.
        if (path.endsWith(".mcmeta")) return null;
        if ("true".equals(System.getProperty("trapgaint.nametag.internal"))) {
            if (path.contains("font/default.json")) return "trapgaint_nametag_default.json";
            if (path.contains("textures/font/trapgaint_nametag.png")) {
                return "trapgaint_nametag.png";
            }
        }
        if (nametagOnly) return null;
        if (path.contains("textures/font/")) {
            if (path.contains("ascii.png")) return "font-ascii.png";
            if (path.contains("accented.png")) return "font-accented.png";
            if (path.contains("nonlatin_european.png")) return "font-nonlatin.png";
            return null;
        }
        // Mojang Studios loading-screen logo -> dragon (1.16+ mojangstudios.png,
        // 1.14-1.15 mojang.png). Uses the split-atlas-packed variant, NOT the flat
        // new-dragon.png, because the loading screen slices this texture in half.
        if (path.contains("mojangstudios.png") || path.contains("mojang.png")) {
            return "mojang-logo.png";
        }
        // Title-screen MINECRAFT logo + "Java Edition" banner: on 1.14.4-1.19.3 these
        // are inline blits in TitleScreen.render (no LogoRenderer to suppress), so
        // blank them at the texture level to match what 26.x looks like.
        if (path.contains("textures/gui/title/minecraft.png")
                || path.contains("textures/gui/title/edition.png")) {
            return "transparent.png";
        }
        return null;
    }

    /**
     * Writes iconDir/mojang-logo.png: the dragon (new-dragon.png) pre-arranged into
     * the vanilla Mojang-logo split-atlas layout so the loading screen renders it
     * whole instead of slicing it in half.
     *
     * Vanilla mojangstudios.png is 512x512 and is drawn as two tiles: the texture's
     * top half (rows 0..256) goes to the LEFT on-screen tile, the bottom half
     * (rows 256..512) to the RIGHT tile, and the tiles abut at screen center. So a
     * logo that should read continuously left-to-right must have its LEFT visual
     * half in the texture's top region and its RIGHT visual half in the bottom
     * region. We fit the dragon (aspect-preserved) into a 4:1 canvas, split it down
     * the middle, and stack the two halves.
     */
    // ======================= hub logo sizing =======================

    /** Hub logo edge in the menu's coordinate space: virtual units while the
     *  960-wide space is active, raw GUI pixels in the fallback path. */
    static final int HUB_LOGO_UNITS = 70;

    private static int hubLogoPx = 0;   // pixel edge of the registered texture
    private static java.lang.reflect.Method mGlfwContext, mGlfwFramebuffer;
    private static java.lang.reflect.Method mSetFilter;
    private static boolean glfwSizeBroken = false;
    private static boolean smoothBroken = false;

    /**
     * Gate for the generated screen renderer's icon-registration block: true on the
     * first hub frame, and again whenever the logo's on-screen size has drifted far
     * enough from the texture's pixel size to be worth a re-upload (window resize,
     * fullscreen toggle, GUI-scale change). Resizes menu-dragon.png before returning
     * true, so the registration that follows reads a file that matches the draw.
     *
     * @param screen    the screen/Gui instance, used only for its class loader
     * @param guiWidth  Minecraft's GUI-scaled width
     * @param scaleFlag 1 when the renderer's 960-wide virtual space is active
     */
    public static boolean iconsNeedRegister(Object screen, int guiWidth, int scaleFlag) {
        try {
            int want = hubLogoTargetPx(screen, guiWidth, scaleFlag);
            if (hubLogoPx == 0) {
                // First hub frame of the session. menu-dragon.png is whatever premain
                // or an earlier session left in the temp dir, so measure it from the
                // PNG header rather than assume, and only rewrite when it is off.
                String dir = System.getProperty("trapgaint.icons.dir");
                int have = dir == null ? 0 : pngWidth(new java.io.File(dir, "menu-dragon.png"));
                hubLogoPx = have > 0 ? have : 280;
                if (want > 0 && offBy(want, hubLogoPx) && writeMenuDragon(want)) hubLogoPx = want;
                return true;
            }
            if (want > 0 && offBy(want, hubLogoPx) && writeMenuDragon(want)) {
                hubLogoPx = want;
                return true;   // re-register so the resized file gets uploaded
            }
            return false;
        } catch (Throwable t) {
            debugLog("[TrapGaint] iconsNeedRegister failed: " + t);
            boolean first = hubLogoPx == 0;
            hubLogoPx = 280;
            return first;      // never lose the icons over a sizing problem
        }
    }

    /** True when the two sizes differ by more than an eighth — enough to see, and
     *  wide enough that window dragging cannot thrash the texture upload. */
    private static boolean offBy(int want, int have) {
        return want * 8 > have * 9 || want * 9 < have * 8;
    }

    /** Physical pixels the hub logo covers, or 0 when the framebuffer size is unknown. */
    private static int hubLogoTargetPx(Object screen, int guiWidth, int scaleFlag) {
        int fbW = framebufferWidth(screen);
        if (fbW <= 0 || guiWidth <= 0) return 0;
        // Scaled path: one virtual unit is fbW/960 physical pixels. Fallback path:
        // the menu is drawn in raw GUI pixels, so one unit is fbW/guiWidth.
        int span = scaleFlag != 0 ? 960 : guiWidth;
        long px = (long) HUB_LOGO_UNITS * fbW / span;
        if (px < 64) px = 64;
        if (px > 1024) px = 1024;   // menu-dragon-src.png caps the available detail
        return (int) px;
    }

    private static int framebufferWidth(Object screen) {
        if (glfwSizeBroken) return 0;
        try {
            if (mGlfwContext == null) {
                Class<?> glfw = null;
                if (screen != null) {
                    ClassLoader cl = screen.getClass().getClassLoader();
                    if (cl != null) {
                        try { glfw = cl.loadClass("org.lwjgl.glfw.GLFW"); }
                        catch (Throwable ignored) { /* fall through to this loader */ }
                    }
                }
                if (glfw == null) glfw = Class.forName("org.lwjgl.glfw.GLFW");
                mGlfwContext = glfw.getMethod("glfwGetCurrentContext");
                mGlfwFramebuffer = glfw.getMethod("glfwGetFramebufferSize",
                    long.class, int[].class, int[].class);
            }
            long win = ((Long) mGlfwContext.invoke(null)).longValue();
            if (win == 0L) return 0;
            int[] w = new int[1], h = new int[1];
            mGlfwFramebuffer.invoke(null, Long.valueOf(win), w, h);
            return w[0];
        } catch (Throwable t) {
            glfwSizeBroken = true;
            debugLog("[TrapGaint] framebuffer size unavailable, hub logo keeps its"
                + " default size: " + t);
            return 0;
        }
    }

    /** PNG width straight out of the IHDR header, so measuring a file costs 24 bytes
     *  instead of a full decode. 0 when the file is missing or is not a PNG. */
    private static int pngWidth(java.io.File f) {
        java.io.InputStream in = null;
        try {
            if (!f.isFile()) return 0;
            in = new java.io.FileInputStream(f);
            byte[] b = new byte[24];
            int n = 0;
            while (n < 24) {
                int r = in.read(b, n, 24 - n);
                if (r < 0) return 0;
                n += r;
            }
            if ((b[0] & 0xFF) != 0x89 || b[1] != 'P' || b[2] != 'N' || b[3] != 'G') return 0;
            return ((b[16] & 0xFF) << 24) | ((b[17] & 0xFF) << 16)
                 | ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
        } catch (Throwable t) {
            return 0;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }

    /** Rewrites menu-dragon.png at px square, downscaled from the 1024px refit
     *  source premain leaves next to it (the 3840px original only as a last resort —
     *  decoding it on the render thread costs a visible stall). */
    private static boolean writeMenuDragon(int px) {
        return refitDragon("menu-dragon", px);
    }

    /** Cuts one of the dragon PNGs at px square from the best source available. The hub
     *  logo and the title logo are sized independently, so each gets its own output
     *  file and they never overwrite each other's size. */
    private static boolean refitDragon(String outName, int px) {
        try {
            String dir = System.getProperty("trapgaint.icons.dir");
            if (dir == null) return false;
            java.io.File src = new java.io.File(dir, "menu-dragon-src.png");
            if (!src.isFile()) src = new java.io.File(dir, "new-dragon.png");
            if (!src.isFile()) return false;
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(src);
            if (img == null) return false;
            javax.imageio.ImageIO.write(highQualityScale(img, px, px), "png",
                new java.io.File(dir, outName + ".png"));
            debugLog("[TrapGaint] " + outName + " refit to " + px + "x" + px
                + " from " + src.getName());
            return true;
        } catch (Throwable t) {
            debugLog("[TrapGaint] " + outName + " refit failed: " + t);
            return false;
        }
    }

    /**
     * Turns on bilinear filtering for the hub logo texture. Sizing it to the draw
     * gets a 1:1 blit most of the time, but not always: the 960-wide virtual space
     * puts the quad on fractional pixels, and a resize between registrations or a
     * runtime that hides its framebuffer size leaves a real mismatch — GL_NEAREST
     * renders either as dropped and doubled texel rows.
     * AbstractTexture.setFilter(blur, mipmap) is absent from mappings.json, so it is
     * matched by shape: (boolean, boolean)void is the only such method across the
     * texture hierarchy on 1.14-1.21.5. On 1.21.6+ filtering moved into the render
     * pipeline's sampler with no per-texture setter left, so this is a no-op there.
     */
    public static void smoothIcon(Object tex, int idx) {
        if (tex == null || (idx != 6 && idx != TITLE_LOGO_IDX) || smoothBroken) return;
        try {
            // Resolve once, then reuse: a resize re-registers the logo, and the new
            // texture object needs the same treatment or it drops back to nearest.
            if (mSetFilter == null || !mSetFilter.getDeclaringClass().isInstance(tex)) {
                java.lang.reflect.Method setFilter = null;
                int matches = 0;
                for (java.lang.reflect.Method m : tex.getClass().getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length != 2 || pt[0] != boolean.class || pt[1] != boolean.class
                        || m.getReturnType() != void.class
                        || java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                    matches++;
                    if (setFilter == null || m.getName().equals("setFilter")) setFilter = m;
                }
                if (setFilter == null) {
                    smoothBroken = true;
                    debugLog("[TrapGaint] no (ZZ)V setter on " + tex.getClass().getName()
                        + "; hub logo keeps nearest sampling");
                    return;
                }
                if (matches > 1 && !setFilter.getName().equals("setFilter")) {
                    // Ambiguous shape with no deobfuscated name to break the tie: leave the
                    // texture alone rather than call something else with (true, false).
                    smoothBroken = true;
                    debugLog("[TrapGaint] " + matches + " (ZZ)V candidates on "
                        + tex.getClass().getName() + "; skipping hub logo filter");
                    return;
                }
                mSetFilter = setFilter;
                debugLog("[TrapGaint] hub logo filter -> linear via " + setFilter.getName());
            }
            mSetFilter.invoke(tex, Boolean.TRUE, Boolean.FALSE);   // blur, no mipmaps
        } catch (Throwable t) {
            smoothBroken = true;
            debugLog("[TrapGaint] hub logo filter failed: " + t);
        }
    }

    // ======================= title screen =======================

    /** Icon slot for the title logo: one past the hub's eight, so the two dragons can
     *  be cut to different sizes instead of fighting over menu-dragon.png. */
    static final int TITLE_LOGO_IDX = 8;
    static final String TITLE_LOGO_NAME = "title-dragon";
    /** Breathing room between the logo and the top button, in GUI units. */
    static final int TITLE_LOGO_GAP = 6;
    static final int TITLE_LOGO_MIN = 24, TITLE_LOGO_MAX = 128;

    private static int titleLogoPx = 0;      // pixel edge of the registered texture, -1 = no source
    private static boolean titleLogoArmed = false;
    private static int titleLogoX = 0, titleLogoY = 0;
    private static boolean titleBroken = false;
    private static boolean titleDrawBroken = false;

    /**
     * Per-frame entry point for the generated title renderer: re-stacks the buttons and
     * works out the logo box above them. Returns the logo's edge in GUI units, or 0 to
     * draw nothing (no room, or the layout is unreadable and there is nothing to size
     * against). titleLogoX/titleLogoY carry the position for the same frame.
     */
    public static int titleFrame(Object screen, int guiWidth, int guiHeight) {
        if (titleBroken || screen == null || guiWidth <= 0 || guiHeight <= 0) return 0;
        try {
            if (!isTitleScreen(screen)) return 0;
            int topY = layoutTitle(screen, guiWidth, guiHeight);
            // The buttons are restacked whatever happens to the logo: a blit that will
            // not work on this era is no reason to hand back a broken menu.
            if (titleDrawBroken) return 0;
            // Vanilla's own first-row formula, for a title screen whose widgets we
            // could not read: the logo still gets a sane box.
            if (topY <= 0) topY = guiHeight / 4 + 48;
            int units = topY - 2 * TITLE_LOGO_GAP;
            if (units > guiWidth / 3) units = guiWidth / 3;
            if (units > TITLE_LOGO_MAX) units = TITLE_LOGO_MAX;
            if (units < TITLE_LOGO_MIN) return 0;
            titleLogoX = guiWidth / 2 - units / 2;
            titleLogoY = (topY - units) / 2;
            if (titleLogoY < 1) titleLogoY = 1;
            sizeTitleLogo(screen, guiWidth, units);
            return titleLogoPx > 0 ? units : 0;      // no cut, nothing to blit
        } catch (Throwable t) {
            titleBroken = true;
            debugLog("[TrapGaint] title frame failed, logo and restack off: " + t);
            return 0;
        }
    }

    public static int titleLogoX() { return titleLogoX; }

    private static Class<?> titleYes, titleNo;

    /** Whether this screen is the title screen. The hook is on the base Screen, so it
     *  runs for the pause menu and every inventory too; they are told apart by the
     *  receiver's class - the mapped name on an obfuscated build, the readable one
     *  otherwise - checked up the hierarchy so a mod's own main-menu subclass still
     *  counts. Cached per class, since this is asked every frame. */
    private static boolean isTitleScreen(Object screen) {
        Class<?> c = screen.getClass();
        if (c == titleYes) return true;
        if (c == titleNo) return false;
        String mapped = mc("net/minecraft/client/gui/screens/TitleScreen");
        if (mapped != null) mapped = mapped.replace('/', '.');
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            String n = k.getName();
            if (n.equals(mapped) || n.endsWith("TitleScreen") || n.endsWith("GuiMainMenu")) {
                titleYes = c;
                return true;
            }
        }
        titleNo = c;
        return false;
    }

    public static int titleLogoY() { return titleLogoY; }

    /** Catch handler for the generated title renderer: reports the first failure and
     *  stops asking for the logo, so a blit that cannot work on this build costs one
     *  line in the log instead of one per frame. The button restack keeps running. */
    public static void titleDrawFailed(Throwable t) {
        if (!titleDrawBroken) debugLog("[TrapGaint] title logo draw off: " + t);
        titleDrawBroken = true;
    }

    /** Gate for the generated renderer's registration block: true once after the title
     *  logo PNG has been (re)cut, so the texture upload follows the file. */
    public static boolean titleIconNeedRegister() {
        boolean armed = titleLogoArmed;
        titleLogoArmed = false;
        return armed;
    }

    // The Dark Theme is a multiplier the agent patches into the drawing layer and
    // HudMods switches on for a whole screen pass. The logo is drawn from inside
    // that pass, so it came out dimmed along with the chrome the theme exists to
    // dim - the hub already sidesteps this by turning the theme off while it is
    // open, and the logo needs the same for the length of one blit.
    private static java.lang.reflect.Field titleTintField;
    private static boolean titleTintProbed, titleTintBroken;

    /** Parks the dark theme's multiplier for the logo blit and reports what it was,
     *  or 0 when the theme is off, absent, or unreachable - the value titleTintOn
     *  needs to put it back. The field belongs to whichever class tintTransform
     *  patched, which is not always the one the hook hands us: on 26.x the blits
     *  live in an extractor beside the graphics object. */
    public static int titleTintOff(Object screen) {
        try {
            if (titleTintBroken) return 0;
            if (!titleTintProbed) {
                titleTintProbed = true;
                String owner = System.getProperty("trapgaint.guitint");
                if (owner == null) { titleTintBroken = true; return 0; }
                ClassLoader cl = screen != null ? screen.getClass().getClassLoader() : null;
                if (cl == null) cl = ClassLoader.getSystemClassLoader();
                java.lang.reflect.Field f = Class.forName(owner.replace('/', '.'), false, cl)
                    .getDeclaredField("trapgaint$k");
                f.setAccessible(true);
                titleTintField = f;
                debugLog("[TrapGaint] title logo will bypass the dark theme in " + owner);
            }
            if (titleTintField == null) return 0;
            int k = titleTintField.getInt(null);
            if (k > 0) titleTintField.setInt(null, 0);
            return k;
        } catch (Throwable t) {
            titleTintBroken = true;
            titleTintField = null;
            debugLog("[TrapGaint] title logo cannot bypass the dark theme: " + t);
            return 0;
        }
    }

    /** Hands the multiplier back whatever titleTintOff took off it. A 0 means there
     *  was nothing on, so the theme's own bookkeeping is left exactly as it was. */
    public static void titleTintOn(int k) {
        try {
            if (k > 0 && titleTintField != null) titleTintField.setInt(null, k);
        } catch (Throwable ignored) {}
    }

    /** Keeps title-dragon.png at the logo's real pixel size, the way iconsNeedRegister
     *  does for the hub. Unlike the hub's there is no premain-written default, so the
     *  first title frame of a session always cuts one. */
    private static void sizeTitleLogo(Object screen, int guiWidth, int units) {
        int want = titleLogoTargetPx(screen, guiWidth, units);
        if (titleLogoPx < 0) return;                 // nothing to cut from, asked already
        if (titleLogoPx == 0) {
            String dir = System.getProperty("trapgaint.icons.dir");
            int have = dir == null ? 0
                : pngWidth(new java.io.File(dir, TITLE_LOGO_NAME + ".png"));
            if (have > 0 && !offBy(want, have)) {
                titleLogoPx = have;                  // a previous session left a usable cut
                titleLogoArmed = true;
                return;
            }
            if (refitDragon(TITLE_LOGO_NAME, want)) {
                titleLogoPx = want;
                titleLogoArmed = true;
            } else {
                titleLogoPx = have > 0 ? have : -1;
                titleLogoArmed = have > 0;
            }
            return;
        }
        if (offBy(want, titleLogoPx) && refitDragon(TITLE_LOGO_NAME, want)) {
            titleLogoPx = want;
            titleLogoArmed = true;                   // re-register so the new cut uploads
        }
    }

    /** Physical pixels the title logo covers. It is drawn in raw GUI coordinates, so a
     *  unit is fbW/guiWidth pixels; without a framebuffer size, assume GUI scale 2. */
    private static int titleLogoTargetPx(Object screen, int guiWidth, int units) {
        int fbW = framebufferWidth(screen);
        long px = fbW > 0 ? (long) units * fbW / guiWidth : (long) units * 2;
        if (px < 64) px = 64;
        if (px > 1024) px = 1024;    // menu-dragon-src.png caps the available detail
        return (int) px;
    }

    private static java.lang.reflect.Field wgX, wgY, wgW, wgH;
    private static Class<?> wgOwner;
    private static boolean titleLayoutBroken = false;
    private static java.lang.ref.WeakReference<Object> titleScreenRef;
    private static Object[] titleWidgets;
    private static int[][] titleWas, titleNow;
    private static int titleSw = -1, titleSh = -1, titleTopY = -1;

    /**
     * Re-stacks the title screen's buttons and returns the y of the topmost row, which
     * is what decides how much room is left for the logo. Vanilla puts Options... and
     * Quit Game in one half-width row flanked by two square icon buttons; both become
     * full-width rows below the Singleplayer/Multiplayer stack, with the icon buttons
     * moved out to flank the first of them. Returns -1 when the layout could not be
     * read, and writes nothing unless the geometry fields calibrate cleanly, so an
     * unfamiliar title screen is left exactly as it was.
     */
    private static int layoutTitle(Object screen, int sw, int sh) {
        if (titleLayoutBroken) return -1;
        try {
            java.util.List<Object> found = titleWidgetList(screen);
            if (found.size() < 3) return -1;      // still initialising, or not a menu
            if (!calibrateWidgets(found, sw, sh)) {
                titleLayoutBroken = true;
                return -1;
            }
            Object[] now = found.toArray();
            // The game rebuilds every widget on resize and on screen re-entry, so the
            // untouched geometry to plan from is only reusable while the same objects
            // are still carrying what we last wrote.
            boolean same = titleWidgets != null && titleScreenRef != null
                && titleScreenRef.get() == screen && sameRefs(now, titleWidgets)
                && stillApplied(now);
            if (same && sw == titleSw && sh == titleSh) return titleTopY;
            int[][] basis = same ? titleWas : readGeometry(now);
            int top = restackTitle(now, basis, sw, sh);
            titleScreenRef = new java.lang.ref.WeakReference<Object>(screen);
            titleWidgets = now;
            titleWas = basis;
            titleNow = readGeometry(now);
            titleSw = sw;
            titleSh = sh;
            titleTopY = top;
            return top;
        } catch (Throwable t) {
            titleLayoutBroken = true;
            debugLog("[TrapGaint] title relayout off: " + t);
            return -1;
        }
    }

    /** Every widget-shaped object in the screen's own List fields (children, buttons,
     *  renderables, narratables — which of them exist depends on the era), in field
     *  order and de-duplicated. */
    private static java.util.List<Object> titleWidgetList(Object screen) {
        java.util.List<Object> out = new java.util.ArrayList<Object>();
        java.util.IdentityHashMap<Object,Object> seen = new java.util.IdentityHashMap<Object,Object>();
        for (Class<?> c = screen.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (!java.util.List.class.isAssignableFrom(f.getType())) continue;
                Object value;
                try {
                    f.setAccessible(true);
                    value = f.get(screen);
                } catch (Throwable ignored) {
                    continue;
                }
                if (!(value instanceof java.util.List)) continue;
                for (Object o : (java.util.List<?>) value) {
                    if (o == null || seen.containsKey(o)) continue;
                    if (o.getClass().getName().startsWith("java.")) continue;
                    if (!looksLikeWidget(o)) continue;
                    seen.put(o, o);
                    out.add(o);
                }
            }
        }
        return out;
    }

    /** A widget here is anything carrying at least four instance ints — enough to hold
     *  x/y/width/height. The lambdas and narration entries those same lists hold have
     *  none, so they drop out before calibration ever sees them. */
    private static boolean looksLikeWidget(Object o) {
        int ints = 0;
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (f.getType() == int.class
                    && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) ints++;
            }
        }
        return ints >= 4;
    }

    /** Finds the x/y/width/height fields on the title screen's widgets. Widget geometry
     *  is absent from mappings.json and the widget base class carries unrelated ints
     *  (tab-order group, blit offset), so the four are identified by value: the widest
     *  widgets are the full-width rows, and those are horizontally centred, share one
     *  height, and sit at distinct heights, while no widget leaves the screen. Two
     *  quadruples that both fit means we cannot tell which is which, and the screen is
     *  left alone. Resolved once, then reused for every widget of that class. */
    private static boolean calibrateWidgets(java.util.List<Object> ws, int sw, int sh) {
        int n = ws.size();
        if (wgX != null && wgOwner != null) {
            boolean all = true;
            for (int i = 0; i < n; i++) if (!wgOwner.isInstance(ws.get(i))) { all = false; break; }
            if (all) return true;
        }
        java.util.List<java.lang.reflect.Field> cands =
            new java.util.ArrayList<java.lang.reflect.Field>();
        for (Class<?> c = ws.get(0).getClass(); c != null && c != Object.class;
                c = c.getSuperclass()) {
            boolean shared = true;
            for (int i = 1; i < n; i++) if (!c.isInstance(ws.get(i))) { shared = false; break; }
            if (!shared) continue;            // a subclass's own field: not on every widget
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (f.getType() != int.class
                    || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                try { f.setAccessible(true); } catch (Throwable ignored) { continue; }
                cands.add(f);
            }
        }
        if (cands.size() < 4 || cands.size() > 14) {
            debugLog("[TrapGaint] title widgets share " + cands.size()
                + " int fields; not calibrating");
            return false;
        }
        int[][] v = new int[cands.size()][n];
        try {
            for (int f = 0; f < cands.size(); f++)
                for (int i = 0; i < n; i++) v[f][i] = cands.get(f).getInt(ws.get(i));
        } catch (Throwable t) {
            debugLog("[TrapGaint] title widget fields unreadable: " + t);
            return false;
        }
        // A deobfuscated build says which is which outright; obfuscated ones get the
        // value search below.
        int nx = fieldNamed(cands, "x"), ny = fieldNamed(cands, "y"),
            nw = fieldNamed(cands, "width"), nh = fieldNamed(cands, "height");
        if (nx >= 0 && ny >= 0 && nw >= 0 && nh >= 0
            && fitsGeometry(v, nx, ny, nw, nh, sw, sh, n))
            return useWidgetFields(cands, nx, ny, nw, nh);
        int[] pick = null;
        int fits = 0;
        for (int xi = 0; xi < v.length; xi++) {
            for (int yi = 0; yi < v.length; yi++) {
                if (yi == xi) continue;
                for (int wi = 0; wi < v.length; wi++) {
                    if (wi == xi || wi == yi) continue;
                    for (int hi = 0; hi < v.length; hi++) {
                        if (hi == xi || hi == yi || hi == wi) continue;
                        if (!fitsGeometry(v, xi, yi, wi, hi, sw, sh, n)) continue;
                        if (++fits > 1) {
                            debugLog("[TrapGaint] title widget geometry is ambiguous ("
                                + cands.get(pick[0]).getName() + "/" + cands.get(pick[1]).getName()
                                + "/" + cands.get(pick[2]).getName() + "/" + cands.get(pick[3]).getName()
                                + " and " + cands.get(xi).getName() + "/" + cands.get(yi).getName()
                                + "/" + cands.get(wi).getName() + "/" + cands.get(hi).getName()
                                + "); leaving the title screen alone");
                            dumpTitleGeometry(ws, cands, v, n);
                            return false;
                        }
                        pick = new int[] {xi, yi, wi, hi};
                    }
                }
            }
        }
        if (pick == null) {
            debugLog("[TrapGaint] title widget geometry did not calibrate against "
                + sw + "x" + sh);
            dumpTitleGeometry(ws, cands, v, n);
            return false;
        }
        return useWidgetFields(cands, pick[0], pick[1], pick[2], pick[3]);
    }

    private static int fieldNamed(java.util.List<java.lang.reflect.Field> cands, String name) {
        for (int i = 0; i < cands.size(); i++)
            if (cands.get(i).getName().equals(name)) return i;
        return -1;
    }

    private static boolean useWidgetFields(java.util.List<java.lang.reflect.Field> cands,
            int xi, int yi, int wi, int hi) {
        wgX = cands.get(xi);
        wgY = cands.get(yi);
        wgW = cands.get(wi);
        wgH = cands.get(hi);
        wgOwner = wgX.getDeclaringClass();
        debugLog("[TrapGaint] title widget geometry: " + wgX.getName() + "/" + wgY.getName()
            + "/" + wgW.getName() + "/" + wgH.getName() + " on " + wgOwner.getName());
        return true;
    }

    /** Whether one assignment of four int fields to x/y/width/height describes a button
     *  menu: everything on screen, button-sized, and at least two widest rows centred
     *  in a stack. */
    private static boolean fitsGeometry(int[][] v, int xi, int yi, int wi, int hi,
            int sw, int sh, int n) {
        return rowGeometry(v, xi, yi, wi, hi, sw, sh, n, null) > 0;
    }

    /** The width of the title screen's full-width menu rows: the widest width, at least
     *  100 and no wider than the screen, that two or more on-screen widgets share as a
     *  horizontally centred, equal-height stack spanning more than one height. Widgets
     *  that do not join that stack are ignored rather than taken as proof this is not a
     *  title menu, which matters twice over - the widest widget on the screen is not a
     *  row (from 1.19 on the copyright line is a widget of its own, 204px wide against
     *  the font this agent installs where the rows are 200), and other agents and mods
     *  add widgets of their own that no rule here can predict. Returns 0 when there is
     *  no such stack; rowH, when given, takes the shared row height. */
    private static int rowGeometry(int[][] v, int xi, int yi, int wi, int hi,
            int sw, int sh, int n, int[] rowH) {
        int best = 0;
        for (int i = 0; i < n; i++) {
            int wide = v[wi][i];
            if (wide < 100 || wide > sw || wide <= best) continue;
            int mid = (sw - wide) / 2;
            for (int p = 0; p < n; p++) {
                int h = v[hi][p];
                if (v[wi][p] != wide || h < 4 || h > 64) continue;
                int rows = 0, lo = Integer.MAX_VALUE, hy = Integer.MIN_VALUE;
                for (int j = 0; j < n; j++) {
                    if (v[wi][j] != wide || v[hi][j] != h) continue;
                    if (Math.abs(v[xi][j] - mid) > 1) continue;
                    int y = v[yi][j];
                    if (y < 0 || y + h > sh) continue;
                    rows++;
                    if (y < lo) lo = y;
                    if (y > hy) hy = y;
                }
                if (rows >= 2 && hy > lo) {
                    best = wide;
                    if (rowH != null) rowH[0] = h;
                    break;
                }
            }
        }
        return best;
    }

    /** One-shot diagnostic for a calibration failure: every candidate int field and its
     *  value on every title widget, so the widget that does not fit can be named from
     *  the log rather than guessed at. */
    private static void dumpTitleGeometry(java.util.List<Object> ws,
            java.util.List<java.lang.reflect.Field> cands, int[][] v, int n) {
        StringBuilder head = new StringBuilder("[TrapGaint] title geometry dump, "
            + n + " widgets, fields:");
        for (int f = 0; f < cands.size(); f++)
            head.append(' ').append(cands.get(f).getName());
        debugLog(head.toString());
        for (int i = 0; i < n; i++) {
            StringBuilder r = new StringBuilder("[TrapGaint]   ");
            r.append(ws.get(i).getClass().getName()).append(':');
            for (int f = 0; f < cands.size(); f++) r.append(' ').append(v[f][i]);
            debugLog(r.toString());
        }
    }

    /** {x, y, width, height} per widget, in the order the list gave them. */
    private static int[][] readGeometry(Object[] ws) throws Exception {
        int[][] g = new int[ws.length][4];
        for (int i = 0; i < ws.length; i++) {
            g[i][0] = wgX.getInt(ws[i]);
            g[i][1] = wgY.getInt(ws[i]);
            g[i][2] = wgW.getInt(ws[i]);
            g[i][3] = wgH.getInt(ws[i]);
        }
        return g;
    }

    private static boolean sameRefs(Object[] a, Object[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** Whether the widgets still sit where we last put them. Vanilla re-runs its own
     *  layout on a resize and some mods re-place buttons every frame; either way the
     *  geometry we recorded as "ours" is gone and the next restack has to measure a
     *  fresh basis instead of stacking on top of its own output. */
    private static boolean stillApplied(Object[] ws) throws Exception {
        if (titleNow == null || titleNow.length != ws.length) return false;
        int[][] g = readGeometry(ws);
        for (int i = 0; i < ws.length; i++)
            for (int k = 0; k < 4; k++) if (g[i][k] != titleNow[i][k]) return false;
        return true;
    }

    /** Re-places the title screen's buttons from their vanilla geometry: the narrow rows
     *  vanilla pairs on one line (Options... and Quit Game) become full-width rows
     *  continuing the Singleplayer/Multiplayer stack, and the icon buttons that shared
     *  that line move out to flank the first of them. Everything is derived from the
     *  basis geometry rather than from the widgets' current values, so running it again
     *  on the same basis lands in the same place. Only the menu is touched: a row has to
     *  match the calibrated row height, which keeps the copyright line out of the stack
     *  (it is wider than a row but only half as tall), and an icon has to share the
     *  paired line. Returns the top of the finished stack, which is the room the logo
     *  gets. */
    private static int restackTitle(Object[] ws, int[][] basis, int sw, int sh)
            throws Exception {
        int n = ws.length;
        int[][] v = new int[4][n];
        for (int i = 0; i < n; i++)
            for (int f = 0; f < 4; f++) v[f][i] = basis[i][f];
        int[] rh = new int[1];
        int wide = rowGeometry(v, 0, 1, 2, 3, sw, sh, n, rh);
        if (wide <= 0) return -1;               // no full-width stack to continue
        int rowH = rh[0];
        int[] full = new int[n], half = new int[n], small = new int[n];
        boolean[] taken = new boolean[n];
        int nf = 0, nh = 0, ns = 0;
        for (int i = 0; i < n; i++) {
            if (basis[i][3] != rowH) continue;                  // not a menu row at all
            int w = basis[i][2];
            boolean ctr = Math.abs(basis[i][0] - (sw - w) / 2) <= 1;
            if (ctr && w <= wide && w * 4 >= wide * 3) { full[nf++] = i; taken[i] = true; }
            else if (w * 3 >= wide) { half[nh++] = i; taken[i] = true; }
        }
        int top = Integer.MAX_VALUE;
        for (int i = 0; i < nf; i++) if (basis[full[i]][1] < top) top = basis[full[i]][1];
        // No stack, or nothing paired up on one line: leave the screen as vanilla drew
        // it and just report where its buttons start.
        if (nf == 0 || nh == 0) return top == Integer.MAX_VALUE ? -1 : top;
        sortByY(basis, full, nf);
        sortByY(basis, half, nh);
        // The icons to move are the narrow widgets sharing the line vanilla paired on;
        // anything else is not part of the menu and stays exactly where it was drawn.
        // The line vanilla paired on is the y most of the narrow rows share; narrow
        // widgets sitting anywhere else belong to something other than this menu.
        int pairY = basis[half[0]][1], pairN = 0;
        for (int i = 0; i < nh; i++) {
            int y = basis[half[i]][1], c = 0;
            for (int j = 0; j < nh; j++) if (basis[half[j]][1] == y) c++;
            if (c > pairN) { pairN = c; pairY = y; }
        }
        int keepH = 0;
        for (int i = 0; i < nh; i++) {
            int ix = half[i];
            if (basis[ix][1] == pairY) half[keepH++] = ix;
            else taken[ix] = false;
        }
        nh = keepH;
        for (int i = 0; i < n; i++)
            if (!taken[i] && basis[i][2] < wide
                && basis[i][1] < pairY + rowH && basis[i][1] + basis[i][3] > pairY)
                small[ns++] = i;
        sortByY(basis, small, ns);

        int rowW = wide, rowX = (sw - wide) / 2;
        int lastFullY = basis[full[nf - 1]][1];
        int step = rowH + 4;                                // the stack's own row pitch
        for (int i = 1; i < nf; i++) {
            int d = basis[full[i]][1] - basis[full[i - 1]][1];
            if (d > 0 && d < step) step = d;
        }
        if (step < rowH + 1) step = rowH + 4;               // overlapping rows: use vanilla's
        int firstNewY = lastFullY + step;
        // Growing the stack downwards can run off the bottom; give back as much of the
        // top margin as it takes, but never more (the logo can shrink, the buttons
        // cannot leave the screen).
        int slide = 0;
        int bottom = lastFullY + step * nh + rowH;
        if (bottom > sh - 2) {
            slide = bottom - (sh - 2);
            if (slide > top - 1) slide = top - 1;
            if (slide < 0) slide = 0;
        }

        for (int i = 0; i < nf; i++)
            place(ws[full[i]], basis[full[i]][0], basis[full[i]][1] - slide,
                basis[full[i]][2], basis[full[i]][3]);
        for (int k = 0; k < nh; k++)
            place(ws[half[k]], rowX, firstNewY - slide + step * k, rowW, rowH);

        // Two icons fit either side of the first new row; anything else (or a screen too
        // narrow for the margins) goes down the right edge, out of the stack's way.
        boolean flank = ns == 2 && rowX - 4 - basis[small[0]][2] >= 0
            && rowX + rowW + 4 + basis[small[1]][2] <= sw;
        if (flank) {
            for (int j = 0; j < 2; j++) {
                int w = basis[small[j]][2], h = basis[small[j]][3];
                place(ws[small[j]], j == 0 ? rowX - 4 - w : rowX + rowW + 4,
                    firstNewY - slide + (rowH - h) / 2, w, h);
            }
        } else {
            int y = 2;
            for (int j = 0; j < ns; j++) {
                int w = basis[small[j]][2], h = basis[small[j]][3];
                place(ws[small[j]], sw - 2 - w, y, w, h);
                y += h + 2;
            }
        }
        int newTop = top - slide;
        return newTop < 1 ? 1 : newTop;
    }

    private static void place(Object widget, int x, int y, int w, int h) throws Exception {
        wgX.setInt(widget, x);
        wgY.setInt(widget, y);
        wgW.setInt(widget, w);
        wgH.setInt(widget, h);
    }

    /** Insertion sort of an index array into reading order (top to bottom, then left to
     *  right), so a row's buttons come out in the order they were drawn in. */
    private static void sortByY(int[][] basis, int[] idx, int count) {
        for (int i = 1; i < count; i++) {
            int v = idx[i], j = i - 1;
            while (j >= 0 && (basis[idx[j]][1] > basis[v][1]
                    || (basis[idx[j]][1] == basis[v][1] && basis[idx[j]][0] > basis[v][0]))) {
                idx[j + 1] = idx[j];
                j--;
            }
            idx[j + 1] = v;
        }
    }


    /**
     * Scales an image to the target size with minimal aliasing. A single bicubic
     * step from a very large source (3840px) down to ~1024px still leaves shimmer;
     * halving the dimensions repeatedly until within 2x of the target, then one final
     * bicubic step, averages many source texels per output texel for a clean result.
     */
    static java.awt.image.BufferedImage highQualityScale(java.awt.image.BufferedImage src, int tw, int th) {
        java.awt.image.BufferedImage cur = src;
        int cw = src.getWidth(), ch = src.getHeight();
        while (cw > tw * 2 || ch > th * 2) {
            cw = Math.max(tw, cw / 2);
            ch = Math.max(th, ch / 2);
            java.awt.image.BufferedImage tmp =
                new java.awt.image.BufferedImage(cw, ch, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g2 = tmp.createGraphics();
            g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING,
                java.awt.RenderingHints.VALUE_RENDER_QUALITY);
            g2.drawImage(cur, 0, 0, cw, ch, null);
            g2.dispose();
            cur = tmp;
        }
        if (cw == tw && ch == th) return cur;
        java.awt.image.BufferedImage out =
            new java.awt.image.BufferedImage(tw, th, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g2 = out.createGraphics();
        g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
            java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING,
            java.awt.RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,
            java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g2.drawImage(cur, 0, 0, tw, th, null);
        g2.dispose();
        return out;
    }

    static void buildMojangLogo(java.io.File iconDir) {
        try {
            java.io.File src = new java.io.File(iconDir, "new-dragon.png");
            if (!src.isFile()) { debugLog("[TrapGaint] mojang-logo: new-dragon.png missing"); return; }
            java.awt.image.BufferedImage dragon = javax.imageio.ImageIO.read(src);
            if (dragon == null) { debugLog("[TrapGaint] mojang-logo: could not read new-dragon.png"); return; }

            // The texture edge is NOT fixed to vanilla's 512: GL samples UVs normalized,
            // so a bigger texture renders sharper at the same on-screen size. The dragon
            // fits the 4:1 canvas by height, so at TEX=512 it lands in only ~256px tall
            // (a 15x downscale from the 3840px source -> visibly pixelated). Bump to 2048
            // so the dragon keeps ~1024px of detail. Cap by the source so we never upscale.
            int edge = 2048;
            int maxBySource = Integer.highestOneBit(Math.max(1, dragon.getWidth()));
            if (maxBySource < edge) edge = Math.max(512, maxBySource);
            final int TEX = edge;         // output texture edge (power of two)
            final int HALF = TEX / 2;     // each atlas region is TEX x HALF
            // On-screen the logo spans two 2:1 tiles => 4:1 overall. Match that so the
            // dragon isn't distorted: canvas is (TEX*2) x (HALF), then each TEX-wide
            // visual half maps to one TEX x HALF atlas region.
            java.awt.image.BufferedImage canvas =
                new java.awt.image.BufferedImage(TEX * 2, HALF, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = canvas.createGraphics();
            // High-quality downscale: bicubic + quality/AA hints instead of bilinear.
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING,
                java.awt.RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,
                java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            // Fit dragon into canvas preserving aspect, centered.
            double scale = Math.min((double)(TEX * 2) / dragon.getWidth(),
                                    (double) HALF / dragon.getHeight());
            int dw = Math.max(1, (int) Math.round(dragon.getWidth() * scale));
            int dh = Math.max(1, (int) Math.round(dragon.getHeight() * scale));
            int dx = (TEX * 2 - dw) / 2;
            int dy = (HALF - dh) / 2;
            // Progressive halving for large reductions avoids the aliasing a single
            // big bicubic step leaves behind.
            java.awt.image.BufferedImage fitted = highQualityScale(dragon, dw, dh);
            g.drawImage(fitted, dx, dy, null);
            g.dispose();

            java.awt.image.BufferedImage tex =
                new java.awt.image.BufferedImage(TEX, TEX, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D tg = tex.createGraphics();
            // Left visual half -> top atlas region; right visual half -> bottom region.
            tg.drawImage(canvas.getSubimage(0, 0, TEX, HALF), 0, 0, null);
            tg.drawImage(canvas.getSubimage(TEX, 0, TEX, HALF), 0, HALF, null);
            tg.dispose();

            javax.imageio.ImageIO.write(tex, "png", new java.io.File(iconDir, "mojang-logo.png"));
            debugLog("[TrapGaint] mojang-logo: built split-atlas logo ("
                + dragon.getWidth() + "x" + dragon.getHeight() + " -> " + TEX + "x" + TEX
                + ", dragon fit " + dw + "x" + dh + ")");
        } catch (Throwable t) {
            debugLog("[TrapGaint] mojang-logo build failed: " + t);
        }
    }

    /**
     * Legacy-path resource override used by the VanillaPackResources hook on
     * 1.16-1.18.2, whose getResource(PackType, ResourceLocation) returns a raw
     * InputStream (no Resource wrapper, no Optional). Returns null for no override.
     */
    public static java.io.InputStream tryStreamOverride(String path) {
        return streamOverride(path, false);
    }

    /** tryStreamOverride limited to the nametag glyph, for the 1.14/1.15 structural match. */
    public static java.io.InputStream tryNametagStreamOverride(String path) {
        return streamOverride(path, true);
    }

    private static java.io.InputStream streamOverride(String path, boolean nametagOnly) {
        try {
            java.io.File file = resolveOverrideFile(path, nametagOnly);
            if (file == null) return null;
            debugLog("[TrapGaint] Resource stream override: " + path + " -> " + file);
            return new java.io.FileInputStream(file);
        } catch (Throwable t) {
            debugLog("[TrapGaint] tryStreamOverride failed: " + t);
            return null;
        }
    }

    /** Resolves a resource path to the override File under trapgaint.icons.dir, or null. */
    static java.io.File resolveOverrideFile(String path) {
        return resolveOverrideFile(path, false);
    }

    static java.io.File resolveOverrideFile(String path, boolean nametagOnly) {
        if (path == null) return null;
        String iconsDir = System.getProperty("trapgaint.icons.dir");
        if (iconsDir == null) return null;
        String overrideFile = resolveResourceOverride(path, nametagOnly);
        if (overrideFile == null) return null;
        java.io.File file = new java.io.File(iconsDir, overrideFile);
        if (!file.exists()) {
            debugLog("[TrapGaint] Override file not found: " + file);
            return null;
        }
        return file;
    }

    /**
     * Answers the vanilla pack's existence query (hasResource, 1.14-1.19.2), which
     * that era's resource manager consults before it ever calls getResource. Only
     * paths a staged override file actually backs are claimed, so everything else
     * still falls through to the pack's own answer -- and a claimed path is one the
     * getResource hook above can serve. The nametag glyph texture, which exists in
     * no vanilla jar, reaches the font loader only through this.
     */
    public static boolean hasStreamOverride(String path) {
        return existenceOverride(path, false);
    }

    /** hasStreamOverride limited to the nametag glyph, for the 1.14/1.15 structural match. */
    public static boolean hasNametagOverride(String path) {
        return existenceOverride(path, true);
    }

    private static boolean existenceOverride(String path, boolean nametagOnly) {
        try {
            return resolveOverrideFile(path, nametagOnly) != null;
        } catch (Throwable t) {
            debugLog("[TrapGaint] hasStreamOverride failed: " + t);
            return false;
        }
    }

    /** Wraps VanillaPackResources' listing callback so its existing default font
     *  entry points at the merged internal nametag definition. */
    public static Object wrapResourceOutput(final Object output, String ifaceInternal) {
        try {
            if (output == null || !"true".equals(System.getProperty("trapgaint.nametag.internal"))) {
                return output;
            }
            final Class<?> iface = Class.forName(ifaceInternal.replace('/', '.'), true,
                Thread.currentThread().getContextClassLoader());
            return java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(),
                new Class[]{iface}, new java.lang.reflect.InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args)
                            throws Throwable {
                        if (method.getName().equals("toString") && (args == null || args.length == 0)) {
                            return "trapgaint-resource-output";
                        }
                        if (method.getName().equals("hashCode") && (args == null || args.length == 0)) {
                            return System.identityHashCode(proxy);
                        }
                        if (method.getName().equals("equals") && args != null && args.length == 1) {
                            return proxy == args[0];
                        }
                        if (args != null && args.length == 2 && args[0] != null && args[1] != null) {
                            try {
                                java.io.File override = resolveOverrideFile(args[0].toString());
                                if (override != null && args[0].toString().contains("font/default.json")) {
                                    // ResourceOutput is a generic BiConsumer on current releases,
                                    // so reflection reports Object here. The live lambda still
                                    // implements the real IoSupplier interface; recover that type.
                                    Class<?> supplierType = null;
                                    for (Class<?> candidate : args[1].getClass().getInterfaces()) {
                                        if (!candidate.isInterface()) continue;
                                        for (java.lang.reflect.Method candidateMethod : candidate.getMethods()) {
                                            if (candidateMethod.getName().equals("get")
                                                    && candidateMethod.getParameterTypes().length == 0) {
                                                supplierType = candidate;
                                                break;
                                            }
                                        }
                                        if (supplierType != null) break;
                                    }
                                    if (supplierType != null) {
                                        final java.io.File file = override;
                                        args[1] = java.lang.reflect.Proxy.newProxyInstance(
                                            supplierType.getClassLoader(), new Class[]{supplierType},
                                            new java.lang.reflect.InvocationHandler() {
                                                @Override public Object invoke(Object p, java.lang.reflect.Method m,
                                                        Object[] a) throws Throwable {
                                                    if (m.getName().equals("get")) {
                                                        return new java.io.FileInputStream(file);
                                                    }
                                                    if (m.getName().equals("toString")) {
                                                        return "trapgaint-font-supplier";
                                                    }
                                                    if (m.getName().equals("hashCode")) {
                                                        return System.identityHashCode(p);
                                                    }
                                                    if (m.getName().equals("equals")) {
                                                        return p == (a == null ? null : a[0]);
                                                    }
                                                    return null;
                                                }
                                            });
                                        debugLog("[TrapGaintNametag] internal default font listed from " + file);
                                    } else {
                                        debugLog("[TrapGaintNametag] IoSupplier interface unavailable; using vanilla font");
                                    }
                                }
                            } catch (Throwable t) {
                                debugLog("[TrapGaintNametag] font listing override skipped: " + t);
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

    /**
     * Modern-path (1.19.4+) resource override. VanillaPackResources.getResource here
     * returns an IoSupplier<InputStream> rather than a raw stream, so we can't just
     * hand back a FileInputStream — we build a Proxy implementing the version's
     * IoSupplier interface (akz/auh/avg/bar, name differs per version, passed in as
     * ifaceInternal) whose get() reopens our override file. Returns null (no
     * override) when the path doesn't match, so the game's own supplier is used.
     * On 1.21.11 the loading screen goes through the ResourceManager, which still
     * pulls the vanilla pack's IoSupplier from this same method, so this covers it too.
     */
    public static Object tryIoSupplierOverride(String path, String ifaceInternal) {
        try {
            final java.io.File file = resolveOverrideFile(path);
            if (file == null) return null;
            Class<?> iface = Class.forName(ifaceInternal.replace('/', '.'), true,
                Thread.currentThread().getContextClassLoader());
            debugLog("[TrapGaint] Resource IoSupplier override: " + path + " -> " + file
                + " (" + ifaceInternal + ")");
            return java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(),
                new Class[]{iface}, new java.lang.reflect.InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] a) throws Throwable {
                        String mn = m.getName();
                        if (mn.equals("get")) return new java.io.FileInputStream(file);
                        if (mn.equals("toString")) return "trapgaint-io-supplier";
                        if (mn.equals("hashCode")) return System.identityHashCode(proxy);
                        if (mn.equals("equals")) return proxy == (a == null ? null : a[0]);
                        return null;
                    }
                });
        } catch (Throwable t) {
            debugLog("[TrapGaint] tryIoSupplierOverride failed: " + t);
            return null;
        }
    }

    // Helper: check if a resource path is a font texture and return override Optional<Resource>
    @SuppressWarnings("unchecked")
    public static java.util.Optional tryFontOverride(String path) {
        try {
            if (path == null) return java.util.Optional.empty();

            String iconsDir = System.getProperty("trapgaint.icons.dir");
            if (iconsDir == null) return java.util.Optional.empty();

            // path could be "textures/font/ascii.png" or "minecraft:textures/font/ascii.png".
            // Also handles the Mojang loading-screen logo so it shows the dragon on every
            // version where that overlay exists (1.16+ uses mojangstudios.png, 1.14-1.15
            // uses mojang.png). 1.8-1.13 have no loading overlay, so this never matches there.
            String overrideFile = resolveResourceOverride(path);
            if (overrideFile == null) return java.util.Optional.empty();

            String fullPath = iconsDir + "/" + overrideFile;
            java.io.File file = new java.io.File(fullPath);
            if (!file.exists()) {
                debugLog("[TrapGaint] Font override file not found: " + fullPath);
                return java.util.Optional.empty();
            }

            debugLog("[TrapGaint] Resource override: " + path + " -> " + fullPath);

            Class<?> resourceClass;
            try {
                resourceClass = Class.forName("net.minecraft.server.packs.resources.Resource",
                    true, Thread.currentThread().getContextClassLoader());
            } catch (ClassNotFoundException cnfe) {
                String obfName = mc("net/minecraft/server/packs/resources/Resource").replace('/', '.');
                resourceClass = Class.forName(obfName, true, Thread.currentThread().getContextClassLoader());
            }
            java.lang.reflect.Constructor<?>[] ctors = resourceClass.getDeclaredConstructors();
            for (java.lang.reflect.Constructor<?> ctor : ctors) {
                Class<?>[] params = ctor.getParameterTypes();
                if (params.length == 2) {
                    Class<?> ioSupplierClass = params[1];
                    if (ioSupplierClass.isInterface()) {
                        ctor.setAccessible(true);
                        final String fp = fullPath;
                        Object supplier = java.lang.reflect.Proxy.newProxyInstance(
                            ioSupplierClass.getClassLoader(),
                            new Class[]{ioSupplierClass},
                            (proxy, method, args) -> {
                                if (method.getName().equals("get")) {
                                    return new java.io.FileInputStream(fp);
                                }
                                return null;
                            }
                        );
                        Object resource = ctor.newInstance(null, supplier);
                        debugLog("[TrapGaint] Font override resource created for: " + fullPath);
                        return java.util.Optional.of(resource);
                    }
                }
            }
            debugLog("[TrapGaint] No suitable Resource constructor found");
        } catch (Throwable t) {
            debugLog("[TrapGaint] tryFontOverride failed: " + t);
        }
        return java.util.Optional.empty();
    }

    // Advice: reinforce the durable setScreen-based state while TitleScreen renders.
    public static class TitleScreenRenderAdvice {
        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void onEnter(
                @net.bytebuddy.asm.Advice.This(optional = true) Object receiver) {
            if (isTitleScreenObject(receiver)) {
                System.setProperty("trapgaint.client.inTitleScreen", "true");
            }
        }
    }

    public static String renderedText(Object value) {
        if (value == null) return "";
        if (value instanceof String) return (String) value;
        try {
            java.lang.reflect.Method getString = value.getClass().getMethod("getString");
            Object rendered = getString.invoke(value);
            if (rendered instanceof String) return (String) rendered;
        } catch (Throwable ignored) {
        }
        return String.valueOf(value);
    }

    public static boolean isMojangCopyright(String text) {
        if (text == null) return false;
        String normalized = text.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("copyright mojang")
            || normalized.contains("do not distribute");
    }

    public static boolean isTitleBranding(String text) {
        if (text == null) return false;
        String normalized = text.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("fabric") || normalized.contains("forge")
            || normalized.contains("mcp") || normalized.contains("mods loaded")
            || normalized.contains("minecraft 1.") || normalized.contains("minecraft 2")
            || normalized.contains("menu.modded") || normalized.contains("quilt");
    }

    // Advice: hide version/mod text by moving Y off-screen (int variant)
    public static class DrawTextHideAdvice {
        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void onEnter(@net.bytebuddy.asm.Advice.Argument(value = 1) Object textObj,
                                   @net.bytebuddy.asm.Advice.Argument(value = 3, readOnly = false) int y) {
            String directText = String.valueOf(textObj);
            boolean inTitleScreen = "true".equals(
                System.getProperty("trapgaint.client.inTitleScreen"));
            if (isMojangCopyright(directText)) {
                y = 10000;
            } else if (inTitleScreen) {
                String text = renderedText(textObj);
                if (isMojangCopyright(text) || isTitleBranding(text)) y = 10000;
            }
        }
    }

    // Advice: hide version/mod text (float y variant)
    public static class DrawTextHideAdviceFloat {
        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void onEnter(@net.bytebuddy.asm.Advice.Argument(value = 1) Object textObj,
                                   @net.bytebuddy.asm.Advice.Argument(value = 3, readOnly = false) float y) {
            String directText = String.valueOf(textObj);
            boolean inTitleScreen = "true".equals(
                System.getProperty("trapgaint.client.inTitleScreen"));
            if (isMojangCopyright(directText)) {
                y = 10000.0f;
            } else if (inTitleScreen) {
                String text = renderedText(textObj);
                if (isMojangCopyright(text) || isTitleBranding(text)) y = 10000.0f;
            }
        }
    }

    // Advice: force Mojang red glClearColor to black
    public static class GlClearColorAdvice {
        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void onEnter(
                @net.bytebuddy.asm.Advice.Argument(value = 0, readOnly = false) float r,
                @net.bytebuddy.asm.Advice.Argument(value = 1, readOnly = false) float g,
                @net.bytebuddy.asm.Advice.Argument(value = 2, readOnly = false) float b) {
            if (Math.abs(r - 239.0f / 255.0f) < 0.01f
                && Math.abs(g - 50.0f / 255.0f) < 0.01f
                && Math.abs(b - 61.0f / 255.0f) < 0.01f) {
                r = 0.0f;
                g = 0.0f;
                b = 0.0f;
            }
        }
    }

    // Advice: intercept low-level byte writes for Mojang red components
    public static class MemPutByteAdvice {
        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void onEnter(long ptr,
                @net.bytebuddy.asm.Advice.Argument(value = 0, readOnly = false) byte value) {
            if (value == (byte) 239 || value == (byte) 50 || value == (byte) 61) {
                value = 0;
            }
        }
    }

    // Advice: intercept low-level int writes for Mojang red color
    public static class MemPutIntAdvice {
        @net.bytebuddy.asm.Advice.OnMethodEnter
        public static void onEnter(long ptr,
                @net.bytebuddy.asm.Advice.Argument(value = 0, readOnly = false) int value) {
            if (value == 15675965) {
                value = 0;
            }
        }
    }

    // Advice: force splash overlay brand color to black
    public static class SplashColorAdvice {
        @net.bytebuddy.asm.Advice.OnMethodExit
        public static void onExit(
                @net.bytebuddy.asm.Advice.Return(readOnly = false) int returnValue) {
            returnValue = 0xFF000000;
        }
    }

    public static void drawIcon(Object guiGraphics, String path, int x, int y, int size) {
        try {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            Class<?> rlClass;
            try { rlClass = cl.loadClass("net.minecraft.resources.ResourceLocation"); }
            catch (Exception e) {
                try { rlClass = cl.loadClass("net.minecraft.resources.Identifier"); }
                catch (Exception e2) {
                    try { rlClass = cl.loadClass(mc("net/minecraft/resources/Identifier").replace('/', '.')); }
                    catch (Exception e3) { rlClass = cl.loadClass("net.minecraft.class_2960"); }
                }
            }
            
            Object rl;
            try { rl = rlClass.getMethod("parse", String.class).invoke(null, path); }
            catch (Exception e) { rl = rlClass.getConstructor(String.class).newInstance(path); }
            
            Class<?> ggClass = guiGraphics.getClass();
            java.lang.reflect.Method blitMethod = null;
            for (java.lang.reflect.Method m : ggClass.getMethods()) {
                if (m.getParameterCount() == 9) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts[0].isAssignableFrom(rlClass) &&
                        pts[1] == int.class && pts[2] == int.class &&
                        pts[3] == float.class && pts[4] == float.class &&
                        pts[5] == int.class && pts[6] == int.class &&
                        pts[7] == int.class && pts[8] == int.class) {
                        blitMethod = m;
                        break;
                    }
                }
            }
            if (blitMethod != null) {
                blitMethod.invoke(guiGraphics, rl, x, y, 0f, 0f, size, size, size, size);
            }
        } catch (Exception e) {}
    }

}
