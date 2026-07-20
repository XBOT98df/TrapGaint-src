#!/usr/bin/env python3
"""
Generate / extend TrapGaint client-agent obfuscation mappings from OFFICIAL
Mojang client_mappings (ProGuard format). Covers every release >= 1.14.4
(first version Mojang published mappings for).

POLICY (safe, additive):
  * Brand-new versions  -> full fresh section.
  * Existing versions   -> only ADD keys that are missing; never overwrite an
                           existing value, EXCEPT the validated `drawString`
                           correction (see DESC_PREF), which the agent calls
                           with a fixed descriptor and which the old data had
                           wrong on 1.20+.

Overloaded methods: most overloads share one obf name (any is fine). For the
few whose obf names DIVERGE across overloads, we pick by descriptor preference
so the value matches the exact call the agent emits.

Schema (unchanged):
  { "<version>": { "classes": {...}, "methods": {...}, "fields": {...} } }

Usage:
  python3 generate_mappings_official.py             # all >=1.14.4 releases
  python3 generate_mappings_official.py 1.20.5 ...  # specific versions
  OVERWRITE=1 python3 ...   # overwrite existing values too (use with care)
"""
import json, sys, os, re, urllib.request
from collections import Counter

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "trapgaint_assets", "mappings", "mappings.json")
MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
OVERWRITE = os.environ.get("OVERWRITE") == "1"

REQUIRED_CLASSES = {
    "net/minecraft/client/gui/components/BossHealthOverlay",
    "net/minecraft/world/scores/Objective",
    "com/mojang/blaze3d/platform/GlStateManager",
    "com/mojang/blaze3d/platform/NativeImage",
    "com/mojang/blaze3d/systems/RenderSystem",
    "com/mojang/blaze3d/vertex/PoseStack",
    "com/mojang/math/Matrix4f",
    "net/minecraft/client/KeyboardHandler",
    "net/minecraft/client/Minecraft",
    "net/minecraft/client/MouseHandler",
    "com/mojang/blaze3d/platform/Window",
    "net/minecraft/client/gui/Font",
    "net/minecraft/client/gui/Gui",
    "net/minecraft/client/gui/GuiComponent",
    "net/minecraft/client/gui/GuiGraphics",
    "net/minecraft/client/gui/components/LogoRenderer",
    "net/minecraft/client/gui/components/SplashRenderer",
    "net/minecraft/client/gui/screens/LoadingOverlay",
    "net/minecraft/client/gui/screens/Screen",
    "net/minecraft/client/gui/screens/TitleScreen",
    "net/minecraft/client/renderer/GameRenderer",
    "net/minecraft/client/renderer/PanoramaRenderer",
    "net/minecraft/client/renderer/RenderPipelines",
    "net/minecraft/client/renderer/texture/AbstractTexture",
    "net/minecraft/client/renderer/texture/CubeMapTexture",
    "net/minecraft/client/renderer/texture/DynamicTexture",
    "net/minecraft/client/renderer/texture/SimpleTexture",
    "net/minecraft/client/renderer/texture/TextureContents",
    "net/minecraft/client/renderer/texture/TextureManager",
    "net/minecraft/client/renderer/texture/TextureObject",
    "net/minecraft/client/resources/metadata/texture/TextureMetadataSection",
    "net/minecraft/resources/ResourceLocation",
    "net/minecraft/server/packs/VanillaPackResources",
    "net/minecraft/server/packs/resources/MultiPackResourceManager",
    "net/minecraft/server/packs/resources/Resource",
    "net/minecraft/server/packs/resources/ResourceManager",
    # --- HUD mods (Lunar-style) data sources ---
    "net/minecraft/client/Options",
    "net/minecraft/client/OptionInstance",
    "net/minecraft/client/Camera",
    "net/minecraft/client/multiplayer/ClientLevel",
    "net/minecraft/client/multiplayer/ClientPacketListener",
    "net/minecraft/client/multiplayer/PlayerInfo",
    "net/minecraft/client/multiplayer/ServerData",
    "net/minecraft/client/player/LocalPlayer",
    "net/minecraft/world/entity/Entity",
    "net/minecraft/world/entity/LivingEntity",
    "net/minecraft/world/effect/MobEffectInstance",
    "net/minecraft/world/item/ItemStack",
    "net/minecraft/world/level/Level",
    "net/minecraft/world/phys/Vec3",
}

