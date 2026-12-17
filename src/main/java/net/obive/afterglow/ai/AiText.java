package net.obive.afterglow.ai;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Illustrator's editable text (the text engine document Illustrator CS2 and later keep next to the art), as
 * CS6 writes it: a dictionary with numbered keys, ASCII85-encoded in the setup ("%AI11_BeginTextDocument"),
 * holding the fonts, styles, one frame per text object and one story per text object. The art stream refers
 * to a story by index ("/AI11Text : ... N /StoryIndex ,").
 *
 * <p>Point text, and area text for Fireworks' fixed-width boxes; no composed glyph layout: Illustrator lays the
 * text out itself on opening.
 */
final class AiText {
    /** One run of characters with the same font, size, colour and tracking. */
    static final class Run {
        final int length; final int font; final double size; final double[] argb; final int tracking;
        /** Horizontal scale (1: none). */
        double hscale = 1;
        /** Baseline shift in points (up). */
        double bls;
        /** Leading in points for this run (0: the story's). */
        double leading;
        /** Character stroke: colour (a r g b) or null, width, and whether it is painted before (under) the fill. */
        double[] strokeArgb; double strokeWidth; boolean strokeUnder;
        Run(int length, int font, double size, double[] argb, int tracking) {
            this.length = length; this.font = font; this.size = size; this.argb = argb; this.tracking = tracking;
        }
        /** The same attributes over another length. */
        Run copy(int length) {
            Run c = new Run(length, font, size, argb, tracking);
            c.hscale = hscale; c.bls = bls; c.leading = leading;
            c.strokeArgb = strokeArgb; c.strokeWidth = strokeWidth; c.strokeUnder = strokeUnder;
            return c;
        }
    }

    private static final class Story {
        String text; int justification; double leading; List<Run> runs; double[] matrix;
        /** Area text: the box's corners on the canvas relative to the ruler origin (left, top, right, bottom), else null. */
        double[] box;
        /** Per paragraph: first-line indent, space before, space after (points), or null. */
        List<double[]> paras;
        /** Vertical type (frame orientation 2). */
        boolean vertical;
        /** Type on a path: the path's cubic segments (start, control, control, end; absolute canvas), closed, start/end. */
        double[] path; boolean closed; double start, end;
        /** Type on a path effect: 0 rainbow, 1 skew, 2 3D ribbon, 3 stair step, 4 gravity (frame key 11/1). */
        int pathEffect;
    }

    private final List<String> fonts = new ArrayList<>();
    private final List<Story> stories = new ArrayList<>();

    boolean isEmpty() { return stories.isEmpty(); }

    int font(String psName) {
        int i = fonts.indexOf(psName);
        if (i >= 0) return i;
        fonts.add(psName);
        return fonts.size() - 1;
    }

    /**
     * Adds a story and returns its index. text: paragraphs separated by "\r" (a final "\r" is added);
     * justification 0 left, 1 right, 2 centre, 3 justified with the last line left, 6 justify all lines; leading in points (0: automatic); matrix: the frame's
     * a b c d tx ty on the canvas (y down) relative to the ruler origin, its origin at the first baseline.
     */
    int story(String text, int justification, double leading, List<Run> runs, double[] matrix) {
        Story s = new Story();
        s.text = text.endsWith("\r") ? text : text + "\r";
        s.justification = justification; s.leading = leading; s.runs = runs; s.matrix = matrix;
        stories.add(s);
        return stories.size() - 1;
    }

    /**
     * Adds area text (Illustrator wraps it in the box): box = left, top, right, bottom on the canvas (y down)
     * relative to the ruler origin, unrotated. CS6 places the first baseline at the box top plus the height
     * of a "d" (its default "Ascent" first baseline).
     */
    int areaStory(String text, int justification, double leading, List<Run> runs, double[] box) {
        int i = story(text, justification, leading, runs, new double[]{1, 0, 0, 1, 0, 0});
        stories.get(i).box = box;
        return i;
    }

