// Included via //SOURCES by McpBridge.java (and the tests). No JBang header (not an entry point).
// Depends only on KernelEvent (its ObjectMapper) and Log.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * McpClient — one external MCP server over stdio (newline-delimited JSON-RPC 2.0).
 *
 * The server runs as a child process with a minimal environment: the OS basics a program needs
 * to start (PATH, temp and profile folders) plus what its configuration names explicitly
 * ({@code env} values, {@code envFrom} variables copied from this process). It never gets the
 * kernel socket or any other variable, so it cannot reach the bus, the vault or other plugins:
 * it only sees the arguments of the calls the bridge forwards to it.
 */
final class McpClient implements AutoCloseable {

    static final String PROTOCOL_VERSION = "2025-06-18";
    /** Variables a program needs to start on any OS; nothing of Kiwi's own. */
    static final List<String> BASE_ENV = List.of("PATH", "Path", "PATHEXT", "SystemRoot", "SYSTEMROOT", "windir",
            "ComSpec", "TEMP", "TMP", "TMPDIR", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "LANG", "LC_ALL");

    /** A tool the server offers. */
    record Tool(String name, String description, JsonNode inputSchema) {}

    /** The server answered a request with a JSON-RPC error. */
    static final class McpError extends Exception {
        McpError(String message) { super(message); }
    }

    final String name;
    private final Process process;
    private final OutputStream stdin;
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();

    private McpClient(String name, Process process) {
        this.name = name;
        this.process = process;
        this.stdin = process.getOutputStream();
        Thread.ofVirtual().start(this::readLoop);
        Thread.ofVirtual().start(this::drainStderr);
        process.onExit().thenRun(() -> {
            var gone = new McpError("server " + name + " exited (code " + process.exitValue() + ")");
            pending.values().forEach(f -> f.completeExceptionally(gone));
            pending.clear();
        });
    }

    /** Starts the server and completes the MCP handshake (initialize → initialized). */
    static McpClient start(String name, List<String> command, Map<String, String> env, Path cwd, long timeoutMs)
            throws Exception {
        ProcessBuilder pb = new ProcessBuilder(resolveCommand(command));
        Map<String, String> childEnv = pb.environment();
        Map<String, String> keep = new HashMap<>();
        for (String k : BASE_ENV) { String v = System.getenv(k); if (v != null) keep.put(k, v); }
        childEnv.clear();
        childEnv.putAll(keep);
        childEnv.putAll(env);
        if (cwd != null) pb.directory(cwd.toFile());
        var client = new McpClient(name, pb.start());
        try {
            ObjectNode params = KernelEvent.MAPPER.createObjectNode();
            params.put("protocolVersion", PROTOCOL_VERSION);
            params.putObject("capabilities");
            params.putObject("clientInfo").put("name", "mk8-mcp-bridge").put("version", "1.0.0");
            client.request("initialize", params, timeoutMs);
            client.notify("notifications/initialized", null);
            return client;
        } catch (Exception e) {
            client.close();
            throw e;
        }
    }

    /** Every tool, following nextCursor pages. */
    List<Tool> listTools(long timeoutMs) throws Exception {
        List<Tool> tools = new ArrayList<>();
        String cursor = null;
        do {
            ObjectNode params = KernelEvent.MAPPER.createObjectNode();
            if (cursor != null) params.put("cursor", cursor);
            JsonNode r = request("tools/list", params, timeoutMs);
            for (JsonNode t : r.path("tools"))
                tools.add(new Tool(t.path("name").asText(), t.path("description").asText(""), t.path("inputSchema")));
            cursor = r.hasNonNull("nextCursor") && !r.get("nextCursor").asText().isEmpty() ? r.get("nextCursor").asText() : null;
        } while (cursor != null);
        return tools;
    }

    /** tools/call; the raw result ({content, isError, structuredContent?}). */
    JsonNode callTool(String tool, JsonNode arguments, long timeoutMs) throws Exception {
        ObjectNode params = KernelEvent.MAPPER.createObjectNode();
        params.put("name", tool);
        params.set("arguments", arguments == null || !arguments.isObject() ? KernelEvent.MAPPER.createObjectNode() : arguments);
        return request("tools/call", params, timeoutMs);
    }

    boolean alive() { return process.isAlive(); }

    CompletableFuture<Process> onExit() { return process.onExit(); }

    // ── JSON-RPC ──────────────────────────────────────────────────────────────

