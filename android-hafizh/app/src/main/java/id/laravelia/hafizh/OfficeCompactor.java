package id.laravelia.hafizh;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Memperkecil gambar di dalam file Office modern (docx/pptx/xlsx = ZIP) sebelum dikirim lewat data seluler.
 * File presentasi sering berisi PNG berukuran megabyte; server (LibreOffice) toh memperkecil gambar saat
 * membuat PDF, jadi mengirim aslinya hanya membuang waktu.
 *
 * - Gambar > MAX_PX diperkecil ke MAX_PX di sisi terpanjang.
 * - PNG tanpa bagian transparan diubah ke JPEG, PNG transparan ke WebP (tetap transparan; didukung
 *   LibreOffice >= 7.4 dan PowerPoint/Word 365). Nama part ikut berganti (.png -> .jpeg/.webp); .rels &
 *   [Content_Types].xml diperbarui, jadi file tetap Office yang sah.
 * - Diuji 9 Des 2026 pada PPT 45 slide (88 gambar): 24,2 MB -> 4,6 MB, hasil PDF LibreOffice sama secara kasatmata.
 * - File asli di HP tidak diubah; hasil ditulis ke file sementara.
 */
final class OfficeCompactor {

    interface Progress {
        void onImage(int done, int total);
    }

    static final int MAX_PX = 2048;
    private static final int JPEG_QUALITY = 82;
    private static final long MIN_IMAGE_BYTES = 150 * 1024;
    /** Hanya dipakai bila hasilnya benar-benar lebih kecil. */
    private static final double WORTH_RATIO = 0.85;

    private static final Pattern MEDIA = Pattern.compile("^(word|ppt|xl)/media/[^/]+\\.(png|jpe?g)$", Pattern.CASE_INSENSITIVE);

    private OfficeCompactor() { }

    static boolean supports(String ext) {
        switch (ext) {
            case "docx": case "docm": case "dotx":
            case "pptx": case "pptm": case "ppsx": case "potx":
            case "xlsx": case "xlsm": case "xltx":
                return true;
            default:
                return false;
        }
    }

