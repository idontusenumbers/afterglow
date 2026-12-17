package net.obive.afterglow.svg;

import net.obive.afterglow.fireworks.FwNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Translates a Fireworks live-effect list (EFL) into an SVG filter. */
public final class Effects {
    static final class Result {
        String filterId;                              // null when no filter is needed
        final List<String> unsupported = new ArrayList<>(); // effects that SVG output cannot reproduce
        final List<String> approximated = new ArrayList<>();
        /** Names of all visible effects on the object. */
        final List<String> applied = new ArrayList<>();
    }

    public static final String DROP_SHADOW = "{a7944db8-6ce2-11d1-8c76000502701850}";
    public static final String INNER_SHADOW = "{5600f702-774c-11d3-baad0000861f4d01}";
    public static final String BEVEL_FAMILY = "{7fe61102-6ce2-11d1-8c76000502701850}"; // bevels, embosses, glow
    public static final String INNER_GLOW = "{2ba87123-8220-11d3-baad0000861f4d01}";
    public static final String HUE_SAT = "{3439b08d-1922-11d3-9bde00e02910d580}";
    public static final String BRIGHT_CONTRAST = "{3439b08c-1921-11d3-9bde00e02910d580}";
    public static final String CURVES = "{3439b08e-1923-11d3-9bde00e02910d580}";
    public static final String LEVELS = "{d04ef8c2-71b5-11d1-8c8200a024cdc039}";
    public static final String INVERT = "{d2541291-70d6-11d1-8c8000a024cdc039}";
    public static final String GAUSSIAN = "{d04ef8c0-71b3-11d1-8c8200a024cdc039}";
    public static final String BLUR = "{f1cfce41-718e-11d1-8c8200a024cdc039}";
    public static final String BLUR_MORE = "{f1cfce42-718e-11d1-8c8200a024cdc039}";
    public static final String COLOR_FILL = "{dd54adc0-a279-11d3-b92a000502f3fdbe}";
    private static final String SHARPEN = "{c20952b1-fc76-11d0-8be700a024cdc039}";
    private static final String SHARPEN_MORE = "{1f2f2591-9db7-11d1-8cad00a024cdc039}";
    private static final String UNSHARP = "{f1cfce44-718e-11d1-8c8200a024cdc039}";
    private static final String FIND_EDGES = "{fc7093f1-f95c-11d0-8be200a024cdc039}";
    public static final String MOTION_BLUR = "{538016b6-ffd6-418f-a10c590e6ee841ae}";
    private static final String ADD_NOISE = "{e4c0f4bc-c0a3-4cb3-b3513822027e4d9f}";
    public static final String PS_LIVE = "{8eeadf50-9efe-11da-a7460800200c9a66}"; // Photoshop Live Effects (CS3+)
    private static final String CONVERT_TO_ALPHA = "{2932d5a2-ca48-11d1-8561000502701850}";

    private Effects() {}

