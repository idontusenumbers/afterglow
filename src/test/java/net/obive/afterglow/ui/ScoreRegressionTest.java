package net.obive.afterglow.ui;

import net.obive.afterglow.Conversion;
import net.obive.afterglow.svg.SvgConverter;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Converts every sample in test-files/fireworks/generated, draws the SVG (hybrid and vector mode) and the PDF here, and scores each against
 * Fireworks' own flattened image (mean difference per channel, 0..255, lower is better).
 *
 * <p>Scores are kept in test-files/scores/&lt;os&gt;.tsv (one file per OS, since installed fonts change
 * the numbers). The test fails if any score gets worse than the saved one (by more than {@link #SLACK}).
 * If nothing got worse, improved and new scores are written back to the file.
 *
 * <p>Options: -Dfw.samples=DIR (sample folder), -Dfw.scores=FILE (score file),
 * -Dfw.scores.reset=true (overwrite the record with this run's scores and pass),
 * -Dfw.score.threads=N (files scored at once; default one per processor; Gradle: -Pfw.score.threads=N).
 */
class ScoreRegressionTest {
    /** Allowed noise before a change counts as worse. */
    static final double SLACK = 0.02;
    /** Score columns: SVG (hybrid, the default), PDF, and SVG in vector mode (no cached renders). */
    static final String[] COLS = {"SVG", "PDF", "Vector"};

    /** Kept so JSVG's CSS warnings stay off while scoring. */
    private static final java.util.logging.Logger JSVG_LOG = java.util.logging.Logger.getLogger("com.github.weisj");

    @Test
    void scoresDoNotGetWorse() throws IOException {
        JSVG_LOG.setLevel(java.util.logging.Level.OFF);
        Path root = projectRoot();
        Path samples = Paths.get(System.getProperty("fw.samples", root.resolve("test-files/fireworks/generated").toString()));
        Path record = Paths.get(System.getProperty("fw.scores", root.resolve("test-files/scores/" + os() + ".tsv").toString()));
        if (!Files.isDirectory(samples)) {
            System.out.println("ScoreRegressionTest: no samples at " + samples + "; skipped.");
            return;
        }
        Map<String, double[]> saved = read(record);
        Map<String, double[]> now = new TreeMap<>();
        List<String> worse = new ArrayList<>(), better = new ArrayList<>();
        boolean added = false;
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(samples, "*.png")) {
            for (Path p : ds) files.add(p);
        }
        // name-frames/ folders hold Fireworks' own exports of single frames ("name-frameN.png"): plain PNGs, scored
        // against frame N of name.png. They live apart so the samples folder only holds files the converter opens.
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(samples, d -> Files.isDirectory(d) && d.getFileName().toString().endsWith("frames"))) {
            for (Path dir : dirs)
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*-frame*.png")) {
                    for (Path p : ds) files.add(p);
                }
        }
        files.sort(null);
        // Score several files at once (-Dfw.score.threads=N, default: one per processor).
        int threads = Math.max(1, Integer.getInteger("fw.score.threads", Runtime.getRuntime().availableProcessors()));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        List<java.util.concurrent.Future<double[]>> jobs = new ArrayList<>();
        for (Path p : files) jobs.add(pool.submit(() -> score(p)));
        pool.shutdown();
        java.io.PrintStream err = System.err;
        System.setErr(new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));   // PDF exporter chatter
        try {
            // Mean difference from Fireworks' own flattened image, 0-255 per channel: lower is better.
            System.out.printf(Locale.ROOT, "%8s %8s %8s  %s%n", COLS[0], COLS[1], COLS[2], "File");
            for (int k = 0; k < files.size(); k++) {
                String name = files.get(k).getFileName().toString();
                double[] s;
                try {
                    s = jobs.get(k).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    pool.shutdownNow();
                    throw new IOException("interrupted", e);
                } catch (java.util.concurrent.ExecutionException e) {
                    s = new double[] {Double.NaN, Double.NaN, Double.NaN};
                }
                if (s == null) continue;
                now.put(name, s);
                double[] old = saved.get(name);
                for (int i = 0; i < COLS.length; i++) {
                    String what = String.format(Locale.ROOT, "%s %s: %.3f -> %.3f", name, COLS[i],
                            old == null ? Double.NaN : old[i], s[i]);
                    if (old == null || Double.isNaN(old[i])) { if (!Double.isNaN(s[i])) added = true; continue; }
                    if (Double.isNaN(s[i]) || s[i] > old[i] + SLACK) worse.add(what);
                    else if (s[i] < old[i] - SLACK) better.add(what);
                }
                System.out.printf(Locale.ROOT, "%8.3f %8.3f %8.3f  %s%n", s[0], s[1], s[2], name);
            }
        } finally {
            System.setErr(err);
        }
        for (String b : better) System.out.println("better: " + b);
        boolean reset = Boolean.getBoolean("fw.scores.reset");
        if (!worse.isEmpty() && !reset) {
            fail(worse.size() + " score(s) got worse (record " + record + "):\n  " + String.join("\n  ", worse));
        }
        // Keep the best score seen for each file (and files no longer present).
        Map<String, double[]> merged = new TreeMap<>(saved);
        for (Map.Entry<String, double[]> e : now.entrySet()) {
            double[] old = reset ? null : merged.get(e.getKey()), s = e.getValue().clone();
            if (old != null) for (int i = 0; i < COLS.length; i++) if (!Double.isNaN(old[i]) && !(s[i] < old[i] - SLACK)) s[i] = old[i];
            merged.put(e.getKey(), s);
        }
        if (reset || !merged.keySet().equals(saved.keySet()) || !better.isEmpty() || added) write(record, merged);
    }

    /** {SVG, PDF} mean difference, or null if the file has no flattened image to compare against. */
    static double[] score(Path png) {
        // "name-frames/name-frameN.png" is Fireworks' own export of frame N of "name.png": score that frame against it.
        java.util.regex.Matcher fm = java.util.regex.Pattern.compile("(.+)-frame(\\d+)\\.png").matcher(png.getFileName().toString());
        Path source = png;
        SvgConverter.Options opt = new SvgConverter.Options();
        BufferedImage ref = null;
        Path whole = png.getParent() == null || png.getParent().getParent() == null ? null : png.getParent().getParent().resolve(fm.matches() ? fm.group(1) + ".png" : "");
        if (fm.matches() && whole != null && Files.isRegularFile(whole)) {
            source = whole;
            opt.frame = Integer.parseInt(fm.group(2)) - 1;
            try { ref = javax.imageio.ImageIO.read(png.toFile()); } catch (IOException e) { return null; }
        }
        Conversion c;
        try {
            c = Conversion.run(source, opt);
        } catch (Exception e) {
            // A plain PNG export (no Fireworks data) is not a sample.
            if (e instanceof net.obive.afterglow.NotFireworksException) return null;
            return new double[] {Double.NaN, Double.NaN, Double.NaN};
        }
        if (ref == null) ref = c.flattened;
        Conversion.Page page = null;
        for (Conversion.Page p : c.pages) if (p.showsFlattened) { page = p; break; }
        if (fm.matches() && !c.pages.isEmpty()) page = c.pages.get(0);
        if (ref == null || page == null) return null;
        int w = ref.getWidth(), h = ref.getHeight();
        double svg = Double.NaN, pdf = Double.NaN;
        try {
            svg = meanDiff(ref, Quality.renderSvg(page.svg, w, h));
        } catch (Exception | Error ignored) { }
        try {
            Path tmp = Files.createTempFile("fwscore", ".pdf");
            try {
                Export.writePdf(page.pdfSvg(), page.title, tmp);
                pdf = meanDiff(ref, Quality.renderPdf(tmp, w, h));
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (Exception | Error ignored) { }
        double vec = Double.NaN;
        try {
            SvgConverter.Options vo = new SvgConverter.Options();
            vo.mode = SvgConverter.Mode.VECTOR;
            vo.frame = opt.frame;
            Conversion cv = Conversion.run(source, vo);
            Conversion.Page vp = null;
            for (Conversion.Page p : cv.pages) if (p.showsFlattened) { vp = p; break; }
            if (fm.matches() && !cv.pages.isEmpty()) vp = cv.pages.get(0);
            if (vp != null) vec = meanDiff(ref, Quality.renderSvg(vp.svg, w, h));
        } catch (Exception | Error ignored) { }
        return new double[] {svg, pdf, vec};
    }

    /** Mean absolute difference per channel (0..255), both images seen over white. */
    static double meanDiff(BufferedImage ref, BufferedImage test) {
        int w = ref.getWidth(), h = ref.getHeight();
        long sum = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int a = Quality.overWhite(ref.getRGB(x, y));
                int b = x < test.getWidth() && y < test.getHeight() ? Quality.overWhite(test.getRGB(x, y)) : 0xffffff;
                sum += Math.abs((a >> 16 & 255) - (b >> 16 & 255)) + Math.abs((a >> 8 & 255) - (b >> 8 & 255))
                        + Math.abs((a & 255) - (b & 255));
            }
        }
        return w * h == 0 ? 0 : sum / (3.0 * w * h);
    }

    static Map<String, double[]> read(Path f) throws IOException {
        Map<String, double[]> m = new TreeMap<>();
        if (!Files.exists(f)) return m;
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            String[] t = line.split("\t");
            if (t.length < 3 || t[0].equals("File")) continue;
            m.put(t[0], new double[] {parse(t[1]), parse(t[2]), t.length > 3 ? parse(t[3]) : Double.NaN});
        }
        return m;
    }

    static void write(Path f, Map<String, double[]> m) throws IOException {
        StringBuilder sb = new StringBuilder("File\t" + String.join("\t", COLS) + "\n");
        for (Map.Entry<String, double[]> e : m.entrySet()) {
            sb.append(e.getKey());
            for (int i = 0; i < COLS.length; i++) sb.append('\t').append(fmt(i < e.getValue().length ? e.getValue()[i] : Double.NaN));
            sb.append('\n');
        }
        Files.createDirectories(f.toAbsolutePath().getParent());
        Files.write(f, sb.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("ScoreRegressionTest: updated " + f);
    }

    private static double parse(String s) {
        try { return Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return Double.NaN; }
    }

    private static String fmt(double d) {
        return Double.isNaN(d) ? "-" : String.format(Locale.ROOT, "%.3f", d);
    }

    private static String os() {
        String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return n.contains("mac") ? "mac" : n.contains("win") ? "windows" : "linux";
    }

    /** Gradle runs tests in the project folder; fall back to the working directory. */
    private static Path projectRoot() {
        String d = System.getProperty("fw.projectDir");
        return Paths.get(d != null ? d : System.getProperty("user.dir"));
    }
}
