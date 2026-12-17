package net.obive.afterglow.fireworks;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Parses the tagged text format used by the mkTS / mkBS chunks. */
public final class FwParser {
    private final byte[] d;
    private int p;

    private FwParser(byte[] d) { this.d = d; }

    public static List<FwNode> parse(byte[] data) {
        FwParser fp = new FwParser(data);
        return fp.parseList(true);
    }

    private List<FwNode> parseList(boolean top) {
        List<FwNode> out = new ArrayList<>();
        while (p < d.length) {
            if (d[p] == '}') {
                if (top) throw new IllegalStateException("Unbalanced '}' at " + p);
                p++;
                return out;
            }
            if (d[p] == 0 && top) break; // padding at end of stream
            if (p + 5 > d.length) throw new IllegalStateException("Truncated tag at " + p);
            String tag = new String(d, p, 3, StandardCharsets.ISO_8859_1);
            char type = (char) d[p + 3];
            if (d[p + 4] != '{') throw new IllegalStateException("Expected '{' after " + tag + " at " + p);
            p += 5;
            switch (type) {
                case 'v': {
                    List<FwNode> ch = parseList(false);
                    out.add(new FwNode(tag, type, null, ch));
                    break;
                }
                case 's': {
                    int n = ((d[p] & 0xff) << 8) | (d[p + 1] & 0xff);
                    p += 2;
                    String s = new String(d, p, n * 2, StandardCharsets.UTF_16BE);
                    p += n * 2;
                    expect('}');
                    out.add(new FwNode(tag, type, s, null));
                    break;
                }
                default: {
                    int start = p;
                    while (p < d.length && d[p] != '}') p++;
                    String v = new String(d, start, p - start, StandardCharsets.ISO_8859_1);
                    expect('}');
                    out.add(new FwNode(tag, type, v, null));
                }
            }
        }
        if (!top) throw new IllegalStateException("Unterminated container");
        return out;
    }

    private void expect(char c) {
        if (p >= d.length || d[p] != c) throw new IllegalStateException("Expected '" + c + "' at " + p);
        p++;
    }
}
