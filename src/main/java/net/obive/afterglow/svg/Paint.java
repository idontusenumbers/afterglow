package net.obive.afterglow.svg;

import net.obive.afterglow.fireworks.Bitmaps;
import net.obive.afterglow.fireworks.FwNode;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** Fill and stroke translation (solid colours, gradients, brushes). */
public final class Paint {
    String paint = "none";
    /** Same coverage as {@link #paint} but white, for use in luminance masks. */
    String maskPaint = "none";
    double opacity = 1;
    String issue;          // set when the fill/stroke cannot be reproduced exactly

    private Paint() {}

    static Paint none() { return new Paint(); }

    static Paint of(String paint, double opacity) {
        Paint p = new Paint();
        p.paint = paint;
        p.maskPaint = "#ffffff";
        p.opacity = opacity;
        return p;
    }

    /** Fill of a PTH or TXT. {@code elem} carries the gradient handles PSX/PSY, PEX/PEY, PFX/PFY. */
    static Paint fill(FwNode pat, FwNode elem, StringBuilder defs, String id) {
        Paint p = new Paint();
        if (pat == null) return p;
        FwNode fpl = pat.get("FPL");
        if (fpl == null) return p;
        String cat = fpl.str("CAT");
        long fcl = pat.hex("FCL", 0xff000000L);
        if (cat == null) cat = "fc_Solid";
        FwNode fgl = fpl.get("FGL");
        switch (cat) {
            case "fc_Solid":
                p.maskPaint = "#ffffff";
                p.paint = Svg.rgb(fcl);
                p.opacity = Svg.alpha(fcl);
                return p;
            case "fc_WebDither":
                p.maskPaint = "#ffffff";
                p.paint = Svg.rgb(fcl);
                p.opacity = Svg.alpha(fcl);
                p.issue = "web-dither fill shown as a solid colour";
                return p;
            case "fc_Pattern":
                p.maskPaint = "#ffffff";
                p.paint = Svg.rgb(fcl);
                p.opacity = Svg.alpha(fcl);
                p.issue = "pattern fill '" + fpl.str("INM") + "' not converted";
                return p;
            default:
        }
        if (fgl == null) {
            p.maskPaint = "#ffffff";
            p.paint = Svg.rgb(fcl);
            p.issue = "unknown fill type " + cat;
            return p;
        }
        // Fireworks evaluates a gradient at each pixel's corner (x, y), SVG at its centre (x + 0.5, y + 0.5):
        // shifting the handles by half a pixel lines them up (measured on CS6 ripple and pinch fills).
        double sx = elem.num("PSX", 0) + 0.5, sy = elem.num("PSY", 0) + 0.5;
        double ex = elem.num("PEX", sx - 0.5 + 1) + 0.5, ey = elem.num("PEY", sy - 0.5) + 0.5;
        double fx = elem.num("PFX", sx - 0.5) + 0.5, fy = elem.num("PFY", sy - 0.5 + 1) + 0.5;
        // A linear gradient whose handles meet (start dragged onto the end): Fireworks fills with the first stop's
        // colour, SVG with the last (grad-span "lin-starts-outside").
        if (cat.equals("fc_Linear") && Math.hypot(ex - sx, ey - sy) < 1e-6) {
            java.util.List<double[]> sl = stopList(fgl);
            if (!sl.isEmpty()) {
                long c0 = (long) sl.get(0)[1];
                p.maskPaint = "#ffffff";
                p.paint = Svg.rgb(c0);
                p.opacity = Svg.alpha(c0);
                return p;
            }
        }
        String stops = stops(fgl);
        String whiteStops = stops.replaceAll("stop-color=\"#[0-9a-f]{6}\"", "stop-color=\"#ffffff\"");
        switch (cat) {
            case "fc_Linear":
                for (int twin = 0; twin < 2; twin++)
                    defs.append("  <linearGradient id=\"").append(id).append(twin == 1 ? "-mask" : "").append("\" gradientUnits=\"userSpaceOnUse\" x1=\"").append(Svg.n(sx))
                            .append("\" y1=\"").append(Svg.n(sy)).append("\" x2=\"").append(Svg.n(ex)).append("\" y2=\"").append(Svg.n(ey)).append("\">\n")
                            .append(twin == 1 ? whiteStops : stops).append("  </linearGradient>\n");
                break;
            case "fc_Bars":
                // Bars: colour by distance from S along S->E, mirrored on both sides (measured on CS6).
                for (int twin = 0; twin < 2; twin++)
                    defs.append("  <linearGradient id=\"").append(id).append(twin == 1 ? "-mask" : "").append("\" gradientUnits=\"userSpaceOnUse\" spreadMethod=\"reflect\" x1=\"").append(Svg.n(sx))
                            .append("\" y1=\"").append(Svg.n(sy)).append("\" x2=\"").append(Svg.n(ex)).append("\" y2=\"").append(Svg.n(ey)).append("\">\n")
                            .append(twin == 1 ? whiteStops : stops).append("  </linearGradient>\n");
                break;
            case "fc_ContourGrad":
                // Contour follows the object's outline; for a rectangle with default handles that is the
                // rectangle gradient (measured on CS6). Other shapes and moved handles differ.
                p.issue = "Contour gradient approximated as a rectangle gradient";
                // fall through
            case "fc_Rectangular": {
                // Rectangle: t = max(|u|, |v|) in the S->E, S->F frame (measured on CS6). In a pattern in that frame:
                // two half-planes ramp |u| outwards, then the top and bottom triangles ramp |v| over them (their
                // diagonal edges fall where |u| = |v|, so no seams show). Tiles must not repeat inside the object,
                // so the tile reaches about 600 px from S, and at least 3 handle lengths. The frame is drawn at
                // 100 units per handle length: JSVG (app preview, PDF) loses gradient stops over 1-unit spans.
                double ax = ex - sx, ay = ey - sy, bx = fx - sx, by = fy - sy;
                if (Math.abs(ax * by - ay * bx) < 1e-9) { bx = -ay; by = ax; }
                double len = Math.max(1e-6, Math.min(Math.hypot(ax, ay), Math.hypot(bx, by)));
                double kk = 100 * Math.max(3, Math.min(200, Math.ceil(600 / len)));
                String k = Svg.n(kk), m = Svg.n(-kk), w = Svg.n(2 * kk), ov = Svg.n(kk + 1);
                String[][] parts = {
                        {"rect x=\"-1\" y=\"" + m + "\" width=\"" + ov + "\" height=\"" + w + "\"", "100", "0"},
                        {"rect x=\"" + m + "\" y=\"" + m + "\" width=\"" + ov + "\" height=\"" + w + "\"", "-100", "0"},
                        {"polygon points=\"0,0 " + m + "," + k + " " + k + "," + k + "\"", "0", "100"},
                        {"polygon points=\"0,0 " + m + "," + m + " " + k + "," + m + "\"", "0", "-100"}};
                for (int twin = 0; twin < 2; twin++) {
                    String tid = id + (twin == 1 ? "-mask" : "");
                    StringBuilder body = new StringBuilder();
                    for (int q = 0; q < 4; q++) {
                        defs.append("  <linearGradient id=\"").append(tid).append("-r").append(q).append("\" gradientUnits=\"userSpaceOnUse\" x1=\"0\" y1=\"0\" x2=\"")
                                .append(parts[q][1]).append("\" y2=\"").append(parts[q][2]).append("\">\n").append(twin == 1 ? whiteStops : stops).append("  </linearGradient>\n");
                        body.append("      <").append(parts[q][0]).append(" fill=\"url(#").append(tid).append("-r").append(q).append(")\"/>\n");
                    }
                    // Pattern content starts at the tile's corner, so shift it by k to centre the frame on S
                    // (a viewBox would do the same, but JSVG ignores it).
                    defs.append("  <pattern id=\"").append(tid).append("\" patternUnits=\"userSpaceOnUse\" x=\"").append(m).append("\" y=\"").append(m)
                            .append("\" width=\"").append(w).append("\" height=\"").append(w)
                            .append("\" patternTransform=\"matrix(")
                            .append(Svg.n(ax / 100)).append(' ').append(Svg.n(ay / 100)).append(' ').append(Svg.n(bx / 100)).append(' ').append(Svg.n(by / 100)).append(' ')
                            .append(Svg.n(sx)).append(' ').append(Svg.n(sy)).append(")\">\n    <g transform=\"translate(").append(k).append(' ').append(k).append(")\">\n")
                            .append(body).append("    </g>\n  </pattern>\n");
                }
                break;
            }
            case "fc_Conical": {
                // Cone: t = |angle between S->P and S->E| / 180 degrees, the same on both sides of S->E
                // (measured on CS6; F plays no part). Drawn as 1-degree wedges of solid colour.
                double r = 400, a0 = Math.atan2(ey - sy, ex - sx);
                for (int twin = 0; twin < 2; twin++) {
                    StringBuilder body = new StringBuilder();
                    for (int i = 0; i < 360; i++) {
                        double t = Math.abs((i + 0.5) - 180) / 180.0; // wedge i spans i-180 .. i-179 degrees from E
                        double from = a0 + Math.toRadians(i - 181.5), to = a0 + Math.toRadians(i - 177.5); // overlapping, so anti-aliased edges show a neighbour, not the background
                        int argb = argbAt(fgl, t);
                        body.append("      <polygon points=\"").append(Svg.n(sx)).append(',').append(Svg.n(sy)).append(' ')
                            .append(Svg.n(sx + 1.5 * r * Math.cos(from))).append(',').append(Svg.n(sy + 1.5 * r * Math.sin(from))).append(' ')
                            .append(Svg.n(sx + 1.5 * r * Math.cos(to))).append(',').append(Svg.n(sy + 1.5 * r * Math.sin(to)))
                            .append("\" fill=\"").append(twin == 1 ? "#ffffff" : Svg.rgb(argb & 0xffffffL)).append('"');
                        double al = ((argb >>> 24) & 0xff) / 255.0;
                        if (al < 0.999) body.append(" fill-opacity=\"").append(Svg.n(al)).append('"');
                        body.append("/>\n");
                    }
                    String tid = id + (twin == 1 ? "-mask" : "");
                    defs.append("  <pattern id=\"").append(tid).append("\" patternUnits=\"userSpaceOnUse\" x=\"").append(Svg.n(sx - r)).append("\" y=\"").append(Svg.n(sy - r))
                        .append("\" width=\"").append(Svg.n(2 * r)).append("\" height=\"").append(Svg.n(2 * r)).append("\">\n    <g transform=\"translate(")
                        .append(Svg.n(r - sx)).append(' ').append(Svg.n(r - sy)).append(")\">\n").append(body).append("    </g>\n  </pattern>\n");
                }
                break;
            }
            case "fc_Pinch": {
                // Pinch (starburst): t = |u * v| in the S->E, S->F frame, reflected past 1 (measured on CS6).
                // No SVG gradient has that shape, so the frame is filled with an image of it.
                double ax = ex - sx, ay = ey - sy, bx = fx - sx, by = fy - sy;
                if (Math.abs(ax * by - ay * bx) < 1e-9) { bx = -ay; by = ax; }
                double len = Math.max(1, Math.min(Math.hypot(ax, ay), Math.hypot(bx, by)));
                double k = 3;
                int n = (int) Math.max(64, Math.min(1024, Math.ceil(2 * k * len)));
                for (int twin = 0; twin < 2; twin++) {
                    java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(n, n, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                    for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
                        double u = -k + 2 * k * (x + 0.5) / n, v = -k + 2 * k * (y + 0.5) / n;
                        double t = Math.abs(u * v) % 2;
                        if (t > 1) t = 2 - t;
                        int c = argbAt(fgl, t);
                        bi.setRGB(x, y, twin == 1 ? (c & 0xff000000) | 0xffffff : c);
                    }
                    String tid = id + (twin == 1 ? "-mask" : "");
                    defs.append("  <pattern id=\"").append(tid).append("\" patternUnits=\"userSpaceOnUse\" x=\"").append(Svg.n(-k)).append("\" y=\"").append(Svg.n(-k))
                        .append("\" width=\"").append(Svg.n(2 * k)).append("\" height=\"").append(Svg.n(2 * k)).append("\" patternTransform=\"matrix(")
                        .append(Svg.n(ax)).append(' ').append(Svg.n(ay)).append(' ').append(Svg.n(bx)).append(' ').append(Svg.n(by)).append(' ')
                        .append(Svg.n(sx)).append(' ').append(Svg.n(sy)).append(")\">\n    <image width=\"").append(Svg.n(2 * k)).append("\" height=\"").append(Svg.n(2 * k))
                        .append("\" preserveAspectRatio=\"none\" xlink:href=\"").append(Bitmaps.dataUri(bi)).append("\"/>\n  </pattern>\n");
                }
                p.issue = "Pinch gradient drawn as an image fill";
                break;
            }
            case "fc_Radial":
            case "fc_Circular":
            case "fc_Elliptical":
            default: {
                // ellipse with centre S and axis vectors (E-S) and (F-S), via a gradientTransform on the unit circle
                double ax = ex - sx, ay = ey - sy, bx = fx - sx, by = fy - sy;
                if (cat.equals("fc_Radial") || cat.equals("fc_Circular")) {
                    double r = Math.hypot(ax, ay);
                    bx = -ay; by = ax; // perpendicular, same length
                    if (r == 0) { ax = 1; by = 1; }
                }
                if (Math.abs(ax * by - ay * bx) < 1e-9) { bx = -ay; by = ax; } // F on the S->E line
                if (Math.abs(ax * by - ay * bx) < 1e-9) { ax = 1; ay = 0; bx = 0; by = 1; }
                // Ripple: the elliptical gradient, reflected past its edge (measured on CS6)
                String spread = cat.equals("fc_Ripple") ? " spreadMethod=\"reflect\"" : "";
                for (int twin = 0; twin < 2; twin++)
                defs.append("  <radialGradient id=\"").append(id).append(twin == 1 ? "-mask" : "").append("\" gradientUnits=\"userSpaceOnUse\"").append(spread).append(" cx=\"0\" cy=\"0\" r=\"1\" gradientTransform=\"matrix(")
                        .append(Svg.n(ax)).append(' ').append(Svg.n(ay)).append(' ').append(Svg.n(bx)).append(' ').append(Svg.n(by)).append(' ')
                        .append(Svg.n(sx)).append(' ').append(Svg.n(sy)).append(")\">\n").append(twin == 1 ? whiteStops : stops).append("  </radialGradient>\n");
                if (!cat.equals("fc_Radial") && !cat.equals("fc_Circular") && !cat.equals("fc_Elliptical") && !cat.equals("fc_Ripple"))
                    p.issue = cat.substring(3) + " gradient approximated as radial";
            }
        }
        p.paint = "url(#" + id + ")";
        p.maskPaint = "url(#" + id + "-mask)";
        return p;
    }

