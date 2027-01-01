/*
 * Runs extension/seatmap-pro.js in the script engine of alf.io against a stub of the Seatmap Pro Booking API.
 * SPDX-License-Identifier: Apache-2.0
 */
package alfio.extension;

import alfio.model.extension.SeatsLockResult;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

class SeatmapProExtensionTest {

    private static final String EXECUTE = "\n;GSON.fromJson(JSON.stringify(executeScript(extensionEvent)), returnClass);";
    private static final String SESSION = "/api/public/v2.0/session/";
    private static final String PRIVATE = "/api/private/v2.0/";
    private static final String REVERT = "POST " + PRIVATE + "booking/revertsale?eventId=ev-1";
    private static final String CART = """
        {"sessionId":"s-1","state":"PENDING_PAYMENT","cart":{"seats":[{"id":1001,"priceId":101},{"id":2002,"priceId":102}],"groupOfSeats":[]}}""";

    private record Reply(int code, String body) {
    }

    private final Map<String, Deque<Reply>> replies = new HashMap<>();
    private final List<String> requests = new ArrayList<>();
    private final List<String> log = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private final Map<String, String> settings = new HashMap<>();
    private volatile long checkoutDelay;
    private HttpServer server;
    private String script;
    private ScriptingExecutionService engine;

    @BeforeEach
    void setUp() throws IOException {
        script = Files.readString(Path.of(System.getenv("SEATMAP_PRO_EXTENSION")));
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            var call = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var token = exchange.getRequestHeaders().getFirst("X-API-Key");
            requests.add(call + (body.isEmpty() ? "" : " " + body) + (token == null ? "" : " [token]"));
            if (call.endsWith("/checkout")) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(checkoutDelay));
            }
            var queue = replies.get(call);
            var reply = queue == null ? new Reply(404, "{}") : queue.size() > 1 ? queue.poll() : queue.peek();
            if (reply.code() == 0) {
                exchange.close();
                return;
            }
            var bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.code(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        settings.putAll(Map.of("organizationToken", "ORG:1:secret", "publicKey", "pk", "eventId", "ev-1",
            "categories", "101:12, 102:13", "apiUrl", "http://localhost:" + server.getAddress().getPort() + "/"));
        engine = new ScriptingExecutionService(HttpClient.newHttpClient(), null, () -> Runnable::run);
        on("POST " + SESSION, 200, "{\"sessionId\":\"s-1\"}");
        on("POST " + SESSION + "s-1/checkout", 200, CART);
        on("POST " + PRIVATE + "session/s-1/confirm", 200, "{}");
        on("POST " + PRIVATE + "session/s-1/release", 409, "{\"errorCode\":\"SESSION_NOT_CONFIRMED\"}");
        on("POST " + PRIVATE + "session/s-1/cancel", 200, "{}");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        warnings.forEach(System.err::println);
    }

    private void on(String call, int code, String body) {
        replies.put(call, new ArrayDeque<>(List.of(new Reply(code, body))));
    }

    private <T> T run(String event, Map<String, Object> payload, Class<T> type) {
        var params = new HashMap<>(payload);
        params.put("extensionEvent", event);
        params.put("extensionParameters", settings);
        return engine.executeScript("seatmap-pro", script + EXECUTE, params, type, new ExtensionLogger() {
            @Override
            public void logWarning(String msg) {
                warnings.add(msg);
            }

            @Override
            public void logError(String msg) {
                log.add(msg);
            }
        });
    }

    private SeatsLockResult lock(Map<String, Integer> categoryBySeat) {
        var seats = categoryBySeat.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(e -> Map.<String, Object>of("ticketId", 1, "ticketCategoryId", e.getValue(), "seatId", e.getKey())).toList();
        return run("RESERVATION_SEATS_LOCK", Map.of("reservationId", "r-1", "expiration", "2027-01-01T00:00:00Z", "seats", seats), SeatsLockResult.class);
    }

    private void refuseRevert(String... sessions) {
        on(REVERT, 409, "{\"errorCode\":\"SESSION_SOLD\",\"conflicts\":{\"seats\":[],\"groupOfSeats\":[]},\"sessions\":[\""
            + String.join("\",\"", sessions) + "\"]}");
    }

    private void cancelTickets(String... seatIds) {
        run("TICKET_CANCELLED", Map.of("seatIds", List.of(seatIds), "ticketUUIDs", List.of("t")), Boolean.class);
    }

    @Test
    void alfioAcceptsTheScript() {
        new ScriptValidation(script).validate();
        var metadata = engine.executeScript("seatmap-pro", script + "\n;GSON.fromJson(JSON.stringify(getScriptMetadata()), returnClass);",
            Map.of(), ExtensionMetadata.class, new ExtensionLogger() { });
        assertFalse(metadata.isAsync());
        assertEquals(5, metadata.getEvents().size());
        assertEquals(5, metadata.getParameters().getFields().size());
    }

    @Test
    void freeSeatsAreSoldWithTheReservationId() {
        assertTrue(lock(Map.of("1001", 12, "2002", 13)).isLocked());
        assertEquals(List.of(
            "POST " + SESSION + " {\"eventId\":\"ev-1\",\"publicKey\":\"pk\"}",
            "POST " + SESSION + "s-1/checkout {\"seats\":[1001,2002]}",
            "POST " + PRIVATE + "session/s-1/confirm {\"reference\":\"r-1\"} [token]"), requests);
        assertTrue(log.isEmpty());
    }

    @Test
    void takenSeatIsReported() {
        on("POST " + SESSION + "s-1/checkout", 409, "{\"errorCode\":\"SEAT_CONFLICT\",\"conflicts\":{\"seats\":[2002],\"groupOfSeats\":[]}}");
        var result = lock(Map.of("1001", 12, "2002", 13));
        assertFalse(result.isLocked());
        assertEquals(List.of("2002"), result.getUnavailableSeats());
        assertTrue(requests.getLast().contains("s-1/cancel"));
    }

    @Test
    void cheapCategoryForAnExpensiveSeatIsRefused() {
        assertFalse(lock(Map.of("1001", 12, "2002", 12)).isLocked());
        assertTrue(requests.stream().noneMatch(r -> r.contains("/confirm")));
        assertTrue(requests.getLast().contains("s-1/cancel"));
        assertTrue(log.getFirst().contains("seat 2002 has price 102"));
    }

    @Test
    void slowAnswerIsNotConfirmed() {
        checkoutDelay = 8500;
        assertFalse(lock(Map.of("1001", 12, "2002", 13)).isLocked());
        assertTrue(requests.stream().noneMatch(r -> r.contains("/confirm")));
        assertTrue(requests.getLast().contains("s-1/cancel"));
        assertTrue(log.getFirst().contains("too slowly"));
    }

    @Test
    void lostConfirmationReleasesTheSeats() {
        on("POST " + PRIVATE + "session/s-1/confirm", 0, "");
        on("POST " + PRIVATE + "session/s-1/release", 200, "{}");
        assertFalse(lock(Map.of("1001", 12, "2002", 13)).isLocked());
        assertTrue(requests.getLast().contains("s-1/release"));
    }

    @Test
    void foreignSeatIdIsRefusedWithoutARequest() {
        assertEquals(List.of("A-1"), lock(Map.of("A-1", 12)).getUnavailableSeats());
        assertTrue(requests.isEmpty());
    }

    @Test
    void endedReservationReleasesItsSession() {
        var search = "GET " + PRIVATE + "session/?state=CONFIRMED&eventId=ev-1&reference=";
        on(search + "r-1", 200, "[{\"id\":\"s-1\"}]");
        on(search + "r-2", 200, "[]");
        on("POST " + PRIVATE + "session/s-1/release", 200, "{}");
        for (var event : List.of("RESERVATION_EXPIRED", "RESERVATION_CANCELLED", "RESERVATION_CREDIT_NOTE_ISSUED")) {
            requests.clear();
            run(event, Map.of("reservationIds", List.of("r-1", "r-2")), Boolean.class);
            assertEquals(List.of(search + "r-1 [token]", "POST " + PRIVATE + "session/s-1/release [token]", search + "r-2 [token]"), requests);
        }
        assertTrue(log.isEmpty());
    }

    @Test
    void failedReleaseIsRepeatedAndThenLogged() {
        on("GET " + PRIVATE + "session/?state=CONFIRMED&eventId=ev-1&reference=r-1", 500, "{}");
        run("RESERVATION_EXPIRED", Map.of("reservationIds", Set.of("r-1")), Boolean.class);
        assertEquals(2, requests.size());
        assertTrue(log.getFirst().contains("reservation r-1 by hand"));
    }

    @Test
    void cancelledTicketReleasesItsSeatBefore1770() {
        on(REVERT, 200, "true");
        cancelTickets("2002");
        assertEquals(List.of(REVERT + " {\"sessionId\":\"alfio-ticket-cancelled\",\"seats\":[{\"id\":2002}]} [token]"), requests);
    }

    @Test
    void seatOfASessionReturnsThroughItsSession() {
        refuseRevert("s-7");
        on("POST " + PRIVATE + "session/s-7/release-items", 200, "{}");
        cancelTickets("2002");
        assertEquals(List.of(REVERT + " {\"sessionId\":\"alfio-ticket-cancelled\",\"seats\":[{\"id\":2002}]} [token]",
            "POST " + PRIVATE + "session/s-7/release-items {\"seats\":[2002]} [token]"), requests);
        assertTrue(log.isEmpty());
    }

    @Test
    void seatsOfTwoSessionsReturnThroughBoth() {
        refuseRevert("s-7", "s-8");
        on("POST " + PRIVATE + "session/s-7/release-items", 200, "{}");
        on("POST " + PRIVATE + "session/s-8/release-items", 200, "{}");
        cancelTickets("1001", "2002");
        assertEquals(List.of("POST " + PRIVATE + "session/s-7/release-items {\"seats\":[1001,2002]} [token]",
            "POST " + PRIVATE + "session/s-8/release-items {\"seats\":[1001,2002]} [token]"), requests.subList(1, 3));
        assertTrue(log.isEmpty());
    }

    @Test
    void lostAnswerIsAskedAgainFromTheSameSession() {
        refuseRevert("s-7");
        var release = "POST " + PRIVATE + "session/s-7/release-items";
        replies.put(release, new ArrayDeque<>(List.of(new Reply(0, ""), new Reply(200, "{}"))));
        cancelTickets("2002");
        assertEquals(List.of(REVERT, release, release), requests.stream().map(r -> r.substring(0, r.indexOf(" {"))).toList());
        assertTrue(log.isEmpty());
    }

    @Test
    void seatThatDoesNotReturnIsLogged() {
        refuseRevert("s-7");
        on("POST " + PRIVATE + "session/s-7/release-items", 500, "{}");
        cancelTickets("2002");
        assertEquals(3, requests.size());
        assertTrue(log.getFirst().contains("release these seats by hand: [2002]"));
    }

    @Test
    void otherRefusalIsRepeatedAndThenLogged() {
        on(REVERT, 409, "{\"errorCode\":\"SESSION_HELD\",\"sessions\":[\"s-7\"]}");
        cancelTickets("2002");
        assertEquals(2, requests.size());
        assertTrue(requests.stream().allMatch(r -> r.startsWith(REVERT)));
        assertTrue(log.getFirst().contains("release these seats by hand: [2002]"));
    }

    @Test
    void eventWithoutSeatmapIsLeftAlone() {
        settings.remove("eventId");
        run("RESERVATION_EXPIRED", Map.of("reservationIds", List.of("r-1")), Boolean.class);
        run("TICKET_CANCELLED", Map.of("seatIds", List.of(), "ticketUUIDs", List.of("t")), Boolean.class);
        assertTrue(requests.isEmpty());
        assertThrows(RuntimeException.class, () -> lock(Map.of("1001", 12)));
    }
}
