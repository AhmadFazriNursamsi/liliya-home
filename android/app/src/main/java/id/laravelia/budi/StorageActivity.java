package id.laravelia.budi;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaScannerConnection;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bersihkan memori HP: hapus cache Liliya, cari file besar di penyimpanan HP (video, foto, dokumen, APK,
 * WhatsApp, unduhan), lalu hapus yang dipilih. Semua di HP, tanpa internet/STB.
 *
 * Akses file: Android 11+ butuh izin "Akses semua file" (MANAGE_EXTERNAL_STORAGE; APK dipasang sendiri,
 * bukan lewat Play Store), Android 8-10 izin penyimpanan biasa. Cache aplikasi LAIN tidak bisa dihapus
 * aplikasi pihak ketiga sejak Android 6: tombolnya membuka pengaturan penyimpanan sistem.
 */
public class StorageActivity extends Activity {

    private static final long MIN_BYTES = 10L * 1024 * 1024;   // file >= 10 MB dianggap besar
    private static final int MAX_LIST = 300;
    private static final int REQ_PERM = 41;

    private static final int BG = Color.parseColor("#FBF6EE");
    private static final int PEACH = Color.parseColor("#F7996A");
    private static final int PEACH_SOFT = Color.parseColor("#FFE2D0");
    private static final int BROWN = Color.parseColor("#4A3428");
    private static final int MUTED = Color.parseColor("#8A7566");
    private static final int LINE = Color.parseColor("#F0E4D8");
    private static final int RED = Color.parseColor("#C0392B");

    private static final String[] KINDS = {"Semua", "Video", "Foto", "Dokumen", "APK", "Audio", "Arsip", "Lainnya"};

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbs = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed;
    private volatile int scanToken;

    private TextView storageText, cacheText, filesStatus;
    private ProgressBar storageBar, scanProgress;
    private LinearLayout chipRow, listBox, permBox, selectBar;
    private TextView selectText;
    private Button deleteBtn;

    private final List<Item> items = new ArrayList<>();
    private final Set<Item> selected = new HashSet<>();
    private String kind = "Semua";

    private static final class Item {
        final File file;
        final long size;
        final long modified;
        final String kind;

        Item(File file) {
            this.file = file;
            this.size = file.length();
            this.modified = file.lastModified();
            this.kind = kindOf(file.getName());
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        refreshStorage();
        refreshCache();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Kembali dari layar izin: pindai bila izin sudah diberikan
        if (hasFileAccess()) {
            permBox.setVisibility(View.GONE);
            if (items.isEmpty() && scanProgress.getVisibility() != View.VISIBLE) scan();
        } else {
            permBox.setVisibility(View.VISIBLE);
            filesStatus.setText("");
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        worker.shutdownNow();
        thumbs.shutdownNow();
        super.onDestroy();
    }

    // ---------------- Tampilan ----------------

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(8), dp(16), dp(96));
        scroll.addView(col);
        root.addView(scroll);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("←", 24, BROWN, true);
        back.setPadding(dp(8), dp(8), dp(16), dp(8));
        back.setContentDescription("Kembali");
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        bar.addView(text("Bersihkan Memori HP", 20, BROWN, true));
        col.addView(bar);