    /** Merges the colour ramp (FG0, or FGV) and the opacity ramp (FG1) into SVG stops. */
    static String stops(FwNode fgl) {
        FwNode fgy = fgl.get("FGY");
        FwNode colors = fgy != null && fgy.get("FG0") != null ? fgy.get("FG0") : fgl.get("FGV");
        FwNode alphas = fgy != null ? fgy.get("FG1") : null;
        List<double[]> c = ramp(colors), a = ramp(alphas);
        if (c.isEmpty()) c.add(new double[]{0, 0xff000000L});
        TreeSet<Double> pos = new TreeSet<>();
        for (double[] x : c) pos.add(x[0]);
        for (double[] x : a) pos.add(x[0]);
        StringBuilder b = new StringBuilder();
        for (double t : pos) {
            long col = colorAt(c, t);
            double al = a.isEmpty() ? 1 : alphaAt(a, t);
            b.append("    <stop offset=\"").append(Svg.n(Math.max(0, Math.min(1, t)))).append("\" stop-color=\"").append(Svg.rgb(col)).append('"');
            if (al < 0.999) b.append(" stop-opacity=\"").append(Svg.n(al)).append('"');
            b.append("/>\n");
        }
        return b.toString();
    }

    /** Gradient stops as {position 0-1, ARGB}: the colour and opacity ramps merged. */
    public static List<double[]> stopList(FwNode fgl) {
        FwNode fgy = fgl.get("FGY");
        FwNode colors = fgy != null && fgy.get("FG0") != null ? fgy.get("FG0") : fgl.get("FGV");
        FwNode alphas = fgy != null ? fgy.get("FG1") : null;
        List<double[]> c = ramp(colors), a = ramp(alphas);
        if (c.isEmpty()) c.add(new double[]{0, 0xff000000L});
        TreeSet<Double> pos = new TreeSet<>();
        for (double[] x : c) pos.add(x[0]);
        for (double[] x : a) pos.add(x[0]);
        List<double[]> r = new ArrayList<>();
        for (double t : pos) {
            double al = a.isEmpty() ? 1 : alphaAt(a, t);
            r.add(new double[]{Math.max(0, Math.min(1, t)), (double) ((((long) Math.round(al * 255)) << 24) | (colorAt(c, t) & 0xffffffL))});
        }
        return r;
    }

