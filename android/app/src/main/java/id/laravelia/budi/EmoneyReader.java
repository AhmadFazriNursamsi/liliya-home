package id.laravelia.budi;

import android.nfc.Tag;
import android.nfc.TagLostException;
import android.nfc.tech.IsoDep;
import android.nfc.tech.NfcF;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;

/**
 * Pembaca saldo kartu uang elektronik Indonesia lewat NFC (ISO-DEP), hanya BACA.
 * Tidak pernah menulis ke kartu dan tidak butuh internet.
 *
 * Urutan perintah APDU diadaptasi dari proyek sumber terbuka osp-kue-reader
 * (github.com/muhakmal/osp-kue-reader, lisensi Apache-2.0) ke Java.
 *
 * Kartu yang dicoba: Mandiri e-money, BNI TapCash, BRI Brizzi, BCA Flazz (generasi 2), Bank DKI JakCard,
 * dan Kartu Multi Trip KRL (FeliCa; format dari dokumentasi Metrodroid: sistem 90B7, layanan saldo 1017).
 * Flazz generasi 1 terenkripsi: kartunya dikenali, tetapi saldonya hanya bisa dibaca aplikasi BCA.
 */
public final class EmoneyReader {

    /** Batas wajar saldo kartu (Rp20 juta); di atas ini dianggap salah baca. */
    private static final long MAX_SALDO = 20_000_000L;

    public static final class Result {
        public String cardName;     // null = kartu tidak dikenali
        public long balance = -1;   // -1 = saldo tidak bisa dibaca
        public String note;         // pesan tambahan untuk pengguna
        public String uid = "";
        public final StringBuilder log = new StringBuilder();

        public boolean recognized() { return cardName != null; }
        public boolean balanceKnown() { return balance >= 0; }
    }

    private interface Parser { boolean parse(IsoDep iso, Result r) throws IOException; }

    private EmoneyReader() {}

    public static Result read(Tag tag) {
        Result r = new Result();
        r.uid = hex(tag.getId());
        r.log.append("Tech: ").append(Arrays.toString(tag.getTechList())).append('\n');
        r.log.append("UID: ").append(r.uid).append('\n');
        NfcF felica = NfcF.get(tag);
        if (felica != null) {
            kmt(felica, tag.getId(), r);
            return checkBalance(r);
        }
        IsoDep iso = IsoDep.get(tag);
        if (iso == null) {
            r.log.append("Bukan kartu ISO-DEP\n");
            return r;
        }
        try {
            iso.connect();
            iso.setTimeout(5000);
            byte[] hist = iso.getHistoricalBytes();
            if (hist != null) r.log.append("Historical: ").append(hex(hist)).append('\n');
            // TapCash dulu: kartu JCOP-nya bisa "hilang" bila lebih dulu menerima perintah kartu lain
            Parser[] parsers = {
                    EmoneyReader::tapcash,
                    EmoneyReader::mandiri,
                    EmoneyReader::brizzi,
                    EmoneyReader::flazz,
                    EmoneyReader::jakcard,
            };
            int reconnects = 0;
            for (int i = 0; i < parsers.length; i++) {
                try {
                    if (parsers[i].parse(iso, r)) break;
                } catch (TagLostException e) {
                    // Sambungan RF putus. Sambung ulang lalu ulangi pembaca yang sama (maks 3x).
                    r.log.append("Putus: ").append(e.getMessage()).append('\n');
                    if (reconnects++ >= 3 || !reconnect(iso, r)) throw e;
                    r.cardName = null;
                    i--;
                } catch (IOException e) {
                    r.log.append("Err: ").append(e).append('\n');
                }
            }
        } catch (IOException e) {
            r.log.append("Koneksi terputus: ").append(e).append('\n');
            if (!r.balanceKnown()) r.note = "LEPAS";
        } finally {
            try { iso.close(); } catch (IOException ignored) {}
        }
        return checkBalance(r);
    }

    private static Result checkBalance(Result r) {
        if (r.balanceKnown() && r.balance > MAX_SALDO) {
            r.log.append("Saldo di luar batas wajar: ").append(r.balance).append('\n');
            r.balance = -1;
        }
        return r;
    }

    // ---------------- Kartu Multi Trip KRL (FeliCa) ----------------

    private static final int KMT_SYSTEM = 0x90B7;
    private static final int KMT_SERVICE_BALANCE = 0x1017;

