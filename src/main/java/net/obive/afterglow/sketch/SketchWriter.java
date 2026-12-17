package net.obive.afterglow.sketch;

import net.obive.afterglow.Conversion;
import net.obive.afterglow.Json;
import net.obive.afterglow.fireworks.Bitmaps;
import net.obive.afterglow.fireworks.FireworksPng;
import net.obive.afterglow.fireworks.FwNode;
import net.obive.afterglow.svg.ColorAdjust;
import net.obive.afterglow.svg.Effects;
import net.obive.afterglow.svg.Paint;
import net.obive.afterglow.svg.Svg;
import net.obive.afterglow.svg.SvgConverter;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static net.obive.afterglow.Json.arr;
import static net.obive.afterglow.Json.obj;

/**
 * Writes a Fireworks document as a Sketch file (.sketch: a zip of JSON documents, see
 * github.com/sketch-hq/sketch-file-format). Figma opens .sketch files too, so this is also the Figma route.
 *
 * <p>Unlike SVG, Sketch keeps the things a designer works with: pages, one artboard per page (and per
 * animation frame), layers as groups, native shapes with fills, gradients, borders that sit inside, centred
 * or outside like Fireworks strokes, shadows, inner shadows, glows, blur, blend modes, masks, editable text,
 * symbols (masters on a Symbols page, one per button state) and slices with export settings.
 *
 * <p>An object whose look Sketch cannot express (natural-media brushes, textures, pattern fills, bevels and
 * other filters, unusual blend modes, feathered edges...) is written as Fireworks' own cached render of it,
 * with the editable vector kept next to it as a hidden layer, like the SVG converter's hybrid mode.
 */
public final class SketchWriter {
    private final FireworksPng fw;
    private final FwNode root;
    private final List<FwNode> pages;
    private final Bitmaps bitmaps;
    private final Map<String, FwNode> symbols = new HashMap<>();
    private final Map<String, FwNode> pagesById, sharedLayers;
    /** Fireworks symbol id (MSN) + state -> Sketch symbol master. */
    private final Map<String, Map<String, Object>> masters = new LinkedHashMap<>();
    /** Scale of the symbol instance whose master is being built: fill textures stay at document scale (Fireworks). */
    private double texScale = 1;
    private final Map<String, byte[]> images = new LinkedHashMap<>();
    /** Conversion notes, one line each. */
    public final List<String> notes = new ArrayList<>();
    private final Map<String, Integer> stats = new LinkedHashMap<>();
    /** Hybrid: Fireworks' render only where Sketch can't match. Vector: never. Raster: every object that has one. */
    public SvgConverter.Mode mode = SvgConverter.Mode.HYBRID;
    /** Adds Affinity extras ("_aff": native blend modes, effects) that Sketch doesn't have. */
    public boolean forAffinity;
    /** Affinity adjustment layers for Fireworks colour adjustments (off for Illustrator, which has none: baked instead). */
    public boolean nativeAdjust = true;
    /** Illustrator live effects (drop shadow, glows, Gaussian blur) on solid-filled, unstroked paths, as "_aiEffects". */
    public boolean illustratorEffects;
    /**
     * Draws an SVG at its own width and height (set by the app: the command-line build has no SVG renderer).
     * Illustrator: renders an object with live effects alone when Fireworks stored no render of it.
     */
    public java.util.function.Function<String, BufferedImage> svgRenderer;
    private FwNode currentPage;
    /**
     * With forAffinity: the blend modes (Affinity names) the target draws natively (null = all of Affinity's)
     * and whether it takes bitmap masks natively. Others fall back like Sketch's (Fireworks' render).
     */
    public java.util.Set<String> nativeBlends;
    public boolean nativeBitmapMasks = true;
    /** Sketch: inner bevels as inner shadows (-Dfw.sketch.bevel=false keeps Fireworks' picture). */
    /** Sketch: colour adjustments on vector objects applied to their colours (-Dfw.sketch.recolor=false keeps Fireworks' picture). */
    static final boolean SKETCH_RECOLOR = !"false".equals(System.getProperty("fw.sketch.recolor"));
    /** Sketch: centred cone gradients as angular gradients (-Dfw.sketch.cone=false keeps the picture fill). */
    static final boolean SKETCH_CONE = !"false".equals(System.getProperty("fw.sketch.cone"));
    /** Sketch: widen the spaces of a justified paragraph's last line as Fireworks does (-Dfw.sketch.justify=false: off). */
    static final boolean SKETCH_JUSTIFY_LAST = !"false".equals(System.getProperty("fw.sketch.justify"));
    /**
     * Sketch: also find fonts named like "ArialMT" for the first-baseline measurement (-Dfw.sketch.fontfix=true).
     * Off: the baseline fallback was tuned without it and scores slightly better (sketchtool, 2026-12-16).
     */
    static final boolean SKETCH_FONTFIX = "true".equals(System.getProperty("fw.sketch.fontfix"));
    /** Sketch: first baseline from Sketch's measured line layout (-Dfw.sketch.base2=false: line height minus descent). */
    static final boolean SKETCH_BASE2 = !"false".equals(System.getProperty("fw.sketch.base2"));
    static final String SKETCH_BASE_MODE = System.getProperty("fw.sketch.basemode", "new");
    /** Sketch: Fireworks' whole-pixel glyph advances as extra kerning (-Dfw.sketch.roundadv=false: off). */
    static final boolean SKETCH_ROUND_ADV = !"false".equals(System.getProperty("fw.sketch.roundadv"));
    static final boolean SKETCH_BEVEL = !"false".equals(System.getProperty("fw.sketch.bevel"));
    /** After model(): the artboard showing the page Fireworks flattened (its first frame), for comparisons. */
    public String flatArtboardId;
    /** Whether the target draws shadows, glows and blurs natively (Illustrator's export does not write them). */
    public boolean nativeEffects = true;
    static final String[] SKETCH_BLEND_NAMES = {"Normal", "Darken", "Multiply", "ColourBurn", "Lighten", "Screen", "ColourDodge",
        "Overlay", "SoftLight", "HardLight", "Difference", "Exclusion", "Hue", "Saturation", "Colour", "Luminosity", "LinearBurn", "Add"};
    private String path = "";

    public SketchWriter(FireworksPng fw, FwNode root, List<FwNode> pages, Map<String, FwNode> pagesById, Map<String, FwNode> sharedLayers) {
        this.fw = fw;
        this.root = root;
        this.pages = pages;
        this.pagesById = pagesById;
        this.sharedLayers = sharedLayers;
        this.bitmaps = new Bitmaps(fw);
        FwNode msl = root == null ? null : root.get("MSL");
        if (msl != null) for (FwNode mst : msl.all("MST")) symbols.put(mst.str("MSN"), mst);
    }

    /** Reads the document's pages, symbols and shared layers, like {@link Conversion#run}. */
    public static SketchWriter of(FireworksPng fw) throws IOException {
        if (fw.tree == null || fw.tree.isEmpty())
            throw new IOException("This PNG has no Fireworks layer data (it was exported, not saved as a Fireworks PNG).");
        FwNode root = null;
        List<FwNode> pages = new ArrayList<>();
        for (FwNode n : fw.tree) {
            if (n.tag.equals("MKB")) root = n;
            if (n.tag.equals("PDC")) pages.add(n);
        }
        if (root == null) throw new IOException("No Fireworks document found in this file.");
        if (pages.isEmpty()) pages.add(root);
        Map<String, FwNode> byId = new HashMap<>(), shared = new HashMap<>();
        List<FwNode> holders = new ArrayList<>(pages);
        holders.add(0, root);
        for (FwNode p : holders) {
            if (p.str("PID") != null && p != root) byId.put(p.str("PID"), p);
            FwNode lsm = p.get("LSM");
            if (lsm != null) for (FwNode lse : lsm.all("LSE")) shared.putIfAbsent(lse.str("UID"), lse);
        }
        return new SketchWriter(fw, root, pages, byId, shared);
    }

