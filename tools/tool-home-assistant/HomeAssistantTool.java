///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/SecretClient.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * HomeAssistantTool (tool-home-assistant) — REST API integration for Home Assistant.
 *
 * Security & fail-safe rules:
 *   - HA_BASE_URL comes exclusively from envFrom / plugin.json config (never from LLM input).
 *   - HA_ACCESS_TOKEN comes from the vault (house key, admin only).
 *   - tool.ha.states: read-only entity/sensor inspection.
 *   - tool.ha.call: restricted to config.safeDomains; tagged "external" so children/guests are blocked.
 *   - tool.ha.critical: guarded=true, sensitive=true; restricted to config.criticalDomains.
 */
public class HomeAssistantTool {

    static final String SOURCE = "tool-home-assistant";
    static final Pattern IDENT = Pattern.compile("[a-z0-9_]{1,64}");
    static final Pattern ENTITY = Pattern.compile("[a-z0-9_]{1,64}\\.[a-z0-9_]{1,128}");

    static volatile String baseUrl = "";
    static volatile int timeoutSeconds = 10;
    static volatile int maxEntities = 100;
    static volatile Set<String> safeDomains = Set.of("light", "switch", "climate", "scene", "fan", "media_player", "script", "input_boolean");
    static volatile Set<String> criticalDomains = Set.of("lock", "alarm_control_panel", "cover");
    static volatile Supplier<String> tokenSupplier = () -> SecretClient.resolve("HA_ACCESS_TOKEN");

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        configure(PluginConfig.load("plugin.json").raw().path("config"));
        String envUrl = System.getenv("HA_BASE_URL");
        if (envUrl != null && !envUrl.isBlank()) baseUrl = envUrl.strip();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, HomeAssistantTool::handle);
    }

    static void configure(JsonNode cfg) {
        if (cfg == null || !cfg.isObject()) return;
        if (!cfg.path("baseUrl").asText("").isBlank()) baseUrl = cfg.path("baseUrl").asText().strip();
        if (cfg.hasNonNull("timeoutSeconds")) {
            int t = cfg.path("timeoutSeconds").asInt(-1);
            if (t <= 0) throw new IllegalArgumentException("config.timeoutSeconds must be > 0");
            timeoutSeconds = t;
        }
        if (cfg.hasNonNull("maxEntities")) {
            int m = cfg.path("maxEntities").asInt(-1);
            if (m <= 0) throw new IllegalArgumentException("config.maxEntities must be > 0");
            maxEntities = m;
        }
        if (cfg.path("safeDomains").isArray()) safeDomains = readSet(cfg.path("safeDomains"), "safeDomains");
        if (cfg.path("criticalDomains").isArray()) criticalDomains = readSet(cfg.path("criticalDomains"), "criticalDomains");
    }

    static Set<String> readSet(JsonNode arr, String name) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode n : arr) {
            String d = n.asText("").strip().toLowerCase(Locale.ROOT);
            if (!IDENT.matcher(d).matches()) throw new IllegalArgumentException("invalid domain in config." + name + ": " + d);
            out.add(d);
        }
        return Set.copyOf(out);
    }

    static String requireBaseUrl() {
        String u = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
        if (u.isEmpty())
            throw new IllegalStateException("HA_BASE_URL is not configured: set HA_BASE_URL (e.g. http://homeassistant.local:8123)");
        URI uri;
        try { uri = URI.create(u); }
        catch (Exception e) { throw new IllegalStateException("HA_BASE_URL is invalid: " + u); }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) || uri.getHost() == null)
            throw new IllegalStateException("HA_BASE_URL must be an http:// or https:// URL with a host");
        return u;
    }

    static String requireToken() {
        String t = tokenSupplier.get();
        if (t == null || t.isBlank())
            throw new IllegalStateException("secret HA_ACCESS_TOKEN is not set: ask an admin to store a Home Assistant Long-Lived Access Token in the vault");
        return t.strip();
    }

    static String requireIdent(String raw, String field) {
        String v = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (!IDENT.matcher(v).matches()) throw new IllegalArgumentException(field + " must match [a-z0-9_]+");
        return v;
    }

    static String requireEntity(String raw) {
        String v = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (!ENTITY.matcher(v).matches()) throw new IllegalArgumentException("entityId must look like '<domain>.<name>' (e.g. light.sala)");
        return v;
    }

    // ══ Dispatch ═════════════════════════════════════════════════════════════

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!ev.type().startsWith("capability.tool.ha.")) return;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(ev.payload());
            Object res = dispatch(ev.type(), payload.path("input"));
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("result", res)),
                    SOURCE, ev.correlationId(), ev.sessionId()), out);
        } catch (Exception e) {
            PluginBase.publish(KernelEvent.withCorrelation("capability.error",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage()))),
                    SOURCE, ev.correlationId(), ev.sessionId()), out);
        }
    }

    static Object dispatch(String type, JsonNode in) throws Exception {
        return switch (type) {
            case "capability.tool.ha.states"   -> states(in);
            case "capability.tool.ha.call"     -> callService(in, false);
            case "capability.tool.ha.critical" -> callService(in, true);
            default -> throw new IllegalArgumentException("unknown capability " + type);
        };
    }

    static Map<String, Object> states(JsonNode in) throws Exception {
        String base = requireBaseUrl();
        String token = requireToken();
        String entityId = in.path("entityId").asText("").strip();
        String domain = in.path("domain").asText("").strip().toLowerCase(Locale.ROOT);
        String query = in.path("query").asText("").strip().toLowerCase(Locale.ROOT);
        int limit = Math.max(1, Math.min(maxEntities, in.path("limit").asInt(30)));

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(timeoutSeconds)).build();
        String path = entityId.isEmpty() ? "/api/states" : "/api/states/" + requireEntity(entityId);
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 401 || resp.statusCode() == 403)
            throw new IllegalStateException("Home Assistant refused HA_ACCESS_TOKEN (HTTP " + resp.statusCode() + ")");
        if (resp.statusCode() == 404)
            throw new IllegalArgumentException("Home Assistant entity not found: " + entityId);
        if (resp.statusCode() / 100 != 2)
            throw new IllegalStateException("Home Assistant returned HTTP " + resp.statusCode());

        JsonNode body = KernelEvent.MAPPER.readTree(resp.body());
        List<JsonNode> raw = new ArrayList<>();
        if (body.isArray()) body.forEach(raw::add);
        else if (body.isObject()) raw.add(body);

        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode e : raw) {
            String eid = e.path("entity_id").asText("");
            String friendly = e.path("attributes").path("friendly_name").asText("");
            if (!domain.isEmpty() && !eid.startsWith(domain + ".")) continue;
            if (!query.isEmpty() && !eid.toLowerCase(Locale.ROOT).contains(query) && !friendly.toLowerCase(Locale.ROOT).contains(query)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("entity_id", eid);
            item.put("state", e.path("state").asText(""));
            if (!friendly.isBlank()) item.put("friendly_name", friendly);
            String unit = e.path("attributes").path("unit_of_measurement").asText("");
            if (!unit.isBlank()) item.put("unit", unit);
            item.put("last_changed", e.path("last_changed").asText(""));
            out.add(item);
            if (out.size() >= limit) break;
        }
        return Map.of("count", out.size(), "entities", out);
    }

    static Map<String, Object> callService(JsonNode in, boolean critical) throws Exception {
        String domain = requireIdent(in.path("domain").asText(""), "domain");
        String service = requireIdent(in.path("service").asText(""), "service");
        String entityId = in.path("entityId").asText("").strip();

        if (critical) {
            if (criticalDomains.isEmpty() || !criticalDomains.contains(domain))
                throw new IllegalArgumentException("domain '" + domain + "' is not in config.criticalDomains: " + criticalDomains);
            entityId = requireEntity(entityId);
            if (!entityId.startsWith(domain + "."))
                throw new IllegalArgumentException("entityId '" + entityId + "' does not match domain '" + domain + "'");
        } else {
            if (criticalDomains.contains(domain))
                throw new IllegalArgumentException("domain '" + domain + "' is security-sensitive: use tool.ha.critical (admin only, private chat)");
            if (safeDomains.isEmpty() || !safeDomains.contains(domain))
                throw new IllegalArgumentException("domain '" + domain + "' is not in config.safeDomains: " + safeDomains);
            if (!entityId.isEmpty()) entityId = requireEntity(entityId);
        }

        String base = requireBaseUrl();
        String token = requireToken();
        Map<String, Object> payload = new LinkedHashMap<>();
        if (in.path("data").isObject()) {
            in.path("data").fields().forEachRemaining(e -> payload.put(e.getKey(), KernelEvent.MAPPER.convertValue(e.getValue(), Object.class)));
        }
        if (!entityId.isEmpty()) payload.put("entity_id", entityId);

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(timeoutSeconds)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/services/" + domain + "/" + service))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(KernelEvent.MAPPER.writeValueAsString(payload)))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 401 || resp.statusCode() == 403)
            throw new IllegalStateException("Home Assistant refused HA_ACCESS_TOKEN (HTTP " + resp.statusCode() + ")");
        if (resp.statusCode() / 100 != 2)
            throw new IllegalStateException("Home Assistant service call failed (HTTP " + resp.statusCode() + ")");

        int changed = 0;
        if (resp.body() != null && !resp.body().isBlank()) {
            JsonNode b = KernelEvent.MAPPER.readTree(resp.body());
            if (b.isArray()) changed = b.size();
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true); r.put("domain", domain); r.put("service", service);
        if (!entityId.isEmpty()) r.put("entityId", entityId);
        r.put("changedStates", changed);
        return r;
    }
}