    JsonNode request(String method, JsonNode params, long timeoutMs) throws Exception {
        long id = ids.incrementAndGet();
        var reply = new CompletableFuture<JsonNode>();
        pending.put(id, reply);
        ObjectNode msg = KernelEvent.MAPPER.createObjectNode();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("method", method);
        if (params != null) msg.set("params", params);
        try {
            send(msg);
            return reply.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new McpError(method + " timed out after " + timeoutMs + " ms on server " + name);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof Exception x ? x : e;
        } finally {
            pending.remove(id);
        }
    }

    void notify(String method, JsonNode params) throws Exception {
        ObjectNode msg = KernelEvent.MAPPER.createObjectNode();
        msg.put("jsonrpc", "2.0");
        msg.put("method", method);
        if (params != null) msg.set("params", params);
        send(msg);
    }

    private void send(JsonNode msg) throws Exception {
        byte[] line = (KernelEvent.MAPPER.writeValueAsString(msg) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (stdin) {
            stdin.write(line);
            stdin.flush();
        }
    }

    private void readLoop() {
        try (var in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank()) continue;
                JsonNode msg;
                try { msg = KernelEvent.MAPPER.readTree(line); }
                catch (Exception e) { Log.rawInfo("[MCP] " + name + " non-JSON on stdout ignored: " + cut(line)); continue; }
                if (msg.has("method")) { answerServer(msg); continue; }     // request or notification from the server
                if (!msg.has("id")) continue;
                CompletableFuture<JsonNode> f = pending.get(msg.path("id").asLong(-1));
                if (f == null) continue;
                if (msg.has("error"))
                    f.completeExceptionally(new McpError(msg.path("error").path("message").asText("error")
                            + " (code " + msg.path("error").path("code").asInt() + ")"));
                else f.complete(msg.path("result"));
            }
        } catch (Exception ignored) { /* process gone */ }
    }

    /** The server may ask things of the client: answer ping, refuse the rest (no sampling, no roots). */
    private void answerServer(JsonNode msg) {
        if (!msg.has("id")) return;                                         // a notification: nothing to answer
        try {
            ObjectNode reply = KernelEvent.MAPPER.createObjectNode();
            reply.put("jsonrpc", "2.0");
            reply.set("id", msg.get("id"));
            if ("ping".equals(msg.path("method").asText())) reply.putObject("result");
            else reply.putObject("error").put("code", -32601).put("message", "method not supported by this client");
            send(reply);
        } catch (Exception ignored) {}
    }

    private void drainStderr() {
        try (var err = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = err.readLine()) != null; )
                if (!line.isBlank()) Log.rawInfo("[MCP] " + name + " stderr: " + cut(line));
        } catch (Exception ignored) {}
    }

    @Override public void close() {
        try { stdin.close(); } catch (Exception ignored) {}
        process.destroy();
        try { if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly(); }
        catch (InterruptedException e) { process.destroyForcibly(); }
    }

    static String cut(String s) { return s.length() > 300 ? s.substring(0, 300) + "…" : s; }

    /**
     * On Windows a bare "npx" is npx.cmd, which CreateProcess cannot start directly: a command
     * that resolves to a .cmd/.bat on PATH runs through cmd /c. Elsewhere the command is used as is.
     */
    static List<String> resolveCommand(List<String> command) {
        if (command.isEmpty()) throw new IllegalArgumentException("empty command");
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) return command;
        String first = command.get(0);
        String lower = first.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".cmd") || lower.endsWith(".bat")) return withCmd(command);
        if (lower.endsWith(".exe") || first.contains("/") || first.contains("\\")) return command;
        String path = Optional.ofNullable(System.getenv("PATH")).orElse("");
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            if (Files.isRegularFile(Path.of(dir, first + ".exe"))) return command;
            if (Files.isRegularFile(Path.of(dir, first + ".cmd")) || Files.isRegularFile(Path.of(dir, first + ".bat")))
                return withCmd(command);
        }
        return command;
    }

    private static final java.util.regex.Pattern CMD_UNSAFE =
            java.util.regex.Pattern.compile("[&|;<>^%\\r\\n\\x00]");

    private static List<String> withCmd(List<String> command) {
        for (String arg : command) {
            if (arg == null || CMD_UNSAFE.matcher(arg).find())
                throw new SecurityException("disallowed shell metacharacter in Windows MCP command arg: " + arg);
        }
        List<String> c = new ArrayList<>(List.of("cmd", "/c"));
        c.addAll(command);
        return c;
    }
}
