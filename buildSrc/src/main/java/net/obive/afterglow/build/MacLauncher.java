package net.obive.afterglow.build;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

/**
 * Gives a jpackage .app's launcher its own Mach-O UUID, then re-signs the app.
 * <p>
 * jpackage's stock launcher has the same Mach-O UUID in every app built with the same JDK, and macOS's Local
 * Network privacy tells apps apart by that UUID, so different jpackage apps get mistaken for each other (their
 * permission prompts show the other app's name and their permissions get mixed up). The new UUID is derived from
 * the bundle ID, so it stays the same across rebuilds. Editing the launcher breaks jpackage's ad-hoc signature,
 * so the app is signed again: the runtime first, since codesign --deep does not reach it.
 */
public final class MacLauncher {
    private MacLauncher() {}

    public static void makeUnique(File app, String launcherName, String bundleId) throws IOException, InterruptedException {
        UUID uuid = UUID.nameUUIDFromBytes((bundleId + " launcher").getBytes(StandardCharsets.UTF_8));
        setMachOUuid(new File(app, "Contents/MacOS/" + launcherName), uuid);
        for (File target : new File[] {new File(app, "Contents/runtime"), app}) {
            Process p = new ProcessBuilder("codesign", "--force", "--deep", "--timestamp=none", "--sign", "-", target.getPath())
                    .inheritIO().start();
            if (p.waitFor() != 0) throw new IOException("codesign failed for " + target);
        }
    }

    /** Sets the UUID (LC_UUID) of a Mach-O executable, thin or universal, in place. */
    static void setMachOUuid(File file, UUID uuid) throws IOException {
        byte[] bytes = Files.readAllBytes(file.toPath());
        byte[] uuidBytes = ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits()).array();
        ByteBuffer fat = ByteBuffer.wrap(bytes); // fat headers are big-endian
        if (fat.getInt(0) == 0xCAFEBABE) {
            int n = fat.getInt(4);
            for (int i = 0; i < n; i++) patchThin(file, bytes, fat.getInt(8 + i * 20 + 8), uuidBytes); // each fat_arch's offset
        } else {
            patchThin(file, bytes, 0, uuidBytes);
        }
        Files.write(file.toPath(), bytes);
    }

    private static void patchThin(File file, byte[] bytes, int start, byte[] uuidBytes) throws IOException {
        ByteBuffer h = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (h.getInt(start) != 0xFEEDFACF) throw new IOException(file + ": not a 64-bit Mach-O");
        int offset = start + 32; // past mach_header_64
        int ncmds = h.getInt(start + 16);
        for (int i = 0; i < ncmds; i++) {
            if (h.getInt(offset) == 0x1B) { // LC_UUID
                System.arraycopy(uuidBytes, 0, bytes, offset + 8, 16);
                return;
            }
            offset += h.getInt(offset + 4); // cmdsize
        }
        throw new IOException(file + ": no LC_UUID");
    }
}
