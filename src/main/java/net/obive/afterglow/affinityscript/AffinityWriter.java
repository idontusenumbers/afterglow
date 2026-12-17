package net.obive.afterglow.affinityscript;

import net.obive.afterglow.Json;
import net.obive.afterglow.fireworks.FireworksPng;
import net.obive.afterglow.sketch.SketchWriter;
import net.obive.afterglow.svg.SvgConverter;

import javax.imageio.ImageIO;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import static net.obive.afterglow.Json.obj;

/**
 * Writes an Affinity script (JavaScript for Affinity by Canva's Scripts panel) that builds the Fireworks
 * document natively in Affinity and saves it as an .af file on the Desktop.
 *
 * <p>Affinity's own file format is closed, so the document is built by Affinity itself: the script holds
 * the converter's design-tool model (the same one the Sketch export uses, plus Affinity extras) and a small
 * runtime that turns it into artboards, layers, curves with several fills and strokes (inside / centre /
 * outside), gradients, live layer effects, blend modes, editable text and images.
 */
public final class AffinityWriter {
    private final SketchWriter sketch;

    public AffinityWriter(SketchWriter sketch) {
        this.sketch = sketch;
        sketch.forAffinity = true;
    }

    public static AffinityWriter of(FireworksPng fw) throws IOException {
        return new AffinityWriter(SketchWriter.of(fw));
    }

    public List<String> notes() { return sketch.notes; }

