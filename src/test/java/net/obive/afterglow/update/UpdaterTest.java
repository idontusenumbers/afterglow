package net.obive.afterglow.update;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class UpdaterTest {
    @Test void versionsCompareByNumber() {
        assertTrue(Version.parse("v1.0.10").isNewerThan(Version.parse("1.0.9")));
        assertTrue(Version.parse("2.0").isNewerThan(Version.parse("1.9.9")));
        assertFalse(Version.parse("1.0.0").isNewerThan(Version.parse("1.0")));
        assertEquals(Version.parse("1.0"), Version.parse("v1.0.0"));
        assertEquals("1.2.3", Version.parse("v1.2.3-beta").toString());
        assertNull(Version.parse("latest"));
        assertNull(Version.parse(null));
    }

    private static final String JSON = """
            {"tag_name":"v1.0.7","html_url":"https://github.com/idontusenumbers/afterglow/releases/tag/v1.0.7",
             "body":"## Changes since v1.0.6\\n\\n- Fix gradients\\n  Radial ones too\\n\\n## Downloads\\n\\n| File | For |\\n|---|---|",
             "assets":[
               {"name":"Afterglow-1.0.7-mac.dmg","browser_download_url":"https://x/mac.dmg","size":123},
               {"name":"Afterglow-1.0.7-windows.zip","browser_download_url":"https://x/win.zip","size":456},
               {"name":"Afterglow-1.0.7-linux.tar.gz","browser_download_url":"https://x/linux.tgz","size":789},
               {"name":"SHA256SUMS","browser_download_url":"https://x/sums","size":10}],
             "draft":false,"author":{"login":"x","id":1}}""";

    @Test void readsTheLatestRelease() {
        Release r = Release.fromJson(JSON);
        assertEquals(Version.parse("1.0.7"), r.version());
        assertEquals("https://x/mac.dmg", r.assetFor(Platform.MAC).url());
        assertEquals(456, r.assetFor(Platform.WINDOWS).size());
        assertEquals("https://x/linux.tgz", r.assetFor(Platform.LINUX).url());
        assertNull(r.assetFor(Platform.OTHER));
        assertNotNull(r.asset(Release.CHECKSUMS));
        String html = r.notesHtml();
        assertTrue(html.contains("<li>Fix gradients<br>"), html);
        assertTrue(html.contains("Radial ones too"), html);
        assertFalse(html.contains("|---|"), html);
    }

    @Test void readsChecksums() {
        String a = "a".repeat(64), b = "B".repeat(64);
        Map<String, String> m = Release.parseChecksums(a + "  Afterglow-1.0.7-mac.dmg\n" + b + " *afterglow-1.0.7.zip\nnonsense\n");
        assertEquals(a, m.get("Afterglow-1.0.7-mac.dmg"));
        assertEquals(b.toLowerCase(), m.get("afterglow-1.0.7.zip"));
        assertEquals(2, m.size());
    }

    @Test void downloadsAndHashes(@TempDir Path dir) throws IOException {
        Path src = dir.resolve("src.bin");
        Files.writeString(src, "hello");
        Release.Asset a = new Release.Asset("Afterglow-1.0.7-mac.dmg", src.toUri().toString(), 5);
        String hex = Updater.download(a, dir.resolve("out"), (m, d, t) -> { }, () -> false);
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", hex);
        assertThrows(Updater.Cancelled.class, () -> Updater.download(a, dir.resolve("out2"), (m, d, t) -> { }, () -> true));
    }

    @Test void unzipRefusesPathsOutsideTheFolder(@TempDir Path dir) throws IOException {
        Path good = dir.resolve("good.zip"), bad = dir.resolve("bad.zip");
        zip(good, "Afterglow/Afterglow.exe", "Afterglow/app/Afterglow.cfg");
        zip(bad, "../evil.txt");
        Path ps = dir.resolve("powershell.zip");   // Compress-Archive in Windows PowerShell 5.1
        zip(ps, "Afterglow\\runtime\\legal\\", "Afterglow\\runtime\\legal\\java.base\\LICENSE");
        Path out = dir.resolve("out");
        Files.createDirectories(out);
        Updater.unzip(good, out);
        assertTrue(Files.isRegularFile(out.resolve("Afterglow/app/Afterglow.cfg")));
        assertThrows(IOException.class, () -> Updater.unzip(bad, out));
        Updater.unzip(ps, out);
        assertTrue(Files.isRegularFile(out.resolve("Afterglow/runtime/legal/java.base/LICENSE")));
        assertFalse(Files.exists(dir.resolve("evil.txt")));
    }

    @Test void readsTheVersionJpackageRecorded(@TempDir Path dir) throws IOException {
        Path cfg = dir.resolve("Afterglow.cfg");
        Files.writeString(cfg, "[JavaOptions]\njava-options=-Djpackage.app-version=1.0.7\njava-options=-Xmx2g\n");
        assertEquals(Version.parse("1.0.7"), Updater.cfgVersion(cfg));
    }

    @Test void explainsWhyItCannotUpdateInPlace(@TempDir Path dir) {
        assertNotNull(Installation.problem(Platform.LINUX, null, dir.resolve("Afterglow")));
        assertNotNull(Installation.problem(Platform.LINUX, Version.parse("1.0"), null));
        assertNotNull(Installation.problem(Platform.LINUX, Version.parse("1.0"), dir.resolve("Glow")));
        assertNull(Installation.problem(Platform.LINUX, Version.parse("1.0"), dir.resolve("Afterglow")));
        assertNotNull(Installation.problem(Platform.WINDOWS, Version.parse("1.0"), dir.resolve("missing/Afterglow")));
    }

    @Test void startupTellsTheHelperTheNewVersionStarted(@TempDir Path dir) throws IOException {
        Installation inst = new Installation(Platform.LINUX, Version.parse("1.0.7"), dir.resolve("Afterglow"), null);
        Files.createDirectories(inst.staging());
        Files.writeString(inst.staging().resolve("pending"), "1.0.7\n");
        assertNull(Updater.onStartup(inst));
        assertTrue(Files.isRegularFile(inst.staging().resolve("started")));
    }

    @Test void startupReportsARollback(@TempDir Path dir) throws IOException {
        Installation inst = new Installation(Platform.LINUX, Version.parse("1.0.6"), dir.resolve("Afterglow"), null);
        Files.createDirectories(inst.staging());
        Files.writeString(inst.staging().resolve("pending"), "1.0.7\n");
        // With a byte order mark, as Windows PowerShell 5.1 writes text.
        Files.writeString(inst.staging().resolve("result"), "\uFEFFrolled-back: the new version did not start.\r\n");
        String before = Updater.skippedVersion();
        String msg;
        try {
            msg = Updater.onStartup(inst);
            assertEquals("1.0.7", Updater.skippedVersion(), "a rolled-back version isn't offered again");
        } finally {
            Updater.setSkippedVersion(before);   // this writes the real user preferences
        }
        assertNotNull(msg);
        assertTrue(msg.contains("1.0.7") && msg.contains("did not start"), msg);
        assertFalse(Files.exists(inst.staging()));
        assertFalse(Files.isRegularFile(inst.staging().resolve("started")));
    }

    // ---- swap.sh ----------------------------------------------------------------------------------------

    /** An installed app, an unpacked update, and the staging folder, as {@link Updater#prepare} leaves them. */
    private static Path[] layout(Path dir) throws IOException {
        Path target = dir.resolve("Afterglow"), staging = dir.resolve(Installation.STAGING), fresh = staging.resolve("new/Afterglow");
        Files.createDirectories(target);
        Files.writeString(target.resolve("version"), "old");
        Files.createDirectories(fresh);
        Files.writeString(fresh.resolve("version"), "new");
        Files.writeString(staging.resolve("pending"), "1.0.7\n");
        return new Path[]{target, fresh, staging};
    }

    private static int swap(Path dir, long pid, Path[] l, String launch, int waitSecs) throws Exception {
        Path script = dir.resolve("swap.sh");
        try (InputStream in = Updater.class.getResourceAsStream("swap.sh")) { Files.copy(in, script); }
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", script.toString(), Long.toString(pid), l[0].toString(), l[1].toString(), l[2].toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve("log.txt").toFile());
        pb.environment().put("AFTERGLOW_LAUNCH", launch);
        pb.environment().put("AFTERGLOW_WAIT", Integer.toString(waitSecs));
        Process p = pb.start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "swap.sh took too long");
        return p.exitValue();
    }

    private static long deadPid() throws Exception {
        Process p = new ProcessBuilder("true").start();
        p.waitFor();
        return p.pid();
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void swapInstallsTheNewVersionAndCleansUp(@TempDir Path dir) throws Exception {
        Path[] l = layout(dir);
        // The "new app" signals it started, as Updater.onStartup does.
        String launch = "touch '" + l[2].resolve("started") + "'; echo \"$1\" >> '" + dir.resolve("launched") + "'";
        assertEquals(0, swap(dir, deadPid(), l, launch, 10), Files.readString(dir.resolve("log.txt")));
        assertEquals("new", Files.readString(l[0].resolve("version")));
        assertFalse(Files.exists(l[2]), "staging should be deleted");
        assertEquals(List.of(l[0].toString()), Files.readAllLines(dir.resolve("launched")));
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void swapRollsBackWhenTheNewVersionDoesNotStart(@TempDir Path dir) throws Exception {
        Path[] l = layout(dir);
        String launch = "echo \"$1\" >> '" + dir.resolve("launched") + "'";
        assertEquals(1, swap(dir, deadPid(), l, launch, 1), Files.readString(dir.resolve("log.txt")));
        assertEquals("old", Files.readString(l[0].resolve("version")));
        assertTrue(Files.readString(l[2].resolve("result")).startsWith("rolled-back"));
        assertFalse(Files.exists(l[2].resolve("previous")));
        assertEquals(2, Files.readAllLines(dir.resolve("launched")).size(), "new version, then the old one again");
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void swapWaitsForTheAppToQuit(@TempDir Path dir) throws Exception {
        Path[] l = layout(dir);
        Process app = new ProcessBuilder("sleep", "2").start();
        long t0 = System.nanoTime();
        String launch = "touch '" + l[2].resolve("started") + "'";
        assertEquals(0, swap(dir, app.pid(), l, launch, 10), Files.readString(dir.resolve("log.txt")));
        assertTrue(System.nanoTime() - t0 > 1_500_000_000L, "swapped before the app quit");
        assertEquals("new", Files.readString(l[0].resolve("version")));
    }

    private static void zip(Path zip, String... names) throws IOException {
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (String n : names) {
                z.putNextEntry(new ZipEntry(n));
                z.write(n.getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
    }
}
