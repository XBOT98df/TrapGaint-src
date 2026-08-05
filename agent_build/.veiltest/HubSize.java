import org.lwjgl.glfw.GLFW;
import org.trapgaint.client.agent.TrapGaintClientAgent;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Exercises the hub logo's sharpness path outside the game: the sizing gate
 *  (iconsNeedRegister -> hubLogoTargetPx -> writeMenuDragon) against a fake GLFW
 *  framebuffer, and the filtering fallback (smoothIcon) against stand-in texture
 *  classes shaped like the real obfuscated ones. Both are reflection/IO code that
 *  otherwise only ever runs on the render thread, where a mistake shows up as a
 *  blurry logo or a missing icon rather than an error.
 *
 *  The title screen's restack (layoutTitle -> calibrateWidgets -> restackTitle) is
 *  driven here too, over widget classes shaped like the real ones: it identifies
 *  x/y/width/height by value because widget geometry is absent from mappings.json,
 *  and a wrong guess would move a real menu's buttons off the screen. */
public class HubSize {
    static int failures = 0;
    static File dir;
    static Method needRegister, smoothIcon, layoutTitle, titleFrame, titleNeedRegister;

    public static void main(String[] args) throws Exception {
        dir = new File(System.getProperty("java.io.tmpdir"), "tghub_icons");
        deleteDir(dir);
        dir.mkdirs();
        System.setProperty("trapgaint.icons.dir", dir.getPath());
        needRegister = TrapGaintClientAgent.class.getMethod("iconsNeedRegister",
            Object.class, int.class, int.class);
        smoothIcon = TrapGaintClientAgent.class.getMethod("smoothIcon", Object.class, int.class);
        layoutTitle = TrapGaintClientAgent.class.getDeclaredMethod("layoutTitle",
            Object.class, int.class, int.class);
        layoutTitle.setAccessible(true);
        titleFrame = TrapGaintClientAgent.class.getMethod("titleFrame",
            Object.class, int.class, int.class);
        titleNeedRegister = TrapGaintClientAgent.class.getMethod("titleIconNeedRegister");

        sizing();
        filtering();
        restacking();
        titleLogo();

        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILURE(S)");
        deleteDir(dir);
        if (failures != 0) System.exit(1);
    }

    // ---------------------------------------------------------------- sizing ----

    static void sizing() throws Exception {
        // Unknown framebuffer (no window yet, or a runtime that hides it): register
        // once and then stop asking, or the hub would re-upload every frame.
        reset();
        seedIcons();
        GLFW.window = 0L;
        check("no window: first hub frame registers", need(854, 1));
        check("no window: logo left at its default size", width() == 280);
        check("no window: second frame does not re-register", !need(854, 1));

        // Scaled path: 70 virtual units of a 960-wide space on a 2508px framebuffer.
        reset();
        seedIcons();
        GLFW.window = 1L;
        GLFW.fbWidth = 2508;
        check("scaled path registers", need(1254, 1));
        check("scaled path sizes the logo to 182px (70*2508/960)", width() == 182);
        check("scaled path refits from the 1024px source", isRed(mid()));
        check("no drift, no second registration", !need(1254, 1));

        // A drift under an eighth is left alone, so dragging a window edge cannot
        // thrash the texture upload.
        check("a 5% drift is ignored", !need(1254 * 92 / 100, 1));
        check("logo still 182px", width() == 182);

        // Resize: 2508 -> 1280 physical pixels is far enough to re-cut and re-upload.
        GLFW.fbWidth = 1280;
        check("resize re-registers", need(640, 1));
        check("resize sizes the logo to 93px", width() == 93);
        check("resize settles", !need(640, 1));

        // Fallback path (no scale block): the menu is drawn in raw GUI pixels, so the
        // logo's physical size follows guiWidth instead of 960.
        GLFW.fbWidth = 2508;
        check("fallback path re-registers", need(627, 0));
        check("fallback path sizes the logo to 280px (70*2508/627)", width() == 280);

        // Clamps: the 1024px refit source caps the top end, and a floor keeps the
        // logo from being cut smaller than it can be drawn.
        GLFW.fbWidth = 40000;
        check("huge framebuffer clamps to the source's 1024px", need(1254, 1) && width() == 1024);
        GLFW.fbWidth = 200;
        check("tiny framebuffer clamps to 64px", need(1254, 1) && width() == 64);

        // With the 1024px source gone, refits fall back to the original PNG.
        new File(dir, "menu-dragon-src.png").delete();
        GLFW.fbWidth = 2508;
        check("refit without the source falls back to new-dragon.png",
            need(1254, 1) && width() == 182 && isBlue(mid()));

        // Nothing to refit from at all: keep the icons rather than lose them.
        reset();
        deleteDir(dir);
        dir.mkdirs();
        check("no source files: still registers once", need(1254, 1));
        check("no source files: does not re-register", !need(1254, 1));
    }

