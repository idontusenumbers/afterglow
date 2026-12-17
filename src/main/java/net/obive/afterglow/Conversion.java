package net.obive.afterglow;

import net.obive.afterglow.fireworks.FireworksPng;
import net.obive.afterglow.fireworks.FwNode;
import net.obive.afterglow.svg.SvgConverter;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Converts one Fireworks PNG and keeps everything a caller may want to show: SVG per page, notes, fonts. */
public final class Conversion {
    /** The mode this conversion used (the Sketch export follows it too). */
    public SvgConverter.Mode mode = SvgConverter.Mode.HYBRID;

    public static final class Page {
        public final String title;
        public final String svg;
        public final Map<String, Integer> stats;
        /** Structured conversion notes for this page. */
        public final List<SvgConverter.Issue> issues;
        /** Object path -> blend mode kept in the SVG. */
        public final Map<String, String> blended;
        /** Object path -> live effects drawn as an SVG filter. */
        public final Map<String, List<String>> filtered;
        /** Objects whose colour adjustments Affinity gets as native adjustment layers. */
        public final java.util.Set<String> affinityAdjusted;
        /** Objects whose colour adjustments the Sketch export applies to their colours, which stay editable. */
        public final java.util.Set<String> sketchRecolored;
        /** Font family -> installed, for the fonts on this page. */
        public final Map<String, Boolean> fonts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        /** True when the PNG's flattened image shows this page, so it can serve as the reference picture. */
        public final boolean showsFlattened;
        /** Fireworks' picture of the page as an SVG image definition (id fw-flat), for the PDF; null if none. */
        private final String flatDef;
        Page(String title, String svg, SvgConverter sc) {
            this.title = title; this.svg = svg;
            this.showsFlattened = sc.flatIsThisPage;
            this.flatDef = sc.flatIsThisPage && !sc.blended.isEmpty() && !svg.contains("id=\"fw-flat\"") ? sc.flatImageDef() : null;
            this.stats = Collections.unmodifiableMap(new LinkedHashMap<>(sc.stats));
            this.issues = Collections.unmodifiableList(new ArrayList<>(sc.issues));
            this.blended = Collections.unmodifiableMap(new LinkedHashMap<>(sc.blended));
            this.filtered = Collections.unmodifiableMap(new LinkedHashMap<>(sc.filtered));
            this.affinityAdjusted = Collections.unmodifiableSet(new java.util.HashSet<>(sc.affinityAdjusted));
            this.sketchRecolored = Collections.unmodifiableSet(new java.util.HashSet<>(sc.sketchRecolored));
            for (String f : sc.fontsUsed) fonts.put(f, !sc.missingFonts.contains(f));
        }

        /**
         * The SVG to draw this page's PDF from: the page's SVG, with Fireworks' picture of the page added (unused by
         * the SVG itself) when it has blend modes, which the PDF then takes from that picture.
         */
        /** True when the PDF draws this page's blend modes from Fireworks' picture rather than as Normal. */
        public boolean pdfBlendsFromPicture() {
            return showsFlattened && !blended.isEmpty() && (flatDef != null || svg.contains("id=\"fw-flat\""));
        }

        public String pdfSvg() {
            if (flatDef == null) return svg;
            int d = svg.indexOf("<defs>");
            if (d >= 0) return svg.substring(0, d + 6) + "\n" + flatDef + svg.substring(d + 6);
            int s = svg.indexOf("<svg");
            int e = s < 0 ? -1 : svg.indexOf('>', s);
            return e < 0 ? svg : svg.substring(0, e + 1) + "<defs>" + flatDef + "</defs>" + svg.substring(e + 1);
        }
    }

    public final Path source;
    public final String baseName;
    public final List<Page> pages = new ArrayList<>();
    /** Things that could not be converted exactly (one line each). */
    public final List<String> notes = new ArrayList<>();
    /** Font family -> installed on this machine. */
    public final Map<String, Boolean> fonts = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    /** Fireworks' own flattened image (the normal PNG content). */
    public final BufferedImage flattened;
    public final FireworksPng fw;

