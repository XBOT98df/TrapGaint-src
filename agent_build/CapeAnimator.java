package org.trapgaint.nametag;

/**
 * Animated GIF capes on the launches the TrapGaint client agent never attaches
 * to: plain vanilla, Fabric/Quilt without the mod, and Forge. Those launches
 * already receive the cape itself (authlib serves the GIF's flattened first
 * frame) together with -Ddragon.cape.animated.path and
 * -Ddragon.cape.texture.tokens, so the only missing piece there is something to
 * swap the frames.
 *
 * The client agent's AnimatedCape finds the texture stack through the mappings
 * it ships. This one is driven by the nametag agent's TextureManager
 * transformer instead and so may not look anything up by name: the two classes
 * it needs arrive as class constants out of Minecraft's own constant pool, and
 * every member is then picked by shape. GIF composition is the same code the
 * client agent uses, so both delivery paths animate identically.
 *
 * Java 8 only, and cosmetic throughout: any failure disables playback for the
 * rest of the launch and leaves the flattened cape on screen.
 */
public final class CapeAnimator {

    private CapeAnimator() {}

    /** Cape textures never need more than this; oversized GIF canvases are downscaled at load. */
    private static final int MAX_FRAME_DIMENSION = 1024;
    private static final int DEFAULT_DELAY_MS = 100;
    private static final int MIN_DELAY_MS = 20;
    /** How long a token-less launch waits to see whether a second cape loads. */
    private static final int AMBIGUITY_GRACE_MS = 2000;
    private static final String LABEL = "trapgaint_animated_cape";

    private static boolean started;
    private static volatile boolean disabled;

    /** One PNG per composed frame, published by the worker when decoding finishes. */
    private static volatile byte[][] framesPng;
    private static volatile int[] delaysMs;

    /** NativeImage.read(InputStream); the worker thread decodes through it too. */
    private static volatile java.lang.reflect.Method mRead;
    private static java.lang.reflect.Method mSetPixels, mUpload, mRegister;
    /** Pre-1.13 stands in for setPixels: the int[] a frame is written into. */
    private static java.lang.reflect.Method mPixelData;
    private static java.lang.reflect.Constructor<?> cTexture;
    private static boolean resolved, resolveBroken;
    private static String[] tokens;

    /** Handed over by the transformer: the manager instance, the cape's own
     *  texture id, DynamicTexture, and the thread Minecraft loads textures on
     *  (uploading anywhere else is not legal). */
    private static Object manager;
    private static Object capeId;
    private static Class<?> textureClass;
    private static Thread textureThread;
    private static boolean registering;

    /** The candidate the token-less fallback is waiting out its grace window on. */
    private static Object pendingCapeId;
    private static Thread pendingThread;
    private static long pendingUntilMs;
    private static boolean capeAmbiguous;

    private static Object ownTexture;
    private static int currentFrame;
    private static long nextFrameAtMs;

    /** Render thread to worker hand-off of the frame that comes next. */
    private static final Object LOCK = new Object();
    private static int wantIndex = -1;
    private static int haveIndex = -1;
    private static Object haveImage;

    // ======================= hooks =======================

    /**
     * TextureManager.register(ResourceLocation, AbstractTexture), before vanilla
     * runs. Every texture the game loads passes through here, which is both how
     * the cape's id is found without walking the manager's maps and how a
     * resource reload taking that id back gets noticed.
     */
    static void registered(Object mgr, Object id, Object texture, Class<?> dynamicTexture) {
        if (disabled || registering || mgr == null || id == null) return;
        try {
            manager = mgr;
            if (textureClass == null) textureClass = dynamicTexture;
            if (capeId != null) {
                // Vanilla is about to close whatever it replaces, so once someone
                // else claims our id the next tick has to build a new texture.
                if (texture != ownTexture && capeId.equals(id)) ownTexture = null;
                return;
            }
            consider(id);
        } catch (Throwable t) {
            fail("register hook failed: " + t);
        }
    }

    /** TextureManager.tick(), before vanilla runs: the render thread heartbeat. */
    static void tick() {
        if (disabled) return;
        try {
            tickInner();
        } catch (Throwable t) {
            // A cape is cosmetic: never break the frame, and never retry a
            // failure on every following one either.
            fail("playback failed: " + t);
        }
    }

    /** Stops playback for the rest of the launch, saying why exactly once: with
     *  no diagnostic here a dead cape looks identical to a cape nobody asked for. */
    private static void fail(String why) {
        if (!disabled) {
            disabled = true;
            try {
                NametagAgent.debugLog("[TrapGaintCape] " + why + "; leaving the still cape up");
            } catch (Throwable ignored) {
            }
        }
        synchronized (LOCK) { LOCK.notifyAll(); }            // let the worker exit
    }

