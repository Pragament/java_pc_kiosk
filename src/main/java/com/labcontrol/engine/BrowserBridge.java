package com.labcontrol.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

final class BrowserBridge implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    // Room for an address and a title at their longest.
    static final int MAX_BODY = 16384;
    static final int PORT = 48731;
    private final HttpServer server;
    private final ExecutorService workers = Executors.newFixedThreadPool(8, task -> {
        Thread thread = new Thread(task, "BrowserBridge");
        thread.setDaemon(true);
        return thread;
    });

    /** Answers a request of the program in the student's session. The number is the port of the caller. */
    interface Request { Object answer(JsonNode input, int caller); }

    static {
        // A program that opens connections and says nothing must not keep the extension out.
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) System.setProperty("sun.net.httpserver.maxReqTime", "10");
    }

    BrowserBridge(String token, Supplier<?> policy, Consumer<JsonNode> event) throws IOException {
        this(token, policy, event, port -> true, Map.of());
    }

    BrowserBridge(String token, Supplier<?> policy, Consumer<JsonNode> event, IntPredicate atScreen,
                  Map<String, Request> requests) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 8);
        server.setExecutor(workers);
        server.createContext("/kiosk/", exchange -> {
            try (exchange) {
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                if (auth == null || !MessageDigest.isEqual(auth.getBytes(StandardCharsets.UTF_8),
                        ("Bearer " + token).getBytes(StandardCharsets.UTF_8))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                int caller = exchange.getRemoteAddress().getPort();
                // After "Switch user" the browser of the first account goes on in the background.
                boolean here = atScreen.test(caller);
                Request request = requests.get(path);
                if (path.equals("/kiosk/policy") && exchange.getRequestMethod().equals("GET")) {
                    answer(exchange, here ? policy.get() : Map.of("leaseMs", 0));
                } else if ((path.equals("/kiosk/event") || request != null) && exchange.getRequestMethod().equals("POST")) {
                    byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
                    if (body.length > MAX_BODY) {
                        exchange.sendResponseHeaders(413, -1);
                        return;
                    }
                    JsonNode input;
                    try { input = JSON.readTree(body); }
                    catch (IOException e) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    boolean usable = here && input != null && input.isObject();
                    if (request != null) {
                        answer(exchange, usable ? request.answer(input, caller) : Map.of());
                        return;
                    }
                    if (usable) event.accept(input);
                    exchange.sendResponseHeaders(204, -1);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        server.start();
    }

    private static void answer(HttpExchange exchange, Object value) throws IOException {
        byte[] body = JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
