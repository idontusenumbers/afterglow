package net.obive.afterglow.update;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.prefs.Preferences;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Checks GitHub for a newer Afterglow, downloads and checks it, and hands over to a helper script (swap.sh or
 * swap.ps1) that swaps it in once the app has quit. See {@link Installation} for where the app lives.
 *
 * <p>Steps: {@link #fetchLatest()}, then {@link #prepare} (download, checksum, unpack next to the app), then
 * {@link #startSwap} (start the helper; the caller then quits). On the next start {@link #onStartup} tells the
 * helper the new version is running, or reports why the update was rolled back.
 */
public final class Updater {
    public static final String REPO = "idontusenumbers/afterglow";
    public static final String RELEASES_PAGE = "https://github.com/" + REPO + "/releases/latest";
    private static final String LATEST_API = "https://api.github.com/repos/" + REPO + "/releases/latest";
    /** For testing: a URL (file: works) of release JSON to use instead of GitHub's. */
    private static final String URL_ENV = "AFTERGLOW_UPDATE_URL";

    private static final Preferences PREFS = Preferences.userNodeForPackage(Updater.class);
    private static final String AUTO = "autoCheck", LAST = "lastCheck", SKIP = "skipVersion";
    private static final Duration CHECK_EVERY = Duration.ofHours(24);

    private Updater() { }

    // ---- settings --------------------------------------------------------------------------------

    public static boolean autoCheck() { return PREFS.getBoolean(AUTO, true); }
    public static void setAutoCheck(boolean on) { PREFS.putBoolean(AUTO, on); }

    /** Whether the once-a-day check is due now. */
    public static boolean checkDue() {
        long last = PREFS.getLong(LAST, 0);
        return autoCheck() && Instant.now().isAfter(Instant.ofEpochMilli(last).plus(CHECK_EVERY));
    }

    public static void markChecked() { PREFS.putLong(LAST, System.currentTimeMillis()); }

    public static boolean skipped(Version v) { return v != null && v.toString().equals(PREFS.get(SKIP, "")); }
    public static void skip(Version v) { PREFS.put(SKIP, v.toString()); }
    static String skippedVersion() { return PREFS.get(SKIP, null); }
    static void setSkippedVersion(String v) {
        if (v == null) PREFS.remove(SKIP);
        else PREFS.put(SKIP, v);
    }

    // ---- checking --------------------------------------------------------------------------------

    public static Release fetchLatest() throws IOException {
        String env = System.getenv(URL_ENV);
        URLConnection c = open(env != null && !env.isBlank() ? env : LATEST_API);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        try (InputStream in = c.getInputStream()) {
            return Release.fromJson(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IOException("GitHub sent release information Afterglow couldn't read: " + e.getMessage(), e);
        } catch (IOException e) {
            if (c instanceof HttpURLConnection h && !(e instanceof javax.net.ssl.SSLException)) {
                int code;
                try { code = h.getResponseCode(); } catch (IOException again) { code = -1; }
                if (code == 404) throw new IOException("No Afterglow release was found on GitHub.", e);
                if (code == 403 || code == 429) throw new IOException("GitHub is limiting requests right now. Try again in an hour.", e);
            }
            throw new IOException("Couldn't reach GitHub to check for updates (" + e.getMessage() + ").", e);
        }
    }

    private static URLConnection open(String url) throws IOException {
        URLConnection c = new URL(url).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(30_000);
        c.setRequestProperty("User-Agent", "Afterglow-updater");
        if (c instanceof HttpURLConnection h) h.setInstanceFollowRedirects(true);
        return c;
    }

    // ---- downloading and unpacking -----------------------------------------------------------------

    /** Progress of {@link #prepare}: a message, and bytes done of total (total -1 when unknown). */
    public interface Progress {
        void update(String message, long done, long total);
    }

    /** Thrown when the user cancels {@link #prepare}. */
    public static final class Cancelled extends IOException {
        Cancelled() { super("Cancelled"); }
    }

    /**
     * Downloads the release's package for this platform, checks it against the release's SHA256SUMS, and
     * unpacks it to {@code staging/new}. Returns the unpacked app, ready for {@link #startSwap}.
     */
    public static Path prepare(Installation inst, Release r, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (!inst.canUpdateInPlace()) throw new IOException(inst.problem());
        Release.Asset pkg = r.assetFor(inst.platform());
        if (pkg == null) throw new IOException("The " + r.version() + " release has no " + inst.platform().assetName(r.version()) + ".");
        Release.Asset sums = r.asset(Release.CHECKSUMS);
        if (sums == null) throw new IOException("The " + r.version() + " release has no checksum file, so its download can't be checked.");

        Path staging = inst.staging();
        deleteTree(staging);
        Files.createDirectories(staging);
        Path download = staging.resolve("download");
        Files.createDirectories(download);

        progress.update("Checking the download…", 0, -1);
        String expected;
        try (InputStream in = open(sums.url()).getInputStream()) {
            expected = Release.parseChecksums(new String(in.readAllBytes(), StandardCharsets.UTF_8)).get(pkg.name());
        }
        if (expected == null) throw new IOException("The checksum file doesn't list " + pkg.name() + ".");

        Path file = download.resolve(pkg.name());
        String actual = download(pkg, file, progress, cancelled);
        if (!actual.equals(expected))
            throw new IOException("The download is damaged (its checksum doesn't match). Nothing was changed; try again later.");

        if (cancelled.getAsBoolean()) throw new Cancelled();
        progress.update("Unpacking…", 0, -1);
        Path newDir = staging.resolve("new");
        Files.createDirectories(newDir);
        Path app = newDir.resolve(inst.platform().appName());
        switch (inst.platform()) {
            case MAC -> unpackDmg(file, staging.resolve("mount"), app);
            case WINDOWS -> unzip(file, newDir);
            case LINUX -> run(List.of("tar", "-xzf", file.toString(), "-C", newDir.toString()), "unpack the update");
            default -> throw new IOException("There is no packaged Afterglow for this system.");
        }
        deleteTree(download);

        Path launcher = app.resolve(inst.platform().launcherPath());
        if (!Files.isRegularFile(launcher)) throw new IOException("The update doesn't contain " + inst.platform().launcherPath() + ".");
        Version got = cfgVersion(app.resolve(inst.platform().cfgPath()));
        if (got != null && !got.equals(r.version()))
            throw new IOException("The " + r.version() + " download contains version " + got + ".");
        if (inst.platform() != Platform.WINDOWS && !Files.isExecutable(launcher))
            launcher.toFile().setExecutable(true, false);
        if (inst.platform() == Platform.MAC) runQuietly(List.of("xattr", "-dr", "com.apple.quarantine", app.toString()));
        return app;
    }

    /** Downloads {@code a} to {@code dest}, returning its SHA-256 in lower-case hex. */
    static String download(Release.Asset a, Path dest, Progress progress, BooleanSupplier cancelled) throws IOException {
        URLConnection c = open(a.url());
        long total = c.getContentLengthLong() > 0 ? c.getContentLengthLong() : a.size();
        MessageDigest sha = sha256();
        long done = 0, lastShown = -1;
        byte[] buf = new byte[1 << 16];
        try (InputStream in = c.getInputStream(); OutputStream out = Files.newOutputStream(dest)) {
            for (int n; (n = in.read(buf)) > 0; ) {
                if (cancelled.getAsBoolean()) throw new Cancelled();
                out.write(buf, 0, n);
                sha.update(buf, 0, n);
                done += n;
                if (done - lastShown > 256 * 1024 || done == total) {
                    progress.update("Downloading Afterglow " + a.name().replaceAll("^Afterglow-|-(mac|windows|linux).*$", "") + "…", done, total);
                    lastShown = done;
                }
            }
        }
        if (a.size() > 0 && done != a.size()) throw new IOException("The download stopped early (" + done + " of " + a.size() + " bytes).");
        return HexFormat.of().formatHex(sha.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Copies Afterglow.app out of the disk image. */
    private static void unpackDmg(Path dmg, Path mount, Path app) throws IOException {
        Files.createDirectories(mount);
        run(List.of("hdiutil", "attach", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", mount.toString(), dmg.toString()),
                "open the disk image");
        try {
            Path src = mount.resolve("Afterglow.app");
            if (!Files.isDirectory(src)) throw new IOException("The disk image doesn't contain Afterglow.app.");
            run(List.of("ditto", src.toString(), app.toString()), "copy the app out of the disk image");
        } finally {
            runQuietly(List.of("hdiutil", "detach", mount.toString(), "-force"));
            try { Files.deleteIfExists(mount); } catch (IOException ignored) { }
        }
    }

    /** Unpacks a zip into {@code dir}, refusing entries that would land outside it. */
    static void unzip(Path zip, Path dir) throws IOException {
        Path base = dir.toAbsolutePath().normalize();
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                // Some zip tools (PowerShell 5.1's Compress-Archive) write "\" separators, so "dir\" is a folder too.
                String name = e.getName().replace('\\', '/');
                Path out = base.resolve(name).normalize();
                if (!out.startsWith(base)) throw new IOException("The update contains a bad path: " + e.getName());
                if (name.endsWith("/")) Files.createDirectories(out);
                else {
                    Files.createDirectories(out.getParent());
                    Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                    if (e.getLastModifiedTime() != null) Files.setLastModifiedTime(out, e.getLastModifiedTime());
                }
            }
        }
    }

    /** The version jpackage wrote in the app's Afterglow.cfg, or null. */
    static Version cfgVersion(Path cfg) {
        try {
            for (String line : Files.readAllLines(cfg)) {
                int i = line.indexOf("-Djpackage.app-version=");
                if (i >= 0) return Version.parse(line.substring(i + "-Djpackage.app-version=".length()));
            }
        } catch (IOException | UncheckedIOException ignored) { }
        return null;
    }

    // ---- swapping ----------------------------------------------------------------------------------

    /**
     * Starts the helper that replaces the app with {@code newApp} once this process has quit. The caller must
     * quit straight after (the helper gives up after a minute).
     */
    public static void startSwap(Installation inst, Path newApp, Version target) throws IOException {
        Path staging = inst.staging();
        Files.writeString(staging.resolve("pending"), target + "\n");
        boolean win = inst.platform() == Platform.WINDOWS;
        Path dir = Files.createTempDirectory("afterglow-update");
        Path script = dir.resolve(win ? "swap.ps1" : "swap.sh");
        try (InputStream in = Updater.class.getResourceAsStream(win ? "swap.ps1" : "swap.sh")) {
            if (in == null) throw new IOException("The update helper is missing from the app.");
            Files.copy(in, script);
        }
        String pid = Long.toString(ProcessHandle.current().pid());
        List<String> cmd = new ArrayList<>();
        if (win) {
            cmd.addAll(List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-WindowStyle", "Hidden", "-File", script.toString(),
                    "-AppPid", pid, "-Target", inst.root().toString(), "-New", newApp.toString(), "-Staging", staging.toString()));
        } else {
            cmd.addAll(List.of("/bin/sh", script.toString(), pid, inst.root().toString(), newApp.toString(), staging.toString()));
        }
        Path log = dir.resolve("update.log");
        new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                .redirectInput(ProcessBuilder.Redirect.from(nullFile()))
                .start();
    }

    private static java.io.File nullFile() {
        return new java.io.File(Platform.current() == Platform.WINDOWS ? "NUL" : "/dev/null");
    }

    /**
     * Call once the window is up. If this start finishes an update, tells the waiting helper so it keeps the
     * new version; if an update failed or was rolled back, returns the helper's explanation (and skips that
     * version so it isn't offered again until a newer one comes out). Returns null otherwise.
     */
    public static String onStartup(Installation inst) {
        cleanTemp();
        Path staging = inst.staging();
        if (staging == null || !Files.isDirectory(staging)) return null;
        try {
            Path pending = staging.resolve("pending");
            Path result = staging.resolve("result");
            Version target = Files.isRegularFile(pending) ? Version.parse(Files.readString(pending)) : null;
            if (Files.isRegularFile(result)) {
                String r = Files.readString(result).replace("\uFEFF", "").trim();
                deleteTree(staging);
                if (r.startsWith("failed") || r.startsWith("rolled-back")) {
                    if (target != null && r.startsWith("rolled-back")) skip(target);
                    String why = r.substring(r.indexOf(':') + 1).trim();
                    return "Afterglow couldn't update" + (target == null ? "" : " to " + target) + ": " + why;
                }
                return null;
            }
            if (target != null && target.equals(inst.version())) {
                Files.writeString(staging.resolve("started"), inst.version() + "\n");
                return null;
            }
            // Left over from an update that never reached the helper (the app was stopped mid-download).
            FileTime t = Files.getLastModifiedTime(staging);
            if (target == null && t.toInstant().isBefore(Instant.now().minus(Duration.ofHours(1)))) deleteTree(staging);
        } catch (IOException ignored) { }
        return null;
    }

    /** Deletes the helper folders {@link #startSwap} left in the temp folder more than a day ago. */
    private static void cleanTemp() {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        Instant dayAgo = Instant.now().minus(Duration.ofDays(1));
        try (Stream<Path> s = Files.list(tmp)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!p.getFileName().toString().startsWith("afterglow-update") || !Files.isDirectory(p)) continue;
                try {
                    if (Files.getLastModifiedTime(p).toInstant().isBefore(dayAgo)) deleteTree(p);
                } catch (IOException ignored) { }
            }
        } catch (IOException | RuntimeException ignored) { }
    }

    /** Deletes the staging folder after a cancelled or failed {@link #prepare}. */
    public static void discard(Installation inst) {
        try { deleteTree(inst.staging()); } catch (IOException ignored) { }
    }

    // ---- helpers ------------------------------------------------------------------------------------

    static void deleteTree(Path p) throws IOException {
        if (p == null || !Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> s = Files.walk(p)) {
                for (Path q : (Iterable<Path>) s.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(q);
            }
        } else Files.deleteIfExists(p);
    }

    private static void run(List<String> cmd, String what) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        try {
            if (!p.waitFor(5, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new IOException("Couldn't " + what + " (it took too long).");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Cancelled();
        }
        if (p.exitValue() != 0) throw new IOException("Couldn't " + what + (out.isEmpty() ? "." : ": " + out));
    }

    private static void runQuietly(List<String> cmd) {
        try { run(cmd, "run " + cmd.get(0)); } catch (IOException ignored) { }
    }

    /** Human-readable size: "12.3 MB". */
    public static String size(long bytes) {
        if (bytes < 0) return "?";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
    }
}
