package id.laravelia.budi;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.app.UiModeManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Aplikasi Liliya: membungkus dashboard server BUDI (asisten, saklar rumah & CCTV) dalam WebView,
 * ditambah pengenal suara native Android karena WebView tidak mendukung Web Speech API.
 */
public class MainActivity extends Activity {

    private static final String PREFS = ServerRoute.PREFS;
    private static final String KEY_URL = ServerRoute.KEY_URL;
    private static final String DEFAULT_URL = ServerRoute.DEFAULT_URL;
    private static final String LAN_URL = ServerRoute.LAN_URL;
    private static final int REQ_MIC = 1;
    private static final int REQ_NOTIF = 2;

    private FrameLayout root;
    private WebView webView;
    private View errorView;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private SpeechRecognizer recognizer;
    private MediaRecorder talkRecorder;   // "tahan untuk bicara" ke speaker CCTV
    private File talkFile;
    private boolean callMode;   // panggilan dua arah CCTV: audio dalam mode komunikasi
    private volatile Object talkStreamId;   // bicara langsung: sesi perekam aktif (null = berhenti)
    private PermissionRequest pendingWebPermission;
    private boolean pendingSpeechStart;
    private String activeBase;   // alamat server yang sedang dimuat (WiFi rumah atau Cloudflare)

    // Pembaruan otomatis dari GitHub Releases (apk-v*)
    private static final String KEY_UPDATE_CHECKED = "update_checked_at";
    private static final String KEY_UPDATE_SKIP_VER = "update_skip_version";
    private static final String KEY_UPDATE_SKIP_AT = "update_skip_at";
    private static final long UPDATE_CHECK_EVERY = 30 * 60_000L;     // cek ulang tiap kembali ke aplikasi (maks 1x/30 mnt)
    private static final long UPDATE_SNOOZE = 12 * 3600_000L;       // "Nanti" = tanya lagi 12 jam kemudian
    private final AppUpdater updater = new AppUpdater();
    private AppUpdater.Release pendingUpdate;
    private AlertDialog updateDialog;
    private boolean updating, waitingInstallPermission, destroyed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#FBF6EE"));
        root.setFitsSystemWindows(true);
        setContentView(root);

        webView = new WebView(this);
        root.addView(webView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setupWebView();

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            String link = sharedLink(getIntent());
            String hash = link != null ? "/?unduh=" + Uri.encode(link) + "#unduh"
                    : opensCctv(getIntent()) ? "/#cctv" : "";
            resolveBase(base -> loadBase(base, hash));
        }

        LiliyaMessagingService.createChannels(this);
        requestNotificationPermission();
        initPush();
        checkUpdate(false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // Notifikasi gerakan diketuk saat aplikasi sudah terbuka: langsung ke tab CCTV
        if (opensCctv(intent) && webView != null) {
            webView.evaluateJavascript("window.BudiHome ? BudiHome.setTab('cctv') : (location.hash = 'cctv')", null);
        }
        // Link dibagikan dari TikTok dll. saat aplikasi sudah terbuka: langsung unduh di tab Unduh
        String link = sharedLink(intent);
        if (link != null && webView != null) {
            String q = JSONObject.quote(link);
            webView.evaluateJavascript("window.BudiHome && BudiHome.unduh ? BudiHome.unduh(" + q + ")"
                    + " : location.assign('/?unduh=' + encodeURIComponent(" + q + ") + '#unduh')", null);
        }
    }

    // ---------------- Jalur otomatis: WiFi rumah vs Cloudflare ----------------

    private boolean autoRoute() {
        return ServerRoute.autoRoute(this);
    }

    /**
     * Di rumah, video & data langsung dari STB lewat WiFi (jauh lebih cepat & stabil daripada
     * memutar lewat Cloudflare). Di luar rumah memakai alamat Cloudflare.
     */
    private void resolveBase(Consumer<String> done) {
        if (!autoRoute()) {
            done.accept(getServerUrl());
            return;
        }
        new Thread(() -> {
            String base = ServerRoute.resolveBlocking(this);
            runOnUiThread(() -> done.accept(base));
        }).start();
    }

