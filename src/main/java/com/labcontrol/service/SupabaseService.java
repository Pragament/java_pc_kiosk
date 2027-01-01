package com.labcontrol.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class SupabaseService {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_ATTEMPTS = 3;
    /** Without a class. In a class the check of the class rules says the same. */
    private static final int SEEN_SECONDS = 300;
    /** Records are collected and sent together. They wait on the disk, so nothing is lost when the PC is switched off. */
    private static final int SEND_SECONDS = 45;
    private static final int MAX_BATCH = 32;
    private static final String VERSION = "1.0.0";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static volatile boolean asService;

    /** Records wait in the folder of the system, not in the one of an account. Before the first use of shared(). */
    public static void runAsService() { asService = true; }

    private static final class Shared {
        private static final SupabaseService INSTANCE = new SupabaseService(loadConfiguration());
    }

    private record Configuration(URI origin, String key, String email, String password, Path spool, String pcName,
                                 Path registration) {
        /** Only PCs of the older setup have their own login. The others register with their number. */
        boolean hasLogin() { return !email.isBlank(); }
    }
    private record Event(String kind, Map<String, Object> fields) {}
    private record StudentSession(String classCode, String studentId) {}
    private record ServerTime(long millis, long nanos) {}

    private final Configuration configuration;
    private final Thread writer;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ArrayBlockingQueue<Event> pending = new ArrayBlockingQueue<>(256);
    private volatile StudentSession studentSession;
    private volatile String token;
    private volatile PcRegistration pc;
    private long tokenExpiresAt;
    private volatile long lastSignal = System.nanoTime() - TimeUnit.SECONDS.toNanos(SEEN_SECONDS);
    private final Semaphore sendNow = new Semaphore(0);
    private volatile ServerTime serverTime;

    private SupabaseService(Configuration configuration) {
        this.configuration = configuration;
        if (configuration != null) {
            if (!configuration.hasLogin()) {
                pc = PcRegistration.load(configuration.registration(), configuration.origin().getHost());
                Thread seen = new Thread(this::reportSeen, "SupabasePcSeen");
                seen.setDaemon(true);
                seen.start();
            }
            writer = new Thread(this::writePending, "SupabaseLogWriter");
            writer.setDaemon(true);
            writer.start();
        } else {
            writer = null;
        }
    }

    // Package-private entry point for testing HTTP behavior against a local server.
    SupabaseService(URI origin, String key, String email, String password) {
        this(origin, key, email, password, null);
    }

    SupabaseService(URI origin, String key, String email, String password, Path spool) {
        this(new Configuration(origin, key, email, password, spool, "", null));
    }

    // A PC without a login. Its number and key are in the registration file.
    SupabaseService(URI origin, String key, Path registration, Path spool) {
        this(new Configuration(origin, key, "", "", spool, "", registration));
    }

    public static SupabaseService shared() {
        return Shared.INSTANCE;
    }

    public String computerName() {
        PcRegistration registered = pc;
        if (registered != null) return registered.pcName();
        if (configuration != null && !configuration.pcName().isBlank()) {
            return configuration.pcName();
        }
        return System.getenv().getOrDefault("COMPUTERNAME", "PC-1");
    }

    /** True if this PC has no number yet, or the teacher has freed its number. */
    public boolean needsPcNumber() {
        return configuration != null && !configuration.hasLogin() && pc == null;
    }

    /**
     * Registers this PC with its number. Doing it again on the same PC updates its entry and never makes a second one.
     * Returns the number as saved.
     */
    public synchronized String registerPc(String number) throws IOException, InterruptedException {
        return registerPc(number, null);
    }

    synchronized String registerPc(String number, String pcId) throws IOException, InterruptedException {
        if (configuration == null) throw new IOException("The kiosk settings are missing or wrong.");
        if (configuration.hasLogin()) throw new IOException("This PC has its own login and needs no number.");
        String server = configuration.origin().getHost(), newKey = PcRegistration.newKey();
        Path prepared = PcRegistration.prepare(configuration.registration(), server, newKey);
        try {
            JsonNode answer = publicCall("kiosk_register_pc", Map.of("p_number", number,
                    "p_pc_id", pcId == null ? PcRegistration.pcId() : pcId, "p_key", newKey, "p_version", VERSION));
            if (answer.hasNonNull("error")) throw new IOException(answer.path("error").asText());
            String name = answer.path("pc_name").asText();
            if (name.isBlank()) throw new IOException("The server did not confirm the PC number.");
            PcRegistration.finish(prepared, configuration.registration(), server, name, newKey);
            pc = new PcRegistration(name, newKey);
            return name;
        } finally {
            Files.deleteIfExists(prepared);
        }
    }

    /** Calls a function that is open to the publishable key, for example the student sign-in. Sends no key of the PC. */
    public JsonNode publicCall(String operation, Map<String, ?> values) throws IOException, InterruptedException {
        if (configuration == null) throw new IOException("The kiosk settings are missing or wrong.");
        HttpResponse<String> response = post("/rest/v1/rpc/" + operation, values, null, false);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException(response.statusCode() == 404 ? "This is not set up on the server yet. Tell your teacher."
                    : "The server answered with an error (HTTP " + response.statusCode() + ").");
        }
        return response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
    }

    /** Tells the server that this PC is on, also without a class. */
    private void reportSeen() {
        try {
            while (true) {
                PcRegistration current = pc;
                if (current != null && System.nanoTime() - lastSignal >= TimeUnit.SECONDS.toNanos(SEEN_SECONDS)) {
                    try {
                        JsonNode answer = control("kiosk_pc_seen", Map.of());
                        if (answer.path("registered").isBoolean() && !answer.path("registered").asBoolean() && pc == current) {
                            System.err.println("The number of this PC was freed in the dashboard.");
                            pc = null;
                        }
                    } catch (IOException e) {
                        // The next try is in 15 seconds.
                    }
                }
                Thread.sleep(15_000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void stopWriter() throws InterruptedException {
        if (writer != null) {
            writer.interrupt();
            writer.join(6000);
        }
    }

    private static Configuration loadConfiguration() {
        try {
            Properties local = new Properties();
            String file = System.getenv("SUPABASE_CONFIG_FILE");
            String programData = System.getenv("ProgramData");
            if (file == null && programData != null) {
                Path defaultFile = Path.of(programData, "LabControlStudentAgent", "supabase.local.properties");
                if (Files.exists(defaultFile)) {
                    file = defaultFile.toString();
                }
            }
            if (file != null) {
                try (Reader reader = Files.newBufferedReader(Path.of(file))) {
                    local.load(reader);
                }
            }
            String url = setting(local, "SUPABASE_URL");
            String key = setting(local, "SUPABASE_PUBLISHABLE_KEY");
            String email = setting(local, "SUPABASE_KIOSK_EMAIL");
            String password = setting(local, "SUPABASE_KIOSK_PASSWORD");
            URI origin = URI.create(url);
            if (!"https".equalsIgnoreCase(origin.getScheme()) || origin.getHost() == null
                    || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                    || origin.getRawFragment() != null
                    || !(origin.getPath().isEmpty() || "/".equals(origin.getPath()))
                    || !key.matches("sb_publishable_[A-Za-z0-9_-]+") || email.isBlank() != password.isBlank()) {
                throw new IllegalArgumentException();
            }
            String localAppData = System.getenv("LOCALAPPDATA");
            Path base = asService ? KioskFolder.privateFolder()
                    : localAppData == null ? Path.of(System.getProperty("user.home"), ".kiosk")
                    : Path.of(localAppData, "LabControlStudentAgent");
            UUID scope = UUID.nameUUIDFromBytes((origin.getHost() + "|" + (email.isBlank() ? "registered-pc" : email)).getBytes(StandardCharsets.UTF_8));
            return new Configuration(origin, key, email, password, base.resolve("pending").resolve(scope.toString()),
                    setting(local, "KIOSK_PC_NAME").strip(), PcRegistration.defaultFile());
        } catch (IOException | RuntimeException e) {
            System.err.println("Supabase logging disabled. Check the kiosk configuration.");
            return null;
        }
    }

    private static String setting(Properties local, String name) {
        return System.getenv().getOrDefault(name, local.getProperty(name, ""));
    }

    public void addUsageLog(String classCode, String appName, String processName, String studentName) {
        addUsageLog(classCode, appName, processName, studentName, null);
    }

    public void addUsageLog(String classCode, String appName, String processName, String studentName,
                            String studentId) {
        addClassUsage(classCode, appName, processName, studentName, studentId, null);
    }

    public void addClassUsage(String classCode, String appName, String processName, String studentName,
                              String studentId, String sessionId) {
        addClassUsage(classCode, appName, processName, studentName, studentId, sessionId,
                System.currentTimeMillis(), null);
    }

    public void addClassUsage(String classCode, String appName, String processName, String studentName,
                              String studentId, String sessionId, long startedAt, Long durationSeconds) {
        Map<String, String> fields = new HashMap<>(Map.of(
                "class_code", classCode, "app_name", appName, "process_name", processName,
                "student_log", "Opened " + appName, "student_name", studentName));
        if (studentId != null) {
            fields.put("student_id", studentId);
        }
        if (sessionId != null) fields.put("student_session_id", sessionId);
        if (durationSeconds != null) fields.put("usage_duration_seconds", durationSeconds.toString());
        enqueue("usage", fields, startedAt);
    }

    public void addUsageLog(String classCode, String processName, String studentName) {
        addUsageLog(classCode, processName, processName, studentName);
    }

    public void logActivity(String pcName, String appName, String processName, String action) {
        StudentSession current = studentSession;
        logClassActivity(pcName, appName, processName, action,
                current == null ? null : current.classCode(), current == null ? null : current.studentId(), null);
    }

    public void logClassActivity(String pcName, String appName, String processName, String action,
                                 String classCode, String studentId, String sessionId) {
        Map<String, String> fields = new HashMap<>(Map.of(
                "pc_name", pcName, "app_name", appName, "process_name", processName, "action", action));
        if (classCode != null) fields.put("class_code", classCode);
        if (studentId != null) fields.put("student_id", studentId);
        if (sessionId != null) fields.put("student_session_id", sessionId);
        enqueue("activity", fields);
    }

    /** Saves an opened page as usage and a blocked page as activity. The address and the title can be missing. */
    public void logClassVisit(String pcName, String domain, String action, String address, String title, long visitedAt,
                              String classCode, String studentId, String studentName, String sessionId) {
        Map<String, String> page = new HashMap<>(Map.of("class_code", classCode, "app_name", domain,
                "process_name", "web:" + domain, "student_id", studentId, "student_session_id", sessionId));
        if (address != null) page.put("page_url", address);
        if (title != null) page.put("page_title", title);
        if (!action.equals("OPENED")) {
            Map<String, String> activity = new HashMap<>(page);
            activity.putAll(Map.of("pc_name", pcName, "action", action));
            enqueue("activity", activity, visitedAt);
            return;
        }
        Map<String, String> usage = new HashMap<>(page);
        usage.putAll(Map.of("student_log", "Opened " + domain, "student_name", studentName));
        enqueue("usage", usage, visitedAt);
    }

    public void beginStudentSession(String classCode, String studentId) {
        studentSession = new StudentSession(classCode, studentId);
    }

    public void endStudentSession() {
        studentSession = null;
    }

    private void enqueue(String kind, Map<String, String> fields) {
        enqueue(kind, fields, System.currentTimeMillis());
    }

    private void enqueue(String kind, Map<String, String> fields, long timestamp) {
        if (configuration == null) {
            return;
        }
        Map<String, Object> event = new HashMap<>(fields);
        event.put("id", UUID.randomUUID().toString());
        event.put("timestamp", onServerTime(timestamp));
        Event entry = new Event(kind, event);
        if (configuration.spool() != null) {
            savePending(entry);
        } else if (!pending.offer(entry)) {
            System.err.println("Supabase log queue full. Event dropped.");
        }
    }

    /** The server refuses records from outside the class. So a wrong clock of the PC is corrected with the server's time. */
    private long onServerTime(long timestamp) {
        ServerTime known = serverTime;
        if (known == null) return timestamp;
        long wrongBy = System.currentTimeMillis() - known.millis()
                - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - known.nanos());
        return Math.abs(wrongBy) < 3000 ? timestamp : timestamp - wrongBy;
    }

    private synchronized void savePending(Event event) {
        Path folder = configuration.spool();
        try {
            Files.createDirectories(folder);
            try (var files = Files.list(folder)) {
                if (files.limit(4096).count() == 4096) {
                    System.err.println("Kiosk offline queue is full.");
                    return;
                }
            }
            String name = event.fields().get("timestamp") + "-" + event.fields().get("id");
            Path temp = Files.createTempFile(folder, name, ".tmp");
            try {
                ByteBuffer data = ByteBuffer.wrap(JSON.writeValueAsBytes(event));
                try (var file = FileChannel.open(temp, java.nio.file.StandardOpenOption.WRITE)) {
                    while (data.hasRemaining()) file.write(data);
                    file.force(true);
                }
                Files.move(temp, folder.resolve(name + ".json"), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | UncheckedIOException e) {
            System.err.println("Could not save an event to the kiosk offline queue.");
        }
    }

    /** Sends the waiting records without waiting for the next round, for example at the end of a class. */
    public void sendNow() {
        sendNow.release();
    }

    /** Returns true if more records can be waiting. */
    private boolean drainSpool() throws InterruptedException {
        Path folder = configuration.spool();
        if (!Files.isDirectory(folder)) return false;
        try {
            List<Path> paths;
            try (var files = Files.list(folder)) {
                paths = files.filter(path -> path.toString().endsWith(".json")).sorted().limit(MAX_BATCH).toList();
            }
            List<Event> events = new ArrayList<>();
            List<Path> valid = new ArrayList<>();
            for (Path path : paths) {
                try {
                    events.add(JSON.readValue(path.toFile(), Event.class));
                    valid.add(path);
                } catch (java.nio.file.NoSuchFileException | java.io.FileNotFoundException ignored) {
                    // Another running kiosk process acknowledged it.
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    Files.move(path, path.resolveSibling(path.getFileName() + ".rejected"), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (events.isEmpty()) return !paths.isEmpty();
            Delivery delivery = write(events);
            if (delivery == Delivery.ACCEPTED) {
                for (Path path : valid) Files.deleteIfExists(path);
                return paths.size() == MAX_BATCH;
            } else if (delivery == Delivery.REJECTED) {
                for (int i = 0; i < events.size(); i++) {
                    Path path = valid.get(i);
                    switch (write(List.of(events.get(i)))) {
                        case ACCEPTED -> Files.deleteIfExists(path);
                        case REJECTED -> {
                            if (Files.exists(path)) Files.move(path, path.resolveSibling(path.getFileName() + ".rejected"),
                                    StandardCopyOption.REPLACE_EXISTING);
                        }
                        case RETRY -> { return false; }
                    }
                }
                return paths.size() == MAX_BATCH;
            }
        } catch (IOException | UncheckedIOException e) {
            System.err.println("Could not read or acknowledge kiosk offline activity.");
        }
        return false;
    }

    private void writePending() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (configuration.spool() != null) {
                    if (drainSpool()) continue;
                    if (sendNow.tryAcquire(SEND_SECONDS, TimeUnit.SECONDS)) sendNow.drainPermits();
                    continue;
                }
                List<Event> batch = new ArrayList<>(32);
                batch.add(pending.take());
                Thread.sleep(100);
                pending.drainTo(batch, 31);
                if (write(batch) == Delivery.REJECTED && batch.size() > 1) {
                    for (Event event : batch) write(List.of(event));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private enum Delivery { ACCEPTED, REJECTED, RETRY }

    private Delivery write(List<Event> batch) {
        if (needsPcNumber()) return Delivery.RETRY;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                authenticate();
                HttpResponse<String> response = post("/rest/v1/rpc/record_kiosk_events",
                        Map.of("p_events", batch), token, true);
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return Delivery.ACCEPTED;
                }
                // Without a login the server answers 401 instead of 403 when it refuses an event.
                if (status == 401 && !configuration.hasLogin() && response.body().contains("\"42501\"")) {
                    System.err.println("The server refused an event of this PC.");
                    return Delivery.REJECTED;
                }
                if (status == 401) {
                    token = null;
                }
                if (attempt == MAX_ATTEMPTS || (status != 401 && !isTemporary(status))) {
                    System.err.println("Supabase log write failed (HTTP " + status + ").");
                    return status == 400 || status == 403 || status == 422 ? Delivery.REJECTED : Delivery.RETRY;
                }
            } catch (AuthenticationException e) {
                if (attempt == MAX_ATTEMPTS || !isTemporary(e.status)) {
                    System.err.println("Supabase kiosk sign-in failed (HTTP " + e.status + ").");
                    return Delivery.RETRY;
                }
            } catch (IOException e) {
                if (attempt == MAX_ATTEMPTS) {
                    System.err.println("Supabase request failed. Retry pending.");
                    return Delivery.RETRY;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Delivery.RETRY;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Delivery.RETRY;
            }
        }
        return Delivery.RETRY;
    }

    private static boolean isTemporary(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    private synchronized void authenticate() throws IOException, InterruptedException {
        if (!configuration.hasLogin() || token != null && System.currentTimeMillis() < tokenExpiresAt) {
            return;
        }
        HttpResponse<String> response = post("/auth/v1/token?grant_type=password",
                Map.of("email", configuration.email(), "password", configuration.password()), null, false);
        if (response.statusCode() != 200) {
            throw new AuthenticationException(response.statusCode());
        }
        JsonNode body = JSON.readTree(response.body());
        if (body == null) {
            throw new IOException("Empty sign-in response");
        }
        String accessToken = body.path("access_token").asText();
        long seconds = body.path("expires_in").asLong();
        if (!accessToken.matches("[A-Za-z0-9_.-]+") || seconds <= 0) {
            throw new IOException("Invalid sign-in response");
        }
        token = accessToken;
        tokenExpiresAt = System.currentTimeMillis() + Math.max(0, seconds - 30) * 1000;
    }

    public JsonNode control(String operation, Map<String, ?> values) throws IOException, InterruptedException {
        if (configuration == null) throw new IOException("Supabase kiosk configuration is unavailable.");
        for (int attempt = 0; attempt < 2; attempt++) {
            authenticate();
            String accessToken = token;
            HttpResponse<String> response = post("/rest/v1/rpc/" + operation, values, accessToken, true);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                lastSignal = System.nanoTime();
                return response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body());
            }
            if (response.statusCode() != 401 || attempt == 1) {
                throw new IOException("Class service returned HTTP " + response.statusCode());
            }
            token = null;
        }
        throw new IOException("Class service rejected kiosk authentication.");
    }

    private HttpResponse<String> post(String path, Map<String, ?> body, String accessToken, boolean asPc)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(configuration.origin().resolve(path))
                .timeout(TIMEOUT)
                .header("apikey", configuration.key())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (accessToken != null) {
            request.header("Authorization", "Bearer " + accessToken);
            request.header("Prefer", "return=minimal");
        }
        PcRegistration registered = pc;
        if (asPc && registered != null) request.header("x-kiosk-key", registered.key());
        HttpResponse<String> response = send(request.build());
        response.headers().firstValue("date").ifPresent(date -> {
            try {
                serverTime = new ServerTime(ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli(), System.nanoTime());
            } catch (DateTimeException ignored) {
                // The time of an earlier answer stays.
            }
        });
        return response;
    }

    /** The time limit of a request covers only the headers of the answer. If the line drops after them, this one ends it. */
    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<String>> answer = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return answer.get(TIMEOUT.toSeconds() * 2, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            // With a clock that is wrong by months no secure connection is possible.
            throw new IOException(e.getCause() instanceof SSLException
                    ? "No secure connection to the server. Check the date and time of this PC."
                    : "No connection to the server. Check the internet and try again.", e);
        } finally {
            answer.cancel(true);
        }
    }

    private static final class AuthenticationException extends IOException {
        private final int status;

        private AuthenticationException(int status) {
            this.status = status;
        }
    }
}
