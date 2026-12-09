package id.laravelia.hafizh;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Menerima dokumen dari aplikasi lain (WhatsApp: "Buka dengan" / "Bagikan" → Hafizh) atau dari tombol
 * "Buka file" di layar utama, mengunggahnya ke server Liliya di STB, lalu menampilkannya lewat penampil
 * /hafizh/docs/{id} (LibreOffice + pdf.js) tanpa iklan, tanpa login (lihat Access). Dokumen yang sudah ada di riwayat dibuka langsung lewat
 * EXTRA_DOC_ID tanpa diunggah ulang. Saat ditutup atau tombol kembali ditekan, layar ini menuju beranda lebih dulu bila dibuka dari aplikasi luar.
 */
public class DocumentActivity extends Activity {

    /** Id dokumen di server (dari riwayat layar utama): langsung buka penampil tanpa unggah. */
    static final String EXTRA_DOC_ID = "id.laravelia.hafizh.DOC_ID";
    static final String EXTRA_DOC_NAME = "id.laravelia.hafizh.DOC_NAME";
    static final String EXTRA_FROM_HOME = "id.laravelia.hafizh.FROM_HOME";

    private static final long MAX_BYTES = 50L * 1024 * 1024;   // sama dengan batas server (docs.max_upload_mb)

    private static final Set<String> WORD = new HashSet<>(Arrays.asList("doc", "docx", "docm", "dot", "dotx", "odt", "ott", "rtf", "txt"));
    private static final Set<String> SHEET = new HashSet<>(Arrays.asList("xls", "xlsx", "xlsm", "xlsb", "ods", "csv", "tsv"));
    private static final Set<String> SLIDES = new HashSet<>(Arrays.asList("ppt", "pptx", "pptm", "pps", "ppsx", "odp"));
    private static final Set<String> IMAGE = new HashSet<>(Arrays.asList("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff"));

    private FrameLayout root;
    private WebView webView;
    private View card;
    private TextView badge, nameView, statusView;
    private ProgressBar progress;
    private Button primaryBtn, secondaryBtn;

    private Uri docUri;
    private String docName = "dokumen";
    private String docMime;
    private long docSize = -1;
    private String base;
    private volatile boolean cancelled;
    private boolean viewerShown;
    private boolean fromHome;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        fromHome = getIntent() != null && getIntent().getBooleanExtra(EXTRA_FROM_HOME, false);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#F3F6FB"));
        root.setFitsSystemWindows(true);
        setContentView(root);

        webView = new WebView(this);
        webView.setVisibility(View.GONE);
        root.addView(webView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setupWebView();
        buildCard();

        String existingId = getIntent() != null ? getIntent().getStringExtra(EXTRA_DOC_ID) : null;
        if (existingId != null && existingId.matches("[A-Za-z0-9_-]{1,64}")) {
            String n = getIntent().getStringExtra(EXTRA_DOC_NAME);
            if (n != null) docName = n;
            showProgress("Membuka dokumen…", -1);
            new Thread(() -> {
                base = ServerRoute.resolveBlocking(this);
                ui(() -> openViewer(existingId));
            }).start();
            return;
        }

        if (!readIntent(getIntent())) {
            showProblem("Tidak ada dokumen", "Buka dokumen dari WhatsApp, lalu pilih Buka dengan → Hafizh.", false);
            return;
        }
        start(true);
    }

    // ---------------- Dokumen dari intent ----------------

