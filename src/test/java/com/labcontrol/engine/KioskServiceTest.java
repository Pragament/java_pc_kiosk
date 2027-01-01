package com.labcontrol.engine;

import com.fasterxml.jackson.databind.JsonNode;
import junit.framework.TestCase;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class KioskServiceTest extends TestCase {
    private static final String TOKEN = "a".repeat(40);

    public void testReadsWhoIsAtTheScreen() {
        assertEquals(List.of(new Screens.Person("c2 1001", 1001, "student")), Screens.atScreen("c2 1001 student\n"));
        assertEquals(List.of(), Screens.atScreen(""));
        assertEquals(List.of(), Screens.atScreen("c2 student"));
        // The same account, signed in again, is somebody new.
        assertFalse(Screens.atScreen("c2 1001 student").equals(Screens.atScreen("c3 1001 student")));
    }

    public void testFindsTheAccountBehindAConnection() {
        String line = "   3: 0100007F:D431 0100007F:BE5B 01 00000000:00000000 00:00000000 00000000  1001        0 41 1 0";
        assertEquals(1001, Screens.account(line, 0xD431, 48731));
        assertEquals(0, Screens.account(line, 0xD432, 48731));
        assertEquals(0, Screens.account(line, 48731, 0xD431));
        assertEquals(0, Screens.account("  sl  local_address rem_address   st tx_queue", 1, 2));
        assertEquals(48731, WindowsSession.port(0x5BBE));
    }

    public void testWindowTalksToTheServiceAndOtherAccountsDoNot() throws Exception {
        AtomicBoolean here = new AtomicBoolean(true);
        List<JsonNode> events = new ArrayList<>(), signIns = new ArrayList<>();
        Map<String, Object> state = new HashMap<>(Map.of("silent", false, "needs_number", false, "pc", "2", "status", "No active class"));
        try (BrowserBridge bridge = new BrowserBridge(TOKEN, () -> Map.of("leaseMs", 5), events::add, port -> here.get(),
                Map.of("/kiosk/session", (input, caller) -> state,
                        "/kiosk/sign-in", (input, caller) -> {
                            signIns.add(input);
                            Map<String, Object> answer = new HashMap<>(state);
                            if (input.path("pin").asText().equals("111111")) answer.put("error", "Those details didn't work.");
                            else answer.put("classes", input.path("class").isNull() ? List.of(new ManagedClass.OpenClass("c1", "8 A")) : List.of());
                            return answer;
                        }))) {
            ServiceDoor door = new ServiceDoor(TOKEN);
            assertTrue(door.status().startsWith("The kiosk is starting"));
            assertTrue(door.report());
            assertEquals("2", door.pcName());
            assertEquals("No active class", door.status());
            assertNull(door.studentName());
            StudentDoor.Details right = new StudentDoor.Details(StudentDoor.Way.CLASS_PIN, "S-1", "9", "246810", "");
            assertEquals(List.of(new ManagedClass.OpenClass("c1", "8 A")), door.signIn(right, null));
            assertEquals(List.of(), door.signIn(right, "c1"));
            try {
                door.signIn(new StudentDoor.Details(StudentDoor.Way.CLASS_PIN, "S-1", "9", "111111", ""), null);
                fail();
            } catch (java.io.IOException e) {
                assertEquals("Those details didn't work.", e.getMessage());
            }
            assertFalse(right.toString().contains("246810"));
            assertFalse(new ServiceDoor("b".repeat(40)).report());

            here.set(false);
            int before = signIns.size();
            assertFalse(door.report());
            try { door.signIn(right, null); fail(); } catch (java.io.IOException expected) { }
            assertEquals(before, signIns.size());
            send("/kiosk/event", "{\"domain\":\"a.test\"}");
            assertEquals(0, events.size());
            assertEquals("{\"leaseMs\":0}", send("/kiosk/policy", null));
            here.set(true);
            send("/kiosk/event", "{\"domain\":\"a.test\"}");
            assertEquals(1, events.size());
            assertEquals("{\"leaseMs\":5}", send("/kiosk/policy", null));
        }
    }

    private static String send(String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + BrowserBridge.PORT + path))
                .header("Authorization", "Bearer " + TOKEN);
        if (body != null) request.POST(HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString()).body();
    }
}
