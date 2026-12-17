package net.obive.afterglow.fireworks;

import java.util.List;

/** Text dump of the decoded tree, useful when studying new files. Tile lists are abbreviated. */
public final class Dump {
    private Dump() {}

    public static String toText(List<FwNode> nodes) {
        StringBuilder b = new StringBuilder();
        for (FwNode n : nodes) write(n, b, 0);
        return b.toString();
    }

    private static void write(FwNode n, StringBuilder b, int depth) {
        for (int i = 0; i < depth; i++) b.append("  ");
        if (n.isContainer()) {
            if (n.tag.equals("TIL")) { b.append("TIL{").append(n.children.size()).append(" tiles}\n"); return; }
            b.append(n.tag).append(" {\n");
            for (FwNode c : n.children) write(c, b, depth + 1);
        } else {
            b.append(n.tag).append(n.type).append(" = ").append(n.type == 's' ? "\"" + n.value.replace("\r", "\\r").replace("\n", "\\n") + "\"" : n.value).append('\n');
        }
    }
}
