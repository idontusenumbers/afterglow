package net.obive.afterglow.fireworks;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads a Fireworks PNG: a normal PNG (the flattened preview) plus private chunks.
 * <ul>
 *   <li>mkBF – 72-byte header, magic FADECAFE</li>
 *   <li>mkTS – zlib-compressed document tree (see {@link FwParser})</li>
 *   <li>mkBS – zlib-compressed small tree (stroke defaults)</li>
 *   <li>mkBT – one bitmap tile each: magic FACECAFE, tile id, flag (0 = 32-bit ARGB,
 *       1 = 8-bit grey), 64 zero bytes, then a zlib stream of tileSize x tileSize pixels</li>
 * </ul>
 */
public final class FireworksPng {
    public int width, height;
    public List<FwNode> tree;      // mkTS
    public final Map<Long, Tile> tiles = new HashMap<>();
    public byte[] pngBytes;        // whole original file (the flattened image)

    public static final class Tile {
        public final boolean gray;
        public final byte[] data;
        Tile(boolean gray, byte[] data) { this.gray = gray; this.data = data; }
    }

    public static FireworksPng read(Path file) throws IOException {
        byte[] d = Files.readAllBytes(file);
        FireworksPng fw = new FireworksPng();
        fw.pngBytes = d;
        if (d.length < 8 || (d[0] & 0xff) != 0x89 || d[1] != 'P' || d[2] != 'N' || d[3] != 'G')
            throw new net.obive.afterglow.NotFireworksException("This isn't a Fireworks file. Fireworks files are PNGs saved from Fireworks.", "Not a PNG file");
        int p = 8;
        byte[] ts = null;
        while (p + 8 <= d.length) {
            int len = readInt(d, p);
            String type = new String(d, p + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            int body = p + 8;
            if (body + len > d.length) break;
            switch (type) {
                case "IHDR":
                    fw.width = readInt(d, body);
                    fw.height = readInt(d, body + 4);
                    break;
                case "mkTS":
                    ts = inflate(d, body, len);
                    break;
                case "mkBT": {
                    if (len >= 76 && readInt(d, body) == 0xFACECAFE) {
                        long id = readInt(d, body + 4) & 0xffffffffL;
                        boolean gray = readInt(d, body + 8) == 1;
                        try {
                            fw.tiles.put(id, new Tile(gray, inflate(d, body + 76, len - 76)));
                        } catch (IOException e) {
                            System.err.println("warning: could not decode tile " + Long.toHexString(id));
                        }
                    }
                    break;
                }
                default:
            }
            p = body + len + 4;
        }
        if (ts == null) throw new net.obive.afterglow.NotFireworksException("This PNG isn't a Fireworks file. It has no layers to convert: it was probably exported, or saved by another app.", "No mkTS chunk: this PNG has no Fireworks editing data");
        fw.tree = FwParser.parse(ts);
        return fw;
    }

    static int readInt(byte[] d, int p) {
        return ((d[p] & 0xff) << 24) | ((d[p + 1] & 0xff) << 16) | ((d[p + 2] & 0xff) << 8) | (d[p + 3] & 0xff);
    }

    static byte[] inflate(byte[] d, int off, int len) throws IOException {
        Inflater inf = new Inflater();
        inf.setInput(d, off, len);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(len * 4, 1024));
        byte[] buf = new byte[65536];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                out.write(buf, 0, n);
            }
        } catch (DataFormatException e) {
            throw new IOException("Bad zlib data", e);
        } finally {
            inf.end();
        }
        return out.toByteArray();
    }
}
