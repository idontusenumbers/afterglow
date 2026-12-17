package net.obive.afterglow.ui;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.view.FloatSize;
import com.github.weisj.jsvg.view.ViewBox;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders an SVG for the preview including CSS mix-blend-mode, which JSVG ignores.
 *
 * The drawing is cut, in paint order, into runs of normal content and the blended objects between
 * them. Each piece becomes its own SVG (everything else removed; defs kept), is rendered with JSVG,
 * and the pieces are composited here: normal runs with source-over, blended objects with the W3C
 * compositing formulas. Group isolation is not modelled: a blended object blends with everything
 * painted before it, which is what Fireworks does for objects on the canvas.
 */
final class BlendPreview implements VectorContent {
    private static final Pattern BLEND = Pattern.compile("mix-blend-mode\\s*:\\s*([a-z-]+)");
    private static final Set<String> NOT_PAINTED = new HashSet<>(Arrays.asList(
            "defs", "clipPath", "mask", "pattern", "symbol", "linearGradient", "radialGradient", "filter", "marker",
            "title", "desc", "metadata", "style", "script", "namedview"));
    private static final Set<String> CONTAINERS = new HashSet<>(Arrays.asList("g", "svg", "a", "switch"));

    private static final class Step {
        final SVGDocument doc; final String mode; // mode null: plain source-over
        /** Held while drawing: Export.JSVG_LOCK for documents with text, else a lock of its own. */
        final Object lock;
        Step(SVGDocument doc, String mode, Object lock) { this.doc = doc; this.mode = mode; this.lock = lock; }
    }

    private static Step step(String svg, String mode) throws IOException {
        return new Step(Export.load(svg), mode, Export.fontLock(svg));
    }

    private final List<Step> steps;
    private final FloatSize size;

    private BlendPreview(List<Step> steps) {
        this.steps = steps;
        this.size = steps.get(0).doc.size();
    }

    @Override public FloatSize size() { return size; }

    /** Number of blended objects drawn with their blend mode. */
    int blendCount() {
        int n = 0;
        for (Step s : steps) if (s.mode != null) n++;
        return n;
    }

