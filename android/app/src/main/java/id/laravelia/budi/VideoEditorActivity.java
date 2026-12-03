package id.laravelia.budi;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.ChannelMixingAudioProcessor;
import androidx.media3.common.audio.ChannelMixingMatrix;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.OverlayEffect;
import androidx.media3.effect.OverlaySettings;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.TextOverlay;
import androidx.media3.effect.TextureOverlay;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import com.google.common.collect.ImmutableList;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Editor video sederhana, sepenuhnya OFFLINE di HP (tidak ada yang diunggah ke STB/internet).
 *
 * Tata letak mengikuti pola umum aplikasi edit video di HP:
 *  - pratinjau di atas (ketuk untuk putar/jeda);
 *  - garis waktu bergambar yang bisa digeser, dengan garis putih di tengah = posisi putar;
 *    pita teks (oranye) dan musik (hijau) di bawah deretan klip;
 *  - bilah alat berikon di bawah: alat utama (Tambah, Teks, Musik, Volume), atau alat untuk klip/teks
 *    yang sedang dipilih (Potong, Belah, Geser, Durasi, Hapus / Ubah, Hapus).
 * Pemilih memakai Photo Picker Android (tampilan Galeri). Pratinjau: ExoPlayer; ekspor: Media3 Transformer.
 */
@OptIn(markerClass = UnstableApi.class)
public class VideoEditorActivity extends Activity {

    /** Langsung buka pemilih Galeri saat editor dibuka (dari kartu di dashboard). */
    static final String EXTRA_PICK = "id.laravelia.budi.PICK";
    private static final int REQ_CLIPS = 11, REQ_MUSIC = 12, REQ_WRITE = 13;
    private static final long IMAGE_DEFAULT_MS = 3000;
    private static final int BG = Color.parseColor("#0E1014"), PANEL = Color.parseColor("#16191F"),
            CARD = Color.parseColor("#242833"), ACCENT = Color.parseColor("#F7996A"), TXT = Color.WHITE,
            MUTED = Color.parseColor("#9AA3B2"), TEXT_LANE = Color.parseColor("#E8833A"), MUSIC_LANE = Color.parseColor("#2F9E68");
    private static final int[] TEXT_COLORS = {Color.WHITE, Color.parseColor("#FFD43B"), Color.BLACK, Color.parseColor("#FF5A5F"), Color.parseColor("#4DABF7")};
    private static final String[] TEXT_COLOR_NAMES = {"Putih", "Kuning", "Hitam", "Merah", "Biru"};
    private static final float[] TEXT_SIZES = {0.045f, 0.065f, 0.09f};
    private static final String[] TEXT_SIZE_NAMES = {"Kecil", "Sedang", "Besar"};
    private static final String[] TEXT_POS_NAMES = {"Atas", "Tengah", "Bawah"};

    // ---------------- Model proyek ----------------
    private static final class Clip {
        Uri uri;
        String name;
        boolean image;
        long sourceMs;          // panjang asli (video); untuk foto = durasi tampil
        long startMs, endMs;    // bagian yang dipakai
        Bitmap preview;         // foto: gambar pratinjau
        final List<Bitmap> frames = new ArrayList<>();      // potongan gambar untuk garis waktu
        final List<Long> frameTimes = new ArrayList<>();

        long length() { return endMs - startMs; }

        Clip copy() {
            Clip c = new Clip();
            c.uri = uri; c.name = name; c.image = image; c.sourceMs = sourceMs;
            c.startMs = startMs; c.endMs = endMs; c.preview = preview;
            c.frames.addAll(frames); c.frameTimes.addAll(frameTimes);
            return c;
        }
    }

    private static final class TextItem {
        String text;
        int color = 0, size = 1, pos = 2;
        long startMs, endMs;
    }

    private final List<Clip> clips = new ArrayList<>();
    private final List<TextItem> texts = new ArrayList<>();
    private Uri musicUri;
    private String musicName;
    private long musicMs;
    private float musicVolume = 0.6f, videoVolume = 1f;

    // ---------------- Tampilan ----------------
    private FrameLayout previewBox, overlayBox;
    private PlayerView playerView;
    private ImageView imageView;
    private View emptyState;
    private TextView bigPlay, timeNow, timeTotal, playBtn, hint;
    private TimelineScroll timelineScroll;
    private LinearLayout clipsRow;
    private FrameLayout textLane, musicLane, timelineArea;
    private LinearLayout toolbar;
    private float pxPerMs;
    private int selClip = -1, selText = -1;

