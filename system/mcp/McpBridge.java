///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES McpClient.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * McpBridge — external MCP servers as capabilities on the bus.
 *
 * The owner lists servers in data/mcp.json (MK8_MCP_CONFIG), in the usual MCP client shape:
 *   {"mcpServers": {"files": {"command": "npx", "args": ["-y", "@modelcontextprotocol/server-filesystem", "C:/notes"],
 *                             "env": {...}, "envFrom": ["SOME_TOKEN"], "tools": ["read_file"], "tags": ["notes"]}}}
 * For each server the bridge starts it (stdio), lists its tools and registers every tool as
 * capability mcp.&lt;server&gt;.&lt;tool&gt; — type tool, with the tool's own description and input
 * schema, tags ["mcp", "mcp-&lt;server&gt;", ...] — then asks the kernel to refresh the catalog so
 * running agents see them. An invoke reaches the bridge as message.mcp and becomes tools/call.
 *
 * Isolation: a server is a child process with a minimal environment (see McpClient) — no kernel
 * socket, no vault, only the variables its entry names. Its capabilities are not on any
 * subject's budget allow-list, so an agent with a policy (the steward) needs the owner's
 * approval to use one. A server that exits is unregistered and restarted a few times.
 *
 * A variable an entry names in envFrom and this plugin did not receive is told to the owner, by
 * name, and shown in the status; the server starts anyway (it may do without).
 *
 *   system.mcp.status → each server: state, tools (capability names), last error, missing variables
 */
public class McpBridge {

    static final String SOURCE_ID = "mcp";

    /** One configured server and what it currently offers. */
    static final class Server {
        final String name;
        final JsonNode cfg;
        volatile McpClient client;
        volatile String state = "starting", error = "";
        volatile int restarts = 0;
        volatile List<String> missing = List.of();                          // envFrom names this plugin did not receive
        volatile boolean removed = false;                                   // dropped from the config: never restarted
        final Map<String, String> tools = new ConcurrentHashMap<>();       // capability → MCP tool name
        final Map<String, Map<String, Object>> contracts = new ConcurrentHashMap<>();
        Server(String name, JsonNode cfg) { this.name = name; this.cfg = cfg; }
    }

