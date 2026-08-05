import com.mojang.blaze3d.systems.RenderSystem;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.FieldVisitor;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import org.trapgaint.client.agent.HudMods;
import org.trapgaint.client.agent.TrapGaintClientAgent;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Offline exercise of the Dark Theme, which is not drawn but multiplied into
 *  the colour vanilla hands its own innermost GUI texture blit.
 *
 *  Section one runs the real transformer over the real drawing layer out of
 *  every installed Minecraft jar and checks which rule fired, which methods it
 *  patched and, independently of the agent's arithmetic, that the slot it wrote
 *  really holds the colour. Section two builds classes shaped like those blits,
 *  transforms them, defines them and calls them, so the JVM verifier sees the
 *  injected code and the generated helpers the way the game would, and the
 *  numbers can be read back. Section three drives the HudMods switch.
 *
 *  Run:  see agent_build/.veiltest/README or the offline-agent-java-tests memo. */
public class TintTest {

    static int failures = 0, skipped = 0;

    /** version, the mapping key its drawing layer answers to, the class inside
     *  the jar, mcVersionNum, the rules that must fire (1 packed int, 2 trailing
     *  floats, 3 shader-colour bracket), how many blits must be patched. */
    static final String[][] JARS = {
        {"1.17.1",  "net/minecraft/client/gui/GuiComponent", "dwn", "11701", "3",  "1"},
        {"1.18.2",  "net/minecraft/client/gui/GuiComponent", "dzr", "11802", "3",  "1"},
        {"1.19.3",  "net/minecraft/client/gui/GuiComponent", "eko", "11903", "3",  "1"},
        {"1.19.4",  "net/minecraft/client/gui/GuiComponent", "enr", "11904", "23", "2"},
        {"1.20.4",  "net/minecraft/client/gui/GuiGraphics",  "ewu", "12004", "23", "2"},
        {"1.20.5",  "net/minecraft/client/gui/GuiGraphics",  "fgs", "12005", "23", "2"},
        {"1.20.6",  "net/minecraft/client/gui/GuiGraphics",  "fgt", "12006", "23", "2"},
        {"1.21.5",  "net/minecraft/client/gui/GuiGraphics",  "ftk", "12105", "1",  "1"},
        {"1.21.10", "net/minecraft/client/gui/GuiGraphics",  "gdd", "12110", "1",  "2"},
        {"1.21.11", "net/minecraft/client/gui/GuiGraphics",  "gir", "12111", "1",  "2"},
        {"26.1.2",  "net/minecraft/client/gui/GuiGraphicsExtractor",
                    "net/minecraft/client/gui/GuiGraphicsExtractor", "260102", "1", "2"},
    };

    public static void main(String[] args) throws Exception {
        realJars();
        screens();
        standIns();
        hudSide();
        System.out.println(failures == 0
            ? "ALL OK" + (skipped > 0 ? " (" + skipped + " version(s) skipped)" : "")
            : failures + " FAILURE(S)");
        System.exit(failures == 0 ? 0 : 1);
    }
    // ===================== the real drawing layers =====================

    static void realJars() throws Exception {
        for (String[] row : JARS) {
            byte[] bytes = fromJar(row[0], row[2]);
            if (bytes == null) { System.out.println("  skip " + row[0] + " (jar not installed)"); skipped++; continue; }
            String owner = new ClassReader(readable(bytes)).getClassName();
            mappedAs(row[1], owner, Integer.parseInt(row[3]));
            System.clearProperty("trapgaint.guitint");
            byte[] out = transform(owner, bytes);
            if (out == null) { check(row[0] + " drawing layer patched", false); continue; }
            check(row[0] + " named the class it patched", owner.equals(System.getProperty("trapgaint.guitint")));
            Patched p = inspect(out, row[0]);
            check(row[0] + " carries the switch", p.hasK);
            same(row[0] + " rules", row[4], p.modes());
            same(row[0] + " patched blits", row[5], String.valueOf(p.count()));
            check(row[0] + " generated exactly the multipliers its rules use", helpersMatch(p));
            // 1.21.6+ resolves the texture in an outer blit and forwards the
            // colour it was given: patching that one too would square the tint.
            if (p.gpuView()) {
                for (String m : p.mode1) check(row[0] + " patched an innermost blit: " + m, m.indexOf(GTV) >= 0);
                check(row[0] + " left the outer blit alone", !p.untouched().isEmpty());
            }
            System.out.println("  --   " + row[0] + " " + owner
                + " patched " + p.mode1 + p.mode2 + p.mode3 + " left " + p.untouched());
        }
        // Every rule needs either a colour argument to multiply or a shader
        // colour to restore, and 1.16.5 has neither.
        byte[] old = fromJar("1.17.1", "dwn");
        if (old == null) return;
        mappedAs("net/minecraft/client/gui/GuiComponent", "dwn", 11605);
        check("1.16 era left alone", transform("dwn", old) == null);
        mappedAs("net/minecraft/client/gui/GuiComponent", "something/else", 11701);
        check("a class that is not the drawing layer left alone", transform("dwn", old) == null);
    }

    // ===================== the screen bracket =====================

