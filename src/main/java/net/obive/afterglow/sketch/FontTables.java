package net.obive.afterglow.sketch;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Vertical metrics of installed font files, read straight from their hhea and OS/2 tables (Java only exposes
 * hhea). For PostScript-outline (CFF) fonts macOS text layout (and so Sketch) takes the larger of the hhea and
 * Windows ascents and descents: sketchtool puts Myriad Pro's baseline as if its ascent were 0.952 em (winAscent),
 * not 0.75 (hhea). TrueType fonts keep hhea (Arial, Helvetica measured).
 * Fonts are found by PostScript name in the usual font folders, scanned once on first use.
 */
final class FontTables {
    /** unitsPerEm, hhea ascent, -hhea descent, hhea line gap, winAscent, winDescent (0 unless CFF). */
    private static Map<String, int[]> byPs;

    private FontTables() {}

    /** {ascent incl. line gap, descent} in em as macOS lays out a line, or null when the file isn't found. */
    static double[] macAscentDescent(String... psNames) {
        Map<String, int[]> m = table();
        for (String ps : psNames) {
            if (ps == null) continue;
            int[] v = m.get(ps.toLowerCase(Locale.ROOT).replace(" ", ""));
            if (v == null || v[0] <= 0) continue;
            double u = v[0];
            return new double[]{(Math.max(v[1], v[4]) + Math.max(0, v[3])) / u, Math.max(v[2], v[5]) / u};
        }
        return null;
    }

    private static synchronized Map<String, int[]> table() {
        if (byPs != null) return byPs;
        byPs = new HashMap<>();
        String home = System.getProperty("user.home", "");
        List<File> dirs = new ArrayList<>(List.of(new File(home, ".fonts"), new File(home, ".local/share/fonts"),
                new File(home, "Library/Fonts"), new File("/Library/Fonts"), new File("/System/Library/Fonts"),
                new File("/usr/share/fonts"), new File("/usr/local/share/fonts")));
        String win = System.getenv("WINDIR");
        if (win != null) dirs.add(new File(win, "Fonts"));
        String local = System.getenv("LOCALAPPDATA");
        if (local != null) dirs.add(new File(local, "Microsoft/Windows/Fonts"));
        for (File d : dirs) scan(d, 0);
        return byPs;
    }

    private static void scan(File dir, int depth) {
        File[] fs = dir.listFiles();
        if (fs == null || depth > 4) return;
        for (File f : fs) {
            if (f.isDirectory()) { scan(f, depth + 1); continue; }
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (!(n.endsWith(".ttf") || n.endsWith(".otf") || n.endsWith(".ttc") || n.endsWith(".otc"))) continue;
            try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
                if (r.length() < 12) continue;
                int tag = r.readInt();
                if (tag == 0x74746366) {   // 'ttcf'
                    r.readInt();
                    int count = Math.min(r.readInt(), 64);
                    long[] offs = new long[count];
                    for (int i = 0; i < count; i++) offs[i] = r.readInt() & 0xffffffffL;
                    for (long o : offs) readFont(r, o);
                } else readFont(r, 0);
            } catch (IOException | RuntimeException ignored) {
                // unreadable font file: skip
            }
        }
    }

    private static void readFont(RandomAccessFile r, long base) throws IOException {
        r.seek(base + 4);
        int numTables = r.readUnsignedShort();
        long head = -1, hhea = -1, os2 = -1, name = -1;
        boolean cff = false;
        for (int i = 0; i < numTables; i++) {
            r.seek(base + 12 + 16L * i);
            int tag = r.readInt();
            r.readInt();
            long off = r.readInt() & 0xffffffffL;
            if (tag == 0x68656164) head = off;
            else if (tag == 0x68686561) hhea = off;
            else if (tag == 0x4F532F32) os2 = off;
            else if (tag == 0x6E616D65) name = off;
            else if (tag == 0x43464620 || tag == 0x43464632) cff = true;   // 'CFF ' / 'CFF2'
        }
        if (head < 0 || hhea < 0 || name < 0) return;
        String ps = psName(r, name);
        if (ps == null) return;
        int[] v = new int[6];
        r.seek(head + 18);
        v[0] = r.readUnsignedShort();
        r.seek(hhea + 4);
        v[1] = r.readShort();
        v[2] = -r.readShort();
        v[3] = r.readShort();
        if (os2 >= 0 && cff) {
            r.seek(os2 + 74);
            v[4] = r.readUnsignedShort();
            v[5] = r.readUnsignedShort();
        }
        byPs.putIfAbsent(ps.toLowerCase(Locale.ROOT).replace(" ", ""), v);
    }

    /** Name ID 6 (PostScript name): Windows UTF-16 or Mac Roman record. */
    private static String psName(RandomAccessFile r, long name) throws IOException {
        r.seek(name + 2);
        int count = r.readUnsignedShort(), strOff = r.readUnsignedShort();
        String mac = null;
        for (int i = 0; i < count; i++) {
            r.seek(name + 6 + 12L * i);
            int plat = r.readUnsignedShort(), enc = r.readUnsignedShort();
            r.readUnsignedShort();
            int id = r.readUnsignedShort(), len = r.readUnsignedShort(), off = r.readUnsignedShort();
            if (id != 6 || len == 0 || len > 256) continue;
            byte[] b = new byte[len];
            r.seek(name + strOff + off);
            r.readFully(b);
            if (plat == 3 || plat == 0) return new String(b, StandardCharsets.UTF_16BE);
            if (plat == 1 && enc == 0 && mac == null) mac = new String(b, StandardCharsets.ISO_8859_1);
        }
        return mac;
    }
}
