package net.obive.afterglow.svg;

import net.obive.afterglow.fireworks.Bitmaps;
import net.obive.afterglow.fireworks.FireworksPng;
import net.obive.afterglow.fireworks.FwNode;
import net.obive.afterglow.sketch.SketchWriter;

import javax.imageio.ImageIO;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.font.FontRenderContext;
import java.awt.font.LineMetrics;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Converts one Fireworks page (a node holding WID/HIT/LYL) into an SVG document. */
public final class SvgConverter {

    public enum Mode {
        /** Vector output; objects whose look SVG cannot reproduce use Fireworks' cached render instead. */
        HYBRID,
        /** Vector output only; unsupported effects are left out. */
        VECTOR,
        /** Every object uses Fireworks' cached render (layered bitmaps, highest fidelity). */
        RASTER
    }

    public static final class Options {
        public Mode mode = Mode.HYBRID;
        /** Extra or replacement blend-mode mappings (Fireworks code to CSS mix-blend-mode). */
        public final Map<Integer, String> blend = new HashMap<>();
        public int frame = 0;
        public boolean previewLayer = false;
        /** Keep every frame and play them with SVG (SMIL) animation, using the document's frame delays. */
        public boolean animate = false;
        /** Write rect, circle, ellipse, polygon, polyline and line elements when a path is exactly one of those. */
        public boolean nativeShapes = true;
    }

    /**
     * Fireworks blend-mode codes (BLD) as observed in files. Unknown codes fall back to normal and are
     * reported. Codes were matched by comparing renders with the flattened preview; see README.
     */
    public static final Map<Integer, String> BLEND = new HashMap<>();
    static {
        // Codes from a CS6 test document with one object per blend mode (set by script).
        BLEND.put(0, "normal");
        BLEND.put(2, "multiply");
        BLEND.put(3, "difference");
        BLEND.put(4, "overlay");
        BLEND.put(5, "screen");
        BLEND.put(9, "darken");
        BLEND.put(10, "lighten");
        BLEND.put(11, "hue");
        BLEND.put(12, "saturation");
        BLEND.put(13, "color");
        BLEND.put(14, "luminosity");
        BLEND.put(32, "exclusion");
        BLEND.put(33, "hard-light");
        BLEND.put(36, "color-dodge");
        BLEND.put(37, "color-burn");  // CS6 test file
        BLEND.put(34, "soft-light");  // CS6 test file
        BLEND.put(18, "plus-lighter"); // Linear Dodge: backdrop + source, clipped (measured on CS6)
        BLEND.put(46, "plus-lighter"); // Additive: same as Linear Dodge (blend-all, CS6)
        // 42 is Reflect in CS6 (b*b/(1-s), blend-all), which CSS cannot do. Overlay is close, and in the
        // real files that use it overlay matches better than showing the flattened image (objects above).
        BLEND.put(42, "overlay");
        // No CSS equivalent: 17 invert, 25 erase, 29 tint, 38 inverse colour dodge, 39 inverse colour
        // burn. 30 "average" is drawn as normal at half opacity, which is what averaging does.
    }

    private final FireworksPng fw;
    private final Bitmaps bitmaps;
    private final Options opt;
    private final Map<String, FwNode> symbols;
    private final Set<String> symbolsEmitted = new HashSet<>();
    private final Map<String, String> textureCache = new HashMap<>();
    /** Local-to-canvas transform (SVG a b c d e f) of the symbol definition being written; textures are anchored to the canvas. */
    private double[] canvasM = {1, 0, 0, 1, 0, 0};
    private final Map<String, Boolean> texturedSymbols = new HashMap<>();
    private NaturalBrush natural;
    private StringBuilder defs;
    private int ids;
    public final List<String> report = new ArrayList<>();
    public final Map<String, Integer> stats = new LinkedHashMap<>();
    /** Fonts used by text objects that are not installed on this machine. */
    public final java.util.TreeSet<String> missingFonts = new java.util.TreeSet<>();
    /** Every font family the text uses (installed or not). */
    public final java.util.TreeSet<String> fontsUsed = new java.util.TreeSet<>();

    /** True when a font family of that name is installed on this machine. */
    public static boolean isFontInstalled(String family) {
        return family != null && families().contains(family.toLowerCase(Locale.ROOT));
    }

    public SvgConverter(FireworksPng fw, FwNode docRoot, Options opt) {
        this.fw = fw;
        this.bitmaps = new Bitmaps(fw);
        this.opt = opt;
        this.symbols = new HashMap<>();
        FwNode msl = docRoot == null ? null : docRoot.get("MSL");
        if (msl != null) for (FwNode mst : msl.all("MST")) symbols.put(mst.str("MSN"), mst);
    }

    private String nid(String prefix) { return prefix + (++ids); }

    private void count(String k) { stats.merge(k, 1, Integer::sum); }

    /** How an object's feature came out in the SVG. */
    public enum Kind { APPROXIMATED, BITMAP, DROPPED, INFO }

    /** Structured form of one report line, for the desktop window. */
    public static final class Issue {
        public final String path, feature, result;
        public final Kind kind;
        Issue(String path, String feature, Kind kind, String result) {
            this.path = path; this.feature = feature; this.kind = kind; this.result = result;
        }
    }

    public final List<Issue> issues = new ArrayList<>();
    /** Object path -> CSS blend mode, for objects that use a blend mode the SVG keeps. */
    public final Map<String, String> blended = new LinkedHashMap<>();
    /** Object path -> names of the live effects drawn as an SVG filter. */
    public final Map<String, List<String>> filtered = new LinkedHashMap<>();
    private List<String> lastEffects = new ArrayList<>();
    /** Objects whose colour adjustments the Affinity export writes as native adjustment layers. */
    public final java.util.Set<String> affinityAdjusted = new java.util.HashSet<>();
    /** Objects whose colour adjustments the Sketch export applies to their colours (SketchWriter.sketchRecolored). */
    public final java.util.Set<String> sketchRecolored = new java.util.HashSet<>();

    /**
     * Ems of extra space per letter for one unit of RKN (tracking). Measured in Fireworks CS6 (tracking.png):
     * RKN 0.1, 0.5, 1 and 10 at 20 px add 0.2, 1, 2 and 20 px per letter. The Properties panel shows RKN x 100 as "%".
     */
    public static final double RKN_EM = 0.1;

    /** The result of the "N animation frames" note when the SVG plays every frame. */
    public static final String ANIMATED = "animated";

    private void note(String path, String msg) { note(path, msg, Kind.INFO, msg, msg); }

    private void note(String path, String msg, Kind kind, String feature, String result) {
        report.add(path + ": " + msg);
        issues.add(new Issue(path, feature, kind, result));
    }

    // ------------------------------------------------------------------ document

    public String convert(FwNode page, String title) {
        defs = new StringBuilder();
        natural = new NaturalBrush(defs, this::nid, bitmaps);
        whiteDefined = false;
        flatDefined = false;
        blendFilters.clear();
        StringBuilder body = new StringBuilder();
        double w = page.num("WID", fw.width), h = page.num("HIT", fw.height);
        double ox = page.num("XLC", 0), oy = page.num("YLC", 0);
        flatX = ox; flatY = oy;
        long bg = page.hex("BGC", 0);

        if (opt.previewLayer) {
            try {
                BufferedImage flat = ImageIO.read(new ByteArrayInputStream(fw.pngBytes));
                body.append("  <g id=\"fw-flattened-preview\" inkscape:groupmode=\"layer\" inkscape:label=\"Fireworks flattened preview\" style=\"display:none\">\n")
                        .append("    <image x=\"0\" y=\"0\" width=\"").append(flat.getWidth()).append("\" height=\"").append(flat.getHeight())
                        .append("\" xlink:href=\"").append(Bitmaps.dataUri(flat)).append("\"/>\n  </g>\n");
            } catch (IOException e) {
                note("document", "could not read flattened preview");
            }
        }
        if (((bg >>> 24) & 0xff) != 0) {
            body.append("  <rect id=\"canvas\" x=\"").append(Svg.n(ox)).append("\" y=\"").append(Svg.n(oy)).append("\" width=\"").append(Svg.n(w))
                    .append("\" height=\"").append(Svg.n(h)).append("\" fill=\"").append(Svg.rgb(bg)).append('"');
            if (Svg.alpha(bg) < 1) body.append(" fill-opacity=\"").append(Svg.n(Svg.alpha(bg))).append('"');
            body.append("/>\n");
        }
        readFrames(page);
        FwNode lyl = page.get("LYL");
        if (lyl != null) layers(lyl, body, "  ", true);
        String resolved = resolvePending(body.toString());
        body.setLength(0);
        body.append(resolved);

        StringBuilder out = new StringBuilder();
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        out.append("<!-- Converted from a Fireworks PNG by Afterglow. Layers are Inkscape-compatible groups. -->\n");
        out.append("<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\"")
                .append(" xmlns:inkscape=\"http://www.inkscape.org/namespaces/inkscape\"")
                .append(" width=\"").append(Svg.n(w)).append("\" height=\"").append(Svg.n(h)).append("\" viewBox=\"")
                .append(Svg.n(ox)).append(' ').append(Svg.n(oy)).append(' ').append(Svg.n(w)).append(' ').append(Svg.n(h)).append("\">\n");
        if (title != null) out.append("  <title>").append(Svg.esc(title)).append("</title>\n");
        out.append("  <defs>\n").append(defs).append("  </defs>\n");
        out.append(body);
        out.append("</svg>\n");
        return out.toString();
    }

    /**
     * An SVG of one object on its own, without its own opacity and blend mode (Illustrator applies those from the
     * art style on top): the art Illustrator shows for a live effect until the object is edited. viewBox x y w h
     * is in page coordinates. No flattened-page fallbacks (the page around the object must not show).
     */
    public String solo(FwNode page, FwNode e, double x, double y, double w, double h) {
        defs = new StringBuilder();
        natural = new NaturalBrush(defs, this::nid, bitmaps);
        whiteDefined = false;
        flatDefined = false;
        blendFilters.clear();
        flatIsThisPage = false;
        flatX = page.num("XLC", 0); flatY = page.num("YLC", 0);
        readFrames(page);
        List<FwNode> kids = new ArrayList<>();
        for (FwNode c : e.children) if (!c.tag.equals("OPA") && !c.tag.equals("BLD") && !c.tag.equals("VIS")) kids.add(c);
        StringBuilder body = new StringBuilder();
        element(new FwNode(e.tag, e.type, e.value, kids), body, "  ", "");
        String resolved = resolvePending(body.toString());
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\""
            + " xmlns:inkscape=\"http://www.inkscape.org/namespaces/inkscape\" width=\"" + Svg.n(w) + "\" height=\"" + Svg.n(h)
            + "\" viewBox=\"" + Svg.n(x) + " " + Svg.n(y) + " " + Svg.n(w) + " " + Svg.n(h) + "\">\n  <defs>\n" + defs + "  </defs>\n"
            + resolved + "</svg>\n";
    }

    // ------------------------------------------------------------------ layers

    /** Pages by PID (for master page references) and shared layers by UID; set by Conversion. */
    public Map<String, FwNode> pagesById = new HashMap<>(), sharedLayers = new HashMap<>();
    private final java.util.Set<String> masterStack = new java.util.HashSet<>();

    private void layers(FwNode lyl, StringBuilder out, String ind, boolean topLevel) {
        List<FwNode> lays = new ArrayList<>();
        for (FwNode n : lyl.children) {
            if (n.tag.equals("LAY")) lays.add(n);
            else if (n.tag.equals("LSA")) {
                // Layer shared between pages: the content lives once, in an LSE of the document's LSM.
                FwNode lse = sharedLayers.get(n.str("UID"));
                FwNode lay = lse == null ? null : lse.get("LAY");
                if (lay != null) lays.add(lay);
                else note("document", "shared layer " + n.str("UID") + " not found", Kind.DROPPED, "Shared layer", "dropped");
            } else if (n.tag.equals("MPL")) lays.add(n);
        }
        // The Web Layer (slices / hotspots) always sits on top in Fireworks.
        List<FwNode> web = new ArrayList<>();
        for (FwNode l : lays) if (l.bool("URL", false)) web.add(l);
        lays.removeAll(web);
        lays.addAll(web);
        for (FwNode lay : lays) {
            if (lay.tag.equals("MPL")) masterLayer(lay, out, ind);
            else layer(lay, out, ind, topLevel);
        }
    }

    /** "Master Page Layer": the master page's layers (minus its Web Layer) drawn at this point of the page. */
    private void masterLayer(FwNode mpl, StringBuilder out, String ind) {
        String pid = mpl.str("PID");
        FwNode master = pagesById.get(pid);
        if (master == null || master.get("LYL") == null || !masterStack.add(pid)) return;
        FwNode vif = mpl.get("VIF");
        boolean visible = vif == null || vif.bool("VIS", true);
        String name = mpl.str("LNM");
        out.append(ind).append("<g id=\"").append(nid("layer-")).append("\" inkscape:groupmode=\"layer\" inkscape:label=\"")
                .append(Svg.esc(name == null ? "Master Page Layer" : name)).append('"');
        if (!visible) out.append(" style=\"display:none\"");
        out.append(">\n");
        List<FwNode> keep = new ArrayList<>();
        for (FwNode n : master.get("LYL").children) {
            if (n.tag.equals("LAY") && n.bool("URL", false)) continue;
            keep.add(n);
        }
        layers(new FwNode("LYL", 'v', null, keep), out, ind + "  ", false);
        out.append(ind).append("</g>\n");
        masterStack.remove(pid);
    }

    private void layer(FwNode lay, StringBuilder out, String ind, boolean topLevel) {
        String name = lay.str("LNM");
        if (name == null) name = "Layer";
        boolean web = lay.bool("URL", false);
        FwNode vif = lay.get("VIF");
        boolean visible = vif == null || vif.bool("VIS", true);
        if (web) visible = false;
        count("layers");
        out.append(ind).append("<g id=\"").append(nid("layer-")).append("\" inkscape:groupmode=\"layer\" inkscape:label=\"").append(Svg.esc(name)).append('"');
        if (!visible) out.append(" style=\"display:none\"");
        out.append(">\n");
        FwNode sub = lay.get("LYL");
        if (sub != null) layers(sub, out, ind + "  ", false);
        FwNode cll = lay.get("CLL");
        if (cll != null) {
            List<FwNode> cels = cll.all("CEL");
            if (opt.animate && cels.size() > 1 && topLevel && frameDelays != null) {
                note(name, cels.size() + " frames; animated", Kind.INFO, cels.size() + " animation frames", ANIMATED);
                animatedFrames(cels, vif, out, ind + "  ", name);
            } else if (!cels.isEmpty()) {
                int f = Math.min(opt.frame, cels.size() - 1);
                if (cels.size() > 1 && topLevel && opt.frame == 0) note(name, cels.size() + " frames; converted frame " + (f + 1), Kind.INFO, cels.size() + " animation frames", "frame " + (f + 1) + " only");
                elements(cels.get(f).get("ELM"), out, ind + "  ", name);
                // Animation symbol instances placed in earlier frames are still playing in this one.
                for (int i = 0; i < f; i++) {
                    FwNode elm = cels.get(i).get("ELM");
                    if (elm == null) continue;
                    List<FwNode> kids = new ArrayList<>(elm.children);
                    java.util.Collections.reverse(kids);
                    for (FwNode e : kids)
                        if ("ALS".equals(e.tag) && e.num("ANN", 0) > f - i) {
                            String sid = symbolId(e);
                            if (sid != null) out.append(ind).append("  ").append(animStep(e, sid, f - i));
                        }
                }
            }
        }
        out.append(ind).append("</g>\n");
    }

    /** Frame delays in seconds and loop count (0 = forever), from the page's export settings (EXP FNL / FLP). */
    private double[] frameDelays;
    private int frameLoops;

    private void readFrames(FwNode page) {
        frameDelays = null;
        FwNode exp = page.get("EXP");
        FwNode fnl = exp == null ? null : exp.get("FNL");
        if (fnl == null) return;
        List<FwNode> fnm = fnl.all("FNM");
        if (fnm.size() < 2) return;
        frameDelays = new double[fnm.size()];
        for (int i = 0; i < fnm.size(); i++) frameDelays[i] = Math.max(0.01, fnm.get(i).hex("FND", 7) / 100.0);
        frameLoops = (int) exp.hex("FLP", 0);
    }

    /** Every frame of a layer, each shown in turn for its delay (discrete SMIL animation of display). */
    private void animatedFrames(List<FwNode> cels, FwNode vif, StringBuilder out, String ind, String name) {
        int n = cels.size();
        double total = 0;
        for (int i = 0; i < n; i++) total += i < frameDelays.length ? frameDelays[i] : 0.07;
        List<FwNode> vis = vif == null ? new ArrayList<>() : vif.all("VIS");
        double t = 0;
        String rep = frameLoops <= 0 ? "indefinite" : String.valueOf(frameLoops);
        for (int i = 0; i < n; i++) {
            double d = i < frameDelays.length ? frameDelays[i] : 0.07;
            boolean shown = i >= vis.size() || !"0".equals(vis.get(i).value);
            StringBuilder values = new StringBuilder(), times = new StringBuilder();
            if (i == 0) { values.append("inline;none"); times.append("0;").append(Svg.n(d / total)); }
            else if (i == n - 1) { values.append("none;inline"); times.append("0;").append(Svg.n(t / total)); }
            else { values.append("none;inline;none"); times.append("0;").append(Svg.n(t / total)).append(';').append(Svg.n((t + d) / total)); }
            out.append(ind).append("<g inkscape:label=\"Frame ").append(i + 1).append('"').append(i == 0 && shown ? "" : " display=\"none\"").append(">\n");
            if (shown) out.append(ind).append("  <animate attributeName=\"display\" values=\"").append(values).append("\" keyTimes=\"").append(times)
                    .append("\" dur=\"").append(Svg.n(total)).append("s\" calcMode=\"discrete\" repeatCount=\"").append(rep).append("\" fill=\"freeze\"/>\n");
            animInstancesHere = true;
            elements(cels.get(i).get("ELM"), out, ind + "  ", name + "/frame " + (i + 1));
            animInstancesHere = false;
            out.append(ind).append("</g>\n");
            t += d;
        }
        // Animation symbol instances play across the frames that follow the one they sit in.
        double[] start = new double[n + 1];
        for (int i = 0; i < n; i++) start[i + 1] = start[i] + (i < frameDelays.length ? frameDelays[i] : 0.07);
        for (int i = 0; i < n; i++) {
            FwNode elm = cels.get(i).get("ELM");
            if (elm == null) continue;
            List<FwNode> kids = new ArrayList<>(elm.children);
            java.util.Collections.reverse(kids);
            for (FwNode e : kids)
                if ("ALS".equals(e.tag) && e.num("ANN", 0) > 1) animInstance(e, i, n, start, total, rep, out, ind);
        }
        count("animated layers");
    }

