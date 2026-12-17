package net.obive.afterglow.ui;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Rewrites SVG that JSVG (the app's preview and PDF renderer) draws differently from browsers into
 * SVG it draws the same way. Exported SVG files are not changed; only the app's own rendering goes
 * through here.
 *
 * <ul>
 * <li>feMorphology: JSVG has no such primitive and passes its input through, so glows and shadows
 * that grow the shape first (Fireworks glow width, Photoshop spread and stroke) came out small or
 * hidden under the object (the shadow under the cubes in cs6-layout-shaded-2). Dilation becomes the
 * union of offset copies (the kernel is a rectangle, built per axis by doubling); erosion is the dilation of the
 * inverted alpha, inverted back.</li>
 * <li>opacity with filter: JSVG renders SourceGraphic with the element's (and its ancestors')
 * opacity already applied and then draws the filter result as is, so a 45% shadow under a 45% object
 * came out at 0.45 x 0.45 and merged copies piled up. A per-opacity copy of the filter divides the
 * opacity out of the source and multiplies it back into the result.</li>
 * <li>image under a mask: JSVG draws an {@code <image>} without the masks of its groups (bitmap-mask:
 * a bitmap masked by a bitmap came out solid). It becomes a rectangle filled with a pattern holding the
 * picture, which JSVG masks.</li>
 * <li>the flattened page cut to one object ({@code <use>} of it with a mask): baked into a cut-out image,
 * see {@link #bake}.</li>
 * </ul>
 */
final class JsvgCompat {
    private JsvgCompat() { }

    private static final String NS = "http://www.w3.org/2000/svg";

    static String rewrite(String svg) { return rewriteDom(svg, false); }

    /**
     * For the PDF: as {@link #rewrite(String)}, and objects drawn with a CSS blend mode (which a PDF drawn through
     * JSVG shows as Normal) become Fireworks' picture of the page cut to the object, when this page has that picture.
     */
    static String rewriteForPdf(String svg) { return rewriteDom(svg, true); }


    private static String rewriteDom(String svg, boolean pdf) {
        if (!svg.contains("<filter") && !(svg.contains("mask=") && svg.contains("<image")) && !(pdf && svg.contains("mix-blend-mode"))) return svg;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document dom = f.newDocumentBuilder().parse(new ByteArrayInputStream(svg.getBytes(StandardCharsets.UTF_8)));
            Map<String, Element> filters = new HashMap<>();
            List<Element> morphs = new ArrayList<>();
            collect(dom.getDocumentElement(), filters, morphs);
            int[] seq = {0};
            for (Element m : morphs) replaceMorphology(m, seq);
            Map<String, String> copies = new HashMap<>();
            applyOpacity(dom.getDocumentElement(), 1, filters, copies);
            Map<String, Element> images = new HashMap<>(), masks = new HashMap<>();
            imagesById(dom.getDocumentElement(), images);
            masksById(dom.getDocumentElement(), masks);
            List<Element> uses = new ArrayList<>();
            maskedImageUses(dom.getDocumentElement(), false, images, masks, uses);
            for (Element u : uses) bakeMaskedUse(u, images, masks, dom);
            Element flat = images.get("fw-flat");
            if (pdf) {
                Map<String, Element> paints = new HashMap<>();
                unsupportedPdfPaints(dom.getDocumentElement(), paints);
                List<Element> painted = new ArrayList<>();
                if (!paints.isEmpty()) usesPaint(dom.getDocumentElement(), paints, painted);
                for (Element e : painted) rasterize(e, dom);
            }
            if (pdf && flat != null) {
                List<Element> blended = new ArrayList<>();
                blendedElements(dom.getDocumentElement(), blended);
                for (Element b : blended) {
                    List<Node> content = new ArrayList<>();
                    content.add(b);
                    bake(b, flat, content, true, dom);
                }
            }
            List<Element> masked = new ArrayList<>();
            maskedImages(dom.getDocumentElement(), false, masked);
            for (int i = 0; i < masked.size(); i++) imageAsPattern(masked.get(i), "jsvg-mimg-" + i);
            StringWriter w = new StringWriter();
            javax.xml.transform.Transformer t = TransformerFactory.newInstance().newTransformer();
            t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            t.transform(new DOMSource(dom), new StreamResult(w));
            return w.toString();
        } catch (Exception e) {
            return svg; // draw it as JSVG would have anyway
        }
    }

    private static void imagesById(Element e, Map<String, Element> out) {
        if ("image".equals(e.getLocalName()) && e.hasAttribute("id")) out.put(e.getAttribute("id"), e);
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) imagesById((Element) c, out);
    }

    private static String href(Element e) {
        String h = e.getAttributeNS("http://www.w3.org/1999/xlink", "href");
        if (h.isEmpty()) h = e.getAttribute("href");
        return h.startsWith("#") ? h.substring(1) : null;
    }

    private static void maskedImageUses(Element e, boolean underMask, Map<String, Element> images, Map<String, Element> masks, List<Element> out) {
        String n = e.getLocalName();
        if ("defs".equals(n) || "mask".equals(n) || "pattern".equals(n) || "clipPath".equals(n) || "symbol".equals(n)) return;
        boolean own = !e.getAttribute("mask").isEmpty();
        if ("use".equals(n)) { String id = href(e); if (own && id != null && images.containsKey(id)) out.add(e); return; }
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) maskedImageUses((Element) c, false, images, masks, out);
    }

    private static void masksById(Element e, Map<String, Element> out) {
        if ("mask".equals(e.getLocalName()) && e.hasAttribute("id")) out.put(e.getAttribute("id"), e);
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) masksById((Element) c, out);
    }



    /**
     * A {@code <use>} of an image with its own mask (Fireworks' picture of the page, cut to one object where a
     * format can't match it): JSVG draws such a use unmasked, and masks grown by an effect's filter come out
     * empty, in the preview and in the PDF alike. So the mask is drawn here on its own (JSVG draws filters
     * fine outside masks), multiplied into the picture, and the use becomes the cut-out picture.
     */
    private static void bakeMaskedUse(Element use, Map<String, Element> images, Map<String, Element> masks, Document dom) {
        String ref = use.getAttribute("mask");
        Element mask = ref.startsWith("url(#") ? masks.get(ref.substring(5, ref.length() - 1)) : null;
        Element img = images.get(href(use));
        if (mask == null || img == null) return;
        List<Node> content = new ArrayList<>();
        for (Node c = mask.getFirstChild(); c != null; c = c.getNextSibling()) if (c instanceof Element) content.add(c);
        double dx = num(use.getAttribute("x"), 0), dy = num(use.getAttribute("y"), 0);
        if (dx != 0 || dy != 0) return; // not written by the converter
        bake(use, img, content, false, dom);
    }

    /** Elements with a CSS blend mode, outermost only, outside definitions and hidden groups. */
    private static void blendedElements(Element e, List<Element> out) {
        String n = e.getLocalName();
        if ("defs".equals(n) || "mask".equals(n) || "pattern".equals(n) || "clipPath".equals(n) || "symbol".equals(n)) return;
        String st = e.getAttribute("style");
        if (st.contains("display:none")) return;
        if (st.contains("mix-blend-mode")) { out.add(e); return; }
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) blendedElements((Element) c, out);
    }

    /**
     * Replaces target with the picture (an {@code <image>} in page coordinates) cut to the coverage of the mask
     * content, drawn on its own (white, keeping its alpha, when whiten).
     */
    private static void bake(Element target, Element img, List<Node> maskContent, boolean whiten, Document dom) {
        try {
            String data = img.getAttributeNS("http://www.w3.org/1999/xlink", "href");
            if (data.isEmpty()) data = img.getAttribute("href");
            int comma = data.indexOf(";base64,");
            if (!data.startsWith("data:image/") || comma < 0) return;
            java.awt.image.BufferedImage pic = javax.imageio.ImageIO.read(new ByteArrayInputStream(
                    java.util.Base64.getMimeDecoder().decode(data.substring(comma + 8))));
            if (pic == null) return;
            double x = num(img.getAttribute("x"), 0), y = num(img.getAttribute("y"), 0);
            double w = num(img.getAttribute("width"), pic.getWidth()), h = num(img.getAttribute("height"), pic.getHeight());
            int pw = pic.getWidth(), ph = pic.getHeight();
            // Transforms of the target's ancestors apply to the mask content too.
            StringBuilder open = new StringBuilder(), close = new StringBuilder();
            for (Node a = target.getParentNode(); a instanceof Element && a != dom.getDocumentElement(); a = a.getParentNode()) {
                String t = ((Element) a).getAttribute("transform");
                if (!t.isEmpty()) { open.insert(0, "<g transform=\"" + t + "\">"); close.append("</g>"); }
            }
            StringBuilder m = new StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"")
                    .append(pw).append("\" height=\"").append(ph).append("\" viewBox=\"").append(x).append(' ').append(y).append(' ')
                    .append(w).append(' ').append(h).append("\">");
            m.append("<defs><filter id=\"jsvg-bake-white\"><feColorMatrix type=\"matrix\" values=\"0 0 0 0 1  0 0 0 0 1  0 0 0 0 1  0 0 0 1 0\"/></filter></defs>");
            Element root = dom.getDocumentElement();
            m.append(defsXml(dom));
            m.append(open).append(whiten ? "<g filter=\"url(#jsvg-bake-white)\">" : "<g>");
            for (Node c : maskContent) {
                Element copy = (Element) c.cloneNode(true);
                if (whiten) { // its own blend and opacity are in the picture already
                    copy.removeAttribute("opacity");
                    copy.setAttribute("style", copy.getAttribute("style").replaceAll("mix-blend-mode:[^;]*;?", "").replaceAll("(^|;)\\s*opacity:[^;]*;?", "$1"));
                }
                m.append(xml(copy));
            }
            m.append("</g>").append(close).append("</svg>");
            com.github.weisj.jsvg.SVGDocument md = new com.github.weisj.jsvg.parser.SVGLoader().load(
                    new ByteArrayInputStream(m.toString().getBytes(StandardCharsets.UTF_8)), null,
                    com.github.weisj.jsvg.parser.LoaderContext.builder().documentLimits(new com.github.weisj.jsvg.parser.DocumentLimits(
                            com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxNestingDepth(),
                            com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxUseNestingDepth(), 1_000_000)).build());
            if (md == null) return;
            java.awt.image.BufferedImage mi = new java.awt.image.BufferedImage(pw, ph, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = mi.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            md.render((javax.swing.JComponent) null, g);
            g.dispose();
            // What is drawn above the object (labels on a blended swatch, say) is drawn again as itself, so the
            // picture leaves it out, with GROW pixels to spare: Fireworks' pixels of it would show as a second copy,
            // offset wherever the two text renderers differ.
            int[] above = null;
            int bx0 = pw, by0 = ph, bx1 = -1, by1 = -1;
            {
                for (int j = 0; j < ph; j++) for (int i = 0; i < pw; i++)
                    if ((mi.getRGB(i, j) >>> 24) != 0) { bx0 = Math.min(bx0, i); by0 = Math.min(by0, j); bx1 = Math.max(bx1, i); by1 = Math.max(by1, j); }
                StringBuilder later = new StringBuilder();
                for (Node a = target; a instanceof Element && a != root; a = a.getParentNode())
                    for (Node c = a.getNextSibling(); c != null; c = c.getNextSibling())
                        if (c instanceof Element && !((Element) c).getAttribute("style").contains("display:none")) {
                            later.append(xml(c));
                        }
                if (bx1 >= 0 && later.length() > 0) {
                    int aw = bx1 - bx0 + 1, ah = by1 - by0 + 1;
                    double sx0 = w / pw, sy0 = h / ph;
                    StringBuilder ad = new StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"")
                            .append(aw).append("\" height=\"").append(ah).append("\" viewBox=\"").append(x + bx0 * sx0).append(' ').append(y + by0 * sy0)
                            .append(' ').append(aw * sx0).append(' ').append(ah * sy0).append("\">")
                            .append("<defs><filter id=\"jsvg-bake-white\"><feColorMatrix type=\"matrix\" values=\"0 0 0 0 1  0 0 0 0 1  0 0 0 0 1  0 0 0 1 0\"/></filter></defs>");
                    ad.append(defsXml(dom));
                    ad.append(later).append("</svg>"); // only its alpha is used
                    com.github.weisj.jsvg.SVGDocument adoc = new com.github.weisj.jsvg.parser.SVGLoader().load(
                            new ByteArrayInputStream(ad.toString().getBytes(StandardCharsets.UTF_8)), null,
                            com.github.weisj.jsvg.parser.LoaderContext.builder().documentLimits(new com.github.weisj.jsvg.parser.DocumentLimits(
                                    com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxNestingDepth(),
                                    com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxUseNestingDepth(), 1_000_000)).build());
                    if (adoc != null) {
                        java.awt.image.BufferedImage ai = new java.awt.image.BufferedImage(aw, ah, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                        java.awt.Graphics2D ag = ai.createGraphics();
                        ag.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
                        adoc.render((javax.swing.JComponent) null, ag);
                        ag.dispose();
                        above = new int[aw * ah];
                        for (int j = 0; j < ah; j++) for (int i = 0; i < aw; i++) { // coverage, grown by GROW pixels
                            int mx = 0;
                            for (int dj = -GROW; dj <= GROW; dj++) for (int di = -GROW; di <= GROW; di++) {
                                int u = i + di, v = j + dj;
                                if (u >= 0 && v >= 0 && u < aw && v < ah) mx = Math.max(mx, ai.getRGB(u, v) >>> 24);
                            }
                            above[j * aw + i] = mx;
                        }
                    }
                }
            }
            // Luminance mask (the converter's masks are white shapes, so this is their coverage).
            java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(pw, ph, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            int x0 = pw, y0 = ph, x1 = -1, y1 = -1;
            for (int j = 0; j < ph; j++) for (int i = 0; i < pw; i++) {
                int mp = mi.getRGB(i, j), ma = mp >>> 24;
                if (ma == 0) continue;
                double lum = (0.2126 * ((mp >> 16) & 255) + 0.7152 * ((mp >> 8) & 255) + 0.0722 * (mp & 255)) / 255.0;
                int pp = pic.getRGB(i, j);
                int a = (int) Math.round((pp >>> 24) * lum * ma / 255.0);
                if (a == 0) continue;
                out.setRGB(i, j, a << 24 | (pp & 0xffffff));
                x0 = Math.min(x0, i); y0 = Math.min(y0, j); x1 = Math.max(x1, i); y1 = Math.max(y1, j);
            }
            if (above != null) {
                // Where something drawn later covers the object, Fireworks' pixels are of that thing (a label, say):
                // take the object's colour from the nearest uncovered pixel instead, along the row, else the column.
                int aw = bx1 - bx0 + 1;
                int[] src = new int[pw * ph];
                out.getRGB(0, 0, pw, ph, src, 0, pw);
                for (int j = by0; j <= by1; j++) for (int i = bx0; i <= bx1; i++) {
                    int c = src[j * pw + i];
                    if ((c >>> 24) == 0 || above[(j - by0) * aw + (i - bx0)] == 0) continue;
                    int best = 0;
                    boolean found = false;
                    for (int d = 1; d <= 64 && !found; d++) {
                        for (int[] q : new int[][]{{i - d, j}, {i + d, j}, {i, j - d}, {i, j + d}}) {
                            int u = q[0], v = q[1];
                            if (u < bx0 || v < by0 || u > bx1 || v > by1) continue;
                            int k = src[v * pw + u];
                            if ((k >>> 24) != 0 && above[(v - by0) * aw + (u - bx0)] == 0) { best = k; found = true; break; }
                        }
                    }
                    if (found) out.setRGB(i, j, (c & 0xff000000) | (best & 0xffffff));
                }
            }
            Node parent = target.getParentNode();
            if (x1 < 0) { parent.removeChild(target); return; }
            java.awt.image.BufferedImage crop = out.getSubimage(x0, y0, x1 - x0 + 1, y1 - y0 + 1);
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(crop, "png", bytes);
            double sx = w / pw, sy = h / ph;
            Element cut = dom.createElementNS(NS, "image");
            cut.setAttribute("x", String.valueOf(x + x0 * sx));
            cut.setAttribute("y", String.valueOf(y + y0 * sy));
            cut.setAttribute("width", String.valueOf(crop.getWidth() * sx));
            cut.setAttribute("height", String.valueOf(crop.getHeight() * sy));
            cut.setAttribute("preserveAspectRatio", "none");
            cut.setAttributeNS("http://www.w3.org/1999/xlink", "xlink:href",
                    "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
            if (!whiten) for (String at : new String[]{"transform", "opacity", "style", "class", "clip-path", "filter"})
                if (target.hasAttribute(at)) cut.setAttribute(at, target.getAttribute(at));
            placeInPage(target, cut, dom);
        } catch (Exception | LinkageError e) {
            if (Boolean.getBoolean("afterglow.debug")) e.printStackTrace(); // otherwise: leave it as JSVG would draw it
        }
    }

    /**
     * Paints the PDF drawing of JSVG gets wrong: patterns of shapes (the converter's conical gradients; picture
     * patterns, the textures, come out right) and
     * gradients that reflect or repeat. Keyed by id.
     */
    private static void unsupportedPdfPaints(Element e, Map<String, Element> out) {
        String n = e.getLocalName();
        if (e.hasAttribute("id") && (("pattern".equals(n) && e.getElementsByTagNameNS(NS, "image").getLength() == 0)
                || (("linearGradient".equals(n) || "radialGradient".equals(n)) && !e.getAttribute("spreadMethod").isEmpty()
                    && !"pad".equals(e.getAttribute("spreadMethod")))))
            out.put(e.getAttribute("id"), e);
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) unsupportedPdfPaints((Element) c, out);
    }

    /** Drawn shapes (outside definitions) filled or stroked with one of those paints. */
    private static void usesPaint(Element e, Map<String, Element> paints, List<Element> out) {
        String n = e.getLocalName();
        if ("defs".equals(n) || "mask".equals(n) || "pattern".equals(n) || "clipPath".equals(n) || "symbol".equals(n)) return;
        if (e.getAttribute("style").contains("display:none")) return;
        for (String at : new String[]{"fill", "stroke"}) {
            String v = e.getAttribute(at);
            if (v.startsWith("url(#") && paints.containsKey(v.substring(5, v.indexOf(')')))) { out.add(e); return; }
        }
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) usesPaint((Element) c, paints, out);
    }

    /** Pixels per page pixel for {@link #rasterize}: sharp in print without huge files. */
    private static final int RASTER_SCALE = 3;

    /** Replaces one drawn element with a picture of it (drawn here by JSVG), in page coordinates. */
    private static void rasterize(Element target, Document dom) {
        try {
            Element root = dom.getDocumentElement();
            String[] vb = root.getAttribute("viewBox").trim().split("[\\s,]+");
            if (vb.length != 4) return;
            double x = num(vb[0], 0), y = num(vb[1], 0), w = num(vb[2], 0), h = num(vb[3], 0);
            int pw = (int) Math.ceil(w * RASTER_SCALE), ph = (int) Math.ceil(h * RASTER_SCALE);
            if (pw <= 0 || ph <= 0 || (long) pw * ph > 60_000_000L) return;
            StringBuilder open = new StringBuilder(), close = new StringBuilder();
            for (Node a = target.getParentNode(); a instanceof Element && a != root; a = a.getParentNode()) {
                String t = ((Element) a).getAttribute("transform");
                if (!t.isEmpty()) { open.insert(0, "<g transform=\"" + t + "\">"); close.append("</g>"); }
            }
            StringBuilder m = new StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"")
                    .append(pw).append("\" height=\"").append(ph).append("\" viewBox=\"").append(root.getAttribute("viewBox")).append("\">");
            m.append(defsXml(dom));
            m.append(open).append(xml(target)).append(close).append("</svg>");
            com.github.weisj.jsvg.SVGDocument md = new com.github.weisj.jsvg.parser.SVGLoader().load(
                    new ByteArrayInputStream(m.toString().getBytes(StandardCharsets.UTF_8)), null,
                    com.github.weisj.jsvg.parser.LoaderContext.builder().documentLimits(new com.github.weisj.jsvg.parser.DocumentLimits(
                            com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxNestingDepth(),
                            com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxUseNestingDepth(), 1_000_000)).build());
            if (md == null) return;
            java.awt.image.BufferedImage mi = new java.awt.image.BufferedImage(pw, ph, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = mi.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            md.render((javax.swing.JComponent) null, g);
            g.dispose();
            int x0 = pw, y0 = ph, x1 = -1, y1 = -1;
            for (int j = 0; j < ph; j++) for (int i = 0; i < pw; i++)
                if ((mi.getRGB(i, j) >>> 24) != 0) { x0 = Math.min(x0, i); y0 = Math.min(y0, j); x1 = Math.max(x1, i); y1 = Math.max(y1, j); }
            Node parent = target.getParentNode();
            if (x1 < 0) { parent.removeChild(target); return; }
            java.awt.image.BufferedImage crop = mi.getSubimage(x0, y0, x1 - x0 + 1, y1 - y0 + 1);
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(crop, "png", bytes);
            double sx = w / pw, sy = h / ph;
            Element cut = dom.createElementNS(NS, "image");
            cut.setAttribute("x", String.valueOf(x + x0 * sx));
            cut.setAttribute("y", String.valueOf(y + y0 * sy));
            cut.setAttribute("width", String.valueOf(crop.getWidth() * sx));
            cut.setAttribute("height", String.valueOf(crop.getHeight() * sy));
            cut.setAttribute("preserveAspectRatio", "none");
            cut.setAttributeNS("http://www.w3.org/1999/xlink", "xlink:href",
                    "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
            placeInPage(target, cut, dom);
        } catch (Exception | LinkageError e) {
            if (Boolean.getBoolean("afterglow.debug")) e.printStackTrace();
        }
    }

    /** Puts a picture drawn in page coordinates where target was, undoing the transforms of its ancestors. */
    private static void placeInPage(Element target, Element cut, Document dom) {
        Node parent = target.getParentNode();
        java.awt.geom.AffineTransform t = new java.awt.geom.AffineTransform();
        boolean any = false;
        for (Node a = parent; a instanceof Element && a != dom.getDocumentElement(); a = a.getParentNode()) {
            String ts = ((Element) a).getAttribute("transform");
            if (ts.isEmpty()) continue;
            java.awt.geom.AffineTransform at = transform(ts);
            if (at == null) return;
            at.concatenate(t); t = at; any = true;
        }
        if (!any) { parent.replaceChild(cut, target); return; }
        try {
            double[] mm = new double[6]; t.createInverse().getMatrix(mm);
            Element wrap = dom.createElementNS(NS, "g");
            wrap.setAttribute("transform", "matrix(" + mm[0] + " " + mm[1] + " " + mm[2] + " " + mm[3] + " " + mm[4] + " " + mm[5] + ")");
            wrap.appendChild(cut);
            parent.replaceChild(wrap, target);
        } catch (java.awt.geom.NoninvertibleTransformException e) { /* leave it */ }
    }

    /** Pixels around later content that the cut-outs also leave out: Fireworks' text sits up to this far from ours. */
    private static final int GROW = 2;

    private static final Map<Document, String> DEFS = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * The document's definitions, for the small SVGs drawn while rewriting, without Fireworks' page picture
     * (megabytes that only the cut-outs, already made, refer to). Made once per document.
     */
    private static String defsXml(Document dom) {
        return DEFS.computeIfAbsent(dom, d -> {
            StringBuilder b = new StringBuilder();
            for (Node c = d.getDocumentElement().getFirstChild(); c != null; c = c.getNextSibling())
                if (c instanceof Element && "defs".equals(c.getLocalName())) {
                    Element copy = (Element) c.cloneNode(true);
                    for (Node k = copy.getFirstChild(); k != null; ) {
                        Node next = k.getNextSibling();
                        if (k instanceof Element && "fw-flat".equals(((Element) k).getAttribute("id"))) copy.removeChild(k);
                        k = next;
                    }
                    try { b.append(xml(copy)); } catch (Exception e) { throw new IllegalStateException(e); }
                }
            return b.toString();
        });
    }

    /** A transform attribute of matrix/translate/scale lists; null if it has anything else. */
    private static java.awt.geom.AffineTransform transform(String s) {
        java.awt.geom.AffineTransform t = new java.awt.geom.AffineTransform();
        java.util.regex.Matcher mt = java.util.regex.Pattern.compile("(matrix|translate|scale)\\s*\\(([^)]*)\\)").matcher(s);
        int end = 0;
        while (mt.find()) {
            if (!s.substring(end, mt.start()).trim().isEmpty()) return null;
            end = mt.end();
            String[] a = mt.group(2).trim().split("[\\s,]+");
            double[] v = new double[a.length];
            for (int i = 0; i < a.length; i++) v[i] = num(a[i], 0);
            switch (mt.group(1)) {
                case "matrix": if (v.length != 6) return null; t.concatenate(new java.awt.geom.AffineTransform(v)); break;
                case "translate": t.translate(v[0], v.length > 1 ? v[1] : 0); break;
                default: t.scale(v[0], v.length > 1 ? v[1] : v[0]);
            }
        }
        return s.substring(end).trim().isEmpty() ? t : null;
    }

    private static String xml(Node n) throws Exception {
        StringWriter w = new StringWriter();
        javax.xml.transform.Transformer t = TransformerFactory.newInstance().newTransformer();
        t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
        t.transform(new DOMSource(n), new StreamResult(w));
        return w.toString();
    }

    /** Images drawn inside a group with a mask (not definitions: masks, patterns, clip paths). */
    private static void maskedImages(Element e, boolean underMask, List<Element> out) {
        String n = e.getLocalName();
        if ("defs".equals(n) || "mask".equals(n) || "pattern".equals(n) || "clipPath".equals(n) || "symbol".equals(n)) return;
        boolean m = underMask || !e.getAttribute("mask").isEmpty();
        if ("image".equals(n)) { if (m) out.add(e); return; }
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) maskedImages((Element) c, m, out);
    }

    private static void imageAsPattern(Element img, String id) {
        Document d = img.getOwnerDocument();
        String x = img.getAttribute("x"), y = img.getAttribute("y"), w = img.getAttribute("width"), h = img.getAttribute("height");
        if (w.isEmpty() || h.isEmpty()) return;
        if (x.isEmpty()) x = "0";
        if (y.isEmpty()) y = "0";
        Element pat = d.createElementNS(NS, "pattern");
        pat.setAttribute("id", id);
        pat.setAttribute("patternUnits", "userSpaceOnUse");
        pat.setAttribute("x", x); pat.setAttribute("y", y); pat.setAttribute("width", w); pat.setAttribute("height", h);
        Element pic = (Element) img.cloneNode(true);
        for (String a : new String[]{"id", "transform", "opacity", "style", "class", "mask", "clip-path", "filter"}) pic.removeAttribute(a);
        pic.setAttribute("x", "0"); pic.setAttribute("y", "0");
        String style = img.getAttribute("style");
        if (style.contains("image-rendering")) pic.setAttribute("style", style);
        pat.appendChild(pic);
        Element rect = d.createElementNS(NS, "rect");
        for (String a : new String[]{"id", "transform", "opacity", "style", "class", "mask", "clip-path", "filter"})
            if (img.hasAttribute(a)) rect.setAttribute(a, img.getAttribute(a));
        rect.setAttribute("x", x); rect.setAttribute("y", y); rect.setAttribute("width", w); rect.setAttribute("height", h);
        rect.setAttribute("fill", "url(#" + id + ")");
        img.getParentNode().replaceChild(rect, img);
        Element root = d.getDocumentElement();
        Element defs = null;
        for (Node c = root.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element && "defs".equals(c.getLocalName())) { defs = (Element) c; break; }
        if (defs == null) { defs = d.createElementNS(NS, "defs"); root.insertBefore(defs, root.getFirstChild()); }
        defs.appendChild(pat);
    }

    private static void collect(Element e, Map<String, Element> filters, List<Element> morphs) {
        String n = e.getLocalName();
        if ("filter".equals(n) && e.hasAttribute("id")) filters.put(e.getAttribute("id"), e);
        if ("feMorphology".equals(n)) morphs.add(e);
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) collect((Element) c, filters, morphs);
    }

    // ---- opacity ---------------------------------------------------------------------------

    private static double opacity(Element e) {
        double o = 1;
        String a = e.getAttribute("opacity");
        if (!a.isEmpty()) o *= num(a, 1);
        String st = e.getAttribute("style");
        int i = st.indexOf("opacity:");
        while (i >= 0) {
            if (i == 0 || st.charAt(i - 1) == ';' || st.charAt(i - 1) == ' ') {
                int j = st.indexOf(';', i);
                o *= num(st.substring(i + 8, j < 0 ? st.length() : j).trim(), 1);
                break;
            }
            i = st.indexOf("opacity:", i + 1);
        }
        return Math.max(0, Math.min(1, o));
    }

    private static void applyOpacity(Element e, double inherited, Map<String, Element> filters, Map<String, String> copies) {
        String n = e.getLocalName();
        if ("filter".equals(n)) return;
        double o = inherited * opacity(e);
        String fa = e.getAttribute("filter");
        if (o < 0.999 && o > 0.002 && fa.startsWith("url(#") && fa.endsWith(")")) {
            String id = fa.substring(5, fa.length() - 1);
            Element fl = filters.get(id);
            if (fl != null) {
                String key = id + "@" + String.format(Locale.ROOT, "%.4f", o);
                String copy = copies.get(key);
                if (copy == null) {
                    copy = id + "-jo" + copies.size();
                    copies.put(key, copy);
                    fl.getParentNode().insertBefore(opacityCopy(fl, copy, o), fl.getNextSibling());
                }
                e.setAttribute("filter", "url(#" + copy + ")");
            }
        }
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element) applyOpacity((Element) c, o, filters, copies);
    }

    private static Element opacityCopy(Element fl, String id, double o) {
        Element c = (Element) fl.cloneNode(true);
        c.setAttribute("id", id);
        Document d = c.getOwnerDocument();
        String sg = id + "-sg", sa = id + "-sa";
        List<Element> prims = new ArrayList<>();
        for (Node k = c.getFirstChild(); k != null; k = k.getNextSibling()) if (k instanceof Element) prims.add((Element) k);
        if (prims.isEmpty()) return c;
        boolean first = true;
        for (Element p : prims) {
            if (first && !p.hasAttribute("in") && takesInput(p)) p.setAttribute("in", "SourceGraphic");
            first = false;
            for (String at : new String[]{"in", "in2"}) {
                if (p.getAttribute(at).equals("SourceGraphic")) p.setAttribute(at, sg);
                else if (p.getAttribute(at).equals("SourceAlpha")) p.setAttribute(at, sa);
            }
            fixMergeNodes(p, sg, sa);
        }
        Element undo = d.createElementNS(NS, "feComponentTransfer");
        undo.setAttribute("in", "SourceGraphic");
        undo.setAttribute("result", sg);
        Element fa = d.createElementNS(NS, "feFuncA");
        fa.setAttribute("type", "linear");
        fa.setAttribute("slope", fmt(1 / o));
        undo.appendChild(fa);
        Element alpha = d.createElementNS(NS, "feColorMatrix");
        alpha.setAttribute("in", sg);
        alpha.setAttribute("type", "matrix");
        alpha.setAttribute("values", "0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  0 0 0 1 0");
        alpha.setAttribute("result", sa);
        c.insertBefore(alpha, prims.get(0));
        c.insertBefore(undo, alpha);
        Element last = prims.get(prims.size() - 1);
        String res = last.getAttribute("result");
        if (res.isEmpty()) { res = id + "-out"; last.setAttribute("result", res); }
        Element redo = d.createElementNS(NS, "feComponentTransfer");
        redo.setAttribute("in", res);
        Element fb = d.createElementNS(NS, "feFuncA");
        fb.setAttribute("type", "linear");
        fb.setAttribute("slope", fmt(o));
        redo.appendChild(fb);
        c.appendChild(redo);
        return c;
    }

    private static boolean takesInput(Element p) {
        String n = p.getLocalName();
        return !("feFlood".equals(n) || "feImage".equals(n) || "feTurbulence".equals(n) || "feMerge".equals(n));
    }

    private static void fixMergeNodes(Element p, String sg, String sa) {
        for (Node k = p.getFirstChild(); k != null; k = k.getNextSibling()) {
            if (!(k instanceof Element) || !"feMergeNode".equals(k.getLocalName())) continue;
            Element m = (Element) k;
            if (m.getAttribute("in").equals("SourceGraphic")) m.setAttribute("in", sg);
            else if (m.getAttribute("in").equals("SourceAlpha")) m.setAttribute("in", sa);
        }
    }

    // ---- morphology ------------------------------------------------------------------------

    private static void replaceMorphology(Element m, int[] seq) {
        Document d = m.getOwnerDocument();
        Node parent = m.getParentNode();
        String in = m.getAttribute("in");
        if (in.isEmpty()) {
            // implicit input: the previous primitive's result, or SourceGraphic for the first one
            Node prev = m.getPreviousSibling();
            while (prev != null && !(prev instanceof Element)) prev = prev.getPreviousSibling();
            if (prev == null) in = "SourceGraphic";
            else {
                Element pe = (Element) prev;
                if (pe.getAttribute("result").isEmpty()) pe.setAttribute("result", "jcm" + seq[0] + "_prev");
                in = pe.getAttribute("result");
            }
        }
        String result = m.getAttribute("result");
        boolean erode = "erode".equals(m.getAttribute("operator"));
        String[] r = m.getAttribute("radius").trim().split("[\\s,]+");
        double rx = num(r[0], 0);
        double ry = r.length > 1 ? num(r[1], rx) : rx;
        String id = "jcm" + (seq[0]++) + "_";
        List<Element> out = new ArrayList<>();
        String src = in;
        if (erode) {
            out.add(invert(d, in, id + "inv"));
            src = id + "inv";
        }
        // SVG morphology uses a rectangle (2 rx by 2 ry). It is separable, and a run of r pixels is built by doubling:
        // each step merges the input with copies shifted by +s and -s (s = 1, 2, 4, ... then the rest), so a radius of
        // r takes about 2 log2(r) copies per axis.
        String cur = src;
        int st = 0;
        for (int axis = 0; axis < 2; axis++) {
            double ra = axis == 0 ? rx : ry, done = 0, s = 1;
            while (ra - done > 1e-6) {
                double step = Math.min(s, ra - done);
                Element merge = d.createElementNS(NS, "feMerge");
                merge.appendChild(mergeNode(d, cur));
                for (int sign = -1; sign <= 1; sign += 2) {
                    String o = id + st + (sign < 0 ? "n" : "p");
                    Element off = d.createElementNS(NS, "feOffset");
                    off.setAttribute("in", cur);
                    off.setAttribute("dx", axis == 0 ? fmt(sign * step) : "0");
                    off.setAttribute("dy", axis == 1 ? fmt(sign * step) : "0");
                    off.setAttribute("result", o);
                    out.add(off);
                    merge.appendChild(mergeNode(d, o));
                }
                cur = id + st + "m";
                merge.setAttribute("result", cur);
                out.add(merge);
                st++;
                done += step;
                s *= 2;
            }
        }
        if (out.isEmpty() || !"feMerge".equals(out.get(out.size() - 1).getLocalName())) {
            // radius 0: pass the input through
            Element merge = d.createElementNS(NS, "feMerge");
            merge.appendChild(mergeNode(d, cur));
            cur = id + "m";
            merge.setAttribute("result", cur);
            out.add(merge);
        }
        if (erode) out.add(invert(d, cur, result.isEmpty() ? null : result));
        else if (!result.isEmpty()) out.get(out.size() - 1).setAttribute("result", result);
        for (Element x : out) parent.insertBefore(x, m);
        parent.removeChild(m);
    }

    private static Element invert(Document d, String in, String result) {
        Element t = d.createElementNS(NS, "feComponentTransfer");
        t.setAttribute("in", in);
        if (result != null) t.setAttribute("result", result);
        Element a = d.createElementNS(NS, "feFuncA");
        a.setAttribute("type", "table");
        a.setAttribute("tableValues", "1 0");
        t.appendChild(a);
        return t;
    }

    private static Element mergeNode(Document d, String in) {
        Element n = d.createElementNS(NS, "feMergeNode");
        n.setAttribute("in", in);
        return n;
    }

    private static double num(String s, double def) {
        try {
            s = s.trim();
            if (s.endsWith("%")) return Double.parseDouble(s.substring(0, s.length() - 1)) / 100;
            return Double.parseDouble(s);
        } catch (NumberFormatException e) { return def; }
    }

    private static String fmt(double v) {
        return Math.abs(v) < 1e-9 ? "0" : String.format(Locale.ROOT, "%.4f", v);
    }
}
