package net.obive.afterglow.ui;

import de.rototor.pdfbox.graphics2d.PdfBoxGraphics2DPaintApplier;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShading;

import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.MultipleGradientPaint;
import java.awt.Paint;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.TexturePaint;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;

/**
 * PDF paint support for the paints JSVG uses that pdfbox-graphics2d doesn't know: MaskedPaint (an SVG mask
 * or a partly transparent texture) and TransformedPaint (an SVG pattern). Those came out solid black in the
 * PDF (and in the PDF part of .ai files). They are drawn into a picture covering the shape being filled and
 * passed on as an image fill (TexturePaint) anchored on that area, so the result looks the same.
 */
final class PdfPaints extends PdfBoxGraphics2DPaintApplier {
    /** Height of the PdfBoxGraphics2D page: its image fills come out shifted by that much (mod the tile height). */
    private final double pageHeight;

    PdfPaints(double pageHeight) { this.pageHeight = pageHeight; }

    @Override
    public PDShading applyPaint(Paint p, PDPageContentStream cs, AffineTransform t, IPaintEnv env) throws IOException {
        if (known(p)) return super.applyPaint(p, cs, t, env);
        Shape s = env.getShapeToDraw();
        // Draw in the Graphics2D's own device space (what JSVG built its masks in), not the PDF's flipped one.
        TexturePaint tp = s == null ? null : picture(p, s, env.getGraphics2D().getTransform());
        return super.applyPaint(tp != null ? tp : new Color(0, 0, 0, 0), cs, t, env);
    }

    private static boolean known(Paint p) {
        return p instanceof Color || p instanceof GradientPaint || p instanceof MultipleGradientPaint || p instanceof TexturePaint
                || p.getClass().getName().startsWith("org.apache.pdfbox.");
    }

    /** Page-sized scratch picture, reused: JSVG's masked paints keep their mask in device coordinates. */
    private BufferedImage page;

    /** The paint drawn over the shape, as an image fill anchored on the shape's area in user space. */
    private TexturePaint picture(Paint p, Shape s, AffineTransform t) {
        Rectangle2D dev = t.createTransformedShape(s).getBounds2D();
        Rectangle px = new Rectangle((int) Math.floor(dev.getX()), (int) Math.floor(dev.getY()), 0, 0);
        px.add(Math.ceil(dev.getMaxX()), Math.ceil(dev.getMaxY()));
        px = px.intersection(new Rectangle(0, 0, 20000, 20000));
        if (px.width <= 0 || px.height <= 0) return null;
        int w = px.x + px.width, h = px.y + px.height;
        if (page == null || page.getWidth() < w || page.getHeight() < h)
            page = new BufferedImage(Math.max(w, page == null ? 0 : page.getWidth()), Math.max(h, page == null ? 0 : page.getHeight()), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = page.createGraphics();
        try {
            g.setComposite(java.awt.AlphaComposite.Clear);
            g.fillRect(px.x, px.y, px.width, px.height);
            g.setComposite(java.awt.AlphaComposite.SrcOver);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setClip(px);
            g.setTransform(t);
            g.setPaint(p);
            g.fill(s);
        } finally {
            g.dispose();
        }
        BufferedImage img = new BufferedImage(px.width, px.height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D c = img.createGraphics();
        c.drawImage(page.getSubimage(px.x, px.y, px.width, px.height), 0, 0, null);
        c.dispose();
        // The anchor is the picture's pixel area mapped back to user space (exact for scale + translate).
        // pdfbox-graphics2d's tiling pattern lands pageHeight lower (mod the tile height, measured), so the
        // anchor starts that much higher.
        try {
            Rectangle shifted = new Rectangle(px.x, (int) Math.round(px.y - pageHeight), px.width, px.height);
            Rectangle2D user = t.createInverse().createTransformedShape(shifted).getBounds2D();
            return new TexturePaint(img, user);
        } catch (NoninvertibleTransformException e) {
            return null;
        }
    }
}