    private static void tickInner() throws Exception {
        if (!started) {
            started = true;
            if (System.getProperty("trapgaint.icons.dir") != null) {
                // The client agent is attached on this launch and animates the
                // cape itself; two drivers on one texture would fight.
                fail("the client agent is animating this cape");
                return;
            }
            String path = System.getProperty("dragon.cape.animated.path");
            java.io.File gif = path == null || path.trim().isEmpty()
                ? null : new java.io.File(path.trim());
            if (gif == null || !gif.isFile()) {
                fail("no animated cape on this launch");
                return;
            }
            NametagAgent.debugLog("[TrapGaintCape] composing " + gif);
            startWorker(gif);
        }

        byte[][] frames = framesPng;
        if (frames == null) return;                          // still composing
        if (frames.length <= 1) {
            fail("the cape has a single frame");
            return;
        }
        if (capeId == null) {
            promotePending();
            if (capeId == null) return;                      // cape not loaded yet
        }
        // The registration proved which thread owns the GL context; ticks that
        // arrive on any other one must not touch a texture.
        if (textureThread != null && textureThread != Thread.currentThread()) return;
        if (!resolve()) return;
        if (!ensureOwnTexture(frames)) return;
        advance(frames);
    }

    /** Both classes come from the transformer, so all that is left is picking
     *  their members by shape. */
    private static boolean resolve() {
        if (resolved) return true;
        if (resolveBroken) return false;

        Class<?> texture = textureClass;
        Class<?> image = texture == null ? null : imageClass(texture);
        if (image != null) {
            mRead = imageReader(image);
            cTexture = imageConstructor(texture, image);
            mSetPixels = pixelSetter(texture, image);
            // Before 1.13 a frame is written into the texture's own int[] instead.
            mPixelData = mSetPixels == null ? pixelData(texture) : null;
            mUpload = uploader(texture);
            mRegister = registerMethod(manager.getClass(), capeId.getClass(), texture);
        }
        if (mRead == null || cTexture == null || (mSetPixels == null && mPixelData == null)
                || mUpload == null || mRegister == null) {
            resolveBroken = true;
            NametagAgent.debugLog("[TrapGaintCape] texture stack unresolved on "
                + (texture == null ? "?" : texture.getName()) + ": image=" + image
                + " read=" + mRead + " ctor=" + cTexture + " setPixels=" + mSetPixels
                + " pixelData=" + mPixelData + " upload=" + mUpload + " register=" + mRegister);
            return false;
        }
        synchronized (LOCK) { LOCK.notifyAll(); }            // the worker waits for mRead
        resolved = true;
        return true;
    }

    /**
     * Our own DynamicTexture takes the cape id over. It cannot be avoided by
     * writing into Minecraft's cape texture instead: that one is an HTTP texture
     * with no pixel buffer of ours, and the GL storage a DynamicTexture uploads
     * into is sized by its constructor.
     *
     * @return true once {@link #ownTexture} is the texture registered under the
     *         cape's id.
     */
    private static boolean ensureOwnTexture(byte[][] frames) throws Exception {
        if (ownTexture != null) return true;

        Object image = decodeFrame(frames[currentFrame]);
        if (image == null) {
            fail("frame " + currentFrame + " would not decode");
            return false;
        }
        Object texture = newTexture(image);
        if (texture == null) {
            closeImage(image);
            fail("could not build a texture for the cape");
            return false;
        }

        registering = true;                                  // our own hook must ignore this
        try {
            // register() is also how the manager releases the texture it
            // replaces, so the flattened cape is not leaked.
            mRegister.invoke(manager, capeId, texture);
        } finally {
            registering = false;
        }
        ownTexture = texture;
        nextFrameAtMs = System.currentTimeMillis() + delay(currentFrame);
        synchronized (LOCK) {                                // next frame ready in time
            wantIndex = (currentFrame + 1) % frames.length;
            LOCK.notifyAll();
        }
        NametagAgent.debugLog("[TrapGaintCape] animating " + capeId + " over "
            + frames.length + " frames");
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
        if (image == null) {
            fail("frame " + next + " would not decode");
            return;
        }

        if (mSetPixels != null) {
            mSetPixels.invoke(ownTexture, image);             // closes the previous image
        } else if (!copyPixels(image)) {
            closeImage(image);
            return;
        }
        mUpload.invoke(ownTexture);
        currentFrame = next;
        nextFrameAtMs = now + delay(next);

        synchronized (LOCK) {
            wantIndex = (next + 1) % frames.length;
            LOCK.notifyAll();
        }
    }