    private void loadBase(String base, String pathAndHash) {
        boolean switched = activeBase != null && !activeBase.equals(base);
        activeBase = base;
        hideError();
        webView.loadUrl(base + pathAndHash);
        if (switched || LAN_URL.equals(base)) {
            Toast.makeText(this, LAN_URL.equals(base) ? "Terhubung langsung lewat WiFi rumah" : "Terhubung lewat internet",
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** Pindah jalur bila jaringan berubah (mis. keluar rumah / sampai di rumah), tetap di tab yang sama. */
    private void checkRouteChange() {
        if (!autoRoute() || activeBase == null) return;
        resolveBase(base -> {
            if (base.equals(activeBase)) return;
            String current = webView.getUrl();
            String hash = (current != null && current.contains("#")) ? "/" + current.substring(current.indexOf('#')) : "";
            loadBase(base, hash);
        });
    }

    private static boolean opensCctv(Intent intent) {
        return intent != null && "cctv".equals(intent.getStringExtra("open"));
    }

    private static final Pattern LINK = Pattern.compile("https?://\\S+", Pattern.CASE_INSENSITIVE);

    /** Link dari "Bagikan → Liliya" (TikTok mengirim teks berisi kalimat + link). */
    private static String sharedLink(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return null;
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text == null) return null;
        Matcher m = LINK.matcher(text);
        return m.find() ? m.group() : null;
    }

    // ---------------- Notifikasi (FCM) ----------------

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    private static final int[] PUSH_RETRY_SEC = {3, 10, 30, 60, 120};
    private int pushAttempt;
    private boolean pushPending;

    private void initPush() {
        if (pushPending) return;
        try {
            if (FirebaseApp.getApps(this).isEmpty() && FirebaseApp.initializeApp(this) == null) return;
            pushPending = true;
            FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> {
                pushPending = false;
                pushAttempt = 0;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(LiliyaMessagingService.PREF_TOKEN, token).apply();
                registerPushToken();
            }).addOnFailureListener(e -> {
                pushPending = false;
                // SERVICE_NOT_AVAILABLE sering sementara (Layanan Google Play sibuk): coba ulang bertahap
                if (pushAttempt < PUSH_RETRY_SEC.length && webView != null) {
                    webView.postDelayed(this::initPush, PUSH_RETRY_SEC[pushAttempt++] * 1000L);
                } else {
                    pushError("Token FCM gagal", e);
                }
            });
        } catch (Exception e) {
            // APK dibangun tanpa google-services.json: notifikasi tidak tersedia, aplikasi tetap jalan
            pushError("Firebase tidak aktif", e);
        }
    }

    /** Daftarkan token FCM ke server lewat halaman yang sudah login (memakai cookie sesi WebView). */
    private void registerPushToken() {
        String token = getSharedPreferences(PREFS, MODE_PRIVATE).getString(LiliyaMessagingService.PREF_TOKEN, null);
        if (token == null || webView == null) return;
        String device = Build.MANUFACTURER + " " + Build.MODEL;
        String js = "(function(){if(location.pathname.indexOf('/login')===0)return;"
                + "fetch('/api/push/register',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json'},"
                + "body:JSON.stringify({token:" + JSONObject.quote(token) + ",device:" + JSONObject.quote(device) + "})})"
                + ".then(function(r){BudiAndroid.pushResult(r.status);}).catch(function(e){BudiAndroid.pushResult(-1);});})()";
        runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    /** Tampilkan penyebab asli (bukan pembungkus ExecutionException) dalam dialog yang bisa dibaca penuh. */
    private void pushError(String title, Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String detail = root.getClass().getSimpleName() + ": " + root.getMessage();
        String hint = "SERVICE_NOT_AVAILABLE".equals(root.getMessage())
                ? "\n\nDi HP Xiaomi/Redmi: Info apl Liliya → nyalakan Autostart, Penghemat baterai → Tanpa batasan, "
                + "lalu tutup dan buka lagi aplikasi." : "";
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (detail.equals(sp.getString("push_error", ""))) return;
        sp.edit().putString("push_error", detail).apply();
        runOnUiThread(() -> new AlertDialog.Builder(this).setTitle(title).setMessage(detail + hint)
                .setPositiveButton("OK", null).show());
    }

    /** Status pendaftaran notifikasi: Toast hanya saat berubah (gagal / berhasil pertama kali). */
    private void pushStatus(String msg) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (msg.equals(sp.getString("push_status", ""))) return;
        sp.edit().putString("push_status", msg).apply();
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    // ---------------- WebView ----------------

    private void setupWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        // Penanda "LiliyaTV" membuat dashboard menyalakan navigasi remote (tv-nav.js); HP tidak berubah
        s.setUserAgentString(s.getUserAgentString() + " BudiAndroid/" + appVersion() + (isTv() ? " LiliyaTV" : ""));
        webView.setBackgroundColor(Color.parseColor("#FBF6EE"));
        if (isTv()) {
            // Di TV tidak ada sentuhan: WebView harus memegang fokus agar tombol panah remote sampai ke halaman
            webView.setFocusable(true);
            webView.setFocusableInTouchMode(true);
            webView.requestFocus();
        }

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, false);

        webView.addJavascriptInterface(new Bridge(), "BudiAndroid");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (isOwnServer(uri)) {
                    return false;
                }
                openExternal(uri.toString());
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                registerPushToken();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    showError("Tidak bisa terhubung ke server.\n" + error.getDescription());
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                webView.setVisibility(View.GONE);
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }

