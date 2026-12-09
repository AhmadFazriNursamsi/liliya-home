package id.laravelia.budi;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Menu "Pindah ke Google Drive": pilih kelompok file (kamera, WhatsApp, unduhan, screenshot), kirim ke
 * Google Drive lewat STB (WiFi rumah), lalu file di HP dihapus otomatis setelah terbukti tersimpan utuh.
 * Pekerjaannya di DriveMoveService (tetap jalan saat layar mati); layar ini hanya memilih & menampilkan.
 */
public class DriveMoveActivity extends Activity {

    private static final int REQ_PERM = 42;
    private static final long KEEP_RECENT_MS = 30L * 24 * 60 * 60 * 1000;

    private static final int BG = Color.parseColor("#FBF6EE");
    private static final int PEACH = Color.parseColor("#F7996A");
    private static final int BROWN = Color.parseColor("#4A3428");
    private static final int MUTED = Color.parseColor("#8A7566");
    private static final int LINE = Color.parseColor("#F0E4D8");
    private static final int GREEN = Color.parseColor("#2E7D4F");

    /** Kelompok file: label, folder (relatif dari penyimpanan utama), dicentang awal. */
    private static final class Group {
        final String label;
        final String[] dirs;
        boolean on;
        final List<File> files = new ArrayList<>();
        long bytes;
        TextView info;

        Group(String label, boolean on, String... dirs) {
            this.label = label;
            this.on = on;
            this.dirs = dirs;
        }
    }

    private final List<Group> groups = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;
    private int scanToken;

    private Switch keepRecent, deleteAfter;
    private LinearLayout pickBox, runBox, permBox;
    private TextView summary, runTitle, runLine, runCurrent, runMsg;
    private ProgressBar runBar;
    private Button startBtn, stopBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String wa = "Android/media/com.whatsapp/WhatsApp/Media/";
        String wab = "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/";
        groups.add(new Group("Foto & video kamera", true, "DCIM/Camera"));
        groups.add(new Group("Foto WhatsApp", true, wa + "WhatsApp Images", wab + "WhatsApp Business Images"));
        groups.add(new Group("Video WhatsApp", true, wa + "WhatsApp Video", wab + "WhatsApp Business Video"));
        groups.add(new Group("Dokumen WhatsApp", false, wa + "WhatsApp Documents", wab + "WhatsApp Business Documents"));
        groups.add(new Group("Unduhan", true, "Download"));
        groups.add(new Group("Screenshot", true, "Pictures/Screenshots", "DCIM/Screenshots"));
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        tick();
        if (!DriveMoveService.STATE.running) {
            if (hasFileAccess()) {
                permBox.setVisibility(View.GONE);
                scan();
            } else {
                permBox.setVisibility(View.VISIBLE);
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacksAndMessages(null);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ---------------- Tampilan ----------------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        scroll.setFitsSystemWindows(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(8), dp(16), dp(32));
        scroll.addView(col);
        setContentView(scroll);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("←", 24, BROWN, true);
        back.setPadding(dp(8), dp(8), dp(16), dp(8));
        back.setContentDescription("Kembali");
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        bar.addView(text("Pindah ke Google Drive", 20, BROWN, true));
        col.addView(bar);

        TextView intro = text("File dikirim ke Google Drive lewat STB (hanya saat tersambung WiFi rumah). "
                + "Setelah isinya terbukti sama persis di Drive, file di HP dihapus otomatis.", 13, MUTED, false);
        intro.setPadding(dp(4), dp(4), dp(4), 0);
        col.addView(intro);

        permBox = card(col);
        permBox.addView(text("Liliya perlu izin akses file untuk membaca foto, video, dan unduhan di HP.", 14, BROWN, false));
        Button grant = pill("Izinkan akses file", true);
        grant.setOnClickListener(v -> requestFileAccess());
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        gLp.topMargin = dp(10);
        permBox.addView(grant, gLp);
        permBox.setVisibility(View.GONE);

        // Pilihan
        pickBox = card(col);
        pickBox.addView(text("Yang dipindahkan", 15, BROWN, true));
        for (Group g : groups) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(10), 0, dp(2));
            TextView check = text(g.on ? "☑" : "☐", 22, g.on ? PEACH : MUTED, false);
            check.setPadding(0, 0, dp(10), 0);
            row.addView(check);
            LinearLayout t = new LinearLayout(this);
            t.setOrientation(LinearLayout.VERTICAL);
            t.addView(text(g.label, 15, BROWN, false));
            g.info = text("menghitung…", 12, MUTED, false);
            t.addView(g.info);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.setOnClickListener(v -> {
                g.on = !g.on;
                check.setText(g.on ? "☑" : "☐");
                check.setTextColor(g.on ? PEACH : MUTED);
                updateSummary();
            });
            pickBox.addView(row);
        }
        keepRecent = new Switch(this);
        keepRecent.setText("Sisakan file 30 hari terakhir di HP");
        keepRecent.setTextColor(BROWN);
        keepRecent.setChecked(true);
        keepRecent.setPadding(0, dp(16), 0, 0);
        keepRecent.setOnCheckedChangeListener((b, on) -> updateSummary());
        pickBox.addView(keepRecent);
        deleteAfter = new Switch(this);
        deleteAfter.setText("Hapus dari HP setelah tersimpan di Drive");
        deleteAfter.setTextColor(BROWN);
        deleteAfter.setChecked(true);
        deleteAfter.setPadding(0, dp(10), 0, 0);
        pickBox.addView(deleteAfter);

