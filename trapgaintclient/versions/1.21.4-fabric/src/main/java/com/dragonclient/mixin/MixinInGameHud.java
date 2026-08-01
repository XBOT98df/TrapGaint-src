package com.dragonclient.mixin;

import com.dragonclient.DragonClientMod;
import com.dragonclient.config.VanillaHudLayout;
import com.dragonclient.module.movement.FreelookModule;
import com.dragonclient.module.visual.CustomCrosshairModule;
import com.dragonclient.module.visual.HitColorModule;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(InGameHud.class)
public class MixinInGameHud {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void dragonclient$hideHudDuringFreelook(DrawContext context, RenderTickCounter tickCounter, CallbackInfo ci) {
        if (FreelookModule.isFreelooking) {
            ci.cancel();
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void onRender(DrawContext context, RenderTickCounter tickCounter, CallbackInfo ci) {
        try {
            MinecraftClient client = MinecraftClient.getInstance();

            if (client.currentScreen != null && client.currentScreen.getClass().getSimpleName().equals("HudEditorScreen")) {
                return;
            }

            DragonClientMod mod = DragonClientMod.getInstance();
            if (mod != null && mod.getHudRenderer() != null) {
                mod.getHudRenderer().render(context, 1.0f);
            }
        } catch (Exception e) {
            DragonClientMod.LOGGER.error("Error rendering HUD", e);
        }
    }

    @Inject(method = "renderHotbar", at = @At("HEAD"))
    private void dragonclient$moveHotbarHead(DrawContext context, RenderTickCounter tickCounter, CallbackInfo ci) {
        VanillaHudLayout.push(context, VanillaHudLayout.Element.HOTBAR);
    }

    @Inject(method = "renderHotbar", at = @At("RETURN"))
    private void dragonclient$moveHotbarReturn(DrawContext context, RenderTickCounter tickCounter, CallbackInfo ci) {
        VanillaHudLayout.pop(context);
    }

    @Inject(method = "renderHealthBar", at = @At("HEAD"))
    private void dragonclient$moveHealthHead(
        DrawContext context,
        PlayerEntity player,
        int x,
        int y,
        int lines,
        int regeneratingHeartIndex,
        float maxHealth,
        int lastHealth,
        int health,
        int absorption,
        boolean blinking,
        CallbackInfo ci
    ) {
        VanillaHudLayout.push(context, VanillaHudLayout.Element.HEALTH);
    }

    @Inject(method = "renderHealthBar", at = @At("RETURN"))
    private void dragonclient$moveHealthReturn(
        DrawContext context,
        PlayerEntity player,
        int x,
        int y,
        int lines,
        int regeneratingHeartIndex,
        float maxHealth,
        int lastHealth,
        int health,
        int absorption,
        boolean blinking,
        CallbackInfo ci
    ) {
        VanillaHudLayout.pop(context);
    }

    @Inject(method = "renderFood", at = @At("HEAD"))
    private void dragonclient$moveHungerHead(
        DrawContext context,
        PlayerEntity player,
        int top,
        int right,
        CallbackInfo ci
    ) {
        VanillaHudLayout.push(context, VanillaHudLayout.Element.HUNGER);
    }

    @Inject(method = "renderFood", at = @At("RETURN"))
    private void dragonclient$moveHungerReturn(
        DrawContext context,
        PlayerEntity player,
        int top,
        int right,
        CallbackInfo ci
    ) {
        VanillaHudLayout.pop(context);
    }

    @Inject(method = "renderExperienceBar", at = @At("HEAD"), require = 0)
    private void dragonclient$moveExperienceBarHead(DrawContext context, int x, CallbackInfo ci) {
        VanillaHudLayout.push(context, VanillaHudLayout.Element.EXPERIENCE);
    }

    @Inject(method = "renderExperienceBar", at = @At("RETURN"), require = 0)
    private void dragonclient$moveExperienceBarReturn(DrawContext context, int x, CallbackInfo ci) {
        VanillaHudLayout.pop(context);
    }

    @Inject(method = "renderExperienceLevel", at = @At("HEAD"), require = 0)
    private void dragonclient$moveExperienceLevelHead(
        DrawContext context,
        RenderTickCounter tickCounter,
        CallbackInfo ci
    ) {
        VanillaHudLayout.push(context, VanillaHudLayout.Element.EXPERIENCE);
    }

    @Inject(method = "renderExperienceLevel", at = @At("RETURN"), require = 0)
    private void dragonclient$moveExperienceLevelReturn(
        DrawContext context,
        RenderTickCounter tickCounter,
        CallbackInfo ci
    ) {
        VanillaHudLayout.pop(context);
    }

    @Inject(method = "renderCrosshair", at = @At("HEAD"), cancellable = true, require = 0)
    private void dragonclient$renderCustomCrosshair(DrawContext context, RenderTickCounter tickCounter, CallbackInfo ci) {
        // Only replace vanilla crosshair when Custom Crosshair is explicitly enabled.
        if (!CustomCrosshairModule.enabled) {
            return;
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.options.hudHidden) {
            return;
        }

        int centerX = client.getWindow().getScaledWidth() / 2;
        int centerY = client.getWindow().getScaledHeight() / 2;

        int color = 0xFFFFFFFF;
        if (HitColorModule.enabled
            && client.crosshairTarget != null
            && client.crosshairTarget.getType() == HitResult.Type.ENTITY) {
            color = HitColorModule.HIT_COLOR;
        }

        int size = Math.max(2, CustomCrosshairModule.CROSSHAIR_SIZE);
        int gap = Math.max(1, CustomCrosshairModule.CROSSHAIR_GAP);
        int thickness = Math.max(1, CustomCrosshairModule.CROSSHAIR_THICKNESS);

        drawCrosshair(context, centerX, centerY, size, gap, thickness, color);
        ci.cancel();
    }

    private static void drawCrosshair(DrawContext context, int cx, int cy, int size, int gap, int thickness, int color) {
        context.fill(cx - thickness, cy - gap - size, cx + thickness + 1, cy - gap, color);
        context.fill(cx - thickness, cy + gap, cx + thickness + 1, cy + gap + size, color);
        context.fill(cx - gap - size, cy - thickness, cx - gap, cy + thickness + 1, color);
        context.fill(cx + gap, cy - thickness, cx + gap + size, cy + thickness + 1, color);
        context.fill(cx, cy, cx + 1, cy + 1, color);
    }
}
