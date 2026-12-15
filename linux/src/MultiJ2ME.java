import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.net.*;
import java.nio.*;
import java.io.*;
import java.nio.file.*;
import java.nio.channels.*;
import java.lang.management.ManagementFactory;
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
    static JLabel stats; static boolean grid;
    static final ByteBuffer[] INPUT_BUFS = new ByteBuffer[MAX_TABS + 1];
    static final int[] INPUT_POS = new int[MAX_TABS + 1];
    static volatile boolean shuttingDown;
    static final boolean[] DESIRED = new boolean[MAX_TABS + 1];
    static final int[] RESTARTS = new int[MAX_TABS + 1];
    static final long[] LAST_RESTART = new long[MAX_TABS + 1];
    static boolean previewPaused;
    static FileChannel lockChannel; static FileLock instanceLock;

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


    static long ownPid() {
        try { return Long.parseLong(ManagementFactory.getRuntimeMXBean().getName().split("@")[0]); }
        catch (Exception e) { return -1; }
    }
    static String cmdline(long pid) {
        try { return new String(Files.readAllBytes(Paths.get("/proc/" + pid + "/cmdline")), "UTF-8").replace('\0', ' '); }
        catch (Exception e) { return ""; }
    }
    static boolean isOurTabRunner(String cmd, File tabHome) {
        return cmd.contains("TabRunner") && cmd.contains(tabHome.getAbsolutePath());
    }
    /** Matikan proses tab lama (sisa sesi sebelumnya) agar tidak menabrak sesi baru. */
    static void killPid(long pid, File tabHome) {
        if (pid <= 0 || pid == ownPid() || !isOurTabRunner(cmdline(pid), tabHome)) return;
        try {
            new ProcessBuilder("kill", "-CONT", String.valueOf(pid)).start().waitFor();
            new ProcessBuilder("kill", "-TERM", String.valueOf(pid)).start().waitFor();
            for (int i = 0; i < 30 && isOurTabRunner(cmdline(pid), tabHome); i++) Thread.sleep(100);
            if (isOurTabRunner(cmdline(pid), tabHome)) {
                new ProcessBuilder("kill", "-KILL", String.valueOf(pid)).start().waitFor();
                for (int i = 0; i < 20 && isOurTabRunner(cmdline(pid), tabHome); i++) Thread.sleep(100);
            }
        } catch (Exception ignored) {}
    }
    static void cleanupStaleTab(int tab) {
        File tabHome = new File(HOME, "tab" + tab);
        long keep = PROCS[tab] != null && PROCS[tab].isAlive() ? pidOf(PROCS[tab]) : -1;
        File[] procs = new File("/proc").listFiles();
        if (procs != null) for (File f : procs) {
            if (!f.getName().matches("\\d+")) continue;
            long pid = Long.parseLong(f.getName());
            if (pid != keep && isOurTabRunner(cmdline(pid), tabHome)) killPid(pid, tabHome);
        }
        try {
            File pf = new File(tabHome, "tabrunner.pid");
            if (pf.exists()) {
                long pid = Long.parseLong(new String(Files.readAllBytes(pf.toPath()), "UTF-8").trim());
                if (pid != keep) killPid(pid, tabHome);
                pf.delete();
            }
        } catch (Exception ignored) {}
    }
    static void cleanupStaleTabs() { for (int t = 1; t <= MAX_TABS; t++) cleanupStaleTab(t); }
    static void stopProcess(Process p) {
        if (p == null || !p.isAlive()) return;
        signal(p, "CONT"); // tab tidur (SIGSTOP) harus dibangunkan agar SIGTERM bekerja
        p.destroy();
        try { if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS); } }
        catch (Exception ignored) {}
    }
    static void closeInput(int tab) { INPUT_BUFS[tab] = null; INPUT_POS[tab] = 0; }
    /** Siapkan mmap ring input.bin sebelum tab jalan. */
    static void openInput(int tab) {
        try {
            File dir = new File(HOME, "tab" + tab); dir.mkdirs();
            File f = new File(dir, "input.bin");
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "rw");
            raf.setLength(65552);
            MappedByteBuffer mb = raf.getChannel().map(
                java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, raf.length());
            mb.order(ByteOrder.nativeOrder());
            mb.putInt(0, 0);
            INPUT_BUFS[tab] = mb; INPUT_POS[tab] = 0;
        } catch (Exception ignored) {}
    }
    static void stopTab(int tab) {
        DESIRED[tab] = false; // tutup manual: watchdog tidak menghidupkan lagi
        closeInput(tab);
        // Hapus token sesi dulu: proses tab yang lolos akan keluar sendiri.
        new File(new File(HOME, "tab" + tab), "session.id").delete();
        Process p = PROCS[tab]; PROCS[tab] = null;
        stopProcess(p);
        cleanupStaleTab(tab);
    }
    /** Tutup software = matikan semua proses tab, tidak ada sisa. */
    static synchronized void shutdownAll() {
        if (shuttingDown) return;
        shuttingDown = true;
        for (int t = 1; t <= MAX_TABS; t++) {
            new File(new File(HOME, "tab" + t), "session.id").delete();
            if (PROCS[t] != null && PROCS[t].isAlive()) { signal(PROCS[t], "CONT"); PROCS[t].destroy(); }
        }
        long deadline = System.currentTimeMillis() + 4000;
        for (int t = 1; t <= MAX_TABS; t++) {
            Process p = PROCS[t]; PROCS[t] = null;
            if (p == null) continue;
            try { long left = deadline - System.currentTimeMillis();
                if (left > 0) p.waitFor(left, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
            if (p.isAlive()) p.destroyForcibly();
        }
        cleanupStaleTabs();
    }
    static boolean acquireInstanceLock() {
        try {
            HOME.mkdirs();
            lockChannel = FileChannel.open(new File(HOME, "instance.lock").toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            instanceLock = lockChannel.tryLock();
            return instanceLock != null;
        } catch (Exception e) { return true; }
    }

    static Process launchTab(int tab, String jarPath) throws Exception {
        File tabHome = new File(HOME, "tab" + tab); tabHome.mkdirs();
        // Sesi lama tab ini dibersihkan dulu agar tidak menabrak sesi baru.
        if (PROCS[tab] != null && PROCS[tab].isAlive()) stopTab(tab); else cleanupStaleTab(tab);
        closeInput(tab);
        new File(tabHome, "input.txt").delete();
        new File(tabHome, "input.bin").delete();
        new File(tabHome, "preview.jpg").delete();
        new File(tabHome, "preview.tmp.jpg").delete();
        new File(tabHome, "frame.bin").delete();
        new File(tabHome, "heartbeat.txt").delete();
        ensureDeviceConfig(tabHome, tab);
        String token = UUID.randomUUID().toString();
        Files.write(new File(tabHome, "session.id").toPath(), token.getBytes("UTF-8"));
        List<String> cmd = new ArrayList<>(Arrays.asList(
            new File(System.getProperty("java.home"), "bin/java").getPath(),
            "-Xms32m", "-Xmx256m", "-XX:+UseSerialGC",
            "-Duser.home=" + tabHome.getAbsolutePath()));
        if (Boolean.getBoolean("multij2me.debug")) cmd.add("-Dmultij2me.debug=true");
        String ph = CFG.getProperty("proxy_host", "");
        if (!ph.isEmpty()) {
            cmd.add("-Dhttp.proxyHost=" + ph); cmd.add("-Dhttps.proxyHost=" + ph);
            String pp = CFG.getProperty("proxy_port", "");
            if (!pp.isEmpty()) { cmd.add("-Dhttp.proxyPort=" + pp); cmd.add("-Dhttps.proxyPort=" + pp); }
        }
        String cp = System.getProperty("java.class.path") + File.pathSeparator + emulatorJar().getAbsolutePath();
        cmd.add("-cp"); cmd.add(cp); cmd.add("TabRunner");
        cmd.add(jarPath); cmd.add(tabHome.getAbsolutePath()); cmd.add(token); cmd.add(String.valueOf(ownPid()));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(new File(tabHome, "log.txt"));
        openInput(tab);
        Process proc = pb.start();
        DESIRED[tab] = true;
        try { Files.write(new File(tabHome, "tabrunner.pid").toPath(),
            String.valueOf(pidOf(proc)).getBytes("UTF-8")); } catch (Exception ignored) {}
        return proc;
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
        if (!acquireInstanceLock()) {
            JOptionPane.showMessageDialog(null, "MultiJ2ME sudah berjalan. Tutup jendela yang lama dulu.",
                "MultiJ2ME", JOptionPane.WARNING_MESSAGE);
            return;
        }
        cleanupStaleTabs(); // sisa proses tab dari sesi sebelumnya
        Runtime.getRuntime().addShutdownHook(new Thread(MultiJ2ME::shutdownAll));
        SwingUtilities.invokeLater(MultiJ2ME::ui);
    }


    static JFrame frame;
    static JPanel center;
    static int controlTab; // 0 = grid/daftar, >0 = kontrol penuh tab ini
    static GamePanel controlPanel;
    static final GamePanel[] GRID_PANELS = new GamePanel[MAX_TABS + 1];

    /** Panel canvas game tertanam: menggambar frame tab, meneruskan mouse/keyboard. */
    static class GamePanel extends JPanel {
        final int tab; BufferedImage img; int lastSeq = -1;
        java.nio.IntBuffer frameBuf;
        GamePanel(int tab, boolean control) {
            this.tab = tab;
            setBackground(Color.BLACK);
            setFocusable(control);
            setFocusTraversalKeysEnabled(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                public void mousePressed(MouseEvent e) { requestFocusInWindow(); sendMouse(e); }
                public void mouseReleased(MouseEvent e) { sendMouse(e); }
                public void mouseClicked(MouseEvent e) {
                    if (controlTab == 0) openControl(tab); else sendMouse(e);
                }
            });
            addMouseMotionListener(new MouseMotionAdapter() {
                long lastDrag;
                public void mouseDragged(MouseEvent e) {
                    long now = System.currentTimeMillis();
                    if (controlTab == tab && now - lastDrag >= 33) { lastDrag = now; sendMouse(e); }
                }
                // mouseMoved tidak dikirim: banjir event bikin input antre/lag.
            });
            addKeyListener(new KeyAdapter() {
                public void keyPressed(KeyEvent e) { sendKey(e); }
                public void keyReleased(KeyEvent e) { sendKey(e); }
                public void keyTyped(KeyEvent e) { sendKey(e); }
            });
        }
        void sendMouse(MouseEvent e) {
            if (PROCS[tab] == null || !PROCS[tab].isAlive()) return;
            double xf = getWidth() == 0 ? 0 : (double) e.getX() / getWidth();
            double yf = getHeight() == 0 ? 0 : (double) e.getY() / getHeight();
            sendInput(tab, "M " + e.getID() + " " + xf + " " + yf + " " + e.getButton() + " " + e.getClickCount());
        }
        void sendKey(KeyEvent e) {
            if (PROCS[tab] == null || !PROCS[tab].isAlive()) return;
            sendInput(tab, "K " + e.getID() + " " + e.getKeyCode() + " " + (int) e.getKeyChar()
                + " " + e.getModifiersEx());
            e.consume();
        }
        /** Baca frame raw dari mmap frame.bin bila seq berubah: salin piksel
         *  langsung, tanpa JPEG/decode. */
        void refresh() {
            try {
                if (frameBuf == null) {
                    File f = new File(new File(HOME, "tab" + tab), "frame.bin");
                    if (!f.exists() || f.length() < (2 + GAME_WIDTH * GAME_HEIGHT * 2) * 4L) return;
                    java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
                    MappedByteBuffer mb = raf.getChannel().map(
                        java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, raf.length());
                    mb.order(ByteOrder.nativeOrder());
                    frameBuf = mb.asIntBuffer();
                }
                int seq = frameBuf.get(0);
                if (seq == lastSeq || seq == 0) return;
                int slot = frameBuf.get(1);
                if (img == null) img = new BufferedImage(GAME_WIDTH, GAME_HEIGHT, BufferedImage.TYPE_INT_RGB);
                int[] px = ((java.awt.image.DataBufferInt) img.getRaster().getDataBuffer()).getData();
                frameBuf.position(2 + slot * GAME_WIDTH * GAME_HEIGHT);
                frameBuf.get(px, 0, px.length);
                if (frameBuf.get(0) != seq) return; // frame berganti di tengah: tick berikut
                lastSeq = seq;
                repaint();
            } catch (Exception ignored) { frameBuf = null; }
        }
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (img != null) {
                Graphics2D g2 = (Graphics2D) g;
                // Nearest-neighbor: scaling 2x murah, tanpa bilinear berat.
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
                g2.drawImage(img, 0, 0, getWidth(), getHeight(), null);
            } else {
                g.setColor(Color.WHITE);
                g.drawString(PROCS[tab] != null && PROCS[tab].isAlive() ? "memuat…" : "klik untuk jalankan", 12, 24);
            }
        }
    }

    static synchronized void sendInput(int tab, String line) {
        if (Boolean.getBoolean("multij2me.debug"))
            System.err.println("input tab" + tab + " buf=" + (INPUT_BUFS[tab] != null) + " " + line);
        try {
            if (INPUT_BUFS[tab] == null) openInput(tab);
            byte[] b = (line + "\n").getBytes("UTF-8");
            for (byte v : b) {
                INPUT_BUFS[tab].put(16 + (INPUT_POS[tab] & 65535), v);
                INPUT_POS[tab]++;
            }
            INPUT_BUFS[tab].putInt(0, INPUT_POS[tab]); // pos terakhir: baris utuh
        } catch (Exception ignored) { closeInput(tab); }
    }
    static void writeActive() {
        try { HOME.mkdirs(); Files.write(new File(HOME, "active.txt").toPath(),
            String.valueOf(controlTab).getBytes("UTF-8")); } catch (Exception ignored) {}
    }

    /** Anti-disconnect: tab yang diinginkan tetap hidup. Proses crash/mati
     *  atau EDT macet >45dtk dihidupkan ulang otomatis (sesi lama dibersihkan
     *  launchTab, tidak menabrak). Tab latar tidak pernah ditidurkan. */
    static void watchdog() {
        if (shuttingDown) return;
        long now = System.currentTimeMillis();
        for (int t = 1; t <= MAX_TABS; t++) {
            if (!DESIRED[t]) continue;
            String path = CFG.getProperty("tab_path_" + t);
            if (path == null) continue;
            boolean alive = PROCS[t] != null && PROCS[t].isAlive();
            boolean hung = false;
            if (alive) {
                try {
                    File hb = new File(new File(HOME, "tab" + t), "heartbeat.txt");
                    if (hb.exists() && now - hb.lastModified() > 45000) hung = true;
                    else if (hb.exists()) {
                        long edt = Long.parseLong(new String(Files.readAllBytes(hb.toPath()), "UTF-8").trim());
                        if (now - edt > 45000 && now - LAST_RESTART[t] > 60000) hung = true;
                    }
                } catch (Exception ignored) {}
            }
            if (alive && !hung) continue;
            if (now - LAST_RESTART[t] < 5000) continue; // backoff anti restart-loop
            if (RESTARTS[t] >= 20) { DESIRED[t] = false; continue; }
            LAST_RESTART[t] = now; RESTARTS[t]++;
            if (Boolean.getBoolean("multij2me.debug")) System.err.println("watchdog restart tab"+t+" alive="+alive+" hung="+hung);
            final int tab = t;
            Thread th = new Thread(() -> {
                try {
                    if (PROCS[tab] != null && PROCS[tab].isAlive()) stopProcess(PROCS[tab]);
                    closeInput(tab);
                    PROCS[tab] = launchTab(tab, path);
                    SwingUtilities.invokeLater(() -> rebuild());
                } catch (Exception ignored) {}
            });
            th.setDaemon(true); th.start();
        }
    }

    static void ui() {
        frame = new JFrame("MultiJ2ME — Multitask J2ME (Linux)");
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            public void windowClosing(WindowEvent e) {
                new Thread(() -> { shutdownAll(); frame.dispose(); System.exit(0); }).start();
            }
        });
        frame.setSize(980, 760);
        JPanel root = new JPanel(new BorderLayout());
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT));
        stats = new JLabel("RAM/CPU: ...");
        JButton mode = new JButton("Mode: Kotak");
        grid = true;
        mode.addActionListener(e -> { grid = !grid; controlTab = 0;
            mode.setText("Mode: " + (grid ? "Kotak" : "Daftar")); rebuild(); });
        JButton catalog = new JButton("Katalog / Pasang JAR");
        catalog.addActionListener(e -> {
            File dir = new File(HOME, "games"); dir.mkdirs();
            JOptionPane.showMessageDialog(frame, "Taruh file .jar game di:\n" + dir.getAbsolutePath() +
                "\nlalu Tambah game di tab kosong.", "Katalog lokal", JOptionPane.INFORMATION_MESSAGE);
        });
        JButton proxy = new JButton("Proxy");
        proxy.addActionListener(e -> proxyDialog(frame));
        JButton sleep = new JButton("Pratinjau grid: ON");
        sleep.addActionListener(e -> {
            // Bukan SIGSTOP: proses/koneksi game tetap hidup, hanya
            // pratinjau grid dijeda agar hemat CPU.
            previewPaused = !previewPaused;
            sleep.setText("Pratinjau grid: " + (previewPaused ? "OFF" : "ON"));
        });
        bar.add(mode); bar.add(catalog); bar.add(proxy); bar.add(sleep); bar.add(stats);
        root.add(bar, BorderLayout.NORTH);
        center = new JPanel(new BorderLayout());
        root.add(center, BorderLayout.CENTER);
        frame.setContentPane(root); frame.setVisible(true);
        // Keyboard selalu masuk canvas tab aktif walau fokus sedang di tombol:
        // tanpa ini ketikan hilang bila pengguna belum klik canvas.
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
            if (controlTab > 0 && controlPanel != null
                    && KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusedWindow() == frame
                    && !(e.getComponent() instanceof JTextField)
                    && !(e.getComponent() instanceof JTextArea)) {
                controlPanel.sendKey(e);
                return true;
            }
            return false;
        });
        rebuild();
        if (Boolean.getBoolean("multij2me.autostart")) {
            for (int t = 1; t <= MAX_TABS; t++) {
                String path = CFG.getProperty("tab_path_" + t);
                if (path != null) try { PROCS[t] = launchTab(t, path); } catch (Exception ignored) {}
            }
            rebuild();
        }
        new javax.swing.Timer(2000, e -> updateStats()).start();
        new javax.swing.Timer(5000, e -> watchdog()).start();
        new javax.swing.Timer(16, e -> refreshFrames()).start();
    }

    static int gridTick;
    static void refreshFrames() {
        if (controlPanel != null) { controlPanel.refresh(); return; }
        // Grid: cek seq mmap tiap 256ms, salin hanya frame yang berubah.
        if (previewPaused || ++gridTick % 16 != 0) return;
        for (int t = 1; t <= MAX_TABS; t++)
            if (GRID_PANELS[t] != null) GRID_PANELS[t].refresh();
    }

    static void openControl(int tab) {
        String path = CFG.getProperty("tab_path_" + tab);
        if (path == null) { pickGame(tab); return; }
        try {
            if (PROCS[tab] == null || !PROCS[tab].isAlive()) PROCS[tab] = launchTab(tab, path);
        } catch (Exception ex) { JOptionPane.showMessageDialog(center, ex.toString()); return; }
        controlTab = tab;
        rebuild();
        SwingUtilities.invokeLater(() -> {
            frame.toFront(); frame.requestFocus();
            if (controlPanel != null) controlPanel.requestFocusInWindow();
        });
    }

    static void rebuild() {
        writeActive();
        center.removeAll();
        controlPanel = null;
        for (int t = 1; t <= MAX_TABS; t++) GRID_PANELS[t] = null;
        if (controlTab > 0) {
            final int t = controlTab;
            String name = CFG.getProperty("tab_name_" + t);
            JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
            JButton back = new JButton("← Semua tab");
            back.addActionListener(e -> { controlTab = 0; rebuild(); });
            JButton stop = new JButton("Tutup tab");
            stop.addActionListener(e -> { stopTab(t); controlTab = 0; rebuild(); });
            top.add(back); top.add(new JLabel("Tab " + t + " — " + name)); top.add(stop);
            top.add(new JLabel("klik canvas lalu pakai keyboard/mouse"));
            center.add(top, BorderLayout.NORTH);
            controlPanel = new GamePanel(t, true);
            controlPanel.setPreferredSize(new Dimension(GAME_WIDTH * 2, GAME_HEIGHT * 2));
            JPanel wrap = new JPanel(new GridBagLayout());
            wrap.add(controlPanel);
            center.add(new JScrollPane(wrap), BorderLayout.CENTER);
        } else {
            JPanel cards = new JPanel(grid ? new GridLayout(0, 2, 8, 8) : new GridLayout(0, 1, 4, 4));
            for (int tab = 1; tab <= MAX_TABS; tab++) {
                final int t = tab;
                String name = CFG.getProperty("tab_name_" + t);
                String path = CFG.getProperty("tab_path_" + t);
                boolean alive = PROCS[t] != null && PROCS[t].isAlive();
                JPanel card = new JPanel(new BorderLayout());
                card.setBorder(BorderFactory.createTitledBorder("Tab " + t + (name == null ? "" : " — " + name)
                    + (alive ? "  ● berjalan" : "")));
                if (grid && name != null) {
                    GamePanel gp = new GamePanel(t, false);
                    gp.setPreferredSize(new Dimension(450, 312));
                    GRID_PANELS[t] = gp;
                    card.add(gp, BorderLayout.CENTER);
                } else {
                    card.add(new JLabel(name == null ? "kosong" : name + (alive ? "  ● berjalan" : "  ○ berhenti")),
                        BorderLayout.CENTER);
                }
                JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT));
                if (name == null) {
                    JButton add = new JButton("+ Tambah game");
                    add.addActionListener(e -> pickGame(t));
                    row.add(add);
                } else {
                    JButton open = new JButton(alive ? "Kontrol" : "Jalankan");
                    open.addActionListener(e -> openControl(t));
                    JButton stop = new JButton("Tutup tab");
                    stop.setEnabled(alive);
                    stop.addActionListener(e -> { stopTab(t); rebuild(); });
                    JButton del = new JButton("Hapus");
                    del.addActionListener(e -> { stopTab(t); CFG.remove("tab_name_" + t); CFG.remove("tab_path_" + t); save(); rebuild(); });
                    row.add(open); row.add(stop); row.add(del);
                }
                card.add(row, BorderLayout.SOUTH);
                cards.add(card);
            }
            center.add(new JScrollPane(cards), BorderLayout.CENTER);
        }
        center.revalidate(); center.repaint();
        refreshFrames();
    }

    static void pickGame(int tab) {
        File dir = new File(HOME, "games"); dir.mkdirs();
        JFileChooser fc = new JFileChooser(dir);
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("MIDlet JAR", "jar", "jad"));
        if (fc.showOpenDialog(center) == JFileChooser.APPROVE_OPTION) {
            File jar = fc.getSelectedFile();
            stopTab(tab);
            CFG.setProperty("tab_name_" + tab, jar.getName());
            CFG.setProperty("tab_path_" + tab, jar.getAbsolutePath());
            save();
            openControl(tab);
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