REQUIRED_METHODS = {
    "com/mojang/blaze3d/platform/GlStateManager": {"enableBlend", "disableBlend", "pushMatrix", "popMatrix", "scaled",
                                                    "_enableBlend", "_disableBlend", "_pushMatrix", "_popMatrix", "_scaled", "_scalef",
                                                    "enableAlphaTest", "disableAlphaTest", "color4f"},
    "com/mojang/blaze3d/platform/NativeImage": {"getHeight", "getWidth", "read"},
    "com/mojang/blaze3d/systems/RenderSystem": {"defaultBlendFunc", "enableBlend", "setShaderTexture"},
    "com/mojang/blaze3d/vertex/PoseStack": {"last", "popPose", "pushPose", "scale", "translate"},
    "net/minecraft/client/KeyboardHandler": {"keyPress", "setup"},
    "net/minecraft/client/Minecraft": {"getInstance", "getTextureManager", "getWindow"},
    "net/minecraft/client/MouseHandler": {"onButton", "onMove", "onScroll", "setup"},
    "com/mojang/blaze3d/platform/Window": {"getGuiScaledHeight", "getGuiScaledWidth"},
    "net/minecraft/client/gui/Font": {"draw", "drawInBatch", "drawShadow", "width"},
    "net/minecraft/client/gui/Gui": {"render", "renderCrosshair", "renderHotbar",
                                     "renderPlayerHealth", "renderFood", "renderExperienceBar",
                                     "renderBossOverlay", "displayScoreboardSidebar",
                                     "renderItemHotbar", "renderHotbarAndDecorations"},
    "net/minecraft/client/gui/components/BossHealthOverlay": {"render"},
    "net/minecraft/client/gui/GuiComponent": {"blit", "drawCenteredString", "drawString", "fill"},
    "net/minecraft/client/gui/GuiGraphics": {"blit", "drawCenteredString", "drawString", "fill",
                                             "guiHeight", "guiWidth", "nextStratum", "pose"},
    "net/minecraft/client/gui/components/LogoRenderer": {"renderLogo"},
    "net/minecraft/client/gui/components/SplashRenderer": {"render"},
    "net/minecraft/client/gui/screens/LoadingOverlay": {"render", "getBrandArgb"},
    "net/minecraft/client/gui/screens/Screen": {"init", "render", "renderBackground"},
    "net/minecraft/client/gui/screens/TitleScreen": {"init", "render"},
    "net/minecraft/client/renderer/PanoramaRenderer": {"render"},
    "net/minecraft/client/renderer/texture/CubeMapTexture": {"loadContents"},
    "net/minecraft/client/renderer/texture/DynamicTexture": {"setPixels", "upload"},
    "net/minecraft/client/renderer/texture/TextureContents": {"load"},
    "net/minecraft/client/renderer/texture/TextureManager": {"bind", "bindTexture", "getTexture", "register"},
    "net/minecraft/resources/ResourceLocation": {"getNamespace", "getPath", "parse", "tryParse", "withPath"},
    "net/minecraft/server/packs/resources/Resource": {"open", "source"},
    # --- HUD mods (Lunar-style) data sources ---
    "net/minecraft/client/Camera": {"getPosition"},
    "net/minecraft/client/OptionInstance": {"get", "set"},
    "net/minecraft/client/multiplayer/ClientPacketListener": {"getPlayerInfo"},
    "net/minecraft/client/multiplayer/PlayerInfo": {"getLatency"},
    "net/minecraft/client/player/LocalPlayer": {"getX", "getY", "getZ", "getYRot", "getXRot"},
    "net/minecraft/world/entity/Entity": {"getX", "getY", "getZ", "getYRot", "getXRot", "position"},
    "net/minecraft/world/entity/LivingEntity": {"getArmorSlots", "getActiveEffects"},
    "net/minecraft/world/effect/MobEffectInstance": {"getDuration", "getAmplifier", "getEffect"},
    "net/minecraft/world/item/ItemStack": {"getDamageValue", "getMaxDamage", "isEmpty", "getItem"},
    "net/minecraft/world/level/Level": {"getDayTime", "getGameTime"},
    "net/minecraft/client/renderer/GameRenderer": {"getFov"},
}

