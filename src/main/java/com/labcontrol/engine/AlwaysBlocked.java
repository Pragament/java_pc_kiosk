package com.labcontrol.engine;

import com.labcontrol.service.KioskFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** The apps this PC closes from the start of the kiosk on: one name per line, for example chrome.exe. */
final class AlwaysBlocked {
    /**
     * Browsers the teacher's rules do not know. The file can name them too. Chromium runs as chrome.exe, Tor as
     * firefox.exe, Opera GX as opera.exe, and Yandex and Coc Coc as browser.exe.
     */
    static final Set<String> OTHER_BROWSERS = Set.of("vivaldi.exe", "chromium.exe", "iexplore.exe", "arc.exe",
            "ucbrowser.exe", "duckduckgo.exe", "browser.exe", "waterfox.exe", "librewolf.exe", "palemoon.exe",
            "seamonkey.exe", "maxthon.exe", "zen.exe", "floorp.exe", "thorium.exe", "slimjet.exe", "falkon.exe",
            "comet.exe", "dragon.exe", "whale.exe", "qqbrowser.exe", "360chrome.exe", "360se.exe",
            "avastbrowser.exe", "avgbrowser.exe", "ccleanerbrowser.exe", "epiphany.exe", "konqueror.exe", "midori.exe",
            "other-firefox.exe");
    /** The Firefox the workshop kit brings to Linux. It has the extension; other-firefox.exe stands for every other one. */
    private static final String OWN_FIREFOX = "/opt/workshop-kiosk/firefox/";

    private AlwaysBlocked() {}

    /**
     * The name on the list for a program on Linux. Only the installed Chrome and Edge get the rules of the setup.
     * Chromium, a beta, a Flatpak and a copy in a home folder are called chrome too, but count as other browsers.
     */
    static String onLinux(String path, String... arguments) {
        String name = RunningApps.name(path, false);
        // In safe mode Firefox leaves its extensions out.
        if (name.startsWith("firefox") && (!path.startsWith(OWN_FIREFOX)
                || Arrays.stream(arguments).anyMatch(argument -> argument.matches("--?safe-mode")))) return "other-firefox.exe";
        if (name.equals("chrome.exe") && !path.startsWith("/opt/google/chrome/")
                || name.equals("msedge.exe") && !path.startsWith("/opt/microsoft/msedge/")) return "chromium.exe";
        if (name.startsWith("vivaldi")) return "vivaldi.exe";
        String plain = name.replaceFirst("-(bin|beta|dev|developer|nightly|unstable|snapshot)$", "") + ".exe";
        return OTHER_BROWSERS.contains(plain) || ManagedClass.MANAGED.contains(plain) ? plain : name;
    }

    /** On Windows only administrators can change this folder. */
    static Path defaultFile() {
        return KioskFolder.path().resolve("always-blocked.txt");
    }

    /** Without a file nothing is blocked before a class. Names the kiosk does not know are skipped. */
    static Set<String> read(Path file, Set<String> managed) {
        if (!Files.isRegularFile(file)) return Set.of();
        Set<String> names = new HashSet<>();
        try {
            for (String line : Files.readAllLines(file)) {
                String name = line.replace("\uFEFF", "").strip().toLowerCase(Locale.ROOT);
                if (name.isEmpty() || name.startsWith("#")) continue;
                if (managed.contains(name) || OTHER_BROWSERS.contains(name)) names.add(name);
                else System.err.println(file.getFileName() + ": this app is not known: " + name);
            }
        } catch (IOException e) {
            System.err.println("Could not read " + file.getFileName() + ".");
        }
        return Set.copyOf(names);
    }
}
