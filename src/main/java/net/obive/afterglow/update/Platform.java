package net.obive.afterglow.update;

import java.util.Locale;

/** The packaged builds the release workflow makes (see .github/workflows/release.yml). */
public enum Platform {
    MAC, WINDOWS, LINUX, OTHER;

    public static Platform current() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) return MAC;
        if (os.contains("win")) return WINDOWS;
        if (os.contains("linux")) return LINUX;
        return OTHER;
    }

    /** The release file with this platform's app, or null when there is none. */
    public String assetName(Version v) {
        return switch (this) {
            case MAC -> "Afterglow-" + v + "-mac.dmg";
            case WINDOWS -> "Afterglow-" + v + "-windows.zip";
            case LINUX -> "Afterglow-" + v + "-linux.tar.gz";
            case OTHER -> null;
        };
    }

    /** The name of the installed app: the folder (or .app bundle) the update replaces. */
    public String appName() { return this == MAC ? "Afterglow.app" : "Afterglow"; }

    /** Where jpackage puts Afterglow.cfg, relative to the app folder; it records the app's version. */
    String cfgPath() {
        return switch (this) {
            case MAC -> "Contents/app/Afterglow.cfg";
            case WINDOWS -> "app/Afterglow.cfg";
            default -> "lib/app/Afterglow.cfg";
        };
    }

    /** The launcher, relative to the app folder. */
    String launcherPath() {
        return switch (this) {
            case MAC -> "Contents/MacOS/Afterglow";
            case WINDOWS -> "Afterglow.exe";
            default -> "bin/Afterglow";
        };
    }
}
