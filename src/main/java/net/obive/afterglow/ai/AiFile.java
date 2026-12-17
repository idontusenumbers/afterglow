package net.obive.afterglow.ai;

import io.airlift.compress.zstd.ZstdCompressor;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.TimeZone;

/**
 * Packs a native Illustrator stream into a PDF, making it a PDF-compatible .ai file: the first page's
 * /PieceInfo /Illustrator /Private dictionary holds the stream's header comments (AIMetaData) and the
 * stream itself, split into 64 KiB AIPrivateData1..N streams. By default it is written as Illustrator CS6
 * does (bounding box comments, "%AI12_CompressedData", zlib), which CS6 and every later version open
 * natively; -Dfw.ai.version=24 writes Illustrator 2020's form ("%AI24_ZStandard_Data", zstd), which
 * older versions don't read (they fall back to the PDF pages). Illustrator opens the private data;
 * every other program shows the PDF pages.
 */
public final class AiFile {
    private static final int BLOCK = 65536;

    private AiFile() { }

    public static void attach(PDDocument pdf, byte[] stream) throws IOException {
        boolean cs6 = AiNative.CS6;
        // CS6 (16): the bounding box comments, then "%AI12_CompressedData" and the zlib-deflated stream.
        // 2020 (24): "%AI24_ZStandard_Data" and the zstd-compressed stream.
        byte[] tag = (cs6 ? boundingBox(stream) + "%AI12_CompressedData" : "%AI24_ZStandard_Data").getBytes(StandardCharsets.ISO_8859_1);
        byte[] z = cs6 ? deflate(stream) : zstd(stream);
        byte[] payload = Arrays.copyOf(tag, tag.length + z.length);
        System.arraycopy(z, 0, payload, tag.length, z.length);

        COSDictionary priv = new COSDictionary();
        priv.setItem(COSName.getPDFName("AIMetaData"), raw(pdf, header(stream)));
        int blocks = 0;
        for (int o = 0; o < payload.length; o += BLOCK) {
            blocks++;
            priv.setItem(COSName.getPDFName("AIPrivateData" + blocks), raw(pdf, Arrays.copyOfRange(payload, o, Math.min(payload.length, o + BLOCK))));
        }
        priv.setInt(COSName.getPDFName("ContainerVersion"), cs6 ? 11 : 12);
        priv.setInt(COSName.getPDFName("CreatorVersion"), cs6 ? 16 : 24);
        priv.setInt(COSName.getPDFName("NumBlock"), blocks);
        priv.setInt(COSName.getPDFName("RoundtripStreamType"), cs6 ? 1 : 2);
        priv.setInt(COSName.getPDFName("RoundtripVersion"), cs6 ? 16 : 24);
        priv.setDirect(false);

        SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss");
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        String now = "D:" + f.format(new Date()) + "Z";
        COSDictionary ill = new COSDictionary();
        ill.setItem(COSName.getPDFName("LastModified"), new COSString(now));
        ill.setItem(COSName.getPDFName("Private"), priv);
        ill.setDirect(false);
        // Illustrator writes the same Illustrator piece on every page.
        for (PDPage page : pdf.getPages()) {
            COSDictionary pi = new COSDictionary();
            pi.setItem(COSName.getPDFName("Illustrator"), ill);
            page.getCOSObject().setItem(COSName.getPDFName("PieceInfo"), pi);
            page.getCOSObject().setItem(COSName.getPDFName("LastModified"), new COSString(now));
        }
    }

    /** The %!PS header comments, up to and including %%EndComments and its line break. */
    private static byte[] header(byte[] s) {
        byte[] key = "%%EndComments".getBytes(StandardCharsets.ISO_8859_1);
        int lim = Math.min(s.length, 1 << 20);
        outer:
        for (int i = 0; i + key.length <= lim; i++) {
            for (int k = 0; k < key.length; k++) if (s[i + k] != key[k]) continue outer;
            int end = i + key.length;
            while (end < s.length && (s[end] == '\r' || s[end] == '\n')) end++;
            return Arrays.copyOf(s, end);
        }
        return Arrays.copyOf(s, Math.min(s.length, 4096));
    }

    private static COSStream raw(PDDocument pdf, byte[] data) throws IOException {
        COSStream st = pdf.getDocument().createCOSStream();
        try (OutputStream o = st.createRawOutputStream()) { o.write(data); }
        return st;
    }

    /** The %%BoundingBox and %%HiResBoundingBox lines of the stream's header, each ending in a CR. */
    private static String boundingBox(byte[] s) {
        String h = new String(header(s), StandardCharsets.ISO_8859_1);
        StringBuilder b = new StringBuilder();
        for (String l : h.split("[\r\n]+"))
            if (l.startsWith("%%BoundingBox:") || l.startsWith("%%HiResBoundingBox:")) b.append(l).append('\r');
        return b.toString();
    }

    static byte[] deflate(byte[] in) {
        java.util.zip.Deflater d = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION);
        d.setInput(in);
        d.finish();
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        while (!d.finished()) o.write(buf, 0, d.deflate(buf));
        d.end();
        return o.toByteArray();
    }

    static byte[] zstd(byte[] in) {
        ZstdCompressor c = new ZstdCompressor();
        byte[] out = new byte[c.maxCompressedLength(in.length)];
        int n = c.compress(in, 0, in.length, out, 0, out.length);
        return Arrays.copyOf(out, n);
    }

}
