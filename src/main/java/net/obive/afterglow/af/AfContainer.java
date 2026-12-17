package net.obive.afterglow.af;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static net.obive.afterglow.af.AffinitySlices.crc;
import static net.obive.afterglow.af.AffinitySlices.indexOf;
import static net.obive.afterglow.af.AffinitySlices.le64;
import static net.obive.afterglow.af.AffinitySlices.le32;
import static net.obive.afterglow.af.AffinitySlices.replace;
import static net.obive.afterglow.af.AffinitySlices.unzstd;
import static net.obive.afterglow.af.AffinitySlices.zstd;

/** The .af container: header, zstd-compressed doc.dat, other files, file table, thumbnail, metadata. */
final class AfContainer {
    private static final byte[] MARK = {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, '#'};

    private AfContainer() { }

    /** The uncompressed doc.dat of an .af file. */
    static byte[] docDat(byte[] af) throws IOException {
        check(af);
        int end = indexOf(af, MARK, 76);
        if (end < 0) throw new IOException("unexpected Affinity file layout");
        return unzstd(af, 76, end - 76);
    }

    /**
     * A copy of a single-file .af (doc.dat is its only file, like the template) with a new doc.dat.
     * Everything after doc.dat moves by the change in size, so the header's offsets and the table entry
     * (compressed and uncompressed size, both CRC-32s) are updated.
     */
    static byte[] replaceDoc(byte[] af, byte[] newDoc) throws IOException {
        check(af);
        ByteBuffer h = ByteBuffer.wrap(af).order(ByteOrder.LITTLE_ENDIAN);
        long table = h.getLong(16), thumb = h.getLong(24), clen = h.getLong(32);
        if (76 + clen + 4 != table) throw new IOException("the template must hold doc.dat only");
        byte[] old = unzstd(af, 76, (int) clen);
        byte[] c = zstd(newDoc);
        long delta = c.length - clen;
        byte[] tail = Arrays.copyOfRange(af, (int) (table - 4), af.length);
        tail = replace(tail, le64(thumb), le64(thumb + delta));
        tail = replace(tail, le64(clen), le64(c.length));
        tail = replace(tail, le64(old.length), le64(newDoc.length));
        tail = replace(tail, le32(crc(old, 0, old.length)), le32(crc(newDoc, 0, newDoc.length)));
        tail = replace(tail, le32(crc(af, 76, (int) clen)), le32(crc(c, 0, c.length)));
        byte[] out = new byte[76 + c.length + tail.length];
        System.arraycopy(af, 0, out, 0, 76);
        ByteBuffer o = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        o.putLong(16, table + delta).putLong(24, thumb + delta).putLong(32, c.length);
        System.arraycopy(c, 0, out, 76, c.length);
        System.arraycopy(tail, 0, out, 76 + c.length, tail.length);
        return out;
    }

    /**
     * A new .af with the given doc.dat and extra files (name, uncompressed bytes), taking the header's
     * constant parts and the thumbnail and metadata from {@code tpl}. Layout: 76-byte header ending in
     * "#Fil", doc.dat's zstd frame, then per file ff ff ff ff "#Fil" + zstd frame, then ff ff ff ff "#FT4"
     * and the file table, then the template's thumbnail and metadata. Table: u32 0, u32 0, u32 stamp,
     * u32 0, u64 thumbnail offset, u64 sum of compressed sizes, u64 0, u64 file count, u32 size of the
     * entries (and directory record), 3 bytes (01 00 00 when there is a "d/" directory), entries: u32 id,
     * u8 0, u64 offset (of "#Fil"), u64 size, u64 compressed size, u32 CRC-32 of the data, u8 flags (02
     * doc.dat, 42 others), u32 0x22, u32 CRC-32 of the compressed data, u16 name length, name; then for a
     * directory: u32 2, u64 number of files in it, "d/".
     */
    static byte[] write(byte[] tpl, byte[] doc, java.util.List<String> names, java.util.List<byte[]> files) throws IOException {
        return write(tpl, doc, names, files, null);
    }

