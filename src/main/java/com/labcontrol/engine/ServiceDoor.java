package com.labcontrol.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The way from the student's session to the kiosk that runs as a service. Nothing is decided on this side. */
public final class ServiceDoor implements StudentDoor {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String pairing;
    private final URI bridge;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(3)).build();
    private volatile JsonNode state = JSON.createObjectNode();
    private volatile long answered = System.nanoTime() - TimeUnit.HOURS.toNanos(1);

    public ServiceDoor(String pairing) { this(pairing, URI.create("http://127.0.0.1:" + BrowserBridge.PORT)); }

    ServiceDoor(String pairing, URI bridge) {
        this.pairing = pairing;
        this.bridge = bridge;
    }

    /** Tells the service which window is in front. Returns true if the service answered. */
    public boolean report() throws InterruptedException {
        Map<String, Object> report = new HashMap<>();
        String unavailable = AppControl.timeInFrontUnavailable();
        long process = 0;
        try {
            if (unavailable == null) {
                process = AppControl.isWindows() ? WindowsForeground.processId() : X11Foreground.processId();
            }
        } catch (RuntimeException | LinkageError e) {
            // At the next report it may work again.
        }
        report.put("front", process);
        report.put("unavailable", unavailable);
        try {
            call("/kiosk/session", report, 5);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public boolean isSilent() { return state.path("silent").asBoolean(); }

    private JsonNode call(String path, Map<String, ?> input, int seconds) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(bridge.resolve(path))
                .timeout(Duration.ofSeconds(seconds)).header("Authorization", "Bearer " + pairing)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(input))).build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode answer = response.statusCode() == 200 ? JSON.readTree(response.body()) : null;
        // An empty answer: another account is at the screen.
        if (answer == null || !answer.has("silent")) throw new IOException("The kiosk does not answer. Please wait a moment.");
        state = answer;
        answered = System.nanoTime();
        return answer;
    }

    private boolean isConnected() { return System.nanoTime() - answered < TimeUnit.SECONDS.toNanos(10); }

    /** The administrator does this at the setup. */
    @Override public boolean needsPcNumber() { return false; }

    @Override public String pcName() { return state.path("pc").asText(); }

    @Override
    public String registerPc(String number) throws IOException {
        throw new IOException("An administrator must run the setup.");
    }

    @Override public String studentName() { return isConnected() ? state.path("student").textValue() : null; }

    @Override
    public String status() {
        if (!isConnected()) return "The kiosk is starting. Please wait a moment.";
        return state.path("needs_number").asBoolean() ? "This PC has no number. An administrator must run the setup."
                : state.path("status").asText();
    }

    @Override
    public List<ManagedClass.OpenClass> signIn(Details details, String classCode) throws IOException, InterruptedException {
        Map<String, Object> input = new HashMap<>(Map.of("way", details.way().name(), "admission", details.admission(),
                "phone", details.phone(), "pin", details.classPin(), "password", details.password()));
        input.put("class", classCode);
        JsonNode answer = call("/kiosk/sign-in", input, 60);
        if (answer.hasNonNull("error")) throw new IOException(answer.path("error").asText());
        List<ManagedClass.OpenClass> open = new ArrayList<>();
        answer.path("classes").forEach(one -> open.add(
                new ManagedClass.OpenClass(one.path("code").asText(), one.path("name").asText())));
        return open;
    }
}
