package net.obive.afterglow.update;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.jar.Manifest;

/**
 * The running copy of Afterglow: its version, and the app folder an update would replace.
 *
 * @param version   the running version, or null for a development build
 * @param root      the installed app (Afterglow.app on macOS, the Afterglow folder elsewhere), or null when not a
 *                  packaged app (Gradle, or the cross-platform zip)
 * @param problem   why the app cannot replace itself, in a sentence for the user; null when it can
 */
public record Installation(Platform platform, Version version, Path root, String problem) {
    /** Staging folder next to the app: downloads, the unpacked update, the backup and the helper's notes. */
    public static final String STAGING = ".Afterglow-update";

    public boolean canUpdateInPlace() { return problem == null; }

    public Path staging() { return root == null ? null : root.resolveSibling(STAGING); }

    public static Installation detect() {
        Platform p = Platform.current();
        Version v = Version.parse(System.getProperty("jpackage.app-version"));
        if (v == null) v = Version.parse(manifestVersion());
        Path root = packagedRoot(p);
        return new Installation(p, v, root, problem(p, v, root));
    }

    /** The app folder of a jpackage build, found from the launcher path jpackage sets, else from the jar's place. */
    static Path packagedRoot(Platform p) {
        if (System.getProperty("jpackage.app-version") == null) return null;
        Path launcher = null;
        String ap = System.getProperty("jpackage.app-path");
        if (ap != null && !ap.isBlank()) launcher = Paths.get(ap).toAbsolutePath();
        else {
            Path jar = jarPath();
            if (jar != null) launcher = rootFromJar(p, jar) == null ? null : rootFromJar(p, jar).resolve(p.launcherPath());
        }
        if (launcher == null) return null;
        Path root = switch (p) {
            case MAC -> up(launcher, 3);       // Afterglow.app/Contents/MacOS/Afterglow
            case WINDOWS -> up(launcher, 1);   // Afterglow/Afterglow.exe
            case LINUX -> up(launcher, 2);     // Afterglow/bin/Afterglow
            case OTHER -> null;
        };
        return root;
    }

    private static Path rootFromJar(Platform p, Path jar) {
        return switch (p) {
            case MAC -> up(jar, 3);       // Afterglow.app/Contents/app/afterglow.jar
            case WINDOWS -> up(jar, 2);   // Afterglow/app/afterglow.jar
            case LINUX -> up(jar, 3);     // Afterglow/lib/app/afterglow.jar
            case OTHER -> null;
        };
    }

    private static Path up(Path p, int n) {
        for (int i = 0; i < n && p != null; i++) p = p.getParent();
        return p;
    }

    private static Path jarPath() {
        try {
            URL u = Installation.class.getProtectionDomain().getCodeSource().getLocation();
            Path jar = Paths.get(u.toURI());
            return Files.isRegularFile(jar) ? jar : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String manifestVersion() {
        String v = Installation.class.getPackage() == null ? null : Installation.class.getPackage().getImplementationVersion();
        if (v != null) return v;
        Path jar = jarPath();
        if (jar == null) return null;
        try (InputStream in = new java.util.jar.JarFile(jar.toFile()).getInputStream(new java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))) {
            return new Manifest(in).getMainAttributes().getValue("Implementation-Version");
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static String problem(Platform p, Version v, Path root) {
        if (v == null) return "This is a development build, so it has no version to compare.";
        if (root == null) return "This copy of Afterglow isn't the packaged app, so it can't replace itself. Download the new version instead.";
        if (p == Platform.OTHER) return "There is no packaged Afterglow for this system.";
        if (p == Platform.MAC && !System.getProperty("os.arch", "").toLowerCase(Locale.ROOT).matches("aarch64|arm64"))
            return "The Mac app is built for Apple silicon only.";
        if (!root.getFileName().toString().equals(p.appName()))
            return "Afterglow was renamed to " + root.getFileName() + ", so the update can't find it. Download the new version instead.";
        String s = root.toString();
        if (p == Platform.MAC && s.contains("/AppTranslocation/"))
            return "macOS is running Afterglow from a temporary read-only copy. Move Afterglow to your Applications folder, open it from there, and check again.";
        if (p == Platform.MAC && s.startsWith("/Volumes/") && !Files.isWritable(root.getParent()))
            return "Afterglow is running from the disk image. Drag it to your Applications folder, open it from there, and check again.";
        Path parent = root.getParent();
        if (parent == null || !Files.isWritable(parent))
            return "Afterglow can't write to " + (parent == null ? "its folder" : parent) + ", so it can't replace itself there. Download the new version instead.";
        return null;
    }
}
