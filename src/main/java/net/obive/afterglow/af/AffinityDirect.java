package net.obive.afterglow.af;

import net.obive.afterglow.affinityscript.AffinityWriter;
import net.obive.afterglow.af.AfModel.Doc;
import net.obive.afterglow.af.AfModel.Field;
import net.obive.afterglow.af.AfModel.Inline;
import net.obive.afterglow.af.AfModel.Obj;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes an Affinity document (.af) directly, without Affinity. The document starts from a small template
 * that Affinity saved (template.af: one artboard holding a group and a curve with a solid fill, a gradient
 * fill, a stroke, blend mode, opacity and layer effects), whose objects serve as prototypes: the writer
 * copies them, fills in the converter's model (the same design-tool model the Affinity script uses) and
 * writes the document stream back. Layers it can't write yet are listed in the notes.
 */
public final class AffinityDirect {
    private final AffinityWriter src;
    private final List<String> notes = new ArrayList<>();
    private Doc doc;
    private AfModel.Cloner ids;
    private Obj protoHsl, protoLevels, protoRecolour, protoInvert, protoCurves, protoBevel, protoOutline;
    private int spreadW = 1, spreadH = 1;
    private Obj protoCurve, protoGroup, protoBoard, protoImage, protoArt, protoFrame, protoBitmapFill, protoMask;
    private final List<String> fileNames = new ArrayList<>();
    private final List<byte[]> files = new ArrayList<>();
    private final Map<String, int[]> decoded = new HashMap<>();
    private Map<String, byte[]> images;
    private Map<String, Object> masters = new HashMap<>();

    private AffinityDirect(AffinityWriter src) { this.src = src; }

    /** The .af bytes for the converted document; notes about what was left out go to the writer's notes. */
    public static byte[] write(AffinityWriter w, String baseName) throws IOException {
        AffinityDirect d = new AffinityDirect(w);
        byte[] out = d.build(baseName);
        for (String n : d.notes) w.note(n);
        return out;
    }

    // Blend modes: Affinity's file stores its own numbers (measured from a document with every mode).
    private static final Map<String, Integer> BLEND = new HashMap<>();
    static {
        Object[][] t = {{"Normal", 0}, {"Pigment", 393217}, {"Darken", 1}, {"DarkerColour", 65538}, {"Multiply", 2}, {"ColourBurn", 3},
            {"LinearBurn", 196613}, {"Lighten", 4}, {"LighterColour", 65542}, {"Screen", 5}, {"ColourDodge", 6}, {"Add", 7}, {"Overlay", 8},
            {"SoftLight", 9}, {"HardLight", 10}, {"VividLight", 11}, {"PinLight", 12}, {"LinearLight", 65551}, {"HardMix", 13},
            {"Difference", 14}, {"Exclusion", 15}, {"Subtract", 16}, {"Divide", 262165}, {"Hue", 17}, {"Saturation", 18},
            {"Luminosity", 19}, {"Colour", 20}, {"Average", 21}, {"Negation", 22}, {"Reflect", 23}, {"Glow", 24},
            {"ContrastInvert", 131100}, {"Erase", 25}};
        for (Object[] p : t) BLEND.put((String) p[0], (Integer) p[1]);
    }
    private static final String[] SKETCH_BLEND = {"Normal", "Darken", "Multiply", "ColourBurn", "Lighten", "Screen", "ColourDodge",
        "Overlay", "SoftLight", "HardLight", "Difference", "Exclusion", "Hue", "Saturation", "Colour", "Luminosity", "LinearBurn", "Add"};

    // ------------------------------------------------------------------------------------------ document

    @SuppressWarnings("unchecked")
    private byte[] build(String baseName) throws IOException {
        byte[] tpl;
        try (InputStream in = AffinityDirect.class.getResourceAsStream("template.af")) {
            if (in == null) throw new IOException("template.af is missing from the build");
            tpl = in.readAllBytes();
        }
        byte[] tplDoc = AfContainer.docDat(tpl);
        doc = AfModel.read(tplDoc);
        ids = new AfModel.Cloner(Math.max(1_000_000, doc.maxId() + 1000));
        Obj spread = null;
        for (Obj o : doc.objs.values()) {
            if (o.cls.equals("Sprd") && spread == null) spread = o;
            if (o.cls.equals("ShpN") && protoBoard == null) protoBoard = o;
            if (o.cls.equals("Scop") && protoGroup == null) protoGroup = o;
            if (o.cls.equals("PCrv") && protoCurve == null) protoCurve = o;
            if (o.cls.equals("ImgN") && protoImage == null) protoImage = o;
            if (o.cls.equals("TxtA") && protoArt == null) protoArt = o;
            if (o.cls.equals("FilB") && protoBitmapFill == null) protoBitmapFill = o;
            if (o.cls.equals("MRst") && protoMask == null) protoMask = o;
            if (o.cls.equals("TxtF") && protoFrame == null) protoFrame = o;
        }
        if (spread == null || protoBoard == null || protoGroup == null || protoCurve == null) throw new IOException("unexpected template");
        // The template's XMP metadata names whoever made it: drop it.
        Field xmp = findDeep("XMPD");
        if (xmp != null) xmp.v = new byte[0];
        // The prototypes leave the tree; the board stays as the first artboard.
        children(protoGroup).clear();

        loadAdjustments();
        List<Map<String, Object>> pages = src.model(baseName);
        images = src.images();
        List<Object[]> boards = new ArrayList<>();
        double y = 0;
        for (Map<String, Object> p : pages) {
            double h = 0;
            for (Object o : list(p.get("layers"))) {
                Map<String, Object> ab = (Map<String, Object>) o;
                if ("symbolMaster".equals(ab.get("_class"))) masters.put(String.valueOf(ab.get("symbolID")), ab);
                if (!"artboard".equals(ab.get("_class")) && !"symbolMaster".equals(ab.get("_class"))) continue;
                Map<String, Object> f = map(ab.get("frame"));
                boards.add(new Object[]{ab, num(f, "x"), y + num(f, "y"), String.valueOf(p.get("name"))});
                h = Math.max(h, num(f, "y") + num(f, "height"));
            }
            y += h + 100;
        }
        if (boards.isEmpty()) throw new IOException("nothing to write");
        for (Object[] b : boards) {
            Map<String, Object> f = map(((Map<String, Object>) b[0]).get("frame"));
            spreadW = Math.max(spreadW, (int) Math.ceil((Double) b[1] + num(f, "width")));
            spreadH = Math.max(spreadH, (int) Math.ceil((Double) b[2] + num(f, "height")));
        }
        List<Object> spreadChildren = children(spread);
        spreadChildren.clear();
        Obj firstBoard = protoBoard;
        // Pristine copy for later boards. Its objects are registered so that references left behind when a
        // copy's children are replaced still find a definition.
        Obj boardProto = (Obj) ids.copy(protoBoard);
        AfModel.walk(boardProto.fields, x -> doc.objs.putIfAbsent(x.id, x));
        for (int i = 0; i < boards.size(); i++) {
            Object[] b = boards.get(i);
            Map<String, Object> ab = (Map<String, Object>) b[0];
            Map<String, Object> f = map(ab.get("frame"));
            double bx = (Double) b[1], by = (Double) b[2], bw = num(f, "width"), bh = num(f, "height");
            Obj board = i == 0 ? firstBoard : (Obj) ids.copy(boardProto);
            if (i > 0) newGuids(board.fields);
            setRect(board, "ShpB", bx, by, bx + bw, by + bh);
            setStr(board, "Desc", ab.get("name") != null ? String.valueOf(ab.get("name")) : (String) b[3]);
            List<Object> kids = children(board);
            kids.clear();
            List<Object> fills = list(board.get("BFFl").v);
            while (fills.size() > 1) fills.remove(fills.size() - 1);
            // An artboard holds exactly one fill (a second one makes Affinity export the board blank).
            if (Boolean.TRUE.equals(ab.get("hasBackgroundColor")) && ab.get("backgroundColor") != null)
                fills.set(0, fdesc(solid(map(ab.get("backgroundColor")), 1)));
            drawOrder(board);
            board4 = new double[]{bx, by, bx + bw, by + bh};
            kids.addAll(layers(list(ab.get("layers")), Affine.translate(bx, by)));
            spreadChildren.add(board);
            if (i == 0) setDocSize(bw, bh);
        }
        byte[] out = AfModel.write(doc);
        List<AffinityWriter.Slice> slices = src.slices(baseName);
        if (!slices.isEmpty()) out = AffinitySlices.insert(out, slices);
        return AfContainer.write(tpl, out, fileNames, files, src.thumbnail(1024));
    }

    private void setDocSize(double w, double h) {
        for (Obj o : doc.objs.values()) {
            if (o.cls.equals("DyBm") && o.get("BmpW") != null && o.get("Frmt") != null && i32(o.get("Frmt")) == 6) {
                o.get("BmpW").v = le32((int) Math.ceil(w)); o.get("BmpH").v = le32((int) Math.ceil(h));
            }
            if (o.cls.equals("SRst") && o.get("BitI") != null) o.get("BitI").v = int4(0, 0, (int) Math.ceil(w), (int) Math.ceil(h));
            if (o.cls.equals("SlcP") && o.get("SRct") != null) o.get("SRct").v = int4(0, 0, (int) Math.ceil(w), (int) Math.ceil(h));
            if (o.cls.equals("PgIn") && o.get("rctp") != null) setRect(o, "rctp", 0, 0, w, h);
        }
        Field sz = findDeep("DfSz");
        if (sz != null) sz.v = d2(w, h);
    }

    private Field findDeep(String tag) {
        Field f = AfModel.find(doc.fields, tag);
        if (f != null) return f;
        Field[] hit = {null};
        AfModel.walk(doc.fields, o -> { if (hit[0] == null) hit[0] = o.get(tag); });
        return hit[0];
    }

    // ------------------------------------------------------------------------------------------ layers

