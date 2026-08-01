package com.mojang.blaze3d.systems;

/**
 * Stand-in for the game's shader-colour holder, so the trapgaint$push/pop pair
 * the agent generates for the eras whose blit carries no colour of its own can
 * be run and watched offline. Only the two methods that generated code calls
 * exist here; blaze3d is never obfuscated, so these are the real names.
 */
public class RenderSystem {

    /** The live colour, replaced on every set the way the real one behaves. */
    public static float[] color = {1.0F, 0.5F, 0.25F, 1.0F};

    /** How many times the colour was written, so "never touched" is testable. */
    public static int sets = 0;

    public static float[] getShaderColor() {
        return color;
    }

    public static void setShaderColor(float r, float g, float b, float a) {
        color = new float[] {r, g, b, a};
        sets++;
    }
}
