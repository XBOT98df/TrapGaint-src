package org.trapgaint.client.agent;

/**
 * Plays the launcher-selected GIF cape over the texture Minecraft already loaded
 * for the profile's cape.
 *
 * The launcher writes two files: a PNG holding the GIF's first frame, which is what
 * authlib serves and what a client without this agent renders, and the untouched GIF
 * (-Ddragon.cape.animated.path). Frames are composed with AWT and encoded to PNG on a
 * background thread, then decoded through NativeImage and pushed into a DynamicTexture
 * registered under the cape's own texture id, so the vanilla cape and elytra renderers
 * pick the animation up without a render hook of their own.
 *
 * Design rules follow HudMods: Java 8 only, mapped reflection with shape fallbacks,
 * and every path fails open — a cape that cannot be resolved simply stays static.
 */
public final class AnimatedCape {

    private AnimatedCape() {}

    /** Cape textures never need more than this; oversized GIF canvases are downscaled at load. */
    private static final int MAX_FRAME_DIMENSION = 1024;
    private static final int DEFAULT_DELAY_MS = 100;
    private static final int MIN_DELAY_MS = 20;
    private static final long SCAN_INTERVAL_MS = 500L;
    private static final String LABEL = "trapgaint_animated_cape";

    private static boolean started;
    private static volatile boolean disabled;

    // GIF frames, published once by the worker thread.
    private static volatile byte[][] framesPng;
    private static volatile int[] delaysMs;

    // Reflection, resolved once on the render thread.
    private static volatile java.lang.reflect.Method mRead;   // NativeImage.read(InputStream)
    private static java.lang.reflect.Method mSetPixels, mUpload, mRegister, mGetTexture;
    private static java.lang.reflect.Constructor<?> cTexture;
    private static Object textureManager;
    private static final java.util.List<java.util.Map<Object, Object>> textureMaps =
        new java.util.ArrayList<java.util.Map<Object, Object>>();
    private static boolean resolved, resolveBroken;
    private static String[] tokens;

    // Playback state, render thread only.
    private static Object capeTextureId;
    private static Object ownTexture;
    private static int currentFrame;
    private static long nextFrameAtMs;
    private static long nextScanAtMs;

    // Hand-off of the next decoded frame from the worker to the render thread.
    private static final Object LOCK = new Object();
    private static int wantIndex = -1;
    private static int haveIndex = -1;
    private static Object haveImage;

    // ======================= render thread =======================

    /** Per-frame entry, called from {@link HudMods#render} once Minecraft is resolved. */
    public static void tick(Object minecraft) {
        if (disabled || minecraft == null) return;
        try {
            tickInner(minecraft);
        } catch (Throwable t) {
            // A cape is cosmetic: never let it break the frame, and never retry a
            // failure every frame either.
            disabled = true;
        }
    }

    private static void tickInner(Object minecraft) throws Exception {
        if (!started) {
            started = true;
            String path = System.getProperty("dragon.cape.animated.path");
            java.io.File gif = path == null || path.trim().isEmpty()
                ? null : new java.io.File(path.trim());
            if (gif == null || !gif.isFile()) { disabled = true; return; }
            startWorker(gif);
        }

        byte[][] frames = framesPng;
        if (frames == null) return;                        // still composing
        if (frames.length <= 1) { disabled = true; return; } // nothing to animate
        if (!resolve(minecraft)) return;
        if (!ensureOwnTexture(frames)) return;
        advance(frames);
    }

