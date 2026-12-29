///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Jbang.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * PlatformPlugin — MK8 platform control from any channel (no LLM).
 *
 * Exposes a closed allowlist of MK8 launcher operations over the bus:
 *   system.platform.builder — opens MK8Builder detached (outside Boot's process tree)
 *   system.platform.restart — writes an authenticated restart request for Boot (<socket>.ctrl)
 *   system.platform.stop    — writes an authenticated stop request for Boot (<socket>.ctrl)
 *   system.platform.health  — runs launcher/Health.java for this application
 *   system.platform.report  — runs launcher/TeamReport.java [--since YYYY-MM-DD]
 *   system.platform.version — reads MK8 VERSION and app.json recipe metadata
 *
 * All administrative capabilities are marked "guarded": true in plugin.json so AccessInterceptor
 * blocks non-admins, revoked sessions, and group chats automatically.
 */
public class PlatformPlugin {

    static final String SOURCE_ID = "platform";
    static final Pattern APP_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    static final Pattern DATE_PATTERN     = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    static final Pattern ANSI_PATTERN     = Pattern.compile("\\u001B\\[[;\\d]*[ -/]*[@-~]");
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    static final boolean LINUX   = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");

    static volatile int commandTimeoutSeconds = 45;
    static volatile boolean pt = Locale.getDefault().getLanguage().equals("pt");
    static volatile String pluginId = SOURCE_ID;

    public static void main(String[] args) throws Exception {
        var cfg = PluginConfig.load("plugin.json");
        pluginId = cfg.id();
        JsonNode c = cfg.raw().path("config");
        commandTimeoutSeconds = Math.max(5, c.path("commandTimeoutSeconds").asInt(45));
        String lang = c.path("language").asText("auto");
        if ("pt".equals(lang)) pt = true;
        else if ("en".equals(lang)) pt = false;
        Log.configure(pluginId.toUpperCase(Locale.ROOT), null);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, PlatformPlugin::handle);
    }

    static String say(String en, String ptText) { return pt ? ptText : en; }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!ev.type().startsWith("capability.system.platform.")) return;
        String cap = ev.type().substring("capability.".length());
        try {
            JsonNode payload = ev.payload() == null ? KernelEvent.MAPPER.createObjectNode()
                    : KernelEvent.MAPPER.readTree(ev.payload());
            JsonNode input = payload.has("input") ? payload.path("input") : payload;
            Map<String, Object> result = switch (cap) {
                case "system.platform.version" -> handleVersion();
                case "system.platform.builder" -> handleBuilder();
                case "system.platform.restart" -> handleControl("restart", input, ev);
                case "system.platform.stop"    -> handleControl("stop", input, ev);
                case "system.platform.health"  -> handleHealth();
                case "system.platform.report"  -> handleReport(input);
                default -> throw new IllegalArgumentException("Unknown platform capability: " + cap);
            };
            String body = KernelEvent.MAPPER.writeValueAsString(Map.of("capability", cap, "result", result));
            PluginBase.publishSafe(KernelEvent.withCorrelation("capability.result", body, pluginId, ev.correlationId(), ev.sessionId()), out);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            String body = KernelEvent.MAPPER.writeValueAsString(Map.of("capability", cap, "error", msg));
            PluginBase.publishSafe(KernelEvent.withCorrelation("capability.error", body, pluginId, ev.correlationId(), ev.sessionId()), out);
        }
    }

    // ── Root / App discovery (never hardcoded) ───────────────────────────────

    static Path mk8Root() {
        String env = System.getenv("MK8_ROOT");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env).toAbsolutePath().normalize();
            if (Files.isRegularFile(p.resolve("kernel/Kernel.java"))) return p;
        }
        for (Path p = Workspace.PROJECT_ROOT.toAbsolutePath().normalize(); p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("kernel/Kernel.java"))) return p;
        }
        return null;
    }

    static Path appDir() {
        String env = System.getenv("MK8_APP_DIR");
        if (env != null && !env.isBlank()) return Path.of(env).toAbsolutePath().normalize();
        return Workspace.PROJECT_ROOT.toAbsolutePath().normalize();
    }

    static String validatedAppName(Path app) {
        String name = app != null && app.getFileName() != null ? app.getFileName().toString() : "";
        if (!APP_NAME_PATTERN.matcher(name).matches())
            throw new IllegalStateException("Invalid application directory name: " + name);
        return name;
    }

    // ── Capabilities ─────────────────────────────────────────────────────────

    static Map<String, Object> handleVersion() throws Exception {
        Path root = mk8Root();
        Path app = appDir();
        String appName = app.getFileName() != null ? app.getFileName().toString() : "unknown";
        String platformVersion = (root != null && Files.isRegularFile(root.resolve("VERSION")))
                ? Files.readString(root.resolve("VERSION"), StandardCharsets.UTF_8).strip()
                : "unknown";
        String recipe = "";
        Path appJson = app.resolve("app.json");
        if (Files.isRegularFile(appJson)) {
            try {
                JsonNode meta = KernelEvent.MAPPER.readTree(appJson.toFile());
                recipe = meta.path("recipe").asText("");
            } catch (Exception ignored) {}
        }
        String summary = "MK8 " + platformVersion + " · " + appName + (recipe.isEmpty() ? "" : " (recipe " + recipe + ")");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("platformVersion", platformVersion);
        out.put("app", appName);
        if (!recipe.isEmpty()) out.put("recipe", recipe);
        out.put("summary", summary);
        return out;
    }

    static Map<String, Object> handleBuilder() throws Exception {
        if (!hasDisplay()) {
            throw new IllegalStateException(say(
                    "MK8Builder requires a graphical display on the host machine (no DISPLAY/WAYLAND_DISPLAY found).",
                    "O MK8Builder precisa de uma tela gráfica na máquina onde o Kiwi roda (nenhum DISPLAY/WAYLAND_DISPLAY encontrado)."));
        }
        Path root = mk8Root();
        if (root == null) throw new IllegalStateException("MK8_ROOT not found.");
        Path builderScript = root.resolve("launcher/Builder.java").toAbsolutePath().normalize();
        if (!Files.isRegularFile(builderScript))
            throw new IllegalStateException("launcher/Builder.java not found under " + root);
        String appName = validatedAppName(appDir());
        launchDetachedBuilder(root, builderScript, appName);
        String msg = say("MK8Builder launched for " + appName + " (detached window).",
                "MK8Builder aberto para " + appName + " (janela independente).");
        return Map.of("status", "launched", "app", appName, "summary", msg);
    }

    static boolean hasDisplay() {
        if (!LINUX) return true;
        String d = System.getenv("DISPLAY"), w = System.getenv("WAYLAND_DISPLAY");
        return (d != null && !d.isBlank()) || (w != null && !w.isBlank());
    }

    /** Starts MK8Builder detached from Boot's process tree so /restart will not close it. */
    static void launchDetachedBuilder(Path root, Path builderScript, String appName) throws Exception {
        String[] jbangCmd = Jbang.cmd("jbang", builderScript.toString(), "--app=" + appName);
        List<String> cmd = new ArrayList<>();
        if (WINDOWS) {
            cmd.addAll(List.of("cmd.exe", "/c", "start", "\"MK8Builder\"", "/B"));
            cmd.addAll(Arrays.asList(jbangCmd));
        } else {
            cmd.addAll(List.of("sh", "-c", "nohup \"$@\" </dev/null >/dev/null 2>&1 &", "_"));
            cmd.addAll(Arrays.asList(jbangCmd));
        }
        new ProcessBuilder(cmd)
                .directory(root.toFile())
                .redirectInput(ProcessBuilder.Redirect.PIPE)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    static Map<String, Object> handleControl(String action, JsonNode input, KernelEvent ev) throws Exception {
        if (!"restart".equals(action) && !"stop".equals(action))
            throw new IllegalArgumentException("Unsupported control action: " + action);
        String token = System.getenv("MK8_CONTROL_TOKEN");
        String ctrlEnv = System.getenv("MK8_CONTROL_FILE");
        if (token == null || token.isBlank() || ctrlEnv == null || ctrlEnv.isBlank()) {
            throw new IllegalStateException(say(
                    "Control channel unavailable: this instance was not started by Boot with MK8_CONTROL_TOKEN.",
                    "Canal de controle indisponível: esta instância não foi iniciada pelo Boot com MK8_CONTROL_TOKEN."));
        }
        boolean force = input.path("force").asBoolean(false);
        if (!force) {
            int running = activeWorkflowsCount();
            if (running > 0) {
                String msg = say(
                        "There are " + running + " active workflow(s). Use /" + action + " force to proceed anyway.",
                        "Há " + running + " workflow(s) em execução. Use /" + action + " force para continuar mesmo assim.");
                return Map.of("status", "blocked", "activeWorkflows", running, "summary", msg);
            }
        }
        Path ctrlFile = Path.of(ctrlEnv).toAbsolutePath().normalize();
        writeControlFile(ctrlFile, action, token, ev.source(), ev.sessionId());
        String msg = "restart".equals(action)
                ? say("🔄 Restarting Kiwi…", "🔄 Reiniciando o Kiwi…")
                : say("🛑 Stopping Kiwi…", "🛑 Encerrando o Kiwi…");
        return Map.of("status", action + "_scheduled", "action", action, "summary", msg);
    }

    static void writeControlFile(Path ctrlFile, String action, String token, String source, String sessionId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action);
        body.put("token", token);
        body.put("source", source == null ? "" : source);
        body.put("sessionId", sessionId == null ? "" : sessionId);
        String json = KernelEvent.MAPPER.writeValueAsString(body);
        Files.createDirectories(ctrlFile.getParent());
        Path tmp = ctrlFile.resolveSibling(ctrlFile.getFileName() + ".tmp");
        Files.writeString(tmp, json, StandardCharsets.UTF_8);
        try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")); } catch (Exception ignored) {}
        Files.move(tmp, ctrlFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static int activeWorkflowsCount() {
        try {
            KernelClient.Reply reply = KernelClient.invoke("system.workflow.status", Map.of(), 3_000L, pluginId);
            if (reply == null || !reply.ok() || reply.payload() == null) return 0;
            JsonNode root = KernelEvent.MAPPER.readTree(reply.payload());
            JsonNode res = root.has("result") ? root.path("result") : root;
            if (res.isTextual()) res = KernelEvent.MAPPER.readTree(res.asText());
            JsonNode active = res.has("active") ? res.path("active") : res.path("workflows");
            if (active.isArray()) {
                int n = 0;
                for (JsonNode w : active) {
                    String st = w.path("status").asText("").toUpperCase(Locale.ROOT);
                    if (st.isEmpty() || st.equals("RUNNING") || st.equals("PENDING")) n++;
                }
                return n;
            }
            return res.path("running").asInt(0);
        } catch (Exception ignored) {
            return 0; // workflow plugin absent or unavailable — do not block restart
        }
    }

    static Map<String, Object> handleHealth() throws Exception {
        Path root = mk8Root();
        if (root == null) throw new IllegalStateException("MK8_ROOT not found.");
        String appName = validatedAppName(appDir());
        String output = runLauncher(root, "launcher/Health.java", List.of("--app=" + appName));
        return Map.of("app", appName, "output", output, "summary", output);
    }

    static Map<String, Object> handleReport(JsonNode input) throws Exception {
        Path root = mk8Root();
        if (root == null) throw new IllegalStateException("MK8_ROOT not found.");
        String appName = validatedAppName(appDir());
        List<String> args = new ArrayList<>();
        args.add("--app=" + appName);
        String since = input.path("since").asText("").strip();
        if (!since.isEmpty()) {
            if (!DATE_PATTERN.matcher(since).matches())
                throw new IllegalArgumentException(say(
                        "Invalid date '" + since + "'. Use YYYY-MM-DD.",
                        "Data inválida '" + since + "'. Use AAAA-MM-DD."));
            args.add("--since");
            args.add(since);
        }
        String output = runLauncher(root, "launcher/TeamReport.java", args);
        return Map.of("app", appName, "since", since, "output", output, "summary", output);
    }

    static String runLauncher(Path root, String scriptRel, List<String> scriptArgs) throws Exception {
        Path script = root.resolve(scriptRel).toAbsolutePath().normalize();
        if (!Files.isRegularFile(script)) throw new IllegalStateException(scriptRel + " not found under " + root);
        List<String> raw = new ArrayList<>();
        raw.add("jbang");
        raw.add(script.toString());
        raw.addAll(scriptArgs);
        ProcessBuilder pb = new ProcessBuilder(Jbang.cmd(raw.toArray(new String[0])))
                .directory(root.toFile())
                .redirectErrorStream(true);
        String sock = System.getenv("MK8_SOCKET");
        if (sock != null && !sock.isBlank()) pb.environment().put("MK8_SOCKET", sock);
        Process p = pb.start();
        byte[] bytes = p.getInputStream().readAllBytes();
        boolean done = p.waitFor(commandTimeoutSeconds, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new IllegalStateException("Command timed out after " + commandTimeoutSeconds + "s.");
        }
        String text = ANSI_PATTERN.matcher(new String(bytes, StandardCharsets.UTF_8)).replaceAll("").strip();
        return text.isEmpty() ? say("(no output)", "(sem saída)") : text;
    }
}