    static boolean need(int guiWidth, int scaleFlag) throws Exception {
        return ((Boolean) needRegister.invoke(null, null, Integer.valueOf(guiWidth),
            Integer.valueOf(scaleFlag))).booleanValue();
    }

    /** Reads menu-dragon.png's width the way the agent does, from the IHDR header. */
    static int width() throws Exception {
        return pngWidth("menu-dragon.png");
    }

    static int pngWidth(String name) throws Exception {
        Method m = TrapGaintClientAgent.class.getDeclaredMethod("pngWidth", File.class);
        m.setAccessible(true);
        return ((Integer) m.invoke(null, new File(dir, name))).intValue();
    }

    static int mid() throws Exception {
        return mid("menu-dragon.png");
    }

    static int mid(String name) throws Exception {
        BufferedImage img = javax.imageio.ImageIO.read(new File(dir, name));
        return img.getRGB(img.getWidth() / 2, img.getHeight() / 2);
    }

    static boolean isRed(int rgb) {
        return (rgb >> 16 & 0xFF) > 200 && (rgb & 0xFF) < 60;
    }

    static boolean isBlue(int rgb) {
        return (rgb & 0xFF) > 200 && (rgb >> 16 & 0xFF) < 60;
    }

    /** A registered logo plus the two sources premain leaves behind, each a different
     *  colour so the refit's choice of source is visible in the output. */
    static void seedIcons() throws Exception {
        deleteDir(dir);
        dir.mkdirs();
        png("menu-dragon.png", 280, Color.GREEN);
        png("menu-dragon-src.png", 1024, Color.RED);
        png("new-dragon.png", 512, Color.BLUE);
    }

    static void png(String name, int px, Color c) throws Exception {
        BufferedImage img = new BufferedImage(px, px, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, px, px);
        g.dispose();
        javax.imageio.ImageIO.write(img, "png", new File(dir, name));
    }

    // ------------------------------------------------------------- filtering ----

    static void filtering() throws Exception {
        // Deobfuscated build: the name matches outright.
        reset();
        Named named = new Named();
        smoothIcon.invoke(null, named, Integer.valueOf(6));
        check("setFilter by name -> (blur, no mipmap)", named.calls.equals(list("true,false")));

        // Obfuscated build: one (ZZ)V method on the whole texture hierarchy.
        reset();
        Obf obf = new Obf();
        smoothIcon.invoke(null, obf, Integer.valueOf(6));
        check("single (ZZ)V shape match is used", obf.calls.equals(list("true,false")));

        // The logo is re-registered on every resize, and each new texture object needs
        // the filter applied again.
        Obf again = new Obf();
        smoothIcon.invoke(null, again, Integer.valueOf(6));
        check("a re-registered texture is filtered again", again.calls.equals(list("true,false")));

        // Two candidates and no name to break the tie: do not guess.
        reset();
        Ambiguous amb = new Ambiguous();
        smoothIcon.invoke(null, amb, Integer.valueOf(6));
        check("ambiguous shape is skipped", amb.calls.isEmpty());

        // Two candidates but one is named: prefer the name (OptiFine adds overloads).
        reset();
        NamedPlusExtra both = new NamedPlusExtra();
        smoothIcon.invoke(null, both, Integer.valueOf(6));
        check("name wins over a shape collision", both.calls.equals(list("setFilter:true,false")));

        // 1.21.6+: filtering moved to the sampler, no per-texture setter left.
        reset();
        None none = new None();
        smoothIcon.invoke(null, none, Integer.valueOf(6));
        check("no candidate is a silent no-op", none.calls.isEmpty());

        // Only the hub logo (index 6) is filtered; the HUD icons stay nearest.
        reset();
        Named other = new Named();
        smoothIcon.invoke(null, other, Integer.valueOf(2));
        check("other icons are untouched", other.calls.isEmpty());

        reset();
        smoothIcon.invoke(null, null, Integer.valueOf(6));
        check("a null texture is survivable", true);

        // A texture whose setter throws must not be retried every registration.
        reset();
        Throwing bad = new Throwing();
        smoothIcon.invoke(null, bad, Integer.valueOf(6));
        smoothIcon.invoke(null, bad, Integer.valueOf(6));
        check("a throwing setter is tried once", bad.calls.size() == 1);
    }

