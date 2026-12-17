package net.obive.afterglow.build;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps docs/features.tsv (the table behind the app's Features dialog) in step with the feature tables in
 * docs/FEATURES.md. Columns: Area, Feature, Status, one column per export format, What it means, Technical notes.
 * Area, Feature, Status and Technical notes come from FEATURES.md; the format columns and "What it means" are
 * edited in features.tsv itself and kept, matched by Feature. A feature new to FEATURES.md gets a row with "?"
 * in its format columns, and the task fails until its "What it means" note is filled in.
 */
public abstract class GenerateFeaturesTsv extends DefaultTask {
    static final String[] FORMATS = {"SVG", "PDF", "Illustrator", "Sketch / Figma", "Affinity (.af)", "Affinity script"};
    static final Map<String, String> MARK = Map.of("✔", "Fully supported", "≈", "Approximated", "✘", "Not converted", "?", "Untested");
    private static final Pattern HEADING = Pattern.compile("## (.*)");

    @InputFile @PathSensitive(PathSensitivity.RELATIVE)
    public abstract RegularFileProperty getFeatures();

    /** docs/features.tsv: read for the hand-edited columns, then rewritten. */
    @OutputFile
    public abstract RegularFileProperty getOutput();

    @TaskAction
    public void generate() throws IOException {
        Path features = getFeatures().get().getAsFile().toPath();
        Path out = getOutput().get().getAsFile().toPath();

        // Feature -> the hand-edited cells of the current table: one per format, then "What it means".
        Map<String, List<String>> kept = new HashMap<>();
        if (Files.exists(out)) {
            List<String> lines = Files.readAllLines(out, StandardCharsets.UTF_8);
            for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
                String[] c = line.split("\t", -1);
                if (c.length == FORMATS.length + 5) kept.put(c[1], Arrays.asList(c).subList(3, 3 + FORMATS.length + 1));
            }
        }
        List<String> noPlain = new ArrayList<>();

        List<List<String>> rows = new ArrayList<>();
        String area = null;
        for (String line : Files.readAllLines(features, StandardCharsets.UTF_8)) {
            Matcher m = HEADING.matcher(line);
            if (m.matches()) {
                area = m.group(1).replaceAll("\\s*\\(.*?\\)\\s*$", "");
                continue;
            }
            if (area == null || !line.startsWith("|") || line.startsWith("|---")) continue;
            List<String> c = new ArrayList<>();
            for (String cell : strip(line, '|').split("\\|", -1)) c.add(cell.strip());
            if (c.size() < 3 || c.get(0).equals("Feature") || c.get(0).equals("Filter")) continue;
            String status = MARK.get(c.get(1));
            String note = c.get(2);
            if (status == null) { // e.g. "see Live Filters"
                status = "See notes";
                note = strip(c.get(1) + ". " + note, '.', ' ');
            }
            note = note.replace("`", "").replace('\t', ' ');
            List<String> row = new ArrayList<>(List.of(area, c.get(0), status));
            List<String> k = kept.get(c.get(0));
            row.addAll(k != null ? k.subList(0, FORMATS.length) : List.of(fill("?")));
            String p = k != null ? k.get(FORMATS.length).strip() : "";
            if (p.isEmpty()) noPlain.add(c.get(0));
            row.add(p);
            row.add(note);
            rows.add(row);
        }

        StringBuilder sb = new StringBuilder();
        List<String> header = new ArrayList<>(List.of("Area", "Feature", "Status"));
        header.addAll(List.of(FORMATS));
        header.add("What it means");
        header.add("Technical notes");
        sb.append(String.join("\t", header)).append('\n');
        for (List<String> r : rows) sb.append(String.join("\t", r)).append('\n');
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
        if (!noPlain.isEmpty())
            throw new org.gradle.api.GradleException("Fill in the format columns and \"What it means\" in " + out.getFileName()
                    + " for: " + String.join("; ", noPlain));

        long full = rows.stream().filter(r -> r.get(2).equals("Fully supported")).count();
        long missing = rows.stream().filter(r -> r.get(3).equals("?")).count();
        getLogger().lifecycle("{} features, {} fully supported, {} with format columns still to fill in", rows.size(), full, missing);
    }

    private static String[] fill(String v) {
        String[] a = new String[FORMATS.length];
        Arrays.fill(a, v);
        return a;
    }

    /** Removes the given characters from both ends, like Python's str.strip(chars). */
    private static String strip(String s, char... chars) {
        int b = 0, e = s.length();
        while (b < e && contains(chars, s.charAt(b))) b++;
        while (e > b && contains(chars, s.charAt(e - 1))) e--;
        return s.substring(b, e);
    }

    private static boolean contains(char[] chars, char c) {
        for (char x : chars) if (x == c) return true;
        return false;
    }
}