    private static boolean resolve(Object minecraft) throws Exception {
        if (resolved) return true;
        if (resolveBroken) return false;

        ClassLoader cl = minecraft.getClass().getClassLoader();
        if (cl == null) cl = ClassLoader.getSystemClassLoader();
        Class<?> managerClass = HudMods.load(cl, "net/minecraft/client/renderer/texture/TextureManager");
        Class<?> textureClass = HudMods.load(cl, "net/minecraft/client/renderer/texture/DynamicTexture");
        Class<?> imageClass = HudMods.load(cl, "com/mojang/blaze3d/platform/NativeImage");

        textureManager = readTextureManager(minecraft, managerClass);
        if (textureManager == null) return false;           // too early; retry next frame
        collectTextureMaps(managerClass);
        if (textureMaps.isEmpty()) { resolveBroken = true; return false; }

        mRead = imageReader(imageClass);
        cTexture = imageConstructor(textureClass, imageClass);
        mSetPixels = pixelSetter(textureClass, imageClass);
        mUpload = uploader(textureClass);
        if (mRead == null || cTexture == null || mSetPixels == null || mUpload == null) {
            resolveBroken = true;
            return false;
        }

        synchronized (LOCK) { LOCK.notifyAll(); }           // worker waits for mRead
        resolved = true;
        return true;
    }

    /** @return true when {@link #ownTexture} is registered under the cape texture id. */
    private static boolean ensureOwnTexture(byte[][] frames) throws Exception {
        if (ownTexture != null) {
            if (mGetTexture == null) return true;           // cannot verify; assume ours
            if (mGetTexture.invoke(textureManager, capeTextureId) == ownTexture) return true;
            // A resource reload replaced (and closed) our texture, so build a new one.
            ownTexture = null;
        }

        long now = System.currentTimeMillis();
        if (capeTextureId == null) {
            if (now < nextScanAtMs) return false;
            nextScanAtMs = now + SCAN_INTERVAL_MS;
            capeTextureId = findCapeTextureId();
            if (capeTextureId == null) return false;        // cape not loaded yet
            resolveManagerMethods();
        }

        Object image = decodeFrame(frames[currentFrame]);
        if (image == null) { disabled = true; return false; }
        Object texture = newTexture(image);
        if (texture == null) { closeImage(image); disabled = true; return false; }

        if (mRegister != null) {
            mRegister.invoke(textureManager, capeTextureId, texture);
        } else {
            // register() is how the manager also drops the texture it replaces, so the
            // raw map is only used when its shape could not be resolved.
            for (java.util.Map<Object, Object> map : textureMaps) {
                if (map.containsKey(capeTextureId)) { map.put(capeTextureId, texture); break; }
            }
        }
        ownTexture = texture;
        nextFrameAtMs = now + delay(currentFrame);
        synchronized (LOCK) {                               // have the next frame ready in time
            wantIndex = (currentFrame + 1) % frames.length;
            LOCK.notifyAll();
        }
        return true;
    }

    private static void advance(byte[][] frames) throws Exception {
        long now = System.currentTimeMillis();
        if (now < nextFrameAtMs) return;

        int next = (currentFrame + 1) % frames.length;
        Object image = null;
        synchronized (LOCK) {
            if (haveIndex == next && haveImage != null) {
                image = haveImage;
                haveImage = null;
                haveIndex = -1;
            }
        }
        if (image == null) image = decodeFrame(frames[next]);  // worker fell behind
        if (image == null) { disabled = true; return; }

        mSetPixels.invoke(ownTexture, image);                 // closes the previous image
        mUpload.invoke(ownTexture);
        currentFrame = next;
        nextFrameAtMs = now + delay(next);

        synchronized (LOCK) {
            wantIndex = (next + 1) % frames.length;
            LOCK.notifyAll();
        }
    }

    private static int delay(int index) {
        int[] delays = delaysMs;
        if (delays == null || index < 0 || index >= delays.length) return DEFAULT_DELAY_MS;
        return Math.max(MIN_DELAY_MS, delays[index]);
    }

    // ======================= texture id discovery =======================

