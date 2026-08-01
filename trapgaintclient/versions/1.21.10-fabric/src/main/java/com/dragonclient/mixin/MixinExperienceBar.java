package com.dragonclient.mixin;

import com.dragonclient.config.VanillaHudLayout;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.hud.bar.ExperienceBar;
import net.minecraft.client.render.RenderTickCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ExperienceBar.class)
public class MixinExperienceBar {
    @Inject(method = "renderBar", at = @At("HEAD"))
    private void dragonclient$moveExperienceBarHead(
        DrawContext context,
        RenderTickCounter tickCounter,
        CallbackInfo ci
    ) {
        VanillaHudLayout.push(context, VanillaHudLayout.Element.EXPERIENCE);
    }

    @Inject(method = "renderBar", at = @At("RETURN"))
    private void dragonclient$moveExperienceBarReturn(
        DrawContext context,
        RenderTickCounter tickCounter,
        CallbackInfo ci
    ) {
        VanillaHudLayout.pop(context);
    }
}
