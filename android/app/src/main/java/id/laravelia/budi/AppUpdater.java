package id.laravelia.budi;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Pemeriksa dan pemasang pembaruan APK Liliya (disalin dari APK Hafizh) langsung dari GitHub Releases
 * tanpa dependensi pihak ketiga.
 */
final class AppUpdater {

    private static final String RELEASES_API = "https://api.github.com/repos/AhmadFazriNursamsi/liliya-home/releases?per_page=15";
    private static final String ALLOWED_DL_PREFIX = "https://github.com/AhmadFazriNursamsi/liliya-home/releases/download/";
    private static final String TAG_PREFIX = "apk-v";
    private static final String ACTION_INSTALL = "id.laravelia.budi.ACTION_INSTALL_UPDATE";

    static final class Release {
        final String version;
        final String apkUrl;
        final long size;

        Release(String version, String apkUrl, long size) {
            this.version = version;
            this.apkUrl = apkUrl;
            this.size = size;
        }
    }

    interface CheckCallback {
        void onResult(Release release);
    }

    interface InstallCallback {
        void onNeedInstallPermission();
        void onProgress(int pct);
        void onPromptShown();
        void onFinished(boolean success, String error);
    }

    private BroadcastReceiver receiver;

    void checkAsync(Context ctx, String currentVersion, CheckCallback cb) {
        final String current = stripV(currentVersion);
        new Thread(() -> {
            Release found = null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(RELEASES_API).openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "LiliyaAndroid/" + current);
                if (c.getResponseCode() == 200) {
                    JSONArray arr = new JSONArray(readUtf8(c.getInputStream()));
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject rel = arr.getJSONObject(i);
                        if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) continue;
                        String tag = rel.optString("tag_name", "");
                        if (!tag.startsWith(TAG_PREFIX)) continue;
                        String remote = tag.substring(TAG_PREFIX.length());
                        if (compareVersion(remote, current) <= 0) break;
                        JSONArray assets = rel.optJSONArray("assets");
                        if (assets == null) continue;
                        for (int j = 0; j < assets.length(); j++) {
                            JSONObject a = assets.getJSONObject(j);
                            String name = a.optString("name", "");
                            String url = a.optString("browser_download_url", "");
                            if (name.endsWith(".apk") && url.startsWith(ALLOWED_DL_PREFIX)) {
                                found = new Release(remote, url, a.optLong("size", -1));
                                break;
                            }
                        }
                        if (found != null) break;
                    }
                }
            } catch (Exception ignored) {
                // Gagal cek jaringan diabaikan diam-diam
            } finally {
                if (c != null) c.disconnect();
            }
            cb.onResult(found);
        }).start();
    }

    void downloadAndInstall(Activity activity, Release release, InstallCallback cb) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            cb.onNeedInstallPermission();
            return;
        }
        cleanup(activity);
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = Build.VERSION.SDK_INT >= 33
                            ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                            : intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) {
                        activity.startActivity(confirm);
                        cb.onPromptShown();
                    } else {
                        cleanup(activity);
                        cb.onFinished(false, "Gagal membuka konfirmasi pemasangan");
                    }
                } else {
                    cleanup(activity);
                    if (status == PackageInstaller.STATUS_SUCCESS) {
                        cb.onFinished(true, null);
                    } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                        cb.onFinished(false, null);
                    } else {
                        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                        cb.onFinished(false, msg != null && !msg.isEmpty() ? msg : "Gagal memasang pembaruan");
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_INSTALL);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(receiver, filter);
        }

        new Thread(() -> {
            HttpURLConnection c = null;
            PackageInstaller.Session session = null;
            try {
                c = openFollowingRedirects(release.apkUrl, 5);
                int code = c.getResponseCode();
                if (code != 200) {
                    throw new IOException("Server unduhan menjawab kode " + code);
                }
                long total = c.getContentLengthLong();
                if (total <= 0) total = release.size;

                PackageInstaller pi = activity.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(activity.getPackageName());
                int sessionId = pi.createSession(params);
                session = pi.openSession(sessionId);

                try (InputStream in = c.getInputStream();
                     OutputStream out = session.openWrite("liliya-update.apk", 0, total > 0 ? total : -1)) {
                    byte[] buf = new byte[32 * 1024];
                    long read = 0;
                    int lastPct = -1;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        read += n;
                        int pct = total > 0 ? (int) Math.min(100, read * 100 / total) : -1;
                        if (pct != lastPct) {
                            lastPct = pct;
                            cb.onProgress(pct);
                        }
                    }
                    session.fsync(out);
                }

                Intent intent = new Intent(ACTION_INSTALL).setPackage(activity.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent piSender = PendingIntent.getBroadcast(activity, sessionId, intent, flags);
                session.commit(piSender.getIntentSender());
                session = null;
            } catch (Exception e) {
                if (session != null) {
                    try { session.abandon(); } catch (Exception ignored) { }
                }
                activity.runOnUiThread(() -> cleanup(activity));
                cb.onFinished(false, e.getMessage() != null ? e.getMessage() : "Gagal mengunduh pembaruan");
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    void cleanup(Activity activity) {
        if (receiver == null) return;
        try {
            activity.unregisterReceiver(receiver);
        } catch (IllegalArgumentException ignored) {
        }
        receiver = null;
    }

    private static HttpURLConnection openFollowingRedirects(String startUrl, int maxRedirects) throws IOException {
        String current = startUrl;
        for (int i = 0; i <= maxRedirects; i++) {
            if (!current.startsWith("https://")) {
                throw new IOException("URL unduhan tidak aman");
            }
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("Redirect tanpa tujuan");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return c;
        }
        throw new IOException("Terlalu banyak pengalihan");
    }

    private static String stripV(String v) {
        if (v == null) return "0";
        return v.startsWith("v") || v.startsWith("V") ? v.substring(1) : v;
    }

    static int compareVersion(String a, String b) {
        String[] pa = stripV(a).split("\\.");
        String[] pb = stripV(b).split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? parsePart(pa[i]) : 0;
            int vb = i < pb.length ? parsePart(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parsePart(String s) {
        int end = 0;
        while (end < s.length() && Character.isDigit(s.charAt(end))) end++;
        if (end == 0) return 0;
        try {
            return Integer.parseInt(s.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String readUtf8(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
