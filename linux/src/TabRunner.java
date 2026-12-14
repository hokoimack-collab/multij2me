import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.*;
import javax.imageio.ImageIO;
import javax.swing.*;

/** Pembungkus proses tab: jalankan MicroEmulator, paksa tampilan game memenuhi
 *  jendela 450x312, tulis pratinjau live berkala, dan angkat jendela ke depan
 *  bila ada permintaan fokus dari grid. Hanya refleksi, tanpa dependensi compile. */
public class TabRunner {
    static final int W = 450, H = 312;
    static File tabHome;
    static long lastFocus, lastMinimize;

    public static void main(String[] args) throws Exception {
        final String jar = args[0];
        tabHome = new File(args[1]);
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
            Thread.sleep(700);
            try { tick(); } catch (Exception ignored) {}
        }
    }

    /** Baca class MIDlet-1 dari manifest JAR agar game langsung jalan, bukan layar Launcher. */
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

    /** Paksa area gambar game = 450x312 penuh (bukan paintable bawaan 176x176 kecil). */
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
                f.pack();
                Insets in = f.getInsets();
                int menu = (f instanceof JFrame && ((JFrame) f).getJMenuBar() != null) ? ((JFrame) f).getJMenuBar().getHeight() : 0;
                f.setSize(W + in.left + in.right, H + in.top + in.bottom + menu + 24);
                f.validate();
            }
        });
    }

    static void capture(Frame f) throws Exception {
        final Component dev = deviceComponent(f);
        if (dev == null || dev.getWidth() < 10) return;
        final BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        SwingUtilities.invokeAndWait(new Runnable() {
            public void run() {
                Graphics2D g = img.createGraphics();
                g.setColor(Color.BLACK); g.fillRect(0, 0, W, H);
                double s = Math.min((double) W / dev.getWidth(), (double) H / dev.getHeight());
                int dw = (int) (dev.getWidth() * s), dh = (int) (dev.getHeight() * s);
                g.translate((W - dw) / 2, (H - dh) / 2); g.scale(s, s);
                dev.paint(g); g.dispose();
            }
        });
        File tmp = new File(tabHome, "preview.tmp.png");
        ImageIO.write(img, "png", tmp);
        File dst = new File(tabHome, "preview.png");
        if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst); }
    }

    static void tick() throws Exception {
        Frame f = gameFrame();
        if (f == null) return;
        applyScale(f);
        capture(f);
        File min = new File(tabHome, "minimize.request");
        if (min.exists() && min.lastModified() > lastMinimize && min.lastModified() > lastFocus) {
            lastMinimize = min.lastModified();
            final Frame fr = f;
            SwingUtilities.invokeLater(new Runnable() {
                public void run() { fr.setVisible(false); }
            });
        }
        File req = new File(tabHome, "focus.request");
        if (req.exists() && req.lastModified() > lastFocus) {
            lastFocus = req.lastModified();
            final Frame fr = f;
            SwingUtilities.invokeLater(new Runnable() {
                public void run() {
                    fr.setVisible(true);
                    fr.setExtendedState(Frame.NORMAL);
                    fr.setAlwaysOnTop(true); fr.toFront(); fr.requestFocus();
                    fr.setAlwaysOnTop(false);
                    Component dev = deviceComponent(fr);
                    if (dev != null) dev.requestFocusInWindow();
                }
            });
        }
    }
}