    /** True while a layer's frames are being written for --animate: animation symbol instances are then
     *  written by animInstance() instead, so they can outlive their own frame. */
    private boolean animInstancesHere;

    /**
     * An animation symbol instance (ANN frames; ANX/ANY total move, ANR rotation in degrees, ASC end scale in
     * percent, AEO end opacity per mille) from frame 'first' on: one copy per step, each shown for its frame.
     * Steps are interpolated linearly; rotation and scale turn about the symbol's own origin.
     */
    private void animInstance(FwNode e, int first, int n, double[] start, double total, String rep, StringBuilder out, String ind) {
        String sid = symbolId(e);
        if (sid == null) return;
        int steps = (int) e.num("ANN", 1);
        double mx = e.num("ANX", 0), my = e.num("ANY", 0), rot = e.num("ANR", 0), sc = e.num("ASC", 100) / 100;
        double op0 = e.num("ASO", 1000) / 1000, op1 = e.num("AEO", 1000) / 1000;
        String tf = Svg.matrix(e.get("MTX"));
        for (int k = 0; k < steps && first + k < n; k++) {
            int fi = first + k;
            double t = steps > 1 ? (double) k / (steps - 1) : 0;
            double s = 1 + (sc - 1) * t, op = op0 + (op1 - op0) * t;
            double a = start[fi] / total, b = start[fi + 1] / total;
            StringBuilder values = new StringBuilder("none;inline"), times = new StringBuilder("0;").append(Svg.n(a));
            if (fi < n - 1) { values.append(";none"); times.append(';').append(Svg.n(b)); }
            if (fi == 0) { values = new StringBuilder("inline;none"); times = new StringBuilder("0;").append(Svg.n(b)); }
            out.append(ind).append("<g inkscape:label=\"").append(Svg.esc(e.str("OBN") == null ? "animation" : e.str("OBN"))).append(" step ").append(k + 1).append('"')
               .append(fi == 0 ? "" : " display=\"none\"").append(">\n");
            out.append(ind).append("  <animate attributeName=\"display\" values=\"").append(values).append("\" keyTimes=\"").append(times)
               .append("\" dur=\"").append(Svg.n(total)).append("s\" calcMode=\"discrete\" repeatCount=\"").append(rep).append("\" fill=\"freeze\"/>\n");
            out.append(ind).append("  ").append(animStep(e, sid, k));
            out.append(ind).append("</g>\n");
        }
        count("animation symbol instances");
    }

    /** Step k (from 0) of an animation symbol instance: the symbol moved, turned, scaled and faded. */
    private String animStep(FwNode e, String sid, int k) {
        int steps = (int) e.num("ANN", 1);
        double mx = e.num("ANX", 0), my = e.num("ANY", 0), rot = e.num("ANR", 0), sc = e.num("ASC", 100) / 100;
        double op0 = e.num("ASO", 1000) / 1000, op1 = e.num("AEO", 1000) / 1000;
        String tf = Svg.matrix(e.get("MTX"));
        double t = steps > 1 ? (double) k / (steps - 1) : 0;
        double s = 1 + (sc - 1) * t, op = op0 + (op1 - op0) * t;
        return "<g transform=\"translate(" + Svg.n(mx * t) + ' ' + Svg.n(my * t) + ')' + (tf != null ? " " + tf : "")
                + " rotate(" + Svg.n(rot * t) + ") scale(" + Svg.n(s) + ")\"" + (op < 0.9995 ? " opacity=\"" + Svg.n(op) + "\"" : "")
                + "><use xlink:href=\"#" + sid + "\"/></g>\n";
    }

    /** ELM lists objects top-most first; SVG paints in document order, so walk it backwards. */
    private void elements(FwNode elm, StringBuilder out, String ind, String path) {
        if (elm == null) return;
        List<FwNode> list = new ArrayList<>(elm.children);
        Collections.reverse(list);
        for (FwNode e : list) if (e.isContainer()) element(e, out, ind, path);
    }

    // ------------------------------------------------------------------ objects

    private void element(FwNode e, StringBuilder out, String ind, String parentPath) {
        // Objects drawn translucent or blended change what lies under them in Fireworks' flattened image, so the
        // flattened-image fallback (below) is only used for objects with no such object above or around them.
        // Effects count too: a shadow or glow is in the flattened image and would be drawn again over it.
        boolean vis = e.bool("VIS", true);
        boolean blended = vis && (e.hex("BLD", 0) != 0 || e.num("OPA", 1000) < 1000);
        FwNode efl = e.get("EFL");
        boolean fx = vis && efl != null && efl.get("EPS") != null;
        boolean translucent = blended || fx;
        // Above the object, only translucency and blends count: a shadow drawn again over the flattened image
        // only darkens a little, while a missing object shows. Around it (ancestors), effects count as well,
        // as a group's filter would be applied to the flattened pixels a second time.
        if (blended) translucentSeq++;
        if (translucent) translucentDepth++;
        try {
            selfBlended = blended; selfCounted = translucent;
            elementBody(e, out, ind, parentPath);
        } finally {
            if (translucent) translucentDepth--;
        }
    }

    private boolean selfBlended, selfCounted;

    private void elementBody(FwNode e, StringBuilder out, String ind, String parentPath) {
        // Read before children are converted (they set these again).
        final boolean ownBlend = selfBlended;
        final int outerTranslucent = translucentDepth - (selfCounted ? 1 : 0);
        String name = e.str("OBN");
        String path = parentPath + "/" + (name != null ? name : e.tag);
        if ((e.tag.equals("PTH") || e.tag.equals("GRP") || e.tag.equals("ALS")) && SketchWriter.affinityAdjusted(e.get("EFL"), e.tag.equals("PTH"))
                || e.tag.equals("IMG") && SketchWriter.affinityImageAdjust(e.get("EFL"))) affinityAdjusted.add(path);
        if (SketchWriter.sketchRecolored(e)) sketchRecolored.add(path);
        List<String> issues = new ArrayList<>();
        StringBuilder vec = new StringBuilder();
        String inner = ind + "  ";
        String filter = null;
        lastEffects = new ArrayList<>();

        switch (e.tag) {
            case "PTH": count("paths"); filter = pathObj(e, vec, inner, issues, path); break;
            case "TXT": count("text"); filter = textObj(e, vec, inner, issues, path); break;
            case "GRP": count("groups"); filter = groupObj(e, vec, inner, issues, path); break;
            case "IMG": count("bitmaps"); filter = bitmapObj(e, vec, inner, issues); break;
            case "ALS": count("symbol instances"); filter = symbolObj(e, vec, inner, issues, path); break;
            case "URL": count("slices/hotspots"); sliceObj(e, out, ind); return;
            case "LSL": layer(e, out, ind, false); return; // sub-layer
            default:
                issues.add("unknown object type " + e.tag);
        }

        FwNode cache = e.get("IMG");
        boolean useCache = cache != null && (opt.mode == Mode.RASTER || (opt.mode == Mode.HYBRID && !issues.isEmpty()))
                && !(e.tag.equals("GRP") && issues.isEmpty() && opt.mode == Mode.RASTER && false);
        if (cache != null && vec.length() == 0 && issues.contains("unknown object type " + e.tag)) useCache = true;

        StringBuilder attrs = new StringBuilder();
        attrs.append(" id=\"").append(nid(e.tag.toLowerCase(Locale.ROOT) + "-")).append('"');
        if (name != null) attrs.append(" inkscape:label=\"").append(Svg.esc(name)).append('"');
        List<String> style = new ArrayList<>();
        if (!e.bool("VIS", true)) style.add("display:none");
        long bld = e.hex("BLD", 0);
        if (bld != 0) {
            String m = opt.blend.containsKey((int) bld) ? opt.blend.get((int) bld) : BLEND.get((int) bld);
            if (m == null && bld == 17) {
                // Invert shows the backdrop inverted under the object's shape: difference with white.
                style.add("mix-blend-mode:difference");
                defineWhite();
                String wrapped = inner + "<g filter=\"url(#fw-white)\">\n" + indent(vec, "  ") + inner + "</g>\n";
                vec.setLength(0); vec.append(wrapped);
                useCache = false;
                blended.put(path, "difference (Invert)");
            } else if (m == null && STACKED.contains((int) bld)) {
                String wrapped = blendStack((int) bld, indent(vec, "  "), inner);
                vec.setLength(0); vec.append(wrapped);
                useCache = false;
                blended.put(path, blendName(bld) + " (built from CSS modes)");
                if (e.num("OPA", 1000) < 1000) note(path, blendName(bld) + " with opacity is approximated", Kind.APPROXIMATED, "Blend mode " + blendName(bld), "approximated");
            } else if (m == null && bld == 7) {
                if (e.num("OPA", 1000) < 1000) note(path, "Dissolve scatters pixels by opacity; drawn as a smooth opacity", Kind.APPROXIMATED, "Blend mode Dissolve", "smooth opacity");
            } else if (m == null && bld == 30) note(path, "blend mode Average drawn as normal at half opacity",
                    Kind.APPROXIMATED, "Blend mode Average", "Normal, half opacity");
            else if (m == null && opt.mode != Mode.VECTOR && flatIsThisPage && flatUri() != null) {
                // Tint, Erase, Inverse Color Dodge/Burn need the backdrop as an operand, which CSS blending
                // cannot give. This page is the one Fireworks flattened into the PNG, so show the flattened
                // result through the object's silhouette (exact unless something translucent lies above).
                String mk = nid("mask-");
                defineWhite();
                defs.append("  <mask id=\"").append(mk).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
                    .append("<g filter=\"url(#fw-white)\">\n").append(vec).append("</g></mask>\n");
                vec.setLength(0);
                vec.append(inner).append("<use xlink:href=\"#fw-flat\" mask=\"url(#").append(mk).append(")\"/>\n");
                useCache = false;
                flatBlend = true;
                note(path, blendName(bld) + " blend taken from the flattened page image (no SVG equivalent)", Kind.BITMAP,
                        "Blend mode " + blendName(bld), "flattened page image");
            }
            else if (m == null && VECTOR_APPROX.containsKey((int) bld)) {
                String a = VECTOR_APPROX.get((int) bld);
                style.add("mix-blend-mode:" + a);
                blended.put(path, a + " (approximating " + blendName(bld) + ")");
                note(path, blendName(bld) + " drawn as " + a + " (no SVG equivalent)", Kind.APPROXIMATED, "Blend mode " + blendName(bld), a);
            }
            else if (m == null) note(path, "blend mode code " + bld + " (" + blendName(bld) + ") has no SVG equivalent; drawn as normal (use --blend " + bld + "=MODE)",
                    Kind.DROPPED, "Blend mode " + blendName(bld), "drawn as Normal");
            else if (!m.equals("normal")) { style.add("mix-blend-mode:" + m); blended.put(path, m); }
        }
        if (!style.isEmpty()) attrs.append(" style=\"").append(String.join(";", style)).append('"');
        double opa = flatBlend ? 1 : e.num("OPA", 1000) / 1000.0;
        flatBlend = false;
        if (bld == 30 && !opt.blend.containsKey(30)) opa *= 0.5; // "average" blend
        if (opa < 1) attrs.append(" opacity=\"").append(Svg.n(opa)).append('"');

        if (useCache) {
            BufferedImage bi = bitmaps.build(cache);
            if (bi != null) {
                count("objects drawn from cached render");
                out.append(ind).append("<g").append(attrs).append(" data-fw-render=\"cached-bitmap\">\n");
                out.append(inner).append("<image x=\"").append(Svg.n(cache.num("XLC", 0))).append("\" y=\"").append(Svg.n(cache.num("YLC", 0)))
                        .append("\" width=\"").append(bi.getWidth()).append("\" height=\"").append(bi.getHeight()).append("\" xlink:href=\"")
                        .append(Bitmaps.dataUri(bi)).append("\"/>\n");
                if (vec.length() > 0) {
                    out.append(inner).append("<g inkscape:label=\"editable vector (hidden)\" style=\"display:none\"")
                            .append(filter != null ? " filter=\"url(#" + filter + ")\"" : "").append(">\n");
                    out.append(indent(vec, "  "));
                    out.append(inner).append("</g>\n");
                }
                out.append(ind).append("</g>\n");
                if (opt.mode == Mode.HYBRID) note(path, "used Fireworks' cached render because of: " + String.join("; ", issues),
                        Kind.BITMAP, String.join(", ", issues), "Fireworks bitmap");
                else if (!issues.isEmpty()) note(path, "drawn from cached render (raster mode)", Kind.BITMAP, String.join(", ", issues),
                        "Fireworks bitmap");
                return;
            }
        }
        boolean flatCandidate = opt.mode == Mode.HYBRID && !issues.isEmpty() && cache == null && vec.length() > 0 && flatIsThisPage
                && symbolDepth == 0 && outerTranslucent == 0 && !ownBlend && !e.tag.equals("TXT") && opt.frame == 0 && !animInstancesHere
                && !Boolean.getBoolean("fw.noflatfx") && fw.pngBytes != null;
        StringBuilder flatOut = null;
        if (flatCandidate) {
            // No render of the object was saved, but this page is the one Fireworks flattened into the PNG: show
            // the flattened image through the object's silhouette (with its approximated effects, so glows and
            // shadows are covered), and keep the approximation hidden for editing. Decided at the end of the page,
            // once it is known whether anything translucent or blended is drawn above it.
            String mk = nid("mask-");
            defineWhite();
            flatDefs.append("  <mask id=\"").append(mk).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
                .append("<g filter=\"url(#fw-white)\">").append(filter != null ? "<g filter=\"url(#" + filter + ")\">" : "").append("\n")
                .append(vec).append(filter != null ? "</g>" : "").append("</g></mask>\n");
            flatOut = new StringBuilder();
            flatOut.append(ind).append("<g").append(attrs).append(" data-fw-render=\"flattened-image\">\n");
            flatOut.append(inner).append("<use xlink:href=\"#fw-flat\" mask=\"url(#").append(mk).append(")\"/>\n");
            flatOut.append(inner).append("<g inkscape:label=\"editable vector (hidden)\" style=\"display:none\"")
                    .append(filter != null ? " filter=\"url(#" + filter + ")\"" : "").append(">\n");
            flatOut.append(indent(vec, "  "));
            flatOut.append(inner).append("</g>\n");
            flatOut.append(ind).append("</g>\n");
        }
        StringBuilder normal = new StringBuilder();
        String body = vec.toString();
        if (filter != null && e.tag.equals("IMG") && body.indexOf("<image ") == body.lastIndexOf("<image ") && body.contains("<image ")) {
            // JSVG draws no effects on a group that holds only an image (it measures the group as empty), so the
            // filter goes on the image itself: same result in browsers (the headshot border in cs6-layout-shaded-2).
            body = body.replace("<image ", "<image filter=\"url(#" + filter + ")\" ");
        } else if (filter != null) attrs.append(" filter=\"url(#").append(filter).append(")\"");
        normal.append(ind).append("<g").append(attrs).append(">\n").append(body).append(ind).append("</g>\n");
        if (flatOut != null) {
            out.append(flatMarker(new Pending(flatOut.toString(), normal.toString(), path, new ArrayList<>(issues),
                    filter != null ? new ArrayList<>(lastEffects) : null, translucentSeq)));
            return;
        }
        approximated(path, issues, filter != null ? new ArrayList<>(lastEffects) : null);
        out.append(normal);
    }

    private void approximated(String path, List<String> issues, List<String> effects) {
        for (String i : issues) {
            if (opt.mode == Mode.HYBRID) note(path, i + " (no cached render available; approximated)", Kind.APPROXIMATED, i,
                    "approximated");
            else note(path, i + " (vector mode: approximated, Fireworks' render not used)", Kind.APPROXIMATED, i, "approximated (vector mode)");
        }
        if (effects != null) filtered.put(path, effects);
    }

    /** An object that may be drawn from the flattened image, decided when the page is finished. */
    private static final class Pending {
        final String flat, normal, path; final List<String> issues, effects; final int seq;
        Pending(String flat, String normal, String path, List<String> issues, List<String> effects, int seq) {
            this.flat = flat; this.normal = normal; this.path = path; this.issues = issues; this.effects = effects; this.seq = seq;
        }
    }
    private final List<Pending> pending = new ArrayList<>();
    private final StringBuilder flatDefs = new StringBuilder();
    private int translucentSeq, translucentDepth;

    private String flatMarker(Pending p) {
        pending.add(p);
        return "\u0000FLAT" + (pending.size() - 1) + "\u0000";
    }

