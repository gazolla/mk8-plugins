// Shared helper — included via //SOURCES by Kiwi channel plugins (console, telegram, discord, …).
// No JBang header (not an entry point). Depends only on KernelEvent + PluginBase (provided by the
// including plugin's //SOURCES).
//
// Generic, declarative slash-command runner (zero plugin-domain coupling, zero hardcoded commands):
// each channel's plugin.json declares "config.commands" — a list of {name, aliases, capability,
// capabilities, argField, argType, defaultInput, usage: {en, pt}, desc: {en, pt}}.
//
// When a user sends "/cmd [arg]", SlashCommands invokes the configured capability on the bus with
// the conversation's sessionId (so AccessInterceptor enforces "guarded": true automatically),
// correlates the async capability.result / capability.error, and formats a concise response.

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

public final class SlashCommands implements Channel.CommandHandler {

    public record Spec(
            String name,
            List<String> aliases,
            String capability,
            List<String> capabilities,
            String argField,
            String argType,
            Map<String, Object> defaultInput,
            String usageEn,
            String usagePt,
            String descEn,
            String descPt) {
        public String usage(boolean pt) { return pt && !usagePt.isBlank() ? usagePt : (!usageEn.isBlank() ? usageEn : name); }
        public String desc(boolean pt)  { return pt && !descPt.isBlank() ? descPt : descEn; }
    }

    private record Pending(String conversation, Spec spec, long createdAt,
                           int expected, Map<String, JsonNode> results, List<String> errors) {}

    private final String sourceId;
    private final Supplier<OutputStream> bus;
    private final BiConsumer<String, String> reply;
    private final Supplier<String> dashboardUrl;
    private final List<Spec> specs;
    private final Map<String, Spec> byTrigger;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public SlashCommands(String sourceId, Supplier<OutputStream> bus, BiConsumer<String, String> reply,
                         Supplier<String> dashboardUrl, JsonNode commandsNode) {
        this.sourceId = sourceId;
        this.bus = bus;
        this.reply = reply;
        this.dashboardUrl = dashboardUrl;
        this.specs = parse(commandsNode);
        Map<String, Spec> idx = new LinkedHashMap<>();
        for (Spec s : specs) {
            idx.put(s.name().toLowerCase(Locale.ROOT), s);
            for (String a : s.aliases()) idx.put(a.toLowerCase(Locale.ROOT), s);
        }
        this.byTrigger = Collections.unmodifiableMap(idx);
    }

    public List<Spec> specs() { return specs; }

    public boolean handles(String trigger) {
        return trigger != null && byTrigger.containsKey(trigger.toLowerCase(Locale.ROOT));
    }

