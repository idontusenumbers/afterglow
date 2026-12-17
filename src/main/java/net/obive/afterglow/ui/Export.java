package net.obive.afterglow.ui;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.parser.LoaderContext;
import com.github.weisj.jsvg.parser.SVGLoader;
import com.github.weisj.jsvg.view.FloatSize;
import com.github.weisj.jsvg.view.ViewBox;
import de.rototor.pdfbox.graphics2d.PdfBoxGraphics2D;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;

import java.awt.RenderingHints;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Writes a converted page as SVG or PDF, or the whole document as Illustrator, Sketch or Affinity. */
public final class Export {
    public enum Format {
        PNG("png", "Fireworks PNG (original)"), SVG("svg", "SVG image"), PDF("pdf", "PDF document"), AI("ai", "Illustrator document"),
        SKETCH("sketch", "Sketch / Figma document"), AFFINITY("af", "Affinity document", "AFFINITY"),
        /** Shown beside the .af icon in the Affinity column, not as a column of its own. */
        AFFINITY_SCRIPT("js", "Affinity script", "SCRIPT");
        public final String ext, description, label;
        Format(String ext, String description) { this(ext, description, ext.toUpperCase()); }
        Format(String ext, String description, String label) { this.ext = ext; this.description = description; this.label = label; }
        /** Formats written from the whole document rather than one page. */
        public boolean wholeDocument() { return this == SKETCH || this == AFFINITY || this == AFFINITY_SCRIPT || this == AI; }
    }

    private Export() { }

    /**
     * JSVG's font cache (FontResolver) is a plain HashMap shared by all documents, so two documents drawing text at
     * the same time can fail (ConcurrentModificationException). Renders of documents with text hold this lock.
     */
    static final Object JSVG_LOCK = new Object();

    /** The lock to hold while JSVG draws this SVG: the shared one if it has text, else a private one (no waiting). */
    static Object fontLock(String svg) { return svg.contains("<text") ? JSVG_LOCK : new Object(); }

    /** JSVG refuses documents with over 2,000 drawn elements; brush strokes and icon sheets go well past that. */
    private static final LoaderContext CONTEXT = LoaderContext.builder()
            .documentLimits(new com.github.weisj.jsvg.parser.DocumentLimits(
                    com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxNestingDepth(),
                    com.github.weisj.jsvg.parser.DocumentLimits.DEFAULT.maxUseNestingDepth(), 1_000_000))
            .build();

    public static SVGDocument load(String svg) throws IOException { return load(svg, false); }