    /**
     * The pre-1.13 frame swap. That generation of DynamicTexture uploads out of
     * an int[] of its own, so a frame goes in by copying over it. Every frame of
     * a GIF is the size the texture was built at; one that somehow is not gets
     * refused rather than written past the end of the array.
     */
    private static boolean copyPixels(Object image) throws Exception {
        int[] data = (int[]) mPixelData.invoke(ownTexture);
        java.awt.image.BufferedImage frame = (java.awt.image.BufferedImage) image;
        int width = frame.getWidth();
        int height = frame.getHeight();
        if (data == null || data.length < width * height) {
            fail("the cape texture holds " + (data == null ? "no pixels" : data.length + " pixels")
                + " but a frame is " + width + "x" + height);
            return false;
        }
        frame.getRGB(0, 0, width, height, data, 0, width);
        return true;
    }

    private static int delay(int index) {
        int[] delays = delaysMs;
        if (delays == null || index < 0 || index >= delays.length) return DEFAULT_DELAY_MS;
        return Math.max(MIN_DELAY_MS, delays[index]);
    }

    // ======================= texture id =======================

    /**
     * The cape's texture id carries the texture hash the launcher told us about,
     * which is what makes ours distinguishable from the capes of everyone else on
     * a server, so a token match is adopted the moment it registers.
     *
     * Launchers too old to pass the tokens leave nothing to tell the local
     * player's cape from anybody else's, and the client agent's AnimatedCape
     * answers that by animating a capes/ id only while it is the only one loaded.
     * The same rule holds here, expressed in the terms this side has: ids arrive
     * one registration at a time rather than as a map, so a lone candidate is one
     * that no second cape follows within a short window.
     */
    private static void consider(Object id) {
        String text = String.valueOf(id);
        String[] known = tokens();
        if (known.length > 0) {
            if (matchesToken(text, known)) adopt(id, Thread.currentThread());
            return;
        }
        if (capeAmbiguous || text.indexOf("capes/") < 0) return;
        if (pendingCapeId == null) {
            pendingCapeId = id;
            pendingThread = Thread.currentThread();
            pendingUntilMs = System.currentTimeMillis() + AMBIGUITY_GRACE_MS;
        } else if (!pendingCapeId.equals(id)) {
            pendingCapeId = null;
            pendingThread = null;
            capeAmbiguous = true;
            NametagAgent.debugLog("[TrapGaintCape] " + text + " is a second cape and this"
                + " launcher named none of them; leaving every cape alone");
        }
    }

    /** Promotes a candidate no other cape turned up to contest. */
    private static void promotePending() {
        Object pending = pendingCapeId;
        if (pending == null || System.currentTimeMillis() < pendingUntilMs) return;
        Thread owner = pendingThread;
        pendingCapeId = null;
        pendingThread = null;
        adopt(pending, owner == null ? Thread.currentThread() : owner);
    }

