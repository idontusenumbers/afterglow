package net.obive.afterglow.ai;

import net.obive.afterglow.affinityscript.AffinityWriter;

import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Shape;
import java.awt.font.FontRenderContext;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.geom.PathIterator;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.AttributedString;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes Illustrator's native art stream (the "AI text format", the PostScript dialect Illustrator
 * stores in an .ai file's private data) for a converted document, from the same layer model the
 * Sketch and Affinity exports use.
 *
 * <p>The operators follow Adobe's published Illustrator File Format Specification (version 7) as
 * extended by later versions, cross-checked against two MIT-licensed open source readers/writers that
 * worked the modern form out from real files: ai-file by Lucas Goncalves
 * (github.com/goncalveslucasv/ai-file) and IllustratorKit by Hugo Delaunay
 * (github.com/focale-editor/illustratorkit). No code was copied; the operand layouts (Xa, Xy, Bd/Bs/Bg,
 * XI rasters, artboard dictionaries, Lb) match what both document.
 *
 * <p>Written: artboards (one per page/frame), one layer per artboard, groups, clipping groups, paths with
 * any number of solid or gradient fills and strokes (each fill/stroke becomes its own path, grouped),
 * opacity and blend modes, embedded images with alpha, and text as outlines. Effects (shadows, glows,
 * blur), bitmap masks and blend modes Illustrator lacks are left out and listed in the notes.
 *
 * <p>Art space is in points with y pointing up; the model has y pointing down, so y is negated.
 */
public final class AiNative {
    private final AffinityWriter src;
    private final List<String> notes = new ArrayList<>();
    private final StringBuilder body = new StringBuilder();
    private final StringBuilder gradients = new StringBuilder();
    private double canvasX, canvasK;
    /** Artboard coordinates to the art space's y-down form (see art()), for the artboard being written. */
    private AffineTransform boardM = new AffineTransform();
    /** Art styles (live effects) defined so far, for the setup section; keyed by their text. */
    private final StringBuilder artStyles = new StringBuilder();
    private final Map<String, String> artStyleNames = new java.util.HashMap<>();
    private final Map<String, String> gradientNames = new HashMap<>();
    private final Map<String, Object> masters = new HashMap<>();
    private Map<String, byte[]> images;
    private final Map<String, BufferedImage> decoded = new HashMap<>();
    private final List<double[]> boards = new ArrayList<>();
    private final List<String> boardNames = new ArrayList<>();
    private final List<String> fontsUsed = new ArrayList<>();
    private static final String EOL = "\r";
    /**
     * Write the stream as Illustrator CS6 (16) does instead of 2020 (24): older versions open the native data
     * instead of falling back to the PDF part. Newer versions read CS6 files too.
     */
    public static final boolean CS6 = !"24".equals(System.getProperty("fw.ai.version", "16"));

    private AiNative(AffinityWriter src) { this.src = src; }

    /** The native stream (Latin-1 text with embedded binary image data) for the whole document. */
    public static byte[] stream(AffinityWriter w, String baseName) throws IOException {
        AiNative a = new AiNative(w);
        byte[] out = a.build(baseName);
        for (String n : a.notes) w.note(n);
        return out;
    }

    // ------------------------------------------------------------------------------------------ document