    private static void kmt(NfcF f, byte[] idm, Result r) {
        try {
            f.connect();
            f.setTimeout(1000);
            r.log.append("FeliCa system: ").append(hex(f.getSystemCode())).append('\n');
            byte[] sys = f.getSystemCode();
            byte[] sysIdm = idm;
            if (sys == null || sys.length < 2 || ((sys[0] & 0xFF) << 8 | (sys[1] & 0xFF)) != KMT_SYSTEM) {
                // Polling ke sistem KMT untuk mendapat IDm-nya (kartu multi-sistem punya IDm per sistem).
                // Kartu FeliCa lain tidak menjawab sama sekali (waktu habis).
                byte[] pr;
                try {
                    pr = felicaSend(f, r, new byte[]{0x06, 0x00, (byte) (KMT_SYSTEM >> 8), (byte) KMT_SYSTEM, 0x00, 0x00});
                } catch (IOException e) {
                    pr = new byte[0];
                }
                if (pr.length < 10 || pr[1] != 0x01) {
                    r.log.append("Bukan Kartu Multi Trip (sistem 90B7 tidak menjawab)\n");
                    return;
                }
                sysIdm = new byte[8];
                System.arraycopy(pr, 2, sysIdm, 0, 8);
            }
            r.cardName = "KRL Kartu Multi Trip";
            // Read Without Encryption: 1 layanan (kode little-endian), 1 blok (blok 0)
            byte[] cmd = new byte[16];
            cmd[0] = 16; cmd[1] = 0x06;
            System.arraycopy(sysIdm, 0, cmd, 2, 8);
            cmd[10] = 1;
            cmd[11] = (byte) KMT_SERVICE_BALANCE; cmd[12] = (byte) (KMT_SERVICE_BALANCE >> 8);
            cmd[13] = 1;
            cmd[14] = (byte) 0x80; cmd[15] = 0x00;
            byte[] resp = felicaSend(f, r, cmd);
            // Jawaban: len, 07, IDm(8), status1, status2, jumlah blok, data blok (16 byte)
            if (resp.length >= 29 && resp[1] == 0x07 && resp[10] == 0 && resp[11] == 0) {
                r.balance = le(resp, 13, 4); // saldo = 4 byte pertama blok, little-endian
            } else {
                r.log.append("Saldo KMT tidak terbaca\n");
            }
        } catch (IOException e) {
            r.log.append("Koneksi terputus: ").append(e).append('\n');
            if (!r.balanceKnown()) r.note = "LEPAS";
        } finally {
            try { f.close(); } catch (IOException ignored) {}
        }
    }

    private static byte[] felicaSend(NfcF f, Result r, byte[] cmd) throws IOException {
        r.log.append("> ").append(hex(cmd)).append('\n');
        byte[] resp = f.transceive(cmd);
        if (resp == null) resp = new byte[0];
        r.log.append("< ").append(hex(resp)).append('\n');
        return resp;
    }

    private static boolean reconnect(IsoDep iso, Result r) {
        try { iso.close(); } catch (IOException ignored) {}
        for (int i = 0; i < 3; i++) {
            try {
                Thread.sleep(150);
                iso.connect();
                iso.setTimeout(5000);
                r.log.append("Tersambung ulang\n");
                return true;
            } catch (Exception e) {
                r.log.append("Sambung ulang gagal: ").append(e.getMessage()).append('\n');
            }
        }
        return false;
    }

    // ---------------- Mandiri e-money ----------------

    private static boolean mandiri(IsoDep iso, Result r) throws IOException {
        if (!select(iso, r, "A000000018300001")
                && !select(iso, r, "0000000000000001")) return false;
        r.cardName = "Mandiri e-money";
        // Cara 1: record 1 SFI 4, saldo = byte 12..15 (big-endian)
        byte[] resp = send(iso, r, "00B2010400");
        if (ok(resp) && resp.length - 2 >= 16) {
            long v = be(resp, 12, 4);
            if (v >= 0 && v <= MAX_SALDO) { r.balance = v; return true; }
        }
        // Cara 2: 00B5, saldo = 4 byte pertama (little-endian)
        resp = send(iso, r, "00B500000A");
        if (ok(resp) && resp.length - 2 >= 4) r.balance = le(resp, 0, 4);
        return true;
    }

    // ---------------- BNI TapCash ----------------

    /** AID TapCash: kartu baru ("BNI" + 999999 / 100001), lalu AID lama. */
    private static final String[] TAPCASH_AIDS = { "A000424E49999999", "A000424E49100001", "112233445566" };

    private static boolean tapcash(IsoDep iso, Result r) throws IOException {
        boolean found = false;
        for (String aid : TAPCASH_AIDS) {
            if (!select(iso, r, aid, false)) continue;
            found = true;
            // 90 32 03 00 00: saldo 3 byte big-endian di byte 2..4
            byte[] resp = send(iso, r, "9032030000");
            if (ok(resp) && resp.length - 2 >= 5) {
                r.cardName = "BNI TapCash";
                r.balance = be(resp, 2, 3);
                return true;
            }
        }
        if (found) r.cardName = "BNI TapCash";
        return found;
    }

