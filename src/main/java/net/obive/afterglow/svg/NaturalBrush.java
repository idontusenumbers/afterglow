package net.obive.afterglow.svg;

import net.obive.afterglow.fireworks.Bitmaps;
import net.obive.afterglow.fireworks.FwNode;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

/**
 * Vector approximation of Fireworks' natural-media brushes (Air Brush, Watercolor, Charcoal, Crayon, Oil,
 * Felt Tip, Calligraphy, Random, Unnatural...). Fireworks stamps the tip along the path with random size,
 * scatter and hue, so an exact copy is not possible; this keeps what shows at a glance, measured on the 54
 * CS6 presets (strokes.png):
 * <ul>
 * <li>soft edge (BSE): a linear fade from (1 - softness) x radius to the radius, drawn as stacked strokes;</li>
 * <li>ink (BCN) and flow rate (BFR): peak opacity = ink squared x flow. On a plain hard tip (brush-params) ink is
 *     linear and flow does nothing, but on the presets ink squared x flow fits better (11.5 vs 13.0), so other settings
 *     there must interact;</li>
 * <li>texture (BTB): the brush texture (TXB, anchored at the canvas origin) lets ink through in proportion to
 *     its brightness, ink x (1 - t + t x texture) (correlation 0.97 on Graphite), t = 0.76 x BTB^2.5 (brush-params:
 *     25/50/75/100 % take 3/10/21/47 % of the ink);</li>
 * <li>tip spacing (BSP) above the diameter: separate dots, as Fireworks draws them;</li>
 * <li>several tips (BNT) side by side, about 4 x tip spacing (BTS) x diameter apart, each turned in hue by
 *     the random hue setting;</li>
 * <li>scatter (SRR) and random size (SRZ): separate stamps (circles) along the path;</li>
 * <li>edge effects 4 and 5 (Toxic Waste, Outline): only a ring at the edge is inked.</li>
 * </ul>
 */
final class NaturalBrush {
    static final double TIP_K = Double.parseDouble(System.getProperty("fw.tipk", "4"));
    static final double TEX_K = Double.parseDouble(System.getProperty("fw.texk", "0.76"));
    static final double SCAT_K = Double.parseDouble(System.getProperty("fw.scatk", "1.5"));
    static final double BLACK_K = Double.parseDouble(System.getProperty("fw.blackk", "0.2"));
    static final int LAYERS = 4;
    static final double INK_POW = Double.parseDouble(System.getProperty("fw.inkpow", "2"));
    static final double TEX_POW = Double.parseDouble(System.getProperty("fw.texpow", "2.5"));
    static final boolean FLOW = !Boolean.getBoolean("fw.noflow"), GAP_NEW = !Boolean.getBoolean("fw.gapold"), DOTS = !Boolean.getBoolean("fw.nodots");
    static final double RING_K = Double.parseDouble(System.getProperty("fw.ringk", "0.12"));
    static final double HUE_K = Double.parseDouble(System.getProperty("fw.huek", "40"));

    private final StringBuilder defs;
    private final Function<String, String> nid;
    private final Bitmaps bitmaps;
    private final java.util.Map<String, String> masks = new java.util.HashMap<>();

    NaturalBrush(StringBuilder defs, Function<String, String> nid, Bitmaps bitmaps) {
        this.defs = defs;
        this.nid = nid;
        this.bitmaps = bitmaps;
    }

    static boolean isNatural(Paint.Stroke st) {
        switch (st.category) {
            case "": case "bc_Basic": case "bc_Dashed": return false;
            case "bc_Pencil": return st.bpl != null && st.bpl.hex("BTB", 0) > 0;   // Graphite; not the 1-pixel pencils
            default: return st.bpl != null;
        }
    }

    private static double k(FwNode b, String key, double dflt) { return b.has(key) ? b.hex(key, 0) / 1000.0 : dflt; }