    private Conversion(Path source, FireworksPng fw, BufferedImage flat) {
        this.source = source;
        this.fw = fw;
        this.flattened = flat;
        this.baseName = source.getFileName().toString().replaceFirst("(?i)\\.png$", "");
    }

    /** Which page the PNG's flattened image shows: the one whose object names match the document root's. */
    public static int flatPage(FwNode root, List<FwNode> pages, java.util.Map<String, FwNode> byId) {
        String want = names(root, new StringBuilder(), byId, 0).toString();
        for (int i = 0; i < pages.size(); i++)
            if (names(pages.get(i), new StringBuilder(), byId, 0).toString().equals(want)) return i;
        return -1;
    }

    /** Object names in document order; a master page reference (MPL) stands for the master page's names. */
    private static StringBuilder names(FwNode n, StringBuilder b, java.util.Map<String, FwNode> byId, int depth) {
        if (n.children == null || depth > 3) return b;
        for (FwNode c : n.children) {
            if (c.tag.equals("OBN")) b.append(c.value).append('|');
            else if (c.tag.equals("MPL") && byId.get(c.str("PID")) != null) names(byId.get(c.str("PID")), b, byId, depth + 1);
            else if (c.isContainer() && !c.tag.equals("LSM") && !c.tag.equals("MSL")) names(c, b, byId, depth); // MSL: the symbol library, kept only on the document
        }
        return b;
    }

    /** Throws IOException with a readable message when the file is not a Fireworks PNG. */
    public static Conversion run(Path in, SvgConverter.Options opt) throws IOException {
        FireworksPng fw = FireworksPng.read(in);
        BufferedImage flat = null;
        try { flat = ImageIO.read(new ByteArrayInputStream(fw.pngBytes)); } catch (IOException ignored) { }
        Conversion c = new Conversion(in, fw, flat);
        c.mode = opt.mode;
        if (fw.tree == null || fw.tree.isEmpty())
            throw new NotFireworksException("This PNG isn't a Fireworks file. It has no layers to convert: it was probably exported, or saved by another app.", "The mkTS chunk holds no Fireworks layer data");
        FwNode root = null;
        List<FwNode> pages = new ArrayList<>();
        for (FwNode n : fw.tree) {
            if (n.tag.equals("MKB")) root = n;
            if (n.tag.equals("PDC")) pages.add(n);
        }
        if (root == null) throw new NotFireworksException("This file has Fireworks data, but no Fireworks document in it.", "No MKB node in the mkTS tree");
        if (pages.isEmpty()) pages.add(root);
        java.util.Map<String, FwNode> byId = new java.util.HashMap<>(), shared = new java.util.HashMap<>();
        List<FwNode> holders = new ArrayList<>(pages);
        holders.add(0, root);
        for (FwNode p : holders) {
            if (p.str("PID") != null && p != root) byId.put(p.str("PID"), p);
            FwNode lsm = p.get("LSM");
            if (lsm != null) for (FwNode lse : lsm.all("LSE")) shared.putIfAbsent(lse.str("UID"), lse);
        }
        for (int i = 0; i < pages.size(); i++) {
            FwNode page = pages.get(i);
            SvgConverter sc = new SvgConverter(fw, root, opt);
            sc.pagesById = byId;
            sc.sharedLayers = shared;
            sc.flatIsThisPage = pages.size() == 1 || i == flatPage(root, pages, byId);
            String title = page.str("PGN") != null ? c.baseName + " – " + page.str("PGN") : c.baseName;
            String svg = sc.convert(page, title);
            c.pages.add(new Page(title, svg, sc));
            for (String n : sc.report) c.notes.add((pages.size() > 1 ? "page " + (i + 1) + ": " : "") + n);
            for (String f : sc.fontsUsed) c.fonts.put(f, !sc.missingFonts.contains(f));
        }
        return c;
    }
}