    /** Resolves the pending flattened-image objects in a finished page body. */
    private String resolvePending(String body) {
        if (pending.isEmpty()) return body;
        StringBuilder b = new StringBuilder();
        java.util.regex.Matcher mm = java.util.regex.Pattern.compile("\u0000FLAT(\\d+)\u0000").matcher(body);
        boolean anyFlat = false;
        while (mm.find()) {
            Pending p = pending.get(Integer.parseInt(mm.group(1)));
            boolean flat = p.seq == translucentSeq; // nothing translucent or blended drawn after it
            if (flat) {
                anyFlat = true;
                count("objects taken from the flattened image");
                note(p.path, "taken from Fireworks' flattened image because of: " + String.join("; ", p.issues) + " (no cached render saved)",
                        Kind.BITMAP, String.join(", ", p.issues), "Fireworks flattened image");
            } else approximated(p.path, p.issues, p.effects);
            mm.appendReplacement(b, java.util.regex.Matcher.quoteReplacement(flat ? p.flat : p.normal));
        }
        mm.appendTail(b);
        if (anyFlat && flatUri() != null) defs.append(flatDefs);
        pending.clear();
        flatDefs.setLength(0);
        return b.toString();
    }

    /** True when this page is the one whose composite is the PNG's own image (the current page). */
    public boolean flatIsThisPage = true;
    /** Above 0 while a symbol's definition (in its own coordinates) is being written. */
    private int symbolDepth;
    /** The canvas origin: where the flattened image's top-left pixel sits. */
    private double flatX, flatY;
    private boolean flatBlend;
    private String flatUri;

    /**
     * Fireworks' picture of the page as an {@code <image id="fw-flat">} definition, or null if it can't be read.
     * Only for the page Fireworks saved the picture of, and not in vector mode (which never uses Fireworks' pictures).
     */
    public String flatImageDef() {
        if (!flatIsThisPage || fw.pngBytes == null || opt.mode == Mode.VECTOR) return null;
        String uri = flatUri == null ? null : flatUri;
        if (uri == null) {
            try {
                BufferedImage flat = ImageIO.read(new ByteArrayInputStream(fw.pngBytes));
                if (flat == null) return null;
                uri = Bitmaps.dataUri(flat);
            } catch (IOException ex) { return null; }
        }
        return "  <image id=\"fw-flat\" x=\"" + Svg.n(flatX) + "\" y=\"" + Svg.n(flatY) + "\" width=\"" + fw.width + "\" height=\"" + fw.height
                + "\" xlink:href=\"" + uri + "\"/>\n";
    }

    private String flatUri() {
        if (flatUri == null) {
            try {
                BufferedImage flat = ImageIO.read(new ByteArrayInputStream(fw.pngBytes));
                if (flat == null) return null;
                flatUri = Bitmaps.dataUri(flat);
            } catch (IOException ex) { return null; }
        }
        if (!flatDefined) {
            defs.append("  <image id=\"fw-flat\" x=\"").append(Svg.n(flatX)).append("\" y=\"").append(Svg.n(flatY)).append("\" width=\"").append(fw.width).append("\" height=\"").append(fw.height)
                .append("\" xlink:href=\"").append(flatUri).append("\"/>\n");
            flatDefined = true;
        }
        return flatUri;
    }
    private boolean flatDefined;

    private boolean whiteDefined;
    private final java.util.Set<String> blendFilters = new java.util.HashSet<>();

    /**
     * Photoshop-style modes that CSS lacks, built from CSS modes on recoloured copies of the object. Each step
     * leaves channels it does not apply to unchanged (adding 0, dodging with 0, burning with 1...), so a
     * channel takes the right branch of the piecewise formula. Exact for opaque pixels (checked on CS6).
     * Subtracting x from the backdrop = invert it, add x with plus-lighter, invert it back.
     */
    private String blendStack(int code, String body, String inner) {
        String inv = filt("fw-invert", "-1 1 0"), up = filt("fw-t2m1", "2 -1 0"), dn = filt("fw-t2", "2 0 0"),
               down = filt("fw-tm2p1", "-2 1 0");
        defineWhite();
        String[][] steps;
        switch (code) {
            case 8:  steps = new String[][]{{"difference", "fw-white"}, {"plus-lighter", inv}, {"difference", "fw-white"}}; break;   // b+s-1
            case 20: steps = new String[][]{{"plus-lighter", up}, {"difference", "fw-white"}, {"plus-lighter", down}, {"difference", "fw-white"}}; break; // b+2s-1
            case 19: steps = new String[][]{{"color-dodge", up}, {"color-burn", dn}}; break;
            case 21: steps = new String[][]{{"lighten", up}, {"darken", dn}}; break;
            case 47: steps = new String[][]{{"difference", "fw-white"}, {"plus-lighter", inv}, {"difference", "fw-white"}}; break;   // Subtractive = b+s-1
            case 49: steps = new String[][]{{"plus-lighter", up}, {"difference", "fw-white"}, {"plus-lighter", down}, {"difference", "fw-white"}}; break; // Stamp = b+2s-1
            case 54: steps = new String[][]{{"difference", "fw-white"}, {"plus-lighter", null}, {"difference", "fw-white"}}; break;  // Subtract = b-s
            case 31: steps = new String[][]{{"difference", "fw-white"}, {"difference", null}, {"difference", "fw-white"}}; break;     // Negation = 1-|1-b-s|
            case 51: case 52: case 53: {   // Red/Green/Blue: that channel from the object, the others from the backdrop
                int ch = (int) code - 51;
                steps = new String[][]{{"darken", chan("fw-chkill" + ch, ch, false)}, {"plus-lighter", chan("fw-chkeep" + ch, ch, true)}};
                break;
            }
            default: steps = new String[][]{{"difference", "fw-white"}, {"plus-lighter", inv}, {"difference", "fw-white"},
                                            {"color-dodge", filt("fw-c254", "0 0.99608 1")}}; // hard mix: b+s-1 > 0 -> 1
        }
        StringBuilder b = new StringBuilder();
        for (String[] st : steps)
            b.append(inner).append("<g style=\"mix-blend-mode:").append(st[0]).append('"')
             .append(st[1] != null ? " filter=\"url(#" + st[1] + ")\"" : "").append(">\n")
             .append(body).append(inner).append("</g>\n");
        return b.toString();
    }

    /** Codes built exactly from several CSS-blended copies (blendStack). */
    static final java.util.Set<Integer> STACKED = new java.util.HashSet<>(Arrays.asList(8, 19, 20, 21, 22, 31, 47, 49, 51, 52, 53, 54));

    /** Vector mode only: the closest CSS mode for codes SVG cannot express (hybrid shows the flattened image). */
    static final Map<Integer, String> VECTOR_APPROX = new HashMap<>();
    static {
        VECTOR_APPROX.put(43, "color-dodge");  // Glow s*s/(1-b)
        VECTOR_APPROX.put(38, "color-dodge");  // Inverse color dodge s/(1-b)
        VECTOR_APPROX.put(39, "color-burn");   // Inverse color burn 1-(1-s)/b
        VECTOR_APPROX.put(44, "color-burn");   // Freeze 1-(1-b)^2/s
        VECTOR_APPROX.put(45, "color-burn");   // Heat 1-(1-s)^2/b
        VECTOR_APPROX.put(40, "color-dodge");  // Soft dodge
        VECTOR_APPROX.put(41, "color-burn");   // Soft burn
        VECTOR_APPROX.put(35, "soft-light");   // Fuzzy light (2s b + b^2 (1-2s))
        VECTOR_APPROX.put(48, "normal");       // Interpolation
        VECTOR_APPROX.put(50, "difference");   // XOR of the 8-bit values
    }

    /** Keeps (keep) or blanks (to white) one colour channel. */
    private String chan(String id, int ch, boolean keep) {
        if (blendFilters.add(id)) {
            StringBuilder m = new StringBuilder();
            for (int r = 0; r < 3; r++) {
                for (int c = 0; c < 5; c++) {
                    double v;
                    if (keep) v = (r == ch && c == r) ? 1 : 0;
                    else v = r == ch ? 0 : (c == 4 ? 1 : 0);
                    m.append(Svg.n(v)).append(' ');
                }
                m.append(' ');
            }
            m.append("0 0 0 1 0");
            defs.append("  <filter id=\"").append(id).append("\" color-interpolation-filters=\"sRGB\"><feColorMatrix type=\"matrix\" values=\"")
                .append(m.toString().trim()).append("\"/></filter>\n");
        }
        return id;
    }

