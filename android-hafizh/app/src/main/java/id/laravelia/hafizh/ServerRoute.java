package id.laravelia.hafizh;

import android.content.Context;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Alamat server dokumen (server Liliya di STB): langsung lewat WiFi rumah bila STB terjangkau
 * (jauh lebih cepat), selain itu lewat Cloudflare.
 */
final class ServerRoute {
    static final String DEFAULT_URL = "https://smarthome.laravelia.my.id";
    static final String LAN_URL = "http://192.168.1.5:8080";

    private ServerRoute() { }

    /** Alamat yang dipakai sekarang. Memeriksa jaringan, jadi jangan dipanggil di UI thread. */
    static String resolveBlocking(Context context) {
        return isServerReachable(LAN_URL) ? LAN_URL : DEFAULT_URL;
    }

    static boolean isServerReachable(String base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/").openConnection();
            c.setConnectTimeout(1200);
            c.setReadTimeout(1500);
            c.setInstanceFollowRedirects(false);
            if (c.getResponseCode() != 200) return false;
            // Server Liliya asli menyertakan header ini; server lain di LAN tidak
            if (!"1".equals(c.getHeaderField("X-Liliya-Hub"))) return false;
            // Pastikan benar-benar server Liliya, bukan perangkat lain yang kebetulan memakai IP sama
            byte[] buf = new byte[2048];
            try (InputStream in = c.getInputStream()) {
                int n = in.read(buf);
                return n > 0 && new String(buf, 0, n, "UTF-8").contains("Liliya");
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