    static BlendPreview prepare(String svg) throws IOException {
        if (!BLEND.matcher(svg).find()) return new BlendPreview(Collections.singletonList(step(svg, null)));
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document dom = f.newDocumentBuilder().parse(new ByteArrayInputStream(svg.getBytes(StandardCharsets.UTF_8)));
            Element root = dom.getDocumentElement();

            // Number the painted leaves in paint order; remember each element's leaf range.
            Map<Element, int[]> range = new IdentityHashMap<>();
            List<Element> blended = new ArrayList<>();
            int leaves = number(root, range, blended, new int[]{0}, false);

            // Cut points: the blended objects split the leaf sequence into segments.
            List<Step> steps = new ArrayList<>();
            int next = 0;
            for (Element b : blended) {
                int[] r = range.get(b);
                if (r[0] > r[1]) continue; // nothing painted
                if (r[0] > next) steps.add(step(slice(dom, range, next, r[0] - 1), null));
                steps.add(step(slice(dom, range, r[0], r[1]), blendMode(b)));
                next = r[1] + 1;
            }
            if (next < leaves) steps.add(step(slice(dom, range, next, leaves - 1), null));
            if (steps.isEmpty()) steps.add(step(svg, null));
            return new BlendPreview(steps);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            // Anything unexpected: fall back to the plain render.
            return new BlendPreview(Collections.singletonList(step(svg, null)));
        }
    }

    private static String local(Element e) {
        String n = e.getLocalName() != null ? e.getLocalName() : e.getTagName();
        int c = n.indexOf(':');
        return c >= 0 ? n.substring(c + 1) : n;
    }

    private static String blendMode(Element e) {
        Matcher m = BLEND.matcher(e.getAttribute("style"));
        String mode = m.find() ? m.group(1) : e.getAttribute("mix-blend-mode");
        return mode == null || mode.isEmpty() ? "normal" : mode;
    }

    private static boolean isBlended(Element e) {
        String m = blendMode(e);
        return !m.equals("normal");
    }

    /** Returns the next free leaf number; fills range for every painted element. */
    private static int number(Element e, Map<Element, int[]> range, List<Element> blended, int[] n, boolean insideBlend) {
        int start = n[0];
        boolean blend = !insideBlend && e != e.getOwnerDocument().getDocumentElement() && isBlended(e);
        if (blend) blended.add(e);
        if (CONTAINERS.contains(local(e))) {
            for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling()) {
                if (!(c instanceof Element)) continue;
                Element ce = (Element) c;
                if (NOT_PAINTED.contains(local(ce))) continue;
                number(ce, range, blended, n, insideBlend || blend);
            }
        } else {
            n[0]++; // a painted leaf (path, image, text, use, ...)
        }
        range.put(e, new int[]{start, n[0] - 1});
        return n[0];
    }

    /** The document with only leaves lo..hi left in it. */
    private static String slice(Document dom, Map<Element, int[]> range, int lo, int hi) throws Exception {
        Document copy = (Document) dom.cloneNode(true);
        // cloneNode does not carry our map; walk both trees in step.
        prune(dom.getDocumentElement(), copy.getDocumentElement(), range, lo, hi);
        StringWriter w = new StringWriter();
        javax.xml.transform.Transformer t = TransformerFactory.newInstance().newTransformer();
        t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
        t.transform(new DOMSource(copy), new StreamResult(w));
        return w.toString();
    }

    private static void prune(Element orig, Element copy, Map<Element, int[]> range, int lo, int hi) {
        List<Element[]> pairs = new ArrayList<>();
        Node o = orig.getFirstChild(), c = copy.getFirstChild();
        while (o != null && c != null) {
            if (o instanceof Element && c instanceof Element) pairs.add(new Element[]{(Element) o, (Element) c});
            o = o.getNextSibling();
            c = c.getNextSibling();
        }
        for (Element[] p : pairs) {
            int[] r = range.get(p[0]);
            if (r == null) continue; // defs and other non-painted content stay
            if (r[0] > r[1] || r[1] < lo || r[0] > hi) copy.removeChild(p[1]);
            else if (r[0] < lo || r[1] > hi) prune(p[0], p[1], range, lo, hi);
        }
    }

    // ---- rendering ---------------------------------------------------------------------------------

    /** Renders into a w x h premultiplied ARGB image. */
    BufferedImage render(int w, int h) { return render(w, h, 0, 0, w, h); }

    /**
     * Renders the part (x, y, w, h) of the document drawn at fullW x fullH, so a zoomed-in preview only
     * renders what is on screen.
     */
    @Override public BufferedImage render(int fullW, int fullH, int x, int y, int w, int h) {
        BufferedImage canvas = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE);
        BufferedImage tmp = null;
        for (Step s : steps) {
            if (s.mode == null) {
                Graphics2D g = canvas.createGraphics();
                hints(g);
                g.translate(-x, -y);
                g.clipRect(x, y, w, h);
                synchronized (s.lock) { s.doc.render((Component) null, g, new ViewBox(0, 0, fullW, fullH)); }
                g.dispose();
            } else {
                if (tmp == null) tmp = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE);
                else clear(tmp);
                Graphics2D g = tmp.createGraphics();
                hints(g);
                g.translate(-x, -y);
                g.clipRect(x, y, w, h);
                synchronized (s.lock) { s.doc.render((Component) null, g, new ViewBox(0, 0, fullW, fullH)); }
                g.dispose();
                blend(canvas, tmp, s.mode);
            }
        }
        return canvas;
    }

    private static void hints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
    }

    private static void clear(BufferedImage im) {
        Arrays.fill(((DataBufferInt) im.getRaster().getDataBuffer()).getData(), 0);
    }

    /** W3C Compositing: Co = cs(1-ab) + cb(1-as) + as*ab*B(Cb,Cs), premultiplied in and out. */
    static void blend(BufferedImage canvas, BufferedImage src, String mode) {
        int[] d = ((DataBufferInt) canvas.getRaster().getDataBuffer()).getData();
        int[] s = ((DataBufferInt) src.getRaster().getDataBuffer()).getData();
        double[] cb = new double[3], cs = new double[3], b = new double[3];
        for (int i = 0; i < d.length; i++) {
            int sp = s[i];
            int sa = sp >>> 24;
            if (sa == 0) continue;
            int dp = d[i];
            int da = dp >>> 24;
            if (da == 0) { d[i] = sp; continue; }
            double as = sa / 255.0, ab = da / 255.0;
            for (int k = 0; k < 3; k++) {
                int sh = 16 - 8 * k;
                cs[k] = ((sp >> sh) & 255) / 255.0 / as;
                cb[k] = ((dp >> sh) & 255) / 255.0 / ab;
                if (cs[k] > 1) cs[k] = 1;
                if (cb[k] > 1) cb[k] = 1;
            }
            mix(mode, cb, cs, b);
            double ao = as + ab * (1 - as);
            int out = ((int) Math.round(ao * 255)) << 24;
            for (int k = 0; k < 3; k++) {
                double co = as * (1 - ab) * cs[k] + ab * (1 - as) * cb[k] + as * ab * b[k];
                int v = (int) Math.round(Math.max(0, Math.min(ao, co)) * 255);
                out |= v << (16 - 8 * k);
            }
            d[i] = out;
        }
    }

    private static void mix(String mode, double[] cb, double[] cs, double[] r) {
        switch (mode) {
            case "hue": setLum(setSat(cs, sat(cb)), lum(cb), r); return;
            case "saturation": setLum(setSat(cb, sat(cs)), lum(cb), r); return;
            case "color": setLum(cs, lum(cb), r); return;
            case "luminosity": setLum(cb, lum(cs), r); return;
            default:
                for (int k = 0; k < 3; k++) r[k] = sep(mode, cb[k], cs[k]);
        }
    }

    private static double sep(String mode, double b, double s) {
        switch (mode) {
            case "multiply": return b * s;
            case "screen": return b + s - b * s;
            case "overlay": return hard(s, b);
            case "darken": return Math.min(b, s);
            case "lighten": return Math.max(b, s);
            case "color-dodge": return b == 0 ? 0 : s >= 1 ? 1 : Math.min(1, b / (1 - s));
            case "color-burn": return b >= 1 ? 1 : s <= 0 ? 0 : 1 - Math.min(1, (1 - b) / s);
            case "hard-light": return hard(b, s);
            case "soft-light": {
                if (s <= 0.5) return b - (1 - 2 * s) * b * (1 - b);
                double dd = b <= 0.25 ? ((16 * b - 12) * b + 4) * b : Math.sqrt(b);
                return b + (2 * s - 1) * (dd - b);
            }
            case "difference": return Math.abs(b - s);
            case "exclusion": return b + s - 2 * b * s;
            case "plus-lighter": return Math.min(1, b + s);
            default: return s;
        }
    }

    private static double hard(double b, double s) {
        return s <= 0.5 ? b * 2 * s : b + (2 * s - 1) - b * (2 * s - 1); // multiply / screen
    }

    private static double lum(double[] c) { return 0.3 * c[0] + 0.59 * c[1] + 0.11 * c[2]; }

    private static double sat(double[] c) {
        return Math.max(c[0], Math.max(c[1], c[2])) - Math.min(c[0], Math.min(c[1], c[2]));
    }

    private static void setLum(double[] c, double l, double[] out) {
        double dl = l - lum(c);
        for (int k = 0; k < 3; k++) out[k] = c[k] + dl;
        double lo = lum(out), n = Math.min(out[0], Math.min(out[1], out[2])), x = Math.max(out[0], Math.max(out[1], out[2]));
        for (int k = 0; k < 3; k++) {
            if (n < 0) out[k] = lo + (out[k] - lo) * lo / (lo - n);
            if (x > 1) out[k] = lo + (out[k] - lo) * (1 - lo) / (x - lo);
        }
    }

    private static double[] setSat(double[] c, double s) {
        double[] r = new double[3];
        int max = 0, min = 0;
        for (int k = 1; k < 3; k++) { if (c[k] > c[max]) max = k; if (c[k] < c[min]) min = k; }
        if (max == min) return r; // grey: all zero
        int mid = 3 - max - min;
        r[mid] = (c[mid] - c[min]) * s / (c[max] - c[min]);
        r[max] = s;
        r[min] = 0;
        return r;
    }
}
