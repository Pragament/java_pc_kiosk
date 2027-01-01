package com.labcontrol.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.labcontrol.service.KioskFolder;
import com.labcontrol.service.SupabaseService;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class ManagedClass implements AutoCloseable {
    // Class policies only affect tested application names in this inventory.
    static final Set<String> MANAGED = Set.of(
            "notepad.exe", "calc.exe", "calculatorapp.exe", "mspaint.exe",
            "chrome.exe", "msedge.exe", "firefox.exe", "brave.exe", "opera.exe",
            "winword.exe", "excel.exe", "powerpnt.exe", "vlc.exe", "code.exe",
            "teams.exe", "zoom.exe", "discord.exe", "spotify.exe", "blender.exe");
    // Apps that exist only on Linux keep their Linux name. The others share the Windows name.
    static final Set<String> LINUX_ONLY = Set.of("gedit", "gnome-text-editor", "gnome-calculator", "soffice.bin");
    private static final Set<String> MANAGED_ON_LINUX = Stream.concat(MANAGED.stream(), LINUX_ONLY.stream())
            .collect(Collectors.toUnmodifiableSet());

    /** The browsers the extension works in. */
    private static final Set<String> RECORDED = Set.of("msedge.exe", "chrome.exe", "firefox.exe");

    private record Student(String id, String classCode, String roll, String name) {}
    private record Rules(long version, long deadline, Set<String> blocked, String status) {}

    private final SupabaseService service = SupabaseService.shared();
    private final ScheduledExecutorService heartbeat = scheduler("ClassPolicyHeartbeat");
    private final ScheduledExecutorService monitoring = scheduler("ClassProcessMonitor");
    private final Surroundings surroundings;
    /** Seconds until the next check of the class rules. */
    private static final int CHECK = 120, AFTER_CHANGE = 5, AFTER_ERROR = 30;
    private volatile long nextCheck = System.nanoTime();
    private final Repeats repeats = new Repeats();
    private volatile Student student;
    private volatile Rules rules;
    /** Closed as long as the kiosk runs, also without a class. The list is a file on this PC. */
    private final Set<String> alwaysBlocked = AlwaysBlocked.read(AlwaysBlocked.defaultFile(), managed(AppControl.isWindows()));
    /** The browser of a PC without Edge. A class that closes it would leave no browser there. */
    private final Set<String> neverBlocked = AlwaysBlocked.read(
            AlwaysBlocked.defaultFile().resolveSibling("never-blocked.txt"), managed(AppControl.isWindows()));
    private static final ZoneId REPORT_ZONE = ZoneId.of("Asia/Kolkata");
    private record Focus(Student student, String process, long startedAt, long lastSample) {}
    private Focus focus;
    private Student openFor;
    private Set<String> opened = Set.of();
    /** Null if this PC has no pairing code. */
    private BridgePort browser;
    private final ExtensionWatch extension = new ExtensionWatch();
    private JsonNode websites;
    private long websiteVersion = -1;
    private static final long TITLE_WAIT_SECONDS = 2;
    record Visit(String domain, String action, String address, String title, long time) {}
    private record Waiting(Student student, Visit visit) {}
    /** Visits whose title has not arrived yet. */
    private final Map<String, Waiting> untitled = new LinkedHashMap<>();
    private final ScheduledExecutorService titles = scheduler("BrowserTitles");

    public ManagedClass() {
        this(new Surroundings.OwnAccount(), Map.of());
    }

    ManagedClass(Surroundings surroundings, Map<String, BrowserBridge.Request> requests) {
        this.surroundings = surroundings;
        String pairing = KioskFolder.pairingCode();
        if (pairing != null) {
            browser = new BridgePort(() -> new BrowserBridge(pairing, this::browserPolicy, this::browserEvent,
                    surroundings::isAtScreen, requests));
            titles.scheduleWithFixedDelay(() -> browser.check(surroundings.isAtScreen()), 0, 5, TimeUnit.SECONDS);
        }
        heartbeat.scheduleWithFixedDelay(() -> { if (System.nanoTime() - nextCheck >= 0) refresh(); }, 0, 5, TimeUnit.SECONDS);
        monitoring.scheduleWithFixedDelay(this::scan, 0, 2, TimeUnit.SECONDS);
    }

    private static ScheduledExecutorService scheduler(String name) {
        return Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    public String sessionStatus() {
        if (student == null) return "No active class";
        Rules current = rules;
        if (current == null) return "Joined. Waiting for class policy.";
        if (System.nanoTime() >= current.deadline()) return "Policy expired. Waiting for the kiosk to reconnect.";
        if (!AppControl.isSupported()) return "Class active. " + AppControl.UNAVAILABLE;
        if (browser != null && extension.isSilent()) {
            return "Your pages are not being saved: the kiosk extension in the browser does not answer. Tell your teacher.";
        }
        String noTime = surroundings.inFrontUnavailable();
        return "Class active. Monitoring and restrictions are running." + (noTime == null ? "" : " " + noTime);
    }

    /** An open class the student can choose. */
    public record OpenClass(String code, String name) {
        @Override
        public String toString() { return name; }
    }

    /** Joins the open class with a signed-in student. If several are open and none was chosen, returns them instead. */
    public List<OpenClass> joinSignedIn(String token, String classCode) throws IOException, InterruptedException {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("p_token", token);
        parameters.put("p_class", classCode);
        JsonNode joined = service.control("kiosk_join_student", parameters);
        if (joined.path("classes").isArray()) {
            List<OpenClass> open = new ArrayList<>();
            for (JsonNode item : joined.path("classes")) {
                String subject = item.path("subject").asText("");
                open.add(new OpenClass(item.path("class_code").asText(),
                        item.path("class_name").asText() + (subject.isBlank() ? "" : " - " + subject)));
            }
            return open;
        }
        begin(joined, joined.path("admission_number").asText(), joined.path("name").asText());
        return List.of();
    }

    /** Joins the class of this PC without a student. Returns false while its teacher has not started it. */
    boolean joinAsPc(String code) throws IOException, InterruptedException {
        JsonNode joined = service.control("kiosk_join_pc", Map.of("p_class", code, "p_join", true));
        if (joined.path("waiting").asBoolean()) return false;
        begin(joined, joined.path("admission_number").asText(), joined.path("name").asText());
        return true;
    }

    /** The name of the student in the class, from the school's list, or null. */
    public String studentName() {
        Student current = student;
        return current == null ? null : current.name();
    }

    /** The older way to join, with a class code and typed names. Only for a PC with its own login. */
    public void join(String code, String roll, String name) throws IOException, InterruptedException {
        JsonNode joined = service.control("kiosk_join_class", Map.of("p_code", code, "p_roll", roll, "p_name", name));
        begin(joined, roll, name);
    }

    private void begin(JsonNode joined, String roll, String name) throws IOException {
        if (joined.hasNonNull("error")) throw new IOException(joined.path("error").asText());
        String id = joined.path("student_session").asText();
        String classCode = joined.path("class_code").asText();
        if (id.isBlank() || classCode.isBlank()) throw new IOException("The server did not confirm a class session.");
        synchronized (this) {
            finishFocus(System.currentTimeMillis());
            saveUntitled();
            rules = null;
            websites = null;
            websiteVersion = -1;
            student = new Student(id, classCode, roll, name);
        }
        heartbeat.execute(this::refresh);
    }

    private void refresh() {
        Student current = student;
        if (current == null) return;
        Rules previous = rules;
        checkAgainIn(AFTER_ERROR);
        try {
            Map<String, Object> parameters = new HashMap<>();
            parameters.put("p_student", current.id());
            parameters.put("p_applied", previous == null ? null : previous.version());
            parameters.put("p_status", previous == null ? "PENDING" : previous.status());
            JsonNode response = service.control("kiosk_heartbeat", parameters);
            synchronized (this) {
                if (student != current) return;
                if (!response.path("active").asBoolean()) {
                    finishFocus(System.currentTimeMillis());
                    saveUntitled();
                    student = null;
                    rules = null;
                    websites = null;
                    websiteVersion = -1;
                    service.sendNow();
                    System.out.println("Class ended. Class restrictions were removed.");
                    return;
                }
                Set<String> blocked = new HashSet<>();
                String status = "APPLIED";
                if (response.path("blocked").isArray()) {
                    status = applyRules(response, AppControl.isWindows(), blocked);
                } else if (previous != null) {
                    blocked.addAll(previous.blocked());
                    status = previous.status();
                } else {
                    return;
                }
                blocked.removeAll(neverBlocked);
                blocked.addAll(alwaysBlocked);
                status = AppControl.status(status, !blocked.isEmpty(), AppControl.isSupported());
                long lease = Math.max(0, Math.min(300, response.path("lease_seconds").asLong()));
                rules = new Rules(response.path("version").asLong(), System.nanoTime() + TimeUnit.SECONDS.toNanos(lease),
                        Set.copyOf(blocked), status);
                // After a change one more check follows, so the teacher sees that the new rule works on this PC.
                // A server without the change for the free plan gives only two minutes, and so does the end of a class.
                boolean changed = previous == null || previous.version() != rules.version()
                        || !previous.status().equals(rules.status());
                checkAgainIn(changed ? AFTER_CHANGE : lease > CHECK ? CHECK : CHECK / 2);
            }
            long version = response.path("version").asLong();
            if (browser != null && version != websiteVersion) {
                JsonNode fetched = service.control("kiosk_device_website_rules", Map.of("p_student", current.id()));
                synchronized (this) {
                    if (student == current && fetched.isArray()) {
                        websites = fetched;
                        websiteVersion = version;
                    }
                }
            }
        } catch (IOException e) {
            System.err.println("Class service temporarily unavailable.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void checkAgainIn(int seconds) {
        nextCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    /** Adds the apps to close on this system and returns the status. A rule for the other system's apps is no failure. */
    static String applyRules(JsonNode response, boolean windows, Set<String> blocked) {
        String status = "APPLIED";
        boolean allowlist = response.path("mode").asText().equals("ALLOWLIST");
        if (allowlist) blocked.addAll(managed(windows));
        for (JsonNode process : response.path("blocked")) {
            String name = process.asText();
            if (!MANAGED.contains(name) && !LINUX_ONLY.contains(name)) status = "FAILED";
            else if (allowlist) blocked.remove(name);
            else if (managed(windows).contains(name)) blocked.add(name);
        }
        return status;
    }

    static Set<String> managed(boolean windows) {
        return windows ? MANAGED : MANAGED_ON_LINUX;
    }

    private synchronized Map<String, ?> browserPolicy() {
        extension.heard();
        // Right after "Switch user" the browser of the other account can still reach this kiosk.
        if (!surroundings.isAtScreen() || student == null || rules == null || websites == null) return Map.of("leaseMs", 0);
        long lease = TimeUnit.NANOSECONDS.toMillis(rules.deadline() - System.nanoTime());
        if (lease <= 0) return Map.of("leaseMs", 0);
        return Map.of("leaseMs", lease, "session", student.id(), "rules", websites);
    }

    private synchronized void browserEvent(JsonNode event) {
        extension.heard();
        String id = event.path("visit").asText("");
        if (!event.has("domain")) {
            saveVisit(untitled.remove(id), text(event, "title", MAX_TITLE));
            return;
        }
        if (student == null || rules == null || websites == null || System.nanoTime() >= rules.deadline()
                || !student.id().equals(event.path("session").asText())) return;
        Visit visit = visit(event, System.currentTimeMillis());
        if (visit == null) return;
        Waiting next = new Waiting(student, visit);
        if (id.length() != 36 || untitled.size() >= 100) {
            saveVisit(next, visit.title());
            return;
        }
        untitled.put(id, next);
        titles.schedule(() -> {
            synchronized (this) { saveVisit(untitled.remove(id), null); }
        }, TITLE_WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static final int MAX_ADDRESS = 500;
    private static final int MAX_TITLE = 150;

    /** Reads a visit from the extension, or null if it is not valid. */
    static Visit visit(JsonNode event, long now) {
        String domain = event.path("domain").asText();
        String action = event.path("action").asText();
        if (domain.length() > 240 || !domain.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")
                || !(action.equals("OPENED") || action.equals("BLOCKED"))) return null;
        String address = text(event, "url", MAX_ADDRESS);
        // An address of another site, or with a user name in front of the site, is left out. The visit still counts.
        if (address != null && !address.matches("https?://" + Pattern.quote(domain) + "\\.?(:\\d{1,5})?([/?#]\\S*)?")) {
            address = null;
        }
        // The visit happened a moment before this message. A time from further away is not believed.
        long time = event.path("time").asLong(now);
        return new Visit(domain, action, address, text(event, "title", MAX_TITLE),
                time > now || now - time > 10_000 ? now : time);
    }

    private static String text(JsonNode event, String field, int limit) {
        String value = event.path(field).isTextual() ? event.path(field).asText().replace('\0', ' ').strip() : "";
        if (value.isEmpty()) return null;
        return value.codePointCount(0, value.length()) <= limit ? value
                : value.substring(0, value.offsetByCodePoints(0, limit));
    }

    private void saveVisit(Waiting waiting, String title) {
        if (waiting == null) return;
        Student current = waiting.student();
        Visit visit = waiting.visit();
        String page = visit.address() == null ? visit.domain() : visit.address();
        if (!repeats.isNew(current.id(), visit.action() + " " + page, visit.time())) return;
        service.logClassVisit(service.computerName(), visit.domain(), visit.action(), visit.address(), title, visit.time(),
                current.classCode(), current.roll(), current.name(), current.id());
    }

    private void saveUntitled() {
        untitled.values().forEach(waiting -> saveVisit(waiting, null));
        untitled.clear();
    }

    private void scan() {
        Student current = student;
        Rules currentRules = rules;
        if (current == null || currentRules == null || System.nanoTime() >= currentRules.deadline()
                || !AppControl.isSupported()) {
            synchronized (this) { finishFocus(System.currentTimeMillis()); }
            closeAlwaysBlocked();
            return;
        }
        Set<String> blockedLogged = new HashSet<>();
        Set<String> open = new HashSet<>();
        try (var processes = ProcessHandle.allProcesses()) {
            processes.forEach(process -> {
                if (student != current || rules != currentRules || System.nanoTime() >= currentRules.deadline()) return;
                String name = managedName(process);
                if (name == null) return;
                if (!currentRules.blocked().contains(name)) {
                    if (surroundings.counts(process)) open.add(name);
                    return;
                }
                String app = UsageMonitor.getFriendlyAppName(name);
                synchronized (this) {
                    if (student != current || rules != currentRules || System.nanoTime() >= currentRules.deadline()) return;
                    if (currentRules.blocked().contains(name)) {
                        if (process.destroyForcibly()) {
                            if (blockedLogged.add(name)
                                    && repeats.isNew(current.id(), "BLOCKED " + name, System.currentTimeMillis())) {
                                service.logClassActivity(service.computerName(), app, name, "BLOCKED", current.classCode(), current.roll(), current.id());
                            }
                        } else if (process.isAlive()) {
                            rules = new Rules(currentRules.version(), currentRules.deadline(), currentRules.blocked(), "FAILED");
                        }
                    }
                }
            });
        } catch (RuntimeException e) {
            System.err.println("Unable to inspect managed applications.");
        }
        if (surroundings.inFrontUnavailable() == null) {
            sampleForeground(current, currentRules);
        } else {
            // Without the window in front, a browser that is open must do.
            open.stream().filter(this::isRecorded).findFirst().ifPresent(name -> checkExtension(current, name));
            logOpened(current, currentRules, open);
        }
    }

    /** Without a class nothing is logged and nothing is sent. */
    private void closeAlwaysBlocked() {
        if (alwaysBlocked.isEmpty() || !AppControl.isSupported()) return;
        try (var processes = ProcessHandle.allProcesses()) {
            processes.filter(process -> {
                String name = managedName(process);
                return name != null && alwaysBlocked.contains(name);
            }).forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException e) {
            System.err.println("Unable to inspect managed applications.");
        }
    }

    /** Without the window in front, an app counts as opened when it starts. Its time stays unknown. */
    private synchronized void logOpened(Student current, Rules currentRules, Set<String> open) {
        if (student != current || rules != currentRules) return;
        if (openFor != current) opened = Set.of();
        for (String process : open) {
            if (opened.contains(process)) continue;
            String app = UsageMonitor.getFriendlyAppName(process);
            service.logClassActivity(service.computerName(), app, process, "OPENED", current.classCode(), current.roll(), current.id());
            service.addClassUsage(current.classCode(), app, process, current.name(), current.roll(), current.id());
        }
        openFor = current;
        opened = open;
    }

    private String managedName(ProcessHandle process) {
        var metadata = process.info();
        if (metadata.command().isEmpty() || !surroundings.watches(process)) return null;
        String other = AlwaysBlocked.onLinux(metadata.command().get(), metadata.arguments().orElse(new String[0]));
        if (!AppControl.isWindows() && alwaysBlocked.contains(other)) return other;
        return RunningApps.name(process)
                .filter(name -> managed(AppControl.isWindows()).contains(name) || alwaysBlocked.contains(name)).orElse(null);
    }

    private synchronized void sampleForeground(Student current, Rules currentRules) {
        if (student != current || rules != currentRules || System.nanoTime() >= currentRules.deadline()) return;
        long now = System.currentTimeMillis();
        String process = null;
        try {
            process = ProcessHandle.of(surroundings.inFront()).map(this::managedName).orElse(null);
            if (process != null && currentRules.blocked().contains(process)) process = null;
        } catch (RuntimeException | LinkageError e) {
            finishFocus(now);
            return;
        }
        if (isRecorded(process)) checkExtension(current, process);
        if (focus != null && focus.student() == current && focus.process().equals(process)
                && now - focus.lastSample() <= 5000 && now >= focus.lastSample()) {
            focus = new Focus(current, process, focus.startedAt(), now);
            return;
        }
        finishFocus(now);
        if (process != null) {
            focus = new Focus(current, process, now, now);
            // Shows an app that is still in use. Each use is saved with its time when it ends.
            if (repeats.isFirst(current.id(), "OPENED " + process)) {
                service.logClassActivity(service.computerName(), UsageMonitor.getFriendlyAppName(process), process, "OPENED",
                        current.classCode(), current.roll(), current.id());
            }
        }
    }

    /** The browser of this PC, which needs the extension. The others are on the list of apps that are always closed. */
    private boolean isRecorded(String process) {
        return browser != null && process != null && RECORDED.contains(process) && !alwaysBlocked.contains(process);
    }

    /** The teacher sees one line in the activity of this student. It goes out with the other records. */
    private void checkExtension(Student current, String process) {
        extension.browserInFront();
        if (extension.isSilent() && repeats.isFirst(current.id(), "SILENT EXTENSION")) {
            service.logClassActivity(service.computerName(),
                    UsageMonitor.getFriendlyAppName(process) + " without the kiosk extension", process, "OPENED",
                    current.classCode(), current.roll(), current.id());
        }
    }

    private void finishFocus(long now) {
        Focus finished = focus;
        focus = null;
        if (finished == null) return;
        long end = Math.min(now, finished.lastSample() + 2000);
        for (long start = finished.startedAt(); start < end;) {
            long midnight = Instant.ofEpochMilli(start).atZone(REPORT_ZONE).toLocalDate().plusDays(1)
                    .atStartOfDay(REPORT_ZONE).toInstant().toEpochMilli();
            long until = Math.min(end, midnight);
            Student current = finished.student();
            service.addClassUsage(current.classCode(), UsageMonitor.getFriendlyAppName(finished.process()),
                    finished.process(), current.name(), current.roll(), current.id(), start, (until - start) / 1000);
            start = until;
        }
    }

    public void leave() {
        Student previous;
        synchronized (this) {
            finishFocus(System.currentTimeMillis());
            saveUntitled();
            previous = student;
            student = null;
            rules = null;
            websites = null;
            websiteVersion = -1;
        }
        if (previous == null) return;
        service.sendNow();
        try {
            service.control("kiosk_leave_class", Map.of("p_student", previous.id()));
        } catch (IOException e) {
            System.err.println("Class was left locally. Server presence will expire.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        leave();
        heartbeat.shutdownNow();
        monitoring.shutdownNow();
        titles.shutdownNow();
        if (browser != null) browser.close();
    }
}