    /**
     * Minecraft derives a cape's texture id from the profile texture — from the URL on
     * some versions, from its trailing hash segment on others — and only files it under
     * "capes/" since 1.20.2; before that capes and skins share the "skins/" prefix. The
     * launcher passes every candidate digest, so the exact derivation never has to be
     * reproduced here.
     */
    private static Object findCapeTextureId() throws Exception {
        String[] known = tokens();
        for (java.util.Map<Object, Object> map : textureMaps) {
            java.util.List<Object> keys = snapshotKeys(map);
            for (Object key : keys) {
                if (matchesToken(String.valueOf(key), known)) return keep(map, key);
            }
            // Only when a single cape is loaded, since without a token match there is
            // nothing to tell the local player's cape from another player's.
            Object soleCape = null;
            boolean ambiguous = false;
            for (Object key : keys) {
                if (String.valueOf(key).indexOf("capes/") < 0) continue;
                if (soleCape != null) { ambiguous = true; break; }
                soleCape = key;
            }
            if (soleCape != null && !ambiguous) return keep(map, soleCape);
            // Pre-1.20.2: the id says "skins/", so the cape is told apart by the URL or
            // cache file the loaded texture still carries.
            for (Object key : keys) {
                if (String.valueOf(key).indexOf("skins/") < 0) continue;
                Object texture = map.get(key);
                if (texture != null && mentionsCape(texture, known)) return keep(map, key);
            }
        }
        return null;
    }

    private static Object keep(java.util.Map<Object, Object> map, Object key) {
        textureMaps.clear();
        textureMaps.add(map);
        return key;
    }

    private static java.util.List<Object> snapshotKeys(java.util.Map<Object, Object> map) {
        try {
            return new java.util.ArrayList<Object>(map.keySet());
        } catch (Throwable t) {
            return java.util.Collections.emptyList();       // concurrent write; try again later
        }
    }

