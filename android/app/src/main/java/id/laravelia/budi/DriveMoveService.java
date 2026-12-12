package id.laravelia.budi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaScannerConnection;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.webkit.CookieManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Memindahkan file HP ke Google Drive lewat STB (lihat core/drive_move.py), berjalan sebagai layanan latar
 * (notifikasi) supaya tetap jalan saat layar mati. Hanya di WiFi rumah. File di HP dihapus HANYA setelah STB
 * menjawab ok = md5 HP, STB, dan Google Drive cocok.
 */
public class DriveMoveService extends Service {

    private static final String CHANNEL = "drive_move";
    private static final int NOTIF_ID = 4711;
    private static final int WORKERS = 4;   // sama dengan drive_move.parallel di STB

    /** Keadaan untuk layar DriveMoveActivity (dibaca berkala). */
    static final class State {
        volatile boolean running, finished;
        volatile String current = "", message = "";
        final AtomicInteger total = new AtomicInteger(), done = new AtomicInteger(),
                skipped = new AtomicInteger(), failed = new AtomicInteger(), undeleted = new AtomicInteger(),
                hidden = new AtomicInteger();
        final AtomicLong bytesTotal = new AtomicLong(), bytesDone = new AtomicLong(), freed = new AtomicLong();
        volatile long startedAt;
    }

    static final State STATE = new State();
    private static volatile boolean stopRequested;
    private static final List<String> PENDING = Collections.synchronizedList(new ArrayList<>());
    private static volatile boolean pendingDelete = true;

    private final ConcurrentLinkedQueue<File> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger netFailures = new AtomicInteger();
    private final List<String> deletedPaths = Collections.synchronizedList(new ArrayList<>());
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private String deviceName;
    private boolean deleteAfter;

    /** Mulai memindahkan daftar file (path absolut). */
    static void start(Context ctx, List<String> paths, boolean deleteAfterUpload) {
        if (STATE.running) return;
        PENDING.clear();
        PENDING.addAll(paths);
        pendingDelete = deleteAfterUpload;
        Intent i = new Intent(ctx, DriveMoveService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    static void requestStop() {
        stopRequested = true;
        STATE.message = "Berhenti setelah file yang sedang dikirim…";
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        createChannel();
        Notification n = notification("Menyiapkan…", 0, 0);
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTIF_ID, n);
        if (STATE.running) return START_NOT_STICKY;

        List<String> paths;
        synchronized (PENDING) {
            paths = new ArrayList<>(PENDING);
            PENDING.clear();
        }
        if (paths.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        deleteAfter = pendingDelete;
        stopRequested = false;
        STATE.running = true;
        STATE.finished = false;
        STATE.message = "";
        STATE.current = "";
        STATE.total.set(0);
        STATE.done.set(0);
        STATE.skipped.set(0);
        STATE.failed.set(0);
        STATE.undeleted.set(0);
        STATE.hidden.set(0);
        STATE.bytesDone.set(0);
        STATE.freed.set(0);
        long sum = 0;
        for (String p : paths) {
            File f = new File(p);
            queue.add(f);
            sum += f.length();
        }
        STATE.total.set(queue.size());
        STATE.bytesTotal.set(sum);
        STATE.startedAt = SystemClock.elapsedRealtime();
        deviceName = deviceName();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "liliya:drive-move");
        wake.acquire(24 * 60 * 60 * 1000L);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "liliya:drive-move");
            wifi.acquire();
        }