    /** Adds type on a path: pts = 8 numbers per cubic segment in absolute canvas coordinates (y down). */
    int pathStory(String text, int justification, List<Run> runs, double[] pts, boolean closed, double start, double end) {
        int i = story(text, justification, 0, runs, new double[]{1, 0, 0, 1, 0, 0});
        Story s = stories.get(i);
        s.path = pts; s.closed = closed; s.start = start; s.end = end;
        return i;
    }

    /** Sets a path story's effect (see Story.pathEffect). */
    void pathEffect(int story, int effect) { stories.get(story).pathEffect = effect; }

    /** Makes a story vertical type (upright characters, columns from right to left). */
    void vertical(int story) { stories.get(story).vertical = true; }

    /** Sets the paragraphs' first-line indent, space before and space after (one entry per paragraph). */
    void paragraphs(int story, List<double[]> paras) { stories.get(story).paras = paras; }

    /** The setup block, with the ruler origin the frames are relative to. */
    String setup(double originX, double originY, String eol) {
        byte[] doc = document(originX, originY);
        String raw = System.getProperty("fw.ai.textdoc");   // research: a decoded text document to write instead
        if (raw != null) {
            try { doc = Files.readAllBytes(Paths.get(raw)); } catch (java.io.IOException e) { throw new IllegalStateException(e); }
        }
        String a85 = ascii85(doc);
        StringBuilder b = new StringBuilder();
        b.append("%AI11_BeginTextDocument").append(eol);
        for (String key : new String[]{"/AI11TextDocument", "/AI11UndoFreeTextDocument"}) {
            b.append(key).append(" : /ASCII85Decode ,").append(eol);
            for (int i = 0; i < a85.length(); i += 100) b.append('%').append(a85, i, Math.min(a85.length(), i + 100)).append(eol);
            // CS6 writes the ruler origin for the main document only.
            if (key.equals("/AI11TextDocument")) b.append(AiNative.n(originX)).append(' ').append(AiNative.n(originY)).append(" /RulerOrigin ,").append(eol);
            b.append(';').append(eol);
        }
        b.append("%AI11_EndTextDocument").append(eol);
        return b.toString();
    }