    /** A per-channel linear transfer filter (slope, intercept), or a constant colour when the third value is 1. */
    /**
     * A bitmap mask that is a single embedded PNG, with its colours inverted in the picture itself instead of
     * through an invert filter: JSVG ignores filters inside masks (bitmap-mask came out the wrong way
     * round in the app preview and PDF), and plain pictures are safer in every viewer. Alpha is kept, as the
     * filter would. Null when the mask holds anything else.
     */
    static String invertedImage(String mask) {
        String key = "href=\"data:image/png;base64,";
        int a = mask.indexOf(key);
        if (a < 0 || mask.indexOf(key, a + 1) >= 0) return null;
        String rest = mask.replaceAll("(?s)<image[^>]*/>", "").replaceAll("</?g[^>]*>", "").trim();
        if (!rest.isEmpty()) return null;
        int b = mask.indexOf('"', a + key.length());
        try {
            BufferedImage im = ImageIO.read(new ByteArrayInputStream(java.util.Base64.getDecoder().decode(mask.substring(a + key.length(), b))));
            if (im == null) return null;
            BufferedImage out = new BufferedImage(im.getWidth(), im.getHeight(), BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < im.getHeight(); y++)
                for (int x = 0; x < im.getWidth(); x++) {
                    int c = im.getRGB(x, y);
                    out.setRGB(x, y, (c & 0xff000000) | (~c & 0xffffff));
                }
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            ImageIO.write(out, "png", bo);
            return mask.substring(0, a + key.length()) + java.util.Base64.getEncoder().encodeToString(bo.toByteArray()) + mask.substring(b);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private String filt(String id, String spec) {
        if (blendFilters.add(id)) {
            String[] v = spec.split(" ");
            String fn = v[2].equals("1") ? "type=\"linear\" slope=\"0\" intercept=\"" + v[1] + "\""
                                         : "type=\"linear\" slope=\"" + v[0] + "\" intercept=\"" + v[1] + "\"";
            defs.append("  <filter id=\"").append(id).append("\" color-interpolation-filters=\"sRGB\"><feComponentTransfer>")
                .append("<feFuncR ").append(fn).append("/><feFuncG ").append(fn).append("/><feFuncB ").append(fn).append("/>")
                .append("</feComponentTransfer></filter>\n");
        }
        return id;
    }

    private void defineWhite() {
        if (whiteDefined) return;
        defs.append("  <filter id=\"fw-white\"><feColorMatrix type=\"matrix\" values=\"0 0 0 0 1  0 0 0 0 1  0 0 0 0 1  0 0 0 1 0\"/></filter>\n");
        whiteDefined = true;
    }

    private static String blendName(long code) {
        switch ((int) code) {
            case 7: return "Dissolve";
            case 8: return "Linear Burn";
            case 17: return "Invert";
            case 19: return "Vivid Light";
            case 20: return "Linear Light";
            case 21: return "Pin Light";
            case 22: return "Hard Mix";
            case 25: return "Erase";
            case 29: return "Tint";
            case 37: return "Color Burn";
            case 34: return "Soft Light";
            case 38: return "Inverse Color Dodge";
            case 39: return "Inverse Color Burn";
            case 30: return "Average";
            case 31: return "Negation";
            case 35: return "Fuzzy Light";
            case 40: return "Soft Dodge";
            case 41: return "Soft Burn";
            case 42: return "Reflect";
            case 43: return "Glow";
            case 44: return "Freeze";
            case 45: return "Heat";
            case 46: return "Additive";
            case 47: return "Subtractive";
            case 48: return "Interpolation";
            case 49: return "Stamp";
            case 50: return "XOR";
            case 51: return "Red";
            case 52: return "Green";
            case 53: return "Blue";
            case 54: return "Subtract";
            default: return "unknown";
        }
    }

    private static String indent(CharSequence s, String add) {
        StringBuilder b = new StringBuilder();
        for (String line : s.toString().split("\n", -1)) {
            if (line.isEmpty()) continue;
            b.append(add).append(line).append('\n');
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ paths

    static String pathData(FwNode e) {
        FwNode pbl = e.get("PBL");
        if (pbl == null) return "";
        StringBuilder d = new StringBuilder();
        for (FwNode pbp : pbl.all("PBP")) {
            List<FwNode> pts = pbp.all("PBT");
            if (pts.isEmpty()) continue;
            boolean closed = pbp.bool("ISC", false);
            double[][] p = new double[pts.size()][6];
            for (int i = 0; i < pts.size(); i++) {
                FwNode t = pts.get(i);
                double x = t.num("XLC", 0), y = t.num("YLC", 0);
                p[i] = new double[]{x, y, t.num("XPC", x), t.num("YPC", y), t.num("XSC", x), t.num("YSC", y)};
            }
            d.append('M').append(Svg.n(p[0][0])).append(',').append(Svg.n(p[0][1]));
            int n = p.length;
            int segs = closed ? n : n - 1;
            for (int i = 0; i < segs; i++) {
                double[] a = p[i], b = p[(i + 1) % n];
                boolean line = a[4] == a[0] && a[5] == a[1] && b[2] == b[0] && b[3] == b[1];
                if (line) d.append(" L").append(Svg.n(b[0])).append(',').append(Svg.n(b[1]));
                else d.append(" C").append(Svg.n(a[4])).append(',').append(Svg.n(a[5])).append(' ')
                        .append(Svg.n(b[2])).append(',').append(Svg.n(b[3])).append(' ').append(Svg.n(b[0])).append(',').append(Svg.n(b[1]));
            }
            if (closed) d.append(" Z");
            d.append(' ');
        }
        return d.toString().trim();
    }

    // ------------------------------------------------------------------ native shapes

    /** Opening of a native SVG element (rect, ellipse, circle, polygon, polyline, line) that draws exactly the
     *  same outline as the path, or null when the path is not one of those shapes. */
    public static String nativeShape(FwNode e) {
        FwNode pbl = e.get("PBL");
        if (pbl == null) return null;
        List<FwNode> conts = pbl.all("PBP");
        if (conts.size() != 1) return null;
        List<FwNode> pts = conts.get(0).all("PBT");
        int n = pts.size();
        if (n < 2) return null;
        boolean closed = conts.get(0).bool("ISC", false);
        double[][] p = new double[n][6];
        for (int i = 0; i < n; i++) {
            FwNode t = pts.get(i);
            double x = t.num("XLC", 0), y = t.num("YLC", 0);
            p[i] = new double[]{x, y, t.num("XPC", x), t.num("YPC", y), t.num("XSC", x), t.num("YSC", y)};
        }
        int segs = closed ? n : n - 1;
        boolean allLines = true;
        for (int i = 0; i < segs; i++) if (!isLine(p[i], p[(i + 1) % n])) { allLines = false; break; }
        if (allLines) {
            if (!closed && n == 2)
                return "<line x1=\"" + Svg.n(p[0][0]) + "\" y1=\"" + Svg.n(p[0][1]) + "\" x2=\"" + Svg.n(p[1][0]) + "\" y2=\"" + Svg.n(p[1][1]) + "\"";
            if (closed && n == 4) {
                double[] b = anchorBounds(p);
                boolean axis = true;
                for (double[] q : p) axis &= (near(q[0], b[0]) || near(q[0], b[2])) && (near(q[1], b[1]) || near(q[1], b[3]));
                for (int i = 0; i < 4 && axis; i++) axis = near(p[i][0], p[(i + 1) % 4][0]) || near(p[i][1], p[(i + 1) % 4][1]);
                if (axis) return rect(b, 0, 0);
            }
            // Repeated points (zero-length segments) add nothing to a polygon's outline.
            List<double[]> q = new ArrayList<>();
            for (double[] a : p) if (q.isEmpty() || a[0] != q.get(q.size() - 1)[0] || a[1] != q.get(q.size() - 1)[1]) q.add(a);
            if (closed && q.size() > 1 && q.get(0)[0] == q.get(q.size() - 1)[0] && q.get(0)[1] == q.get(q.size() - 1)[1]) q.remove(q.size() - 1);
            if (q.size() < (closed ? 3 : 2)) return null;
            StringBuilder s = new StringBuilder(closed ? "<polygon points=\"" : "<polyline points=\"");
            for (int i = 0; i < q.size(); i++) s.append(i > 0 ? " " : "").append(Svg.n(q.get(i)[0])).append(',').append(Svg.n(q.get(i)[1]));
            return s.append('"').toString();
        }
        if (!closed) return null;
        double[] b = anchorBounds(p);
        double w = b[2] - b[0], h = b[3] - b[1];
        if (w <= 0 || h <= 0) return null;
        // Ellipse: four quarter arcs between the axis extremes.
        if (n == 4) {
            boolean ok = true;
            for (int i = 0; i < 4 && ok; i++) ok = quarterArc(p[i], p[(i + 1) % 4], b) != null;
            if (ok) {
                double cx = (b[0] + b[2]) / 2, cy = (b[1] + b[3]) / 2;
                boolean ext = true;
                for (double[] q : p) ext &= (near(q[0], cx) && (near(q[1], b[1]) || near(q[1], b[3]))) || (near(q[1], cy) && (near(q[0], b[0]) || near(q[0], b[2])));
                if (ext) {
                    if (near(w, h)) return "<circle cx=\"" + Svg.n(cx) + "\" cy=\"" + Svg.n(cy) + "\" r=\"" + Svg.n(w / 2) + "\"";
                    return "<ellipse cx=\"" + Svg.n(cx) + "\" cy=\"" + Svg.n(cy) + "\" rx=\"" + Svg.n(w / 2) + "\" ry=\"" + Svg.n(h / 2) + "\"";
                }
            }
        }
        // Rounded rectangle: four equal quarter arcs at the corners joined by axis-aligned lines.
        double rx = -1, ry = -1;
        int arcs = 0;
        for (int i = 0; i < n; i++) {
            double[] a = p[i], c = p[(i + 1) % n];
            if (isLine(a, c)) {
                if (!near(a[0], c[0]) && !near(a[1], c[1])) return null;
                continue;
            }
            double[] r = quarterArc(a, c, b);
            if (r == null) return null;
            if (rx < 0) { rx = r[0]; ry = r[1]; } else if (!near(rx, r[0]) || !near(ry, r[1])) return null;
            arcs++;
        }
        if (arcs != 4) return null;
        for (double[] q : p) if (!(near(q[0], b[0]) || near(q[0], b[2]) || near(q[1], b[1]) || near(q[1], b[3]))) return null;
        return rect(b, rx, ry);
    }

    private static String rect(double[] b, double rx, double ry) {
        StringBuilder s = new StringBuilder("<rect x=\"").append(Svg.n(b[0])).append("\" y=\"").append(Svg.n(b[1]))
                .append("\" width=\"").append(Svg.n(b[2] - b[0])).append("\" height=\"").append(Svg.n(b[3] - b[1])).append('"');
        if (rx > 0 || ry > 0) {
            s.append(" rx=\"").append(Svg.n(rx)).append('"');
            if (!near(rx, ry)) s.append(" ry=\"").append(Svg.n(ry)).append('"');
        }
        return s.toString();
    }

    private static boolean near(double a, double b) { return Math.abs(a - b) < 0.02; }

    private static boolean isLine(double[] a, double[] b) {
        return a[4] == a[0] && a[5] == a[1] && b[2] == b[0] && b[3] == b[1];
    }

    private static double[] anchorBounds(double[][] p) {
        double[] b = {Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
        for (double[] q : p) { b[0] = Math.min(b[0], q[0]); b[1] = Math.min(b[1], q[1]); b[2] = Math.max(b[2], q[0]); b[3] = Math.max(b[3], q[1]); }
        return b;
    }

    /** {rx, ry} when the cubic a->c is a quarter ellipse whose corner (the point the handles aim at) is a
     *  bounding-box corner or axis line, with handles at the usual 0.5523 x radius; otherwise null. */
    private static double[] quarterArc(double[] a, double[] c, double[] b) {
        double rx = Math.abs(c[0] - a[0]), ry = Math.abs(c[1] - a[1]);
        if (rx < 0.02 || ry < 0.02) return null;
        for (double[] k : new double[][]{{c[0], a[1]}, {a[0], c[1]}}) {
            double t1x = a[4] - a[0], t1y = a[5] - a[1], t2x = c[2] - c[0], t2y = c[3] - c[1];
            double c1x = k[0] - a[0], c1y = k[1] - a[1], c2x = k[0] - c[0], c2y = k[1] - c[1];
            double f1 = (t1x * c1x + t1y * c1y) / (c1x * c1x + c1y * c1y), f2 = (t2x * c2x + t2y * c2y) / (c2x * c2x + c2y * c2y);
            if (f1 < 0.548 || f1 > 0.557 || Math.abs(f1 - f2) > 0.003) continue;
            if (!near(a[4], a[0] + f1 * c1x) || !near(a[5], a[1] + f1 * c1y) || !near(c[2], c[0] + f2 * c2x) || !near(c[3], c[1] + f2 * c2y)) continue;
            return new double[]{rx, ry};
        }
        return null;
    }

    private String pathObj(FwNode e, StringBuilder out, String ind, List<String> issues, String path) {
        String d = pathData(e);
        FwNode pat = e.get("PAT");
        Paint fill = patternFill(pat, e);
        if (fill == null) fill = Paint.fill(pat, e, defs, nid("grad-"));
        if (fill.issue != null) issues.add(fill.issue);
        Paint.Stroke st = Paint.stroke(pat, e);
        if (st.issue != null) issues.add(st.issue);
        // Inside/outside placement needs an inside: open paths are stroked on centre (CS6 test lines).
        if (!d.contains("Z")) st.placement = 1;
        String rule = e.bool("EOF", true) ? " fill-rule=\"evenodd\"" : "";
        String fillAttr = " fill=\"" + fill.paint + "\"" + (fill.opacity < 1 ? " fill-opacity=\"" + Svg.n(fill.opacity) + "\"" : "") + rule
                + (hardEdges(pat) && !fill.paint.equals("none") ? " shape-rendering=\"crispEdges\"" : "");
        boolean hasStroke = st.width > 0 && !st.color.equals("none");
        String texture = texture(pat, issues);
        boolean fillOverStroke = e.bool("FOT", false);
        // Native element when the outline is a plain rect/ellipse/polygon/line (not with dashes: the dash
        // phase follows the path's start point).
        String nat = opt.nativeShapes && (!hasStroke || st.dash == null) ? nativeShape(e) : null;
        String open = nat != null ? nat : "<path d=\"" + d + "\"";
        if (nat != null && !nat.startsWith("<poly")) fillAttr = fillAttr.replace(rule, "");

        // Shaped tips and tapered strokes: an inside or outside stroke is the centred one at double width,
        // kept inside the shape (clip) or outside it (mask), like the plain strokes below.
        String varStroke = null;
        boolean tapered = false;
        if (hasStroke && (st.placement == 1 || texture == null)) {
            double w0 = st.width;
            if (st.placement != 1) st.width = w0 * 2;
            if (NaturalBrush.isNatural(st)) varStroke = natural.render(e, st, polylines(e, st), pat, ind, () -> {
                double op = st.opacity, po = st.pOpac, so = st.sOpac;
                st.opacity = 1;   // the natural renderer applies ink, flow and the mean opacity
                st.pOpac = 0; st.sOpac = 0;
                String r = tipStroke(e, st, ind + "  ");
                st.opacity = op; st.pOpac = po; st.sOpac = so;
                return r;
            });
            if (varStroke == null) varStroke = tipStroke(e, st, ind);
            if (varStroke == null) { varStroke = variableStroke(e, st, ind); tapered = varStroke != null; }
            st.width = w0;
            if (varStroke != null && st.placement == 0) {
                String cp = nid("clip-");
                defs.append("  <clipPath id=\"").append(cp).append("\"><path d=\"").append(d).append("\"").append(rule.replace("fill-rule", "clip-rule")).append("/></clipPath>\n");
                varStroke = ind + "<g clip-path=\"url(#" + cp + ")\">\n" + indent(varStroke, "  ") + ind + "</g>\n";
            } else if (varStroke != null && st.placement == 2) {
                String m = nid("mask-");
                defs.append("  <mask id=\"").append(m).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
                        .append("<rect x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\" fill=\"#fff\"/><path d=\"").append(d)
                        .append("\" fill=\"#000\"").append(rule).append("/></mask>\n");
                varStroke = ind + "<g mask=\"url(#" + m + ")\">\n" + indent(varStroke, "  ") + ind + "</g>\n";
            }
        }
        if (varStroke != null) {
            if (fillOverStroke) out.append(varStroke);
            out.append(ind).append(open).append(fillAttr).append("/>\n");
            if (!fillOverStroke) out.append(varStroke);
            if (tapered) issues.add("pressure/speed-sensitive stroke drawn as a tapered outline");
        } else if (!hasStroke && texture == null) {
            out.append(ind).append(open).append(fillAttr).append("/>\n");
        } else if (hasStroke && texture == null && st.placement == 1 && !fillOverStroke) {
            String sa = strokeAttrs(st, st.width);
            if (fillAttr.contains("shape-rendering")) sa = sa.replace(" shape-rendering=\"crispEdges\"", "");
            out.append(ind).append(open).append(fillAttr).append(sa).append("/>\n");
        } else {
            String fillPath = ind + open + fillAttr + "/>\n";
            StringBuilder strokePath = new StringBuilder();
            if (hasStroke) {
                if (st.placement == 1) {
                    strokePath.append(ind).append(open).append(" fill=\"none\"").append(strokeAttrs(st, st.width)).append("/>\n");
                } else if (st.placement == 0) {
                    String cp = nid("clip-");
                    defs.append("  <clipPath id=\"").append(cp).append("\"><path d=\"").append(d).append("\"").append(rule.replace("fill-rule", "clip-rule")).append("/></clipPath>\n");
                    strokePath.append(ind).append(open).append(" fill=\"none\"").append(strokeAttrs(st, st.width * 2))
                            .append(" clip-path=\"url(#").append(cp).append(")\"/>\n");
                } else {
                    String m = nid("mask-");
                    defs.append("  <mask id=\"").append(m).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
                            .append("<rect x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\" fill=\"#fff\"/><path d=\"").append(d)
                            .append("\" fill=\"#000\"").append(rule).append("/></mask>\n");
                    strokePath.append(ind).append(open).append(" fill=\"none\"").append(strokeAttrs(st, st.width * 2))
                            .append(" mask=\"url(#").append(m).append(")\"/>\n");
                }
            }
            if (fillOverStroke) out.append(strokePath);
            FwNode tfpl = pat == null ? null : pat.get("FPL");
            boolean seeThrough = texture != null && tfpl != null && tfpl.hex("FSM", 2) == 1;
            if (seeThrough) {
                // "Transparent" texture (FSM 1): the texture fades the fill itself, so what is behind shows through
                // (texture-fill texD cells: fill alpha x (1 - amount x (1 - g)); on white this equals the opaque mode).
                String m = nid("mask-"), dark = texture(pat, issues, true);
                defs.append("  <mask id=\"").append(m).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
                        .append("<rect x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\" fill=\"#fff\"/>")
                        .append("<rect x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\" fill=\"url(#").append(dark).append(")\"/></mask>\n");
                out.append(ind).append("<g mask=\"url(#").append(m).append(")\">\n").append(indent(fillPath, "  ")).append(ind).append("</g>\n");
            } else out.append(fillPath);
            if (texture != null && !seeThrough) {
                // Limit the texture to where the fill is opaque: luminance mask = the fill painted white.
                String m = nid("mask-");
                defs.append("  <mask id=\"").append(m).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\"><path d=\"")
                        .append(d).append("\" fill=\"").append(fill.maskPaint).append('"').append(fill.opacity < 1 ? " fill-opacity=\"" + Svg.n(fill.opacity) + "\"" : "")
                        .append(rule).append("/></mask>\n");
                out.append(ind).append("<path d=\"").append(d).append("\" fill=\"url(#").append(texture).append(")\"").append(rule)
                        .append(" mask=\"url(#").append(m).append(")\"/>\n");
            }
            if (!fillOverStroke) out.append(strokePath);
        }
        double feather = 0;
        FwNode fpl = pat == null ? null : pat.get("FPL");
        // Feather: FET 2, or a feather amount on an anti-aliased edge (CS6 scripts set FEF with FET 1 and draw it feathered).
        if (fpl != null && fpl.hex("FET", 1) != 0) feather = fpl.hex("FEF", 0);
        Effects.Result fx = Effects.build(e.get("EFL"), 1, feather, defs, nid("fx-"), pathBounds(e));
        issues.addAll(fx.unsupported);
        for (String a : fx.approximated) note(path, a + " approximated", Kind.APPROXIMATED, a, "approximated");
        lastEffects = fx.applied;
        return fx.filterId;
    }

    /** Rough bounds of an element (paths, text frames, bitmaps, groups), used to size filter regions; null if unknown. */
    public static double[] elementBounds(FwNode e) {
        switch (e.tag) {
            case "PTH": return pathBounds(e);
            case "TXT": {
                if (!e.has("LFT")) return null;
                double l = e.num("LFT", 0), t = e.num("TOP", 0);
                return new double[]{l, t, Math.max(l + 1, e.num("RIT", l)), Math.max(t + 1, e.num("BOT", t))};
            }
            case "GRP": {
                FwNode elm = e.get("ELM");
                if (elm == null) return null;
                double[] b = null;
                for (FwNode c : elm.children) {
                    if (!c.isContainer()) continue;
                    double[] cb = elementBounds(c);
                    if (cb == null) continue;
                    if (b == null) b = cb.clone();
                    else { b[0] = Math.min(b[0], cb[0]); b[1] = Math.min(b[1], cb[1]); b[2] = Math.max(b[2], cb[2]); b[3] = Math.max(b[3], cb[3]); }
                }
                return b;
            }
            default: return null;
        }
    }

    /** Bounds of a path's anchors and handles: {minX, minY, maxX, maxY}, or null when empty. */
    static double[] pathBounds(FwNode e) {
        FwNode pbl = e.get("PBL");
        if (pbl == null) return null;
        double[] b = {Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
        for (FwNode pbp : pbl.all("PBP"))
            for (FwNode t : pbp.all("PBT")) {
                double x = t.num("XLC", 0), y = t.num("YLC", 0);
                for (double[] q : new double[][]{{x, y}, {t.num("XPC", x), t.num("YPC", y)}, {t.num("XSC", x), t.num("YSC", y)}}) {
                    b[0] = Math.min(b[0], q[0]); b[1] = Math.min(b[1], q[1]);
                    b[2] = Math.max(b[2], q[0]); b[3] = Math.max(b[3], q[1]);
                }
            }
        return b[0] > b[2] ? null : b;
    }

    /** Fill edge (FPL FET): 0 hard, 1 anti-aliased, 2 feathered. */
    private static boolean hardEdges(FwNode pat) {
        FwNode fpl = pat == null ? null : pat.get("FPL");
        return fpl != null && fpl.has("FET") && fpl.hex("FET", 1) == 0;
    }

    private String hardFilter() {
        if (blendFilters.add("fw-hard"))
            defs.append("  <filter id=\"fw-hard\" x=\"-10%\" y=\"-10%\" width=\"120%\" height=\"120%\"><feComponentTransfer><feFuncA type=\"discrete\" tableValues=\"0 1\"/></feComponentTransfer></filter>\n");
        return "fw-hard";
    }

    static final boolean USE_TOA = !"false".equals(System.getProperty("fw.toa"));
    public static final double BASE_FIRST = Double.parseDouble(System.getProperty("fw.base", "0.8"));
    static final double BASE_K = Double.parseDouble(System.getProperty("fw.basek", "0"));
    /** Off by default: only text made by script in CS6 follows the glyph-top rule (see inkAscent). */
    static final boolean INK_BASE = Boolean.getBoolean("fw.inkbase");

    /**
     * Text boxes made by script in CS6 (addNewText; text-baseline, six fonts, 12-48 pt) put the top of the
     * first line's tallest glyph at the box top. Text typed in Fireworks does not: the whole corpus (MX to
     * CS6) fits baseline = top + 0.8 em better, so this is off unless fw.inkbase is set. Returns that ink
     * ascent in px for the line's runs, or 0 when a font is not installed.
     */
    private double inkAscent(List<Object[]> line, String family, double size, FwNode e) {
        double best = 0;
        for (Object[] sg : line) {
            String txt = ((String) sg[1]).replace("\t", " ");
            if (txt.trim().isEmpty()) continue;
            FwNode rn = (FwNode) sg[0];
            String rf = rn.str("FON");
            String fam = rf != null && !rf.equals(e.str("CFT")) && !rf.equals(family) ? psToFamily(rf) : family;
            if (fam == null || !isFontInstalled(fam)) return 0;
            boolean bold = rn.has("BOL") ? rn.bool("BOL", false) : e.bool("BOL", false);
            boolean it = rn.has("ITL") ? rn.bool("ITL", false) : e.bool("ITL", false);
            String ps = rf != null ? rf : e.str("CFT");
            if (psWeight(ps) != null && psWeight(ps).compareTo("600") >= 0) bold = true;
            if (psItalic(ps)) it = true;
            Font f = new Font(fam, (bold ? Font.BOLD : 0) | (it ? Font.ITALIC : 0), 100);
            double a = -f.createGlyphVector(FRC, txt).getVisualBounds().getY() / 100.0;
            best = Math.max(best, a * rn.num("PTS", size));
        }
        return best;
    }

    private String glyphsOnPath;

    private String glyphsOnPath(FwNode e, FwNode tap, List<Object[]> segs, int tam, String family, double size, Paint fill) {
        Paint.Stroke none = new Paint.Stroke();
        List<List<double[]>> pls = polylines(tap.get("PTH"), none);
        if (pls.isEmpty()) return null;
        List<double[]> pts = pls.get(0);
        double[] cum = new double[pts.size()];
        for (int i = 1; i < pts.size(); i++) cum[i] = cum[i - 1] + Math.hypot(pts.get(i)[0] - pts.get(i - 1)[0], pts.get(i)[1] - pts.get(i - 1)[1]);
        double total = cum[cum.length - 1];
        StringBuilder g = new StringBuilder();
        g.append("<g font-family=\"").append(Svg.esc(fontList(family, e.str("CFT")))).append("\" font-size=\"").append(Svg.n(size))
         .append("\" fill=\"").append(fill.paint).append('"');
        if (e.bool("BOL", false)) g.append(" font-weight=\"bold\"");
        g.append(">\n");
        double s = tap.num("CHO", 0);
        for (Object[] seg : segs) {
            FwNode run = (FwNode) seg[0];
            String txt = (String) seg[1];
            for (int c = 0; c < txt.length(); c++) {
                String ch = txt.substring(c, c + 1);
                double w = textWidth(run, e, ch);
                double mid = s + w / 2;
                if (mid > total) break;
                int i = 1;
                while (i < cum.length - 1 && cum[i] < mid) i++;
                double[] p0 = pts.get(i - 1), p1 = pts.get(i);
                double segLen = Math.max(1e-9, cum[i] - cum[i - 1]), f = (mid - cum[i - 1]) / segLen;
                double x = p0[0] + (p1[0] - p0[0]) * f, y = p0[1] + (p1[1] - p0[1]) * f;
                double tx = (p1[0] - p0[0]) / segLen, ty = (p1[1] - p0[1]) / segLen;
                String m;
                if (tam == 1) m = "matrix(1 0 0 1 " + Svg.n(x) + " " + Svg.n(y) + ")";
                // Measured on CS6: TAM 2 runs the glyph's x axis along the path and keeps y vertical; TAM 3
                // keeps x horizontal and tilts the y axis to the path normal.
                else if (tam == 2) m = "matrix(" + Svg.n(tx) + " " + Svg.n(ty) + " 0 1 " + Svg.n(x) + " " + Svg.n(y) + ")";
                else m = "matrix(1 0 " + Svg.n(-ty) + " " + Svg.n(tx) + " " + Svg.n(x) + " " + Svg.n(y) + ")";
                if (!ch.equals(" "))
                    g.append("<text text-anchor=\"middle\" transform=\"").append(m).append("\">").append(Svg.esc(ch)).append("</text>\n");
                s += w;
            }
        }
        return g.append("</g>\n").toString();
    }

    /** Polylines of the path: Fireworks' own sampled points (PCL, with pressure) or the flattened nodes. */
    private static List<List<double[]>> polylines(FwNode e, Paint.Stroke st) {
        List<List<double[]>> res = new ArrayList<>();
        FwNode pcl = e.get("PCL");
        if (pcl != null) for (FwNode ppl : pcl.all("PPL")) {
            List<double[]> pts = new ArrayList<>();
            for (FwNode t : ppl.all("PPT")) {
                double prs = t.num("PRS", 1), vel = t.num("VEL", 0);
                pts.add(new double[]{t.num("XLC", 0), t.num("YLC", 0), st.sizeAt(prs, vel), st.opacAt(prs, vel)});
            }
            if (ppl.bool("ISC", false) && !pts.isEmpty()) pts.add(pts.get(0));
            if (pts.size() >= 1) res.add(pts);
        }
        if (!res.isEmpty()) return res;
        FwNode pbl = e.get("PBL");
        if (pbl == null) return res;
        for (FwNode pbp : pbl.all("PBP")) {
            List<FwNode> nodes = pbp.all("PBT");
            if (nodes.isEmpty()) continue;
            boolean closed = pbp.bool("ISC", false);
            List<double[]> pts = new ArrayList<>();
            int n = nodes.size(), segs = closed ? n : n - 1;
            FwNode first = nodes.get(0);
            pts.add(new double[]{first.num("XLC", 0), first.num("YLC", 0), 1, 1});
            for (int i = 0; i < segs; i++) {
                FwNode a = nodes.get(i), b = nodes.get((i + 1) % n);
                double x0 = a.num("XLC", 0), y0 = a.num("YLC", 0), x3 = b.num("XLC", 0), y3 = b.num("YLC", 0);
                double x1 = a.num("XSC", x0), y1 = a.num("YSC", y0), x2 = b.num("XPC", x3), y2 = b.num("YPC", y3);
                int steps = (x1 == x0 && y1 == y0 && x2 == x3 && y2 == y3) ? 1 : 24;
                for (int k = 1; k <= steps; k++) {
                    double t = k / (double) steps, u = 1 - t;
                    pts.add(new double[]{u*u*u*x0 + 3*u*u*t*x1 + 3*u*t*t*x2 + t*t*t*x3, u*u*u*y0 + 3*u*u*t*y1 + 3*u*t*t*y2 + t*t*t*y3, 1, 1});
                }
            }
            res.add(pts);
        }
        return res;
    }

    /**
     * A brush tip that is not a plain circle (Edit Stroke > Shape: square, roundness below 100, angle,
     * edge softness) swept along the path: each segment is the convex hull of the tip at its two ends,
     * which is exactly what stamping the tip along a straight segment covers (checked on CS6).
     */
    private String tipStroke(FwNode e, Paint.Stroke st, String ind) {
        // An upright square or round tip is a plain SVG stroke (square or round caps); only oval or turned
        // tips, and soft edges wider than about a pixel, need the sweep. Real files with 1-2 px square tips
        // match better as plain strokes.
        boolean soft = st.softness * st.width > 1.5;
        // Square tips are stamped upright, so corners and curves come out boxy (CS6 placement test); thin
        // square strokes (1-2 px icons) still match better as plain strokes.
        boolean shaped = (st.aspect < 0.999 || st.square || st.angle != 0) && st.width >= 3 || soft;
        if (!shaped || st.dash != null || st.aliased) return null;
        List<List<double[]>> lines = polylines(e, st);
        if (lines.isEmpty()) return null;
        // Tip outline at unit size: width = diameter along the tip's x axis, height = width x roundness.
        // A soft edge fades inside the tip's outline: shrink by about half the blur so the 50% contour
        // stays where Fireworks puts it.
        double shrink = 1 - st.softness * (st.square ? SOFT_SHRINK_SQ : SOFT_SHRINK);
        double a = st.width / 2 * shrink, b = a * st.aspect, ang = Math.toRadians(st.angle);
        double ca = Math.cos(ang), sa = Math.sin(ang);
        List<double[]> tip = new ArrayList<>();
        if (st.square) {
            for (double[] c : new double[][]{{-1, -1}, {1, -1}, {1, 1}, {-1, 1}}) tip.add(new double[]{c[0] * a, c[1] * b});
        } else for (int i = 0; i < 48; i++) {
            double t = 2 * Math.PI * i / 48;
            tip.add(new double[]{a * Math.cos(t), b * Math.sin(t)});
        }
        // Rotate counter-clockwise on screen (y down), as Fireworks' angle field turns the tip.
        for (double[] p : tip) { double x = p[0] * ca + p[1] * sa * ANG_SIGN, y = -p[0] * sa * ANG_SIGN + p[1] * ca; p[0] = x; p[1] = y; }
        StringBuilder d = new StringBuilder();
        boolean fades = false;
        for (List<double[]> pts : lines) {
            if (pts.size() == 1) pts.add(pts.get(0));
            for (int i = 0; i + 1 < pts.size(); i++) {
                double[] p = pts.get(i), q = pts.get(i + 1);
                if (p[3] < 0.98 || q[3] < 0.98) fades = true;
                List<double[]> cloud = new ArrayList<>();
                for (double[] t : tip) {
                    cloud.add(new double[]{p[0] + t[0] * p[2], p[1] + t[1] * p[2]});
                    cloud.add(new double[]{q[0] + t[0] * q[2], q[1] + t[1] * q[2]});
                }
                List<double[]> h = hull(cloud);
                for (int k = 0; k < h.size(); k++) d.append(k == 0 ? "M" : "L").append(Svg.n(h.get(k)[0])).append(',').append(Svg.n(h.get(k)[1])).append(' ');
                d.append("Z ");
            }
        }
        StringBuilder out = new StringBuilder(ind).append("<g");
        if (st.opacity < 1) out.append(" opacity=\"").append(Svg.n(st.opacity)).append('"');
        if (soft) {
            String f = nid("soft-");
            // Edge softness: blur of about softness x radius (CS6 test file).
            defs.append("  <filter id=\"").append(f).append("\" x=\"-50%\" y=\"-50%\" width=\"200%\" height=\"200%\"><feGaussianBlur stdDeviation=\"")
                .append(Svg.n(st.softness * st.width * SOFT_K)).append("\"/></filter>\n");
            out.append(" filter=\"url(#").append(f).append(")\"");
        }
        out.append(">\n").append(ind).append("  <path d=\"").append(d.toString().trim()).append("\" fill=\"").append(st.color).append("\" fill-rule=\"nonzero\"/>\n")
           .append(ind).append("</g>\n");
        if (fades) return null;   // let the tapered renderer handle opacity changes
        return out.toString();
    }

    static double ANG_SIGN = Double.parseDouble(System.getProperty("fw.angsign", "-1"));
    static double TXT_OUT = Double.parseDouble(System.getProperty("fw.txtout", "2"));
    static double SOFT_SHRINK = Double.parseDouble(System.getProperty("fw.softsh", "0.35"));
    /** Square tips (BSH 0) lose much less width to softness (soft-strokes, CS6). */
    static double SOFT_SHRINK_SQ = Double.parseDouble(System.getProperty("fw.softsq", "0.15"));
    static double SOFT_K = Double.parseDouble(System.getProperty("fw.softk", "0.1"));

    private static List<double[]> hull(List<double[]> pts) {
        pts.sort((u, v) -> u[0] != v[0] ? Double.compare(u[0], v[0]) : Double.compare(u[1], v[1]));
        int n = pts.size(), k = 0;
        double[][] h = new double[2 * n][];
        for (int i = 0; i < n; i++) {
            while (k >= 2 && cross(h[k - 2], h[k - 1], pts.get(i)) <= 0) k--;
            h[k++] = pts.get(i);
        }
        for (int i = n - 2, t = k + 1; i >= 0; i--) {
            while (k >= t && cross(h[k - 2], h[k - 1], pts.get(i)) <= 0) k--;
            h[k++] = pts.get(i);
        }
        List<double[]> r = new ArrayList<>();
        for (int i = 0; i < k - 1; i++) r.add(h[i]);
        return r;
    }

    private static double cross(double[] o, double[] a, double[] b) {
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
    }

    /**
     * A brush with pressure or speed sensitivity varies along the path. Fireworks keeps the sampled
     * points in PCL/PPL/PPT (XLC, YLC, PRS 0-1, VEL 0-1). Draw them as a filled outline whose width follows
     * the size factor, masked by quads whose grey follows the opacity factor. Returns null when the
     * stroke does not actually vary.
     */
    private String variableStroke(FwNode e, Paint.Stroke st, String ind) {
        if (!st.sensitive() || st.dash != null) return null;
        FwNode pcl = e.get("PCL");
        if (pcl == null) return null;
        StringBuilder outline = new StringBuilder(), quads = new StringBuilder();
        boolean varies = false;
        for (FwNode ppl : pcl.all("PPL")) {
            List<double[]> pts = new ArrayList<>();
            for (FwNode t : ppl.all("PPT")) {
                double x = t.num("XLC", 0), y = t.num("YLC", 0);
                if (!pts.isEmpty()) {
                    double[] q = pts.get(pts.size() - 1);
                    if (Math.hypot(x - q[0], y - q[1]) < 1e-6) continue;
                }
                double prs = t.num("PRS", 1), vel = t.num("VEL", 0);
                double r = st.width / 2 * st.sizeAt(prs, vel), o = st.opacAt(prs, vel);
                if (r < st.width / 2 * 0.98 || o < 0.98) varies = true;
                pts.add(new double[]{x, y, r, o});
            }
            int n = pts.size();
            if (n < 2) continue;
            boolean closed = ppl.bool("ISC", false);
            double[][] nx = new double[n][2];
            for (int i = 0; i < n; i++) {
                double[] a = pts.get(Math.max(0, i - 1)), b = pts.get(Math.min(n - 1, i + 1));
                double dx = b[0] - a[0], dy = b[1] - a[1], l = Math.hypot(dx, dy);
                if (l == 0) l = 1;
                nx[i][0] = -dy / l; nx[i][1] = dx / l;
            }
            // Outline: left side forward, round end cap, right side back, round start cap.
            StringBuilder o = new StringBuilder();
            for (int i = 0; i < n; i++) {
                double[] p = pts.get(i);
                o.append(i == 0 ? "M" : " L").append(Svg.n(p[0] + nx[i][0] * p[2])).append(',').append(Svg.n(p[1] + nx[i][1] * p[2]));
            }
            double[] pe = pts.get(n - 1);
            o.append(" A").append(Svg.n(pe[2])).append(',').append(Svg.n(pe[2])).append(" 0 0 0 ")
                    .append(Svg.n(pe[0] - nx[n - 1][0] * pe[2])).append(',').append(Svg.n(pe[1] - nx[n - 1][1] * pe[2]));
            for (int i = n - 2; i >= 0; i--) {
                double[] p = pts.get(i);
                o.append(" L").append(Svg.n(p[0] - nx[i][0] * p[2])).append(',').append(Svg.n(p[1] - nx[i][1] * p[2]));
            }
            double[] ps = pts.get(0);
            o.append(" A").append(Svg.n(ps[2])).append(',').append(Svg.n(ps[2])).append(" 0 0 0 ")
                    .append(Svg.n(ps[0] + nx[0][0] * ps[2])).append(',').append(Svg.n(ps[1] + nx[0][1] * ps[2])).append(" Z ");
            outline.append(o);
            // Opacity: one grey band per segment, wide enough to cover the caps; a thin stroke of the same
            // grey hides anti-aliasing seams between neighbours.
            double R = st.width;
            for (int i = 0; i + 1 < n; i++) {
                double[] a = pts.get(i), b = pts.get(i + 1);
                int g = (int) Math.round(255 * (a[3] + b[3]) / 2);
                String grey = String.format("#%02x%02x%02x", g, g, g);
                double ex = i == 0 ? -R : 0, ey = i + 2 == n ? R : 0;   // extend the end bands over the caps
                double dx = b[0] - a[0], dy = b[1] - a[1], l = Math.hypot(dx, dy);
                double ux = dx / l, uy = dy / l, vx = -uy, vy = ux;
                double ax = a[0] + ux * ex, ay = a[1] + uy * ex, bx = b[0] + ux * ey, by = b[1] + uy * ey;
                quads.append("<path d=\"M").append(Svg.n(ax + vx * R)).append(',').append(Svg.n(ay + vy * R))
                        .append(" L").append(Svg.n(bx + vx * R)).append(',').append(Svg.n(by + vy * R))
                        .append(" L").append(Svg.n(bx - vx * R)).append(',').append(Svg.n(by - vy * R))
                        .append(" L").append(Svg.n(ax - vx * R)).append(',').append(Svg.n(ay - vy * R))
                        .append(" Z\" fill=\"").append(grey).append("\" stroke=\"").append(grey).append("\" stroke-width=\"0.6\"/>");
            }
        }
        if (!varies || outline.length() == 0) return null;
        String m = nid("mask-");
        defs.append("  <mask id=\"").append(m).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\">")
                .append(quads).append("</mask>\n");
        StringBuilder b = new StringBuilder(ind).append("<path d=\"").append(outline.toString().trim()).append("\" fill=\"").append(st.color).append('"');
        if (st.opacity < 1) b.append(" fill-opacity=\"").append(Svg.n(st.opacity)).append('"');
        return b.append(" fill-rule=\"nonzero\" mask=\"url(#").append(m).append(")\"/>\n").toString();
    }

    private static String strokeAttrs(Paint.Stroke st, double width) {
        StringBuilder b = new StringBuilder();
        b.append(" stroke=\"").append(st.color).append("\" stroke-width=\"").append(Svg.n(width)).append('"');
        if (st.opacity < 1) b.append(" stroke-opacity=\"").append(Svg.n(st.opacity)).append('"');
        if (st.square) b.append(" stroke-linejoin=\"miter\" stroke-linecap=\"square\"");
        else b.append(" stroke-linejoin=\"round\" stroke-linecap=\"round\"");
        if (st.aliased) b.append(" shape-rendering=\"crispEdges\"");
        if (st.dash != null) b.append(" stroke-dasharray=\"").append(st.dash).append('"');
        return b.toString();
    }

    /**
     * Fill texture: an 8-bit tile (TXF/MSK) applied at FTB/10 percent. Rendered as a black overlay whose
     * opacity is (1 - texture) x amount, which darkens the fill where the texture is dark.
     */
    static final boolean TEXTURE_DARKEN = Boolean.getBoolean("fw.texdark");

    private String texture(FwNode pat, List<String> issues) { return texture(pat, issues, false); }

    /** {@code black}: the overlay in black, for the luminance mask of a "Transparent" texture. */
    private String texture(FwNode pat, List<String> issues, boolean black) {
        if (pat == null) return null;
        FwNode fpl = pat.get("FPL");
        if (fpl == null) return null;
        long amount = fpl.hex("FTB", 0);
        if (amount <= 0) return null;
        FwNode txf = pat.get("TXF");
        FwNode msk = txf == null ? null : txf.get("MSK");
        BufferedImage tex = bitmaps.build(msk);
        if (tex == null) { issues.add("fill texture missing"); return null; }
        double a = Math.min(1, amount / 1000.0); // FTB is stored in tenths of a percent
        String ptf = null;
        if (!isIdentity(canvasM)) {
            double[] m = canvasM, inv;
            double det = m[0] * m[3] - m[1] * m[2];
            if (Math.abs(det) > 1e-12) {
                inv = new double[]{m[3] / det, -m[1] / det, -m[2] / det, m[0] / det, (m[2] * m[5] - m[3] * m[4]) / det, (m[1] * m[4] - m[0] * m[5]) / det};
                ptf = "matrix(" + Svg.n(inv[0]) + " " + Svg.n(inv[1]) + " " + Svg.n(inv[2]) + " " + Svg.n(inv[3]) + " " + Svg.n(inv[4]) + " " + Svg.n(inv[5]) + ")";
            }
        }
        String key = System.identityHashCode(msk) + ":" + amount + ":" + ptf + ":" + black;
        String id = textureCache.get(key);
        if (id != null) return id;
        BufferedImage ov = new BufferedImage(tex.getWidth(), tex.getHeight(), BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < tex.getHeight(); y++)
            for (int x = 0; x < tex.getWidth(); x++) {
                int g = tex.getRGB(x, y) & 0xff;
                int al = (int) Math.round((255 - g) * a);
                ov.setRGB(x, y, (al << 24) | (TEXTURE_DARKEN || black ? 0 : 0xffffff));
            }
        id = nid("texture-");
        defs.append("  <pattern id=\"").append(id).append("\" patternUnits=\"userSpaceOnUse\" x=\"0\" y=\"0\" width=\"").append(tex.getWidth())
                .append("\" height=\"").append(tex.getHeight()).append(ptf == null ? "" : "\" patternTransform=\"" + ptf).append("\" data-fw-texture=\"").append(Svg.esc(txf.str("INM"))).append("\">")
                .append("<image width=\"").append(tex.getWidth()).append("\" height=\"").append(tex.getHeight()).append("\" xlink:href=\"")
                .append(Bitmaps.dataUri(ov)).append("\"/></pattern>\n");
        textureCache.put(key, id);
        return id;
    }

    /**
     * Pattern fills (fc_Pattern) carry their bitmap in FPL/FPT/IMG. The gradient handles place it:
     * PS = origin, PS->PE = the image's x axis (length = image width at that scale) and PS->PF = the
     * image's y axis reversed (measured on the "Wood" and "Grass-Large" patterns).
     */
    private Paint patternFill(FwNode pat, FwNode e) {
        if (pat == null || pat.get("FPL") == null) return null;
        FwNode fpl = pat.get("FPL");
        if (!"fc_Pattern".equals(fpl.str("CAT")) || fpl.get("FPT") == null) return null;
        FwNode fpt = fpl.get("FPT");
        BufferedImage bi = bitmaps.build(fpt.get("IMG"));
        if (bi == null) return null;
        int w = bi.getWidth(), h = bi.getHeight();
        double sx = e.num("PSX", 0), sy = e.num("PSY", 0);
        double ux = e.num("PEX", sx + w) - sx, uy = e.num("PEY", sy) - sy;
        double vx = -(e.num("PFX", sx) - sx), vy = -(e.num("PFY", sy - h) - sy);
        String id = nid("pattern-");
        defs.append("  <pattern id=\"").append(id).append("\" patternUnits=\"userSpaceOnUse\" width=\"").append(w).append("\" height=\"").append(h)
                .append("\" patternTransform=\"matrix(").append(Svg.n(ux / w)).append(' ').append(Svg.n(uy / w)).append(' ')
                .append(Svg.n(vx / h)).append(' ').append(Svg.n(vy / h)).append(' ').append(Svg.n(sx + PAT_OX * ux + PAT_OY * vx)).append(' ').append(Svg.n(sy + PAT_OX * uy + PAT_OY * vy))
                .append(")\" data-fw-pattern=\"").append(Svg.esc(fpt.str("INM"))).append("\"><image width=\"").append(w).append("\" height=\"").append(h)
                .append("\" xlink:href=\"").append(Bitmaps.dataUri(bi)).append("\"/></pattern>\n");
        return Paint.of("url(#" + id + ")", Svg.alpha(pat.hex("FCL", 0xff000000L)));
    }
    static double PAT_OX = Double.parseDouble(System.getProperty("fw.patox", "0")), PAT_OY = Double.parseDouble(System.getProperty("fw.patoy", "0"));

    // ------------------------------------------------------------------ text

    private static final FontRenderContext FRC = new FontRenderContext(null, true, true);
    private static Set<String> installedFamilies;

    /** Call after registering fonts at runtime so they count as installed. */
    public static synchronized void fontsChanged() { installedFamilies = null; }

    private static synchronized Set<String> families() {
        if (installedFamilies == null) {
            installedFamilies = new HashSet<>();
            try {
                for (String f : GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames())
                    installedFamilies.add(f.toLowerCase(Locale.ROOT));
            } catch (Throwable ignored) { }
        }
        return installedFamilies;
    }

    /** Extra tracking (em) of Fireworks' fake bold. */
    public static final double FAUX_BOLD_TRACK = 1 / 16.0;
    private static final Map<String, Boolean> boldFaces = new HashMap<>();

    /** Whether an installed family has a bold face; null when the family is not installed. */
    /**
     * {@link #hasBoldFace} for a PostScript name: "FranklinGothic-Medium" can be the family "Franklin Gothic"
     * or "Franklin Gothic Medium" (Windows puts the weight in the family name). Null when neither is installed.
     */
    public static Boolean hasBoldFacePs(String ps) {
        if (ps == null) return null;
        Boolean r = hasBoldFace(psToFamily(ps));
        if (r != null) return r;
        String full = ps.replace('-', ' ').replaceAll("([a-z])([A-Z])", "$1 $2").replace("MT", " MT").replaceAll("\\s+", " ").trim();
        return hasBoldFace(full);
    }

    public static synchronized Boolean hasBoldFace(String family) {
        if (family == null || !families().contains(family.toLowerCase(Locale.ROOT))) return null;
        return boldFaces.computeIfAbsent(family.toLowerCase(Locale.ROOT), f -> {
            try {
                for (java.awt.Font font : GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts()) {
                    if (!font.getFamily(Locale.ROOT).equalsIgnoreCase(f)) continue;
                    String n = font.getFontName(Locale.ROOT).toLowerCase(Locale.ROOT);
                    if (n.contains("bold") || n.contains("demi") || n.contains("heavy") || n.contains("black")) return true;
                }
            } catch (Throwable ignored) { return true; }
            return false;
        });
    }

    /** Ascent as a fraction of the font size, from the installed font when present. */
    private static double[] metrics(String family) {
        if (family != null && families().contains(family.toLowerCase(Locale.ROOT))) {
            Font f = new Font(family, Font.PLAIN, 100);
            LineMetrics lm = f.getLineMetrics("Hg", FRC);
            return new double[]{lm.getAscent() / 100.0, lm.getDescent() / 100.0, lm.getLeading() / 100.0};
        }
        return null;
    }

    private String textObj(FwNode e, StringBuilder out, String ind, List<String> issues, String path) {
        FwNode mtx = e.get("MTX");
        String tf = Svg.matrix(mtx);
        double scale = Svg.scale(mtx);
        double l = e.num("LFT", 0), t = e.num("TOP", 0), r = e.num("RIT", l), b = e.num("BOT", t);
        int jst = (int) e.hex("JST", 0);
        String family = e.str("FON");
        double size = e.num("PTS", 12);
        FwNode pat = e.get("PAT");
        Paint fill = Paint.fill(pat, e, defs, nid("grad-"));
        if (fill.issue != null) issues.add(fill.issue);
        boolean gradient = fill.paint.startsWith("url(");
        Paint.Stroke st = Paint.stroke(pat, e);
        if (st.issue != null) issues.add(st.issue);

        // Gather runs and split into lines.
        List<FwNode> runs = e.all("TFS");
        List<List<Object[]>> lines = new ArrayList<>();
        lines.add(new ArrayList<>());
        // A TFS block is a sequence of style changes, each followed by the text (TRN) they apply to;
        // a block can hold several runs ("A", "l", "l", FCL=black, "manac.org"). Styles carry over.
        Map<String, FwNode> state = new LinkedHashMap<>();
        List<FwNode> styled = new ArrayList<>();
        for (FwNode blk : runs) for (FwNode c : blk.children) {
            if (!c.tag.equals("TRN")) { state.put(c.tag, c); continue; }
            List<FwNode> kids = new ArrayList<>(state.values());
            kids.add(c);
            styled.add(new FwNode("TFS", 'v', null, kids));
        }
        for (FwNode run : styled) {
            String s = run.str("TRN");
            if (s == null) continue;
            String[] parts = s.split("\r\n|\r|\n|\u2029|\u2028", -1);
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) lines.add(new ArrayList<>());
                if (!parts[i].isEmpty()) lines.get(lines.size() - 1).add(new Object[]{run, parts[i]});
            }
        }
        // Fixed-width text blocks (ATE = 0, "auto-expand" off) wrap at the box width. Fireworks
        // stores only the unwrapped text, so wrap here with the installed font's metrics, or an
        // estimate when the font is missing.
        boolean wrap = e.has("ATE") && !e.bool("ATE", true) && r > l;
        // Text attached to a path (Text > Attach to Path): TAP holds the path (canvas units), TAM the
        // orientation mode and CHO the start offset along it.
        FwNode tap = e.get("TAP");
        String onPath = null;
        if (tap != null && tap.get("PTH") != null) {
            onPath = nid("textpath-");
            defs.append("  <path id=\"").append(onPath).append("\" d=\"").append(pathData(tap.get("PTH"))).append("\"/>\n");
            wrap = false;
            tf = null;
            // One line along the path: line breaks become spaces.
            List<Object[]> one = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0 && !one.isEmpty()) one.add(new Object[]{one.get(one.size() - 1)[0], " "});
                one.addAll(lines.get(i));
            }
            lines = new ArrayList<>();
            lines.add(one);
            int tam = (int) tap.hex("TAM", 0);
            if (tam != 0) {
                // TAM 1 vertical (glyphs upright), 2 and 3 the two skew modes (see glyphsOnPath).
                // SVG textPath only rotates, so each glyph is placed on its own.
                glyphsOnPath = glyphsOnPath(e, tap, one, tam, family, size, fill);
                lines.set(0, new ArrayList<>());
            }
        }
        List<List<Object[]>> paras = lines;
        int ori = tap != null ? 0 : (int) e.hex("ORI", 0);   // text on a path runs along it whatever the orientation
        if (ori == 1 || ori == 3) wrap = false; // vertical text wraps into columns below
        // Paragraph spacing (PSB before, PSA after, in pixels) is part of the stored box height; it is
        // not added before the first paragraph or after the last (measured on CS6).
        double paraSpace = 0;
        for (int i = 0; i < paras.size(); i++) {
            if (i > 0) paraSpace += paraAttr(paras.get(i), e, "PSB");
            if (i + 1 < paras.size()) paraSpace += paraAttr(paras.get(i), e, "PSA");
        }
        List<Boolean> paraEnd = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) paraEnd.add(true);
        int paragraphs = lines.size();
        if (wrap) {
            double hsc0 = e.num("HSC", 1);
            double avail = (r - l) / (hsc0 > 0 ? hsc0 : 1) + 0.5;
            // The box height is Fireworks' own line count x line pitch: aim for that many lines, so a
            // substitute font that is a little wider or narrower still breaks where Fireworks did.
            // Leading belongs to each run (a bigger run can carry a smaller LED that keeps the pitch).
            double pitch = 0;
            for (FwNode rn : styled) if (rn.str("TRN") != null && !rn.str("TRN").trim().isEmpty())
                pitch = Math.max(pitch, rn.num("PTS", size) * (e.hex("LDM", 0) == 0 ? rn.num("LED", e.num("LED", 1)) : 1));
            if (pitch == 0) pitch = size * (e.hex("LDM", 0) == 0 ? e.num("LED", 1) : 1);
            long target = b > t && pitch > 0 ? Math.round((b - t - paraSpace) / pitch) : -1;
            List<Boolean> ends = new ArrayList<>();
            List<List<Object[]>> best = wrapAll(lines, e, avail, ends);
            List<Boolean> bestEnds = ends;
            if (target >= lines.size() && best.size() != target) {
                for (int k = 1; k <= 20; k++) {
                    boolean found = false;
                    for (double f : new double[]{1 + 0.02 * k, 1 - 0.02 * k}) {
                        List<Boolean> en = new ArrayList<>();
                        List<List<Object[]>> w = wrapAll(lines, e, avail * f, en);
                        if (w.size() == target) { best = w; bestEnds = en; found = true; break; }
                    }
                    if (found) break;
                }
            }
            lines = best;
            paraEnd = bestEnds;
        }
        int nLines = lines.size();
        double[] fm = metrics(family);
        double lineH = nLines > 0 && b > t ? (b - t - paraSpace) / nLines : size * 1.2;
        // Fireworks' line pitch is the point size times the leading (LED, a fraction when LDM = 0);
        // the stored box height is exactly lines x that in the files examined. Use it for wrapped
        // text, where our line count can differ from Fireworks'.
        double runSize = 0, runPitch = 0;
        for (FwNode rn : styled) if (rn.str("TRN") != null && !rn.str("TRN").trim().isEmpty()) {
            runSize = Math.max(runSize, rn.num("PTS", size));
            runPitch = Math.max(runPitch, rn.num("PTS", size) * rn.num("LED", e.num("LED", 1)));
        }
        if (runSize == 0) runSize = size;
        if (runPitch == 0) runPitch = size * e.num("LED", 1);
        boolean wrapped = wrap && lines.size() > paragraphs;
        if (wrapped && e.hex("LDM", 0) == 0) lineH = runPitch;
        else if (wrapped) lineH = e.num("LED", size * 1.2);
        double ink = INK_BASE && !lines.isEmpty() ? inkAscent(lines.get(0), family, size, e) : 0;
        double first = ink > 0 ? t + 0.975 * ink + 0.45 : t + BASE_FIRST * size;
        // Fixed-size text boxes (RIA/BOA set) can be shorter than that; there the last line sits about
        // 0.3 em above the box bottom.
        if (e.num("RIA", 0) != 0 || e.num("BOA", 0) != 0) first = Math.min(first, t + lineH - 0.3 * size);
        // CS-era files store the first line's baseline itself (TOA, with LFA as its x anchor): use it.
        if (USE_TOA && e.has("TOA") && e.num("TOA", 0) > t && e.num("TOA", 0) <= b + size) first = e.num("TOA", 0);
        if (family != null) fontsUsed.add(family);
        if (fm == null && family != null && !family.isBlank()) missingFonts.add(family);

