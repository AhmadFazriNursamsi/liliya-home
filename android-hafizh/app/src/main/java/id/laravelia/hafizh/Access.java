package id.laravelia.hafizh;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.webkit.CookieManager;

import java.net.HttpURLConnection;
import java.security.SecureRandom;

/**
 * Akses ke server dokumen tanpa login:
 * - kunci aplikasi (BuildConfig.APP_KEY, ditanam saat build dari secret CI HAFIZH_APP_KEY), dan
 * - kunci acak per HP, dibuat saat aplikasi pertama dibuka. Kunci ini = "ruang dokumen" HP ini:
 *   dokumen HP lain tidak terlihat. Tidak ikut dicadangkan (lihat data_extraction_rules.xml).
 * Pemanggilan native memakai header, WebView penampil memakai cookie (path /hafizh saja).
 */
final class Access {
    static final String API = "/hafizh/api/docs";
    static final String VIEWER = "/hafizh/docs/";

    private static final String PREFS = "hafizh";
    private static final String KEY_DEVICE = "device_key";

    private Access() { }

    static synchronized String deviceKey(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String key = p.getString(KEY_DEVICE, null);
        if (key == null) {
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            key = Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            p.edit().putString(KEY_DEVICE, key).commit();
        }
        return key;
    }

    static void addHeaders(Context context, HttpURLConnection c) {
        c.setRequestProperty("X-Hafizh-App", BuildConfig.APP_KEY);
        c.setRequestProperty("X-Hafizh-Device", deviceKey(context));
    }

    /** Cookie untuk WebView penampil, di kedua alamat server (WiFi rumah & internet). */
    static void installCookies(Context context) {
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        String device = deviceKey(context);
        for (String base : new String[]{ServerRoute.DEFAULT_URL, ServerRoute.LAN_URL}) {
            String secure = base.startsWith("https://") ? "; Secure" : "";
            cm.setCookie(base, "hafizh_app=" + BuildConfig.APP_KEY + "; Path=/hafizh; HttpOnly" + secure);
            cm.setCookie(base, "hafizh_device=" + device + "; Path=/hafizh; HttpOnly" + secure);
        }
        cm.flush();
    }
}
