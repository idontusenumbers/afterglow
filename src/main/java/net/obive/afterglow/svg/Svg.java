package net.obive.afterglow.svg;

import net.obive.afterglow.fireworks.FwNode;

import java.util.Locale;

/** Small helpers for writing SVG text. */
public final class Svg {
    private Svg() {}

    public static String n(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "0";
        double r = Math.round(v * 1000.0) / 1000.0;
        if (r == Math.rint(r) && Math.abs(r) < 1e15) return Long.toString((long) r);
        String s = String.format(Locale.ROOT, "%.3f", r);
        while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s.equals("-0") ? "0" : s;
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                default:
                    if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') continue; // not allowed in XML
                    b.append(c);
            }
        }
        return b.toString();
    }

    /** ARGB integer to #rrggbb. */
    static String rgb(long argb) {
        return String.format("#%06x", argb & 0xffffff);
    }

    public static double alpha(long argb) {
        return ((argb >>> 24) & 0xff) / 255.0;
    }

    /** Parses Fireworks effect colours: #rrggbb or #rrggbbaa. Returns {rgbHex, alpha}. */
    public static Object[] effectColor(String s, double dfltAlpha) {
        if (s == null || !s.startsWith("#") || s.length() < 7) return new Object[]{"#000000", dfltAlpha};
        String rgb = s.substring(0, 7).toLowerCase(Locale.ROOT);
        double a = dfltAlpha;
        if (s.length() >= 9) {
            try { a = Integer.parseInt(s.substring(7, 9), 16) / 255.0; } catch (NumberFormatException ignored) { }
        }
        return new Object[]{rgb, a};
    }

    static String matrix(FwNode mtx) {
        if (mtx == null) return null;
        double a = mtx.num("M00", 1), b = mtx.num("M01", 0), c = mtx.num("M10", 0), d = mtx.num("M11", 1);
        double e = mtx.num("M20", 0), f = mtx.num("M21", 0);
        if (a == 1 && b == 0 && c == 0 && d == 1 && e == 0 && f == 0) return null;
        return "matrix(" + n(a) + " " + n(b) + " " + n(c) + " " + n(d) + " " + n(e) + " " + n(f) + ")";
    }

    /** Uniform scale factor of a matrix (sqrt |det|), 1 when absent. */
    static double scale(FwNode mtx) {
        if (mtx == null) return 1;
        double a = mtx.num("M00", 1), b = mtx.num("M01", 0), c = mtx.num("M10", 0), d = mtx.num("M11", 1);
        double s = Math.sqrt(Math.abs(a * d - b * c));
        return s == 0 ? 1 : s;
    }

    static String id(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) b.append(Character.isLetterOrDigit(c) || c == '-' || c == '_' ? c : '_');
        if (b.length() == 0 || !Character.isLetter(b.charAt(0))) b.insert(0, 'x');
        return b.toString();
    }
}
