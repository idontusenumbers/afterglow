package net.obive.afterglow.fireworks;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;

/** Assembles tiled bitmaps (IMG and MSK nodes) from mkBT tiles. */
public final class Bitmaps {
    private final FireworksPng fw;

    public Bitmaps(FireworksPng fw) { this.fw = fw; }

    /**
     * Builds the bitmap described by an IMG or MSK node. TIL lists tiles row by row; each entry is
     * either TID (a tile id) or TMC (a tile filled with one ARGB colour). Grey (8-bit) tiles are
     * returned as ARGB with r=g=b=value and alpha 255.
     */
    public BufferedImage build(FwNode img) {
        if (img == null) return null;
        int w = (int) img.hex("WPX", 0), h = (int) img.hex("HPX", 0);
        int ts = (int) img.hex("TSZ", 0x80);
        FwNode til = img.get("TIL");
        if (w <= 0 || h <= 0 || ts <= 0 || til == null) return null;
        int cols = (w + ts - 1) / ts;
        BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        List<FwNode> entries = til.children;
        int idx = 0;
        for (FwNode e : entries) {
            if (!e.tag.equals("TID") && !e.tag.equals("TMC")) continue;
            int r = idx / cols, c = idx % cols;
            idx++;
            int x0 = c * ts, y0 = r * ts;
            if (y0 >= h) break;
            int tw = Math.min(ts, w - x0), th = Math.min(ts, h - y0);
            if (e.tag.equals("TMC")) {
                int argb = (int) Long.parseLong(e.value, 16);
                for (int y = 0; y < th; y++) for (int x = 0; x < tw; x++) bi.setRGB(x0 + x, y0 + y, argb);
                continue;
            }
            FireworksPng.Tile t = fw.tiles.get(Long.parseLong(e.value, 16));
            if (t == null) continue;
            byte[] px = t.data;
            for (int y = 0; y < th; y++) {
                for (int x = 0; x < tw; x++) {
                    int argb;
                    if (t.gray) {
                        int o = y * ts + x;
                        if (o >= px.length) continue;
                        int g = px[o] & 0xff;
                        argb = 0xff000000 | (g << 16) | (g << 8) | g;
                    } else {
                        int o = (y * ts + x) * 4;
                        if (o + 3 >= px.length) continue;
                        argb = ((px[o] & 0xff) << 24) | ((px[o + 1] & 0xff) << 16) | ((px[o + 2] & 0xff) << 8) | (px[o + 3] & 0xff);
                    }
                    bi.setRGB(x0 + x, y0 + y, argb);
                }
            }
        }
        return bi;
    }

    public static String dataUri(BufferedImage bi) {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            ImageIO.write(bi, "png", bo);
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(bo.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** True if every pixel is fully transparent. */
    public static boolean isEmpty(BufferedImage bi) {
        for (int y = 0; y < bi.getHeight(); y++)
            for (int x = 0; x < bi.getWidth(); x++)
                if ((bi.getRGB(x, y) >>> 24) != 0) return false;
        return true;
    }
}
