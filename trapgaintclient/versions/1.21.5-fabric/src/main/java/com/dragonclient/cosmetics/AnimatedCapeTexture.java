package com.dragonclient.cosmetics;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Plays a GIF cape as a dynamic texture.
 *
 * The GIF is composed with AWT into PNG frames, which are then decoded once through
 * {@link NativeImage#read(InputStream)}. That call behaves the same on every supported Minecraft
 * version, so the only version specific detail left is the {@link NativeImageBackedTexture}
 * constructor used by {@link #createTexture}. Keeping the decoded frames resident means
 * {@link #tick()} never allocates and never decodes on the render thread.
 */
public final class AnimatedCapeTexture {
    private static final int DEFAULT_DELAY_MS = 100;
    private static final int MIN_DELAY_MS = 20;
    /** Cape textures never need more than this; oversized GIF canvases are downscaled at load. */
    private static final int MAX_FRAME_DIMENSION = 1024;

    private final NativeImageBackedTexture texture;
    private final List<NativeImage> frames;
    private final List<Integer> delaysMs;
    private int currentFrame = 0;
    private long nextFrameAtMs;

    private AnimatedCapeTexture(NativeImageBackedTexture texture, List<NativeImage> frames, List<Integer> delaysMs) {
        this.texture = texture;
        this.frames = frames;
        this.delaysMs = delaysMs;
        this.nextFrameAtMs = System.currentTimeMillis() + delaysMs.get(0);
    }

    public static AnimatedCapeTexture load(Identifier textureId, String debugName, String resourcePath) {
        List<byte[]> framesPng = new ArrayList<>();
        List<Integer> delaysMs = new ArrayList<>();
        if (!decodeGif(resourcePath, framesPng, delaysMs)) {
            return null;
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) {
            return null;
        }

        List<NativeImage> frames = new ArrayList<>(framesPng.size());
        for (byte[] framePng : framesPng) {
            NativeImage frame = decodeFrame(framePng);
            if (frame == null) {
                closeImages(frames);
                return null;
            }
            frames.add(frame);
        }

        // The texture owns the image it is given, so it gets a copy of the first frame.
        NativeImageBackedTexture texture = createTexture(debugName, copyImage(frames.get(0)));
        client.getTextureManager().registerTexture(textureId, texture);
        return new AnimatedCapeTexture(texture, frames, delaysMs);
    }

    /** Must be called on the render thread; uploads the next frame once its delay elapsed. */
    public void tick() {
        if (frames.size() <= 1) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now < nextFrameAtMs) {
            return;
        }

        currentFrame = (currentFrame + 1) % frames.size();
        NativeImage frame = frames.get(currentFrame);
        NativeImage target = texture.getImage();
        if (target != null && target.getWidth() == frame.getWidth() && target.getHeight() == frame.getHeight()) {
            target.copyFrom(frame);
        } else {
            // setImage() closes the previous image and takes ownership of the copy.
            texture.setImage(copyImage(frame));
        }
        texture.upload();

        nextFrameAtMs = now + delaysMs.get(currentFrame);
    }

    public void close() {
        texture.close();
        closeImages(frames);
        delaysMs.clear();
    }

    private static void closeImages(List<NativeImage> images) {
        for (NativeImage image : images) {
            image.close();
        }
        images.clear();
    }

    private static NativeImage copyImage(NativeImage source) {
        NativeImage copy = new NativeImage(source.getWidth(), source.getHeight(), true);
        copy.copyFrom(source);
        return copy;
    }

    private static NativeImageBackedTexture createTexture(String debugName, NativeImage image) {
        return new NativeImageBackedTexture(() -> debugName, image);
    }

    private static NativeImage decodeFrame(byte[] pngBytes) {
        try (InputStream stream = new ByteArrayInputStream(pngBytes)) {
            return NativeImage.read(stream);
        } catch (Exception e) {
            System.err.println("[DragonClient] Failed to decode animated cape frame: " + e.getMessage());
            return null;
        }
    }

    private static boolean decodeGif(String resourcePath, List<byte[]> framesPng, List<Integer> delaysMs) {
        InputStream resourceStream = AnimatedCapeTexture.class.getClassLoader().getResourceAsStream(resourcePath);
        if (resourceStream == null) {
            System.err.println("[DragonClient] Missing animated cape resource: " + resourcePath);
            return false;
        }

        // Memory cached streams keep decoding independent of a writable java.io.tmpdir.
        try (InputStream stream = resourceStream; ImageInputStream imageStream = new MemoryCacheImageInputStream(stream)) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(imageStream);
            if (!readers.hasNext()) {
                System.err.println("[DragonClient] No GIF reader available for: " + resourcePath);
                return false;
            }

            ImageReader reader = readers.next();
            try {
                reader.setInput(imageStream, false, false);

                int frameCount = reader.getNumImages(true);
                if (frameCount <= 0) {
                    System.err.println("[DragonClient] Animated cape has no frames: " + resourcePath);
                    return false;
                }

                BufferedImage firstFrame = reader.read(0);
                int[] canvasSize = readLogicalScreenSize(reader.getStreamMetadata(), firstFrame.getWidth(), firstFrame.getHeight());
                BufferedImage composedFrame = new BufferedImage(canvasSize[0], canvasSize[1], BufferedImage.TYPE_INT_ARGB);
                // Composition stays at full canvas size so frame offsets and disposal remain exact;
                // only the encoded output is capped, and by a factor shared by every frame.
                int[] frameSize = fitToMaxDimension(canvasSize[0], canvasSize[1]);

                for (int i = 0; i < frameCount; i++) {
                    BufferedImage frame = i == 0 ? firstFrame : reader.read(i);
                    IIOMetadata metadata = reader.getImageMetadata(i);
                    int left = readImageLeft(metadata);
                    int top = readImageTop(metadata);
                    String disposalMethod = readDisposalMethod(metadata);

                    BufferedImage previousComposed = null;
                    if ("restoreToPrevious".equals(disposalMethod)) {
                        previousComposed = copyBufferedImage(composedFrame);
                    }

                    Graphics2D graphics = composedFrame.createGraphics();
                    graphics.setComposite(AlphaComposite.SrcOver);
                    graphics.drawImage(frame, left, top, null);
                    graphics.dispose();

                    byte[] pngBytes = encodePng(composedFrame, frameSize[0], frameSize[1]);
                    if (pngBytes == null) {
                        return false;
                    }
                    framesPng.add(pngBytes);
                    delaysMs.add(readDelayMs(metadata));

                    if ("restoreToBackgroundColor".equals(disposalMethod)) {
                        clearRect(composedFrame, left, top, frame.getWidth(), frame.getHeight());
                    } else if ("restoreToPrevious".equals(disposalMethod) && previousComposed != null) {
                        composedFrame = previousComposed;
                    }
                }
                return !framesPng.isEmpty();
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            System.err.println("[DragonClient] Failed to load animated cape: " + e.getMessage());
            return false;
        }
    }

    private static int[] fitToMaxDimension(int width, int height) {
        if (width <= MAX_FRAME_DIMENSION && height <= MAX_FRAME_DIMENSION) {
            return new int[] { width, height };
        }

        double scale = Math.min((double) MAX_FRAME_DIMENSION / width, (double) MAX_FRAME_DIMENSION / height);
        return new int[] {
            Math.max(1, (int) Math.round(width * scale)),
            Math.max(1, (int) Math.round(height * scale))
        };
    }

    private static byte[] encodePng(BufferedImage image, int targetWidth, int targetHeight) {
        try {
            BufferedImage encoded = image;
            if (targetWidth != image.getWidth() || targetHeight != image.getHeight()) {
                encoded = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_ARGB);
                Graphics2D graphics = encoded.createGraphics();
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.setComposite(AlphaComposite.Src);
                graphics.drawImage(image, 0, 0, targetWidth, targetHeight, null);
                graphics.dispose();
            }

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            boolean written;
            try (MemoryCacheImageOutputStream imageOutput = new MemoryCacheImageOutputStream(output)) {
                written = ImageIO.write(encoded, "png", imageOutput);
            }
            if (!written) {
                System.err.println("[DragonClient] No PNG writer available for animated cape frames");
                return null;
            }
            return output.toByteArray();
        } catch (Exception e) {
            System.err.println("[DragonClient] Failed to encode animated cape frame: " + e.getMessage());
            return null;
        }
    }

    private static int[] readLogicalScreenSize(IIOMetadata metadata, int fallbackWidth, int fallbackHeight) {
        if (metadata == null) {
            return new int[] { fallbackWidth, fallbackHeight };
        }

        try {
            Node root = metadata.getAsTree("javax_imageio_gif_stream_1.0");
            Node descriptor = findFirstNode(root, "LogicalScreenDescriptor");
            if (descriptor == null) {
                return new int[] { fallbackWidth, fallbackHeight };
            }
            NamedNodeMap attributes = descriptor.getAttributes();
            if (attributes == null) {
                return new int[] { fallbackWidth, fallbackHeight };
            }

            int width = parsePositiveInt(attributes.getNamedItem("logicalScreenWidth"), fallbackWidth);
            int height = parsePositiveInt(attributes.getNamedItem("logicalScreenHeight"), fallbackHeight);
            return new int[] { width, height };
        } catch (Exception ignored) {
            return new int[] { fallbackWidth, fallbackHeight };
        }
    }

    private static int readImageLeft(IIOMetadata metadata) {
        NamedNodeMap attributes = readImageDescriptorAttributes(metadata);
        return attributes == null ? 0 : parsePositiveInt(attributes.getNamedItem("imageLeftPosition"), 0);
    }

    private static int readImageTop(IIOMetadata metadata) {
        NamedNodeMap attributes = readImageDescriptorAttributes(metadata);
        return attributes == null ? 0 : parsePositiveInt(attributes.getNamedItem("imageTopPosition"), 0);
    }

    private static NamedNodeMap readImageDescriptorAttributes(IIOMetadata metadata) {
        if (metadata == null) {
            return null;
        }

        try {
            Node root = metadata.getAsTree("javax_imageio_gif_image_1.0");
            Node descriptor = findFirstNode(root, "ImageDescriptor");
            return descriptor == null ? null : descriptor.getAttributes();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String readDisposalMethod(IIOMetadata metadata) {
        if (metadata == null) {
            return "none";
        }

        try {
            Node root = metadata.getAsTree("javax_imageio_gif_image_1.0");
            Node gce = findFirstNode(root, "GraphicControlExtension");
            if (gce == null) {
                return "none";
            }
            NamedNodeMap attributes = gce.getAttributes();
            if (attributes == null) {
                return "none";
            }
            Node disposalNode = attributes.getNamedItem("disposalMethod");
            if (disposalNode == null) {
                return "none";
            }
            return disposalNode.getNodeValue();
        } catch (Exception ignored) {
            return "none";
        }
    }

    private static Node findFirstNode(Node node, String name) {
        if (node == null) {
            return null;
        }
        if (name.equals(node.getNodeName())) {
            return node;
        }

        Node child = node.getFirstChild();
        while (child != null) {
            Node found = findFirstNode(child, name);
            if (found != null) {
                return found;
            }
            child = child.getNextSibling();
        }
        return null;
    }

    private static int parsePositiveInt(Node node, int fallback) {
        if (node == null) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(node.getNodeValue());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static BufferedImage copyBufferedImage(BufferedImage source) {
        BufferedImage copy = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = copy.createGraphics();
        graphics.setComposite(AlphaComposite.Src);
        graphics.drawImage(source, 0, 0, null);
        graphics.dispose();
        return copy;
    }

    private static void clearRect(BufferedImage image, int left, int top, int width, int height) {
        int startX = Math.max(0, left);
        int startY = Math.max(0, top);
        int endX = Math.min(image.getWidth(), left + width);
        int endY = Math.min(image.getHeight(), top + height);

        for (int y = startY; y < endY; y++) {
            for (int x = startX; x < endX; x++) {
                image.setRGB(x, y, 0x00000000);
            }
        }
    }

    private static int readDelayMs(IIOMetadata metadata) {
        if (metadata == null) {
            return DEFAULT_DELAY_MS;
        }

        try {
            Node root = metadata.getAsTree("javax_imageio_gif_image_1.0");
            return Math.max(findDelayMs(root), MIN_DELAY_MS);
        } catch (Exception e) {
            return DEFAULT_DELAY_MS;
        }
    }

    private static int findDelayMs(Node node) {
        if (node == null) {
            return DEFAULT_DELAY_MS;
        }

        if ("GraphicControlExtension".equals(node.getNodeName())) {
            NamedNodeMap attributes = node.getAttributes();
            if (attributes != null) {
                Node delayNode = attributes.getNamedItem("delayTime");
                if (delayNode != null) {
                    try {
                        return Math.max(Integer.parseInt(delayNode.getNodeValue()) * 10, DEFAULT_DELAY_MS);
                    } catch (NumberFormatException ignored) {
                        return DEFAULT_DELAY_MS;
                    }
                }
            }
            return DEFAULT_DELAY_MS;
        }

        Node child = node.getFirstChild();
        while (child != null) {
            int delay = findDelayMs(child);
            if (delay != DEFAULT_DELAY_MS) {
                return delay;
            }
            child = child.getNextSibling();
        }
        return DEFAULT_DELAY_MS;
    }
}
