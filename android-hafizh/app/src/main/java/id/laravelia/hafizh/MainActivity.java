package id.laravelia.hafizh;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Layar utama Hafizh: tombol "Buka file dari HP" dan riwayat dokumen yang pernah dibuka
 * (GET /api/docs di server Liliya). Ketuk dokumen = buka lagi tanpa unggah ulang, tekan lama = hapus.
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1;
    private static final String LOGIN_DONE = "/docs/login-ok";

    private static final String[] PICK_TYPES = {
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.oasis.opendocument.text",
            "application/vnd.oasis.opendocument.spreadsheet",
            "application/vnd.oasis.opendocument.presentation",
            "application/rtf", "text/*",
            "application/zip", "application/vnd.rar", "application/x-rar-compressed", "application/x-7z-compressed",
            "application/octet-stream",
    };

    private FrameLayout root;
    private LinearLayout list;
    private TextView listInfo;
    private ProgressBar loading;
    private Button actionBtn;
    private WebView loginView;

    private volatile String base;
    private volatile boolean destroyed;
    private int loadSeq;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CookieManager.getInstance().setAcceptCookie(true);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#F6F1E7"));
        root.setFitsSystemWindows(true);
        setContentView(root);
        buildHome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (loginView == null) loadDocs();
    }

    // ---------------- Tampilan ----------------

    private void buildHome() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(24), dp(20), dp(32));
        scroll.addView(col);
        root.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView title = text("Hafizh", 30, "#0E6B57", true);
        col.addView(title);
        TextView sub = text("Buka Word, Excel, PowerPoint & PDF tanpa iklan", 15, "#5E6B66", false);
        sub.setPadding(0, dp(2), 0, dp(20));
        col.addView(sub);

        Button open = new Button(this);
        open.setText("Buka file dari HP");
        open.setAllCaps(false);
        open.setTextSize(17);
        open.setTypeface(Typeface.DEFAULT_BOLD);
        open.setTextColor(Color.WHITE);
        open.setBackground(round("#0E6B57", 16, null));
        open.setOnClickListener(v -> pickFile());
        col.addView(open, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));

        TextView tip = text("Bisa juga dari WhatsApp: ketuk dokumen → Buka dengan → Hafizh.", 13, "#5E6B66", false);
        tip.setPadding(0, dp(10), 0, dp(26));
        col.addView(tip);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView recent = text("Terakhir dibuka", 18, "#1F2A26", true);
        head.addView(recent, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView refresh = text("Muat ulang", 14, "#0E6B57", true);
        refresh.setPadding(dp(12), dp(8), 0, dp(8));
        refresh.setOnClickListener(v -> loadDocs());
        head.addView(refresh);
        col.addView(head);

        loading = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loading.setIndeterminate(true);
        loading.setIndeterminateTintList(ColorStateList.valueOf(Color.parseColor("#0E6B57")));
        col.addView(loading, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));

        listInfo = text("", 14, "#5E6B66", false);
        listInfo.setPadding(0, dp(12), 0, dp(8));
        col.addView(listInfo);

        actionBtn = new Button(this);
        actionBtn.setAllCaps(false);
        actionBtn.setTextColor(Color.parseColor("#0E6B57"));
        actionBtn.setBackground(round("#FFFFFF", 999, "#0E6B57"));
        actionBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        ap.bottomMargin = dp(8);
        col.addView(actionBtn, ap);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        col.addView(list);

        TextView about = text("Hafizh " + appVersion() + " · dokumen diproses di server rumah (STB) dan dihapus otomatis setelah 30 hari tidak dibuka.", 12, "#8A948F", false);
        about.setPadding(0, dp(28), 0, 0);
        col.addView(about);
    }

    private View docRow(JSONObject d) {
        String id = d.optString("id");
        String name = d.optString("name", "dokumen");
        String ext = d.optString("ext", "");
        String kind = d.optString("kind", "");
        String status = d.optString("status", "");

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.parseColor("#220E6B57")), bg, null));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.bottomMargin = dp(8);
        row.setLayoutParams(rp);

        TextView badge = text(ext.isEmpty() ? "DOC" : ext.toUpperCase(Locale.ROOT).substring(0, Math.min(4, ext.length())), 12, "#FFFFFF", true);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(round(kindColor(kind), 10, null));
        row.addView(badge, new LinearLayout.LayoutParams(dp(46), dp(46)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(12), 0, 0, 0);
        TextView nameView = text(name, 15, "#1F2A26", true);
        nameView.setMaxLines(2);
        nameView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(nameView);
        String meta = kindLabel(kind) + " · " + fmtSize(d.optLong("size")) + " · " + ago(d.optLong("opened"));
        if ("converting".equals(status)) meta = "Sedang disiapkan… · " + meta;
        else if ("error".equals(status)) meta = "Gagal dibuka · " + meta;
        texts.addView(text(meta, 13, "error".equals(status) ? "#B3261E" : "#5E6B66", false));
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        row.setOnClickListener(v -> {
            Intent i = new Intent(this, DocumentActivity.class);
            i.putExtra(DocumentActivity.EXTRA_DOC_ID, id);
            i.putExtra(DocumentActivity.EXTRA_DOC_NAME, name);
            startActivity(i);
        });
        row.setOnLongClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle("Hapus dokumen?")
                    .setMessage(name + "\n\nDokumen dihapus dari server rumah. File asli di HP tidak ikut terhapus.")
                    .setNegativeButton("Batal", null)
                    .setPositiveButton("Hapus", (dlg, w) -> deleteDoc(id))
                    .show();
            return true;
        });
        return row;
    }

    // ---------------- Riwayat dari server ----------------

    private void loadDocs() {
        int seq = ++loadSeq;
        loading.setVisibility(View.VISIBLE);
        actionBtn.setVisibility(View.GONE);
        if (list.getChildCount() == 0) listInfo.setText("Menghubungkan ke server…");
        new Thread(() -> {
            if (base == null) base = ServerRoute.resolveBlocking(this);
            HttpURLConnection c = null;
            try {
                c = open("/api/docs", "GET");
                int code = c.getResponseCode();
                String body = readBody(code >= 400 ? c.getErrorStream() : c.getInputStream());
                if (code == 401) {
                    ui(seq, this::showNeedLogin);
                } else if (code == 200) {
                    JSONArray docs = new JSONObject(body).optJSONArray("docs");
                    ui(seq, () -> showDocs(docs));
                } else {
                    ui(seq, () -> showError("Server menjawab kode " + code + "."));
                }
            } catch (Exception e) {
                base = null;   // coba rute lain (WiFi rumah / internet) di percobaan berikutnya
                ui(seq, () -> showError("Server tidak terjangkau. Periksa koneksi internet."));
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    private void showDocs(JSONArray docs) {
        loading.setVisibility(View.GONE);
        list.removeAllViews();
        int n = docs == null ? 0 : docs.length();
        listInfo.setText(n == 0 ? "Belum ada dokumen. Ketuk \"Buka file dari HP\" untuk mulai." : "Tekan lama untuk menghapus.");
        for (int i = 0; i < n; i++) {
            JSONObject d = docs.optJSONObject(i);
            if (d != null) list.addView(docRow(d));
        }
    }

    private void showNeedLogin() {
        loading.setVisibility(View.GONE);
        list.removeAllViews();
        listInfo.setText("Masuk dulu untuk melihat riwayat dokumen. Membuka file tetap bisa (diminta masuk saat itu).");
        actionBtn.setText("Masuk");
        actionBtn.setOnClickListener(v -> showLogin());
        actionBtn.setVisibility(View.VISIBLE);
    }

    private void showError(String msg) {
        loading.setVisibility(View.GONE);
        listInfo.setText(msg);
        actionBtn.setText("Coba lagi");
        actionBtn.setOnClickListener(v -> loadDocs());
        actionBtn.setVisibility(View.VISIBLE);
    }

    private void deleteDoc(String id) {
        new Thread(() -> {
            HttpURLConnection c = null;
            boolean ok = false;
            try {
                c = open("/api/docs/" + Uri.encode(id), "DELETE");
                ok = c.getResponseCode() == 200;
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
            boolean done = ok;
            runOnUiThread(() -> {
                if (destroyed) return;
                Toast.makeText(this, done ? "Dokumen dihapus" : "Gagal menghapus", Toast.LENGTH_SHORT).show();
                loadDocs();
            });
        }).start();
    }

    private HttpURLConnection open(String path, String method) throws Exception {
        String b = base != null ? base : ServerRoute.DEFAULT_URL;
        HttpURLConnection c = (HttpURLConnection) new URL(b + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false);
        String cookie = CookieManager.getInstance().getCookie(b);
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        c.setRequestProperty("User-Agent", "HafizhAndroid/" + appVersion());
        return c;
    }

    // ---------------- Login (halaman login server di WebView) ----------------

    private void showLogin() {
        String b = base != null ? base : ServerRoute.DEFAULT_URL;
        loginView = new WebView(this);
        WebSettings s = loginView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(s.getUserAgentString() + " HafizhAndroid/" + appVersion());
        loginView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                Uri server = Uri.parse(b);
                return uri.getHost() == null || !uri.getHost().equalsIgnoreCase(server.getHost());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                if (url != null && url.contains(LOGIN_DONE)) closeLogin();
            }
        });
        root.addView(loginView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loginView.loadUrl(b + "/login?next=" + Uri.encode(LOGIN_DONE));
    }

    private void closeLogin() {
        if (loginView == null) return;
        root.removeView(loginView);
        loginView.destroy();
        loginView = null;
        loadDocs();
    }

    // ---------------- Pilih file ----------------

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, PICK_TYPES);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Tidak ada aplikasi pemilih file di HP ini", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        Intent view = new Intent(this, DocumentActivity.class);
        view.setAction(Intent.ACTION_VIEW);
        view.setDataAndType(uri, getContentResolver().getType(uri));
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(view);
    }

    // ---------------- Bantuan ----------------

    @Override
    public void onBackPressed() {
        if (loginView != null) {
            if (loginView.canGoBack()) loginView.goBack();
            else { root.removeView(loginView); loginView.destroy(); loginView = null; }
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (loginView != null) loginView.destroy();
        super.onDestroy();
    }

    private void ui(int seq, Runnable r) {
        runOnUiThread(() -> {
            if (!destroyed && seq == loadSeq) r.run();
        });
    }

    private static String readBody(InputStream in) {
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

    private static String kindColor(String kind) {
        switch (kind) {
            case "word": return "#2B5797";
            case "sheet": return "#1E7145";
            case "slides": return "#D04423";
            case "pdf": return "#C9302C";
            case "archive": return "#7A5C2E";
            default: return "#6B7570";
        }
    }

    private static String kindLabel(String kind) {
        switch (kind) {
            case "word": return "Word";
            case "sheet": return "Excel";
            case "slides": return "PowerPoint";
            case "pdf": return "PDF";
            case "markdown": return "Markdown";
            case "text": return "Teks";
            case "archive": return "Arsip";
            default: return "Dokumen";
        }
    }

    private static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return Math.round(b / 1024.0) + " KB";
        return String.format(Locale.ROOT, "%.1f MB", b / 1048576.0).replace('.', ',');
    }

    private static String ago(long epochSec) {
        if (epochSec <= 0) return "";
        long s = System.currentTimeMillis() / 1000 - epochSec;
        if (s < 60) return "baru saja";
        if (s < 3600) return (s / 60) + " menit lalu";
        if (s < 86400) return (s / 3600) + " jam lalu";
        long d = s / 86400;
        return d == 1 ? "kemarin" : d + " hari lalu";
    }

    private TextView text(String s, int sp, String color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.parseColor(color));
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable round(String fill, int radiusDp, String stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(fill));
        g.setCornerRadius(dp(radiusDp));
        if (stroke != null) g.setStroke(dp(1), Color.parseColor(stroke));
        return g;
    }

    private String appVersion() {
        try {
            return "v" + getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "v1.0";
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
