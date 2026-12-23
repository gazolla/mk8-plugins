///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/mcp/McpBridge.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * McpEnvTests — a variable an MCP server asks for ("envFrom") and the plugin did not receive is
 * told by name, with the step that gives it, and the triage's runbook sends that step to the owner.
 * Runs inside an MK8 staging app (scripts/Test.java).
 */
public class McpEnvTests {

    static int failed = 0;

    public static void main(String[] args) throws Exception {
        Map<String, String> env = new HashMap<>(Map.of("SET_IN_ENTRY", "x"));
        List<String> missing = McpBridge.copyVariables(json("[\"HAS\", \"SET_IN_ENTRY\", \"LOST_ONE\", \"\", \"LOST_TWO\"]"),
                Map.of("HAS", "secret-value", "OTHER", "never"), env);
        check("only the ones that did not arrive are missing", missing.equals(List.of("LOST_ONE", "LOST_TWO")), missing);
        check("the server gets what arrived and nothing it did not ask for", env.equals(Map.of("SET_IN_ENTRY", "x", "HAS", "secret-value")), env.keySet());

        // A real start: the command does not exist, so it fails, but the missing variable is told first.
        McpBridge.maxRestarts = 0;
        var s = new McpBridge.Server("notes", json("{\"command\":\"mk8-no-such-program\",\"envFrom\":[\"MCP_TEST_LOST_A\",\"MCP_TEST_LOST_B\"]}"));
        McpBridge.servers.put("notes", s);
        String first = errors(() -> McpBridge.startServer(s)).lines().filter(l -> l.contains("did not receive")).findFirst().orElse("");
        check("the log names the server, the variables and the step", first.contains("notes") && first.contains("MCP_TEST_LOST_A, MCP_TEST_LOST_B")
                && first.endsWith("MK8_ENV_GRANT=mcp:MCP_TEST_LOST_A,mcp:MCP_TEST_LOST_B"), first);
        check("system.mcp.status shows them", McpBridge.status().getFirst().get("missingVariables").equals(List.of("MCP_TEST_LOST_A", "MCP_TEST_LOST_B")), McpBridge.status());
        s.restarts = 1;
        check("told once, not at every restart", !errors(() -> McpBridge.startServer(s)).contains("did not receive"), "told again");
        var fine = new McpBridge.Server("fine", json("{\"command\":\"mk8-no-such-program\"}"));
        check("a server that asks for nothing says nothing", !errors(() -> McpBridge.startServer(fine)).contains("did not receive"), "told");

        JsonNode rule = null;                                                // the first rule that fits decides
        for (JsonNode r : json(Files.readString(Path.of("system/triage/runbook.json"))).path("rules"))
            if (rule == null && Pattern.compile(r.path("match").asText(), Pattern.CASE_INSENSITIVE).matcher(first).find()) rule = r;
        check("the triage sends it to the owner, not to an agent", rule != null && rule.path("id").asText().equals("env-not-given")
                && rule.path("action").asText().equals("owner"), rule);

        System.out.println(failed == 0 ? "[MCP-ENV] all passed" : "[MCP-ENV] " + failed + " failed");
        System.exit(failed > 0 ? 1 : 0);
    }

    static JsonNode json(String s) throws Exception { return KernelEvent.MAPPER.readTree(s); }

    static String errors(Runnable body) {
        PrintStream before = System.err;
        var out = new ByteArrayOutputStream();
        System.setErr(new PrintStream(out, true, StandardCharsets.UTF_8));
        try { body.run(); } finally { System.setErr(before); }
        return out.toString(StandardCharsets.UTF_8);
    }

    static void check(String what, boolean ok, Object got) {
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + what + (ok ? "" : ": " + got));
        if (!ok) failed++;
    }
}
