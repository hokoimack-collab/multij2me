import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;

/** MultiJ2ME Linux: manajer tab MIDlet, tiap tab proses MicroEmulator sendiri.
 *  Basis emulator MicroEmulator 2.0.4 (LGPL). */
public class MultiJ2ME {
    static final int MAX_TABS = 12;
    static final int GAME_WIDTH = 450, GAME_HEIGHT = 312;
    static final File HOME = new File(System.getProperty("user.home"), ".multij2me");
    static final Properties CFG = new Properties();
    static final Process[] PROCS = new Process[MAX_TABS + 1];
    static JPanel cards; static JLabel stats; static boolean grid;
    static final JLabel[] PREVIEWS = new JLabel[MAX_TABS + 1];
    static final long[] PREVIEW_MTIME = new long[MAX_TABS + 1];

    static File cfgFile() { return new File(HOME, "config.properties"); }
    static void load() { try (InputStream in = new FileInputStream(cfgFile())) { CFG.load(in); } catch (Exception ignored) {} }
    static void save() { HOME.mkdirs(); try (OutputStream o = new FileOutputStream(cfgFile())) { CFG.store(o, "MultiJ2ME"); } catch (Exception ignored) {} }
    static File emulatorJar() {
        String p = System.getProperty("multij2me.emulator");
        if (p != null) return new File(p);
        File f = new File(System.getProperty("user.dir"), "microemulator.jar");
        if (f.exists()) return f;
        try { return new File(new File(MultiJ2ME.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent(), "microemulator.jar"); }
        catch (Exception e) { return f; }
    }

    /** Resolusi bawaan tiap tab 450x312: device Resizable jadi default di config MicroEmulator tab. */
    static void ensureDeviceConfig(File tabHome, int tab) {
        try {
            File dir = new File(tabHome, ".microemulator"); dir.mkdirs();
            File cfg = new File(dir, "config2.xml");
            String devices = "<devices><device default=\"true\"><name>Resizable device</name>"
                + "<descriptor>org/microemu/device/resizable/device.xml</descriptor>"
                + "<rectangle><x>0</x><y>0</y><width>" + GAME_WIDTH + "</width><height>" + GAME_HEIGHT
                + "</height></rectangle></device></devices>";
            String xml = cfg.exists() ? new String(Files.readAllBytes(cfg.toPath()), "UTF-8") : "";
            String windows = "<windows><main onstart=\"true\"><x>" + (40 + tab * 30) + "</x><y>" + (40 + tab * 24) + "</y><width>" + GAME_WIDTH
                + "</width><height>" + GAME_HEIGHT + "</height></main></windows>";
            if (xml.contains("<devices>")) xml = xml.replaceAll("(?s)<devices>.*?</devices>", devices);
            else if (xml.contains("</config>")) xml = xml.replace("</config>", devices + "</config>");
            else xml = "<config>" + devices + "</config>";
            if (xml.contains("<windows>")) xml = xml.replaceAll("(?s)<windows>.*?</windows>", windows);
            else xml = xml.replace("</config>", windows + "</config>");
            Files.write(cfg.toPath(), xml.getBytes("UTF-8"));
        } catch (Exception ignored) {}
    }

    static Process launchTab(int tab, String jarPath) throws Exception {
        File tabHome = new File(HOME, "tab" + tab); tabHome.mkdirs();
        ensureDeviceConfig(tabHome, tab);
        List<String> cmd = new ArrayList<>(Arrays.asList(
            new File(System.getProperty("java.home"), "bin/java").getPath(),
            "-Duser.home=" + tabHome.getAbsolutePath()));
        String ph = CFG.getProperty("proxy_host", "");
        if (!ph.isEmpty()) {
            cmd.add("-Dhttp.proxyHost=" + ph); cmd.add("-Dhttps.proxyHost=" + ph);
            String pp = CFG.getProperty("proxy_port", "");
            if (!pp.isEmpty()) { cmd.add("-Dhttp.proxyPort=" + pp); cmd.add("-Dhttps.proxyPort=" + pp); }
        }
        String cp = System.getProperty("java.class.path") + File.pathSeparator + emulatorJar().getAbsolutePath();
        cmd.add("-cp"); cmd.add(cp); cmd.add("TabRunner");
        cmd.add(jarPath); cmd.add(tabHome.getAbsolutePath());
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(new File(tabHome, "log.txt"));
        return pb.start();
    }

    static long pidOf(Process p) {
        try { return (Long) Process.class.getMethod("pid").invoke(p); } catch (Exception e) {}
        try { java.lang.reflect.Field f = p.getClass().getDeclaredField("pid"); f.setAccessible(true); return f.getInt(p); }
        catch (Exception e) { return -1; }
    }

    static void signal(Process p, String sig) {
        if (p == null || !p.isAlive()) return;
        try { new ProcessBuilder("kill", "-" + sig, String.valueOf(pidOf(p))).start().waitFor(); } catch (Exception ignored) {}
    }

    public static void main(String[] args) throws Exception {
        HOME.mkdirs(); load();
        if (args.length > 0 && args[0].equals("--smoke")) {
            System.out.println("MultiJ2ME Linux 1.0");
            System.out.println("microemulator.jar: " + emulatorJar().getAbsolutePath() + " exists=" + emulatorJar().exists());
            System.out.println("java: " + System.getProperty("java.version"));
            System.out.println("resolusi bawaan: " + GAME_WIDTH + "x" + GAME_HEIGHT);
            if (args.length > 1) {
                Process p = launchTab(1, args[1]);
                Thread.sleep(8000);
                System.out.println("tab1 process alive=" + p.isAlive() + " pid=" + pidOf(p));
                signal(p, "STOP"); Thread.sleep(300);
                System.out.println("sleep(SIGSTOP) sent, alive=" + p.isAlive());
                signal(p, "CONT"); p.destroy(); 
                if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly();
                System.out.println("tab1 stopped");
            }
            return;
        }
        SwingUtilities.invokeLater(MultiJ2ME::ui);
    }

    static void ui() {
        JFrame f = new JFrame("MultiJ2ME — Multitask J2ME (Linux)");
        f.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        f.setSize(900, 640);
        JPanel root = new JPanel(new BorderLayout());
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        stats = new JLabel("RAM/CPU: ...");
        JButton mode = new JButton("Mode: Daftar");
        mode.addActionListener(e -> { grid = !grid; mode.setText("Mode: " + (grid ? "Kotak" : "Daftar"));
            if (grid) minimizeTabs(); rebuild(); });
        JButton catalog = new JButton("Katalog / Pasang JAR");
        catalog.addActionListener(e -> {
            File dir = new File(HOME, "games"); dir.mkdirs();
            JOptionPane.showMessageDialog(f, "Taruh file .jar game di:\n" + dir.getAbsolutePath() +
                "\nlalu Tambah game di tab kosong.", "Katalog lokal", JOptionPane.INFORMATION_MESSAGE);
        });
        JButton proxy = new JButton("Proxy");
        proxy.addActionListener(e -> proxyDialog(f));
        JButton sleep = new JButton("Tidur: OFF");
        sleep.addActionListener(e -> {
            boolean on = sleep.getText().endsWith("OFF");
            for (int i = 1; i <= MAX_TABS; i++) signal(PROCS[i], on ? "STOP" : "CONT");
            sleep.setText("Tidur: " + (on ? "ON (render berhenti)" : "OFF"));
        });
        bar.add(mode); bar.add(catalog); bar.add(proxy); bar.add(sleep); bar.add(stats);
        root.add(bar, BorderLayout.NORTH);
        cards = new JPanel();
        root.add(new JScrollPane(cards), BorderLayout.CENTER);
        f.setContentPane(root); f.setVisible(true);
        rebuild();
        new javax.swing.Timer(2000, e -> updateStats()).start();
        new javax.swing.Timer(1000, e -> refreshPreviews()).start();
    }

    static void rebuild() {
        cards.removeAll();
        cards.setLayout(grid ? new GridLayout(0, 3, 8, 8) : new BoxLayout(cards, BoxLayout.Y_AXIS));
        for (int tab = 1; tab <= MAX_TABS; tab++) {
            final int t = tab;
            String name = CFG.getProperty("tab_name_" + t);
            String path = CFG.getProperty("tab_path_" + t);
            JPanel card = new JPanel(new BorderLayout());
            card.setBorder(BorderFactory.createTitledBorder("Tab " + t));
            boolean alive = PROCS[t] != null && PROCS[t].isAlive();
            if (grid && name != null) {
                JLabel prev = new JLabel(alive ? "memuat pratinjau…" : "berhenti — klik untuk jalankan", SwingConstants.CENTER);
                prev.setPreferredSize(new Dimension(280, 194));
                prev.setOpaque(true); prev.setBackground(Color.BLACK); prev.setForeground(Color.WHITE);
                prev.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                prev.setToolTipText("Klik untuk perbesar / kontrol tab " + t);
                prev.addMouseListener(new MouseAdapter() {
                    public void mouseClicked(MouseEvent e) { focusTab(t, path); }
                });
                PREVIEWS[t] = prev; PREVIEW_MTIME[t] = 0;
                card.add(prev, BorderLayout.CENTER);
                card.add(new JLabel(name + (alive ? "  ● berjalan" : "  ○ berhenti")), BorderLayout.NORTH);
            } else {
                PREVIEWS[t] = null;
                card.add(new JLabel(name == null ? "kosong" : name + (alive ? "  ● berjalan" : "  ○ berhenti")), BorderLayout.CENTER);
            }
            JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT));
            if (name == null) {
                JButton add = new JButton("+ Tambah game");
                add.addActionListener(e -> pickGame(t));
                row.add(add);
            } else {
                JButton open = new JButton(alive ? "Tab berjalan" : "Jalankan");
                open.setEnabled(!alive);
                open.addActionListener(e -> {
                    try { PROCS[t] = launchTab(t, path); } catch (Exception ex) {
                        JOptionPane.showMessageDialog(cards, ex.toString()); }
                    rebuild();
                });
                JButton stop = new JButton("Tutup tab");
                stop.setEnabled(alive);
                stop.addActionListener(e -> { if (PROCS[t] != null) PROCS[t].destroy(); rebuild(); });
                JButton del = new JButton("Hapus");
                del.addActionListener(e -> { CFG.remove("tab_name_" + t); CFG.remove("tab_path_" + t); save(); rebuild(); });
                row.add(open); row.add(stop); row.add(del);
            }
            card.add(row, BorderLayout.SOUTH);
            cards.add(card);
        }
        cards.revalidate(); cards.repaint();
    }

    /** Masuk mode kotak: minimize jendela game agar pratinjau grid terlihat semua. */
    static void minimizeTabs() {
        for (int t = 1; t <= MAX_TABS; t++) {
            if (PROCS[t] == null || !PROCS[t].isAlive()) continue;
            try {
                File req = new File(new File(HOME, "tab" + t), "minimize.request");
                req.getParentFile().mkdirs();
                Files.write(req.toPath(), String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
                req.setLastModified(System.currentTimeMillis());
            } catch (Exception ignored) {}
        }
    }

    /** Klik pratinjau grid: jalankan bila berhenti, lalu angkat jendela game ke depan untuk kontrol. */
    static void focusTab(int tab, String path) {
        try {
            if (PROCS[tab] == null || !PROCS[tab].isAlive()) PROCS[tab] = launchTab(tab, path);
            File req = new File(new File(HOME, "tab" + tab), "focus.request");
            req.getParentFile().mkdirs();
            Files.write(req.toPath(), String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
            req.setLastModified(System.currentTimeMillis());
        } catch (Exception ex) { JOptionPane.showMessageDialog(cards, ex.toString()); }
        rebuild();
    }

    /** Perbarui pratinjau live grid dari preview.png tiap tab yang berjalan. */
    static void refreshPreviews() {
        if (!grid) return;
        for (int t = 1; t <= MAX_TABS; t++) {
            JLabel prev = PREVIEWS[t];
            if (prev == null) continue;
            File img = new File(new File(HOME, "tab" + t), "preview.png");
            if (!img.exists() || img.lastModified() == PREVIEW_MTIME[t]) continue;
            try {
                BufferedImage bi = ImageIO.read(img);
                if (bi == null) continue;
                PREVIEW_MTIME[t] = img.lastModified();
                prev.setText(null);
                prev.setIcon(new ImageIcon(bi.getScaledInstance(280, 194, Image.SCALE_SMOOTH)));
            } catch (Exception ignored) {}
        }
    }

    static void pickGame(int tab) {
        File dir = new File(HOME, "games"); dir.mkdirs();
        JFileChooser fc = new JFileChooser(dir);
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("MIDlet JAR", "jar", "jad"));
        if (fc.showOpenDialog(cards) == JFileChooser.APPROVE_OPTION) {
            File jar = fc.getSelectedFile();
            CFG.setProperty("tab_name_" + tab, jar.getName());
            CFG.setProperty("tab_path_" + tab, jar.getAbsolutePath());
            save();
            try { PROCS[tab] = launchTab(tab, jar.getAbsolutePath()); } catch (Exception ex) {
                JOptionPane.showMessageDialog(cards, ex.toString()); }
            rebuild();
        }
    }

    static void proxyDialog(JFrame f) {
        JTextField host = new JTextField(CFG.getProperty("proxy_host", ""), 20);
        JTextField port = new JTextField(CFG.getProperty("proxy_port", ""), 6);
        JPanel p = new JPanel(new GridLayout(2, 2));
        p.add(new JLabel("Host")); p.add(host); p.add(new JLabel("Port")); p.add(port);
        if (JOptionPane.showConfirmDialog(f, p, "Pengaturan Proxy", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            CFG.setProperty("proxy_host", host.getText().trim());
            CFG.setProperty("proxy_port", port.getText().trim());
            save();
            JOptionPane.showMessageDialog(f, "Proxy disimpan, berlaku untuk tab berikutnya.");
        }
    }

    static long[] lastCpu;
    static void updateStats() {
        try {
            String mem = new String(Files.readAllBytes(Paths.get("/proc/meminfo")), "UTF-8");
            long total = 0, avail = 0;
            for (String line : mem.split("\n")) {
                if (line.startsWith("MemTotal:")) total = Long.parseLong(line.replaceAll("\\D+", ""));
                if (line.startsWith("MemAvailable:")) avail = Long.parseLong(line.replaceAll("\\D+", ""));
            }
            String cpu = "?";
            String[] p = new String(Files.readAllBytes(Paths.get("/proc/stat")), "UTF-8").split("\n")[0].trim().split("\\s+");
            long idle = Long.parseLong(p[4]), tot = 0;
            for (int i = 1; i < p.length; i++) tot += Long.parseLong(p[i]);
            if (lastCpu != null && tot > lastCpu[0])
                cpu = Math.round(100.0 * ((tot - lastCpu[0]) - (idle - lastCpu[1])) / (tot - lastCpu[0])) + "%";
            lastCpu = new long[]{tot, idle};
            int running = 0; for (int i = 1; i <= MAX_TABS; i++) if (PROCS[i] != null && PROCS[i].isAlive()) running++;
            stats.setText("RAM " + (total - avail) / 1024 + "/" + total / 1024 + " MB · CPU " + cpu + " · Tab " + running + "/" + MAX_TABS);
        } catch (Exception ignored) {}
    }
}
