package id.laravelia.hafizh;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Beranda Hafizh: bilah atas biru berlogo keluarga (cari & muat ulang), tombol filter per jenis dengan
 * jumlahnya, daftar dokumen berupa kartu dengan gambar mini halaman pertama/foto/sampul
 * (GET /hafizh/api/docs/{id}/thumb), dan tombol "Buka file". Ketuk = buka, tekan lama = hapus.
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1;

    // Warna (biru dari toga pada ilustrasi)
    private static final int BLUE = Color.parseColor("#1E40AF");
    private static final int BLUE_DARK = Color.parseColor("#1E3A8A");
    private static final int BLUE_SOFT = Color.parseColor("#DBEAFE");
    private static final int BG = Color.parseColor("#F3F6FB");
    private static final int INK = Color.parseColor("#0F1B33");
    private static final int MUTED = Color.parseColor("#5B6B86");
    private static final int LINE = Color.parseColor("#D6E0EE");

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
            "application/epub+zip", "image/*",
            "application/octet-stream",
    };

    /** Filter: label tombol dan jenis (kind dari server) yang termasuk. */
    private static final String[][] FILTERS = {
            {"Semua", ""}, {"Word", "word"}, {"Excel", "sheet"}, {"PowerPoint", "slides"}, {"PDF", "pdf"},
            {"Foto", "image"}, {"EPUB", "epub"}, {"Lainnya", "text,markdown,archive"},
    };

    private FrameLayout root;
    private LinearLayout titleBox, searchBox, chipRow, list;
    private EditText searchInput;
    private ImageView searchBtn;
    private ProgressBar loading;
    private TextView infoView;
    private ScrollView scroll;

    private AppUpdater updater;
    private AppUpdater.Release pendingUpdate;
    private LinearLayout updateBanner;
    private TextView updateTitle, updateSub, updateBtn;
    private boolean updating;

    private final List<JSONObject> docs = new ArrayList<>();
    private String filter = "";
    private String query = "";

    private volatile String base;
    private volatile boolean destroyed;
    private int loadSeq;

    private final ExecutorService thumbPool = Executors.newFixedThreadPool(3);
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap b) { return b.getByteCount(); }
    };
    private final Set<String> noThumb = new HashSet<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Access.deviceKey(this);     // buat kunci HP sekali, saat pertama dibuka
        updater = new AppUpdater();
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);
        setContentView(root);
        buildScreen();
        checkUpdate();
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadDocs();
    }

    // ---------------- Kerangka layar ----------------

    private void buildScreen() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        col.addView(buildTopBar());
        col.addView(buildChips());

        loading = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loading.setIndeterminate(true);
        loading.setIndeterminateTintList(ColorStateList.valueOf(BLUE));
        col.addView(loading, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));

        scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(12), dp(6), dp(12), dp(100));
        updateBanner = buildUpdateBanner();
        inner.addView(updateBanner);
        infoView = text("", 14, MUTED, false);
        infoView.setGravity(Gravity.CENTER_HORIZONTAL);
        infoView.setPadding(0, dp(16), 0, 0);
        inner.addView(infoView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        inner.addView(list);
        TextView about = text("Hafizh " + appVersion() + " · dokumen diproses di server rumah dan dihapus otomatis setelah 30 hari tidak dibuka.", 12, Color.parseColor("#8A97AD"), false);
        about.setGravity(Gravity.CENTER_HORIZONTAL);
        about.setPadding(dp(16), dp(20), dp(16), 0);
        inner.addView(about);
        scroll.addView(inner);
        col.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        root.addView(buildFab());
    }

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(14), dp(10), dp(6), dp(10));
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{BLUE, BLUE_DARK}));
        bar.setElevation(dp(3));

        ImageView logo = circleImage();
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(Color.WHITE);
        logo.setBackground(ring);
        logo.setPadding(dp(2), dp(2), dp(2), dp(2));
        bar.addView(logo, new LinearLayout.LayoutParams(dp(46), dp(46)));

        // Judul (normal) atau kotak cari (mode cari), saling bergantian
        titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(dp(12), 0, 0, 0);
        titleBox.addView(text("Hafizh", 22, Color.WHITE, true));
        titleBox.addView(text("Dokumen & foto tanpa iklan", 13, Color.parseColor("#C7D7F5"), false));
        bar.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        searchBox = new LinearLayout(this);
        searchBox.setVisibility(View.GONE);
        searchBox.setPadding(dp(10), 0, 0, 0);
        searchInput = new EditText(this);
        searchInput.setHint("Cari nama dokumen");
        searchInput.setHintTextColor(Color.parseColor("#AFC4EC"));
        searchInput.setTextColor(Color.WHITE);
        searchInput.setSingleLine(true);
        searchInput.setBackground(round(Color.parseColor("#2B4FBE"), 12, 0));
        searchInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { query = s.toString().trim().toLowerCase(Locale.ROOT); render(); }
        });
        searchBox.addView(searchInput, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        bar.addView(searchBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        searchBtn = iconButton(R.drawable.ic_search, "Cari");
        searchBtn.setOnClickListener(v -> toggleSearch());
        bar.addView(searchBtn);
        ImageView refreshBtn = iconButton(R.drawable.ic_refresh, "Muat ulang");
        refreshBtn.setOnClickListener(v -> { loadDocs(); checkUpdate(); });
        bar.addView(refreshBtn);
        return bar;
    }

    private View buildChips() {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setBackgroundColor(Color.WHITE);
        chipRow = new LinearLayout(this);
        chipRow.setPadding(dp(10), dp(10), dp(10), dp(10));
        hs.addView(chipRow);
        return hs;
    }

    private View buildFab() {
        LinearLayout fab = new LinearLayout(this);
        fab.setGravity(Gravity.CENTER);
        fab.setPadding(dp(18), 0, dp(22), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BLUE);
        bg.setCornerRadius(dp(999));
        fab.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.parseColor("#553B82F6")), bg, null));
        fab.setElevation(dp(8));
        ImageView plus = new ImageView(this);
        plus.setImageResource(R.drawable.ic_add);
        fab.addView(plus, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView label = text("Buka file", 16, Color.WHITE, true);
        label.setPadding(dp(8), 0, 0, 0);
        fab.addView(label);
        fab.setOnClickListener(v -> pickFile());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(56),
                Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, dp(18), dp(22));
        fab.setLayoutParams(lp);
        return fab;
    }

    private void toggleSearch() {
        boolean on = searchBox.getVisibility() != View.VISIBLE;
        searchBox.setVisibility(on ? View.VISIBLE : View.GONE);
        titleBox.setVisibility(on ? View.GONE : View.VISIBLE);
        searchBtn.setImageResource(on ? R.drawable.ic_close : R.drawable.ic_search);
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (on) {
            searchInput.requestFocus();
            imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT);
        } else {
            searchInput.setText("");
            imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
        }
    }

    // ---------------- Isi: filter & kartu ----------------

    private static boolean inFilter(JSONObject d, String f) {
        if (f.isEmpty()) return true;
        String kind = d.optString("kind");
        for (String k : f.split(",")) if (k.equals(kind)) return true;
        return false;
    }

    private void render() {
        // Tombol filter dengan jumlahnya; filter tanpa dokumen disembunyikan (kecuali Semua & yang sedang dipilih)
        chipRow.removeAllViews();
        for (String[] fl : FILTERS) {
            int n = 0;
            for (JSONObject d : docs) if (inFilter(d, fl[1])) n++;
            if (n == 0 && !fl[1].isEmpty() && !fl[1].equals(filter)) continue;
            chipRow.addView(chip(fl[0] + (fl[1].isEmpty() ? "" : " " + n), fl[1]));
        }

        list.removeAllViews();
        if (docs.isEmpty()) {
            showEmpty();
            return;
        }
        int shown = 0;
        for (JSONObject d : docs) {
            if (!inFilter(d, filter)) continue;
            if (!query.isEmpty() && !d.optString("name").toLowerCase(Locale.ROOT).contains(query)) continue;
            list.addView(card(d));
            shown++;
        }
        infoView.setText(shown == 0 ? "Tidak ada dokumen yang cocok." : "");
        infoView.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
    }

    private View chip(String label, String key) {
        boolean on = key.equals(filter);
        TextView t = text(label, 14, on ? Color.WHITE : INK, on);
        t.setPadding(dp(14), dp(7), dp(14), dp(7));
        t.setBackground(round(on ? BLUE : Color.WHITE, 999, on ? 0 : LINE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        t.setLayoutParams(lp);
        t.setOnClickListener(v -> { filter = key; render(); scroll.scrollTo(0, 0); });
        return t;
    }

    private View card(JSONObject d) {
        String id = d.optString("id");
        String name = d.optString("name", "dokumen");
        String ext = d.optString("ext", "");
        String kind = d.optString("kind", "");
        String status = d.optString("status", "");

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(16));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.parseColor("#221E40AF")), bg, null));
        row.setElevation(dp(1));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(8);
        row.setLayoutParams(rp);

        // Gambar mini: lencana jenis dulu, diganti pratinjau begitu termuat
        FrameLayout thumbBox = new FrameLayout(this);
        thumbBox.setBackground(round(kindColor(kind), 10, 0));
        thumbBox.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        thumbBox.setClipToOutline(true);
        String label = ext.isEmpty() ? "DOC" : ext.toUpperCase(Locale.ROOT).substring(0, Math.min(4, ext.length()));
        TextView badge = text(label, 12, Color.WHITE, true);
        badge.setGravity(Gravity.CENTER);
        thumbBox.addView(badge, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(Color.WHITE);
        img.setVisibility(View.GONE);
        img.setTag(id);
        thumbBox.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if ("locked".equals(status)) {
            badge.setText("");
            ImageView lock = new ImageView(this);
            lock.setImageResource(R.drawable.ic_lock);
            thumbBox.addView(lock, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        } else if ("ready".equals(status)) {
            loadThumb(id, img);
        }
        row.addView(thumbBox, new LinearLayout.LayoutParams(dp(54), dp(68)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(14), 0, 0, 0);
        TextView nameView = text(name, 15, INK, true);
        nameView.setMaxLines(2);
        nameView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(nameView);
        TextView meta = text(kindLabel(kind) + " · " + fmtSize(d.optLong("size")) + " · " + ago(d.optLong("opened")), 13, MUTED, false);
        meta.setPadding(0, dp(3), 0, 0);
        texts.addView(meta);
        String pill = "converting".equals(status) ? "Sedang disiapkan…" : "locked".equals(status) ? "Terkunci sandi"
                : "error".equals(status) ? "Gagal dibuka" : null;
        if (pill != null) {
            boolean bad = "error".equals(status);
            TextView p = text(pill, 12, bad ? Color.parseColor("#B42318") : BLUE_DARK, true);
            p.setPadding(dp(8), dp(2), dp(8), dp(2));
            p.setBackground(round(bad ? Color.parseColor("#FEE4E2") : BLUE_SOFT, 999, 0));
            LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pp.topMargin = dp(5);
            texts.addView(p, pp);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        row.setOnClickListener(v -> {
            Intent i = new Intent(this, DocumentActivity.class);
            i.putExtra(DocumentActivity.EXTRA_DOC_ID, id);
            i.putExtra(DocumentActivity.EXTRA_DOC_NAME, name);
            i.putExtra(DocumentActivity.EXTRA_FROM_HOME, true);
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

    private void showEmpty() {
        list.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(40), dp(24), dp(10));
        box.addView(circleImage(), new LinearLayout.LayoutParams(dp(132), dp(132)));
        TextView h = text("Belum ada dokumen", 18, INK, true);
        h.setPadding(0, dp(16), 0, dp(6));
        box.addView(h);
        TextView p = text("Ketuk \"Buka file\", atau dari WhatsApp ketuk dokumen lalu pilih Buka dengan → Hafizh. "
                + "Word, Excel, PowerPoint, PDF, foto, dan EPUB bisa dibuka.", 14, MUTED, false);
        p.setGravity(Gravity.CENTER_HORIZONTAL);
        box.addView(p);
        list.addView(box);
        infoView.setVisibility(View.GONE);
    }

    // ---------------- Data dari server ----------------

    private void loadDocs() {
        int seq = ++loadSeq;
        loading.setVisibility(View.VISIBLE);
        new Thread(() -> {
            if (base == null) base = ServerRoute.resolveBlocking(this);
            HttpURLConnection c = null;
            try {
                c = open(Access.API, "GET");
                int code = c.getResponseCode();
                String body = readBody(code >= 400 ? c.getErrorStream() : c.getInputStream());
                if (code == 403) {
                    ui(seq, () -> showError("Akses ditolak. Perbarui aplikasi Hafizh ke versi terbaru."));
                } else if (code == 200) {
                    JSONArray arr = new JSONObject(body).optJSONArray("docs");
                    List<JSONObject> got = new ArrayList<>();
                    for (int i = 0; arr != null && i < arr.length(); i++) {
                        JSONObject d = arr.optJSONObject(i);
                        if (d != null) got.add(d);
                    }
                    ui(seq, () -> {
                        loading.setVisibility(View.GONE);
                        docs.clear();
                        docs.addAll(got);
                        render();
                    });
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

    private void showError(String msg) {
        loading.setVisibility(View.GONE);
        if (!docs.isEmpty()) {          // tetap tampilkan daftar terakhir, cukup beri tahu
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            return;
        }
        list.removeAllViews();
        chipRow.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(48), dp(24), 0);
        TextView t = text(msg, 15, INK, false);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        box.addView(t);
        TextView retry = text("Coba lagi", 15, Color.WHITE, true);
        retry.setPadding(dp(22), dp(10), dp(22), dp(10));
        retry.setBackground(round(BLUE, 999, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        retry.setOnClickListener(v -> loadDocs());
        box.addView(retry, lp);
        list.addView(box);
        infoView.setVisibility(View.GONE);
    }

    private void loadThumb(String id, ImageView img) {
        Bitmap cached = thumbs.get(id);
        if (cached != null) {
            showThumb(img, cached);
            return;
        }
        if (noThumb.contains(id)) return;
        thumbPool.execute(() -> {
            HttpURLConnection c = null;
            Bitmap bmp = null;
            try {
                c = open(Access.API + "/" + Uri.encode(id) + "/thumb", "GET");
                if (c.getResponseCode() == 200) {
                    byte[] data = readBytes(c.getInputStream());
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inPreferredConfig = Bitmap.Config.RGB_565;
                    bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                }
            } catch (Exception ignored) {
                // tanpa gambar mini: lencana jenis tetap tampil
            } finally {
                if (c != null) c.disconnect();
            }
            Bitmap result = bmp;
            runOnUiThread(() -> {
                if (destroyed) return;
                if (result == null) {
                    noThumb.add(id);
                    return;
                }
                thumbs.put(id, result);
                if (id.equals(img.getTag())) showThumb(img, result);
            });
        });
    }

    private static void showThumb(ImageView img, Bitmap b) {
        img.setImageBitmap(b);
        img.setVisibility(View.VISIBLE);
    }

    private void deleteDoc(String id) {
        new Thread(() -> {
            HttpURLConnection c = null;
            boolean ok = false;
            try {
                c = open(Access.API + "/" + Uri.encode(id), "DELETE");
                ok = c.getResponseCode() == 200;
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
            boolean done = ok;
            runOnUiThread(() -> {
                if (destroyed) return;
                Toast.makeText(this, done ? "Dokumen dihapus" : "Gagal menghapus", Toast.LENGTH_SHORT).show();
                thumbs.remove(id);
                loadDocs();
            });
        }).start();
    }

    private HttpURLConnection open(String path, String method) throws Exception {
        String b = base != null ? base : ServerRoute.DEFAULT_URL;
        HttpURLConnection c = (HttpURLConnection) new URL(b + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(false);
        Access.addHeaders(this, c);
        c.setRequestProperty("User-Agent", "HafizhAndroid/" + appVersion());
        return c;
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
        view.putExtra(DocumentActivity.EXTRA_FROM_HOME, true);
        startActivity(view);
    }

    @Override
    public void onBackPressed() {
        if (searchBox.getVisibility() == View.VISIBLE) {
            toggleSearch();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (updater != null) updater.cleanup(this);
        thumbPool.shutdownNow();
        super.onDestroy();
    }

    // ---------------- Pembaruan aplikasi ----------------

    private LinearLayout buildUpdateBanner() {
        LinearLayout card = new LinearLayout(this);
        card.setVisibility(View.GONE);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(round(BLUE_SOFT, 16, Color.parseColor("#93C5FD")));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(8);
        card.setLayoutParams(lp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        updateTitle = text("", 14, INK, true);
        updateSub = text("", 12, MUTED, false);
        updateSub.setPadding(0, dp(2), 0, 0);
        texts.addView(updateTitle);
        texts.addView(updateSub);
        card.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        updateBtn = text("Update", 13, Color.WHITE, true);
        updateBtn.setPadding(dp(16), dp(8), dp(16), dp(8));
        updateBtn.setBackground(round(BLUE, 999, 0));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.leftMargin = dp(10);
        card.addView(updateBtn, bp);
        updateBtn.setOnClickListener(v -> startUpdate());
        return card;
    }

    private void checkUpdate() {
        if (updater == null) return;
        updater.checkAsync(this, appVersion(), rel -> runOnUiThread(() -> {
            if (destroyed || rel == null) return;
            pendingUpdate = rel;
            updateTitle.setText("Versi baru v" + rel.version + " tersedia");
            if (!updating) {
                updateSub.setText("Ketuk Update untuk memperbarui Hafizh");
                updateBtn.setText("Update");
                updateBtn.setEnabled(true);
            }
            updateBanner.setVisibility(View.VISIBLE);
        }));
    }

    private void startUpdate() {
        if (updating || pendingUpdate == null || updater == null) return;
        updating = true;
        updateBtn.setEnabled(false);
        updateBtn.setText("Mengunduh…");
        updateSub.setText("Menyiapkan unduhan…");
        updater.downloadAndInstall(this, pendingUpdate, new AppUpdater.InstallCallback() {
            @Override
            public void onNeedInstallPermission() {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    updating = false;
                    resetUpdateBanner();
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Izinkan pemasangan aplikasi")
                            .setMessage("Agar Hafizh bisa diperbarui langsung dari sini, aktifkan izin \"Pasang aplikasi tidak dikenal\" untuk Hafizh di setelan HP.")
                            .setNegativeButton("Batal", null)
                            .setPositiveButton("Buka Setelan", (d, w) -> {
                                try {
                                    startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                            Uri.parse("package:" + getPackageName())));
                                } catch (ActivityNotFoundException e) {
                                    Toast.makeText(MainActivity.this, "Tidak bisa membuka Setelan", Toast.LENGTH_SHORT).show();
                                }
                            })
                            .show();
                });
            }

            @Override
            public void onProgress(int pct) {
                runOnUiThread(() -> {
                    if (destroyed || !updating) return;
                    updateSub.setText(pct >= 0 ? "Mengunduh pembaruan… " + pct + "%" : "Mengunduh pembaruan…");
                });
            }

            @Override
            public void onPromptShown() {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    updateSub.setText("Konfirmasi pemasangan…");
                    updateBtn.setText("Pasang");
                });
            }

            @Override
            public void onFinished(boolean success, String error) {
                runOnUiThread(() -> {
                    if (destroyed) return;
                    updating = false;
                    resetUpdateBanner();
                    if (!success && error != null) {
                        Toast.makeText(MainActivity.this, error, Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private void resetUpdateBanner() {
        updateBtn.setEnabled(true);
        updateBtn.setText("Update");
        updateSub.setText("Ketuk Update untuk memperbarui Hafizh");
    }

    // ---------------- Bantuan ----------------

    private void ui(int seq, Runnable r) {
        runOnUiThread(() -> {
            if (!destroyed && seq == loadSeq) r.run();
        });
    }

    private static String readBody(InputStream in) {
        try {
            return new String(readBytes(in), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] readBytes(InputStream in) throws java.io.IOException {
        if (in == null) return new byte[0];
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static int kindColor(String kind) {
        switch (kind) {
            case "word": return Color.parseColor("#2B5797");
            case "sheet": return Color.parseColor("#1E7145");
            case "slides": return Color.parseColor("#D04423");
            case "pdf": return Color.parseColor("#C9302C");
            case "archive": return Color.parseColor("#7A5C2E");
            case "image": return Color.parseColor("#0E7490");
            case "epub": return Color.parseColor("#7C3AED");
            default: return Color.parseColor("#64748B");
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
            case "image": return "Foto";
            case "epub": return "EPUB";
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

    private ImageView circleImage() {
        ImageView v = new ImageView(this);
        v.setImageResource(R.drawable.logo_keluarga);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline o) { o.setOval(0, 0, view.getWidth(), view.getHeight()); }
        });
        v.setClipToOutline(true);
        return v;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private ImageView iconButton(int res, String desc) {
        ImageView b = new ImageView(this);
        b.setImageResource(res);
        b.setContentDescription(desc);
        b.setPadding(dp(11), dp(11), dp(11), dp(11));
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), null, mask));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(46), dp(46)));
        return b;
    }

    private GradientDrawable round(int fill, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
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
