package com.dragonclient.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.DrawContext;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumMap;

public final class VanillaHudLayout {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_DIR = Paths.get(System.getProperty("user.home"), ".dragonclient");
    private static final File CONFIG_FILE = CONFIG_DIR.resolve("vanilla-hud.json").toFile();
    private static final EnumMap<Element, Position> POSITIONS = new EnumMap<>(Element.class);
    private static boolean loaded;

    private VanillaHudLayout() {
    }

    public enum Element {
        HOTBAR("Hotbar", 182, 22) {
            @Override
            public int defaultX(int screenWidth) {
                return screenWidth / 2 - 91;
            }

            @Override
            public int defaultY(int screenHeight) {
                return screenHeight - 22;
            }
        },
        HEALTH("Hearts", 81, 10) {
            @Override
            public int defaultX(int screenWidth) {
                return screenWidth / 2 - 91;
            }

            @Override
            public int defaultY(int screenHeight) {
                return screenHeight - 39;
            }
        },
        HUNGER("Hunger", 81, 10) {
            @Override
            public int defaultX(int screenWidth) {
                return screenWidth / 2 + 10;
            }

            @Override
            public int defaultY(int screenHeight) {
                return screenHeight - 39;
            }
        },
        EXPERIENCE("Experience", 182, 5) {
            @Override
            public int defaultX(int screenWidth) {
                return screenWidth / 2 - 91;
            }

            @Override
            public int defaultY(int screenHeight) {
                return screenHeight - 29;
            }
        };

        private final String displayName;
        private final int width;
        private final int height;

        Element(String displayName, int width, int height) {
            this.displayName = displayName;
            this.width = width;
            this.height = height;
        }

        public String getDisplayName() {
            return displayName;
        }

        public int getWidth() {
            return width;
        }

        public int getHeight() {
            return height;
        }

        public abstract int defaultX(int screenWidth);

        public abstract int defaultY(int screenHeight);
    }

    public static int getOffsetX(Element element) {
        ensureLoaded();
        return POSITIONS.get(element).offsetX;
    }

    public static int getOffsetY(Element element) {
        ensureLoaded();
        return POSITIONS.get(element).offsetY;
    }

    public static int getX(Element element, int screenWidth) {
        return element.defaultX(screenWidth) + getOffsetX(element);
    }

    public static int getY(Element element, int screenHeight) {
        return element.defaultY(screenHeight) + getOffsetY(element);
    }

    public static void setPosition(Element element, int x, int y, int screenWidth, int screenHeight) {
        ensureLoaded();
        int clampedX = Math.max(4 - element.getWidth(), Math.min(screenWidth - 4, x));
        int clampedY = Math.max(4 - element.getHeight(), Math.min(screenHeight - 4, y));
        Position position = POSITIONS.get(element);
        position.offsetX = clampedX - element.defaultX(screenWidth);
        position.offsetY = clampedY - element.defaultY(screenHeight);
    }

    public static void reset(Element element) {
        ensureLoaded();
        POSITIONS.put(element, new Position());
    }

    public static void push(DrawContext context, Element element) {
        context.getMatrices().pushMatrix();
        context.getMatrices().translate(getOffsetX(element), getOffsetY(element));
    }

    public static void pop(DrawContext context) {
        context.getMatrices().popMatrix();
    }

    public static synchronized void save() {
        ensureLoaded();
        try {
            Files.createDirectories(CONFIG_DIR);
            JsonObject root = new JsonObject();
            root.addProperty("layoutVersion", 1);
            JsonObject elements = new JsonObject();
            for (Element element : Element.values()) {
                Position position = POSITIONS.get(element);
                JsonObject data = new JsonObject();
                data.addProperty("offsetX", position.offsetX);
                data.addProperty("offsetY", position.offsetY);
                elements.add(element.name(), data);
            }
            root.add("elements", elements);
            try (FileWriter writer = new FileWriter(CONFIG_FILE)) {
                GSON.toJson(root, writer);
            }
        } catch (Exception e) {
            System.err.println("[DragonClient] Failed to save vanilla HUD layout: " + e.getMessage());
        }
    }

    private static synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        for (Element element : Element.values()) {
            POSITIONS.put(element, new Position());
        }
        if (CONFIG_FILE.exists()) {
            try (FileReader reader = new FileReader(CONFIG_FILE)) {
                JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
                JsonObject elements = root.getAsJsonObject("elements");
                if (elements != null) {
                    for (Element element : Element.values()) {
                        JsonObject data = elements.getAsJsonObject(element.name());
                        if (data != null) {
                            Position position = POSITIONS.get(element);
                            position.offsetX = data.has("offsetX") ? data.get("offsetX").getAsInt() : 0;
                            position.offsetY = data.has("offsetY") ? data.get("offsetY").getAsInt() : 0;
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("[DragonClient] Failed to load vanilla HUD layout: " + e.getMessage());
            }
        }
        loaded = true;
    }

    private static final class Position {
        private int offsetX;
        private int offsetY;
    }
}
