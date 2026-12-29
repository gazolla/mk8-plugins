///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.aesh:aesh:3.19.3
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Channel.java
//SOURCES ../../helpers/SlashCommands.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ConsoleTheme.java
//SOURCES MarkdownAnsi.java

import com.fasterxml.jackson.databind.JsonNode;
import org.aesh.readline.Readline;
import org.aesh.readline.ReadlineBuilder;
import org.aesh.readline.ReadlineFlag;
import org.aesh.readline.ReadlineRequest;
import org.aesh.readline.completion.CompleteOperation;
import org.aesh.readline.editing.EditMode;
import org.aesh.readline.editing.EditModeBuilder;
import org.aesh.readline.editing.Variable;
import org.aesh.readline.history.FileHistory;
import org.aesh.readline.history.History;
import org.aesh.readline.history.InMemoryHistory;
import org.aesh.readline.prompt.Prompt;
import org.aesh.terminal.Connection;
import org.aesh.terminal.tty.Capability;
import org.aesh.terminal.tty.Signal;
import org.aesh.terminal.tty.StatusLine;
import org.aesh.terminal.tty.TerminalConnection;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * ConsolePlugin — Æsh-powered interactive terminal channel for the Kiwi distro.
 *
 * Implements the shared helpers/Channel.java contract with Vi/Emacs line editing, persistent
 * history (Ctrl+R fuzzy search), live kernel catalog awareness, pinned StatusLine, non-blocking
 * printAbove output, masked secret capture, and automatic non-TTY fallback.
 */
public class ConsolePlugin {

    static final String SOURCE_ID    = "console";
    static final String CONVERSATION = "local";
    static final String OWNER        = CONVERSATION;
    static final int    HISTORY_MAX  = 1000;
    static final String[] SPINNER    = { "⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏" };

    record CapInfo(String name, String provider, String type, String description) {}
    record CmdMeta(String name, String usage, String desc) {}

    static final List<CmdMeta> COMMANDS = List.of(
            new CmdMeta("/help",      "/help",                   Channel.say("Lists every command and shortcut", "Lista todos os comandos e atalhos")),
            new CmdMeta("/status",    "/status",                 Channel.say("Live summary of the kernel, agents and workflows", "Resumo ao vivo do kernel, agentes e workflows")),
            new CmdMeta("/agents",    "/agents",                 Channel.say("Lists the registered agents and their state", "Lista agentes registrados e estado atual")),
            new CmdMeta("/tools",     "/tools",                  Channel.say("Lists the registered capabilities by provider", "Lista capabilities registradas por provider")),
            new CmdMeta("/workflows", "/workflows",              Channel.say("Shows the active DAG workflows", "Mostra workflows DAG ativos")),
            new CmdMeta("/invoke",    "/invoke <cap> [json]",    Channel.say("Invokes a capability directly on the bus", "Invoca uma capability direto no barramento")),
            new CmdMeta("/budget",    "/budget",                 Channel.say("Shows the budget and its use (budget.status)", "Consulta orçamento e uso (budget.status)")),
            new CmdMeta("/dashboard", "/dashboard [open]",       Channel.say("Shows or opens the web dashboard's URL", "Exibe ou abre a URL do dashboard web")),
            new CmdMeta("/multiline", "/multiline",              Channel.say("Starts/sends a prompt of several lines", "Inicia/envia rascunho de prompt em várias linhas")),
            new CmdMeta("/mode",      "/mode <vi|emacs>",        Channel.say("Switches Vi / Emacs key bindings on the spot", "Alterna keybindings Vi / Emacs em tempo real")),
            new CmdMeta("/theme",     "/theme <auto|dark|light>",Channel.say("Sets the terminal's ANSI palette", "Ajusta paleta ANSI do terminal")),
            new CmdMeta("/history",   Channel.say("/history [term]", "/history [termo]"),        Channel.say("Shows the recent history or searches it", "Mostra histórico recente ou busca entradas")),
            new CmdMeta("/clear",     "/clear",                  Channel.say("Clears the screen, keeping the StatusLine", "Limpa a tela mantendo a StatusLine")),
            new CmdMeta("/reset",     "/reset",                  Channel.say("Starts a new conversation", "Inicia nova sessão de conversa")),
            new CmdMeta("/cancel",    "/cancel",                 Channel.say("Cancels a secret capture or a draft", "Cancela captura de segredo ou rascunho")),
            new CmdMeta("/quit",      "/quit",                   Channel.say("Closes the Kiwi Console", "Encerra o Kiwi Console"))
    );

    final ConsoleTheme theme = new ConsoleTheme();
    final AtomicBoolean started        = new AtomicBoolean(false);
    final AtomicBoolean closing        = new AtomicBoolean(false);
    final AtomicBoolean multilineMode  = new AtomicBoolean(false);
    final StringBuilder multilineDraft = new StringBuilder();

    final ConcurrentHashMap<String, CapInfo> catalogCaps = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, String>  agentStatus = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, String>  activeWorkflows = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, CompletableFuture<KernelEvent>> pendingCalls = new ConcurrentHashMap<>();

    volatile OutputStream bus;
    volatile TerminalConnection connection;
    volatile StatusLine statusLine;
    volatile History fileHistory;
    volatile History secretDummyHistory;
    volatile Map<EditMode.Mode, Readline> readlines = Map.of();
    volatile EditMode.Mode editMode = EditMode.Mode.VI;

    volatile long   lastSigIntMs    = 0L;
    volatile long   thinkingStartMs = 0L;
    volatile long   lastLatencyMs   = 0L;
    volatile String thinkingStatus  = null;
    volatile String activeToolCall  = null;
    volatile Thread spinnerThread   = null;

