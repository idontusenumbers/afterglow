package net.obive.afterglow.svg;

import net.obive.afterglow.fireworks.FwNode;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Applies Fireworks' colour-adjustment live effects (Hue/Saturation, Brightness/Contrast, Invert, Levels, Curves)
 * straight to pixels. Formats with no matching filter (Sketch, Figma) get bitmaps with the effect baked in.
 * The maths is the same as the SVG filters that {@link Effects} writes.
 */
public final class ColorAdjust {
    private ColorAdjust() {}

    public static boolean supports(String moa, Map<String, Object> p) {
        switch (moa) {
            case Effects.HUE_SAT: return true;
            case Effects.BRIGHT_CONTRAST: case Effects.INVERT: case Effects.LEVELS: case Effects.CURVES: return true;
            default: return false;
        }
    }

    /** Returns a copy of the image with the visible colour effects of efl applied in order (others are skipped). */
    public static BufferedImage apply(BufferedImage src, FwNode efl) {
        BufferedImage img = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_ARGB);
        int w = src.getWidth(), h = src.getHeight();
        int[] px = src.getRGB(0, 0, w, h, null, 0, w);
        for (FwNode eps : efl.all("EPS")) {
            Map<String, Object> p = Effects.params(eps);
            if (Effects.isFalse(p.get("EffectIsVisible"))) continue;
            String moa = String.valueOf(p.get("EffectMoaID")).toLowerCase(Locale.ROOT);
            if (!supports(moa, p)) continue;
            Op op = op(moa, p);
            if (op == null) continue;
            double[] c = new double[3];
            for (int i = 0; i < px.length; i++) {
                int a = px[i] >>> 24;
                if (a == 0) continue;
                c[0] = (px[i] >> 16 & 255) / 255.0; c[1] = (px[i] >> 8 & 255) / 255.0; c[2] = (px[i] & 255) / 255.0;
                op.run(c);
                px[i] = a << 24 | q(c[0]) << 16 | q(c[1]) << 8 | q(c[2]);
            }
        }
        img.setRGB(0, 0, w, h, px, 0, w);
        return img;
    }

    /**
     * The colour effects (each an effect's parameters, in Fireworks' order) as one function on an RGB colour
     * (0..1, changed in place and returned), for writers that apply them to vector colours.
     */
    public static java.util.function.UnaryOperator<double[]> recolor(List<Map<String, Object>> effects) {
        List<Op> ops = new ArrayList<>();
        for (Map<String, Object> p : effects) {
            String moa = String.valueOf(p.get("EffectMoaID")).toLowerCase(Locale.ROOT);
            Op op = supports(moa, p) ? op(moa, p) : null;
            if (op != null) ops.add(op);
        }
        Op all = ops.isEmpty() ? c -> { } : chain(ops);
        return c -> { all.run(c); for (int i = 0; i < 3; i++) c[i] = Math.max(0, Math.min(1, c[i])); return c; };
    }

    private interface Op { void run(double[] c); }

    private static int q(double v) { return (int) Math.round(Math.max(0, Math.min(1, v)) * 255); }

    private static Op op(String moa, Map<String, Object> p) {
        switch (moa) {
            case Effects.HUE_SAT: {
                double h = Effects.d(p, "hue_amount", 0), s = Effects.d(p, "saturation_amount", 0), l = Effects.d(p, "lightness_amount", 0);
                List<Op> ops = new ArrayList<>();
                // HSL: hue turned, saturation scaled toward grey (s < 0) or toward full (s > 0), lightness
                // kept (measured on CS6, adjust-filters).
                if (Effects.isTrue(p.get("hls_colorize"))) {
                    // Colorize: every pixel gets the given hue and saturation, keeping its lightness.
                    ops.add(c -> colorize(c, h, s));
                } else if (h != 0 || s != 0) ops.add(c -> hsl(c, h, s));
                if (l != 0) {
                    double slope = l < 0 ? 1 + l / 100.0 : 1 - l / 100.0, icpt = l < 0 ? 0 : l / 100.0;
                    ops.add(c -> { for (int i = 0; i < 3; i++) c[i] = slope * c[i] + icpt; });
                }
                return chain(ops);
            }
            case Effects.BRIGHT_CONTRAST: {
                double b = Effects.d(p, "brightness_amount", 0), ct = Effects.d(p, "contrast_amount", 0);
                if (b == 0 && ct == 0) return null;
                double slope = Effects.contrastSlope(ct), pv = Effects.CONTRAST_PIVOT;
                return c -> { for (int i = 0; i < 3; i++) {
                    double v = Math.max(0, Math.min(1, c[i] + b / 255.0));
                    c[i] = Math.max(0, Math.min(1, pv + slope * (v - pv)));
                } };
            }
            case Effects.INVERT:
                return c -> { for (int i = 0; i < 3; i++) c[i] = 1 - c[i]; };
            case Effects.LEVELS: {
                double[] all = levels(p, "rgb"), r = levels(p, "red"), g = levels(p, "green"), b = levels(p, "blue");
                return c -> {
                    c[0] = table(r, table(all, c[0])); c[1] = table(g, table(all, c[1])); c[2] = table(b, table(all, c[2]));
                };
            }
            case Effects.CURVES: {
                double[] all = Effects.curveValues(p, "rgb_points"), r = Effects.curveValues(p, "red_points"),
                        g = Effects.curveValues(p, "green_points"), b = Effects.curveValues(p, "blue_points");
                if (all == null && r == null && g == null && b == null) return null;
                return c -> {
                    for (int i = 0; i < 3; i++) if (all != null) c[i] = table(all, c[i]);
                    if (r != null) c[0] = table(r, c[0]);
                    if (g != null) c[1] = table(g, c[1]);
                    if (b != null) c[2] = table(b, c[2]);
                };
            }
            default: return null;
        }
    }

    static void colorize(double[] c, double h, double s) {
        double l = (Math.max(c[0], Math.max(c[1], c[2])) + Math.min(c[0], Math.min(c[1], c[2]))) / 2;
        double ss = Math.max(0, Math.min(1, s / 100.0)), q = l < 0.5 ? l * (1 + ss) : l + ss - l * ss, p = 2 * l - q, hh = ((h % 360) + 360) % 360 / 360;
        c[0] = hue2rgb(p, q, hh + 1 / 3.0); c[1] = hue2rgb(p, q, hh); c[2] = hue2rgb(p, q, hh - 1 / 3.0);
    }

    /** Hue/Saturation in HSL space. */
    static void hsl(double[] c, double dh, double ds) {
        double r = c[0], g = c[1], b = c[2], mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        double l = (mx + mn) / 2, d = mx - mn, hh = 0, ss = 0;
        if (d > 1e-9) {
            ss = l > 0.5 ? d / (2 - mx - mn) : d / (mx + mn);
            if (mx == r) hh = (g - b) / d + (g < b ? 6 : 0);
            else if (mx == g) hh = (b - r) / d + 2;
            else hh = (r - g) / d + 4;
            hh *= 60;
        }
        hh = ((hh + dh) % 360 + 360) % 360;
        ss = ds < 0 ? ss * (1 + ds / 100.0) : ss + (1 - ss) * Math.min(1, ds / 100.0);
        double q = l < 0.5 ? l * (1 + ss) : l + ss - l * ss, p = 2 * l - q;
        c[0] = hue2rgb(p, q, hh / 360 + 1 / 3.0); c[1] = hue2rgb(p, q, hh / 360); c[2] = hue2rgb(p, q, hh / 360 - 1 / 3.0);
    }

    private static double hue2rgb(double p, double q, double t) {
        if (t < 0) t += 1;
        if (t > 1) t -= 1;
        if (t < 1 / 6.0) return p + (q - p) * 6 * t;
        if (t < 1 / 2.0) return q;
        if (t < 2 / 3.0) return p + (q - p) * (2 / 3.0 - t) * 6;
        return p;
    }

    private static Op chain(List<Op> ops) {
        if (ops.isEmpty()) return null;
        return c -> { for (Op o : ops) o.run(c); };
    }

    private static Op matrix(double[] m) {
        return c -> {
            double r = c[0], g = c[1], b = c[2];
            c[0] = Math.max(0, Math.min(1, m[0] * r + m[1] * g + m[2] * b));
            c[1] = Math.max(0, Math.min(1, m[3] * r + m[4] * g + m[5] * b));
            c[2] = Math.max(0, Math.min(1, m[6] * r + m[7] * g + m[8] * b));
        };
    }

    /** SVG feColorMatrix type="hueRotate". */
    private static double[] hueRotate(double deg) {
        double a = Math.toRadians(deg), cs = Math.cos(a), sn = Math.sin(a);
        return new double[]{
            0.213 + cs * 0.787 - sn * 0.213, 0.715 - cs * 0.715 - sn * 0.715, 0.072 - cs * 0.072 + sn * 0.928,
            0.213 - cs * 0.213 + sn * 0.143, 0.715 + cs * 0.285 + sn * 0.140, 0.072 - cs * 0.072 - sn * 0.283,
            0.213 - cs * 0.213 - sn * 0.787, 0.715 - cs * 0.715 + sn * 0.715, 0.072 + cs * 0.928 + sn * 0.072};
    }

    /** SVG feColorMatrix type="saturate". */
    private static double[] saturate(double s) {
        return new double[]{
            0.213 + 0.787 * s, 0.715 - 0.715 * s, 0.072 - 0.072 * s,
            0.213 - 0.213 * s, 0.715 + 0.285 * s, 0.072 - 0.072 * s,
            0.213 - 0.213 * s, 0.715 - 0.715 * s, 0.072 + 0.928 * s};
    }

    private static double[] levels(Map<String, Object> p, String ch) {
        double[] t = new double[33];
        for (int i = 0; i <= 32; i++) t[i] = Effects.levelValue(p, ch, i / 32.0);
        return t;
    }

    /** SVG feFuncX type="table": piecewise linear over evenly spaced values. */
    static double table(double[] t, double v) {
        if (t == null) return v;
        v = Math.max(0, Math.min(1, v));
        int n = t.length - 1;
        int k = Math.min(n - 1, (int) Math.floor(v * n));
        return t[k] + (v * n - k) * (t[k + 1] - t[k]);
    }
}