    /** pdf: blend modes the PDF can't draw become Fireworks' picture of them (see JsvgCompat.rewriteForPdf). */
    static SVGDocument load(String svg, boolean pdf) throws IOException {
        String s = pdf ? JsvgCompat.rewriteForPdf(svg) : JsvgCompat.rewrite(svg);
        SVGDocument d = new SVGLoader().load(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)), null,
                CONTEXT);
        if (d == null) throw new IOException("The SVG could not be parsed for rendering.");
        return d;
    }

    public static void write(String svg, String title, Format f, Path out) throws IOException {
        if (f == Format.PNG) throw new IllegalArgumentException("the original is copied, not written");
        if (f.wholeDocument()) throw new IllegalArgumentException(f.description + " is written from the whole document: use writeDocument");
        if (f == Format.SVG) { Files.write(out, svg.getBytes(StandardCharsets.UTF_8)); return; }
        writePdf(svg, title, out);
    }

    /** Sketch and Affinity exports, which hold the whole document. */
    public static void writeDocument(net.obive.afterglow.Conversion conv, Format f, Path out) throws IOException {
        if (f == Format.AFFINITY) writeAffinity(conv, out);
        else if (f == Format.AFFINITY_SCRIPT) writeAffinityScript(conv, out);
        else if (f == Format.AI) writeAi(conv, out);
        else writeSketch(conv, out);
    }

    /**
     * The whole document as a native Affinity document (.af): artboards, layers, masks, blends, effects, text
     * and the Fireworks slices as Affinity export slices. It opens directly in Affinity.
     */
    public static void writeAffinity(net.obive.afterglow.Conversion conv, Path out) throws IOException {
        net.obive.afterglow.affinityscript.AffinityWriter aw = net.obive.afterglow.affinityscript.AffinityWriter.of(conv.fw);
        aw.mode(conv.mode);
        String base = out.getFileName().toString().replaceAll("(?i)\\.af$", "");
        Files.write(out, net.obive.afterglow.af.AffinityDirect.write(aw, base));
    }

    /**
     * The whole document as an Affinity script (the app's SCRIPT icon, the command line's --format affinity): run it
     * from Affinity's Scripting panel and it builds the document through Affinity's own API and saves an .af file on
     * the Desktop. Kept up to date as a fallback in case a future Affinity stops reading the direct .af.
     */
    public static void writeAffinityScript(net.obive.afterglow.Conversion conv, Path out) throws IOException {
        net.obive.afterglow.affinityscript.AffinityWriter aw = net.obive.afterglow.affinityscript.AffinityWriter.of(conv.fw);
        aw.mode(conv.mode);
        String base = out.getFileName().toString().replaceAll("(\\.affinity)?\\.js$", "");
        Files.write(out, aw.write(base));
    }

    /** The whole document (every page, frame and symbol) as a Sketch file, which Figma also opens. */
    public static void writeSketch(net.obive.afterglow.Conversion conv, Path out) throws IOException {
        net.obive.afterglow.sketch.SketchWriter sw = net.obive.afterglow.sketch.SketchWriter.of(conv.fw);
        sw.mode = conv.mode;
        Files.write(out, sw.write(conv.baseName));
    }

    /**
     * A native Illustrator document: Illustrator's own art stream (layers, groups, clipping groups, paths,
     * gradients, images, text as outlines) inside a PDF whose pages show every Fireworks page, which is how
     * Illustrator saves PDF-compatible .ai files. Illustrator opens the native data; other programs the PDF.
     */
    public static java.util.List<String> writeAi(net.obive.afterglow.Conversion conv, Path out) throws IOException {
        net.obive.afterglow.affinityscript.AffinityWriter aw = net.obive.afterglow.affinityscript.AffinityWriter.of(conv.fw);
        aw.mode(conv.mode);
        aw.forIllustrator();
        aw.svgRenderer(svg -> {
            try {
                SVGDocument d = load(svg);
                FloatSize sz = d.size();
                return Quality.renderSvg(svg, Math.max(1, Math.round(sz.width)), Math.max(1, Math.round(sz.height)));
            } catch (IOException ex) {
                return null;
            }
        });
        byte[] stream = net.obive.afterglow.ai.AiNative.stream(aw, conv.baseName);
        try (PDDocument pdf = new PDDocument()) {
            for (net.obive.afterglow.Conversion.Page p : conv.pages) addPage(pdf, p.pdfSvg());
            net.obive.afterglow.ai.AiFile.attach(pdf, stream);
            PDDocumentInformation info = pdf.getDocumentInformation();
            info.setTitle(conv.baseName);
            info.setCreator("Afterglow");
            pdf.save(out.toFile(), org.apache.pdfbox.pdfwriter.compress.CompressParameters.NO_COMPRESSION);
        }
        return aw.notes();
    }

    /** One PDF page showing the SVG, drawn as vectors through JSVG. */
    static void addPage(PDDocument pdf, String svg) throws IOException {
        SVGDocument d = load(svg, true);
        FloatSize sz = d.size();
        float w = Math.max(1, sz.width), h = Math.max(1, sz.height);
        PdfBoxGraphics2D g = new PdfBoxGraphics2D(pdf, w, h);
        g.setPaintApplier(new PdfPaints(h));
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(com.github.weisj.jsvg.renderer.SVGRenderingHints.KEY_IMAGE_ANTIALIASING,
                    com.github.weisj.jsvg.renderer.SVGRenderingHints.VALUE_IMAGE_ANTIALIASING_OFF);
            synchronized (fontLock(svg)) { d.render(null, g, new ViewBox(0, 0, w, h)); }
        } finally {
            g.dispose();
        }
        PDPage page = new PDPage(new PDRectangle(w, h));
        pdf.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
            cs.drawForm(g.getXFormObject());
        }
    }

    /**
     * Renders the SVG through JSVG onto a PDF Graphics2D, so shapes, gradients and text stay vector.
     * Effects JSVG has to rasterise (filters, some blend modes) become embedded images.
     */
    public static void writePdf(String svg, String title, Path out) throws IOException {
        SVGDocument d = load(svg, true);
        FloatSize sz = d.size();
        float w = Math.max(1, sz.width), h = Math.max(1, sz.height);
        try (PDDocument pdf = new PDDocument()) {
            PdfBoxGraphics2D g = new PdfBoxGraphics2D(pdf, w, h);
            g.setPaintApplier(new PdfPaints(h));
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                // JSVG draws <image> as a TexturePaint fill unless image antialiasing is off, and PDFBox
                // anchors that pattern at the page origin (bitmaps came out tiled). Off = plain drawImage.
                g.setRenderingHint(com.github.weisj.jsvg.renderer.SVGRenderingHints.KEY_IMAGE_ANTIALIASING,
                        com.github.weisj.jsvg.renderer.SVGRenderingHints.VALUE_IMAGE_ANTIALIASING_OFF);
                synchronized (fontLock(svg)) { d.render(null, g, new ViewBox(0, 0, w, h)); }
            } finally {
                g.dispose();
            }
            PDPage page = new PDPage(new PDRectangle(w, h));
            pdf.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                cs.drawForm(g.getXFormObject());
            }
            PDDocumentInformation info = pdf.getDocumentInformation();
            info.setTitle(title);
            info.setCreator("Afterglow");
            pdf.save(out.toFile());
        }
    }
}
