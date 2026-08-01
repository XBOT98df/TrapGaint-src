package com.dragonclient.gui;

import com.dragonclient.DragonClientMod;
import com.dragonclient.config.VanillaHudLayout;
import com.dragonclient.module.Module;
import com.dragonclient.module.hud.HudModule;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;

public class HudEditorScreen extends Screen {
    private static final int HUD_REFERENCE_GUI_SCALE = 2;
    private static final int OUTLINE_THICKNESS = 1;

    private HudModule selectedModule;
    private VanillaHudLayout.Element selectedVanillaElement;
    private boolean draggingVanilla;
    private int dragOffsetX;
    private int dragOffsetY;

    public HudEditorScreen() {
        super(Text.literal("HUD Editor"));
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // Keep the live game visible while arranging HUD elements.
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        MinecraftClient client = MinecraftClient.getInstance();
        float hudScale = getHudReferenceScale(client);
        int transformedMouseX = Math.round(mouseX / hudScale);
        int transformedMouseY = Math.round(mouseY / hudScale);

        if (selectedModule != null && selectedModule.isDragging()) {
            selectedModule.setX(transformedMouseX - dragOffsetX);
            selectedModule.setY(transformedMouseY - dragOffsetY);
        }
        if (selectedVanillaElement != null && draggingVanilla) {
            VanillaHudLayout.setPosition(
                selectedVanillaElement,
                mouseX - dragOffsetX,
                mouseY - dragOffsetY,
                width,
                height
            );
        }

        var matrices = context.getMatrices();
        matrices.pushMatrix();
        matrices.scale(hudScale, hudScale);
        for (Module module : DragonClientMod.getInstance().getModuleManager().getEnabledModules()) {
            if (module instanceof HudModule hudModule) {
                matrices.pushMatrix();
                matrices.translate(hudModule.getX(), hudModule.getY());
                matrices.scale(hudModule.getScale(), hudModule.getScale());
                matrices.translate(-hudModule.getX(), -hudModule.getY());
                hudModule.render(context, delta);
                matrices.popMatrix();
            }
        }
        matrices.popMatrix();

        drawCustomHandles(context, hudScale, mouseX, mouseY);
        drawVanillaHandles(context, mouseX, mouseY);

        String status = selectedVanillaElement != null
            ? selectedVanillaElement.getDisplayName()
            : selectedModule != null
                ? selectedModule.getName() + "  " + String.format("%.1fx", selectedModule.getScale())
                : "HUD Editor";
        int statusWidth = textRenderer.getWidth(status);
        int statusX = (width - statusWidth) / 2;
        context.fill(statusX - 6, 6, statusX + statusWidth + 6, 21, 0x70000000);
        context.drawText(textRenderer, status, statusX, 9, 0xFFFFFFFF, true);
    }

    private void drawVanillaHandles(DrawContext context, int mouseX, int mouseY) {
        for (VanillaHudLayout.Element element : VanillaHudLayout.Element.values()) {
            int x = VanillaHudLayout.getX(element, width);
            int y = VanillaHudLayout.getY(element, height);
            int right = x + element.getWidth();
            int bottom = y + element.getHeight();
            boolean hovered = isInside(mouseX, mouseY, x, y, right, bottom);
            boolean selected = element == selectedVanillaElement;
            int color = selected ? 0xFF4DE1C1 : hovered ? 0xFFFFD36D : 0x80FFFFFF;

            if (selected || hovered) {
                context.fill(x, y, right, bottom, selected ? 0x184DE1C1 : 0x18FFD36D);
            }
            drawOutline(context, x, y, right, bottom, color);

            if (selected || hovered) {
                String label = element.getDisplayName();
                int labelWidth = textRenderer.getWidth(label);
                int labelY = Math.max(2, y - 11);
                context.fill(x, labelY, x + labelWidth + 4, labelY + 10, 0xB0FFFFFF);
                context.drawText(textRenderer, label, x + 2, labelY + 1, 0xFF101010, false);
            }
        }
    }

    private void drawCustomHandles(DrawContext context, float hudScale, int mouseX, int mouseY) {
        for (Module module : DragonClientMod.getInstance().getModuleManager().getEnabledModules()) {
            if (!(module instanceof HudModule hudModule)) {
                continue;
            }
            int x = Math.round(hudModule.getX() * hudScale);
            int y = Math.round(hudModule.getY() * hudScale);
            int elementWidth = Math.round(hudModule.getWidth() * hudModule.getScale() * hudScale);
            int elementHeight = Math.round(hudModule.getHeight() * hudModule.getScale() * hudScale);
            if (elementWidth <= 0 || elementHeight <= 0) {
                continue;
            }
            boolean hovered = isInside(mouseX, mouseY, x, y, x + elementWidth, y + elementHeight);
            boolean selected = hudModule == selectedModule;
            int color = selected ? 0xFF4DE1C1 : hovered ? 0xFFFFD36D : 0x60FFFFFF;
            drawOutline(context, x, y, x + elementWidth, y + elementHeight, color);
        }
    }