    final Channel.Surface surface = new Channel.Surface() {
        @Override public void text(String c, String text) {
            emitBlock(renderNotice(text));
            refreshStatusLine();
        }
        @Override public void thinking(String c, String status) {
            startThinking(status);
        }
        @Override public void typing(String c, String chunk) {
            if (thinkingStartMs == 0L) startThinking("Working...");
        }
        @Override public void response(String c, String text) {
            long elapsed = thinkingStartMs > 0 ? System.currentTimeMillis() - thinkingStartMs : 0L;
            if (elapsed > 0) lastLatencyMs = elapsed;
            stopThinking();
            String header = theme.agent(theme.bold("kiwi"))
                    + (elapsed > 0 ? " " + theme.muted("(" + fmtMs(elapsed) + ")") : "");
            int w = connection != null ? Math.max(50, connection.size().getWidth()) : 90;
            String body = MarkdownAnsi.render(text, theme, w);
            emitBlock("\n" + header + "\n" + indentBlock(body, 2) + "\n");
            refreshStatusLine();
        }
        @Override public void file(String c, Path f) {
            String uri = f.toAbsolutePath().normalize().toUri().toString();
            emitBlock("  " + theme.ok("📎 ") + theme.link(f.getFileName().toString(), uri)
                    + theme.muted(" — " + f));
        }
        @Override public void idle(String c) {
            stopThinking();
            refreshStatusLine();
        }
    };

    final Channel channel = new Channel(SOURCE_ID, OWNER, surface, () -> bus).restrictFilesTo(Workspace.ROOT, Workspace.AREAS_ROOT);
    volatile SlashCommands slashCommands;

    boolean isAwaitingSecret() {
        return channel.hasPendingSecret(CONVERSATION);
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("mk8.logging.redirected", "true");
        new ConsolePlugin().start();
    }

