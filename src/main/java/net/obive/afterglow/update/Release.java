package net.obive.afterglow.update;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One GitHub release of Afterglow, as the releases API describes it. */
public record Release(Version version, String tag, String pageUrl, String notes, List<Asset> assets) {
    /** A file attached to a release. */
    public record Asset(String name, String url, long size) { }

    /** The checksum list the release workflow attaches to every release. */
    public static final String CHECKSUMS = "SHA256SUMS";

    /** Reads the JSON of {@code GET /repos/OWNER/REPO/releases/latest}. */
    @SuppressWarnings("unchecked")
    public static Release fromJson(String json) {
        Object o = MiniJson.parse(json);
        if (!(o instanceof Map<?, ?> m)) throw new IllegalArgumentException("The release information is not a JSON object");
        String tag = str(m.get("tag_name"));
        Version v = Version.parse(tag);
        if (v == null) throw new IllegalArgumentException("The latest release has no version tag (" + tag + ")");
        List<Asset> assets = new ArrayList<>();
        if (m.get("assets") instanceof List<?> l) {
            for (Object a : l) {
                if (!(a instanceof Map<?, ?> am)) continue;
                String name = str(am.get("name")), url = str(am.get("browser_download_url"));
                if (name == null || url == null) continue;
                long size = am.get("size") instanceof Double d ? d.longValue() : -1;
                assets.add(new Asset(name, url, size));
            }
        }
        return new Release(v, tag, str(m.get("html_url")), str(m.get("body")), List.copyOf(assets));
    }

    private static String str(Object o) { return o instanceof String s ? s : null; }

    public Asset asset(String name) {
        for (Asset a : assets) if (a.name().equals(name)) return a;
        return null;
    }

    /** The package for {@code p}, or null when the release has none. */
    public Asset assetFor(Platform p) {
        String n = p.assetName(version);
        return n == null ? null : asset(n);
    }

    /** Reads a {@code sha256sum} listing ("HEX  name" or "HEX *name" per line) into name -> lower-case hex. */
    public static Map<String, String> parseChecksums(String text) {
        Map<String, String> m = new HashMap<>();
        for (String line : text.split("\\R")) {
            line = line.trim();
            int sp = line.indexOf(' ');
            if (sp <= 0) continue;
            String hash = line.substring(0, sp).toLowerCase(Locale.ROOT);
            String name = line.substring(sp).trim();
            if (name.startsWith("*")) name = name.substring(1);
            if (hash.matches("[0-9a-f]{64}") && !name.isEmpty()) m.put(name, hash);
        }
        return m;
    }

    /** The release notes as simple HTML: headings bold, "- " lines as bullets with their indented lines under them. */
    public String notesHtml() {
        StringBuilder b = new StringBuilder("<html><body style='font-family:sans-serif'>");
        if (notes == null || notes.isBlank()) return b.append("<i>No release notes.</i></body></html>").toString();
        boolean inList = false, inItem = false;
        for (String line : notes.split("\\R")) {
            String t = line.strip();
            boolean bullet = line.startsWith("- ") || line.startsWith("* ");
            boolean more = inItem && !t.isEmpty() && Character.isWhitespace(line.charAt(0));
            if (more) { b.append("<br><span style='color:#666'>").append(esc(t)).append("</span>"); continue; }
            if (inItem) { b.append("</li>"); inItem = false; }
            if (bullet) {
                if (!inList) { b.append("<ul>"); inList = true; }
                b.append("<li>").append(esc(t.substring(2)));
                inItem = true;
                continue;
            }
            if (t.isEmpty()) continue;
            if (inList) { b.append("</ul>"); inList = false; }
            if (t.startsWith("#")) b.append("<p><b>").append(esc(t.replaceFirst("^#+\\s*", ""))).append("</b></p>");
            else if (!t.startsWith("|")) b.append("<p>").append(esc(t.replace("**", ""))).append("</p>");   // "|": the downloads table
        }
        if (inItem) b.append("</li>");
        if (inList) b.append("</ul>");
        return b.append("</body></html>").toString();
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("`", "");
    }
}
