package net.obive.afterglow.ui;

import net.obive.afterglow.Conversion;

import java.util.List;
import java.util.Map;

/**
 * How much of an export stays editable: the share of visible objects written as real shapes, text and
 * images rather than as Fireworks' own picture of the object. Text written as outlines (PDF, Illustrator)
 * counts half: its shapes can be edited, its words can't.
 */
final class Editability {
    private Editability() { }

    /** Share for the SVG (or, with outlinedText, the PDF) of one page, from the converter's counts. */
    static double page(Conversion.Page p, boolean outlinedText) {
        Map<String, Integer> s = p.stats;
        int total = s.getOrDefault("paths", 0) + s.getOrDefault("text", 0) + s.getOrDefault("bitmaps", 0)
                + s.getOrDefault("symbol instances", 0);
        if (total == 0) return 1;
        double pictures = s.getOrDefault("objects drawn from cached render", 0) + s.getOrDefault("objects taken from the flattened image", 0);
        double text = Math.max(0, s.getOrDefault("text", 0) - pictures);
        double editable = total - pictures - (outlinedText ? text / 2 : 0);
        return clamp(editable / total);
    }

    /** Share for a design-tool model (Sketch, Affinity, Illustrator): every visible object of the document. */
    static double model(List<Map<String, Object>> pages, boolean outlinedText) {
        double[] t = new double[2]; // editable weight, total
        for (Map<String, Object> pg : pages) walk(pg.get("layers"), outlinedText, t);
        return t[1] == 0 ? 1 : clamp(t[0] / t[1]);
    }

    @SuppressWarnings("unchecked")
    private static void walk(Object layers, boolean outlinedText, double[] t) {
        if (!(layers instanceof List)) return;
        for (Object o : (List<Object>) layers) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> l = (Map<String, Object>) o;
            if (Boolean.FALSE.equals(l.get("isVisible"))) continue; // hidden editable copies and hidden layers
            String cls = String.valueOf(l.get("_class"));
            switch (cls) {
                case "bitmap": {
                    String name = String.valueOf(l.get("name"));
                    boolean picture = name.startsWith("Fireworks render") || name.startsWith("Fireworks result");
                    t[0] += picture ? 0 : 1; t[1]++;
                    break;
                }
                case "text": t[0] += outlinedText && !net.obive.afterglow.ai.AiNative.editable(l) ? 0.5 : 1; t[1]++; break;
                case "shapePath": case "rectangle": case "oval": case "triangle": case "polygon": case "star":
                case "shapeGroup": case "symbolInstance":
                    t[0]++; t[1]++; break;
                case "slice": break;
                default: walk(l.get("layers"), outlinedText, t); // pages, artboards, symbol masters, groups
            }
        }
    }

    static ResultGrid.Cell cell(double share, String suffix) {
        int pct = (int) Math.floor(share * 100 + 1e-9);
        ResultGrid.Level l = share >= 0.9 ? ResultGrid.Level.OK : share >= 0.6 ? ResultGrid.Level.APPROX : ResultGrid.Level.LOST;
        return new ResultGrid.Cell(l, pct + "% editable" + suffix, share);
    }

    /** All seven cells of the row (Original first). */
    static ResultGrid.Cell[] cells(Conversion conv, Conversion.Page p) {
        ResultGrid.Cell[] out = new ResultGrid.Cell[7];
        out[0] = new ResultGrid.Cell(ResultGrid.Level.INFO, "the Fireworks file");
        out[1] = cell(page(p, false), "");
        out[2] = cell(page(p, true), "");
        out[3] = modelCell(conv, Export.Format.AI, "");
        out[4] = modelCell(conv, Export.Format.SKETCH, "");
        out[5] = modelCell(conv, Export.Format.AFFINITY, "");
        out[6] = out[5]; // the script builds the same model through Affinity's API
        return out;
    }

    private static ResultGrid.Cell modelCell(Conversion conv, Export.Format f, String suffix) {
        boolean illustrator = f == Export.Format.AI, affinity = f == Export.Format.AFFINITY;
        try {
            List<Map<String, Object>> pages;
            if (illustrator || affinity) {
                net.obive.afterglow.affinityscript.AffinityWriter aw = net.obive.afterglow.affinityscript.AffinityWriter.of(conv.fw);
                aw.mode(conv.mode);
                if (illustrator) aw.forIllustrator();
                pages = aw.model(conv.baseName);
            } else {
                net.obive.afterglow.sketch.SketchWriter sw = net.obive.afterglow.sketch.SketchWriter.of(conv.fw);
                sw.mode = conv.mode;
                pages = sw.model(conv.baseName);
            }
            return cell(model(pages, illustrator), suffix);
        } catch (Exception | Error e) {
            return new ResultGrid.Cell(ResultGrid.Level.INFO, "could not be measured");
        }
    }

    private static double clamp(double v) { return Math.max(0, Math.min(1, v)); }
}