    /** version, the Screen class inside the jar, mcVersionNum, and the one
     *  method the dark bracket must land on: since 1.19.3 the wrapper the game
     *  renderer calls once per frame - which no container screen overrides -
     *  and on 1.17-1.18, where no wrapper exists, render itself plus a bracket
     *  in every direct subclass override (exercised on a built stand-in). */
    static final String[][] SCREENS = {
        {"1.17.1",  "eaq", "11701", "a(Ldql;IIF)V"},
        {"1.18.2",  "edw", "11802", "a(Ldtm;IIF)V"},
        {"1.19.3",  "epb", "11903", "b(Leed;IIF)V"},
        {"1.19.4",  "etd", "11904", "b(Lehe;IIF)V"},
        {"1.20.4",  "fdb", "12004", "c(Lewu;IIF)V"},
        {"1.20.5",  "fne", "12005", "c(Lfgs;IIF)V"},
        {"1.20.6",  "fnf", "12006", "c(Lfgt;IIF)V"},
        {"1.21.5",  "fzq", "12105", "c(Lftk;IIF)V"},
        {"1.21.10", "gmj", "12110", "c(Lgdd;IIF)V"},
        {"1.21.11", "gsb", "12111", "c(Lgir;IIF)V"},
        {"26.1.2",  "net/minecraft/client/gui/screens/Screen", "260102",
         "extractRenderStateWithTooltipAndSubtitles(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V"},
    };

    static void screens() throws Exception {
        for (String[] row : SCREENS) {
            byte[] bytes = fromJar(row[0], row[1]);
            if (bytes == null) { System.out.println("  skip " + row[0] + " (jar not installed)"); skipped++; continue; }
            boolean wrapperEra = Integer.parseInt(row[2]) >= 11903;
            mappedScreen(row[1], Integer.parseInt(row[2]));
            agent("darkOverrideOwner").set(null, null);
            System.clearProperty("trapgaint.darkhook");
            byte[] out = screen(row[1], bytes);
            if (out == null) { check(row[0] + " Screen bracketed", false); continue; }
            check(row[0] + " published the hook", "render".equals(System.getProperty("trapgaint.darkhook")));
            Bracketed b = brackets(out);
            check(row[0] + " generated the hook pair", b.enterHooks == 1 && b.exitHooks == 1);
            check(row[0] + " bracketed one method", b.methods.size() == 1);
            if (!b.methods.isEmpty()) same(row[0] + " bracketed", row[3], b.methods.get(0));
            check(row[0] + " every bracket unwinds at its returns", b.broken.isEmpty());
            String overrideOwner = (String) agent("darkOverrideOwner").get(null);
            if (wrapperEra) {
                check(row[0] + " no subclass bracketing on a wrapper era", overrideOwner == null);
                check(row[0] + " other classes left alone",
                    darkOverride("some/other/Klass", subclass("some/other/Klass", row[1], "a", "(LFake;IIF)V")) == null);
            } else {
                check(row[0] + " subclass bracketing armed", row[1].equals(overrideOwner));
                String oName = (String) agent("darkOverrideName").get(null);
                String oDesc = (String) agent("darkOverrideDesc").get(null);
                check(row[0] + " armed for the render override", (oName + oDesc).equals(row[3]));
                // A container screen the way the JVM would hand it over: a
                // direct subclass overriding render. The panel texture it
                // paints before super.render() is why the bracket must be
                // here and not only on the base method.
                String sub = "trapgaint/test/Container_" + row[1];
                byte[] fixed = darkOverride(sub, subclass(sub, row[1], oName, oDesc));
                check(row[0] + " subclass override bracketed", fixed != null);
                if (fixed != null) {
                    Bracketed sb = brackets(fixed);
                    check(row[0] + " and only the override",
                        sb.methods.size() == 1 && sb.methods.get(0).equals(oName + oDesc));
                    check(row[0] + " on its own class", sb.owners.equals(java.util.Collections.singleton(sub)));
                    check(row[0] + " unwinding at its returns", sb.broken.isEmpty());
                }
                check(row[0] + " an unrelated class left alone",
                    darkOverride("some/other/Klass", subclass("some/other/Klass", "java/lang/Object", oName, oDesc)) == null);
            }
        }
        agent("darkOverrideOwner").set(null, null);
        agent("darkOverrideName").set(null, null);
        agent("darkOverrideDesc").set(null, null);
    }

    /** A minimal direct subclass overriding one method, the shape a container
     *  screen loads with. Two returns, so the exit has to be emitted twice,
     *  and a decoy with the same descriptor that must be left alone. */
    static byte[] subclass(String name, String superName, String mName, String mDesc) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, superName, null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, mName, mDesc, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        Label other = new Label();
        mv.visitJumpInsn(Opcodes.IFEQ, other);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitLabel(other);
        mv.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(1, 6);
        mv.visitEnd();
        MethodVisitor decoy = cw.visitMethod(Opcodes.ACC_PUBLIC, "decoy", mDesc, null, null);
        decoy.visitCode();
        decoy.visitInsn(Opcodes.RETURN);
        decoy.visitMaxs(0, 6);
        decoy.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** What the screen transformer left behind: which methods open with
     *  darkEnter, whether each of their returns is preceded by darkExit, on
     *  which class the hooks are invoked, and whether the hook pair itself
     *  was generated. */
    static class Bracketed {
        final List<String> methods = new ArrayList<String>();
        final List<String> broken = new ArrayList<String>();
        final java.util.Set<String> owners = new java.util.HashSet<String>();
        int enterHooks, exitHooks;
    }