    @SuppressWarnings("unchecked")
    private List<Object> layers(List<Object> ls, Affine m) {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < ls.size(); i++) {
            Map<String, Object> l = (Map<String, Object>) ls.get(i);
            Affine lm = m.then(local(l));
            if (Boolean.TRUE.equals(l.get("hasClippingMask"))) {
                // The mask clips the siblings above it (until a layer breaks the chain): a group holding the
                // mask shape as its clip and the clipped layers is the nearest native form; Affinity clips
                // children of a shape to that shape.
                List<Object> rest = new ArrayList<>();
                for (i++; i < ls.size() && !Boolean.TRUE.equals(((Map<String, Object>) ls.get(i)).get("shouldBreakMaskChain")); i++) rest.add(ls.get(i));
                i--;
                Obj shape = node(l, lm);
                if (shape == null) { out.addAll(layers(rest, m)); continue; }
                Field ch = shape.get("Chld");
                if (ch == null) {
                    // Curves have no child list until they hold one: add it where Affinity puts it (after "avin").
                    ch = new Field(0xb1, "Chld", new ArrayList<>());
                    int at = indexOf(shape.fields, "avin");
                    shape.fields.add(at + 1, ch);
                }
                ((List<Object>) ch.v).addAll(layers(rest, m));
                out.add(shape);
                continue;
            }
            Obj n = node(l, lm);
            if (n != null) out.add(n);
        }
        // Both Sketch and Affinity's file list layers bottom first.
        return out;
    }

    /** A layer's transform relative to its parent: its frame's offset, plus rotation about its centre. */
    private static Affine local(Map<String, Object> l) {
        Map<String, Object> f = map(l.get("frame"));
        double x = f == null ? 0 : num(f, "x"), y = f == null ? 0 : num(f, "y");
        Affine a = Affine.translate(x, y);
        Object r = l.get("rotation");
        if (r instanceof Number && ((Number) r).doubleValue() != 0 && f != null) {
            double cx = num(f, "width") / 2, cy = num(f, "height") / 2;
            a = a.then(Affine.translate(cx, cy)).then(Affine.rotate(-((Number) r).doubleValue() * Math.PI / 180)).then(Affine.translate(-cx, -cy));
        }
        return a;
    }

    private int nodeSeq;
    /** The artboard being written: left, top, right, bottom in document units. */
    private double[] board4;

    @SuppressWarnings("unchecked")
    /**
     * Scale of the node being written (a symbol instance drawn larger than its master). Geometry is baked into
     * the coordinates, so stroke weights and effect sizes are multiplied by it, as Fireworks scales them.
     */
    private double unit = 1;

    private Obj node(Map<String, Object> l, Affine m) {
        String cls = String.valueOf(l.get("_class"));
        // Debugging aid: -Dfw.af.skip=FROM-TO[,FROM-TO...] leaves out those nodes (counted in writing order).
        int seq = nodeSeq++;
        if (Boolean.getBoolean("fw.af.trace")) System.err.println("af node " + seq + " " + cls + " " + l.get("name"));
        double prevUnit = unit;
        unit = Math.sqrt(Math.abs(m.a * m.e - m.b * m.d));
        if (!(unit > 0)) unit = 1;
        Obj built = node0(l, m, cls);
        unit = prevUnit;
        String skip = System.getProperty("fw.af.skip");
        if (skip != null)
            for (String part : skip.split(",")) {
                String[] r = part.split("-");
                if (seq >= Integer.parseInt(r[0]) && seq <= Integer.parseInt(r[r.length - 1])) return null;
            }
        return built;
    }

    @SuppressWarnings("unchecked")
    private Obj node0(Map<String, Object> l, Affine m, String cls) {
        Map<String, Object> f = map(l.get("frame"));
        double w = f == null ? 0 : num(f, "width"), h = f == null ? 0 : num(f, "height");
        Obj n;
        switch (cls) {
            case "group": {
                n = group(l);
                children(n).addAll(layers(list(l.get("layers")), m));
                Map<String, Object> aff = map(l.get("_aff"));
                if (aff != null && map(aff.get("mask")) != null) mask(n, map(aff.get("mask")), m);
                break;
            }
            case "symbolInstance": {
                n = group(l);
                Map<String, Object> ms = (Map<String, Object>) masters.get(String.valueOf(l.get("symbolID")));
                if (ms != null) {
                    Map<String, Object> mf = map(ms.get("frame"));
                    double sx = num(mf, "width") > 0 ? w / num(mf, "width") : 1, sy = num(mf, "height") > 0 ? h / num(mf, "height") : 1;
                    if (Boolean.getBoolean("fw.af.trace")) System.err.println("instance " + label(l) + " w " + w + " h " + h + " master " + num(mf, "width") + "x" + num(mf, "height") + " m.a " + m.a);
                    children(n).addAll(layers(list(ms.get("layers")), m.then(Affine.scale(sx, sy))));
                }
                break;
            }
            case "shapePath": case "rectangle": case "oval": case "triangle": case "polygon": case "star": case "shapeGroup": {
                n = curve(l, m, w, h);
                break;
            }
            case "bitmap": {
                n = image(l, m, w, h);
                break;
            }
            case "text": {
                n = text(l, m, w, h);
                break;
            }
            case "slice":
                return null;   // written as real slices
            default:
                notes.add("Direct .af: " + label(l) + " (" + cls + ") is not written yet");
                return null;
        }
        if (n == null) return null;
        finish(n, l);
        Map<String, Object> aff = map(l.get("_aff"));
        if (aff != null && !list(aff.get("adjust")).isEmpty()) adjust(n, list(aff.get("adjust")), m);
        return n;
    }

    private static String label(Map<String, Object> l) {
        Object n = l.get("name");
        return n == null ? "a layer" : "\"" + n + "\"";
    }

    private Obj group(Map<String, Object> l) {
        Obj g = (Obj) ids.copy(protoGroup);
        newGuids(g.fields);
        children(g).clear();
        setStr(g, "Desc", l.get("name") == null ? "Group" : String.valueOf(l.get("name")));
        return g;
    }


    // ------------------------------------------------------------------------------------------ text

    /**
     * A text layer: art text (one line per paragraph, anchored at the first baseline) or frame text (a
     * wrapping box). The story is one block: the text (paragraph breaks are U+2029, then a closing NUL),
     * glyph attribute runs and paragraph attribute runs, each run ending at a character index (exclusive).
     * Glyph attribute doubles: 0 size, 4 character spacing (em), 13 absolute leading; objects:
     * 0 fill, 1 pen (stroke) fill, 2 stroke line style. Paragraph ints: 0 alignment, 1 leading type;
     * doubles: 1 absolute leading, 5 space before, 6 space after (Affinity's own enum numbers).
     */
    @SuppressWarnings("unchecked")
    private Obj text(Map<String, Object> l, Affine m, double w, double h) {
        if (protoArt == null) { notes.add("Direct .af: text is not in the template"); return null; }
        Map<String, Object> as = map(l.get("attributedString"));
        String str = as == null || as.get("string") == null ? "" : String.valueOf(as.get("string"));
        if (str.isEmpty()) return null;
        List<Object> runs = list(as.get("attributes"));
        if (runs.isEmpty()) {
            Map<String, Object> st = map(l.get("style")), ts = st == null ? null : map(st.get("textStyle"));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("location", 0); r.put("length", str.length());
            r.put("attributes", ts == null || ts.get("encodedAttributes") == null ? new LinkedHashMap<>() : ts.get("encodedAttributes"));
            runs = List.of(r);
        }
        boolean fixed = num(l, "textBehaviour") == 1 && protoFrame != null;
        // Scale (symbol instances resized, scaled text) is baked into sizes and the frame: horizontal scale
        // into widths, vertical scale into font sizes and line spacing.
        double sxT = Math.hypot(m.a, m.d), syT = Math.hypot(m.b, m.e);
        // Rotation: laid out unrotated at the origin, then turned about it with the node's Xfrm (after TrFV).
        double rot = Math.atan2(m.d, m.a);
        boolean rotated = Math.abs(rot) > 1e-6;
        if (Math.abs(m.a * m.b + m.d * m.e) > 1e-6 * Math.max(1, sxT * syT))
            notes.add("Direct .af: text " + label(l) + " is skewed; drawn without the skew");
        if (Math.abs(sxT - syT) > 0.02 * Math.max(sxT, syT))
            notes.add("Direct .af: text " + label(l) + " is stretched; drawn at its height's scale");
        final double ts = syT > 0 ? syT : 1;
        w *= sxT > 0 ? sxT : 1;
        h *= ts;
        // Prototypes: the art text's first glyph run, its closing run and its paragraph run.
        Obj protoStory = (Obj) protoArt.get("StSt").v;
        Obj protoBlock = (Obj) list(protoStory.get("Blok").v).get(0);
        AfModel.VList gProto = (AfModel.VList) ((Inline) protoBlock.get("GAtt").v).get("Runs").v;
        AfModel.VList pProto = (AfModel.VList) ((Inline) protoBlock.get("PAtt").v).get("Runs").v;

        Obj n = (Obj) ids.copy(fixed ? protoFrame : protoArt);
        newGuids(n.fields);
        Obj story = (Obj) n.get("StSt").v;
        Obj block = (Obj) list(story.get("Blok").v).get(0);
        AfModel.VList gRuns = (AfModel.VList) ((Inline) block.get("GAtt").v).get("Runs").v;
        AfModel.VList pRuns = (AfModel.VList) ((Inline) block.get("PAtt").v).get("Runs").v;
        // Node-level fields may refer to objects defined in the runs about to be dropped: keep them findable.
        for (List<Field> e : gRuns.elems) if (e != null) AfModel.walk(e, x -> doc.objs.putIfAbsent(x.id, x));
        for (List<Field> e : pRuns.elems) if (e != null) AfModel.walk(e, x -> doc.objs.putIfAbsent(x.id, x));
        gRuns.elems.clear(); pRuns.elems.clear();

        // Text stroke (on every glyph).
        Map<String, Object> st = map(l.get("style"));
        Map<String, Object> tb = null;
        if (st != null) for (Object o : list(st.get("borders"))) {
            Map<String, Object> b = (Map<String, Object>) o;
            if (!Boolean.FALSE.equals(b.get("isEnabled")) && num(b, "thickness") > 0) { tb = b; break; }
        }
        StringBuilder text = new StringBuilder();
        double firstSize = 0;
        List<Object[]> paras = new ArrayList<>();   // end index, paragraph style
        Map<String, Object> lastPara = null;
        for (Object ro : runs) {
            Map<String, Object> r = (Map<String, Object>) ro;
            Map<String, Object> a = map(r.get("attributes"));
            if (a == null) a = new LinkedHashMap<>();
            int loc = (int) num(r, "location"), len = (int) num(r, "length");
            if (loc < 0 || loc >= str.length() || len <= 0) continue;
            String part = str.substring(loc, Math.min(str.length(), loc + len));
            Map<String, Object> fa = map(a.get("MSAttributedStringFontAttribute"));
            Map<String, Object> fd = fa == null ? null : map(fa.get("attributes"));
            double size = (fd != null && num(fd, "size") > 0 ? num(fd, "size") : 12) * ts;
            if (firstSize == 0) firstSize = size;
            Map<String, Object> p = map(a.get("paragraphStyle"));
            lastPara = p;
            for (int k = 0; k < part.length(); k++) {
                char c = part.charAt(k);
                if (c == '\n' || c == '\r') { text.append(' '); paras.add(new Object[]{text.length(), p}); }
                else text.append(c);
            }
            List<Field> e = ids.copyFields(gProto.elems.get(0));
            Obj ga = (Obj) AfModel.find(e, "Item").v;
            setDoubles(ga, "Doub", 0, size);
            Object kern = a.get("kerning");
            if (kern instanceof Number) setDoubles(ga, "Doub", 4, ((Number) kern).doubleValue() * ts / size);   // character spacing in em
            double lead = p == null ? 0 : num(p, "maximumLineHeight") * ts;
            if (lead > 0) setDoubles(ga, "Doub", 13, lead);
            List<Object> objs = list(ga.get("Objs").v);
            replace(objs, 0, fdesc(solid(map(a.get("MSAttributedStringColorAttribute")), 1)));
            if (tb != null) {
                replace(objs, 1, fdesc(solid(map(tb.get("color")), opacity(tb))));
                Map<String, Object> bo = new LinkedHashMap<>();
                bo.put("lineJoinStyle", 1);
                replace(objs, 2, lineDesc(tb, bo));
            } else if (a.get("_fauxBold") instanceof Number) {
                // Fake bold (the font has no bold face): a thin centred stroke in the text colour.
                Map<String, Object> fb = new LinkedHashMap<>();
                fb.put("thickness", ((Number) a.get("_fauxBold")).doubleValue() * ts);
                fb.put("position", 0);
                Map<String, Object> bo = new LinkedHashMap<>();
                bo.put("lineJoinStyle", 1);
                replace(objs, 1, fdesc(solid(map(a.get("MSAttributedStringColorAttribute")), 1)));
                replace(objs, 2, lineDesc(fb, bo));
            }
            Inline font = (Inline) ga.get("DFnt").v;
            if (fd != null && fd.get("name") != null) {
                font.get("Post").v = String.valueOf(fd.get("name")).getBytes(StandardCharsets.UTF_8);
                font.get("Famy").v = new byte[0];
                font.get("Ribi").v = new byte[0];
                font.get("Wegt").v = le32(400);
                ((Inline) font.get("Pano").v).get("byte").v = new AfModel.Counted(10, new byte[10], null);
            }
            AfModel.find(e, "Indx").v = le32(text.length());
            gRuns.elems.add(e);
        }
        if (text.length() == 0) return null;
        // The closing NUL keeps the template's own default attributes.
        List<Field> close = ids.copyFields(gProto.elems.get(gProto.elems.size() - 1));
        AfModel.find(close, "Indx").v = le32(text.length() + 1);
        gRuns.elems.add(close);
        paras.add(new Object[]{text.length() + 1, lastPara});
        for (int i = paras.size() - 1; i > 0; i--)            // a break belongs to the paragraph it ends
            if (paras.get(i)[1] == null) paras.get(i)[1] = paras.get(i - 1)[1];
        int align0 = 0;
        for (int i = 0; i < paras.size(); i++) {
            Map<String, Object> p = (Map<String, Object>) paras.get(i)[1];
            List<Field> e = ids.copyFields(pProto.elems.get(0));
            Obj pa = (Obj) AfModel.find(e, "Item").v;
            int al = p == null ? 0 : (int) num(p, "alignment");
            int code = al == 1 ? 2 : al == 2 ? 1 : al == 3 ? 6 : 0;
            if (i == 0) align0 = code;
            setInts(pa, "Ints", 0, code);
            setDoubles(pa, "Doub", 5, p == null ? 0 : num(p, "paragraphSpacingBefore") * ts);
            setDoubles(pa, "Doub", 6, p == null ? 0 : num(p, "paragraphSpacing") * ts);
            if (p != null && num(p, "maximumLineHeight") > 0) {
                setInts(pa, "Ints", 1, 2);
                setDoubles(pa, "Doub", 1, num(p, "maximumLineHeight") * ts);
            }
            AfModel.find(e, "Indx").v = le32((Integer) paras.get(i)[0]);
            pRuns.elems.add(e);
        }
        ((Inline) block.get("Glyp").v).get("Utf8").v = (text + "\0").getBytes(StandardCharsets.UTF_8);

        // Placement.
        Map<String, Object> aff = map(l.get("_aff"));
        double[] o = m.apply(0, 0);
        Obj frame = (Obj) n.get("TxtH").v;
        if (fixed) {
            double shift = aff != null ? num(aff, "frameShift") * ts : 0;
            double fh = Math.max(h * 1.5 + firstSize, h + 2 * firstSize);
            double fw = Math.max(1, w);
            setRect(frame, "FrmB", o[0], o[1] + shift, o[0] + fw, o[1] + shift + fh);
            frame.get("ColW").v = new AfModel.Counted(1, d1(fw), null);
        } else {
            double base = aff != null && aff.get("baseline") instanceof Number ? num(aff, "baseline") * ts : 0.8 * firstSize;
            double asc = 0.72 * firstSize;
            double x = align0 == 1 ? o[0] + w / 2 : align0 == 2 ? o[0] + w : o[0];
            double x0 = align0 == 1 ? x - w / 2 : align0 == 2 ? x - w : x;
            setRect(frame, "FrmB", x0, o[1] + base - asc, x0 + w, o[1] + base);
            frame.get("ArtA").v = le32(align0);
            frame.get("ArtV").v = d1(asc);
            if (n.get("bbox") != null) setRect(n, "bbox", x0, o[1] + base - asc, x0 + w, o[1] + base + 0.25 * firstSize);
        }
        setStr(n, "Desc", l.get("name") == null ? "" : String.valueOf(l.get("name")));
        n.fields.removeIf(f -> f.tag.equals("Xfrm"));
        if (rotated)
            n.fields.add(indexOf(n.fields, "TrFV") + 1, new Field(0x28, "Xfrm",
                Affine.translate(o[0], o[1]).then(Affine.rotate(rot)).then(Affine.translate(-o[0], -o[1])).bytes()));
        return n;
    }

    /**
     * Replaces an object in a list. Other fields may still refer to the old one, so it goes into the
     * document's object library, from which the writer defines it at its first remaining reference.
     */
    private void replace(List<Object> l, int i, Obj o) {
        Object old = l.set(i, o);
        if (old instanceof Obj) {
            doc.objs.put(((Obj) old).id, (Obj) old);
            AfModel.walk(((Obj) old).fields, x -> doc.objs.putIfAbsent(x.id, x));
        }
    }

    private static void setDoubles(Obj o, String tag, int i, double v) {
        AfModel.Counted c = (AfModel.Counted) o.get(tag).v;
        ByteBuffer.wrap(c.data).order(ByteOrder.LITTLE_ENDIAN).putDouble(i * 8, v);
    }
    private static void setInts(Obj o, String tag, int i, int v) {
        AfModel.Counted c = (AfModel.Counted) o.get(tag).v;
        ByteBuffer.wrap(c.data).order(ByteOrder.LITTLE_ENDIAN).putInt(i * 4, v);
    }

    // ------------------------------------------------------------------------------------------ images

    /**
     * An image layer. Pixels are stored as one file per channel (R, G, B, A) per 256 x 256 tile, delta-coded
     * as one run over the tile (each byte minus the one before it, rows continuing from the previous row's
     * end, starting from 0); outside the image the plane is 0.
     */
    @SuppressWarnings("unchecked")
    private Obj image(Map<String, Object> l, Affine m, double w, double h) {
        Map<String, Object> ref = map(l.get("image"));
        String key = ref == null ? null : String.valueOf(ref.get("_ref"));
        int[] px = pixels(key);
        if (px == null || protoImage == null) { notes.add("Direct .af: the image of " + label(l) + " is missing"); return null; }
        int iw = px[0], ih = px[1];
        double sx = w / iw, sy = h / ih;
        // Keep only the part on the artboard. Fireworks renders with effects reach past the canvas edge, and
        // Affinity has crashed (bad memory access drawing layer thumbnails) on a masked image hanging off the
        // artboard's left edge.
        if (board4 != null && m.b == 0 && m.d == 0 && m.a > 0 && m.e > 0 && sx > 0 && sy > 0) {
            double kx = m.a * sx, ky = m.e * sy;
            int u0 = Math.max(0, (int) Math.floor((board4[0] - m.c) / kx)), u1 = Math.min(iw, (int) Math.ceil((board4[2] - m.c) / kx));
            int v0 = Math.max(0, (int) Math.floor((board4[1] - m.f) / ky)), v1 = Math.min(ih, (int) Math.ceil((board4[3] - m.f) / ky));
            if (u1 <= u0 || v1 <= v0) return null;   // entirely off the artboard
            if (u0 > 0 || v0 > 0 || u1 < iw || v1 < ih) {
                int cw = u1 - u0, chh = v1 - v0;
                int[] c = new int[2 + cw * chh];
                c[0] = cw; c[1] = chh;
                for (int y = 0; y < chh; y++) System.arraycopy(px, 2 + (v0 + y) * iw + u0, c, 2 + y * cw, cw);
                px = c;
                m = m.then(Affine.translate(u0 * sx, v0 * sy));
                iw = cw; ih = chh;
            }
        }
        Obj n = (Obj) ids.copy(protoImage);
        newGuids(n.fields);
        n.get("Bitm").v = bitmap((Obj) n.get("Bitm").v, px, -1);
        n.get("Xfrm").v = m.then(Affine.scale(sx, sy)).bytes();
        setStr(n, "Desc", l.get("name") == null ? "" : String.valueOf(l.get("name")));
        return n;
    }


    /**
     * A copy of a bitmap prototype (DyBm) holding the given pixels: one file per channel per 256 x 256 tile,
     * delta-coded as one run over the tile (each byte minus the one before it, rows continuing from the
     * previous row's end, starting from 0); outside the image the plane is 0. Colour bitmaps have four
     * channels (R, G, B, A); a mask bitmap has one, taken from {@code maskChannel} (0 = red).
     */
    private Obj bitmap(Obj proto, int[] px, int maskChannel) {
        Obj bm = new Obj(ids.nextId(), proto.cls, ids.copyFields(proto.fields));
        int iw = px[0], ih = px[1];
        bm.get("BmpW").v = le32(iw); bm.get("BmpH").v = le32(ih);
        if (bm.get("LInf") != null) bm.get("LInf").v = le32(0);
        if (bm.get("TInf") != null) bm.get("TInf").v = le32(0);
        // Drop any mip levels the prototype had; ours are written below.
        bm.fields.removeIf(f -> f.tag.startsWith("MW") || f.tag.startsWith("MH") || f.tag.startsWith("MI") || f.tag.startsWith("MT"));
        int channels = 0;
        while (bm.get("TWi" + (channels + 1)) != null) channels++;
        Obj blockProto = firstBlockOf(bm);
        // Level 0, then the reduced levels Affinity keeps for drawing small (thumbnails, slices, zoomed out).
        // Affinity crashed drawing a bitmap fill small when a file had none (Slices panel thumbnails).
        List<int[]> levels = new ArrayList<>();
        levels.add(px);
        int[] cur = px;
        while (Math.max((cur[0] + 1) / 2, (cur[1] + 1) / 2) >= MIP_MIN && cur[0] > 1 && cur[1] > 1) {
            cur = halve(cur);
            levels.add(cur);
        }
        for (int lv = 0; lv < levels.size(); lv++) {
            int[] p = levels.get(lv);
            int w = p[0], h = p[1];
            int tw = (w + 255) / 256, th = (h + 255) / 256;
            for (int ch = 0; ch < channels; ch++) {
                String k = String.valueOf(ch + 1);
                int src = maskChannel >= 0 ? maskChannel : ch;
                int shift = src == 3 ? 24 : 16 - 8 * src;
                List<Object> blocks = new ArrayList<>();
                byte[] sta = new byte[tw * th];
                for (int ty = 0; ty < th; ty++)
                    for (int tx = 0; tx < tw; tx++) {
                        blocks.add(tile(p, tx, ty, shift, blockProto));
                        sta[ty * tw + tx] = 4;
                    }
                if (lv == 0) {
                    bm.get("TWi" + k).v = le32(tw); bm.get("THi" + k).v = le32(th);
                    bm.get("Idx" + k).v = blocks;
                    bm.get("Sta" + k).v = new AfModel.Counted(sta.length, sta, null);
                } else {
                    // Tags: "MW" + level byte + channel digit (e.g. "MW\u00011" = level 1, channel 1).
                    String suf = (char) lv + k;
                    bm.fields.add(new AfModel.Field(0x07, "MW" + suf, le32(tw)));
                    bm.fields.add(new AfModel.Field(0x07, "MH" + suf, le32(th)));
                    bm.fields.add(new AfModel.Field(0xb1, "MI" + suf, blocks));
                    bm.fields.add(new AfModel.Field(0x81, "MT" + suf, new AfModel.Counted(sta.length, sta, null)));
                }
            }
        }
        return bm;
    }

    /** Smallest reduced level kept, in pixels along the longer side (Affinity: 380 px wide keeps 190 and 95). */
    private static final int MIP_MIN = 50;

    /** The image at half size (2 x 2 box average, straight alpha weighted), as {w, h, argb...}. */
    private static int[] halve(int[] px) {
        int w = px[0], h = px[1], nw = (w + 1) / 2, nh = (h + 1) / 2;
        int[] out = new int[2 + nw * nh];
        out[0] = nw; out[1] = nh;
        for (int y = 0; y < nh; y++)
            for (int x = 0; x < nw; x++) {
                long a = 0, r = 0, g = 0, b = 0; int n = 0;
                for (int dy = 0; dy < 2; dy++)
                    for (int dx = 0; dx < 2; dx++) {
                        int sx = 2 * x + dx, sy = 2 * y + dy;
                        if (sx >= w || sy >= h) continue;
                        int c = px[2 + sy * w + sx], al = c >>> 24;
                        a += al; r += (long) ((c >> 16) & 255) * al; g += (long) ((c >> 8) & 255) * al; b += (long) (c & 255) * al;
                        n++;
                    }
                int oa = (int) (a / n);
                int or = a == 0 ? 0 : (int) (r / a), og = a == 0 ? 0 : (int) (g / a), ob = a == 0 ? 0 : (int) (b / a);
                out[2 + y * nw + x] = oa << 24 | or << 16 | og << 8 | ob;
            }
        return out;
    }

    /** One 256 x 256 tile of one channel as a new file and the block (Blck) that names it. */
    private Obj tile(int[] px, int tx, int ty, int shift, Obj blockProto) {
        int iw = px[0], ih = px[1];
        byte[] tile = new byte[65536];
        int prev = 0;
        for (int y = 0; y < 256; y++) {
            int sy = ty * 256 + y;
            for (int x = 0; x < 256; x++) {
                int sx = tx * 256 + x, v = 0;
                if (sy < ih && sx < iw) v = (px[2 + sy * iw + sx] >>> shift) & 0xff;
                tile[y * 256 + x] = (byte) (v - prev);
                prev = v;
            }
        }
        // Files are named by a hex counter written least significant digit first (16 = "01").
        String name = "d/" + new StringBuilder(Integer.toHexString(files.size() + 1)).reverse();
        files.add(tile); fileNames.add(name);
        Obj blk = new Obj(ids.nextId(), blockProto.cls, ids.copyFields(blockProto.fields));
        blk.get("Data").v = new AfModel.Counted(0, name.getBytes(StandardCharsets.UTF_8), "DatI");
        return blk;
    }

    /** A tile block to copy: the bitmap's own first one, else the template image's. */
    private Obj firstBlockOf(Obj bm) {
        Field f = bm.get("Idx1");
        List<Object> l = f == null ? List.of() : list(f.v);
        return l.isEmpty() ? firstBlock() : (Obj) l.get(0);
    }

    /** A tile block (Blck) to copy: the template image's first one. */
    private Obj firstBlock() {
        Obj[] hit = {null};
        AfModel.walk(protoImage.fields, o -> { if (hit[0] == null && o.cls.equals("Blck")) hit[0] = o; });
        return hit[0];
    }

    // ------------------------------------------------------------------------------------------ adjustments

    /**
     * Prototype adjustment layers (HSL Shift, Levels, Recolour, Invert) from adjust.dat, a document Affinity
     * saved with one of each as children of a curve. Their classes join the template's.
     */
    private void loadAdjustments() throws IOException {
        // adjust.dat: HSL Shift, Levels, Recolour, Invert on a curve; curves.dat: Curves on an image.
        // bevel.dat: curves with Bevel/Emboss (BevE, LigE, Spln profile) and Outline (Strk) layer effects.
        for (String res : new String[]{"adjust.dat", "curves.dat", "bevel.dat"}) {
            try (InputStream in = AffinityDirect.class.getResourceAsStream(res)) {
                if (in == null) continue;
                AfModel.Doc a = AfModel.read(in.readAllBytes());
                for (Map.Entry<String, AfModel.ClassDef> e : a.classes.entrySet()) doc.classes.putIfAbsent(e.getKey(), e.getValue());
                for (Obj o : a.objs.values()) {
                    if (o.cls.equals("HsRA") && protoHsl == null) protoHsl = o;
                    if (o.cls.equals("LeRA") && protoLevels == null) protoLevels = o;
                    if (o.cls.equals("RcRA") && protoRecolour == null) protoRecolour = o;
                    if (o.cls.equals("InRA") && protoInvert == null) protoInvert = o;
                    // The first Curves node there has its own master spline and an identity channel spline.
                    if (o.cls.equals("CrRA") && protoCurves == null) protoCurves = o;
                    // bevel.dat (made by bexp2.js): first BevE has the Linear profile and its colours inline; first
                    // Strk is an Outline effect (outside) with its own colour.
                    if (o.cls.equals("BevE") && protoBevel == null) protoBevel = o;
                    if (o.cls.equals("Strk") && protoOutline == null) protoOutline = o;
                }
            }
        }
    }

    /**
     * Fireworks colour adjustments as Affinity adjustment layers inside the node, above its own children, so they
     * apply to the node alone. Entries come from SketchWriter.affinityAdjust (applied in list order).
     */
    @SuppressWarnings("unchecked")
    private void adjust(Obj n, List<Object> entries, Affine m) {
        List<Obj> made = new ArrayList<>();
        for (Object o : entries) {
            Map<String, Object> e = map(o);
            String type = e == null ? "" : String.valueOf(e.get("type"));
            Obj a;
            switch (type) {
                case "hsl": {
                    if (protoHsl == null) { a = null; break; }
                    a = (Obj) ids.copy(protoHsl);
                    Inline p = (Inline) a.get("AdjP").v;
                    p.get("HueA").v = f1((float) (num(e, "hue") / 360));
                    p.get("SatA").v = f1((float) num(e, "saturation"));
                    p.get("LumA").v = f1(0);
                    setStr(a, "Desc", "HSL (Fireworks Hue/Saturation)");
                    break;
                }
                case "levels": {
                    if (protoLevels == null) { a = null; break; }
                    a = (Obj) ids.copy(protoLevels);
                    Inline p = (Inline) a.get("AdjP").v;
                    p.get("Blac").v = f1((float) num(e, "inBlack"));
                    p.get("Whit").v = f1((float) num(e, "inWhite"));
                    p.get("Gamm").v = f1((float) num(e, "gamma"));
                    p.get("OutB").v = f1((float) num(e, "outBlack"));
                    p.get("OutW").v = f1((float) num(e, "outWhite"));
                    // Channel vectors: 0 red, 1 green, 2 blue, 3 alpha, 4 unused (measured).
                    String[] vec = {"BlkC", "WhtC", "GamC", "OBlC", "OWhC"};
                    List<Object> chs = list(e.get("channels"));
                    for (int c = 0; c < chs.size() && c < 3; c++) {
                        List<Object> v = list(chs.get(c));
                        for (int k = 0; k < 5; k++) setFloats(p, vec[k], c, ((Number) v.get(k)).floatValue());
                    }
                    setStr(a, "Desc", e.get("name") != null ? String.valueOf(e.get("name")) : "Levels (Fireworks adjustment)");
                    break;
                }
                case "recolour": {
                    if (protoRecolour == null) { a = null; break; }
                    a = (Obj) ids.copy(protoRecolour);
                    Inline p = (Inline) a.get("AdjP").v;
                    p.get("RecH").v = f1((float) num(e, "hue"));
                    p.get("RecS").v = f1((float) num(e, "saturation"));
                    p.get("RecL").v = f1(0);
                    setStr(a, "Desc", "Recolour (Fireworks colorize)");
                    break;
                }
                case "curves": {
                    if (protoCurves == null) { a = null; break; }
                    a = (Obj) ids.copy(protoCurves);
                    curves((Inline) a.get("AdjP").v, e);
                    setStr(a, "Desc", "Curves (Fireworks adjustment)");
                    break;
                }
                case "colorFill": {
                    Map<String, Object> layer = map(e.get("layer"));
                    Obj c = layer == null ? null : node(layer, m.then(local(layer)));
                    if (c != null) made.add(c);
                    continue;
                }
                case "invert":
                    a = protoInvert == null ? null : (Obj) ids.copy(protoInvert);
                    if (a != null) setStr(a, "Desc", "Invert (Fireworks adjustment)");
                    break;
                default: a = null;
            }
            if (a == null) { notes.add("Direct .af: adjustment " + type + " is not in the template"); continue; }
            newGuids(a.fields);
            // The (empty, fully on) mask bitmap covers the whole spread.
            Obj bm = (Obj) a.get("Bitm").v;
            bm.get("BmpW").v = le32(spreadW); bm.get("BmpH").v = le32(spreadH);
            a.get("BitR").v = int4(0, 0, spreadW, spreadH);
            // Inside an image, a child's transform is relative to the image: undo the image's own.
            a.fields.removeIf(f -> f.tag.equals("Xfrm"));
            if (n.cls.equals("ImgN") && n.get("Xfrm") != null)
                a.fields.add(indexOf(a.fields, "TrFV") + 1, new Field(0x28, "Xfrm", Affine.of((byte[]) n.get("Xfrm").v).inverse().bytes()));
            made.add(a);
        }
        if (made.isEmpty()) return;
        Field ch = n.get("Chld");
        if (ch == null) {
            ch = new Field(0xb1, "Chld", new ArrayList<>());
            n.fields.add(indexOf(n.fields, "avin") + 1, ch);
        }
        ((List<Object>) ch.v).addAll(made);   // bottom first = order of application
    }

    /**
     * Curves splines from the entry: "master", "red", "green", "blue" = lists of [x, y] (0..1). Affinity stores
     * each spline (Spln) as Cnt points and Vals = x..., y..., second derivatives... of a natural cubic spline.
     * Slots: Mast, C1Sp red, C2Sp green, C3Sp blue, C4Sp alpha, C5Sp; identity slots share one object.
     */
    @SuppressWarnings("unchecked")
    private void curves(Inline p, Map<String, Object> e) {
        // The prototype's C1Sp is an identity spline: keep a copy as the shared identity object.
        Obj ident = (Obj) p.get("C1Sp").v;
        String[] slots = {"Mast", "C1Sp", "C2Sp", "C3Sp", "C4Sp", "C5Sp"};
        String[] keys = {"master", "red", "green", "blue", null, null};
        boolean identDefined = false;
        for (int i = 0; i < slots.length; i++) {
            List<Object> pts = keys[i] == null ? null : list(e.get(keys[i]));
            Field f = p.get(slots[i]);
            if (pts != null && pts.size() >= 2) {
                Obj sp = (Obj) ids.copy(ident);
                int cnt = pts.size();
                double[] x = new double[cnt], y = new double[cnt];
                for (int k = 0; k < cnt; k++) { List<Object> q = list(pts.get(k)); x[k] = ((Number) q.get(0)).doubleValue(); y[k] = ((Number) q.get(1)).doubleValue(); }
                double[] m2 = naturalSecondDerivatives(x, y);
                ByteBuffer bb = ByteBuffer.allocate(cnt * 3 * 8).order(ByteOrder.LITTLE_ENDIAN);
                for (double v : x) bb.putDouble(v);
                for (double v : y) bb.putDouble(v);
                for (double v : m2) bb.putDouble(v);
                sp.get("Cnt ").v = le32(cnt);
                AfModel.Counted old = (AfModel.Counted) sp.get("Vals").v;
                sp.get("Vals").v = new AfModel.Counted(cnt * 3, bb.array(), old.name);
                f.v = sp;
            } else if (!identDefined) { f.v = ident; identDefined = true; }
            else f.v = new AfModel.Ref(ident.id);
        }
    }

    /** Second derivatives of the natural cubic spline through the points (0 at both ends). */
    static double[] naturalSecondDerivatives(double[] x, double[] y) {
        int n = x.length;
        double[] m = new double[n];
        if (n < 3) return m;
        double[] a = new double[n], b = new double[n], c = new double[n], r = new double[n];
        for (int i = 1; i < n - 1; i++) {
            double h0 = Math.max(1e-9, x[i] - x[i - 1]), h1 = Math.max(1e-9, x[i + 1] - x[i]);
            a[i] = h0; b[i] = 2 * (h0 + h1); c[i] = h1;
            r[i] = 6 * ((y[i + 1] - y[i]) / h1 - (y[i] - y[i - 1]) / h0);
        }
        for (int i = 2; i < n - 1; i++) { double w = a[i] / b[i - 1]; b[i] -= w * c[i - 1]; r[i] -= w * r[i - 1]; }
        for (int i = n - 2; i >= 1; i--) m[i] = (r[i] - (i + 1 < n - 1 ? c[i] * m[i + 1] : 0)) / b[i];
        return m;
    }

    private static void setFloats(Inline o, String tag, int i, float v) {
        AfModel.Counted c = (AfModel.Counted) o.get(tag).v;
        ByteBuffer.wrap(c.data).order(ByteOrder.LITTLE_ENDIAN).putFloat(i * 4, v);
    }

    /** A Fireworks bitmap mask (grey, white shows) as a mask raster enclosing the group; nothing shows outside it. */
    @SuppressWarnings("unchecked")
    private void mask(Obj group, Map<String, Object> mk, Affine m) {
        Object ref = mk.get("ref");   // the image's path, e.g. "images/<sha1>.png"
        if (map(ref) != null) ref = map(ref).get("_ref");
        int[] px = pixels(ref == null ? null : String.valueOf(ref));
        if (px == null || protoMask == null) { notes.add("Direct .af: a bitmap mask is missing"); return; }
        Obj r = (Obj) ids.copy(protoMask);
        newGuids(r.fields);
        r.get("Bitm").v = bitmap((Obj) r.get("Bitm").v, px, 0);
        r.get("BitR").v = int4(0, 0, px[0], px[1]);
        r.get("BitI").v = int4(0, 0, px[0], px[1]);
        r.get("Xfrm").v = m.then(Affine.translate(num(mk, "x"), num(mk, "y"))).bytes();
        setStr(r, "Desc", "Mask (Fireworks bitmap mask)");
        Field ad = group.get("AdCh");
        if (ad == null) {
            ad = new Field(0xb1, "AdCh", new ArrayList<>());
            group.fields.add(indexOf(group.fields, "Chld") + 1, ad);
        }
        ((List<Object>) ad.v).add(r);
    }

    /** w, h, then ARGB pixels (not premultiplied), or null. */
    private int[] pixels(String key) {
        if (key == null || images == null || !images.containsKey(key)) return null;
        return decoded.computeIfAbsent(key, k -> {
            try {
                java.awt.image.BufferedImage bi = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(images.get(k)));
                if (bi == null) return null;
                int w = bi.getWidth(), h = bi.getHeight();
                int[] out = new int[w * h + 2];
                out[0] = w; out[1] = h;
                bi.getRGB(0, 0, w, h, out, 2, w);
                return out;
            } catch (IOException e) { return null; }
        });
    }

    // ------------------------------------------------------------------------------------------ curves

    @SuppressWarnings("unchecked")
    private Obj curve(Map<String, Object> l, Affine m, double w, double h) {
        List<double[]> curves = new ArrayList<>();
        List<Boolean> closed = new ArrayList<>();
        if ("shapeGroup".equals(l.get("_class"))) {
            for (Object o : list(l.get("layers"))) {
                Map<String, Object> k = (Map<String, Object>) o;
                Map<String, Object> kf = map(k.get("frame"));
                addCurve(k, m.then(local(k)), num(kf, "width"), num(kf, "height"), curves, closed);
            }
        } else addCurve(l, m, w, h, curves, closed);
        if (curves.isEmpty()) return null;
        Obj c = (Obj) ids.copy(protoCurve);
        newGuids(c.fields);
        // Curve data and bounds.
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        d.write(1); d.write(0); d.write(3);
        d.writeBytes(le32(curves.size()));
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        for (int k = 0; k < curves.size(); k++) {
            double[] e = curves.get(k);   // x, y, kind triples
            int n = e.length / 3;
            d.write(0x29); d.write(closed.get(k) ? 1 : 0); d.write(0xac);
            d.writeBytes(le32(n)); d.write(18); d.write(0);
            ByteBuffer bb = ByteBuffer.allocate(n * 18).order(ByteOrder.LITTLE_ENDIAN);
            for (int j = 0; j < n; j++) {
                bb.putDouble(e[j * 3]).putDouble(e[j * 3 + 1]).putShort((short) e[j * 3 + 2]);
                if (e[j * 3 + 2] == 1) {
                    x0 = Math.min(x0, e[j * 3]); y0 = Math.min(y0, e[j * 3 + 1]); x1 = Math.max(x1, e[j * 3]); y1 = Math.max(y1, e[j * 3 + 1]);
                }
            }
            d.writeBytes(bb.array());
        }
        d.write(0);
        ((Inline) c.get("Crvs").v).get("Data").v = d.toByteArray();
        setRect(c, "CvsB", x0, y0, x1, y1);
        setStr(c, "Desc", l.get("name") == null ? "" : String.valueOf(l.get("name")));
        // Fills, strokes.
        Map<String, Object> st = map(l.get("style"));
        Affine fm = m;
        List<Object> fills = list(c.get("BFFl").v), lines = list(c.get("LILn").v), lineFills = list(c.get("LIFl").v);
        while (fills.size() > 1) fills.remove(fills.size() - 1);
        while (lines.size() > 1) lines.remove(lines.size() - 1);
        while (lineFills.size() > 1) lineFills.remove(lineFills.size() - 1);
        if (st != null) {
            for (Object o : list(st.get("fills"))) {
                Map<String, Object> fl = (Map<String, Object>) o;
                if (Boolean.FALSE.equals(fl.get("isEnabled"))) continue;
                Obj fd = fillOf(fl, fm, w, h, l);
                if (fd != null) fills.add(fd);
            }
            Map<String, Object> bo = map(st.get("borderOptions"));
            for (Object o : list(st.get("borders"))) {
                Map<String, Object> b = (Map<String, Object>) o;
                if (Boolean.FALSE.equals(b.get("isEnabled")) || !(num(b, "thickness") > 0)) continue;
                double op = opacity(b);
                Obj fd;
                if (num(b, "fillType") == 1 && b.get("gradient") != null) fd = gradient(map(b.get("gradient")), fm, w, h, op);
                else fd = fdesc(solid(map(b.get("color")), op));
                if (fd == null) continue;
                lines.add(lineDesc(b, bo, unit));
                lineFills.add(fd);
            }
        }
        drawOrder(c);
        return c;
    }

    private static final Pattern PT = Pattern.compile("\\{\\s*([-\\d.eE+]+)\\s*,\\s*([-\\d.eE+]+)\\s*\\}");
    private static double[] pt(Object s) {
        Matcher mt = PT.matcher(s == null ? "" : String.valueOf(s));
        return mt.find() ? new double[]{Double.parseDouble(mt.group(1)), Double.parseDouble(mt.group(2))} : new double[]{0, 0};
    }

    @SuppressWarnings("unchecked")
    private static void addCurve(Map<String, Object> l, Affine m, double w, double h, List<double[]> out, List<Boolean> closedOut) {
        List<Object> ps = list(l.get("points"));
        if (ps.isEmpty()) return;
        int n = ps.size();
        double[][] a = new double[n][], in = new double[n][], ou = new double[n][];
        boolean[] hi = new boolean[n], ho = new boolean[n];
        for (int k = 0; k < n; k++) {
            Map<String, Object> p = (Map<String, Object>) ps.get(k);
            double[] pa = pt(p.get("point")), pi = pt(p.get("curveTo")), po = pt(p.get("curveFrom"));
            a[k] = m.apply(pa[0] * w, pa[1] * h); in[k] = m.apply(pi[0] * w, pi[1] * h); ou[k] = m.apply(po[0] * w, po[1] * h);
            hi[k] = Boolean.TRUE.equals(p.get("hasCurveTo")); ho[k] = Boolean.TRUE.equals(p.get("hasCurveFrom"));
        }
        boolean closed = Boolean.TRUE.equals(l.get("isClosed"));
        List<Double> e = new ArrayList<>();
        add(e, a[0], 1);
        int segs = closed ? n : n - 1;
        for (int k = 0; k < segs; k++) {
            int p = k, q = (k + 1) % n;
            boolean bez = ho[p] || hi[q];
            add(e, bez ? ou[p] : a[p], 0x100);
            add(e, bez ? in[q] : a[q], 0x200);
            add(e, a[q], 1);
        }
        double[] arr = new double[e.size()];
        for (int k = 0; k < arr.length; k++) arr[k] = e.get(k);
        out.add(arr);
        closedOut.add(closed);
    }
    private static void add(List<Double> e, double[] p, int kind) { e.add(p[0]); e.add(p[1]); e.add((double) kind); }

    // ------------------------------------------------------------------------------------------ fills

    private static double opacity(Map<String, Object> f) {
        Map<String, Object> cs = map(f.get("contextSettings"));
        return cs != null && cs.get("opacity") instanceof Number ? ((Number) cs.get("opacity")).doubleValue() : 1;
    }

    private Obj fillOf(Map<String, Object> f, Affine m, double w, double h, Map<String, Object> l) {
        double op = opacity(f);
        int type = (int) num(f, "fillType");
        if (type == 1 && f.get("gradient") != null) return gradient(map(f.get("gradient")), m, w, h, op);
        if (type == 4) {
            Map<String, Object> ref = map(f.get("image"));
            int[] px = pixels(ref == null ? null : String.valueOf(ref.get("_ref")));
            if (px == null || protoBitmapFill == null) { notes.add("Direct .af: the pattern fill of " + label(l) + " is missing"); return null; }
            Obj fb = (Obj) ids.copy(protoBitmapFill);
            fb.get("Bitm").v = bitmap((Obj) fb.get("Bitm").v, px, -1);
            boolean tile = num(f, "patternFillType") == 0;
            fb.get("ExtT").v = le32(tile ? 3 : 1);   // 3 repeat, 1 nothing outside
            double sc = tile && num(f, "patternTileScale") > 0 ? num(f, "patternTileScale") : 1;
            double fw = tile ? px[0] * sc : w, fh = tile ? px[1] * sc : h;
            // A bitmap fill spans -1..1 in fill space.
            Affine t = m.then(Affine.translate(fw / 2, fh / 2)).then(Affine.scale(fw / 2, fh / 2));
            Obj fd = fdesc(fb, new Field(0x28, "FDeX", t.bytes()), new Field(0x29, "FDSc", new byte[]{1}), new Field(0x29, "FDAb", new byte[]{0}));
            if (op < 1) notes.add("Direct .af: the pattern fill opacity of " + label(l) + " is not written yet");
            return fd;
        }
        return fdesc(solid(map(f.get("color")), op));
    }

    private Obj rgba(Map<String, Object> c, double mul) {
        float r = 0, g = 0, b = 0, a = 1;
        if (c != null) {
            r = (float) num(c, "red"); g = (float) num(c, "green"); b = (float) num(c, "blue");
            a = c.get("alpha") instanceof Number ? (float) num(c, "alpha") : 1;
        }
        a = (float) Math.max(0, Math.min(1, a * mul));
        ByteBuffer bb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putFloat(r).putFloat(g).putFloat(b).putFloat(a);
        return obj("RGBA", new Field(0x44, "_col", bb.array()));
    }

    private Obj solid(Map<String, Object> c, double mul) {
        return obj("FilS", new Field(0x31, "Colr", rgba(c, mul)));
    }

    private Obj fdesc(Obj fill, Field... extra) {
        List<Field> fl = new ArrayList<>();
        fl.add(new Field(0x31, "FDeF", fill));
        fl.addAll(Arrays.asList(extra));
        return new Obj(ids.nextId(), "FDsc", fl);
    }

    @SuppressWarnings("unchecked")
    private Obj gradient(Map<String, Object> g, Affine m, double w, double h, double op) {
        List<Object> stops = new ArrayList<>(list(g.get("stops")));
        if (stops.isEmpty()) return null;
        stops.sort((p, q) -> Double.compare(num(map(p), "position"), num(map(q), "position")));
        // Fireworks pads with the end colours; make the ends explicit stops at 0 and 1.
        Map<String, Object> first = map(stops.get(0)), last = map(stops.get(stops.size() - 1));
        if (num(first, "position") > 0) { Map<String, Object> c = new LinkedHashMap<>(first); c.put("position", 0.0); stops.add(0, c); }
        if (num(last, "position") < 1) { Map<String, Object> c = new LinkedHashMap<>(last); c.put("position", 1.0); stops.add(c); }
        ByteBuffer pos = ByteBuffer.allocate(stops.size() * 16).order(ByteOrder.LITTLE_ENDIAN);
        List<Object> cols = new ArrayList<>();
        for (Object o : stops) {
            Map<String, Object> s = (Map<String, Object>) o;
            pos.putDouble(num(s, "position")).putDouble(0.5);
            cols.add(rgba(map(s.get("color")), op));
        }
        Obj grad = obj("Grad", new Field(0xa4, "Posn", new AfModel.Counted(stops.size(), pos.array(), null)), new Field(0xb1, "Cols", cols));
        double[] a = pt(g.get("from")), b = pt(g.get("to"));
        double ax = a[0] * w, ay = a[1] * h, bx = b[0] * w, by = b[1] * h;
        Map<String, Object> ga = map(g.get("_aff"));
        if (ga != null) {
            List<Object> fr = list(ga.get("from")), to = list(ga.get("to"));
            ax = ((Number) fr.get(0)).doubleValue(); ay = ((Number) fr.get(1)).doubleValue();
            bx = ((Number) to.get(0)).doubleValue(); by = ((Number) to.get(1)).doubleValue();
        }
        double len = Math.max(1e-6, Math.hypot(bx - ax, by - ay)), ang = Math.atan2(by - ay, bx - ax);
        int type; Affine xf;
        int gt = (int) num(g, "gradientType");
        if (gt == 1) {
            double minor;
            if (ga != null) minor = len * (ga.get("ratio") instanceof Number ? ((Number) ga.get("ratio")).doubleValue() : 1);
            else {
                double ux = -(by - ay) / len, uy = (bx - ax) / len;
                double rn = Math.hypot((bx - ax) / w, (by - ay) / h), k = Math.hypot(ux / w, uy / h);
                double el = g.get("elipseLength") instanceof Number ? num(g, "elipseLength") : 1;
                minor = k > 0 ? el * rn / k : len;
            }
            type = Math.abs(minor - len) < 1e-3 ? 2 : 1;
            xf = Affine.translate(ax, ay).then(Affine.rotate(ang)).then(Affine.scale(len, type == 2 ? len : minor));
        } else if (gt == 2) {
            type = 3;
            xf = Affine.translate(w / 2, h / 2).then(Affine.scale(Math.max(w, h) / 2, Math.max(w, h) / 2));
        } else {
            type = 0;
            xf = Affine.translate(ax, ay).then(Affine.rotate(ang)).then(Affine.scale(len, len));
        }
        Affine t = m.then(xf);
        Obj fill = obj("FilG", new Field(0x2a, "Type", le32(type)), new Field(0x31, "Grad", grad));
        return fdesc(fill, new Field(0x28, "FDeX", t.bytes()), new Field(0x29, "FDSc", new byte[]{1}), new Field(0x29, "FDAb", new byte[]{0}));
    }

    @SuppressWarnings("unchecked")
    private Obj lineDesc(Map<String, Object> b, Map<String, Object> bo) {
        return lineDesc(b, bo, 1);
    }

    @SuppressWarnings("unchecked")
    private Obj lineDesc(Map<String, Object> b, Map<String, Object> bo, double k) {
        double wt = num(b, "thickness") * k;
        int cap = 0, join = 1;
        List<Object> dash = List.of();
        if (bo != null) {
            int lc = (int) num(bo, "lineCapStyle"), lj = (int) num(bo, "lineJoinStyle");
            cap = lc == 1 ? 2 : lc == 2 ? 1 : 0;
            join = lj == 1 ? 2 : lj == 2 ? 3 : 1;
            dash = list(bo.get("dashPattern"));
        }
        int type = dash.isEmpty() ? 1 : 2;
        ByteBuffer data = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putDouble(10).put((byte) cap).put((byte) join).put((byte) type).put((byte) 0);
        double[] pat = dash.isEmpty() ? new double[]{1, 1} : new double[dash.size()];
        for (int i = 0; i < dash.size(); i++) pat[i] = ((Number) dash.get(i)).doubleValue() * k / wt;
        ByteBuffer pb = ByteBuffer.allocate(pat.length * 8).order(ByteOrder.LITTLE_ENDIAN);
        for (double p : pat) pb.putDouble(p);
        Obj sty = obj("LSty", new Field(0x2c, "Data", data.array()), new Field(0x0a, "Wght", d1(wt)), new Field(0x31, "Brus", null),
            new Field(0x8a, "Patn", new AfModel.Counted(pat.length, pb.array(), null)));
        int pos = (int) num(b, "position");
        int align = pos == 1 ? 1 : pos == 2 ? 2 : 0;
        return obj("LDsc", new Field(0x31, "LDeL", sty), new Field(0x29, "LDBe", new byte[]{0}), new Field(0x29, "LDSc", new byte[]{0}),
            new Field(0x32, "LDeP", null), new Field(0x07, "LDSa", le32(align)), new Field(0x29, "LIAh", new byte[]{1}));
    }

    /** Draw order: a leading 0, then 0 per fill and 1 per stroke (each list includes the empty first entry). */
    @SuppressWarnings("unchecked")
    private static void drawOrder(Obj n) {
        Field f = n.get("DrwO");
        if (f == null) return;
        int nf = n.get("BFFl") == null ? 0 : list(n.get("BFFl").v).size();
        int nl = n.get("LILn") == null ? 0 : list(n.get("LILn").v).size();
        ByteBuffer b = ByteBuffer.allocate((nf + nl + 1) * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 0);
        for (int k = 0; k < nf; k++) b.putShort((short) 0);
        for (int k = 0; k < nl; k++) b.putShort((short) 1);
        f.v = new AfModel.Counted(nf + nl, b.array(), null);
    }

    // ------------------------------------------------------------------------------------------ effects, opacity, blend

    @SuppressWarnings("unchecked")
    private void finish(Obj n, Map<String, Object> l) {
        Map<String, Object> st = map(l.get("style"));
        Map<String, Object> cs = st == null ? null : map(st.get("contextSettings"));
        Map<String, Object> aff = map(l.get("_aff"));
        double op = cs != null && cs.get("opacity") instanceof Number ? num(cs, "opacity") : 1;
        for (Object o : list(l.get("_opacity"))) op *= ((Number) o).doubleValue();
        n.get("Opac").v = f1((float) op);
        String bm = aff != null && aff.get("blend") != null ? String.valueOf(aff.get("blend"))
            : SKETCH_BLEND[Math.min(SKETCH_BLEND.length - 1, Math.max(0, (int) (cs == null ? 0 : num(cs, "blendMode"))))];
        Integer code = BLEND.get(bm);
        if (code == null) { notes.add("Direct .af: blend mode " + bm + " of " + label(l) + " drawn as Normal"); code = 0; }
        n.fields.removeIf(f -> f.tag.equals("Blnd") || f.tag.equals("PasT"));
        if (code != 0) {
            int at = indexOf(n.fields, "SrPB") + 1;
            n.fields.add(at, new Field(0x2a, "Blnd", le32(code)));
            n.fields.add(at + 1, new Field(0x29, "PasT", new byte[]{0}));
        }
        n.get("Visi").v = new byte[]{(byte) (Boolean.FALSE.equals(l.get("isVisible")) ? 0 : 1)};
        List<Object> fx = list(n.get("FiEf").v);
        fx.clear();
        if (st != null) {
            for (Object o : list(st.get("shadows"))) {
                Map<String, Object> sh = (Map<String, Object>) o;
                if (Boolean.getBoolean("fw.af.trace")) System.err.println("shadow unit " + unit + " " + label(l) + " " + sh.get("blurRadius") + " " + sh.get("offsetY"));
                if (!Boolean.FALSE.equals(sh.get("isEnabled"))) fx.add(shadow("Shad", sh));
            }
            for (Object o : list(st.get("innerShadows"))) {
                Map<String, Object> sh = (Map<String, Object>) o;
                if (!Boolean.FALSE.equals(sh.get("isEnabled"))) fx.add(shadow("InnS", sh));
            }
            for (Object o : list(st.get("_affBevels"))) {
                Map<String, Object> bv = (Map<String, Object>) o;
                if (protoBevel == null) continue;
                if (bv.get("frame") != null && protoOutline != null) fx.add(outline(map(bv.get("frame")), num(bv, "radius") * unit));
                fx.add(bevel(bv));
            }
            Map<String, Object> blur = map(st.get("blur"));
            if (blur != null && Boolean.TRUE.equals(blur.get("isEnabled")) && num(blur, "radius") > 0)
                fx.add(obj("Gaus", new Field(0x29, "Enab", new byte[]{1}), new Field(0x2a, "BlnM", le32(0)), new Field(0x0a, "Opac", d1(1)),
                    new Field(0x29, "SclO", new byte[]{0}), new Field(0x0a, "Radi", d1(num(blur, "radius") * unit)), new Field(0x29, "PrAl", new byte[]{0})));
        }
    }

    /**
     * Affinity shadow radius and "Comp" (1 - intensity) for a Fireworks shadow or glow: blur B (Gaussian sigma B/2, as in
     * the SVG output) after growing the shape by W (glow width / spread). Measured in Affinity (fx1/fx2 test files): a
     * shadow of radius R is a Gaussian of sigma 0.69 R^0.75 (R 5, 10, 20 give 2.3, 3.9, 6.5), and intensity divides
     * the alpha (alpha / Comp, clipped). Affinity shadows have no spread, so a glow is fitted with a sharper radius and
     * a raised intensity over the edge profile.
     */
    static double[] affinityShadow(double blur, double spread) {
        double sigma = Math.max(0.3, blur / 2);
        if (spread <= 0.01) return new double[]{radiusFor(sigma), 1};
        double best = Double.MAX_VALUE, bs = sigma, bc = 1, end = spread + 3 * sigma + 2;
        for (double s = 0.3; s <= sigma * 2 + spread; s += 0.1)
            for (double c = 0.05; c <= 1.0001; c += 0.01) {
                double e = 0;
                for (double d = 0; d <= end; d += 0.5) {
                    double want = 0.5 * erfc((d - spread) / (sigma * Math.sqrt(2)));
                    double got = Math.min(1, 0.5 * erfc(d / (s * Math.sqrt(2))) / c);
                    e += (want - got) * (want - got);
                }
                if (e < best) { best = e; bs = s; bc = c; }
            }
        return new double[]{radiusFor(bs), bc};
    }
    private static double radiusFor(double sigma) { return Math.pow(sigma / 0.69, 4.0 / 3); }
    /** Complementary error function (Numerical Recipes erfcc, error below 1.2e-7). */
    static double erfc(double x) {
        double z = Math.abs(x), t = 1 / (1 + 0.5 * z);
        double r = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 + t * (-0.18628806
            + t * (0.27886807 + t * (-1.13520398 + t * (1.48851973 + t * (-0.82215223 + t * 0.17087277)))))))));
        return x >= 0 ? r : 2 - r;
    }

    // Bevel/Emboss calibration against CS6 bevels (bevels.png): see bevel().
    static final double BEV_DEPTH = Double.parseDouble(System.getProperty("fw.af.bevDepth", "1"));
    static final double BEV_ELEV = Double.parseDouble(System.getProperty("fw.af.bevElev", "45"));
    static final double BEV_HI = Double.parseDouble(System.getProperty("fw.af.bevHi", "1"));
    static final double BEV_SH = Double.parseDouble(System.getProperty("fw.af.bevSh", "0.8"));
    static final double BEV_SOFT = Double.parseDouble(System.getProperty("fw.af.bevSoft", "0"));

    /**
     * A Fireworks bevel or emboss ("_affBevels" entry from SketchWriter) as Affinity's Bevel/Emboss effect, copied
     * from the bevel.dat prototype (BevE fields as Affinity saves them: highlight Opac/BlnM/HiCl, shadow
     * ShOp/ShBM/ShCl, Beve 0 inner, 1 outer, 2 emboss, 3 pillow; Azim/Elev in radians; Prof a Spln). The Linear
     * profile gives Fireworks' hard chisel (Affinity's default profile is a soft rounded edge, used for Fireworks'
     * other slope shapes). Depth barely matters with a linear profile.
     */
    private Obj bevel(Map<String, Object> b) {
        String type = String.valueOf(b.get("type"));
        int bt = type.equals("outer") ? 1 : type.equals("emboss") ? 2 : 0;
        double contrast = num(b, "contrast"), radius = num(b, "radius") * unit;
        double soften = num(b, "soften") * unit + BEV_SOFT;
        Obj e = (Obj) ids.copy(protoBevel);
        e.get("BlnM").v = le32(BLEND.get("Screen"));
        e.get("Opac").v = d1(Math.min(1, contrast * BEV_HI));
        // Flat slope: the prototype's Linear profile. Fireworks' other slopes (smooth, sloped, frames, ring,
        // ruffle) are closer with Affinity's default rounded profile at depth 3 (measured on bevels.png).
        boolean flat = num(b, "slope") == 0;
        if (!flat) e.get("Prof").v = null;
        e.get("Dept").v = d1(flat ? BEV_DEPTH : 3);
        e.get("Radi").v = d1(Math.max(0.5, radius));
        e.get("Sftn").v = d1(Math.max(0, soften));
        e.get("Beve").v = le32(bt);
        e.get("Azim").v = d1(Math.toRadians(num(b, "lightAngle")));
        e.get("Elev").v = d1(Math.toRadians(BEV_ELEV));
        e.get("Invt").v = new byte[]{(byte) (Boolean.TRUE.equals(b.get("invert")) ? 1 : 0)};
        e.get("ShBM").v = le32(BLEND.get("Multiply"));
        e.get("ShOp").v = d1(Math.min(1, contrast * BEV_SH));
        return e;
    }

    /** Outline layer effect outside the shape (Fireworks' outer bevel band colour), copied from bevel.dat. */
    private Obj outline(Map<String, Object> colour, double radius) {
        Obj e = (Obj) ids.copy(protoOutline);
        double a = colour.get("alpha") instanceof Number ? num(colour, "alpha") : 1;
        Map<String, Object> opaque = new LinkedHashMap<>(colour);
        opaque.put("alpha", 1.0);
        e.get("Opac").v = d1(a);
        e.get("Radi").v = d1(Math.max(0.5, radius));
        e.get("Colr").v = rgba(opaque, 1);
        // The prototype's unused gradient fill refers to colours defined elsewhere in bevel.dat: give it its own.
        AfModel.walk(e.fields, o -> {
            if (o.cls.equals("Grad") && o.get("Cols") != null) {
                List<Object> cols = list(o.get("Cols").v);
                for (int i = 0; i < cols.size(); i++) if (cols.get(i) instanceof AfModel.Ref) cols.set(i, rgba(opaque, 1));
            }
        });
        return e;
    }

    static final double SH_RAD = Double.parseDouble(System.getProperty("fw.af.shRad", "1"));
    static final double SH_COMP = Double.parseDouble(System.getProperty("fw.af.shComp", "1"));

    private Obj shadow(String cls, Map<String, Object> sh) {
        Map<String, Object> c = map(sh.get("color"));
        double alpha = c != null && c.get("alpha") instanceof Number ? num(c, "alpha") : 1;
        Map<String, Object> opaque = c == null ? null : new LinkedHashMap<>(c);
        if (opaque != null) opaque.put("alpha", 1.0);
        double ox = num(sh, "offsetX") * unit, oy = num(sh, "offsetY") * unit;
        double[] rc = affinityShadow(num(sh, "blurRadius") * unit, num(sh, "spread") * unit);
        List<Field> f = new ArrayList<>(List.of(new Field(0x29, "Enab", new byte[]{1}), new Field(0x2a, "BlnM", le32(2)),
            new Field(0x0a, "Opac", d1(alpha)), new Field(0x29, "SclO", new byte[]{0}), new Field(0x0a, "Radi", d1(rc[0] * SH_RAD)),
            new Field(0x0a, "Offs", d1(Math.hypot(ox, oy))), new Field(0x0a, "Angl", d1(Math.atan2(oy, ox))), new Field(0x0a, "Comp", d1(rc[1] * SH_COMP))));
        if (cls.equals("Shad")) f.add(new Field(0x29, "Knck", new byte[]{1}));
        f.add(new Field(0x31, "Colr", rgba(opaque, 1)));
        return new Obj(ids.nextId(), cls, f);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private Obj obj(String cls, Field... f) {
        if (!doc.classes.containsKey(cls)) throw new IllegalStateException("template has no class " + cls);
        return new Obj(ids.nextId(), cls, new ArrayList<>(Arrays.asList(f)));
    }

    @SuppressWarnings("unchecked")
    private static List<Object> children(Obj n) { return (List<Object>) n.get("Chld").v; }

    private static void newGuids(List<Field> fl) {
        for (Field f : fl) if (f.tag.equals("GooP")) f.v = guid();
        AfModel.walk(fl, o -> { for (Field f : o.fields) if (f.tag.equals("GooP")) f.v = guid(); });
    }
    private static byte[] guid() {
        UUID u = UUID.randomUUID();
        return ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array();
    }

    private static int indexOf(List<Field> fl, String tag) {
        for (int i = 0; i < fl.size(); i++) if (fl.get(i).tag.equals(tag)) return i;
        return fl.size() - 1;
    }
    private static void setStr(Obj o, String tag, String s) { o.get(tag).v = s.getBytes(StandardCharsets.UTF_8); }
    private static void setRect(Obj o, String tag, double a, double b, double c, double d) {
        o.get(tag).v = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putDouble(a).putDouble(b).putDouble(c).putDouble(d).array();
    }
    private static int i32(Field f) { return ByteBuffer.wrap((byte[]) f.v).order(ByteOrder.LITTLE_ENDIAN).getInt(); }
    static byte[] le32(int v) { return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array(); }
    private static byte[] int4(int a, int b, int c, int d) { return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(a).putInt(b).putInt(c).putInt(d).array(); }
    private static byte[] d1(double v) { return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v).array(); }
    private static byte[] d2(double a, double b) { return ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putDouble(a).putDouble(b).array(); }
    private static byte[] f1(float v) { return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(v).array(); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) { return o instanceof Map ? (Map<String, Object>) o : null; }
    @SuppressWarnings("unchecked")
    private static List<Object> list(Object o) { return o instanceof List ? (List<Object>) o : new ArrayList<>(); }
    private static double num(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Number ? ((Number) v).doubleValue() : 0;
    }

    /** 2D affine transform x' = a x + b y + c, y' = d x + e y + f (Affinity stores a, b, c, d, e, f). */
    static final class Affine {
        final double a, b, c, d, e, f;
        Affine(double a, double b, double c, double d, double e, double f) { this.a = a; this.b = b; this.c = c; this.d = d; this.e = e; this.f = f; }
        static Affine translate(double x, double y) { return new Affine(1, 0, x, 0, 1, y); }
        static Affine scale(double x, double y) { return new Affine(x, 0, 0, 0, y, 0); }
        static Affine of(byte[] b) {
            ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            return new Affine(bb.getDouble(), bb.getDouble(), bb.getDouble(), bb.getDouble(), bb.getDouble(), bb.getDouble());
        }
        Affine inverse() {
            double det = a * e - b * d;
            return new Affine(e / det, -b / det, (b * f - e * c) / det, -d / det, a / det, (d * c - a * f) / det);
        }
        static Affine rotate(double r) { double cs = Math.cos(r), sn = Math.sin(r); return new Affine(cs, -sn, 0, sn, cs, 0); }
        /** this * o: apply o first, then this. */
        Affine then(Affine o) {
            return new Affine(a * o.a + b * o.d, a * o.b + b * o.e, a * o.c + b * o.f + c,
                d * o.a + e * o.d, d * o.b + e * o.e, d * o.c + e * o.f + f);
        }
        double[] apply(double x, double y) { return new double[]{a * x + b * y + c, d * x + e * y + f}; }
        byte[] bytes() {
            return ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putDouble(a).putDouble(b).putDouble(c).putDouble(d).putDouble(e).putDouble(f).array();
        }
    }
}