    /** Colour and opacity of the gradient at t, as ARGB. */
    public static int argbAt(FwNode fgl, double t) {
        FwNode fgy = fgl.get("FGY");
        FwNode colors = fgy != null && fgy.get("FG0") != null ? fgy.get("FG0") : fgl.get("FGV");
        FwNode alphas = fgy != null ? fgy.get("FG1") : null;
        List<double[]> c = ramp(colors), a = ramp(alphas);
        if (c.isEmpty()) c.add(new double[]{0, 0xff000000L});
        long col = colorAt(c, t);
        double al = a.isEmpty() ? 1 : alphaAt(a, t);
        return (int) (((long) Math.round(al * 255) << 24) | (col & 0xffffffL));
    }

    private static List<double[]> ramp(FwNode n) {
        List<double[]> r = new ArrayList<>();
        if (n == null) return r;
        for (FwNode i : n.all("FGI")) r.add(new double[]{i.num("FGP", 0), (double) i.hex("FGC", 0xff000000L)});
        r.sort((x, y) -> Double.compare(x[0], y[0]));
        return r;
    }

    private static long colorAt(List<double[]> c, double t) {
        if (t <= c.get(0)[0]) return (long) c.get(0)[1];
        for (int i = 0; i + 1 < c.size(); i++) {
            double[] a = c.get(i), b = c.get(i + 1);
            if (t <= b[0]) {
                double u = b[0] == a[0] ? 0 : (t - a[0]) / (b[0] - a[0]);
                long ca = (long) a[1], cb = (long) b[1];
                long r = 0;
                for (int s = 0; s < 24; s += 8) {
                    double va = (ca >> s) & 0xff, vb = (cb >> s) & 0xff;
                    r |= ((long) Math.round(va + (vb - va) * u)) << s;
                }
                return r;
            }
        }
        return (long) c.get(c.size() - 1)[1];
    }