    /**
     * SVG for the stroke, or null. lines: polylines of {x, y, size factor, opacity factor} (pressure and speed
     * already applied); pat: the PAT node holding the brush texture (TXB).
     */
    String render(FwNode e, Paint.Stroke st, List<List<double[]>> lines, FwNode pat, String ind, java.util.function.Supplier<String> shaped) {
        FwNode b = st.bpl;
        if (b == null || lines.isEmpty() || st.width <= 0) return null;
        double d = st.width;
        double sumS = 0, sumO = 0;
        int cnt = 0;
        for (List<double[]> l : lines) for (double[] p : l) { sumS += p[2]; sumO += p[3]; cnt++; }
        double sizeF = cnt == 0 ? 1 : sumS / cnt, opacF = cnt == 0 ? 1 : sumO / cnt;
        double ink = k(b, "BCN", 1), flow = k(b, "BFR", 0);
        double peak = opacF * Math.pow(ink, INK_POW) * (FLOW && flow > 0 ? flow : 1) * Svg.alpha(st.argb);
        double soft = k(b, "BSE", 0);
        double black = k(b, "BBK", 0);
        int tips = (int) Math.max(1, Math.min(10, b.hex("BNT", 1)));
        // Presets (tip spacing 2-18 %) fit about 4 x spacing x diameter; brush-params (3 tips, 0-50 %) spans
        // 21-25 px on a 12 px tip, so the gap levels off at about (0.3 + 0.5 x spacing) x diameter.
        double tipGap = GAP_NEW ? d * Math.min(TIP_K * k(b, "BTS", 0), 0.3 + 0.5 * k(b, "BTS", 0)) : TIP_K * k(b, "BTS", 0) * d;
        double hueR = k(b, "SRH", 0), scatter = k(b, "SRR", 0), sizeR = k(b, "SRZ", 0), opR = k(b, "SRO", 0);
        int edge = (int) b.hex("BEF", 0);
        long seed = e.hex("RND", 12345);
        Random rnd = new Random(seed);
        boolean stamps = scatter >= 0.1 || sizeR >= 0.5;
        double R = d / 2 * sizeF;

        StringBuilder body = new StringBuilder();
        // An oval, turned or square tip (calligraphy, markers) with one tip and no scatter: the swept tip shape.
        boolean shapedTip = (st.aspect < 0.999 || st.angle != 0 || st.square) && d >= 3;
        String sb = tips == 1 && !stamps && shapedTip && shaped != null ? shaped.get() : null;
        if (sb != null) body.append(sb.replace("fill=\"" + st.color + "\"", "fill=\"" + color(st.argb, 0, black) + "\""));
        else for (int t = 0; t < tips; t++) {
            double off = (t - (tips - 1) / 2.0) * tipGap;
            double hue = tips > 1 ? (rnd.nextDouble() * 2 - 1) * hueR * HUE_K : 0;
            String col = color(st.argb, hue, black);
            List<List<double[]>> tl = new ArrayList<>();
            for (List<double[]> l : lines) tl.add(offset(l, off));
            if (stamps) stampsOf(body, tl, col, d * sizeF, soft, k(b, "BSP", 0.25), scatter, sizeR, opR, rnd, ind, st.square, st.aspect, st.angle, k(b, "SRA", 0));
            else body.append(continuous(tl, col, R, soft, edge, k(b, "BSP", 0.25) * d * sizeF, ind));
        }
        if (body.length() == 0) return null;
        StringBuilder out = new StringBuilder(ind).append("<g");
        if (peak < 0.999) out.append(" opacity=\"").append(Svg.n(Math.max(0, peak))).append('"');
        double btb = Math.min(1, k(b, "BTB", 0));
        String tex = texture(pat, TEX_K * Math.pow(btb, TEX_POW));   // brush-params: 25/50/75/100 % take 3/10/21/47 % of the ink
        if (tex != null) out.append(" mask=\"url(#").append(tex).append(")\"");
        out.append(" data-fw-brush=\"").append(Svg.esc(st.category.replace("bc_", "") + " / " + String.valueOf(b.str("INM")).replace("bn_", ""))).append("\">\n");
        out.append(body).append(ind).append("</g>\n");
        return out.toString();
    }

    private static String color(long argb, double hueDeg, double black) {
        float[] hsb = java.awt.Color.RGBtoHSB((int) (argb >> 16 & 255), (int) (argb >> 8 & 255), (int) (argb & 255), null);
        float h = (float) (hsb[0] + hueDeg / 360.0);
        h -= Math.floor(h);
        float v = (float) (hsb[2] * (1 - BLACK_K * black));
        int rgb = java.awt.Color.HSBtoRGB(h, hsb[1], v);
        return String.format("#%06x", rgb & 0xffffff);
    }

