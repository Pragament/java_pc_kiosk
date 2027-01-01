package com.labcontrol.service;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** The number of this PC and the key it made when it was registered. The key never leaves the PC except in its own calls. */
record PcRegistration(String pcName, String key) {
    /** One file for all accounts of the PC. On Windows only an administrator can write it. */
    static Path defaultFile() {
        return KioskFolder.path().resolve("pc.properties");
    }

    /** Returns null if this PC is not registered with this server yet. */
    static PcRegistration load(Path file, String server) {
        if (!Files.exists(file)) return null;
        Properties saved = new Properties();
        try (Reader reader = Files.newBufferedReader(file)) {
            saved.load(reader);
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Could not read the number of this PC.");
            return null;
        }
        String name = saved.getProperty("PC_NAME", ""), key = saved.getProperty("PC_KEY", "");
        return server.equals(saved.getProperty("SERVER")) && !name.isBlank() && key.matches("[0-9a-f]{64}")
                ? new PcRegistration(name, key) : null;
    }

    /** Stores the registration next to its final place first, so a PC without write access fails before it registers. */
    static Path prepare(Path file, String server, String key) throws IOException {
        try {
            Files.createDirectories(file.getParent());
            Path next = file.resolveSibling("pc.new");
            write(next, server, "", key);
            return next;
        } catch (AccessDeniedException e) {
            throw new IOException("This PC has no number yet. An administrator must run the setup.");
        }
    }

    static void finish(Path prepared, Path file, String server, String name, String key) throws IOException {
        write(prepared, server, name, key);
        Files.move(prepared, file, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void write(Path file, String server, String name, String key) throws IOException {
        Properties values = new Properties();
        values.setProperty("SERVER", server);
        values.setProperty("PC_NAME", name);
        values.setProperty("PC_KEY", key);
        try (Writer writer = Files.newBufferedWriter(file)) {
            values.store(writer, "Made by the kiosk on this PC. Do not copy this file to another PC.");
        }
    }

    static String newKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * An id that stays the same after a restart and after installing the kiosk again. Windows' own id alone is not
     * enough: PCs copied from one disk image can share it. So the id of the mainboard is added.
     * If one of the two cannot be read, this fails. A guess would make a second PC later.
     */
    static String pcId() throws IOException, InterruptedException {
        List<String> parts;
        if (System.getProperty("os.name", "").startsWith("Windows")) {
            parts = run(System.getenv("SystemRoot") + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
                    "-NoProfile", "-NonInteractive", "-Command", "$ErrorActionPreference='Stop';"
                    + "(Get-ItemProperty HKLM:\\SOFTWARE\\Microsoft\\Cryptography).MachineGuid;"
                    + "(Get-CimInstance Win32_ComputerSystemProduct).UUID");
            if (parts.size() != 2) throw new IOException("Could not read the id of this PC. Please try again.");
        } else {
            // Copied PCs can share this id too. Only the setup, as administrator, may read the mainboard's.
            parts = linuxParts(Files.readString(Path.of("/etc/machine-id")), Path.of("/sys/class/dmi/id/product_uuid"));
        }
        return pcId(parts);
    }

    static List<String> linuxParts(String machine, Path mainboard) throws IOException {
        return Files.isReadable(mainboard) ? List.of(machine.strip(), Files.readString(mainboard).strip())
                : List.of(machine.strip());
    }

    static String pcId(List<String> parts) throws IOException {
        if (parts.stream().anyMatch(String::isBlank)) throw new IOException("Could not read the id of this PC. Please try again.");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("pragament-kiosk|" + String.join("|", parts).toLowerCase(java.util.Locale.ROOT))
                            .getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> run(String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(false)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        process.getOutputStream().close();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Could not read the id of this PC in time. Please try again.");
        }
        try (var output = process.inputReader()) {
            List<String> lines = output.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
            return process.exitValue() == 0 ? lines : List.of();
        }
    }
}