    /**
     * As above, with {@code thumbPng} (a PNG, or null to keep the template's) as the document thumbnail that
     * Finder and Quick Look show. Thumbnail block: ff ff ff ff "Thmb", u32 1, u32 length of the rest of the
     * block, u32 29 (offset of the PNG in the block), u32 0, u32 PNG length, u8 1, PNG. Affinity writes the
     * spread fitted in 1024 px.
     */
    static byte[] write(byte[] tpl, byte[] doc, java.util.List<String> names, java.util.List<byte[]> files, byte[] thumbPng) throws IOException {
        check(tpl);
        ByteBuffer th = ByteBuffer.wrap(tpl).order(ByteOrder.LITTLE_ENDIAN);
        long tTable = th.getLong(16), tThumb = th.getLong(24);
        int stamp = th.getInt(48);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] head = Arrays.copyOf(tpl, 76);
        out.write(head, 0, 76);
        long[] off = new long[files.size() + 1], csz = new long[files.size() + 1], crcC = new long[files.size() + 1], crcR = new long[files.size() + 1];
        long[] size = new long[files.size() + 1];
        byte[] c = zstd(doc);
        off[0] = 72; csz[0] = c.length; size[0] = doc.length; crcR[0] = crc(doc, 0, doc.length); crcC[0] = crc(c, 0, c.length);
        out.write(c, 0, c.length);
        for (int i = 0; i < files.size(); i++) {
            byte[] f = files.get(i);
            byte[] z = zstd(f);
            out.write(new byte[]{(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff}, 0, 4);
            off[i + 1] = out.size();
            out.write(new byte[]{'#', 'F', 'i', 'l'}, 0, 4);
            out.write(z, 0, z.length);
            csz[i + 1] = z.length; size[i + 1] = f.length; crcR[i + 1] = crc(f, 0, f.length); crcC[i + 1] = crc(z, 0, z.length);
        }
        out.write(new byte[]{(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff}, 0, 4);
        long table = out.size();
        ByteBuffer e = ByteBuffer.allocate(64 * (files.size() + 2) + 4 * names.stream().mapToInt(String::length).sum()).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i <= files.size(); i++) {
            byte[] nm = (i == 0 ? "doc.dat" : names.get(i - 1)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            e.putInt(i + 1).put((byte) 0).putLong(off[i]).putLong(size[i]).putLong(csz[i]).putInt((int) crcR[i])
                .put((byte) (i == 0 ? 2 : 0x42)).putInt(0x22).putInt((int) crcC[i]).putShort((short) nm.length).put(nm);
        }
        if (!files.isEmpty()) e.putInt(2).putLong(files.size()).put(new byte[]{'d', '/'});
        int bodyLen = e.position();
        long totalC = 0; for (long x : csz) totalC += x;
        byte[] tail = Arrays.copyOfRange(tpl, (int) tThumb, tpl.length);   // ff ff ff ff "Thmb" ... to the end
        if (thumbPng != null) tail = withThumbnail(tail, thumbPng);
        ByteBuffer t = ByteBuffer.allocate(52 + 4 + 3 + bodyLen).order(ByteOrder.LITTLE_ENDIAN);
        long thumb = table + t.capacity();
        t.put(new byte[]{'#', 'F', 'T', '4'}).putInt(0).putInt(0).putInt(stamp).putInt(0).putLong(thumb).putLong(totalC).putLong(0)
            .putLong(files.size() + 1).putInt(bodyLen).put((byte) (files.isEmpty() ? 0 : 1)).put((byte) 0).put((byte) 0);
        t.put(e.array(), 0, bodyLen);
        out.write(t.array(), 0, t.capacity());
        out.write(tail, 0, tail.length);
        byte[] r = out.toByteArray();
        ByteBuffer h = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN);
        h.putLong(16, table).putLong(24, thumb).putLong(32, totalC).putInt(60, files.size() + 2);
        return r;
    }

    /** The template's tail (thumbnail block, then metadata) with its thumbnail PNG replaced. */
    private static byte[] withThumbnail(byte[] tail, byte[] png) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        if (tail.length < 29 || tail[4] != 'T' || tail[5] != 'h' || tail[6] != 'm' || tail[7] != 'b') return tail;
        int end = 16 + b.getInt(12);
        if (end > tail.length) return tail;
        ByteBuffer t = ByteBuffer.allocate(29 + png.length).order(ByteOrder.LITTLE_ENDIAN);
        t.put(tail, 0, 8).putInt(1).putInt(13 + png.length).putInt(29).putInt(0).putInt(png.length).put((byte) 1).put(png);
        byte[] r = new byte[t.capacity() + tail.length - end];
        System.arraycopy(t.array(), 0, r, 0, t.capacity());
        System.arraycopy(tail, end, r, t.capacity(), tail.length - end);
        return r;
    }

    private static void check(byte[] af) throws IOException {
        if (af.length < 76 || af[0] != 0 || (af[1] & 0xff) != 0xff || af[2] != 'K' || af[3] != 'A') throw new IOException("not an Affinity document");
    }
}
