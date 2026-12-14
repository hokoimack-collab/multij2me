package com.multij2me;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import ru.playsoftware.j2meloader.MainActivity;
import ru.playsoftware.j2meloader.config.Config;

/** MultiJ2ME: manajer tab MIDlet. Tiap tab = proses Android sendiri (:tab1..:tab12),
 *  jadi banyak game jalan bersamaan. Basis emulator: J2ME Loader (Apache-2.0). */
public class TabsActivity extends Activity {
    public static final int MAX_TABS = 12;
    private SharedPreferences prefs;
    private LinearLayout container;
    private TextView stats;
    private boolean gridMode;
    private final Handler handler = new Handler();
    private long lastCpuTotal = -1, lastCpuIdle = -1;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("multij2me", MODE_MULTI_PROCESS);
        gridMode = prefs.getBoolean("grid", false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(18, 22, 32));
        TextView title = new TextView(this);
        title.setText("MultiJ2ME — Multitask J2ME");
        title.setTextColor(Color.WHITE); title.setTextSize(20);
        title.setPadding(24, 24, 24, 4);
        root.addView(title);
        stats = new TextView(this);
        stats.setTextColor(Color.rgb(150, 200, 255)); stats.setPadding(24, 0, 24, 8);
        root.addView(stats);
        LinearLayout bar = new LinearLayout(this);
        bar.addView(btn("Mode: " + (gridMode ? "Kotak" : "Daftar"), v -> {
            gridMode = !gridMode; prefs.edit().putBoolean("grid", gridMode).apply(); recreate();
        }));
        bar.addView(btn("Katalog / Pasang JAR", v -> startActivity(new Intent(this, MainActivity.class))));
        bar.addView(btn("Proxy", v -> proxyDialog()));
        bar.addView(btn(prefs.getBoolean("sleep", false) ? "Tidur: ON" : "Tidur: OFF", v -> {
            boolean on = !prefs.getBoolean("sleep", false);
            prefs.edit().putBoolean("sleep", on).apply();
            Intent i = new Intent("com.multij2me.SLEEP"); i.putExtra("on", on);
            i.setPackage(getPackageName()); sendBroadcast(i);
            Toast.makeText(this, on ? "Mode tidur: render tab dimatikan" : "Mode tidur mati", Toast.LENGTH_SHORT).show();
            recreate();
        }));
        ScrollView barScroll = new ScrollView(this);
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.addView(bar); root.addView(hs);
        ScrollView scroll = new ScrollView(this);
        container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(container);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        rebuild();
        handler.postDelayed(this::tick, 500);
    }

    private Button btn(String t, View.OnClickListener l) {
        Button b = new Button(this); b.setText(t); b.setOnClickListener(l); return b;
    }

    private Set<Integer> runningTabs() {
        Set<Integer> out = new HashSet<>();
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
        if (ps != null) for (ActivityManager.RunningAppProcessInfo p : ps) {
            int i = p.processName.lastIndexOf(":tab");
            if (i >= 0) try { out.add(Integer.parseInt(p.processName.substring(i + 4))); } catch (Exception ignored) {}
        }
        return out;
    }

    private void rebuild() {
        container.removeAllViews();
        Set<Integer> running = runningTabs();
        GridLayout grid = null;
        if (gridMode) {
            grid = new GridLayout(this); grid.setColumnCount(3);
            container.addView(grid);
        }
        for (int tab = 1; tab <= MAX_TABS; tab++) {
            final int t = tab;
            String name = prefs.getString("tab_name_" + t, null);
            String path = prefs.getString("tab_path_" + t, null);
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(16, 16, 16, 16);
            card.setBackgroundColor(Color.rgb(32, 40, 58));
            TextView label = new TextView(this);
            label.setTextColor(Color.WHITE); label.setTextSize(16);
            label.setText("Tab " + t + (name == null ? " — kosong" :
                    "\n" + name + (running.contains(t) ? "\n● berjalan" : "\n○ berhenti")));
            card.addView(label);
            LinearLayout row = new LinearLayout(this);
            if (name == null) {
                row.addView(btn("+ Tambah game", v -> pickGame(t)));
            } else {
                row.addView(btn(running.contains(t) ? "Buka tab" : "Jalankan", v -> {
                    Config.startAppTab(this, name, path, t);
                }));
                row.addView(btn("Hapus", v -> {
                    prefs.edit().remove("tab_name_" + t).remove("tab_path_" + t).apply(); rebuild();
                }));
            }
            card.addView(row);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(12, 12, 12, 0);
            if (grid != null) {
                GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
                glp.width = getResources().getDisplayMetrics().widthPixels / 3 - 24;
                glp.setMargins(8, 8, 8, 8);
                grid.addView(card, glp);
            } else container.addView(card, lp);
        }
        TextView foot = new TextView(this);
        foot.setTextColor(Color.GRAY); foot.setPadding(24, 16, 24, 32);
        foot.setText("Tiap tab proses sendiri, game tetap jalan saat pindah tab. " +
                "Keypad virtual tersedia di dalam game. Basis: J2ME Loader (Apache-2.0).");
        container.addView(foot);
    }

    private void pickGame(int tab) {
        List<String> names = new ArrayList<>(); List<String> paths = new ArrayList<>();
        try {
            File dir = new File(Config.getAppDir());
            File[] kids = dir.listFiles();
            if (kids != null) for (File k : kids) if (k.isDirectory()) {
                names.add(k.getName()); paths.add(k.getAbsolutePath());
            }
        } catch (Exception ignored) {}
        if (names.isEmpty()) {
            Toast.makeText(this, "Belum ada game terpasang, pasang JAR dari katalog dulu", Toast.LENGTH_LONG).show();
            startActivity(new Intent(this, MainActivity.class));
            return;
        }
        new AlertDialog.Builder(this).setTitle("Pilih game untuk Tab " + tab)
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    prefs.edit().putString("tab_name_" + tab, names.get(which))
                            .putString("tab_path_" + tab, paths.get(which)).apply();
                    rebuild();
                    Config.startAppTab(this, names.get(which), paths.get(which), tab);
                }).show();
    }

    private void proxyDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL); form.setPadding(32, 16, 32, 0);
        EditText host = field(form, "Host proxy", prefs.getString("proxy_host", ""));
        EditText port = field(form, "Port", prefs.getString("proxy_port", ""));
        EditText user = field(form, "Username (opsional)", prefs.getString("proxy_user", ""));
        EditText pass = field(form, "Password (opsional)", prefs.getString("proxy_pass", ""));
        new AlertDialog.Builder(this).setTitle("Pengaturan Proxy")
                .setView(form)
                .setPositiveButton("Simpan", (d, w) -> {
                    prefs.edit().putString("proxy_host", host.getText().toString().trim())
                            .putString("proxy_port", port.getText().toString().trim())
                            .putString("proxy_user", user.getText().toString().trim())
                            .putString("proxy_pass", pass.getText().toString()).apply();
                    Toast.makeText(this, "Proxy disimpan, berlaku untuk tab yang dibuka berikutnya", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Batal", null).show();
    }

    private EditText field(LinearLayout parent, String hint, String value) {
        EditText e = new EditText(this); e.setHint(hint); e.setText(value);
        parent.addView(e); return e;
    }

    private void tick() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            long usedMb = (mi.totalMem - mi.availMem) / 1048576;
            long totalMb = mi.totalMem / 1048576;
            String cpu = "?";
            try (BufferedReader br = new BufferedReader(new FileReader("/proc/stat"))) {
                String[] p = br.readLine().trim().split("\\s+");
                long idle = Long.parseLong(p[4]);
                long total = 0; for (int i = 1; i < p.length; i++) total += Long.parseLong(p[i]);
                if (lastCpuTotal > 0 && total > lastCpuTotal) {
                    long dTotal = total - lastCpuTotal, dIdle = idle - lastCpuIdle;
                    cpu = Math.round(100.0 * (dTotal - dIdle) / dTotal) + "%";
                }
                lastCpuTotal = total; lastCpuIdle = idle;
            } catch (Exception ignored) {}
            stats.setText("RAM " + usedMb + "/" + totalMb + " MB · CPU " + cpu +
                    " · Tab berjalan " + runningTabs().size() + "/" + MAX_TABS);
        } catch (Exception ignored) {}
        handler.postDelayed(this::tick, 2000);
    }

    @Override protected void onResume() { super.onResume(); rebuild(); }
    @Override protected void onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy(); }
}