    /**
     * A real number the way CS6's text engine writes one: always with a decimal point ("12.0"), no leading
     * zero (".5", "-.25"). The engine is typed: an integer where it expects a real makes CS6 reject the file.
     */
    static String real(double v) {
        if (Math.abs(v) < 5e-6) return "0.0";
        String t = new java.math.BigDecimal(v).setScale(5, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        if (!t.contains(".")) t += ".0";
        if (t.startsWith("0.")) t = t.substring(1);
        else if (t.startsWith("-0.")) t = "-" + t.substring(2);
        return t;
    }

    // ------------------------------------------------------------------------------------------ document

    /** Double open/close and single open/close quote marks per language index, in the order CS6 writes them. */
    private static final int[][] QUOTES = {
            {0, 0x201c, 0x201d, 0x2018, 0x2019},
            {1, 0x201d, 0x201d, 0x2019, 0x2019},
            {2, 0xab, 0xbb, 0x2018, 0x2019},
            {3, 0xab, 0xbb, 0x2018, 0x2019},
            {4, 0x201e, 0x201c, 0x201a, 0x2018},
            {5, 0x201e, 0x201c, 0x201a, 0x2018},
            {6, 0xab, 0xbb, 0x2039, 0x203a},
            {7, 0x201c, 0x201d, 0x2018, 0x2019},
            {8, 0xab, 0xbb, 0x2018, 0x2019},
            {9, 0xab, 0xbb, 0x2018, 0x2019},
            {12, 0x201c, 0x201d, 0x2018, 0x2019},
            {13, 0x201d, 0x201d, 0x2019, 0x2019},
            {14, 0x201c, 0x201d, 0x2018, 0x2019},
            {15, 0x201c, 0x201d, 0x2018, 0x2019},
            {16, 0x201d, 0x201d, 0x2019, 0x2019},
            {18, 0xab, 0xbb, 0x2018, 0x2019},
            {22, 0x201e, 0x201c, 0x201a, 0x2018},
            {23, 0x201e, 0x201d, 0x2018, 0x2019},
            {25, 0xab, 0xbb, 0x2039, 0x203a},
            {28, 0x201e, 0x201d, 0x2019, 0x2019},
            {29, 0x301d, 0x301e},
            {30, 0x300c, 0x300d},
            {10, 0x201c, 0x201d, 0x2018, 0x2019},
            {11, 0x201c, 0x201d, 0x2018, 0x2019},
            {17, 0x201c, 0x201d, 0x2018, 0x2019},
            {19, 0xab, 0xbb, 0x2018, 0x2019},
            {20, 0x201e, 0x201c, 0x201a, 0x2018},
            {21, 0x201e, 0x201c, 0x201a, 0x2018},
            {24, 0x201e, 0x201d, 0x201a, 0x2019},
            {26, 0x201c, 0x201d, 0x2018, 0x2019},
            {27, 0x201c, 0x201d, 0x2018, 0x2019},
            {31, 0x201e, 0x201c, 0x2018, 0x2019},
            {32, 0x201c, 0x201d, 0x2018, 0x2019},
            {33, 0x201e, 0x201c, 0x201a, 0x2018},
            {34, 0xab, 0xbb, 0x2018, 0x2019},
            {35, 0x201c, 0x201d, 0x2018, 0x2019},
            {36, 0x201e, 0x201c, 0x201a, 0x2018},
            {37, 0xab, 0xbb, 0x2018, 0x2019},
            {38, 0x201e, 0x201c, 0x201a, 0x2018},
            {39, 0xab, 0xbb, 0x3c, 0x3e},
            {40, 0x201e, 0x201c, 0x201a, 0x2018},
            {41, 0xab, 0xbb, 0x3c, 0x3e},
            {42, 0x201e, 0x201c, 0x201a, 0x2018},
            {43, 0x201c, 0x201d, 0x2018, 0x2019},
            {44, 0xab, 0xbb, 0x2039, 0x203a},
            {45, 0x201c, 0x201d, 0x2018, 0x2019},
            {46},
            {47},
            {48}};

    private byte[] document(double ox, double oy) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        W w = new W(o);
        String full = System.getProperty("fw.ai.textres");   // research: CS6's own default resources
        byte[] res = null, docSettings = null;
        if (full != null) {
            try {
                res = Files.readAllBytes(Paths.get(full, "full-res.bin"));
                docSettings = Files.readAllBytes(Paths.get(full, "full-doc.bin"));
            } catch (java.io.IOException e) { res = null; docSettings = null; }
        }
        List<String> fl = new ArrayList<>(fonts);
        if (fl.isEmpty()) fl.add("MyriadPro-Regular");
        fl.add("AdobeInvisFont");
        w.raw(" /98 << /0 7 >> /0 << /1 << /0 [");
        for (String f : fl) { w.raw(" << /0 << /99 /CoolTypeFont /0 << /0 "); w.str(f); w.raw(" /2 0 >> >> >>"); }
        w.raw(" ] >>");
        if (res != null) w.bytes(res);
        else w.raw(" /2 << /0 [ ] /1 [ ] >> /3 << /0 [ ] /1 [ ] >> /4 << /0 [ ] /1 [ ] >>");
        w.raw(" /5 << /0 [ << /0 << /0 "); w.str("[Normal Character Style]"); w.raw(" /6 " + CHAR_DEFAULTS + " >> >> ] /1 [ << /0 0 >> ] >>");
        w.raw(" /6 << /0 [ << /0 << /0 "); w.str("[Normal Paragraph Style]"); w.raw(" /5 " + PARA_DEFAULTS + " >> >> ] /1 [ << /0 0 >> ] >>");
        w.raw(" /8 << /0 [");
        for (Story s : stories) {
            if (s.path != null) {
                // Type on a path as CS6 writes it: the path, type 2, the start and end (segment parameters), and
                // 11 << /4 15 (open) or 13 (closed) ... >>.
                w.raw(" << /0 << /1 << /0 [");
                for (double v : s.path) w.raw(" " + real(v));
                w.raw(" ] >> /2 << /0 2 /6 [ " + real(s.start) + " " + real(s.end) + " ] /11 << " + (s.pathEffect != 0 ? "/1 " + s.pathEffect + " " : "")
                    + "/4 " + (s.closed ? 13 : 15) + " /6 false /7 false >> >> >> >>");
                continue;
            }
            if (s.box != null) {
                // Area text as CS6 writes it: the box as a closed path of 4 curve segments (start, control,
                // control, end; from the bottom left up and clockwise), absolute canvas coordinates, type 1,
                // 18 pt column and row gutters.
                double l = ox + s.box[0], t = oy + s.box[1], r = ox + s.box[2], b = oy + s.box[3];
                double[][] pts = {{l, b}, {l, t}, {r, t}, {r, b}, {l, b}};
                w.raw(" << /0 << /1 << /0 [");
                for (int k = 0; k < 4; k++) for (double[] q : new double[][]{pts[k], pts[k], pts[k + 1], pts[k + 1]})
                    w.raw(" " + real(q[0]) + " " + real(q[1]));
                w.raw(" ] >> /2 << /0 1" + (s.vertical ? " /1 2" : "") + " /7 18.0 /8 18.0 >> >> >>");
                continue;
            }
            w.raw(" << /0 << /0 [ " + real(ox) + " " + real(oy) + " ] /2 <<" + (s.vertical ? " /1 2" : "") + " /2 [");
            // CS6 applies the frame matrix's linear part to the ruler origin as well (found from scaled and
            // rotated frames landing thousands of points away), so the translation compensates for that.
            double[] m = s.matrix.clone();
            m[4] += ox - (m[0] * ox + m[2] * oy);
            m[5] += oy - (m[1] * ox + m[3] * oy);
            for (double v : m) w.raw(" " + real(v));
            w.raw(" ] >> >> >>");
        }
        w.raw(" ] >> >> /1 << ");
        if (docSettings != null) w.bytes(docSettings);
        else {
            // /0: how special characters compose (space, return, tab, paragraph separator, end of text,
            // ideographic space, soft hyphen), /9: the quote marks per language. Point and area text open
            // without them, but type on a path does not: CS6 says "not enough memory" (rounds 27-29).
            w.raw("/0 << /0 << /0 1 /1 [");
            int[][] special = {{0x20, 1}, {0x0d, 6}, {0x09, 0}, {0x2029, 5}, {0x03, 5}, {0x3000, 1}, {0xad, 3}};
            for (int[] c : special) { w.raw(" << /0 "); w.str(String.valueOf((char) c[0])); w.raw(" /1 "); w.str(String.valueOf(c[1])); w.raw(" >>"); }
            w.raw(" ] >> /1 0 /2 0 /3 .583 /4 .333 /5 .583 /6 .333 /7 .7 /8 true /9 [");
            for (int[] q : QUOTES) {
                w.raw(" << /0 " + q[0]);
                for (int k = 1; k < q.length; k++) { w.raw(" /" + k + " "); w.str(String.valueOf((char) q[k])); }
                w.raw(" >>");
            }
            w.raw(" ] /11 6 /15 << /0 ");
            w.str("Hunspell");
            w.raw(" >> /16 false >>");
        }
        w.raw(" /1 [");
        for (int i = 0; i < stories.size(); i++) {
            Story s = stories.get(i);
            int len = s.text.length();
            w.raw(" << /0 << /0 "); w.str(s.text);
            // One paragraph run per paragraph (each ending in "\r"): one run over several paragraphs makes
            // CS6 lay them out as a single line.
            w.raw(" /5 << /0 [");
            int pi = 0;
            for (int from = 0; from < len; pi++) {
                int end = s.text.indexOf('\r', from);
                end = end < 0 ? len : end + 1;
                w.raw(" << /0 << /0 << /0 "); w.str("");
                double[] pj = s.paras != null && pi < s.paras.size() ? s.paras.get(pi) : null;
                // A paragraph's own justification (4th entry, when given) over the story's.
                int jst = pj != null && pj.length > 3 && pj[3] >= 0 ? (int) pj[3] : s.justification;
                w.raw(" /5 << /0 " + jst + " /9 false");   // 9: hyphenation (Fireworks never hyphenates)
                // Fireworks spreads the letters of justified lines as well as the spaces. Word spacing 100-133% with
                // letter spacing up to 50% matched it best in CS6 (round 37, ad.ai 22.1 -> 20.0); letter spacing up to
                // 500% closed up the word spaces (rounds 34-35). Keys 17 and 18: minimum, desired, maximum.
                String js = System.getProperty("fw.ai.justify", "1 1 1.33 0 0 .5");   // "w0 w1 w2 l0 l1 l2"
                if (!js.isEmpty() && jst >= 3) {
                    String[] v = js.trim().split("[ ,]+");
                    w.raw(" /17 [ " + real(Double.parseDouble(v[0])) + " " + real(Double.parseDouble(v[1])) + " " + real(Double.parseDouble(v[2]))
                        + " ] /18 [ " + real(Double.parseDouble(v[3])) + " " + real(Double.parseDouble(v[4])) + " " + real(Double.parseDouble(v[5])) + " ]");
                }
                double[] pa = s.paras != null && pi < s.paras.size() ? s.paras.get(pi) : null;
                // Paragraph attributes 1 first-line indent, 4 space before, 5 space after (reals).
                if (pa != null && pa[0] != 0) w.raw(" /1 " + real(pa[0]));
                if (pa != null && pa[1] != 0) w.raw(" /4 " + real(pa[1]));
                if (pa != null && pa[2] != 0) w.raw(" /5 " + real(pa[2]));
                w.raw(" >> /6 0 >> >> /1 " + (end - from) + " >>");
                from = end;
            }
            w.raw(" ] >>");
            w.raw(" /6 << /0 [");
            int done = 0;
            for (int k = 0; k < s.runs.size(); k++) {
                Run r = s.runs.get(k);
                int rl = k == s.runs.size() - 1 ? len - done : r.length;   // the last run takes the final "\r"
                if (rl <= 0) continue;
                done += rl;
                w.raw(" << /0 << /0 << /0 "); w.str("");
                w.raw(" /5 0 /6 << /0 " + r.font + " /1 " + real(r.size));
                double lead = r.leading > 0 ? r.leading : s.leading;
                if (lead > 0) w.raw(" /4 false /5 " + real(lead));
                if (Math.abs(r.hscale - 1) > 1e-6) w.raw(" /6 " + real(r.hscale));
                if (r.tracking != 0) w.raw(" /8 " + r.tracking);
                if (r.bls != 0) w.raw(" /9 " + real(r.bls));            // baseline shift
                if (r.strokeArgb != null && r.strokeWidth > 0) {
                    // 54 stroke paint, 57 stroke on, 58 fill first (false: stroke under the fill), 62 round join, 63 width
                    w.raw(" /54 << /99 /SimplePaint /0 << /0 1 /1 [ " + real(r.strokeArgb[0]) + " " + real(r.strokeArgb[1]) + " "
                        + real(r.strokeArgb[2]) + " " + real(r.strokeArgb[3]) + " ] >> >> /57 true");
                    if (r.strokeUnder) w.raw(" /58 false");
                    w.raw(" /62 1 /63 " + real(r.strokeWidth));
                }
                w.raw(" /53 << /99 /SimplePaint /0 << /0 1 /1 [ " + real(r.argb[0]) + " " + real(r.argb[1]) + " "
                    + real(r.argb[2]) + " " + real(r.argb[3]) + " ] >> >>");
                w.raw(" >> >> >> /1 " + rl + " >>");
            }
            w.raw(" ] >> /10 << /0 4 /2 true >> >> /1 << /0 [ << /0 " + i + " >> ] /2 [ ] >> >>");
        }
        w.raw(" ] /2 " + CHAR_DEFAULTS + " /3 " + PARA_DEFAULTS + " >>");
        return o.toByteArray();
    }