        summary = text("", 14, BROWN, true);
        summary.setPadding(0, dp(16), 0, 0);
        pickBox.addView(summary);
        startBtn = pill("Mulai pindahkan", true);
        startBtn.setOnClickListener(v -> confirmStart());
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        sLp.topMargin = dp(12);
        pickBox.addView(startBtn, sLp);

        // Kemajuan
        runBox = card(col);
        runTitle = text("Sedang memindahkan…", 15, BROWN, true);
        runBox.addView(runTitle);
        runBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        runBar.setMax(1000);
        runBar.setProgressTintList(android.content.res.ColorStateList.valueOf(PEACH));
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12));
        rbLp.topMargin = dp(10);
        runBox.addView(runBar, rbLp);
        runLine = text("", 13, BROWN, false);
        runLine.setPadding(0, dp(8), 0, 0);
        runBox.addView(runLine);
        runCurrent = text("", 12, MUTED, false);
        runCurrent.setMaxLines(1);
        runCurrent.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        runBox.addView(runCurrent);
        runMsg = text("", 13, MUTED, false);
        runMsg.setPadding(0, dp(8), 0, 0);
        runBox.addView(runMsg);
        stopBtn = pill("Berhenti", false);
        stopBtn.setOnClickListener(v -> DriveMoveService.requestStop());
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        stLp.topMargin = dp(10);
        runBox.addView(stopBtn, stLp);
        runBox.setVisibility(View.GONE);

        TextView foot = text("Bisa ditinggal: proses tetap jalan walau layar mati (lihat notifikasi). "
                + "Kecepatan mengikuti internet rumah, sekitar 6 GB per jam. "
                + "File yang sudah ada di Drive dilewati, jadi aman dimulai ulang.", 12, MUTED, false);
        foot.setPadding(dp(4), dp(16), dp(4), 0);
        col.addView(foot);
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(16));
        c.setBackground(round(Color.WHITE, 18, LINE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        parent.addView(c, lp);
        return c;
    }

    // ---------------- Pindai ----------------

    private void scan() {
        int token = ++scanToken;
        startBtn.setEnabled(false);
        new Thread(() -> {
            File root = Environment.getExternalStorageDirectory();
            for (Group g : groups) {
                List<File> found = new ArrayList<>();
                long sum = 0;
                for (String d : g.dirs) {
                    ArrayDeque<File> stack = new ArrayDeque<>();
                    stack.push(new File(root, d));
                    while (!stack.isEmpty()) {
                        if (destroyed || token != scanToken) return;
                        File[] kids = stack.pop().listFiles();
                        if (kids == null) continue;
                        for (File k : kids) {
                            String n = k.getName();
                            if (n.startsWith(".")) continue;   // .nomedia, .trashed-*, .Statuses, .thumbnails
                            if (k.isDirectory()) stack.push(k);
                            else if (k.length() > 0) {
                                found.add(k);
                                sum += k.length();
                            }
                        }
                    }
                }
                long s = sum;
                runOnUiThread(() -> {
                    if (token != scanToken) return;
                    g.files.clear();
                    g.files.addAll(found);
                    g.bytes = s;
                    updateSummary();
                });
            }
            runOnUiThread(() -> { if (token == scanToken) startBtn.setEnabled(true); });
        }, "drive-scan").start();
    }

    private List<File> chosen() {
        List<File> out = new ArrayList<>();
        long cutoff = System.currentTimeMillis() - KEEP_RECENT_MS;
        for (Group g : groups) {
            if (!g.on) continue;
            for (File f : g.files) {
                if (keepRecent.isChecked() && f.lastModified() > cutoff) continue;
                out.add(f);
            }
        }
        return out;
    }

    private void updateSummary() {
        long cutoff = System.currentTimeMillis() - KEEP_RECENT_MS;
        for (Group g : groups) {
            if (g.info == null) continue;
            int n = 0;
            long b = 0;
            for (File f : g.files) {
                if (keepRecent.isChecked() && f.lastModified() > cutoff) continue;
                n++;
                b += f.length();
            }
            g.info.setText(n + " file · " + StorageActivity.human(b));
        }
        List<File> c = chosen();
        long sum = 0;
        for (File f : c) sum += f.length();
        summary.setText("Total: " + c.size() + " file · " + StorageActivity.human(sum) + estimate(sum));
    }

    /** Perkiraan waktu dengan kecepatan unggah internet rumah ±1,7 MB/detik (diukur 9 Des 2026). */
    private static String estimate(long bytes) {
        if (bytes <= 0) return "";
        long sec = bytes / (1700L * 1024);
        if (sec < 60) return " · ±1 menit";
        if (sec < 3600) return " · ±" + Math.round(sec / 60.0) + " menit";
        return " · ±" + Math.round(sec / 3600.0) + " jam";
    }

    // ---------------- Mulai ----------------

    private void confirmStart() {
        List<File> files = chosen();
        if (files.isEmpty()) {
            Toast.makeText(this, "Tidak ada file yang dipilih", Toast.LENGTH_SHORT).show();
            return;
        }
        long sum = 0;
        for (File f : files) sum += f.length();
        long total = sum;
        startBtn.setEnabled(false);
        startBtn.setText("Memeriksa WiFi rumah…");
        new Thread(() -> {
            boolean home = ServerRoute.isServerReachable(ServerRoute.LAN_URL);
            runOnUiThread(() -> {
                startBtn.setEnabled(true);
                startBtn.setText("Mulai pindahkan");
                if (destroyed) return;
                if (!home) {
                    new AlertDialog.Builder(this).setTitle("Belum di WiFi rumah")
                            .setMessage("Pindah ke Google Drive hanya bisa saat HP tersambung WiFi rumah (lewat STB). "
                                    + "Sambungkan dulu, lalu coba lagi.")
                            .setPositiveButton("Oke", null).show();
                    return;
                }
                String del = deleteAfter.isChecked()
                        ? "Setelah tiap file terbukti tersimpan utuh di Drive, file itu dihapus dari HP."
                        : "File di HP tidak dihapus.";
                new AlertDialog.Builder(this)
                        .setTitle("Pindahkan " + files.size() + " file (" + StorageActivity.human(total) + ")?")
                        .setMessage("Tujuan: Google Drive, folder \"HP Liliya\".\n" + del + "\nPerkiraan waktu" + estimate(total).replace(" · ", " ") + ".")
                        .setNegativeButton("Batal", null)
                        .setPositiveButton("Mulai", (d, w) -> start(files))
                        .show();
            });
        }).start();
    }

    private void start(List<File> files) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 43);
        }
        List<String> paths = new ArrayList<>();
        for (File f : files) paths.add(f.getAbsolutePath());
        DriveMoveService.start(this, paths, deleteAfter.isChecked());
        handler.postDelayed(this::tick, 300);
    }

    /** Perbarui tampilan kemajuan tiap detik selama layanan berjalan. */
    private void tick() {
        handler.removeCallbacksAndMessages(null);
        DriveMoveService.State s = DriveMoveService.STATE;
        if (s.running || s.finished) {
            runBox.setVisibility(View.VISIBLE);
            pickBox.setVisibility(s.running ? View.GONE : View.VISIBLE);
            long total = Math.max(1, s.bytesTotal.get());
            runBar.setProgress((int) (s.bytesDone.get() * 1000 / total));
            runLine.setText(DriveMoveService.progressLine()
                    + (s.freed.get() > 0 ? "\nDibebaskan dari HP: " + StorageActivity.human(s.freed.get()) : ""));
            runCurrent.setText(s.running && !s.current.isEmpty() ? "Sekarang: " + s.current : "");
            runMsg.setText(s.message);
            runTitle.setText(s.running ? "Sedang memindahkan…" : "Selesai");
            runTitle.setTextColor(s.running ? BROWN : GREEN);
            stopBtn.setVisibility(s.running ? View.VISIBLE : View.GONE);
            if (!s.running && s.finished && hasFileAccess()) {
                s.finished = false;   // hasil sudah ditampilkan sekali; pindai ulang sisa file
                scan();
            }
        }
        if (s.running) handler.postDelayed(this::tick, 1000);
    }

    // ---------------- Izin ----------------

    private boolean hasFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (ActivityNotFoundException e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERM && hasFileAccess()) {
            permBox.setVisibility(View.GONE);
            scan();
        }
    }

    // ---------------- Pembantu ----------------

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button pill(String label, boolean primary) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextColor(primary ? Color.WHITE : BROWN);
        b.setBackground(round(primary ? PEACH : Color.WHITE, 999, primary ? 0 : LINE));
        b.setPadding(dp(18), 0, dp(18), 0);
        return b;
    }

    private GradientDrawable round(int color, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
