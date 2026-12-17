package net.obive.afterglow.fireworks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One node of the Fireworks "MKB" tagged tree stored in the mkTS / mkBS chunks.
 *
 * <p>The serialized form is {@code TAG<type>{value}} where TAG is three ASCII characters and
 * type is one of:
 * <ul>
 *   <li>{@code v} – container of child nodes</li>
 *   <li>{@code i} – integer, written in hexadecimal (colours are ARGB)</li>
 *   <li>{@code f} – float, written in decimal</li>
 *   <li>{@code b} – boolean, 0 or 1</li>
 *   <li>{@code s} – string: 2-byte big-endian length followed by UTF-16BE characters</li>
 * </ul>
 */
public final class FwNode {
    public final String tag;
    public final char type;
    public final String value;          // for scalar nodes
    public final List<FwNode> children; // for container nodes

    public FwNode(String tag, char type, String value, List<FwNode> children) {
        this.tag = tag;
        this.type = type;
        this.value = value;
        this.children = children == null ? Collections.emptyList() : children;
    }

    public boolean isContainer() { return type == 'v'; }

    public FwNode get(String t) {
        for (FwNode c : children) if (c.tag.equals(t)) return c;
        return null;
    }

    public List<FwNode> all(String t) {
        List<FwNode> r = new ArrayList<>();
        for (FwNode c : children) if (c.tag.equals(t)) r.add(c);
        return r;
    }

    public String str(String t) {
        FwNode n = get(t);
        return n == null ? null : n.value;
    }

    public double num(String t, double dflt) {
        FwNode n = get(t);
        if (n == null || n.value == null || n.value.isEmpty()) return dflt;
        try {
            if (n.type == 'i') return (double) Long.parseLong(n.value, 16);
            return Double.parseDouble(n.value);
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /** Integer stored as hex (type 'i'). Returns dflt if missing. */
    public long hex(String t, long dflt) {
        FwNode n = get(t);
        if (n == null || n.value == null || n.value.isEmpty()) return dflt;
        try {
            return Long.parseLong(n.value, 16);
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    public boolean bool(String t, boolean dflt) {
        FwNode n = get(t);
        if (n == null) return dflt;
        return "1".equals(n.value);
    }

    public boolean has(String t) { return get(t) != null; }

    @Override
    public String toString() {
        return isContainer() ? tag + "{" + children.size() + "}" : tag + type + "=" + value;
    }
}