    private static String[] tokens() {
        if (tokens != null) return tokens;
        String raw = System.getProperty("dragon.cape.texture.tokens");
        if (raw == null || raw.trim().isEmpty()) {
            tokens = new String[0];
            return tokens;
        }
        java.util.List<String> parsed = new java.util.ArrayList<String>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (trimmed.length() >= 8) parsed.add(trimmed);  // ignore anything too short to be an id
        }
        tokens = parsed.toArray(new String[parsed.size()]);
        return tokens;
    }

    private static boolean matchesToken(String text, String[] known) {
        if (text == null) return false;
        for (String token : known) {
            if (text.indexOf(token) >= 0) return true;
        }
        return false;
    }

    /** Scans the loaded texture's own strings for the cape URL or its cache file. */
    private static boolean mentionsCape(Object texture, String[] known) {
        Class<?> type = texture.getClass();
        while (type != null && type != Object.class) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                Class<?> fieldType = field.getType();
                if (fieldType != String.class && fieldType != java.io.File.class
                    && !CharSequence.class.isAssignableFrom(fieldType)) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(texture);
                    if (value == null) continue;
                    String text = String.valueOf(value);
                    if (text.indexOf("/capes/") >= 0 || matchesToken(text, known)) return true;
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
        return false;
    }

    // ======================= reflection =======================

    private static Object readTextureManager(Object minecraft, Class<?> managerClass) throws Exception {
        String mapped = TrapGaintClientAgent.mm("net/minecraft/client/Minecraft", "getTextureManager");
        Class<?> mcClass = minecraft.getClass();
        java.lang.reflect.Method byShape = null;
        for (java.lang.reflect.Method method : mcClass.getMethods()) {
            if (method.getParameterTypes().length != 0 || method.getReturnType() != managerClass) continue;
            if (method.getName().equals(mapped) || method.getName().equals("getTextureManager")) {
                method.setAccessible(true);
                return method.invoke(minecraft);
            }
            if (byShape == null) byShape = method;
        }
        if (byShape != null) {
            byShape.setAccessible(true);
            Object value = byShape.invoke(minecraft);
            if (value != null) return value;
        }
        for (java.lang.reflect.Field field : mcClass.getDeclaredFields()) {
            if (field.getType() != managerClass) continue;
            field.setAccessible(true);
            Object value = field.get(minecraft);
            if (value != null) return value;
        }
        return null;
    }

    /** Every Map on the manager is a candidate; the one holding the cape wins later. */
    @SuppressWarnings("unchecked")
    private static void collectTextureMaps(Class<?> managerClass) throws Exception {
        textureMaps.clear();
        Class<?> type = managerClass;
        while (type != null && type != Object.class) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                if (!java.util.Map.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(textureManager);
                    if (value instanceof java.util.Map) {
                        textureMaps.add((java.util.Map<Object, Object>) value);
                    }
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
    }

    /** register()/getTexture() are keyed by the texture id, so its class is needed first. */
    private static void resolveManagerMethods() {
        Class<?> idClass = capeTextureId.getClass();
        Class<?> textureClass = cTexture.getDeclaringClass();
        String mappedRegister = TrapGaintClientAgent.mm(
            "net/minecraft/client/renderer/texture/TextureManager", "register");
        String mappedGet = TrapGaintClientAgent.mm(
            "net/minecraft/client/renderer/texture/TextureManager", "getTexture");
        for (java.lang.reflect.Method method : textureManager.getClass().getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 2 && params[0].isAssignableFrom(idClass)
                && params[1].isAssignableFrom(textureClass)
                && (method.getName().equals(mappedRegister) || method.getName().equals("register"))) {
                method.setAccessible(true);
                mRegister = method;
            }
            if (params.length == 1 && params[0].isAssignableFrom(idClass)
                && method.getReturnType().isAssignableFrom(textureClass)
                && (method.getName().equals(mappedGet) || method.getName().equals("getTexture"))) {
                method.setAccessible(true);
                mGetTexture = method;
            }
        }
    }

    private static java.lang.reflect.Method imageReader(Class<?> imageClass) {
        for (java.lang.reflect.Method method : imageClass.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            if (params.length != 1 || params[0] != java.io.InputStream.class) continue;
            if (method.getReturnType() != imageClass) continue;
            method.setAccessible(true);
            return method;
        }
        return null;
    }

    /** The label argument became mandatory in 1.21.5, so both shapes are accepted. */
    private static java.lang.reflect.Constructor<?> imageConstructor(Class<?> textureClass, Class<?> imageClass) {
        java.lang.reflect.Constructor<?> best = null;
        for (java.lang.reflect.Constructor<?> candidate : textureClass.getDeclaredConstructors()) {
            Class<?>[] params = candidate.getParameterTypes();
            int images = 0;
            boolean usable = true;
            for (Class<?> param : params) {
                if (param.isAssignableFrom(imageClass)) images++;
                else if (param != String.class && param != java.util.function.Supplier.class) usable = false;
            }
            if (!usable || images != 1) continue;
            if (best == null || params.length < best.getParameterTypes().length) best = candidate;
        }
        if (best != null) best.setAccessible(true);
        return best;
    }

    private static java.lang.reflect.Method pixelSetter(Class<?> textureClass, Class<?> imageClass) {
        String mapped = TrapGaintClientAgent.mm(
            "net/minecraft/client/renderer/texture/DynamicTexture", "setPixels");
        java.lang.reflect.Method byShape = null;
        for (java.lang.reflect.Method method : textureClass.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 1 || !params[0].isAssignableFrom(imageClass)) continue;
            if (method.getReturnType() != void.class) continue;
            method.setAccessible(true);
            if (method.getName().equals(mapped) || method.getName().equals("setPixels")) return method;
            if (byShape == null) byShape = method;
        }
        return byShape;
    }

    /**
     * upload() shares its shape with close(), bind() and friends, so only the mapped or
     * plain name is accepted: guessing here would release the texture instead.
     */
    private static java.lang.reflect.Method uploader(Class<?> textureClass) {
        String mapped = TrapGaintClientAgent.mm(
            "net/minecraft/client/renderer/texture/DynamicTexture", "upload");
        for (java.lang.reflect.Method method : textureClass.getMethods()) {
            if (method.getParameterTypes().length != 0 || method.getReturnType() != void.class) continue;
            if (!method.getName().equals(mapped) && !method.getName().equals("upload")) continue;
            method.setAccessible(true);
            return method;
        }
        return null;
    }

    private static Object newTexture(Object image) throws Exception {
        Class<?>[] params = cTexture.getParameterTypes();
        Object[] args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            if (params[i].isInstance(image)) args[i] = image;
            else if (params[i] == String.class) args[i] = LABEL;
            else args[i] = new java.util.function.Supplier<String>() {
                public String get() { return LABEL; }
            };
        }
        return cTexture.newInstance(args);
    }

    private static Object decodeFrame(byte[] pngBytes) {
        java.lang.reflect.Method read = mRead;
        if (read == null || pngBytes == null) return null;
        java.io.InputStream stream = new java.io.ByteArrayInputStream(pngBytes);
        try {
            return read.invoke(null, stream);
        } catch (Throwable t) {
            return null;
        }
    }

    /** NativeImage implements AutoCloseable, so close() is never obfuscated. */
    private static void closeImage(Object image) {
        if (image == null) return;
        try {
            image.getClass().getMethod("close").invoke(image);
        } catch (Throwable ignored) {
        }
    }

    // ======================= worker thread =======================

    /**
     * Composition and PNG encoding happen off the render thread, and so does decoding
     * the frame that comes next: a frame switch then costs the render thread nothing
     * beyond the upload itself.
     */
    private static void startWorker(final java.io.File gif) {
        Thread worker = new Thread(new Runnable() {
            public void run() {
                java.util.List<byte[]> frames = new java.util.ArrayList<byte[]>();
                java.util.List<Integer> delays = new java.util.ArrayList<Integer>();
                if (!decodeGif(gif, frames, delays) || frames.size() != delays.size()) {
                    disabled = true;
                    return;
                }
                int[] published = new int[delays.size()];
                for (int i = 0; i < published.length; i++) {
                    published[i] = delays.get(i).intValue();
                }
                delaysMs = published;
                framesPng = frames.toArray(new byte[frames.size()][]);
                pumpFrames();
            }
        }, "TrapGaint-CapeAnimator");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    private static void pumpFrames() {
        byte[][] frames = framesPng;
        while (!disabled) {
            int want;
            synchronized (LOCK) {
                while (!disabled && (mRead == null || wantIndex < 0 || wantIndex == haveIndex)) {
                    try {
                        LOCK.wait(200L);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                }
                if (disabled) return;
                want = wantIndex;
            }

            Object image = decodeFrame(frames[want]);
            if (image == null) {
                disabled = true;
                return;
            }
            synchronized (LOCK) {
                closeImage(haveImage);                     // frame the render thread skipped
                haveImage = image;
                haveIndex = want;
            }
        }
    }

    // ======================= GIF decoding =======================

    /**
     * Composes the GIF into one PNG per frame, mirroring the mod's AnimatedCapeTexture so
     * both delivery paths animate identically. Frames are kept encoded, so only a single
     * NativeImage is ever alive.
     */
    private static boolean decodeGif(java.io.File gif, java.util.List<byte[]> framesPng,
                                     java.util.List<Integer> delaysMs) {
        java.io.InputStream fileStream = null;
        javax.imageio.stream.ImageInputStream imageStream = null;
        javax.imageio.ImageReader reader = null;
        try {
            // Memory cached streams keep decoding independent of a writable java.io.tmpdir.
            fileStream = new java.io.BufferedInputStream(new java.io.FileInputStream(gif));
            imageStream = new javax.imageio.stream.MemoryCacheImageInputStream(fileStream);
            java.util.Iterator<javax.imageio.ImageReader> readers =
                javax.imageio.ImageIO.getImageReaders(imageStream);
            if (!readers.hasNext()) return false;
            reader = readers.next();
            reader.setInput(imageStream, false, false);

            int frameCount = reader.getNumImages(true);
            if (frameCount <= 0) return false;

            java.awt.image.BufferedImage firstFrame = reader.read(0);
            int[] canvas = readLogicalScreenSize(reader.getStreamMetadata(),
                firstFrame.getWidth(), firstFrame.getHeight());
            java.awt.image.BufferedImage composed = new java.awt.image.BufferedImage(
                canvas[0], canvas[1], java.awt.image.BufferedImage.TYPE_INT_ARGB);
            // Composition stays at full canvas size so frame offsets and disposal remain
            // exact; only the encoded output is capped, by a factor shared by every frame.
            int[] frameSize = fitToMaxDimension(canvas[0], canvas[1]);

            for (int i = 0; i < frameCount; i++) {
                java.awt.image.BufferedImage frame = i == 0 ? firstFrame : reader.read(i);
                javax.imageio.metadata.IIOMetadata metadata = reader.getImageMetadata(i);
                int left = readImageLeft(metadata);
                int top = readImageTop(metadata);
                String disposal = readDisposalMethod(metadata);

                java.awt.image.BufferedImage previous = null;
                if ("restoreToPrevious".equals(disposal)) previous = copyBufferedImage(composed);

                java.awt.Graphics2D graphics = composed.createGraphics();
                graphics.setComposite(java.awt.AlphaComposite.SrcOver);
                graphics.drawImage(frame, left, top, null);
                graphics.dispose();

                byte[] png = encodePng(composed, frameSize[0], frameSize[1]);
                if (png == null) return false;
                framesPng.add(png);
                delaysMs.add(Integer.valueOf(readDelayMs(metadata)));

                if ("restoreToBackgroundColor".equals(disposal)) {
                    clearRect(composed, left, top, frame.getWidth(), frame.getHeight());
                } else if (previous != null) {
                    composed = previous;
                }
            }
            return !framesPng.isEmpty();
        } catch (Throwable t) {
            return false;
        } finally {
            if (reader != null) { try { reader.dispose(); } catch (Throwable ignored) {} }
            if (imageStream != null) { try { imageStream.close(); } catch (Throwable ignored) {} }
            if (fileStream != null) { try { fileStream.close(); } catch (Throwable ignored) {} }
        }
    }

    private static int[] fitToMaxDimension(int width, int height) {
        if (width <= MAX_FRAME_DIMENSION && height <= MAX_FRAME_DIMENSION) {
            return new int[] { width, height };
        }
        double scale = Math.min((double) MAX_FRAME_DIMENSION / width,
                                (double) MAX_FRAME_DIMENSION / height);
        return new int[] {
            Math.max(1, (int) Math.round(width * scale)),
            Math.max(1, (int) Math.round(height * scale))
        };
    }

    private static byte[] encodePng(java.awt.image.BufferedImage image, int targetWidth, int targetHeight) {
        try {
            java.awt.image.BufferedImage encoded = image;
            if (targetWidth != image.getWidth() || targetHeight != image.getHeight()) {
                encoded = new java.awt.image.BufferedImage(
                    targetWidth, targetHeight, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                java.awt.Graphics2D graphics = encoded.createGraphics();
                graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                    java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.setComposite(java.awt.AlphaComposite.Src);
                graphics.drawImage(image, 0, 0, targetWidth, targetHeight, null);
                graphics.dispose();
            }

            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            javax.imageio.stream.MemoryCacheImageOutputStream imageOutput =
                new javax.imageio.stream.MemoryCacheImageOutputStream(output);
            boolean written;
            try {
                written = javax.imageio.ImageIO.write(encoded, "png", imageOutput);
            } finally {
                imageOutput.close();
            }
            return written ? output.toByteArray() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int[] readLogicalScreenSize(javax.imageio.metadata.IIOMetadata metadata,
                                               int fallbackWidth, int fallbackHeight) {
        int[] fallback = new int[] { fallbackWidth, fallbackHeight };
        if (metadata == null) return fallback;
        try {
            org.w3c.dom.Node descriptor = findFirstNode(
                metadata.getAsTree("javax_imageio_gif_stream_1.0"), "LogicalScreenDescriptor");
            if (descriptor == null) return fallback;
            org.w3c.dom.NamedNodeMap attributes = descriptor.getAttributes();
            if (attributes == null) return fallback;
            return new int[] {
                parsePositiveInt(attributes.getNamedItem("logicalScreenWidth"), fallbackWidth),
                parsePositiveInt(attributes.getNamedItem("logicalScreenHeight"), fallbackHeight)
            };
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int readImageLeft(javax.imageio.metadata.IIOMetadata metadata) {
        org.w3c.dom.NamedNodeMap attributes = readImageDescriptorAttributes(metadata);
        return attributes == null ? 0 : parsePositiveInt(attributes.getNamedItem("imageLeftPosition"), 0);
    }

    private static int readImageTop(javax.imageio.metadata.IIOMetadata metadata) {
        org.w3c.dom.NamedNodeMap attributes = readImageDescriptorAttributes(metadata);
        return attributes == null ? 0 : parsePositiveInt(attributes.getNamedItem("imageTopPosition"), 0);
    }

    private static org.w3c.dom.NamedNodeMap readImageDescriptorAttributes(
            javax.imageio.metadata.IIOMetadata metadata) {
        if (metadata == null) return null;
        try {
            org.w3c.dom.Node descriptor = findFirstNode(
                metadata.getAsTree("javax_imageio_gif_image_1.0"), "ImageDescriptor");
            return descriptor == null ? null : descriptor.getAttributes();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readDisposalMethod(javax.imageio.metadata.IIOMetadata metadata) {
        if (metadata == null) return "none";
        try {
            org.w3c.dom.Node gce = findFirstNode(
                metadata.getAsTree("javax_imageio_gif_image_1.0"), "GraphicControlExtension");
            if (gce == null) return "none";
            org.w3c.dom.NamedNodeMap attributes = gce.getAttributes();
            if (attributes == null) return "none";
            org.w3c.dom.Node disposal = attributes.getNamedItem("disposalMethod");
            return disposal == null ? "none" : disposal.getNodeValue();
        } catch (Throwable ignored) {
            return "none";
        }
    }

    private static int readDelayMs(javax.imageio.metadata.IIOMetadata metadata) {
        if (metadata == null) return DEFAULT_DELAY_MS;
        try {
            return Math.max(findDelayMs(metadata.getAsTree("javax_imageio_gif_image_1.0")), MIN_DELAY_MS);
        } catch (Throwable t) {
            return DEFAULT_DELAY_MS;
        }
    }

    private static int findDelayMs(org.w3c.dom.Node node) {
        if (node == null) return DEFAULT_DELAY_MS;
        if ("GraphicControlExtension".equals(node.getNodeName())) {
            org.w3c.dom.NamedNodeMap attributes = node.getAttributes();
            if (attributes == null) return DEFAULT_DELAY_MS;
            org.w3c.dom.Node delay = attributes.getNamedItem("delayTime");
            if (delay == null) return DEFAULT_DELAY_MS;
            try {
                // GIF stores hundredths of a second; 0 means "as fast as possible", which
                // browsers and Minecraft alike render at the default rate.
                return Math.max(Integer.parseInt(delay.getNodeValue()) * 10, DEFAULT_DELAY_MS);
            } catch (NumberFormatException ignored) {
                return DEFAULT_DELAY_MS;
            }
        }
        org.w3c.dom.Node child = node.getFirstChild();
        while (child != null) {
            int delay = findDelayMs(child);
            if (delay != DEFAULT_DELAY_MS) return delay;
            child = child.getNextSibling();
        }
        return DEFAULT_DELAY_MS;
    }

    private static org.w3c.dom.Node findFirstNode(org.w3c.dom.Node node, String name) {
        if (node == null) return null;
        if (name.equals(node.getNodeName())) return node;
        org.w3c.dom.Node child = node.getFirstChild();
        while (child != null) {
            org.w3c.dom.Node found = findFirstNode(child, name);
            if (found != null) return found;
            child = child.getNextSibling();
        }
        return null;
    }

    private static int parsePositiveInt(org.w3c.dom.Node node, int fallback) {
        if (node == null) return fallback;
        try {
            int parsed = Integer.parseInt(node.getNodeValue());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static java.awt.image.BufferedImage copyBufferedImage(java.awt.image.BufferedImage source) {
        java.awt.image.BufferedImage copy = new java.awt.image.BufferedImage(
            source.getWidth(), source.getHeight(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D graphics = copy.createGraphics();
        graphics.setComposite(java.awt.AlphaComposite.Src);
        graphics.drawImage(source, 0, 0, null);
        graphics.dispose();
        return copy;
    }

    private static void clearRect(java.awt.image.BufferedImage image, int left, int top,
                                 int width, int height) {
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
}