    private boolean readIntent(Intent intent) {
        if (intent == null) return false;
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            uri = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                    : intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (uri == null) return false;
        // Hanya content:// (SAF/penyedia berkas). file:// bisa menunjuk data privat aplikasi ini.
        if (!"content".equals(uri.getScheme())) return false;
        docUri = uri;
        docMime = intent.getType();
        if (docMime == null || docMime.contains("*")) {
            String t = getContentResolver().getType(uri);
            if (t != null) docMime = t;
        }
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int s = c.getColumnIndex(OpenableColumns.SIZE);
                if (n >= 0 && !c.isNull(n)) docName = c.getString(n);
                if (s >= 0 && !c.isNull(s)) docSize = c.getLong(s);
            }
        } catch (Exception ignored) {
            // Sebagian penyedia tidak mendukung query: pakai nama dari URI
        }
        if ("dokumen".equals(docName) && uri.getLastPathSegment() != null) docName = uri.getLastPathSegment();
        return true;
    }

    private String ext() {
        int dot = docName.lastIndexOf('.');
        return dot >= 0 ? docName.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    // ---------------- Unggah ----------------

    private void start(boolean resolve) {
        cancelled = false;
        if (docSize > MAX_BYTES) {
            showProblem("File terlalu besar", "Maksimal 50 MB. Ukuran file ini " + (docSize / 1048576) + " MB.", false);
            return;
        }
        showProgress("Menghubungkan ke server…", -1);
        new Thread(() -> {
            if (resolve || base == null) base = ServerRoute.resolveBlocking(this);
            File copy = null, small = null;
            try {
                // 1) Salin ke cache sambil menghitung sidik (sha256) isi ASLI
                ui(() -> showProgress("Memeriksa dokumen…", -1));
                copy = new File(getCacheDir(), "kirim-" + System.nanoTime());
                String sha = copyAndHash(copy);
                if (sha == null || cancelled) return;
                docSize = copy.length();

                // 2) Sudah pernah dibuka di HP ini? Langsung tampil tanpa dikirim ulang
                String found = lookup(sha);
                if (cancelled) return;
                if (found != null) {
                    ui(() -> openViewer(found));
                    return;
                }

                // 3) Lewat internet: perkecil gambar di file Office dulu (file asli di HP tidak diubah)
                File toSend = copy;
                boolean viaInternet = !ServerRoute.LAN_URL.equals(base);
                if (viaInternet && OfficeCompactor.supports(ext()) && copy.length() > COMPACT_MIN_BYTES) {
                    ui(() -> showProgress("Memperkecil gambar di dokumen…", -1));
                    small = new File(getCacheDir(), "kecil-" + System.nanoTime());
                    final long before = copy.length();
                    boolean ok = OfficeCompactor.compact(copy, small, (done, total) -> {
                        int pct = total > 0 ? done * 100 / total : -1;
                        ui(() -> showProgress("Memperkecil gambar di dokumen… " + done + "/" + total, pct));
                    });
                    if (cancelled) return;
                    if (ok) {
                        toSend = small;
                        final long after = small.length();
                        ui(() -> Toast.makeText(this, "Ukuran dikirim " + mb(before) + " → " + mb(after), Toast.LENGTH_SHORT).show());
                    }
                }
                upload(toSend, sha);
            } finally {
                if (copy != null) copy.delete();
                if (small != null) small.delete();
            }
        }).start();
    }

    private static final long COMPACT_MIN_BYTES = 2L * 1024 * 1024;

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    /** Menyalin dokumen ke {@code dst} dan mengembalikan sha256 hex; null bila gagal (pesan sudah ditampilkan). */
    private String copyAndHash(File dst) {
        try (InputStream in = getContentResolver().openInputStream(docUri); OutputStream out = new FileOutputStream(dst)) {
            if (in == null) throw new FileNotFoundException();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled) return null;
                total += n;
                if (total > MAX_BYTES) {
                    ui(() -> showProblem("File terlalu besar", "Maksimal 50 MB.", false));
                    return null;
                }
                md.update(buf, 0, n);
                out.write(buf, 0, n);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (SecurityException | FileNotFoundException e) {
            ui(() -> showProblem("File tidak bisa dibaca", "Hafizh tidak mendapat izin membaca file ini. Coba lewat tombol Bagikan di WhatsApp.", false));
        } catch (Exception e) {
            ui(() -> showProblem("File tidak bisa dibaca", String.valueOf(e.getMessage()), true));
        }
        return null;
    }

    /** Id dokumen bila isi yang sama sudah ada di server untuk HP ini; null bila belum (atau server lama). */
    private String lookup(String sha) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + Access.API + "/lookup?sha256=" + sha
                    + "&name=" + URLEncoder.encode(docName, "UTF-8").replace("+", "%20")).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(false);
            Access.addHeaders(this, c);
            c.setRequestProperty("User-Agent", "HafizhAndroid/" + appVersion());
            if (c.getResponseCode() != 200) return null;
            String id = new JSONObject(readBody(c.getInputStream())).optString("id", "");
            return id.matches("[A-Za-z0-9_-]{1,64}") ? id : null;
        } catch (Exception e) {
            return null;    // tidak fatal: lanjut unggah biasa
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void upload(File file, String originalSha) {
        HttpURLConnection c = null;
        try {
            long size = file.length();
            c = (HttpURLConnection) new URL(base + Access.API).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(10000);
            c.setReadTimeout(120000);
            c.setInstanceFollowRedirects(false);
            c.setFixedLengthStreamingMode(size);
            Access.addHeaders(this, c);
            c.setRequestProperty("Content-Type", docMime != null ? docMime : "application/octet-stream");
            c.setRequestProperty("X-Filename", URLEncoder.encode(docName, "UTF-8").replace("+", "%20"));
            c.setRequestProperty("X-Original-Sha256", originalSha);
            c.setRequestProperty("User-Agent", "HafizhAndroid/" + appVersion());

            long sent = 0;
            long started = SystemClock.elapsedRealtime(), lastUi = 0;
            try (InputStream in = new FileInputStream(file); OutputStream out = c.getOutputStream()) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled) return;
                    out.write(buf, 0, n);
                    sent += n;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastUi >= 500 || sent == size) {
                        lastUi = now;
                        int pct = size > 0 ? (int) Math.min(100, sent * 100 / size) : -1;
                        String msg = "Mengirim dokumen… " + pct + "%" + eta(sent, size, now - started);
                        ui(() -> showProgress(msg, pct));
                    }
                }
            }
            ui(() -> showProgress("Menyiapkan dokumen…", -1));

            int code = c.getResponseCode();
            String body = readBody(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (cancelled) return;
            if (code == 403) {
                ui(() -> showProblem("Akses ditolak", "Perbarui aplikasi Hafizh ke versi terbaru.", false));
            } else if (code == 200 || code == 201) {
                String id = new JSONObject(body).getString("id");
                ui(() -> openViewer(id));
            } else {
                String msg = "Server menjawab kode " + code + ".";
                try { msg = new JSONObject(body).optString("error", msg); } catch (Exception ignored) { }
                String m = msg;
                ui(() -> showProblem("Dokumen tidak bisa dibuka", m, code >= 500));
            }
        } catch (Exception e) {
            if (cancelled) return;
            String where = ServerRoute.LAN_URL.equals(base) ? "lewat WiFi rumah" : "lewat internet";
            ui(() -> showProblem("Server tidak terjangkau", "Gagal terhubung ke server " + where + ".\n" + e.getMessage(), true));
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Perkiraan sisa waktu, mis. " · ±2 menit lagi" (kosong di detik-detik awal saat kecepatan belum stabil). */
    static String eta(long sent, long size, long elapsedMs) {
        if (elapsedMs < 3000 || sent <= 0 || sent >= size) return "";
        long left = (long) ((size - sent) * (elapsedMs / (double) sent) / 1000);
        if (left < 60) return " · ±" + Math.max(5, (left + 4) / 5 * 5) + " detik lagi";
        return " · ±" + Math.round(left / 60.0) + " menit lagi";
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

    /**
     * Penampil dimuat di belakang kartu tunggu (INVISIBLE tetap memuat & menjalankan JS). Penampil web
     * meneruskan statusnya lewat LiliyaDoc.loading() dan memanggil LiliyaDoc.shown() saat isi/galat/sandi
     * tampil: jadi hanya ada SATU layar tunggu dari kirim sampai dokumen terbuka.
     */
    private void openViewer(String id) {
        viewerShown = true;
        webRevealed = false;
        bridgeSeen = false;
        showProgress("Membuka dokumen…", -1);
        webView.setVisibility(View.INVISIBLE);
        Access.installCookies(this);
        webView.loadUrl(base + Access.VIEWER + Uri.encode(id) + "?app=1");
    }

    private boolean webRevealed, bridgeSeen;

    private void revealWeb() {
        if (webRevealed || !viewerShown) return;
        webRevealed = true;
        card.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
    }

    // ---------------- Tampilan status (native, tampil instan) ----------------

    private void buildCard() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(28), dp(24), dp(24));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(22));
        box.setBackground(bg);
        box.setElevation(dp(3));

        badge = new TextView(this);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(13);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setGravity(Gravity.CENTER);
        box.addView(badge, new LinearLayout.LayoutParams(dp(60), dp(60)));

        nameView = text(17, "#0F1B33", true);
        nameView.setPadding(0, dp(16), 0, dp(4));
        nameView.setMaxLines(2);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        box.addView(nameView);

        statusView = text(14, "#5B6B86", false);
        box.addView(statusView);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#1E40AF")));
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#1E40AF")));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10));
        lp.topMargin = dp(18);
        box.addView(progress, lp);

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, dp(16), 0, 0);
        secondaryBtn = button("Batal", false);
        primaryBtn = button("Coba lagi", true);
        row.addView(secondaryBtn);
        row.addView(primaryBtn);
        box.addView(row);

        secondaryBtn.setOnClickListener(v -> closeToHome());
        primaryBtn.setOnClickListener(v -> start(true));

        FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(Math.min(dp(380), getResources().getDisplayMetrics().widthPixels - dp(40)),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        card = box;
        root.addView(card, fp);
    }

    private TextView text(int sp, String color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(Color.parseColor(color));
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#0F1B33"));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(Color.parseColor(primary ? "#DBEAFE" : "#FFFFFF"));
        bg.setStroke(dp(1), Color.parseColor(primary ? "#BFD3F5" : "#D6E0EE"));
        b.setBackground(bg);
        b.setPadding(dp(20), 0, dp(20), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        lp.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void paintBadge() {
        String e = ext();
        String color = "#8C8C8C";
        if (WORD.contains(e)) color = "#2B5797";
        else if (SHEET.contains(e)) color = "#1E7145";
        else if (SLIDES.contains(e)) color = "#D04423";
        else if ("pdf".equals(e)) color = "#C9302C";
        else if (IMAGE.contains(e)) color = "#0E7490";
        else if ("epub".equals(e)) color = "#7C3AED";
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(color));
        bg.setCornerRadius(dp(16));
        badge.setBackground(bg);
        badge.setText(e.isEmpty() ? "DOC" : e.toUpperCase(Locale.ROOT).substring(0, Math.min(4, e.length())));
        nameView.setText(docName);
    }

    private void showProgress(String status, int pct) {
        paintBadge();
        card.setVisibility(View.VISIBLE);
        statusView.setText(status);
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(pct < 0);
        if (pct >= 0) progress.setProgress(pct);
        primaryBtn.setVisibility(View.GONE);
        secondaryBtn.setText("Batal");
        secondaryBtn.setVisibility(View.VISIBLE);
    }

    private void showProblem(String title, String message, boolean canRetry) {
        paintBadge();
        if (docUri == null) nameView.setText(title);
        card.setVisibility(View.VISIBLE);
        webView.setVisibility(View.GONE);
        viewerShown = false;    // pesan galat tidak boleh tertimpa penampil yang muncul belakangan
        statusView.setText(docUri == null ? message : title + "\n" + message);
        progress.setVisibility(View.GONE);
        primaryBtn.setVisibility(canRetry ? View.VISIBLE : View.GONE);
        secondaryBtn.setText("Tutup");
        secondaryBtn.setVisibility(View.VISIBLE);
    }

    private void ui(Runnable r) {
        if (!cancelled) runOnUiThread(r);
    }

    // ---------------- WebView (penampil) ----------------

    private void setupWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setSupportMultipleWindows(false);
        s.setUserAgentString(s.getUserAgentString() + " HafizhAndroid/" + appVersion());
        webView.setBackgroundColor(Color.parseColor("#F3F6FB"));
        CookieManager.getInstance().setAcceptCookie(true);
        // Nama "LiliyaDoc" dipakai web/docs.html di server untuk tombol tutup: jangan diganti
        webView.addJavascriptInterface(new Bridge(), "LiliyaDoc");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                Uri server = Uri.parse(base != null ? base : ServerRoute.DEFAULT_URL);
                if (uri.getHost() != null && uri.getHost().equalsIgnoreCase(server.getHost()) && uri.getPort() == server.getPort()) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException e) {
                    Toast.makeText(DocumentActivity.this, "Tidak ada aplikasi untuk membuka link ini", Toast.LENGTH_SHORT).show();
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                // Pengaman: penampil lama/yang gagal memanggil jembatan tetap ditampilkan
                view.postDelayed(() -> { if (!bridgeSeen) revealWeb(); }, 4000);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    showProblem("Server tidak terjangkau", String.valueOf(error.getDescription()), true);
                }
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                req.addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url));
                req.addRequestHeader("User-Agent", userAgent);
                req.setTitle(fileName);
                req.setDescription("Dokumen Hafizh");
                req.setMimeType(mimeType);
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Hafizh/" + fileName);
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(req);
                Toast.makeText(this, "Mengunduh " + fileName, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Gagal mengunduh: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private class Bridge {
        @JavascriptInterface
        public void close() { runOnUiThread(DocumentActivity.this::closeToHome); }

        /** Penampil masih memuat: teruskan ke kartu tunggu native. pct < 0 = tanpa persen. */
        @JavascriptInterface
        public void loading(String text, int pct) {
            runOnUiThread(() -> {
                bridgeSeen = true;
                if (!webRevealed && viewerShown && !cancelled) showProgress(text, Math.min(100, pct));
            });
        }

        /** Isi dokumen (atau pesan galat/permintaan sandi) sudah tampil di penampil. */
        @JavascriptInterface
        public void shown() {
            runOnUiThread(() -> {
                bridgeSeen = true;
                revealWeb();
            });
        }
    }

    private void closeToHome() {
        cancelled = true;
        if (!fromHome) {
            Intent home = new Intent(this, MainActivity.class);
            home.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(home);
        }
        finish();
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "1.0";
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------------- Lifecycle ----------------

    @Override
    public void onBackPressed() {
        String current = webView.getUrl();
        boolean insideArchive = current != null && Uri.parse(current).getQueryParameter("from") != null;
        if (webView.getVisibility() == View.VISIBLE && webView.canGoBack() && (!viewerShown || insideArchive)) {
            // Belum masuk penampil, atau sedang membuka file dari dalam arsip: kembali ke daftar isi
            webView.goBack();
        } else {
            closeToHome();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
    }

    @Override
    protected void onDestroy() {
        cancelled = true;
        webView.destroy();
        super.onDestroy();
    }
}
