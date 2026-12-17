package net.obive.afterglow.af;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads an Affinity doc.dat stream into a tree and writes it back. Format notes (reverse-engineered, see
 * affinity/re/NOTES.md in the project files):
 *
 * <ul>
 * <li>Stream: 00 ff 4b 53, 02 00, root class tag, u16 version, u32, then the root's fields.</li>
 * <li>Field: type byte, 4-character tag (stored reversed), value. A field list ends with a 00 byte.</li>
 * <li>Object value (type 0x31, and elements of 0xb1 lists): 0 = null, 2 = reference (u32 id), 1 = new
 *   object: u32 id, then the class: 1 + tag when the class was declared earlier in the stream, else 0 +
 *   header. Header = tag, u16 version, "prefields" (a field list, usually empty), base class: 02 none,
 *   00 + base header, 01 + tag of an already declared base. Then the object's fields.</li>
 * </ul>
 *
 * Writing recomputes which classes are declared in full, so subtrees can be moved, cloned or added.
 */
public final class AfModel {
    static final int[] FIX = new int[256];
    static {
        Arrays.fill(FIX, -1);
        int[][] t = {{0x01, 1}, {0x02, 2}, {0x03, 4}, {0x04, 8}, {0x05, 1}, {0x06, 2}, {0x07, 4}, {0x08, 8}, {0x09, 4},
            {0x0a, 8}, {0x15, 8}, {0x17, 16}, {0x21, 16}, {0x24, 16}, {0x26, 32}, {0x28, 48}, {0x29, 1}, {0x2a, 4},
            {0x2f, 4}, {0x34, 4}, {0x38, 4}, {0x44, 16}, {0x48, 20}};
        for (int[] p : t) FIX[p[0]] = p[1];
    }

    /** A class declaration: version, prefields and base class (null for none). */
    public static final class ClassDef {
        public final String tag; public final int ver; public final List<Field> pre; public final String base;
        ClassDef(String tag, int ver, List<Field> pre, String base) { this.tag = tag; this.ver = ver; this.pre = pre; this.base = base; }
    }

    public static final class Obj {
        public int id; public final String cls; public List<Field> fields;
        public Obj(int id, String cls, List<Field> fields) { this.id = id; this.cls = cls; this.fields = fields; }
        public Field get(String tag) { return find(fields, tag); }
        @Override public String toString() { return "#" + id + " " + cls; }
    }
    public static final class Ref {
        public final int id;
        public Ref(int id) { this.id = id; }
    }
    /** Inline value object (type 0x32): no id. */
    public static final class Inline {
        public final String cls; public final int ver; public final List<Field> fields;
        public Inline(String cls, int ver, List<Field> fields) { this.cls = cls; this.ver = ver; this.fields = fields; }
        public Field get(String tag) { return find(fields, tag); }
    }
    /** Value list (type 0xb2): elements are field lists, or null. */
    public static final class VList {
        public final String cls; public final int ver; public final List<List<Field>> elems;
        public VList(String cls, int ver, List<List<Field>> elems) { this.cls = cls; this.ver = ver; this.elems = elems; }
    }
    /** Counted raw data: vectors (0x80|T), string vectors (0xab) and file references (0x33, tag in name). */
    public static final class Counted {
        public final int n; public final byte[] data; public final String name;
        public Counted(int n, byte[] data, String name) { this.n = n; this.data = data; this.name = name; }
    }
    public static final class Field {
        public final int t; public final String tag; public Object v;
        public Field(int t, String tag, Object v) { this.t = t; this.tag = tag; this.v = v; }
        @Override public String toString() { return String.format("%02x %s", t, tag); }
    }

    public static Field find(List<Field> fl, String tag) {
        for (Field f : fl) if (f.tag.equals(tag)) return f;
        return null;
    }

    /** A parsed doc.dat. */
    public static final class Doc {
        public final Map<String, ClassDef> classes = new LinkedHashMap<>();
        public final Map<Integer, Obj> objs = new LinkedHashMap<>();
        public String root; public int rootVer, rootExtra;
        public List<Field> fields;
        public int maxId() { int m = 0; for (int k : objs.keySet()) m = Math.max(m, k); return m; }
    }

    // ------------------------------------------------------------------------------------------ reading