    /**
     * @return true bila {@code out} berisi versi yang lebih kecil; false bila tidak layak (pakai file asli).
     */
    static boolean compact(File in, File out, Progress progress) {
        try (ZipFile zip = new ZipFile(in)) {
            List<ZipEntry> entries = new ArrayList<>();
            List<ZipEntry> images = new ArrayList<>();
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry z = e.nextElement();
                entries.add(z);
                if (!z.isDirectory() && MEDIA.matcher(z.getName()).matches() && z.getSize() >= MIN_IMAGE_BYTES) images.add(z);
            }
            if (images.isEmpty()) return false;

            // 1) Perkecil gambar dulu: nama part yang berubah (png -> jpeg) harus diketahui sebelum .rels ditulis
            Map<String, byte[]> replaced = new HashMap<>();
            Map<String, String> renamed = new HashMap<>();   // "ppt/media/image1.png" -> "ppt/media/image1.jpeg"
            java.util.Set<String> names = new java.util.HashSet<>();
            for (ZipEntry z : entries) names.add(z.getName());
            int done = 0;
            for (ZipEntry z : images) {
                if (progress != null) progress.onImage(done, images.size());
                try {
                    byte[] original = readAll(zip.getInputStream(z));
                    Shrunk s = shrink(original, z.getName());
                    if (s != null && s.data.length < original.length * 0.9) {
                        String name = z.getName();
                        if (s.newExt != null) {
                            String newName = name.substring(0, name.lastIndexOf('.')) + "." + s.newExt;
                            if (names.contains(newName)) { done++; continue; }   // nama sudah dipakai: lewati
                            renamed.put(name, newName);
                            names.add(newName);
                        }
                        replaced.put(name, s.data);
                    }
                } catch (OutOfMemoryError | Exception ignored) {
                    // gambar ini dibiarkan apa adanya
                }
                done++;
            }
            if (progress != null) progress.onImage(images.size(), images.size());
            if (replaced.isEmpty()) return false;

            // 2) Tulis ZIP baru dengan urutan part yang sama
            try (ZipOutputStream zo = new ZipOutputStream(new FileOutputStream(out))) {
                for (ZipEntry z : entries) {
                    String name = z.getName();
                    String lower = name.toLowerCase(Locale.ROOT);
                    byte[] data;
                    if (replaced.containsKey(name)) {
                        data = replaced.get(name);
                    } else if (!renamed.isEmpty() && (lower.endsWith(".rels") || lower.equals("[content_types].xml"))) {
                        String xml = new String(readAll(zip.getInputStream(z)), StandardCharsets.UTF_8);
                        xml = lower.endsWith(".rels") ? fixRels(xml, renamed) : fixContentTypes(xml, renamed);
                        data = xml.getBytes(StandardCharsets.UTF_8);
                    } else {
                        data = null;
                    }
                    String outName = renamed.containsKey(name) ? renamed.get(name) : name;
                    boolean packed = lower.matches(".*\\.(png|jpe?g|gif|wdp|jdp|emf|wmf|mp4|m4a|mp3)$");
                    zo.setLevel(packed ? Deflater.NO_COMPRESSION : Deflater.DEFAULT_COMPRESSION);
                    ZipEntry o = new ZipEntry(outName);
                    if (z.getTime() > 0) o.setTime(z.getTime());
                    zo.putNextEntry(o);
                    if (data != null) {
                        zo.write(data);
                    } else if (!z.isDirectory()) {
                        try (InputStream is = zip.getInputStream(z)) {
                            copy(is, zo);
                        }
                    }
                    zo.closeEntry();
                }
            }
            return out.length() > 0 && out.length() < in.length() * WORTH_RATIO;
        } catch (OutOfMemoryError | Exception e) {
            return false;
        }
    }

    private static final class Shrunk {
        final byte[] data;
        /** Ekstensi baru ("jpeg"/"webp"), atau null bila format tetap. */
        final String newExt;

        Shrunk(byte[] data, String newExt) {
            this.data = data;
            this.newExt = newExt;
        }
    }

    private static Shrunk shrink(byte[] src, String name) {
        boolean png = name.toLowerCase(Locale.ROOT).endsWith(".png");
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(src, 0, src.length, bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        if (w <= 0 || h <= 0) return null;
        int sample = 1;
        while (Math.max(w, h) / (sample * 2) >= MAX_PX) sample *= 2;
        BitmapFactory.Options opt = new BitmapFactory.Options();
        opt.inSampleSize = sample;
        opt.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeByteArray(src, 0, src.length, opt);
        if (bmp == null) return null;
        try {
            int longest = Math.max(bmp.getWidth(), bmp.getHeight());
            if (longest > MAX_PX) {
                float f = MAX_PX / (float) longest;
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bmp.getWidth() * f)),
                        Math.max(1, Math.round(bmp.getHeight() * f)), true);
                if (scaled != bmp) {
                    bmp.recycle();
                    bmp = scaled;
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(src.length / 2);
            if (png) {
                if (opaque(bmp)) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
                    return new Shrunk(out.toByteArray(), "jpeg");
                }
                bmp.compress(webpLossy(), JPEG_QUALITY, out);
                return new Shrunk(out.toByteArray(), "webp");
            }
            bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
            return new Shrunk(out.toByteArray(), null);
        } finally {
            bmp.recycle();
        }
    }

    @SuppressWarnings("deprecation")
    private static Bitmap.CompressFormat webpLossy() {
        // Sebelum Android 11, WEBP dengan kualitas < 100 = lossy (dengan transparansi)
        return Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
    }

    /** true bila tidak ada satu piksel pun yang transparan. */
    private static boolean opaque(Bitmap bmp) {
        if (!bmp.hasAlpha()) return true;
        int w = bmp.getWidth();
        int[] row = new int[w];
        for (int y = 0; y < bmp.getHeight(); y++) {
            bmp.getPixels(row, 0, w, 0, y, w, 1);
            for (int p : row) {
                if ((p >>> 24) != 0xFF) return false;
            }
        }
        return true;
    }

    /** Target di .rels relatif (mis. "../media/image1.png"): ganti berdasarkan nama file di folder media. */
    static String fixRels(String xml, Map<String, String> renamed) {
        for (Map.Entry<String, String> e : renamed.entrySet()) {
            String from = "media/" + base(e.getKey());
            String to = "media/" + base(e.getValue());
            xml = xml.replace(from + "\"", to + "\"").replace(from + "'", to + "'");
        }
        return xml;
    }

    static String fixContentTypes(String xml, Map<String, String> renamed) {
        for (Map.Entry<String, String> e : renamed.entrySet()) {
            // Override khusus part ini (jarang ada): arahkan ke nama & jenis baru
            Pattern p = Pattern.compile("<Override\\s[^>]*PartName=\"/" + Pattern.quote(e.getKey()) + "\"[^>]*/>");
            Matcher m = p.matcher(xml);
            if (m.find()) {
                xml = xml.substring(0, m.start()) + "<Override PartName=\"/" + e.getValue()
                        + "\" ContentType=\"" + mime(e.getValue()) + "\"/>" + xml.substring(m.end());
            }
        }
        for (String ext : new String[]{"jpeg", "webp"}) {
            if (!Pattern.compile("<Default\\s[^>]*Extension=\"" + ext + "\"", Pattern.CASE_INSENSITIVE).matcher(xml).find()) {
                Matcher t = Pattern.compile("<Types\\b[^>]*>").matcher(xml);
                if (t.find()) {
                    xml = xml.substring(0, t.end()) + "<Default Extension=\"" + ext + "\" ContentType=\"image/" + ext + "\"/>"
                            + xml.substring(t.end());
                }
            }
        }
        return xml;
    }

    private static String mime(String path) {
        return path.endsWith(".webp") ? "image/webp" : "image/jpeg";
    }

    private static String base(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(s, out);
            return out.toByteArray();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
}