        // Lines of different sizes: Fireworks advances each line by its own largest size x leading.
        // Use that when it accounts for the box height (it does in the files examined).
        double[] ys = new double[nLines];
        for (int i = 0; i < nLines; i++) ys[i] = first + i * lineH;
        if (e.hex("LDM", 0) == 0 && nLines > 1) {
            // Each line's pitch is the largest size x leading of its runs (leading is per run).
            double led = e.num("LED", 1), acc = 0, prev = runPitch, prevSz = runSize;
            double[] sz = new double[nLines], pt = new double[nLines];
            boolean varied = false;
            for (int i = 0; i < nLines; i++) {
                double m = 0, p = 0;
                for (Object[] sg : lines.get(i)) if (!((String) sg[1]).trim().isEmpty()) {
                    FwNode rn = (FwNode) sg[0];
                    m = Math.max(m, rn.num("PTS", size));
                    p = Math.max(p, rn.num("PTS", size) * rn.num("LED", led));
                }
                sz[i] = m == 0 ? prevSz : m;
                pt[i] = p == 0 ? prev : p;
                prev = pt[i]; prevSz = sz[i];
                if (Math.abs(pt[i] - pt[0]) > 0.01 || Math.abs(sz[i] - sz[0]) > 0.01) varied = true;
                acc += pt[i];
            }
            if (varied && b > t && Math.abs(acc - (b - t - paraSpace)) < 0.03 * (b - t)) {
                double y = t;
                for (int i = 0; i < nLines; i++) { ys[i] = y + BASE_K * pt[i] + (0.9 - BASE_K) * sz[i]; y += pt[i]; }
            }
        }

