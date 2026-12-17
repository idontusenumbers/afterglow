package net.obive.afterglow.af;

import net.obive.afterglow.affinityscript.AffinityWriter;
import io.airlift.compress.zstd.ZstdCompressor;
import io.airlift.compress.zstd.ZstdDecompressor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Adds export slices to an Affinity (.af) document by editing the file itself: Affinity's scripting API
 * cannot create slices. Format notes (reverse-engineered, see affinity/re/NOTES.md in the project files):
 *
 * <ul>
 * <li>Container: 76-byte header ("\0\xffKA"; u64 at 16 = file-table offset, u64 at 24 = thumbnail offset),
 *   the zstd-compressed doc.dat at 76, more files (images) each after ff ff ff ff "#Fil", then the file
 *   table (per file: offset, sizes, CRC-32s before and after compression, name), thumbnail and metadata.</li>
 * <li>doc.dat holds a document-level slice list, tag "Slcs" (written reversed, "sclS"), type 0xb1 =
 *   object list: u32 count, then objects. A slice is object class "Slic" with its file name (ExFn), a
 *   reference to the document's export settings object (XCfg) and Rect = left, top, right, bottom as
 *   int32 pixels. Object ids only need to be unused; Affinity accepts any.</li>
 * </ul>
 */
public final class AffinitySlices {
    private static final byte[] MAGIC = {0, (byte) 0xff, 'K', 'A'};

    private AffinitySlices() { }

    /**
     * Returns the .af bytes with the slices added. The container can hold several files (doc.dat first,
     * then images) whose offsets sit in the file table, so nothing is moved: the new doc.dat is compressed
     * into the old one's space (Affinity compresses lightly, so ours is much smaller) and the rest is
     * filled with a zstd skippable frame. Only doc.dat's size and CRC-32s change in the file table.
     */
    public static byte[] add(byte[] af, List<AffinityWriter.Slice> slices) throws IOException {
        if (af.length < 76 || !Arrays.equals(Arrays.copyOf(af, 4), MAGIC)) throw new IOException("not an Affinity document");
        ByteBuffer h = ByteBuffer.wrap(af).order(ByteOrder.LITTLE_ENDIAN);
        long table = h.getLong(16);
        // doc.dat's zstd frame runs from 76 to the next file marker (ff ff ff ff "#Fil", or "#FT4" = the table).
        long clen = indexOf(af, new byte[]{(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, '#'}, 76) - 76;
        if (clen <= 0 || 76 + clen > table || table > af.length) throw new IOException("unexpected Affinity file layout");
        byte[] doc = unzstd(af, 76, (int) clen);
        byte[] newDoc = insert(doc, slices);
        byte[] c = zstd(newDoc);
        int pad = (int) clen - c.length;
        if (pad != 0 && pad < 8) throw new IOException("the new document does not fit (" + c.length + " of " + clen + " bytes)");
        byte[] region = Arrays.copyOf(c, (int) clen);
        if (pad > 0) {
            ByteBuffer sk = ByteBuffer.wrap(region, c.length, 8).order(ByteOrder.LITTLE_ENDIAN);
            sk.putInt(0x184D2A50).putInt(pad - 8);              // skippable frame; its content stays zero
        }
        byte[] out = af.clone();
        System.arraycopy(region, 0, out, 76, region.length);
        byte[] tail = Arrays.copyOfRange(out, (int) (76 + clen), out.length);
        tail = replace(tail, le64(doc.length), le64(newDoc.length));
        tail = replace(tail, le32(crc(doc, 0, doc.length)), le32(crc(newDoc, 0, newDoc.length)));
        tail = replace(tail, le32(crc(af, 76, (int) clen)), le32(crc(region, 0, region.length)));
        System.arraycopy(tail, 0, out, (int) (76 + clen), tail.length);
        return out;
    }

    /** doc.dat with the slices appended to its "Slcs" list. */
    static byte[] insert(byte[] doc, List<AffinityWriter.Slice> slices) throws IOException {
        int at = indexOf(doc, new byte[]{(byte) 0xb1, 's', 'c', 'l', 'S'}, 0);
        if (at < 0) throw new IOException("this Affinity document has no slice list");
        int xcfg = exportConfigId(doc, at);
        ByteBuffer b = ByteBuffer.wrap(doc).order(ByteOrder.LITTLE_ENDIAN);
        int count = b.getInt(at + 5);
        // Existing slices sit right after the count; skip them by finding where the list ends is hard
        // without a full parser, so new slices go first (order in the Slices panel is by name anyway).
        int id = maxId(doc) + 1000;
        ByteArrayOutputStream ins = new ByteArrayOutputStream();
        // The class is declared in full the first time it appears in the stream, by tag alone after that.
        boolean known = indexOf(doc, tag("Slic"), 0) >= 0;
        for (AffinityWriter.Slice s : slices) { ins.write(slice(id++, s, xcfg, known)); known = true; }
        ByteArrayOutputStream out = new ByteArrayOutputStream(doc.length + ins.size());
        out.write(doc, 0, at + 5);
        out.write(le32(count + slices.size()));
        out.write(ins.toByteArray());
        out.write(doc, at + 9, doc.length - at - 9);
        return out.toByteArray();
    }

    private static byte[] slice(int id, AffinityWriter.Slice s, int xcfg, boolean classKnown) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(1); o.write(le32(id));                              // new object
        if (classKnown) { o.write(1); o.write(tag("Slic")); }
        else { o.write(0); o.write(tag("Slic")); o.write(new byte[]{1, 0, 0, 2}); } // version 1, no base class
        o.write(0x29); o.write(tag("Edtb")); o.write(1);
        o.write(0x29); o.write(tag("MEtb")); o.write(1);
        byte[] name = fileName(s.name).getBytes(StandardCharsets.UTF_8);
        o.write(0x2b); o.write(tag("ExFn")); o.write(le32(name.length)); o.write(name);
        o.write(0x31); o.write(tag("XCfg")); o.write(2); o.write(le32(xcfg)); // reference
        o.write(0x29); o.write(tag("ExIn")); o.write(1);
        o.write(0x17); o.write(tag("Rect"));
        o.write(le32((int) Math.floor(s.x0))); o.write(le32((int) Math.floor(s.y0)));
        o.write(le32((int) Math.ceil(s.x1))); o.write(le32((int) Math.ceil(s.y1)));
        o.write(0);                                                 // end of object
        return o.toByteArray();
    }