    private static double alphaAt(List<double[]> a, double t) {
        double lo = (((long) a.get(0)[1]) >>> 24) & 0xff;
        if (t <= a.get(0)[0]) return lo / 255;
        for (int i = 0; i + 1 < a.size(); i++) {
            double[] x = a.get(i), y = a.get(i + 1);
            if (t <= y[0]) {
                double u = y[0] == x[0] ? 0 : (t - x[0]) / (y[0] - x[0]);
                double va = (((long) x[1]) >>> 24) & 0xff, vb = (((long) y[1]) >>> 24) & 0xff;
                return (va + (vb - va) * u) / 255;
            }
        }
        return ((((long) a.get(a.size() - 1)[1]) >>> 24) & 0xff) / 255;
    }

    /** Stroke description. */
    public static final class Stroke {
        public String color = "none";
        public double opacity = 1, width = 0;
        public int placement = 1;   // BRP: 0 inside, 1 centre, 2 outside
        public String dash;
        public String issue;
        public boolean square;   // BSH 0: square tip
        boolean aliased;  // BIA 0 on a 1-pixel tip: hard pixels
        // Sensitivity (per mille / 1000): pressure and speed effect on size and on opacity/blackness.
        double pSize, sSize, pOpac, sOpac;
        // Tip shape (Edit Stroke > Shape): roundness BAS per mille (height / width), angle BAN degrees,
        // edge softness BSE per mille.
        public double aspect = 1, angle = 0, softness = 0;
        /** The brush (BPL) and its category, for the natural-media renderer. */
        FwNode bpl;
        String category = "";
        /** Stroke colour as ARGB. */
        long argb = 0xff000000L;