    // ---------------- Pratinjau ----------------
    private ExoPlayer player, musicPlayer;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean playing;
    private int curIdx = -1;
    private long globalPos, lastTick;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    // ---------------- Ekspor ----------------
    private Transformer transformer;
    private AlertDialog exportDialog;
    private File exportFile;
    private Uri savedUri;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(PANEL);
        buildUi();
        player = new ExoPlayer.Builder(this).build();
        playerView.setPlayer(player);
        musicPlayer = new ExoPlayer.Builder(this).build();
        musicPlayer.setRepeatMode(Player.REPEAT_MODE_ALL);
        handler.post(tick);
        receiveShared(getIntent());
        refreshAll();
        if (savedInstanceState == null && clips.isEmpty() && getIntent().getBooleanExtra(EXTRA_PICK, false)) pickClips();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receiveShared(intent);
    }

    /** Video/foto dari "Bagikan" galeri/WhatsApp langsung masuk sebagai klip. */
    private void receiveShared(Intent intent) {
        if (intent == null) return;
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                    : intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> list = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class)
                    : intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        List<Uri> safe = new ArrayList<>();
        for (Uri u : uris) if ("content".equals(u.getScheme())) safe.add(u);   // hanya content://
        if (!safe.isEmpty()) addClips(safe);
    }

    // =====================================================================================
    // Kerangka layar
    // =====================================================================================

    /** HorizontalScrollView yang memberi tahu saat digeser, dan membedakan geseran pengguna. */
    private static final class TimelineScroll extends HorizontalScrollView {
        interface Listener { void onScrolled(int x, boolean byUser); }
        Listener listener;
        boolean programmatic, touching;

        TimelineScroll(Context c) { super(c); }

        @Override
        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            if (listener != null) listener.onScrolled(l, !programmatic);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) touching = true;
            if (ev.getActionMasked() == MotionEvent.ACTION_UP || ev.getActionMasked() == MotionEvent.ACTION_CANCEL) touching = false;
            return super.onTouchEvent(ev);
        }

        void scrollToSilently(int x) {
            programmatic = true;
            scrollTo(x, 0);
            programmatic = false;
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);
        setContentView(root);

        // Bilah atas: tutup, judul, Simpan
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(6), dp(12), dp(6));
        TextView close = text("✕", 22, TXT, false);
        close.setPadding(dp(12), dp(4), dp(16), dp(4));
        close.setOnClickListener(v -> onBackPressed());
        bar.addView(close);
        bar.addView(text("Edit Video", 18, TXT, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView save = pill("Simpan", true);
        save.setOnClickListener(v -> askExport());
        bar.addView(save);
        root.addView(bar);

        // Pratinjau
        previewBox = new FrameLayout(this);
        previewBox.setBackgroundColor(Color.BLACK);
        playerView = new PlayerView(this);
        playerView.setUseController(false);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setShutterBackgroundColor(Color.BLACK);
        previewBox.addView(playerView, matchMatch());
        imageView = new ImageView(this);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imageView.setVisibility(View.GONE);
        previewBox.addView(imageView, matchMatch());
        overlayBox = new FrameLayout(this);
        previewBox.addView(overlayBox, matchMatch());
        bigPlay = text("▶", 34, TXT, false);
        bigPlay.setGravity(Gravity.CENTER);
        bigPlay.setBackground(roundBg(Color.argb(110, 0, 0, 0), 999));
        previewBox.addView(bigPlay, new FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER));
        emptyState = buildEmptyState();
        previewBox.addView(emptyState, matchMatch());
        previewBox.setOnClickListener(v -> togglePlay());
        int h = Math.round(getResources().getDisplayMetrics().heightPixels * 0.40f);
        root.addView(previewBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h));

        // Waktu & tombol putar
        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setGravity(Gravity.CENTER_VERTICAL);
        timeRow.setPadding(dp(16), dp(6), dp(16), dp(2));
        timeNow = text("0:00", 13, TXT, true);
        timeRow.addView(timeNow, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        playBtn = text("▶", 20, TXT, false);
        playBtn.setGravity(Gravity.CENTER);
        playBtn.setOnClickListener(v -> togglePlay());
        timeRow.addView(playBtn, new LinearLayout.LayoutParams(dp(56), dp(40)));
        timeTotal = text("0:00", 13, MUTED, false);
        timeTotal.setGravity(Gravity.END);
        timeRow.addView(timeTotal, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(timeRow);

        // Garis waktu
        timelineArea = new FrameLayout(this);
        timelineScroll = new TimelineScroll(this);
        timelineScroll.setHorizontalScrollBarEnabled(false);
        timelineScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout tracks = new LinearLayout(this);
        tracks.setOrientation(LinearLayout.VERTICAL);
        int half = getResources().getDisplayMetrics().widthPixels / 2;
        tracks.setPadding(half, dp(6), half, dp(6));
        clipsRow = new LinearLayout(this);
        clipsRow.setGravity(Gravity.CENTER_VERTICAL);
        tracks.addView(clipsRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(60)));
        textLane = new FrameLayout(this);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24));
        tl.topMargin = dp(6);
        tracks.addView(textLane, tl);
        musicLane = new FrameLayout(this);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24));
        ml.topMargin = dp(4);
        tracks.addView(musicLane, ml);
        timelineScroll.addView(tracks);
        timelineScroll.listener = (x, byUser) -> {
            if (!byUser || clips.isEmpty()) return;
            if (playing && timelineScroll.touching) pause();
            seekGlobal(Math.round(x / pxPerMs));
            updateTime();
        };
        timelineArea.addView(timelineScroll, matchMatch());
        View playhead = new View(this);
        playhead.setBackgroundColor(Color.WHITE);
        timelineArea.addView(playhead, new FrameLayout.LayoutParams(dp(2), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL));
        root.addView(timelineArea, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        hint = text("", 12, MUTED, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(12), dp(4), dp(12), dp(4));
        root.addView(hint);

        // Bilah alat
        HorizontalScrollView toolScroll = new HorizontalScrollView(this);
        toolScroll.setHorizontalScrollBarEnabled(false);
        toolScroll.setBackgroundColor(PANEL);
        toolbar = new LinearLayout(this);
        toolbar.setPadding(dp(6), dp(8), dp(6), dp(10));
        toolScroll.addView(toolbar);
        root.addView(toolScroll);
    }

    private View buildEmptyState() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Color.BLACK);
        box.setPadding(dp(24), 0, dp(24), 0);
        TextView icon = text("🎬", 44, TXT, false);
        icon.setGravity(Gravity.CENTER);
        box.addView(icon);
        TextView t = text("Mulai dengan memilih video atau foto", 16, TXT, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(10), 0, dp(4));
        box.addView(t);
        TextView s = text("Boleh pilih beberapa sekaligus; urutannya sesuai urutan dipilih.", 13, MUTED, false);
        s.setGravity(Gravity.CENTER);
        box.addView(s);
        TextView b = pill("＋  Pilih dari Galeri", true);
        b.setTextSize(16);
        b.setPadding(dp(24), dp(12), dp(24), dp(12));
        b.setOnClickListener(v -> pickClips());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(18);
        box.addView(b, lp);
        box.setClickable(true);
        return box;
    }

    // =====================================================================================
    // Garis waktu & bilah alat
    // =====================================================================================

    private void refreshAll() {
        long total = totalMs();
        if (selClip >= clips.size()) selClip = -1;
        if (selText >= texts.size()) selText = -1;
        // Skala: ±56 dp per detik; video panjang diperkecil agar tetap enak digeser
        float base = dp(56) / 1000f;
        pxPerMs = total > 120_000 ? Math.max(dp(6) / 1000f, base * 120_000f / total) : base;
        emptyState.setVisibility(clips.isEmpty() ? View.VISIBLE : View.GONE);
        timelineArea.setVisibility(clips.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        renderTimeline();
        renderToolbar();
        refreshPreview();
    }

    private void renderTimeline() {
        clipsRow.removeAllViews();
        for (int i = 0; i < clips.size(); i++) clipsRow.addView(clipBlock(i));
        // Tombol + di ujung deretan klip
        TextView add = text("＋", 24, Color.BLACK, true);
        add.setGravity(Gravity.CENTER);
        add.setBackground(roundBg(Color.WHITE, 10));
        add.setOnClickListener(v -> pickClips());
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(dp(48), dp(48));
        ap.leftMargin = dp(10);
        clipsRow.addView(add, ap);

        int width = Math.round(totalMs() * pxPerMs);
        textLane.removeAllViews();
        textLane.setMinimumWidth(width);
        for (int i = 0; i < texts.size(); i++) {
            TextItem t = texts.get(i);
            int idx = i;
            TextView barView = text("T  " + t.text, 11, Color.WHITE, true);
            barView.setSingleLine(true);
            barView.setEllipsize(TextUtils.TruncateAt.END);
            barView.setGravity(Gravity.CENTER_VERTICAL);
            barView.setPadding(dp(6), 0, dp(6), 0);
            GradientDrawable bg = roundBg(TEXT_LANE, 6);
            if (idx == selText) bg.setStroke(dp(2), Color.WHITE);
            barView.setBackground(bg);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.max(dp(24), Math.round((t.endMs - t.startMs) * pxPerMs)), ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = Math.round(t.startMs * pxPerMs);
            barView.setOnClickListener(v -> { selText = idx; selClip = -1; renderTimeline(); renderToolbar(); });
            textLane.addView(barView, lp);
        }
        if (texts.isEmpty() && width > 0) textLane.addView(laneChip("＋ Tambah teks", TEXT_LANE, v -> addTextAtPlayhead()),
                new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        musicLane.removeAllViews();
        musicLane.setMinimumWidth(width);
        if (musicUri == null && width > 0) musicLane.addView(laneChip("＋ Tambah musik", MUSIC_LANE, v -> pickMusic()),
                new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (musicUri != null && width > 0) {
            TextView mb = text("♪  " + musicName, 11, Color.WHITE, true);
            mb.setSingleLine(true);
            mb.setEllipsize(TextUtils.TruncateAt.END);
            mb.setGravity(Gravity.CENTER_VERTICAL);
            mb.setPadding(dp(6), 0, dp(6), 0);
            mb.setBackground(roundBg(MUSIC_LANE, 6));
            mb.setOnClickListener(v -> musicDialog());
            musicLane.addView(mb, new FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (clips.isEmpty()) hint.setText("");
        else if (selClip < 0 && selText < 0)
            hint.setText("Geser garis waktu untuk mencari posisi · Ketuk klip untuk memotong/membelah");
    }

    /** Tombol pintas bergaris tepi (jalur teks/musik yang masih kosong). */
    private TextView laneChip(String label, int color, View.OnClickListener l) {
        TextView t = text(label, 11, color, true);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable bg = roundBg(Color.TRANSPARENT, 6);
        bg.setStroke(dp(1), color);
        t.setBackground(bg);
        t.setOnClickListener(l);
        return t;
    }

    private void addTextAtPlayhead() {
        TextItem t = new TextItem();
        t.startMs = Math.min(globalPos, Math.max(0, totalMs() - 1000));
        t.endMs = Math.min(totalMs(), t.startMs + 3000);
        textDialog(t, true);
    }

    private View clipBlock(int i) {
        Clip c = clips.get(i);
        int w = Math.max(dp(16), Math.round(c.length() * pxPerMs));
        FrameLayout block = new FrameLayout(this);
        LinearLayout strip = new LinearLayout(this);
        // Potongan gambar yang berada di bagian klip yang dipakai
        List<Bitmap> show = new ArrayList<>();
        for (int k = 0; k < c.frames.size(); k++) {
            long t = c.frameTimes.get(k);
            if (c.image || (t >= c.startMs - 500 && t <= c.endMs + 500)) show.add(c.frames.get(k));
        }
        if (show.isEmpty() && !c.frames.isEmpty()) show.add(c.frames.get(0));
        int cells = Math.max(1, Math.min(show.isEmpty() ? 1 : 30, w / dp(44) + 1));
        for (int k = 0; k < cells; k++) {
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(Color.parseColor("#2A2F3A"));
            if (!show.isEmpty()) iv.setImageBitmap(show.get(Math.min(show.size() - 1, k * show.size() / cells)));
            strip.addView(iv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
        block.addView(strip, matchMatch());
        TextView dur = text(fmt(c.length()), 10, Color.WHITE, true);
        dur.setShadowLayer(3, 0, 0, Color.BLACK);
        dur.setPadding(dp(4), dp(2), dp(4), dp(2));
        block.addView(dur, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START));
        GradientDrawable border = new GradientDrawable();
        border.setColor(Color.TRANSPARENT);
        border.setCornerRadius(dp(6));
        border.setStroke(i == selClip ? dp(3) : dp(1), i == selClip ? Color.WHITE : BG);
        block.setForeground(border);
        block.setClipToOutline(true);
        block.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline o) { o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(6)); }
        });
        block.setOnClickListener(v -> {
            selClip = (selClip == i) ? -1 : i;
            selText = -1;
            renderTimeline();
            renderToolbar();
        });
        block.setLayoutParams(new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.MATCH_PARENT));
        return block;
    }

    private void renderToolbar() {
        toolbar.removeAllViews();
        if (clips.isEmpty()) {
            tool("➕", "Tambah klip", v -> pickClips());
            return;
        }
        if (selClip >= 0) {
            Clip c = clips.get(selClip);
            int i = selClip;
            hint.setText("Klip " + (i + 1) + " dipilih · " + fmt(c.length()));
            if (c.image) tool("⏱", "Durasi", v -> trimDialog(i));
            else {
                tool("✂️", "Potong", v -> trimDialog(i));
                tool("➗", "Belah", v -> splitAtPlayhead(i));
            }
            tool("⬅️", "Geser kiri", v -> move(i, -1));
            tool("➡️", "Geser kanan", v -> move(i, 1));
            tool("🗑️", "Hapus", v -> {
                pause();
                clips.remove(i);
                selClip = -1;
                refreshAll();
            });
            tool("✔️", "Selesai", v -> { selClip = -1; renderTimeline(); renderToolbar(); });
        } else if (selText >= 0) {
            TextItem t = texts.get(selText);
            int i = selText;
            hint.setText("Teks dipilih · " + fmt(t.startMs) + "–" + fmt(t.endMs));
            tool("✏️", "Ubah", v -> textDialog(t, false));
            tool("🎯", "Ke sini", v -> seekGlobal(t.startMs));
            tool("🗑️", "Hapus", v -> { texts.remove(i); selText = -1; refreshAll(); });
            tool("✔️", "Selesai", v -> { selText = -1; renderTimeline(); renderToolbar(); });
        } else {
            tool("➕", "Tambah klip", v -> pickClips());
            tool("🔤", "Teks", v -> addTextAtPlayhead());
            tool("🎵", musicUri == null ? "Musik" : "Ganti musik", v -> { if (musicUri == null) pickMusic(); else musicDialog(); });
            tool("🔊", "Volume", v -> volumeDialog());
        }
    }

    private void tool(String icon, String label, View.OnClickListener l) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(4), dp(4), dp(4), dp(4));
        TextView i = text(icon, 22, TXT, false);
        i.setGravity(Gravity.CENTER);
        b.addView(i);
        TextView t = text(label, 11, TXT, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(3), 0, 0);
        b.addView(t);
        b.setOnClickListener(l);
        b.setBackground(roundBg(Color.TRANSPARENT, 12));
        toolbar.addView(b, new LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    // =====================================================================================
    // Klip: tambah, potong, belah, urutkan
    // =====================================================================================

    /** Pemilih Galeri resmi Android (Photo Picker); HP lama memakai pemilih biasa. */
    private void pickClips() {
        pause();
        Intent i;
        boolean photoPicker = Build.VERSION.SDK_INT >= 33
                || (Build.VERSION.SDK_INT >= 30 && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2);
        if (photoPicker) {
            i = new Intent("android.provider.action.PICK_IMAGES");     // = MediaStore.ACTION_PICK_IMAGES
            i.putExtra("android.provider.extra.PICK_IMAGES_MAX", 50);
        } else {
            i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "image/*"});
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.addCategory(Intent.CATEGORY_OPENABLE);
        }
        try {
            startActivityForResult(i, REQ_CLIPS);
        } catch (ActivityNotFoundException e) {
            toast("Tidak ada aplikasi Galeri/pemilih file");
        }
    }

    private void pickMusic() {
        pause();
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        try {
            startActivityForResult(i, REQ_MUSIC);
        } catch (ActivityNotFoundException e) {
            toast("Tidak ada aplikasi pemilih file");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_CLIPS) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int k = 0; k < data.getClipData().getItemCount(); k++) uris.add(data.getClipData().getItemAt(k).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            addClips(uris);
        } else if (requestCode == REQ_MUSIC && data.getData() != null) {
            Uri u = data.getData();
            worker.execute(() -> {
                long ms = durationOf(u);
                String name = displayName(u);
                runOnUiThread(() -> {
                    if (ms <= 0) { toast("Berkas musik tidak bisa dibaca"); return; }
                    musicUri = u; musicName = name; musicMs = ms;
                    musicPlayer.setMediaItem(MediaItem.fromUri(u));
                    musicPlayer.setVolume(musicVolume);
                    musicPlayer.prepare();
                    syncMusic();
                    renderTimeline();
                    renderToolbar();
                    toast("Musik ditambahkan");
                });
            });
        }
    }

    private void addClips(List<Uri> uris) {
        if (uris.isEmpty()) return;
        hint.setText("Memuat " + uris.size() + " klip…");
        worker.execute(() -> {
            List<Clip> got = new ArrayList<>();
            int bad = 0;
            for (Uri u : uris) {
                Clip c = loadClip(u);
                if (c == null) bad++; else got.add(c);
            }
            int failed = bad;
            runOnUiThread(() -> {
                clips.addAll(got);
                if (failed > 0) toast(failed + " berkas tidak bisa dibaca");
                selClip = -1;
                refreshAll();
            });
        });
    }

    private Clip loadClip(Uri u) {
        String type = getContentResolver().getType(u);
        Clip c = new Clip();
        c.uri = u;
        c.name = displayName(u);
        c.image = type != null && type.startsWith("image/");
        try {
            if (c.image) {
                c.preview = decodeImage(u, 1280);
                if (c.preview == null) return null;
                c.frames.add(Bitmap.createScaledBitmap(c.preview, 120, Math.max(1, 120 * c.preview.getHeight() / c.preview.getWidth()), true));
                c.frameTimes.add(0L);
                c.sourceMs = IMAGE_DEFAULT_MS;
                c.startMs = 0;
                c.endMs = IMAGE_DEFAULT_MS;
                return c;
            }
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(this, u);
                String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                c.sourceMs = d == null ? 0 : Long.parseLong(d);
                if (c.sourceMs <= 0) return null;
                // Potongan gambar untuk garis waktu: kira-kira tiap 2 detik, 4..20 buah
                int n = (int) Math.max(4, Math.min(20, c.sourceMs / 2000));
                for (int k = 0; k < n; k++) {
                    long t = c.sourceMs * k / n + c.sourceMs / (2L * n);
                    Bitmap f = Build.VERSION.SDK_INT >= 27
                            ? r.getScaledFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 120, 120)
                            : r.getFrameAtTime(t * 1000);
                    if (f != null) { c.frames.add(f); c.frameTimes.add(t); }
                }
            } finally {
                r.release();
            }
            c.startMs = 0;
            c.endMs = c.sourceMs;
            return c;
        } catch (Exception e) {
            return null;
        }
    }

    private void trimDialog(int i) {
        pause();
        Clip c = clips.get(i);
        LinearLayout box = dialogBox();
        if (c.image) {
            TextView l = text("", 15, Color.BLACK, false);
            SeekBar s = new SeekBar(this);
            s.setMax(29);    // 1..30 detik
            s.setProgress((int) (c.length() / 1000) - 1);
            l.setText("Tampil selama " + (s.getProgress() + 1) + " detik");
            s.setOnSeekBarChangeListener(simpleSeek(p -> l.setText("Tampil selama " + (p + 1) + " detik")));
            box.addView(l);
            box.addView(s);
            new AlertDialog.Builder(this).setTitle("Durasi foto").setView(box)
                    .setNegativeButton("Batal", null)
                    .setPositiveButton("Simpan", (d, w) -> { c.endMs = (s.getProgress() + 1) * 1000L; refreshAll(); })
                    .show();
            return;
        }
        int max = (int) c.sourceMs;
        box.addView(text("Geser untuk memilih bagian yang dipakai. Pratinjau di atas ikut berpindah.", 13, Color.DKGRAY, false));
        TextView ls = text("", 15, Color.BLACK, true), le = text("", 15, Color.BLACK, true);
        ls.setPadding(0, dp(12), 0, 0);
        le.setPadding(0, dp(12), 0, 0);
        SeekBar ss = new SeekBar(this), se = new SeekBar(this);
        ss.setMax(max);
        se.setMax(max);
        ss.setProgress((int) c.startMs);
        se.setProgress((int) c.endMs);
        TextView len = text("", 13, Color.DKGRAY, false);
        len.setPadding(0, dp(10), 0, 0);
        Runnable upd = () -> {
            ls.setText("Awal: " + fmtPrecise(ss.getProgress()));
            le.setText("Akhir: " + fmtPrecise(se.getProgress()));
            len.setText("Panjang klip menjadi " + fmt(Math.max(0, se.getProgress() - ss.getProgress())) + " (asli " + fmt(c.sourceMs) + ")");
        };
        upd.run();
        // Pratinjau langsung: tampilkan bingkai di posisi yang sedang digeser
        ss.setOnSeekBarChangeListener(simpleSeek(p -> {
            if (p > se.getProgress() - 300) ss.setProgress(Math.max(0, se.getProgress() - 300));
            previewSource(c, ss.getProgress());
            upd.run();
        }));
        se.setOnSeekBarChangeListener(simpleSeek(p -> {
            if (p < ss.getProgress() + 300) se.setProgress(Math.min(max, ss.getProgress() + 300));
            previewSource(c, se.getProgress());
            upd.run();
        }));
        box.addView(ls);
        box.addView(ss);
        box.addView(le);
        box.addView(se);
        box.addView(len);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle("Potong klip " + (i + 1)).setView(box)
                .setNegativeButton("Batal", (d, w) -> refreshPreview())
                .setPositiveButton("Simpan", (d, w) -> {
                    c.startMs = ss.getProgress();
                    c.endMs = Math.max(c.startMs + 300, se.getProgress());
                    refreshAll();
                    seekGlobal(clipStart(i));
                })
                .create();
        // Dialog di bawah agar pratinjau di atas tetap terlihat saat menggeser
        if (dlg.getWindow() != null) dlg.getWindow().setGravity(Gravity.BOTTOM);
        dlg.show();
    }

    /** Pratinjau bingkai video asli pada posisi tertentu (dipakai saat memotong). */
    private void previewSource(Clip c, long ms) {
        curIdx = -1;
        imageView.setVisibility(View.GONE);
        playerView.setVisibility(View.VISIBLE);
        player.setMediaItem(MediaItem.fromUri(c.uri));
        player.prepare();
        player.seekTo(ms);
        player.setPlayWhenReady(false);
    }

    private void splitAtPlayhead(int i) {
        Clip c = clips.get(i);
        long start = clipStart(i);
        long local = globalPos - start;
        if (local < 300 || local > c.length() - 300) {
            toast("Geser garis waktu sampai garis putih berada DI DALAM klip " + (i + 1) + ", lalu ketuk Belah");
            return;
        }
        pause();
        Clip b = c.copy();
        c.endMs = c.startMs + local;
        b.startMs = c.endMs;
        clips.add(i + 1, b);
        selClip = i + 1;
        refreshAll();
        toast("Klip dibelah menjadi dua");
    }

    private void move(int i, int d) {
        int j = i + d;
        if (j < 0 || j >= clips.size()) return;
        pause();
        Collections.swap(clips, i, j);
        selClip = j;
        refreshAll();
    }

    // =====================================================================================
    // Teks, musik, volume
    // =====================================================================================

    private void textDialog(TextItem t, boolean isNew) {
        pause();
        LinearLayout box = dialogBox();
        EditText input = new EditText(this);
        input.setHint("Tulis teks/judul");
        if (t.text != null) input.setText(t.text);
        box.addView(input);
        RadioGroup color = radios(box, "Warna", TEXT_COLOR_NAMES, t.color);
        RadioGroup size = radios(box, "Ukuran", TEXT_SIZE_NAMES, t.size);
        RadioGroup pos = radios(box, "Posisi", TEXT_POS_NAMES, t.pos);
        long total = totalMs();
        TextView ls = text("", 14, Color.BLACK, false), ld = text("", 14, Color.BLACK, false);
        SeekBar ss = new SeekBar(this), sd = new SeekBar(this);
        ss.setMax((int) Math.max(0, total - 500));
        ss.setProgress((int) t.startMs);
        sd.setMax(59);     // 1..60 detik
        sd.setProgress((int) Math.max(0, (t.endMs - t.startMs) / 1000 - 1));
        Runnable upd = () -> {
            ls.setText("Mulai tampil: " + fmtPrecise(ss.getProgress()));
            ld.setText("Tampil selama: " + (sd.getProgress() + 1) + " detik");
        };
        upd.run();
        ss.setOnSeekBarChangeListener(simpleSeek(p -> upd.run()));
        sd.setOnSeekBarChangeListener(simpleSeek(p -> upd.run()));
        box.addView(ls);
        box.addView(ss);
        box.addView(ld);
        box.addView(sd);
        new AlertDialog.Builder(this).setTitle(isNew ? "Tambah teks" : "Ubah teks").setView(wrapScroll(box))
                .setNegativeButton("Batal", null)
                .setPositiveButton("Simpan", (d, w) -> {
                    String s = input.getText().toString().trim();
                    if (s.isEmpty()) { toast("Teks kosong"); return; }
                    t.text = s;
                    t.color = checked(color);
                    t.size = checked(size);
                    t.pos = checked(pos);
                    t.startMs = ss.getProgress();
                    t.endMs = Math.min(total, t.startMs + (sd.getProgress() + 1) * 1000L);
                    if (isNew) texts.add(t);
                    selText = -1;
                    refreshAll();
                    seekGlobal(t.startMs);
                })
                .show();
    }

    private void musicDialog() {
        pause();
        LinearLayout box = dialogBox();
        box.addView(text(musicName + " (" + fmt(musicMs) + ")", 14, Color.BLACK, true));
        box.addView(text("Musik diulang otomatis bila lebih pendek dari video.", 13, Color.DKGRAY, false));
        box.addView(volumeRow("Volume musik", musicVolume, f -> { musicVolume = f; musicPlayer.setVolume(f); }));
        new AlertDialog.Builder(this).setTitle("Musik latar").setView(box)
                .setPositiveButton("Selesai", null)
                .setNeutralButton("Hapus musik", (d, w) -> {
                    musicUri = null;
                    musicPlayer.stop();
                    musicPlayer.clearMediaItems();
                    renderTimeline();
                    renderToolbar();
                })
                .setNegativeButton("Ganti", (d, w) -> pickMusic())
                .show();
    }

    private void volumeDialog() {
        pause();
        LinearLayout box = dialogBox();
        box.addView(volumeRow("Suara asli video", videoVolume, f -> { videoVolume = f; player.setVolume(f); }));
        if (musicUri != null) box.addView(volumeRow("Musik latar", musicVolume, f -> { musicVolume = f; musicPlayer.setVolume(f); }));
        box.addView(text("Geser ke 0% untuk membisukan.", 13, Color.DKGRAY, false));
        new AlertDialog.Builder(this).setTitle("Volume").setView(box).setPositiveButton("Selesai", null).show();
    }

    private interface FloatSink { void set(float f); }

    private View volumeRow(String label, float value, FloatSink sink) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(12), 0, 0);
        TextView l = text(label + ": " + Math.round(value * 100) + "%", 15, Color.BLACK, false);
        box.addView(l);
        SeekBar s = new SeekBar(this);
        s.setMax(100);
        s.setProgress(Math.round(value * 100));
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean u) { sink.set(p / 100f); l.setText(label + ": " + p + "%"); }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        box.addView(s);
        return box;
    }

    /** Pecah teks panjang menjadi beberapa baris agar tidak keluar dari bingkai video. */
    private static String wrap(String s, int maxChars) {
        StringBuilder out = new StringBuilder();
        for (String para : s.split("\n")) {
            int line = 0;
            for (String w : para.split(" ")) {
                if (line > 0 && line + 1 + w.length() > maxChars) { out.append('\n'); line = 0; }
                else if (line > 0) { out.append(' '); line++; }
                out.append(w);
                line += w.length();
            }
            out.append('\n');
        }
        return out.toString().trim();
    }

    private void renderOverlays() {
        overlayBox.removeAllViews();
        int h = previewBox.getHeight() > 0 ? previewBox.getHeight() : dp(240);
        for (TextItem t : texts) {
            TextView tv = new TextView(this);
            tv.setText(wrap(t.text, 26));
            tv.setTextColor(TEXT_COLORS[t.color]);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, h * TEXT_SIZES[t.size]);
            tv.setBackgroundColor(Color.argb(120, 0, 0, 0));
            tv.setPadding(dp(6), dp(2), dp(6), dp(2));
            int g = t.pos == 0 ? Gravity.TOP : t.pos == 1 ? Gravity.CENTER_VERTICAL : Gravity.BOTTOM;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, g | Gravity.CENTER_HORIZONTAL);
            lp.topMargin = lp.bottomMargin = Math.round(h * 0.08f);
            tv.setTag(t);
            overlayBox.addView(tv, lp);
        }
        updateOverlayVisibility();
    }

    private void updateOverlayVisibility() {
        for (int i = 0; i < overlayBox.getChildCount(); i++) {
            View v = overlayBox.getChildAt(i);
            TextItem t = (TextItem) v.getTag();
            v.setVisibility(globalPos >= t.startMs && globalPos < t.endMs ? View.VISIBLE : View.INVISIBLE);
        }
    }

    // =====================================================================================
    // Pratinjau (urut klip; video lewat ExoPlayer, foto lewat ImageView)
    // =====================================================================================

    private long totalMs() {
        long s = 0;
        for (Clip c : clips) s += c.length();
        return s;
    }

    private long clipStart(int idx) {
        long s = 0;
        for (int k = 0; k < idx; k++) s += clips.get(k).length();
        return s;
    }

    private void refreshPreview() {
        long total = totalMs();
        if (clips.isEmpty()) {
            pause();
            curIdx = -1;
            player.stop();
            player.clearMediaItems();
            imageView.setVisibility(View.GONE);
            globalPos = 0;
        } else {
            curIdx = -1;     // paksa muat ulang klip (bisa saja sudah dipotong/diurutkan ulang)
            seekGlobal(Math.min(globalPos, Math.max(0, total - 1)));
        }
        previewBox.post(this::renderOverlays);
        updateTime();
        updatePlayIcons();
    }

    private void seekGlobal(long ms) {
        if (clips.isEmpty()) return;
        ms = Math.max(0, Math.min(ms, totalMs() - 1));
        long acc = 0;
        int idx = clips.size() - 1;
        for (int k = 0; k < clips.size(); k++) {
            if (ms < acc + clips.get(k).length()) { idx = k; break; }
            acc += clips.get(k).length();
        }
        globalPos = ms;
        showClip(idx, ms - clipStart(idx));
        syncMusic();
        updateOverlayVisibility();
        if (!timelineScroll.touching) timelineScroll.scrollToSilently(Math.round(globalPos * pxPerMs));
    }

    private void showClip(int idx, long localMs) {
        Clip c = clips.get(idx);
        boolean sameVideo = idx == curIdx && !c.image;
        curIdx = idx;
        if (c.image) {
            player.pause();
            playerView.setVisibility(View.INVISIBLE);
            imageView.setImageBitmap(c.preview);
            imageView.setVisibility(View.VISIBLE);
        } else {
            imageView.setVisibility(View.GONE);
            playerView.setVisibility(View.VISIBLE);
            if (!sameVideo) {
                player.setMediaItem(clippedItem(c));
                player.prepare();
            }
            player.setVolume(videoVolume);
            player.seekTo(localMs);
            player.setPlayWhenReady(playing);
        }
    }

    private static MediaItem clippedItem(Clip c) {
        return new MediaItem.Builder().setUri(c.uri)
                .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(c.startMs).setEndPositionMs(c.endMs).build())
                .build();
    }

    private void togglePlay() {
        if (playing) pause(); else play();
    }

    private void play() {
        if (clips.isEmpty()) return;
        if (globalPos >= totalMs() - 50) seekGlobal(0);
        playing = true;
        lastTick = SystemClock.elapsedRealtime();
        if (curIdx < 0) seekGlobal(globalPos);
        if (curIdx >= 0 && !clips.get(curIdx).image) player.play();
        if (musicUri != null) { syncMusic(); musicPlayer.play(); }
        updatePlayIcons();
    }

    private void pause() {
        playing = false;
        if (player != null) player.pause();
        if (musicPlayer != null) musicPlayer.pause();
        updatePlayIcons();
    }

    private void updatePlayIcons() {
        if (playBtn == null) return;
        playBtn.setText(playing ? "❚❚" : "▶");
        bigPlay.setVisibility(!playing && !clips.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void syncMusic() {
        if (musicUri == null || musicMs <= 0) return;
        musicPlayer.seekTo(globalPos % musicMs);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            if (playing && curIdx >= 0 && curIdx < clips.size()) {
                Clip c = clips.get(curIdx);
                long start = clipStart(curIdx);
                if (c.image) globalPos += now - lastTick;
                else globalPos = start + Math.min(player.getCurrentPosition(), c.length());
                boolean ended = c.image ? globalPos >= start + c.length()
                        : player.getPlaybackState() == Player.STATE_ENDED || player.getCurrentPosition() >= c.length() - 30;
                if (ended) {
                    if (curIdx + 1 < clips.size()) {
                        globalPos = start + c.length();
                        showClip(curIdx + 1, 0);
                    } else {
                        globalPos = totalMs();
                        pause();
                    }
                }
                updateOverlayVisibility();
                if (!timelineScroll.touching) timelineScroll.scrollToSilently(Math.round(globalPos * pxPerMs));
                updateTime();
            }
            lastTick = now;
            handler.postDelayed(this, 33);
        }
    };

    private void updateTime() {
        timeNow.setText(fmt(globalPos));
        timeTotal.setText(fmt(totalMs()));
    }

    // =====================================================================================
    // Ekspor (Media3 Transformer)
    // =====================================================================================

    private void askExport() {
        if (clips.isEmpty()) { toast("Pilih video dulu"); return; }
        pause();
        LinearLayout box = dialogBox();
        RadioGroup fmtGroup = radios(box, "Format", new String[]{"9:16 (TikTok/Reels/Status)", "16:9 (YouTube)", "1:1 (Kotak)"}, 0);
        RadioGroup q = radios(box, "Kualitas", new String[]{"720p (lebih kecil & cepat)", "1080p (lebih tajam)"}, 1);
        box.addView(text("Semua diproses di HP ini tanpa internet.", 12, Color.DKGRAY, false));
        new AlertDialog.Builder(this).setTitle("Simpan video").setView(box)
                .setNegativeButton("Batal", null)
                .setPositiveButton("Simpan", (d, w) -> startExport(checked(fmtGroup), checked(q) == 1))
                .show();
    }

    private void startExport(int format, boolean hd) {
        int shortSide = hd ? 1080 : 720;
        int w, h;
        if (format == 0) { w = shortSide; h = shortSide * 16 / 9; }
        else if (format == 1) { w = shortSide * 16 / 9; h = shortSide; }
        else { w = shortSide; h = shortSide; }
        Composition composition;
        try {
            composition = buildComposition(w, h);
        } catch (Exception e) {
            showResult("Gagal menyiapkan video: " + e.getMessage(), false);
            return;
        }
        exportFile = new File(getCacheDir(), "liliya-edit-" + System.currentTimeMillis() + ".mp4");
        transformer = new Transformer.Builder(this)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition c, ExportResult r) { onExportDone(); }

                    @Override
                    public void onError(Composition c, ExportResult r, ExportException e) {
                        onExportFailed(e, hd);
                    }
                })
                .build();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        showProgressDialog();
        transformer.start(composition, exportFile.getAbsolutePath());
        handler.post(progressTick);
    }

    private Composition buildComposition(int w, int h) {
        // Efek video dipasang PER KLIP: efek video di tingkat Composition diabaikan Media3 1.4
        // (terbukti di HP: teks tidak muncul di hasil). Ukuran keluaran sama untuk semua klip.
        List<EditedMediaItem> items = new ArrayList<>();
        int maxChars = w < h ? 22 : 38;
        long clipStartMs = 0;
        for (Clip c : clips) {
            MediaItem mi = c.image
                    ? new MediaItem.Builder().setUri(c.uri).setImageDurationMs(c.length()).build()
                    : clippedItem(c);
            EditedMediaItem.Builder b = new EditedMediaItem.Builder(mi);
            if (c.image) b.setFrameRate(30);
            List<Effect> videoEffects = new ArrayList<>();
            videoEffects.add(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT));
            ImmutableList.Builder<TextureOverlay> overlays = ImmutableList.builder();
            int n = 0;
            for (TextItem t : texts) {
                if (t.endMs > clipStartMs && t.startMs < clipStartMs + c.length()) {
                    overlays.add(new TimedText(t, wrap(t.text, maxChars), h, clipStartMs));
                    n++;
                }
            }
            if (n > 0) videoEffects.add(new OverlayEffect(overlays.build()));
            List<AudioProcessor> audio = Math.abs(videoVolume - 1f) > 0.001f && videoVolume > 0.001f
                    ? volume(videoVolume) : Collections.emptyList();
            b.setEffects(new Effects(audio, videoEffects));
            if (videoVolume <= 0.001f) b.setRemoveAudio(true);
            items.add(b.build());
            clipStartMs += c.length();
        }
        List<EditedMediaItemSequence> seqs = new ArrayList<>();
        seqs.add(new EditedMediaItemSequence(items));
        if (musicUri != null) {
            EditedMediaItem music = new EditedMediaItem.Builder(MediaItem.fromUri(musicUri))
                    .setRemoveVideo(true)
                    .setEffects(new Effects(volume(musicVolume), Collections.emptyList()))
                    .build();
            seqs.add(new EditedMediaItemSequence(Collections.singletonList(music), /* isLooping= */ true));
        }
        return new Composition.Builder(seqs)
                // Foto & video tanpa suara tetap diberi trek suara (hening) agar bisa digabung dan dicampur musik
                .experimentalSetForceAudioTrack(true)
                .build();
    }

    /**
     * Teks pada satu klip yang hanya tampil di rentang waktunya (waktu = posisi di video hasil).
     * Stempel waktu bingkai yang diterima efek per klip bisa mulai dari 0, dari posisi klip di video, atau
     * dari titik potong sumber (berbeda antar versi Media3). Karena itu waktu dihitung dari bingkai PERTAMA
     * klip: posisi di video = awal klip + (stempel - stempel bingkai pertama).
     */
    private static final class TimedText extends TextOverlay {
        private final SpannableString text, blank = new SpannableString(" ");
        private final long startUs, endUs, clipStartUs;
        private long baseUs = Long.MIN_VALUE;
        private final OverlaySettings settings;

        TimedText(TextItem t, String wrapped, int frameHeight, long clipStartMs) {
            startUs = t.startMs * 1000;
            endUs = t.endMs * 1000;
            clipStartUs = clipStartMs * 1000;
            text = new SpannableString(wrapped);
            int n = wrapped.length();
            text.setSpan(new ForegroundColorSpan(TEXT_COLORS[t.color]), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new AbsoluteSizeSpan(Math.round(frameHeight * TEXT_SIZES[t.size])), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new StyleSpan(Typeface.BOLD), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new BackgroundColorSpan(Color.argb(120, 0, 0, 0)), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            float y = t.pos == 0 ? 0.78f : t.pos == 1 ? 0f : -0.78f;     // koordinat -1..1, atas = positif
            settings = new OverlaySettings.Builder().setBackgroundFrameAnchor(0f, y).build();
        }

        @Override
        public SpannableString getText(long presentationTimeUs) {
            if (baseUs == Long.MIN_VALUE) baseUs = presentationTimeUs;
            long g = clipStartUs + (presentationTimeUs - baseUs);
            return g >= startUs && g < endUs ? text : blank;
        }

        @Override
        public OverlaySettings getOverlaySettings(long presentationTimeUs) {
            return settings;
        }
    }

    private static List<AudioProcessor> volume(float v) {
        ChannelMixingAudioProcessor p = new ChannelMixingAudioProcessor();
        for (int ch = 1; ch <= 2; ch++) p.putChannelMixingMatrix(ChannelMixingMatrix.create(ch, ch).scaleBy(v));
        List<AudioProcessor> list = new ArrayList<>();
        list.add(p);
        return list;
    }

    private ProgressBar exportBar;
    private TextView exportLabel;
    private final ProgressHolder progressHolder = new ProgressHolder();

    private void showProgressDialog() {
        LinearLayout box = dialogBox();
        exportLabel = text("Menyiapkan…", 14, Color.BLACK, false);
        box.addView(exportLabel);
        exportBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        exportBar.setMax(100);
        box.addView(exportBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(text("Jangan tutup layar ini. Video lebih panjang butuh waktu lebih lama.", 12, Color.DKGRAY, false));
        exportDialog = new AlertDialog.Builder(this).setTitle("Membuat video").setView(box).setCancelable(false)
                .setNegativeButton("Batalkan", (d, w) -> cancelExport())
                .show();
    }

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            if (transformer == null) return;
            int state = transformer.getProgress(progressHolder);
            if (state == Transformer.PROGRESS_STATE_AVAILABLE && exportBar != null) {
                exportBar.setProgress(progressHolder.progress);
                exportLabel.setText("Memproses… " + progressHolder.progress + "%");
            }
            handler.postDelayed(this, 400);
        }
    };

    private void cancelExport() {
        handler.removeCallbacks(progressTick);
        if (transformer != null) transformer.cancel();
        transformer = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (exportFile != null) exportFile.delete();
        toast("Dibatalkan");
    }

    private void onExportDone() {
        handler.removeCallbacks(progressTick);
        transformer = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (exportDialog != null) exportDialog.dismiss();
        saveToGallery();
    }

    private void onExportFailed(ExportException e, boolean hd) {
        handler.removeCallbacks(progressTick);
        transformer = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (exportDialog != null) exportDialog.dismiss();
        if (exportFile != null) exportFile.delete();
        String hint = hd ? "\n\nCoba simpan dengan kualitas 720p; sebagian HP tidak sanggup 1080p." : "";
        showResult("Video gagal dibuat (" + e.getErrorCodeName() + ")." + hint, false);
    }

    private void saveToGallery() {
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE);
            return;
        }
        String name = "Liliya_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new java.util.Date()) + ".mp4";
        worker.execute(() -> {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                    v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                    v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Liliya");
                    v.put(MediaStore.Video.Media.IS_PENDING, 1);
                    Uri uri = getContentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                    if (uri == null) throw new IllegalStateException("Galeri menolak menyimpan");
                    try (InputStream in = new FileInputStream(exportFile); OutputStream out = getContentResolver().openOutputStream(uri)) {
                        copy(in, out);
                    }
                    v.clear();
                    v.put(MediaStore.Video.Media.IS_PENDING, 0);
                    getContentResolver().update(uri, v, null, null);
                    savedUri = uri;
                    runOnUiThread(() -> showResult("Video tersimpan di Galeri (folder Movies/Liliya).", true));
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Liliya");
                    if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("Folder tidak bisa dibuat");
                    File dst = new File(dir, name);
                    try (InputStream in = new FileInputStream(exportFile); OutputStream out = new java.io.FileOutputStream(dst)) {
                        copy(in, out);
                    }
                    MediaScannerConnection.scanFile(this, new String[]{dst.getAbsolutePath()}, new String[]{"video/mp4"},
                            (p, u) -> { savedUri = u; runOnUiThread(() -> showResult("Video tersimpan di Galeri (folder Movies/Liliya).", true)); });
                }
            } catch (Exception e) {
                runOnUiThread(() -> showResult("Video jadi, tetapi gagal disimpan ke Galeri: " + e.getMessage(), false));
            } finally {
                if (exportFile != null) exportFile.delete();
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WRITE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) saveToGallery();
            else showResult("Izin penyimpanan ditolak, video tidak bisa disimpan ke Galeri.", false);
        }
    }

    private void showResult(String msg, boolean ok) {
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(ok ? "Selesai 🎉" : "Gagal").setMessage(msg)
                .setPositiveButton("Tutup", null);
        if (ok && savedUri != null) {
            b.setNeutralButton("Bagikan", (d, w) -> {
                Intent s = new Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, savedUri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(s, "Bagikan video"));
            });
        }
        b.show();
    }

    // =====================================================================================
    // Siklus hidup
    // =====================================================================================

    @Override
    public void onBackPressed() {
        if (transformer != null) return;      // sedang membuat video: gunakan tombol Batalkan
        if (selClip >= 0 || selText >= 0) {   // kembali = batalkan pilihan dulu
            selClip = -1;
            selText = -1;
            renderTimeline();
            renderToolbar();
            return;
        }
        if (clips.isEmpty()) { super.onBackPressed(); return; }
        new AlertDialog.Builder(this).setTitle("Keluar dari editor?")
                .setMessage("Suntingan yang belum disimpan akan hilang.")
                .setNegativeButton("Tetap di sini", null)
                .setPositiveButton("Keluar", (d, w) -> finish())
                .show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        pause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (transformer != null) transformer.cancel();
        player.release();
        musicPlayer.release();
        worker.shutdownNow();
        super.onDestroy();
    }

    // =====================================================================================
    // Bantuan
    // =====================================================================================

    private Bitmap decodeImage(Uri u, int maxSide) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(u)) { BitmapFactory.decodeStream(in, null, o); }
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > maxSide * 2) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b;
        try (InputStream in = getContentResolver().openInputStream(u)) { b = BitmapFactory.decodeStream(in, null, o); }
        if (b == null) return null;
        int rot = 0;
        try (InputStream in = getContentResolver().openInputStream(u)) {
            int ori = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            rot = ori == ExifInterface.ORIENTATION_ROTATE_90 ? 90 : ori == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                    : ori == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
        } catch (Exception ignored) {
        }
        if (rot != 0) {
            Matrix m = new Matrix();
            m.postRotate(rot);
            b = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        }
        return b;
    }

    private long durationOf(Uri u) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(this, u);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : Long.parseLong(d);
        } catch (Exception e) {
            return 0;
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) {
        }
        String last = u.getLastPathSegment();
        return last != null ? last : "klip";
    }

    private static void copy(InputStream in, OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[256 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static String fmt(long ms) {
        long s = Math.max(0, ms) / 1000;
        return s / 60 + ":" + String.format(Locale.ROOT, "%02d", s % 60);
    }

    private static String fmtPrecise(long ms) {
        return fmt(ms) + "." + (Math.max(0, ms) % 1000) / 100;
    }

    private interface IntSink { void set(int v); }

    private static SeekBar.OnSeekBarChangeListener simpleSeek(IntSink sink) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) { if (u) sink.set(p); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        };
    }

    private RadioGroup radios(LinearLayout box, String label, String[] names, int selected) {
        TextView l = text(label, 13, Color.DKGRAY, true);
        l.setPadding(0, dp(10), 0, 0);
        box.addView(l);
        RadioGroup g = new RadioGroup(this);
        g.setOrientation(names.length > 3 || names[0].length() > 10 ? RadioGroup.VERTICAL : RadioGroup.HORIZONTAL);
        for (int i = 0; i < names.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(View.generateViewId());
            r.setTag(i);
            r.setText(names[i]);
            g.addView(r);
            if (i == selected) r.setChecked(true);
        }
        box.addView(g);
        return g;
    }

    private static int checked(RadioGroup g) {
        View v = g.findViewById(g.getCheckedRadioButtonId());
        return v != null && v.getTag() instanceof Integer ? (Integer) v.getTag() : 0;
    }

    private LinearLayout dialogBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        return box;
    }

    private View wrapScroll(View v) {
        ScrollView s = new ScrollView(this);
        s.addView(v);
        return s;
    }

    private TextView pill(String label, boolean primary) {
        TextView t = text(label, 14, primary ? Color.BLACK : TXT, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(18), dp(9), dp(18), dp(9));
        t.setBackground(roundBg(primary ? ACCENT : CARD, 999));
        return t;
    }

    private GradientDrawable roundBg(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private static FrameLayout.LayoutParams matchMatch() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