    static Bracketed brackets(byte[] bytes) {
        final Bracketed b = new Bracketed();
        new ClassReader(readable(bytes)).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, final String name, final String desc, String sig, String[] exc) {
                if (name.equals("trapgaint$darkEnter")) { b.enterHooks++; return null; }
                if (name.equals("trapgaint$darkExit")) { b.exitHooks++; return null; }
                return new MethodVisitor(Opcodes.ASM9) {
                    boolean before = true;   // still inside the would-be prologue
                    boolean opened;
                    int exits, returns;
                    void real() { before = false; }
                    @Override public void visitVarInsn(int op, int var) {
                        // the injected ALOAD 0 / ALOAD 1 ride ahead of the call
                        if (op != Opcodes.ALOAD || var > 1) real();
                    }
                    @Override public void visitMethodInsn(int op, String owner, String n, String d, boolean itf) {
                        if (n.equals("trapgaint$darkEnter") && before) {
                            opened = true;
                            b.methods.add(name + desc);
                            b.owners.add(owner);
                        } else if (n.equals("trapgaint$darkExit")) {
                            exits++;
                            b.owners.add(owner);
                        }
                        real();
                    }
                    @Override public void visitInsn(int op) {
                        if (op == Opcodes.RETURN) returns++;
                        real();
                    }
                    // One exit per return: on 1.17-1.18 the mod menu call sits
                    // between the two - drawn after the tint is off, so the
                    // panel is never dimmed - so adjacency is not required.
                    @Override public void visitEnd() {
                        if (opened && (returns == 0 || exits != returns)) b.broken.add(name + desc);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return b;
    }

    /** Screen mappings the way the real mappings file provides them: the class
     *  and Screen.render, which is "a" for every obfuscated version here and
     *  absent for the unobfuscated ones. */
    @SuppressWarnings("unchecked")
    static void mappedScreen(String obf, int version) throws Exception {
        boolean obfuscated = obf.indexOf('/') < 0;
        mappedAs("net/minecraft/client/gui/screens/Screen", obf, version);
        Map<String,String> methods = (Map<String,String>) agent("methodMap").get(null);
        methods.clear();
        if (obfuscated) methods.put("net/minecraft/client/gui/screens/Screen.render", "a");
    }

    static byte[] screen(String owner, byte[] bytes) throws Exception {
        Method m = TrapGaintClientAgent.class.getDeclaredMethod("screenTransform", String.class, byte[].class);
        m.setAccessible(true);
        return (byte[]) m.invoke(null, owner, bytes);
    }

    static byte[] darkOverride(String owner, byte[] bytes) throws Exception {
        Method m = TrapGaintClientAgent.class.getDeclaredMethod("darkOverrideTransform", String.class, byte[].class);
        m.setAccessible(true);
        return (byte[]) m.invoke(null, owner, bytes);
    }

    /** Point the agent's mappings at one class, the way loading the real
     *  mappings for this version would. */
    @SuppressWarnings("unchecked")
    static void mappedAs(String named, String obf, int version) throws Exception {
        Map<String,String> classes = (Map<String,String>) agent("classMap").get(null);
        classes.clear();
        classes.put(named, obf);
        agent("vanillaMode").set(null, Boolean.TRUE);
        agent("mcVersionNum").set(null, Integer.valueOf(version));
    }
    // ===================== what the transformer did =====================

    /** The one blaze3d type only the innermost 1.21.6+ blits take. */
    static final String GTV = "Lcom/mojang/blaze3d/textures/GpuTextureView;";

    static class Patched {
        boolean hasK;
        final List<String> helpers = new ArrayList<String>();
        final List<String> mode1 = new ArrayList<String>();   // packed int colour
        final List<String> mode2 = new ArrayList<String>();   // trailing r,g,b,a
        final List<String> mode3 = new ArrayList<String>();   // shader bracket
        final List<String> blits = new ArrayList<String>();   // every blit-shaped method

        String modes() {
            return (mode1.isEmpty() ? "" : "1") + (mode2.isEmpty() ? "" : "2") + (mode3.isEmpty() ? "" : "3");
        }
        int count() { return mode1.size() + mode2.size() + mode3.size(); }
        boolean gpuView() {
            for (String m : blits) if (m.indexOf(GTV) >= 0) return true;
            return false;
        }
        /** Blit-shaped methods the transformer decided against. */
        List<String> untouched() {
            List<String> rest = new ArrayList<String>(blits);
            rest.removeAll(mode1);
            rest.removeAll(mode2);
            rest.removeAll(mode3);
            return rest;
        }
    }

    /** The bundled ASM only reads up to Java 21, and the newest era's classes
     *  are newer than that; the transformer clamps the version for the same
     *  reason, so read the way it reads. Never changes what the bytes mean:
     *  nothing in a blit uses a construct the older format lacks. */
    static byte[] readable(byte[] bytes) {
        byte[] copy = bytes.clone();
        if ((((copy[6] & 0xFF) << 8) | (copy[7] & 0xFF)) > 65) { copy[6] = 0; copy[7] = 65; }
        return copy;
    }

    /** Read a transformed class back: which methods now start with which
     *  injected sequence, whether the slots it used hold what it thinks, and
     *  whether every exit of a bracketed method unwinds. */
    static Patched inspect(byte[] bytes, final String label) {
        final Patched p = new Patched();
        new ClassReader(readable(bytes)).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int access, String name, String desc, String sig, Object val) {
                if ("trapgaint$k".equals(name)) p.hasK = true;
                return null;
            }
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String desc,
                                             String sig, String[] exc) {
                if (name.startsWith("trapgaint$")) { p.helpers.add(name); return null; }
                final String key = name + desc;
                if (blitShaped(desc)) p.blits.add(key);
                return new Head(p, label, key, access, desc);
            }
        }, 0);
        return p;
    }
    /** Records the instructions a method now opens with, and how it ends. */
    static class Head extends MethodVisitor {
        final Patched p;
        final String label, key, desc;
        final int access;
        final List<String> head = new ArrayList<String>();
        boolean open = true;
        int exits, pops;

        Head(Patched p, String label, String key, int access, String desc) {
            super(Opcodes.ASM9);
            this.p = p; this.label = label; this.key = key; this.access = access; this.desc = desc;
        }

        @Override public void visitVarInsn(int op, int slot) { if (open) head.add(op + ":" + slot); }
        @Override public void visitMethodInsn(int op, String o, String n, String d, boolean itf) {
            if (n.startsWith("trapgaint$")) {
                if (open) head.add(n);
                if ("trapgaint$pop".equals(n)) pops++;
            } else {
                open = false;
            }
        }
        @Override public void visitInsn(int op) {
            if (op == Opcodes.RETURN || op == Opcodes.ATHROW) exits++;
            open = false;
        }
        @Override public void visitFieldInsn(int o, String a, String b, String c) { open = false; }
        @Override public void visitIntInsn(int o, int v) { open = false; }
        @Override public void visitLdcInsn(Object v) { open = false; }
        @Override public void visitTypeInsn(int o, String t) { open = false; }
        @Override public void visitJumpInsn(int o, Label l) { open = false; }
        @Override public void visitIincInsn(int s, int i) { open = false; }
        @Override public void visitInvokeDynamicInsn(String n, String d, Handle h, Object... a) { open = false; }
        @Override public void visitTableSwitchInsn(int a, int b, Label d, Label... ls) { open = false; }
        @Override public void visitLookupSwitchInsn(Label d, int[] k, Label[] ls) { open = false; }
        @Override public void visitMultiANewArrayInsn(String d, int n) { open = false; }

        @Override public void visitEnd() {
            int mode = classify(head);
            if (mode == 0) return;
            check(label + " " + key + " multiplies the colour argument", slotOk(mode, head, access, desc));
            if (mode == 1) {
                p.mode1.add(key);
            } else if (mode == 2) {
                p.mode2.add(key);
            } else {
                p.mode3.add(key);
                check(label + " " + key + " unwinds at every exit", pops == exits && pops > 0);
            }
        }
    }
    static int classify(List<String> head) {
        if (head.size() >= 3 && "trapgaint$tint".equals(head.get(1))) return 1;
        if (head.size() >= 9 && "trapgaint$dim".equals(head.get(1))) return 2;
        if (!head.isEmpty() && "trapgaint$push".equals(head.get(0))) return 3;
        return 0;
    }

    /** The transformer counts back from the end of the argument list. Check its
     *  answer against the descriptor read independently here, so an off-by-one -
     *  which would hand a float slot to an integer multiply, or dim the alpha -
     *  cannot pass. */
    static boolean slotOk(int mode, List<String> head, int access, String desc) {
        char[] slot = slotMap(access, desc);
        int end = ((access & Opcodes.ACC_STATIC) != 0 ? 0 : 1) + slotsOf(desc);
        if (mode == 1) {
            return slot[end - 1] == 'I'
                && head.get(0).equals(Opcodes.ILOAD + ":" + (end - 1))
                && head.get(2).equals(Opcodes.ISTORE + ":" + (end - 1));
        }
        if (mode == 2) {
            if (slot[end - 1] != 'F') return false;              // alpha, left alone
            for (int i = 0; i < 3; i++) {
                int s = end - 4 + i;
                if (slot[s] != 'F') return false;
                if (!head.get(i * 3).equals(Opcodes.FLOAD + ":" + s)) return false;
                if (!"trapgaint$dim".equals(head.get(i * 3 + 1))) return false;
                if (!head.get(i * 3 + 2).equals(Opcodes.FSTORE + ":" + s)) return false;
            }
            return true;
        }
        return true;
    }

    static int slotsOf(String desc) {
        int slots = 0;
        for (Type t : Type.getArgumentTypes(desc)) slots += t.getSize();
        return slots;
    }

    /** What each local slot holds on entry: 'I', 'F', 'L', 'D' or 'A'. */
    static char[] slotMap(int access, String desc) {
        char[] map = new char[slotsOf(desc) + 2];
        int i = (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        if (i == 1) map[0] = 'A';
        for (Type t : Type.getArgumentTypes(desc)) {
            char c;
            switch (t.getSort()) {
                case Type.FLOAT:  c = 'F'; break;
                case Type.LONG:   c = 'L'; break;
                case Type.DOUBLE: c = 'D'; break;
                case Type.OBJECT:
                case Type.ARRAY:  c = 'A'; break;
                default:          c = 'I';
            }
            map[i] = c;
            i += t.getSize();
        }
        return map;
    }
    /** The shapes the transformer hunts for, restated so the test can tell a
     *  blit it deliberately left alone from one it missed. */
    static boolean blitShaped(String desc) {
        if (desc == null || !desc.startsWith("(L") || !desc.endsWith(")V")) return false;
        int slots = slotsOf(desc);
        if (desc.endsWith("FFFFI)V")) {
            return slots >= 9
                && (desc.startsWith("(Lcom/mojang/blaze3d/pipeline/RenderPipeline;")
                    || desc.startsWith("(Ljava/util/function/Function;"));
        }
        if (desc.endsWith("FFFFFFFF)V")) return slots >= 13;
        if (desc.endsWith("IIIIIFFFF)V")) return slots >= 10;
        return false;
    }

    /** Only the multipliers the rules that fired actually call, so a class never
     *  carries generated code nothing reaches. */
    static boolean helpersMatch(Patched p) {
        boolean tint = p.helpers.contains("trapgaint$tint");
        boolean dim = p.helpers.contains("trapgaint$dim");
        boolean bracket = p.helpers.contains("trapgaint$push") && p.helpers.contains("trapgaint$pop");
        return tint == !p.mode1.isEmpty()
            && dim == !p.mode2.isEmpty()
            && bracket == !p.mode3.isEmpty();
    }
    // ===================== stand-ins the JVM runs =====================

    static final String A = "net/minecraft/client/gui/GuiGraphics";            // packed int era
    static final String B = "net/minecraft/client/gui/GuiGraphicsExtractor";   // float era
    static final String C = "net/minecraft/client/gui/GuiComponent";           // bracket era
    static final String D = "net/minecraft/class_332";                         // all three shapes
    /** What the shader colour, and the float blit's colour, start at. */
    static final float[] START = {1.0F, 0.5F, 0.25F, 1.0F};
    /** The same, through 104/256, with alpha left alone. */
    static final float[] DIM = {0.40625F, 0.203125F, 0.1015625F, 1.0F};

    @SuppressWarnings("unchecked")
    static void standIns() throws Exception {
        // The stand-ins answer to the named classes, so no mappings are needed.
        ((Map<String,String>) agent("classMap").get(null)).clear();
        agent("vanillaMode").set(null, Boolean.FALSE);
        agent("mcVersionNum").set(null, Integer.valueOf(12111));

        // 1.21.2+: one packed colour, multiplied on the way in.
        Class<?> a = define(A, must(A, transform(A, host(A, true, false, false, false))));
        Object ai = instance(a);
        Method blitInt = intBlit(a);
        Field ka = a.getField("trapgaint$k");
        ka.setInt(null, 0);
        callInt(blitInt, ai, 0x33AABBCC);
        check("off hands the colour through untouched", statInt(a, "outColor") == 0x33AABBCC);
        ka.setInt(null, 104);
        callInt(blitInt, ai, 0x33AABBCC);
        check("on scales r,g,b and keeps alpha", statInt(a, "outColor") == 0x33454B52);
        ka.setInt(null, 256);
        callInt(blitInt, ai, 0x33AABBCC);
        check("a full multiplier changes nothing", statInt(a, "outColor") == 0x33AABBCC);
        ka.setInt(null, 1000);
        callInt(blitInt, ai, 0x33AABBCC);
        check("a nonsense multiplier cannot reach alpha",
            (statInt(a, "outColor") & 0xFF000000) == 0x33000000);

        // 1.19.4-1.21.1: r,g,b,a floats, and beside them a blit with no colour
        // of its own, which is the shader colour's business.
        Class<?> b = define(B, must(B, transform(B, host(B, false, true, true, false))));
        Object bi = instance(b);
        Field kb = b.getField("trapgaint$k");
        Method blitRgb = rgbBlit(b);
        kb.setInt(null, 0);
        callRgb(blitRgb, bi);
        check("off leaves the float colour alone", Arrays.equals(rgba(b), START));
        kb.setInt(null, 104);
        callRgb(blitRgb, bi);
        check("on scales r,g,b and keeps alpha there too", Arrays.equals(rgba(b), DIM));
        Method plainB = plainBlit(b, "blitPlain");
        RenderSystem.color = START.clone();
        RenderSystem.sets = 0;
        kb.setInt(null, 0);
        callPlain(plainB, bi);
        check("off never writes the shader colour", RenderSystem.sets == 0);
        check("off draws at full brightness", Arrays.equals(during(b), START));
        kb.setInt(null, 104);
        callPlain(plainB, bi);
        check("the bracket dims the blit", Arrays.equals(during(b), DIM));
        check("the bracket puts the shader colour back", Arrays.equals(RenderSystem.color, START));

        // A blit that throws must still unwind the bracket, or every later frame
        // is drawn at whatever the theme left behind.
        Class<?> c = define(C, must(C, transform(C, host(C, false, false, true, true))));
        Object ci = instance(c);
        c.getField("trapgaint$k").setInt(null, 104);
        RenderSystem.color = START.clone();
        boolean threw = false;
        try {
            callPlain(plainBlit(c, "blitThrow"), ci);
        } catch (java.lang.reflect.InvocationTargetException e) {
            threw = e.getCause() instanceof RuntimeException;
        }
        check("a blit that throws still throws", threw);
        check("it was dim while it drew", Arrays.equals(during(c), DIM));
        check("the bracket unwinds on the way out too", Arrays.equals(RenderSystem.color, START));

        // A class carrying all three shapes: the packed colour is the whole
        // story, and the siblings must be left exactly as vanilla wrote them.
        byte[] all = must(D, transform(D, host(D, true, true, true, false)));
        Patched pd = inspect(all, "stand-in");
        same("a packed colour wins over the other rules", "1", pd.modes());
        same("and only that one blit is patched", "1", String.valueOf(pd.count()));
        check("no multiplier is generated for a rule that did not fire", helpersMatch(pd));
        Class<?> d = define(D, all);
        Object di = instance(d);
        d.getField("trapgaint$k").setInt(null, 104);
        RenderSystem.color = START.clone();
        RenderSystem.sets = 0;
        callInt(intBlit(d), di, 0x33AABBCC);
        check("the blit it kept still dims", statInt(d, "outColor") == 0x33454B52);
        callRgb(rgbBlit(d), di);
        check("the float blit it skipped is untouched", Arrays.equals(rgba(d), START));
        callPlain(plainBlit(d, "blitPlain"), di);
        check("the plain blit it skipped leaves the shader colour alone", RenderSystem.sets == 0);
    }
    /** A class shaped like one era's drawing layer: the blits the transformer
     *  hunts for, each recording what it was handed, and nothing else. */
    static byte[] host(String name, boolean withInt, boolean withRgb, boolean withPlain, boolean withThrow) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        String[] fields = {"outColor:I", "outR:F", "outG:F", "outB:F", "outA:F", "during:[F", "calls:I"};
        for (String f : fields) {
            int colon = f.indexOf(':');
            cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                f.substring(0, colon), f.substring(colon + 1), null, null).visitEnd();
        }
        MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(1, 1);
        ctor.visitEnd();

        if (withInt) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "blitInt",
                "(Ljava/util/function/Function;IIIIFFFFI)V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ILOAD, 10);                  // the packed colour
            mv.visitFieldInsn(Opcodes.PUTSTATIC, name, "outColor", "I");
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(2, 11);
            mv.visitEnd();
        }
        if (withRgb) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "blitRgb",
                "(Ljava/util/function/Function;IIIIIFFFFFFFF)V", null, null);
            mv.visitCode();
            String[] out = {"outR", "outG", "outB", "outA"};
            for (int i = 0; i < 4; i++) {
                mv.visitVarInsn(Opcodes.FLOAD, 11 + i);          // r, g, b, a
                mv.visitFieldInsn(Opcodes.PUTSTATIC, name, out[i], "F");
            }
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(2, 15);
            mv.visitEnd();
        }
        if (withPlain) plain(cw, name, "blitPlain", false);
        if (withThrow) plain(cw, name, "blitThrow", true);
        cw.visitEnd();
        return cw.toByteArray();
    }
    /** A blit carrying no colour of its own: all it can report is the shader
     *  colour it was called under, which is exactly what the bracket sets. */
    static void plain(ClassWriter cw, String name, String method, boolean throwing) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, method,
            "(Ljava/util/function/Function;IIIIIFFFF)V", null, null);
        mv.visitCode();
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/mojang/blaze3d/systems/RenderSystem",
            "getShaderColor", "()[F", false);
        mv.visitInsn(Opcodes.ICONST_4);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Arrays", "copyOf", "([FI)[F", false);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, name, "during", "[F");
        mv.visitFieldInsn(Opcodes.GETSTATIC, name, "calls", "I");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, name, "calls", "I");
        if (throwing) {
            mv.visitTypeInsn(Opcodes.NEW, "java/lang/RuntimeException");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/RuntimeException", "<init>", "()V", false);
            mv.visitInsn(Opcodes.ATHROW);
        } else {
            mv.visitInsn(Opcodes.RETURN);
        }
        mv.visitMaxs(3, 11);
        mv.visitEnd();
    }

    /** Define a transformed stand-in, with the app loader as parent so the
     *  RenderSystem the bracket calls resolves. Loading it is what puts the
     *  injected code and the generated helpers in front of the JVM verifier. */
    static Class<?> define(final String internal, final byte[] bytes) {
        return new ClassLoader(TintTest.class.getClassLoader()) {
            Class<?> go() { return defineClass(internal.replace('/', '.'), bytes, 0, bytes.length); }
        }.go();
    }

    static byte[] must(String owner, byte[] bytes) {
        if (bytes == null) throw new IllegalStateException("transformer left " + owner + " alone");
        return bytes;
    }

    static Object instance(Class<?> c) throws Exception {
        return c.getDeclaredConstructor().newInstance();
    }

    static int statInt(Class<?> c, String field) throws Exception {
        return c.getField(field).getInt(null);
    }

    static float[] during(Class<?> c) throws Exception {
        return (float[]) c.getField("during").get(null);
    }

    static float[] rgba(Class<?> c) throws Exception {
        return new float[] {c.getField("outR").getFloat(null), c.getField("outG").getFloat(null),
                            c.getField("outB").getFloat(null), c.getField("outA").getFloat(null)};
    }
    static Method intBlit(Class<?> c) throws Exception {
        return c.getMethod("blitInt", Function.class, int.class, int.class, int.class, int.class,
            float.class, float.class, float.class, float.class, int.class);
    }

    static Method rgbBlit(Class<?> c) throws Exception {
        return c.getMethod("blitRgb", Function.class, int.class, int.class, int.class, int.class, int.class,
            float.class, float.class, float.class, float.class,
            float.class, float.class, float.class, float.class);
    }

    static Method plainBlit(Class<?> c, String name) throws Exception {
        return c.getMethod(name, Function.class, int.class, int.class, int.class, int.class, int.class,
            float.class, float.class, float.class, float.class);
    }

    static void callInt(Method m, Object inst, int argb) throws Exception {
        m.invoke(inst, null, 0, 0, 0, 0, 0F, 0F, 0F, 0F, Integer.valueOf(argb));
    }

    static void callRgb(Method m, Object inst) throws Exception {
        m.invoke(inst, null, 0, 0, 0, 0, 0, 0F, 0F, 0F, 0F, START[0], START[1], START[2], START[3]);
    }

    static void callPlain(Method m, Object inst) throws Exception {
        m.invoke(inst, null, 0, 0, 0, 0, 0, 0F, 0F, 0F, 0F);
    }
    // ===================== the switch HudMods writes =====================

    /** The class the switch lives on. HudMods finds it from the property the
     *  transformer set rather than from the graphics object it is handed,
     *  because on 26.x those are two different classes. */
    public static class FakeGfx {
        public static int trapgaint$k;
    }

    /** Minecraft as the legacy-pack sweep reads it: one directory field. */
    public static class FakeMinecraft {
        public final File gameDirectory;
        FakeMinecraft(File dir) { this.gameDirectory = dir; }
    }

    static void hudSide() throws Exception {
        hud("settingsLoaded", Boolean.TRUE);                  // never touch ~/.trapgaint
        System.setProperty("trapgaint.guitint", FakeGfx.class.getName());
        System.setProperty("trapgaint.darkhook", "render");
        System.setProperty("trapgaint.modmenu", "false");
        System.setProperty("trapgaint.mod.darktheme", "true");
        check("card offered once both halves landed", available("darktheme"));

        HudMods.screenEnter(new FakeGfx());
        check("a screen dims vanilla's chrome", FakeGfx.trapgaint$k == 104);
        HudMods.screenExit(null);
        check("leaving the screen hands it back", FakeGfx.trapgaint$k == 0);

        // Our own panel paints its own colours and nothing of vanilla's shows
        // behind it, so the theme stays out of its way.
        System.setProperty("trapgaint.modmenu", "true");
        HudMods.screenEnter(new FakeGfx());
        check("our own panel is never dimmed", FakeGfx.trapgaint$k == 0);
        System.setProperty("trapgaint.modmenu", "false");
        HudMods.screenEnter(new FakeGfx());
        check("a vanilla screen after it still dims", FakeGfx.trapgaint$k == 104);

        System.setProperty("trapgaint.mod.darktheme", "false");
        HudMods.screenEnter(new FakeGfx());
        check("switching the card off restores full brightness", FakeGfx.trapgaint$k == 0);

        // A screen that closed without unwinding must not leave the HUD dim.
        System.setProperty("trapgaint.mod.darktheme", "true");
        HudMods.screenEnter(new FakeGfx());
        Method clear = HudMods.class.getDeclaredMethod("clearTint");
        clear.setAccessible(true);
        clear.invoke(null);
        check("the HUD pass clears a tint a screen left behind", FakeGfx.trapgaint$k == 0);
        // The pack an older build of this mod installed goes away once, stage
        // file included, and nothing of the player's own is touched.
        File game = new File(System.getProperty("java.io.tmpdir"), "tint-game");
        File packs = new File(game, "resourcepacks");
        packs.mkdirs();
        new java.io.FileWriter(new File(game, "options.txt")).close();
        new java.io.FileWriter(new File(packs, "trapgaint-dark-theme.zip")).close();
        new java.io.FileWriter(new File(packs, "trapgaint-dark-theme.zip.tmp-1f")).close();
        new java.io.FileWriter(new File(packs, "player-pack.zip")).close();
        hud("minecraftObj", new FakeMinecraft(game));
        clear.invoke(null);
        check("legacy pack deleted", !new File(packs, "trapgaint-dark-theme.zip").exists());
        check("stage file deleted", !new File(packs, "trapgaint-dark-theme.zip.tmp-1f").exists());
        check("other packs kept", new File(packs, "player-pack.zip").exists());

        // The title logo draws inside the screen's bracket, so it parks the multiplier
        // for that one blit and puts it back on both ways out. It reaches the same
        // field the theme writes, through the same property the transformer publishes.
        // Without this the logo comes out as dark as the chrome the theme is dimming.
        System.setProperty("trapgaint.guitint", FakeGfx.class.getName());
        agent("titleTintProbed").set(null, Boolean.FALSE);
        agent("titleTintBroken").set(null, Boolean.FALSE);
        agent("titleTintField").set(null, null);
        HudMods.screenEnter(new FakeGfx());
        check("the theme is on when the logo draws", FakeGfx.trapgaint$k == 104);
        int parked = TrapGaintClientAgent.titleTintOff(new FakeGfx());
        check("the logo parks the multiplier", parked == 104 && FakeGfx.trapgaint$k == 0);
        TrapGaintClientAgent.titleTintOn(parked);
        check("and puts it back after the blit", FakeGfx.trapgaint$k == 104);

        // Nothing to park on a screen the theme is not dimming, and restoring that
        // nothing must not dim one.
        HudMods.screenExit(null);
        int none = TrapGaintClientAgent.titleTintOff(new FakeGfx());
        TrapGaintClientAgent.titleTintOn(none);
        check("an undimmed screen is left alone", none == 0 && FakeGfx.trapgaint$k == 0);

        // A build whose drawing layer never got the switch: the logo still draws, just
        // without the bypass, and the probe is not retried every frame.
        agent("titleTintProbed").set(null, Boolean.FALSE);
        agent("titleTintBroken").set(null, Boolean.FALSE);
        agent("titleTintField").set(null, null);
        System.setProperty("trapgaint.guitint", "java.lang.String");
        check("no switch costs the logo nothing",
            TrapGaintClientAgent.titleTintOff(new FakeGfx()) == 0);
        check("and is not probed again",
            ((Boolean) agent("titleTintBroken").get(null)).booleanValue());

        // A drawing layer with no switch on it: withdraw the card instead of
        // offering a theme that cannot do anything.
        hud("tintProbed", Boolean.FALSE);
        hud("tintK", null);
        hud("tintHeld", Boolean.FALSE);
        System.setProperty("trapgaint.guitint", "java.lang.String");
        HudMods.screenEnter(new FakeGfx());
        check("no switch, no card", !available("darktheme"));
    }
    // ===================== plumbing =====================

    /** The transformer, called the way the JVM calls it. */
    static byte[] transform(String owner, byte[] bytes) throws Exception {
        Method m = TrapGaintClientAgent.class.getDeclaredMethod("tintTransform", String.class, byte[].class);
        m.setAccessible(true);
        return (byte[]) m.invoke(null, owner, bytes);
    }

    static Field agent(String name) throws Exception {
        Field f = TrapGaintClientAgent.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static void hud(String name, Object value) throws Exception {
        Field f = HudMods.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    /** True when the mods menu would show the card for this id. */
    static boolean available(String id) throws Exception {
        Method ids = HudMods.class.getDeclaredMethod("availableMods");
        ids.setAccessible(true);
        Field reg = HudMods.class.getDeclaredField("MOD_IDS");
        reg.setAccessible(true);
        String[] all = (String[]) reg.get(null);
        for (int i : (int[]) ids.invoke(null)) if (all[i].equals(id)) return true;
        return false;
    }

    /** One class out of an installed client jar, or null when that version is
     *  not on this machine. HOME rather than user.home, because the run points
     *  user.home at scratch space to keep the agent's debug log out of the way. */
    static byte[] fromJar(String version, String entry) {
        String home = System.getenv("HOME");
        if (home == null) home = System.getProperty("user.home");
        File jar = new File(home + "/Library/Application Support/trapgaint/versions/"
            + version + "/" + version + ".jar");
        if (!jar.isFile()) return null;
        try {
            ZipFile zip = new ZipFile(jar);
            try {
                ZipEntry e = zip.getEntry(entry + ".class");
                if (e == null) return null;
                InputStream in = zip.getInputStream(e);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n = in.read(buf); n > 0; n = in.read(buf)) out.write(buf, 0, n);
                in.close();
                return out.toByteArray();
            } finally {
                zip.close();
            }
        } catch (Exception e) {
            return null;
        }
    }
    static void check(String what, boolean ok) {
        if (!ok) failures++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }

    /** Same, for a value the table pins down. "?" prints it instead of judging
     *  it, which is how a new version's row gets filled in. */
    static void same(String what, String expected, String actual) {
        if ("?".equals(expected)) {
            System.out.println("  --   " + what + " = " + actual);
            return;
        }
        check(what + " " + expected + (expected.equals(actual) ? "" : " (got " + actual + ")"),
            expected.equals(actual));
    }
}
