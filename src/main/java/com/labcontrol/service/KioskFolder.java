package com.labcontrol.service;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** The folder of this PC that only an administrator can change, and what the setup wrote into it. */
public final class KioskFolder {
    private KioskFolder() {}

    public static Path path() {
        String programData = System.getenv("ProgramData");
        return programData == null ? Path.of(System.getProperty("user.home"), ".kiosk")
                : Path.of(programData, "LabControlStudentAgent");
    }

    /** Only the system and administrators can open this one. The service keeps the records here that are not sent yet. */
    public static Path privateFolder() { return path().resolve("private"); }

    /** The code the browser extension and the student's window show to the kiosk, or null. */
    public static String pairingCode() {
        String code = System.getenv("KIOSK_BROWSER_TOKEN");
        try {
            if (code == null) code = Files.readString(path().resolve("pairing-code.txt")).strip();
        } catch (IOException e) {
            return null;
        }
        return code.matches("[A-Za-z0-9_-]{32,128}") ? code : null;
    }

    /** How the kiosk works on this PC. The administrator chooses it at the setup. */
    public record Mode(boolean silent, String classCode) {
        private static final Mode VISIBLE = new Mode(false, "");
    }

    public static Mode mode() throws IOException { return mode(path().resolve("mode.properties")); }

    /** Without a file the student signs in. A file that cannot be understood is an error, never a guess. */
    static Mode mode(Path file) throws IOException {
        if (!Files.exists(file)) return Mode.VISIBLE;
        Properties values = new Properties();
        try (Reader reader = Files.newBufferedReader(file)) {
            values.load(reader);
        } catch (IllegalArgumentException e) {
            throw new IOException("mode.properties cannot be read.", e);
        }
        String mode = values.getProperty("MODE", "").strip().toLowerCase(Locale.ROOT);
        String code = values.getProperty("CLASS_CODE", "").strip().toUpperCase(Locale.ROOT);
        if (mode.equals("visible")) return Mode.VISIBLE;
        if (mode.equals("silent") && code.matches("[0-9A-F]{8}")) return new Mode(true, code);
        throw new IOException("mode.properties is not right. Run the setup again.");
    }
}
