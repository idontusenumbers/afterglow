package net.obive.afterglow.build;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Makes the packaged apps' icons from one square PNG: icon.icns (macOS), icon.ico (Windows) and icon.png
 * (Linux, 512 px). Both icon files hold PNG images, which macOS 10.7+ and Windows Vista+ read.
 */
public abstract class GenerateAppIcons extends DefaultTask {
    /**
     * The macOS icon types iconutil writes, with their pixel size: 16 and 32 px as run-length coded ARGB
     * (ic04, ic05; macOS shows PNG data in the small slots as noise), the rest as PNG.
     */
    private static final String[] ICNS_TYPES = {"ic04", "ic05", "ic11", "ic12", "ic07", "ic13", "ic08", "ic14", "ic09", "ic10"};
    private static final int[] ICNS_SIZES = {16, 32, 32, 64, 128, 512, 256, 1024, 512, 1024};
    private static final int[] ICO_SIZES = {16, 24, 32, 48, 64, 128, 256};

    @InputFile @PathSensitive(PathSensitivity.RELATIVE)
    public abstract RegularFileProperty getSource();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDir();

    @TaskAction
    public void generate() throws IOException {
        // This runs inside the Gradle daemon. Without headless mode, macOS gives the daemon a Dock icon
        // as soon as the image classes load. (Gradle ignores java.awt.headless in org.gradle.jvmargs.)
        System.setProperty("java.awt.headless", "true");
        BufferedImage src = ImageIO.read(getSource().get().getAsFile());
        if (src == null) throw new IOException("not an image: " + getSource().get().getAsFile());
        if (src.getWidth() != src.getHeight()) throw new IOException("the icon must be square, not " + src.getWidth() + " x " + src.getHeight());
        File dir = getOutputDir().get().getAsFile();
        Files.createDirectories(dir.toPath());

        // .icns: "icns", total length, then per image: type, length (header included), PNG. Big-endian.
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream b = new DataOutputStream(body);
        for (int i = 0; i < ICNS_TYPES.length; i++) {
            BufferedImage img = scaled(src, ICNS_SIZES[i]);
            byte[] png = ICNS_TYPES[i].equals("ic04") || ICNS_TYPES[i].equals("ic05") ? argb(img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth())) : png(img);
            b.writeBytes(ICNS_TYPES[i]);
            b.writeInt(8 + png.length);
            b.write(png);
        }
        ByteArrayOutputStream icns = new ByteArrayOutputStream();
        DataOutputStream h = new DataOutputStream(icns);
        h.writeBytes("icns");
        h.writeInt(8 + body.size());
        body.writeTo(icns);
        Files.write(new File(dir, "icon.icns").toPath(), icns.toByteArray());

        // .ico: header, one 16-byte directory entry per image, then the PNGs. Little-endian.
        List<byte[]> pngs = new ArrayList<>();
        for (int s : ICO_SIZES) pngs.add(png(scaled(src, s)));
        int offset = 6 + 16 * pngs.size();
        int total = offset;
        for (byte[] p : pngs) total += p.length;
        ByteBuffer ico = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        ico.putShort((short) 0).putShort((short) 1).putShort((short) pngs.size());
        for (int i = 0; i < pngs.size(); i++) {
            int s = ICO_SIZES[i];
            ico.put((byte) (s >= 256 ? 0 : s)).put((byte) (s >= 256 ? 0 : s)).put((byte) 0).put((byte) 0);
            ico.putShort((short) 1).putShort((short) 32).putInt(pngs.get(i).length).putInt(offset);
            offset += pngs.get(i).length;
        }
        for (byte[] p : pngs) ico.put(p);
        Files.write(new File(dir, "icon.ico").toPath(), ico.array());

        ImageIO.write(scaled(src, 512), "png", new File(dir, "icon.png"));
    }

    /** Scaled down by halving steps, then one bicubic step, which keeps small sizes sharp without aliasing. */
    static BufferedImage scaled(BufferedImage src, int size) {
        BufferedImage cur = argb(src);
        while (cur.getWidth() / 2 >= size) cur = resize(cur, cur.getWidth() / 2);
        return cur.getWidth() == size ? cur : resize(cur, size);
    }

    private static BufferedImage argb(BufferedImage img) {
        if (img.getType() == BufferedImage.TYPE_INT_ARGB) return img;
        return resize(img, img.getWidth());
    }

    private static BufferedImage resize(BufferedImage img, int size) {
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(img, 0, 0, size, size, null);
        g.dispose();
        return out;
    }

    /** "ARGB", then the alpha, red, green and blue planes, each run-length coded as icns expects. */
    private static byte[] argb(int[] px) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes("ARGB".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        for (int shift : new int[]{24, 16, 8, 0}) {
            byte[] ch = new byte[px.length];
            for (int i = 0; i < px.length; i++) ch[i] = (byte) (px[i] >>> shift);
            int i = 0;
            while (i < ch.length) {
                int run = 1;
                while (i + run < ch.length && run < 130 && ch[i + run] == ch[i]) run++;
                if (run >= 3) {                       // 0x80 + (n - 3): repeat the next byte n times
                    o.write(0x80 + run - 3);
                    o.write(ch[i]);
                    i += run;
                } else {                              // n - 1: n literal bytes (up to 128), stopping before a run
                    int start = i, n = 0;
                    while (i < ch.length && n < 128 && !(i + 2 < ch.length && ch[i] == ch[i + 1] && ch[i] == ch[i + 2])) { i++; n++; }
                    o.write(n - 1);
                    o.write(ch, start, n);
                }
            }
        }
        return o.toByteArray();
    }

    private static byte[] png(BufferedImage img) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ImageIO.write(img, "png", o);
        return o.toByteArray();
    }
}