    public static class Named {
        public final List<String> calls = new ArrayList<String>();
        public void setFilter(boolean blur, boolean mipmap) { calls.add(blur + "," + mipmap); }
    }

    public static class Obf {
        public final List<String> calls = new ArrayList<String>();
        public void a(boolean blur, boolean mipmap) { calls.add(blur + "," + mipmap); }
    }

    public static class Ambiguous {
        public final List<String> calls = new ArrayList<String>();
        public void a(boolean x, boolean y) { calls.add("a:" + x + "," + y); }
        public void b(boolean x, boolean y) { calls.add("b:" + x + "," + y); }
    }

    public static class NamedPlusExtra {
        public final List<String> calls = new ArrayList<String>();
        public void a(boolean x, boolean y) { calls.add("a:" + x + "," + y); }
        public void setFilter(boolean x, boolean y) { calls.add("setFilter:" + x + "," + y); }
    }

    public static class None {
        public final List<String> calls = new ArrayList<String>();
        public void setFilter(int min, int mag) { calls.add("int:" + min + "," + mag); }
        public boolean setFilter(boolean x, boolean y) { calls.add("nonvoid"); return x; }
        public static void setFilter(boolean x) { }
    }

    public static class Throwing {
        public final List<String> calls = new ArrayList<String>();
        public void setFilter(boolean x, boolean y) {
            calls.add("throw");
            throw new UnsupportedOperationException("gl context lost");
        }
    }

    // ------------------------------------------------------------- restacking ----