    private static void adopt(Object id, Thread owner) {
        capeId = id;
        textureThread = owner;
        NametagAgent.debugLog("[TrapGaintCape] cape texture " + id + " registered on "
            + owner.getName());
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

    // ======================= reflection by shape =======================

    /** NativeImage is the one constructor argument of DynamicTexture that also
     *  carries a static read(InputStream) returning itself. */
    private static Class<?> imageClass(Class<?> textureClass) {
        for (java.lang.reflect.Constructor<?> candidate : textureClass.getDeclaredConstructors()) {
            for (Class<?> param : candidate.getParameterTypes()) {
                if (param.isPrimitive() || param == String.class
                    || param == java.util.function.Supplier.class) continue;
                if (imageReader(param) != null) return param;
            }
        }
        return null;
    }

    private static java.lang.reflect.Method imageReader(Class<?> imageClass) {
        // Before 1.13 the texture was built from an AWT image, which carries no
        // reader of its own, so ours stands in and the pipeline is unchanged.
        if (imageClass == java.awt.image.BufferedImage.class) return awtReader();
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

    private static java.lang.reflect.Method awtReader() {
        if (awtReader == null) {
            try {
                awtReader = CapeAnimator.class.getDeclaredMethod("readAwt", java.io.InputStream.class);
                awtReader.setAccessible(true);
            } catch (Throwable t) {
                return null;
            }
        }
        return awtReader;
    }

    private static java.lang.reflect.Method awtReader;

    /**
     * A composed frame in the form the pre-1.13 texture wants it: an ARGB AWT
     * image, decoded through a memory cache because a game's temp directory is
     * not always writable. Invoked reflectively, exactly like NativeImage.read.
     */
    private static java.awt.image.BufferedImage readAwt(java.io.InputStream in) throws java.io.IOException {
        java.awt.image.BufferedImage decoded = javax.imageio.ImageIO.read(
            new javax.imageio.stream.MemoryCacheImageInputStream(in));
        if (decoded == null || decoded.getType() == java.awt.image.BufferedImage.TYPE_INT_ARGB) {
            return decoded;
        }
        java.awt.image.BufferedImage argb = new java.awt.image.BufferedImage(
            decoded.getWidth(), decoded.getHeight(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D canvas = argb.createGraphics();
        try {
            canvas.drawImage(decoded, 0, 0, null);
        } finally {
            canvas.dispose();
        }
        return argb;
    }

    /** The label argument became mandatory in 1.21.5, so both shapes are accepted. */
    private static java.lang.reflect.Constructor<?> imageConstructor(Class<?> textureClass,
                                                                     Class<?> imageClass) {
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

    /** setPixels(NativeImage): the only declared void method taking one. */
    private static java.lang.reflect.Method pixelSetter(Class<?> textureClass, Class<?> imageClass) {
        java.lang.reflect.Method found = null;
        for (java.lang.reflect.Method method : textureClass.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            if (params.length != 1 || !params[0].isAssignableFrom(imageClass)) continue;
            if (method.getReturnType() != void.class) continue;
            if (method.getName().equals("setPixels")) { method.setAccessible(true); return method; }
            if (found != null) return null;                   // ambiguous: do not guess
            found = method;
        }
        if (found != null) found.setAccessible(true);
        return found;
    }

    /**
     * upload() shares its shape with close() and with AbstractTexture's bind()
     * and friends, so only what DynamicTexture itself declares counts, close()
     * is excluded by name (it comes from AutoCloseable and is never obfuscated),
     * and anything still ambiguous is refused: calling the wrong one here would
     * release the texture rather than draw it.
     */
    private static java.lang.reflect.Method uploader(Class<?> textureClass) {
        java.lang.reflect.Method found = null;
        for (java.lang.reflect.Method method : textureClass.getDeclaredMethods()) {
            int mods = method.getModifiers();
            if (java.lang.reflect.Modifier.isStatic(mods)) continue;
            if (!java.lang.reflect.Modifier.isPublic(mods)) continue;
            if (method.getParameterTypes().length != 0 || method.getReturnType() != void.class) continue;
            if (method.getName().equals("close")) continue;
            if (method.getName().equals("upload")) { method.setAccessible(true); return method; }
            if (found != null) return null;
            found = method;
        }
        if (found != null) found.setAccessible(true);
        return found;
    }

    /**
     * getTextureData(): the int[] a pre-1.13 DynamicTexture uploads from. That
     * generation has no setPixels at all -- a frame is copied into this array and
     * the upload reads it back out -- and nothing else about the class returns
     * one, so a single declared int[] getter is enough to name it.
     */
    private static java.lang.reflect.Method pixelData(Class<?> textureClass) {
        java.lang.reflect.Method found = null;
        for (java.lang.reflect.Method method : textureClass.getDeclaredMethods()) {
            if (java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            if (method.getParameterTypes().length != 0) continue;
            if (method.getReturnType() != int[].class) continue;
            if (found != null) return null;                   // ambiguous: do not guess
            found = method;
        }
        if (found != null) found.setAccessible(true);
        return found;
    }

    /** register(ResourceLocation, AbstractTexture): public, which keeps the
     *  private internals sharing its shape out. Void from 1.13 on, boolean on
     *  the versions that called it loadTexture. */
    private static java.lang.reflect.Method registerMethod(Class<?> managerClass, Class<?> idClass,
                                                           Class<?> textureClass) {
        java.lang.reflect.Method found = null;
        for (java.lang.reflect.Method method : managerClass.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            if (params.length != 2) continue;
            if (!params[0].isAssignableFrom(idClass) || !params[1].isAssignableFrom(textureClass)) continue;
            Class<?> ret = method.getReturnType();
            if (ret != void.class && ret != boolean.class) continue;
            if (found != null) return null;                   // ambiguous: do not guess
            found = method;
        }
        if (found != null) found.setAccessible(true);
        return found;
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

    // ======================= frame decoding =======================

    private static Object decodeFrame(byte[] pngBytes) {
        java.lang.reflect.Method read = mRead;
        if (read == null || pngBytes == null) return null;
        java.io.InputStream stream = new java.io.ByteArrayInputStream(pngBytes);
        try {
            return read.invoke(null, stream);
        } catch (Throwable t) {
            if (!decodeReported) {                            // once: this runs per frame
                decodeReported = true;
                try {
                    NametagAgent.debugLog("[TrapGaintCape] " + read.getName()
                        + " rejected a composed frame: " + unwrap(t));
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private static volatile boolean decodeReported;

    /** Reflected calls report the real failure one level down. */
    private static Throwable unwrap(Throwable t) {
        return t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null
            ? t.getCause() : t;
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
                    fail("could not compose " + gif);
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
                fail("frame " + want + " would not decode");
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