    /**
     * Fireworks' flattened image fitted in {@code max} pixels, as a PNG for the document thumbnail (Finder,
     * Quick Look); null when it can't be read.
     */
    public byte[] thumbnail(int max) {
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(sketch.flatPng()));
            if (src == null) return null;
            double k = Math.min(1, max / (double) Math.max(src.getWidth(), src.getHeight()));
            int w = Math.max(1, (int) Math.round(src.getWidth() * k)), h = Math.max(1, (int) Math.round(src.getHeight() * k));
            BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = out.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY);
            Image scaled = k < 1 ? src.getScaledInstance(w, h, Image.SCALE_AREA_AVERAGING) : src;
            g.drawImage(scaled, 0, 0, w, h, null);
            g.dispose();
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            ImageIO.write(out, "png", o);
            return o.toByteArray();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public void mode(SvgConverter.Mode m) { sketch.mode = m; }

    /** Draws an SVG at its own size (Illustrator export: art for live effects Fireworks stored no render of). */
    public void svgRenderer(java.util.function.Function<String, java.awt.image.BufferedImage> r) { sketch.svgRenderer = r; }

    /**
     * Builds the model for Illustrator instead: only Illustrator's blend modes stay native; bitmap masks become
     * opacity masks; effects become "_aiEffects" (Illustrator live effects) where Illustrator has them.
     */
    public void forIllustrator() {
        sketch.nativeBlends = new java.util.HashSet<>(java.util.List.of("Normal", "Multiply", "Screen", "Overlay", "SoftLight",
            "HardLight", "ColourDodge", "Darken", "Lighten", "Difference", "Exclusion", "Hue", "Saturation", "Colour", "Luminosity"));
        sketch.nativeBitmapMasks = true;   // Illustrator opacity masks
        sketch.nativeEffects = false;
        sketch.nativeAdjust = false;
        sketch.illustratorEffects = true;
        model = null;
    }

    public String summary() { return sketch.summary(); }

    /** The design-tool model the script is built from (pages with artboards and layers), for the direct .af writer. */
    public List<Map<String, Object>> model(String baseName) throws IOException {
        // Built once: building it again would repeat notes and counts, and symbol masters are shared state.
        if (model == null || !baseName.equals(modelName)) { model = sketch.model(baseName); modelName = baseName; }
        return model;
    }
    private List<Map<String, Object>> model;
    private String modelName;

    /** Bitmaps referenced by the model, as PNG bytes by reference. */
    public Map<String, byte[]> images() throws IOException { return sketch.images(); }

    /** Adds a note to the conversion notes. */
    public void note(String s) { sketch.notes.add(s); }

    @SuppressWarnings("unchecked")
    public byte[] write(String baseName) throws IOException {
        List<Map<String, Object>> pages = sketch.model(baseName);
        Map<String, Object> masters = new LinkedHashMap<>();
        for (Map<String, Object> p : pages)
            for (Object o : (List<Object>) p.get("layers")) {
                Map<String, Object> l = (Map<String, Object>) o;
                if ("symbolMaster".equals(l.get("_class"))) masters.put((String) l.get("symbolID"), l);
            }
        Map<String, Object> images = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : sketch.images().entrySet()) {
            BufferedImage bi = ImageIO.read(new ByteArrayInputStream(e.getValue()));
            if (bi == null) continue;
            int w = bi.getWidth(), h = bi.getHeight();
            int[] argb = bi.getRGB(0, 0, w, h, null, 0, w);
            byte[] rgba = new byte[w * h * 4];
            for (int i = 0; i < argb.length; i++) {
                int c = argb[i];
                rgba[i * 4] = (byte) (c >> 16);
                rgba[i * 4 + 1] = (byte) (c >> 8);
                rgba[i * 4 + 2] = (byte) c;
                rgba[i * 4 + 3] = (byte) (c >>> 24);
            }
            ByteArrayOutputStream z = new ByteArrayOutputStream();
            try (DeflaterOutputStream d = new DeflaterOutputStream(z, new Deflater(9))) { d.write(rgba); }
            images.put(e.getKey(), obj("w", w, "h", h, "z", Base64.getEncoder().encodeToString(z.toByteArray())));
        }
        Map<String, Object> model = obj("name", baseName, "save", baseName + ".af", "pages", pages, "masters", masters, "images", images);
        StringBuilder b = new StringBuilder();
        b.append("// ").append(baseName).append(": Fireworks document for Affinity, written by Afterglow.\n");
        b.append("// Run it from Affinity's Scripts panel (Window > Scripting). It builds the document and, when scripts\n");
        b.append("// may use the file system (Affinity Settings), saves it as \"").append(baseName).append(".af\" on the Desktop.\n");
        b.append("'use strict';\n");
        b.append("const FW = ").append(Json.write(model)).append(";\n");
        b.append(runtime());
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** An export slice in document (spread) pixels, laid out the way the script lays out artboards. */
    public static final class Slice {
        public final String name; public final double x0, y0, x1, y1;
        Slice(String name, double x0, double y0, double x1, double y1) { this.name = name; this.x0 = x0; this.y0 = y0; this.x1 = x1; this.y1 = y1; }
    }

    /**
     * The document's slices with their place on the Affinity spread. Pages are stacked top to bottom with a
     * 100 px gap and each artboard keeps its own x, exactly as affinity-runtime.js builds the document.
     */
    @SuppressWarnings("unchecked")
    public List<Slice> slices(String baseName) throws IOException {
        List<Slice> out = new java.util.ArrayList<>();
        double y = 0;
        for (Map<String, Object> p : model(baseName)) {
            double h = 0;
            for (Object o : (List<Object>) p.get("layers")) {
                Map<String, Object> ab = (Map<String, Object>) o;
                if (!"artboard".equals(ab.get("_class"))) continue; // symbol masters hold no slices of the page
                Map<String, Object> f = (Map<String, Object>) ab.get("frame");
                double ax = num(f, "x"), ay = y + num(f, "y");
                collectSlices((List<Object>) ab.get("layers"), ax, ay, out);
                h = Math.max(h, num(f, "y") + num(f, "height"));
            }
            y += h + 100;
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void collectSlices(List<Object> layers, double ox, double oy, List<Slice> out) {
        if (layers == null) return;
        for (Object o : layers) {
            Map<String, Object> l = (Map<String, Object>) o;
            Map<String, Object> f = (Map<String, Object>) l.get("frame");
            double x = ox + (f == null ? 0 : num(f, "x")), y = oy + (f == null ? 0 : num(f, "y"));
            if ("slice".equals(l.get("_class")) && f != null) {
                String n = l.get("name") instanceof String ? (String) l.get("name") : "slice";
                out.add(new Slice(n, x, y, x + num(f, "width"), y + num(f, "height")));
            } else if ("group".equals(l.get("_class"))) {
                collectSlices((List<Object>) l.get("layers"), x, y, out);
            }
        }
    }

    private static double num(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof Number ? ((Number) v).doubleValue() : 0;
    }

    private static String runtime() throws IOException {
        try (InputStream in = AffinityWriter.class.getResourceAsStream("affinity-runtime.js")) {
            if (in == null) throw new IOException("affinity-runtime.js is missing from the build");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