    static void restacking() throws Exception {
        // Obfuscated widgets in vanilla's own 640x360 layout: the pair that shares the
        // bottom line becomes two more full-width rows continuing the stack, and the
        // icon buttons that were on that line move out to flank the first of them.
        resetTitle();
        List<Object> ws = stack(ObfWidget.class, ObfIcon.class, 640, 360);
        FakeTitleScreen ts = screen(ws);
        check("obf geometry calibrates and reports the stack top", layout(ts, 640, 360) == 138);
        check("the geometry fields were found by value", geoNames().equals("c/a/b/f"));
        check("the main stack stays where vanilla put it",
            at(ws.get(0), 220, 138, 200, 20) && at(ws.get(1), 220, 162, 200, 20)
            && at(ws.get(2), 220, 186, 200, 20));
        check("Options... becomes a full-width row", at(ws.get(3), 220, 210, 200, 20));
        check("Quit Game becomes the row below it", at(ws.get(4), 220, 234, 200, 20));
        check("the icon buttons flank the first new row",
            at(ws.get(5), 196, 210, 20, 20) && at(ws.get(6), 424, 210, 20, 20));
        check("a second frame is answered from the cache", layout(ts, 640, 360) == 138);
        check("and moves nothing twice", at(ws.get(3), 220, 210, 200, 20));

        // A screen too short for the taller stack gives back part of the top margin
        // rather than pushing its last row off the bottom edge.
        check("a short screen slides the stack up", layout(ts, 640, 250) == 132);
        check("the old rows move up by the slide",
            at(ws.get(0), 220, 132, 200, 20) && at(ws.get(2), 220, 180, 200, 20));
        check("the new rows end just inside the bottom edge",
            at(ws.get(3), 220, 204, 200, 20) && at(ws.get(4), 220, 228, 200, 20));
        check("the icons follow the row they flank",
            at(ws.get(5), 196, 204, 20, 20) && at(ws.get(6), 424, 204, 20, 20));

        // Something outside put the buttons back - vanilla's own layout on a resize, or
        // a mod re-placing them every frame. The next restack has to measure a fresh
        // basis, or it would stack on top of its own output.
        List<Object> fresh = stack(ObfWidget.class, ObfIcon.class, 640, 360);
        for (int i = 0; i < ws.size(); i++) {
            int[] g = ((Geo) fresh.get(i)).get();
            ((Geo) ws.get(i)).set(g[0], g[1], g[2], g[3]);
        }
        check("a re-placed screen is measured again", layout(ts, 640, 360) == 138);
        check("and lands in the same place, not below itself",
            at(ws.get(3), 220, 210, 200, 20) && at(ws.get(4), 220, 234, 200, 20));

        // The real 1.21.11 widget, field for field. This is the shape that shipped
        // broken: with x and width swapped, only one widget holds the widest value, so
        // "centred", "one shared height" and "distinct rows" all applied to a single
        // widget and passed for free - which let the tab-order group qualify as y as
        // well, two quadruples fit, and the title screen was left alone. Demanding two
        // full-width rows is what tells the width field from the x field.
        resetTitle();
        List<Object> real = stack(RealWidget.class, RealIcon.class, 640, 360);
        check("the real 1.21.11 widget calibrates", layout(screen(real), 640, 360) == 138);
        check("and picks the real geometry, not the swap", geoNames().equals("a/b/g/h"));
        check("so 1.21.11 restacks", at(real.get(3), 220, 210, 200, 20)
            && at(real.get(4), 220, 234, 200, 20)
            && at(real.get(5), 196, 210, 20, 20));

        // The same widgets at the GUI width the report came from. Here the swap does not
        // merely pass vacuously, it passes convincingly: the widest "row" by the x field
        // is the right-hand icon at sw-40, whose width field reads 20 - exactly
        // (sw - 248)/2 - so the centring check agrees, and the tab-order group of zeroes
        // then fits for y as well. Three quadruples fit, and an ambiguous fit is refused,
        // which is how the title screen came out untouched with the logo on top of it.
        resetTitle();
        List<Object> narrow = stack(RealWidget.class, RealIcon.class, 288, 360);
        check("the layout the report came from calibrates",
            layout(screen(narrow), 288, 360) == 138);
        check("and still picks the real geometry", geoNames().equals("a/b/g/h"));
        check("so those buttons restack too", at(narrow.get(3), 44, 210, 200, 20)
            && at(narrow.get(4), 44, 234, 200, 20));

        // Deobfuscated build: two fields hold the width on every widget, so no value
        // search could tell the quadruples apart - but the names say outright.
        resetTitle();
        List<Object> named = stack(NamedWidget.class, NamedWidget.class, 640, 360);
        check("named fields settle an ambiguous fit",
            layout(screen(named), 640, 360) == 138);
        check("the names were used, not the search", geoNames().equals("x/y/width/height"));
        check("a named screen restacks", at(named.get(3), 220, 210, 200, 20)
            && at(named.get(5), 196, 210, 20, 20));

        // The same shape with nothing but obfuscated names: two quadruples fit and
        // guessing between them could move the buttons anywhere, so the screen is left
        // exactly as vanilla drew it.
        resetTitle();
        List<Object> amb = stack(AmbiguousWidget.class, AmbiguousWidget.class, 640, 360);
        check("an ambiguous fit is refused", layout(screen(amb), 640, 360) == -1);
        check("an ambiguous screen is untouched", at(amb.get(3), 220, 222, 98, 20));

        // Only fields every widget shares are candidates. The icon subclass's own ints
        // would pass the field cap and take the whole screen down with them, and
        // calibration starts from the first widget in the list - an icon here.
        resetTitle();
        List<Object> mixed = stack(ObfWidget.class, ObfIcon.class, 640, 360);
        mixed.add(0, mixed.remove(5));
        check("a subclass's own fields are not candidates",
            layout(screen(mixed), 640, 360) == 138);
        check("that screen still restacked", at(mixed.get(4), 220, 210, 200, 20)
            && at(mixed.get(0), 196, 210, 20, 20));

        // Every widget an icon: now those ints are shared, and there are too many of
        // them to guess from at all.
        resetTitle();
        List<Object> fat = stack(ObfIcon.class, ObfIcon.class, 640, 360);
        check("too many shared int fields is refused", layout(screen(fat), 640, 360) == -1);
        check("that screen is untouched", at(fat.get(3), 220, 222, 98, 20));

        // Widgets with no common superclass share no fields at all.
        resetTitle();
        List<Object> odd = stack(ObfWidget.class, NamedWidget.class, 640, 360);
        check("widgets with nothing in common are refused",
            layout(screen(odd), 640, 360) == -1);

        // A third icon has nowhere to flank, so all of them go down the right edge and
        // out of the stack's way.
        resetTitle();
        List<Object> three = stack(ObfWidget.class, ObfIcon.class, 640, 360);
        three.add(mk(ObfIcon.class, 452, 222, 20, 20));
        check("three icons still restack the pair", layout(screen(three), 640, 360) == 138);
        check("the icons go down the right edge",
            at(three.get(5), 618, 2, 20, 20) && at(three.get(6), 618, 24, 20, 20)
            && at(three.get(7), 618, 46, 20, 20));

        // Nothing paired on one line: not a layout we recognise, so it is left alone -
        // but the logo still gets told where the buttons start.
        resetTitle();
        List<Object> rows = new ArrayList<Object>();
        rows.add(mk(ObfWidget.class, 220, 138, 200, 20));
        rows.add(mk(ObfWidget.class, 220, 162, 200, 20));
        rows.add(mk(ObfWidget.class, 220, 186, 200, 20));
        check("a stack with no pair reports its top", layout(screen(rows), 640, 360) == 138);
        check("and is not moved", at(rows.get(2), 220, 186, 200, 20));

        // Two widgets is a screen still building itself, not a menu.
        resetTitle();
        List<Object> two = new ArrayList<Object>();
        two.add(mk(ObfWidget.class, 220, 138, 200, 20));
        two.add(mk(ObfWidget.class, 220, 162, 200, 20));
        check("a half-built screen is skipped", layout(screen(two), 640, 360) == -1);

        // children and narratables hold the same widgets on the real screen; counting one
        // twice would place the same button in two different rows.
        resetTitle();
        List<Object> dup = stack(ObfWidget.class, ObfIcon.class, 640, 360);
        FakeTitleScreen both = screen(dup);
        both.narratables.addAll(dup);
        check("widgets listed twice are counted once", layout(both, 640, 360) == 138);
        check("the pair still became exactly two rows",
            at(dup.get(3), 220, 210, 200, 20) && at(dup.get(4), 220, 234, 200, 20));
    }