    /** Illustrator CS6's default character attributes (font 0, 12 pt, auto leading, black fill ...). */
    private static final String CHAR_DEFAULTS = "<< /0 0 /1 12.0 /2 false /3 false /4 true /5 27.0 /6 1.0 /7 1.0 /8 0 /9 0.0 /10 0.0 /11 1 /12 0 "
        + "/13 0 /14 0 /15 0 /16 0 /17 0.0 /18 true /19 false /20 true /21 false /22 false /23 false /24 false /25 false /26 false "
        + "/27 true /28 false /29 false /30 0 /31 false /32 false /33 false /34 false /35 1 /36 0.0 /37 2 /38 0 /39 0 /40 false "
        + "/41 2 /42 0 /43 << /0 .5 >> /44 2 /45 2 /46 7 /47 0 /48 0 /49 -1.0 /50 -1.0 /51 0 /52 false "
        + "/53 << /99 /SimplePaint /0 << /0 1 /1 [ 1.0 0.0 0.0 0.0 ] >> >> /54 << /99 /SimplePaint /0 << /0 1 /1 [ 1.0 0.0 0.0 0.0 ] >> >> "
        + "/55 << /99 /CAITextBlender >> /56 true /57 false /58 true /59 false /60 false /61 0 /62 0 /63 1.0 /64 4.0 /65 0.0 /66 [ ] "
        + "/67 [ ] /68 0 /69 0 /70 0 /71 4 /72 0.0 /73 0.0 /74 false /75 false /76 false /77 true /78 true "
        + "/79 << /99 /SimplePaint /0 << /0 1 /1 [ 1.0 1.0 1.0 0.0 ] >> >> /80 false /81 0 /82 3.0 /83 3.0 /84 false /85 0 "
        + "/86 << /99 /SimpleCustomFeature >> /87 100.0 /88 true >>";

