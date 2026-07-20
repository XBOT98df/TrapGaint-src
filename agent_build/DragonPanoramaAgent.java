package org.lwjgl.dragon.panorama;

import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class DragonPanoramaAgent {

    private static final Set<String> TITLE_SCREEN_CLASSES = new HashSet<>(Arrays.asList(
        "net.minecraft.client.gui.screens.TitleScreen",
        "net.minecraft.client.gui.screen.MainMenuScreen",
        "net.minecraft.client.gui.GuiMainMenu",
        "net.minecraft.class_442"
    ));

    private static final Set<String> LOADING_OVERLAY_CLASSES = new HashSet<>(Arrays.asList(
        "net.minecraft.client.gui.screens.LoadingOverlay",
        "net.minecraft.client.gui.screen.SplashOverlay",
        "net.minecraft.client.gui.ResourceLoadProgressGui",
        "net.minecraft.class_425"
    ));

    private static final Map<String, String> TITLE_SCREEN_BY_VERSION = new HashMap<>();
    private static final Map<String, String> LOADING_OVERLAY_BY_VERSION = new HashMap<>();

    static {
        addVersionClasses("1.8", "bxq", null);
        addVersionClasses("1.8.1", "bxp", null);
        addVersionClasses("1.8.2", "ayb", null);
        addVersionClasses("1.8.3", "ayb", null);
        addVersionClasses("1.8.4", "aya", null);
        addVersionClasses("1.8.5", "aya", null);
        addVersionClasses("1.8.6", "aya", null);
        addVersionClasses("1.8.7", "aya", null);
        addVersionClasses("1.8.8", "aya", null);
        addVersionClasses("1.8.9", "aya", null);
        addVersionClasses("1.9", "bfi", null);
        addVersionClasses("1.9.1", "bff", null);
        addVersionClasses("1.9.2", "bff", null);
        addVersionClasses("1.9.3", "bfg", null);
        addVersionClasses("1.9.4", "bfg", null);
        addVersionClasses("1.10", "bga", null);
        addVersionClasses("1.10.1", "bga", null);
        addVersionClasses("1.10.2", "bga", null);
        addVersionClasses("1.11", "bht", null);
        addVersionClasses("1.11.1", "bhv", null);
        addVersionClasses("1.11.2", "bhv", null);
        addVersionClasses("1.12", "blp", null);
        addVersionClasses("1.12.1", "blr", null);
        addVersionClasses("1.12.2", "blr", null);
        addVersionClasses("1.13", "cjx", null);
        addVersionClasses("1.13.1", "ckh", null);
        addVersionClasses("1.13.2", "cki", null);
        // 1.14.x predates Mojang's official mappings. Keep title/loading pairs
        // explicit: dnr is a panorama helper, not a screen.
        addVersionClasses("1.14", "czv", "czh");
        addVersionClasses("1.14.1", "czx", "czj");
        addVersionClasses("1.14.2", "czx", "czj");
        addVersionClasses("1.14.3", "dab", "czn");
        addVersionClasses("1.14.4", "dcp", "dcb");
        addVersionClasses("1.15", "dgd", "dfo");
        addVersionClasses("1.15.1", "dgd", "dfo");
        addVersionClasses("1.15.2", "dgf", "dfq");
        addVersionClasses("1.16", "dqw", "dqf");
        addVersionClasses("1.16.1", "dqw", "dqf");
        addVersionClasses("1.16.2", "dov", "doe");
        addVersionClasses("1.16.3", "dov", "doe");
        addVersionClasses("1.16.4", "doy", "doh");
        addVersionClasses("1.16.5", "doy", "doh");
        addVersionClasses("1.17", "eau", "ead");
        addVersionClasses("1.17.1", "eav", "eae");
        addVersionClasses("1.18", "ecw", "ece");
        addVersionClasses("1.18.1", "ecw", "ece");
        addVersionClasses("1.18.2", "eeb", "edj");
        addVersionClasses("1.19", "eko", "ejw");
        addVersionClasses("1.19.1", "elr", "ekz");
        addVersionClasses("1.19.2", "elr", "ekz");
        addVersionClasses("1.19.3", "epg", "eoo");
        addVersionClasses("1.19.4", "eti", "esq");
        addVersionClasses("1.20", "euw", "eud");
        addVersionClasses("1.20.1", "euw", "eud");
        addVersionClasses("1.20.2", "eyp", "exw");
        addVersionClasses("1.20.3", "fdg", "fcn");
        addVersionClasses("1.20.4", "fdg", "fcn");
        addVersionClasses("1.20.5", "fnj", "fmq");
        addVersionClasses("1.20.6", "fnk", "fmr");
        addVersionClasses("1.21", "fof", "fnt");
        addVersionClasses("1.21.1", "fof", "fnt");
        addVersionClasses("1.21.2", "ftz", "ftn");
        addVersionClasses("1.21.3", "fua", "fto");
        addVersionClasses("1.21.4", "fuo", "fuc");
        addVersionClasses("1.21.5", "fzs", "fzg");
        addVersionClasses("1.21.6", "geu", "gei");
        addVersionClasses("1.21.7", "geu", "gei");
        addVersionClasses("1.21.8", "gev", "gej");
        addVersionClasses("1.21.9", "gml", "glz");
        addVersionClasses("1.21.10", "gml", "glz");
        addVersionClasses("1.21.11", "gsd", "grr");
    }

    private static void addVersionClasses(String version, String title, String loading) {
        TITLE_SCREEN_BY_VERSION.put(version, title);
        if (loading != null) LOADING_OVERLAY_BY_VERSION.put(version, loading);
    }

    private static boolean matchesVersionClass(String className, Map<String, String> classes) {
        String version = System.getProperty("dragon.mc.version", "");
        String expected = classes.get(version);
        return expected != null && expected.equals(className);
    }

    public static void init(String agentArgs, Instrumentation inst) {
        String colorArg = System.getProperty("dragon.loader.color", "green");
        
        // Setup theme colors for the PROGRESS BAR
        if (colorArg.equalsIgnoreCase("orange")) {
            System.setProperty("dragon.r", String.valueOf(1.0f));
            System.setProperty("dragon.g", String.valueOf(128.0f / 255.0f));
            System.setProperty("dragon.b", String.valueOf(0.0f));
            System.setProperty("dragon.r_int", "255");
            System.setProperty("dragon.g_int", "128");
            System.setProperty("dragon.b_int", "0");
            System.setProperty("dragon.argb", String.valueOf(0xFFFF8000));
            System.setProperty("dragon.rgb", String.valueOf(0xFF8000));
        } else if (colorArg.equalsIgnoreCase("golden") || colorArg.equalsIgnoreCase("fabric")) {
            System.setProperty("dragon.r", String.valueOf(227.0f / 255.0f));
            System.setProperty("dragon.g", String.valueOf(164.0f / 255.0f));
            System.setProperty("dragon.b", String.valueOf(25.0f / 255.0f));
            System.setProperty("dragon.r_int", "227");
            System.setProperty("dragon.g_int", "164");
            System.setProperty("dragon.b_int", "25");
            System.setProperty("dragon.argb", String.valueOf(0xFFE3A419));
            System.setProperty("dragon.rgb", String.valueOf(0xE3A419));
        } else if (colorArg.equalsIgnoreCase("purple")) {
            System.setProperty("dragon.r", String.valueOf(138.0f / 255.0f));
            System.setProperty("dragon.g", String.valueOf(43.0f / 255.0f));
            System.setProperty("dragon.b", String.valueOf(226.0f / 255.0f));
            System.setProperty("dragon.r_int", "138");
            System.setProperty("dragon.g_int", "43");
            System.setProperty("dragon.b_int", "226");
            System.setProperty("dragon.argb", String.valueOf(0xFF8A2BE2));
            System.setProperty("dragon.rgb", String.valueOf(0x8A2BE2));
        } else {
            System.setProperty("dragon.r", String.valueOf(30.0f / 255.0f));
            System.setProperty("dragon.g", String.valueOf(200.0f / 255.0f));
            System.setProperty("dragon.b", String.valueOf(30.0f / 255.0f));
            System.setProperty("dragon.r_int", "30");
            System.setProperty("dragon.g_int", "200");
            System.setProperty("dragon.b_int", "30");
            System.setProperty("dragon.argb", String.valueOf(0xFF1EC81E));
            System.setProperty("dragon.rgb", String.valueOf(0x1EC81E));
        }

        // This agent is installed on vanilla, Fabric, Forge and Quilt launchers.
        // Keep it as one ordinary load-time transformer: a Byte Buddy builder that
        // matched `any()` used to rewrite every class (even when unchanged), while
        // the retransformation/advice builder caused loader-constraint failures when
        // another agent swept already-loaded classes. The target classes are loaded
        // after premain, so retransformation is neither needed nor desirable here.
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (className == null || classfileBuffer == null) return null;
                String binaryName = className.replace('/', '.');
                boolean isTitleScreen = TITLE_SCREEN_CLASSES.contains(binaryName)
                    || binaryName.endsWith("TitleScreen") || binaryName.endsWith("MainMenuScreen")
                    || matchesVersionClass(className, TITLE_SCREEN_BY_VERSION);
                boolean isSplash = LOADING_OVERLAY_CLASSES.contains(binaryName)
                    || binaryName.endsWith("SplashOverlay") || binaryName.endsWith("LoadingOverlay")
                    || matchesVersionClass(className, LOADING_OVERLAY_BY_VERSION);
                boolean isForgeLegacySplash =
                    "net.minecraftforge.fml.client.SplashProgress".equals(binaryName);
                boolean isForgeEarlyDisplay =
                    "net.minecraftforge.fml.earlydisplay.RenderElement".equals(binaryName);
                if (!isTitleScreen && !isSplash && !isForgeLegacySplash
                        && !isForgeEarlyDisplay) return null;
                try {
                    if (isForgeLegacySplash) return transformForgeSplash(classfileBuffer);
                    if (isForgeEarlyDisplay) return transformForgeEarlyDisplay(classfileBuffer);
                    return transformScreen(classfileBuffer, isTitleScreen, isSplash);
                } catch (Throwable ignored) {
                    // A loader-specific class format must never prevent Minecraft
                    // from starting; leave the original bytes untouched on failure.
                    return null;
                }
            }
        }, false);

    }

    /** Forge 1.8-1.12 renders startup progress on its own SplashProgress GL
     *  thread, outside Minecraft's loading-overlay classes. Its color fields are
     *  populated from splash.properties in start(); override them at each normal
     *  return without modifying the user's config file. */
    private static byte[] transformForgeSplash(byte[] input) {
        final ClassReader reader = new ClassReader(input);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        final Set<String> intFields = new HashSet<String>();
        final String[] owner = {"net/minecraftforge/fml/client/SplashProgress"};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visit(int version, int access, String name, String signature,
                              String superName, String[] interfaces) {
                owner[0] = name;
                super.visit(version, access, name, signature, superName, interfaces);
            }

            @Override
            public net.bytebuddy.jar.asm.FieldVisitor visitField(int access, String name,
                    String descriptor, String signature, Object value) {
                if ("I".equals(descriptor)) intFields.add(name);
                return super.visitField(access, name, descriptor, signature, value);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor,
                    signature, exceptions);
                if ((access & Opcodes.ACC_STATIC) == 0 || !"start".equals(name)
                        || !"()V".equals(descriptor)) return delegate;
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            int themed = Integer.parseInt(
                                System.getProperty("dragon.rgb", "2017310"));
                            putColor("backgroundColor", 0);
                            putColor("fontColor", 0xFFFFFF);
                            putColor("barBorderColor", themed);
                            putColor("barColor", themed);
                            putColor("barBackgroundColor", 0);
                        }
                        super.visitInsn(opcode);
                    }

                    private void putColor(String field, int value) {
                        if (!intFields.contains(field)) return;
                        super.visitLdcInsn(value);
                        super.visitFieldInsn(Opcodes.PUTSTATIC, owner[0], field, "I");
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /** Forge 1.20.x renders its initial progress in fmlearlydisplay before
     *  Minecraft's LoadingOverlay exists. Keep the window hand-off intact and
     *  change only the startup-bar colour and the bottom-right version text. */
    private static byte[] transformForgeEarlyDisplay(byte[] input) {
        if (input.length < 8) return input;
        byte[] readable = input;
        final int originalMajor = ((input[6] & 0xFF) << 8) | (input[7] & 0xFF);
        if (originalMajor > 65) {
            readable = input.clone();
            readable[6] = 0;
            readable[7] = 65;
        }

        final String barDescriptor =
            "(IILnet/minecraftforge/fml/earlydisplay/SimpleFont;"
            + "Lnet/minecraftforge/fml/loading/progress/ProgressMeter;"
            + "Lnet/minecraftforge/fml/earlydisplay/RenderElement$DisplayContext;)"
            + "Lnet/minecraftforge/fml/earlydisplay/RenderElement$Renderer;";
        final String versionDescriptor =
            "(Lnet/minecraftforge/fml/earlydisplay/SimpleFont;Ljava/lang/String;)"
            + "Lnet/minecraftforge/fml/earlydisplay/RenderElement;";
        final boolean[] changed = {false};
        final ClassReader reader = new ClassReader(readable);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor,
                    signature, exceptions);
                final boolean isBarRenderer = "barRenderer".equals(name)
                    && barDescriptor.equals(descriptor);
                final boolean isVersionOverlay = "forgeVersionOverlay".equals(name)
                    && versionDescriptor.equals(descriptor);
                if (!isBarRenderer && !isVersionOverlay) return delegate;

                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        // The static overlay factory captures argument 1 in its
                        // renderer lambda. Preserve the element and its layout,
                        // but capture an empty string so no version glyphs exist.
                        if (isVersionOverlay && opcode == Opcodes.ALOAD && variable == 1) {
                            changed[0] = true;
                            super.visitLdcInsn("");
                            return;
                        }
                        super.visitVarInsn(opcode, variable);
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        // barRenderer owns only the Forge startup bars. The
                        // separate memory-health bar intentionally keeps its
                        // semantic green/yellow/red colour.
                        if (isBarRenderer && value instanceof Integer
                                && ((Integer) value) == 0xFFFFFF) {
                            changed[0] = true;
                            super.visitLdcInsn(Integer.parseInt(
                                System.getProperty("dragon.rgb", "2017310")));
                            return;
                        }
                        super.visitLdcInsn(value);
                    }
                };
            }
        }, 0);

        if (!changed[0]) return input;
        byte[] result = writer.toByteArray();
        if (originalMajor > 65) {
            result[6] = (byte) ((originalMajor >> 8) & 0xFF);
            result[7] = (byte) (originalMajor & 0xFF);
        }
        return result;
    }

    private static byte[] transformScreen(byte[] input, final boolean isTitleScreen,
                                          final boolean isSplash) {
        if (input.length < 8) return input;
        byte[] readable = input;
        final int originalMajor = ((input[6] & 0xFF) << 8) | (input[7] & 0xFF);
        if (originalMajor > 65) {
            readable = input.clone();
            readable[6] = 0;
            readable[7] = 65;
        }
        final ClassReader reader = new ClassReader(readable);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                final boolean isNotClinit = !"<clinit>".equals(name);
                final boolean isLegacyLoadingRender = isSplash && descriptor.equals("(IIF)V");
                final boolean isLegacyProgressBar = isSplash
                    && (descriptor.equals("(IIIIFF)V") || descriptor.equals("(IIIIF)V"));
                final boolean isProgressBar = isLegacyProgressBar || (isSplash
                    && descriptor.startsWith("(L") && descriptor.endsWith(";IIIIF)V"));
                // The main loading render is (IIF)V on 1.14-1.15 and
                // (<graphics>,IIF)V from 1.16 onward. Restrict background changes
                // to that method so -1 sentinels elsewhere remain untouched.
                final boolean isLoadingRender = isLegacyLoadingRender || (isSplash
                    && descriptor.startsWith("(L") && descriptor.endsWith(";IIF)V"));

                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    private int state;
                    private int whiteState;

                    private void flushColorSequence() {
                        if (state > 0) {
                            if (state > 1) super.visitIntInsn(Opcodes.SIPUSH, 239);
                            if (state > 2) super.visitIntInsn(Opcodes.BIPUSH, 50);
                            state = 0;
                        }
                        whiteState = 0;
                    }

                    @Override
                    public void visitIntInsn(int opcode, int operand) {
                        // Modern progress methods build their white bar with three
                        // adjacent RGB 255 constants. Replace only that exact run;
                        // the alpha and fade math live in different instructions.
                        if (isProgressBar && opcode == Opcodes.SIPUSH && operand == 255) {
                            int themed = whiteState == 0
                                ? Integer.parseInt(System.getProperty("dragon.r_int", "30"))
                                : whiteState == 1
                                    ? Integer.parseInt(System.getProperty("dragon.g_int", "200"))
                                    : Integer.parseInt(System.getProperty("dragon.b_int", "30"));
                            super.visitIntInsn(Opcodes.SIPUSH, themed);
                            whiteState = (whiteState + 1) % 3;
                            return;
                        }
                        whiteState = 0;

                        // 1.16+ stores the vanilla red brand background in <clinit>
                        // as ARGB(255,239,50,61). Match the full contiguous tuple so
                        // unrelated color/channel constants are never rewritten.
                        if (isSplash && state == 0 && opcode == Opcodes.SIPUSH && operand == 255) {
                            state = 1;
                            super.visitIntInsn(opcode, operand);
                        } else if (isSplash && state == 1 && opcode == Opcodes.SIPUSH && operand == 239) {
                            state = 2;
                        } else if (isSplash && state == 2 && opcode == Opcodes.BIPUSH && operand == 50) {
                            state = 3;
                        } else if (isSplash && state == 3 && opcode == Opcodes.BIPUSH && operand == 61) {
                            state = 0;
                            pushInt(0);
                            pushInt(0);
                            pushInt(0);
                        } else {
                            flushColorSequence();
                            super.visitIntInsn(opcode, operand);
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        flushColorSequence();
                        if (opcode == Opcodes.ICONST_M1 && isLoadingRender && isNotClinit) {
                            super.visitLdcInsn(isLegacyLoadingRender
                                ? 0xFF000000
                                : Integer.parseInt(System.getProperty("dragon.argb", "-1")));
                            return;
                        }
                        super.visitInsn(opcode);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name,
                                                String descriptor, boolean isInterface) {
                        flushColorSequence();
                        // Title screens render the version/copyright/splash through
                        // raw String helpers. Mojang changed the helper's return type
                        // from void to int in some releases (including 1.20.6), so
                        // preserve the operand-stack shape when suppressing either.
                        boolean suppressedVoidDraw =
                            descriptor.endsWith("Ljava/lang/String;III)V");
                        boolean suppressedIntDraw =
                            descriptor.endsWith("Ljava/lang/String;III)I");
                        if (isTitleScreen && (suppressedVoidDraw || suppressedIntDraw)) {
                            net.bytebuddy.jar.asm.Type[] args =
                                net.bytebuddy.jar.asm.Type.getArgumentTypes(descriptor);
                            for (int i = args.length - 1; i >= 0; i--) {
                                super.visitInsn(args[i].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP);
                            }
                            if (opcode != Opcodes.INVOKESTATIC) super.visitInsn(Opcodes.POP);
                            if (suppressedIntDraw) super.visitInsn(Opcodes.ICONST_0);
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                    }

                    @Override public void visitInvokeDynamicInsn(String name, String descriptor,
                            net.bytebuddy.jar.asm.Handle bsm, Object... args) {
                        flushColorSequence();
                        super.visitInvokeDynamicInsn(name, descriptor, bsm, args);
                    }
                    @Override public void visitJumpInsn(int opcode, net.bytebuddy.jar.asm.Label label) {
                        flushColorSequence(); super.visitJumpInsn(opcode, label);
                    }
                    @Override public void visitLabel(net.bytebuddy.jar.asm.Label label) {
                        flushColorSequence(); super.visitLabel(label);
                    }
                    @Override public void visitVarInsn(int opcode, int var) {
                        flushColorSequence(); super.visitVarInsn(opcode, var);
                    }
                    @Override public void visitTypeInsn(int opcode, String type) {
                        flushColorSequence(); super.visitTypeInsn(opcode, type);
                    }
                    @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        flushColorSequence(); super.visitFieldInsn(opcode, owner, name, descriptor);
                    }
                    @Override public void visitIincInsn(int var, int increment) {
                        flushColorSequence(); super.visitIincInsn(var, increment);
                    }
                    @Override public void visitTableSwitchInsn(int min, int max,
                            net.bytebuddy.jar.asm.Label dflt, net.bytebuddy.jar.asm.Label... labels) {
                        flushColorSequence(); super.visitTableSwitchInsn(min, max, dflt, labels);
                    }
                    @Override public void visitLookupSwitchInsn(net.bytebuddy.jar.asm.Label dflt,
                            int[] keys, net.bytebuddy.jar.asm.Label[] labels) {
                        flushColorSequence(); super.visitLookupSwitchInsn(dflt, keys, labels);
                    }
                    @Override public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
                        flushColorSequence(); super.visitMultiANewArrayInsn(descriptor, dimensions);
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        flushColorSequence();
                        if (value instanceof String) {
                            String text = (String) value;
                            if (isTitleScreen && ("Copyright Mojang AB. Do not distribute!".equals(text)
                                    || "title.credits".equals(text) || "menu.modded".equals(text))) {
                                super.visitLdcInsn("");
                                return;
                            }
                        } else if (value instanceof Integer) {
                            int i = (Integer) value;
                            if (isLoadingRender && i == -1101251) {
                                super.visitLdcInsn(0xFF000000); return;
                            }
                            if (isLoadingRender && i == 15675965) {
                                super.visitLdcInsn(0); return;
                            }
                            if (isLoadingRender && i == 16777215) {
                                super.visitLdcInsn(isLegacyLoadingRender ? 0
                                    : Integer.parseInt(System.getProperty("dragon.rgb", "16777215")));
                                return;
                            }
                        } else if (value instanceof Float && isProgressBar) {
                            float f = (Float) value;
                            if (Math.abs(f - 226.0f) < 0.001f) {
                                super.visitLdcInsn(Float.parseFloat(System.getProperty("dragon.r_int", "30"))); return;
                            }
                            if (Math.abs(f - 40.0f) < 0.001f) {
                                super.visitLdcInsn(Float.parseFloat(System.getProperty("dragon.g_int", "200"))); return;
                            }
                            if (Math.abs(f - 55.0f) < 0.001f) {
                                super.visitLdcInsn(Float.parseFloat(System.getProperty("dragon.b_int", "30"))); return;
                            }
                        }
                        super.visitLdcInsn(value);
                    }

                    @Override
                    public void visitEnd() {
                        flushColorSequence();
                        super.visitEnd();
                    }

                    private void pushInt(int value) {
                        if (value >= -1 && value <= 5) super.visitInsn(Opcodes.ICONST_0 + value);
                        else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) super.visitIntInsn(Opcodes.BIPUSH, value);
                        else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) super.visitIntInsn(Opcodes.SIPUSH, value);
                        else super.visitLdcInsn(value);
                    }
                };
            }
        }, 0);
        byte[] result = writer.toByteArray();
        if (originalMajor > 65) {
            result[6] = (byte) ((originalMajor >> 8) & 0xFF);
            result[7] = (byte) (originalMajor & 0xFF);
        }
        return result;
    }

}
