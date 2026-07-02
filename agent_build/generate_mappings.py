#!/usr/bin/env python3
"""Download Mojang client mappings and extract needed class/method/field mappings."""
import json, re, sys, urllib.request, os

VERSIONS = [
    "1.21.11", "1.21.10", "1.21.9", "1.21.8", "1.21.7", "1.21.6",
    "1.21.5", "1.21.4", "1.21.3", "1.21.2", "1.21.1", "1.21",
    "1.20.6", "1.20.4", "1.20.3", "1.20.2", "1.20.1", "1.20",
    "1.19.4", "1.19.3", "1.19.2", "1.19.1", "1.19",
    "1.18.2", "1.18.1", "1.18",
    "1.17.1", "1.17",
    "1.16.5", "1.16.4", "1.16.3", "1.16.2", "1.16.1", "1.16",
    "1.15.2", "1.15.1", "1.15",
    "1.14.4", "1.14.3", "1.14.2", "1.14.1", "1.14",
]

NEEDED_CLASSES = {
    "net.minecraft.client.Minecraft",
    "net.minecraft.resources.ResourceLocation",
    "net.minecraft.resources.Identifier",
    "net.minecraft.client.gui.Gui",
    "net.minecraft.client.gui.Font",
    "net.minecraft.client.renderer.texture.DynamicTexture",
    "net.minecraft.client.renderer.texture.TextureManager",
    "net.minecraft.client.renderer.texture.AbstractTexture",
    "net.minecraft.client.renderer.RenderPipelines",
    "net.minecraft.client.MouseHandler",
    "net.minecraft.client.KeyboardHandler",
    "net.minecraft.server.packs.resources.MultiPackResourceManager",
    "net.minecraft.server.packs.resources.Resource",
    "net.minecraft.client.gui.screens.TitleScreen",
    "net.minecraft.client.gui.screens.Screen",
    "net.minecraft.client.gui.GuiGraphics",
    "com.mojang.blaze3d.platform.NativeImage",
    "net.minecraft.client.renderer.texture.TextureContents",
    "net.minecraft.server.packs.resources.ResourceManager",
    "net.minecraft.server.packs.VanillaPackResources",
    "net.minecraft.client.gui.screens.LoadingOverlay",
    "net.minecraft.client.gui.components.SplashRenderer",
    "net.minecraft.client.gui.components.LogoRenderer",
    "net.minecraft.client.gui.GuiComponent",
    "net.minecraft.client.gui.AbstractGui",
    "net.minecraft.client.renderer.GameRenderer",
    "net.minecraft.client.resources.metadata.texture.TextureMetadataSection",
    "net.minecraft.client.renderer.texture.CubeMapTexture",
    "net.minecraft.client.gui.RotatingCubeMapRenderer",
    "net.minecraft.client.renderer.PanoramaRenderer",
    # 1.14-1.19 version support
    "com.mojang.blaze3d.systems.RenderSystem",
    "com.mojang.blaze3d.vertex.PoseStack",
    "com.mojang.math.Matrix4f",
    "com.mojang.blaze3d.platform.GlStateManager",
    "net.minecraft.client.Window",
}