    public String helpLines(boolean pt) {
        if (specs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Spec s : specs) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append(s.usage(pt)).append(" — ").append(s.desc(pt));
        }
        return sb.toString();
    }

    /**
     * Dispatches a configured slash command. Returns true if handled, false if unknown.
     */
    public boolean dispatch(String cmd, String arg, String conversation, String sessionId, boolean pt) {
        Spec spec = cmd == null ? null : byTrigger.get(cmd.toLowerCase(Locale.ROOT));
        if (spec == null) return false;

        if ("dashboard".equals(spec.argType())) {
            String url = dashboardUrl != null ? dashboardUrl.get() : "";
            reply.accept(conversation, url == null || url.isBlank()
                    ? (pt ? "Dashboard não configurado." : "Dashboard is not configured.")
                    : "🌐 Dashboard: " + url);
            return true;
        }

        List<String> caps = !spec.capabilities().isEmpty() ? spec.capabilities()
                : (spec.capability() != null && !spec.capability().isBlank() ? List.of(spec.capability()) : List.of());
        if (caps.isEmpty()) return false;

        Map<String, Object> input;
        try {
            input = buildInput(spec, arg == null ? "" : arg.strip(), pt);
        } catch (IllegalArgumentException e) {
            reply.accept(conversation, "⚠️ " + e.getMessage());
            return true;
        }

        evictStale();
        if (caps.size() == 1) {
            String corr = "cmd-" + UUID.randomUUID().toString().substring(0, 8);
            pending.put(corr, new Pending(conversation, spec, System.currentTimeMillis(), 1, new LinkedHashMap<>(), new ArrayList<>()));
            publishInvoke(caps.getFirst(), input, corr, sessionId);
        } else {
            Pending group = new Pending(conversation, spec, System.currentTimeMillis(), caps.size(),
                    Collections.synchronizedMap(new LinkedHashMap<>()), Collections.synchronizedList(new ArrayList<>()));
            for (String c : caps) {
                String corr = "cmd-" + UUID.randomUUID().toString().substring(0, 8);
                pending.put(corr, group);
                publishInvoke(c, input, corr, sessionId);
            }
        }
        return true;
    }

    /** Handles capability.result / capability.error for pending slash commands. */
    public boolean handleEvent(KernelEvent ev, boolean pt) {
        if (ev == null || ev.correlationId() == null) return false;
        if (!"capability.result".equals(ev.type()) && !"capability.error".equals(ev.type())) return false;
        Pending p = pending.remove(ev.correlationId());
        if (p == null) return false;

        JsonNode payload = tree(ev.payload());
        synchronized (p) {
            if ("capability.error".equals(ev.type())) {
                String err = payload.path("error").asText(payload.path("message").asText(ev.payload()));
                p.errors().add(err == null ? "unknown error" : err);
            } else {
                String key = payload.path("capability").asText("result" + p.results().size());
                JsonNode res = payload.has("result") ? payload.path("result") : payload;
                p.results().put(key, res);
            }
            if (p.results().size() + p.errors().size() < p.expected()) return true;
        }
        reply.accept(p.conversation(), formatOutcome(p, pt));
        return true;
    }

    // ── Input mapping ────────────────────────────────────────────────────────

    static Map<String, Object> buildInput(Spec spec, String arg, boolean pt) {
        Map<String, Object> in = new LinkedHashMap<>(spec.defaultInput());
        String type = spec.argType();
        if (type == null || type.isBlank() || "string".equals(type)) {
            if (!arg.isEmpty() && spec.argField() != null && !spec.argField().isBlank()) in.put(spec.argField(), arg);
            return in;
        }
        if (type.startsWith("flag:")) {
            String word = type.substring(5).toLowerCase(Locale.ROOT);
            if (!arg.isEmpty() && (arg.equalsIgnoreCase(word) || arg.equalsIgnoreCase("forcar") || arg.equalsIgnoreCase("forçar") || arg.equalsIgnoreCase("--" + word))) {
                in.put(spec.argField(), true);
            }
            return in;
        }
        if (type.startsWith("words:")) {
            String[] fields = type.substring(6).split(",");
            if (arg.isEmpty()) {
                throw new IllegalArgumentException(pt ? "Uso: " + spec.usage(true) : "Usage: " + spec.usage(false));
            }
            String[] tokens = arg.split("\\s+", fields.length);
            for (int i = 0; i < Math.min(fields.length, tokens.length); i++) {
                String f = fields[i].strip(), v = tokens[i].strip();
                if (f.isEmpty() || v.isEmpty()) continue;
                if (v.matches("\\d{1,6}")) in.put(f, Integer.parseInt(v));
                else in.put(f, v);
            }
            return in;
        }
        if ("incident".equals(type)) {
            if (arg.isEmpty() || arg.equalsIgnoreCase("open") || arg.equalsIgnoreCase("abertos")) in.put("open", true);
            else if (arg.startsWith("#") || arg.matches("\\d+")) in.put("id", arg.startsWith("#") ? arg : "#" + arg);
            else in.put("source", arg);
            return in;
        }
        return in;
    }

    // ── Formatting ───────────────────────────────────────────────────────────

    String formatOutcome(Pending p, boolean pt) {
        if (p.results().isEmpty() && !p.errors().isEmpty()) {
            return formatError(p.errors().getFirst(), pt);
        }
        if (p.expected() > 1) {
            StringBuilder sb = new StringBuilder();
            p.results().forEach((k, v) -> {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(formatNode(v, pt));
            });
            if (dashboardUrl != null) {
                String url = dashboardUrl.get();
                if (url != null && !url.isBlank()) sb.append("\n\n🌐 Dashboard: ").append(url);
            }
            return sb.toString();
        }
        JsonNode only = p.results().values().iterator().next();
        return formatNode(only, pt);
    }

    static String formatError(String err, boolean pt) {
        String low = err.toLowerCase(Locale.ROOT);
        if (low.contains("no provider") || low.contains("not found") || low.contains("unknown capability") || low.contains("unregistered")) {
            return pt ? "ℹ️ Este comando requer um plugin que não está instalado nesta receita."
                      : "ℹ️ This command requires a plugin that is not installed in this recipe.";
        }
        if (low.contains("denied") || low.contains("guarded") || low.contains("access") || low.contains("revoked") || low.contains("policy")) {
            return "🔒 " + err;
        }
        return "⚠️ " + err;
    }

    static String formatNode(JsonNode n, boolean pt) {
        if (n == null || n.isNull() || n.isMissingNode()) return pt ? "(vazio)" : "(empty)";
        if (n.isTextual()) return n.asText();
        for (String key : List.of("summary", "message", "output", "text")) {
            if (n.has(key) && n.path(key).isTextual() && !n.path(key).asText().isBlank()) {
                return n.path(key).asText();
            }
        }
        if (n.isArray()) {
            if (n.isEmpty()) return pt ? "(nenhum item)" : "(none)";
            StringBuilder sb = new StringBuilder();
            int i = 0;
            for (JsonNode item : n) {
                if (i++ >= 25) { sb.append("\n… (+").append(n.size() - 25).append(")"); break; }
                if (!sb.isEmpty()) sb.append('\n');
                sb.append("• ").append(compactItem(item));
            }
            return sb.toString();
        }
        if (n.isObject()) {
            StringBuilder sb = new StringBuilder();
            n.fields().forEachRemaining(e -> {
                JsonNode v = e.getValue();
                if (v.isNull() || (v.isTextual() && v.asText().isBlank())) return;
                if (!sb.isEmpty()) sb.append('\n');
                if (v.isArray()) {
                    sb.append(e.getKey()).append(" (").append(v.size()).append("):");
                    int i = 0;
                    for (JsonNode item : v) {
                        if (i++ >= 15) { sb.append("\n  … (+").append(v.size() - 15).append(")"); break; }
                        sb.append("\n  • ").append(compactItem(item));
                    }
                } else if (v.isObject()) {
                    sb.append(e.getKey()).append(": ").append(compactItem(v));
                } else {
                    sb.append(e.getKey()).append(": ").append(v.asText());
                }
            });
            return sb.isEmpty() ? (pt ? "(vazio)" : "(empty)") : sb.toString();
        }
        return n.asText();
    }

    private static String compactItem(JsonNode item) {
        if (item.isValueNode()) return item.asText();
        if (item.isObject()) {
            List<String> parts = new ArrayList<>();
            item.fields().forEachRemaining(e -> {
                if (parts.size() < 5 && !e.getValue().isNull() && !e.getValue().isContainerNode()) {
                    String val = e.getValue().asText();
                    if (!val.isBlank()) parts.add(e.getKey() + "=" + (val.length() > 80 ? val.substring(0, 80) + "…" : val));
                }
            });
            if (!parts.isEmpty()) return String.join(" · ", parts);
        }
        String raw = item.toString();
        return raw.length() > 160 ? raw.substring(0, 160) + "…" : raw;
    }

    // ── Config parsing & bus helper ──────────────────────────────────────────

    public static List<Spec> parse(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<Spec> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String name = n.path("name").asText("").strip();
            if (!name.startsWith("/")) continue;
            List<String> aliases = new ArrayList<>();
            n.path("aliases").forEach(a -> { String s = a.asText("").strip(); if (s.startsWith("/")) aliases.add(s); });
            List<String> caps = new ArrayList<>();
            n.path("capabilities").forEach(c -> { String s = c.asText("").strip(); if (!s.isEmpty()) caps.add(s); });
            Map<String, Object> defIn = new LinkedHashMap<>();
            if (n.path("defaultInput").isObject()) {
                n.path("defaultInput").fields().forEachRemaining(e -> defIn.put(e.getKey(), jsonToJava(e.getValue())));
            }
            out.add(new Spec(
                    name, List.copyOf(aliases),
                    n.path("capability").asText("").strip(),
                    List.copyOf(caps),
                    n.path("argField").asText("").strip(),
                    n.path("argType").asText("").strip(),
                    Collections.unmodifiableMap(defIn),
                    n.path("usage").path("en").asText(name),
                    n.path("usage").path("pt").asText(name),
                    n.path("desc").path("en").asText(""),
                    n.path("desc").path("pt").asText("")));
        }
        return List.copyOf(out);
    }

    private static Object jsonToJava(JsonNode v) {
        if (v.isBoolean()) return v.asBoolean();
        if (v.isInt()) return v.asInt();
        if (v.isLong()) return v.asLong();
        if (v.isNumber()) return v.asDouble();
        return v.asText();
    }

    private void publishInvoke(String capability, Map<String, Object> input, String corr, String sessionId) {
        OutputStream out = bus.get();
        if (out == null) return;
        try {
            String payload = KernelEvent.MAPPER.writeValueAsString(Map.of("name", capability, "input", input));
            PluginBase.publishSafe(KernelEvent.withCorrelation("capability.invoke", payload, sourceId, corr, sessionId), out);
        } catch (Exception ignored) {}
    }

    private void evictStale() {
        long cutoff = System.currentTimeMillis() - 120_000L;
        pending.entrySet().removeIf(e -> e.getValue().createdAt() < cutoff);
    }

    private static JsonNode tree(String payload) {
        try { return payload == null ? KernelEvent.MAPPER.createObjectNode() : KernelEvent.MAPPER.readTree(payload); }
        catch (Exception e) { return KernelEvent.MAPPER.createObjectNode(); }
    }
}
