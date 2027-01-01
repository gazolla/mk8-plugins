///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../tools/tool-home-assistant/HomeAssistantTool.java

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * HomeAssistantToolTests — unit & local HTTP mock tests for tools/tool-home-assistant@1.0.0.
 */
public class HomeAssistantToolTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object detail) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + detail); }
    }

    static boolean refused(ThrowingRunnable r) {
        try { r.run(); return false; } catch (Exception e) { return true; }
    }

    interface ThrowingRunnable { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        // Fail-safe when unconfigured
        HomeAssistantTool.baseUrl = "";
        HomeAssistantTool.tokenSupplier = () -> "";
        check("ha: missing HA_BASE_URL refused", refused(() -> call("capability.tool.ha.states", "{}")), "refused");
        HomeAssistantTool.baseUrl = "ftp://bad-host";
        check("ha: non-http HA_BASE_URL refused", refused(() -> call("capability.tool.ha.states", "{}")), "refused");

        // Start disposable local mock Home Assistant server
        List<String> called = new ArrayList<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/api/states", ex -> {
            if (!"Bearer test-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(401, -1); ex.close(); return;
            }
            byte[] body = """
                [
                  {"entity_id":"light.sala","state":"on","attributes":{"friendly_name":"Luz da Sala"},"last_changed":"2027-01-01T10:00:00Z"},
                  {"entity_id":"sensor.temp_sala","state":"23.5","attributes":{"friendly_name":"Temperatura Sala","unit_of_measurement":"°C"},"last_changed":"2027-01-01T10:00:00Z"},
                  {"entity_id":"lock.porta_frente","state":"locked","attributes":{"friendly_name":"Porta da Frente"},"last_changed":"2027-01-01T10:00:00Z"}
                ]""".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        srv.createContext("/api/services/", ex -> {
            if (!"Bearer test-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(401, -1); ex.close(); return;
            }
            called.add(ex.getRequestURI().getPath() + ":" + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "[{\"entity_id\":\"light.sala\",\"state\":\"off\"}]".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        srv.start();
        try {
            HomeAssistantTool.baseUrl = "http://127.0.0.1:" + srv.getAddress().getPort();
            check("ha: missing token refused", refused(() -> call("capability.tool.ha.states", "{}")), "refused");

            HomeAssistantTool.tokenSupplier = () -> "test-token";

            JsonNode all = call("capability.tool.ha.states", "{}");
            check("ha: states returns all entities", all.path("count").asInt() == 3, all);

            JsonNode filtered = call("capability.tool.ha.states", "{\"domain\":\"sensor\",\"query\":\"temp\"}");
            check("ha: states filters by domain and query",
                    filtered.path("count").asInt() == 1 && "23.5".equals(filtered.path("entities").get(0).path("state").asText()), filtered);

            // Safe service call
            JsonNode safe = call("capability.tool.ha.call", "{\"domain\":\"light\",\"service\":\"turn_off\",\"entityId\":\"light.sala\"}");
            check("ha: safe call succeeds", safe.path("ok").asBoolean() && safe.path("changedStates").asInt() == 1, safe);

            // Critical domain refused in tool.ha.call
            check("ha: lock refused in tool.ha.call",
                    refused(() -> call("capability.tool.ha.call", "{\"domain\":\"lock\",\"service\":\"unlock\",\"entityId\":\"lock.porta_frente\"}")), "refused");

            // Critical service call succeeds on lock
            JsonNode crit = call("capability.tool.ha.critical", "{\"domain\":\"lock\",\"service\":\"lock\",\"entityId\":\"lock.porta_frente\"}");
            check("ha: critical call succeeds on lock", crit.path("ok").asBoolean(), crit);

            // Domain mismatch on critical refused
            check("ha: critical domain/entity mismatch refused",
                    refused(() -> call("capability.tool.ha.critical", "{\"domain\":\"lock\",\"service\":\"lock\",\"entityId\":\"light.sala\"}")), "refused");

            // Path injection refused
            check("ha: path traversal in domain refused",
                    refused(() -> call("capability.tool.ha.call", "{\"domain\":\"../admin\",\"service\":\"turn_off\"}")), "refused");
        } finally {
            srv.stop(0);
        }

        System.out.println("\n[HOME-ASSISTANT] " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static JsonNode call(String cap, String inputJson) throws Exception {
        return KernelEvent.MAPPER.valueToTree(HomeAssistantTool.dispatch(cap, KernelEvent.MAPPER.readTree(inputJson)));
    }
}