NEEDED_MEMBERS = {
    "net.minecraft.client.Minecraft": {"getInstance", "font", "getTextureManager", "getWindow", "fontFilterFishy"},
    "net.minecraft.resources.ResourceLocation": {"parse", "getPath", "toString", "getNamespace", "withPath", "tryParse"},
    "net.minecraft.resources.Identifier": {"parse", "getPath", "toString", "getNamespace", "withPath", "tryParse"},
    "net.minecraft.client.gui.Gui": {"render", "renderHotbar", "renderCrosshair"},
    "net.minecraft.client.gui.Font": {"width", "drawInBatch", "lineHeight", "draw", "drawShadow"},
    "net.minecraft.client.renderer.texture.DynamicTexture": {"setPixels", "upload"},
    "net.minecraft.client.renderer.texture.TextureManager": {"register", "getTexture", "bind", "bindTexture"},
    "net.minecraft.client.renderer.RenderPipelines": {"POSITION_COLOR_TEX", "POSITION_COLOR", "GUI_TEXTURED"},
    "net.minecraft.client.gui.GuiGraphics": {"fill", "drawString", "drawCenteredString", "blit", "guiWidth", "guiHeight", "pose", "nextStratum"},
    "net.minecraft.client.MouseHandler": {"setup", "onMove", "onScroll", "onButton", "xpos", "ypos", "mouseGrabbed"},
    "net.minecraft.client.KeyboardHandler": {"setup", "keyPress"},
    "net.minecraft.server.packs.resources.MultiPackResourceManager": {"getResource"},
    "net.minecraft.server.packs.resources.Resource": {"source", "open", "streamSupplier"},
    "net.minecraft.client.gui.screens.Screen": {"render", "renderBackground", "font", "width", "height", "minecraft", "init"},
    "net.minecraft.client.gui.screens.TitleScreen": {"render", "init", "splash"},
    "com.mojang.blaze3d.platform.NativeImage": {"read", "width", "height", "getWidth", "getHeight"},
    "net.minecraft.client.renderer.texture.TextureContents": {"load"},
    "net.minecraft.client.gui.GuiComponent": {"fill", "drawString", "drawCenteredString", "blit"},
    "net.minecraft.client.renderer.texture.CubeMapTexture": {"loadContents", "load"},
    "net.minecraft.client.renderer.PanoramaRenderer": {"render"},
    "net.minecraft.client.gui.components.SplashRenderer": {"render"},
    "net.minecraft.client.gui.components.LogoRenderer": {"renderLogo", "keepLogoThroughFade"},
    "net.minecraft.client.gui.screens.LoadingOverlay": {"render", "getBrandArgb"},
    # 1.14-1.19 version support
    "com.mojang.blaze3d.systems.RenderSystem": {"setShaderTexture", "setShader", "enableBlend", "disableBlend", "defaultBlendFunc"},
    "com.mojang.blaze3d.vertex.PoseStack": {"pushPose", "popPose", "scale", "translate", "last"},
    "com.mojang.blaze3d.platform.GlStateManager": {"pushMatrix", "popMatrix", "scaled", "translated", "enableBlend", "disableBlend"},
    "net.minecraft.client.Window": {"getGuiScaledWidth", "getGuiScaledHeight", "getWindow"},
}

def parse_proguard(text):
    classes, methods, fields = {}, {}, {}
    current = None
    for line in text.splitlines():
        if line.startswith('#'): continue
        if not line.startswith('    '):
            m = re.match(r'^(\S+)\s+->\s+(\S+):$', line)
            if m:
                named, obf = m.group(1), m.group(2)
                current = named
                if named in NEEDED_CLASSES:
                    classes[named.replace('.', '/')] = obf.replace('.', '/')
        else:
            if current not in NEEDED_CLASSES: continue
            needed = NEEDED_MEMBERS.get(current, set())
            if not needed: continue
            line = line.strip()
            mm = re.match(r'(?:\d+:\d+:)?(\S+)\s+(\S+)\(([^)]*)\)\s+->\s+(\S+)', line)
            if mm:
                name, obf = mm.group(2), mm.group(4)
                if name in needed and name != obf:
                    methods[current.replace('.', '/') + "." + name] = obf
            else:
                fm = re.match(r'(\S+)\s+(\S+)\s+->\s+(\S+)', line)
                if fm:
                    name, obf = fm.group(2), fm.group(3)
                    if name in needed and name != obf:
                        fields[current.replace('.', '/') + "." + name] = obf
    return {"classes": classes, "methods": methods, "fields": fields}

def main():
    manifest_url = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
    print("Downloading version manifest...")
    manifest = json.loads(urllib.request.urlopen(manifest_url).read())
    version_urls = {v["id"]: v["url"] for v in manifest["versions"]}

    all_mappings = {}
    out_dir = os.path.join(os.path.dirname(__file__), "trapgaint_assets", "mappings")
    os.makedirs(out_dir, exist_ok=True)

    for ver in VERSIONS:
        if ver not in version_urls:
            print(f"  {ver}: not found in manifest, skipping")
            continue
        print(f"  {ver}: downloading version JSON...")
        try:
            ver_json = json.loads(urllib.request.urlopen(version_urls[ver]).read())
            mappings_url = ver_json.get("downloads", {}).get("client_mappings", {}).get("url")
            if not mappings_url:
                print(f"  {ver}: no client_mappings available, skipping")
                continue
            print(f"  {ver}: downloading mappings...")
            mappings_text = urllib.request.urlopen(mappings_url).read().decode()
            result = parse_proguard(mappings_text)
            all_mappings[ver] = result
            print(f"  {ver}: {len(result['classes'])} classes, {len(result['methods'])} methods, {len(result['fields'])} fields")
        except Exception as e:
            print(f"  {ver}: ERROR: {e}")

    out_file = os.path.join(out_dir, "mappings.json")
    with open(out_file, "w") as f:
        json.dump(all_mappings, f, separators=(',', ':'), sort_keys=True)
    print(f"\nWrote {out_file} ({os.path.getsize(out_file)} bytes)")

if __name__ == "__main__":
    main()
