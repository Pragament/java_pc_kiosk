package com.labcontrol.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.labcontrol.service.KioskFolder;
import com.labcontrol.service.SupabaseService;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The kiosk as a service of the system (SYSTEM on Windows, root on Linux). A student cannot end it. It closes other
 * browsers, records and sends. In the student's session runs only a small program, see {@link ServiceDoor}.
 */
public final class KioskService implements Surroundings {
    /** In silent mode the PC asks this often whether the teacher has started the class: as often as in a class. */
    private static final long ASK_AGAIN = TimeUnit.SECONDS.toNanos(120), AFTER_ERROR = TimeUnit.SECONDS.toNanos(30);
    /** So long a student may be away, for example behind a lock screen, before the place in the class is given up. */
    private static final long AWAY = TimeUnit.MINUTES.toNanos(5);
    private static final long REPORT_LASTS = TimeUnit.SECONDS.toNanos(10), REPORT_MISSING = TimeUnit.SECONDS.toNanos(30);

    private record Front(long process, String unavailable, long at) {}

    private final KioskFolder.Mode mode;
    private final SupabaseService service = SupabaseService.shared();
    private final ManagedClass kiosk;
    private final LocalDoor door;
    private volatile Front front = new Front(0, null, System.nanoTime());
    private volatile Screens.Person owner;
    private long nextAsk = System.nanoTime(), awaySince;
    private boolean away;

    public KioskService() throws IOException {
        mode = KioskFolder.mode();
        if (KioskFolder.pairingCode() == null) throw new IOException("The pairing code is missing. Run the setup again.");
        kiosk = new ManagedClass(this, Map.of("/kiosk/session", this::session, "/kiosk/sign-in", this::signIn));
        door = new LocalDoor(kiosk);
    }

    /** Runs until the system ends it. */
    public void run() throws InterruptedException {
        System.out.println("The kiosk runs as a service, " + (mode.silent() ? "without a sign-in." : "students sign in."));
        while (true) {
            try {
                check(Screens.active(), System.nanoTime());
            } catch (RuntimeException e) {
                System.err.println("Could not check who is at the screen.");
            }
            Thread.sleep(5000);
        }
    }

    private synchronized void check(List<Screens.Person> here, long now) throws InterruptedException {
        if (kiosk.studentName() != null) {
            boolean present = mode.silent() ? !here.isEmpty() : owner == null || here.contains(owner);
            if (present) away = false;
            else if (!away) {
                away = true;
                awaySince = now;
            }
            // The next person must not use the PC under this student's name.
            if (!present && (!here.isEmpty() || now - awaySince > AWAY)) {
                away = false;
                kiosk.leave();
            }
            return;
        }
        if (!mode.silent() || here.isEmpty() || service.needsPcNumber() || now - nextAsk < 0) return;
        nextAsk = now + ASK_AGAIN;
        try {
            kiosk.joinAsPc(mode.classCode());
        } catch (IOException e) {
            nextAsk = now + AFTER_ERROR;
            System.err.println("Could not join the class of this PC: " + e.getMessage());
        }
    }

    /** The program in the student's session says which window is in front, and hears what to show. */
    private Object session(JsonNode input, int caller) {
        if (input.path("front").isIntegralNumber()) {
            String why = input.path("unavailable").asText("");
            front = new Front(input.path("front").asLong(), why.isBlank() ? null : why.substring(0, Math.min(200, why.length())),
                    System.nanoTime());
        }
        return state(new HashMap<>());
    }

    private Map<String, Object> state(Map<String, Object> answer) {
        answer.put("silent", mode.silent());
        answer.put("needs_number", door.needsPcNumber());
        answer.put("pc", door.pcName());
        answer.put("student", door.studentName());
        answer.put("status", door.status());
        return answer;
    }

    private synchronized Object signIn(JsonNode input, int caller) {
        Map<String, Object> answer = new HashMap<>();
        try {
            if (mode.silent()) throw new IOException("This PC works without a sign-in.");
            if (kiosk.studentName() != null) throw new IOException("A student is signed in already.");
            StudentDoor.Way way;
            try {
                way = StudentDoor.Way.valueOf(input.path("way").asText());
            } catch (IllegalArgumentException e) {
                throw new IOException("Unknown way to sign in.");
            }
            long number = Screens.caller(caller);
            Screens.Person person = Screens.active().stream().filter(one -> one.number() == number).findFirst().orElse(null);
            answer.put("classes", door.signIn(new StudentDoor.Details(way, input.path("admission").asText(),
                    input.path("phone").asText(), input.path("pin").asText(), input.path("password").asText()),
                    input.path("class").isTextual() ? input.path("class").asText() : null));
            owner = person;
            away = false;
        } catch (IOException e) {
            answer.put("error", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            answer.put("error", "Sign-in stopped.");
        }
        return state(answer);
    }

    /** Other browsers are closed in every account of this PC. */
    @Override public boolean watches(ProcessHandle process) { return true; }

    @Override
    public boolean counts(ProcessHandle process) {
        if (AppControl.isWindows()) return true;
        String user = process.info().user().orElse("");
        return Screens.active().stream().anyMatch(person -> person.user().equals(user));
    }

    @Override
    public long inFront() {
        Front last = front;
        return System.nanoTime() - last.at() > REPORT_LASTS ? 0 : last.process();
    }

    @Override
    public String inFrontUnavailable() {
        Front last = front;
        return System.nanoTime() - last.at() > REPORT_MISSING ? "Time in front is not available now." : last.unavailable();
    }

    /** The service keeps the port. Who calls is checked for each call. */
    @Override public boolean isAtScreen() { return true; }

    @Override
    public boolean isAtScreen(int callerPort) {
        long number = Screens.caller(callerPort);
        return number == 0 || Screens.active().stream().anyMatch(person -> person.number() == number);
    }
}