    // ---------------- BRI Brizzi (DESFire) ----------------

    private static boolean brizzi(IsoDep iso, Result r) throws IOException {
        byte[] sel = send(iso, r, "905A00000301000000");
        if (!ok(sel) && !sw(sel, 0x91, 0x00)) return false;
        byte[] resp = send(iso, r, "906C0000010000");
        if (!sw(resp, 0x91, 0x00) || resp.length - 2 < 4) return false;
        r.cardName = "BRI Brizzi";
        r.balance = le(resp, 0, 4);
        return true;
    }

    // ---------------- BCA Flazz ----------------

    private static boolean flazz(IsoDep iso, Result r) throws IOException {
        if (select(iso, r, "A0000000180F0000018001")) {
            byte[] f = send(iso, r, "00A40100020200");
            if (ok(f)) {
                byte[] info = send(iso, r, "00B081008E");
                if (ok(info)) {
                    byte[] bal = send(iso, r, "803200030400000000");
                    if (bal.length >= 4) {
                        boolean gen2 = info.length > 4 && info[3] == 0;
                        r.cardName = gen2 ? "BCA Flazz" : "BCA Flazz (lama)";
                        if (bal.length >= 5) r.balance = be(bal, 1, 3);
                        return true;
                    }
                }
            }
        }
        if (select(iso, r, "A00000000386980701")) {
            r.cardName = "BCA Flazz (generasi 1)";
            r.note = "Saldo Flazz generasi 1 terkunci. Cek lewat aplikasi BCA mobile / Flazz, atau ganti ke kartu Flazz baru.";
            return true;
        }
        return false;
    }

    // ---------------- Bank DKI JakCard ----------------

    private static boolean jakcard(IsoDep iso, Result r) throws IOException {
        byte[] sel = send(iso, r, "00A404000E315449432E49434153483031010100");
        if (!ok(sel)) return false;
        r.cardName = "JakCard (Bank DKI)";
        byte[] resp = send(iso, r, "904C000004");
        if (ok(resp) && resp.length >= 6) r.balance = be(resp, 0, 4);
        return true;
    }

    // ---------------- Bantuan APDU ----------------

    /**
     * SELECT berdasarkan AID. Dicoba dengan Le (00) dulu, lalu tanpa Le: sebagian kartu (mis. TapCash)
     * hanya menjawab salah satu bentuk. 61xx (data menunggu) juga dianggap berhasil.
     */
    private static boolean select(IsoDep iso, Result r, String aid) throws IOException {
        return select(iso, r, aid, true);
    }

    private static boolean select(IsoDep iso, Result r, String aid, boolean leFirst) throws IOException {
        String lc = String.format(Locale.US, "%02X", aid.length() / 2);
        String withLe = "00A40400" + lc + aid + "00", noLe = "00A40400" + lc + aid;
        if (selected(send(iso, r, leFirst ? withLe : noLe))) return true;
        return selected(send(iso, r, leFirst ? noLe : withLe));
    }

    private static boolean selected(byte[] resp) {
        return ok(resp) || (resp != null && resp.length >= 2 && (resp[resp.length - 2] & 0xFF) == 0x61);
    }

    private static byte[] send(IsoDep iso, Result r, String cmd) throws IOException {
        return send(iso, r, unhex(cmd));
    }

    private static byte[] send(IsoDep iso, Result r, byte[] cmd) throws IOException {
        r.log.append("> ").append(hex(cmd)).append('\n');
        byte[] resp = iso.transceive(cmd);
        if (resp == null) resp = new byte[0];
        r.log.append("< ").append(hex(resp)).append('\n');
        return resp;
    }

    private static boolean ok(byte[] resp) { return sw(resp, 0x90, 0x00); }

    private static boolean sw(byte[] resp, int sw1, int sw2) {
        return resp != null && resp.length >= 2
                && (resp[resp.length - 2] & 0xFF) == sw1 && (resp[resp.length - 1] & 0xFF) == sw2;
    }

    private static long be(byte[] b, int off, int len) {
        long v = 0;
        for (int i = 0; i < len; i++) v = (v << 8) | (b[off + i] & 0xFF);
        return len == 4 ? (int) v : v; // 4 byte = int bertanda (saldo negatif = salah baca)
    }

    private static long le(byte[] b, int off, int len) {
        long v = 0;
        for (int i = len - 1; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFF);
        return len == 4 ? (int) v : v;
    }

    static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02X", x));
        return sb.toString();
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
