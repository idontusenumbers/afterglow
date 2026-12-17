package net.obive.afterglow;

import net.obive.afterglow.affinityscript.AffinityWriter;
import net.obive.afterglow.fireworks.Dump;
import net.obive.afterglow.fireworks.FireworksPng;
import net.obive.afterglow.sketch.SketchWriter;
import net.obive.afterglow.svg.SvgConverter;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Command line entry point. With no arguments it opens the window (Gradle build). */
public final class Main {
    private static final String USAGE = String.join("\n",
            "Usage: afterglow [options] INPUT... [-o OUTPUT]",
            "       afterglow INPUT.png OUTPUT.ext        (one file; the format comes from the extension)",
            "       afterglow                              (no arguments: open the window, Gradle build only)",
            "",
            "Converts Macromedia/Adobe Fireworks PNG files (with their editable layers) to SVG, PDF,",
            "Illustrator, Sketch/Figma and Affinity. INPUT is a Fireworks PNG or a folder of them.",
            "",
            "Output:",
            "  -o, --output PATH          the output file (one input, one format), or the folder to write to.",
            "                             Default: next to each input, named after it.",
            "  -f, --format LIST          one or more of svg, pdf, ai, sketch, af, affinity, separated by commas",
            "                             (default: from OUTPUT's extension, else svg).",
            "                               svg      SVG, one file per page (name-page2.svg, ...)",
            "                               pdf      PDF, one file per page (Gradle build)",
            "                               ai       native Illustrator document, all pages (Gradle build)",
            "                               sketch   Sketch document, also opens in Figma",
            "                               af       Affinity document written directly (Gradle build)",
            "                               affinity script (.js) for Affinity's Scripts panel that builds the .af",
            "  --report FILE              write the conversion notes to FILE",
            "  -q, --quiet                print only errors",
            "",
            "Conversion:",
            "  --mode hybrid|vector|raster  hybrid (default): vector objects, using Fireworks' cached render only",
            "                             for effects the format cannot express. vector: never use cached renders.",
            "                             raster: always use them.",
            "  --frame N                  frame to convert (1-based, default 1)",
            "  --animate                  SVG: keep all frames and play them (frame delays and loop count)",
            "  --paths-only               SVG: write every shape as <path> (no rect/ellipse/polygon/line)",
            "  --preview-layer            SVG: add the flattened PNG as a hidden bottom layer, for comparison",
            "  --blend CODE=MODE          map a Fireworks blend code to a CSS mix-blend-mode",
            "",
            "Other:",
            "  --affinity-slices DOC.af   add INPUT's slices, as export slices, to DOC.af (the document the",
            "                             Affinity script saved); writes DOC-slices.af, or OUTPUT (Gradle build)",
            "  --dump FILE                write the decoded Fireworks object tree as text (for research)",
            "  -h, --help                 show this help",
            "",
            "Exit status: 0 when every file converted, 1 when any failed, 2 for a usage error.");

    private static final List<String> FORMATS = List.of("svg", "pdf", "ai", "sketch", "af", "affinity");