        new Thread(this::run, "drive-move").start();
        return START_NOT_STICKY;
    }

    private void run() {
        if (!ServerRoute.isLiliyaReachable(ServerRoute.LAN_URL)) {
            finish("Tidak tersambung ke WiFi rumah. Sambungkan dulu, lalu mulai lagi.");
            return;
        }
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < WORKERS; i++) {
            Thread t = new Thread(this::work, "drive-move-" + i);
            threads.add(t);
            t.start();
        }
        Thread ticker = new Thread(() -> {
            while (STATE.running) {
                updateNotification();
                SystemClock.sleep(1500);
            }
        }, "drive-move-ui");
        ticker.start();
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (!deletedPaths.isEmpty()) {
            // Perbarui Galeri agar foto/video yang sudah dipindah tidak muncul lagi
            MediaScannerConnection.scanFile(this, deletedPaths.toArray(new String[0]), null, null);
        }
        String summary;
        if (netFailures.get() >= 3) summary = "Koneksi ke STB terputus. Mulai lagi saat di WiFi rumah (yang sudah pindah dilewati).";
        else if (stopRequested) summary = "Dihentikan.";
        else summary = "Selesai.";
        finish(summary);
    }

    private void work() {
        File f;
        while (!stopRequested && netFailures.get() < 3 && (f = queue.poll()) != null) {
            STATE.current = f.getName();
            try {
                moveOne(f);
                netFailures.set(0);
            } catch (java.io.IOException e) {
                netFailures.incrementAndGet();
                STATE.failed.incrementAndGet();
                STATE.message = f.getName() + ": " + e.getMessage();
            } catch (Exception e) {
                STATE.failed.incrementAndGet();
                STATE.message = f.getName() + ": " + e.getMessage();
            }
            STATE.done.incrementAndGet();
        }
    }

    private void moveOne(File f) throws Exception {
        // Sampah Galeri (.trashed-*), file yang masih ditulis (.pending-*) dan file tersembunyi lain tidak
        // dipindah; daftar "File besar" di Bersihkan Memori ikut menampilkannya
        if (f.getName().startsWith(".")) {
            STATE.hidden.incrementAndGet();
            STATE.bytesDone.addAndGet(f.length());   // agar bilah kemajuan tetap penuh
            return;
        }
        if (!f.exists() || !f.isFile()) {
            STATE.skipped.incrementAndGet();
            return;
        }
        long size = f.length();
        String rel = deviceName + "/" + friendlyPath(f);
        String md5 = md5(f);

        // Sudah ada di Drive dengan isi sama? Tidak perlu kirim lagi
        String state = check(rel, size, md5);
        if ("same".equals(state)) {
            STATE.skipped.incrementAndGet();
            STATE.bytesDone.addAndGet(size);
            removeLocal(f, size);
            return;
        }

        HttpURLConnection c = (HttpURLConnection) new URL(ServerRoute.LAN_URL + "/api/drive/upload").openConnection();
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(10000);
            c.setReadTimeout(10 * 60 * 1000);
            c.setFixedLengthStreamingMode(size);
            addSession(c);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setRequestProperty("X-Path", URLEncoder.encode(rel, "UTF-8").replace("+", "%20"));
            c.setRequestProperty("X-Md5", md5);
            c.setRequestProperty("X-Mtime", String.valueOf(f.lastModified()));
            if ("absent".equals(state)) c.setRequestProperty("X-Checked", "absent");
            try (InputStream in = new FileInputStream(f); OutputStream out = c.getOutputStream()) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    STATE.bytesDone.addAndGet(n);
                }
            }
            int code = c.getResponseCode();
            String body = read(code >= 400 ? c.getErrorStream() : c.getInputStream());
            JSONObject j = new JSONObject(body.isEmpty() ? "{}" : body);
            if (code == 200 && j.optBoolean("ok")) {
                removeLocal(f, size);
            } else {
                STATE.failed.incrementAndGet();
                STATE.message = f.getName() + ": " + j.optString("error", "kode " + code);
                if (code == 403 || code == 503) stopRequested = true;   // bukan WiFi rumah / fitur mati
            }
        } finally {
            c.disconnect();
        }
    }

    private String check(String rel, long size, String md5) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(ServerRoute.LAN_URL + "/api/drive/check?path="
                + URLEncoder.encode(rel, "UTF-8").replace("+", "%20") + "&size=" + size + "&md5=" + md5).openConnection();
        try {
            c.setConnectTimeout(10000);
            c.setReadTimeout(60000);
            addSession(c);
            int code = c.getResponseCode();
            String body = read(code >= 400 ? c.getErrorStream() : c.getInputStream());
            JSONObject j = new JSONObject(body.isEmpty() ? "{}" : body);
            if (code != 200) {
                if (code == 403 || code == 503) stopRequested = true;
                throw new IllegalStateException(j.optString("error", "kode " + code));
            }
            return j.optString("state", "absent");
        } finally {
            c.disconnect();
        }
    }

    private void removeLocal(File f, long size) {
        if (!deleteAfter) return;
        if (f.delete()) {
            STATE.freed.addAndGet(size);
            deletedPaths.add(f.getAbsolutePath());
        } else if (f.exists()) {
            STATE.undeleted.incrementAndGet();
        }
    }

    private void addSession(HttpURLConnection c) {
        try {
            String cookie = CookieManager.getInstance().getCookie(ServerRoute.LAN_URL);
            if (cookie != null) c.setRequestProperty("Cookie", cookie);
        } catch (Exception ignored) {
            // WebView belum siap: di WiFi rumah tidak perlu login
        }
        c.setRequestProperty("User-Agent", "BudiAndroid/drive-move");
    }

    // ---------------- Nama & path ----------------

    /** Path di Drive yang mudah dibaca: Kamera/..., WhatsApp/Foto/..., Unduhan/..., Screenshot/... */
    static String friendlyPath(File f) {
        String root = Environment.getExternalStorageDirectory().getAbsolutePath() + "/";
        String p = f.getAbsolutePath();
        String rel = p.startsWith(root) ? p.substring(root.length()) : f.getName();
        String[][] map = {
                {"Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/", "WhatsApp/Foto/"},
                {"Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video/", "WhatsApp/Video/"},
                {"Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents/", "WhatsApp/Dokumen/"},
                {"Android/media/com.whatsapp/WhatsApp/Media/", "WhatsApp/"},
                {"Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images/", "WhatsApp Bisnis/Foto/"},
                {"Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Video/", "WhatsApp Bisnis/Video/"},
                {"Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Documents/", "WhatsApp Bisnis/Dokumen/"},
                {"Android/media/com.whatsapp.w4b/WhatsApp Business/Media/", "WhatsApp Bisnis/"},
                {"DCIM/Camera/", "Kamera/"},
                {"DCIM/Screenshots/", "Screenshot/"},
                {"Pictures/Screenshots/", "Screenshot/"},
                {"Download/", "Unduhan/"},
        };
        for (String[] m : map) {
            if (rel.startsWith(m[0])) return m[1] + rel.substring(m[0].length());
        }
        return rel;
    }

    private String deviceName() {
        String n = null;
        try {
            n = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        } catch (Exception ignored) {
            // pakai model
        }
        if (n == null || n.trim().isEmpty()) n = Build.MANUFACTURER + " " + Build.MODEL;
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        return n.isEmpty() ? "HP" : n;
    }

    // ---------------- Pembantu ----------------

    private static String md5(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
        return hex.toString();
    }

    private static String read(InputStream in) {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    static String progressLine() {
        State s = STATE;
        String line = s.done.get() + "/" + s.total.get() + " file · " + StorageActivity.human(s.bytesDone.get())
                + " / " + StorageActivity.human(s.bytesTotal.get());
        long el = SystemClock.elapsedRealtime() - s.startedAt;
        long doneB = s.bytesDone.get(), left = s.bytesTotal.get() - doneB;
        if (s.running && el > 15000 && doneB > 0 && left > 0) {
            long sec = (long) (left * (el / (double) doneB) / 1000);
            line += sec >= 3600 ? " · sisa ±" + Math.round(sec / 3600.0) + " jam" : " · sisa ±" + Math.max(1, Math.round(sec / 60.0)) + " menit";
        }
        return line;
    }

    private void updateNotification() {
        State s = STATE;
        long total = Math.max(1, s.bytesTotal.get());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, notification(progressLine(), (int) (s.bytesDone.get() * 1000 / total), 1000));
    }

    private void finish(String summary) {
        State s = STATE;
        String text = summary + " " + Math.max(0, s.done.get() - s.failed.get() - s.hidden.get()) + " file tersimpan di Drive"
                + (deleteAfter ? ", " + StorageActivity.human(s.freed.get()) + " dibebaskan" : "")
                + (s.failed.get() > 0 ? ", " + s.failed.get() + " gagal" : "")
                + (s.hidden.get() > 0 ? ", " + s.hidden.get() + " file Sampah/tersembunyi dilewati" : "") + "."
                + (s.undeleted.get() > 0 ? " " + s.undeleted.get() + " file sudah aman di Drive tapi gagal dihapus dari HP"
                        + " (cek izin \"Akses semua file\" untuk Liliya)." : "");
        s.message = text;
        s.running = false;
        s.finished = true;
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        stopForeground(true);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b = builder().setContentTitle("Pindah ke Google Drive").setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setOngoing(false);
        nm.notify(NOTIF_ID + 1, b.build());
        stopSelf();
    }

    private Notification notification(String text, int progress, int max) {
        Notification.Builder b = builder().setContentTitle("Memindahkan ke Google Drive").setContentText(text)
                .setOngoing(true).setOnlyAlertOnce(true);
        if (max > 0) b.setProgress(max, progress, false);
        else b.setProgress(0, 0, true);
        return b.build();
    }

    private Notification.Builder builder() {
        Intent open = new Intent(this, DriveMoveActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_upload).setContentIntent(pi);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Pindah ke Google Drive", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        super.onDestroy();
    }
}