REQUIRED_FIELDS = {
    "com/mojang/blaze3d/platform/NativeImage": {"height", "width"},
    "net/minecraft/client/Minecraft": {"font", "fontFilterFishy", "window",
                                       # HUD mods data sources
                                       "player", "level", "options", "fps",
                                       "gameRenderer", "hitResult", "crosshairPickEntity"},
    "net/minecraft/client/MouseHandler": {"mouseGrabbed", "xpos", "ypos"},
    "net/minecraft/client/gui/Font": {"lineHeight"},
    "net/minecraft/client/gui/GuiGraphics": {"pose"},
    "net/minecraft/client/gui/components/LogoRenderer": {"keepLogoThroughFade"},
    "net/minecraft/client/gui/screens/Screen": {"font", "height", "width", "minecraft"},
    "net/minecraft/client/gui/screens/TitleScreen": {"splash"},
    # --- HUD mods (Lunar-style) data sources ---
    "net/minecraft/client/Options": {"gamma", "fov"},
    "net/minecraft/client/OptionInstance": {"value"},
    "net/minecraft/world/entity/Entity": {"position", "yRot", "xRot"},
    "net/minecraft/world/phys/Vec3": {"x", "y", "z"},
}

# Descriptor preference for the handful of methods whose obf names diverge across
# overloads. We pick the overload whose ProGuard arg-list CONTAINS all listed
# substrings (and prefer the SHORTEST such match). Grounded in the descriptors
# the agent actually emits at its call sites.
DESC_PREF = {
    # agent emits drawString(Font, String, int,int,int) -> the String overload
    "net/minecraft/client/gui/GuiGraphics.drawString": ["java.lang.String"],
    # public int width(String)
    "net/minecraft/client/gui/Font.width": ["java.lang.String"],
    # public withPath(String)
    "net/minecraft/resources/ResourceLocation.withPath": ["java.lang.String"],
    # 3-arg init(Minecraft,int,int) is the real init; no-arg is a bridge
    "net/minecraft/client/gui/screens/Screen.init": ["net.minecraft.client.Minecraft"],
    "net/minecraft/client/gui/screens/TitleScreen.init": ["net.minecraft.client.Minecraft"],
    # register(ResourceLocation, AbstractTexture)
    "net/minecraft/client/renderer/texture/TextureManager.register": ["AbstractTexture"],
}


def http_json(url):
    with urllib.request.urlopen(url, timeout=60) as r:
        return json.load(r)


def http_text(url):
    with urllib.request.urlopen(url, timeout=180) as r:
        return r.read().decode("utf-8", "replace")


def parse_proguard(text):
    classes, methods, fields = {}, {}, {}
    cur = None
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        if line[0] not in " \t" and line.rstrip().endswith(":") and " -> " in line:
            clean, obf = line.rstrip()[:-1].split(" -> ")
            cur = clean.strip().replace(".", "/")
            classes[cur] = obf.strip().replace(".", "/")
            continue
        if cur is None:
            continue
        body = line.strip()
        if " -> " not in body:
            continue
        left, obf = body.split(" -> ")
        obf = obf.strip()
        if "(" in left:
            sig = left.split(":")[-1].strip()
            name = sig[: sig.index("(")].strip().split(" ")[-1]
            args = sig[sig.index("(") + 1 : sig.index(")")]
            methods.setdefault(cur, {}).setdefault(name, []).append((args, obf))
        else:
            name = left.strip().split(" ")[-1]
            fields.setdefault(cur, {}).setdefault(name, obf)
    return classes, methods, fields