    // ------------------------------------------------------------- title logo ----

    static void titleLogo() throws Exception {
        // A real frame: the logo fills the room the restack left above the stack, cut to
        // the pixels it actually covers at this framebuffer size.
        resetTitle();
        reset();
        seedIcons();
        GLFW.window = 1L;
        GLFW.fbWidth = 1920;
        FakeTitleScreen ts = screen(stack(ObfWidget.class, ObfIcon.class, 640, 360));
        check("the logo takes the room above the stack", frame(ts, 640, 360) == 126);
        check("centred, and inside that room",
            TrapGaintClientAgent.titleLogoX() == 257 && TrapGaintClientAgent.titleLogoY() == 6);
        check("cut at the pixels it covers (126*1920/640)", pngWidth("title-dragon.png") == 378);
        check("cut from the 1024px source", isRed(mid("title-dragon.png")));
        check("the hub's own logo is untouched", pngWidth("menu-dragon.png") == 280);
        check("the cut arms one registration", needTitle());
        check("and only one", !needTitle());
        check("a second frame changes nothing", frame(ts, 640, 360) == 126 && !needTitle());

        // Window resize: same GUI size, fewer physical pixels per unit, so the cut has
        // to follow and the texture has to be uploaded again.
        GLFW.fbWidth = 1280;
        check("a resize keeps the layout", frame(ts, 640, 360) == 126);
        check("and re-cuts the logo (126*1280/640)", pngWidth("title-dragon.png") == 252);
        check("re-arming the registration", needTitle());

        // The hook is on the base Screen, so the pause menu and every inventory reach it
        // too, and have to come out untouched.
        resetTitle();
        check("another screen gets no logo", frame(new FakeInventory(), 640, 360) == 0);

        // A blit that cannot work on this build costs the logo, never the buttons.
        resetTitle();
        List<Object> ws = stack(ObfWidget.class, ObfIcon.class, 640, 360);
        TrapGaintClientAgent.titleDrawFailed(new RuntimeException("no blit here"));
        check("a dead draw hands back no logo", frame(screen(ws), 640, 360) == 0);
        check("but the buttons are restacked anyway",
            at(ws.get(3), 220, 210, 200, 20) && at(ws.get(6), 424, 210, 20, 20));

        // A stack that starts near the top has no headroom to draw in. Same rule: the
        // buttons are still stacked, there is just nothing above them.
        resetTitle();
        List<Object> tight = new ArrayList<Object>();
        tight.add(mk(ObfWidget.class, 220, 8, 200, 20));
        tight.add(mk(ObfWidget.class, 220, 32, 200, 20));
        tight.add(mk(ObfWidget.class, 220, 56, 98, 20));
        tight.add(mk(ObfWidget.class, 322, 56, 98, 20));
        check("no headroom means no logo", frame(screen(tight), 640, 360) == 0);
        check("the pair is stacked all the same", at(tight.get(2), 220, 56, 200, 20)
            && at(tight.get(3), 220, 80, 200, 20));

        // Clamps: a third of the screen's width at most, and never past the size the
        // logo can be drawn at.
        resetTitle();
        check("a narrow screen caps the logo at a third of it",
            frame(screen(stack(ObfWidget.class, ObfIcon.class, 300, 600)), 300, 600) == 100);
        resetTitle();
        check("a tall screen caps it at 128 units",
            frame(screen(stack(ObfWidget.class, ObfIcon.class, 1600, 1000)), 1600, 1000) == 128);
    }