    void start() throws Exception {
        var cfg = PluginConfig.load("plugin.json");
        slashCommands = new SlashCommands(SOURCE_ID, () -> bus, surface::text, ConsolePlugin::dashboardUrl, cfg.raw().path("config").path("commands"));
        channel.withCommands(slashCommands);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, this::handle);
    }

    void handle(String json, OutputStream out) throws Exception {
        bus = out;
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);

        if (event.correlationId() != null) {
            var fut = pendingCalls.remove(event.correlationId());
            if (fut != null) {
                fut.complete(event);
                return;
            }
        }

        String t = event.type();
        switch (t) {
            case "plugin.ready" -> {
                if (!SOURCE_ID.equals(Channel.tree(event.payload()).path("id").asText(SOURCE_ID))) return;
                channel.announce();                                  // its account, to whoever keeps an access policy
                if (started.compareAndSet(false, true)) {
                    channel.session(CONVERSATION);
                    requestCatalogAsync();
                    Thread.ofVirtual().name("kiwi-console-ui").start(this::runTerminalLoop);
                }
                return;
            }
            case "system.catalog.ready" -> { requestCatalogAsync(); return; }
            case "agent.spawn", "agent.ready", "agent.busy", "agent.idle" -> { onAgentEvent(event); return; }
            case "capability.register" -> { onCapRegister(event); return; }
            case "capability.invoke" -> { onCapInvokeEvent(event); return; }
            case "capability.result", "capability.error" -> { activeToolCall = null; refreshStatusLine(); }
            case "workflow.dag", "workflow.dag.task.start", "workflow.dag.task.done",
                 "workflow.dag.task.failed", "workflow.dag.result", "workflow.dag.error",
                 "workflow.dag.cancelled" -> { onWorkflowEvent(event); return; }
        }
        channel.handle(event);
    }

    // ── Live Bus Telemetry ──

    CompletableFuture<Void> requestCatalogAsync() {
        return invokeBusAsync("system.capability.list", Map.of(), 8_000).thenAccept(ev -> {
            if (ev == null || !"capability.result".equals(ev.type())) return;
            try {
                JsonNode root = KernelEvent.MAPPER.readTree(ev.payload());
                JsonNode list = KernelEvent.MAPPER.readTree(root.path("result").asText("[]"));
                if (!list.isArray()) return;
                for (JsonNode item : list) {
                    String cap = item.path("capability").asText("");
                    String prov = item.path("provider").asText("");
                    String type = item.path("type").asText("");
                    String desc = item.path("description").asText("");
                    if (!cap.isEmpty()) catalogCaps.put(cap, new CapInfo(cap, prov, type, desc));
                    if ("agent".equals(type) && !prov.isEmpty()) agentStatus.putIfAbsent(prov, "IDLE");
                }
                refreshStatusLine();
            } catch (Exception ignored) {}
        });
    }

    void onAgentEvent(KernelEvent ev) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
            String id = p.path("id").asText(ev.source() != null ? ev.source() : "");
            if (id.isEmpty()) return;
            String st = switch (ev.type()) {
                case "agent.spawn" -> "SPAWNING";
                case "agent.busy"  -> "BUSY";
                default            -> "IDLE";
            };
            agentStatus.put(id, st);
            refreshStatusLine();
        } catch (Exception ignored) {}
    }

    void onCapRegister(KernelEvent ev) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
            String cap = p.path("name").asText("");
            String prov = p.path("provider").asText(ev.source() != null ? ev.source() : "");
            String type = p.path("type").asText("");
            String desc = p.path("description").asText("");
            if (!cap.isEmpty()) catalogCaps.put(cap, new CapInfo(cap, prov, type, desc));
            if ("agent".equals(type) && !prov.isEmpty()) agentStatus.putIfAbsent(prov, "IDLE");
        } catch (Exception ignored) {}
    }

    void onCapInvokeEvent(KernelEvent ev) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
            String name = p.path("name").asText("");
            if (!name.isEmpty() && !"system.capability.list".equals(name)) {
                activeToolCall = name;
                refreshStatusLine();
            }
        } catch (Exception ignored) {}
    }

    void onWorkflowEvent(KernelEvent ev) {
        String wfId = ev.workflowId();
        if (wfId == null || wfId.isBlank()) {
            try { wfId = KernelEvent.MAPPER.readTree(ev.payload()).path("workflowId").asText(""); }
            catch (Exception ignored) {}
        }
        if (wfId == null || wfId.isBlank()) return;
        switch (ev.type()) {
            case "workflow.dag" -> activeWorkflows.put(wfId, "RUNNING");
            case "workflow.dag.result" -> {
                activeWorkflows.remove(wfId);
                emitBlock(theme.ok(Channel.say("✓ Workflow finished: ", "✓ Workflow concluído: ")) + theme.muted(shortId(wfId)));
            }
            case "workflow.dag.error" -> {
                activeWorkflows.remove(wfId);
                emitBlock(theme.err(Channel.say("✗ Workflow failed: ", "✗ Workflow falhou: ")) + theme.muted(shortId(wfId)));
            }
            case "workflow.dag.cancelled" -> activeWorkflows.remove(wfId);
        }
        refreshStatusLine();
    }

    CompletableFuture<KernelEvent> invokeBusAsync(String capability, Object input, long timeoutMs) {
        var fut = new CompletableFuture<KernelEvent>();
        OutputStream out = bus;
        if (out == null) {
            fut.complete(null);
            return fut;
        }
        String corrId = UUID.randomUUID().toString();
        pendingCalls.put(corrId, fut);
        fut.orTimeout(timeoutMs, TimeUnit.MILLISECONDS).whenComplete((r, err) -> pendingCalls.remove(corrId));
        try {
            String payload = KernelEvent.MAPPER.writeValueAsString(Map.of("name", capability, "input", input));
            PluginBase.publishSafe(KernelEvent.withCorrelation("capability.invoke", payload, SOURCE_ID, corrId, null), out);
        } catch (Exception e) {
            pendingCalls.remove(corrId);
            fut.completeExceptionally(e);
        }
        return fut;
    }

    // ── Terminal Loop & Æsh Setup ──

    void runTerminalLoop() {
        if (System.console() == null) {
            runFallbackLoop();
            return;
        }
        try {
            TerminalConnection conn = new TerminalConnection();
            this.connection = conn;

            if (!conn.isInteractive()) {
                conn.close();
                this.connection = null;
                runFallbackLoop();
                return;
            }
            onTerminalOpen(conn);
            conn.openBlocking();
        } catch (Throwable e) {
            System.err.println("[CONSOLE] Terminal fallback (" + e.getMessage() + ")");
            runFallbackLoop();
        }
    }

    void onTerminalOpen(Connection conn) {
        try {
            TerminalConnection tc = (TerminalConnection) conn;
            this.connection = tc;
            theme.configure(tc);
            initHistoryAndReadlines();
            tc.setSignalHandler(this::handleSignal);
            tc.setSizeHandler(sz -> refreshStatusLine());
            try {
                this.statusLine = tc.registerStatusLine(1);
            } catch (Throwable ignored) {}
            printBanner(tc);
            refreshStatusLine();
            requestNextLine();
            Thread.ofVirtual().name("kiwi-theme-probe").start(() -> {
                try { Thread.sleep(250); theme.probeThemeAsync(tc); }
                catch (InterruptedException ignored) {}
            });
        } catch (Exception e) {
            System.err.println("[CONSOLE] Init error: " + e.getMessage());
            shutdown(1);
        }
    }

    static boolean shouldPersistHistory(String line) {
        if (line == null || line.isBlank()) return false;
        String lower = line.strip().toLowerCase(Locale.ROOT);
        if (lower.startsWith("/secret")) return false;
        if (lower.startsWith("/invoke secret.") || lower.startsWith("/invoke secret_")
                || lower.startsWith("/invoke \"secret.")) return false;
        return true;
    }

    void initHistoryAndReadlines() throws IOException {
        Path histPath = Workspace.PROJECT_ROOT.resolve("data").resolve("console-history.txt");
        Files.createDirectories(histPath.getParent());
        FileHistory fh = new FileHistory(histPath.toFile(), HISTORY_MAX, true) {
            @Override
            public void push(int[] entry) {
                if (isAwaitingSecret() || entry == null) return;
                String s = new String(entry, 0, entry.length);
                if (!shouldPersistHistory(s)) return;
                super.push(entry);
            }
        };
        try {
            if (Files.exists(histPath) && !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                Files.setPosixFilePermissions(histPath, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        } catch (Exception ignored) {}
        this.fileHistory = fh;

        InMemoryHistory disabled = new InMemoryHistory(1);
        disabled.disable();
        this.secretDummyHistory = disabled;

        EnumMap<EditMode.Mode, Readline> map = new EnumMap<>(EditMode.Mode.class);
        for (EditMode.Mode m : EditMode.Mode.values()) {
            EditMode em = EditModeBuilder.builder(m)
                    .addVariable(Variable.COMPLETION_IGNORE_CASE, "true")
                    .addVariable(Variable.SHOW_ALL_IF_AMBIGUOUS, "true")
                    .build();
            Readline rl = ReadlineBuilder.builder()
                    .editMode(em)
                    .history(fh)
                    .enableHistory(true)
                    .build();
            rl.setSuggestionProvider(this::suggestLine);
            map.put(m, rl);
        }
        this.readlines = map;
    }

    void requestNextLine() {
        if (closing.get() || connection == null) return;
        Readline rl = readlines.get(editMode);
        boolean secret = isAwaitingSecret();
        EnumMap<ReadlineFlag, Integer> flags = new EnumMap<>(ReadlineFlag.class);
        flags.put(ReadlineFlag.IGNORE_EOF, 1);

        Prompt contPrompt = Prompt.builder()
                .line("... ❯ ")
                .ansi(theme.muted("... ❯ "))
                .build();

        ReadlineRequest.Builder rb = ReadlineRequest.builder()
                .connection(connection)
                .promptSupplier(this::buildPrompt)
                .continuationPrompt(contPrompt)
                .history(secret ? secretDummyHistory : fileHistory)
                .completions(secret ? List.of() : List.of(this::complete))
                .flags(flags)
                .requestHandler(this::handleInput);
        if (!secret && theme.colorEnabled) {
            rb.ghostTextStyle(theme.ghostOn(), theme.ghostOff());
        }
        rl.readline(rb.build());
    }

    Prompt buildPrompt() {
        String sess = channel.session(CONVERSATION);
        if (isAwaitingSecret()) {
            String plain = Channel.say("🔐 secret [", "🔐 segredo [") + sess + "]> ";
            String ansi  = theme.warn(Channel.say("🔐 secret ", "🔐 segredo ")) + theme.muted("[" + sess + "]") + theme.warn("> ");
            return Prompt.builder().line(plain).ansi(ansi).mask('*').build();
        }
        if (multilineMode.get()) {
            String plain = "multi ❯ ";
            String ansi  = theme.tool("multi") + " " + theme.ok("❯ ");
            return Prompt.builder().line(plain).ansi(ansi).build();
        }
        String modeTag = editMode == EditMode.Mode.VI ? "vi" : "emacs";
        String plain = "kiwi [" + sess + "] ❯ ";
        String ansi  = theme.accent(theme.bold("kiwi")) + " "
                + theme.muted("[" + sess + "] ") + theme.ok("❯ ");
        String right = buildRightPrompt(modeTag);
        Prompt.PromptBuilder pb = Prompt.builder().line(plain).ansi(ansi);
        if (right != null && !right.isEmpty()) pb.rightPrompt(right);
        return pb.build();
    }

    String buildRightPrompt(String modeTag) {
        if (connection == null || connection.size().getWidth() < 72) return null;
        List<String> parts = new ArrayList<>();
        if (lastLatencyMs > 0) parts.add(theme.muted(fmtMs(lastLatencyMs)));
        parts.add(theme.muted(modeTag.toUpperCase(Locale.ROOT)));
        parts.add(theme.muted("Ctrl+R"));
        return String.join(theme.muted(" · "), parts);
    }

    // ── Ghost Text Suggestions & Context-Aware Tab Completion ──

    String suggestLine(String buffer) {
        if (buffer == null || buffer.isEmpty() || isAwaitingSecret() || multilineMode.get()) return null;
        if (buffer.startsWith("/") && !buffer.contains(" ")) {
            String low = buffer.toLowerCase(Locale.ROOT);
            for (CmdMeta c : COMMANDS) {
                if (c.name.startsWith(low) && !c.name.equals(low)) {
                    return c.name.substring(buffer.length());
                }
            }
        }
        if (buffer.startsWith("/invoke ")) {
            String prefix = buffer.substring(8);
            if (!prefix.contains(" ")) {
                List<String> matches = catalogCaps.keySet().stream()
                        .filter(k -> k.startsWith(prefix) && !k.equals(prefix))
                        .sorted().toList();
                if (!matches.isEmpty()) return matches.get(0).substring(prefix.length());
            }
        }
        int at = buffer.lastIndexOf('@');
        if (at >= 0 && (at == 0 || Character.isWhitespace(buffer.charAt(at - 1)))) {
            String part = buffer.substring(at + 1);
            if (!part.contains(" ")) {
                List<String> matches = agentStatus.keySet().stream()
                        .filter(a -> a.startsWith(part) && !a.equals(part))
                        .sorted().toList();
                if (!matches.isEmpty()) return matches.get(0).substring(part.length());
            }
        }
        return null;
    }

    void complete(CompleteOperation op) {
        String buf = op.getBuffer();
        if (buf == null) return;

        if (buf.startsWith("/invoke ")) {
            String rest = buf.substring(8);
            if (!rest.contains(" ")) {
                op.setOffset(8);
                catalogCaps.keySet().stream().sorted()
                        .filter(c -> c.toLowerCase(Locale.ROOT).startsWith(rest.toLowerCase(Locale.ROOT)))
                        .forEach(op::addCompletionCandidate);
                return;
            }
        }
        if (buf.startsWith("/mode ")) {
            op.setOffset(6);
            String p = buf.substring(6).toLowerCase(Locale.ROOT);
            Stream.of("vi", "emacs").filter(m -> m.startsWith(p)).forEach(op::addCompletionCandidate);
            return;
        }
        if (buf.startsWith("/theme ")) {
            op.setOffset(7);
            String p = buf.substring(7).toLowerCase(Locale.ROOT);
            Stream.of("auto", "dark", "light").filter(t -> t.startsWith(p)).forEach(op::addCompletionCandidate);
            return;
        }
        if (buf.startsWith("/dashboard ")) {
            op.setOffset(11);
            String p = buf.substring(11).toLowerCase(Locale.ROOT);
            if ("open".startsWith(p)) op.addCompletionCandidate("open");
            return;
        }
        if (buf.startsWith("/") && !buf.contains(" ")) {
            op.setOffset(0);
            String p = buf.toLowerCase(Locale.ROOT);
            COMMANDS.stream().map(CmdMeta::name).filter(n -> n.startsWith(p)).forEach(op::addCompletionCandidate);
            Set<String> seen = new LinkedHashSet<>();
            COMMANDS.stream().map(CmdMeta::name).forEach(seen::add);
            if (slashCommands != null) for (SlashCommands.Spec s : slashCommands.specs()) {
                seen.add(s.name());
                seen.addAll(s.aliases());
            }
            seen.stream().filter(n -> n.startsWith(p)).forEach(op::addCompletionCandidate);
            return;
        }
        int at = buf.lastIndexOf('@');
        if (at >= 0 && (at == 0 || Character.isWhitespace(buf.charAt(at - 1)))) {
            String part = buf.substring(at + 1);
            if (!part.contains(" ")) {
                op.setOffset(at + 1);
                agentStatus.keySet().stream().sorted()
                        .filter(a -> a.toLowerCase(Locale.ROOT).startsWith(part.toLowerCase(Locale.ROOT)))
                        .forEach(op::addCompletionCandidate);
                return;
            }
        }
        int lastSpace = buf.lastIndexOf(' ');
        String token = lastSpace >= 0 ? buf.substring(lastSpace + 1) : buf;
        if (token.startsWith("workspace/") || buf.startsWith("/open ")) {
            int offset = token.startsWith("workspace/") ? lastSpace + 1 + "workspace/".length() : Math.max(0, lastSpace + 1);
            String prefix = token.startsWith("workspace/") ? token.substring("workspace/".length()) : token;
            op.setOffset(offset);
            completeWorkspaceFiles(prefix, op);
        }
    }

    void completeWorkspaceFiles(String prefix, CompleteOperation op) {
        if (!Files.isDirectory(Workspace.ROOT)) return;
        try (Stream<Path> walk = Files.walk(Workspace.ROOT, 3)) {
            walk.filter(Files::isRegularFile)
                    .map(p -> Workspace.ROOT.relativize(p).toString().replace('\\', '/'))
                    .filter(rel -> !rel.startsWith(".") && rel.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT)))
                    .sorted()
                    .limit(30)
                    .forEach(op::addCompletionCandidate);
        } catch (IOException ignored) {}
    }

    void handleInput(String raw) {
        if (raw == null) {
            shutdown(0);
            return;
        }
        boolean wasSecret = isAwaitingSecret();
        String line = raw.trim();

        if (!wasSecret && multilineMode.get()) {
            if (line.equals("\"\"\"") || line.equalsIgnoreCase("/send")) {
                multilineMode.set(false);
                String text = multilineDraft.toString().strip();
                multilineDraft.setLength(0);
                if (!text.isEmpty()) channel.inbound(CONVERSATION, OWNER, text, null);
                refreshStatusLine();
                requestNextLine();
                return;
            }
            if (line.equalsIgnoreCase("/cancel")) {
                multilineMode.set(false);
                multilineDraft.setLength(0);
                emitBlock(theme.warn(Channel.say("Multiline draft cancelled.", "Rascunho multilinha cancelado.")));
                refreshStatusLine();
                requestNextLine();
                return;
            }
            if (!multilineDraft.isEmpty()) multilineDraft.append('\n');
            multilineDraft.append(raw);
            requestNextLine();
            return;
        }

        if (!wasSecret && line.equals("\"\"\"")) {
            multilineMode.set(true);
            multilineDraft.setLength(0);
            emitBlock(theme.muted(Channel.say("Multiline mode on — end with \"\"\" or /send (/cancel to give up).", "Modo multilinha ativo — finalize com \"\"\" ou /send (/cancel para cancelar).")));
            requestNextLine();
            return;
        }

        if (!wasSecret && line.startsWith("/") && handleSlashCommand(line)) {
            refreshStatusLine();
            requestNextLine();
            return;
        }

        if (!line.isEmpty() || wasSecret) {
            channel.inbound(CONVERSATION, OWNER, raw, null);
        }
        refreshStatusLine();
        requestNextLine();
    }

    boolean handleSlashCommand(String line) {
        String[] parts = line.split("\\s+", 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].trim() : "";

        switch (cmd) {
            case "/quit", "/exit" -> {
                emitBlock(theme.muted(Channel.say("Closing the Kiwi Console. See you!", "Encerrando Kiwi Console. Até logo!")));
                shutdown(0);
                return true;
            }
            case "/multiline" -> {
                multilineMode.set(true);
                multilineDraft.setLength(0);
                emitBlock(theme.muted(Channel.say("Multiline mode on — end with \"\"\" or /send (/cancel to give up).", "Modo multilinha ativo — finalize com \"\"\" ou /send (/cancel para cancelar).")));
                return true;
            }
            case "/mode" -> {
                if ("emacs".equalsIgnoreCase(arg)) editMode = EditMode.Mode.EMACS;
                else if ("vi".equalsIgnoreCase(arg)) editMode = EditMode.Mode.VI;
                else if (arg.isEmpty()) editMode = (editMode == EditMode.Mode.VI) ? EditMode.Mode.EMACS : EditMode.Mode.VI;
                else {
                    emitBlock(theme.warn(Channel.say("Usage: /mode <vi|emacs>", "Uso: /mode <vi|emacs>")));
                    return true;
                }
                emitBlock(theme.ok(Channel.say("Editing mode changed to ", "Modo de edição alterado para ") + editMode.name() + "."));
                return true;
            }
            case "/theme" -> {
                if ("dark".equalsIgnoreCase(arg)) theme.mode = ConsoleTheme.ThemeMode.DARK;
                else if ("light".equalsIgnoreCase(arg)) theme.mode = ConsoleTheme.ThemeMode.LIGHT;
                else if ("auto".equalsIgnoreCase(arg) || arg.isEmpty()) theme.mode = ConsoleTheme.ThemeMode.AUTO;
                else {
                    emitBlock(theme.warn(Channel.say("Usage: /theme <auto|dark|light>", "Uso: /theme <auto|dark|light>")));
                    return true;
                }
                emitBlock(theme.ok(Channel.say("Theme set: ", "Tema ajustado: ") + theme.mode.name()
                        + Channel.say(" (active: ", " (ativo: ") + (theme.isDark() ? "DARK" : "LIGHT") + ")."));
                return true;
            }
            case "/history" -> {
                printHistory(arg);
                return true;
            }
            case "/clear" -> {
                if (connection != null) {
                    connection.put(Capability.clear_screen);
                    printBanner(connection);
                }
                return true;
            }
            case "/help" -> { printHelp(); return true; }
            case "/status" -> { printStatus(); return true; }
            case "/agents" -> { printAgents(); return true; }
            case "/tools" -> { printTools(); return true; }
            case "/workflows" -> { printWorkflows(); return true; }
            case "/budget" -> { queryAndPrint("budget.status", Map.of(), Channel.say("Budget (budget.status)", "Orçamento (budget.status)")); return true; }
            case "/invoke" -> { handleInvoke(arg); return true; }
            case "/dashboard" -> { handleDashboard(arg); return true; }
            default -> {
                return false;
            }
        }
    }

    int termWidth() {
        return connection != null ? Math.max(50, connection.size().getWidth()) : 90;
    }

    void printHelp() {
        List<List<String>> rows = COMMANDS.stream()
                .map(c -> List.of(theme.accent(c.usage), c.desc))
                .toList();
        Set<String> shown = new LinkedHashSet<>();
        List<List<String>> rows = new ArrayList<>();
        for (CmdMeta c : COMMANDS) {
            shown.add(c.name);
            rows.add(List.of(theme.accent(c.usage), c.desc));
        }
        if (slashCommands != null) {
            for (SlashCommands.Spec s : slashCommands.specs()) {
                if (shown.add(s.name())) rows.add(List.of(theme.accent(s.usage(Channel.pt)), s.desc(Channel.pt)));
            }
        }
        String tbl = theme.table(List.of(Channel.say("Command", "Comando"), Channel.say("Description", "Descrição")), rows, termWidth());
        emitBlock("\n" + theme.bold(Channel.say("Kiwi Console commands", "Comandos do Kiwi Console")) + "\n" + tbl + "\n"
                + theme.muted(Channel.say("Tip: use @agent to address a request, Tab to complete, Ctrl+R for fuzzy search and \"\"\" for several lines.", "Dica: Use @agente para direcionar pedidos, Tab para autocompletar, Ctrl+R para busca fuzzy e \"\"\" para multilinha.")) + "\n");
    }

    void ensureCatalogLoaded() {
        if (!catalogCaps.isEmpty()) return;
        try { requestCatalogAsync().get(1500, TimeUnit.MILLISECONDS); }
        catch (Exception ignored) {}
    }

    void printStatus() {
        ensureCatalogLoaded();
        long busy = agentStatus.values().stream().filter(s -> !"IDLE".equals(s)).count();
        String dash = dashboardUrl();
        List<String> lines = List.of(
                theme.muted(Channel.say("Session:      ", "Sessão:       ")) + theme.bold(channel.session(CONVERSATION)),
                theme.muted(Channel.say("Edit/Theme:   ", "Edição/Tema:  ")) + editMode.name() + " · " + theme.mode.name() + " (" + (theme.isDark() ? "DARK" : "LIGHT") + ")",
                theme.muted(Channel.say("Agents:       ", "Agentes:      ")) + busy + Channel.say(" active / ", " ativos / ") + agentStatus.size() + Channel.say(" known", " conhecidos"),
                theme.muted("Capabilities: ") + catalogCaps.size() + Channel.say(" registered", " registradas"),
                theme.muted("Workflows:    ") + activeWorkflows.size() + Channel.say(" running", " em execução"),
                theme.muted("Dashboard:    ") + theme.link(dash, dash)
        );
        emitBlock("\n" + theme.box(Channel.say("System status", "Status do Sistema"), lines, termWidth()) + "\n");
    }

    void printAgents() {
        ensureCatalogLoaded();
        if (agentStatus.isEmpty()) {
            emitBlock(theme.muted(Channel.say("No agent in the catalog.", "Nenhum agente no catálogo.")));
            return;
        }
        List<List<String>> rows = agentStatus.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> {
                    String st = e.getValue();
                    String styled = "IDLE".equals(st) ? theme.ok(st) : theme.warn(st);
                    long capCount = catalogCaps.values().stream().filter(c -> e.getKey().equals(c.provider)).count();
                    return List.of(theme.agent("@" + e.getKey()), styled, String.valueOf(capCount));
                }).toList();
        emitBlock("\n" + theme.table(List.of(Channel.say("Agent", "Agente"), Channel.say("State", "Estado"), "Capabilities"), rows, termWidth()) + "\n");
    }

    void printTools() {
        ensureCatalogLoaded();
        if (catalogCaps.isEmpty()) {
            emitBlock(theme.muted(Channel.say("The catalog is empty right now.", "Catálogo vazio no momento.")));
            return;
        }
        List<List<String>> rows = catalogCaps.values().stream()
                .sorted(Comparator.comparing(CapInfo::provider).thenComparing(CapInfo::name))
                .map(c -> List.of(theme.tool(c.name), c.provider, c.type, c.description))
                .toList();
        emitBlock("\n" + theme.table(List.of("Capability", "Provider", Channel.say("Type", "Tipo"), Channel.say("Description", "Descrição")), rows, termWidth()) + "\n");
    }

    void printWorkflows() {
        if (!activeWorkflows.isEmpty()) {
            List<List<String>> rows = activeWorkflows.entrySet().stream()
                    .map(e -> List.of(e.getKey(), theme.warn(e.getValue()))).toList();
            emitBlock("\n" + theme.table(List.of("Workflow ID", Channel.say("State", "Estado")), rows, termWidth()));
        }
        queryAndPrint("system.workflow.status", Map.of(), Channel.say("Workflows in the kernel", "Workflows no Kernel"));
    }

    void handleInvoke(String arg) {
        if (arg.isEmpty()) {
            emitBlock(theme.warn(Channel.say("Usage: /invoke <capability> [json]", "Uso: /invoke <capability> [json]")));
            return;
        }
        String[] parts = arg.split("\\s+", 2);
        String cap = parts[0];
        String jsonStr = parts.length > 1 ? parts[1].trim() : "{}";
        Object input;
        try {
            input = KernelEvent.MAPPER.readValue(jsonStr, Object.class);
        } catch (Exception e) {
            emitBlock(theme.err(Channel.say("Invalid JSON: ", "JSON inválido: ") + e.getMessage()));
            return;
        }
        queryAndPrint(cap, input, Channel.say("Result: ", "Resultado: ") + cap);
    }

    void queryAndPrint(String cap, Object input, String title) {
        emitBlock(theme.muted(Channel.say("Asking ", "Consultando ") + cap + "..."));
        invokeBusAsync(cap, input, 15_000).thenAccept(ev -> {
            if (ev == null) {
                emitBlock(theme.warn(Channel.say("Timed out waiting for ", "Timeout aguardando ") + cap + "."));
                return;
            }
            String formatted = prettyJson(ev.payload());
            if ("capability.error".equals(ev.type())) {
                emitBlock("\n" + theme.err("✗ " + title) + "\n" + indentBlock(formatted, 2) + "\n");
            } else {
                emitBlock("\n" + theme.ok("✓ " + title) + "\n" + indentBlock(formatted, 2) + "\n");
            }
        });
    }

    void handleDashboard(String arg) {
        String url = dashboardUrl();
        emitBlock(theme.muted("Dashboard Kiwi: ") + theme.link(url, url));
        if ("open".equalsIgnoreCase(arg)) {
            try {
                if (java.awt.Desktop.isDesktopSupported()) {
                    java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
                }
            } catch (Exception e) {
                emitBlock(theme.warn(Channel.say("Could not open the browser: ", "Não foi possível abrir o navegador automaticamente: ") + e.getMessage()));
            }
        }
    }

    static String prettyJson(String raw) {
        if (raw == null) return "";
        try {
            JsonNode root = KernelEvent.MAPPER.readTree(raw);
            if (root.isObject() && root.has("result") && root.get("result").isTextual()) {
                String inner = root.get("result").asText();
                try {
                    Object parsed = KernelEvent.MAPPER.readValue(inner, Object.class);
                    return KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(parsed);
                } catch (Exception ignored) {
                    return inner;
                }
            }
            return KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (Exception e) {
            return raw;
        }
    }

    void printHistory(String filter) {
        if (fileHistory == null) return;
        String q = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
        List<int[]> all = fileHistory.getAll();
        List<String> lines = new ArrayList<>();
        int start = Math.max(0, all.size() - 25);
        for (int i = start; i < all.size(); i++) {
            int[] cp = all.get(i);
            String s = new String(cp, 0, cp.length);
            if (q.isEmpty() || s.toLowerCase(Locale.ROOT).contains(q)) {
                lines.add(theme.muted(String.format("%4d ", i + 1)) + s);
            }
        }
        emitBlock(lines.isEmpty() ? theme.muted(Channel.say("No entries in the history.", "Sem entradas no histórico.")) : String.join("\n", lines));
    }

    void handleSignal(Signal sig) {
        if (sig == Signal.INT) {
            if (isAwaitingSecret()) {
                channel.inbound(CONVERSATION, OWNER, "/cancel", null);
                refreshStatusLine();
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastSigIntMs < 1500) {
                emitBlock("\n" + theme.muted(Channel.say("Closing...", "Encerrando...")));
                shutdown(0);
            } else {
                lastSigIntMs = now;
                emitBlock("\n" + theme.warn(Channel.say("Press Ctrl+C again to leave, or type /quit", "Pressione Ctrl+C novamente para sair, ou digite /quit")));
            }
        } else if (sig == Signal.EOF) {
            shutdown(0);
        }
    }

    // ── Thinking Spinner & Pinned StatusLine ──

    void startThinking(String status) {
        thinkingStatus = (status == null || status.isBlank()) ? Channel.say("Working...", "Trabalhando...") : status;
        if (thinkingStartMs == 0L) thinkingStartMs = System.currentTimeMillis();
        refreshStatusLine();
        if (spinnerThread == null || !spinnerThread.isAlive()) {
            spinnerThread = Thread.ofVirtual().name("kiwi-spinner").start(() -> {
                int idx = 0;
                while (thinkingStatus != null && !closing.get()) {
                    renderStatusLine(SPINNER[idx++ % SPINNER.length]);
                    try { Thread.sleep(220); }
                    catch (InterruptedException e) { break; }
                }
                renderStatusLine(null);
            });
        }
    }

    void stopThinking() {
        thinkingStatus = null;
        thinkingStartMs = 0L;
        activeToolCall = null;
    }

    void refreshStatusLine() {
        renderStatusLine(thinkingStatus != null ? SPINNER[0] : null);
    }

    synchronized void renderStatusLine(String spin) {
        StatusLine sl = this.statusLine;
        TerminalConnection tc = this.connection;
        if (sl == null || tc == null || closing.get()) return;
        try {
            int w = Math.max(40, tc.size().getWidth());
            long busyAgents = agentStatus.values().stream().filter(s -> !"IDLE".equals(s)).count();
            StringBuilder msg = new StringBuilder();
            msg.append(Channel.say(" ● kiwi  session ", " ● kiwi  sessão ")).append(channel.session(CONVERSATION));
            if (spin != null && thinkingStatus != null) {
                long sec = Math.max(0, (System.currentTimeMillis() - thinkingStartMs) / 1000);
                msg.append("  |  ").append(spin).append(" ").append(thinkingStatus).append(" (").append(sec).append("s)");
            } else {
                msg.append(Channel.say("  |  agents: ", "  |  agentes: ")).append(busyAgents).append("/").append(agentStatus.size());
            }
            if (activeToolCall != null) msg.append("  |  tool: ").append(activeToolCall);
            if (!activeWorkflows.isEmpty()) msg.append("  |  workflows: ").append(activeWorkflows.size());
            msg.append("  |  caps: ").append(catalogCaps.size());
            msg.append("  |  ").append(editMode.name()).append(" · Tab · Ctrl+R");
            sl.setMessage(theme.statusLineStyle(msg.toString(), w));
        } catch (Throwable ignored) {}
    }

    void runFallbackLoop() {
        theme.colorEnabled = false;
        try (var reader = new BufferedReader(new InputStreamReader(System.in))) {
            System.out.println("Kiwi Console (non-interactive) — /help · /status · /reset · /quit");
            System.out.print("> ");
            System.out.flush();
            for (String raw; (raw = reader.readLine()) != null; ) {
                boolean wasSecret = isAwaitingSecret();
                String line = raw.trim();
                if (!wasSecret && line.startsWith("/") && handleSlashCommand(line)) {
                    System.out.print("> ");
                    System.out.flush();
                    continue;
                }
                if (!line.isEmpty() || wasSecret) channel.inbound(CONVERSATION, OWNER, raw, null);
                System.out.print("> ");
                System.out.flush();
            }
        } catch (Exception e) {
            System.err.println("[CONSOLE] Fallback input error: " + e.getMessage());
        }
    }

    void printBanner(TerminalConnection conn) {
        int w = Math.max(50, conn.size().getWidth());
        String dashUrl = dashboardUrl();
        List<String> lines = List.of(
                theme.accent(theme.bold("Kiwi Console · Æsh")) + "  " + theme.muted(Channel.say("mode ", "modo ") + editMode.name() + Channel.say(" · theme ", " · tema ") + (theme.isDark() ? "DARK" : "LIGHT")),
                theme.muted(Channel.say("Commands: ", "Comandos: ")) + "/help · /status · /agents · /tools · /invoke · /quit",
                theme.muted(Channel.say("Shortcuts: ", "Atalhos:  ")) + Channel.say("Tab complete · Ctrl+R fuzzy search · Esc Vi mode · \"\"\" several lines", "Tab completar · Ctrl+R busca fuzzy · Esc modo Vi · \"\"\" multilinha"),
                theme.muted("Web UI:   ") + theme.link(dashUrl, dashUrl)
        );
        conn.write(theme.box("MK8 · Kiwi", lines, w) + "\n\n");
    }

    String renderNotice(String text) {
        if (text == null) return "";
        String clean = ConsoleTheme.sanitize(text, true);
        if (clean.startsWith("⚠️")) return theme.err(clean);
        if (clean.startsWith("🔔")) return theme.warn(clean);
        if (clean.startsWith("🔐")) return theme.warn(clean);
        if (clean.startsWith("✅")) return theme.ok(clean);
        return theme.accent("• ") + clean;
    }

    synchronized void emitBlock(String msg) {
        String out = msg.endsWith("\n") ? msg : msg + "\n";
        TerminalConnection tc = this.connection;
        if (tc != null && tc.isInteractive()) {
            try {
                if (tc.terminal().supportsSynchronizedOutput()) tc.terminal().enableSynchronizedOutput();
                if (tc.reading()) tc.printAbove(out);
                else tc.write(out);
            } finally {
                try {
                    if (tc.terminal().supportsSynchronizedOutput()) tc.terminal().disableSynchronizedOutput();
                } catch (Throwable ignored) {}
            }
        } else {
            System.out.print(out);
            System.out.flush();
        }
    }

    static String indentBlock(String text, int spaces) {
        if (text == null) return "";
        String pad = " ".repeat(spaces);
        return pad + text.replace("\n", "\n" + pad);
    }

    static String fmtMs(long ms) {
        return ms < 1000 ? ms + "ms" : String.format(Locale.US, "%.1fs", ms / 1000.0);
    }

    static String shortId(String id) {
        return id.length() <= 14 ? id : id.substring(0, 12) + "…";
    }

    static String dashboardUrl() {
        String host = Optional.ofNullable(System.getenv("MK8_DASHBOARD_HOST")).filter(h -> !h.isBlank()).orElse("127.0.0.1");
        String port = Optional.ofNullable(System.getenv("MK8_DASHBOARD_PORT")).filter(p -> p.matches("\\d+")).orElse("8080");
        return "http://" + host + ":" + port + "/";
    }

    void shutdown(int code) {
        if (!closing.compareAndSet(false, true)) return;
        stopThinking();
        try { if (statusLine != null) statusLine.close(); } catch (Exception ignored) {}
        try { if (fileHistory != null) fileHistory.stop(); } catch (Exception ignored) {}
        try { if (connection != null) connection.close(); } catch (Exception ignored) {}
        System.exit(code);
    }
}
