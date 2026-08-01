package com.dragonclient.mixin;

import com.dragonclient.config.VanillaHudLayout;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.hud.bar.Bar;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Bar.class)
public class MixinExperienceLevel {
    @Inject(method = "drawExperienceLevel", at = @At("HEAD"))
    private static void dragonclient$moveExperienceLevelHead(
        DrawContext context,
        TextRenderer textRenderer,
        int level,
        CallbackInfo ci
    ) {
        VanillaHudLayout.push(context, VanillaHudLayout.Element.EXPERIENCE);
    }

    @Inject(method = "drawExperienceLevel", at = @At("RETURN"))
    private static void dragonclient$moveExperienceLevelReturn(
        DrawContext context,
        TextRenderer textRenderer,
        int level,
        CallbackInfo ci
    ) {
        VanillaHudLayout.pop(context);
    }
}
