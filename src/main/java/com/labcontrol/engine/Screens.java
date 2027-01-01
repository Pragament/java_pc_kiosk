package com.labcontrol.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** Who is at the screen of this PC. Only a service of the system needs to ask. */
final class Screens {
    /** One sign-in to the PC. The same account gets a new id when it signs in again. */
    record Person(String id, long number, String user) {}

    /** On Linux the watchdog of the kit writes it. Only the system can write there. */
    private static final Path AT_SCREEN = Path.of("/run/workshop-kiosk/at-screen");

    private Screens() {}

    /** Accounts behind "Switch user" are not in it. */
    static List<Person> active() {
        if (AppControl.isWindows()) return WindowsSession.active();
        try {
            return atScreen(Files.readString(AT_SCREEN));
        } catch (IOException e) {
            return List.of();
        }
    }

    static List<Person> atScreen(String line) {
        String[] parts = line.strip().split("\\s+", 3);
        return parts.length == 3 && parts[1].matches("\\d{1,10}")
                ? List.of(new Person(parts[0] + " " + parts[1], Long.parseLong(parts[1]), parts[2])) : List.of();
    }

    /** The session (Windows) or the account (Linux) of the program that called the bridge, 0 if it is not known. */
    static long caller(int port) {
        if (AppControl.isWindows()) return WindowsSession.ofConnection(port, BrowserBridge.PORT);
        for (String table : List.of("/proc/net/tcp", "/proc/net/tcp6")) {
            try (Stream<String> lines = Files.lines(Path.of(table))) {
                long account = lines.mapToLong(line -> account(line, port, BrowserBridge.PORT)).filter(id -> id > 0)
                        .findFirst().orElse(0);
                if (account > 0) return account;
            } catch (IOException | java.io.UncheckedIOException e) {
                // The other table may have it.
            }
        }
        return 0;
    }

    /** The account that owns the connection in this line of Linux's table, 0 if it is another connection. */
    static long account(String line, int from, int to) {
        String[] columns = line.strip().split("\\s+");
        return columns.length > 7 && columns[1].endsWith(hex(from)) && columns[2].endsWith(hex(to))
                && columns[7].matches("\\d{1,10}") ? Long.parseLong(columns[7]) : 0;
    }

    private static String hex(int port) { return String.format(Locale.ROOT, ":%04X", port); }
}