    /** Fireworks slice names are file names; Affinity adds the extension itself. */
    static String fileName(String n) {
        String s = n.replaceAll("(?i)\\.(png|gif|jpe?g|svg|pdf)$", "").replaceAll("[/\\\\:]", "_").trim();
        return s.isEmpty() ? "slice" : s;
    }

    /** Id of the document's export settings object (class XCfg) defined before the slice list. */
    private static int exportConfigId(byte[] doc, int before) throws IOException {
        byte[] t = tag("XCfg");
        for (int i = before - t.length; i >= 6; i--) {
            if (doc[i] == t[0] && Arrays.equals(Arrays.copyOfRange(doc, i, i + 4), t) && doc[i - 6] == 1 && doc[i - 1] == 0)
                return ByteBuffer.wrap(doc, i - 5, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
        throw new IOException("no export settings found in the Affinity document");
    }

    /** A safe upper bound for object ids in use: the largest u32 after any 0x01 "new object" marker is too
     *  noisy, so use the stream length, which no id can reach. */
    /**
     * Highest object id in the document. The direct .af writer numbers new objects from 1,000,000, so a
     * guess from the file size collided with them in big documents (duplicate ids: Affinity's "corrupt").
     */
    private static int maxId(byte[] doc) {
        try {
            return AfModel.read(doc).maxId();
        } catch (IOException | RuntimeException e) {
            return Math.max(10_000_000, doc.length);   // unreadable here: stay clear of every id seen so far
        }
    }

    static byte[] tag(String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        return new byte[]{b[3], b[2], b[1], b[0]};
    }

    static byte[] unzstd(byte[] in, int off, int len) throws IOException {
        len = withoutPadding(in, off, len);
        ZstdDecompressor d = new ZstdDecompressor();
        long size = ZstdDecompressor.getDecompressedSize(in, off, len);
        int cap = size > 0 ? (int) size : Math.max(1 << 20, len * 8);
        for (int tries = 0; tries < 6; tries++, cap *= 4) {
            byte[] out = new byte[cap];
            try {
                int n = d.decompress(in, off, len, out, 0, out.length);
                return Arrays.copyOf(out, n);
            } catch (RuntimeException e) {
                if (size > 0) throw new IOException("could not read the Affinity document: " + e.getMessage(), e);
            }
        }
        throw new IOException("could not read the Affinity document");
    }

    /**
     * The length without the zstd skippable frame that pads a doc.dat rewritten in place (see {@link #add}):
     * the decompressor here stops at one. Only a skippable frame that ends exactly at the region's end counts.
     */
    private static int withoutPadding(byte[] in, int off, int len) {
        for (int p = off + len - 8; p >= off; p--) {
            ByteBuffer b = ByteBuffer.wrap(in, p, 8).order(ByteOrder.LITTLE_ENDIAN);
            if (b.getInt() == 0x184D2A50 && (long) p + 8 + (b.getInt() & 0xffffffffL) == (long) off + len) return p - off;
        }
        return len;
    }

    static byte[] zstd(byte[] in) {
        ZstdCompressor c = new ZstdCompressor();
        byte[] out = new byte[c.maxCompressedLength(in.length)];
        int n = c.compress(in, 0, in.length, out, 0, out.length);
        return Arrays.copyOf(out, n);
    }

    static int indexOf(byte[] a, byte[] p, int from) {
        outer:
        for (int i = from; i <= a.length - p.length; i++) {
            for (int j = 0; j < p.length; j++) if (a[i + j] != p[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** Replaces every occurrence (the table can repeat a value); fails if there is none. */
    static byte[] replace(byte[] buf, byte[] from, byte[] to) throws IOException {
        if (Arrays.equals(from, to)) return buf;
        int i = indexOf(buf, from, 0);
        if (i < 0) throw new IOException("unexpected Affinity file table");
        byte[] b = buf.clone();
        while (i >= 0) { System.arraycopy(to, 0, b, i, to.length); i = indexOf(b, from, i + from.length); }
        return b;
    }

    static long crc(byte[] b, int off, int len) { CRC32 c = new CRC32(); c.update(b, off, len); return c.getValue(); }
    static byte[] le32(long v) { return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((int) v).array(); }
    static byte[] le64(long v) { return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array(); }
}