    public static Doc read(byte[] b) throws IOException {
        if (b.length < 16 || b[0] != 0 || (b[1] & 0xff) != 0xff || b[2] != 'K' || b[3] != 'S') throw new IOException("not an Affinity document stream");
        Reader r = new Reader(b);
        r.i = 6;
        Doc d = r.doc;
        d.root = r.tag(); d.rootVer = r.u16(); d.rootExtra = r.u32();
        d.fields = r.fields(true);
        return d;
    }

    private static final class Reader {
        final byte[] b; int i; final Doc doc = new Doc();
        Reader(byte[] b) { this.b = b; }
        int u8() { return b[i++] & 0xff; }
        int u16() { int v = (b[i] & 0xff) | (b[i + 1] & 0xff) << 8; i += 2; return v; }
        int u32() { int v = ByteBuffer.wrap(b, i, 4).order(ByteOrder.LITTLE_ENDIAN).getInt(); i += 4; return v; }
        String tag() { String s = new String(new byte[]{b[i + 3], b[i + 2], b[i + 1], b[i]}, StandardCharsets.ISO_8859_1); i += 4; return s; }
        byte[] take(int n) { if (n < 0 || i + n > b.length) throw new IllegalStateException("truncated"); byte[] v = Arrays.copyOfRange(b, i, i + n); i += n; return v; }

        String header() throws IOException {
            String cls = tag(); int ver = u16(); List<Field> pre = fields(false); int x = u8();
            String base = null;
            if (x == 0) base = header();
            else if (x == 1) base = tag();
            else if (x != 2) throw new IOException("bad class header for " + cls);
            doc.classes.put(cls, new ClassDef(cls, ver, pre, base));
            return cls;
        }
        Object obj() throws IOException {
            int k = u8();
            if (k == 0) return null;
            int id = u32();
            if (k == 2) return new Ref(id);
            if (k != 1) throw new IOException("bad object kind " + k + " at " + (i - 5));
            int kn = u8();
            String cls = kn == 1 ? tag() : header();
            Obj o = new Obj(id, cls, null);
            doc.objs.put(id, o);
            o.fields = fields(false);
            return o;
        }
        List<Field> fields(boolean top) throws IOException {
            List<Field> out = new ArrayList<>();
            while (true) {
                if (top && i >= b.length) return out;
                int t = u8();
                if (t == 0) return out;
                String tg = tag();
                Object v;
                if (FIX[t] >= 0) v = take(FIX[t]);
                else if (t == 0x2c) v = take(u16());
                else if (t == 0xab) { int nb = u32(), n = u32(); v = new Counted(n, take(nb), null); }
                else if ((t & 0x80) != 0 && FIX[t & 0x7f] >= 0) {
                    int n = u32(), es = FIX[t & 0x7f], m = n;
                    if (t == 0xaa) { es = 2; m = n + 1; }
                    v = new Counted(n, take(es * m), null);
                }
                else if (t == 0x33) { String c = tag(); v = new Counted(0, take(u32()), c); }
                else if (t == 0x2b) v = take(u32());
                else if (t == 0x32) {
                    int k = u8();
                    if (k == 0) v = null;
                    else { String c = tag(); int ver = u16(); v = new Inline(c, ver, fields(false)); }
                }
                else if (t == 0x30) {
                    int st = i;
                    i += 3; int nc = u32();
                    for (int c = 0; c < nc; c++) { i += 3; int n = u32(); int es = u16(); i += n * es; }
                    i += 1;
                    v = Arrays.copyOfRange(b, st, i);
                }
                else if (t == 0x31) v = obj();
                else if (t == 0xb2) {
                    int n = u32(); String c = tag(); int ver = u16();
                    List<List<Field>> el = new ArrayList<>();
                    for (int k = 0; k < n; k++) el.add(u8() != 0 ? fields(false) : null);
                    v = new VList(c, ver, el);
                }
                else if (t == 0xb1) {
                    int n = u32(); List<Object> l = new ArrayList<>();
                    for (int k = 0; k < n; k++) l.add(obj());
                    v = l;
                }
                else throw new IOException(String.format("unknown field type %02x (%s) at %d", t, tg, i - 5));
                out.add(new Field(t, tg, v));
            }
        }
    }

    // ------------------------------------------------------------------------------------------ writing

    public static byte[] write(Doc d) {
        normalize(d);
        Writer w = new Writer(d.classes);
        w.raw(new byte[]{0, (byte) 0xff, 'K', 'S', 2, 0});
        w.tag(d.root); w.u16(d.rootVer); w.u32(d.rootExtra);
        w.fields(d.fields);
        return w.bytes();
    }