    // ------------------------------------------------------------ fake widgets ----

    /** The four numbers the agent has to find by value, exposed for the assertions. */
    public interface Geo {
        void set(int x, int y, int w, int h);
        int[] get();
    }

    /** A widget on a deobfuscated build: the geometry under its own names, plus a field
     *  that happens to hold the width on every widget, so only the names can break the
     *  tie the value search would find ambiguous. */
    public static class NamedWidget implements Geo {
        public int x, y, width, height, packedFgColor;
        public void set(int x, int y, int w, int h) {
            this.x = x; this.y = y; this.width = w; this.height = h; this.packedFgColor = w;
        }
        public int[] get() { return new int[] {x, y, width, height}; }
    }

    /** The same widget obfuscated: geometry out of declaration order and mixed in with
     *  ints that are not geometry at all - a packed colour far wider than any screen,
     *  and a tab-order group that is zero on every widget. */
    public static class ObfWidget implements Geo {
        public int f;                    // height
        public int a;                    // y
        public int e = 0xF0F0F0;         // a packed colour
        public int c;                    // x
        public int b;                    // width
        public int d;                    // tab-order group, always 0
        public void set(int x, int y, int w, int h) { c = x; a = y; b = w; f = h; }
        public int[] get() { return new int[] {c, a, b, f}; }
    }

    /** An icon button: the sprite/hover/tooltip ints the real ImageButton adds, on the
     *  subclass only. Counting them as candidates would pass the field cap. */
    public static class ObfIcon extends ObfWidget {
        public int s0, s1, s2, s3, s4, s5, s6, s7, s8, s9;
    }

    /** Obfuscated, and with two fields holding the width on every widget: two quadruples
     *  fit and nothing can tell them apart. */
    public static class AmbiguousWidget implements Geo {
        public int a, b, c, d, e;
        public void set(int x, int y, int w, int h) { a = x; b = y; c = w; d = w; e = h; }
        public int[] get() { return new int[] {a, b, c, e}; }
    }

    /** 1.21.11's AbstractWidget (gjc) exactly: five ints, in its declaration order,
     *  named as it names them. 26.1.2 ships the same five under real names. */
    public static class RealWidget implements Geo {
        public int g;   // width
        public int h;   // height
        public int a;   // x
        public int b;   // y
        public int c;   // tab-order group, 0 on every title widget
        public void set(int x, int y, int w, int ht) { a = x; b = y; g = w; h = ht; }
        public int[] get() { return new int[] {a, b, g, h}; }
    }

    /** The real ImageButton on top of it: sprite ints the base class does not have. */
    public static class RealIcon extends RealWidget {
        public int i, j, k, l, m;
    }

    /** A narration entry, which shares the widget lists and carries one int. */
    public static class Narration {
        public int order = 3;
    }

    /** Enough of the title screen to be scanned the way the agent scans one: the widget
     *  lists the real Screen keeps, holding the narration entries that share them. */
    public static class FakeTitleScreen {
        public final List<Object> children = new ArrayList<Object>();
        public final List<Object> narratables = new ArrayList<Object>();
    }

    /** Any other screen the same hook runs for. */
    public static class FakeInventory {
        public final List<Object> children = new ArrayList<Object>();
    }