    private static void drawOutline(DrawContext context, int left, int top, int right, int bottom, int color) {
        context.fill(left, top, right, top + OUTLINE_THICKNESS, color);
        context.fill(left, bottom - OUTLINE_THICKNESS, right, bottom, color);
        context.fill(left, top, left + OUTLINE_THICKNESS, bottom, color);
        context.fill(right - OUTLINE_THICKNESS, top, right, bottom, color);
    }

    @Override
    public boolean mouseClicked(Click click, boolean doubleClick) {
        return mouseClicked(click.x(), click.y(), click.button());
    }

    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 1) {
            for (VanillaHudLayout.Element element : VanillaHudLayout.Element.values()) {
                if (isInside(element, mouseX, mouseY)) {
                    VanillaHudLayout.reset(element);
                    selectedVanillaElement = element;
                    selectedModule = null;
                    return true;
                }
            }
            return false;
        }
        if (button != 0) {
            return false;
        }

        for (VanillaHudLayout.Element element : VanillaHudLayout.Element.values()) {
            if (isInside(element, mouseX, mouseY)) {
                clearDraggingState();
                selectedVanillaElement = element;
                selectedModule = null;
                draggingVanilla = true;
                dragOffsetX = (int) Math.round(mouseX) - VanillaHudLayout.getX(element, width);
                dragOffsetY = (int) Math.round(mouseY) - VanillaHudLayout.getY(element, height);
                return true;
            }
        }

        MinecraftClient client = MinecraftClient.getInstance();
        float hudScale = getHudReferenceScale(client);
        int transformedMouseX = Math.round((float) mouseX / hudScale);
        int transformedMouseY = Math.round((float) mouseY / hudScale);

        for (Module module : DragonClientMod.getInstance().getModuleManager().getEnabledModules()) {
            if (!(module instanceof HudModule hudModule)) {
                continue;
            }
            int elementWidth = Math.round(hudModule.getWidth() * hudModule.getScale());
            int elementHeight = Math.round(hudModule.getHeight() * hudModule.getScale());
            if (elementWidth <= 0 || elementHeight <= 0) {
                continue;
            }
            if (isInside(
                transformedMouseX,
                transformedMouseY,
                hudModule.getX(),
                hudModule.getY(),
                hudModule.getX() + elementWidth,
                hudModule.getY() + elementHeight
            )) {
                clearDraggingState();
                selectedModule = hudModule;
                selectedVanillaElement = null;
                hudModule.setDragging(true);
                dragOffsetX = transformedMouseX - hudModule.getX();
                dragOffsetY = transformedMouseY - hudModule.getY();
                return true;
            }
        }

        clearDraggingState();
        selectedModule = null;
        selectedVanillaElement = null;
        return false;
    }

    @Override
    public boolean mouseReleased(Click click) {
        return mouseReleased(click.x(), click.y(), click.button());
    }

    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == 0 && (draggingVanilla || selectedModule != null)) {
            clearDraggingState();
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(Click click, double deltaX, double deltaY) {
        return mouseDragged(click.x(), click.y(), click.button(), deltaX, deltaY);
    }

    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (button != 0) {
            return false;
        }
        if (selectedVanillaElement != null && draggingVanilla) {
            VanillaHudLayout.setPosition(
                selectedVanillaElement,
                (int) Math.round(mouseX) - dragOffsetX,
                (int) Math.round(mouseY) - dragOffsetY,
                width,
                height
            );
            return true;
        }
        if (selectedModule != null && selectedModule.isDragging()) {
            float hudScale = getHudReferenceScale(MinecraftClient.getInstance());
            selectedModule.setX(Math.round((float) mouseX / hudScale) - dragOffsetX);
            selectedModule.setY(Math.round((float) mouseY / hudScale) - dragOffsetY);
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (selectedModule == null) {
            return false;
        }
        selectedModule.setScale(selectedModule.getScale() + (float) verticalAmount * 0.1f);
        return true;
    }

    @Override
    public void close() {
        clearDraggingState();
        DragonClientMod.getInstance().getModuleManager().saveConfig();
        VanillaHudLayout.save();
        super.close();
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private boolean isInside(VanillaHudLayout.Element element, double mouseX, double mouseY) {
        int x = VanillaHudLayout.getX(element, width);
        int y = VanillaHudLayout.getY(element, height);
        return isInside(mouseX, mouseY, x, y, x + element.getWidth(), y + element.getHeight());
    }

    private static boolean isInside(double mouseX, double mouseY, int left, int top, int right, int bottom) {
        return mouseX >= left && mouseX <= right && mouseY >= top && mouseY <= bottom;
    }

    private void clearDraggingState() {
        draggingVanilla = false;
        if (selectedModule != null) {
            selectedModule.setDragging(false);
        }
    }

    private static float getHudReferenceScale(MinecraftClient client) {
        if (client == null || client.getWindow() == null) {
            return 1.0f;
        }
        double currentScale = client.getWindow().getScaleFactor();
        return currentScale > 0.0d ? (float) (HUD_REFERENCE_GUI_SCALE / currentScale) : 1.0f;
    }
}