        // Paragraph starts: spacing pushes lines down, and the indent (PIN) moves the first line.
        boolean[] paraStart = new boolean[nLines];
        double[] indent = new double[nLines];
        {
            int pi = 0;
            double shift = 0;
            for (int i = 0; i < nLines; i++) {
                paraStart[i] = i == 0 || (i - 1 < paraEnd.size() && paraEnd.get(i - 1));
                if (paraStart[i] && i > 0) {
                    shift += paraAttr(paras.get(Math.min(pi, paras.size() - 1)), e, "PSA");
                    pi++;
                    shift += paraAttr(paras.get(Math.min(pi, paras.size() - 1)), e, "PSB");
                }
                ys[i] += shift;
                if (paraStart[i]) indent[i] = paraAttr(paras.get(Math.min(pi, paras.size() - 1)), e, "PIN");
            }
        }

        if (ori == 1 || ori == 3) {
            verticalText(e, out, ind, tf, paras, family, size, l, t, r, b, true /* CS6 draws ORI 3 (vertical left-to-right) right-to-left too, test file */, fill, st, scale);
        } else {
        String anchor = jst == 1 ? "middle" : jst == 2 ? "end" : "start";
        double x = jst == 1 ? (l + r) / 2 : jst == 2 ? r : l;
        double hsc = e.num("HSC", 1);
        String tf2 = tf;
        if (hsc != 1) {
            String s = "translate(" + Svg.n(x) + " 0) scale(" + Svg.n(hsc) + " 1) translate(" + Svg.n(-x) + " 0)";
            tf2 = tf == null ? s : tf + " " + s;
        }

        int textStart = out.length();
        boolean insideStroke = st.width > 0 && e.hex("BRP", 1) == 0;
        out.append(ind).append("<text xml:space=\"preserve\"");
        // Anti-alias "None" (fill edge FET 0): hard-edged glyphs. Thresholding the alpha at 50% matches it.
        if (hardEdges(pat)) out.append(" filter=\"url(#").append(hardFilter()).append(")\"");
        if (tf2 != null) out.append(" transform=\"").append(tf2).append('"');
        out.append(" font-family=\"").append(Svg.esc(fontList(family, e.str("CFT")))).append("\" font-size=\"").append(Svg.n(size)).append('"');
        if (!anchor.equals("start")) out.append(" text-anchor=\"").append(anchor).append('"');
        // Weight and style come from the bold/italic flags or from the PostScript name (e.g. Helvetica-Bold).
        String ps0 = runs.isEmpty() ? e.str("CFT") : runs.get(0).str("FON");
        String weight0 = e.bool("BOL", false) ? "bold" : psWeight(ps0);
        // Some fonts register the weight in the family name ("Tw Cen MT Condensed Extra Bold"): asking
        // for a bold weight on top makes renderers fake an even bolder face.
        if (weight0 != null && !e.bool("BOL", false) && family != null && psWeight("x-" + family.replace(" ", "")) != null) weight0 = null;
        boolean italic0 = e.bool("ITL", false) || psItalic(ps0);
        if (weight0 != null) out.append(" font-weight=\"").append(weight0).append('"');
        if (italic0) out.append(" font-style=\"italic\"");
        if (ps0 != null && ps0.toLowerCase(Locale.ROOT).contains("cond")) out.append(" font-stretch=\"condensed\"");
        if (e.bool("UND", false)) out.append(" text-decoration=\"underline\"");
        // Bold asked of a family with no bold face: Fireworks fakes it, which also widens each glyph's advance
        // by about 1/16 em (measured on cs6-layout-shaded-2, Franklin Gothic Medium). Browsers fake the weight.
        double faux = "bold".equals(weight0) && Boolean.FALSE.equals(hasBoldFace(family)) ? FAUX_BOLD_TRACK : 0;
        double track = e.num("RKN", 0) * RKN_EM + faux;
        if (track != 0) out.append(" letter-spacing=\"").append(Svg.n(track * size)).append('"');
        out.append(" fill=\"").append(fill.paint).append('"');
        if (fill.opacity < 1) out.append(" fill-opacity=\"").append(Svg.n(fill.opacity)).append('"');
        if (st.width > 0) {
            // Outside placement (BRP 2): a double-width stroke under the fill shows only outside the glyphs.
            int place = (int) e.hex("BRP", 1);
            if (place == 2) out.append(strokeAttrs(st, TXT_OUT * st.width / scale)).append(" paint-order=\"stroke\"");
            // Inside (BRP 0): a double-width stroke clipped to the glyphs (see below).
            else out.append(strokeAttrs(st, (place == 0 ? 2 : 1) * st.width / scale));
        }
        out.append(">");
        for (int i = 0; i < nLines; i++) {
            // Alignment is a paragraph attribute: runs carry their own JST (the element's value can be
            // 4 when paragraphs differ).
            int lj = jst;
            if (!lines.get(i).isEmpty()) { FwNode r0 = (FwNode) lines.get(i).get(0)[0]; if (r0.has("JST")) lj = (int) r0.hex("JST", jst); }
            double lx = lj == 1 ? (l + r) / 2 : lj == 2 ? r : l;
            if (lj == 0 || lj == 3 || lj == 4) lx += indent[i];
            if (hsc != 1 && hsc > 0) lx = x + (lx - x) / hsc; // undo the HSC squeeze applied around x
            if (onPath != null) {
                double off = tap.num("CHO", 0);
                out.append("<textPath xlink:href=\"#").append(onPath).append('"');
                if (off != 0) out.append(" startOffset=\"").append(Svg.n(off)).append('"');
                if (anchor.equals("middle")) out.append(" startOffset=\"50%\"");
                else if (anchor.equals("end")) out.append(" startOffset=\"100%\"");
            } else
            out.append("<tspan x=\"").append(Svg.n(lx)).append("\" y=\"").append(Svg.n(ys[i])).append('"');
            String la = lj == 1 ? "middle" : lj == 2 ? "end" : "start";
            if (!la.equals(anchor)) out.append(" text-anchor=\"").append(la).append('"');
            // JST 3 = justified. Fireworks stretches every line of a fixed-width block to the full width,
            // the last line of each paragraph too (CS6 test file and a 2007 file; the CS3 manual's separate
            // "stretch" alignment is gone from CS6). JST 4 is treated the same.
            if (wrap && (lj == 3 || lj == 4) && !lines.get(i).isEmpty()) {
                List<Object[]> ln = lines.get(i);
                Object[] last = ln.get(ln.size() - 1);
                last[1] = ((String) last[1]).replaceAll("\\s+$", "");
                double avail = (r - l) / (hsc > 0 ? hsc : 1) - indent[i], natural = 0;
                int spaces = 0;
                for (Object[] sg : ln) {
                    String txt = (String) sg[1];
                    natural += textWidth((FwNode) sg[0], e, txt);
                    for (int c = 0; c < txt.length(); c++) if (txt.charAt(c) == ' ') spaces++;
                }
                // Fireworks widens the spaces only; a line with none is spread letter by letter.
                if (spaces > 0) {
                    double ws = (avail - natural) / spaces;
                    if (ws > 0) out.append(" word-spacing=\"").append(Svg.n(ws)).append('"');
                } else {
                    out.append(" textLength=\"").append(Svg.n(avail)).append("\" lengthAdjust=\"spacing\"");
                }
            }
            out.append(">");
            for (Object[] seg : lines.get(i)) {
                FwNode run = (FwNode) seg[0];
                StringBuilder ra = new StringBuilder();
                String rf = run.str("FON");
                if (rf != null && !rf.equals(e.str("CFT")) && !rf.equals(family) && !rf.equals(ps0))
                {
                    ra.append(" font-family=\"").append(Svg.esc(fontList(psToFamily(rf), rf))).append('"');
                    fontsUsed.add(psToFamily(rf));
                    if (!rf.isBlank() && !isFontInstalled(psToFamily(rf)) && !isFontInstalled(rf)) missingFonts.add(psToFamily(rf));
                }
                double rs = run.num("PTS", size);
                if (rs != size) ra.append(" font-size=\"").append(Svg.n(rs)).append('"');
                boolean rb = run.has("BOL") ? run.bool("BOL", false) : e.bool("BOL", false);
                String w = rb ? "bold" : psWeight(rf);
                if (w != null && !rb && family != null && psWeight("x-" + family.replace(" ", "")) != null && (rf == null || rf.equals(ps0))) w = null;
                if (!java.util.Objects.equals(w, weight0)) ra.append(" font-weight=\"").append(w == null ? "normal" : w).append('"');
                boolean it = (run.has("ITL") ? run.bool("ITL", false) : e.bool("ITL", false)) || psItalic(rf);
                if (it != italic0) ra.append(" font-style=\"").append(it ? "italic" : "normal").append('"');
                if (run.bool("UND", false) && !e.bool("UND", false)) ra.append(" text-decoration=\"underline\"");
                double rk = run.has("RKN") ? run.num("RKN", 0) * RKN_EM + faux : track;
                if (rk != track) ra.append(" letter-spacing=\"").append(Svg.n(rk * rs)).append('"');
                double bls = run.num("BLS", 0);
                if (bls != 0) ra.append(" baseline-shift=\"").append(Svg.n(bls)).append('"');
                if (!gradient && run.has("FCL")) {
                    long c = run.hex("FCL", 0xff000000L);
                    if (!Svg.rgb(c).equals(fill.paint)) ra.append(" fill=\"").append(Svg.rgb(c)).append('"');
                    if (Svg.alpha(c) < 1) ra.append(" fill-opacity=\"").append(Svg.n(Svg.alpha(c))).append('"');
                }
                String txt = Svg.esc((String) seg[1]);
                if (ra.length() == 0 && lines.get(i).size() == 1) out.append(txt);
                else out.append("<tspan").append(ra).append('>').append(txt).append("</tspan>");
            }
            out.append(onPath != null ? "</textPath>" : "</tspan>");
        }
        out.append("</text>\n");
        if (insideStroke && onPath == null) {
            String tx = out.substring(textStart);
            out.setLength(textStart);
            String cp = nid("clip-");
            defs.append("  <clipPath id=\"").append(cp).append("\">\n").append(tx.replaceAll(" stroke[-a-z]*=\"[^\"]*\"", "")).append("  </clipPath>\n");
            out.append(ind).append("<g clip-path=\"url(#").append(cp).append(")\">\n").append(indent(tx, "  ")).append(ind).append("</g>\n");
        }
        if (glyphsOnPath != null) { out.append(glyphsOnPath.replace("\n<", "\n" + ind + "<")); glyphsOnPath = null; }
        // A fill texture on text is not drawn by Fireworks CS6 (texture-fill), so it is ignored.
        }

