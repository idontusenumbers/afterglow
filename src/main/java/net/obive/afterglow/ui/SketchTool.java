package net.obive.afterglow.ui;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Sketch's own command line renderer (sketchtool, inside Sketch.app), used when Sketch is installed to draw
 * the Sketch export for the preview and the "Match with Fireworks" row.
 */
final class SketchTool {
    private static volatile Path found;
    private static volatile boolean searched;

    private SketchTool() { }

    /** sketchtool's path, or null when Sketch isn't installed (-Dfw.sketchtool=path overrides the search). */
    static Path find() {
        if (searched) return found;
        synchronized (SketchTool.class) {
            if (searched) return found;
            List<Path> c = new ArrayList<>();
            String own = System.getProperty("fw.sketchtool");
            if (own != null) c.add(Path.of(own));
            for (String app : apps()) {
                c.add(Path.of(app, "Contents/MacOS/sketchtool"));
                c.add(Path.of(app, "Contents/Resources/sketchtool/bin/sketchtool"));
            }
            for (Path p : c) if (Files.isRegularFile(p) && Files.isExecutable(p)) { found = p; break; }
            searched = true;
            return found;
        }
    }

    /** Sketch.app locations: the usual folders, then Spotlight. */
    private static List<String> apps() {
        List<String> a = new ArrayList<>();
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac")) return a;
        a.add("/Applications/Sketch.app");
        a.add(System.getProperty("user.home") + "/Applications/Sketch.app");
        try {
            Process p = new ProcessBuilder("mdfind", "kMDItemCFBundleIdentifier == 'com.bohemiancoding.sketch3'")
                .redirectErrorStream(true).start();
            byte[] o = p.getInputStream().readAllBytes();
            if (p.waitFor(5, TimeUnit.SECONDS)) {
                for (String l : new String(o).split("\n")) if (l.trim().endsWith(".app")) a.add(l.trim());
            } else p.destroyForcibly();
        } catch (IOException | InterruptedException e) {
            // no Spotlight
        }
        return a;
    }

    /**
     * Writes the conversion's Sketch export and has sketchtool draw the artboard of the page Fireworks
     * flattened: [0] at 1x (for the comparison), [1] at 2x (for the preview). Null when there is no such artboard.
     */
    static BufferedImage[] render(net.obive.afterglow.Conversion conv) throws IOException, InterruptedException {
        Path tool = find();
        if (tool == null) throw new IOException("Sketch is not installed");
        Path dir = Files.createTempDirectory("afterglow-sketch");
        try {
            net.obive.afterglow.sketch.SketchWriter sw = net.obive.afterglow.sketch.SketchWriter.of(conv.fw);
            sw.mode = conv.mode;
            Path file = dir.resolve("export.sketch");
            Files.write(file, sw.write(conv.baseName));
            String id = sw.flatArtboardId;
            if (id == null) return null;
            Path out = dir.resolve("png");
            Process p = new ProcessBuilder(tool.toString(), "export", "artboards", file.toString(), "--items=" + id,
                "--formats=png", "--scales=1,2", "--use-id-for-name=YES", "--overwriting=YES", "--output=" + out)
                .redirectErrorStream(true).start();
            byte[] log = p.getInputStream().readAllBytes();
            if (!p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("sketchtool took too long"); }
            File one = out.resolve(id + ".png").toFile(), two = out.resolve(id + "@2x.png").toFile();
            if (!one.isFile()) throw new IOException("sketchtool: " + new String(log).trim());
            return new BufferedImage[]{ImageIO.read(one), two.isFile() ? ImageIO.read(two) : null};
        } finally {
            try (var w = Files.walk(dir)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(q -> q.toFile().delete());
            }
        }
    }
}