        // Ringkasan penyimpanan
        LinearLayout sum = card(col);
        sum.addView(text("Penyimpanan HP", 15, BROWN, true));
        storageBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        storageBar.setMax(1000);
        storageBar.setProgressTintList(android.content.res.ColorStateList.valueOf(PEACH));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12));
        sbLp.topMargin = dp(10);
        sum.addView(storageBar, sbLp);
        storageText = text("", 13, MUTED, false);
        storageText.setPadding(0, dp(6), 0, 0);
        sum.addView(storageText);

        // Cache
        LinearLayout cache = card(col);
        cache.addView(text("Cache", 15, BROWN, true));
        LinearLayout cacheRow = new LinearLayout(this);
        cacheRow.setGravity(Gravity.CENTER_VERTICAL);
        cacheRow.setPadding(0, dp(8), 0, 0);
        cacheText = text("Cache Liliya: menghitung…", 14, BROWN, false);
        cacheRow.addView(cacheText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button clear = pill("Hapus", true);
        clear.setOnClickListener(v -> clearCache());
        cacheRow.addView(clear);
        cache.addView(cacheRow);
        TextView other = text("Cache aplikasi lain (WhatsApp, YouTube, TikTok, dll.) hanya bisa dihapus dari Pengaturan HP.", 12, MUTED, false);
        other.setPadding(0, dp(10), 0, 0);
        cache.addView(other);
        Button sys = pill("Buka Pengaturan Penyimpanan", false);
        sys.setOnClickListener(v -> openSystemStorage());
        LinearLayout.LayoutParams sysLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        sysLp.topMargin = dp(8);
        cache.addView(sys, sysLp);

        // File besar
        TextView head = text("File besar (10 MB ke atas)", 15, BROWN, true);
        head.setPadding(dp(4), dp(20), 0, dp(2));
        col.addView(head);
        TextView hint = text("Ketuk file untuk memilih, ketuk ikon mata untuk melihat isinya dulu.", 12, MUTED, false);
        hint.setPadding(dp(4), 0, 0, dp(8));
        col.addView(hint);

        permBox = card(col);
        permBox.addView(text("Liliya perlu izin membaca file di HP untuk mencari file besar. File tidak dikirim ke mana pun.", 14, BROWN, false));
        Button grant = pill("Izinkan akses file", true);
        grant.setOnClickListener(v -> requestFileAccess());
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        gLp.topMargin = dp(10);
        permBox.addView(grant, gLp);
        permBox.setVisibility(View.GONE);

        HorizontalScrollView chips = new HorizontalScrollView(this);
        chips.setHorizontalScrollBarEnabled(false);
        chipRow = new LinearLayout(this);
        chips.addView(chipRow);
        col.addView(chips);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(dp(4), dp(8), 0, dp(8));
        scanProgress = new ProgressBar(this);
        scanProgress.setVisibility(View.GONE);
        statusRow.addView(scanProgress, new LinearLayout.LayoutParams(dp(20), dp(20)));
        filesStatus = text("", 13, MUTED, false);
        filesStatus.setPadding(dp(8), 0, 0, 0);
        statusRow.addView(filesStatus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView rescan = text("↻ Pindai ulang", 13, PEACH, true);
        rescan.setPadding(dp(8), dp(4), dp(4), dp(4));
        rescan.setOnClickListener(v -> { if (hasFileAccess()) scan(); });
        statusRow.addView(rescan);
        col.addView(statusRow);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(listBox);

        // Bilah bawah: jumlah dipilih + hapus
        selectBar = new LinearLayout(this);
        selectBar.setGravity(Gravity.CENTER_VERTICAL);
        selectBar.setPadding(dp(18), dp(10), dp(12), dp(10));
        selectBar.setBackground(round(BROWN, 20, 0));
        selectBar.setElevation(dp(6));
        selectText = text("", 14, Color.WHITE, true);
        selectBar.addView(selectText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView none = text("Batal", 14, Color.parseColor("#E8D9CC"), false);
        none.setPadding(dp(8), dp(8), dp(12), dp(8));
        none.setOnClickListener(v -> { selected.clear(); renderList(); });
        selectBar.addView(none);
        Button driveBtn = new Button(this);
        driveBtn.setAllCaps(false);
        driveBtn.setText("☁ Ke Drive");
        driveBtn.setTextColor(BROWN);
        driveBtn.setBackground(round(Color.WHITE, 20, 0));
        driveBtn.setPadding(dp(14), 0, dp(14), 0);
        driveBtn.setOnClickListener(v -> moveToDrive());
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        dLp.rightMargin = dp(8);
        selectBar.addView(driveBtn, dLp);
        deleteBtn = new Button(this);
        deleteBtn.setAllCaps(false);
        deleteBtn.setText("Hapus");
        deleteBtn.setTextColor(Color.WHITE);
        deleteBtn.setBackground(round(RED, 20, 0));
        deleteBtn.setPadding(dp(20), 0, dp(20), 0);
        deleteBtn.setOnClickListener(v -> confirmDelete());
        selectBar.addView(deleteBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));
        selectBar.setVisibility(View.GONE);
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        barLp.setMargins(dp(12), 0, dp(12), dp(14));
        root.addView(selectBar, barLp);

        setContentView(root);
        renderChips();
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.setBackground(round(Color.WHITE, 18, LINE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        parent.addView(c, lp);
        return c;
    }

    // ---------------- Penyimpanan & cache ----------------

    private void refreshStorage() {
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            long total = fs.getTotalBytes(), free = fs.getAvailableBytes(), used = total - free;
            storageBar.setProgress(total > 0 ? (int) (used * 1000 / total) : 0);
            storageText.setText("Terpakai " + human(used) + " dari " + human(total) + " · sisa " + human(free));
        } catch (Exception e) {
            storageText.setText("Ukuran penyimpanan tidak terbaca.");
        }
    }

    private List<File> cacheDirs() {
        List<File> dirs = new ArrayList<>();
        dirs.add(getCacheDir());
        dirs.add(getCodeCacheDir());
        File ext = getExternalCacheDir();
        if (ext != null) dirs.add(ext);
        return dirs;
    }

    private void refreshCache() {
        worker.execute(() -> {
            long size = 0;
            for (File d : cacheDirs()) size += dirSize(d);
            long s = size;
            ui(() -> cacheText.setText("Cache Liliya: " + human(s)));
        });
    }

    /** Menghapus cache saja (gambar web, file sementara, cache video). Login & pengaturan tetap aman. */
    private void clearCache() {
        try {
            WebView w = new WebView(this);
            w.clearCache(true);
            w.destroy();
        } catch (Exception ignored) {
            // WebView sedang diperbarui sistem: lewati
        }
        cacheText.setText("Cache Liliya: menghapus…");
        worker.execute(() -> {
            long before = 0;
            for (File d : cacheDirs()) before += dirSize(d);
            for (File d : cacheDirs()) deleteChildren(d);
            long after = 0;
            for (File d : cacheDirs()) after += dirSize(d);
            long freed = Math.max(0, before - after), now = after;
            ui(() -> {
                cacheText.setText("Cache Liliya: " + human(now));
                Toast.makeText(this, human(freed) + " dibebaskan", Toast.LENGTH_SHORT).show();
                refreshStorage();
            });
        });
    }

    private void openSystemStorage() {
        try {
            startActivity(new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS));
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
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
            Toast.makeText(this, "Nyalakan \"Izinkan akses untuk mengelola semua file\", lalu kembali", Toast.LENGTH_LONG).show();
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

    // ---------------- Pindai ----------------

    private void scan() {
        int token = ++scanToken;
        selected.clear();
        items.clear();
        renderList();
        scanProgress.setVisibility(View.VISIBLE);
        filesStatus.setText("Memindai…");
        worker.execute(() -> {
            File rootDir = Environment.getExternalStorageDirectory();
            String skipData = new File(rootDir, "Android/data").getAbsolutePath();
            String skipObb = new File(rootDir, "Android/obb").getAbsolutePath();
            List<Item> found = new ArrayList<>();
            ArrayDeque<File> stack = new ArrayDeque<>();
            stack.push(rootDir);
            int count = 0;
            long lastUi = 0;
            while (!stack.isEmpty()) {
                if (destroyed || token != scanToken) return;
                File dir = stack.pop();
                File[] children = dir.listFiles();
                if (children == null) continue;
                for (File f : children) {
                    String path = f.getAbsolutePath();
                    if (f.isDirectory()) {
                        if (!path.equals(skipData) && !path.equals(skipObb) && !isSymlink(f)) stack.push(f);
                    } else {
                        count++;
                        if (f.length() >= MIN_BYTES) found.add(new Item(f));
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastUi > 300) {
                    lastUi = now;
                    int c = count;
                    ui(() -> { if (token == scanToken) filesStatus.setText("Memindai… " + c + " file"); });
                }
            }
            Collections.sort(found, (a, b) -> Long.compare(b.size, a.size));
            int total = count;
            ui(() -> {
                if (token != scanToken) return;
                items.clear();
                items.addAll(found);
                scanProgress.setVisibility(View.GONE);
                long sum = 0;
                for (Item i : found) sum += i.size;
                filesStatus.setText(found.isEmpty() ? "Tidak ada file besar. " + total + " file diperiksa."
                        : found.size() + " file besar, total " + human(sum) + " (" + total + " file diperiksa)");
                renderChips();
                renderList();
            });
        });
    }

    private static boolean isSymlink(File f) {
        try {
            return !f.getCanonicalPath().equals(f.getAbsolutePath());
        } catch (Exception e) {
            return true;
        }
    }

    // ---------------- Daftar ----------------

    private void renderChips() {
        chipRow.removeAllViews();
        for (String k : KINDS) {
            int n = 0;
            long sum = 0;
            for (Item i : items) {
                if ("Semua".equals(k) || k.equals(i.kind)) { n++; sum += i.size; }
            }
            if (n == 0 && !"Semua".equals(k)) continue;
            boolean on = k.equals(kind);
            TextView chip = text(k + (items.isEmpty() ? "" : " · " + human(sum)), 13, on ? Color.WHITE : BROWN, on);
            chip.setPadding(dp(14), dp(8), dp(14), dp(8));
            chip.setBackground(round(on ? PEACH : Color.WHITE, 999, on ? PEACH : LINE));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            chip.setOnClickListener(v -> { kind = k; renderChips(); renderList(); });
            chipRow.addView(chip, lp);
        }
    }

    private void renderList() {
        listBox.removeAllViews();
        int shown = 0;
        SimpleDateFormat fmt = new SimpleDateFormat("d MMM yyyy", new Locale("id", "ID"));
        File rootDir = Environment.getExternalStorageDirectory();
        for (Item it : items) {
            if (!"Semua".equals(kind) && !kind.equals(it.kind)) continue;
            if (shown++ >= MAX_LIST) break;
            listBox.addView(row(it, fmt, rootDir));
        }
        updateSelectBar();
    }

    private View row(Item it, SimpleDateFormat fmt, File rootDir) {
        boolean on = selected.contains(it);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(6), dp(10));
        row.setBackground(round(on ? PEACH_SOFT : Color.WHITE, 16, on ? PEACH : LINE));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        TextView check = text(on ? "☑" : "☐", 22, on ? PEACH : MUTED, false);
        check.setPadding(0, 0, dp(8), 0);
        row.addView(check);

        FrameLayout thumbBox = new FrameLayout(this);
        thumbBox.setBackground(round(Color.parseColor("#F5EDE4"), 10, 0));
        TextView icon = text(emoji(it.kind), 22, BROWN, false);
        icon.setGravity(Gravity.CENTER);
        thumbBox.addView(icon, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setClipToOutline(true);
        img.setBackground(round(Color.TRANSPARENT, 10, 0));
        thumbBox.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(thumbBox, new LinearLayout.LayoutParams(dp(52), dp(52)));
        loadThumb(it, img);

        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        txt.setPadding(dp(10), 0, dp(4), 0);
        TextView name = text(it.file.getName(), 14, BROWN, true);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        txt.addView(name);
        TextView size = text(human(it.size) + " · " + fmt.format(new Date(it.modified)), 13, PEACH, true);
        txt.addView(size);
        TextView where = text(place(it.file, rootDir), 12, MUTED, false);
        where.setMaxLines(1);
        where.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        txt.addView(where);
        row.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView eye = text("👁", 20, BROWN, false);
        eye.setPadding(dp(10), dp(10), dp(10), dp(10));
        eye.setContentDescription("Lihat file");
        eye.setOnClickListener(v -> openFile(it));
        row.addView(eye);

        row.setOnClickListener(v -> {
            if (!selected.remove(it)) selected.add(it);
            int idx = listBox.indexOfChild(row);
            listBox.removeViewAt(idx);
            listBox.addView(row(it, new SimpleDateFormat("d MMM yyyy", new Locale("id", "ID")), rootDir), idx);
            updateSelectBar();
        });
        return row;
    }

    private void updateSelectBar() {
        if (selected.isEmpty()) {
            selectBar.setVisibility(View.GONE);
            return;
        }
        long sum = 0;
        for (Item i : selected) sum += i.size;
        selectText.setText(selected.size() + " dipilih · " + human(sum));
        selectBar.setVisibility(View.VISIBLE);
    }

    private void loadThumb(Item it, ImageView into) {
        if (Build.VERSION.SDK_INT < 29 || !("Video".equals(it.kind) || "Foto".equals(it.kind))) return;
        thumbs.execute(() -> {
            if (destroyed) return;
            try {
                Size s = new Size(dp(104), dp(104));
                Bitmap b = "Video".equals(it.kind) ? ThumbnailUtils.createVideoThumbnail(it.file, s, null)
                        : ThumbnailUtils.createImageThumbnail(it.file, s, null);
                ui(() -> into.setImageBitmap(b));
            } catch (Exception | OutOfMemoryError ignored) {
                // biarkan ikon
            }
        });
    }

    // ---------------- Buka & hapus ----------------

    /** Buka lewat alamat MediaStore (content://) supaya aplikasi lain boleh membacanya. */
    private void openFile(Item it) {
        Uri uri = mediaUri(it.file);
        if (uri == null) {
            MediaScannerConnection.scanFile(this, new String[]{it.file.getAbsolutePath()}, null, (p, u) ->
                    ui(() -> {
                        if (u != null) view(u, it.file);
                        else Toast.makeText(this, "File ini tidak bisa dibuka dari sini", Toast.LENGTH_SHORT).show();
                    }));
            return;
        }
        view(uri, it.file);
    }

    private void view(Uri uri, File f) {
        int dot = f.getName().lastIndexOf('.');
        String ext = dot >= 0 ? f.getName().substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime != null ? mime : "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(i, f.getName()));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Tidak ada aplikasi untuk membuka file ini", Toast.LENGTH_SHORT).show();
        }
    }

    private Uri mediaUri(File f) {
        Uri files = MediaStore.Files.getContentUri("external");
        try (Cursor c = getContentResolver().query(files, new String[]{MediaStore.Files.FileColumns._ID},
                MediaStore.Files.FileColumns.DATA + "=?", new String[]{f.getAbsolutePath()}, null)) {
            if (c != null && c.moveToFirst()) return ContentUris.withAppendedId(files, c.getLong(0));
        } catch (Exception ignored) {
            // cari lewat pemindai media
        }
        return null;
    }

    private void confirmDelete() {
        if (selected.isEmpty()) return;
        long sum = 0;
        StringBuilder names = new StringBuilder();
        int n = 0;
        for (Item i : selected) {
            sum += i.size;
            if (n++ < 5) names.append("• ").append(i.file.getName()).append('\n');
        }
        if (selected.size() > 5) names.append("• dan ").append(selected.size() - 5).append(" file lain\n");
        new AlertDialog.Builder(this)
                .setTitle("Hapus " + selected.size() + " file (" + human(sum) + ")?")
                .setMessage(names + "\nFile dihapus permanen dari HP dan tidak bisa dikembalikan.")
                .setNegativeButton("Batal", null)
                .setPositiveButton("Hapus", (d, w) -> deleteSelected())
                .show();
    }

    /** File terpilih dipindah ke Google Drive lewat STB (WiFi rumah), lalu dihapus dari HP setelah cocok. */
    private void moveToDrive() {
        if (selected.isEmpty()) return;
        if (DriveMoveService.STATE.running) {
            startActivity(new Intent(this, DriveMoveActivity.class));
            return;
        }
        List<String> paths = new ArrayList<>();
        long sum = 0;
        for (Item i : selected) {
            paths.add(i.file.getAbsolutePath());
            sum += i.size;
        }
        long total = sum;
        new Thread(() -> {
            boolean home = ServerRoute.isLiliyaReachable(ServerRoute.LAN_URL);
            ui(() -> {
                if (!home) {
                    new AlertDialog.Builder(this).setTitle("Belum di WiFi rumah")
                            .setMessage("Pindah ke Google Drive hanya bisa saat HP tersambung WiFi rumah (lewat STB).")
                            .setPositiveButton("Oke", null).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("Pindahkan " + paths.size() + " file (" + human(total) + ") ke Google Drive?")
                        .setMessage("File dikirim ke Drive folder \"HP Liliya\", lalu dihapus dari HP setelah terbukti tersimpan utuh.")
                        .setNegativeButton("Batal", null)
                        .setPositiveButton("Pindahkan", (d, w) -> {
                            DriveMoveService.start(this, paths, true);
                            selected.clear();
                            items.clear();          // dipindai ulang saat kembali ke layar ini
                            renderChips();
                            renderList();
                            startActivity(new Intent(this, DriveMoveActivity.class));
                        })
                        .show();
            });
        }).start();
    }

    private void deleteSelected() {
        List<Item> todo = new ArrayList<>(selected);
        deleteBtn.setEnabled(false);
        selectText.setText("Menghapus…");
        worker.execute(() -> {
            long freed = 0;
            int failed = 0;
            List<String> paths = new ArrayList<>();
            List<Item> gone = new ArrayList<>();
            for (Item i : todo) {
                if (i.file.delete() || !i.file.exists()) {
                    freed += i.size;
                    gone.add(i);
                    paths.add(i.file.getAbsolutePath());
                } else {
                    failed++;
                }
            }
            // Perbarui Galeri / MediaStore agar file yang dihapus tidak muncul lagi
            if (!paths.isEmpty()) MediaScannerConnection.scanFile(this, paths.toArray(new String[0]), null, null);
            long f = freed;
            int bad = failed;
            ui(() -> {
                items.removeAll(gone);
                selected.removeAll(gone);
                deleteBtn.setEnabled(true);
                renderChips();
                renderList();
                refreshStorage();
                String msg = human(f) + " dibebaskan" + (bad > 0 ? " · " + bad + " file gagal dihapus" : "");
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                long sum = 0;
                for (Item i : items) sum += i.size;
                filesStatus.setText(items.isEmpty() ? "Tidak ada file besar lagi." : items.size() + " file besar, total " + human(sum));
            });
        });
    }

    // ---------------- Pembantu ----------------

    static String kindOf(String name) {
        int dot = name.lastIndexOf('.');
        String e = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        switch (e) {
            case "mp4": case "mkv": case "mov": case "avi": case "3gp": case "webm": case "m4v": case "ts": case "flv":
                return "Video";
            case "jpg": case "jpeg": case "png": case "heic": case "heif": case "webp": case "gif": case "dng": case "bmp":
                return "Foto";
            case "pdf": case "doc": case "docx": case "xls": case "xlsx": case "ppt": case "pptx": case "txt": case "epub":
            case "odt": case "ods": case "odp": case "csv": case "rtf":
                return "Dokumen";
            case "apk": case "apks": case "xapk": case "apkm":
                return "APK";
            case "mp3": case "m4a": case "aac": case "wav": case "flac": case "ogg": case "opus": case "amr":
                return "Audio";
            case "zip": case "rar": case "7z": case "tar": case "gz": case "iso":
                return "Arsip";
            default:
                return "Lainnya";
        }
    }

    private static String emoji(String kind) {
        switch (kind) {
            case "Video": return "🎬";
            case "Foto": return "🖼";
            case "Dokumen": return "📄";
            case "APK": return "📦";
            case "Audio": return "🎵";
            case "Arsip": return "🗜";
            default: return "📁";
        }
    }

    /** Lokasi yang mudah dibaca, mis. "WhatsApp › Video" atau "Download". */
    private static String place(File f, File rootDir) {
        String parent = f.getParent() == null ? "" : f.getParent();
        String rel = parent.startsWith(rootDir.getAbsolutePath()) ? parent.substring(rootDir.getAbsolutePath().length()) : parent;
        if (rel.startsWith("/")) rel = rel.substring(1);
        rel = rel.replace("Android/media/com.whatsapp/WhatsApp/Media/", "WhatsApp › ")
                .replace("Android/media/com.whatsapp.w4b/WhatsApp Business/Media/", "WA Bisnis › ")
                .replace("DCIM/Camera", "Kamera")
                .replace("Download", "Unduhan");
        return rel.isEmpty() ? "Penyimpanan utama" : rel.replace("/", " › ");
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) sum += dirSize(k);
        return sum;
    }

    private static void deleteChildren(File dir) {
        File[] kids = dir == null ? null : dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) deleteChildren(k);
            //noinspection ResultOfMethodCallIgnored
            k.delete();
        }
    }

    static String human(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return String.format(new Locale("id", "ID"), "%.1f GB", bytes / 1073741824.0);
        if (bytes >= 1024L * 1024) return String.format(new Locale("id", "ID"), "%.0f MB", bytes / 1048576.0);
        if (bytes >= 1024) return String.format(new Locale("id", "ID"), "%.0f KB", bytes / 1024.0);
        return bytes + " B";
    }

    private void ui(Runnable r) {
        if (!destroyed) runOnUiThread(() -> { if (!destroyed) r.run(); });
    }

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
        b.setMinHeight(0);
        b.setMinimumHeight(0);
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