        public boolean sensitive() { return pSize + sSize + pOpac + sOpac > 0; }

        /** Size factor at a sampled point (measured on CS6: linear in 1-pressure and in speed, clamped). */
        double sizeAt(double prs, double vel) { return clamp(1 - pSize * (1 - prs) - sSize * vel); }
        double opacAt(double prs, double vel) { return clamp(1 - pOpac * (1 - prs) - sOpac * vel); }
        private static double clamp(double v) { return Math.max(0, Math.min(1, v)); }
    }

    public static Stroke stroke(FwNode pat, FwNode elem) {
        Stroke s = new Stroke();
        if (pat == null) return s;
        FwNode bpl = pat.get("BPL");
        if (bpl == null) return s;
        long bcl = pat.hex("BCL", 0xff000000L);
        s.color = Svg.rgb(bcl);
        s.argb = bcl;
        s.bpl = bpl;
        s.opacity = Svg.alpha(bcl);
        s.width = bpl.hex("BDI", 1);
        s.placement = (int) elem.hex("BRP", 1);
        String cat = bpl.str("CAT");
        if (cat == null) cat = "";
        s.category = cat;
        // Dashes: NDI = number of dash pairs (DO1/DF1 .. DO3/DF3), for any brush. Measured on CS6: each pair
        // advances on + off + diameter, and a dash shows on + diameter - 2 pixels. With round caps (which
        // add the diameter) that is an SVG dash of on - 2 and a gap of off + diameter + 2.
        s.square = bpl.hex("BSH", 1) == 0 || "bc_Pencil".equals(bpl.str("CAT"));   // BSH 0 = square tip (Hard Line, Highlighter); the pencil stamps square pixels
        s.aliased = !bpl.bool("BIA", true) && s.width <= 1;
        // Ink amount (BCN, per mille) thins the colour, as on the Highlighter felt tip (CS6 test file).
        double ink = bpl.hex("BCN", 1000) / 1000.0;
        if (ink > 0 && ink < 1) s.opacity *= ink;
        s.aspect = Math.max(0.01, bpl.hex("BAS", 1000) / 1000.0);
        s.angle = bpl.hex("BAN", 0);
        s.softness = bpl.hex("BSE", 0) / 1000.0;
        s.pSize = bpl.hex("SPZ", 0) / 1000.0;
        s.sSize = bpl.hex("SSZ", 0) / 1000.0;
        // Opacity and blackness both fade the ink; take the stronger of the two.
        s.pOpac = Math.max(bpl.hex("SPO", 0), bpl.hex("SPB", 0)) / 1000.0;
        s.sOpac = Math.max(bpl.hex("SSO", 0), bpl.hex("SSB", 0)) / 1000.0;
        int dashes = (int) bpl.hex("NDI", cat.equals("bc_Dashed") ? 1 : 0);
        if (dashes > 0) {
            StringBuilder d = new StringBuilder();
            for (int i = 1; i <= Math.min(3, dashes); i++) {
                double on = bpl.hex("DO" + i, i == 1 ? 8 : 1), off = bpl.hex("DF" + i, 2);
                double dash = Math.max(0, on - 2);
                d.append(Svg.n(dash)).append(' ').append(Svg.n(on + off + s.width - dash)).append(' ');
            }
            s.dash = d.toString().trim();
        }
        switch (cat) {
            case "bc_Pencil":
                if (bpl.hex("BTB", 0) > 0) s.issue = "brush '" + bpl.str("INM") + "' (" + cat + ") approximated";
                break;
            case "bc_Basic":
                break;
            case "bc_Dashed": {
                // With no dashes the tip is stamped every 2 x BSP per mille of the diameter (measured on CS6,
                // contour-dotted: the Dotted preset, BSP 2500, puts a dot every 5 diameters at 2, 4 and 8 px).
                if (dashes <= 0) {
                    double gap = 2 * bpl.hex("BSP", 1000) / 1000.0 * s.width;
                    if (gap > 0.5) { s.dash = "0 " + Svg.n(gap); s.issue = "dotted stroke approximated"; }
                }
                break;
            }
            default:
                s.issue = "brush '" + bpl.str("INM") + "' (" + cat + ") approximated";
        }
        return s;
    }
}