            @Override
            public void onHideCustomView() {
                exitFullscreen();
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // Halaman web meminta mikrofon (getUserMedia) -> minta izin Android dulu bila perlu
                for (String r : request.getResources()) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) {
                        if (hasMicPermission()) {
                            request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                        } else {
                            pendingWebPermission = request;
                            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                        }
                        return;
                    }
                }
                request.deny();
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                String fileName = URLUtil.guessFileName(url, contentDisposition, mimeType);
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                req.addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url));
                req.addRequestHeader("User-Agent", userAgent);
                req.setTitle(fileName);
                req.setDescription(url.contains("/api/unduh/") ? "Video dari Liliya" : "Rekaman CCTV Liliya");
                req.setMimeType(mimeType);
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Liliya/" + fileName);
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(req);
                Toast.makeText(this, "Mengunduh " + fileName, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Gagal mengunduh: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private boolean isOwnServer(Uri uri) {
        String host = uri.getHost();
        if (host == null) return false;
        for (String base : new String[]{activeBase, getServerUrl(), LAN_URL}) {
            if (base == null) continue;
            Uri server = Uri.parse(base);
            if (host.equalsIgnoreCase(server.getHost()) && uri.getPort() == server.getPort()) return true;
        }
        return false;
    }

    private void exitFullscreen() {
        if (customView == null) return;
        root.removeView(customView);
        customView = null;
        if (customViewCallback != null) customViewCallback.onCustomViewHidden();
        customViewCallback = null;
        webView.setVisibility(View.VISIBLE);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Tidak ada aplikasi untuk membuka link ini", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------- Halaman error & pengaturan ----------------

    private void showError(String message) {
        hideError();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(32), dp(32), dp(32), dp(32));
        box.setBackgroundColor(Color.parseColor("#FBF6EE"));

        TextView title = new TextView(this);
        title.setText("Liliya tidak terjangkau");
        title.setTextColor(Color.parseColor("#3A241C"));
        title.setTextSize(20);
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        TextView msg = new TextView(this);
        msg.setText(message + "\n\nServer: " + (activeBase != null ? activeBase : getServerUrl()));
        msg.setTextColor(Color.parseColor("#85665A"));
        msg.setGravity(Gravity.CENTER);
        msg.setPadding(0, dp(12), 0, dp(24));
        box.addView(msg);

        Button retry = new Button(this);
        retry.setText("Coba Lagi");
        retry.setOnClickListener(v -> {
            hideError();
            resolveBase(base -> loadBase(base, ""));
        });
        box.addView(retry);

        Button settings = new Button(this);
        settings.setText("Ubah Alamat Server");
        settings.setOnClickListener(v -> showSettings());
        box.addView(settings);

        errorView = box;
        root.addView(errorView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void hideError() {
        if (errorView != null) {
            root.removeView(errorView);
            errorView = null;
        }
    }

    private void showSettings() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setText(getServerUrl());
        input.setSelectAllOnFocus(true);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(input);
        TextView upd = new TextView(this);
        upd.setText("Liliya v" + appVersion() + "  \u00B7  Cek pembaruan");
        upd.setTextColor(Color.parseColor("#E07A45"));
        upd.setTextSize(14);
        upd.setPadding(0, dp(16), 0, dp(4));
        wrap.addView(upd);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("Alamat Server")
                .setMessage("Otomatis (disarankan): langsung lewat WiFi rumah bila terjangkau, selain itu lewat "
                        + DEFAULT_URL + "\n\nAtau isi alamat server sendiri.")
                .setView(wrap)
                .setPositiveButton("Simpan", (d, w) -> saveServerUrl(input.getText().toString()))
                .setNeutralButton("Otomatis", (d, w) -> saveServerUrl(DEFAULT_URL))
                .setNegativeButton("Batal", null)
                .show();
        upd.setOnClickListener(v -> { dlg.dismiss(); checkUpdate(true); });
    }

    private void saveServerUrl(String url) {
        url = url.trim();
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL, url).apply();
        hideError();
        if (DEFAULT_URL.equals(url)) {
            resolveBase(base -> loadBase(base, ""));
        } else {
            activeBase = url;
            webView.loadUrl(url);
        }
    }

    private String getServerUrl() {
        return ServerRoute.serverUrl(this);
    }

    /** Berjalan di Android TV / Google TV (dikendalikan remote, bukan layar sentuh). */
    private boolean isTv() {
        UiModeManager ui = (UiModeManager) getSystemService(UI_MODE_SERVICE);
        return (ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION)
                || getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK);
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

    // ---------------- Pengenal suara native ----------------

    private boolean hasMicPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void startSpeech() {
        if (!hasMicPermission()) {
            pendingSpeechStart = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            jsSpeech("error", "Pengenal suara tidak tersedia. Pasang/aktifkan aplikasi Google.");
            return;
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { jsSpeech("start", null); }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rmsdB) { }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onEvent(int eventType, Bundle params) { }

                @Override
                public void onPartialResults(Bundle partial) {
                    String text = firstResult(partial);
                    if (text != null) jsSpeech("partial", text);
                }

                @Override
                public void onResults(Bundle results) {
                    jsSpeech("result", firstResult(results));
                }

                @Override
                public void onError(int error) {
                    String msg;
                    switch (error) {
                        case SpeechRecognizer.ERROR_NO_MATCH:
                        case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                            msg = "Suara tidak terdengar, coba lagi.";
                            break;
                        case SpeechRecognizer.ERROR_NETWORK:
                        case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                            msg = "Koneksi internet bermasalah untuk pengenal suara.";
                            break;
                        case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                            msg = "Izin mikrofon belum diberikan.";
                            break;
                        default:
                            msg = "Pengenal suara gagal (kode " + error + ").";
                    }
                    jsSpeech("error", msg);
                }
            });
        }
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID");
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        recognizer.startListening(intent);
    }

    private void stopSpeech() {
        if (recognizer != null) recognizer.stopListening();
    }

    private static String firstResult(Bundle bundle) {
        if (bundle == null) return null;
        ArrayList<String> list = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return (list != null && !list.isEmpty()) ? list.get(0) : null;
    }

    private void jsSpeech(String fn, String arg) {
        String js = "window.budiNativeSpeech && window.budiNativeSpeech." + fn + "(" + (arg == null ? "" : JSONObject.quote(arg)) + ")";
        runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    // ---------------- Bicara lewat speaker CCTV (rekam native) ----------------

    /** Rekam suara saat tombol bicara ditahan. Native karena di WiFi rumah halaman memakai http (tanpa getUserMedia). */
    private void startTalk() {
        if (!hasMicPermission()) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            jsTalk("error", "Izinkan mikrofon, lalu tahan tombol bicara lagi.");
            return;
        }
        releaseTalk();
        try {
            talkFile = new File(getCacheDir(), "talk.m4a");
            MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            talkRecorder = r;
            // VOICE_COMMUNICATION: peredam gema & bising bawaan HP
            r.setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioChannels(1);
            r.setAudioSamplingRate(16000);
            r.setAudioEncodingBitRate(48000);
            r.setOutputFile(talkFile.getAbsolutePath());
            r.prepare();
            r.start();
        } catch (Exception e) {
            releaseTalk();
            jsTalk("error", "Mikrofon tidak bisa dipakai: " + e.getMessage());
        }
    }

    private void stopTalk(boolean send) {
        if (talkRecorder == null) return;
        boolean recorded = true;
        try {
            talkRecorder.stop();
        } catch (RuntimeException e) {
            recorded = false;   // dilepas terlalu cepat: belum ada data suara
        }
        talkRecorder.release();
        talkRecorder = null;
        File file = talkFile;
        if (!send || !recorded) {
            file.delete();
            return;
        }
        new Thread(() -> {
            try {
                String b64 = Base64.encodeToString(Files.readAllBytes(file.toPath()), Base64.NO_WRAP);
                runOnUiThread(() -> webView.evaluateJavascript(
                        "window.budiNativeTalk && budiNativeTalk.audio('" + b64 + "','audio/mp4')", null));
            } catch (IOException e) {
                jsTalk("error", "Rekaman gagal dibaca.");
            } finally {
                file.delete();
            }
        }).start();
    }

    private void releaseTalk() {
        if (talkRecorder != null) {
            try { talkRecorder.release(); } catch (RuntimeException ignored) { }
            talkRecorder = null;
        }
        if (talkFile != null) talkFile.delete();
    }

    /** Bicara langsung: rekam PCM 16 kHz mono dan kirim tiap 40 ms ke halaman (window.BudiTalkFeed). */
    private void startTalkStream() {
        if (!hasMicPermission()) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            jsTalk("error", "Izinkan mikrofon, lalu tekan tombol bicara lagi.");
            return;
        }
        stopTalkStream();
        final int rate = 16000;
        int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        final AudioRecord rec;
        try {
            // VOICE_COMMUNICATION: peredam gema & bising bawaan HP
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 6400));
        } catch (Exception e) {
            jsTalk("error", "Mikrofon tidak bisa dipakai: " + e.getMessage());
            return;
        }
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            jsTalk("error", "Mikrofon sedang dipakai aplikasi lain.");
            return;
        }
        final Object id = new Object();
        talkStreamId = id;
        new Thread(() -> {
            byte[] buf = new byte[1280];   // 40 ms
            AcousticEchoCanceler aec = null;
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(rec.getAudioSessionId());
                    if (aec != null) aec.setEnabled(true);
                }
                rec.startRecording();
                while (talkStreamId == id) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    String b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP);
                    runOnUiThread(() -> webView.evaluateJavascript("window.BudiTalkFeed && BudiTalkFeed('" + b64 + "')", null));
                }
            } catch (Exception e) {
                jsTalk("error", "Mikrofon berhenti: " + e.getMessage());
            } finally {
                if (aec != null) aec.release();
                try { rec.stop(); } catch (Exception ignored) { }
                rec.release();
            }
        }, "talk-stream").start();
    }

    /** Mode panggilan: peredam gema perangkat aktif, suara lewat speaker (kecuali headset terpasang). */
    private void setCallMode(boolean on) {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null || on == callMode) return;
        callMode = on;
        try {
            if (on) {
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                if (Build.VERSION.SDK_INT >= 31) {
                    AudioDeviceInfo cur = am.getCommunicationDevice();
                    if (cur == null || cur.getType() == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                        for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                            if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) { am.setCommunicationDevice(d); break; }
                        }
                    }
                } else if (!am.isWiredHeadsetOn() && !am.isBluetoothScoOn()) {
                    am.setSpeakerphoneOn(true);
                }
            } else {
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice();
                else am.setSpeakerphoneOn(false);
                am.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Exception ignored) { }
    }

    private void stopTalkStream() {
        talkStreamId = null;   // thread perekam berhenti dan melepas mikrofon sendiri
    }

    private void jsTalk(String fn, String arg) {
        String js = "window.budiNativeTalk && window.budiNativeTalk." + fn + "(" + JSONObject.quote(arg) + ")";
        runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_NOTIF) return;   // ditolak pun aplikasi tetap jalan, hanya tanpa notifikasi
        if (requestCode != REQ_MIC) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingWebPermission != null) {
            if (granted) pendingWebPermission.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingWebPermission.deny();
            pendingWebPermission = null;
        }
        if (pendingSpeechStart) {
            pendingSpeechStart = false;
            if (granted) startSpeech();
            else jsSpeech("error", "Izin mikrofon ditolak. Aktifkan di Pengaturan Android.");
        }
    }

    // ---------------- Pembaruan aplikasi ----------------

    /** Cek versi baru di GitHub Releases. manual = abaikan "Nanti" dan beri tahu bila sudah terbaru. */
    private void checkUpdate(boolean manual) {
        if (updating) return;
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.edit().putLong(KEY_UPDATE_CHECKED, System.currentTimeMillis()).apply();
        if (manual) Toast.makeText(this, "Mengecek pembaruan…", Toast.LENGTH_SHORT).show();
        updater.checkAsync(this, appVersion(), rel -> runOnUiThread(() -> {
            if (destroyed || updating) return;
            if (rel == null) {
                if (manual) Toast.makeText(this, "Liliya sudah versi terbaru (v" + appVersion() + ")", Toast.LENGTH_LONG).show();
                return;
            }
            boolean snoozed = rel.version.equals(prefs.getString(KEY_UPDATE_SKIP_VER, ""))
                    && System.currentTimeMillis() - prefs.getLong(KEY_UPDATE_SKIP_AT, 0) < UPDATE_SNOOZE;
            if (snoozed && !manual) return;
            pendingUpdate = rel;
            if (updateDialog != null && updateDialog.isShowing()) return;
            String size = rel.size > 0 ? String.format(java.util.Locale.US, " (%.1f MB)", rel.size / 1048576.0) : "";
            updateDialog = new AlertDialog.Builder(this)
                    .setTitle("Pembaruan Liliya tersedia")
                    .setMessage("Versi baru v" + rel.version + size + " siap dipasang.\nVersi Anda sekarang v" + appVersion() + ".")
                    .setPositiveButton("Perbarui", (d, w) -> startUpdate())
                    .setNegativeButton("Nanti", (d, w) -> prefs.edit()
                            .putString(KEY_UPDATE_SKIP_VER, rel.version)
                            .putLong(KEY_UPDATE_SKIP_AT, System.currentTimeMillis()).apply())
                    .show();
        }));
    }

    private void startUpdate() {
        if (updating || pendingUpdate == null) return;
        updating = true;
        waitingInstallPermission = false;
        TextView msg = new TextView(this);
        msg.setPadding(dp(24), dp(16), dp(24), dp(8));
        msg.setTextSize(15);
        msg.setText("Menyiapkan unduhan…");
        updateDialog = new AlertDialog.Builder(this)
                .setTitle("Memperbarui Liliya v" + pendingUpdate.version)
                .setView(msg)
                .setCancelable(false)
                .show();
        updater.downloadAndInstall(this, pendingUpdate, new AppUpdater.InstallCallback() {
            @Override
            public void onNeedInstallPermission() {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    updating = false;
                    dismissUpdateDialog();
                    updateDialog = new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Izinkan pemasangan pembaruan")
                            .setMessage("Sekali ini saja: aktifkan \"Izinkan dari sumber ini\" untuk Liliya, lalu tekan tombol kembali. Pembaruan akan langsung dilanjutkan.")
                            .setNegativeButton("Batal", null)
                            .setPositiveButton("Buka Setelan", (d, w) -> {
                                try {
                                    waitingInstallPermission = true;
                                    startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                            Uri.parse("package:" + getPackageName())));
                                } catch (ActivityNotFoundException e) {
                                    waitingInstallPermission = false;
                                    Toast.makeText(MainActivity.this, "Tidak bisa membuka Setelan", Toast.LENGTH_SHORT).show();
                                }
                            })
                            .show();
                });
            }

            @Override
            public void onProgress(int pct) {
                runOnUiThread(() -> {
                    if (!destroyed && updating) msg.setText(pct >= 0 ? "Mengunduh… " + pct + "%" : "Mengunduh…");
                });
            }

            @Override
            public void onPromptShown() {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    msg.setText("Tekan \"Perbarui\" / \"Instal\" pada layar konfirmasi Android.");
                    dismissUpdateDialog();
                });
            }

            @Override
            public void onFinished(boolean success, String error) {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    updating = false;
                    dismissUpdateDialog();
                    if (!success && error != null) {
                        Toast.makeText(MainActivity.this, "Pembaruan gagal: " + error, Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private void dismissUpdateDialog() {
        if (updateDialog != null && updateDialog.isShowing()) {
            try { updateDialog.dismiss(); } catch (Exception ignored) {}
        }
        updateDialog = null;
    }

    /** Dipanggil di onResume: lanjutkan setelah izin diberikan, atau cek berkala. */
    private void resumeUpdate() {
        if (waitingInstallPermission) {
            waitingInstallPermission = false;
            if (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls()) startUpdate();
            return;
        }
        long last = getSharedPreferences(PREFS, MODE_PRIVATE).getLong(KEY_UPDATE_CHECKED, 0);
        if (System.currentTimeMillis() - last > UPDATE_CHECK_EVERY) checkUpdate(false);
    }

    /** Custom Tab bernuansa pink; bilah alamat tersembunyi saat menggulir. */
    private void openCustomTab(Uri u) {
        int pink = Color.parseColor("#EC6E77");
        androidx.browser.customtabs.CustomTabsIntent tab =
                new androidx.browser.customtabs.CustomTabsIntent.Builder()
                        .setDefaultColorSchemeParams(new androidx.browser.customtabs.CustomTabColorSchemeParams.Builder()
                                .setToolbarColor(pink).setNavigationBarColor(Color.WHITE).build())
                        .setShowTitle(true)
                        .setUrlBarHidingEnabled(true)
                        .setShareState(androidx.browser.customtabs.CustomTabsIntent.SHARE_STATE_OFF)
                        .setStartAnimations(this, android.R.anim.fade_in, android.R.anim.fade_out)
                        .setExitAnimations(this, android.R.anim.fade_in, android.R.anim.fade_out)
                        .build();
        // Utamakan Chrome (login Google & mikrofon paling lancar)
        String pkg = androidx.browser.customtabs.CustomTabsClient.getPackageName(this,
                java.util.Arrays.asList("com.android.chrome"), false);
        if (pkg != null) tab.intent.setPackage(pkg);
        try {
            tab.launchUrl(this, u);
        } catch (android.content.ActivityNotFoundException e) {
            try { startActivity(new Intent(Intent.ACTION_VIEW, u)); }
            catch (android.content.ActivityNotFoundException ignored) {
                Toast.makeText(this, "Tidak ada browser untuk membuka AI Studio", Toast.LENGTH_LONG).show();
            }
        }
    }

    // ---------------- Jembatan JavaScript ----------------

    private class Bridge {
        /** Buka editor video offline (tombol "Edit Video" di tab Unduh). */
        @JavascriptInterface
        public void openVideoEditor() {
            runOnUiThread(() -> startActivity(new Intent(MainActivity.this, VideoEditorActivity.class)));
        }

        /** Buka editor video dan langsung tampilkan pemilih Galeri (kartu "Edit video dari Galeri"). */
        @JavascriptInterface
        public void openVideoEditorPick() {
            runOnUiThread(() -> startActivity(new Intent(MainActivity.this, VideoEditorActivity.class)
                    .putExtra(VideoEditorActivity.EXTRA_PICK, true)));
        }

        /** Buka layar cek saldo kartu e-money (NFC). */
        @JavascriptInterface
        public void openSaldo() {
            runOnUiThread(() -> startActivity(new Intent(MainActivity.this, SaldoActivity.class)));
        }

        /** Buka layar Pindah ke Google Drive (kirim lewat STB, hapus dari HP setelah cocok). */
        @JavascriptInterface
        public void openDriveMove() {
            runOnUiThread(() -> startActivity(new Intent(MainActivity.this, DriveMoveActivity.class)));
        }

        /** Tab Radio, pilihan "HP ini": putar di HP lewat RadioService (tetap jalan saat layar mati). */
        @JavascriptInterface
        public void radioPlay(String url, String name) {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return;
            runOnUiThread(() -> RadioService.play(MainActivity.this, url, name == null ? "Radio" : name));
        }

        @JavascriptInterface
        public void radioStop() {
            runOnUiThread(() -> RadioService.stop(MainActivity.this));
        }

        @JavascriptInterface
        public String radioState() {
            return RadioService.stateJson();
        }

        /** Buka layar Bersihkan Memori HP (cache, file besar, hapus). */
        /** Warna bilah status mengikuti tab (tema pink). light = ikon gelap. */
        @JavascriptInterface
        public void setStatusBar(String hex, boolean light) {
            runOnUiThread(() -> {
                try {
                    getWindow().setStatusBarColor(Color.parseColor(hex));
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        View d = getWindow().getDecorView();
                        int f = d.getSystemUiVisibility();
                        f = light ? (f | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) : (f & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
                        d.setSystemUiVisibility(f);
                    }
                } catch (IllegalArgumentException ignored) { }
            });
        }

        @JavascriptInterface
        public void openStorage() {
            runOnUiThread(() -> startActivity(new Intent(MainActivity.this, StorageActivity.class)));
        }

        /** Buka Google AI Studio di Chrome Custom Tab (tab AI Studio). Hanya aistudio.google.com. */
        @JavascriptInterface
        public void openAiStudio(String url) {
            Uri u = Uri.parse(url == null ? "" : url);
            if (!"https".equals(u.getScheme()) || !"aistudio.google.com".equals(u.getHost())) return;
            runOnUiThread(() -> openCustomTab(u));
        }

        /** HP punya NFC (kartu "Cek saldo" hanya ditampilkan bila true). */
        @JavascriptInterface
        public boolean hasNfc() {
            return getPackageManager().hasSystemFeature(PackageManager.FEATURE_NFC);
        }

        /** Cek pembaruan aplikasi sekarang (tombol di dashboard). */
        @JavascriptInterface
        public void checkAppUpdate() { runOnUiThread(() -> checkUpdate(true)); }

        @JavascriptInterface
        public String appVersion() { return MainActivity.this.appVersion(); }

        @JavascriptInterface
        public void startSpeech() { runOnUiThread(MainActivity.this::startSpeech); }

        @JavascriptInterface
        public void pushResult(int status) {
            pushStatus(status == 200 ? "Notifikasi gerakan: HP terdaftar" : "Pendaftaran notifikasi gagal (kode " + status + ")");
        }

        @JavascriptInterface
        public void stopSpeech() { runOnUiThread(MainActivity.this::stopSpeech); }

        @JavascriptInterface
        public void startTalk() { runOnUiThread(MainActivity.this::startTalk); }

        @JavascriptInterface
        public void stopTalk(boolean send) { runOnUiThread(() -> MainActivity.this.stopTalk(send)); }

        @JavascriptInterface
        public void startTalkStream() { runOnUiThread(MainActivity.this::startTalkStream); }

        @JavascriptInterface
        public void stopTalkStream() { MainActivity.this.stopTalkStream(); }

        @JavascriptInterface
        public void setCallMode(boolean on) { runOnUiThread(() -> MainActivity.this.setCallMode(on)); }

        @JavascriptInterface
        public void openSettings() { runOnUiThread(MainActivity.this::showSettings); }

        @JavascriptInterface
        public void openExternal(String url) {
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                runOnUiThread(() -> MainActivity.this.openExternal(url));
            }
        }
    }

    // ---------------- Lifecycle ----------------

    @Override
    public void onBackPressed() {
        if (customView != null) {
            exitFullscreen();
        } else if (webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        stopTalk(false);
        stopTalkStream();
        setCallMode(false);
        webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
        checkRouteChange();
        resumeUpdate();
        // Belum dapat token (mis. gagal saat dibuka pertama): coba lagi tiap aplikasi dibuka kembali
        if (getSharedPreferences(PREFS, MODE_PRIVATE).getString(LiliyaMessagingService.PREF_TOKEN, null) == null) {
            pushAttempt = 0;
            initPush();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        dismissUpdateDialog();
        updater.cleanup(this);
        if (recognizer != null) recognizer.destroy();
        releaseTalk();
        stopTalkStream();
        setCallMode(false);
        webView.destroy();
        super.onDestroy();
    }
}
