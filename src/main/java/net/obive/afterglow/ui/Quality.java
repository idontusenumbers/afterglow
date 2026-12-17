package net.obive.afterglow.ui;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Estimates how closely an export reproduces Fireworks' own picture of the page: the export is
 * drawn here and compared pixel by pixel with the flattened image saved in the PNG.
 */
final class Quality {
    /** A pixel "matches" when no channel differs by more than this (out of 255), both seen over white. */
    static final int TOLERANCE = 24;

    private Quality() { }

    /** Share (0..1) of the reference's pixels that the test image matches. */
    static double match(BufferedImage ref, BufferedImage test) {
        int w = ref.getWidth(), h = ref.getHeight();
        long same = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int a = overWhite(ref.getRGB(x, y));
                int b = x < test.getWidth() && y < test.getHeight() ? overWhite(test.getRGB(x, y)) : 0xffffff;
                if (Math.abs((a >> 16 & 255) - (b >> 16 & 255)) <= TOLERANCE
                        && Math.abs((a >> 8 & 255) - (b >> 8 & 255)) <= TOLERANCE
                        && Math.abs((a & 255) - (b & 255)) <= TOLERANCE) same++;
            }
        }
        return w * h == 0 ? 1 : same / (double) (w * h);
    }

    /** Non-premultiplied ARGB composited over white, as RGB. */
    static int overWhite(int argb) {
        int a = argb >>> 24;
        if (a == 255) return argb & 0xffffff;
        int r = (argb >> 16 & 255) * a / 255 + 255 - a;
        int g = (argb >> 8 & 255) * a / 255 + 255 - a;
        int b = (argb & 255) * a / 255 + 255 - a;
        return r << 16 | g << 8 | b;
    }

    /** The SVG as the app draws it (JSVG, with blend modes composited). */
    static BufferedImage renderSvg(String svg, int w, int h) throws IOException {
        return BlendPreview.prepare(svg).render(w, h);
    }

    /** Page 1 of a PDF, drawn at w x h. */
    /** Draws page 1 of a PDF w x h pixels (w < 0: at the page's own size, 1 pt = 1 px). */
    static BufferedImage renderPdf(Path pdf, int w, int h) throws IOException {
        try (PDDocument d = Loader.loadPDF(pdf.toFile())) {
            float pw = d.getPage(0).getMediaBox().getWidth();
            if (w < 0) return new PDFRenderer(d).renderImage(0, 1, ImageType.ARGB);
            BufferedImage im = new PDFRenderer(d).renderImage(0, w / Math.max(1f, pw), ImageType.ARGB);
            if (im.getWidth() == w && im.getHeight() == h) return im;
            BufferedImage fit = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = fit.createGraphics();
            g.drawImage(im, 0, 0, null);
            g.dispose();
            return fit;
        }
    }

    /** "97% match" text and level for a share of matching pixels. */
    static ResultGrid.Cell cell(double share, String suffix) {
        double pct = Math.floor(share * 1000) / 10;
        String t = (pct >= 99.95 ? "100" : pct % 1 == 0 ? String.valueOf((int) pct) : String.valueOf(pct)) + "% match" + suffix;
        ResultGrid.Level l = share >= 0.99 ? ResultGrid.Level.OK : share >= 0.9 ? ResultGrid.Level.APPROX : ResultGrid.Level.LOST;
        return new ResultGrid.Cell(l, t, share);
    }
}