    /** Vanilla's own title-screen geometry at sw x sh, in the order the screen's lists
     *  hold it: three full-width rows, then Options... and Quit Game sharing one line
     *  between two 20x20 icon buttons. */
    static List<Object> stack(Class<?> row, Class<?> icon, int sw, int sh) throws Exception {
        int j = sh / 4 + 48, x = sw / 2 - 100, pair = j + 72 + 12;
        List<Object> l = new ArrayList<Object>();
        l.add(mk(row, x, j, 200, 20));
        l.add(mk(row, x, j + 24, 200, 20));
        l.add(mk(row, x, j + 48, 200, 20));
        l.add(mk(row, x, pair, 98, 20));
        l.add(mk(row, sw / 2 + 2, pair, 98, 20));
        l.add(mk(icon, x - 24, pair, 20, 20));
        l.add(mk(icon, sw / 2 + 104, pair, 20, 20));
        return l;
    }

    static Object mk(Class<?> c, int x, int y, int w, int h) throws Exception {
        Object o = c.getDeclaredConstructor().newInstance();
        ((Geo) o).set(x, y, w, h);
        return o;
    }

    /** A title screen holding those widgets, plus the things that share the real lists
     *  and are not widgets: a narration entry, a string, a boxed int, a null. */
    static FakeTitleScreen screen(List<Object> widgets) {
        FakeTitleScreen s = new FakeTitleScreen();
        s.children.addAll(widgets);
        s.narratables.add(new Narration());
        s.narratables.add("narration");
        s.narratables.add(Integer.valueOf(7));
        s.narratables.add(null);
        return s;
    }

    static boolean at(Object widget, int x, int y, int w, int h) {
        int[] g = ((Geo) widget).get();
        return g[0] == x && g[1] == y && g[2] == w && g[3] == h;
    }

    static int layout(Object screen, int sw, int sh) throws Exception {
        return ((Integer) layoutTitle.invoke(null, screen, Integer.valueOf(sw),
            Integer.valueOf(sh))).intValue();
    }

    static int frame(Object screen, int sw, int sh) throws Exception {
        return ((Integer) titleFrame.invoke(null, screen, Integer.valueOf(sw),
            Integer.valueOf(sh))).intValue();
    }

    static boolean needTitle() throws Exception {
        return ((Boolean) titleNeedRegister.invoke(null)).booleanValue();
    }

    /** The four fields calibration settled on, as x/y/width/height. */
    static String geoNames() throws Exception {
        return fieldName("wgX") + "/" + fieldName("wgY") + "/" + fieldName("wgW")
            + "/" + fieldName("wgH");
    }

    static String fieldName(String staticField) throws Exception {
        Field f = TrapGaintClientAgent.class.getDeclaredField(staticField);
        f.setAccessible(true);
        Object held = f.get(null);
        return held == null ? "none" : ((Field) held).getName();
    }

    // ---------------------------------------------------------------- plumbing --

    /** Clears the per-session caches so each scenario starts like a fresh launch. */
    static void reset() throws Exception {
        set("hubLogoPx", Integer.valueOf(0));
        set("mGlfwContext", null);
        set("mGlfwFramebuffer", null);
        set("mSetFilter", null);
        set("glfwSizeBroken", Boolean.FALSE);
        set("smoothBroken", Boolean.FALSE);
    }

    /** The same for the title screen: a fresh screen open, nothing calibrated, no cut. */
    static void resetTitle() throws Exception {
        set("titleLayoutBroken", Boolean.FALSE);
        set("titleBroken", Boolean.FALSE);
        set("titleDrawBroken", Boolean.FALSE);
        set("titleLogoPx", Integer.valueOf(0));
        set("titleLogoArmed", Boolean.FALSE);
        set("titleLogoX", Integer.valueOf(0));
        set("titleLogoY", Integer.valueOf(0));
        set("titleScreenRef", null);
        set("titleWidgets", null);
        set("titleWas", null);
        set("titleNow", null);
        set("titleSw", Integer.valueOf(-1));
        set("titleSh", Integer.valueOf(-1));
        set("titleTopY", Integer.valueOf(-1));
        set("titleYes", null);
        set("titleNo", null);
        set("wgX", null);
        set("wgY", null);
        set("wgW", null);
        set("wgH", null);
        set("wgOwner", null);
    }

    static void set(String name, Object value) throws Exception {
        Field f = TrapGaintClientAgent.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    static List<String> list(String one) {
        List<String> l = new ArrayList<String>();
        l.add(one);
        return l;
    }

    static void check(String what, boolean ok) {
        if (!ok) failures++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }

    static void deleteDir(File d) {
        File[] kids = d.listFiles();
        if (kids != null) for (File f : kids) f.delete();
        d.delete();
    }
}
