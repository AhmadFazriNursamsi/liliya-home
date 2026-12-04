package id.laravelia.budi;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Cek saldo kartu uang elektronik (Mandiri e-money, BCA Flazz, BNI TapCash, BRI Brizzi, JakCard) lewat NFC.
 * Semua terjadi di HP: tanpa internet, tanpa STB, kartu hanya dibaca (tidak pernah ditulis).
 * Saldo terakhir tiap kartu disimpan di HP agar bisa dilihat lagi tanpa menempelkan kartu.
 */
public class SaldoActivity extends Activity {

    private static final String PREFS = "saldo_kartu";
    private static final String KEY_CARDS = "kartu";
    private static final int MAX_CARDS = 12;

    private static final int BG = Color.parseColor("#FBF6EE");
    private static final int PEACH = Color.parseColor("#F7996A");
    private static final int PEACH_SOFT = Color.parseColor("#FFE2D0");
    private static final int BROWN = Color.parseColor("#4A3428");
    private static final int MUTED = Color.parseColor("#8A7566");
    private static final int GREEN = Color.parseColor("#2E7D4F");
    private static final int RED = Color.parseColor("#C0392B");

    private NfcAdapter nfc;
    private TextView iconView, statusView, nameView, balanceView, metaView, noteView;
    private Button actionBtn, detailBtn;
    private TextView topupHint;
    private boolean hasResult;
    private LinearLayout historyBox;
    private TextView historyTitle, historyHint;
    private String lastLog = "";
    private volatile boolean reading;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        nfc = NfcAdapter.getDefaultAdapter(this);
        buildUi();
        renderHistory();
    }

    // ---------------- Tampilan ----------------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(col);
        setContentView(scroll);

        // Bilah atas: tombol kembali + judul
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("←", 24, BROWN, true);
        back.setPadding(dp(8), dp(8), dp(16), dp(8));
        back.setContentDescription("Kembali");
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        bar.addView(text("Cek Saldo Kartu", 20, BROWN, true));
        col.addView(bar);

        // Kartu utama
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(20), dp(28), dp(20), dp(24));
        card.setBackground(round(Color.WHITE, 22, Color.parseColor("#F0E4D8")));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(12);
        col.addView(card, cardLp);

        iconView = text("💳", 40, BROWN, false);
        iconView.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(PEACH_SOFT);
        iconView.setBackground(circle);
        card.addView(iconView, new LinearLayout.LayoutParams(dp(96), dp(96)));

        statusView = centered(text("", 16, BROWN, false));
        statusView.setPadding(0, dp(16), 0, 0);
        card.addView(statusView, wide());

        nameView = centered(text("", 15, MUTED, true));
        nameView.setPadding(0, dp(14), 0, 0);
        card.addView(nameView, wide());

        balanceView = centered(text("", 36, BROWN, true));
        card.addView(balanceView, wide());

        metaView = centered(text("", 13, MUTED, false));
        card.addView(metaView, wide());

        noteView = centered(text("", 14, RED, false));
        noteView.setPadding(0, dp(10), 0, 0);
        card.addView(noteView, wide());

        actionBtn = new Button(this);
        actionBtn.setAllCaps(false);
        actionBtn.setTextColor(Color.WHITE);
        actionBtn.setBackground(round(PEACH, 24, 0));
        actionBtn.setPadding(dp(24), 0, dp(24), 0);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        btnLp.topMargin = dp(16);
        card.addView(actionBtn, btnLp);

        topupHint = centered(text("", 12, MUTED, false));
        topupHint.setPadding(dp(8), dp(8), dp(8), 0);
        topupHint.setVisibility(View.GONE);
        card.addView(topupHint, wide());

        detailBtn = new Button(this, null, android.R.attr.borderlessButtonStyle);
        detailBtn.setAllCaps(false);
        detailBtn.setTextSize(13);
        detailBtn.setTextColor(MUTED);
        detailBtn.setText("Kirim detail teknis");
        detailBtn.setOnClickListener(v -> shareLog());
        card.addView(detailBtn);

        // Riwayat: saldo terakhir tiap kartu
        historyTitle = text("Kartu yang pernah dicek", 15, BROWN, true);
        historyTitle.setPadding(dp(4), dp(24), 0, dp(4));
        col.addView(historyTitle);
        historyHint = text("Ketuk kartu untuk memberi nama, mis. \"Kartu Tol Ayah\".", 12, MUTED, false);
        historyHint.setPadding(dp(4), 0, 0, dp(8));
        col.addView(historyHint);
        historyBox = new LinearLayout(this);
        historyBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(historyBox);

        TextView info = text("Didukung: Mandiri e-money, BCA Flazz, BNI TapCash, BRI Brizzi, JakCard, Kartu Multi Trip KRL.\n"
                + "Kartu hanya dibaca, isinya tidak diubah. Tidak perlu internet.", 12, MUTED, false);
        info.setPadding(dp(4), dp(20), dp(4), 0);
        col.addView(info);
    }

    /** Tampilan sebelum kartu ditempel, sesuai keadaan NFC HP. */
    private void showIdle() {
        balanceView.setVisibility(View.GONE);
        metaView.setVisibility(View.GONE);
        noteView.setVisibility(View.GONE);
        detailBtn.setVisibility(lastLog.isEmpty() ? View.GONE : View.VISIBLE);
        if (nfc == null) {
            iconView.setText("🚫");
            statusView.setText("HP ini tidak punya NFC, jadi tidak bisa membaca kartu e-money.");
            nameView.setVisibility(View.GONE);
            actionBtn.setVisibility(View.GONE);
        topupHint.setVisibility(View.GONE);
        } else if (!nfc.isEnabled()) {
            iconView.setText("📴");
            statusView.setText("NFC di HP masih mati. Nyalakan dulu, lalu kembali ke sini.");
            nameView.setVisibility(View.GONE);
            actionBtn.setVisibility(View.VISIBLE);
            topupHint.setVisibility(View.GONE);
            actionBtn.setText("Nyalakan NFC");
            actionBtn.setOnClickListener(v -> openNfcSettings());
        } else {
            iconView.setText("💳");
            statusView.setText("Tempelkan kartu ke bagian belakang HP (dekat kamera) dan tahan sebentar.");
            nameView.setVisibility(View.GONE);
            actionBtn.setVisibility(View.GONE);
        topupHint.setVisibility(View.GONE);
        }
    }

    private void showReading() {
        iconView.setText("⏳");
        statusView.setText("Membaca kartu... jangan dilepas dulu.");
        nameView.setVisibility(View.GONE);
        balanceView.setVisibility(View.GONE);
        metaView.setVisibility(View.GONE);
        noteView.setVisibility(View.GONE);
        actionBtn.setVisibility(View.GONE);
        topupHint.setVisibility(View.GONE);
    }

    private void showResult(EmoneyReader.Result r) {
        lastLog = r.log.toString();
        hasResult = true; // tetap tampil saat kembali dari aplikasi bank / berbagi
        detailBtn.setVisibility(View.VISIBLE);
        actionBtn.setVisibility(View.GONE);
        topupHint.setVisibility(View.GONE);
        noteView.setVisibility(View.GONE);

        if ("LEPAS".equals(r.note)) {
            iconView.setText("✋");
            statusView.setText("Sambungan ke kartu putus sebelum selesai. Tempelkan kartu di belakang HP dekat kamera, diamkan 2-3 detik tanpa digeser. Bila memakai casing tebal/bermagnet, coba lepas dulu.");
            nameView.setVisibility(View.GONE);
            balanceView.setVisibility(View.GONE);
            metaView.setVisibility(View.GONE);
            return;
        }
        if (!r.recognized()) {
            iconView.setText("❓");
            statusView.setText("Kartu ini belum dikenali. Bila ini kartu e-money, ketuk \"Kirim detail teknis\" dan kirimkan ke Claude agar bisa ditambahkan.");
            nameView.setVisibility(View.GONE);
            balanceView.setVisibility(View.GONE);
            metaView.setVisibility(View.GONE);
            return;
        }

        showTopup(r.cardName);

        String key = cardKey(r);
        String label = savedLabel(key);
        nameView.setText(label != null ? label + " · " + r.cardName : r.cardName);
        nameView.setVisibility(View.VISIBLE);
        statusView.setText("Tempelkan kartu lain untuk cek lagi.");
        metaView.setText("Dicek " + new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date()));
        metaView.setVisibility(View.VISIBLE);

        balanceView.setTextSize(36);
        noteView.setTextColor(RED);
        if (r.noBalance) {
            // Kartu parkir/akses: tampilkan nomornya, bukan saldo
            iconView.setText("\uD83C\uDD7F\uFE0F");
            balanceView.setText(r.number);
            balanceView.setTextSize(28);
            balanceView.setTextColor(BROWN);
            balanceView.setVisibility(View.VISIBLE);
            if (r.numberDetail != null) metaView.setText(r.numberDetail);
            noteView.setText(r.note);
            noteView.setTextColor(MUTED);
            noteView.setVisibility(View.VISIBLE);
        } else if (r.balanceKnown()) {
            iconView.setText("✅");
            balanceView.setText(rupiah(r.balance));
            balanceView.setTextColor(BROWN);
            balanceView.setVisibility(View.VISIBLE);
            saveCard(key, r.cardName, r.balance);
            renderHistory();
        } else {
            iconView.setText("⚠️");
            balanceView.setVisibility(View.GONE);
            noteView.setText(r.note != null ? r.note
                    : "Kartu dikenali, tetapi saldonya gagal dibaca. Coba tempel ulang. Bila tetap gagal, ketuk \"Kirim detail teknis\".");
            noteView.setVisibility(View.VISIBLE);
        }
    }

    private void renderHistory() {
        historyBox.removeAllViews();
        JSONArray cards = loadCards();
        int vis = cards.length() == 0 ? View.GONE : View.VISIBLE;
        historyTitle.setVisibility(vis);
        historyHint.setVisibility(vis);
        historyBox.setVisibility(vis);
        SimpleDateFormat fmt = new SimpleDateFormat("d MMM, HH:mm", new Locale("id", "ID"));
        for (int i = 0; i < cards.length(); i++) {
            JSONObject c = cards.optJSONObject(i);
            if (c == null) continue;
            String key = c.optString("k");
            String label = c.optString("label", "");
            String name = c.optString("name");

            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            row.setBackground(round(Color.WHITE, 16, Color.parseColor("#F0E4D8")));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);

            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            left.addView(text(label.isEmpty() ? name : label, 15, BROWN, true));
            left.addView(text((label.isEmpty() ? "" : name + " · ") + fmt.format(new Date(c.optLong("t"))), 12, MUTED, false));
            row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(text(rupiah(c.optLong("bal")), 16, GREEN, true));

            row.setOnClickListener(v -> editCard(key, label, name));
            historyBox.addView(row, lp);
        }
    }

    private void editCard(String key, String label, String name) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        input.setHint("mis. Kartu Tol Ayah");
        input.setText(label);
        input.setSelectAllOnFocus(true);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(input);
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setMessage("Beri nama kartu ini:")
                .setView(wrap)
                .setPositiveButton("Simpan", (d, w) -> { updateCard(key, input.getText().toString().trim(), false); renderHistory(); })
                .setNeutralButton("Hapus dari daftar", (d, w) -> { updateCard(key, null, true); renderHistory(); })
                .setNegativeButton("Batal", null)
                .show();
    }

    // ---------------- NFC ----------------

    @Override
    protected void onResume() {
        super.onResume();
        if (!reading && !hasResult) showIdle();
        if (nfc != null && nfc.isEnabled()) {
            Bundle opts = new Bundle();
            opts.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 1000);
            nfc.enableReaderMode(this, this::onTag,
                    NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B | NfcAdapter.FLAG_READER_NFC_F
                            | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                    opts);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (nfc != null) {
            try { nfc.disableReaderMode(this); } catch (Exception ignored) {}
        }
    }

    /** Dipanggil di thread NFC (bukan thread layar). */
    private void onTag(Tag tag) {
        if (reading) return;
        reading = true;
        runOnUiThread(this::showReading);
        EmoneyReader.Result r;
        try {
            r = EmoneyReader.read(tag);
        } catch (Exception e) {
            r = new EmoneyReader.Result();
            r.log.append("Galat: ").append(e).append('\n');
        }
        EmoneyReader.Result fin = r;
        runOnUiThread(() -> {
            reading = false;
            View root = getWindow().getDecorView();
            root.performHapticFeedback(fin.balanceKnown() && Build.VERSION.SDK_INT >= 30
                    ? HapticFeedbackConstants.CONFIRM : HapticFeedbackConstants.LONG_PRESS);
            showResult(fin);
        });
    }

    // ---------------- Top up lewat aplikasi bank ----------------

    /** Aplikasi resmi per jenis kartu: {nama tampilan, paket...}. Paket pertama yang terpasang yang dibuka. */
    private static String[] topupApps(String cardName) {
        if (cardName.startsWith("BNI")) return new String[]{"wondr by BNI", "id.bni.wondr", "src.com.bni"};
        if (cardName.startsWith("Mandiri")) return new String[]{"Livin' by Mandiri", "id.bmri.livin"};
        if (cardName.startsWith("BCA")) return new String[]{"BCA mobile", "com.bca", "com.bca.mybca.omni.android"};
        if (cardName.startsWith("BRI")) return new String[]{"BRImo", "id.co.bri.brimo"};
        if (cardName.startsWith("JakCard")) return new String[]{"JakOne Mobile"};
        return null;
    }

    private void showTopup(String cardName) {
        String[] apps = topupApps(cardName);
        if (apps == null) return;
        String installed = installedPackage(apps);
        actionBtn.setText(installed != null ? "Top up lewat " + apps[0] : "Top up (pasang " + apps[0] + ")");
        actionBtn.setOnClickListener(v -> openTopup(apps));
        actionBtn.setVisibility(View.VISIBLE);
        topupHint.setText("Bayar top up di aplikasi bank, lalu tempel kartu di aplikasi itu agar saldo masuk ke kartu. Setelah itu cek lagi di sini.");
        topupHint.setVisibility(View.VISIBLE);
    }

    private String installedPackage(String[] apps) {
        for (int i = 1; i < apps.length; i++) {
            if (getPackageManager().getLaunchIntentForPackage(apps[i]) != null) return apps[i];
        }
        return null;
    }

    private void openTopup(String[] apps) {
        String pkg = installedPackage(apps);
        if (pkg != null) {
            startActivity(getPackageManager().getLaunchIntentForPackage(pkg));
            return;
        }
        // Belum terpasang: buka Play Store (halaman aplikasi, atau pencarian bila paketnya tidak diketahui)
        String q = apps.length > 1 ? "details?id=" + apps[1] : "search?q=" + Uri.encode(apps[0]) + "&c=apps";
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://" + q)));
        } catch (Exception e) {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/" + q)));
        }
    }

    private void openNfcSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
        }
    }

    private void shareLog() {
        if (lastLog.isEmpty()) return;
        String body = "Liliya cek saldo - detail teknis\n" + Build.MANUFACTURER + " " + Build.MODEL
                + " (Android " + Build.VERSION.RELEASE + ")\n\n" + lastLog;
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, body);
        startActivity(Intent.createChooser(send, "Kirim detail teknis"));
    }

    // ---------------- Penyimpanan saldo terakhir ----------------

    /** Kunci kartu = hash UID (UID asli tidak disimpan). */
    private static String cardKey(EmoneyReader.Result r) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest((r.cardName + "|" + r.uid).getBytes("UTF-8"));
            return EmoneyReader.hex(h).substring(0, 16);
        } catch (Exception e) {
            return r.cardName;
        }
    }

    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }

    private JSONArray loadCards() {
        try {
            return new JSONArray(prefs().getString(KEY_CARDS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private String savedLabel(String key) {
        JSONArray a = loadCards();
        for (int i = 0; i < a.length(); i++) {
            JSONObject c = a.optJSONObject(i);
            if (c != null && key.equals(c.optString("k"))) {
                String l = c.optString("label", "");
                return l.isEmpty() ? null : l;
            }
        }
        return null;
    }

    /** Simpan saldo terbaru; kartu terbaru di paling atas. */
    private void saveCard(String key, String name, long balance) {
        JSONArray old = loadCards();
        JSONArray out = new JSONArray();
        String label = "";
        for (int i = 0; i < old.length(); i++) {
            JSONObject c = old.optJSONObject(i);
            if (c != null && key.equals(c.optString("k"))) label = c.optString("label", "");
        }
        try {
            out.put(new JSONObject().put("k", key).put("name", name).put("label", label)
                    .put("bal", balance).put("t", System.currentTimeMillis()));
        } catch (Exception ignored) {}
        for (int i = 0; i < old.length() && out.length() < MAX_CARDS; i++) {
            JSONObject c = old.optJSONObject(i);
            if (c != null && !key.equals(c.optString("k"))) out.put(c);
        }
        prefs().edit().putString(KEY_CARDS, out.toString()).apply();
    }

    private void updateCard(String key, String label, boolean remove) {
        JSONArray old = loadCards();
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject c = old.optJSONObject(i);
            if (c == null) continue;
            if (key.equals(c.optString("k"))) {
                if (remove) continue;
                try { c.put("label", label == null ? "" : label); } catch (Exception ignored) {}
            }
            out.put(c);
        }
        prefs().edit().putString(KEY_CARDS, out.toString()).apply();
    }

    // ---------------- Bantuan ----------------

    private static String rupiah(long v) {
        return "Rp" + NumberFormat.getIntegerInstance(new Locale("id", "ID")).format(v);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private static TextView centered(TextView t) {
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        return t;
    }

    private static LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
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