    static final Map<String, Server> servers = new ConcurrentHashMap<>();
    static final Map<String, Server> byCapability = new ConcurrentHashMap<>();
    static volatile OutputStream bus;
    static volatile long callTimeoutMs = 60_000, startTimeoutMs = 30_000;
    static volatile int maxRestarts = 3;
    static volatile boolean shuttingDown = false;

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        JsonNode cfg = KernelEvent.MAPPER.readTree(Path.of("plugin.json").toFile()).path("mcp");
        callTimeoutMs  = cfg.path("callTimeoutSeconds").asLong(60) * 1000;
        startTimeoutMs = cfg.path("startTimeoutSeconds").asLong(30) * 1000;
        maxRestarts    = cfg.path("maxRestarts").asInt(3);
        Path file = configFile(cfg);
        loadServers(file);
        Log.rawInfo("[MCP] Starting. " + servers.size() + " server(s) from " + file + ": " + servers.keySet());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            shuttingDown = true;
            servers.values().forEach(s -> { if (s.client != null) s.client.close(); });
        }));
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, McpBridge::handle, McpBridge::connected);
    }

    static Path configFile(JsonNode cfg) {
        String env = System.getenv("MK8_MCP_CONFIG");
        if (env != null && !env.isBlank()) return Path.of(env);
        return Workspace.PROJECT_ROOT.resolve(cfg.path("configFile").asText("data/mcp.json"));
    }

    /** Reads the servers; a missing file means none (the bridge then just answers status). */
    static void loadServers(Path file) throws Exception {
        servers.values().forEach(s -> s.removed = true);
        servers.clear();
        if (!Files.exists(file)) return;
        JsonNode root = KernelEvent.MAPPER.readTree(file.toFile());
        root.path("mcpServers").fields().forEachRemaining(e -> {
            String name = e.getKey();
            if (!name.matches("[a-z0-9_-]+")) {
                Log.rawError("[MCP] server name '" + name + "' skipped: use lowercase letters, digits, '-' or '_'");
                return;
            }
            if (e.getValue().path("disabled").asBoolean(false)) return;
            servers.put(name, new Server(name, e.getValue()));
        });
    }

    /** On every (re)connection: remember the stream, re-announce what is known, start what is not. */
    static void connected(OutputStream out) {
        bus = out;
        Log.configure(SOURCE_ID, out);              // a server failing at start is reported (system.error) at once
        boolean announced = false;
        for (Server s : servers.values()) {
            if (s.client == null && "starting".equals(s.state)) Thread.ofVirtual().start(() -> startServer(s));
            else if ("running".equals(s.state)) { register(s); announced = true; }
        }
        if (announced) refreshCatalog();
    }

    // ── Server lifecycle ──────────────────────────────────────────────────────

    static void startServer(Server s) {
        try {
            List<String> command = new ArrayList<>();
            command.add(s.cfg.path("command").asText());
            s.cfg.path("args").forEach(a -> command.add(a.asText()));
            Map<String, String> env = new HashMap<>();
            s.cfg.path("env").fields().forEachRemaining(v -> env.put(v.getKey(), v.getValue().asText()));
            s.missing = copyVariables(s.cfg.path("envFrom"), System.getenv(), env);
            if (!s.missing.isEmpty() && s.restarts == 0) Log.rawError(missingText(s));    // once, not at every restart
            Path cwd = s.cfg.hasNonNull("cwd") ? Path.of(s.cfg.get("cwd").asText()) : null;

            McpClient c = McpClient.start(s.name, command, env, cwd, startTimeoutMs);
            Set<String> allowed = new HashSet<>();
            s.cfg.path("tools").forEach(t -> allowed.add(t.asText()));
            s.tools.clear();
            s.contracts.clear();
            for (McpClient.Tool t : c.listTools(startTimeoutMs)) {
                if (!allowed.isEmpty() && !allowed.contains(t.name())) continue;
                String cap = capabilityName(s.name, t.name());
                if (cap == null) { Log.rawError("[MCP] " + s.name + ": tool '" + t.name() + "' skipped (name too long)"); continue; }
                s.tools.put(cap, t.name());
                s.contracts.put(cap, contract(s, cap, t));
            }
            s.client = c;
            s.error = "";
            register(s);
            refreshCatalog();
            s.state = "running";                                            // only once announced
            Log.rawInfo("[MCP] " + s.name + " running: " + s.tools.keySet());
            c.onExit().thenRun(() -> exited(s, c));
        } catch (Exception e) {
            s.state = "failed";
            s.error = String.valueOf(e.getMessage());
            Log.rawError("[MCP] " + s.name + " failed to start: " + e.getMessage());
            scheduleRestart(s);
        }
    }

    /** Copies the named variables to {@code env}; returns the ones neither there nor in {@code own}. */
    static List<String> copyVariables(JsonNode names, Map<String, String> own, Map<String, String> env) {
        List<String> missing = new ArrayList<>();
        for (JsonNode n : names) {
            String name = n.asText().strip(), value = own.get(name);
            if (value != null) env.put(name, value);
            else if (!name.isEmpty() && !env.containsKey(name)) missing.add(name);
        }
        return missing;
    }

    /** What the owner does about it: a plugin gets only what it declares, and these names are the owner's choice. */
    static String missingText(Server s) {
        return "[MCP] " + s.name + ": did not receive " + String.join(", ", s.missing)
                + ". Set it in .env and give it to this plugin there: MK8_ENV_GRANT="
                + String.join(",", s.missing.stream().map(n -> SOURCE_ID + ":" + n).toList());
    }

    static void exited(Server s, McpClient c) {
        if (s.client != c) return;                                          // an older instance
        s.client = null;
        unregister(s);
        if (shuttingDown || s.removed) return;
        s.state = "failed";
        s.error = "server exited";
        Log.rawError("[MCP] " + s.name + " exited; its capabilities are unregistered");
        scheduleRestart(s);
    }

    static void scheduleRestart(Server s) {
        if (shuttingDown || s.removed || s.restarts >= maxRestarts) return;
        int attempt = ++s.restarts;
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(5_000L * attempt); } catch (InterruptedException e) { return; }
            Log.rawInfo("[MCP] restarting " + s.name + " (attempt " + attempt + "/" + maxRestarts + ")");
            startServer(s);
        });
    }

    // ── Catalog ───────────────────────────────────────────────────────────────

    /** mcp.&lt;server&gt;.&lt;tool&gt;, lowercase; null when the LLM-facing name would exceed 64 chars. */
    static String capabilityName(String server, String tool) {
        String t = tool.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
        String cap = "mcp." + server + "." + t;
        return cap.length() <= 64 ? cap : null;
    }

    static Map<String, Object> contract(Server s, String cap, McpClient.Tool t) {
        List<String> tags = new ArrayList<>(List.of("mcp", "mcp-" + s.name));
        s.cfg.path("tags").forEach(g -> { if (!tags.contains(g.asText())) tags.add(g.asText()); });
        String desc = "[MCP " + s.name + "] " + (t.description().isBlank() ? t.name() : t.description().strip());
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", cap);
        c.put("pluginId", SOURCE_ID);
        c.put("bidWeight", 1.0);
        c.put("type", "tool");
        c.put("description", desc.length() > 1000 ? desc.substring(0, 1000) + "…" : desc);
        c.put("inputSchema", t.inputSchema() != null && t.inputSchema().isObject() ? t.inputSchema()
                : KernelEvent.MAPPER.createObjectNode().put("type", "object"));
        c.put("tags", tags);
        return c;
    }

    static void register(Server s) {
        s.contracts.forEach((cap, c) -> {
            byCapability.put(cap, s);
            publish("capability.register", c);
        });
    }

    static void unregister(Server s) {
        s.tools.keySet().forEach(cap -> {
            byCapability.remove(cap, s);
            publish("capability.unregister", Map.of("name", cap, "pluginId", SOURCE_ID));
        });
    }

    static void refreshCatalog() { publish("system.catalog.refresh", Map.of("reason", "mcp tools changed")); }

    static void publish(String type, Object payload) {
        OutputStream out = bus;
        if (out == null) return;
        try { PluginBase.publish(KernelEvent.of(type, KernelEvent.MAPPER.writeValueAsString(payload), SOURCE_ID), out); }
        catch (Exception e) { Log.rawError("[MCP] publish " + type + " failed: " + e.getMessage()); }
    }

    // ── Events ────────────────────────────────────────────────────────────────

    static void handle(String json, OutputStream out) throws Exception {
        Log.configure(SOURCE_ID, out);
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        switch (event.type()) {
            case "message.mcp" -> call(event, out);
            case "capability.system.mcp.status" -> reply("capability.result", event, Map.of("result", status()), out);
            default -> { }
        }
    }

    /** An invoke of mcp.&lt;server&gt;.&lt;tool&gt; → tools/call; the text content is the result. */
    static void call(KernelEvent event, OutputStream out) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(event.payload());
        String cap = p.path("name").asText("");
        Server s = byCapability.get(cap);
        McpClient c = s == null ? null : s.client;
        if (c == null || !c.alive()) {
            reply("capability.error", event, Map.of("reason", "MCP capability " + cap + " is not available"
                    + (s != null ? " (server " + s.name + " " + s.state + ")" : "")), out);
            return;
        }
        try {
            JsonNode r = c.callTool(s.tools.get(cap), p.path("input"), callTimeoutMs);
            String text = text(r);
            if (r.path("isError").asBoolean(false))
                reply("capability.error", event, Map.of("reason", text.isBlank() ? "the MCP tool reported an error" : text), out);
            else reply("capability.result", event, Map.of("result", text), out);
        } catch (Exception e) {
            reply("capability.error", event, Map.of("reason", "MCP " + s.name + ": " + e.getMessage()), out);
        }
    }

    /** A tools/call result as text: text parts joined, other parts named, structuredContent as JSON. */
    static String text(JsonNode r) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : r.path("content")) {
            String piece = switch (part.path("type").asText()) {
                case "text"          -> part.path("text").asText();
                case "resource"      -> part.path("resource").has("text") ? part.path("resource").path("text").asText()
                                                                          : "[resource " + part.path("resource").path("uri").asText() + "]";
                case "resource_link" -> "[resource " + part.path("uri").asText() + "]";
                default              -> "[" + part.path("type").asText() + " " + part.path("mimeType").asText("") + "]";
            };
            if (sb.length() > 0) sb.append("\n");
            sb.append(piece);
        }
        if (sb.length() == 0 && r.has("structuredContent")) sb.append(r.get("structuredContent").toString());
        return sb.toString();
    }

    static List<Map<String, Object>> status() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Server s : new TreeMap<>(servers).values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("server", s.name);
            m.put("state", s.state);
            m.put("capabilities", new TreeSet<>(s.tools.keySet()));
            if (!s.error.isBlank()) m.put("error", s.error);
            if (!s.missing.isEmpty()) m.put("missingVariables", s.missing);
            list.add(m);
        }
        return list;
    }

    static void reply(String type, KernelEvent origin, Object payload, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(payload),
                SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
    }
}
