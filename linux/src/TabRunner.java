import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.List;
import java.net.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import javax.swing.*;

/** Proses tab: MicroEmulator jalan tersembunyi (tanpa jendela sendiri).
 *  Frame game raw lewat mmap frame.bin, input lewat socket localhost. */
public class TabRunner {
    static final int W = 450, H = 312;
    static File tabHome;
    static long inputOffset;
    static boolean scaled;
    static String sessionToken; static long parentPid = -1;
    static int myTab; static int activeTab = -1;
    static long lastCapture, lastSessionCheck, lastActiveRead, lastHash = Long.MIN_VALUE;
    static final BufferedImage[] bufs = new BufferedImage[2];
    static int flip; static volatile boolean dirty = true, listenerOn;
    static IntBuffer frameBuf; static int frameSeq; static double captureMs;
    static long lastHeartbeat; static volatile long edtAlive = System.currentTimeMillis();
    static final int HEADER = 2, PIXELS = W * H;

    public static void main(String[] args) throws Exception {
        final String jar = args[0];
        tabHome = new File(args[1]);
        try { myTab = Integer.parseInt(tabHome.getName().replace("tab", "")); } catch (Exception ignored) {}
        if (args.length > 2) sessionToken = args[2];
        if (args.length > 3) try { parentPid = Long.parseLong(args[3]); } catch (Exception ignored) {}
        new File(tabHome, "input.txt").delete();
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    Class<?> main = Class.forName("org.microemu.app.Main");
                    String cls = midletClass(jar);
                    String[] a = cls != null
                        ? new String[]{"--resizableDevice", String.valueOf(W), String.valueOf(H),
                                       "--appclasspath", jar, cls}
                        : new String[]{"--resizableDevice", String.valueOf(W), String.valueOf(H), jar};
                    main.getMethod("main", String[].class).invoke(null, (Object) a);
                } catch (Exception e) { e.printStackTrace(); }
            }
        });
        t.setDaemon(true); t.start();
        while (true) {
            Thread.sleep(4); // cek dirty frame; input lewat socket, tanpa polling file
            long now = System.currentTimeMillis();
            if (now - lastSessionCheck >= 1000) {
                lastSessionCheck = now;
                if (!sessionValid()) System.exit(0); // induk mati / sesi diganti
            }
            if (now - lastHeartbeat >= 5000) {
                lastHeartbeat = now;
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() { edtAlive = System.currentTimeMillis(); }
                });
                try { Files.write(new File(tabHome, "heartbeat.txt").toPath(),
                    String.valueOf(edtAlive).getBytes("UTF-8")); } catch (Exception ignored) {}
            }
            pollInputMmap();
            try { tick(now); } catch (Exception ignored) {}
        }
    }


    /** Sesi valid hanya bila proses induk MultiJ2ME masih hidup dan token
     *  sesi di folder tab masih token sesi ini. */
    static boolean sessionValid() {
        try {
            if (sessionToken != null) {
                File f = new File(tabHome, "session.id");
                if (!f.exists()) return false;
                String cur = new String(Files.readAllBytes(f.toPath()), "UTF-8").trim();
                if (!cur.equals(sessionToken)) return false;
            }
            if (parentPid > 0 && new File("/proc").exists()) {
                File cf = new File("/proc/" + parentPid + "/cmdline");
                if (!cf.exists()) return false;
                String cmd = new String(Files.readAllBytes(cf.toPath()), "UTF-8");
                if (!cmd.contains("MultiJ2ME")) return false;
            }
        } catch (Exception ignored) {}
        return true;
    }

    static String midletClass(String jar) {
        try {
            java.util.jar.JarFile jf = new java.util.jar.JarFile(jar);
            String v = jf.getManifest().getMainAttributes().getValue("MIDlet-1");
            jf.close();
            if (v != null) {
                String[] parts = v.split(",");
                String cls = parts[parts.length - 1].trim();
                if (!cls.isEmpty()) return cls;
            }
        } catch (Exception ignored) {}
        return null;
    }

    static Frame gameFrame() {
        for (Frame f : Frame.getFrames())
            if (f.isDisplayable() && f.getTitle() != null && f.getTitle().contains("MicroEmulator")) return f;
        for (Frame f : Frame.getFrames()) if (f.isDisplayable()) return f;
        return null;
    }

    static Component deviceComponent(Container c) {
        for (Component k : c.getComponents()) {
            if (k.getClass().getName().endsWith("SwingDeviceComponent")) return k;
            if (k instanceof Container) { Component r = deviceComponent((Container) k); if (r != null) return r; }
        }
        return null;
    }

    /** Area gambar game 450x312 penuh, lalu jendela emulator disembunyikan. */
    static void applyScale(final Frame f) throws Exception {
        Class<?> factory = Class.forName("org.microemu.device.DeviceFactory");
        Object device = factory.getMethod("getDevice").invoke(null);
        if (device == null) return;
        Object display = device.getClass().getMethod("getDeviceDisplay").invoke(device);
        Class<?> rect = Class.forName("org.microemu.device.impl.Rectangle");
        Object full = rect.getConstructor(int.class, int.class, int.class, int.class).newInstance(0, 0, W, H);
        for (String field : new String[]{"displayRectangle", "displayPaintable"}) {
            Field fld = display.getClass().getDeclaredField(field);
            fld.setAccessible(true); fld.set(display, full);
        }
        SwingUtilities.invokeAndWait(new Runnable() {
            public void run() {
                f.setSize(W + 16, H + 64);
                f.validate();
                Component dev = deviceComponent(f);
                if (dev != null) dev.setSize(W, H);
                f.setVisible(false); // game hanya tampil di jendela MultiJ2ME
            }
        });
        scaled = true;
    }

    /** Tab aktif (kontrol) di jendela utama, dibaca dari active.txt (cache 500ms). */
    static int activeTab(long now) {
        if (now - lastActiveRead < 500) return activeTab;
        lastActiveRead = now;
        try {
            File f = new File(tabHome.getParentFile(), "active.txt");
            activeTab = Integer.parseInt(new String(Files.readAllBytes(f.toPath()), "UTF-8").trim());
        } catch (Exception ignored) { activeTab = 0; }
        return activeTab;
    }

    /** Framebuffer raw mmap (frame.bin): header [seq,slot] + 2 slot piksel
     *  450x312. Tanpa JPEG/file/decode: tab menulis piksel, jendela utama
     *  membaca langsung dari page cache. Slot bergantian anti sobek. */
    static IntBuffer frameBuffer() throws Exception {
        if (frameBuf != null) return frameBuf;
        File f = new File(tabHome, "frame.bin");
        RandomAccessFile raf = new RandomAccessFile(f, "rw");
        raf.setLength((HEADER + PIXELS * 2) * 4L);
        MappedByteBuffer mb = raf.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, raf.length());
        mb.order(ByteOrder.nativeOrder());
        frameBuf = mb.asIntBuffer();
        return frameBuf;
    }

    /** Daftarkan listener repaint game: frame hanya ditangkap saat game
     *  benar-benar menggambar ulang, bukan timer buta. */
    static void hookRepaint(Frame f) {
        if (listenerOn) return;
        try {
            Component dev = deviceComponent(f);
            Component disp = dev instanceof Container ? displayComponent((Container) dev) : null;
            if (disp == null) return;
            Class<?> li = Class.forName("org.microemu.app.ui.DisplayRepaintListener");
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(TabRunner.class.getClassLoader(),
                new Class<?>[]{li}, new InvocationHandler() {
                    public Object invoke(Object p, Method m, Object[] a) { dirty = true; return null; }
                });
            disp.getClass().getMethod("addDisplayRepaintListener", li).invoke(disp, proxy);
            listenerOn = true;
        } catch (Exception ignored) {}
    }

    static void capture(Frame f) throws Exception {
        long t0 = System.nanoTime();
        final Component dev = deviceComponent(f);
        if (dev == null) return;
        flip ^= 1;
        if (bufs[flip] == null) bufs[flip] = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        final BufferedImage target = bufs[flip];
        SwingUtilities.invokeAndWait(new Runnable() {
            public void run() {
                if (dev.getWidth() != W || dev.getHeight() != H) dev.setSize(W, H);
                Graphics2D g = target.createGraphics();
                dev.paint(g); g.dispose();
            }
        });
        int[] px = ((java.awt.image.DataBufferInt) target.getRaster().getDataBuffer()).getData();
        long hash = 1469598103934665603L;
        for (int i = 0; i < PIXELS; i += 37) { hash ^= px[i]; hash *= 1099511628211L; }
        dirty = false;
        if (hash == lastHash) return; // frame sama: tidak ada yang ditulis
        lastHash = hash;
        IntBuffer fb = frameBuffer();
        int slot = frameSeq & 1;
        fb.position(HEADER + slot * PIXELS);
        fb.put(px, 0, PIXELS);
        frameSeq++;
        fb.put(1, slot);
        fb.put(0, frameSeq); // seq terakhir: pembaca hanya melihat frame utuh
        double ms = (System.nanoTime() - t0) / 1e6;
        captureMs = captureMs == 0 ? ms : captureMs * 0.8 + ms * 0.2;
    }

    /** Input mmap ring (input.bin) dari jendela utama: header [writePos],
     *  buffer melingkar 64KB. Tanpa socket/file polling disk. */
    static ByteBuffer inputBuf; static int inputReadPos; static String inputPartial = "";
    static void pollInputMmap() {
        try {
            if (inputBuf == null) {
                File f = new File(tabHome, "input.bin");
                if (!f.exists() || f.length() < 65552) return;
                RandomAccessFile raf = new RandomAccessFile(f, "r");
                MappedByteBuffer mb = raf.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, raf.length());
                mb.order(ByteOrder.nativeOrder());
                inputBuf = mb;
            }
            int wp = inputBuf.getInt(0);
            if (wp == inputReadPos) return;
            StringBuilder sb = new StringBuilder(inputPartial);
            while (inputReadPos != wp) {
                sb.append((char) inputBuf.get(16 + (inputReadPos & 65535)));
                inputReadPos++;
            }
            String data = sb.toString();
            int idx;
            while ((idx = data.indexOf('\n')) >= 0) {
                final String line = data.substring(0, idx).trim();
                data = data.substring(idx + 1);
                if (line.isEmpty()) continue;
                // Jeda press->release di thread terpisah agar urutan terjaga.
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        try {
                            if (line.startsWith("M 502") || line.startsWith("M 500")
                                    || line.startsWith("K 402")) Thread.sleep(120);
                        } catch (Exception ignored) {}
                        dispatchInput(line);
                    }
                });
                t.setDaemon(true); t.start();
            }
            inputPartial = data;
        } catch (Exception ignored) { inputBuf = null; }
    }

    static void dispatchInput(final String line) {
        SwingUtilities.invokeLater(new Runnable() {
            public void run() {
                Frame f = gameFrame(); if (f == null) return;
                Component dev = deviceComponent(f); if (dev == null) return;
                if (dev.getWidth() != W || dev.getHeight() != H) dev.setSize(W, H);
                long now = System.currentTimeMillis();
                try {
                    String[] p = line.trim().split("\\s+");
                    if (p.length < 3) return;
                    if (p[0].equals("K")) {
                        int type = Integer.parseInt(p[1]);
                        int code = Integer.parseInt(p[2]);
                        char ch = p.length > 3 ? (char) Integer.parseInt(p[3]) : KeyEvent.CHAR_UNDEFINED;
                        int mods = p.length > 4 ? Integer.parseInt(p[4]) : 0;
                        if (!handleTextKey(dev, type, code, ch, mods)) {
                            // Di luar editor teks WASD = panah (jalan); tahan =
                            // keyPressed berulang dari OS, lepas = keyReleased.
                            // Di editor teks handleTextKey sudah menangani WASD
                            // sebagai huruf, jadi tidak sampai sini.
                            int mapped = mapWasd(type, code, ch, mods);
                            if (mapped == -2) return; // keyTyped WASD: abaikan
                            if (mapped > 0) {
                                if (Boolean.getBoolean("multij2me.debug"))
                                    System.err.println("WASD type=" + type + " code=" + code + " -> arrow=" + mapped);
                                code = mapped; ch = KeyEvent.CHAR_UNDEFINED;
                            }
                            dev.dispatchEvent(new KeyEvent(dev, type, now, mods, code, ch));
                        }
                    } else if (p[0].equals("M")) {
                        int type = Integer.parseInt(p[1]);
                        int x = (int) (Double.parseDouble(p[2]) * W);
                        int y = (int) (Double.parseDouble(p[3]) * H);
                        int btn = p.length > 4 ? Integer.parseInt(p[4]) : 1;
                        int clicks = p.length > 5 ? Integer.parseInt(p[5]) : 1;
                        int mask = btn == 3 ? InputEvent.BUTTON3_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK;
                        Component target = displayComponent((Container) dev);
                        if (target == null) target = dev;
                        Point off = SwingUtilities.convertPoint(dev, x, y, target);
                        target.dispatchEvent(new MouseEvent(target, type, now, mask, off.x, off.y, clicks, false, btn));
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    /** WASD -> tombol panah. Return kode panah, -2 untuk keyTyped WASD
     *  (diabaikan agar tidak dobel), 0 bila bukan WASD. Ctrl/Alt/Meta+WASD
     *  tidak dipetakan. */
    static int mapWasd(int type, int code, char ch, int mods) {
        if ((mods & (InputEvent.CTRL_DOWN_MASK | InputEvent.ALT_DOWN_MASK
                | InputEvent.META_DOWN_MASK)) != 0) return 0;
        if (type == KeyEvent.KEY_TYPED) {
            char c = Character.toLowerCase(ch);
            return (c == 'w' || c == 'a' || c == 's' || c == 'd') ? -2 : 0;
        }
        switch (code) {
            case KeyEvent.VK_W: return KeyEvent.VK_UP;
            case KeyEvent.VK_A: return KeyEvent.VK_LEFT;
            case KeyEvent.VK_S: return KeyEvent.VK_DOWN;
            case KeyEvent.VK_D: return KeyEvent.VK_RIGHT;
            default: return 0;
        }
    }

    /** Editor teks game (login dll): huruf/angka/backspace langsung ke teks.
     *  Lewat pemetaan keypad MicroEmulator angka masuk mode multi-tap dan
     *  ketikan berikutnya macet, jadi jalur itu dilewati saat editor aktif.
     *  Return true bila tombol sudah ditangani di sini. */
    static boolean handleTextKey(Component dev, int type, int code, char ch, int mods) {
        try {
            Class<?> factory = Class.forName("org.microemu.device.DeviceFactory");
            Object device = factory.getMethod("getDevice").invoke(null);
            if (device == null) return false;
            Object input = device.getClass().getMethod("getInputMethod").invoke(device);
            Field lf = null;
            for (Class<?> c = input.getClass(); c != null && lf == null; c = c.getSuperclass()) {
                try { lf = c.getDeclaredField("inputMethodListener"); } catch (NoSuchFieldException ignored) {}
            }
            if (lf == null) return false;
            lf.setAccessible(true);
            Object listener = lf.get(input);
            if (listener == null) return false; // bukan editor teks: jalur biasa
            boolean ctrl = (mods & InputEvent.CTRL_DOWN_MASK) != 0;
            if (code == KeyEvent.VK_BACK_SPACE || code == KeyEvent.VK_DELETE) {
                if (type == KeyEvent.KEY_PRESSED) deleteText(listener, code == KeyEvent.VK_DELETE);
                return true;
            }
            if (!ctrl && ch >= 32 && ch != 127 && ch != KeyEvent.CHAR_UNDEFINED) {
                if (type == KeyEvent.KEY_PRESSED)
                    input.getClass().getMethod("clipboardPaste", String.class)
                        .invoke(input, String.valueOf(ch));
                return true;
            }
            if (code == KeyEvent.VK_ENTER) {
                // Enter = tombol OK (softkey tengah) di editor teks.
                if (type == KeyEvent.KEY_PRESSED) clickSoftButton(dev, device);
                return true;
            }
            return false; // panah/softkey tetap jalur biasa
        } catch (Exception e) { e.printStackTrace(); return false; }
    }

    static void clickSoftButton(Component dev, Object device) throws Exception {
        java.util.Vector<?> soft = (java.util.Vector<?>)
            device.getClass().getMethod("getSoftButtons").invoke(device);
        if (soft == null || soft.isEmpty()) return;
        // Tombol OK = softkey lebar paling kanan (Cancel di kiri).
        Object btn = null; int bestX = -1;
        for (Object b : soft) {
            Object r = b.getClass().getMethod("getPaintable").invoke(b);
            int w = r.getClass().getField("width").getInt(r);
            int x = r.getClass().getField("x").getInt(r);
            if (w > 20 && x > bestX) { bestX = x; btn = b; }
        }
        if (btn == null) btn = soft.get(soft.size() - 1);
        Object rect = btn.getClass().getMethod("getPaintable").invoke(btn);
        Class<?> rc = rect.getClass();
        int x = rc.getField("x").getInt(rect) + rc.getField("width").getInt(rect) / 2;
        int y = rc.getField("y").getInt(rect) + rc.getField("height").getInt(rect) / 2;
        Component target = dev instanceof Container ? displayComponent((Container) dev) : null;
        if (target == null) target = dev;
        Point off = SwingUtilities.convertPoint(dev, x, y, target);
        long now = System.currentTimeMillis();
        target.dispatchEvent(new MouseEvent(target, MouseEvent.MOUSE_PRESSED, now,
            InputEvent.BUTTON1_DOWN_MASK, off.x, off.y, 1, false, MouseEvent.BUTTON1));
        target.dispatchEvent(new MouseEvent(target, MouseEvent.MOUSE_RELEASED, now,
            InputEvent.BUTTON1_DOWN_MASK, off.x, off.y, 1, false, MouseEvent.BUTTON1));
        target.dispatchEvent(new MouseEvent(target, MouseEvent.MOUSE_CLICKED, now,
            InputEvent.BUTTON1_DOWN_MASK, off.x, off.y, 1, false, MouseEvent.BUTTON1));
    }

    static void deleteText(Object listener, boolean forward) throws Exception {
        Class<?> lc = Class.forName("org.microemu.device.InputMethodListener");
        String text = (String) lc.getMethod("getText").invoke(listener);
        int caret = (Integer) lc.getMethod("getCaretPosition").invoke(listener);
        if (text == null) return;
        int del = forward ? caret : caret - 1;
        if (del < 0 || del >= text.length()) return;
        String nt = text.substring(0, del) + text.substring(del + 1);
        int nc = forward ? caret : caret - 1;
        Class<?> ev = Class.forName("org.microemu.device.InputMethodEvent");
        Object e = ev.getConstructor(int.class, int.class, String.class).newInstance(2, nc, nt);
        lc.getMethod("inputMethodTextChanged", ev).invoke(listener, e);
        Object e2 = ev.getConstructor(int.class, int.class, String.class).newInstance(1, nc, nt);
        lc.getMethod("caretPositionChanged", ev).invoke(listener, e2);
    }

    static Component displayComponent(Container c) {
        for (Component k : c.getComponents()) {
            if (k.getClass().getName().endsWith("SwingDisplayComponent")) return k;
            if (k instanceof Container) { Component r = displayComponent((Container) k); if (r != null) return r; }
        }
        return null;
    }

    static void tick(long now) throws Exception {
        Frame f = gameFrame();
        if (f == null) return;
        if (!scaled || f.isVisible()) applyScale(f);
        hookRepaint(f);
        // FPS adaptif: tab kontrol 30fps (turun bila capture berat),
        // grid 2fps, tab lain saat satu dikontrol 1x/3dtk. Hanya saat dirty.
        int act = activeTab(now);
        long interval = act == myTab ? (captureMs > 25 ? 66 : captureMs > 12 ? 50 : 33)
                        : act == 0 ? 500 : 3000;
        if (dirty && now - lastCapture >= interval) {
            lastCapture = now;
            capture(f);
        }
    }
}