    private static final class Writer {
        byte[] o = new byte[1 << 16]; int n;
        final Map<String, ClassDef> classes; final Set<String> known = new HashSet<>();
        Writer(Map<String, ClassDef> classes) { this.classes = classes; }
        void put(int v) { if (n == o.length) o = Arrays.copyOf(o, o.length * 2); o[n++] = (byte) v; }
        void raw(byte[] b) { while (n + b.length > o.length) o = Arrays.copyOf(o, o.length * 2); System.arraycopy(b, 0, o, n, b.length); n += b.length; }
        void u16(int v) { put(v); put(v >> 8); }
        void u32(int v) { put(v); put(v >> 8); put(v >> 16); put(v >> 24); }
        void tag(String s) { byte[] b = s.getBytes(StandardCharsets.ISO_8859_1); put(b[3]); put(b[2]); put(b[1]); put(b[0]); }
        byte[] bytes() { return Arrays.copyOf(o, n); }

        void header(String cls) {
            ClassDef cd = classes.get(cls);
            if (cd == null) throw new IllegalStateException("no declaration for class " + cls);
            tag(cls); u16(cd.ver); fields(cd.pre);
            known.add(cls);
            if (cd.base == null) put(2);
            else if (known.contains(cd.base)) { put(1); tag(cd.base); }
            else { put(0); header(cd.base); }
        }
        void obj(Object v) {
            if (v == null) { put(0); return; }
            if (v instanceof Ref) { put(2); u32(((Ref) v).id); return; }
            Obj ob = (Obj) v;
            put(1); u32(ob.id);
            if (known.contains(ob.cls)) { put(1); tag(ob.cls); }
            else { put(0); header(ob.cls); }
            fields(ob.fields);
        }
        @SuppressWarnings("unchecked")
        void fields(List<Field> fl) {
            for (Field f : fl) {
                int t = f.t; Object v = f.v;
                put(t); tag(f.tag);
                if (FIX[t] >= 0) {
                    byte[] b = (byte[]) v;
                    if (b.length != FIX[t]) throw new IllegalStateException("field " + f + " has " + b.length + " bytes");
                    raw(b);
                }
                else if (t == 0x2c) { byte[] b = (byte[]) v; u16(b.length); raw(b); }
                else if (t == 0xab) { Counted c = (Counted) v; u32(c.data.length); u32(c.n); raw(c.data); }
                else if ((t & 0x80) != 0 && FIX[t & 0x7f] >= 0) { Counted c = (Counted) v; u32(c.n); raw(c.data); }
                else if (t == 0x33) { Counted c = (Counted) v; tag(c.name); u32(c.data.length); raw(c.data); }
                else if (t == 0x2b) { byte[] b = (byte[]) v; u32(b.length); raw(b); }
                else if (t == 0x32) {
                    if (v == null) put(0);
                    else { Inline in = (Inline) v; put(1); tag(in.cls); u16(in.ver); fields(in.fields); }
                }
                else if (t == 0x30) raw((byte[]) v);
                else if (t == 0x31) obj(v);
                else if (t == 0xb2) {
                    VList vl = (VList) v;
                    u32(vl.elems.size()); tag(vl.cls); u16(vl.ver);
                    for (List<Field> e : vl.elems) { if (e == null) put(0); else { put(1); fields(e); } }
                }
                else if (t == 0xb1) {
                    List<Object> l = (List<Object>) v;
                    u32(l.size());
                    for (Object e : l) obj(e);
                }
                else throw new IllegalStateException("can't write field type " + Integer.toHexString(t));
            }
            put(0);
        }
    }

