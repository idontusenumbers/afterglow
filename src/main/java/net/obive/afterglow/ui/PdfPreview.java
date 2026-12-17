package net.obive.afterglow.ui;

import com.github.weisj.jsvg.view.FloatSize;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.RenderDestination;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;

/** The exported PDF's first page, drawn by PDFBox at whatever size the preview needs. */
final class PdfPreview implements VectorContent {
    private final PDDocument doc;
    private final PDFRenderer renderer;
    private final FloatSize size;

    PdfPreview(byte[] pdf) throws IOException {
        doc = Loader.loadPDF(pdf);
        renderer = new PDFRenderer(doc);
        PDRectangle box = doc.getPage(0).getMediaBox();
        size = new FloatSize(box.getWidth(), box.getHeight());
    }

    @Override public FloatSize size() { return size; }

    @Override public synchronized BufferedImage render(int fullW, int fullH, int x, int y, int w, int h) {
        BufferedImage out = new BufferedImage(Math.max(1, w), Math.max(1, h), BufferedImage.TYPE_INT_ARGB_PRE);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.translate(-x, -y);
        g.clipRect(x, y, w, h);
        try {
            renderer.renderPageToGraphics(0, g, fullW / size.width, fullH / size.height, RenderDestination.VIEW);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            g.dispose();
        }
        return out;
    }

    synchronized void close() {
        try { doc.close(); } catch (IOException ignored) { }
    }
}