    @SuppressWarnings("unchecked")
    private byte[] build(String baseName) throws IOException {
        List<Map<String, Object>> pages = src.model(baseName);
        images = src.images();
        List<Object[]> abs = new ArrayList<>();
        double y = 0;
        // Fireworks pages (and frames) first, so artboard 1 is page 1 like the PDF pages; symbols after them.
        for (String kind : new String[]{"artboard", "symbolMaster"})
            for (Map<String, Object> p : pages) {
                double h = 0;
                boolean any = false;
                for (Object o : list(p.get("layers"))) {
                    Map<String, Object> ab = (Map<String, Object>) o;
                    if ("symbolMaster".equals(ab.get("_class"))) masters.put(String.valueOf(ab.get("symbolID")), ab);
                    if (!kind.equals(ab.get("_class"))) continue;
                    Map<String, Object> f = map(ab.get("frame"));
                    abs.add(new Object[]{ab, num(f, "x"), y + num(f, "y"), String.valueOf(p.get("name"))});
                    h = Math.max(h, num(f, "y") + num(f, "height"));
                    any = true;
                }
                if (any) y += Math.ceil(h) + 100; // whole points, so art on every board keeps whole coordinates
            }
        if (abs.isEmpty()) throw new IOException("nothing to write");
        // CS6 keeps art in page coordinates (y up from the bottom of the artboards, as its own files do); 2020
        // puts the top of the first artboard at 0 and runs down into negative y.
        double y0 = 0;
        if (CS6)
            for (Object[] b : abs) y0 = Math.max(y0, (Double) b[2] + num(map(((Map<String, Object>) b[0]).get("frame")), "height"));
        y0 = Math.ceil(y0); // a symbol board with a fractional height would shift every y off whole points
        {
            // CS6 keeps gradient matrices in canvas space: X = canvasX + x, Y = canvasK - y (y down from the
            // top of the first artboard's ruler origin), with the artboards centred on the 16383 pt canvas.
            double ax0 = Double.MAX_VALUE, ax1 = -Double.MAX_VALUE, ay0 = Double.MAX_VALUE, ay1 = -Double.MAX_VALUE;
            for (Object[] b : abs) {
                Map<String, Object> fr = map(((Map<String, Object>) b[0]).get("frame"));
                double bx = (Double) b[1], by = (Double) b[2];
                ax0 = Math.min(ax0, bx); ax1 = Math.max(ax1, bx + num(fr, "width"));
                ay0 = Math.min(ay0, y0 - by - num(fr, "height")); ay1 = Math.max(ay1, y0 - by);
            }
            canvasX = Math.floor(8191.5 - (ax1 - ax0) / 2) - ax0;
            canvasK = Math.floor(8191.5 - (ay1 - ay0) / 2) - ay0 + (y0 - (Double) abs.get(0)[2]);
        }
        ByteArrayOutputStream bodyBytes = new ByteArrayOutputStream();
        for (Object[] b : abs) {
            Map<String, Object> ab = (Map<String, Object>) b[0];
            Map<String, Object> f = map(ab.get("frame"));
            double bx = (Double) b[1], by = (Double) b[2], bw = num(f, "width"), bh = num(f, "height");
            String name = ab.get("name") != null ? String.valueOf(ab.get("name")) : (String) b[3];
            boards.add(new double[]{bx, y0 - by, bx + bw, y0 - (by + bh)});
            boardNames.add(name);
            line("%AI5_BeginLayer");
            int ci = (boards.size() - 1) % LAYER_COLOURS.length;
            // visible, preview, enabled, printing, dimmed, multi-layer masks, ?, colour index, colour (as Illustrator CS6 writes it)
            line("1 1 1 1 0 0 1 " + ci + " " + LAYER_COLOURS[ci] + " 0 50 0 Lb");
            line(str(name) + " Ln");
            if (!CS6) line("0 AE"); // CS6 rejects AE ("illegal or misplaced operator")
            // The artboard's background colour, as a locked rectangle at the bottom of its layer.
            if (Boolean.TRUE.equals(ab.get("hasBackgroundColor")) && ab.get("backgroundColor") != null) {
                List<double[]> rect = List.of(new double[]{bx, y0 - by, 0}, new double[]{bx + bw, y0 - by, 0}, new double[]{bx + bw, y0 - (by + bh), 0}, new double[]{bx, y0 - (by + bh), 0});
                prefix();
                state(1, map(ab.get("backgroundColor")), null, 0, 1, "Normal");
                path(List.of(rect), List.of(true), "f", true);
            }
            slices.clear();
            boardM = AffineTransform.getTranslateInstance(bx, by - y0);
            layers(list(ab.get("layers")), boardM);
            line("LB");
            line("%AI5_EndLayer--");
            if (!slices.isEmpty()) webLayer(abs.size() > 1 ? "Web Layer (" + name + ")" : "Web Layer");
            flush(bodyBytes);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header(baseName, abs.size() + webLayers).getBytes(StandardCharsets.ISO_8859_1));
        out.write(bodyBytes.toByteArray());
        out.write((EOL + "%%PageTrailer" + EOL + "gsave annotatepage grestore showpage" + EOL + "%%Trailer" + EOL + "%%EOF" + EOL)
            .getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    /** Slices of the artboard being written: art-space corners and the slice's name (its file name). */
    private final List<Object[]> slices = new ArrayList<>();
    private int webLayers;
    private final java.util.Set<String> artUids = new java.util.HashSet<>();

    /** The artboard's slices as red outlined rectangles, named after their files, on a hidden non-printing layer. */
    @SuppressWarnings("unchecked")
    private void webLayer(String name) {
        webLayers++;
        line("%AI5_BeginLayer");
        // hidden, preview, enabled, not printing (see the Lb fields above); red, like Fireworks' slice overlay
        line("0 1 1 0 0 0 1 1 255 79 79 0 50 0 Lb");
        line(str(name) + " Ln");
        if (!CS6) line("0 AE");
        Map<String, Object> red = new HashMap<>();
        red.put("red", 1.0); red.put("green", 0.0); red.put("blue", 0.0);
        for (Object[] sl : slices) {
            prefix();
            state(0, null, red, 1, 1, 0, null);
            path(List.of((List<double[]>) sl[0]), List.of(true), "s", true);
            artName((String) sl[1]);
        }
        line("LB");
        line("%AI5_EndLayer--");
    }

    /**
     * Names the object just written, as Illustrator stores an object's name: an XML id in its art dictionary
     * (spaces become "_", other characters "_xHH_"; repeats get "_2_", "_3_" ...).
     */
    private void artName(String name) {
        StringBuilder id = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = Character.isLetter(c) && c < 128 || c == '_' || i > 0 && (Character.isDigit(c) && c < 128 || c == '-' || c == '.' || c == ':');
            if (c == ' ') id.append('_');
            else if (ok) id.append(c);
            else id.append(String.format("_x%02X_", (int) c));
        }
        String uid = id.toString(), base = uid;
        for (int k = 2; !artUids.add(uid); k++) uid = base + "_" + k + "_";
        line("%_/ArtDictionary :");
        line("%_/XMLUID : " + str(uid) + " ; (AI10_ArtUID) ,");
        line("%_;");
        line("%_");
    }

    /** Header comments, gradient definitions and the document dictionary with the artboards. */
    private String header(String title, int layers) {
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        for (double[] b : boards) { x0 = Math.min(x0, b[0]); x1 = Math.max(x1, b[2]); y0 = Math.min(y0, b[3]); y1 = Math.max(y1, b[1]); }
        double[] c = boards.get(0);
        StringBuilder h = new StringBuilder();
        java.util.function.Consumer<String> L = s -> h.append(s).append(EOL);
        L.accept("%!PS-Adobe-3.0 ");
        L.accept(CS6 ? "%%Creator: Adobe Illustrator(R) 16.0" : "%%Creator: Adobe Illustrator(R) 24.0");
        L.accept(CS6 ? "%%AI8_CreatorVersion: 16.0.0" : "%%AI8_CreatorVersion: 24.0.0");
        L.accept("%%For: (Afterglow)");
        L.accept("%%Title: " + str(title + ".ai"));
        L.accept("%%BoundingBox: " + (long) Math.floor(x0) + " " + (long) Math.floor(y0) + " " + (long) Math.ceil(x1) + " " + (long) Math.ceil(y1));
        L.accept("%%HiResBoundingBox: " + n(x0) + " " + n(y0) + " " + n(x1) + " " + n(y1));
        L.accept("%%DocumentProcessColors: Cyan Magenta Yellow Black");
        L.accept("%%DocumentFonts: (none)");
        L.accept("%%DocumentNeededFonts: (none)");
        if (CS6) L.accept("%%Canvassize: 16383");
        L.accept(CS6 ? "%AI5_FileFormat 12.0" : "%AI5_FileFormat 14.0");
        L.accept(CS6 ? "%AI12_BuildNumber: 682" : "%AI12_BuildNumber: 1");
        L.accept("%AI3_ColorUsage: Color");
        L.accept("%AI7_ImageSettings: 0");
        L.accept("%%RGBProcessColor: 0 0 0 ([Registration])");
        L.accept("%AI3_Cropmarks: " + n(c[0]) + " " + n(c[3]) + " " + n(c[2]) + " " + n(c[1]));
        L.accept("%AI3_DocumentPreview: None");
        L.accept("%AI5_ArtSize: 14400 14400");
        L.accept("%AI5_RulerUnits: 6");
        if (!CS6) L.accept("%AI24_LargeCanvasScale: 1");
        L.accept("%AI9_ColorModel: 1");
        L.accept("%AI5_ArtFlags: 0 0 0 1 0 0 1 0 0");
        L.accept("%AI5_TargetResolution: 800");
        L.accept("%AI5_NumLayers: " + layers);
        L.accept("%AI9_OpenToView: " + n(c[0] - 20) + " " + n(c[1] + 20) + " 1 1500 900 18 0 0 6 43 0 0 0 1 1 0 1 1 0 1");
        L.accept("%AI5_OpenViewLayers: 7");
        L.accept("%AI7_GridSettings: 72 8 72 8 1 0 0.8 0.8 0.8 0.9 0.9 0.9");
        L.accept("%AI9_Flatten: 1");
        L.accept("%AI12_CMSettings: 00.MO");
        L.accept("%%EndComments");
        L.accept("%%BeginProlog");
        L.accept("%%EndProlog");
        L.accept("%%BeginSetup");
        if (!gradientNames.isEmpty()) h.append(gradientNames.size()).append(" Bn").append(EOL);
        h.append(gradients);
        if (artStyles.length() > 0)
            h.append("%AI5_Begin_NonPrinting").append(EOL).append("Np").append(EOL).append("%AI9_BeginArtStyles").append(EOL)
                .append(artStyles).append("%AI9_EndArtStyles").append(EOL).append("%AI5_End_NonPrinting--").append(EOL);
        L.accept("%AI9_BeginDocumentData");
        L.accept("%_/Document :");
        L.accept("%_/Dictionary :");
        L.accept("%_/Array :");
        for (int i = 0; i < boards.size(); i++) {
            double[] b = boards.get(i);
            L.accept("%_/Dictionary :");
            L.accept("%_" + str(boardNames.get(i)) + " /UnicodeString (Name) ,");
            L.accept("%_" + n(b[0]) + " " + n(b[1]) + " /RealPointRelToROrigin (PositionPoint1) ,");
            L.accept("%_" + n(b[2]) + " " + n(b[3]) + " /RealPointRelToROrigin (PositionPoint2) ,");
            // CS6: the board's bottom left on its 16383 pt canvas, with the artboards centred as CS6 places them.
            if (CS6) L.accept("%_" + n(Math.floor(8191.5 - (x1 - x0) / 2) - x0 + b[0]) + " " + n(Math.floor(8191.5 - (y1 - y0) / 2) - y0 + b[3]) + " /RealPoint (RulerOrigin) ,");
            else L.accept("%_" + n(b[0]) + " " + n(b[1]) + " /RealPoint (RulerOrigin) ,");
            L.accept("%_" + str(java.util.UUID.nameUUIDFromBytes((title + "/" + i).getBytes(StandardCharsets.UTF_8)).toString()) + " /String (ArtboardUUID) ,");
            L.accept("%_" + (i == 0 ? 1 : 0) + " /Bool (IsArtboardSelected) ,");
            L.accept("%_0 /Bool (IsArtboardDefaultName) ,");
            L.accept("%_1 /Real (PAR) ,");
            L.accept("%_0 /Int (DisplayMark) ,");
            L.accept("%_; ,");
        }
        L.accept("%_; (ArtboardArray) ,");
        L.accept("%_0 /Int (CropAreaActive) ,");
        L.accept("%_; /Recorded ,");
        L.accept("%_/Dictionary : /NotRecorded ,");
        L.accept("%_" + boards.size() + " /Int (LastArtboardID) ,");
        L.accept("%_; /NotRecorded ,");
        L.accept("%_;");
        L.accept("%AI9_EndDocumentData");
        if (!textDoc.isEmpty()) h.append(textDoc.setup(canvasX, canvasK, EOL));
        h.append("%%EndSetup");
        // The explicit starting state every following object can rely on.
        h.append(EOL).append("0 A 0 Xw 0 Ap 0 D 0 XR 0 O 0 R 0 g 0 G 0 J 0 j 1 w 10 M [] 0 d 0 1 0 0 0 Xy");
        return h.toString();
    }

    // ------------------------------------------------------------------------------------------ layers

    @SuppressWarnings("unchecked")
    private void layers(List<Object> ls, AffineTransform m) {
        for (int i = 0; i < ls.size(); i++) {
            Map<String, Object> l = (Map<String, Object>) ls.get(i);
            AffineTransform lm = then(m, local(l));
            if (Boolean.TRUE.equals(l.get("hasClippingMask"))) {
                // The mask shape clips the siblings above it until one breaks the chain: a clip group, whose
                // clipping path is written last (topmost) and paints nothing.
                List<Object> rest = new ArrayList<>();
                for (i++; i < ls.size() && !Boolean.TRUE.equals(((Map<String, Object>) ls.get(i)).get("shouldBreakMaskChain")); i++) rest.add(ls.get(i));
                i--;
                Geometry g = geometry(l, lm);
                if (g == null) { layers(rest, m); continue; }
                line("q");
                node(l, lm);          // the mask shape itself is drawn too (Sketch/Fireworks show its fill)
                layers(rest, m);
                clipPath(g);
                clipClose();
                continue;
            }
            node(l, lm);
        }
    }

    private static AffineTransform local(Map<String, Object> l) {
        Map<String, Object> f = map(l.get("frame"));
        double x = f == null ? 0 : num(f, "x"), y = f == null ? 0 : num(f, "y");
        AffineTransform a = AffineTransform.getTranslateInstance(x, y);
        Object r = l.get("rotation");
        if (r instanceof Number && ((Number) r).doubleValue() != 0 && f != null) {
            double cx = num(f, "width") / 2, cy = num(f, "height") / 2;
            a.translate(cx, cy);
            a.rotate(-((Number) r).doubleValue() * Math.PI / 180);
            a.translate(-cx, -cy);
        }
        return a;
    }

    private static AffineTransform then(AffineTransform a, AffineTransform b) {
        AffineTransform r = new AffineTransform(a);
        r.concatenate(b);
        return r;
    }

    @SuppressWarnings("unchecked")
    private void node(Map<String, Object> l, AffineTransform m) {
        // Hidden layers stay in the file, hidden (Xw on each object), as Illustrator does.
        boolean wasHidden = hidden;
        if (Boolean.FALSE.equals(l.get("isVisible"))) hidden = true;
        String cls = String.valueOf(l.get("_class"));
        Map<String, Object> f = map(l.get("frame"));
        double w = f == null ? 0 : num(f, "width"), h = f == null ? 0 : num(f, "height");
        double[] ob = opacityBlend(l);
        effectsNote(l);
        Map<String, Object> lst = map(l.get("style"));
        List<Object> fx = lst == null ? List.of() : list(lst.get("_aiEffects"));
        if (!fx.isEmpty() && !solidPath(l)) {
            effectGroup(l, m, ob, fx);
            hidden = wasHidden;
            return;
        }
        java.util.function.UnaryOperator<double[]> outer = recolor;
        recolor = withRecolor(l, outer);
        switch (cls) {
            case "group": {
                Map<String, Object> aff = map(l.get("_aff"));
                Map<String, Object> mask = aff == null ? null : map(aff.get("mask"));
                BufferedImage mi = mask == null ? null : image(String.valueOf(mask.get("ref")));
                groupOpen();
                layers(list(l.get("layers")), m);
                if (mi != null) {
                    line("U");
                    opacityMask(mi, then(m, AffineTransform.getTranslateInstance(num(mask, "x"), num(mask, "y"))));
                    // A masked group's style record: 1 at the end (CS6's own masked groups).
                    line((int) ob[1] + " " + n(ob[0]) + " 0 2 1 Xy");
                    line("0 J 0 j 1 w 10 M []0 d");
                    line("0 XR");
                    line("0 0 Xd");
                    line("6 () XW");
                    if (ob[0] < 1 || ob[1] != 0) line("0 1 0 0 0 Xy");
                } else groupClose(ob);
                break;
            }
            case "symbolInstance": {
                Map<String, Object> ms = (Map<String, Object>) masters.get(String.valueOf(l.get("symbolID")));
                groupOpen();
                if (ms != null) {
                    Map<String, Object> mf = map(ms.get("frame"));
                    double sx = num(mf, "width") > 0 ? w / num(mf, "width") : 1, sy = num(mf, "height") > 0 ? h / num(mf, "height") : 1;
                    layers(list(ms.get("layers")), then(m, AffineTransform.getScaleInstance(sx, sy)));
                }
                groupClose(ob);
                break;
            }
            case "shapePath": case "rectangle": case "oval": case "triangle": case "polygon": case "star": case "shapeGroup":
                shape(l, m, w, h, ob);
                break;
            case "bitmap":
                image(l, m, w, h, ob);
                break;
            case "text":
                text(l, m, w, h, ob);
                break;
            case "slice": {
                // Kept as named rectangles on a hidden, non-printing "Web Layer" after the artboard's layer
                // (as the SVG export does); Illustrator's own slices are not written.
                List<double[]> rect = new ArrayList<>();
                for (double[] c : new double[][]{{0, 0}, {w, 0}, {w, h}, {0, h}}) {
                    double[] a = art(m, c[0], c[1]);
                    rect.add(new double[]{a[0], a[1], 0});
                }
                slices.add(new Object[]{rect, l.get("name") == null ? "Slice" : String.valueOf(l.get("name"))});
                break;
            }
            default:
                notes.add("Illustrator: " + label(l) + " (" + cls + ") is not written yet");
        }
        recolor = outer;
        hidden = wasHidden;
    }

    /** The colour adjustments in effect inside l: its own ("_aiRecolor", applied first) then the enclosing ones. */
    @SuppressWarnings("unchecked")
    private static java.util.function.UnaryOperator<double[]> withRecolor(Map<String, Object> l, java.util.function.UnaryOperator<double[]> outer) {
        Map<String, Object> st = map(l.get("style"));
        List<Object> adj = st == null ? List.of() : list(st.get("_aiRecolor"));
        if (adj.isEmpty()) return outer;
        List<Map<String, Object>> ps = new ArrayList<>();
        for (Object o : adj) ps.add((Map<String, Object>) o);
        java.util.function.UnaryOperator<double[]> own = net.obive.afterglow.svg.ColorAdjust.recolor(ps);
        return outer == null ? own : c -> outer.apply(own.apply(c));
    }

    private static final Set<String> SHAPES = Set.of("shapePath", "rectangle", "oval", "triangle", "polygon", "star", "shapeGroup");

    /** A path painted by one solid fill and nothing else: its fill goes into the art style with its live effects. */
    @SuppressWarnings("unchecked")
    private static boolean solidPath(Map<String, Object> l) {
        if (!SHAPES.contains(String.valueOf(l.get("_class")))) return false;
        Map<String, Object> st = map(l.get("style"));
        int solid = 0;
        for (Object o : list(st.get("fills"))) {
            Map<String, Object> f = (Map<String, Object>) o;
            if (Boolean.FALSE.equals(f.get("isEnabled"))) continue;
            if ((int) num(f, "fillType") != 0) return false;
            solid++;
        }
        for (Object o : list(st.get("borders"))) {
            Map<String, Object> b = (Map<String, Object>) o;
            if (!Boolean.FALSE.equals(b.get("isEnabled")) && num(b, "thickness") > 0) return false;
        }
        return solid == 1;
    }

    /**
     * Live effects on anything but a solid-filled path (text, groups, symbols, bitmaps, stroked or gradient paths):
     * a group with an art style that holds only the effects, opacity and blend mode, as Illustrator writes an
     * effect applied to a group or text. First the saved appearance (Fireworks' render: Illustrator shows it
     * until the object is edited), then the live group with "%_" in front of each line.
     */
    @SuppressWarnings("unchecked")
    private void effectGroup(Map<String, Object> l, AffineTransform m, double[] ob, List<Object> fx) {
        String name = artStyle(null, 1, ob[0], (int) ob[1], 0, fx);
        Map<String, Object> live = new HashMap<>(l);
        Map<String, Object> ls = new HashMap<>(map(l.get("style")));
        ls.remove("_aiEffects");
        ls.put("contextSettings", Map.of("_class", "graphicsContextSettings", "blendMode", 0, "opacity", 1));
        live.put("style", ls);
        live.remove("_opacity");
        Map<String, Object> aff = map(l.get("_aff"));
        if (aff != null) { aff = new HashMap<>(aff); aff.remove("blend"); live.put("_aff", aff); }
        prefix();
        line("u");
        // Illustrator applies the art style's opacity and blend to the saved art as well: Fireworks' render of the
        // object (taken before those) is drawn plain. A crop of the finished page already shows them, so it
        // serves only for an object without either; otherwise the object without its effects stands in.
        Map<String, Object> render = usableRender(map(l.get("_aiRender")), ob);
        BufferedImage bi = render == null ? null : image(String.valueOf(render.get("_ref")));
        if (bi != null) {
            AffineTransform pm = new AffineTransform(m);
            pm.translate(num(render, "x"), num(render, "y"));
            rasterRender(bi, pm, render, label(l));
        } else node(live, m);
        line("U");
        line("0 1 0 0 0 Xy");
        line("0 0 Xd");
        line("6 () XW");
        String saved = linePrefix;
        linePrefix = saved + "%_";
        line("u");
        String cls = String.valueOf(l.get("_class"));
        if (cls.equals("group")) {
            java.util.function.UnaryOperator<double[]> outer = recolor;
            recolor = withRecolor(l, outer);
            layers(list(l.get("layers")), m);
            recolor = outer;
        } else node(live, m);
        line("U");
        linePrefix = saved;
        line("1 " + str(name) + " XW");
    }

    private void effectsNote(Map<String, Object> l) {
        Map<String, Object> st = map(l.get("style"));
        if (st == null) return;
        boolean fx = false;
        for (String k : new String[]{"shadows", "innerShadows"})
            for (Object o : list(st.get(k))) if (o instanceof Map && !Boolean.FALSE.equals(((Map<?, ?>) o).get("isEnabled"))) fx = true;
        Map<String, Object> blur = map(st.get("blur"));
        if (blur != null && Boolean.TRUE.equals(blur.get("isEnabled")) && num(blur, "radius") > 0) fx = true;
        if (fx) notes.add("Illustrator: the shadow/glow/blur effects of " + label(l) + " are not written yet");
    }

    /** Opacity (layer opacity times inherited) and blend mode name of a layer. */
    private double[] opacityBlend(Map<String, Object> l) {
        Map<String, Object> st = map(l.get("style"));
        Map<String, Object> cs = st == null ? null : map(st.get("contextSettings"));
        double op = cs != null && cs.get("opacity") instanceof Number ? num(cs, "opacity") : 1;
        for (Object o : list(l.get("_opacity"))) op *= ((Number) o).doubleValue();
        Map<String, Object> aff = map(l.get("_aff"));
        String bm = aff != null && aff.get("blend") != null ? String.valueOf(aff.get("blend"))
            : SKETCH_BLEND[Math.min(SKETCH_BLEND.length - 1, Math.max(0, (int) (cs == null ? 0 : num(cs, "blendMode"))))];
        int mode = AI_BLEND.indexOf(bm);
        if (mode < 0) { notes.add("Illustrator: blend mode " + bm + " of " + label(l) + " is drawn as Normal (Illustrator has no such mode)"); mode = 0; }
        return new double[]{op, mode};
    }

    private static final String[] SKETCH_BLEND = {"Normal", "Darken", "Multiply", "ColourBurn", "Lighten", "Screen", "ColourDodge",
        "Overlay", "SoftLight", "HardLight", "Difference", "Exclusion", "Hue", "Saturation", "Colour", "Luminosity", "LinearBurn", "Add"};
    /** Illustrator's blend modes in its own numbering (normal 0 ... luminosity 15). */
    private static final List<String> AI_BLEND = List.of("Normal", "Multiply", "Screen", "Overlay", "SoftLight", "HardLight",
        "ColourDodge", "ColourBurn", "Darken", "Lighten", "Difference", "Exclusion", "Hue", "Saturation", "Colour", "Luminosity");

    private void groupOpen() { prefix(); line("u"); }

    /** Closes a group; its opacity and blend go after it, as a style trailer. */
    private void groupClose(double[] ob) {
        line("U");
        // Illustrator ends every group with a "9 () XW" style record; a group's own opacity and blend go in it.
        if (ob[0] < 1 || ob[1] != 0) {
            line((int) ob[1] + " " + n(ob[0]) + " 0 2 0 Xy"); // CS6 writes 2 here for groups
            line("0 0 Xd");
            line("6 () XW"); // CS6 writes 6 for a group with its own opacity or blend
            // Xy is sticky: later objects start from full opacity again.
            line("0 1 0 0 0 Xy");
        } else line("9 () XW");
    }

    /** Ends a clip group (q ... Q), with the style record Illustrator writes after it. */
    private void clipClose() { line("Q"); line("9 () XW"); }

    private boolean hidden;

    /** Illustrator's layer colours: light blue, red, green, blue, yellow, magenta, cyan. */
    private static final String[] LAYER_COLOURS = {"79 128 255", "255 79 79", "79 255 79", "79 79 255", "255 255 79", "255 79 255", "79 255 255"};

    /** What CS6 writes before a text object: no Ap line; "1 Xw" hides it (a hidden editable copy under a render). */
    private void textPrefix() { line("0 A"); line((hidden ? 1 : 0) + " Xw"); }
    private void prefix() { line("0 A"); line((hidden ? 1 : 0) + " Xw"); line("0 Ap"); }

    // ------------------------------------------------------------------------------------------ shapes

    private static final class Geometry {
        final List<List<double[]>> subpaths = new ArrayList<>();   // points: x, y, kind (0 anchor, 1 c1, 2 c2) in art space
        final List<Boolean> closed = new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    private Geometry geometry(Map<String, Object> l, AffineTransform m) {
        Geometry g = new Geometry();
        if ("shapeGroup".equals(l.get("_class"))) {
            for (Object o : list(l.get("layers"))) {
                Map<String, Object> k = (Map<String, Object>) o;
                Map<String, Object> kf = map(k.get("frame"));
                addCurve(k, then(m, local(k)), num(kf, "width"), num(kf, "height"), g);
            }
        } else {
            Map<String, Object> f = map(l.get("frame"));
            addCurve(l, m, num(f, "width"), num(f, "height"), g);
        }
        return g.subpaths.isEmpty() ? null : g;
    }

    private static final Pattern PT = Pattern.compile("\\{\\s*([-\\d.eE+]+)\\s*,\\s*([-\\d.eE+]+)\\s*\\}");
    private static double[] pt(Object s) {
        Matcher mt = PT.matcher(s == null ? "" : String.valueOf(s));
        return mt.find() ? new double[]{Double.parseDouble(mt.group(1)), Double.parseDouble(mt.group(2))} : new double[]{0, 0};
    }

    /** Model points (unit square of the frame) to art-space segments: anchor, then per segment c1, c2, anchor. */
    @SuppressWarnings("unchecked")
    private static void addCurve(Map<String, Object> l, AffineTransform m, double w, double h, Geometry g) {
        List<Object> ps = list(l.get("points"));
        if (ps.isEmpty()) return;
        int n = ps.size();
        double[][] a = new double[n][], in = new double[n][], ou = new double[n][];
        boolean[] hi = new boolean[n], ho = new boolean[n];
        for (int k = 0; k < n; k++) {
            Map<String, Object> p = (Map<String, Object>) ps.get(k);
            double[] pa = pt(p.get("point")), pi = pt(p.get("curveTo")), po = pt(p.get("curveFrom"));
            a[k] = art(m, pa[0] * w, pa[1] * h); in[k] = art(m, pi[0] * w, pi[1] * h); ou[k] = art(m, po[0] * w, po[1] * h);
            hi[k] = Boolean.TRUE.equals(p.get("hasCurveTo")); ho[k] = Boolean.TRUE.equals(p.get("hasCurveFrom"));
        }
        boolean closed = Boolean.TRUE.equals(l.get("isClosed"));
        List<double[]> e = new ArrayList<>();
        e.add(new double[]{a[0][0], a[0][1], 0});
        int segs = closed ? n : n - 1;
        for (int k = 0; k < segs; k++) {
            int p = k, q = (k + 1) % n;
            boolean bez = ho[p] || hi[q];
            if (bez) {
                e.add(new double[]{ou[p][0], ou[p][1], 1});
                e.add(new double[]{in[q][0], in[q][1], 2});
            }
            e.add(new double[]{a[q][0], a[q][1], 0});
        }
        g.subpaths.add(e);
        g.closed.add(closed);
    }

    /** Model point through m, then into art space (y up). */
    private static double[] art(AffineTransform m, double x, double y) {
        double[] p = {x, y};
        m.transform(p, 0, p, 0, 1);
        return new double[]{p[0], -p[1]};
    }

    @SuppressWarnings("unchecked")
    private void shape(Map<String, Object> l, AffineTransform m, double w, double h, double[] ob) {
        Geometry g = geometry(l, m);
        if (g == null) return;
        Map<String, Object> st = map(l.get("style"));
        List<Map<String, Object>> fills = new ArrayList<>(), borders = new ArrayList<>();
        if (st != null) {
            for (Object o : list(st.get("fills"))) {
                Map<String, Object> f = (Map<String, Object>) o;
                if (!Boolean.FALSE.equals(f.get("isEnabled"))) fills.add(f);
            }
            for (Object o : list(st.get("borders"))) {
                Map<String, Object> b = (Map<String, Object>) o;
                if (!Boolean.FALSE.equals(b.get("isEnabled")) && num(b, "thickness") > 0) borders.add(b);
            }
        }
        Map<String, Object> bo = st == null ? null : map(st.get("borderOptions"));
        int fillRule = st != null && num(st, "windingRule") == 1 ? 1 : 0;
        int parts = fills.size() + borders.size();
        if (parts == 0) {
            // Unpainted: keep the shape as an empty path so it is still there to edit.
            prefix();
            state(fillRule, null, null, 0, ob[0], (int) ob[1]);
            path(g.subpaths, g.closed, "n", false);
            return;
        }
        // One painted path per fill and stroke, bottom first; several are grouped, and the group carries
        // the layer's opacity so overlapping parts don't show through each other.
        boolean grouped = parts > 1;
        double op = grouped ? 1 : ob[0];
        int mode = grouped ? 0 : (int) ob[1];
        if (grouped) groupOpen();
        for (Map<String, Object> f : fills) {
            int type = (int) num(f, "fillType");
            double fop = opacity(f) * op;
            if (type == 1 && f.get("gradient") != null) {
                if (list(map(f.get("gradient")).get("stops")).isEmpty()) continue;
                prefix();
                state(fillRule, firstStop(map(f.get("gradient"))), null, 0, 1, mode);
                gradientFill(g, map(f.get("gradient")), fop, m, w, h);
                continue;
            }
            if (type == 4) {
                Map<String, Object> ref = map(f.get("image"));
                BufferedImage bi = image(ref == null ? null : String.valueOf(ref.get("_ref")));
                if (bi == null) { notes.add("Illustrator: the pattern fill of " + label(l) + " is missing"); continue; }
                patternFill(g, bi, f, m, w, h, fop, mode, fillRule, label(l));
                continue;
            }
            Map<String, Object> c = map(f.get("color"));
            List<Object> fx = list(st.get("_aiEffects"));
            if (!grouped && !fx.isEmpty()) { styledFill(g, c, alpha(c), op, mode, fillRule, fx, map(l.get("_aiRender")), m, label(l)); continue; }
            prefix();
            state(fillRule, c, null, 0, fop * alpha(c), mode);
            path(g.subpaths, g.closed, "f", true);
        }
        for (Map<String, Object> b : borders) {
            double bop = opacity(b) * op;
            Map<String, Object> c = map(b.get("color"));
            if (num(b, "fillType") == 1 && b.get("gradient") != null) {
                notes.add("Illustrator: the gradient stroke of " + label(l) + " is drawn with its first colour");
                c = firstStop(map(b.get("gradient")));
            }
            placedStroke(g, (int) num(b, "position"), c, num(b, "thickness"), bop * alpha(c), mode, bo, fillRule);
        }
        if (grouped) groupClose(ob);
    }

    /**
     * A bitmap fill (Fireworks patterns, textures and the gradients Illustrator lacks): the image, tiled
     * from the layer's origin or stretched over the frame, inside a clipping group shaped like the path.
     */
    private void patternFill(Geometry g, BufferedImage bi, Map<String, Object> f, AffineTransform m, double w, double h,
                             double op, int mode, int fillRule, String name) {
        boolean tile = num(f, "patternFillType") == 0;
        BufferedImage img = bi;
        AffineTransform pm;
        if (tile) {
            double sc = num(f, "patternTileScale") > 0 ? num(f, "patternTileScale") : 1;
            int iw = bi.getWidth(), ih = bi.getHeight();
            int nx = (int) Math.ceil(w / (iw * sc)), ny = (int) Math.ceil(h / (ih * sc));
            if ((long) nx * iw * ny * ih > 16_000_000L || nx < 1 || ny < 1) {
                notes.add("Illustrator: the pattern fill of " + name + " is too large to tile; drawn with its average colour");
                prefix();
                state(fillRule, averageColour(bi), null, 0, op, mode, null);
                path(g.subpaths, g.closed, "f", true);
                return;
            }
            img = new BufferedImage(nx * iw, ny * ih, BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D gr = img.createGraphics();
            for (int y = 0; y < ny; y++) for (int x = 0; x < nx; x++) gr.drawImage(bi, x * iw, y * ih, null);
            gr.dispose();
            pm = then(m, AffineTransform.getScaleInstance(sc, sc));
        } else pm = then(m, AffineTransform.getScaleInstance(w / bi.getWidth(), h / (double) bi.getHeight()));
        prefix();
        line("q");
        raster(img, pm, op, mode, name);
        clipPath(g);
        clipClose();
    }

    /**
     * A stroke centred on the path (position 0), inside it (1) or outside it (2). Illustrator strokes are
     * centred; inside and outside become a double-width stroke clipped to the shape or to everything
     * outside it (a compound, even-odd clipping path: a large rectangle with the shape cut out).
     */
    private void placedStroke(Geometry g, int pos, Map<String, Object> c, double width, double op, int mode, Map<String, Object> bo, int fillRule) {
        boolean closed = !g.closed.contains(false);
        if (pos == 0 || !closed) {
            prefix();
            state(fillRule, null, c, width, op, mode, bo);
            path(g.subpaths, g.closed, "s", true);
            return;
        }
        prefix();
        line("q");
        prefix();
        state(fillRule, null, c, 2 * width, op, mode, bo);
        path(g.subpaths, g.closed, "s", true);
        clipPath(g, pos == 2, 4 * width + 10);
        clipClose();
    }

    /**
     * The clipping path of a clip group: geometry painted with nothing, written last (topmost). With
     * {@code outside}, a rectangle grown by {@code margin} around the geometry with the geometry cut out.
     */
    private void clipPath(Geometry g, boolean outside, double margin) {
        List<List<double[]>> sp = new ArrayList<>(g.subpaths);
        if (outside) {
            double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
            for (List<double[]> p : g.subpaths) for (double[] q : p) { x0 = Math.min(x0, q[0]); x1 = Math.max(x1, q[0]); y0 = Math.min(y0, q[1]); y1 = Math.max(y1, q[1]); }
            x0 -= margin; y0 -= margin; x1 += margin; y1 += margin;
            sp.add(0, List.of(new double[]{x0, y0, 0}, new double[]{x1, y0, 0}, new double[]{x1, y1, 0}, new double[]{x0, y1, 0}));
        }
        boolean compound = sp.size() > 1;
        prefix();
        state(outside ? 1 : 0, null, null, 0, 1, 0, null);
        if (compound) line("*u");
        for (int k = 0; k < sp.size(); k++) {
            if (compound && k > 0) prefix();
            line("0 D");
            segments(sp.get(k), true);
            line("h"); line("W"); line("n");
        }
        if (compound) line("*U");
    }

    private void clipPath(Geometry g) { clipPath(g, false, 0); }

    private static double opacity(Map<String, Object> f) {
        Map<String, Object> cs = map(f.get("contextSettings"));
        return cs != null && cs.get("opacity") instanceof Number ? ((Number) cs.get("opacity")).doubleValue() : 1;
    }

    private static double alpha(Map<String, Object> c) {
        return c != null && c.get("alpha") instanceof Number ? num(c, "alpha") : 1;
    }

    private void state(int fillRule, Map<String, Object> fill, Map<String, Object> stroke, double width, double op, double mode) {
        state(fillRule, fill, stroke, width, op, (int) mode, null);
    }

    private void state(int fillRule, Map<String, Object> fill, Map<String, Object> stroke, double width, double op, String mode) {
        state(fillRule, fill, stroke, width, op, Math.max(0, AI_BLEND.indexOf(mode)), null);
    }

    /** The full graphics state for the next object (always written in full: no reliance on stickiness). */
    @SuppressWarnings("unchecked")
    private void state(int fillRule, Map<String, Object> fill, Map<String, Object> stroke, double width, double op, int mode, Map<String, Object> bo) {
        line(fillRule + " XR");
        line(mode + " " + n(Math.max(0, Math.min(1, op))) + " 0 0 0 Xy");
        line("0 O");
        line("0 R");
        if (fill != null) line(rgb(fill) + " Xa");
        if (stroke != null) line(rgb(stroke) + " XA");
        int cap = 0, join = 0;
        String dash = "[] 0 d";
        if (bo != null) {
            int lc = (int) num(bo, "lineCapStyle"), lj = (int) num(bo, "lineJoinStyle");
            cap = lc == 1 ? 1 : lc == 2 ? 2 : 0;
            join = lj == 1 ? 1 : lj == 2 ? 2 : 0;
            List<Object> d = list(bo.get("dashPattern"));
            if (!d.isEmpty()) {
                StringBuilder s = new StringBuilder("[");
                for (int k = 0; k < d.size(); k++) s.append(k > 0 ? " " : "").append(n(((Number) d.get(k)).doubleValue()));
                dash = s + "] 0 d";
            }
        }
        line(n(width > 0 ? width : 1) + " w");
        line(cap + " J");
        line(join + " j");
        line("10 M");
        line(dash);
    }

    /** "c m y k r g b" for an RGB colour (Illustrator records the CMYK equivalent too). */
    /** One segment of a gradient's sampled colour ramp: c m y k r g b, each a constant or hex bytes, then "4 %_Br". */
    private static String rampSegment(double[] from, double[] to) {
        int samples = 2;
        for (int i = 0; i < 7; i++) samples = Math.max(samples, (int) Math.round(Math.abs(to[i] - from[i]) * 255) + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            if (Math.round(from[i] * 255) == Math.round(to[i] * 255)) { sb.append(n(from[i])).append(EOL); continue; }
            sb.append('<').append(EOL);
            for (int k = 0; k < samples; k++) {
                double v = from[i] + (to[i] - from[i]) * k / (samples - 1);
                sb.append(String.format("%02X", (int) Math.round(clamp(v) * 255)));
                if (k % 40 == 39 || k == samples - 1) sb.append(EOL);
            }
            sb.append('>').append(EOL);
        }
        return sb.append("4 %_Br").append(EOL).toString();
    }

    /** Colour adjustments of the objects being written (outermost first), applied to every colour inside them. */
    private java.util.function.UnaryOperator<double[]> recolor;

    private String rgb(Map<String, Object> c) {
        double r = clamp(num(c, "red")), g = clamp(num(c, "green")), b = clamp(num(c, "blue"));
        if (recolor != null) { double[] v = recolor.apply(new double[]{r, g, b}); r = v[0]; g = v[1]; b = v[2]; }
        double k = 1 - Math.max(r, Math.max(g, b));
        double cc = k >= 1 ? 0 : (1 - r - k) / (1 - k), mm = k >= 1 ? 0 : (1 - g - k) / (1 - k), yy = k >= 1 ? 0 : (1 - b - k) / (1 - k);
        return n(cc) + " " + n(mm) + " " + n(yy) + " " + n(k) + " " + n(r) + " " + n(g) + " " + n(b);
    }

    private static double clamp(double v) { return Math.max(0, Math.min(1, v)); }

    /** Writes a (compound) path with the given paint operator ("f", "s", "b" or "n"). */
    private void path(List<List<double[]>> subpaths, List<Boolean> closed, String paint, boolean painted) {
        boolean compound = subpaths.size() > 1;
        if (compound) line("*u");
        for (int k = 0; k < subpaths.size(); k++) {
            if (compound && k > 0) prefix();
            line("0 D");
            segments(subpaths.get(k), closed.get(k));
            line(closed.get(k) ? paint : paint.toUpperCase(Locale.ROOT));
        }
        if (compound) line("*U");
    }

    private void segments(List<double[]> e, boolean closed) {
        double[] first = e.get(0);
        line(n(first[0]) + " " + n(first[1]) + " m");
        for (int k = 1; k < e.size(); k++) {
            double[] p = e.get(k);
            if (p[2] == 1) {
                double[] q = e.get(k + 1), r = e.get(k + 2);
                line(n(p[0]) + " " + n(p[1]) + " " + n(q[0]) + " " + n(q[1]) + " " + n(r[0]) + " " + n(r[1]) + " C");
                k += 2;
            } else line(n(p[0]) + " " + n(p[1]) + " L");
        }
        // Illustrator repeats the first point to close a path (CS6 drew a 4-point rectangle with a bent edge).
        double[] last = e.get(e.size() - 1);
        if (closed && e.size() > 1 && (Math.abs(last[0] - first[0]) > 1e-9 || Math.abs(last[1] - first[1]) > 1e-9))
            line(n(first[0]) + " " + n(first[1]) + " L");
    }

    // ------------------------------------------------------------------------------------------ gradients

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstStop(Map<String, Object> g) {
        List<Object> stops = list(g == null ? null : g.get("stops"));
        return stops.isEmpty() ? null : map(((Map<String, Object>) stops.get(0)).get("color"));
    }

    /**
     * A colour adjustment changes the colours between two stops differently from the stops themselves (a hue
     * turn, a curve): Fireworks adjusts every pixel of the ramp. Extra stops every 1/16 of each segment, taken
     * before the adjustment, keep the adjusted ramp close.
     */
    @SuppressWarnings("unchecked")
    private static List<Object> resampled(List<Object> stops) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < stops.size(); i++) {
            Map<String, Object> a = (Map<String, Object>) stops.get(i);
            out.add(a);
            if (i + 1 == stops.size()) break;
            Map<String, Object> b = (Map<String, Object>) stops.get(i + 1);
            Map<String, Object> ca = map(a.get("color")), cb = map(b.get("color"));
            double pa = num(a, "position"), pb = num(b, "position");
            if (pb - pa < 1e-4 || ca == null || cb == null) continue;
            for (int k = 1; k < 16; k++) {
                double t = k / 16.0;
                Map<String, Object> c = new HashMap<>();
                for (String ch : new String[]{"red", "green", "blue", "alpha"})
                    c.put(ch, chan(ca, ch) + (chan(cb, ch) - chan(ca, ch)) * t);
                Map<String, Object> st = new HashMap<>();
                st.put("position", pa + (pb - pa) * t);
                st.put("color", c);
                out.add(st);
            }
        }
        return out;
    }

    private static double chan(Map<String, Object> c, String ch) { return c.get(ch) instanceof Number ? num(c, ch) : ch.equals("alpha") ? 1 : 0; }

    /** Points along a subpath, with each cubic sampled, for its extent in a direction. */
    private static List<double[]> curvePoints(List<double[]> e) {
        List<double[]> out = new ArrayList<>();
        for (int k = 0; k < e.size(); k++) {
            double[] p = e.get(k);
            if (k > 0 && p[2] == 1 && k + 2 < e.size()) {
                double[] p0 = e.get(k - 1), q = e.get(k + 1), r = e.get(k + 2);
                for (int i = 1; i <= 16; i++) {
                    double t = i / 16.0, u = 1 - t;
                    out.add(new double[]{u * u * u * p0[0] + 3 * u * u * t * p[0] + 3 * u * t * t * q[0] + t * t * t * r[0],
                        u * u * u * p0[1] + 3 * u * u * t * p[1] + 3 * u * t * t * q[1] + t * t * t * r[1]});
                }
                k += 2;
            } else out.add(p);
        }
        return out;
    }

    /**
     * The stops of a ramp that runs from f0 to f1 (as fractions of the original ramp) redistributed over 0..1:
     * stops inside the span move, the ends take the ramp's colour there (the end stops' colours beyond it).
     */
    @SuppressWarnings("unchecked")
    private static List<Object> spanStops(List<Object> stops, double f0, double f1) {
        List<Map<String, Object>> st = new ArrayList<>();
        for (Object o : stops) st.add((Map<String, Object>) o);
        st.sort((p, q) -> Double.compare(num(p, "position"), num(q, "position")));
        List<Object> out = new ArrayList<>();
        if (st.isEmpty()) return out;
        out.add(stopAt(st, f0, 0));
        for (Map<String, Object> s : st) {
            double f = (num(s, "position") - f0) / (f1 - f0);
            if (f > 1e-4 && f < 1 - 1e-4) {
                Map<String, Object> c = new HashMap<>(s);
                c.put("position", f);
                out.add(c);
            }
        }
        out.add(stopAt(st, f1, 1));
        return out;
    }

    private static Map<String, Object> stopAt(List<Map<String, Object>> st, double p, double pos) {
        Map<String, Object> a = st.get(0), b = st.get(st.size() - 1);
        double t = 0;
        if (p <= num(a, "position")) b = a;
        else if (p >= num(b, "position")) a = b;
        else for (int i = 0; i + 1 < st.size(); i++) {
            double pa = num(st.get(i), "position"), pb = num(st.get(i + 1), "position");
            if (p >= pa && p <= pb) { a = st.get(i); b = st.get(i + 1); t = pb - pa < 1e-9 ? 0 : (p - pa) / (pb - pa); break; }
        }
        Map<String, Object> ca = map(a.get("color")), cb = map(b.get("color"));
        Map<String, Object> c = new HashMap<>();
        for (String ch : new String[]{"red", "green", "blue", "alpha"}) {
            double va = ca == null ? (ch.equals("alpha") ? 1 : 0) : chan(ca, ch), vb = cb == null ? va : chan(cb, ch);
            c.put(ch, va + (vb - va) * t);
        }
        Map<String, Object> s = new HashMap<>();
        s.put("position", pos);
        s.put("color", c);
        return s;
    }

    /** Defines a gradient (once per distinct ramp) in the setup section and returns its name. */
    @SuppressWarnings("unchecked")
    private String gradient(Map<String, Object> g, double op) {
        List<Object> stops = new ArrayList<>(list(g.get("stops")));
        if (stops.isEmpty()) return null;
        if (stops.size() == 1) stops.add(stops.get(0));
        stops.sort((p, q) -> Double.compare(num((Map<String, Object>) p, "position"), num((Map<String, Object>) q, "position")));
        if (recolor != null) stops = resampled(stops);
        int gt = (int) num(g, "gradientType");
        if (gt == 2) notes.add("Illustrator: an angular gradient is drawn as a radial one");
        int type = gt == 0 ? 0 : 1;
        // Illustrator lists a linear gradient's stops from the end (position 100) back to the start and reads
        // them that way (ascending stops drew reversed in CS6); radial ones run from the centre out.
        if (type == 0) java.util.Collections.reverse(stops);
        StringBuilder def = new StringBuilder();
        StringBuilder key = new StringBuilder(type + ":");
        // As Illustrator CS6 writes them: colour ramp samples for old readers ("%_Br" is a comment to them),
        // then each stop twice, "%_BS" for old readers and "%_... Bs" for Illustrator 9 and later.
        // A stop is: c m y k r g b, 2 (RGB), opacity, 6, midpoint, position.
        StringBuilder ramp = new StringBuilder();
        double[] prev = null;
        for (Object o : stops) {
            Map<String, Object> s = (Map<String, Object>) o;
            Map<String, Object> c = map(s.get("color"));
            double a = alpha(c) * op;
            String col = rgb(c);
            String stop = col + " 2 " + n(a) + " 6 50 " + n(100 * clamp(num(s, "position")));
            def.append(stop).append(" %_BS").append(EOL).append("%_").append(stop).append(" Bs").append(EOL);
            key.append(stop).append(';');
            double[] cur = java.util.Arrays.stream(col.split(" ")).mapToDouble(Double::parseDouble).toArray();
            if (prev != null) ramp.append(rampSegment(prev, cur));
            prev = cur;
        }
        String name = gradientNames.get(key.toString());
        if (name != null) return name;
        name = "Fireworks Gradient " + (gradientNames.size() + 1);
        gradientNames.put(key.toString(), name);
        gradients.append("%AI5_BeginGradient: ").append(str(name)).append(EOL)
            .append(str(name)).append(' ').append(type).append(' ').append(stops.size()).append(" Bd").append(EOL)
            .append('[').append(EOL)
            .append(ramp)
            .append('[').append(EOL)
            .append(def)
            .append("BD").append(EOL)
            .append("%AI5_EndGradient").append(EOL);
        return name;
    }

    /**
     * A gradient-filled path: geometry, then Bb, the gradient instance (origin, angle and length in art
     * space plus a matrix that makes it elliptical), the fill and BB.
     */
    @SuppressWarnings("unchecked")
    private void gradientFill(Geometry geo, Map<String, Object> g, double op, AffineTransform m, double w, double h) {
        double[] a = pt(g.get("from")), b = pt(g.get("to"));
        double ax = a[0] * w, ay = a[1] * h, bx = b[0] * w, by = b[1] * h;
        Map<String, Object> ga = map(g.get("_aff"));
        double ratio = 1;
        if (ga != null) {
            List<Object> fr = list(ga.get("from")), to = list(ga.get("to"));
            ax = ((Number) fr.get(0)).doubleValue(); ay = ((Number) fr.get(1)).doubleValue();
            bx = ((Number) to.get(0)).doubleValue(); by = ((Number) to.get(1)).doubleValue();
            if (ga.get("ratio") instanceof Number) ratio = ((Number) ga.get("ratio")).doubleValue();
        } else if ((int) num(g, "gradientType") == 1) {
            double len = Math.max(1e-6, Math.hypot(bx - ax, by - ay));
            double ux = -(by - ay) / len, uy = (bx - ax) / len;
            double rn = Math.hypot((bx - ax) / w, (by - ay) / h), k = Math.hypot(ux / w, uy / h);
            double el = g.get("elipseLength") instanceof Number ? num(g, "elipseLength") : 1;
            ratio = k > 0 ? el * rn / k / len : 1;
        }
        if ((int) num(g, "gradientType") == 2) { ax = w / 2; ay = h / 2; bx = w / 2 + Math.max(w, h) / 2; by = h / 2; ratio = 1; }
        double[] o = art(m, ax, ay), e = art(m, bx, by);
        double len = Math.hypot(e[0] - o[0], e[1] - o[1]);
        double ang = Math.toDegrees(Math.atan2(e[1] - o[1], e[0] - o[0]));
        // The matrix scales the gradient across its axis (ellipses), about the origin.
        AffineTransform xf = new AffineTransform();
        if (Math.abs(ratio - 1) > 1e-6) {
            xf.translate(o[0], o[1]);
            xf.rotate(Math.toRadians(ang));
            xf.scale(1, ratio);
            xf.rotate(-Math.toRadians(ang));
            xf.translate(-o[0], -o[1]);
        }
        double t = Math.toRadians(ang), ct = Math.cos(t) * len, st = Math.sin(t) * len;
        AffineTransform gx = new AffineTransform(xf);
        gx.concatenate(new AffineTransform(ct, st, st, -ct, o[0], o[1]));
        // CS6 ignores where a linear gradient starts and ends: on opening it stretches the ramp across the
        // whole shape along the gradient's angle (round 39/40: Bg's origin and length and the Xm hints made no
        // difference; the angle is kept). So the stops are moved to where Fireworks' ramp falls on that span.
        String name = null;
        if ((int) num(g, "gradientType") == 0 && len > 1e-6) {
            double gux = (e[0] - o[0]) / len, guy = (e[1] - o[1]) / len;
            double s0 = Double.MAX_VALUE, s1 = -Double.MAX_VALUE;
            for (List<double[]> sp : geo.subpaths) for (double[] q : curvePoints(sp)) {
                double v = q[0] * gux + q[1] * guy;
                s0 = Math.min(s0, v); s1 = Math.max(s1, v);
            }
            double a0 = o[0] * gux + o[1] * guy;
            if (s1 - s0 > 1e-6 && (Math.abs(s0 - a0) > 0.05 || Math.abs(s1 - a0 - len) > 0.05)) {
                Map<String, Object> g2 = new HashMap<>(g);
                g2.put("stops", spanStops(list(g.get("stops")), (s0 - a0) / len, (s1 - a0) / len));
                name = gradient(g2, op);
            }
        }
        if (name == null) name = gradient(g, op);
        if (name == null) return;
        double[] mx = new double[6];
        gx.getMatrix(mx);
        String gm = n(mx[0]) + " " + n(mx[1]) + " " + n(mx[2]) + " " + n(mx[3]) + " " + n(mx[4]) + " " + n(mx[5]);
        // Illustrator 9+ places a gradient by a matrix on its default placement: linear from the middle of the
        // bounding box's left edge to the middle of its right edge, radial centred with radius half the width
        // (measured in CS6). The matrix is in canvas space (y down), see canvasX/canvasK.
        boolean radial = (int) num(g, "gradientType") != 0;
        double bx0 = Double.MAX_VALUE, bx1 = -Double.MAX_VALUE, by0 = Double.MAX_VALUE, by1 = -Double.MAX_VALUE;
        for (List<double[]> sp : geo.subpaths) for (double[] q : sp) { bx0 = Math.min(bx0, q[0]); bx1 = Math.max(bx1, q[0]); by0 = Math.min(by0, q[1]); by1 = Math.max(by1, q[1]); }
        double sx = radial ? (bx0 + bx1) / 2 : bx0, sy = (by0 + by1) / 2;
        double dx = radial ? (bx1 - bx0) / 2 : bx1 - bx0;
        if (dx < 1e-6) dx = 1e-6;
        // similarity taking (sx, sy) -> o and (sx + dx, sy) -> e, then the ellipse matrix
        double ux = (e[0] - o[0]) / dx, uy = (e[1] - o[1]) / dx;
        AffineTransform art = new AffineTransform(xf);
        art.concatenate(new AffineTransform(ux, uy, -uy, ux, o[0] - (ux * sx - uy * sy), o[1] - (uy * sx + ux * sy)));
        AffineTransform toCanvas = new AffineTransform(1, 0, 0, -1, canvasX, canvasK);
        AffineTransform cm = new AffineTransform(toCanvas);
        cm.concatenate(art);
        try { cm.concatenate(toCanvas.createInverse()); } catch (java.awt.geom.NoninvertibleTransformException ex) { throw new IllegalStateException(ex); }
        double[] cv = new double[6];
        cm.getMatrix(cv);
        String bgm = n(cv[0]) + " " + n(cv[1]) + " " + n(cv[2]) + " " + n(cv[3]) + " " + n(cv[4]) + " " + n(cv[5]);
        boolean compound = geo.subpaths.size() > 1;
        if (compound) line("*u");
        for (int k = 0; k < geo.subpaths.size(); k++) {
            if (compound && k > 0) prefix();
            line("0 D");
            segments(geo.subpaths.get(k), geo.closed.get(k));
            line("Bb");
            // As Illustrator 9+ writes it: a unit gradient in Bg, placed by the Xm matrix (gradient space -> art:
            // x runs from the start point to the end point). CS6 ignores Bg's own origin, angle and length.
            if (radial) line("0 0 0 0 Bh");
            // A radial: CS6 places it by Bg's origin and length, measured against the shape's box, and writes
            // the same placement again in Bm (round 55 reference ref-radial3.ai, made with the Gradient tool).
            line("1 " + str(name) + " " + (radial ? radialBg(o, len, bx0, bx1, by0, by1) + " 1 0 0 1 0 0" : "0 0 0 1 " + bgm) + " 1 Bg");
            line(gm + (radial ? " Bm" : " Xm"));
            line(geo.closed.get(k) ? "f" : "F");
            line("0 BB");
        }
        if (compound) line("*U");
    }

    /**
     * Bg's origin, angle and length for a radial centred at {@code o} (art coordinates, y up) with radius
     * {@code r}: CS6 reads the origin as the offset from the box centre in box widths/heights (y down) and the length
     * as a fraction of the distance from the centre to the box's right edge (ref-radial3: -0.251 -0.246 0 0.2884
     * for a 25.8 radius centred 30 left and 30 up in a 119.7 square; round 57: grad-radial 24.3 -> 0.48, the
     * distance to the farthest side instead scored 2.9).
     */
    private static String radialBg(double[] o, double r, double bx0, double bx1, double by0, double by1) {
        double w = Math.max(1e-6, bx1 - bx0), h = Math.max(1e-6, by1 - by0);
        double ox = (o[0] - (bx0 + bx1) / 2) / w, oy = -(o[1] - (by0 + by1) / 2) / h;
        double dist = bx1 - o[0];
        if (dist < 1e-3) // centre on or right of the box's right edge: not measured, use the farthest side
            dist = Math.max(Math.max(bx1 - o[0], o[0] - bx0), Math.max(by1 - o[1], o[1] - by0));
        if (dist < 1e-3) dist = w / 2;
        return n(ox) + " " + n(oy) + " 0 " + n(r / dist);
    }

    // ------------------------------------------------------------------------------------------ images

    private BufferedImage image(String key) {
        if (key == null || images == null || !images.containsKey(key)) return null;
        return decoded.computeIfAbsent(key, k -> {
            try { return javax.imageio.ImageIO.read(new ByteArrayInputStream(images.get(k))); } catch (IOException e) { return null; }
        });
    }

    private static Map<String, Object> averageColour(BufferedImage bi) {
        double r = 0, g = 0, b = 0, a = 0;
        int step = Math.max(1, Math.max(bi.getWidth(), bi.getHeight()) / 64);
        for (int y = 0; y < bi.getHeight(); y += step)
            for (int x = 0; x < bi.getWidth(); x += step) {
                int p = bi.getRGB(x, y);
                double al = (p >>> 24) / 255.0;
                r += al * ((p >> 16) & 255); g += al * ((p >> 8) & 255); b += al * (p & 255); a += al;
            }
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("red", a > 0 ? r / a / 255 : 0); c.put("green", a > 0 ? g / a / 255 : 0); c.put("blue", a > 0 ? b / a / 255 : 0);
        return c;
    }

    private void image(Map<String, Object> l, AffineTransform m, double w, double h, double[] ob) {
        Map<String, Object> ref = map(l.get("image"));
        BufferedImage bi = image(ref == null ? null : String.valueOf(ref.get("_ref")));
        if (bi == null) { notes.add("Illustrator: the image of " + label(l) + " is missing"); return; }
        raster(bi, then(m, AffineTransform.getScaleInstance(w / (double) bi.getWidth(), h / (double) bi.getHeight())), ob[0], (int) ob[1], label(l));
    }

    /** An embedded RGB image with alpha; pm maps pixel coordinates (v down) to the model. */
    private void raster(BufferedImage bi, AffineTransform pm, double op, int mode, String name) {
        int iw = bi.getWidth(), ih = bi.getHeight();
        // Pixel (u, v), v down, to art space: art = (tx + a u - c v, ty + b u - d v).
        double A = pm.getScaleX(), C = -pm.getShearX(), tx = pm.getTranslateX();
        double B = -pm.getShearY(), D = pm.getScaleY(), ty = -pm.getTranslateY();
        String mx = "[ " + n(A) + " " + n(B) + " " + n(C) + " " + n(D) + " " + n(tx) + " " + n(ty) + " ]";
        prefix();
        state(0, null, null, 0, op, mode, null);
        line("%AI5_File:");
        line("%AI5_BeginRaster");
        line(str(name) + " 0 XG");
        line("/DeviceRGB XN");
        line(mx + " " + iw + " " + ih + " 0 Xh");
        line(mx + " 0 0 " + iw + " " + ih + " " + iw + " " + ih + " 8 3 1 17 1 0 4 4 0 0");
        int color = iw * 3 * ih;
        line("%%BeginData: " + (color + 3));
        body.append(EOL).append("XI\n");
        byte[] data = new byte[color + iw * ih];
        Map<Integer, Integer> recolored = new HashMap<>();
        int[] row = new int[iw];
        for (int y = 0; y < ih; y++) {
            bi.getRGB(0, y, iw, 1, row, 0, iw);
            for (int x = 0; x < iw; x++) {
                int p = row[x], i = y * iw + x;
                if (recolor != null && p >>> 24 != 0) p = recolored.computeIfAbsent(p, q -> {
                    double[] c = recolor.apply(new double[]{(q >> 16 & 255) / 255.0, (q >> 8 & 255) / 255.0, (q & 255) / 255.0});
                    return q & 0xff000000 | (int) Math.round(c[0] * 255) << 16 | (int) Math.round(c[1] * 255) << 8 | (int) Math.round(c[2] * 255);
                });
                data[i * 3] = (byte) (p >> 16); data[i * 3 + 1] = (byte) (p >> 8); data[i * 3 + 2] = (byte) p;
                data[color + i] = (byte) (p >>> 24);
            }
        }
        body.append(new String(data, StandardCharsets.ISO_8859_1));
        body.append(linePrefix).append("%%EndData"); // inside live art: "%_%%EndData" (XI stays bare)
        line("XH");
        line("%AI5_EndRaster");
        line("N");
    }

    /**
     * An opacity mask (Illustrator's Transparency panel "Make Mask") on the object just closed: the mask art is
     * a greyscale picture (white shows, black hides), clipped (nothing shows outside it), as CS6 writes one.
     */
    private void opacityMask(BufferedImage mi, AffineTransform pm) {
        String saved = linePrefix;
        linePrefix = saved + "%_";
        line("/ArtDictionary :");
        line("/Mask :");
        line("X=");
        line("u");
        int iw = mi.getWidth(), ih = mi.getHeight();
        double A = pm.getScaleX(), C = -pm.getShearX(), tx = pm.getTranslateX();
        double B = -pm.getShearY(), D = pm.getScaleY(), ty = -pm.getTranslateY();
        String mx = "[ " + n(A) + " " + n(B) + " " + n(C) + " " + n(D) + " " + n(tx) + " " + n(ty) + " ]";
        line("%AI5_File:");
        line("%AI5_BeginRaster");
        line("() 1 XG");
        line("/DeviceGray XN");
        line(mx + " " + iw + " " + ih + " 0 Xh");
        line(mx + " 0 0 " + iw + " " + ih + " " + iw + " " + ih + " 8 1 0 0 1 0 4 4 0 0");
        line("%%BeginData: " + (iw * ih + 3));
        body.append(EOL).append("XI\n");
        byte[] data = new byte[iw * ih];
        int[] row = new int[iw];
        for (int y = 0; y < ih; y++) {
            mi.getRGB(0, y, iw, 1, row, 0, iw);
            for (int x = 0; x < iw; x++) data[y * iw + x] = (byte) (row[x] & 255);
        }
        body.append(new String(data, StandardCharsets.ISO_8859_1));
        body.append(linePrefix).append("%%EndData");
        line("XH");
        line("%AI5_EndRaster");
        line("N");
        line("U");
        line("9 () XW");
        line("X+");
        line(" (Art) ,");
        line("1 /Bool (Linked) ,");
        line("0 /Bool (Inverted) ,");
        line("1 /Bool (Clipping) ,");
        line("0 /Bool (Disabled) ,");
        line("; (AI9_Mask) ,");
        line(";");
        line("");
        linePrefix = saved;
    }

    // ------------------------------------------------------------------------------------------ text

    private static Map<String, String> psNames;

    /** Installed fonts by PostScript name (case-insensitive), then by family/full name. */
    private static synchronized Font font(String ps, double size) {
        if (psNames == null) {
            psNames = new HashMap<>();
            for (Font f : GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts()) {
                psNames.putIfAbsent(f.getPSName().toLowerCase(Locale.ROOT), f.getFontName());
                psNames.putIfAbsent(f.getFontName().toLowerCase(Locale.ROOT), f.getFontName());
                psNames.putIfAbsent(squash(f.getPSName()), f.getFontName());
                psNames.putIfAbsent(squash(f.getFontName()), f.getFontName());
            }
        }
        String name = ps == null ? null : psNames.get(ps.toLowerCase(Locale.ROOT));
        if (name == null && ps != null) name = psNames.get(ps.replace('-', ' ').toLowerCase(Locale.ROOT));
        // Java on macOS/Linux reports the full name as PostScript name for fonts in .ttc collections
        // ("Futura Condensed Medium" for Futura-CondensedMedium): compare without spaces and hyphens.
        if (name == null && ps != null) name = psNames.get(squash(ps));
        return new Font(name != null ? name : Font.SANS_SERIF, Font.PLAIN, 1).deriveFont((float) size);
    }

    private static String squash(String s) { return "~" + s.replaceAll("[\\s_-]", "").toLowerCase(Locale.ROOT); }

    private static final class Run {
        final int start, end; final Font font; final Map<String, Object> colour; final double tracking;
        /** The PostScript name Fireworks asked for (the installed font may differ). */
        String psName;
        /** Baseline shift (up) in points, and the paragraph values of the paragraph this run starts in, if any. */
        double bls;
        Map<String, Object> para;
        Run(int start, int end, Font font, Map<String, Object> colour, double tracking) {
            this.start = start; this.end = end; this.font = font; this.colour = colour; this.tracking = tracking;
        }
    }

    /**
     * Text as outlines (one compound path per run of one colour on one line, grouped per text layer):
     * Illustrator's native text records need its text engine data, which is not written yet.
     */
    @SuppressWarnings("unchecked")
    private void text(Map<String, Object> l, AffineTransform m, double w, double h, double[] ob) {
        Map<String, Object> as = map(l.get("attributedString"));
        String strv = as == null || as.get("string") == null ? "" : String.valueOf(as.get("string"));
        if (strv.isEmpty()) return;
        List<Object> runs = list(as.get("attributes"));
        List<Object> lin = list(l.get("_aiLinear"));
        if (lin.size() == 4) {
            // Skewed or stretched text: the linear part about the frame's centre.
            AffineTransform k = AffineTransform.getTranslateInstance(w / 2, h / 2);
            k.concatenate(new AffineTransform(((Number) lin.get(0)).doubleValue(), ((Number) lin.get(1)).doubleValue(),
                ((Number) lin.get(2)).doubleValue(), ((Number) lin.get(3)).doubleValue(), 0, 0));
            k.translate(-w / 2, -h / 2);
            m = then(m, k);
        }
        if (runs.isEmpty()) {
            Map<String, Object> st = map(l.get("style")), ts = st == null ? null : map(st.get("textStyle"));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("location", 0); r.put("length", strv.length());
            r.put("attributes", ts == null || ts.get("encodedAttributes") == null ? new LinkedHashMap<>() : ts.get("encodedAttributes"));
            runs = List.of(r);
        }
        List<Run> rs = new ArrayList<>();
        List<Map<String, Object>> paraStyles = new ArrayList<>();
        double firstSize = 0;
        for (Object ro : runs) {
            Map<String, Object> r = (Map<String, Object>) ro;
            Map<String, Object> a = map(r.get("attributes"));
            if (a == null) a = new LinkedHashMap<>();
            int loc = (int) num(r, "location"), len = (int) num(r, "length");
            if (loc < 0 || loc >= strv.length() || len <= 0) continue;
            Map<String, Object> fa = map(a.get("MSAttributedStringFontAttribute"));
            Map<String, Object> fd = fa == null ? null : map(fa.get("attributes"));
            double size = fd != null && num(fd, "size") > 0 ? num(fd, "size") : 12;
            if (firstSize == 0) firstSize = size;
            String ps = fd == null || fd.get("name") == null ? null : String.valueOf(fd.get("name"));
            Font f = font(ps, size);
            if (ps != null && !fontsUsed.contains(ps)) {
                fontsUsed.add(ps);
                if (!squash(f.getPSName()).equals(squash(ps)) && !squash(f.getFontName()).equals(squash(ps)))
                    notes.add("Illustrator: font " + ps + " is not installed here; written as " + postScriptName(ps, f) + " (Illustrator needs it installed)");
            }
            Object kern = a.get("kerning");
            double tracking = kern instanceof Number ? ((Number) kern).doubleValue() / size : 0;
            Run run = new Run(loc, Math.min(strv.length(), loc + len), f, map(a.get("MSAttributedStringColorAttribute")), tracking);
            run.psName = ps;
            run.bls = num(a, "_aiBls");
            Map<String, Object> p = map(a.get("paragraphStyle"));
            run.para = p;
            rs.add(run);
            paraStyles.add(p);
        }
        if (rs.isEmpty()) return;
        Map<String, Object> para = paraStyles.get(0);
        int align = para == null ? 0 : (int) num(para, "alignment");     // Sketch: 0 left, 1 right, 2 centre, 3 justified
        double lineHeight = para == null ? 0 : num(para, "maximumLineHeight");
        boolean fixed = num(l, "textBehaviour") == 1;
        Map<String, Object> aff = map(l.get("_aff"));
        double base = aff != null && aff.get("baseline") instanceof Number ? num(aff, "baseline") : 0.8 * firstSize;

        // Stroke on the glyphs.
        Map<String, Object> st = map(l.get("style"));
        Map<String, Object> tb = null;
        if (st != null) for (Object o : list(st.get("borders"))) {
            Map<String, Object> b = (Map<String, Object>) o;
            if (!Boolean.FALSE.equals(b.get("isEnabled")) && num(b, "thickness") > 0) { tb = b; break; }
        }

        FontRenderContext frc = new FontRenderContext(null, true, true);
        // Fireworks' horizontal scale: the text is laid out in a box 1/hscale as wide, then squeezed.
        double hscale = l.get("_hscale") instanceof Number ? num(l, "_hscale") : 1;
        if (list(l.get("_aiPath")).size() > 0 && editable(l)) {
            pathText(l, strv, rs, ob, tb);
            return;
        }
        if (Boolean.TRUE.equals(l.get("_vertical")) && editable(l)) {
            verticalText(strv, rs, lineHeight, firstSize, w, h, m, ob, tb);
            return;
        }
        if (editable(l)) {
            editableText(strv, rs, runs, align, lineHeight, firstSize, fixed, w, h, base, hscale, m, ob, frc, tb);
            return;
        }
        if (hscale != 1) { m = then(m, AffineTransform.getScaleInstance(hscale, 1)); w /= hscale; }
        groupOpen();
        double y = base;
        int pStart = 0;
        boolean firstLine = true;
        while (pStart <= strv.length()) {
            int pEnd = strv.indexOf('\n', pStart);
            if (pEnd < 0) pEnd = strv.length();
            String ptext = strv.substring(pStart, pEnd).replace("\r", "");
            double paraSize = firstSize;
            for (Run r : rs) if (r.start <= pStart && r.end > pStart) { paraSize = r.font.getSize2D(); break; }
            double pitch = lineHeight > 0 ? lineHeight : paraSize * 1.2;
            if (ptext.isEmpty()) {
                if (!firstLine) y += pitch;
                firstLine = false;
                pStart = pEnd + 1;
                continue;
            }
            AttributedString at = new AttributedString(ptext);
            for (Run r : rs) {
                int s = Math.max(r.start, pStart) - pStart, e = Math.min(r.end, pEnd) - pStart;
                if (s >= e) continue;
                at.addAttribute(TextAttribute.FONT, r.font, s, e);
                if (r.tracking != 0) at.addAttribute(TextAttribute.TRACKING, (float) r.tracking, s, e);
            }
            LineBreakMeasurer lbm = new LineBreakMeasurer(at.getIterator(), frc);
            float wrap = fixed && w > 0 ? (float) w : Float.MAX_VALUE;
            while (lbm.getPosition() < ptext.length()) {
                int ls = lbm.getPosition();
                TextLayout tl = lbm.nextLayout(wrap);
                int le = lbm.getPosition();
                if (!firstLine) y += pitch;
                firstLine = false;
                String lt = ptext.substring(ls, le);
                // Fireworks justifies every line of a justified paragraph, the last one too, by widening spaces.
                int trimmed = lt.replaceAll("\\s+$", "").length();
                int spaces = 0;
                for (int k = 0; k < trimmed; k++) if (lt.charAt(k) == ' ') spaces++;
                double adv = tl.getVisibleAdvance();
                boolean justify = align == 3 && fixed && spaces > 0 && adv < w;
                double extra = justify ? (w - adv) / spaces : 0;
                double x = justify ? 0 : align == 2 ? (w - adv) / 2 : align == 1 ? w - adv : 0;
                // One compound path per colour run on the line: each piece (run, or word when justifying) is laid
                // out on its own at the caret position the whole line gives it.
                for (Run r : rs) {
                    int s = Math.max(r.start - pStart, ls), e = Math.min(r.end - pStart, le);
                    if (s >= e) continue;
                    java.awt.geom.Path2D.Double outline = new java.awt.geom.Path2D.Double();
                    int k = s;
                    while (k < e) {
                        int ke = e;
                        if (justify) { int sp = ptext.indexOf(' ', k); if (sp >= 0 && sp < e) ke = sp + 1; }
                        String piece = ptext.substring(k, ke);
                        if (!piece.isBlank()) {
                            int before = 0;
                            for (int q = ls; q < k; q++) if (ptext.charAt(q) == ' ') before++;
                            float cx = tl.getCaretInfo(java.awt.font.TextHitInfo.leading(k - ls))[0];
                            Map<TextAttribute, Object> fa = new HashMap<>();
                            fa.put(TextAttribute.FONT, r.font);
                            if (r.tracking != 0) fa.put(TextAttribute.TRACKING, (float) r.tracking);
                            TextLayout pl = new TextLayout(piece, fa, frc);
                            outline.append(pl.getOutline(AffineTransform.getTranslateInstance(x + cx + before * extra, 0)), false);
                        }
                        k = ke;
                    }
                    AffineTransform place = then(m, AffineTransform.getTranslateInstance(0, y));
                    Geometry g = shapeGeometry(outline, place);
                    if (g == null) continue;
                    Map<String, Object> c = r.colour;
                    double fop = ob[0] * alpha(c);
                    if (tb == null) {
                        prefix();
                        state(1, c, null, 0, fop, (int) ob[1], null);
                        path(g.subpaths, g.closed, "f", true);
                        continue;
                    }
                    // Fireworks text strokes: centre as is; outside = double width under the fill; inside =
                    // double width over the fill, clipped to the glyphs.
                    Map<String, Object> sc = map(tb.get("color"));
                    double sw = num(tb, "thickness"), sop = ob[0] * opacity(tb) * alpha(sc);
                    int tpos = (int) num(tb, "position");
                    Map<String, Object> round = new LinkedHashMap<>();
                    round.put("lineJoinStyle", 1);
                    if (tpos == 0) {
                        prefix();
                        state(1, c, sc, sw, fop, (int) ob[1], round);
                        path(g.subpaths, g.closed, "b", true);
                    } else if (tpos == 2) {
                        prefix();
                        state(1, null, sc, 2 * sw, sop, (int) ob[1], round);
                        path(g.subpaths, g.closed, "s", true);
                        prefix();
                        state(1, c, null, 0, fop, (int) ob[1], null);
                        path(g.subpaths, g.closed, "f", true);
                    } else {
                        prefix();
                        line("q");
                        prefix();
                        state(1, c, null, 0, fop, (int) ob[1], null);
                        path(g.subpaths, g.closed, "f", true);
                        prefix();
                        state(1, null, sc, 2 * sw, sop, (int) ob[1], round);
                        path(g.subpaths, g.closed, "s", true);
                        clipPath(g);
                        clipClose();
                    }
                }
            }
            pStart = pEnd + 1;
        }
        groupClose(new double[]{1, 0});
    }

    /** Text written as Illustrator text: "outline" (default for now) keeps outlines; anything else writes editable text. */
    private static final String TEXT_MODE = System.getProperty("fw.ai.text", "min");

    /**
     * Whether a text layer is written as editable Illustrator text (else outlines). -Dfw.ai.text=outline outlines
     * all text.
     */
    public static boolean editable(Map<String, Object> l) {
        return CS6 && !"outline".equals(TEXT_MODE);
    }
    private final AiText textDoc = new AiText();
    /** Fixed-width Fireworks text as Illustrator area text (-Dfw.ai.area=false: point text with Fireworks' breaks). */
    private static final boolean AREA_TEXT = !"false".equals(System.getProperty("fw.ai.area"));

    /**
     * Editable Illustrator point text: one story per text object, Fireworks' wrapped lines as paragraph breaks,
     * each run's font (by PostScript name), size, colour and tracking, the line pitch as fixed leading.
     */
    @SuppressWarnings("unchecked")
    private void editableText(String strv, List<Run> rs, List<Object> runs, int align, double lineHeight, double firstSize,
                              boolean fixed, double w, double h, double base, double hscale, AffineTransform m, double[] ob,
                              FontRenderContext frc, Map<String, Object> stroke) {
        // Fixed-width boxes become area text (Illustrator wraps and justifies them) when unrotated and unscaled;
        // otherwise point text with Fireworks' line breaks.
        // Paragraphs aligned differently (business-card: a left line over centred ones): point text has one
        // anchor for all, so such text becomes area text as wide as Fireworks' box (plus 2% so it doesn't wrap).
        java.util.Set<Integer> aligns = new java.util.HashSet<>();
        for (Run r : rs) aligns.add(r.para == null ? align : (int) num(r.para, "alignment"));
        boolean mixed = aligns.size() > 1 && w > 0;
        if (mixed && !fixed) { fixed = true; w *= 1.02; }
        boolean area = fixed && w > 0 && AREA_TEXT && Math.abs(m.getScaleX() - 1) < 1e-6 && Math.abs(m.getScaleY() - 1) < 1e-6
            && Math.abs(m.getShearX()) < 1e-6 && Math.abs(m.getShearY()) < 1e-6;
        // Line breaks as Fireworks makes them (wrapped text): source indices of each output character.
        StringBuilder text = new StringBuilder();
        List<Integer> src = new ArrayList<>();
        // Per output line (Illustrator paragraph): first-line indent, space before, space after.
        List<double[]> paras = new ArrayList<>();
        // Per output line: the line height of the line break that ends it in Fireworks (0: none). Fireworks
        // counts the break in the line's height (business-card: 17.7 px type ending in a 22 px break sits 28 px
        // below the line before); Illustrator ignores a paragraph return's leading.
        List<Double> breakLead = new ArrayList<>();
        int pStart = 0, outLines = 0;
        while (pStart <= strv.length()) {
            int pEnd = strv.indexOf('\n', pStart);
            if (pEnd < 0) pEnd = strv.length();
            String ptext = strv.substring(pStart, pEnd).replace("\r", " ");
            List<int[]> lines = new ArrayList<>();
            if (fixed && w > 0 && !ptext.isEmpty() && !area) {
                AttributedString at = new AttributedString(ptext);
                for (Run r : rs) {
                    int s = Math.max(r.start, pStart) - pStart, e = Math.min(r.end, pEnd) - pStart;
                    if (s < e) at.addAttribute(TextAttribute.FONT, r.font, s, e);
                }
                LineBreakMeasurer lbm = new LineBreakMeasurer(at.getIterator(), frc);
                while (lbm.getPosition() < ptext.length()) {
                    int ls = lbm.getPosition();
                    lbm.nextLayout((float) (w / hscale));
                    lines.add(new int[]{ls, lbm.getPosition()});
                }
            } else lines.add(new int[]{0, ptext.length()});
            Map<String, Object> pa = null;
            for (Run r : rs) if (r.start <= pStart && pStart < Math.max(r.end, r.start + 1)) { pa = r.para; break; }
            if (pa == null && !rs.isEmpty() && pStart >= strv.length()) pa = rs.get(rs.size() - 1).para;
            boolean firstPara = pStart == 0, lastPara = pEnd >= strv.length();
            double bl = 0;
            if (pEnd < strv.length()) for (Run q : rs) if (q.start <= pEnd && pEnd < q.end) {
                if (q.para != null) bl = num(q.para, "maximumLineHeight");
                break;
            }
            for (int li = 0; li < lines.size(); li++) breakLead.add(li == lines.size() - 1 ? bl : 0.0);
            for (int li = 0; li < lines.size(); li++) {
                // Fireworks adds no space before the first paragraph or after the last.
                int pal = pa == null ? align : (int) num(pa, "alignment");
                paras.add(new double[]{li == 0 ? num(pa, "_aiPIN") : 0, li == 0 && !firstPara ? num(pa, "_aiPSB") : 0,
                    li == lines.size() - 1 && !lastPara ? num(pa, "_aiPSA") : 0,
                    mixed ? (pal == 1 ? 1 : pal == 2 ? 2 : pal == 3 ? (area ? 6 : 0) : 0) : -1});
            }
            for (int[] ln : lines) {
                // Every line after the first starts a paragraph, empty ones too (ad.ai starts with an empty line).
                if (outLines++ > 0) { text.append('\r'); src.add(src.isEmpty() ? Math.max(0, pStart - 1) : src.get(src.size() - 1)); }
                String lt = ptext.substring(ln[0], ln[1]);
                if (lines.size() > 1) lt = lt.replaceAll("\\s+$", "");   // the space a wrap breaks at
                for (int k = 0; k < lt.length(); k++) { text.append(lt.charAt(k)); src.add(pStart + ln[0] + k); }
            }
            pStart = pEnd + 1;
        }
        if (text.toString().replace("\r", "").isEmpty()) return;
        // Runs over the output text.
        List<AiText.Run> out = new ArrayList<>();
        Run cur = null;
        int curLen = 0;
        for (int i = 0; i <= text.length(); i++) {
            Run r = null;
            if (i < text.length()) {
                int si = src.get(i);
                for (Run q : rs) if (q.start <= si && si < q.end) { r = q; break; }
                if (r == null) r = cur != null ? cur : rs.get(0);
            }
            if (r != cur || i == text.length()) {
                if (cur != null && curLen > 0) out.add(textRun(cur, curLen, ob, stroke));
                cur = r; curLen = 0;
            }
            curLen++;
        }
        out = breakLeading(out, text, breakLead);
        for (AiText.Run r : out) r.hscale = hscale;
        double pitch = lineHeight > 0 ? lineHeight : firstSize * 1.2;
        int story;
        if (area) {
            // First baseline: CS6 puts it a "d" height below the box top.
            Font f0 = rs.get(0).font;
            double asc = -f0.createGlyphVector(frc, "d").getVisualBounds().getY();
            if (!(asc > 0)) asc = 0.72 * firstSize;
            double top = base - asc;
            // Room for the lines Fireworks makes plus one, so a slightly different wrap doesn't overflow.
            int n = 0;
            for (int pS = 0; pS <= strv.length(); ) {
                int pE = strv.indexOf('\n', pS);
                if (pE < 0) pE = strv.length();
                String pt = strv.substring(pS, pE).replace("\r", " ");
                if (pt.isEmpty()) n++;
                else {
                    AttributedString at = new AttributedString(pt);
                    for (Run r : rs) {
                        int s = Math.max(r.start, pS) - pS, e = Math.min(r.end, pE) - pS;
                        if (s < e) at.addAttribute(TextAttribute.FONT, r.font, s, e);
                    }
                    LineBreakMeasurer lbm = new LineBreakMeasurer(at.getIterator(), frc);
                    while (lbm.getPosition() < pt.length()) { lbm.nextLayout((float) (w / hscale)); n++; }
                }
                pS = pE + 1;
            }
            double bottom = Math.max(h, base + (n - 1) * pitch + 0.4 * firstSize) + pitch;
            double[] tl = {0, top}, br = {w, bottom};
            m.transform(tl, 0, tl, 0, 1);
            m.transform(br, 0, br, 0, 1);
            // Fireworks justifies every line, the last one too.
            int just = align == 1 ? 1 : align == 2 ? 2 : align == 3 ? 6 : 0;
            story = textDoc.areaStory(text.toString(), just, pitch, out, new double[]{tl[0], tl[1], br[0], br[1]});
            textDoc.paragraphs(story, paras);
        } else {
        double ax = align == 2 ? w / 2 : align == 1 ? w : 0;
        double[] p = {ax, base};
        m.transform(p, 0, p, 0, 1);
        double[] mx = {m.getScaleX(), m.getShearY(), m.getShearX(), m.getScaleY(), p[0], p[1]};
        story = textDoc.story(text.toString(), align == 1 ? 1 : align == 2 ? 2 : 0, pitch, out, mx);
        textDoc.paragraphs(story, paras);
        }
        boolean wrap = ob[0] < 0.999 || ob[1] != 0;
        if (wrap) groupOpen();
        textPrefix();
        line("/AI11Text :");
        line("0 /FreeUndo ,");
        line("0 /FrameIndex ,");
        line(story + " /StoryIndex ,");
        line("2 /TextAntialiasing ,");
        line(";");
        line("0 0 Xd");
        line("6 () XW");
        if (wrap) groupClose(ob);
    }

    /**
     * Raises the leading of every character of an output line (paragraph) to the line's largest leading,
     * counting the height of the Fireworks line break that ends it, splitting runs where the leading changes.
     */
    private static List<AiText.Run> breakLeading(List<AiText.Run> runs, CharSequence text, List<Double> breakLead) {
        int n = text.length();
        double[] lead = new double[n];
        int pos = 0;
        for (AiText.Run r : runs) { for (int k = 0; k < r.length && pos < n; k++) lead[pos++] = r.leading; }
        boolean any = false;
        int line = 0, ls = 0;
        for (int i = 0; i <= n; i++) {
            if (i < n && text.charAt(i) != '\r') continue;
            int le = Math.min(i, n - 1);   // the return belongs to the line it ends
            double mx = line < breakLead.size() ? breakLead.get(line) : 0;
            boolean all = true;
            for (int k = ls; k <= le; k++) { mx = Math.max(mx, lead[k]); if (lead[k] <= 0) all = false; }
            if (all && mx > 0) for (int k = ls; k <= le; k++) if (lead[k] < mx) { lead[k] = mx; any = true; }
            line++;
            ls = i + 1;
        }
        if (!any) return runs;
        List<AiText.Run> out = new ArrayList<>();
        pos = 0;
        for (AiText.Run r : runs) {
            int s = pos;
            for (int k = 1; k <= r.length; k++) {
                if (k == r.length || lead[pos + k] != lead[pos + k - 1]) {
                    AiText.Run c = r.copy(k - (s - pos));
                    c.leading = lead[s];
                    out.add(c);
                    s = pos + k;
                }
            }
            pos += r.length;
        }
        return out;
    }

    /**
     * Fireworks vertical text as Illustrator vertical point type: upright characters in columns from right to
     * left, each Fireworks column (paragraph, or words wrapped at the box height) an Illustrator paragraph, the
     * column pitch as leading. The frame's anchor is the first column's centre line at the box top.
     */
    private void verticalText(String strv, List<Run> rs, double lineHeight, double firstSize, double w, double h,
                              AffineTransform m, double[] ob, Map<String, Object> stroke) {
        StringBuilder text = new StringBuilder();
        List<Integer> src = new ArrayList<>();
        int pStart = 0;
        while (pStart <= strv.length()) {
            int pEnd = strv.indexOf('\n', pStart);
            if (pEnd < 0) pEnd = strv.length();
            // Words wrap to a new column at the box bottom: each character one em, a space about a quarter em.
            double y = 0;
            int lineStart = text.length();
            int k = pStart;
            if (text.length() > 0 || pStart > 0) { text.append('\r'); src.add(Math.max(0, pStart - 1)); lineStart = text.length(); }
            while (k < pEnd) {
                int we = k;
                while (we < pEnd && strv.charAt(we) != ' ') we++;
                if (we < pEnd) we++;   // the space goes with its word
                double wh = 0;
                for (int q = k; q < we; q++) if (strv.charAt(q) != ' ') wh += runAt(rs, q).font.getSize2D();
                if (y + wh > h + 0.5 && text.length() > lineStart) {
                    // drop the space the column breaks at
                    if (text.charAt(text.length() - 1) == ' ') { text.setLength(text.length() - 1); src.remove(src.size() - 1); }
                    text.append('\r'); src.add(k); lineStart = text.length(); y = 0;
                }
                for (int q = k; q < we; q++) {
                    char c = strv.charAt(q) == '\r' ? ' ' : strv.charAt(q);
                    text.append(c); src.add(q);
                    double rsz = runAt(rs, q).font.getSize2D();
                    y += c == ' ' ? 0.28 * rsz : rsz;
                }
                k = we;
            }
            pStart = pEnd + 1;
        }
        if (text.length() == 0) return;
        List<AiText.Run> out = new ArrayList<>();
        Run cur = null;
        int curLen = 0;
        for (int i = 0; i <= text.length(); i++) {
            Run r = i < text.length() ? runAt(rs, src.get(i)) : null;
            if (r != cur || i == text.length()) {
                if (cur != null && curLen > 0) out.add(textRun(cur, curLen, ob, stroke));
                cur = r; curLen = 0;
            }
            curLen++;
        }
        double pitch = lineHeight > 0 ? lineHeight : firstSize * 1.2;
        double[] p = {w - 0.4 * firstSize, 0};
        m.transform(p, 0, p, 0, 1);
        double[] mx = {m.getScaleX(), m.getShearY(), m.getShearX(), m.getScaleY(), p[0], p[1]};
        int story = textDoc.story(text.toString(), 0, pitch, out, mx);
        textDoc.vertical(story);
        boolean wrap = ob[0] < 0.999 || ob[1] != 0;
        if (wrap) groupOpen();
        textPrefix();
        line("/AI11Text :");
        line("0 /FreeUndo ,");
        line("0 /FrameIndex ,");
        line(story + " /StoryIndex ,");
        line("2 /TextAntialiasing ,");
        line(";");
        line("0 0 Xd");
        line("6 () XW");
        if (wrap) groupClose(ob);
    }

    /**
     * Fireworks text attached to a path (rotate orientation) as Illustrator type on a path: one line along the
     * path (line breaks become spaces), starting the Fireworks offset along it; centred or right-aligned text
     * sits between the path's ends as Fireworks puts it. The path is the text object's confining path.
     */
    private void pathText(Map<String, Object> l, String strv, List<Run> rs, double[] ob, Map<String, Object> stroke) {
        List<double[]> segs = new ArrayList<>();
        for (Object o : list(l.get("_aiPath"))) {
            List<Object> v = list(o);
            double[] q = new double[8];
            for (int k = 0; k < 8; k++) q[k] = ((Number) v.get(k)).doubleValue();
            boardM.transform(q, 0, q, 0, 4);   // y-down art coordinates
            // A handle on its own end point (a straight segment) gives no direction for the type there:
            // CS6 then refuses the file ("not enough memory", round 27). Put such handles a third of
            // the way along, which keeps the same curve for a line.
            if (Math.hypot(q[2] - q[0], q[3] - q[1]) < 1e-6) { q[2] = q[0] + (q[6] - q[0]) / 3; q[3] = q[1] + (q[7] - q[1]) / 3; }
            if (Math.hypot(q[4] - q[6], q[5] - q[7]) < 1e-6) { q[4] = q[6] + (q[0] - q[6]) / 3; q[5] = q[7] + (q[1] - q[7]) / 3; }
            segs.add(q);
        }
        boolean closed = Boolean.TRUE.equals(l.get("_aiPathClosed"));
        String text = strv.replace('\r', ' ').replace('\n', ' ');
        List<AiText.Run> out = new ArrayList<>();
        Run cur = null;
        int curLen = 0;
        for (int i = 0; i <= text.length(); i++) {
            Run r = i < text.length() ? runAt(rs, i) : null;
            if (r != cur || i == text.length()) {
                if (cur != null && curLen > 0) out.add(textRun(cur, curLen, ob, stroke));
                cur = r; curLen = 0;
            }
            curLen++;
        }
        // The start: the Fireworks offset (a length along the path) as Illustrator's segment parameter.
        double off = num(l, "_aiPathOffset"), start = 0;
        if (off > 0) {
            double done = 0;
            outer:
            for (int k = 0; k < segs.size(); k++) {
                double[] q = segs.get(k);
                double px = q[0], py = q[1];
                for (int j = 1; j <= 64; j++) {
                    double t = j / 64.0, u = 1 - t;
                    double x = u * u * u * q[0] + 3 * u * u * t * q[2] + 3 * u * t * t * q[4] + t * t * t * q[6];
                    double y = u * u * u * q[1] + 3 * u * u * t * q[3] + 3 * u * t * t * q[5] + t * t * t * q[7];
                    done += Math.hypot(x - px, y - py);
                    px = x; py = y;
                    if (done >= off) { start = k + t; break outer; }
                }
                start = k + 1;
            }
            start = Math.min(start, segs.size() - 0.01);
        }
        Map<String, Object> para = rs.get(0).para;
        int align = para == null ? 0 : (int) num(para, "alignment");
        int just = align == 1 ? 1 : align == 2 ? 2 : 0;
        double[] pts = new double[segs.size() * 8];
        for (int k = 0; k < segs.size(); k++)
            for (int j = 0; j < 4; j++) {
                pts[k * 8 + j * 2] = canvasX + segs.get(k)[j * 2];
                pts[k * 8 + j * 2 + 1] = canvasK + segs.get(k)[j * 2 + 1];
            }
        int story = textDoc.pathStory(text, just, out, pts, closed, start, segs.size() - 0.01);
        // Fireworks' orientations as Illustrator's path effects (measured on a path-effects file saved by Illustrator CS6): TAM 1 upright -> Stair Step (3),
        // 2 skew vertical (x along the path, y vertical) -> Skew (1), 3 skew horizontal -> 3D Ribbon (2).
        int tam = (int) num(l, "_aiPathMode");
        textDoc.pathEffect(story, tam == 1 ? 3 : tam == 2 ? 1 : tam == 3 ? 2 : 0);
        boolean wrap = ob[0] < 0.999 || ob[1] != 0;
        if (wrap) groupOpen();
        textPrefix();
        line("/AI11Text :");
        line("0 /FreeUndo ,");
        line("0 /FrameIndex ,");
        line(story + " /StoryIndex ,");
        line("/Art :");
        line("X=");
        line("0 1 0 0 0 Xy");
        line("0 J 0 j 1 w 10 M []0 d");
        line("0 XR");
        line(n(segs.get(0)[0]) + " " + n(-segs.get(0)[1]) + " m");
        for (double[] q : segs)
            line(n(q[2]) + " " + n(-q[3]) + " " + n(q[4]) + " " + n(-q[5]) + " " + n(q[6]) + " " + n(-q[7]) + " C");
        line(closed ? "n" : "N");
        line("1 An");
        line("X+");
        line("; /ConfiningPath ,");
        line("2 /TextAntialiasing ,");
        line(";");
        line("0 0 Xd");
        line("6 () XW");
        if (wrap) groupClose(ob);
    }

    private static Run runAt(List<Run> rs, int i) {
        for (Run r : rs) if (r.start <= i && i < r.end) return r;
        Run last = rs.get(0);
        for (Run r : rs) if (r.start <= i) last = r;
        return last;
    }

    /** Monotype fonts shipped with Windows and macOS whose PostScript names add "MT" or "PSMT". */
    private static final Map<String, String> MT_NAMES = Map.ofEntries(
            Map.entry("Arial", "ArialMT"), Map.entry("Arial Bold", "Arial-BoldMT"), Map.entry("Arial Italic", "Arial-ItalicMT"),
            Map.entry("Arial Bold Italic", "Arial-BoldItalicMT"), Map.entry("Times New Roman", "TimesNewRomanPSMT"),
            Map.entry("Times New Roman Bold", "TimesNewRomanPS-BoldMT"), Map.entry("Times New Roman Italic", "TimesNewRomanPS-ItalicMT"),
            Map.entry("Courier New", "CourierNewPSMT"), Map.entry("Courier New Bold", "CourierNewPS-BoldMT"),
            Map.entry("Arial Black", "Arial-Black"), Map.entry("Arial Narrow", "ArialNarrow"),
            // Fireworks also stores family-style names (adwords-badger: "Arial-Bold"; joust: Adobe Garamond Pro)
            Map.entry("Arial-Bold", "Arial-BoldMT"), Map.entry("Arial-Italic", "Arial-ItalicMT"),
            Map.entry("Arial-BoldItalic", "Arial-BoldItalicMT"), Map.entry("Times New Roman-Bold", "TimesNewRomanPS-BoldMT"),
            Map.entry("Times New Roman-Italic", "TimesNewRomanPS-ItalicMT"), Map.entry("Times New Roman-BoldItalic", "TimesNewRomanPS-BoldItalicMT"),
            Map.entry("Times New Roman Bold Italic", "TimesNewRomanPS-BoldItalicMT"), Map.entry("Courier New-Bold", "CourierNewPS-BoldMT"),
            Map.entry("Adobe Garamond Pro", "AGaramondPro-Regular"), Map.entry("Adobe Garamond Pro Bold", "AGaramondPro-Bold"),
            Map.entry("Adobe Garamond Pro Italic", "AGaramondPro-Italic"), Map.entry("Adobe Garamond Pro Bold Italic", "AGaramondPro-BoldItalic"),
            Map.entry("Futura Md BT", "FuturaBT-Medium"), Map.entry("Futura XBlk BT", "FuturaBT-ExtraBlack"));

    /**
     * The PostScript name Illustrator finds fonts by. A family name ("Comic Sans MS", from a Fireworks file
     * whose font is not installed here) never matches: CS6 then substitutes a font (ad.ai, round 26). An
     * installed font's own name is used when it has no spaces; otherwise the name without spaces, with a
     * style after a "-" ("Comic Sans MS Bold" -> "ComicSansMS-Bold"), as Windows and Mac fonts are named.
     */
    static String postScriptName(String ps, Font f) {
        if (ps != null && MT_NAMES.containsKey(ps)) return MT_NAMES.get(ps);
        if (ps == null || !ps.contains(" ")) return ps;
        if (f != null && squash(f.getFontName()).equals(squash(ps)) && !f.getPSName().contains(" ")) return f.getPSName();
        String base = ps, style = "";
        for (String st : new String[]{" Bold Italic", " Bold", " Italic", " Regular"})
            if (ps.endsWith(st)) { base = ps.substring(0, ps.length() - st.length()); style = st.equals(" Regular") ? "" : "-" + st.trim().replace(" ", ""); break; }
        return base.replace(" ", "") + style;
    }

    private AiText.Run textRun(Run r, int len, double[] ob, Map<String, Object> stroke) {
        Map<String, Object> c = r.colour;
        double[] rgb = {clamp(num(c, "red")), clamp(num(c, "green")), clamp(num(c, "blue"))};
        if (c == null) rgb = new double[]{0, 0, 0};
        if (recolor != null) rgb = recolor.apply(rgb);
        String ps = r.font.getPSName();
        if (r.psName != null) ps = r.psName;
        ps = postScriptName(ps, r.font);
        AiText.Run run = new AiText.Run(len, textDoc.font(ps), r.font.getSize2D(), new double[]{alpha(c), rgb[0], rgb[1], rgb[2]},
            (int) Math.round(r.tracking * 1000));
        // Each paragraph's own line height (ad.ai: an empty 15.13 pt first line over 14 pt text).
        if (r.para != null && num(r.para, "maximumLineHeight") > 0) run.leading = num(r.para, "maximumLineHeight");
        run.bls = r.bls;
        if (stroke != null) {
            // Character stroke. Illustrator strokes text on the outline's centre: a Fireworks outside stroke becomes
            // a double-width stroke painted before the fill (under it, as Fireworks draws it); an inside stroke
            // stays its own width on the centre (Illustrator can't keep a text stroke inside the glyphs).
            Map<String, Object> sc = map(stroke.get("color"));
            double[] srgb = sc == null ? new double[]{0, 0, 0} : new double[]{clamp(num(sc, "red")), clamp(num(sc, "green")), clamp(num(sc, "blue"))};
            if (recolor != null) srgb = recolor.apply(srgb);
            int pos = (int) num(stroke, "position");
            run.strokeArgb = new double[]{opacity(stroke) * alpha(sc), srgb[0], srgb[1], srgb[2]};
            run.strokeWidth = (pos == 2 ? 2 : 1) * num(stroke, "thickness");
            run.strokeUnder = pos == 2;
        }
        return run;
    }

    /** A Java2D shape in model coordinates (through place) as art-space subpaths. */
    private static Geometry shapeGeometry(Shape s, AffineTransform place) {
        Geometry g = new Geometry();
        PathIterator it = s.getPathIterator(place);
        double[] c = new double[6];
        List<double[]> cur = null;
        double sx = 0, sy = 0, lx = 0, ly = 0;
        while (!it.isDone()) {
            switch (it.currentSegment(c)) {
                case PathIterator.SEG_MOVETO:
                    if (cur != null && cur.size() > 1) { g.subpaths.add(cur); g.closed.add(false); }
                    cur = new ArrayList<>();
                    cur.add(new double[]{c[0], -c[1], 0});
                    sx = lx = c[0]; sy = ly = c[1];
                    break;
                case PathIterator.SEG_LINETO:
                    cur.add(new double[]{c[0], -c[1], 0}); lx = c[0]; ly = c[1];
                    break;
                case PathIterator.SEG_QUADTO:
                    cur.add(new double[]{lx + 2.0 / 3 * (c[0] - lx), -(ly + 2.0 / 3 * (c[1] - ly)), 1});
                    cur.add(new double[]{c[2] + 2.0 / 3 * (c[0] - c[2]), -(c[3] + 2.0 / 3 * (c[1] - c[3])), 2});
                    cur.add(new double[]{c[2], -c[3], 0}); lx = c[2]; ly = c[3];
                    break;
                case PathIterator.SEG_CUBICTO:
                    cur.add(new double[]{c[0], -c[1], 1});
                    cur.add(new double[]{c[2], -c[3], 2});
                    cur.add(new double[]{c[4], -c[5], 0}); lx = c[4]; ly = c[5];
                    break;
                case PathIterator.SEG_CLOSE:
                    if (cur != null && cur.size() > 1) { g.subpaths.add(cur); g.closed.add(true); }
                    cur = null;
                    lx = sx; ly = sy;
                    break;
            }
            it.next();
        }
        if (cur != null && cur.size() > 1) { g.subpaths.add(cur); g.closed.add(false); }
        return g.subpaths.isEmpty() ? null : g;
    }

    // ------------------------------------------------------------------------------------------ helpers

    /**
     * A solid-filled path with Illustrator live effects, as Illustrator writes one: first its plain appearance
     * as a group (what readers without live effects draw), then the live path with "%_" in front and the
     * art style that holds its fill, effects, opacity and blend mode.
     */
    private void styledFill(Geometry g, Map<String, Object> c, double fillAlpha, double op, int mode, int fillRule, List<Object> fx,
                            Map<String, Object> render, AffineTransform m, String label) {
        String name = artStyle(c, fillAlpha, op, mode, fillRule, fx);
        prefix();
        line("u");
        // The saved appearance: Illustrator shows it until the object changes (it does not re-run the effects
        // on opening), so it is Fireworks' render of the object when there is one.
        render = usableRender(render, new double[]{op, mode});
        BufferedImage bi = render == null ? null : image(String.valueOf(render.get("_ref")));
        if (bi != null) {
            AffineTransform pm = new AffineTransform(m);
            pm.translate(num(render, "x"), num(render, "y"));
            rasterRender(bi, pm, render, label); // the art style's opacity and blend apply on top (see effectGroup)
        } else {
            prefix();
            state(fillRule, c, null, 0, fillAlpha, 0);
            path(g.subpaths, g.closed, "f", true);
        }
        line("U");
        line("0 0 Xd");
        line("6 () XW");
        boolean compound = g.subpaths.size() > 1;
        String saved = linePrefix;
        linePrefix = "%_";
        if (compound) line("*u");
        for (int k = 0; k < g.subpaths.size(); k++) {
            segments(g.subpaths.get(k), g.closed.get(k));
            line(g.closed.get(k) ? "n" : "N");
        }
        if (compound) line("*U");
        linePrefix = saved;
        line("1 " + str(name) + " XW");
    }

    private String linePrefix = "";

    /** Saved art: a page crop already shows the enclosing colour adjustments, so they are not applied again. */
    private void rasterRender(BufferedImage bi, AffineTransform pm, Map<String, Object> render, String label) {
        java.util.function.UnaryOperator<double[]> outer = recolor;
        if (Boolean.TRUE.equals(render.get("flat"))) recolor = null;
        raster(bi, pm, 1, 0, label);
        recolor = outer;
    }

    /**
     * The saved-art render, unless it is a page crop (which already shows every opacity and blend) of an object
     * with its own opacity or blend, which Illustrator would apply again from the art style.
     */
    private static Map<String, Object> usableRender(Map<String, Object> render, double[] ob) {
        if (render == null) return null;
        if (Boolean.TRUE.equals(render.get("flat")) && (ob[0] < 0.999 || ob[1] != 0)) return null;
        return render;
    }

    /** Defines (once) the art style for a solid fill plus live effects and returns its name. */
    private String artStyle(Map<String, Object> c, double fillAlpha, double op, int mode, int fillRule, List<Object> fx) {
        // No colour: the style of a group or text, whose own contents carry their paint.
        String paint = c == null ? "0 1 0 0 0 Xy" + EOL + "0 J 0 j 1 w 10 M []0 d" + EOL + "0 XR" + EOL + "0 0 Xd"
            : "0 O" + EOL + rgb(c) + " Xa" + EOL + "0 " + n(clamp(fillAlpha)) + " 0 0 0 Xy" + EOL
            + "0 J 0 j 1 w 10 M []0 d" + EOL + "0 XR" + EOL + "0 1 Xd";
        StringBuilder b = new StringBuilder();
        b.append("/ActiveStyle :").append(EOL)
            .append("/CompoundFilter :").append(EOL).append("(Chain Style Filter) 0 0 /Filter ,").append(EOL).append("1 /Visible ,").append(EOL)
            .append("/CompoundFilter :").append(EOL).append("(Stack Style Filter) 0 0 /Filter ,").append(EOL).append("1 /Visible ,").append(EOL)
            .append("/BasicFilter :").append(EOL).append("(Stroke Style Filter) 0 0 /Filter ,").append(EOL).append("1 /Visible ,").append(EOL)
            .append("2 /FillOrStroke ,").append(EOL).append("/Dictionary : /NotRecorded ,").append(EOL)
            .append("/StrokeStyle : 0 1 0 0 0 Xy").append(EOL).append("0 J 0 j 1 w 10 M []0 d").append(EOL).append("0 XR").append(EOL)
            .append("0 0 Xd").append(EOL).append("/Def ; ").append(EOL).append(" (StrokeStyle) ,").append(EOL).append("; /Dict ;").append(EOL)
            .append(" /Part ,").append(EOL)
            .append("/BasicFilter :").append(EOL).append("(Conduit Filter) 0 0 /Filter ,").append(EOL).append("1 /Visible ,").append(EOL)
            .append(";").append(EOL).append(" /Part ,").append(EOL)
            .append("/BasicFilter :").append(EOL).append("(Fill Style Filter) 0 0 /Filter ,").append(EOL).append("1 /Visible ,").append(EOL)
            .append("/Dictionary : /NotRecorded ,").append(EOL).append(fillRule == 1 ? "1" : "0").append(" /Bool (UseEvenOdd) ,").append(EOL)
            .append("/FillStyle : ").append(paint).append(EOL).append("/Def ; ").append(EOL).append(" (FillStyle) ,").append(EOL)
            .append("; /Dict ;").append(EOL).append(" /Part ,").append(EOL)
            .append(";").append(EOL).append(" /Part ,").append(EOL);
        // Fireworks lists effects the other way round from the order Illustrator applies them in (a glow then
        // a shadow in Fireworks' list is shadowed with its glow), so they go in reversed.
        // A feather belongs to the fill itself: first.
        for (Object o : fx) if ("feather".equals(map(o).get("type"))) b.append(effectFilter(map(o)));
        for (int k = fx.size() - 1; k >= 0; k--) if (!"feather".equals(map(fx.get(k)).get("type"))) b.append(effectFilter(map(fx.get(k))));
        b.append("/BasicFilter :").append(EOL).append("(Blend Style Filter) 0 0 /Filter ,").append(EOL).append("1 /Visible ,").append(EOL)
            .append("/Dictionary : /NotRecorded ,").append(EOL)
            .append("/BlendStyle : ").append(mode).append(' ').append(n(clamp(op))).append(" 0 0 0 Xy").append(EOL)
            .append("0 J 0 j 1 w 10 M []0 d").append(EOL).append("0 XR").append(EOL)
            .append("/Def ; ").append(EOL).append(" (BlendStyle) ,").append(EOL).append("; /Dict ;").append(EOL).append(" /Part ,").append(EOL)
            .append(";").append(EOL).append("/Execution ;").append(EOL).append(" /Def ;").append(EOL);
        String key = b.toString();
        String name = artStyleNames.get(key);
        if (name != null) return name;
        name = "Anon " + (artStyleNames.size() + 1);
        artStyleNames.put(key, name);
        artStyles.append("/KnownStyle :").append(EOL).append(str(name)).append(" /Name ,").append(EOL).append(key);
        return name;
    }

    /**
     * One live effect of an art style, laid out as Illustrator CS6 writes it. Fireworks' sizes are used as
     * Illustrator's blur radii (glows: width plus softness; Illustrator's glows have only a blur).
     */
    private String effectFilter(Map<String, Object> e) {
        StringBuilder b = new StringBuilder();
        String type = String.valueOf(e.get("type"));
        java.util.function.Consumer<String> L = x -> b.append(x).append(EOL);
        java.util.function.Function<String, String> colour = hex -> {
            long v = Long.parseLong(hex.substring(1), 16);
            Map<String, Object> cm = new java.util.HashMap<>();
            cm.put("red", ((v >> 16) & 255) / 255.0); cm.put("green", ((v >> 8) & 255) / 255.0); cm.put("blue", (v & 255) / 255.0);
            return "/FillStyle : 0 O" + EOL + rgb(cm) + " Xa" + EOL + "0 1 0 0 0 Xy" + EOL + "0 J 0 j 1 w 10 M []0 d" + EOL + "0 XR" + EOL
                + "0 1 Xd" + EOL + "/Def ; ";
        };
        double opac = clamp(num(e, "opacity"));
        switch (type) {
            case "dropShadow":
                L.accept("/BasicFilter :"); L.accept("(Adobe Drop Shadow) 1 0 /Filter ,"); L.accept("1 /Visible ,");
                L.accept("(Drop Shadow.aip) /PluginFileName ,"); L.accept("(Drop Shadow) /Title ,"); L.accept("/Dictionary : /NotRecorded ,");
                L.accept("0 /Int (csrc) ,"); L.accept("0 /Int (blnd) ,"); L.accept("100 /Real (dark) ,");
                L.accept(n(num(e, "dy")) + " /Real (vert) ,"); L.accept(n(opac) + " /Real (opac) ,");
                L.accept(colour.apply(String.valueOf(e.get("color")))); L.accept(" (sclr) ,");
                L.accept(n(num(e, "dx")) + " /Real (horz) ,"); L.accept("1 /Bool (pair) ,");
                // Illustrator's shadow blur spreads about 1.8 times as far as Fireworks' softness (fitted in CS6).
                L.accept(n(0.55 * num(e, "blur")) + " /Real (blur) ,"); L.accept("1 /Bool (usePSLBlur) ,");
                L.accept("16 /Int (Adobe Effect Expand Before Version) ,");
                break;
            case "outerGlow":
            case "innerGlow": {
                boolean outer = type.equals("outerGlow");
                L.accept("/BasicFilter :"); L.accept(outer ? "(Adobe Outer Glow) 1 0 /Filter ," : "(Adobe Inner Glow) 1 0 /Filter ,");
                L.accept("1 /Visible ,"); L.accept("(Drop Shadow.aip) /PluginFileName ,");
                L.accept(outer ? "(Outer Glow) /Title ," : "(Inner Glow) /Title ,"); L.accept("/Dictionary : /NotRecorded ,");
                // blnd: 0 normal, 1 multiply (the dark inner glow that stands in for an inner shadow), 2 screen
                L.accept((e.get("blend") instanceof Number ? ((Number) e.get("blend")).intValue() : 0) + " /Int (blnd) ,");
                L.accept(n(opac) + " /Real (opac) ,");
                // Illustrator's glows have only a blur, which spreads further than Fireworks' softness (fitted in CS6).
                double blur = Math.max(0.5, outer ? 0.4 * num(e, "soft") + 0.5 * num(e, "width") : num(e, "soft") + num(e, "width"));
                if (outer) {
                    L.accept(colour.apply(String.valueOf(e.get("color")))); L.accept(" (sclr) ,");
                    L.accept(n(blur) + " /Real (blur) ,"); L.accept("1 /Bool (usePSLBlur) ,");
                    L.accept("16 /Int (Adobe Effect Expand Before Version) ,");
                } else {
                    L.accept(n(blur) + " /Real (blur) ,"); L.accept("1 /Int (gtyp) ,");
                    L.accept(colour.apply(String.valueOf(e.get("color")))); L.accept(" (gclr) ,");
                }
                break;
            }
            case "feather":
                L.accept("/BasicFilter :"); L.accept("(Adobe Fuzzy Mask) 1 0 /Filter ,"); L.accept("1 /Visible ,");
                L.accept("(FuzzyEffect.aip) /PluginFileName ,"); L.accept("(Feather) /Title ,"); L.accept("/Dictionary : /NotRecorded ,");
                L.accept(n(num(e, "radius")) + " /Real (Radius) ,"); // 1:1 fitted best in CS6
                break;
            case "blur":
                L.accept("/BasicFilter :"); L.accept("(Adobe PSL Gaussian Blur) 1 0 /Filter ,"); L.accept("1 /Visible ,");
                L.accept("(PSLFilterAdapter.aip) /PluginFileName ,"); L.accept("(Gaussian Blur) /Title ,"); L.accept("/Dictionary : /NotRecorded ,");
                L.accept(n(2.8 * num(e, "radius")) + " /Real (blur) ,"); L.accept("300 /Int (PrevDres) ,"); // fitted in CS6
                break;
            default:
                return "";
        }
        L.accept("; /Dict ;");
        L.accept(" /Part ,");
        return b.toString();
    }

    private void line(String s) { body.append(EOL).append(linePrefix).append(s); }

    private void flush(ByteArrayOutputStream out) {
        out.writeBytes(body.toString().getBytes(StandardCharsets.ISO_8859_1));
        body.setLength(0);
    }

    /** A PostScript string literal: UTF-8 bytes (Illustrator reads names as UTF-8), escaped. */
    static String str(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder o = new StringBuilder("(");
        for (byte x : b) {
            int c = x & 255;
            if (c == '(' || c == ')' || c == '\\') o.append('\\').append((char) c);
            else if (c < 32 || c >= 127) o.append(String.format("\\%03o", c));
            else o.append((char) c);
        }
        return o.append(')').toString();
    }

    /** Numbers as Illustrator writes them: at most 4 decimals, no exponent, no trailing zeros. */
    static String n(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) v = 0;
        double r = Math.round(v * 10000) / 10000.0;
        if (r == Math.rint(r) && Math.abs(r) < 1e15) return Long.toString((long) r);
        String s = new java.math.BigDecimal(r).setScale(4, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        return s.equals("-0") ? "0" : s;
    }

    private static String label(Map<String, Object> l) {
        Object n = l.get("name");
        return n == null ? "a layer" : "\"" + n + "\"";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) { return o instanceof Map ? (Map<String, Object>) o : null; }
    @SuppressWarnings("unchecked")
    private static List<Object> list(Object o) { return o instanceof List ? (List<Object>) o : new ArrayList<>(); }
    private static double num(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Number ? ((Number) v).doubleValue() : 0;
    }
}