    /** Reads the DCE key/value pairs of one effect (EPS). Container values are kept as nodes. */
    public static Map<String, Object> params(FwNode eps) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (FwNode dce : eps.all("DCE")) {
            String k = dce.str("DCK");
            if (k == null) continue;
            FwNode v = dce.get("DCV");
            if (v == null) {
                // value can be a list of nodes after the key (e.g. curve points)
                List<FwNode> rest = new ArrayList<>(dce.children);
                rest.removeIf(x -> x.tag.equals("DCK"));
                m.put(k, rest);
            } else {
                m.put(k, v.value);
            }
        }
        return m;
    }

    public static String name(Map<String, Object> p) {
        Object n = p.get("mkbFile_WriteOnly_TemporaryEffectUiName");
        if (n == null) n = p.get("name");
        return n == null ? String.valueOf(p.get("EffectMoaID")) : n.toString();
    }

    public static double d(Map<String, Object> p, String k, double dflt) {
        Object o = p.get(k);
        if (!(o instanceof String)) return dflt;
        try { return Double.parseDouble(((String) o).trim()); } catch (NumberFormatException e) { return dflt; }
    }

    /** A Fireworks boolean effect parameter: stored as "true"/"false" or "1"/"0" depending on the file. */
    public static boolean isTrue(Object v) {
        String t = String.valueOf(v).trim();
        return t.equalsIgnoreCase("true") || t.equals("1");
    }

    public static boolean isFalse(Object v) {
        String t = String.valueOf(v).trim();
        return t.equalsIgnoreCase("false") || t.equals("0");
    }

    public static String s(Map<String, Object> p, String k) {
        Object o = p.get(k);
        return o instanceof String ? (String) o : null;
    }

    /**
     * Builds the filter. {@code scale} converts document pixels into the element's local units
     * (text objects carry a transform; effect sizes are given in document pixels).
     * {@code featherPx} adds an edge blur first (fill edge "feather").
     */
    static Result build(FwNode efl, double scale, double featherPx, StringBuilder defs, String idBase) {
        return build(efl, scale, featherPx, defs, idBase, null);
    }

    /**
     * {@code bbox} (minX, minY, maxX, maxY) is optional. When the object is a horizontal or vertical
     * line its bounding box has no area, so a bounding-box filter region would hide it; a user-space
     * region around the bbox is used instead.
     */
    static Result build(FwNode efl, double scale, double featherPx, StringBuilder defs, String idBase, double[] bbox) {
        return build(efl, scale, featherPx, defs, idBase, bbox, false);
    }

    /**
     * userSpace: give the filter region in user units (from bbox) rather than as a share of the object's
     * bounding box. Used for bitmaps: JSVG measures a group holding only an &lt;image&gt; as empty, so a
     * percentage region came out empty and the effects vanished (the headshot border in cs6-layout-shaded-2).
     */
    static Result build(FwNode efl, double scale, double featherPx, StringBuilder defs, String idBase, double[] bbox, boolean userSpace) {
        Result r = new Result();
        StringBuilder f = new StringBuilder();
        int[] k = {0};
        String cur = "SourceGraphic";
        if (featherPx > 0) {
            // Only the edge is feathered: inside the shape the sharp fill is faded by the blurred outline (so
            // textures stay sharp), outside it the blurred fill shows.
            String bl = "f" + (k[0]++), in = "f" + (k[0]++), ou = "f" + (k[0]++), o = "f" + (k[0]++);
            f.append("    <feGaussianBlur in=\"").append(cur).append("\" stdDeviation=\"").append(Svg.n(featherPx / 2 / scale)).append("\" result=\"").append(bl).append("\"/>\n");
            f.append("    <feComposite in=\"").append(cur).append("\" in2=\"").append(bl).append("\" operator=\"in\" result=\"").append(in).append("\"/>\n");
            f.append("    <feComposite in=\"").append(bl).append("\" in2=\"").append(cur).append("\" operator=\"out\" result=\"").append(ou).append("\"/>\n");
            f.append("    <feMerge result=\"").append(o).append("\"><feMergeNode in=\"").append(in).append("\"/><feMergeNode in=\"").append(ou).append("\"/></feMerge>\n");
            cur = o;
        }
        List<FwNode> list = efl == null ? new ArrayList<>() : efl.all("EPS");
        for (FwNode eps : list) {
            Map<String, Object> p = params(eps);
            if (isFalse(p.get("EffectIsVisible"))) continue;
            String moa = String.valueOf(p.get("EffectMoaID")).toLowerCase(Locale.ROOT);
            String nm = name(p);
            r.applied.add(nm);
            String before = cur;
            switch (moa) {
                case DROP_SHADOW: cur = dropShadow(f, k, cur, p, scale); break;
                case PS_LIVE: cur = psLive(f, k, cur, p, scale, r, nm); break;
                case INNER_SHADOW: cur = innerShadow(f, k, cur, p, scale); break;
                case INNER_GLOW: cur = innerGlow(f, k, cur, p, scale); break;
                case BEVEL_FAMILY: {
                    int type = (int) d(p, "BevelType", 0);
                    if (type == 4) cur = glow(f, k, cur, p, scale);
                    else {
                        // Not exact: Fireworks' cached render is preferred when the file has one, and
                        // this approximation is drawn otherwise (files from Fireworks MX and older).
                        r.unsupported.add(nm);
                        cur = bevel(f, k, cur, p, scale, type);
                    }
                    break;
                }
                case HUE_SAT: {
                    if (Effects.isTrue(p.get("hls_colorize"))) { r.unsupported.add(nm + " (colorize)"); break; }
                    cur = hueSat(f, k, cur, p);
                    // Fireworks works in HSL (hue turned, saturation scaled toward grey or full); SVG's
                    // hueRotate/saturate keep luminance instead, so only lightness alone is exact.
                    // Cached render preferred in hybrid mode; vector mode keeps this approximation.
                    if (d(p, "hue_amount", 0) != 0 || d(p, "saturation_amount", 0) != 0) r.unsupported.add(nm);
                    break;
                }
                case BRIGHT_CONTRAST: {
                    double b = d(p, "brightness_amount", 0), c = d(p, "contrast_amount", 0);
                    if (b == 0 && c == 0) break;
                    // Measured (adjust-filters): brightness is added first (clipped), then contrast
                    // scales around about 148/255.
                    double slope = contrastSlope(c), pivot = CONTRAST_PIVOT;
                    if (b != 0) cur = transfer(f, k, cur, "type=\"linear\" slope=\"1\" intercept=\"" + Svg.n(b / 255.0) + "\"", null);
                    if (c != 0) cur = transfer(f, k, cur, "type=\"linear\" slope=\"" + Svg.n(slope) + "\" intercept=\"" + Svg.n(pivot * (1 - slope)) + "\"", null);
                    r.approximated.add(nm);
                    break;
                }
                case INVERT:
                    cur = transfer(f, k, cur, "type=\"table\" tableValues=\"1 0\"", null);
                    break;
                case GAUSSIAN: {
                    double rad = d(p, "gaussian_blur_radius", 1);
                    cur = blur(f, k, cur, rad / scale);
                    break;
                }
                case BLUR: cur = blur(f, k, cur, 0.6 / scale); r.approximated.add(nm); break;
                case BLUR_MORE: cur = blur(f, k, cur, 1.2 / scale); r.approximated.add(nm); break;
                case COLOR_FILL: {
                    Object[] col = Svg.effectColor(s(p, "Color"), 1);
                    double op = d(p, "Opacity", 100) / 100.0;
                    int bm = (int) d(p, "Blendmode", 0);
                    String a = "f" + (k[0]++), b = "f" + (k[0]++);
                    f.append("    <feFlood flood-color=\"").append(col[0]).append("\" flood-opacity=\"").append(Svg.n(op)).append("\" result=\"").append(a).append("\"/>\n");
                    f.append("    <feComposite in=\"").append(a).append("\" in2=\"").append(cur).append("\" operator=\"in\" result=\"").append(b).append("\"/>\n");
                    String o = "f" + (k[0]++);
                    if (bm == 0) f.append("    <feMerge result=\"").append(o).append("\"><feMergeNode in=\"").append(cur).append("\"/><feMergeNode in=\"").append(b).append("\"/></feMerge>\n");
                    else {
                        // Blendmode uses the layer blend codes (2 multiply, measured).
                        String mode = bm == 2 ? "multiply" : bm == 5 ? "screen" : bm == 9 ? "darken" : bm == 10 ? "lighten"
                            : bm == 3 ? "difference" : bm == 4 ? "overlay" : null;
                        f.append("    <feBlend in=\"").append(b).append("\" in2=\"").append(cur).append("\" mode=\"").append(mode == null ? "multiply" : mode).append("\" result=\"").append(o).append("\"/>\n");
                        if (mode == null) r.approximated.add(nm + " blend mode");
                    }
                    cur = o;
                    break;
                }
                case LEVELS: {
                    String t = levels(p);
                    if (t != null) cur = t.isEmpty() ? cur : levelsApply(f, k, cur, p);
                    break;
                }
                case CURVES: {
                    String c = curves(f, k, cur, p);
                    if (c != null) { cur = c; r.approximated.add(nm); }
                    break;
                }
                // The next ones are drawn from SVG filters, but Fireworks' cached render is still preferred in
                // hybrid mode (they are listed as unsupported), since none has been measured against Fireworks.
                case SHARPEN:
                    r.unsupported.add(nm);
                    cur = convolve(f, k, cur, 3, "0 -0.5 0 -0.5 3 -0.5 0 -0.5 0");
                    break;
                case SHARPEN_MORE:
                    r.unsupported.add(nm);
                    cur = convolve(f, k, cur, 3, "-0.5 -0.5 -0.5 -0.5 5 -0.5 -0.5 -0.5 -0.5");
                    break;
                case UNSHARP: {
                    // source + amount x (source - blurred source); the threshold is ignored
                    double rad = d(p, "unsharp_mask_radius", 1), amt = d(p, "unsharp_mask_amount", 50) / 100.0;
                    String bl = blur(f, k, cur, rad / 2 / scale), o = "f" + (k[0]++);
                    f.append("    <feComposite in=\"").append(cur).append("\" in2=\"").append(bl).append("\" operator=\"arithmetic\" k1=\"0\" k2=\"")
                     .append(Svg.n(1 + amt)).append("\" k3=\"").append(Svg.n(-amt)).append("\" k4=\"0\" result=\"").append(o).append("\"/>\n");
                    cur = o;
                    r.unsupported.add(nm);
                    break;
                }
                case FIND_EDGES: {
                    // bright edges on black (CS6 test file): a Laplacian edge strength, made opaque
                    String e1 = convolve(f, k, cur, 3, "-1 -1 -1 -1 8 -1 -1 -1 -1"), o = "f" + (k[0]++);
                    String o2 = "f" + (k[0]++);
                    f.append("    <feColorMatrix in=\"").append(e1).append("\" type=\"matrix\" values=\"1 0 0 0 0  0 1 0 0 0  0 0 1 0 0  0 0 0 0 1\" result=\"").append(o).append("\"/>\n");
                    f.append("    <feComposite in=\"").append(o).append("\" in2=\"").append(cur).append("\" operator=\"in\" result=\"").append(o2).append("\"/>\n");
                    cur = o2;
                    r.unsupported.add(nm);
                    break;
                }
                case MOTION_BLUR: {
                    // box blur along a line: a convolution kernel with a one-pixel line at the angle
                    double ang = Math.toRadians(d(p, "motion_blur_angle", 0)), dist = Math.max(1, Math.min(60, d(p, "motion_blur_distance", 10) / scale));
                    int n = (int) Math.round(dist) | 1;
                    double[] ker = new double[n * n];
                    int c = n / 2, cnt = 0;
                    for (int i = -c * 4; i <= c * 4; i++) {
                        int x = c + (int) Math.round(i / 4.0 * Math.cos(ang)), y = c - (int) Math.round(i / 4.0 * Math.sin(ang));
                        if (ker[y * n + x] == 0) { ker[y * n + x] = 1; cnt++; }
                    }
                    StringBuilder km = new StringBuilder();
                    for (double v : ker) km.append(v == 0 ? "0 " : "1 ");
                    String o = "f" + (k[0]++);
                    f.append("    <feConvolveMatrix in=\"").append(cur).append("\" order=\"").append(n).append("\" kernelMatrix=\"").append(km.toString().trim())
                     .append("\" divisor=\"").append(cnt).append("\" edgeMode=\"none\" preserveAlpha=\"false\" result=\"").append(o).append("\"/>\n");
                    cur = o;
                    r.unsupported.add(nm);
                    break;
                }
                case ADD_NOISE: {
                    // Fireworks adds uniform noise of +-amount% (monochrome unless "colour"): measured on CS6.
                    // feTurbulence gives values around 0.5 with a spread of about 0.1; stretching it by 2.8
                    // brings the spread to that of uniform noise. Never the same pixels as Fireworks.
                    double amt = d(p, "add_noise_amount", 50) / 100.0;
                    boolean color = isTrue(p.get("add_noise_use_color"));
                    String nz = "f" + (k[0]++), g = "f" + (k[0]++), st = "f" + (k[0]++), mix = "f" + (k[0]++), o = "f" + (k[0]++);
                    f.append("    <feTurbulence type=\"fractalNoise\" baseFrequency=\"0.9\" numOctaves=\"1\" seed=\"7\" result=\"").append(nz).append("\"/>\n");
                    f.append("    <feColorMatrix in=\"").append(nz).append("\" type=\"matrix\" values=\"").append(color
                            ? "1 0 0 0 0  0 1 0 0 0  0 0 1 0 0  0 0 0 0 1" : "1 0 0 0 0  1 0 0 0 0  1 0 0 0 0  0 0 0 0 1").append("\" result=\"").append(g).append("\"/>\n");
                    f.append("    <feComponentTransfer in=\"").append(g).append("\" result=\"").append(st).append("\"><feFuncR type=\"linear\" slope=\"2.8\" intercept=\"-0.9\"/>")
                     .append("<feFuncG type=\"linear\" slope=\"2.8\" intercept=\"-0.9\"/><feFuncB type=\"linear\" slope=\"2.8\" intercept=\"-0.9\"/></feComponentTransfer>\n");
                    f.append("    <feComposite in=\"").append(st).append("\" in2=\"").append(cur).append("\" operator=\"arithmetic\" k1=\"0\" k2=\"").append(Svg.n(2 * amt))
                     .append("\" k3=\"1\" k4=\"").append(Svg.n(-amt)).append("\" result=\"").append(mix).append("\"/>\n");
                    f.append("    <feComposite in=\"").append(mix).append("\" in2=\"").append(cur).append("\" operator=\"in\" result=\"").append(o).append("\"/>\n");
                    cur = o;
                    r.unsupported.add(nm);
                    break;
                }
                case CONVERT_TO_ALPHA: {
                    String o = "f" + (k[0]++);
                    f.append("    <feColorMatrix in=\"").append(cur).append("\" type=\"matrix\" values=\"0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  -0.2126 -0.7152 -0.0722 1 0\" result=\"").append(o).append("\"/>\n");
                    cur = o;
                    break;
                }
                default:
                    r.unsupported.add(nm);
            }
            if (before.equals(cur) && !r.unsupported.contains(nm)) {
                // identity effect (e.g. Hue/Sat with all zeros) – nothing to do
            }
        }
        if (!cur.equals("SourceGraphic") && f.length() > 0) {
            r.filterId = idBase;
            if (bbox != null && (userSpace || bbox[2] - bbox[0] < 1 || bbox[3] - bbox[1] < 1)) {
                double m = userSpace ? reach(f) + 4 / scale : 50 / scale;
                defs.append("  <filter id=\"").append(idBase).append("\" filterUnits=\"userSpaceOnUse\" x=\"").append(Svg.n(bbox[0] - m))
                        .append("\" y=\"").append(Svg.n(bbox[1] - m)).append("\" width=\"").append(Svg.n(bbox[2] - bbox[0] + 2 * m))
                        .append("\" height=\"").append(Svg.n(bbox[3] - bbox[1] + 2 * m)).append("\" color-interpolation-filters=\"sRGB\">\n");
            } else {
                // The region must hold everything the effects draw outside the object (blurs, glows, offsets):
                // a fixed 25% margin cut the shadows of small objects (cs6-layout-shaded-2 cube shadows).
                double fx = 0.25, fy = 0.25, m = reach(f) + 4 / scale;
                if (bbox != null) {
                    fx = Math.max(fx, m / (bbox[2] - bbox[0]));
                    fy = Math.max(fy, m / (bbox[3] - bbox[1]));
                }
                defs.append("  <filter id=\"").append(idBase).append("\" x=\"").append(Svg.n(-100 * fx)).append("%\" y=\"").append(Svg.n(-100 * fy))
                        .append("%\" width=\"").append(Svg.n(100 + 200 * fx)).append("%\" height=\"").append(Svg.n(100 + 200 * fy))
                        .append("%\" color-interpolation-filters=\"sRGB\">\n");
            }
            defs.append(f);
            defs.append("  </filter>\n");
        }
        return r;
    }

    private static final java.util.regex.Pattern REACH = java.util.regex.Pattern.compile("(stdDeviation|radius|dx|dy)=\"([-0-9.eE ]+)\"");

    /**
     * How far (local units) the filter primitives can draw beyond the object: 3 sigma per blur, plus
     * morphology radii and offsets, summed (a safe upper bound for chained effects).
     */
    static double reach(CharSequence filter) {
        double sum = 0;
        java.util.regex.Matcher mt = REACH.matcher(filter);
        while (mt.find()) {
            double v = 0;
            for (String t : mt.group(2).trim().split("\\s+")) {
                try { v = Math.max(v, Math.abs(Double.parseDouble(t))); } catch (NumberFormatException ignored) { }
            }
            sum += mt.group(1).equals("stdDeviation") ? 3 * v : v;
        }
        return sum;
    }

    public static double[] offset(Map<String, Object> p, double scale) {
        double dist = d(p, "ShadowDistance", 0) / scale;
        double ang = Math.toRadians(d(p, "ShadowAngle", 315));
        return new double[]{dist * Math.cos(ang), -dist * Math.sin(ang)};
    }

    /** "RGBColor;255.0;0.0;0.0" -> #ff0000. */
    public static String psColor(String v) {
        if (v == null || !v.startsWith("RGBColor;")) return "#000000";
        String[] c = v.substring(9).split(";");
        int[] x = new int[3];
        for (int i = 0; i < 3 && i < c.length; i++) x[i] = (int) Math.round(Math.max(0, Math.min(255, Double.parseDouble(c[i]))));
        return String.format("#%02x%02x%02x", x[0], x[1], x[2]);
    }

    private static double num(String[] a, int i, double dflt) {
        try { return i < a.length ? Double.parseDouble(a[i]) : dflt; } catch (NumberFormatException e) { return dflt; }
    }

    /**
     * Photoshop Live Effects: each style is one '&'-separated string, first field 1 when it is on.
     * Drop shadow, outer glow and an outside stroke are drawn; the rest is left to the cached render.
     * Not yet measured exactly, so the effect stays "unsupported" and hybrid mode keeps the cached render.
     */
    private static String psLive(StringBuilder f, int[] k, String cur, Map<String, Object> p, double scale, Result r, String nm) {
        String src = cur;
        List<String> under = new ArrayList<>();
        String[] ds = s(p, "dropShadow") == null ? new String[0] : s(p, "dropShadow").split("&");
        if (ds.length > 11 && ds[0].equals("1")) {
            // on & opacity & global light & angle & ? & distance & size & spread & ... & blend & colour
            double op = num(ds, 1, 75) / 100, ang = Math.toRadians(num(ds, 3, 120)), dist = num(ds, 5, 5), size = num(ds, 6, 5);
            String col = psColor(ds[11]);
            String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), e = "f" + (k[0]++);
            f.append("    <feFlood flood-color=\"").append(col).append("\" flood-opacity=\"").append(Svg.n(op)).append("\" result=\"").append(a).append("\"/>\n");
            f.append("    <feComposite in=\"").append(a).append("\" in2=\"").append(src).append("\" operator=\"in\" result=\"").append(b).append("\"/>\n");
            f.append("    <feGaussianBlur in=\"").append(b).append("\" stdDeviation=\"").append(Svg.n(size / 2.5 / scale)).append("\" result=\"").append(c).append("\"/>\n");
            f.append("    <feOffset in=\"").append(c).append("\" dx=\"").append(Svg.n(-Math.cos(ang) * dist / scale)).append("\" dy=\"")
             .append(Svg.n(Math.sin(ang) * dist / scale)).append("\" result=\"").append(e).append("\"/>\n");
            under.add(e);
        }
        String[] og = s(p, "outerGlow") == null ? new String[0] : s(p, "outerGlow").split("&");
        if (og.length > 5 && og[0].equals("1")) {
            String[] v = og[3].split(":");
            double op = num(v, 0, 75) / 100, size = num(v, 2, 5), spread = num(v, 3, 0) / 100;
            String col = psColor(og[5]);
            String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), e = "f" + (k[0]++);
            String in = src;
            if (spread > 0) {
                f.append("    <feMorphology in=\"").append(src).append("\" operator=\"dilate\" radius=\"").append(Svg.n(size * spread / scale)).append("\" result=\"").append(a).append("\"/>\n");
                in = a;
            }
            f.append("    <feFlood flood-color=\"").append(col).append("\" flood-opacity=\"").append(Svg.n(op)).append("\" result=\"").append(b).append("\"/>\n");
            f.append("    <feComposite in=\"").append(b).append("\" in2=\"").append(in).append("\" operator=\"in\" result=\"").append(c).append("\"/>\n");
            f.append("    <feGaussianBlur in=\"").append(c).append("\" stdDeviation=\"").append(Svg.n(size * (1 - spread) / 2.5 / scale)).append("\" result=\"").append(e).append("\"/>\n");
            under.add(e);
        }
        String[] st = s(p, "stroke") == null ? new String[0] : s(p, "stroke").split("&");
        if (st.length > 5 && st[0].equals("1")) {
            double op = num(st, 1, 100) / 100, size = num(st, 2, 3);
            String col = psColor(st[4]), pos = st[5];
            String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++);
            double rad = (pos.equals("centeredFrame") ? size / 2 : size) / scale;
            f.append("    <feMorphology in=\"").append(src).append("\" operator=\"dilate\" radius=\"").append(Svg.n(rad)).append("\" result=\"").append(a).append("\"/>\n");
            f.append("    <feFlood flood-color=\"").append(col).append("\" flood-opacity=\"").append(Svg.n(op)).append("\" result=\"").append(b).append("\"/>\n");
            f.append("    <feComposite in=\"").append(b).append("\" in2=\"").append(a).append("\" operator=\"in\" result=\"").append(c).append("\"/>\n");
            under.add(c);
            if (pos.equals("insetFrame")) r.approximated.add(nm + " inside stroke drawn outside");
        }
        // Inside effects, painted over the object in Photoshop's order: inner glow, then inner shadow.
        String top = cur;
        String[] ig = s(p, "innerGlow") == null ? new String[0] : s(p, "innerGlow").split("&");
        if (ig.length > 5 && ig[0].equals("1")) {
            String[] v = ig[3].split(":");
            double op = num(v, 0, 75) / 100, size = num(v, 2, 5) / scale;
            String col = psColor(ig[5]), blend = psBlend(ig[2]);
            boolean centre = ig.length > 8 && ig[ig.length - 1].equals("centerGlow");
            String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), d = "f" + (k[0]++), e = "f" + (k[0]++), o = "f" + (k[0]++);
            // Edge glow: full strength at the edge, fading to nothing about 'size' inside.
            f.append("    <feComponentTransfer in=\"").append(src).append("\" result=\"").append(a).append("\"><feFuncA type=\"table\" tableValues=\"")
             .append(centre ? "0 1" : "1 0").append("\"/></feComponentTransfer>\n");
            f.append("    <feGaussianBlur in=\"").append(a).append("\" stdDeviation=\"").append(Svg.n(size / PS_GLOW_DIV)).append("\" result=\"").append(b).append("\"/>\n");
            f.append("    <feComponentTransfer in=\"").append(b).append("\" result=\"").append(c).append("\"><feFuncA type=\"linear\" slope=\"")
             .append(Svg.n(2 * op)).append("\"/></feComponentTransfer>\n");
            f.append("    <feFlood flood-color=\"").append(col).append("\" result=\"").append(d).append("\"/>\n");
            f.append("    <feComposite in=\"").append(d).append("\" in2=\"").append(c).append("\" operator=\"in\" result=\"").append(e).append("\"/>\n");
            top = insideBlend(f, k, e, top, src, blend, o);
        }
        String[] is = s(p, "innerShadow") == null ? new String[0] : s(p, "innerShadow").split("&");
        if (is.length > 11 && is[0].equals("1")) {
            double op = num(is, 1, 75) / 100, ang = Math.toRadians(num(is, 3, 120)), dist = num(is, 5, 5) / scale, size = num(is, 6, 5) / scale;
            String col = psColor(is[11]), blend = psBlend(is[10]);
            String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), d = "f" + (k[0]++), o = "f" + (k[0]++);
            f.append("    <feFlood flood-color=\"").append(col).append("\" flood-opacity=\"").append(Svg.n(op)).append("\" result=\"").append(a).append("\"/>\n");
            f.append("    <feComposite in=\"").append(a).append("\" in2=\"").append(src).append("\" operator=\"out\" result=\"").append(b).append("\"/>\n");
            f.append("    <feGaussianBlur in=\"").append(b).append("\" stdDeviation=\"").append(Svg.n(size / 2.5)).append("\" result=\"").append(c).append("\"/>\n");
            f.append("    <feOffset in=\"").append(c).append("\" dx=\"").append(Svg.n(-Math.cos(ang) * dist)).append("\" dy=\"")
             .append(Svg.n(Math.sin(ang) * dist)).append("\" result=\"").append(d).append("\"/>\n");
            top = insideBlend(f, k, d, top, src, blend, o);
        }
        String[] bv = s(p, "bevelEmboss") == null ? new String[0] : s(p, "bevelEmboss").split("&");
        boolean bevelDone = false;
        if (bv.length > 18 && bv[0].equals("1") && bv[17].equals("innerBevel")) {
            top = psInnerBevel(f, k, top, src, bv, scale);
            bevelDone = true;
            // Close but not exact (ps-bevel 3.3/255 in vector mode): hybrid keeps the cached render.
            r.approximated.add(nm + " (bevel" + (bv[16].equals("softMatte") ? "" : ", chisel drawn smooth") + ")");
        }
        boolean rest = false;
        for (String key : new String[]{"bevelEmboss", "satin", "solidFill", "gradientFill", "patternFill"}) {
            String v = s(p, key);
            if (v != null && v.startsWith("1&")) { r.unsupported.add(nm + " (" + key + ")"); rest = true; }
        }
        if (rest || !PS_EXACT) r.unsupported.add(nm);
        else r.approximated.add(nm);
        if (under.isEmpty()) return top;
        String out = "f" + (k[0]++);
        f.append("    <feMerge result=\"").append(out).append("\">");
        for (String u : under) f.append("<feMergeNode in=\"").append(u).append("\"/>");
        f.append("<feMergeNode in=\"").append(top).append("\"/></feMerge>\n");
        return out;
    }

    static final double PS_GLOW_DIV = Double.parseDouble(System.getProperty("fw.psglow", "2.2"));
    /** Photoshop effects with only drop shadow, outer glow, stroke, inner shadow and inner glow are drawn as
     *  filters even in hybrid mode (set -Dfw.psexact=false to keep the cached render). */
    static final boolean PS_EXACT = Boolean.parseBoolean(System.getProperty("fw.psexact", "true"));

    static final double PSB_BLUR = Double.parseDouble(System.getProperty("fw.psbb", "0.5"));
    static final double PSB_SCALE = Double.parseDouble(System.getProperty("fw.psbk", "0.5"));
    static final double PSB_GAIN = Double.parseDouble(System.getProperty("fw.psbg", "1"));

    /**
     * Photoshop inner bevel (smooth): the object's alpha blurred by about the bevel size is a height map,
     * lit from the style's angle and altitude; brighter-than-flat becomes the highlight (screen, colour and
     * opacity from the style) and darker becomes the shadow (multiply). Fields: 5/6 highlight/shadow opacity,
     * 7 angle, 8 altitude, 9 depth %, 10 size, 11 soften, 12-15 blends and colours, 16 technique, 17 style,
     * 18 direction (stampIn up, stampOut down).
     */
    private static String psInnerBevel(StringBuilder f, int[] k, String base, String src, String[] bv, double scale) {
        double hiOp = num(bv, 5, 75) / 100, shOp = num(bv, 6, 75) / 100, ang = num(bv, 7, 120), alt = num(bv, 8, 30);
        double depth = num(bv, 9, 100) / 100, size = Math.max(0.5, num(bv, 10, 5) / scale), soften = num(bv, 11, 0) / scale;
        boolean down = bv[18].equals("stampOut");
        String a = "f" + (k[0]++), hm = "f" + (k[0]++), lit = "f" + (k[0]++), hiA = "f" + (k[0]++), shA = "f" + (k[0]++);
        f.append("    <feColorMatrix in=\"").append(src).append("\" type=\"matrix\" values=\"0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  0 0 0 1 0\" result=\"").append(a).append("\"/>\n");
        f.append("    <feGaussianBlur in=\"").append(a).append("\" stdDeviation=\"").append(Svg.n(size * PSB_BLUR + soften / 2)).append("\" result=\"").append(hm).append("\"/>\n");
        f.append("    <feDiffuseLighting in=\"").append(hm).append("\" surfaceScale=\"").append(Svg.n((down ? -1 : 1) * size * depth * PSB_SCALE))
         .append("\" diffuseConstant=\"1\" lighting-color=\"#ffffff\" result=\"").append(lit).append("\"><feDistantLight azimuth=\"")
         .append(Svg.n(360 - ang)).append("\" elevation=\"").append(Svg.n(alt)).append("\"/></feDiffuseLighting>\n");
        double flat = Math.sin(Math.toRadians(alt));
        double hk = PSB_GAIN / Math.max(0.05, 1 - flat), sk = PSB_GAIN / Math.max(0.05, flat);
        f.append("    <feColorMatrix in=\"").append(lit).append("\" type=\"matrix\" values=\"0 0 0 0 1  0 0 0 0 1  0 0 0 0 1  ")
         .append(Svg.n(hk * hiOp)).append(" 0 0 0 ").append(Svg.n(-hk * hiOp * flat)).append("\" result=\"").append(hiA).append("\"/>\n");
        f.append("    <feColorMatrix in=\"").append(lit).append("\" type=\"matrix\" values=\"0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  ")
         .append(Svg.n(-sk * shOp)).append(" 0 0 0 ").append(Svg.n(sk * shOp * flat)).append("\" result=\"").append(shA).append("\"/>\n");
        String hc = "f" + (k[0]++), sc = "f" + (k[0]++), h1 = "f" + (k[0]++), s1 = "f" + (k[0]++);
        f.append("    <feFlood flood-color=\"").append(psColor(bv[13])).append("\" result=\"").append(hc).append("\"/>\n");
        f.append("    <feComposite in=\"").append(hc).append("\" in2=\"").append(hiA).append("\" operator=\"in\" result=\"").append(h1).append("\"/>\n");
        f.append("    <feFlood flood-color=\"").append(psColor(bv[15])).append("\" result=\"").append(sc).append("\"/>\n");
        f.append("    <feComposite in=\"").append(sc).append("\" in2=\"").append(shA).append("\" operator=\"in\" result=\"").append(s1).append("\"/>\n");
        String o1 = insideBlend(f, k, s1, base, src, psBlend(bv[14]), "f" + (k[0]++));
        return insideBlend(f, k, h1, o1, src, psBlend(bv[12]), "f" + (k[0]++));
    }

    /** Paints 'layer' (already the effect's colour and alpha) over 'base' with a Photoshop blend, kept inside 'shape'. */
    private static String insideBlend(StringBuilder f, int[] k, String layer, String base, String shape, String blend, String out) {
        String clipped = "f" + (k[0]++);
        f.append("    <feComposite in=\"").append(layer).append("\" in2=\"").append(shape).append("\" operator=\"in\" result=\"").append(clipped).append("\"/>\n");
        f.append("    <feBlend in=\"").append(clipped).append("\" in2=\"").append(base).append("\" mode=\"").append(blend).append("\" result=\"").append(out).append("\"/>\n");
        return out;
    }

    private static String psBlend(String m) {
        switch (m) {
            case "multiply": case "screen": case "overlay": case "darken": case "lighten": case "difference": case "exclusion":
            case "hue": case "saturation": case "color": case "luminosity": return m;
            case "colorDodge": return "color-dodge";
            case "colorBurn": return "color-burn";
            case "hardLight": return "hard-light";
            case "softLight": return "soft-light";
            default: return "normal";
        }
    }

    private static String dropShadow(StringBuilder f, int[] k, String cur, Map<String, Object> p, double scale) {
        Object[] col = Svg.effectColor(s(p, "ShadowColor"), 1 /* #rrggbb without alpha means fully opaque */);
        double blur = d(p, "ShadowBlur", 4) / scale;
        double[] o = offset(p, scale);
        boolean knockout = d(p, "ShadowType", 0) == 1;
        String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), e = "f" + (k[0]++), out = "f" + (k[0]++);
        f.append("    <feFlood flood-color=\"").append(col[0]).append("\" flood-opacity=\"").append(Svg.n((Double) col[1])).append("\" result=\"").append(a).append("\"/>\n");
        f.append("    <feComposite in=\"").append(a).append("\" in2=\"").append(cur).append("\" operator=\"in\" result=\"").append(b).append("\"/>\n");
        f.append("    <feGaussianBlur in=\"").append(b).append("\" stdDeviation=\"").append(Svg.n(blur / 2)).append("\" result=\"").append(c).append("\"/>\n");
        f.append("    <feOffset in=\"").append(c).append("\" dx=\"").append(Svg.n(o[0])).append("\" dy=\"").append(Svg.n(o[1])).append("\" result=\"").append(e).append("\"/>\n");
        if (knockout) {
            f.append("    <feComposite in=\"").append(e).append("\" in2=\"").append(cur).append("\" operator=\"out\" result=\"").append(out).append("\"/>\n");
        } else {
            f.append("    <feMerge result=\"").append(out).append("\"><feMergeNode in=\"").append(e).append("\"/><feMergeNode in=\"").append(cur).append("\"/></feMerge>\n");
        }
        return out;
    }

    // Inner shadows and glows follow the object's own outline, not an outer shadow or glow listed before them
    // (othello pieces, fx-overlay: a drop shadow then an inner glow drew a bright ring round the shadow).
    private static String innerShadow(StringBuilder f, int[] k, String cur, Map<String, Object> p, double scale) {
        Object[] col = Svg.effectColor(s(p, "ShadowColor"), 1 /* #rrggbb without alpha means fully opaque */);
        double blur = d(p, "ShadowBlur", 4) / scale;
        double[] o = offset(p, scale);
        String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), e = "f" + (k[0]++), g = "f" + (k[0]++), out = "f" + (k[0]++);
        f.append("    <feFlood flood-color=\"").append(col[0]).append("\" flood-opacity=\"").append(Svg.n((Double) col[1])).append("\" result=\"").append(a).append("\"/>\n");
        f.append("    <feComposite in=\"").append(a).append("\" in2=\"SourceGraphic\" operator=\"out\" result=\"").append(b).append("\"/>\n");
        f.append("    <feGaussianBlur in=\"").append(b).append("\" stdDeviation=\"").append(Svg.n(blur / 2)).append("\" result=\"").append(c).append("\"/>\n");
        f.append("    <feOffset in=\"").append(c).append("\" dx=\"").append(Svg.n(o[0])).append("\" dy=\"").append(Svg.n(o[1])).append("\" result=\"").append(e).append("\"/>\n");
        f.append("    <feComposite in=\"").append(e).append("\" in2=\"SourceGraphic\" operator=\"in\" result=\"").append(g).append("\"/>\n");
        // "atop" keeps the object's own alpha: laid over with a merge, the glow made the anti-aliased edge
        // pixels nearly opaque, a hard ring round the object (othello pieces).
        f.append("    <feComposite in=\"").append(g).append("\" in2=\"").append(cur).append("\" operator=\"atop\" result=\"").append(out).append("\"/>\n");
        return out;
    }

    private static String glow(StringBuilder f, int[] k, String cur, Map<String, Object> p, double scale) {
        Object[] col = Svg.effectColor(s(p, "OuterBevelColor"), 1);
        // The colour's own alpha (#rrggbbaa, set by scripts and the colour picker) scales the opacity too.
        double op = d(p, "BevelContrast", 75) / 100.0 * (Double) col[1];
        double width = (d(p, "GlowWidth", 4) + d(p, "GlowStartDistance", 0)) / scale;
        double soft = d(p, "MaskSoftness", 4) / scale;
        String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), e = "f" + (k[0]++), out = "f" + (k[0]++);
        f.append("    <feMorphology in=\"").append(cur).append("\" operator=\"dilate\" radius=\"").append(Svg.n(width)).append("\" result=\"").append(a).append("\"/>\n");
        f.append("    <feFlood flood-color=\"").append(col[0]).append("\" flood-opacity=\"").append(Svg.n(op)).append("\" result=\"").append(b).append("\"/>\n");
        f.append("    <feComposite in=\"").append(b).append("\" in2=\"").append(a).append("\" operator=\"in\" result=\"").append(c).append("\"/>\n");
        f.append("    <feGaussianBlur in=\"").append(c).append("\" stdDeviation=\"").append(Svg.n(soft / 2)).append("\" result=\"").append(e).append("\"/>\n");
        f.append("    <feMerge result=\"").append(out).append("\"><feMergeNode in=\"").append(e).append("\"/><feMergeNode in=\"").append(cur).append("\"/></feMerge>\n");
        return out;
    }

    /**
     * Bevel/emboss. Measured against Fireworks CS6 (flat slope, contrast 75, light 135 degrees): a
     * band BevelWidth wide along the edges with mitred corners; faces towards the light get white at
     * about 36% and faces away get black at about 47%. Built as a height map from successive erosions
     * (a stepped distance field, which gives the mitres), lit with feDiffuseLighting, and the light
     * level turned into white/black overlays. Type 0 inner bevel, 1 outer bevel (band outside, in
     * OuterBevelColor), 2 raised emboss, 3 inset emboss (object hidden unless ShowObject); ButtonState
     * 2/3 (down) swaps the lighting. Other slope profiles are drawn flat.
     */
    private static String bevel(StringBuilder f, int[] k, String cur, Map<String, Object> p, double scale, int type) {
        double w = Math.max(0.5, d(p, "BevelWidth", 10) / scale);
        double contrast = d(p, "BevelContrast", 75) / 75.0;
        double az = 360 - d(p, "LightAngle", 135);
        boolean swap = type == 3 || d(p, "ButtonState", 0) >= 2;
        boolean emboss = type == 2 || type == 3;
        boolean showObject = !emboss || isTrue(p.get("ShowObject"));
        String a = "f" + (k[0]++);
        f.append("    <feColorMatrix in=\"").append(cur).append("\" type=\"matrix\" values=\"0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  0 0 0 1 0\" result=\"").append(a).append("\"/>\n");
        int n = (int) Math.max(1, Math.min(16, Math.round(w)));
        String acc = null;
        for (int i = 0; i < n; i++) {
            double r = w * (i + (type == 1 ? 1 : 0)) / n;
            String m = "f" + (k[0]++);
            if (r <= 0) m = a;
            else f.append("    <feMorphology in=\"").append(a).append("\" operator=\"").append(type == 1 ? "dilate" : "erode").append("\" radius=\"").append(Svg.n(r)).append("\" result=\"").append(m).append("\"/>\n");
            String sum = "f" + (k[0]++);
            if (acc == null)
                f.append("    <feComposite in=\"").append(m).append("\" in2=\"").append(m).append("\" operator=\"arithmetic\" k2=\"").append(Svg.n(1.0 / n)).append("\" result=\"").append(sum).append("\"/>\n");
            else
                f.append("    <feComposite in=\"").append(acc).append("\" in2=\"").append(m).append("\" operator=\"arithmetic\" k2=\"1\" k3=\"").append(Svg.n(1.0 / n)).append("\" result=\"").append(sum).append("\"/>\n");
            acc = sum;
        }
        // acc alpha = n * height (0..n); soften the steps a little
        String hm = "f" + (k[0]++), lit = "f" + (k[0]++), hiA = "f" + (k[0]++), shA = "f" + (k[0]++);
        f.append("    <feGaussianBlur in=\"").append(acc).append("\" stdDeviation=\"").append(Svg.n(Math.max(0.5, 1.0 * w / n))).append("\" result=\"").append(hm).append("\"/>\n");
        // the summed alpha saturates at 1, so heights come from the per-step sum through surfaceScale
        f.append("    <feDiffuseLighting in=\"").append(hm).append("\" surfaceScale=\"").append(Svg.n(w)).append("\" diffuseConstant=\"1\" lighting-color=\"#ffffff\" result=\"").append(lit).append("\">")
                .append("<feDistantLight azimuth=\"").append(Svg.n(az)).append("\" elevation=\"45\"/></feDiffuseLighting>\n");
        double fl = Math.sin(Math.toRadians(45));
        // calibrated on the CS6 test: lit faces +36% white, faces away 47% black at contrast 75
        double hk = 6.5 * contrast, sk = 0.665 * contrast;
        f.append("    <feColorMatrix in=\"").append(lit).append("\" type=\"matrix\" values=\"0 0 0 0 1  0 0 0 0 1  0 0 0 0 1  ")
                .append(Svg.n(swap ? -sk : hk)).append(" 0 0 0 ").append(Svg.n(swap ? sk * fl : -hk * fl)).append("\" result=\"").append(hiA).append("\"/>\n");
        f.append("    <feColorMatrix in=\"").append(lit).append("\" type=\"matrix\" values=\"0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  ")
                .append(Svg.n(swap ? hk : -sk)).append(" 0 0 0 ").append(Svg.n(swap ? -hk * fl : sk * fl)).append("\" result=\"").append(shA).append("\"/>\n");
        String clip = a, ring = null;
        if (type == 1) {
            String dl = "f" + (k[0]++), rg = "f" + (k[0]++), rc = "f" + (k[0]++), rcol = "f" + (k[0]++);
            f.append("    <feMorphology in=\"").append(a).append("\" operator=\"dilate\" radius=\"").append(Svg.n(w)).append("\" result=\"").append(dl).append("\"/>\n");
            f.append("    <feComposite in=\"").append(dl).append("\" in2=\"").append(a).append("\" operator=\"out\" result=\"").append(rg).append("\"/>\n");
            Object[] oc = Svg.effectColor(s(p, "OuterBevelColor"), 1);
            f.append("    <feFlood flood-color=\"").append(oc[0]).append("\" flood-opacity=\"").append(Svg.n((Double) oc[1])).append("\" result=\"").append(rc).append("\"/>\n");
            f.append("    <feComposite in=\"").append(rc).append("\" in2=\"").append(rg).append("\" operator=\"in\" result=\"").append(rcol).append("\"/>\n");
            clip = rg; ring = rcol;
        }
        String hi = "f" + (k[0]++), sh = "f" + (k[0]++), out = "f" + (k[0]++);
        f.append("    <feComposite in=\"").append(hiA).append("\" in2=\"").append(clip).append("\" operator=\"in\" result=\"").append(hi).append("\"/>\n");
        f.append("    <feComposite in=\"").append(shA).append("\" in2=\"").append(clip).append("\" operator=\"in\" result=\"").append(sh).append("\"/>\n");
        // Button states: 1 over (HitBlendColor on the face), 2 down (DownBlendColor), 3 over while down.
        int btn = (int) d(p, "ButtonState", 0);
        String face = null;
        if (btn > 0 && type != 1) {
            Object[] bc = Svg.effectColor(s(p, btn == 2 ? "DownBlendColor" : "HitBlendColor"), 0.25);
            String fc = "f" + (k[0]++); face = "f" + (k[0]++);
            f.append("    <feFlood flood-color=\"").append(bc[0]).append("\" flood-opacity=\"").append(Svg.n((Double) bc[1])).append("\" result=\"").append(fc).append("\"/>\n");
            f.append("    <feComposite in=\"").append(fc).append("\" in2=\"").append(a).append("\" operator=\"in\" result=\"").append(face).append("\"/>\n");
        }
        f.append("    <feMerge result=\"").append(out).append("\">");
        if (ring != null) f.append("<feMergeNode in=\"").append(ring).append("\"/>");
        if (showObject) f.append("<feMergeNode in=\"").append(cur).append("\"/>");
        if (face != null) f.append("<feMergeNode in=\"").append(face).append("\"/>");
        f.append("<feMergeNode in=\"").append(sh).append("\"/><feMergeNode in=\"").append(hi).append("\"/></feMerge>\n");
        return out;
    }

    private static String innerGlow(StringBuilder f, int[] k, String cur, Map<String, Object> p, double scale) {
        Object[] col = Svg.effectColor(s(p, "OuterBevelColor"), 1);
        // The colour's own alpha (#rrggbbaa, set by scripts and the colour picker) scales the opacity too.
        double op = d(p, "BevelContrast", 75) / 100.0 * (Double) col[1];
        double width = d(p, "GlowWidth", 4) / scale;
        double soft = d(p, "MaskSoftness", 4) / scale;
        String a = "f" + (k[0]++), b = "f" + (k[0]++), c = "f" + (k[0]++), e = "f" + (k[0]++), g = "f" + (k[0]++), h = "f" + (k[0]++), m = "f" + (k[0]++), out = "f" + (k[0]++);
        // The ring is built from an opaque flood and coloured at the end: JSVG's feMorphology
        // treats a part-transparent input as nearly opaque (a 15% glow came out at 85%).
        f.append("    <feFlood flood-color=\"#000000\" result=\"").append(a).append("\"/>\n");
        f.append("    <feComposite in=\"").append(a).append("\" in2=\"SourceGraphic\" operator=\"out\" result=\"").append(b).append("\"/>\n");
        f.append("    <feMorphology in=\"").append(b).append("\" operator=\"dilate\" radius=\"").append(Svg.n(width)).append("\" result=\"").append(c).append("\"/>\n");
        f.append("    <feGaussianBlur in=\"").append(c).append("\" stdDeviation=\"").append(Svg.n(soft / 2)).append("\" result=\"").append(e).append("\"/>\n");
        f.append("    <feComposite in=\"").append(e).append("\" in2=\"SourceGraphic\" operator=\"in\" result=\"").append(m).append("\"/>\n");
        f.append("    <feFlood flood-color=\"").append(col[0]).append("\" flood-opacity=\"").append(Svg.n(op)).append("\" result=\"").append(h).append("\"/>\n");
        f.append("    <feComposite in=\"").append(h).append("\" in2=\"").append(m).append("\" operator=\"in\" result=\"").append(g).append("\"/>\n");
        // "atop" keeps the object's own alpha: laid over with a merge, the glow made the anti-aliased edge
        // pixels nearly opaque, a hard ring round the object (othello pieces).
        f.append("    <feComposite in=\"").append(g).append("\" in2=\"").append(cur).append("\" operator=\"atop\" result=\"").append(out).append("\"/>\n");
        return out;
    }

    /** Contrast scales around this level (measured on CS6: 147-150 of 255). */
    public static final double CONTRAST_PIVOT = 148.0 / 255;

    public static double contrastSlope(double c) { return c >= 0 ? 1 + c / 50.0 : 1 + c / 100.0; }

    private static String hueSat(StringBuilder f, int[] k, String cur, Map<String, Object> p) {
        double h = d(p, "hue_amount", 0), s = d(p, "saturation_amount", 0), l = d(p, "lightness_amount", 0);
        if (h != 0) {
            String o = "f" + (k[0]++);
            f.append("    <feColorMatrix in=\"").append(cur).append("\" type=\"hueRotate\" values=\"").append(Svg.n(h)).append("\" result=\"").append(o).append("\"/>\n");
            cur = o;
        }
        if (s != 0) {
            String o = "f" + (k[0]++);
            f.append("    <feColorMatrix in=\"").append(cur).append("\" type=\"saturate\" values=\"").append(Svg.n(Math.max(0, 1 + s / 100.0))).append("\" result=\"").append(o).append("\"/>\n");
            cur = o;
        }
        if (l != 0) {
            double slope = l < 0 ? 1 + l / 100.0 : 1 - l / 100.0;
            double icpt = l < 0 ? 0 : l / 100.0;
            cur = transfer(f, k, cur, "type=\"linear\" slope=\"" + Svg.n(slope) + "\" intercept=\"" + Svg.n(icpt) + "\"", null);
        }
        return cur;
    }

    private static String convolve(StringBuilder f, int[] k, String cur, int order, String kernel) {
        String o = "f" + (k[0]++);
        f.append("    <feConvolveMatrix in=\"").append(cur).append("\" order=\"").append(order).append("\" kernelMatrix=\"").append(kernel)
         .append("\" preserveAlpha=\"true\" result=\"").append(o).append("\"/>\n");
        return o;
    }

    private static String blur(StringBuilder f, int[] k, String cur, double sd) {
        String o = "f" + (k[0]++);
        f.append("    <feGaussianBlur in=\"").append(cur).append("\" stdDeviation=\"").append(Svg.n(sd)).append("\" result=\"").append(o).append("\"/>\n");
        return o;
    }

    /** feComponentTransfer with the same function on R, G and B (or per channel when perChannel != null). */
    private static String transfer(StringBuilder f, int[] k, String cur, String fn, String[] perChannel) {
        String o = "f" + (k[0]++);
        f.append("    <feComponentTransfer in=\"").append(cur).append("\" result=\"").append(o).append("\">");
        String[] ch = {"R", "G", "B"};
        for (int i = 0; i < 3; i++) {
            String x = perChannel != null ? perChannel[i] : fn;
            f.append("<feFunc").append(ch[i]).append(' ').append(x).append("/>");
        }
        f.append("</feComponentTransfer>\n");
        return o;
    }

    private static String levels(Map<String, Object> p) {
        for (String ch : new String[]{"rgb", "red", "green", "blue"}) {
            if (d(p, "source_low_" + ch, 0) != 0 || d(p, "source_high_" + ch, 255) != 255
                    || d(p, "dest_low_" + ch, 0) != 0 || d(p, "dest_high_" + ch, 255) != 255 || d(p, "gamma_" + ch, 1) != 1)
                return "x";
        }
        return "";
    }

    static double levelValue(Map<String, Object> p, String ch, double v) {
        double sl = d(p, "source_low_" + ch, 0) / 255, sh = d(p, "source_high_" + ch, 255) / 255;
        double dl = d(p, "dest_low_" + ch, 0) / 255, dh = d(p, "dest_high_" + ch, 255) / 255, g = d(p, "gamma_" + ch, 1);
        double x = sh > sl ? Math.min(1, Math.max(0, (v - sl) / (sh - sl))) : v;
        x = Math.pow(x, 1 / (g <= 0 ? 1 : g));
        return dl + x * (dh - dl);
    }

    private static String levelTable(Map<String, Object> p, String ch) {
        StringBuilder t = new StringBuilder("type=\"table\" tableValues=\"");
        for (int i = 0; i <= 32; i++) {
            if (i > 0) t.append(' ');
            t.append(Svg.n(levelValue(p, ch, i / 32.0)));
        }
        return t.append('"').toString();
    }

    private static String levelsApply(StringBuilder f, int[] k, String cur, Map<String, Object> p) {
        cur = transfer(f, k, cur, levelTable(p, "rgb"), null);
        return transfer(f, k, cur, null, new String[]{levelTable(p, "red"), levelTable(p, "green"), levelTable(p, "blue")});
    }

    /** 33 table values for a curve, an empty array for an identity curve, or null when there is no curve. */
    @SuppressWarnings("unchecked")
    static double[] curveValues0(Map<String, Object> p, String key) {
        Object o = p.get(key);
        if (!(o instanceof List)) return null;
        List<double[]> pts = new ArrayList<>();
        collectPoints((List<FwNode>) o, pts);
        if (pts.size() < 2) return null;
        pts.sort((a, b) -> Double.compare(a[0], b[0]));
        boolean identity = true;
        for (double[] q : pts) if (q[0] != q[1]) identity = false;
        if (identity) return new double[0];
        // Fireworks draws the curve as a natural cubic spline through the points (measured, adjust-filters).
        int n = pts.size();
        double[] xs = new double[n], ys = new double[n], m = new double[n];
        for (int i = 0; i < n; i++) { xs[i] = pts.get(i)[0]; ys[i] = pts.get(i)[1]; }
        if (n > 2) {
            double[] a = new double[n], b = new double[n], c = new double[n], r = new double[n];
            for (int i = 1; i < n - 1; i++) {
                double h0 = Math.max(1e-6, xs[i] - xs[i - 1]), h1 = Math.max(1e-6, xs[i + 1] - xs[i]);
                a[i] = h0; b[i] = 2 * (h0 + h1); c[i] = h1;
                r[i] = 6 * ((ys[i + 1] - ys[i]) / h1 - (ys[i] - ys[i - 1]) / h0);
            }
            for (int i = 2; i < n - 1; i++) { double w = a[i] / b[i - 1]; b[i] -= w * c[i - 1]; r[i] -= w * r[i - 1]; }
            for (int i = n - 2; i >= 1; i--) m[i] = (r[i] - (i + 1 < n - 1 ? c[i] * m[i + 1] : 0)) / b[i];
        }
        double[] t = new double[65];
        for (int i = 0; i < t.length; i++) {
            double x = i / (t.length - 1.0) * 255, y;
            if (x <= xs[0]) y = ys[0];
            else if (x >= xs[n - 1]) y = ys[n - 1];
            else {
                int j = 0;
                while (j + 2 < n && x > xs[j + 1]) j++;
                double h = Math.max(1e-6, xs[j + 1] - xs[j]), A = (xs[j + 1] - x) / h, B = (x - xs[j]) / h;
                y = A * ys[j] + B * ys[j + 1] + ((A * A * A - A) * m[j] + (B * B * B - B) * m[j + 1]) * h * h / 6;
            }
            t[i] = Math.min(1, Math.max(0, y / 255));
        }
        return t;
    }

    /** GPT points, directly in the list or inside a GPL point list. */
    private static void collectPoints(List<FwNode> nodes, List<double[]> pts) {
        for (FwNode n : nodes) {
            if (n.tag.equals("GPT")) pts.add(new double[]{n.num("XLC", 0), n.num("YLC", 0)});
            else if (n.tag.equals("GPL") && n.children != null) collectPoints(n.children, pts);
        }
    }

    /** A non-identity curve's points (0..255, sorted by x), else null. */
    @SuppressWarnings("unchecked")
    public static List<double[]> curvePoints(Map<String, Object> p, String key) {
        Object o = p.get(key);
        if (!(o instanceof List)) return null;
        List<double[]> pts = new ArrayList<>();
        collectPoints((List<FwNode>) o, pts);
        if (pts.size() < 2) return null;
        pts.sort((a, b) -> Double.compare(a[0], b[0]));
        for (double[] q : pts) if (q[0] != q[1]) return pts;
        return null;
    }

    /** Table values for a non-identity curve, else null. */
    static double[] curveValues(Map<String, Object> p, String key) {
        double[] t = curveValues0(p, key);
        return t == null || t.length == 0 ? null : t;
    }

    private static String curveTable(Map<String, Object> p, String key) {
        double[] v = curveValues0(p, key);
        if (v == null) return null;
        if (v.length == 0) return "";
        StringBuilder t = new StringBuilder("type=\"table\" tableValues=\"");
        for (int i = 0; i < v.length; i++) { if (i > 0) t.append(' '); t.append(Svg.n(v[i])); }
        return t.append('"').toString();
    }

    private static String curves(StringBuilder f, int[] k, String cur, Map<String, Object> p) {
        String rgb = curveTable(p, "rgb_points");
        String r = curveTable(p, "red_points"), g = curveTable(p, "green_points"), b = curveTable(p, "blue_points");
        boolean any = false;
        if (rgb != null && !rgb.isEmpty()) { cur = transfer(f, k, cur, rgb, null); any = true; }
        if ((r != null && !r.isEmpty()) || (g != null && !g.isEmpty()) || (b != null && !b.isEmpty())) {
            String id = "type=\"identity\"";
            cur = transfer(f, k, cur, null, new String[]{r == null || r.isEmpty() ? id : r, g == null || g.isEmpty() ? id : g, b == null || b.isEmpty() ? id : b});
            any = true;
        }
        return any ? cur : null;
    }
}