        // Effect sizes on text match the original best when taken in the text's own (scaled) units.
        Effects.Result fx = Effects.build(e.get("EFL"), 1, 0, defs, nid("fx-"), elementBounds(e));
        issues.addAll(fx.unsupported);
        for (String a : fx.approximated) note(path, a + " approximated", Kind.APPROXIMATED, a, "approximated");
        lastEffects = fx.applied;
        return fx.filterId;
    }

    /** A paragraph attribute (PSB, PSA, PIN): from the paragraph's first run, else the element. */
    private static double paraAttr(List<Object[]> para, FwNode e, String tag) {
        if (para != null && !para.isEmpty()) {
            FwNode r0 = (FwNode) para.get(0)[0];
            if (r0.has(tag)) return r0.num(tag, 0);
        }
        return e.num(tag, 0);
    }

    /**
     * Vertical text (ORI 1 = columns right to left, 3 = left to right). Upright characters, each advancing
     * one em (spaces about a quarter em); words wrap to a new column at the box bottom, and each paragraph
     * starts a new column. Column pitch is size x leading. Measured on CS6.
     */
    private void verticalText(FwNode e, StringBuilder out, String ind, String tf, List<List<Object[]>> paras, String family,
                              double size, double l, double t, double r, double b, boolean rtl, Paint fill, Paint.Stroke st, double scale) {
        double pitch = e.hex("LDM", 0) == 0 ? size * e.num("LED", 1.2) : e.num("LED", size * 1.2);
        double height = b > t ? b - t : Double.MAX_VALUE;
        List<List<Object[]>> cols = new ArrayList<>(); // each entry: {run, char, y}
        for (List<Object[]> para : paras) {
            List<Object[]> col = new ArrayList<>();
            cols.add(col);
            double y = 0;
            // split into words, keeping each character's run
            List<List<Object[]>> words = new ArrayList<>();
            List<Object[]> w = new ArrayList<>();
            for (Object[] seg : para) {
                String txt = (String) seg[1];
                for (int i = 0; i < txt.length(); i++) {
                    char c = txt.charAt(i);
                    w.add(new Object[]{seg[0], String.valueOf(c)});
                    if (c == ' ') { words.add(w); w = new ArrayList<>(); }
                }
            }
            if (!w.isEmpty()) words.add(w);
            for (List<Object[]> word : words) {
                double wh = 0;
                for (Object[] ch : word) if (!ch[1].equals(" ")) wh += ((FwNode) ch[0]).num("PTS", size);
                if (y + wh > height + 0.5 && !col.isEmpty()) { col = new ArrayList<>(); cols.add(col); y = 0; }
                for (Object[] ch : word) {
                    double rs = ((FwNode) ch[0]).num("PTS", size);
                    col.add(new Object[]{ch[0], ch[1], y + 0.86 * rs});
                    y += ch[1].equals(" ") ? 0.28 * rs : rs;
                }
            }
        }
        if (family != null) fontsUsed.add(family);
        if (metrics(family) == null && family != null && !family.isBlank()) missingFonts.add(family);
        out.append(ind).append("<text xml:space=\"preserve\"");
        if (tf != null) out.append(" transform=\"").append(tf).append('"');
        out.append(" font-family=\"").append(Svg.esc(fontList(family, e.str("CFT")))).append("\" font-size=\"").append(Svg.n(size))
           .append("\" text-anchor=\"middle\"");
        if (e.bool("BOL", false)) out.append(" font-weight=\"bold\"");
        if (e.bool("ITL", false)) out.append(" font-style=\"italic\"");
        out.append(" fill=\"").append(fill.paint).append('"');
        if (fill.opacity < 1) out.append(" fill-opacity=\"").append(Svg.n(fill.opacity)).append('"');
        if (st.width > 0) out.append(strokeAttrs(st, st.width / scale));
        out.append(">");
        boolean gradient = fill.paint.startsWith("url(");
        for (int k = 0; k < cols.size(); k++) {
            double cx = rtl ? r - 0.4 * size - k * pitch : l + 0.4 * size + k * pitch;
            for (Object[] ch : cols.get(k)) {
                if (ch[1].equals(" ")) continue;
                FwNode run = (FwNode) ch[0];
                out.append("<tspan x=\"").append(Svg.n(cx)).append("\" y=\"").append(Svg.n(t + (double) ch[2])).append('"');
                double rs = run.num("PTS", size);
                if (rs != size) out.append(" font-size=\"").append(Svg.n(rs)).append('"');
                if (!gradient && run.has("FCL") && !Svg.rgb(run.hex("FCL", 0xff000000L)).equals(fill.paint))
                    out.append(" fill=\"").append(Svg.rgb(run.hex("FCL", 0xff000000L))).append('"');
                out.append('>').append(Svg.esc((String) ch[1])).append("</tspan>");
            }
        }
        out.append("</text>\n");
    }

    private static String fontList(String family, String psName) {
        List<String> f = new ArrayList<>();
        if (family != null && !family.isEmpty()) f.add(family);
        if (psName != null && !psName.isEmpty() && !psName.equals(family)) f.add(psName);
        StringBuilder b = new StringBuilder();
        for (String s : f) { if (b.length() > 0) b.append(", "); b.append('\'').append(s.replace("'", "")).append('\''); }
        if (b.length() > 0) b.append(", ");
        b.append("sans-serif");
        return b.toString();
    }

    /** CSS font-weight implied by a PostScript font name, or null for regular. */
    public static String psWeight(String ps) {
        if (ps == null) return null;
        String s = ps.toLowerCase(Locale.ROOT);
        int i = s.indexOf('-');
        String style = i >= 0 ? s.substring(i + 1) : "";
        String all = s.replace(" ", "");
        if (style.contains("black") || style.contains("heavy") || all.endsWith("black")) return "900";
        if (style.contains("extrabold") || style.contains("ultrabold") || all.contains("extrabold")) return "800";
        if (style.contains("semibold") || style.contains("demibold") || style.contains("demi")) return "600";
        if (style.contains("bold") || style.endsWith("bd")) return "bold";
        if (style.contains("medium")) return "500";
        if (style.contains("light") || style.contains("thin")) return "300";
        return null;
    }

    public static boolean psItalic(String ps) {
        if (ps == null) return false;
        String s = ps.toLowerCase(Locale.ROOT);
        int i = s.indexOf('-');
        String style = i >= 0 ? s.substring(i + 1) : "";
        return style.contains("italic") || style.contains("oblique") || style.endsWith("it");
    }

    /** Greedy word wrap of each paragraph at {@code avail}; {@code ends} receives paragraph-end flags. */
    private List<List<Object[]>> wrapAll(List<List<Object[]>> paras, FwNode e, double avail, List<Boolean> ends) {
        List<List<Object[]>> wrapped = new ArrayList<>();
        for (List<Object[]> line : paras) {
            // Split into words (a word can span several runs) keeping trailing spaces.
            List<List<Object[]>> toks = new ArrayList<>();
            List<Object[]> tok = new ArrayList<>();
            for (Object[] seg : line) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\S*\\s*").matcher((String) seg[1]);
                while (m.find()) {
                    String piece = m.group();
                    if (piece.isEmpty()) continue;
                    tok.add(new Object[]{seg[0], piece});
                    if (Character.isWhitespace(piece.charAt(piece.length() - 1))) { toks.add(tok); tok = new ArrayList<>(); }
                }
            }
            if (!tok.isEmpty()) toks.add(tok);
            List<Object[]> cur = new ArrayList<>();
            double w = 0;
            for (List<Object[]> tk : toks) {
                double ww = 0, full = 0;
                for (int k = 0; k < tk.size(); k++) {
                    String piece = (String) tk.get(k)[1];
                    double pw = textWidth((FwNode) tk.get(k)[0], e, piece);
                    full += pw;
                    ww += k == tk.size() - 1 ? textWidth((FwNode) tk.get(k)[0], e, piece.replaceAll("\\s+$", "")) : pw;
                }
                if (!cur.isEmpty() && w + ww > avail) {
                    wrapped.add(mergeRuns(cur)); ends.add(false);
                    cur = new ArrayList<>(); w = 0;
                }
                cur.addAll(tk); w += full;
            }
            wrapped.add(mergeRuns(cur)); ends.add(true);
        }
        return wrapped;
    }

    /** Joins neighbouring pieces that share a run so the output has fewer tspans. */
    private static List<Object[]> mergeRuns(List<Object[]> segs) {
        List<Object[]> outl = new ArrayList<>();
        for (Object[] sgm : segs) {
            Object[] prev = outl.isEmpty() ? null : outl.get(outl.size() - 1);
            if (prev != null && prev[0] == sgm[0]) prev[1] = (String) prev[1] + sgm[1];
            else outl.add(new Object[]{sgm[0], sgm[1]});
        }
        return outl;
    }

    /** Advance width of {@code s} in the run's font, in the text's local units (before HSC). */
    private double textWidth(FwNode run, FwNode e, String s) {
        if (s.isEmpty()) return 0;
        String fam = e.str("FON");
        String rf = run.str("FON");
        if (rf != null && !rf.equals(e.str("CFT")) && !families().contains(String.valueOf(fam).toLowerCase(Locale.ROOT))) fam = psToFamily(rf);
        double size = run.num("PTS", e.num("PTS", 12));
        boolean bold = (run.has("BOL") ? run.bool("BOL", false) : e.bool("BOL", false)) || "bold".equals(psWeight(rf));
        boolean ital = run.has("ITL") ? run.bool("ITL", false) : e.bool("ITL", false);
        double track = run.num("RKN", e.num("RKN", 0)) * RKN_EM * size * s.length();
        if (fam != null && families().contains(fam.toLowerCase(Locale.ROOT))) {
            Font f = new Font(fam, (bold ? Font.BOLD : 0) | (ital ? Font.ITALIC : 0), 100);
            return f.getStringBounds(s, FRC).getWidth() * size / 100 + track;
        }
        // No font: average advance of a typical sans-serif text face.
        return s.length() * size * (bold ? 0.58 : 0.52) + track;
    }

    public static String psToFamily(String ps) {
        int i = ps.indexOf('-');
        String f = i > 0 ? ps.substring(0, i) : ps;
        return f.replaceAll("([a-z])([A-Z])", "$1 $2").replace("MT", " MT").trim();
    }

    // ------------------------------------------------------------------ groups, bitmaps, symbols

    private String groupObj(FwNode e, StringBuilder out, String ind, List<String> issues, String path) {
        long grt = e.hex("GRT", 0);
        FwNode elm = e.get("ELM");
        if (grt != 0 && elm != null && !elm.children.isEmpty()) {
            // Mask group: the top-most child is the mask, the rest is masked.
            List<FwNode> kids = new ArrayList<>();
            for (FwNode c : elm.children) if (c.isContainer()) kids.add(c);
            FwNode maskObj = kids.get(0);
            String m = nid("mask-");
            StringBuilder mb = new StringBuilder();
            // A vector mask (GRT 2, a path) masks with its fill only: "Path outline" (MNA 1) with the bare
            // shape, "Show fill and stroke" (MNA 0) with the fill's luminance, and its stroke is then drawn
            // on top of the masked objects (CS6 test file).
            String maskStroke = null;
            boolean vectorMask = grt == 2 && maskObj.tag.equals("PTH");
            if (vectorMask) {
                String d = pathData(maskObj);
                String rule = maskObj.bool("EOF", true) ? " fill-rule=\"evenodd\"" : "";
                if (e.bool("MNA", false)) mb.append("    <path d=\"").append(d).append("\" fill=\"#fff\"").append(rule).append("/>\n");
                else {
                    FwNode pat = maskObj.get("PAT");
                    Paint fill = Paint.fill(pat, maskObj, defs, nid("grad-"));
                    mb.append("    <path d=\"").append(d).append("\" fill=\"").append(fill.paint).append('"')
                      .append(fill.opacity < 1 ? " fill-opacity=\"" + Svg.n(fill.opacity) + "\"" : "").append(rule).append("/>\n");
                    Paint.Stroke st = Paint.stroke(pat, maskObj);
                    if (st.width > 0 && !st.color.equals("none"))
                        maskStroke = "<path d=\"" + d + "\" fill=\"none\"" + strokeAttrs(st, st.width) + "/>\n";
                }
            } else element(maskObj, mb, "    ", path + "/mask");
            // MNA = 1: a vector mask uses its path outline (alpha); a bitmap mask (GRT 1) was still applied as
            // grayscale (luminance) on CS6 ("Mask to image" test).
            boolean alpha = e.bool("MNA", false) && grt != 1;
            defs.append("  <mask id=\"").append(m).append("\" maskUnits=\"userSpaceOnUse\" x=\"-100000\" y=\"-100000\" width=\"200000\" height=\"200000\"")
                    .append(alpha ? " style=\"mask-type:alpha\"" : "").append(">\n")
                    .append(grt != 1 ? mb : invertedImage(mb.toString()) != null ? invertedImage(mb.toString())
                            : "  <g filter=\"url(#" + filt("fw-invert", "-1 1 0") + ")\">\n" + mb + "  </g>\n").append("  </mask>\n");
            out.append(ind).append("<g mask=\"url(#").append(m).append(")\">\n");
            List<FwNode> rest = kids.subList(1, kids.size());
            List<FwNode> rev = new ArrayList<>(rest);
            Collections.reverse(rev);
            for (FwNode c : rev) element(c, out, ind + "  ", path);
            out.append(ind).append("</g>\n");
            if (maskStroke != null) out.append(ind).append(maskStroke);
            note(path, "mask group converted (" + (alpha ? "alpha" : "luminance") + " mask); check the result",
                    Kind.APPROXIMATED, "Mask group (" + (alpha ? "alpha" : "luminance") + ")", "SVG mask; check it");
        } else {
            elements(elm, out, ind, path);
        }
        Effects.Result fx = Effects.build(e.get("EFL"), 1, 0, defs, nid("fx-"), elementBounds(e));
        issues.addAll(fx.unsupported);
        for (String a : fx.approximated) note(path, a + " approximated", Kind.APPROXIMATED, a, "approximated");
        lastEffects = fx.applied;
        return fx.filterId;
    }

    private String bitmapObj(FwNode e, StringBuilder out, String ind, List<String> issues) {
        BufferedImage bi = bitmaps.build(e);
        if (bi != null) {
            // XLC/YLC place the tile buffer's corner; XOF/YOF only say where the pixels start inside it.
            String tf = Svg.matrix(e.get("MTX"));
            out.append(ind).append("<image x=\"").append(Svg.n(e.num("XLC", 0))).append("\" y=\"").append(Svg.n(e.num("YLC", 0)))
                    .append("\" width=\"").append(bi.getWidth()).append("\" height=\"").append(bi.getHeight()).append('"');
            if (tf != null) out.append(" transform=\"").append(tf).append('"');
            out.append(" xlink:href=\"").append(Bitmaps.dataUri(bi)).append("\"/>\n");
        }
        if (e.has("MSK")) issues.add("bitmap mask");
        double[] bb = bi == null || e.has("MTX") ? null
                : new double[]{e.num("XLC", 0), e.num("YLC", 0), e.num("XLC", 0) + bi.getWidth(), e.num("YLC", 0) + bi.getHeight()};
        Effects.Result fx = Effects.build(e.get("EFL"), 1, 0, defs, nid("fx-"), bb, true);
        issues.addAll(fx.unsupported);
        lastEffects = fx.applied;
        return fx.filterId;
    }

    /** Writes the symbol's definition once (first frame/state of its layers) and returns its id, or null. */
    private String symbolId(FwNode e) {
        String msn = e.str("MSN");
        FwNode mst = symbols.get(msn);
        if (mst == null) return null;
        String sid = "symbol-" + msn;
        // Fill textures stay anchored to the canvas at document scale inside scaled symbol instances (the pinstripes
        // behind cs6-layout-shaded-2's section icons), so a textured symbol gets one definition per placement.
        double[] outer = canvasM, place = outer;
        FwNode mtx = e.get("MTX");
        if (mtx != null) {
            double[] m = {mtx.num("M00", 1), mtx.num("M01", 0), mtx.num("M10", 0), mtx.num("M11", 1), mtx.num("M20", 0), mtx.num("M21", 0)};
            place = mul(outer, m);
        }
        String key = msn;
        if (textured(msn, new HashSet<>()) && !isIdentity(place)) {
            StringBuilder k = new StringBuilder();
            for (double v : place) k.append('_').append(Svg.n(v));
            key = msn + k;
            sid = "symbol-" + msn + "-" + Integer.toHexString(k.toString().hashCode());
        }
        if (symbolsEmitted.add(key)) {
          canvasM = place;
          try {
            StringBuilder sb = new StringBuilder();
            String sname = mst.str("UNM");
            FwNode lyl = mst.get("LYL");
            if (lyl != null) {
                for (FwNode lay : lyl.all("LAY")) {
                    // A button's Web Layer holds its hotspot/slice: web-only, never drawn (CS6 button test).
                    if (lay.bool("URL", false)) continue;
                    FwNode vif = lay.get("VIF");
                    if (vif != null && !vif.bool("VIS", true)) continue;
                    FwNode cll = lay.get("CLL");
                    FwNode cel = cll == null ? null : cll.get("CEL");
                    boolean here = animInstancesHere;
                    animInstancesHere = false;
                    symbolDepth++;
                    try {
                        if (cel != null) elements(cel.get("ELM"), sb, "    ", "symbol " + sname);
                    } finally { symbolDepth--; }
                    animInstancesHere = here;
                }
            }
            defs.append("  <g id=\"").append(sid).append("\" inkscape:label=\"").append(Svg.esc(sname)).append("\">\n").append(sb).append("  </g>\n");
            count("symbols");
          } finally { canvasM = outer; }
        }
        return sid;
    }

    /** SVG matrix product p * q (apply q first). */
    static double[] mul(double[] p, double[] q) {
        return new double[]{p[0] * q[0] + p[2] * q[1], p[1] * q[0] + p[3] * q[1], p[0] * q[2] + p[2] * q[3], p[1] * q[2] + p[3] * q[3],
            p[0] * q[4] + p[2] * q[5] + p[4], p[1] * q[4] + p[3] * q[5] + p[5]};
    }
    static boolean isIdentity(double[] m) {
        return Math.abs(m[0] - 1) < 1e-9 && Math.abs(m[1]) < 1e-9 && Math.abs(m[2]) < 1e-9 && Math.abs(m[3] - 1) < 1e-9 && Math.abs(m[4]) < 1e-9 && Math.abs(m[5]) < 1e-9;
    }

    /** Whether a symbol (or a symbol nested in it) has a fill texture. */
    private boolean textured(String msn, Set<String> seen) {
        Boolean c = texturedSymbols.get(msn);
        if (c != null) return c;
        FwNode mst = symbols.get(msn);
        if (mst == null || !seen.add(msn)) return false;
        boolean[] r = {false};
        java.util.ArrayDeque<FwNode> q = new java.util.ArrayDeque<>();
        q.add(mst);
        while (!q.isEmpty() && !r[0]) {
            FwNode n = q.poll();
            if ("FPL".equals(n.tag) && n.hex("FTB", 0) > 0) r[0] = true;
            if ("ALS".equals(n.tag) && n.str("MSN") != null && textured(n.str("MSN"), seen)) r[0] = true;
            if (n.isContainer()) q.addAll(n.children);
        }
        texturedSymbols.put(msn, r[0]);
        return r[0];
    }

    private String symbolObj(FwNode e, StringBuilder out, String ind, List<String> issues, String path) {
        String msn = e.str("MSN");
        FwNode mst = symbols.get(msn);
        if (mst == null) {
            issues.add("symbol " + msn + " not found in library");
            return null;
        }
        if (animInstancesHere && e.num("ANN", 0) > 1) return null;
        String states = buttonStates(e, mst, ind, path);
        if (states != null) { out.append(states); return null; }
        String sid = symbolId(e);
        FwNode mtx = e.get("MTX");
        String tf = Svg.matrix(mtx);
        String nine = nineSlice(mst, mtx, sid, ind);
        if (nine != null) {
            out.append(nine);
            tf = "9-slice"; // effects below need the wrapping group
        } else {
            out.append(ind).append("<use xlink:href=\"#").append(sid).append('"');
            if (tf != null) out.append(" transform=\"").append(tf).append('"');
            out.append("/>\n");
        }
        Effects.Result fx = Effects.build(e.get("EFL"), Svg.scale(mtx), 0, defs, nid("fx-"));
        issues.addAll(fx.unsupported);
        for (String a : fx.approximated) note(path, a + " approximated", Kind.APPROXIMATED, a, "approximated");
        lastEffects = fx.applied;
        if (fx.filterId != null && tf != null) {
            // Filters on <use> apply in the instance's transformed space: wrap instead.
            String u = out.toString();
            int i = nine != null ? u.length() - nine.length() : u.lastIndexOf(ind + "<use ");
            String useTag = u.substring(i);
            out.setLength(i);
            out.append(ind).append("<g filter=\"url(#").append(fx.filterId).append(")\">\n").append("  ").append(useTag).append(ind).append("</g>\n");
            return null;
        }
        return fx.filterId;
    }

    private static final String[] BUTTON_STATES = {"fw-up", "fw-over", "fw-down", "fw-overdown"};

    /**
     * A button symbol (MSY 1) keeps one CEL per state: Up, Over, Down, Over While Down. Each instance gets
     * all states inline (CSS :hover/:active cannot reach into a <use> clone) and a style that shows Over on
     * hover and Down while pressed; Over While Down (a nav-bar state) stays hidden. The instance's link
     * (INM) wraps it in <a>. Null when the symbol is not a button with more than one state.
     */
    private String buttonStates(FwNode e, FwNode mst, String ind, String path) {
        if (mst.num("MSY", 0) != 1) return null;
        FwNode lyl = mst.get("LYL");
        if (lyl == null) return null;
        List<FwNode> lays = new ArrayList<>();
        int n = 0;
        for (FwNode lay : lyl.all("LAY")) {
            if (lay.bool("URL", false)) continue;
            FwNode vif = lay.get("VIF");
            if (vif != null && !vif.bool("VIS", true)) continue;
            FwNode cll = lay.get("CLL");
            if (cll == null) continue;
            lays.add(lay);
            n = Math.max(n, cll.all("CEL").size());
        }
        if (n < 2) return null;
        if (blendFilters.add("fw-button-style"))
            defs.append("  <style>.fw-button>.fw-over,.fw-button>.fw-down,.fw-button>.fw-overdown{display:none}")
                .append(".fw-button:hover>.fw-up{display:none}.fw-button:hover>.fw-over{display:inline}")
                .append(".fw-button:active>.fw-over{display:none}.fw-button:active>.fw-down{display:inline}</style>\n");
        String sname = mst.str("UNM");
        String tf = Svg.matrix(e.get("MTX"));
        String link = e.str("INM");
        StringBuilder b = new StringBuilder();
        String in = ind;
        if (link != null && !link.isEmpty()) {
            b.append(ind).append("<a xlink:href=\"").append(Svg.esc(link)).append("\">\n");
            in = ind + "  ";
        }
        b.append(in).append("<g class=\"fw-button\" inkscape:label=\"").append(Svg.esc(sname)).append('"')
         .append(tf != null ? " transform=\"" + tf + "\"" : "").append(">\n");
        for (int k = 0; k < Math.min(n, BUTTON_STATES.length); k++) {
            b.append(in).append("  <g class=\"").append(BUTTON_STATES[k]).append("\">\n");
            for (FwNode lay : lays) {
                List<FwNode> cels = lay.get("CLL").all("CEL");
                if (k < cels.size()) elements(cels.get(k).get("ELM"), b, in + "    ", "symbol " + sname);
            }
            b.append(in).append("  </g>\n");
        }
        b.append(in).append("</g>\n");
        if (!in.equals(ind)) b.append(ind).append("</a>\n");
        count("button symbols");
        return b.toString();
    }

    /**
     * 9-slice scaling (symbol guides in NGS: NGC x1, x2, y1, y2, symbol bounds in NGM). Corners keep their
     * size, edges stretch one way, the centre both ways: the symbol is drawn nine times, each clipped to
     * its cell. Only for instances that are scaled without rotation or skew; null otherwise.
     */
    private String nineSlice(FwNode mst, FwNode mtx, String sid, String ind) {
        FwNode ngs = mst.get("NGS");
        if (ngs == null || mtx == null) return null;
        List<FwNode> g = ngs.all("NGC");
        FwNode ngm = ngs.get("NGM");
        if (g.size() < 4 || ngm == null) return null;
        double sx = mtx.num("M00", 1), sy = mtx.num("M11", 1), tx = mtx.num("M20", 0), ty = mtx.num("M21", 0);
        if (Math.abs(mtx.num("M01", 0)) > 1e-6 || Math.abs(mtx.num("M10", 0)) > 1e-6) return null;
        if (Math.abs(sx - 1) < 1e-6 && Math.abs(sy - 1) < 1e-6) return null;
        double[] xs = axis(ngm.num("LFT", 0), ngm.num("RIT", 0), num(g.get(0)), num(g.get(1)), sx, tx);
        double[] ys = axis(ngm.num("TOP", 0), ngm.num("BOT", 0), num(g.get(2)), num(g.get(3)), sy, ty);
        if (xs == null || ys == null) return null;
        // xs/ys: {cut1, cut2, scale0, offset0, scale1, offset1, scale2, offset2}
        StringBuilder b = new StringBuilder();
        double big = 100000;
        double[] cx = {-big, xs[0], xs[1], big}, cy = {-big, ys[0], ys[1], big};
        for (int j = 0; j < 3; j++) for (int i = 0; i < 3; i++) {
            String clip = nid("nine-");
            defs.append("  <clipPath id=\"").append(clip).append("\"><rect x=\"").append(Svg.n(cx[i])).append("\" y=\"").append(Svg.n(cy[j]))
                .append("\" width=\"").append(Svg.n(cx[i + 1] - cx[i])).append("\" height=\"").append(Svg.n(cy[j + 1] - cy[j])).append("\"/></clipPath>\n");
            b.append(ind).append("<g transform=\"matrix(").append(Svg.n(xs[2 + 2 * i])).append(" 0 0 ").append(Svg.n(ys[2 + 2 * j])).append(' ')
             .append(Svg.n(xs[3 + 2 * i])).append(' ').append(Svg.n(ys[3 + 2 * j])).append(")\"><use xlink:href=\"#").append(sid)
             .append("\" clip-path=\"url(#").append(clip).append(")\"/></g>\n");
        }
        count("9-slice instances");
        return b.toString();
    }

    private static double num(FwNode n) {
        try { return Double.parseDouble(String.valueOf(n.value).trim()); } catch (NumberFormatException ex) { return 0; }
    }

    /** One axis of a 9-slice mapping, or null when the guides are unusable or the middle would invert. */
    private static double[] axis(double lo, double hi, double g1, double g2, double s, double t) {
        if (g1 > g2) { double x = g1; g1 = g2; g2 = x; }
        if (!(lo <= g1 && g2 <= hi && hi > lo)) return null;
        double tlo = t + s * lo, thi = t + s * hi;
        if (thi < tlo) return null; // mirrored instance
        double mid = g2 - g1, k = mid <= 0 ? 1 : ((thi - tlo) - (g1 - lo) - (hi - g2)) / mid;
        if (k <= 0) return null;
        return new double[]{g1, g2, 1, tlo - lo, k, tlo + (g1 - lo) - k * g1, 1, thi - hi};
    }

    private void sliceObj(FwNode e, StringBuilder out, String ind) {
        double l = e.num("LFT", 0), t = e.num("TOP", 0), r = e.num("RIT", l), b = e.num("BOT", t);
        long c = e.hex("FCL", 0xff00ff00L);
        out.append(ind).append("<rect id=\"").append(nid("slice-")).append("\" x=\"").append(Svg.n(l)).append("\" y=\"").append(Svg.n(t))
                .append("\" width=\"").append(Svg.n(r - l)).append("\" height=\"").append(Svg.n(b - t)).append("\" fill=\"").append(Svg.rgb(c))
                .append("\" fill-opacity=\"0.25\" stroke=\"").append(Svg.rgb(c)).append('"');
        String fil = e.str("FIL");
        if (fil != null) out.append(" inkscape:label=\"").append(Svg.esc(fil)).append("\" data-fw-slice-file=\"").append(Svg.esc(fil)).append('"');
        out.append("/>\n");
    }

    static List<String> unused() { return Arrays.asList(); }
}