    /**
     * Makes object definitions and references agree with stream order after edits: an object must be
     * written in full where it first appears and by reference after that. A reference that comes before
     * (or without) its object's definition gets the object itself (from {@code d.objs}, the objects read),
     * and a second full copy of an object becomes a reference.
     */
    public static void normalize(Doc d) {
        Set<Integer> seen = new HashSet<>();
        Map<Integer, Obj> lib = new java.util.HashMap<>(d.objs);
        AfModel.walk(d.fields, o -> lib.putIfAbsent(o.id, o));
        fix(d.fields, seen, lib);
    }
    @SuppressWarnings("unchecked")
    private static Object fixVal(Object v, Set<Integer> seen, Map<Integer, Obj> lib) {
        if (v instanceof Ref) {
            int id = ((Ref) v).id;
            if (seen.contains(id) || !lib.containsKey(id)) return v;
            v = lib.get(id);
        }
        if (v instanceof Obj) {
            Obj o = (Obj) v;
            if (!seen.add(o.id)) return new Ref(o.id);
            fix(o.fields, seen, lib);
        }
        return v;
    }
    @SuppressWarnings("unchecked")
    private static void fix(List<Field> fl, Set<Integer> seen, Map<Integer, Obj> lib) {
        for (Field f : fl) {
            if (f.t == 0x31) f.v = fixVal(f.v, seen, lib);
            else if (f.t == 0xb1) { List<Object> l = (List<Object>) f.v; for (int i = 0; i < l.size(); i++) l.set(i, fixVal(l.get(i), seen, lib)); }
            else if (f.t == 0x32 && f.v != null) fix(((Inline) f.v).fields, seen, lib);
            else if (f.t == 0xb2) for (List<Field> e : ((VList) f.v).elems) if (e != null) fix(e, seen, lib);
        }
    }

    // ------------------------------------------------------------------------------------------ helpers

    /** Deep copy of an object value with fresh ids from {@code ids}; references into the copy follow it. */
    public static final class Cloner {
        private int next; private final Map<Integer, Integer> map = new LinkedHashMap<>();
        public Cloner(int firstId) { next = firstId; }
        public int nextId() { return next++; }
        private int depth;
        /**
         * Deep copy. References to objects inside the copied value follow the copy; references to anything
         * else keep their id (the original object), so each call starts with an empty id map.
         */
        public Object copy(Object v) {
            if (depth++ == 0) map.clear();
            try { return copy0(v); } finally { depth--; }
        }
        public List<Field> copyFields(List<Field> fl) {
            if (depth++ == 0) map.clear();
            try { return copyFields0(fl); } finally { depth--; }
        }
        private Object copy0(Object v) {
            if (v == null) return null;
            if (v instanceof Ref) { Integer m = map.get(((Ref) v).id); return new Ref(m != null ? m : ((Ref) v).id); }
            Obj o = (Obj) v;
            int id = next++;
            map.put(o.id, id);
            return new Obj(id, o.cls, copyFields0(o.fields));
        }
        @SuppressWarnings("unchecked")
        private List<Field> copyFields0(List<Field> fl) {
            List<Field> out = new ArrayList<>(fl.size());
            for (Field f : fl) {
                Object v = f.v;
                if (f.t == 0x31) v = copy(v);
                else if (f.t == 0xb1) { List<Object> l = new ArrayList<>(); for (Object e : (List<Object>) v) l.add(copy(e)); v = l; }
                else if (f.t == 0x32 && v != null) { Inline in = (Inline) v; v = new Inline(in.cls, in.ver, copyFields(in.fields)); }
                else if (f.t == 0xb2) {
                    VList vl = (VList) v; List<List<Field>> el = new ArrayList<>();
                    for (List<Field> e : vl.elems) el.add(e == null ? null : copyFields(e));
                    v = new VList(vl.cls, vl.ver, el);
                }
                else if (v instanceof byte[]) v = ((byte[]) v).clone();
                else if (v instanceof Counted) { Counted c = (Counted) v; v = new Counted(c.n, c.data == null ? null : c.data.clone(), c.name); }
                out.add(new Field(f.t, f.tag, v));
            }
            return out;
        }
    }

    /** Every object in a field list, depth first in stream order. */
    @SuppressWarnings("unchecked")
    public static void walk(List<Field> fl, java.util.function.Consumer<Obj> f) {
        for (Field x : fl) {
            Object v = x.v;
            if (x.t == 0x31 && v instanceof Obj) { f.accept((Obj) v); walk(((Obj) v).fields, f); }
            else if (x.t == 0xb1) for (Object e : (List<Object>) v) { if (e instanceof Obj) { f.accept((Obj) e); walk(((Obj) e).fields, f); } }
            else if (x.t == 0x32 && v != null) walk(((Inline) v).fields, f);
            else if (x.t == 0xb2) for (List<Field> e : ((VList) v).elems) if (e != null) walk(e, f);
        }
    }

    private AfModel() { }
}