    /** Illustrator CS6's default paragraph attributes (left aligned, auto leading 120% ...). */
    private static final String PARA_DEFAULTS = "<< /0 0 /1 0.0 /2 0.0 /3 0.0 /4 0.0 /5 0.0 /6 1 /7 1.2 /8 0 /9 true /10 6 /11 2 /12 2 "
        + "/13 0 /14 36.0 /15 true /16 .5 /17 [ .8 1.0 1.33 ] /18 [ 0.0 0.0 0.0 ] /19 [ 1.0 1.0 1.0 ] /20 6 /21 false /22 0 "
        + "/23 false /24 0 /25 0 /27 /nil /26 false /28 /nil /29 false /30 << >> /31 36.0 /32 << /38 0 >> /33 0 /34 0 /35 0 "
        + "/36 /nil /37 0 /38 false /39 0 /40 2 >>";

    /** Writes the document's bytes; strings are UTF-16 with a byte order mark, as Illustrator writes them. */
    private static final class W {
        final ByteArrayOutputStream o;
        W(ByteArrayOutputStream o) { this.o = o; }
        void raw(String s) { bytes(s.getBytes(StandardCharsets.ISO_8859_1)); }
        void bytes(byte[] b) { o.write(b, 0, b.length); }
        void str(String s) {
            o.write('(');
            byte[] b = s.isEmpty() ? new byte[]{(byte) 0xfe, (byte) 0xff} : ("﻿" + s).getBytes(StandardCharsets.UTF_16BE);
            for (byte x : b) {
                if (x == '(' || x == ')' || x == '\\') o.write('\\');
                o.write(x);
            }
            o.write(')');
        }
    }

    /** ASCII85 without the "<~" start (Illustrator's form), ending "~>". */
    static String ascii85(byte[] d) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < d.length; i += 4) {
            int n = Math.min(4, d.length - i);
            long v = 0;
            for (int k = 0; k < 4; k++) v = v << 8 | (k < n ? d[i + k] & 255 : 0);
            if (v == 0 && n == 4) { b.append('z'); continue; }
            char[] c = new char[5];
            for (int k = 4; k >= 0; k--) { c[k] = (char) ('!' + v % 85); v /= 85; }
            b.append(c, 0, n + 1);
        }
        return b.append("~>").toString();
    }

}