    /** The polyline moved sideways by off (along the left normal). */
    private static List<double[]> offset(List<double[]> pts, double off) {
        if (off == 0) return pts;
        int n = pts.size();
        List<double[]> r = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double[] a = pts.get(Math.max(0, i - 1)), c = pts.get(Math.min(n - 1, i + 1)), p = pts.get(i);
            double dx = c[0] - a[0], dy = c[1] - a[1], l = Math.hypot(dx, dy);
            if (l == 0) { r.add(p); continue; }
            r.add(new double[]{p[0] - dy / l * off, p[1] + dx / l * off, p[2], p[3]});
        }
        return r;
    }

    private static String pathD(List<List<double[]>> lines) {
        StringBuilder d = new StringBuilder();
        for (List<double[]> l : lines) {
            for (int i = 0; i < l.size(); i++)
                d.append(i == 0 ? "M" : " L").append(Svg.n(l.get(i)[0])).append(',').append(Svg.n(l.get(i)[1]));
            if (l.size() == 1) d.append(" l0,0.01");
            d.append(' ');
        }
        return d.toString().trim();
    }

    /** One tip drawn as a stroke; a soft edge is a linear fade made of stacked strokes plus a slight blur. */
    private String continuous(List<List<double[]>> lines, String col, double R, double soft, int edge, double step, String ind) {
        String d = pathD(lines);
        StringBuilder s = new StringBuilder();
        String attrs = " fill=\"none\" stroke=\"" + col + "\" stroke-linecap=\"round\" stroke-linejoin=\"round\"";
        // Tip spacing above the diameter: separate dots (zero-length dashes with round caps).
        if (DOTS && step > 2 * R * 1.05) attrs += " stroke-dasharray=\"0 " + Svg.n(step) + "\"";
        if (edge == 4 || edge == 5) {
            // Only the rim is inked: a stroke with its middle masked away.
            double ring = Math.max(1, R * RING_K);
            String m = nid.apply("rim-");
            defs.append("  <mask id=\"").append(m).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
                .append("<path d=\"").append(d).append("\" fill=\"none\" stroke=\"#fff\" stroke-width=\"").append(Svg.n(2 * R)).append("\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/>")
                .append("<path d=\"").append(d).append("\" fill=\"none\" stroke=\"#000\" stroke-width=\"").append(Svg.n(Math.max(0, 2 * R - 2 * ring))).append("\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/></mask>\n");
            return s.append(ind).append("  <path d=\"").append(d).append('"').append(attrs).append(" stroke-width=\"").append(Svg.n(2 * R))
                    .append("\" mask=\"url(#").append(m).append(")\"/>\n").toString();
        }
        if (soft * R < 0.6) {
            return s.append(ind).append("  <path d=\"").append(d).append('"').append(attrs).append(" stroke-width=\"").append(Svg.n(2 * R)).append("\"/>\n").toString();
        }
        String f = nid.apply("soft-");
        // User-space region: a straight horizontal or vertical stroke has a zero-height bounding box.
        defs.append("  <filter id=\"").append(f).append("\" filterUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\"><feGaussianBlur stdDeviation=\"")
            .append(Svg.n(soft * R / LAYERS / 2)).append("\"/></filter>\n");
        s.append(ind).append("  <g filter=\"url(#").append(f).append(")\">\n");
        // Layer j (outer first) reaches (1 - softness x (j - 0.5) / LAYERS) x R; with opacity 1 / (LAYERS - j + 1)
        // the stack builds up j / LAYERS of the ink there, a stepped version of the linear fade.
        for (int j = 1; j <= LAYERS; j++) {
            double r = R * (1 - soft * (j - 0.5) / LAYERS);
            if (r <= 0) continue;
            double a = 1.0 / (LAYERS - j + 1);
            s.append(ind).append("    <path d=\"").append(d).append('"').append(attrs).append(" stroke-width=\"").append(Svg.n(2 * r)).append('"');
            if (a < 1) s.append(" stroke-opacity=\"").append(Svg.n(a)).append('"');
            s.append("/>\n");
        }
        return s.append(ind).append("  </g>\n").toString();
    }

    /** Separate stamps: random size, sideways scatter and opacity. */
    private void stampsOf(StringBuilder s, List<List<double[]>> lines, String col, double d, double soft, double spacing,
                          double scatter, double sizeR, double opR, Random rnd, String ind,
                          boolean square, double aspect, double angle, double angleR) {
        double step = Math.max(1, Math.max(0.1, spacing) * d);
        String fill = col;
        if (soft > 0.2) {
            String g = nid.apply("stamp-");
            defs.append("  <radialGradient id=\"").append(g).append("\"><stop offset=\"").append(Svg.n(Math.max(0, 1 - soft)))
                .append("\" stop-color=\"").append(col).append("\"/><stop offset=\"1\" stop-color=\"").append(col).append("\" stop-opacity=\"0\"/></radialGradient>\n");
            fill = "url(#" + g + ")";
        }
        int count = 0;
        for (List<double[]> l : lines) {
            double carry = 0;
            for (int i = 0; i + 1 < l.size() || (l.size() == 1 && i == 0); i++) {
                double[] a = l.get(i), b = l.get(Math.min(l.size() - 1, i + 1));
                double dx = b[0] - a[0], dy = b[1] - a[1], len = Math.hypot(dx, dy);
                double nx = len == 0 ? 0 : -dy / len, ny = len == 0 ? 1 : dx / len;
                for (double t = carry; t <= len || (len == 0 && t == 0); t += step) {
                    double u = len == 0 ? 0 : t / len;
                    double x = a[0] + dx * u, y = a[1] + dy * u;
                    double r = d / 2 * (1 - sizeR * rnd.nextDouble());
                    double o = (rnd.nextDouble() * 2 - 1) * scatter * d * SCAT_K;
                    double op = 1 - opR * rnd.nextDouble();
                    if (r < 0.15) continue;
                    double cx = x + nx * o, cy = y + ny * o, ry = r * aspect;
                    double ang = -(angle + (rnd.nextDouble() * 2 - 1) * angleR * 180);
                    if (square) s.append(ind).append("  <rect x=\"").append(Svg.n(cx - r)).append("\" y=\"").append(Svg.n(cy - ry))
                            .append("\" width=\"").append(Svg.n(2 * r)).append("\" height=\"").append(Svg.n(2 * ry)).append('"');
                    else if (aspect < 0.999) s.append(ind).append("  <ellipse cx=\"").append(Svg.n(cx)).append("\" cy=\"").append(Svg.n(cy))
                            .append("\" rx=\"").append(Svg.n(r)).append("\" ry=\"").append(Svg.n(ry)).append('"');
                    else s.append(ind).append("  <circle cx=\"").append(Svg.n(cx)).append("\" cy=\"").append(Svg.n(cy)).append("\" r=\"").append(Svg.n(r)).append('"');
                    if ((square || aspect < 0.999) && Math.abs(ang) > 0.01)
                        s.append(" transform=\"rotate(").append(Svg.n(ang)).append(' ').append(Svg.n(cx)).append(' ').append(Svg.n(cy)).append(")\"");
                    s.append(" fill=\"").append(fill).append('"');
                    if (op < 0.999) s.append(" fill-opacity=\"").append(Svg.n(op)).append('"');
                    s.append("/>\n");
                    if (++count > 20000) return;
                    if (len == 0) break;
                }
                carry = len == 0 ? 0 : Math.max(0, carry + Math.ceil((len - carry) / step) * step - len);
            }
        }
    }

    /** Luminance mask from the brush texture: 1 - t + t x texture, tiled from the canvas origin. */
    private String texture(FwNode pat, double t) {
        if (t < 0.02 || pat == null) return null;
        FwNode txb = pat.get("TXB");
        FwNode msk = txb == null ? null : txb.get("MSK");
        String key = System.identityHashCode(msk) + ":" + Math.round(t * 1000);
        if (masks.containsKey(key)) return masks.get(key);
        BufferedImage tex = bitmaps.build(msk);
        if (tex == null) return null;
        int w = tex.getWidth(), h = tex.getHeight();
        BufferedImage m = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int g = tex.getRGB(x, y) & 0xff;
                int v = (int) Math.round(255 * (1 - t + t * g / 255.0));
                m.setRGB(x, y, v << 16 | v << 8 | v);
            }
        String p = nid.apply("brushtex-"), id = nid.apply("brushmask-");
        defs.append("  <pattern id=\"").append(p).append("\" patternUnits=\"userSpaceOnUse\" x=\"0\" y=\"0\" width=\"").append(w).append("\" height=\"").append(h)
            .append("\"><image width=\"").append(w).append("\" height=\"").append(h).append("\" xlink:href=\"").append(Bitmaps.dataUri(m)).append("\"/></pattern>\n");
        defs.append("  <mask id=\"").append(id).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
            .append("<rect x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\" fill=\"url(#").append(p).append(")\"/></mask>\n");
        masks.put(key, id);
        return id;
    }
}
