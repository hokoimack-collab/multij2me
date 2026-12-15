import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.List;
import javax.imageio.*;
import javax.imageio.stream.ImageOutputStream;
import javax.swing.*;

/** Proses tab: MicroEmulator jalan tersembunyi (tanpa jendela sendiri).
 *  Frame game ditulis berkala ke preview.jpg, input dari jendela utama
 *  dibaca dari input.txt dan diteruskan ke canvas game. */
public class TabRunner {
    static final int W = 450, H = 312;
    static File tabHome;
    static long inputOffset;
    static boolean scaled;
    static String sessionToken; static long parentPid = -1;

    public static void main(String[] args) throws Exception {
        final String jar = args[0];
        tabHome = new File(args[1]);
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
            Thread.sleep(150);
            if (!sessionValid()) System.exit(0); // induk mati / sesi diganti: jangan jadi proses sisa
            try { tick(); } catch (Exception ignored) {}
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

    static void capture(Frame f) throws Exception {
        final Component dev = deviceComponent(f);
        if (dev == null) return;
        final BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        SwingUtilities.invokeAndWait(new Runnable() {
            public void run() {
                if (dev.getWidth() != W || dev.getHeight() != H) dev.setSize(W, H);
                Graphics2D g = img.createGraphics();
                g.setColor(Color.BLACK); g.fillRect(0, 0, W, H);
                dev.paint(g); g.dispose();
            }
        });
        File tmp = new File(tabHome, "preview.tmp.jpg");
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(0.75f);
        ImageOutputStream ios = ImageIO.createImageOutputStream(tmp);
        writer.setOutput(ios);
        writer.write(null, new IIOImage(img, null, null), param);
        ios.close(); writer.dispose();
        File dst = new File(tabHome, "preview.jpg");
        if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst); }
    }

    /** Input dari jendela utama: baris "K tipe keyCode keyChar" / "M tipe xFrac yFrac tombol klik". */
    static void pollInput(final Frame f) throws Exception {
        File in = new File(tabHome, "input.txt");
        if (!in.exists() || in.length() <= inputOffset) return;
        RandomAccessFile raf = new RandomAccessFile(in, "r");
        raf.seek(inputOffset);
        String line;
        final java.util.List<String> lines = new java.util.ArrayList<String>();
        while ((line = raf.readLine()) != null) lines.add(line);
        inputOffset = raf.getFilePointer();
        raf.close();
        if (lines.isEmpty()) return;
        SwingUtilities.invokeLater(new Runnable() {
            public void run() {
                Component dev = deviceComponent(f);
                if (dev == null) return;
                if (dev.getWidth() != W || dev.getHeight() != H) dev.setSize(W, H);
                long now = System.currentTimeMillis();
                for (String l : lines) {
                    try {
                        String[] p = l.trim().split("\\s+");
                        if (p.length < 3) continue;
                        if (p[0].equals("K")) {
                            int type = Integer.parseInt(p[1]);
                            int code = Integer.parseInt(p[2]);
                            char ch = p.length > 3 ? (char) Integer.parseInt(p[3]) : KeyEvent.CHAR_UNDEFINED;
                            int mods = p.length > 4 ? Integer.parseInt(p[4]) : 0;
                            if (!handleTextKey(dev, type, code, ch, mods))
                                dev.dispatchEvent(new KeyEvent(dev, type, now, mods, code, ch));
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
            }
        });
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

    static void tick() throws Exception {
        Frame f = gameFrame();
        if (f == null) return;
        if (!scaled || f.isVisible()) applyScale(f);
        pollInput(f);
        capture(f);
    }
}