def pick_method(clean_key, overloads):
    """overloads: list of (args_str, obf). Return chosen obf."""
    obfs = [o for _, o in overloads]
    if len(set(obfs)) == 1:
        return obfs[0]
    pref = DESC_PREF.get(clean_key)
    if pref:
        matches = [(a, o) for a, o in overloads if all(s in a for s in pref)]
        if matches:
            matches.sort(key=lambda ao: len(ao[0]))  # shortest arg-list wins
            return matches[0][1]
    # fall back to most common, first-seen as tie-break
    c = Counter(obfs)
    best = c.most_common(1)[0][1]
    for o in obfs:
        if c[o] == best:
            return o
    return obfs[0]


def build_section(classes, methods, fields):
    out_c, out_m, out_f = {}, {}, {}
    for clean in REQUIRED_CLASSES:
        if clean in classes:
            out_c[clean] = classes[clean]
    for clean, names in REQUIRED_METHODS.items():
        if clean not in methods:
            continue
        for n in names:
            if n in methods[clean]:
                out_m[f"{clean}.{n}"] = pick_method(f"{clean}.{n}", methods[clean][n])
    for clean, names in REQUIRED_FIELDS.items():
        if clean not in fields:
            continue
        for n in names:
            if n in fields[clean]:
                out_f[f"{clean}.{n}"] = fields[clean][n]
    return {"classes": out_c, "methods": out_m, "fields": out_f}


# Keys we will overwrite even in additive mode (validated corrections).
FORCE_FIX = {"net/minecraft/client/gui/GuiGraphics.drawString"}


def merge_section(old, fresh):
    """Additive: keep old values; add missing; force-fix validated keys."""
    if old is None:
        return fresh
    out = {"classes": dict(old.get("classes", {})),
           "methods": dict(old.get("methods", {})),
           "fields": dict(old.get("fields", {}))}
    for sect in ("classes", "methods", "fields"):
        for k, v in fresh[sect].items():
            if OVERWRITE or k not in out[sect] or k in FORCE_FIX:
                out[sect][k] = v
    return out


def version_tuple(vid):
    p = re.findall(r"\d+", vid)
    return tuple(int(x) for x in p[:3]) + (0,) * (3 - len(p[:3]))


def main():
    manifest = http_json(MANIFEST)
    url_by_id = {v["id"]: v["url"] for v in manifest["versions"]}

    targets = sys.argv[1:]
    if not targets:
        targets = [v["id"] for v in manifest["versions"]
                   if v["type"] == "release" and version_tuple(v["id"]) >= (1, 14, 4)]

    existing = json.load(open(OUT)) if os.path.exists(OUT) else {}

    done, added, skipped = 0, 0, []
    for vid in targets:
        if vid not in url_by_id:
            skipped.append((vid, "not in manifest")); continue
        try:
            meta = http_json(url_by_id[vid])
            dl = meta.get("downloads", {})
            if "client_mappings" not in dl:
                skipped.append((vid, "no official mappings")); continue
            classes, methods, fields = parse_proguard(http_text(dl["client_mappings"]["url"]))
            fresh = build_section(classes, methods, fields)
            was_new = vid not in existing
            existing[vid] = merge_section(existing.get(vid), fresh)
            done += 1
            added += 1 if was_new else 0
            tag = "NEW" if was_new else "merge"
            print(f"[{tag}] {vid}: {len(existing[vid]['classes'])}c "
                  f"{len(existing[vid]['methods'])}m {len(existing[vid]['fields'])}f")
        except Exception as e:
            skipped.append((vid, repr(e)))
            print(f"[ERR] {vid}: {e}", file=sys.stderr)

    ordered = dict(sorted(existing.items(), key=lambda kv: version_tuple(kv[0])))
    with open(OUT, "w") as f:
        json.dump(ordered, f, indent=0, separators=(",", ":"))
    print(f"\nWrote {OUT}: {len(ordered)} versions ({done} processed, {added} new)")
    if skipped:
        print("Skipped:")
        for vid, why in skipped:
            print(f"  {vid}: {why}")


if __name__ == "__main__":
    main()