    /** Short summary, e.g. "2 pages, 3 artboards, 40 layers, 5 slices". */
    public String summary() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Integer> e : stats.entrySet()) b.append(b.length() > 0 ? ", " : "").append(e.getValue()).append(' ').append(e.getKey());
        return b.toString();
    }

    private void count(String k) { stats.merge(k, 1, Integer::sum); }

    private void note(String msg) { notes.add(path.isEmpty() ? msg : path + ": " + msg); }

    // ------------------------------------------------------------------ document

    private Map<String, Object> pagesAndArtboards;
    /** The artboard being built is the page and frame Fireworks flattened into the PNG. */
    private boolean flatHere;
    private BufferedImage flat;

    /** Fireworks' flattened page seen through the cached render's silhouette (for blends no format has). */
    private BufferedImage flatThrough(BufferedImage cache, int x0, int y0) {
        try {
            if (flat == null) flat = ImageIO.read(new java.io.ByteArrayInputStream(fw.pngBytes));
        } catch (IOException ex) { return null; }
        if (flat == null) return null;
        BufferedImage out = new BufferedImage(cache.getWidth(), cache.getHeight(), BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < cache.getHeight(); y++)
            for (int x = 0; x < cache.getWidth(); x++) {
                int a = cache.getRGB(x, y) >>> 24;
                int fx = x + x0, fy = y + y0;
                if (a == 0 || fx < 0 || fy < 0 || fx >= flat.getWidth() || fy >= flat.getHeight()) continue;
                int c = flat.getRGB(fx, fy);
                int fa = c >>> 24;
                out.setRGB(x, y, (Math.min(fa, Math.min(255, a * 4)) << 24) | (c & 0xffffff));
            }
        return out;
    }

    /** Image files referenced by the model ("images/x.png" -> PNG bytes). */
    public Map<String, byte[]> images() { return images; }

    /** Builds the Sketch pages (artboards, layers, symbol masters) without writing anything. */
    public List<Map<String, Object>> model(String baseName) {
        List<Map<String, Object>> sketchPages = new ArrayList<>();
        pagesAndArtboards = new LinkedHashMap<>();
        for (int i = 0; i < pages.size(); i++) {
            FwNode page = pages.get(i);
            currentPage = page;
            String pname = page.str("PGN") != null ? page.str("PGN") : pages.size() == 1 ? baseName : "Page " + (i + 1);
            Map<String, Object> sp = page(pname);
            List<Object> layers = list(sp, "layers");
            double w = page.num("WID", fw.width), h = page.num("HIT", fw.height);
            double ox = page.num("XLC", 0), oy = page.num("YLC", 0);
            int frames = frameCount(page);
            Map<String, Object> boards = new LinkedHashMap<>();
            boolean flatPage = pages.size() == 1 || i == Conversion.flatPage(root, pages, pagesById);
            for (int f = 0; f < frames; f++) {
                flatHere = flatPage && f == 0;
                String aname = frames > 1 ? pname + " – frame " + (f + 1) : pname;
                path = aname;
                Map<String, Object> ab = artboard(aname, f * (w + 100), 0, w, h, page.hex("BGC", 0));
                double[] m = {1, 0, 0, 1, -ox, -oy};
                FwNode lyl = page.get("LYL");
                List<Object> kids = list(ab, "layers");
                if (lyl != null) kids.addAll(layers(lyl, m, f, false));
                layers.add(ab);
                boards.put((String) ab.get("do_objectID"), obj("name", aname));
                if (flatHere) flatArtboardId = (String) ab.get("do_objectID");
                count("artboards");
            }
            pagesAndArtboards.put((String) sp.get("do_objectID"), obj("name", pname, "artboards", boards));
            sketchPages.add(sp);
            count("pages");
        }
        path = "";
        if (!masters.isEmpty()) {
            Map<String, Object> sym = page("Symbols");
            List<Object> layers = list(sym, "layers");
            double y = 0;
            Map<String, Object> boards = new LinkedHashMap<>();
            for (Map<String, Object> m : masters.values()) {
                m.remove("_bounds");
                Map<String, Object> fr = frameOf(m);
                fr.put("x", 0.0);
                fr.put("y", y);
                y += num(fr, "height") + 50;
                layers.add(m);
                boards.put((String) m.get("do_objectID"), obj("name", m.get("name")));
            }
            pagesAndArtboards.put((String) sym.get("do_objectID"), obj("name", "Symbols", "artboards", boards));
            sketchPages.add(sym);
        }
        return sketchPages;
    }

    public byte[] write(String baseName) throws IOException {
        List<Map<String, Object>> sketchPages = model(baseName);
        List<Object> refs = arr();
        for (Map<String, Object> p : sketchPages)
            refs.add(obj("_class", "MSJSONFileReference", "_ref_class", "MSImmutablePage", "_ref", "pages/" + p.get("do_objectID")));
        Map<String, Object> document = obj(
                "_class", "document", "do_objectID", uuid(),
                "assets", obj("_class", "assetCollection", "do_objectID", uuid(), "imageCollection", obj("_class", "imageCollection", "images", obj()),
                        "colorAssets", arr(), "gradientAssets", arr(), "images", arr(), "colors", arr(), "gradients", arr(), "exportPresets", arr()),
                "colorSpace", 1, "currentPageIndex", 0,
                "foreignLayerStyles", arr(), "foreignSymbols", arr(), "foreignTextStyles", arr(), "foreignSwatches", arr(),
                "layerStyles", obj("_class", "sharedStyleContainer", "do_objectID", uuid(), "objects", arr()),
                "layerTextStyles", obj("_class", "sharedTextStyleContainer", "do_objectID", uuid(), "objects", arr()),
                "sharedSwatches", obj("_class", "swatchContainer", "do_objectID", uuid(), "objects", arr()),
                "perDocumentLibraries", arr(),
                "pages", refs);
        Map<String, Object> created = obj("commit", "afterglow", "appVersion", "70.3", "build", 109109, "app", "com.bohemiancoding.sketch3",
                "compatibilityVersion", 99, "version", 136, "variant", "NONAPPSTORE");
        Map<String, Object> meta = obj("commit", "afterglow", "pagesAndArtboards", pagesAndArtboards, "version", 136, "compatibilityVersion", 99,
                "app", "com.bohemiancoding.sketch3", "autosaved", 0, "variant", "NONAPPSTORE", "created", created, "saveHistory", arr("NONAPPSTORE.109109"),
                "appVersion", "70.3", "build", 109109);
        Map<String, Object> user = obj("document", obj("pageListHeight", 110, "pageListCollapsed", 0));

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, "document.json", Json.write(document).getBytes(StandardCharsets.UTF_8));
            put(z, "meta.json", Json.write(meta).getBytes(StandardCharsets.UTF_8));
            put(z, "user.json", Json.write(user).getBytes(StandardCharsets.UTF_8));
            for (Map<String, Object> p : sketchPages) put(z, "pages/" + p.get("do_objectID") + ".json", Json.write(p).getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, byte[]> im : images.entrySet()) put(z, im.getKey(), im.getValue());
            if (fw.pngBytes != null) put(z, "previews/preview.png", fw.pngBytes);
        }
        return bos.toByteArray();
    }

    private static void put(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }

    private int frameCount(FwNode page) {
        FwNode exp = page.get("EXP");
        FwNode fnl = exp == null ? null : exp.get("FNL");
        int n = fnl == null ? 1 : Math.max(1, fnl.all("FNM").size());
        return Math.min(n, 100);
    }

    // ------------------------------------------------------------------ layers

    private List<Object> layers(FwNode lyl, double[] m, int frame, boolean inSymbol) {
        List<FwNode> lays = new ArrayList<>();
        for (FwNode n : lyl.children) {
            if (n.tag.equals("LAY")) lays.add(n);
            else if (n.tag.equals("LSA")) {
                FwNode lse = sharedLayers.get(n.str("UID"));
                if (lse != null && lse.get("LAY") != null) lays.add(lse.get("LAY"));
            } else if (n.tag.equals("MPL")) lays.add(n);
        }
        List<FwNode> web = new ArrayList<>();
        for (FwNode l : lays) if (l.bool("URL", false)) web.add(l);
        lays.removeAll(web);
        lays.addAll(web);
        List<Object> out = new ArrayList<>();
        for (FwNode lay : lays) {
            if (lay.tag.equals("MPL")) {
                FwNode master = pagesById.get(lay.str("PID"));
                if (master == null || master.get("LYL") == null) continue;
                List<FwNode> keep = new ArrayList<>();
                for (FwNode n : master.get("LYL").children) if (!(n.tag.equals("LAY") && n.bool("URL", false))) keep.add(n);
                List<Object> kids = layers(new FwNode("LYL", 'v', null, keep), m, 0, inSymbol);
                Map<String, Object> g = group(lay.str("LNM") != null ? lay.str("LNM") : "Master Page Layer", kids);
                FwNode vif = lay.get("VIF");
                if (vif != null && !vif.bool("VIS", true)) g.put("isVisible", false);
                out.add(g);
                continue;
            }
            Map<String, Object> g = layer(lay, m, frame, inSymbol);
            if (g != null) out.add(g);
        }
        return out;
    }

    private Map<String, Object> layer(FwNode lay, double[] m, int frame, boolean inSymbol) {
        String name = lay.str("LNM") != null ? lay.str("LNM") : "Layer";
        boolean web = lay.bool("URL", false);
        if (web && inSymbol) return null; // a button's hotspot: web-only
        String saved = path;
        path = path + "/" + name;
        List<Object> kids = new ArrayList<>();
        FwNode sub = lay.get("LYL");
        if (sub != null) kids.addAll(layers(sub, m, frame, inSymbol));
        FwNode cll = lay.get("CLL");
        boolean visible = true;
        if (cll != null) {
            List<FwNode> cels = cll.all("CEL");
            if (!cels.isEmpty()) {
                int f = Math.min(frame, cels.size() - 1);
                kids.addAll(elements(cels.get(f).get("ELM"), m));
                // Animation symbols placed in earlier frames are still playing in this one.
                for (int i = 0; i < f; i++) {
                    FwNode elm = cels.get(i).get("ELM");
                    if (elm == null) continue;
                    List<FwNode> ks = new ArrayList<>(elm.children);
                    Collections.reverse(ks);
                    for (FwNode e : ks)
                        if ("ALS".equals(e.tag) && e.num("ANN", 0) > f - i) {
                            Map<String, Object> l = symbolInstance(e, m, f - i);
                            if (l != null) kids.add(l);
                        }
                }
            }
            FwNode vif = lay.get("VIF");
            if (vif != null) {
                List<FwNode> vis = vif.all("VIS");
                if (!vis.isEmpty()) visible = "1".equals(vis.get(Math.min(frame, vis.size() - 1)).value);
            }
        }
        path = saved;
        Map<String, Object> g = group(name, kids);
        if (!visible && !web) g.put("isVisible", false);
        if (lay.bool("LCK", false)) g.put("isLocked", true);
        count("layers");
        return g;
    }

    private List<Object> elements(FwNode elm, double[] m) {
        List<Object> out = new ArrayList<>();
        if (elm == null) return out;
        List<FwNode> kids = new ArrayList<>(elm.children);
        Collections.reverse(kids); // ELM lists the top-most object first; Sketch lists bottom first
        for (FwNode e : kids) {
            if (!e.isContainer()) continue;
            Map<String, Object> l = element(e, m);
            if (l != null) out.add(l);
        }
        return out;
    }

    private Map<String, Object> element(FwNode e, double[] m) {
        String name = e.str("OBN");
        String saved = path;
        path = path + "/" + (name != null ? name : e.tag);
        try {
            List<String> issues = new ArrayList<>();
            Map<String, Object> l;
            switch (e.tag) {
                case "PTH": l = pathLayer(e, m, issues); count("shapes"); break;
                case "TXT": l = textLayer(e, m, issues); count("text layers"); break;
                case "GRP": l = groupLayer(e, m, issues); count("groups"); break;
                case "IMG": l = bitmapLayer(e, m, issues); count("bitmaps"); break;
                case "ALS": l = symbolInstance(e, m, 0); if (l == null) issues.add("symbol instance with a skew or 9-slice scaling"); break;
                case "URL": return slice(e, m);
                case "LSL": return layer(e, m, 0, false);
                default: l = null; issues.add("unknown object type " + e.tag);
            }
            if (l != null) {
                if (name != null) l.put("name", name);
                if (!e.bool("VIS", true)) l.put("isVisible", false);
                if (e.bool("LCK", false)) l.put("isLocked", true);
                Map<String, Object> style = style(l);
                if (style != null) {
                    double opa = e.num("OPA", 1000) / 1000.0;
                    int bm = blend(e.hex("BLD", 0));
                    String aff = forAffinity ? AFFINITY_BLEND.get((int) e.hex("BLD", 0)) : null;
                    if (nativeBlends != null) {
                        String nm = aff != null ? aff : bm >= 0 && bm < SKETCH_BLEND_NAMES.length ? SKETCH_BLEND_NAMES[bm] : null;
                        if (nm != null && !nativeBlends.contains(nm)) { aff = null; bm = -1; }
                    }
                    if (aff != null) { aff(l).put("blend", aff); if (bm < 0) bm = 0; }
                    if (bm < 0 && illustratorEffects && ILLUSTRATOR_NEAREST_BLEND.containsKey((int) e.hex("BLD", 0))) {
                        // Illustrator: editability first. A Fireworks-only mode becomes the nearest Illustrator mode
                        // (Average: Normal at half the opacity) instead of a picture.
                        int code = (int) e.hex("BLD", 0);
                        bm = ILLUSTRATOR_NEAREST_BLEND.get(code);
                        if (code == 30) opa *= 0.5;
                        note("blend mode " + code + " approximated by the nearest Illustrator mode (" + SKETCH_BLEND_NAMES[bm] + ")");
                    }
                    if (bm < 0) { issues.add("blend mode " + e.hex("BLD", 0)); bm = 0; }
                    style.put("contextSettings", obj("_class", "graphicsContextSettings", "blendMode", bm, "opacity", opa));
                    List<Object> adj = forAffinity && nativeAdjust && (e.tag.equals("PTH") || e.tag.equals("GRP") || e.tag.equals("ALS")
                            || e.tag.equals("IMG") && affinityImageAdjust(e.get("EFL"))) ? new ArrayList<>() : null;
                    effects(e.get("EFL"), style, m, issues, e.tag.equals("IMG"), adj, e.tag.equals("PTH"));
                    Object rc = style.remove("_skRecolor");
                    if (rc instanceof List && !((List<?>) rc).isEmpty()) {
                        List<Map<String, Object>> ps = new ArrayList<>();
                        for (Object o : (List<?>) rc) ps.add((Map<String, Object>) o);
                        if (hasPictures(l)) for (Map<String, Object> p : ps) issues.add(Effects.name(p));
                        else recolorTree(l, ColorAdjust.recolor(ps), true);
                    }
                    if (adj != null && !adj.isEmpty()) {
                        for (Object o : adj) {
                            Map<String, Object> a = (Map<String, Object>) o;
                            if ("colorFill".equals(a.get("type"))) a.put("layer", colorFillLayer(l, a));
                        }
                        aff(l).put("adjust", adj);
                    }
                }
            }
            if (l != null && issues.isEmpty() && style(l) != null && !list(style(l), "_aiEffects").isEmpty() && mode != SvgConverter.Mode.VECTOR) {
                // Illustrator draws a live effect from the art saved with it until the object is edited: give it
                // Fireworks' render of the object as that art (relative to the layer's frame), else what the
                // flattened page shows around it.
                FwNode cache = e.get("IMG");
                BufferedImage bi = cache == null ? null : bitmaps.build(cache);
                Map<String, Object> fr = frameOf(l);
                double bx = 0, by = 0;
                if (bi != null) { bx = cache.num("XLC", 0) + m[4]; by = cache.num("YLC", 0) + m[5]; }
                else if (flatHere && isIdentityish(m)) {
                    int pad = 24;
                    int x0 = (int) Math.floor(num(fr, "x") - pad), y0 = (int) Math.floor(num(fr, "y") - pad);
                    int x1 = (int) Math.ceil(num(fr, "x") + num(fr, "width") + pad), y1 = (int) Math.ceil(num(fr, "y") + num(fr, "height") + pad);
                    // A crop of the page also shows what lies above the object, drawn again on top of it in
                    // Illustrator (othello: the highlight over the piece came out twice as strong, CS6 round 42).
                    if (!illustratorEffects || !coveredAbove(e, new double[]{x0 - m[4], y0 - m[5], x1 - m[4], y1 - m[5]})) {
                        bi = flatRect(x0, y0, x1 - x0, y1 - y0);
                        bx = x0; by = y0;
                    }
                }
                boolean ownOpBlend = e.num("OPA", 1000) < 1000 || e.hex("BLD", 0) != 0;
                boolean solo = false;
                if ((bi == null || cache == null && ownOpBlend) && svgRenderer != null && isIdentityish(m)) {
                    // No render of the object itself (a crop of the page would show its opacity, blend and backdrop
                    // twice under Illustrator's style): draw it alone with its effects, as the SVG converter does.
                    BufferedImage own = soloRender(e, fr, m);
                    if (own != null) {
                        bi = own; solo = true;
                        bx = Math.floor(num(fr, "x") - SOLO_PAD); by = Math.floor(num(fr, "y") - SOLO_PAD);
                    }
                }
                // "flat": a crop of the finished page (backdrop included), drawn as is: no blend mode of its own.
                if (bi != null)
                    l.put("_aiRender", obj("_ref", image(bi), "x", bx - num(fr, "x"), "y", by - num(fr, "y"),
                            "width", (double) bi.getWidth(), "height", (double) bi.getHeight(), "flat", cache == null && !solo));
            }
            if (mode == SvgConverter.Mode.RASTER && issues.isEmpty() && !e.tag.equals("IMG") && e.get("IMG") != null) issues.add("raster mode");
            if (!issues.isEmpty()) {
                FwNode cache = e.get("IMG");
                BufferedImage bi = e.tag.equals("IMG") || mode == SvgConverter.Mode.VECTOR ? null : bitmaps.build(cache);
                boolean blendOnly = !issues.isEmpty() && issues.stream().allMatch(x -> x.startsWith("blend mode "));
                String renderName = "Fireworks render";
                if (bi != null && blendOnly && flatHere) {
                    // The blend needs the backdrop: show the flattened page through the object's silhouette.
                    BufferedImage ft = flatThrough(bi, (int) Math.round(cache.num("XLC", 0) + m[4]), (int) Math.round(cache.num("YLC", 0) + m[5]));
                    if (ft != null) {
                        bi = ft;
                        renderName = "Fireworks result (" + String.join(", ", issues) + ")";
                        if (l != null && style(l) != null) style(l).put("contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1));
                    }
                }
                double bx = cache == null ? 0 : cache.num("XLC", 0) + m[4], by = cache == null ? 0 : cache.num("YLC", 0) + m[5];
                if (bi == null && l != null && flatHere && mode != SvgConverter.Mode.VECTOR && !e.tag.equals("TXT")
                        && !e.tag.equals("IMG") && isIdentityish(m)) {
                    // No render of the object saved: take its area (plus room for blurs and glows) from the
                    // flattened page, which is what Fireworks drew there. A blend mode the format lacks needs only
                    // the object's own box.
                    Map<String, Object> fr = frameOf(l);
                    int pad = blendOnly ? 1 : 12;
                    int x0 = (int) Math.floor(num(fr, "x") - pad), y0 = (int) Math.floor(num(fr, "y") - pad);
                    int x1 = (int) Math.ceil(num(fr, "x") + num(fr, "width") + pad), y1 = (int) Math.ceil(num(fr, "y") + num(fr, "height") + pad);
                    BufferedImage ft = flatRect(x0, y0, x1 - x0, y1 - y0); // frames are artboard coordinates here, as is the flattened image
                    if (ft != null) {
                        bi = ft; bx = x0; by = y0;
                        renderName = "Fireworks result (" + String.join(", ", issues) + ")";
                    }
                }
                if (bi != null) {
                    Map<String, Object> bmp = bitmap(renderName, bi, bx, by);
                    // Fireworks' render of an object is drawn before its blend mode: blend the render the same way.
                    Map<String, Object> ls = l == null ? null : style(l), lcs = ls == null ? null : (Map<String, Object>) ls.get("contextSettings");
                    boolean ownRender = renderName.equals("Fireworks render");
                    if (!ownRender) lcs = null;
                    if (lcs != null && lcs.get("blendMode") instanceof Number && ((Number) lcs.get("blendMode")).intValue() != 0) {
                        Map<String, Object> bs = style(bmp);
                        if (bs != null) bs.put("contextSettings", obj("_class", "graphicsContextSettings", "blendMode", lcs.get("blendMode"), "opacity", 1));
                    }
                    Object lab = l == null || !(l.get("_aff") instanceof Map) ? null : ((Map<String, Object>) l.get("_aff")).get("blend");
                    if (lab != null && ownRender) aff(bmp).put("blend", lab);
                    List<Object> kids = new ArrayList<>();
                    boolean shown = l == null || !Boolean.FALSE.equals(l.get("isVisible"));
                    if (l != null) {
                        l.put("isVisible", false);
                        l.put("name", "editable (hidden)");
                        kids.add(l);
                    }
                    kids.add(bmp);
                    Map<String, Object> g = group(name != null ? name : e.tag, kids);
                    if (!e.bool("VIS", true) || !shown) g.put("isVisible", false);
                    if (!issues.equals(Collections.singletonList("raster mode")))
                        note((cache == null ? "taken from Fireworks' flattened image" : "drawn from Fireworks' render") + " because of "
                                + String.join("; ", issues) + " (editable copy kept hidden)");
                    count("objects drawn from Fireworks' render");
                    return g;
                }
                if (!issues.equals(Collections.singletonList("raster mode")))
                    note(String.join("; ", issues) + (mode == SvgConverter.Mode.VECTOR ? " (approximated: vector mode)" : " (no Fireworks render saved; approximated)"));
            }
            return l;
        } finally {
            path = saved;
        }
    }

    // ------------------------------------------------------------------ shapes

    private Map<String, Object> pathLayer(FwNode e, double[] m, List<String> issues) {
        FwNode pbl = e.get("PBL");
        FwNode pat0 = e.get("PAT");
        if (!forAffinity && !illustratorEffects && pat0 != null && pat0.get("FPL") == null && pat0.get("BPL") != null
                && !pat0.get("BPL").bool("BIA", true) && Paint.stroke(pat0, e).width <= 1) {
            // Hard 1-pixel strokes (Pencil): Fireworks fills the pixel right/below each point; Sketch centres the
            // line on the point and smears it over two pixels. Move the line onto the pixel centres.
            m = m.clone();
            m[4] += 0.5;
            m[5] += 0.5;
        }
        List<List<double[]>> contours = new ArrayList<>();
        List<Boolean> closed = new ArrayList<>();
        if (pbl != null) for (FwNode pbp : pbl.all("PBP")) {
            List<double[]> pts = new ArrayList<>();
            for (FwNode t : pbp.all("PBT")) {
                double x = t.num("XLC", 0), y = t.num("YLC", 0);
                double[] p = tf(m, x, y), in = tf(m, t.num("XPC", x), t.num("YPC", y)), out = tf(m, t.num("XSC", x), t.num("YSC", y));
                pts.add(new double[]{p[0], p[1], in[0], in[1], out[0], out[1]});
            }
            if (pts.isEmpty()) continue;
            contours.add(pts);
            closed.add(pbp.bool("ISC", false));
        }
        if (contours.isEmpty()) return null;
        FwNode pat = e.get("PAT");
        Map<String, Object> st = shapeStyle(e, pat, m, issues);
        if (!e.bool("EOF", true)) st.put("windingRule", 0);
        Map<String, Object> l;
        if (contours.size() == 1) {
            l = shapePath(contours.get(0), closed.get(0));
            String nat = isIdentityish(m) ? SvgConverter.nativeShape(e) : null;
            if (nat != null && nat.startsWith("<rect") && !nat.contains(" rx=")) l.put("_class", "rectangle");
            else if (nat != null && (nat.startsWith("<ellipse") || nat.startsWith("<circle"))) l.put("_class", "oval");
            if ("rectangle".equals(l.get("_class"))) { l.put("fixedRadius", 0); l.put("hasConvertedToNewRoundCorners", true); l.put("needsConvertionToNewRoundCorners", false); }
        } else {
            List<Object> kids = new ArrayList<>();
            for (int i = 0; i < contours.size(); i++) {
                Map<String, Object> sp = shapePath(contours.get(i), closed.get(i));
                sp.put("booleanOperation", i == 0 ? -1 : (e.bool("EOF", true) ? 3 : 0));
                sp.put("style", emptyStyle());
                kids.add(sp);
            }
            l = base("shapeGroup", "Path", 0, 0, 0, 0);
            l.put("hasClickThrough", false);
            l.put("windingRule", e.bool("EOF", true) ? 1 : 0);
            l.put("layers", kids);
            fitToChildren(l);
        }
        l.put("style", st);
        gradientFrame(st, frameOf(l));
        return l;
    }

    private static final int SOLO_PAD = 32;

    /** The object drawn alone (no opacity or blend of its own) with SOLO_PAD around its frame, or null. */
    private BufferedImage soloRender(FwNode e, Map<String, Object> fr, double[] m) {
        try {
            SvgConverter sc = new SvgConverter(fw, root, new SvgConverter.Options());
            sc.pagesById = pagesById;
            sc.sharedLayers = sharedLayers;
            double x0 = Math.floor(num(fr, "x") - SOLO_PAD), y0 = Math.floor(num(fr, "y") - SOLO_PAD);
            double x1 = Math.ceil(num(fr, "x") + num(fr, "width") + SOLO_PAD), y1 = Math.ceil(num(fr, "y") + num(fr, "height") + SOLO_PAD);
            // Frames are the element's own coordinates moved by m's translation.
            String svg = sc.solo(currentPage, e, x0 - m[4], y0 - m[5], x1 - x0, y1 - y0);
            return svgRenderer.apply(svg);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** The current page's objects in paint order (bottom first), frame 1, for {@link #coveredAbove}. */
    private List<FwNode> paintOrder;
    private FwNode paintOrderPage;

    private void paintOrder(FwNode lyl, List<FwNode> out) {
        if (lyl == null) return;
        for (FwNode n : lyl.children) {
            FwNode lay = n.tag.equals("LSA") ? (sharedLayers == null ? null : sharedLayers.get(n.str("UID"))) : n;
            if (lay != null && n.tag.equals("LSA")) lay = lay.get("LAY");
            if (lay == null || !lay.tag.equals("LAY") || lay.bool("URL", false)) continue;
            FwNode vif = lay.get("VIF");
            if (vif != null && !vif.bool("VIS", true)) continue;
            paintOrder(lay.get("LYL"), out);
            FwNode cll = lay.get("CLL");
            List<FwNode> cels = cll == null ? List.of() : cll.all("CEL");
            if (!cels.isEmpty()) paintElements(cels.get(0).get("ELM"), out);
        }
    }

    private static void paintElements(FwNode elm, List<FwNode> out) {
        if (elm == null) return;
        List<FwNode> list = new ArrayList<>(elm.children);
        java.util.Collections.reverse(list);
        for (FwNode c : list) {
            if (!c.isContainer()) continue;
            if (c.tag.equals("GRP") && c.get("ELM") != null && c.num("OPA", 1000) >= 1000 && c.hex("BLD", 0) == 0) paintElements(c.get("ELM"), out);
            else out.add(c);
        }
    }

    /** A bitmap object's bounds on the page (its matrix's corners when transformed), or null. */
    private double[] imageBounds(FwNode e) {
        BufferedImage bi = bitmaps.build(e);
        if (bi == null) return null;
        double x = e.num("XLC", 0), y = e.num("YLC", 0), w = bi.getWidth(), h = bi.getHeight();
        double[] c = {x, y, x + w, y, x, y + h, x + w, y + h};
        FwNode mtx = e.get("MTX");
        if (mtx != null) {
            double[] m = matrix(mtx);
            for (int k = 0; k < 8; k += 2) { double px = c[k], py = c[k + 1]; c[k] = m[0] * px + m[2] * py + m[4]; c[k + 1] = m[1] * px + m[3] * py + m[5]; }
        }
        double[] b = {c[0], c[1], c[0], c[1]};
        for (int k = 2; k < 8; k += 2) { b[0] = Math.min(b[0], c[k]); b[1] = Math.min(b[1], c[k + 1]); b[2] = Math.max(b[2], c[k]); b[3] = Math.max(b[3], c[k + 1]); }
        return b;
    }

    /** Whether an object painted after e (or inside it, for a group's own crop) overlaps r {x0, y0, x1, y1}. */
    private boolean coveredAbove(FwNode e, double[] r) {
        if (paintOrderPage != currentPage) {
            paintOrder = new ArrayList<>();
            paintOrder(currentPage.get("LYL"), paintOrder);
            paintOrderPage = currentPage;
        }
        List<FwNode> mine = new ArrayList<>();
        if (e.tag.equals("GRP") && e.get("ELM") != null) paintElements(e.get("ELM"), mine); else mine.add(e);
        int last = -1;
        for (FwNode x : mine) last = Math.max(last, paintOrder.indexOf(x));
        if (last < 0) return false;
        for (int i = last + 1; i < paintOrder.size(); i++) {
            FwNode q = paintOrder.get(i);
            double[] b = q.tag.equals("IMG") ? imageBounds(q) : SvgConverter.elementBounds(q);
            if (b == null) continue;   // symbol instances: not measured here
            if (!(b[0] < r[2] && b[2] > r[0] && b[1] < r[3] && b[3] > r[1])) continue;
            // A bitmap over most of the object is its picture, not a see-through overlay (mx-cert: drawing the
            // card alone made its edge and shadow worse, CS6 round 45).
            if (q.tag.equals("IMG")) {
                double fx0 = r[0] + 24, fy0 = r[1] + 24, fx1 = r[2] - 24, fy1 = r[3] - 24;
                double ov = Math.max(0, Math.min(b[2], fx1) - Math.max(b[0], fx0)) * Math.max(0, Math.min(b[3], fy1) - Math.max(b[1], fy0));
                if (ov > 0.5 * Math.max(1, (fx1 - fx0) * (fy1 - fy0))) continue;
            }
            if (seeThrough(q)) return true;
        }
        return false;
    }

    /**
     * Whether the crop shows the object under this one through it: own opacity or blend, or a gradient with
     * transparent stops. Opaque objects above hide the copy baked into the crop (CS6 round 44: drawing such
     * objects alone instead lost images in 2006-prototype and drew shadows too strong in mx-cert).
     */
    private boolean seeThrough(FwNode e) {
        if (e.num("OPA", 1000) < 1000 || e.hex("BLD", 0) != 0) return true;
        if (e.tag.equals("IMG")) {
            // soft edges (apacheicon's feather and wizard over the tag's glow): more than 1% part-transparent pixels
            BufferedImage bi = bitmaps.build(e);
            if (bi == null) return false;
            long part = 0, n = (long) bi.getWidth() * bi.getHeight();
            for (int y = 0; y < bi.getHeight(); y++) for (int x = 0; x < bi.getWidth(); x++) {
                int a = bi.getRGB(x, y) >>> 24;
                if (a > 0 && a < 255) part++;
            }
            return part * 100 > n;
        }
        FwNode pat = e.get("PAT"), fpl = pat == null ? null : pat.get("FPL"), fgl = fpl == null ? null : fpl.get("FGL");
        if (fgl != null) for (double[] st : Paint.stopList(fgl)) if ((((long) st[1]) >>> 24 & 0xff) < 255) return true;
        if (e.tag.equals("GRP") && e.get("ELM") != null)
            for (FwNode c : e.get("ELM").children) if (c.isContainer() && seeThrough(c)) return true;
        return false;
    }

    private static boolean isIdentityish(double[] m) { return m[0] == 1 && m[1] == 0 && m[2] == 0 && m[3] == 1; }

    /** A Sketch shape path: points normalised to the frame (the anchor and handle bounds). */
    private Map<String, Object> shapePath(List<double[]> pts, boolean closed) {
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        int n = pts.size();
        for (int i = 0; i < n; i++) {
            double[] p = pts.get(i);
            boolean useIn = closed || i > 0, useOut = closed || i < n - 1;
            for (int k = 0; k < 6; k += 2) {
                if (k == 2 && !useIn || k == 4 && !useOut) continue;
                x0 = Math.min(x0, p[k]); x1 = Math.max(x1, p[k]);
                y0 = Math.min(y0, p[k + 1]); y1 = Math.max(y1, p[k + 1]);
            }
        }
        if (x1 - x0 < 1e-3) { x0 -= 0.5; x1 += 0.5; }
        if (y1 - y0 < 1e-3) { y0 -= 0.5; y1 += 0.5; }
        double w = x1 - x0, h = y1 - y0;
        List<Object> cps = new ArrayList<>();
        for (double[] p : pts) {
            boolean hasTo = Math.abs(p[2] - p[0]) > 1e-6 || Math.abs(p[3] - p[1]) > 1e-6;
            boolean hasFrom = Math.abs(p[4] - p[0]) > 1e-6 || Math.abs(p[5] - p[1]) > 1e-6;
            cps.add(obj("_class", "curvePoint", "cornerRadius", 0, "cornerStyle", 0,
                    "curveFrom", pt((p[4] - x0) / w, (p[5] - y0) / h), "curveTo", pt((p[2] - x0) / w, (p[3] - y0) / h),
                    "hasCurveFrom", hasFrom, "hasCurveTo", hasTo, "curveMode", hasFrom || hasTo ? 4 : 1,
                    "point", pt((p[0] - x0) / w, (p[1] - y0) / h)));
        }
        Map<String, Object> l = base("shapePath", "Path", x0, y0, w, h);
        l.put("edited", true);
        l.put("isClosed", closed);
        l.put("pointRadiusBehaviour", 1);
        l.put("points", cps);
        return l;
    }

    private Map<String, Object> shapeStyle(FwNode e, FwNode pat, double[] m, List<String> issues) {
        Map<String, Object> st = emptyStyle();
        List<Object> fills = list(st, "fills"), borders = list(st, "borders");
        if (pat != null) {
            Map<String, Object> f = fill(pat, e, m, issues);
            if (f != null) fills.add(f);
            Paint.Stroke s = Paint.stroke(pat, e);
            if (s.width > 0 && !s.color.equals("none")) {
                // A dotted stroke is a native round-cap dash pattern in Sketch, Illustrator and Affinity: kept editable there
                // (the dots' soft edge is left out); SVG and PDF still use Fireworks' picture.
                boolean dotted = s.issue != null && s.issue.startsWith("dotted stroke");
                if (s.issue != null && !dotted) issues.add(s.issue);
                if (s.softness > 0.05 && s.width > 2 && !dotted) issues.add("soft brush edge");
                if (s.sensitive() && e.get("PCL") != null) issues.add("pressure-sensitive stroke");
                if (s.aspect < 0.999 || s.angle != 0) if (s.width >= 3) issues.add("shaped brush tip");
                long bcl = pat.hex("BCL", 0xff000000L);
                double scale = Math.sqrt(Math.abs(m[0] * m[3] - m[1] * m[2]));
                borders.add(obj("_class", "border", "isEnabled", true, "color", color(bcl, s.opacity / Math.max(1e-6, Svg.alpha(bcl))),
                        "fillType", 0, "position", s.placement == 0 ? 1 : s.placement == 2 ? 2 : 0, "thickness", s.width * scale,
                        "contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1),
                        "gradient", defaultGradient()));
                List<Object> dash = arr();
                if (s.dash != null) for (String d : s.dash.split(" ")) if (!d.isEmpty()) dash.add(Double.parseDouble(d) * scale);
                st.put("borderOptions", obj("_class", "borderOptions", "isEnabled", true, "dashPattern", dash,
                        "lineCapStyle", s.square ? 2 : 1, "lineJoinStyle", s.square ? 0 : 1));
            }
            FwNode fpl = pat.get("FPL");
            if (fpl != null && fpl.hex("FET", 1) != 0 && fpl.hex("FEF", 0) > 0) {
                // Illustrator: a Feather live effect (first, so later effects see the feathered shape).
                if (illustratorEffects)
                    list(st, "_aiEffects").add(0, obj("type", "feather", "radius", fpl.hex("FEF", 0) * Math.sqrt(Math.abs(m[0] * m[3] - m[1] * m[2]))));
                else issues.add("feathered edge");
            }
        }
        return st;
    }

    private Map<String, Object> fill(FwNode pat, FwNode e, double[] m, List<String> issues) {
        FwNode fpl = pat.get("FPL");
        if (fpl == null) return null;
        String cat = fpl.str("CAT");
        if (cat == null) cat = "fc_Solid";
        long fcl = pat.hex("FCL", 0xff000000L);
        Map<String, Object> f = obj("_class", "fill", "isEnabled", true, "color", color(fcl, 1), "fillType", 0,
                "noiseIndex", 0, "noiseIntensity", 0, "patternFillType", 1, "patternTileScale", 1,
                "contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1), "gradient", defaultGradient());
        boolean textured = fpl.hex("FTB", 0) > 0 && !e.tag.equals("TXT");
        FwNode fgl = fpl.get("FGL");
        boolean nativeGrad = cat.equals("fc_Linear") || cat.equals("fc_Radial") || cat.equals("fc_Circular");
        if (cat.equals("fc_Solid") && !textured) return f;
        if (cat.equals("fc_WebDither")) { issues.add("web-dither fill"); return f; }
        // Contour gradients follow the outline (not modelled; drawn as rectangular otherwise): Sketch takes them
        // from the flattened page too.
        boolean procedural = cat.equals("fc_Satin") || cat.equals("fc_Folds") || cat.equals("fc_Waves")
                || cat.equals("fc_ContourGrad") && !forAffinity && !illustratorEffects;
        if (procedural && flatHere && isIdentityish(m) && !e.tag.equals("TXT")) {
            // Not modelled: take the pixels from the flattened page (see flatFill).
            f.put("_raster", new Object[]{pat, e, m.clone(), true});
            return f;
        }
        if (!cat.equals("fc_Solid") && !cat.equals("fc_Pattern") && fgl == null) { issues.add("fill type " + cat.replace("fc_", "")); return f; }
        if (cat.equals("fc_Pattern") && (fpl.get("FPT") == null || bitmaps.build(fpl.get("FPT").get("IMG")) == null)) { issues.add("pattern fill"); return f; }
        if (nativeGrad && !textured) {
            double sx = e.num("PSX", 0), sy = e.num("PSY", 0);
            double[] s = tf(m, sx, sy), en = tf(m, e.num("PEX", sx + 1), e.num("PEY", sy));
            List<double[]> sl = Paint.stopList(fgl);
            if (cat.equals("fc_Linear") && Math.hypot(en[0] - s[0], en[1] - s[1]) < 1e-6 && !sl.isEmpty()) {
                // handles on top of each other: Fireworks fills with the first stop's colour
                f.put("color", color((long) sl.get(0)[1], 1));
                return f;
            }
            List<Object> stops = arr();
            for (double[] st : Paint.stopList(fgl)) stops.add(obj("_class", "gradientStop", "color", color((long) st[1], 1), "position", st[0]));
            boolean linear = cat.equals("fc_Linear");
            Map<String, Object> g = obj("_class", "gradient", "elipseLength", 1, "from", pt(s[0], s[1]), "to", pt(en[0], en[1]),
                    "gradientType", linear ? 0 : 1, "stops", stops);
            g.put("absolute", true); // normalised to the layer's frame by finishFills()
            f.put("fillType", 1);
            f.put("gradient", g);
            return f;
        }
        if (e.tag.equals("TXT")) { issues.add("fill type " + cat.replace("fc_", "") + " on text"); return f; }
        // Everything else (other gradient shapes, pattern fills, textures) becomes an image fill computed the
        // way Fireworks does, once the layer's frame is known.
        f.put("_raster", new Object[]{pat, e, m.clone(), flatHere});
        if (cat.equals("fc_Conical") && !textured && !forAffinity && !illustratorEffects && SKETCH_CONE) {
            // Sketch's angular gradient (always centred, starting at 3 o'clock, clockwise) when the cone's
            // centre is the frame's centre: gradientFrame() decides once the frame is known.
            double sx = e.num("PSX", 0), sy = e.num("PSY", 0);
            double[] s0 = tf(m, sx, sy), e0 = tf(m, e.num("PEX", sx + 1), e.num("PEY", sy));
            f.put("_cone", new Object[]{s0, e0, Paint.stopList(fgl), Math.abs(m[0] * m[3] - m[1] * m[2])});
        }
        return f;
    }

    /** Fireworks gradient value t (0-1) at a document point, by gradient type (measured on CS6). */
    private static double gradT(String cat, double x, double y, double sx, double sy, double ax, double ay, double bx, double by) {
        double px = x - sx, py = y - sy;
        if (cat.equals("fc_Radial") || cat.equals("fc_Circular")) {
            double r = Math.hypot(ax, ay);
            return r == 0 ? 0 : Math.min(1, Math.hypot(px, py) / r);
        }
        if (Math.abs(ax * by - ay * bx) < 1e-9) { bx = -ay; by = ax; }
        double det = ax * by - ay * bx;
        if (Math.abs(det) < 1e-12) return 0;
        double u = (px * by - py * bx) / det, v = (ax * py - ay * px) / det;
        switch (cat) {
            case "fc_Linear": {
                double l2 = ax * ax + ay * ay;
                return l2 == 0 ? 0 : Math.max(0, Math.min(1, (px * ax + py * ay) / l2));
            }
            case "fc_Bars": { double l2 = ax * ax + ay * ay; return reflect(Math.abs((px * ax + py * ay) / Math.max(1e-12, l2))); }
            case "fc_Rectangular": case "fc_ContourGrad": return Math.min(1, Math.max(Math.abs(u), Math.abs(v)));
            case "fc_Conical": {
                double a = Math.atan2(py, px) - Math.atan2(ay, ax);
                a = Math.abs(Math.toDegrees(Math.atan2(Math.sin(a), Math.cos(a))));
                return a / 180;
            }
            case "fc_Pinch": return reflect(Math.abs(u * v));
            case "fc_Ripple": return reflect(Math.hypot(u, v));
            default: return Math.min(1, Math.hypot(u, v)); // elliptical and the rest
        }
    }

    private static double reflect(double t) {
        t = t % 2;
        return t > 1 ? 2 - t : t;
    }

    /** Pixels of a non-native fill over the frame (artboard coordinates), in Fireworks' own colours. */
    /** The Fireworks PNG itself (its pixels are the flattened page). */
    public byte[] flatPng() { return fw.pngBytes; }

    /** A rectangle of the flattened page (document pixels), clipped to it; null when nothing is left. */
    private BufferedImage flatRect(int x0, int y0, int w, int h) {
        try {
            if (flat == null) flat = ImageIO.read(new java.io.ByteArrayInputStream(fw.pngBytes));
        } catch (java.io.IOException ex) { return null; }
        if (flat == null) return null;
        int ax = Math.max(0, x0), ay = Math.max(0, y0);
        int bx = Math.min(flat.getWidth(), x0 + w), by = Math.min(flat.getHeight(), y0 + h);
        if (bx <= ax || by <= ay) return null;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = ay; y < by; y++)
            for (int x = ax; x < bx; x++) out.setRGB(x - x0, y - y0, flat.getRGB(x, y));
        return out;
    }

    /**
     * Satin, Folds and Waves gradients are procedural patterns that are not modelled: on the page the flattened
     * image belongs to, the fill is that image over the frame (the shape still clips it).
     */
    private BufferedImage flatFill(FwNode pat, double[] m, double fx, double fy, double fwid, double fh) {
        FwNode fpl = pat.get("FPL");
        String cat = fpl == null ? null : fpl.str("CAT");
        if (!"fc_Satin".equals(cat) && !"fc_Folds".equals(cat) && !"fc_Waves".equals(cat)
                && !("fc_ContourGrad".equals(cat) && !forAffinity && !illustratorEffects)) return null;
        if (!isIdentityish(m)) return null;
        try {
            if (flat == null) flat = ImageIO.read(new java.io.ByteArrayInputStream(fw.pngBytes));
        } catch (java.io.IOException ex) { return null; }
        if (flat == null) return null;
        int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
        int w = (int) Math.max(1, Math.ceil(fwid)), h = (int) Math.max(1, Math.ceil(fh));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int X = x0 + x, Y = y0 + y;
                if (X >= 0 && Y >= 0 && X < flat.getWidth() && Y < flat.getHeight()) out.setRGB(x, y, flat.getRGB(X, Y));
            }
        count("fills from the flattened image");
        return out;
    }

    private BufferedImage rasterFill(FwNode pat, FwNode e, double[] m, double fx, double fy, double fw, double fh) {
        FwNode fpl = pat.get("FPL");
        String cat = fpl.str("CAT") == null ? "fc_Solid" : fpl.str("CAT");
        long fcl = pat.hex("FCL", 0xff000000L);
        double scale = Math.max(1, Math.min(4, 2048 / Math.max(fw, fh))) ;
        scale = Math.min(scale, fpl.hex("FTB", 0) > 0 ? Math.max(1, texScale) : 1);
        int w = (int) Math.max(1, Math.ceil(fw * scale)), h = (int) Math.max(1, Math.ceil(fh * scale));
        double[] inv = invert(m);
        FwNode fgl = fpl.get("FGL");
        double sx = e.num("PSX", 0) + 0.5, sy = e.num("PSY", 0) + 0.5;
        double ax = e.num("PEX", sx - 0.5 + 1) + 0.5 - sx, ay = e.num("PEY", sy - 0.5) + 0.5 - sy;
        double bx = e.num("PFX", sx - 0.5) + 0.5 - sx, by = e.num("PFY", sy - 0.5 + 1) + 0.5 - sy;
        BufferedImage patImg = null;
        double pux = 0, puy = 0, pvx = 0, pvy = 0;
        if (cat.equals("fc_Pattern")) {
            patImg = bitmaps.build(fpl.get("FPT").get("IMG"));
            double ps = e.num("PSX", 0), pt = e.num("PSY", 0);
            sx = ps; sy = pt;
            pux = e.num("PEX", ps + patImg.getWidth()) - ps; puy = e.num("PEY", pt) - pt;
            pvx = -(e.num("PFX", ps) - ps); pvy = -(e.num("PFY", pt - patImg.getHeight()) - pt);
        }
        BufferedImage tex = null;
        double amount = fpl.hex("FTB", 0) / 1000.0;
        if (amount > 0) {
            FwNode txf = pat.get("TXF");
            tex = txf == null ? null : bitmaps.build(txf.get("MSK"));
        }
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
            double X = fx + (i + 0.5) / scale, Y = fy + (j + 0.5) / scale;
            double[] q = tf(inv, X, Y); // Fireworks document coordinates
            int argb;
            if (patImg != null) {
                double det = pux * pvy - puy * pvx;
                double px = q[0] - sx, py = q[1] - sy;
                double u = (px * pvy - py * pvx) / det, v = (pux * py - puy * px) / det;
                int pw = patImg.getWidth(), ph = patImg.getHeight();
                int ii = Math.floorMod((int) Math.floor(u * pw), pw), jj = Math.floorMod((int) Math.floor(v * ph), ph);
                argb = patImg.getRGB(ii, jj);
                long a = Math.round(((argb >>> 24) & 0xff) * Svg.alpha(fcl));
                argb = (int) ((a << 24) | (argb & 0xffffff));
            } else if (fgl != null && !cat.equals("fc_Solid")) {
                argb = Paint.argbAt(fgl, gradT(cat, q[0] - 0.5 + 0.5, q[1], sx, sy, ax, ay, bx, by));
            } else argb = (int) fcl;
            if (tex != null) {
                int g = tex.getRGB(Math.floorMod((int) Math.floor(q[0] * texScale), tex.getWidth()), Math.floorMod((int) Math.floor(q[1] * texScale), tex.getHeight())) & 0xff;
                double k = amount * (1 - g / 255.0);
                if (fpl.hex("FSM", 2) == 1) {
                    // "Transparent" texture: the fill fades where the texture is dark (texture-fill texD cells).
                    long a = Math.round(((argb >>> 24) & 0xff) * (1 - k));
                    argb = (int) ((a << 24) | (argb & 0xffffff));
                } else {
                    int r = (argb >> 16) & 0xff, gg = (argb >> 8) & 0xff, b = argb & 0xff;
                    r = (int) Math.round(r + (255 - r) * k); gg = (int) Math.round(gg + (255 - gg) * k); b = (int) Math.round(b + (255 - b) * k);
                    argb = (argb & 0xff000000) | (r << 16) | (gg << 8) | b;
                }
            }
            out.setRGB(i, j, argb);
        }
        return out;
    }

    private static double[] invert(double[] m) {
        double det = m[0] * m[3] - m[1] * m[2];
        if (Math.abs(det) < 1e-12) return new double[]{1, 0, 0, 1, -m[4], -m[5]};
        double a = m[3] / det, b = -m[1] / det, c = -m[2] / det, d = m[0] / det;
        return new double[]{a, b, c, d, -(a * m[4] + c * m[5]), -(b * m[4] + d * m[5])};
    }

    /**
     * Gradient handles were written in artboard coordinates; Sketch wants them relative to the layer's frame.
     * Image fills are computed here too, over the frame.
     */
    @SuppressWarnings("unchecked")
    private void gradientFrame(Map<String, Object> style, Map<String, Object> frame) {
        double x = num(frame, "x"), y = num(frame, "y"), w = Math.max(1e-6, num(frame, "width")), h = Math.max(1e-6, num(frame, "height"));
        for (String k : new String[]{"fills", "borders"}) {
            Object o = style.get(k);
            if (!(o instanceof List)) continue;
            for (Object f : (List<Object>) o) {
                Object[] cone = (Object[]) ((Map<String, Object>) f).remove("_cone");
                Object[] r = (Object[]) ((Map<String, Object>) f).remove("_raster");
                if (r != null && cone != null) {
                    Map<String, Object> g = angular(cone, x, y, w, h);
                    if (g != null) {
                        ((Map<String, Object>) f).put("fillType", 1);
                        ((Map<String, Object>) f).put("gradient", g);
                        continue;
                    }
                }
                if (r != null) {
                    BufferedImage bi = Boolean.TRUE.equals(r[3]) ? flatFill((FwNode) r[0], (double[]) r[2], x, y, w, h) : null;
                    if (bi == null) bi = rasterFill((FwNode) r[0], (FwNode) r[1], (double[]) r[2], x, y, w, h);
                    Map<String, Object> fm = (Map<String, Object>) f;
                    fm.put("fillType", 4);
                    fm.put("patternFillType", 2);
                    fm.put("image", obj("_class", "MSJSONFileReference", "_ref_class", "MSImageData", "_ref", image(bi)));
                    count("image fills");
                    continue;
                }
                Map<String, Object> g = (Map<String, Object>) ((Map<String, Object>) f).get("gradient");
                if (g == null || g.remove("absolute") == null) continue;
                double[] a = parsePt((String) g.get("from")), b = parsePt((String) g.get("to"));
                if (forAffinity) // pixels from the frame's corner, and the true ellipse ratio
                    g.put("_aff", obj("from", arr(a[0] - x, a[1] - y), "to", arr(b[0] - x, b[1] - y), "ratio", g.get("elipseLength")));
                g.put("from", pt((a[0] - x) / w, (a[1] - y) / h));
                g.put("to", pt((b[0] - x) / w, (b[1] - y) / h));
                // Sketch measures the ellipse's second axis in the frame's unit square.
                if (((Number) g.get("gradientType")).intValue() == 1) {
                    double re = Math.hypot(b[0] - a[0], b[1] - a[1]), rn = Math.hypot((b[0] - a[0]) / w, (b[1] - a[1]) / h);
                    double el = ((Number) g.get("elipseLength")).doubleValue();
                    double ux = -(b[1] - a[1]) / Math.max(1e-9, re), uy = (b[0] - a[0]) / Math.max(1e-9, re);
                    double second = el * re, sn = Math.hypot(ux * second / w, uy * second / h);
                    g.put("elipseLength", rn > 0 ? sn / rn : 1);
                }
            }
        }
    }

    /**
     * A Fireworks cone gradient (t = angle from the start->end direction / 180, so mirrored about it) as Sketch's
     * angular gradient, or null when Sketch can't place it (centre off the frame's centre, or a non-square frame).
     * t is linear in the angle between the stops' angles, so stops there make it exact.
     */
    private static Map<String, Object> angular(Object[] cone, double x, double y, double w, double h) {
        double[] s = (double[]) cone[0], e = (double[]) cone[1];
        List<double[]> fs = (List<double[]>) cone[2];
        if (fs == null || fs.isEmpty()) return null;
        if (Math.abs(w - h) > 0.02 * Math.max(w, h)) return null;
        if (Math.abs(s[0] - (x + w / 2)) > 1 || Math.abs(s[1] - (y + h / 2)) > 1) return null;
        double a0 = Math.toDegrees(Math.atan2(e[1] - s[1], e[0] - s[0]));
        java.util.TreeSet<Double> pos = new java.util.TreeSet<>(List.of(0.0, 1.0));
        for (double[] st : fs) for (int sg : new int[]{1, -1}) {
            double p = ((a0 + sg * 180 * st[0]) / 360) % 1;
            if (p < 0) p += 1;
            pos.add(p);
        }
        List<Object> stops = arr();
        for (double p : pos) {
            double d = Math.abs(p * 360 - a0) % 360;
            if (d > 180) d = 360 - d;
            stops.add(obj("_class", "gradientStop", "color", color(gradientColor(fs, d / 180), 1), "position", p));
        }
        return obj("_class", "gradient", "elipseLength", 0, "from", "{0.5, 0.5}", "to", "{1, 0.5}", "gradientType", 2, "stops", stops);
    }

    /** Colour (ARGB) of a stop list ({position, argb}) at t, interpolated per channel. */
    private static long gradientColor(List<double[]> fs, double t) {
        if (t <= fs.get(0)[0]) return (long) fs.get(0)[1];
        for (int i = 0; i + 1 < fs.size(); i++) {
            double[] a = fs.get(i), b = fs.get(i + 1);
            if (t <= b[0]) {
                double u = b[0] > a[0] ? (t - a[0]) / (b[0] - a[0]) : 0;
                long ca = (long) a[1], cb = (long) b[1], out = 0;
                for (int sh = 0; sh <= 24; sh += 8) {
                    double va = ca >> sh & 255, vb = cb >> sh & 255;
                    out |= (Math.round(va + u * (vb - va)) & 255) << sh;
                }
                return out;
            }
        }
        return (long) fs.get(fs.size() - 1)[1];
    }

    // ------------------------------------------------------------------ effects and blend modes

    private void effects(FwNode efl, Map<String, Object> style, double[] m, List<String> issues, boolean baked, List<Object> adjust, boolean shape) {
        if (efl == null) return;
        boolean adjustOnly = true;   // Affinity adjustments apply before layer effects: only a leading run of them is native
        double scale = Math.sqrt(Math.abs(m[0] * m[3] - m[1] * m[2]));
        List<Object> shadows = list(style, "shadows"), inner = list(style, "innerShadows");
        for (FwNode eps : efl.all("EPS")) {
            Map<String, Object> p = Effects.params(eps);
            if (Effects.isFalse(p.get("EffectIsVisible"))) continue;
            String moa = String.valueOf(p.get("EffectMoaID")).toLowerCase(Locale.ROOT);
            String nm = Effects.name(p);
            if (adjust != null && adjustOnly && affinityAdjust(moa, p, adjust, shape)) continue;
            if (illustratorEffects && !baked && adjustOnly && ColorAdjust.supports(moa, p)) {
                // Illustrator has no live colour adjustments: the .ai writer applies them to the object's own
                // colours (fills, strokes, gradients, effect colours and images inside it), which stay editable.
                list(style, "_aiRecolor").add(p);
                continue;
            }
            if (SKETCH_RECOLOR && !illustratorEffects && !forAffinity && nativeEffects && !baked && adjustOnly && ColorAdjust.supports(moa, p)) {
                // Sketch has no live colour adjustments for vectors: element() applies a leading run of them to the
                // object's own colours (exact, and they stay editable), or falls back if it holds pictures.
                list(style, "_skRecolor").add(p);
                continue;
            }
            adjustOnly = false;
            if (illustratorEffects && illustratorEffect(moa, p, style, scale)) continue;
            if (!nativeEffects && !(baked && ColorAdjust.supports(moa, p))) { issues.add(nm); continue; }
            switch (moa) {
                case Effects.DROP_SHADOW:
                case Effects.INNER_SHADOW: {
                    if (moa.equals(Effects.DROP_SHADOW) && Effects.d(p, "ShadowType", 0) == 1) { issues.add(nm + " (knock out)"); break; }
                    Object[] col = Svg.effectColor(Effects.s(p, "ShadowColor"), 1);
                    double[] o = Effects.offset(p, 1);
                    Map<String, Object> sh = shadow(moa.equals(Effects.DROP_SHADOW) ? "shadow" : "innerShadow", (String) col[0], (Double) col[1],
                            Effects.d(p, "ShadowBlur", 4) * scale, o[0] * scale, o[1] * scale, 0);
                    (moa.equals(Effects.DROP_SHADOW) ? shadows : inner).add(sh);
                    break;
                }
                case Effects.BEVEL_FAMILY: {
                    int bt = (int) Effects.d(p, "BevelType", 0);
                    if (bt != 4 && forAffinity && affinityBevel(p)) {
                        // Affinity's Bevel/Emboss layer effect (direct .af and script): editable, close to Fireworks' look.
                        Map<String, Object> bv = obj("type", bt == 0 ? "inner" : bt == 1 ? "outer" : "emboss", "invert", bt == 3,
                                "radius", Effects.d(p, "BevelWidth", 10) * scale, "soften", Effects.d(p, "MaskSoftness", 0) * scale,
                                "contrast", Effects.d(p, "BevelContrast", 75) / 100.0, "lightAngle", Effects.d(p, "LightAngle", 135),
                                "slope", (int) Effects.d(p, "SlopeType", 0));
                        if (bt == 1) {
                            // Fireworks fills the outer bevel band with OuterBevelColor: an Outline effect under the bevel.
                            Object[] oc = Svg.effectColor(Effects.s(p, "OuterBevelColor"), 1);
                            bv.put("frame", color(0xff000000L | Long.parseLong(((String) oc[0]).substring(1), 16), (Double) oc[1]));
                        }
                        list(style, "_affBevels").add(bv);
                        break;
                    }
                    if (bt == 0 && !forAffinity && Effects.d(p, "ButtonState", 0) == 0 && SKETCH_BEVEL) {
                        // Sketch: an inner bevel as two inner shadows, white on the edges facing the light and black
                        // on the others (Fireworks at contrast 75: about 36% white, 47% black), editable in Sketch.
                        double w = Effects.d(p, "BevelWidth", 10) * scale, k = Effects.d(p, "BevelContrast", 75) / 75.0;
                        double a = Math.toRadians(Effects.d(p, "LightAngle", 135));
                        double dx = -Math.cos(a) * w * Math.sqrt(2), dy = Math.sin(a) * w * Math.sqrt(2);
                        double blur = Effects.d(p, "MaskSoftness", 0) * scale + 1;
                        inner.add(shadow("innerShadow", "#ffffff", Math.min(1, 0.36 * k), blur, dx, dy, 0));
                        inner.add(shadow("innerShadow", "#000000", Math.min(1, 0.47 * k), blur, -dx, -dy, 0));
                        break;
                    }
                    if (bt != 4) { issues.add(nm); break; }
                    Object[] col = Svg.effectColor(Effects.s(p, "OuterBevelColor"), 1);
                    double op = Effects.d(p, "BevelContrast", 75) / 100.0 * (Double) col[1]; // with the colour's own alpha
                    double width = Effects.d(p, "GlowWidth", 4) + Effects.d(p, "GlowStartDistance", 0);
                    shadows.add(shadow("shadow", (String) col[0], op, Effects.d(p, "MaskSoftness", 4) * scale, 0, 0, width * scale));
                    break;
                }
                case Effects.INNER_GLOW: {
                    Object[] col = Svg.effectColor(Effects.s(p, "OuterBevelColor"), 1);
                    double op = Effects.d(p, "BevelContrast", 75) / 100.0 * (Double) col[1]; // with the colour's own alpha
                    inner.add(shadow("innerShadow", (String) col[0], op, Effects.d(p, "MaskSoftness", 4) * scale, 0, 0, Effects.d(p, "GlowWidth", 4) * scale));
                    break;
                }
                case Effects.GAUSSIAN:
                case Effects.BLUR:
                case Effects.BLUR_MORE: {
                    double r = moa.equals(Effects.GAUSSIAN) ? Effects.d(p, "gaussian_blur_radius", 1) : moa.equals(Effects.BLUR) ? 0.6 : 1.2;
                    style.put("blur", obj("_class", "blur", "isEnabled", true, "center", "{0.5, 0.5}", "motionAngle", 0, "radius", r * scale,
                            "saturation", 1, "type", 0));
                    break;
                }
                default:
                    if (baked && ColorAdjust.supports(moa, p)) break; // already applied to the bitmap's pixels
                    issues.add(nm);
            }
        }
    }

    /**
     * An Illustrator live effect for a Fireworks effect, added to style "_aiEffects" in Fireworks' order. The .ai
     * writer puts a solid-filled path's fill into the art style with the effects; any other object (text, groups,
     * stroked or gradient paths, bitmaps) gets them on a group around it.
     */
    private boolean illustratorEffect(String moa, Map<String, Object> p, Map<String, Object> style, double scale) {
        Map<String, Object> fx;
        switch (moa) {
            case Effects.DROP_SHADOW: {
                if (Effects.d(p, "ShadowType", 0) == 1) return false; // knock out
                Object[] col = Svg.effectColor(Effects.s(p, "ShadowColor"), 1);
                double[] o = Effects.offset(p, 1);
                fx = obj("type", "dropShadow", "color", col[0], "opacity", col[1], "blur", Effects.d(p, "ShadowBlur", 4) * scale,
                        "dx", o[0] * scale, "dy", o[1] * scale);
                break;
            }
            case Effects.INNER_SHADOW: {
                // Illustrator has no inner shadow: the closest live effect is a dark Inner Glow (Multiply) from the
                // edges. It loses the offset, but only once the object is edited: until then Illustrator shows the
                // saved Fireworks render.
                Object[] col = Svg.effectColor(Effects.s(p, "ShadowColor"), 1);
                double[] o = Effects.offset(p, 1);
                fx = obj("type", "innerGlow", "color", col[0], "opacity", col[1], "blend", 1,
                        "width", 0.5 * Math.hypot(o[0], o[1]) * scale, "soft", Effects.d(p, "ShadowBlur", 4) * scale);
                break;
            }
            case Effects.BEVEL_FAMILY: {
                if ((int) Effects.d(p, "BevelType", 0) != 4) return false;
                Object[] col = Svg.effectColor(Effects.s(p, "OuterBevelColor"), 1);
                fx = obj("type", "outerGlow", "color", col[0], "opacity", Effects.d(p, "BevelContrast", 75) / 100.0 * (Double) col[1],
                        "width", (Effects.d(p, "GlowWidth", 4) + Effects.d(p, "GlowStartDistance", 0)) * scale,
                        "soft", Effects.d(p, "MaskSoftness", 4) * scale);
                break;
            }
            case Effects.INNER_GLOW: {
                Object[] col = Svg.effectColor(Effects.s(p, "OuterBevelColor"), 1);
                fx = obj("type", "innerGlow", "color", col[0], "opacity", Effects.d(p, "BevelContrast", 75) / 100.0 * (Double) col[1],
                        "width", Effects.d(p, "GlowWidth", 4) * scale, "soft", Effects.d(p, "MaskSoftness", 4) * scale);
                break;
            }
            case Effects.PS_LIVE:
                return illustratorPsLive(p, style, scale);
            case Effects.GAUSSIAN:
            case Effects.BLUR:
            case Effects.BLUR_MORE: {
                double r = moa.equals(Effects.GAUSSIAN) ? Effects.d(p, "gaussian_blur_radius", 1) : moa.equals(Effects.BLUR) ? 0.6 : 1.2;
                fx = obj("type", "blur", "radius", r * scale);
                break;
            }
            default:
                return false;
        }
        list(style, "_aiEffects").add(fx);
        return true;
    }

    /**
     * Photoshop Live Effects as Illustrator live effects, when they hold only a drop shadow, outer glow, inner
     * glow or inner shadow (Illustrator has no bevel, satin, overlay or stroke effect: those keep Fireworks'
     * render). Sizes are turned into Fireworks' own effect sizes (the SVG converter's blurs for both).
     */
    private boolean illustratorPsLive(Map<String, Object> p, Map<String, Object> style, double scale) {
        for (String key : new String[]{"bevelEmboss", "satin", "solidFill", "gradientFill", "patternFill", "stroke"}) {
            String v = Effects.s(p, key);
            if (v != null && v.startsWith("1&")) return false;
        }
        List<Object> add = new ArrayList<>();
        java.util.function.BiFunction<String[], Integer, Double> num = (a, i) -> {
            try { return i < a.length ? Double.parseDouble(a[i]) : 0; } catch (NumberFormatException ex) { return 0.0; }
        };
        String[] ds = Effects.s(p, "dropShadow") == null ? new String[0] : Effects.s(p, "dropShadow").split("&");
        if (ds.length > 11 && ds[0].equals("1")) {
            // on & opacity & global light & angle & ? & distance & size & spread & ... & blend & colour
            double ang = Math.toRadians(num.apply(ds, 3)), dist = num.apply(ds, 5), size = num.apply(ds, 6);
            add.add(obj("type", "dropShadow", "color", Effects.psColor(ds[11]), "opacity", num.apply(ds, 1) / 100,
                    "blur", 0.8 * size * scale, "dx", -Math.cos(ang) * dist * scale, "dy", Math.sin(ang) * dist * scale));
        }
        String[] og = Effects.s(p, "outerGlow") == null ? new String[0] : Effects.s(p, "outerGlow").split("&");
        if (og.length > 5 && og[0].equals("1")) {
            String[] v = og[3].split(":");
            double size = num.apply(v, 2), spread = num.apply(v, 3) / 100;
            add.add(obj("type", "outerGlow", "color", Effects.psColor(og[5]), "opacity", num.apply(v, 0) / 100,
                    "width", size * spread * scale, "soft", 0.8 * size * (1 - spread) * scale));
        }
        String[] ig = Effects.s(p, "innerGlow") == null ? new String[0] : Effects.s(p, "innerGlow").split("&");
        if (ig.length > 5 && ig[0].equals("1")) {
            String[] v = ig[3].split(":");
            int blend = ig[2].equals("multiply") ? 1 : ig[2].equals("screen") ? 2 : 0;
            add.add(obj("type", "innerGlow", "color", Effects.psColor(ig[5]), "opacity", num.apply(v, 0) / 100, "blend", blend,
                    "width", 0.0, "soft", 0.9 * num.apply(v, 2) * scale));
        }
        String[] is = Effects.s(p, "innerShadow") == null ? new String[0] : Effects.s(p, "innerShadow").split("&");
        if (is.length > 11 && is[0].equals("1")) {
            // As a dark Inner Glow (Illustrator has no inner shadow), like Fireworks' own Inner Shadow.
            double dist = num.apply(is, 5), size = num.apply(is, 6);
            add.add(obj("type", "innerGlow", "color", Effects.psColor(is[11]), "opacity", num.apply(is, 1) / 100, "blend", 1,
                    "width", 0.5 * dist * scale, "soft", 0.8 * size * scale));
        }
        if (add.isEmpty()) return false;
        list(style, "_aiEffects").addAll(add);
        return true;
    }

    /**
     * Fireworks colour adjustments that Affinity's adjustment layers reproduce exactly, as "_aff.adjust" entries
     * (applied bottom first, as children of the object). Returns false when the effect has no exact match:
     * (editability first: a saturation increase uses the closest HSL Shift).
     */
    static boolean affinityAdjust(String moa, Map<String, Object> p, List<Object> out) { return affinityAdjust(moa, p, out, true); }

    static boolean affinityAdjust(String moa, Map<String, Object> p, List<Object> out, boolean colorFillShape) {
        List<Object> add = new ArrayList<>();
        switch (moa) {
            case Effects.HUE_SAT: {
                double h = Effects.d(p, "hue_amount", 0), s = Effects.d(p, "saturation_amount", 0), l = Effects.d(p, "lightness_amount", 0);
                if (Effects.isTrue(p.get("hls_colorize"))) {
                    // Recolour = Fireworks colorize (hue and saturation set, lightness kept).
                    add.add(obj("type", "recolour", "hue", (((h % 360) + 360) % 360) / 360, "saturation", Math.max(0, Math.min(1, s / 100.0))));
                } else if (h != 0 || s != 0) {
                    add.add(obj("type", "hsl", "hue", h, "saturation", affinitySaturation(s / 100.0)));
                }
                // Lightness is linear toward black or white: a Levels output range.
                if (l < 0) add.add(levels(0, 1, 1, 0, 1 + l / 100.0));
                else if (l > 0) add.add(levels(0, 1, 1, l / 100.0, 1));
                break;
            }
            case Effects.BRIGHT_CONTRAST: {
                double b = Effects.d(p, "brightness_amount", 0) / 255.0, k = Effects.contrastSlope(Effects.d(p, "contrast_amount", 0));
                double pv = Effects.CONTRAST_PIVOT;
                // Affinity's Levels is the unclamped line through (in black, out black) and (in white, out white).
                if (b > 0) add.add(levels(0, 1 - b, 1, b, 1));
                else if (b < 0) add.add(levels(-b, 1, 1, 0, 1 + b));
                if (k > 1) add.add(levels(pv - pv / k, pv + (1 - pv) / k, 1, 0, 1));
                else if (k < 1) add.add(levels(0, 1, 1, pv - pv * k, pv + (1 - pv) * k));
                break;
            }
            case Effects.INVERT:
                add.add(obj("type", "invert"));
                break;
            case Effects.LEVELS: {
                // Fireworks: master (rgb) then each channel, clamped between steps. Affinity's Levels is unclamped,
                // so input range, gamma and output range are separate nodes; channels 0-2 = red, green, blue.
                String[] chs = {"rgb", "red", "green", "blue"};
                {
                    double sl = Effects.d(p, "source_low_rgb", 0) / 255, sh = Effects.d(p, "source_high_rgb", 255) / 255, g = Effects.d(p, "gamma_rgb", 1);
                    double dl = Effects.d(p, "dest_low_rgb", 0) / 255, dh = Effects.d(p, "dest_high_rgb", 255) / 255;
                    if (sh > sl && (sl != 0 || sh != 1)) add.add(levels(sl, sh, 1, 0, 1));
                    if (g > 0 && g != 1) add.add(levels(0, 1, 1 / g, 0, 1));
                    if (dl != 0 || dh != 1) add.add(levels(0, 1, 1, dl, dh));
                }
                // Channel steps: one node per step holding all three channels.
                double[][] in = new double[3][], gm = new double[3][], ou = new double[3][];
                boolean anyIn = false, anyG = false, anyOut = false;
                for (int c = 0; c < 3; c++) {
                    String ch = chs[c + 1];
                    double sl = Effects.d(p, "source_low_" + ch, 0) / 255, sh = Effects.d(p, "source_high_" + ch, 255) / 255, g = Effects.d(p, "gamma_" + ch, 1);
                    double dl = Effects.d(p, "dest_low_" + ch, 0) / 255, dh = Effects.d(p, "dest_high_" + ch, 255) / 255;
                    in[c] = sh > sl ? new double[]{sl, sh} : new double[]{0, 1};
                    gm[c] = new double[]{g > 0 ? 1 / g : 1};
                    ou[c] = new double[]{dl, dh};
                    anyIn |= in[c][0] != 0 || in[c][1] != 1; anyG |= gm[c][0] != 1; anyOut |= dl != 0 || dh != 1;
                }
                if (anyIn) add.add(channelLevels(in[0][0], in[0][1], 1, 0, 1, in[1][0], in[1][1], 1, 0, 1, in[2][0], in[2][1], 1, 0, 1));
                if (anyG) add.add(channelLevels(0, 1, gm[0][0], 0, 1, 0, 1, gm[1][0], 0, 1, 0, 1, gm[2][0], 0, 1));
                if (anyOut) add.add(channelLevels(0, 1, 1, ou[0][0], ou[0][1], 0, 1, 1, ou[1][0], ou[1][1], 0, 1, 1, ou[2][0], ou[2][1]));
                break;
            }
            case Effects.CURVES: {
                // Affinity's Curves is the same natural cubic spline (measured within 1/255).
                Map<String, Object> cv = obj("type", "curves");
                boolean any = false;
                String[][] keys = {{"master", "rgb_points"}, {"red", "red_points"}, {"green", "green_points"}, {"blue", "blue_points"}};
                for (String[] k : keys) {
                    List<double[]> pts = Effects.curvePoints(p, k[1]);
                    if (pts == null) continue;
                    List<Object> l = new ArrayList<>();
                    for (double[] q : pts) l.add(Arrays.asList(q[0] / 255, q[1] / 255));
                    cv.put(k[0], l);
                    any = true;
                }
                if (!any) return true;   // identity: nothing to do
                add.add(cv);
                break;
            }
            case Effects.COLOR_FILL: {
                Object[] col = Svg.effectColor(Effects.s(p, "Color"), 1);
                if (!colorFillShape) {
                    // Groups and bitmaps: normal, multiply and screen are linear per channel, so a Levels output
                    // range does them exactly (out = c (1 - a) + a f(c, colour)).
                    int bmc = (int) Effects.d(p, "Blendmode", 0);
                    double al = Effects.d(p, "Opacity", 100) / 100.0 * (Double) col[1];
                    long rgb = Long.parseLong(((String) col[0]).substring(1), 16);
                    double[] v = new double[15];
                    for (int c = 0; c < 3; c++) {
                        double k = (rgb >> (16 - 8 * c) & 255) / 255.0, ob, ow;
                        if (bmc == 0) { ob = al * k; ow = al * k + 1 - al; }
                        else if (bmc == 2) { ob = 0; ow = 1 - al + al * k; }
                        else if (bmc == 5) { ob = al * k; ow = 1; }
                        else return false;
                        v[c * 5] = 0; v[c * 5 + 1] = 1; v[c * 5 + 2] = 1; v[c * 5 + 3] = ob; v[c * 5 + 4] = ow;
                    }
                    Map<String, Object> lv = channelLevels(v);
                    lv.put("name", "Color Fill (Fireworks effect)");
                    add.add(lv);
                    break;
                }
                add.add(obj("type", "colorFill", "color", col[0], "opacity", Effects.d(p, "Opacity", 100) / 100.0 * (Double) col[1],
                        "blend", (int) Effects.d(p, "Blendmode", 0)));
                break;
            }
            default:
                return false;
        }
        out.addAll(add);
        return true;
    }

    /**
     * Fireworks' Color Fill for Affinity: a rectangle a little larger than the shape, inside it (so the shape
     * clips it), with the fill's colour, opacity and blend mode. Its frame is relative to the shape's.
     */
    private Map<String, Object> colorFillLayer(Map<String, Object> l, Map<String, Object> a) {
        Map<String, Object> fr = frameOf(l);
        double w = num(fr, "width"), h = num(fr, "height"), pad = 8;
        List<double[]> pts = new ArrayList<>();
        for (double[] c : new double[][]{{-pad, -pad}, {w + pad, -pad}, {w + pad, h + pad}, {-pad, h + pad}})
            pts.add(new double[]{c[0], c[1], c[0], c[1], c[0], c[1]});
        Map<String, Object> r = shapePath(pts, true);
        r.put("_class", "rectangle");
        r.put("fixedRadius", 0); r.put("hasConvertedToNewRoundCorners", true); r.put("needsConvertionToNewRoundCorners", false);
        r.put("name", "Color Fill (Fireworks effect)");
        Map<String, Object> st = emptyStyle();
        long rgb = Long.parseLong(String.valueOf(a.get("color")).substring(1), 16);
        list(st, "fills").add(obj("_class", "fill", "isEnabled", true, "color", color(0xff000000L | rgb, 1), "fillType", 0,
                "noiseIndex", 0, "noiseIntensity", 0, "patternFillType", 1, "patternTileScale", 1,
                "contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1), "gradient", defaultGradient()));
        int code = ((Number) a.get("blend")).intValue();
        int bm = blend(code);
        st.put("contextSettings", obj("_class", "graphicsContextSettings", "blendMode", Math.max(0, bm), "opacity", ((Number) a.get("opacity")).doubleValue()));
        r.put("style", st);
        String an = AFFINITY_BLEND.get(code);
        if (an != null) aff(r).put("blend", an);
        return r;
    }

    /** True when every colour adjustment of a bitmap leads its effect list and is an Affinity adjustment layer. */
    public static boolean affinityImageAdjust(FwNode efl) {
        if (efl == null) return false;
        boolean leading = true, any = false;
        for (FwNode eps : efl.all("EPS")) {
            Map<String, Object> p = Effects.params(eps);
            if (Effects.isFalse(p.get("EffectIsVisible"))) continue;
            String moa = String.valueOf(p.get("EffectMoaID")).toLowerCase(Locale.ROOT);
            boolean colour = ColorAdjust.supports(moa, p) || moa.equals(Effects.COLOR_FILL);
            if (leading && colour && affinityAdjust(moa, p, new ArrayList<>(), false)) { any = true; continue; }
            leading = false;
            if (colour) return false;
        }
        return any;
    }

    /** Fireworks bevels and embosses (types 0-3) drawn with Affinity's Bevel/Emboss: not in button states (their face tint). */
    static boolean affinityBevel(Map<String, Object> p) {
        int bt = (int) Effects.d(p, "BevelType", 0);
        // Raised/inset embosses hide the object unless ShowObject; Affinity can't draw the relief without the
        // object, so those stay pictures. Button states (tinted faces) stay pictures too.
        if ((bt == 2 || bt == 3) && !Effects.isTrue(p.get("ShowObject"))) return false;
        return bt >= 0 && bt <= 3 && Effects.d(p, "ButtonState", 0) == 0 && !Boolean.getBoolean("fw.af.noBevel");
    }

    /**
     * True when the Sketch export applies e's leading colour adjustments to its colours (for the per-file
     * results table): a vector object with at least one, holding no bitmaps, symbols or picture fills.
     */
    public static boolean sketchRecolored(FwNode e) {
        if (!SKETCH_RECOLOR || e == null || e.tag.equals("IMG") || e.tag.equals("ALS")) return false;
        FwNode efl = e.get("EFL");
        if (efl == null) return false;
        boolean any = false;
        for (FwNode eps : efl.all("EPS")) {
            Map<String, Object> p = Effects.params(eps);
            if (Effects.isFalse(p.get("EffectIsVisible"))) continue;
            if (!ColorAdjust.supports(String.valueOf(p.get("EffectMoaID")).toLowerCase(Locale.ROOT), p)) break;
            any = true;
        }
        return any && !holdsPictures(e);
    }

    private static boolean holdsPictures(FwNode e) {
        FwNode pat = e.get("PAT"), fpl = pat == null ? null : pat.get("FPL");
        if (fpl != null) {
            String cat = fpl.str("CAT");
            if (cat != null && !cat.equals("fc_Solid") && !cat.equals("fc_Linear") && !cat.equals("fc_Radial") && !cat.equals("fc_Circular")) return true;
            if (fpl.hex("FTB", 0) > 0 && !e.tag.equals("TXT")) return true;
        }
        FwNode elm = e.get("ELM");
        if (elm != null) for (FwNode c : elm.children) {
            if (!c.isContainer()) continue;
            if (c.tag.equals("IMG") || c.tag.equals("ALS") || holdsPictures(c)) return true;
        }
        return false;
    }

    /**
     * True when the Affinity export draws all of these live effects natively and at least one is a colour
     * adjustment done with adjustment layers or a bevel/emboss (for the per-file results table).
     */
    public static boolean affinityAdjusted(FwNode efl, boolean shape) {
        if (efl == null) return false;
        boolean any = false, leading = true;
        for (FwNode eps : efl.all("EPS")) {
            Map<String, Object> p = Effects.params(eps);
            if (Effects.isFalse(p.get("EffectIsVisible"))) continue;
            String moa = String.valueOf(p.get("EffectMoaID")).toLowerCase(Locale.ROOT);
            if (leading && affinityAdjust(moa, p, new ArrayList<>(), shape)) { any = true; continue; }
            leading = false;
            switch (moa) {
                case Effects.DROP_SHADOW: if (Effects.d(p, "ShadowType", 0) == 1) return false; break;
                case Effects.BEVEL_FAMILY:
                    if (affinityBevel(p)) { any = true; break; }
                    if ((int) Effects.d(p, "BevelType", 0) != 4) return false;
                    break;
                case Effects.INNER_SHADOW: case Effects.INNER_GLOW: case Effects.GAUSSIAN: case Effects.BLUR: case Effects.BLUR_MORE: break;
                default: return false;
            }
        }
        return any;
    }

    /**
     * Affinity HSL Shift saturation for a Fireworks saturation change f (-1..1). A decrease is the same in both
     * (S x (1 + f)). An increase is not: Fireworks moves S toward 1 by f, Affinity multiplies S by 1 / (1 - a), so
     * a is the value closest on average over all saturations (exact for no change and for f = 1).
     */
    static double affinitySaturation(double f) {
        if (f <= 0) return Math.max(-1, f);
        if (f >= 1) return 1;
        double best = 0, err = Double.MAX_VALUE;
        for (int i = 0; i < 1000; i++) {
            double a = i / 1000.0, e = 0;
            for (int k = 1; k <= 50; k++) {
                double sat = k / 50.0;
                e += Math.abs(Math.min(1, sat / (1 - a)) - (sat + (1 - sat) * f));
            }
            if (e < err) { err = e; best = a; }
        }
        return best;
    }

    private static Map<String, Object> channelLevels(double... v) {
        List<Object> ch = new ArrayList<>();
        for (int c = 0; c < 3; c++) ch.add(Arrays.asList(v[c * 5], v[c * 5 + 1], v[c * 5 + 2], v[c * 5 + 3], v[c * 5 + 4]));
        Map<String, Object> m = levels(0, 1, 1, 0, 1);
        m.put("channels", ch);
        return m;
    }

    private static Map<String, Object> levels(double inBlack, double inWhite, double gamma, double outBlack, double outWhite) {
        return obj("type", "levels", "inBlack", inBlack, "inWhite", inWhite, "gamma", gamma, "outBlack", outBlack, "outWhite", outWhite);
    }

    private static Map<String, Object> shadow(String cls, String rgb, double alpha, double blur, double dx, double dy, double spread) {
        long c = Long.parseLong(rgb.substring(1), 16);
        return obj("_class", cls, "isEnabled", true, "blurRadius", blur, "color", color(0xff000000L | c, alpha),
                "contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1),
                "offsetX", dx, "offsetY", dy, "spread", spread);
    }

    /** Fireworks blend code -> Sketch blend mode, or -1 when Sketch has none. */
    /** Fireworks blend codes Affinity has natively (BlendMode names); the rest go through blend(). */
    static final Map<Integer, String> AFFINITY_BLEND = new HashMap<>();
    static {
        AFFINITY_BLEND.put(8, "LinearBurn");
        AFFINITY_BLEND.put(18, "Add");
        AFFINITY_BLEND.put(19, "VividLight");
        AFFINITY_BLEND.put(20, "LinearLight");
        AFFINITY_BLEND.put(21, "PinLight");
        AFFINITY_BLEND.put(22, "HardMix");
        AFFINITY_BLEND.put(25, "Erase");
        AFFINITY_BLEND.put(30, "Average");
        AFFINITY_BLEND.put(31, "Negation");
        AFFINITY_BLEND.put(42, "Reflect"); // CS6 Reflect b*b/(1-s) (cs6-layout-shaded-2 title banner; CSS only has overlay)
        AFFINITY_BLEND.put(43, "Glow");
        AFFINITY_BLEND.put(46, "Add");
        AFFINITY_BLEND.put(47, "LinearBurn");
        AFFINITY_BLEND.put(54, "Subtract");
    }

    /** The layer's Affinity extras ("_aff"), created on demand. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> aff(Map<String, Object> l) {
        return (Map<String, Object>) l.computeIfAbsent("_aff", k -> new LinkedHashMap<>());
    }

    /**
     * Illustrator export: the nearest Illustrator mode (as a Sketch blend index) for Fireworks modes it lacks.
     * Erase and the single-channel modes have none and stay pictures.
     */
    static final Map<Integer, Integer> ILLUSTRATOR_NEAREST_BLEND = Map.ofEntries(
            Map.entry(7, 0),                                     // Dissolve -> Normal
            Map.entry(8, 2), Map.entry(47, 2), Map.entry(54, 2), // Linear Burn, Subtractive, Subtract -> Multiply
            Map.entry(18, 5), Map.entry(46, 5),                  // Linear Dodge, Additive -> Screen
            Map.entry(17, 10), Map.entry(50, 10),                // Invert, XOR -> Difference
            Map.entry(19, 9), Map.entry(20, 9), Map.entry(21, 9), Map.entry(22, 9), Map.entry(49, 9), // the "light" mixes -> Hard Light
            Map.entry(29, 14),                                   // Tint -> Color
            Map.entry(30, 0),                                    // Average -> Normal at half opacity
            Map.entry(31, 11),                                   // Negation -> Exclusion
            Map.entry(35, 8), Map.entry(48, 8),                  // Fuzzy Light, Interpolation -> Soft Light
            Map.entry(37, 3), Map.entry(39, 3), Map.entry(41, 3), Map.entry(44, 3), // burns -> Color Burn
            Map.entry(38, 6), Map.entry(40, 6), Map.entry(42, 6), Map.entry(43, 6), Map.entry(45, 6)); // dodges, Reflect, Glow -> Color Dodge

    static int blend(long code) {
        if (code == 0) return 0;
        switch ((int) code) {
            case 8: case 47: return 16;   // linear burn, subtractive: plus darker (s + b - 1)
            case 18: case 46: return 17;  // linear dodge, additive: plus lighter (19 is vivid light: no Sketch mode)
            default:
        }
        String css = SvgConverter.BLEND.get((int) code);
        if (css == null) return -1;
        String[] modes = {"normal", "darken", "multiply", "color-burn", "lighten", "screen", "color-dodge", "overlay", "soft-light",
                "hard-light", "difference", "exclusion", "hue", "saturation", "color", "luminosity", "plus-darker", "plus-lighter"};
        for (int i = 0; i < modes.length; i++) if (modes[i].equals(css)) return i;
        return -1;
    }

    // ------------------------------------------------------------------ text

    @SuppressWarnings("unchecked")
    private Map<String, Object> textLayer(FwNode e, double[] m, List<String> issues) {
        double[] tm = matrix(e.get("MTX"));
        double[] mm = mul(m, tm);
        double rot = 0;
        double sc = Math.hypot(mm[0], mm[1]);
        double[] aiLinear = null;
        // Sketch: a stretch under 1% (Fireworks leaves 1.002 after nudging a box) is taken as none.
        double stretchTol = !forAffinity && !illustratorEffects ? 0.01 * Math.max(sc, 1e-9) : 1e-3;
        if (Math.abs(mm[0] - mm[3]) > stretchTol || Math.abs(mm[1] + mm[2]) > stretchTol) {
            // Illustrator takes any matrix on text: the frame stays unrotated and "_aiLinear" (the matrix over its
            // scale) turns, skews or stretches it about its centre.
            if (illustratorEffects && sc > 1e-9) aiLinear = new double[]{mm[0] / sc, mm[1] / sc, mm[2] / sc, mm[3] / sc};
            else issues.add("skewed or stretched text");
        } else rot = Math.toDegrees(Math.atan2(mm[1], mm[0]));
        FwNode tap = e.get("TAP");
        // (rotate orientation without an offset: Sketch starts the text at the path's start and has no offset)
        boolean onPath = tap != null && tap.get("PTH") != null && !forAffinity && tap.hex("TAM", 0) == 0 && tap.num("CHO", 0) >= 0
                && (tap.num("CHO", 0) == 0 || !illustratorEffects);
        // Sketch has no horizontal text scale: the font is scaled instead (-Dfw.sketch.hscale=false: ignored).
        double hsk = !forAffinity && !illustratorEffects && !onPath && !"false".equals(System.getProperty("fw.sketch.hscale"))
                && e.num("HSC", 1) > 0.05 ? e.num("HSC", 1) : 1;
        // Illustrator: type on a path, Fireworks' orientations as Illustrator's path effects (AiNative.pathText).
        boolean aiPath = illustratorEffects && tap != null && tap.get("PTH") != null && tap.hex("TAM", 0) >= 0 && tap.hex("TAM", 0) <= 3;
        if (tap != null && !onPath && !aiPath) issues.add("text on a path");
        int ori = (int) e.hex("ORI", 0);
        // Illustrator writes vertical type natively (columns right to left, as Fireworks draws both directions).
        boolean aiVertical = illustratorEffects && (ori == 1 || ori == 3) && tap == null;
        // On a path in the rotate mode Fireworks draws the glyphs along the path whatever the orientation
        // (round 30 sample), so the Illustrator path type covers it.
        if (ori != 0 && !aiVertical && !aiPath) issues.add("vertical text");
        double l = e.num("LFT", 0), t = e.num("TOP", 0), r = e.num("RIT", l), b = e.num("BOT", t);
        String family = e.str("FON");
        double size = e.num("PTS", 12);
        FwNode pat = e.get("PAT");
        Map<String, Object> st = emptyStyle();
        Map<String, Object> f = pat == null ? null : fill(pat, e, m, issues);
        if (f != null && ((Number) f.get("fillType")).intValue() != 0) { list(st, "fills").add(f); }
        if (pat != null && pat.get("FPL") != null && pat.get("FPL").hex("FTB", 0) > 0) issues.remove("fill texture"); // CS6 draws none on text
        Paint.Stroke s = Paint.stroke(pat, e);
        if (s.width > 0 && !s.color.equals("none")) {
            int place = (int) e.hex("BRP", 1);
            long bcl = pat.hex("BCL", 0xff000000L);
            list(st, "borders").add(obj("_class", "border", "isEnabled", true, "color", color(bcl, 1), "fillType", 0,
                    "position", place == 0 ? 1 : place == 2 ? 2 : 0, "thickness", s.width * sc,
                    "contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1), "gradient", defaultGradient()));
        }
        // Runs: style changes carry over, each TRN takes the styles before it.
        StringBuilder text = new StringBuilder();
        List<Object> attrs = arr();
        Map<String, FwNode> state = new LinkedHashMap<>();
        long fcl = pat == null ? 0xff000000L : pat.hex("FCL", 0xff000000L);
        double maxSize = 0;
        int jst0 = (int) e.hex("JST", 0);
        for (FwNode blk : e.all("TFS")) for (FwNode c : blk.children) {
            if (!c.tag.equals("TRN")) { state.put(c.tag, c); continue; }
            String run = c.value == null ? "" : c.value.replace("\r\n", "\n").replace('\r', '\n');
            if (run.isEmpty()) continue;
            FwNode rn = new FwNode("TFS", 'v', null, new ArrayList<>(state.values()));
            double rs = rn.num("PTS", size) * sc;
            maxSize = Math.max(maxSize, rs);
            double fsz = rs * hsk;   // Sketch: horizontal scale as a smaller font (same line breaks, editable)
            String ps = rn.str("FON") != null ? rn.str("FON") : e.str("CFT") != null ? e.str("CFT") : family;
            boolean bold = rn.has("BOL") ? rn.bool("BOL", false) : e.bool("BOL", false);
            boolean it = rn.has("ITL") ? rn.bool("ITL", false) : e.bool("ITL", false);
            long rc = rn.has("FCL") ? rn.hex("FCL", fcl) : fcl;
            double led = rn.num("LED", e.num("LED", 1.2));
            double lh = e.hex("LDM", 0) == 0 ? led * rs : led * sc;
            int jst = (int) rn.hex("JST", jst0);
            Map<String, Object> a = obj(
                    "MSAttributedStringFontAttribute", obj("_class", "fontDescriptor", "attributes", obj("name", psName(ps, bold, it), "size", fsz)),
                    "MSAttributedStringColorAttribute", color(rc, 1),
                    "textStyleVerticalAlignmentKey", 0,
                    "kerning", rn.num("RKN", e.num("RKN", 0)) * net.obive.afterglow.svg.SvgConverter.RKN_EM * fsz
                            + (!forAffinity && !illustratorEffects && SKETCH_ROUND_ADV && jst != 3 ? roundedAdvanceGap(psName(ps, bold, it), fsz, run) : 0),
                    "paragraphStyle", obj("_class", "paragraphStyle", "alignment", jst == 1 ? 2 : jst == 2 ? 1 : jst == 3 ? 3 : 0,
                            "maximumLineHeight", lh, "minimumLineHeight", lh));
            if (!forAffinity) {
                // Sketch has space after a paragraph only: Fireworks' space after plus the next one's space before.
                double gap = (rn.num("PSA", e.num("PSA", 0)) + rn.num("PSB", e.num("PSB", 0))) * sc;
                if (gap > 0) ((Map<String, Object>) a.get("paragraphStyle")).put("paragraphSpacing", gap);
            }
            if (illustratorEffects) {
                // Illustrator writes these natively (editable text): baseline shift per run; first-line indent and
                // space before/after per paragraph (the run at a paragraph's start gives the paragraph's values).
                double bls = rn.num("BLS", 0) * sc;
                if (bls != 0) a.put("_aiBls", bls);
                Map<String, Object> ps0 = (Map<String, Object>) a.get("paragraphStyle");
                for (String k : new String[]{"PIN", "PSB", "PSA"}) {
                    double v = rn.num(k, e.num(k, 0)) * sc;
                    if (v != 0) ps0.put("_ai" + k, v);
                }
            }
            if (rn.bool("UND", e.bool("UND", false))) a.put("underlineStyle", 1);
            if (forAffinity && bold && !psName(ps, false, it).equals(psName(ps, true, it))
                    && Boolean.FALSE.equals(SvgConverter.hasBoldFacePs(ps))) {
                // No bold face: Fireworks fakes it (thicker and about 1/16 em wider per glyph). Affinity can't, so
                // the regular face gets a thin stroke in the text colour and the extra spacing.
                Map<String, Object> fd = (Map<String, Object>) ((Map<String, Object>) a.get("MSAttributedStringFontAttribute")).get("attributes");
                fd.put("name", psName(ps, false, it));
                a.put("kerning", ((Number) a.get("kerning")).doubleValue() + SvgConverter.FAUX_BOLD_TRACK * rs);
                a.put("_fauxBold", 0.035 * rs);
            }
            attrs.add(obj("_class", "stringAttribute", "location", text.length(), "length", run.length(), "attributes", a));
            text.append(run);
        }
        if (text.length() == 0) return null;
        if (maxSize == 0) maxSize = size * sc;
        if (!forAffinity && !illustratorEffects) attrs = paragraphLineHeights(text.toString(), attrs);
        if (onPath && tap.num("CHO", 0) > 0) {
            // Sketch's text on a path has no start offset: lead with a space kerned out to the offset.
            Map<String, Object> a = new LinkedHashMap<>((Map<String, Object>) ((Map<String, Object>) attrs.get(0)).get("attributes"));
            Map<String, Object> fd = (Map<String, Object>) ((Map<String, Object>) a.get("MSAttributedStringFontAttribute")).get("attributes");
            double fsz = ((Number) fd.get("size")).doubleValue();
            a.put("kerning", tap.num("CHO", 0) * sc - spaceAdvance(String.valueOf(fd.get("name")), fsz));
            for (Object o : attrs) {
                Map<String, Object> at = (Map<String, Object>) o;
                at.put("location", ((Number) at.get("location")).intValue() + 1);
            }
            attrs.add(0, obj("_class", "stringAttribute", "location", 0, "length", 1, "attributes", a));
            text.insert(0, ' ');
        }
        Map<String, Object> first = (Map<String, Object>) ((Map<String, Object>) attrs.get(0)).get("attributes");
        st.put("textStyle", obj("_class", "textStyle", "encodedAttributes", new LinkedHashMap<>(first), "verticalAlignment", 0));
        if (list(st, "fills").isEmpty()) list(st, "fills").add(obj("_class", "fill", "isEnabled", false, "color", color(fcl, 1), "fillType", 0,
                "noiseIndex", 0, "noiseIntensity", 0, "patternFillType", 1, "patternTileScale", 1,
                "contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1), "gradient", defaultGradient()));
        // Frame: the box, positioned by its (unrotated) top-left corner and turned about its centre.
        double w = (r - l) * sc, h = (b - t) * sc;
        double cx = (l + r) / 2, cy = (t + b) / 2;
        if (!forAffinity) {
            // Sketch puts the first baseline at the line height minus the font's descent below the frame top
            // (all extra leading above the text); Fireworks puts the top of the first line's ink at the box top.
            // Move the frame so the baselines agree (measured with sketchtool: text sat 3-12 px low).
            Map<String, Object> fa0 = (Map<String, Object>) ((Map<String, Object>) first.get("MSAttributedStringFontAttribute")).get("attributes");
            Map<String, Object> ps0 = (Map<String, Object>) first.get("paragraphStyle");
            double fs = ((Number) fa0.get("size")).doubleValue(), lh0 = ((Number) ps0.get("maximumLineHeight")).doubleValue();
            String line0 = text.toString().split("\n", -1)[0];
            double[] bm = firstBaseline(String.valueOf(fa0.get("name")), fs / hsk, line0);
            if (bm != null) {
                double fwBase = e.has("TOA") && e.num("TOA", 0) > t && e.num("TOA", 0) <= b + size ? (e.num("TOA", 0) - t) * sc : bm[0];
                double skBase = Math.max(lh0, 0) - bm[1];
                if (SKETCH_BASE2) {
                    // Measured with sketchtool (2026-12-16): Sketch centres the paragraph's largest font in the
                    // fixed line height, (lh + ascent - descent) / 2, and snaps the baseline down to a pixel.
                    String txt0 = text.toString();
                    int end0 = txt0.indexOf('\n') < 0 ? txt0.length() : txt0.indexOf('\n');
                    double big = 0; String bigPs = null;
                    for (Object o : attrs) {
                        Map<String, Object> at = (Map<String, Object>) o;
                        if (((Number) at.get("location")).intValue() > end0) break;
                        Map<String, Object> fd = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) at.get("attributes"))
                                .get("MSAttributedStringFontAttribute")).get("attributes");
                        double sz = ((Number) fd.get("size")).doubleValue();
                        if (sz > big) { big = sz; bigPs = String.valueOf(fd.get("name")); }
                    }
                    double[] ad = ascentDescent(bigPs, big > 0 ? big : fs);
                    boolean simple = big <= fs + 1e-6 && lh0 >= ad[0] + ad[1];
                    if (SKETCH_BASE_MODE.equals("new") || !simple) skBase = (Math.max(lh0, 0) + ad[0] - ad[1]) / 2 + 0.5;
                    else skBase = Math.max(lh0, 0) - ad[1];   // one size, roomy lines: line height minus descent fits better
                }
                cy += (fwBase - skBase) / sc;
            }
        }
        if (!forAffinity && !illustratorEffects && !onPath && e.bool("ATE", true) && Math.abs(rot) < 1e-6 && jst0 != 4
                && !"false".equals(System.getProperty("fw.sketch.slack"))) {
            // Auto-width text: Sketch still wraps at the stored width when it draws, so a substitute font a little
            // wider than the original (a font missing on this Mac) breaks single lines. Give the box room on the
            // side the text grows to; Sketch re-fits auto-width boxes when the text is edited.
            double slack = Math.max(4, 0.15 * w);
            w += slack;
            if (jst0 != 1) cx += (jst0 == 2 ? -1 : 1) * slack / 2 / Math.max(sc, 1e-9);
        }
        double[] c = tf(mm, cx, cy);
        Map<String, Object> layer = base("text", "Text", c[0] - w / 2, c[1] - h / 2, Math.max(1, w), Math.max(1, h));
        layer.put("rotation", -rot);
        if (aiLinear != null) layer.put("_aiLinear", List.of(aiLinear[0], aiLinear[1], aiLinear[2], aiLinear[3]));
        if (aiPath) {
            // The path (canvas units, not under the text's matrix) as cubic segments x0 y0 c1 c2 x1 y1 in artboard
            // coordinates, its first contour only; the start offset along it in the same units.
            FwNode pbl = tap.get("PTH").get("PBL");
            FwNode pbp = pbl == null ? null : pbl.get("PBP");
            List<FwNode> pts = pbp == null ? List.of() : pbp.all("PBT");
            if (pts.size() >= 2) {
                boolean closed = pbp.bool("ISC", false);
                List<Object> segs = arr();
                int n = pts.size();
                for (int i = 0; i < (closed ? n : n - 1); i++) {
                    FwNode pa = pts.get(i), pb = pts.get((i + 1) % n);
                    double ax = pa.num("XLC", 0), ay = pa.num("YLC", 0), bx = pb.num("XLC", 0), by = pb.num("YLC", 0);
                    double[] p0 = tf(m, ax, ay), c1 = tf(m, pa.num("XSC", ax), pa.num("YSC", ay)), c2 = tf(m, pb.num("XPC", bx), pb.num("YPC", by)), p1 = tf(m, bx, by);
                    segs.add(List.of(p0[0], p0[1], c1[0], c1[1], c2[0], c2[1], p1[0], p1[1]));
                }
                layer.put("_aiPath", segs);
                layer.put("_aiPathClosed", closed);
                layer.put("_aiPathOffset", tap.num("CHO", 0) * Math.hypot(m[0], m[1]));
                layer.put("_aiPathMode", (int) tap.hex("TAM", 0));
            }
        }
        if (!forAffinity && !illustratorEffects && !e.bool("ATE", true) && !onPath && SKETCH_JUSTIFY_LAST)
            attrs = justifyLastLines(text.toString(), attrs, w);
        if (!forAffinity && !illustratorEffects) {
            // Sketch looks fonts up by PostScript name: fix family-style names from older files last, after the
            // measurements above (which go by the installed family).
            for (Object o : attrs) {
                Map<String, Object> fd = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) o)
                        .get("attributes")).get("MSAttributedStringFontAttribute")).get("attributes");
                fd.put("name", sketchFontName(String.valueOf(fd.get("name"))));
            }
        }
        layer.put("attributedString", obj("_class", "attributedString", "string", text.toString(), "attributes", attrs));
        layer.put("automaticallyDrawOnUnderlyingPath", false);
        layer.put("dontSynchroniseWithSymbol", false);
        layer.put("glyphBounds", "{{0, 0}, {" + Svg.n(w) + ", " + Svg.n(h) + "}}");
        layer.put("lineSpacingBehaviour", 2);
        // ATE 0: fixed-width box that wraps; otherwise the box grows with the text.
        layer.put("textBehaviour", e.bool("ATE", true) ? 0 : 1);
        // CS-era files store the first baseline (TOA); Affinity places its text by it.
        if (forAffinity && e.has("TOA") && e.num("TOA", 0) > t && e.num("TOA", 0) <= b + size)
            aff(layer).put("baseline", (e.num("TOA", 0) - t) * sc);
        else if (forAffinity && (e.num("RIA", 0) != 0 || e.num("BOA", 0) != 0) && b > t) {
            // Fixed-size boxes can be shorter than top + 0.8 em: the last line sits about 0.3 em above the
            // box bottom (same rule as the SVG converter, counting one line per paragraph).
            int lines = text.toString().split("\n", -1).length;
            double fb = Math.min(SvgConverter.BASE_FIRST * size, (b - t) / lines - 0.3 * size);
            if (fb > 0) aff(layer).put("baseline", fb * sc);
        }
        layer.put("style", st);
        gradientFrame(st, frameOf(layer));
        double hsc = e.num("HSC", 1);
        if (hsc > 0 && Math.abs(hsc - 1) > 1e-6 && illustratorEffects) layer.put("_hscale", hsc);   // Illustrator: horizontal scale
        if (aiVertical) layer.put("_vertical", true);  // Illustrator: vertical type
        if (onPath) {
            // Sketch's own Text on Path: the text layer flows along the shape layer right below it in a group.
            List<String> pathIssues = new ArrayList<>();
            Map<String, Object> pl = pathLayer(tap.get("PTH"), mm, pathIssues);
            if (pl != null) {
                Map<String, Object> ps = style(pl);
                if (ps != null) {
                    for (Object o : list(ps, "fills")) ((Map<String, Object>) o).put("isEnabled", false);
                    for (Object o : list(ps, "borders")) ((Map<String, Object>) o).put("isEnabled", false);
                    list(ps, "shadows").clear();
                    list(ps, "innerShadows").clear();
                }
                pl.put("name", "Path");
                layer.put("automaticallyDrawOnUnderlyingPath", true);
                layer.put("rotation", 0);
                layer.put("textBehaviour", 0);
                Map<String, Object> pf = frameOf(pl), tf0 = frameOf(layer);
                tf0.put("x", num(pf, "x"));
                tf0.put("y", num(pf, "y"));
                Map<String, Object> g = group("Text on path", new ArrayList<>(List.of(pl, layer)));
                g.put("style", emptyStyle());
                return g;
            }
        }
        return layer;
    }

    /**
     * Fireworks' first baseline below the box top (the line's ink top sits at the box top: 0.975 x ink ascent
     * + 0.45, as the SVG converter's ink model) and the font's descent, in points; null without the font.
     */
    private static double[] firstBaseline(String ps, double size, String line) {
        String fam = SKETCH_FONTFIX ? family(ps) : SvgConverter.psToFamily(ps);
        // Without the font (it is needed where the file is opened anyway): typical sans-serif proportions.
        if (fam == null || !SvgConverter.isFontInstalled(fam)) return new double[]{0.975 * 0.72 * size + 0.45, 0.21 * size};
        String wt = SvgConverter.psWeight(ps);
        int style = (wt != null && wt.compareTo("600") >= 0 ? java.awt.Font.BOLD : 0) | (SvgConverter.psItalic(ps) ? java.awt.Font.ITALIC : 0);
        java.awt.Font f = new java.awt.Font(fam, style, 100);
        java.awt.font.FontRenderContext frc = new java.awt.font.FontRenderContext(null, true, true);
        String probe = line.trim().isEmpty() ? "H" : line.replace("\t", " ");
        double ink = -f.createGlyphVector(frc, probe).getVisualBounds().getY() / 100.0 * size;
        double descent = f.getLineMetrics("Hg", frc).getDescent() / 100.0 * size;
        return new double[]{0.975 * ink + 0.45, descent};
    }

    /**
     * Installed family for a PostScript name: SvgConverter.psToFamily, else without its "MT" suffix
     * ("ArialMT" -> "Arial"); null when neither is installed.
     */
    private static String family(String ps) {
        if (ps == null) return null;
        String f = SvgConverter.psToFamily(ps);
        if (SvgConverter.isFontInstalled(f)) return f;
        String g = f.replaceAll("\\s*MT$", "").replaceAll("\\s+", " ").trim();
        return SvgConverter.isFontInstalled(g) ? g : null;
    }

    /** AWT font for a PostScript name at a size, or null when the font isn't installed. */
    private static java.awt.Font awtFont(String ps, double size) {
        String fam = family(ps);
        if (fam == null || !SvgConverter.isFontInstalled(fam)) return null;
        String wt = SvgConverter.psWeight(ps);
        int style = (wt != null && wt.compareTo("600") >= 0 ? java.awt.Font.BOLD : 0) | (SvgConverter.psItalic(ps) ? java.awt.Font.ITALIC : 0);
        return new java.awt.Font(fam, style, 1).deriveFont((float) size);
    }

    /**
     * Fireworks justifies every line of a justified paragraph, the last one too (it widens the spaces); Sketch
     * leaves the last line natural. Find each justified paragraph's last line with the installed fonts and widen
     * its spaces by kerning. Left alone when a font is missing.
     */
    private static List<Object> justifyLastLines(String text, List<Object> attrs, double width) {
        if (width <= 1) return attrs;
        java.awt.font.FontRenderContext frc = new java.awt.font.FontRenderContext(null, true, true);
        // Per character: its run's attributes.
        int n = text.length();
        Map<String, Object>[] at = new Map[n];
        for (Object o : attrs) {
            Map<String, Object> a = (Map<String, Object>) o;
            int loc = ((Number) a.get("location")).intValue(), len = ((Number) a.get("length")).intValue();
            for (int i = loc; i < loc + len && i < n; i++) at[i] = (Map<String, Object>) a.get("attributes");
        }
        double[] extra = new double[n];
        boolean any = false;
        int p0 = 0;
        while (p0 < n) {
            int nl = text.indexOf('\n', p0);
            int p1 = nl < 0 ? n : nl;
            Map<String, Object> a0 = at[p0 < n ? p0 : n - 1];
            Object ps0 = a0 == null ? null : a0.get("paragraphStyle");
            boolean just = ps0 instanceof Map && ((Number) ((Map<String, Object>) ps0).get("alignment")).intValue() == 3;
            if (just && p1 > p0 && !text.substring(p0, p1).trim().isEmpty()) {
                java.text.AttributedString as = new java.text.AttributedString(text.substring(p0, p1));
                boolean ok = true;
                for (int i = p0; i < p1 && ok; i++) {
                    Map<String, Object> fd = (Map<String, Object>) ((Map<String, Object>) at[i].get("MSAttributedStringFontAttribute")).get("attributes");
                    double sz = ((Number) fd.get("size")).doubleValue();
                    java.awt.Font f = awtFont(String.valueOf(fd.get("name")), sz);
                    if (f == null) { ok = false; break; }
                    double kern = at[i].get("kerning") instanceof Number ? ((Number) at[i].get("kerning")).doubleValue() : 0;
                    if (kern != 0) f = f.deriveFont(Map.of(java.awt.font.TextAttribute.TRACKING, (float) (kern / sz)));
                    as.addAttribute(java.awt.font.TextAttribute.FONT, f, i - p0, i - p0 + 1);
                }
                if (ok) {
                    java.awt.font.LineBreakMeasurer lbm = new java.awt.font.LineBreakMeasurer(as.getIterator(), frc);
                    int last = 0;
                    double adv = 0;
                    while (lbm.getPosition() < p1 - p0) {
                        last = lbm.getPosition();
                        java.awt.font.TextLayout tl = lbm.nextLayout((float) width);
                        adv = tl.getVisibleAdvance();
                    }
                    String line = text.substring(p0 + last, p1);
                    int end = line.replaceAll("\\s+$", "").length(), spaces = 0;
                    for (int i = 0; i < end; i++) if (line.charAt(i) == ' ') spaces++;
                    double gap = (width - adv - 1.5) / Math.max(1, spaces);
                    if (spaces > 0 && gap > 0) {
                        for (int i = 0; i < end; i++) if (line.charAt(i) == ' ') { extra[p0 + last + i] = gap; any = true; }
                    }
                }
            }
            p0 = p1 + 1;
        }
        if (!any) return attrs;
        // Rebuild runs: one per stretch of equal attributes and equal extra kerning.
        List<Object> out = arr();
        int i = 0;
        while (i < n) {
            int j = i + 1;
            while (j < n && at[j] == at[i] && extra[j] == extra[i]) j++;
            Map<String, Object> a = at[i];
            if (extra[i] != 0) {
                a = new LinkedHashMap<>(a);
                a.put("kerning", (a.get("kerning") instanceof Number ? ((Number) a.get("kerning")).doubleValue() : 0) + extra[i]);
            }
            out.add(obj("_class", "stringAttribute", "location", i, "length", j - i, "attributes", a));
            i = j;
        }
        return out;
    }

    /**
     * A font's ascent and descent at a size as macOS lays out a line: the ascent includes the line gap
     * (sketchtool: Myriad Pro sits as if its ascent were winAscent 0.952 + line gap 0.2). Arial's proportions without the font.
     */
    private static double[] ascentDescent(String ps, double size) {
        java.awt.Font f = awtFont(ps, 100);
        if (f == null) return new double[]{0.938 * size, 0.212 * size};
        if (!"false".equals(System.getProperty("fw.sketch.wintables"))) {
            // The font file's own tables: macOS takes the larger of hhea and OS/2 win metrics (sketchtool r15).
            double[] m = FontTables.macAscentDescent(f.getPSName(), ps);
            if (m != null) return new double[]{m[0] * size, m[1] * size};
        }
        java.awt.font.LineMetrics lm = f.getLineMetrics("Hg", new java.awt.font.FontRenderContext(null, true, true));
        return new double[]{(lm.getAscent() + lm.getLeading()) / 100.0 * size, lm.getDescent() / 100.0 * size};
    }

    /**
     * Fireworks lays text out with each glyph's advance rounded to whole pixels (measured: line widths match the
     * rounded sum within a pixel, about 2% wider than exact advances at 12-14 pt). Sketch uses exact advances:
     * the average difference per character, as extra kerning for the run. 0 without the font.
     */
    private static double roundedAdvanceGap(String ps, double size, String run) {
        java.awt.Font f = awtFont(ps, size);
        if (f == null || run.isEmpty()) return 0;
        String s = run.replace("\n", "");
        if (s.isEmpty()) return 0;
        java.awt.font.GlyphVector gv = f.createGlyphVector(new java.awt.font.FontRenderContext(null, true, true), s);
        double gap = 0;
        int n = gv.getNumGlyphs();
        for (int i = 0; i < n; i++) {
            double ad = gv.getGlyphMetrics(i).getAdvance();
            gap += Math.round(ad) - ad;
        }
        return n == 0 ? 0 : gap / n;
    }

    /** Width of a space in a font at a size (0.28 em without the font). */
    private static double spaceAdvance(String ps, double size) {
        String fam = family(ps);
        if (fam == null || !SvgConverter.isFontInstalled(fam)) return 0.28 * size;
        String wt = SvgConverter.psWeight(ps);
        int style = (wt != null && wt.compareTo("600") >= 0 ? java.awt.Font.BOLD : 0) | (SvgConverter.psItalic(ps) ? java.awt.Font.ITALIC : 0);
        java.awt.Font f = new java.awt.Font(fam, style, 100);
        java.awt.font.FontRenderContext frc = new java.awt.font.FontRenderContext(null, true, true);
        return f.createGlyphVector(frc, " ").getGlyphMetrics(0).getAdvance() / 100.0 * size;
    }

    /** PostScript name for a run, adding Bold / Italic when the flags ask for a face the name lacks. */
    private static final Map<String, String> PS_FIXES = Map.ofEntries(
            Map.entry("Arial", "ArialMT"), Map.entry("Arial-Bold", "Arial-BoldMT"), Map.entry("Arial-Italic", "Arial-ItalicMT"),
            Map.entry("Arial-BoldItalic", "Arial-BoldItalicMT"), Map.entry("Arial Black", "Arial-Black"),
            Map.entry("Times New Roman", "TimesNewRomanPSMT"), Map.entry("Times New Roman-Bold", "TimesNewRomanPS-BoldMT"),
            Map.entry("Times New Roman-Italic", "TimesNewRomanPS-ItalicMT"), Map.entry("Times New Roman-BoldItalic", "TimesNewRomanPS-BoldItalicMT"),
            Map.entry("Courier New", "CourierNewPSMT"), Map.entry("Courier New-Bold", "CourierNewPS-BoldMT"),
            Map.entry("Adobe Garamond Pro", "AGaramondPro-Regular"), Map.entry("Adobe Garamond Pro Bold", "AGaramondPro-Bold"),
            Map.entry("Futura Md BT", "FuturaBT-Medium"), Map.entry("Futura XBlk BT", "FuturaBT-ExtraBlack"));

    /**
     * Sketch finds fonts by PostScript name only; older Fireworks files store family names ("Trebuchet MS",
     * "Comic Sans MS-Bold", "Arial"), which Sketch shows as missing and draws in a fallback font. Turn them into
     * PostScript names: the installed font's own when Java reports one, known fixes, else the family without spaces.
     */
    static String sketchFontName(String name) {
        if (name == null) return null;
        String fix = PS_FIXES.get(name);
        if (fix != null) return fix;
        if (!name.contains(" ")) return name;
        int dash = name.lastIndexOf('-');
        String fam = dash > 0 ? name.substring(0, dash) : name, sty = dash > 0 ? name.substring(dash + 1) : "";
        if (SvgConverter.isFontInstalled(fam)) {
            String low = sty.toLowerCase(Locale.ROOT);
            int st = (low.contains("bold") ? java.awt.Font.BOLD : 0) | (low.contains("italic") || low.contains("oblique") ? java.awt.Font.ITALIC : 0);
            java.awt.Font f = new java.awt.Font(fam, st, 12);
            String ps = f.getPSName();
            if (ps != null && !ps.contains(" ") && f.getFamily(Locale.ROOT).equalsIgnoreCase(fam)
                    && (st == 0 || ps.toLowerCase(Locale.ROOT).contains(low.isEmpty() ? "" : low.substring(0, Math.min(4, low.length())))))
                return ps;
        }
        return fam.replace(" ", "") + (sty.isEmpty() ? "" : "-" + sty);
    }

    static String psName(String ps, boolean bold, boolean italic) {
        if (ps == null) ps = "Helvetica";
        String low = ps.toLowerCase(Locale.ROOT);
        boolean hasB = low.contains("bold") || low.contains("black") || low.contains("heavy");
        boolean hasI = low.contains("italic") || low.contains("oblique");
        if ((!bold || hasB) && (!italic || hasI)) return ps;
        String suffix = (bold && !hasB ? "Bold" : "") + (italic && !hasI ? "Italic" : "");
        if (ps.endsWith("MT")) return ps.substring(0, ps.length() - 2).replaceFirst("-[A-Za-z]+$", "") + "-" + suffix + "MT";
        return ps.replaceFirst("-[A-Za-z]+$", "") + "-" + suffix;
    }

    // ------------------------------------------------------------------ groups, masks, bitmaps

    private Map<String, Object> groupLayer(FwNode e, double[] m, List<String> issues) {
        long grt = e.hex("GRT", 0);
        FwNode elm = e.get("ELM");
        List<Object> kids;
        if (grt != 0 && elm != null && !elm.children.isEmpty()) {
            // Mask group: the top-most child masks the rest. Sketch masks with the bottom layer of a group.
            List<FwNode> ks = new ArrayList<>();
            for (FwNode c : elm.children) if (c.isContainer()) ks.add(c);
            FwNode maskObj = ks.get(0);
            // Illustrator: a vector mask that is a group holding one path (2006-prototype's content panels) masks
            // with that path.
            while (illustratorEffects && grt == 2 && maskObj.tag.equals("GRP") && maskObj.get("ELM") != null && !maskObj.has("MTX")) {
                List<FwNode> inner = new ArrayList<>();
                for (FwNode c : maskObj.get("ELM").children) if (c.isContainer()) inner.add(c);
                if (inner.size() != 1 || !(inner.get(0).tag.equals("PTH") || inner.get(0).tag.equals("GRP"))) break;
                maskObj = inner.get(0);
            }
            BufferedImage affMask = forAffinity && nativeBitmapMasks && grt == 1 && maskObj.tag.equals("IMG") && isIdentityish(m) ? affinityMask(maskObj) : null;
            if (affMask != null) {
                // Affinity: a real luminance mask (Fireworks uses the inverted brightness of the bitmap).
                List<FwNode> rest = new ArrayList<>(ks.subList(1, ks.size()));
                Collections.reverse(rest);
                kids = new ArrayList<>();
                for (FwNode c : rest) {
                    Map<String, Object> l = element(c, m);
                    if (l != null) kids.add(l);
                }
                Map<String, Object> g = group("Group", kids);
                g.put("style", emptyStyle());
                Map<String, Object> gf = frameOf(g);
                // Placed relative to the group's frame.
                double[] mo = tf(mul(m, matrix(maskObj.get("MTX"))), maskObj.num("XLC", 0), maskObj.num("YLC", 0));
                aff(g).put("mask", obj("ref", image(affMask), "x", mo[0] - num(gf, "x"), "y", mo[1] - num(gf, "y"),
                        "w", affMask.getWidth(), "h", affMask.getHeight()));
                return g;
            }
            BufferedImage skMask = !forAffinity && nativeBitmapMasks && grt == 1 && maskObj.tag.equals("IMG") && isIdentityish(m) ? affinityMask(maskObj) : null;
            if (skMask != null) {
                // Sketch: an alpha mask (clippingMaskMode 1) whose alpha is Fireworks' inverted mask brightness.
                BufferedImage a = new BufferedImage(skMask.getWidth(), skMask.getHeight(), BufferedImage.TYPE_INT_ARGB);
                for (int y = 0; y < a.getHeight(); y++)
                    for (int x = 0; x < a.getWidth(); x++) a.setRGB(x, y, (skMask.getRGB(x, y) & 255) << 24);
                double[] mo = tf(mul(m, matrix(maskObj.get("MTX"))), maskObj.num("XLC", 0), maskObj.num("YLC", 0));
                Map<String, Object> ml = bitmap("Mask", a, mo[0], mo[1]);
                ml.put("hasClippingMask", true);
                ml.put("clippingMaskMode", 1);
                kids = new ArrayList<>();
                kids.add(ml);
                List<FwNode> rest = new ArrayList<>(ks.subList(1, ks.size()));
                Collections.reverse(rest);
                for (FwNode c : rest) {
                    Map<String, Object> l = element(c, m);
                    if (l != null) kids.add(l);
                }
                Map<String, Object> g = group("Group", kids);
                g.put("style", emptyStyle());
                return g;
            }
            if (grt == 1 || !maskObj.tag.equals("PTH")) { issues.add("bitmap mask"); }
            if (grt == 2 && !e.bool("MNA", false)) issues.add("mask using the fill's brightness");
            Map<String, Object> mask = element(maskObj, m);
            kids = new ArrayList<>();
            if (mask != null) {
                mask.put("hasClippingMask", true);
                mask.put("clippingMaskMode", 0);
                mask.put("name", "Mask");
                // A path mask (not "Show fill and stroke") only gives its shape: Sketch would draw the fill.
                if (grt == 2 && e.bool("MNA", false) && style(mask) != null) {
                    for (Object o : list(style(mask), "fills")) ((Map<String, Object>) o).put("isEnabled", false);
                    for (Object o : list(style(mask), "borders")) ((Map<String, Object>) o).put("isEnabled", false);
                    list(style(mask), "shadows").clear();
                    list(style(mask), "innerShadows").clear();
                }
                kids.add(mask);
            }
            List<FwNode> rest = new ArrayList<>(ks.subList(1, ks.size()));
            Collections.reverse(rest);
            for (FwNode c : rest) {
                Map<String, Object> l = element(c, m);
                if (l != null) kids.add(l);
            }
        } else kids = elements(elm, m);
        Map<String, Object> g = group("Group", kids);
        g.put("style", emptyStyle());
        return g;
    }

    /**
     * A grey mask for Affinity from a Fireworks bitmap mask (white shows, black hides): Fireworks uses the
     * inverted brightness of the mask bitmap, times its alpha. The runtime hides everything outside it.
     */
    private BufferedImage affinityMask(FwNode img) {
        BufferedImage bi = bitmaps.build(img);
        if (bi == null) return null;
        double[] tm = matrix(img.get("MTX"));
        if (!isIdentityish(tm)) return null;
        BufferedImage out = new BufferedImage(bi.getWidth(), bi.getHeight(), BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < bi.getHeight(); y++)
            for (int x = 0; x < bi.getWidth(); x++) {
                int c = bi.getRGB(x, y), a = c >>> 24;
                double lum = 0.2126 * ((c >> 16) & 255) + 0.7152 * ((c >> 8) & 255) + 0.0722 * (c & 255);
                int v = (int) Math.round((255 - lum) * a / 255.0);
                out.setRGB(x, y, v * 0x010101);
            }
        return out;
    }

    private Map<String, Object> bitmapLayer(FwNode e, double[] m, List<String> issues) {
        BufferedImage bi = bitmaps.build(e);
        if (bi == null) return null;
        // Affinity gets the colour adjustments as adjustment layers when it can do all of them; else they are baked.
        if (e.get("EFL") != null && !(forAffinity && nativeAdjust && affinityImageAdjust(e.get("EFL")))) bi = ColorAdjust.apply(bi, e.get("EFL"));
        double[] tm = matrix(e.get("MTX"));
        double[] mm = mul(m, tm);
        if (Math.abs(mm[1]) > 1e-6 || Math.abs(mm[2]) > 1e-6 || mm[0] <= 0 || mm[3] <= 0) issues.add("rotated or flipped bitmap");
        double[] p = tf(mm, e.num("XLC", 0), e.num("YLC", 0)); // XOF/YOF are inside the tile buffer
        Map<String, Object> l = bitmap("Bitmap", bi, p[0], p[1]);
        Map<String, Object> fr = frameOf(l);
        fr.put("width", bi.getWidth() * mm[0]);
        fr.put("height", bi.getHeight() * mm[3]);
        if (e.has("MSK")) issues.add("bitmap mask");
        return l;
    }

    private Map<String, Object> bitmap(String name, BufferedImage bi, double x, double y) {
        String ref = image(bi);
        Map<String, Object> l = base("bitmap", name, x, y, bi.getWidth(), bi.getHeight());
        l.put("clippingMask", "{{0, 0}, {1, 1}}");
        l.put("fillReplacesImage", false);
        l.put("image", obj("_class", "MSJSONFileReference", "_ref_class", "MSImageData", "_ref", ref));
        l.put("intendedDPI", 72);
        l.put("style", emptyStyle());
        count("bitmaps written");
        return l;
    }

    private String image(BufferedImage bi) {
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            ImageIO.write(bi, "png", b);
            byte[] data = b.toByteArray();
            StringBuilder h = new StringBuilder();
            for (byte x : MessageDigest.getInstance("SHA-1").digest(data)) h.append(String.format("%02x", x));
            String ref = "images/" + h + ".png";
            images.putIfAbsent(ref, data);
            return ref;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    // ------------------------------------------------------------------ symbols

    /** A symbol instance, or null when its transform has skew (then the caller uses the cached render). */
    private Map<String, Object> symbolInstance(FwNode e, double[] m, int step) {
        FwNode mst = symbols.get(e.str("MSN"));
        if (mst == null) return null;
        double[] tm = matrix(e.get("MTX"));
        int steps = (int) e.num("ANN", 1);
        if (steps > 1) {
            // Animation symbol: move, rotate, scale and fade by step.
            double t = (double) step / (steps - 1);
            double mx = e.num("ANX", 0) * t, my = e.num("ANY", 0) * t, rot = Math.toRadians(e.num("ANR", 0) * t);
            double s = 1 + (e.num("ASC", 100) / 100 - 1) * t;
            double[] r = {Math.cos(rot) * s, Math.sin(rot) * s, -Math.sin(rot) * s, Math.cos(rot) * s, 0, 0};
            tm = mul(new double[]{1, 0, 0, 1, mx, my}, mul(tm, r));
        }
        double[] mm = mul(m, tm);
        boolean button = mst.num("MSY", 0) == 1;
        String[] states = button ? new String[]{"Up", "Over", "Down", "Over While Down"} : new String[]{null};
        List<Map<String, Object>> made = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            Map<String, Object> master = master(mst, i, states[i], Math.sqrt(Math.abs(mm[0] * mm[3] - mm[1] * mm[2])));
            if (master != null) made.add(master);
        }
        if (made.isEmpty()) return null;
        Map<String, Object> master = made.get(0);
        double[] bounds = (double[]) master.get("_bounds");
        Map<String, Object> l;
        boolean simple = Math.abs(mm[1]) < 1e-6 && Math.abs(mm[2]) < 1e-6 && mm[0] > 0 && mm[3] > 0;
        if (simple) {
            l = base("symbolInstance", mst.str("UNM") != null ? mst.str("UNM") : "Symbol",
                    mm[0] * bounds[0] + mm[4], mm[3] * bounds[1] + mm[5], bounds[2] * mm[0], bounds[3] * mm[3]);
            l.put("horizontalSpacing", 0);
            l.put("verticalSpacing", 0);
            l.put("overrideValues", arr());
            // A uniformly scaled instance keeps Sketch's own scale (Scale tool), so text and effects inside grow
            // with it; a plain resize would keep the text at its master size (seen on cs6-layout-shaded-2's "Journal").
            boolean uniform = Math.abs(mm[0] - mm[3]) < 1e-6 * Math.max(1, mm[0]);
            l.put("scale", uniform ? mm[0] : 1);
            l.put("symbolID", master.get("symbolID"));
            l.put("style", emptyStyle());
            count("symbol instances");
        } else {
            // Rotated or skewed: Sketch instances only move and resize, so place the symbol's content inline.
            List<Object> kids = symbolContent(mst, 0, mm);
            l = group(mst.str("UNM") != null ? mst.str("UNM") : "Symbol", kids);
            l.put("style", emptyStyle());
            count("symbol instances placed inline");
        }
        if (steps > 1) {
            double t = (double) step / (steps - 1);
            double op = (e.num("ASO", 1000) + (e.num("AEO", 1000) - e.num("ASO", 1000)) * t) / 1000;
            if (op < 0.9995) list(l, "_opacity").add(op);
        }
        String link = e.str("INM");
        if (link != null && !link.isEmpty()) l.put("name", l.get("name") + " → " + link);
        return l;
    }

    private Map<String, Object> master(FwNode mst, int state, String stateName, double instScale) {
        // Textures keep their document size inside scaled instances, so a textured symbol gets a master per scale.
        double ts = textured(mst) && instScale > 0 && Math.abs(instScale - 1) > 1e-6 ? instScale : 1;
        String key = mst.str("MSN") + "#" + state + (ts != 1 ? "@" + ts : "");
        if (masters.containsKey(key)) return masters.get(key);
        double prevTex = texScale;
        texScale = ts;
        try { return master0(mst, state, stateName, key); } finally { texScale = prevTex; }
    }

    private static boolean textured(FwNode n) {
        if ("FPL".equals(n.tag) && n.hex("FTB", 0) > 0) return true;
        if (n.isContainer()) for (FwNode c : n.children) if (textured(c)) return true;
        return false;
    }

    private Map<String, Object> master0(FwNode mst, int state, String stateName, String key) {
        // A master is in its own coordinates, not the page's: crops of the flattened page would come from
        // the wrong place (seen on cs6-layout-shaded-2), so none are taken inside symbols.
        boolean wasFlat = flatHere;
        flatHere = false;
        List<Object> kids;
        try { kids = symbolContent(mst, state, new double[]{1, 0, 0, 1, 0, 0}); } finally { flatHere = wasFlat; }
        if (state > 0 && kids.isEmpty()) return null;
        double[] b = bounds(kids);
        if (b == null) b = new double[]{0, 0, 1, 1};
        for (Object k : kids) shift(k, -b[0], -b[1]);
        String name = (mst.str("UNM") != null ? mst.str("UNM") : "Symbol") + (stateName != null ? "/" + stateName : "");
        Map<String, Object> ms = base("symbolMaster", name, 0, 0, b[2], b[3]);
        ms.put("allowsOverrides", true);
        ms.put("backgroundColor", color(0xffffffffL, 1));
        ms.put("hasBackgroundColor", false);
        ms.put("hasClickThrough", true);
        ms.put("horizontalRulerData", obj("_class", "rulerData", "base", 0, "guides", arr()));
        ms.put("verticalRulerData", obj("_class", "rulerData", "base", 0, "guides", arr()));
        ms.put("includeBackgroundColorInExport", true);
        ms.put("includeBackgroundColorInInstance", false);
        ms.put("isFlowHome", false);
        ms.put("layers", kids);
        ms.put("overrideProperties", arr());
        ms.put("resizesContent", false);
        ms.put("symbolID", uuid());
        ms.put("style", emptyStyle());
        ms.put("_bounds", b);
        masters.put(key, ms);
        count("symbols");
        return ms;
    }

    private List<Object> symbolContent(FwNode mst, int state, double[] m) {
        List<Object> kids = new ArrayList<>();
        FwNode lyl = mst.get("LYL");
        if (lyl == null) return kids;
        String saved = path;
        path = "symbol " + mst.str("UNM");
        for (FwNode lay : lyl.all("LAY")) {
            if (lay.bool("URL", false)) continue;
            FwNode vif = lay.get("VIF");
            if (vif != null && !vif.bool("VIS", true)) continue;
            FwNode cll = lay.get("CLL");
            if (cll == null) continue;
            List<FwNode> cels = cll.all("CEL");
            if (state >= cels.size()) continue;
            kids.addAll(elements(cels.get(state).get("ELM"), m));
        }
        path = saved;
        return kids;
    }

    // ------------------------------------------------------------------ slices

    private Map<String, Object> slice(FwNode e, double[] m) {
        double[] a = tf(m, e.num("LFT", 0), e.num("TOP", 0)), b = tf(m, e.num("RIT", 0), e.num("BOT", 0));
        String fil = e.str("FIL");
        Map<String, Object> l = base("slice", fil != null && !fil.isEmpty() ? fil : "Slice", Math.min(a[0], b[0]), Math.min(a[1], b[1]),
                Math.abs(b[0] - a[0]), Math.abs(b[1] - a[1]));
        l.put("hasBackgroundColor", false);
        l.put("backgroundColor", color(0xffffffffL, 1));
        String fmt = exportFormat();
        l.put("exportOptions", obj("_class", "exportOptions", "includedLayerIds", arr(), "layerOptions", 0, "shouldTrim", false,
                "exportFormats", arr(obj("_class", "exportFormat", "absoluteSize", 0, "fileFormat", fmt, "name", "", "namingScheme", 0,
                        "scale", 1, "visibleScaleType", 0))));
        String alt = e.str("TDT");
        if (alt != null && !alt.isEmpty()) l.put("name", l.get("name") + " (" + alt + ")");
        count("slices");
        return l;
    }

    /** The document's export format (EXP FMT): GIF, JPEG or PNG for the slices. */
    private String exportFormat() {
        FwNode exp = null;
        for (FwNode p : pages) if (p.get("EXP") != null) { exp = p.get("EXP"); break; }
        if (exp == null && root != null) exp = root.get("EXP");
        long f = exp == null ? 2 : exp.hex("FMT", 2);
        return f == 1 ? "jpg" : f == 0 ? "png" : "png";
    }

    // ------------------------------------------------------------------ JSON helpers

    private static String uuid() { return UUID.randomUUID().toString().toUpperCase(Locale.ROOT); }

    private static String pt(double x, double y) { return "{" + Svg.n(clean(x)) + ", " + Svg.n(clean(y)) + "}"; }

    private static double clean(double v) { return Math.abs(v) < 1e-9 ? 0 : Math.round(v * 1e6) / 1e6; }

    private static double[] parsePt(String s) {
        String[] p = s.replace("{", "").replace("}", "").split(",");
        return new double[]{Double.parseDouble(p[0].trim()), Double.parseDouble(p[1].trim())};
    }

    private static Map<String, Object> color(long argb, double alphaMul) {
        double a = ((argb >>> 24) & 0xff) / 255.0 * alphaMul;
        return obj("_class", "color", "alpha", Math.max(0, Math.min(1, a)), "blue", (argb & 0xff) / 255.0,
                "green", ((argb >> 8) & 0xff) / 255.0, "red", ((argb >> 16) & 0xff) / 255.0);
    }

    private static Map<String, Object> defaultGradient() {
        return obj("_class", "gradient", "elipseLength", 0, "from", "{0.5, 0}", "gradientType", 0, "to", "{0.5, 1}",
                "stops", arr(obj("_class", "gradientStop", "color", color(0xffffffffL, 1), "position", 0),
                        obj("_class", "gradientStop", "color", color(0xff000000L, 1), "position", 1)));
    }

    private static Map<String, Object> emptyStyle() {
        return obj("_class", "style", "do_objectID", uuid(), "endMarkerType", 0, "miterLimit", 10, "startMarkerType", 0, "windingRule", 1,
                "blur", obj("_class", "blur", "isEnabled", false, "center", "{0.5, 0.5}", "motionAngle", 0, "radius", 10, "saturation", 1, "type", 0),
                "borderOptions", obj("_class", "borderOptions", "isEnabled", true, "dashPattern", arr(), "lineCapStyle", 0, "lineJoinStyle", 0),
                "borders", arr(), "fills", arr(), "shadows", arr(), "innerShadows", arr(),
                "colorControls", obj("_class", "colorControls", "isEnabled", false, "brightness", 0, "contrast", 1, "hue", 0, "saturation", 1),
                "contextSettings", obj("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1));
    }

    private static Map<String, Object> base(String cls, String name, double x, double y, double w, double h) {
        return obj("_class", cls, "do_objectID", uuid(), "booleanOperation", -1,
                "exportOptions", obj("_class", "exportOptions", "exportFormats", arr(), "includedLayerIds", arr(), "layerOptions", 0, "shouldTrim", false),
                "frame", obj("_class", "rect", "constrainProportions", false, "height", h, "width", w, "x", x, "y", y),
                "isFixedToViewport", false, "isFlippedHorizontal", false, "isFlippedVertical", false, "isLocked", false, "isTemplate", false,
                "isVisible", true, "layerListExpandedType", 0, "name", name, "nameIsFixed", false, "resizingConstraint", 63, "resizingType", 0,
                "rotation", 0, "shouldBreakMaskChain", false);
    }

    private static Map<String, Object> page(String name) {
        Map<String, Object> p = base("page", name, 0, 0, 0, 0);
        p.put("hasClickThrough", true);
        p.put("horizontalRulerData", obj("_class", "rulerData", "base", 0, "guides", arr()));
        p.put("verticalRulerData", obj("_class", "rulerData", "base", 0, "guides", arr()));
        p.put("layers", arr());
        p.put("style", emptyStyle());
        return p;
    }

    private static Map<String, Object> artboard(String name, double x, double y, double w, double h, long bg) {
        Map<String, Object> a = base("artboard", name, x, y, w, h);
        boolean hasBg = ((bg >>> 24) & 0xff) != 0;
        a.put("backgroundColor", color(hasBg ? bg : 0xffffffffL, 1));
        a.put("hasBackgroundColor", hasBg);
        a.put("hasClickThrough", true);
        a.put("horizontalRulerData", obj("_class", "rulerData", "base", 0, "guides", arr()));
        a.put("verticalRulerData", obj("_class", "rulerData", "base", 0, "guides", arr()));
        a.put("includeBackgroundColorInExport", true);
        a.put("isFlowHome", false);
        a.put("resizesContent", false);
        a.put("layers", arr());
        a.put("style", emptyStyle());
        return a;
    }

    /** A group around layers given in artboard coordinates: its frame fits them, and theirs become relative. */
    private Map<String, Object> group(String name, List<Object> kids) {
        Map<String, Object> g = base("group", name, 0, 0, 0, 0);
        g.put("hasClickThrough", false);
        g.put("layers", kids);
        g.put("style", emptyStyle());
        fitToChildren(g);
        return g;
    }

    @SuppressWarnings("unchecked")
    private static void fitToChildren(Map<String, Object> g) {
        List<Object> kids = (List<Object>) g.get("layers");
        // Opacity of animation steps is kept on the layer until it has a style.
        for (Object k : kids) applyOpacity((Map<String, Object>) k);
        double[] b = bounds(kids);
        if (b == null) b = new double[]{0, 0, 1, 1};
        for (Object k : kids) shift(k, -b[0], -b[1]);
        Map<String, Object> f = frameOf(g);
        f.put("x", b[0]); f.put("y", b[1]); f.put("width", b[2]); f.put("height", b[3]);
    }

    @SuppressWarnings("unchecked")
    private static void applyOpacity(Map<String, Object> l) {
        Object o = l.remove("_opacity");
        if (!(o instanceof List) || ((List<Object>) o).isEmpty()) return;
        Map<String, Object> st = (Map<String, Object>) l.get("style");
        if (st == null) return;
        ((Map<String, Object>) st.get("contextSettings")).put("opacity", ((List<Object>) o).get(0));
    }

    @SuppressWarnings("unchecked")
    private static double[] bounds(List<Object> kids) {
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        for (Object k : kids) {
            Map<String, Object> f = frameOf((Map<String, Object>) k);
            double x = num(f, "x"), y = num(f, "y"), w = num(f, "width"), h = num(f, "height");
            x0 = Math.min(x0, x); y0 = Math.min(y0, y); x1 = Math.max(x1, x + w); y1 = Math.max(y1, y + h);
        }
        if (x0 == Double.MAX_VALUE) return null;
        return new double[]{x0, y0, Math.max(1e-3, x1 - x0), Math.max(1e-3, y1 - y0)};
    }

    @SuppressWarnings("unchecked")
    private static void shift(Object layer, double dx, double dy) {
        Map<String, Object> f = frameOf((Map<String, Object>) layer);
        f.put("x", num(f, "x") + dx);
        f.put("y", num(f, "y") + dy);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> frameOf(Map<String, Object> l) { return (Map<String, Object>) l.get("frame"); }

    @SuppressWarnings("unchecked")
    /**
     * Fireworks advances each line by the largest size x leading of its (non-blank) runs; Sketch takes a
     * paragraph's line height from its first character. Split runs at line breaks and give every run of a
     * paragraph the paragraph's largest line height (exact unless a wrapped paragraph mixes sizes per line).
     */
    private static List<Object> paragraphLineHeights(String text, List<Object> attrs) {
        List<Object> out = arr();
        List<Integer> para = new ArrayList<>();
        for (Object o : attrs) {
            Map<String, Object> at = (Map<String, Object>) o;
            int loc = ((Number) at.get("location")).intValue(), end = loc + ((Number) at.get("length")).intValue();
            int p0 = loc;
            while (p0 < end) {
                int nl = text.indexOf('\n', p0);
                int p1 = nl < 0 || nl >= end ? end : nl + 1;
                Map<String, Object> a = new LinkedHashMap<>((Map<String, Object>) at.get("attributes"));
                if (a.get("paragraphStyle") instanceof Map) a.put("paragraphStyle", new LinkedHashMap<>((Map<String, Object>) a.get("paragraphStyle")));
                out.add(obj("_class", "stringAttribute", "location", p0, "length", p1 - p0, "attributes", a));
                int k = 0;
                for (int i = 0; i < p0; i++) if (text.charAt(i) == '\n') k++;
                para.add(k);
                p0 = p1;
            }
        }
        Map<Integer, Double> best = new java.util.HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            Map<String, Object> at = (Map<String, Object>) out.get(i);
            int loc = ((Number) at.get("location")).intValue(), len = ((Number) at.get("length")).intValue();
            Object ps = ((Map<String, Object>) at.get("attributes")).get("paragraphStyle");
            if (!(ps instanceof Map) || text.substring(loc, loc + len).trim().isEmpty()) continue;
            best.merge(para.get(i), num((Map<String, Object>) ps, "maximumLineHeight"), Math::max);
        }
        for (int i = 0; i < out.size(); i++) {
            Double lh = best.get(para.get(i));
            Object ps = ((Map<String, Object>) ((Map<String, Object>) out.get(i)).get("attributes")).get("paragraphStyle");
            if (lh == null || !(ps instanceof Map)) continue;
            ((Map<String, Object>) ps).put("maximumLineHeight", lh);
            ((Map<String, Object>) ps).put("minimumLineHeight", lh);
        }
        return out;
    }

    /**
     * Fireworks adjusts the colours between the stops too (a hue turn can bend a gradient sharply): give the
     * gradient stops every 1/32 so recolouring them follows the adjusted gradient closely.
     */
    private static void resampleStops(Map<String, Object> g) {
        List<Map<String, Object>> st = new ArrayList<>();
        for (Object o : (List<?>) g.get("stops")) if (o instanceof Map) st.add((Map<String, Object>) o);
        if (st.size() < 2 || st.size() > 40) return;
        st.sort(java.util.Comparator.comparingDouble(a -> num(a, "position")));
        java.util.TreeSet<Double> pos = new java.util.TreeSet<>();
        for (Map<String, Object> a : st) pos.add(num(a, "position"));
        double lo = pos.first(), hi = pos.last();
        for (int k = 0; k <= 32; k++) { double t = k / 32.0; if (t > lo && t < hi) pos.add(t); }
        List<Object> out = arr();
        for (double t : pos) {
            int j = 0;
            while (j < st.size() - 2 && num(st.get(j + 1), "position") < t) j++;
            Map<String, Object> a = st.get(j), b = st.get(j + 1);
            double pa = num(a, "position"), pb = num(b, "position"), u = pb > pa ? Math.max(0, Math.min(1, (t - pa) / (pb - pa))) : 0;
            Map<String, Object> ca = (Map<String, Object>) a.get("color"), cb = (Map<String, Object>) b.get("color");
            Map<String, Object> c = new LinkedHashMap<>(ca);
            for (String k : new String[]{"red", "green", "blue", "alpha"}) c.put(k, num(ca, k) + u * (num(cb, k) - num(ca, k)));
            Map<String, Object> ns = new LinkedHashMap<>(a);
            ns.put("color", c);
            ns.put("position", t);
            out.add(ns);
        }
        g.put("stops", out);
    }

    /** Whether a layer tree holds pixels (bitmaps, image or not-yet-computed fills) or symbol instances. */
    private static boolean hasPictures(Object o) {
        if (o instanceof Map) {
            Map<String, Object> mp = (Map<String, Object>) o;
            Object cls = mp.get("_class");
            if ("bitmap".equals(cls) || "symbolInstance".equals(cls) || mp.containsKey("_raster") || mp.containsKey("_ref")) return true;
            if ("fill".equals(cls) && mp.get("fillType") instanceof Number && ((Number) mp.get("fillType")).intValue() == 4
                    && !Boolean.FALSE.equals(mp.get("isEnabled"))) return true;
            for (Object v : mp.values()) if (hasPictures(v)) return true;
        } else if (o instanceof List) for (Object v : (List<?>) o) if (hasPictures(v)) return true;
        return false;
    }

    /**
     * Applies a colour function to every colour in a layer tree (fills, borders, gradient stops, shadows, text
     * colours). With skipOwnEffects the layer's own shadows are left: Fireworks draws them after the adjustment.
     */
    private static void recolorTree(Object o, java.util.function.UnaryOperator<double[]> f, boolean skipOwnEffects) {
        if (o instanceof Map) {
            Map<String, Object> mp = (Map<String, Object>) o;
            if ("color".equals(mp.get("_class")) && mp.get("red") instanceof Number) {
                double[] c = {num(mp, "red"), num(mp, "green"), num(mp, "blue")};
                f.apply(c);
                mp.put("red", c[0]); mp.put("green", c[1]); mp.put("blue", c[2]);
                return;
            }
            if ("gradient".equals(mp.get("_class")) && mp.get("stops") instanceof List) resampleStops(mp);
            for (Map.Entry<String, Object> en : mp.entrySet()) {
                if (skipOwnEffects && en.getKey().equals("style") && en.getValue() instanceof Map) {
                    for (Map.Entry<String, Object> se : ((Map<String, Object>) en.getValue()).entrySet())
                        if (!se.getKey().equals("shadows") && !se.getKey().equals("innerShadows")) recolorTree(se.getValue(), f, false);
                    continue;
                }
                recolorTree(en.getValue(), f, false);
            }
        } else if (o instanceof List) for (Object v : (List<?>) o) recolorTree(v, f, false);
    }

    private static Map<String, Object> style(Map<String, Object> l) { return (Map<String, Object>) l.get("style"); }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Map<String, Object> m, String k) {
        Object o = m.get(k);
        if (o == null) { o = new ArrayList<>(); m.put(k, o); }
        return (List<Object>) o;
    }

    private static double num(Map<String, Object> m, String k) { return ((Number) m.get(k)).doubleValue(); }

    // ------------------------------------------------------------------ affine maths (a b c d e f, like SVG)

    private static double[] matrix(FwNode mtx) {
        if (mtx == null) return new double[]{1, 0, 0, 1, 0, 0};
        return new double[]{mtx.num("M00", 1), mtx.num("M01", 0), mtx.num("M10", 0), mtx.num("M11", 1), mtx.num("M20", 0), mtx.num("M21", 0)};
    }

    private static double[] mul(double[] p, double[] q) {
        return new double[]{p[0] * q[0] + p[2] * q[1], p[1] * q[0] + p[3] * q[1], p[0] * q[2] + p[2] * q[3], p[1] * q[2] + p[3] * q[3],
                p[0] * q[4] + p[2] * q[5] + p[4], p[1] * q[4] + p[3] * q[5] + p[5]};
    }

    private static double[] tf(double[] m, double x, double y) {
        return new double[]{m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5]};
    }
}