    private Main() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("--gui")) {
            // The window lives in net.obive.afterglow.ui (Gradle build only); the plain javac build is command-line only.
            try {
                Class.forName("net.obive.afterglow.ui.App").getMethod("main", String[].class)
                        .invoke(null, (Object) (args.length == 0 ? args : java.util.Arrays.copyOfRange(args, 1, args.length)));
                return;
            } catch (ClassNotFoundException e) {
                System.err.println(USAGE);
                System.exit(2);
            }
        }
        // No window: headless keeps macOS from adding a Dock icon (and taking focus) while fonts and images load.
        if (System.getProperty("java.awt.headless") == null) System.setProperty("java.awt.headless", "true");
        System.exit(run(args));
    }

    /** Runs the command line; returns the exit status. */
    static int run(String[] args) {
        Cli c = new Cli();
        List<String> positional = new ArrayList<>();
        try {
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "-o": case "--output": {
                        String o = value(args, ++i, a);
                        c.output = Paths.get(o);
                        c.outputIsFolder = o.endsWith("/") || o.endsWith(java.io.File.separator);
                        break;
                    }
                    case "-f": case "--format":
                        for (String f : value(args, ++i, a).toLowerCase(Locale.ROOT).split(",")) {
                            f = f.trim();
                            if (f.equals("js")) f = "affinity";
                            if (!FORMATS.contains(f)) throw new IllegalArgumentException("unknown format: " + f);
                            c.formats.add(f);
                        }
                        break;
                    case "--mode":
                        try { c.opt.mode = SvgConverter.Mode.valueOf(value(args, ++i, a).toUpperCase(Locale.ROOT)); }
                        catch (IllegalArgumentException e) { throw new IllegalArgumentException("--mode takes hybrid, vector or raster"); }
                        break;
                    case "--animate": c.opt.animate = true; break;
                    case "--paths-only": c.opt.nativeShapes = false; break;
                    case "--frame": c.opt.frame = Math.max(0, number(value(args, ++i, a), a) - 1); break;
                    case "--preview-layer": c.opt.previewLayer = true; break;
                    case "--report": c.report = Paths.get(value(args, ++i, a)); break;
                    case "--dump": c.dump = Paths.get(value(args, ++i, a)); break;
                    case "--affinity-slices": c.afSlices = Paths.get(value(args, ++i, a)); break;
                    case "-q": case "--quiet": c.quiet = true; break;
                    case "--blend": {
                        String[] kv = value(args, ++i, a).split("=", 2);
                        if (kv.length != 2) throw new IllegalArgumentException("--blend takes CODE=MODE");
                        c.opt.blend.put(number(kv[0], a), kv[1]);
                        break;
                    }
                    case "-h": case "--help": System.out.println(USAGE); return 0;
                    default:
                        if (a.startsWith("-") && a.length() > 1) throw new IllegalArgumentException("unknown option: " + a);
                        positional.add(a);
                }
            }
            // The original two-argument form: "input.png output.svg".
            if (c.output == null && positional.size() == 2 && !isPng(positional.get(1)) && !Files.isDirectory(Paths.get(positional.get(1)))) {
                c.output = Paths.get(positional.remove(1));
            }
            if (positional.isEmpty()) throw new IllegalArgumentException("no input file");
            List<Path> inputs = c.inputs;
            for (String p : positional) {
                Path p0 = Paths.get(p);
                if (Files.isDirectory(p0)) c.fromFolder.addAll(expand(p0));
                inputs.addAll(expand(p0));
            }
            if (inputs.isEmpty()) throw new IllegalArgumentException("no .png files in " + String.join(", ", positional));
            if (c.output != null && (Files.isDirectory(c.output) || inputs.size() > 1 || !c.fromFolder.isEmpty())) c.outputIsFolder = true;
            if (c.formats.isEmpty()) c.formats.add(c.output != null && !c.outputIsFolder ? formatOf(c.output) : "svg");
            if (c.formats.size() > 1 && c.output != null) c.outputIsFolder = true; // several files: -o is the folder
            if (c.afSlices != null && inputs.size() != 1) throw new IllegalArgumentException("--affinity-slices takes one input");
        } catch (IllegalArgumentException e) {
            System.err.println("afterglow: " + e.getMessage() + "\n\nRun afterglow --help for the options.");
            return 2;
        }

        int failed = 0;
        List<String> report = new ArrayList<>();
        for (Path in : c.inputs) {
            try {
                if (c.afSlices != null) { addSlices(c, in); continue; }
                for (String f : c.formats) report.addAll(convert(c, in, f));
            } catch (Exception | Error e) {
                Throwable t = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
                if (c.fromFolder.contains(in) && String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT).contains("no fireworks")) {
                    if (!c.quiet) System.out.println("Skipped " + in + " (a plain PNG, without Fireworks layers)");
                    continue;
                }
                failed++;
                String why = t.getMessage() != null ? t.getMessage() : t.toString();
                if (t instanceof NotFireworksException) why = ((NotFireworksException) t).summary + " (" + why + ")";
                System.err.println("afterglow: " + in + ": " + why);
            }
        }
        if (c.report != null) {
            try {
                Files.write(c.report, String.join("\n", report).concat("\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                System.err.println("afterglow: could not write the report: " + e.getMessage());
                failed++;
            }
        }
        return failed == 0 ? 0 : 1;
    }

    private static final class Cli {
        final SvgConverter.Options opt = new SvgConverter.Options();
        final Set<String> formats = new LinkedHashSet<>();
        final List<Path> inputs = new ArrayList<>();
        /** Inputs found by listing a folder: plain PNGs among them are skipped, not errors. */
        final Set<Path> fromFolder = new java.util.HashSet<>();
        Path output, report, dump, afSlices;
        boolean quiet, outputIsFolder;
    }

    private static List<Path> expand(Path p) {
        List<Path> out = new ArrayList<>();
        if (Files.isDirectory(p)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(p, "*.{png,PNG}")) {
                for (Path f : ds) out.add(f);
            } catch (IOException e) {
                throw new IllegalArgumentException("cannot read the folder " + p + ": " + e.getMessage());
            }
            out.sort(null);
        } else if (Files.isRegularFile(p)) {
            out.add(p);
        } else {
            throw new IllegalArgumentException("no such file: " + p);
        }
        return out;
    }

    private static boolean isPng(String s) { return s.toLowerCase(Locale.ROOT).endsWith(".png"); }

    private static String formatOf(Path out) {
        String o = out.getFileName().toString().toLowerCase(Locale.ROOT);
        if (o.endsWith(".sketch")) return "sketch";
        if (o.endsWith(".js")) return "affinity";
        if (o.endsWith(".af")) return "af";
        if (o.endsWith(".ai")) return "ai";
        if (o.endsWith(".pdf")) return "pdf";
        return "svg";
    }

    private static String extension(String format) { return format.equals("affinity") ? ".affinity.js" : "." + format; }

    private static String value(String[] args, int i, String option) {
        if (i >= args.length) throw new IllegalArgumentException(option + " needs a value");
        return args[i];
    }

    private static int number(String s, String option) {
        try { return Integer.parseInt(s.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(option + " takes a number, not " + s); }
    }

    /** Converts one input to one format; returns the notes. */
    private static List<String> convert(Cli c, Path in, String format) throws Exception {
        String base = in.getFileName().toString().replaceFirst("(?i)\\.png$", "");
        Path out = c.output == null ? in.resolveSibling(base + extension(format))
                : c.outputIsFolder ? c.output.resolve(base + extension(format)) : c.output;
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        if (c.dump != null) Files.write(c.dump, Dump.toText(FireworksPng.read(in).tree).getBytes(StandardCharsets.UTF_8));
        List<String> notes = new ArrayList<>();
        String summary;
        switch (format) {
            case "af": {
                AffinityWriter aw = AffinityWriter.of(FireworksPng.read(in));
                aw.mode(c.opt.mode);
                Files.write(out, (byte[]) gradleOnly("net.obive.afterglow.af.AffinityDirect", "write", "--format af",
                        new Class<?>[]{AffinityWriter.class, String.class}, aw, base));
                summary = aw.summary();
                notes.addAll(aw.notes());
                break;
            }
            case "affinity": {
                AffinityWriter aw = AffinityWriter.of(FireworksPng.read(in));
                aw.mode(c.opt.mode);
                Files.write(out, aw.write(base));
                summary = aw.summary();
                notes.addAll(aw.notes());
                break;
            }
            case "sketch": {
                SketchWriter sw = SketchWriter.of(FireworksPng.read(in));
                sw.mode = c.opt.mode;
                Files.write(out, sw.write(base));
                summary = sw.summary();
                notes.addAll(sw.notes);
                break;
            }
            case "ai": {
                Conversion conv = Conversion.run(in, c.opt);
                @SuppressWarnings("unchecked")
                List<String> n = (List<String>) gradleOnly("net.obive.afterglow.ui.Export", "writeAi", "--format ai",
                        new Class<?>[]{Conversion.class, Path.class}, conv, out);
                notes.addAll(n);
                summary = conv.pages.size() + (conv.pages.size() == 1 ? " page" : " pages");
                break;
            }
            default: { // svg and pdf: one file per page
                Conversion conv = Conversion.run(in, c.opt);
                notes.addAll(conv.notes);
                for (int i = 0; i < conv.pages.size(); i++) {
                    Conversion.Page pg = conv.pages.get(i);
                    Path target = conv.pages.size() == 1 ? out
                            : out.resolveSibling(out.getFileName().toString().replaceFirst("(?i)\\.(svg|pdf)$", "") + "-page" + (i + 1) + "." + format);
                    if (format.equals("pdf")) {
                        gradleOnly("net.obive.afterglow.ui.Export", "writePdf", "--format pdf",
                                new Class<?>[]{String.class, String.class, Path.class}, pg.pdfSvg(), pg.title, target);
                    } else {
                        Files.write(target, pg.svg.getBytes(StandardCharsets.UTF_8));
                    }
                    StringBuilder sum = new StringBuilder();
                    for (Map.Entry<String, Integer> en : pg.stats.entrySet()) sum.append(en.getValue()).append(' ').append(en.getKey()).append(", ");
                    if (!c.quiet) System.out.println("Wrote " + target + " (" + (sum.length() > 2 ? sum.substring(0, sum.length() - 2) : "empty") + ")");
                }
                List<String> missing = new ArrayList<>();
                for (Map.Entry<String, Boolean> f : conv.fonts.entrySet()) if (!f.getValue()) missing.add(f.getKey());
                if (!missing.isEmpty())
                    notes.add("fonts not installed on this machine (viewers without them will substitute other fonts): " + String.join(", ", missing));
                summary = null;
            }
        }
        if (!c.quiet) {
            if (summary != null) System.out.println("Wrote " + out + " (" + summary + ")");
            for (String n : notes) System.out.println("  note: " + n);
        }
        List<String> tagged = new ArrayList<>();
        for (String n : notes) tagged.add(in.getFileName() + " (" + format + "): " + n);
        return tagged;
    }

    private static void addSlices(Cli c, Path in) throws Exception {
        String base = in.getFileName().toString().replaceFirst("(?i)\\.png$", "");
        AffinityWriter aw = AffinityWriter.of(FireworksPng.read(in));
        List<AffinityWriter.Slice> slices = aw.slices(base);
        Path doc = c.afSlices;
        Path target = c.output != null ? c.output
                : doc.resolveSibling(doc.getFileName().toString().replaceFirst("(?i)\\.af$", "") + "-slices.af");
        Files.write(target, (byte[]) gradleOnly("net.obive.afterglow.af.AffinitySlices", "add", "--affinity-slices",
                new Class<?>[]{byte[].class, List.class}, Files.readAllBytes(doc), slices));
        if (!c.quiet) System.out.println("Wrote " + target + " (" + slices.size() + " slices)");
    }

    /** Calls a writer that only the Gradle build has (it needs PDFBox or the zstd library). */
    private static Object gradleOnly(String cls, String method, String what, Class<?>[] types, Object... args) throws Exception {
        Class<?> k;
        try {
            k = Class.forName(cls);
        } catch (ClassNotFoundException e) {
            throw new IOException(what + " needs the Gradle build (build.sh leaves out PDFBox and the zstd library)");
        }
        try {
            return k.getMethod(method, types).invoke(null, args);
        } catch (InvocationTargetException e) {
            Throwable t = e.getCause();
            if (t instanceof Exception) throw (Exception) t;
            if (t instanceof Error) throw (Error) t;
            throw e;
        }
    }
}
