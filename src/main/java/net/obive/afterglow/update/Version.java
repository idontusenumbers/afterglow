package net.obive.afterglow.update;

import java.util.Arrays;

/** A release version such as 1.2.3 (a leading "v" and anything after "-" or "+" are ignored). */
public record Version(int[] parts) implements Comparable<Version> {
    /** The version in {@code s}, or null when it does not start with a number. */
    public static Version parse(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int cut = s.length();
        for (char c : new char[]{'-', '+', ' '}) {
            int i = s.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        s = s.substring(0, cut);
        if (s.isEmpty()) return null;
        String[] bits = s.split("\\.");
        int[] p = new int[bits.length];
        try {
            for (int i = 0; i < bits.length; i++) p[i] = Integer.parseInt(bits[i]);
        } catch (NumberFormatException e) {
            return null;
        }
        return new Version(p);
    }

    @Override public int compareTo(Version o) {
        int n = Math.max(parts.length, o.parts.length);
        for (int i = 0; i < n; i++) {
            int a = i < parts.length ? parts[i] : 0, b = i < o.parts.length ? o.parts[i] : 0;
            if (a != b) return Integer.compare(a, b);
        }
        return 0;
    }

    public boolean isNewerThan(Version o) { return o == null || compareTo(o) > 0; }

    @Override public boolean equals(Object o) { return o instanceof Version v && compareTo(v) == 0; }
    @Override public int hashCode() {
        int end = parts.length;
        while (end > 0 && parts[end - 1] == 0) end--;
        return Arrays.hashCode(Arrays.copyOf(parts, end));
    }
    @Override public String toString() {
        StringBuilder b = new StringBuilder();
        for (int p : parts) b.append(b.length() == 0 ? "" : ".").append(p);
        return b.toString();
    }
}
