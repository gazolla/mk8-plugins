///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Net.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/ToolKit.java
//SOURCES ../../helpers/ApiClient.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/**
 * CloudflareTool — native Cloudflare REST API v4 client (zero external wrangler/cf CLI).
 *
 * All configuration (base URL, defaultAccountId, timeouts, pagination and truncation limits)
 * comes from plugin.json "config" and optional environment variables. CLOUDFLARE_API_TOKEN comes
 * from the Vault.
 */
public class CloudflareTool {

    static final String PREFIX = "capability.tool.cloudflare.";
    static final String SECRET_KEY = "CLOUDFLARE_API_TOKEN";
    static final String TOKEN_HINT = "create a scoped token at https://dash.cloudflare.com/profile/api-tokens and store it in the vault";
    static final Pattern CF_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "zones",       CloudflareTool::zones,
            PREFIX + "dns",         CloudflareTool::dns,
            PREFIX + "workers",     CloudflareTool::workers,
            PREFIX + "dns_write",   CloudflareTool::dnsWrite,
            PREFIX + "cache_purge", CloudflareTool::cachePurge
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, CloudflareTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object zones(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!op.equals("list") && !op.equals("get")) throw new IllegalArgumentException("unsupported zones op: " + op);
        if ("get".equals(op)) {
            String zoneId = requireId(ToolKit.reqStr(in, "zoneId"), "zoneId");
            String token = requireToken(ev);
            JsonNode r = cfJson("GET", "/zones/" + zoneId, token, null).path("result");
            ObjectNode res = ToolKit.resultEnvelope("tool-cloudflare", ToolKit.UNTRUSTED_DATA_NOTE);
            res.set("zone", summarizeZone(r));
            return res;
        }
        String name = ToolKit.optStr(in, "name", "");
        int limit = limitOf(in);
        String token = requireToken(ev);
        StringBuilder path = new StringBuilder("/zones?per_page=").append(limit);
        if (!name.isEmpty()) path.append("&name=").append(ToolKit.urlEnc(name));
        JsonNode arr = cfJson("GET", path.toString(), token, null).path("result");
        ObjectNode res = ToolKit.resultEnvelope("tool-cloudflare", ToolKit.UNTRUSTED_DATA_NOTE);
        ArrayNode items = res.putArray("zones");
        for (JsonNode z : arr) items.add(summarizeZone(z));
        res.put("count", items.size());
        return res;
    }

    static Object dns(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!"list".equals(op)) throw new IllegalArgumentException("unsupported dns op: " + op);
        String zoneId = requireId(ToolKit.reqStr(in, "zoneId"), "zoneId");
        String type = ToolKit.optStr(in, "type", "").toUpperCase(Locale.ROOT);
        String name = ToolKit.optStr(in, "name", "");
        int limit = limitOf(in);
        String token = requireToken(ev);

        StringBuilder path = new StringBuilder("/zones/").append(zoneId).append("/dns_records?per_page=").append(limit);
        if (!type.isEmpty()) path.append("&type=").append(ToolKit.urlEnc(type));
        if (!name.isEmpty()) path.append("&name=").append(ToolKit.urlEnc(name));

        JsonNode arr = cfJson("GET", path.toString(), token, null).path("result");
        ObjectNode res = ToolKit.resultEnvelope("tool-cloudflare", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("zoneId", zoneId);
        ArrayNode items = res.putArray("records");
        for (JsonNode rec : arr) {
            ObjectNode row = items.addObject();
            row.put("id", rec.path("id").asText(""));
            row.put("type", rec.path("type").asText(""));
            row.put("name", rec.path("name").asText(""));
            row.put("content", rec.path("content").asText(""));
            row.put("ttl", rec.path("ttl").asInt(1));
            row.put("proxied", rec.path("proxied").asBoolean(false));
        }
        res.put("count", items.size());
        return res;
    }

    static Object workers(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        int limit = limitOf(in);
        ObjectNode res = ToolKit.resultEnvelope("tool-cloudflare", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        return switch (op) {
            case "routes" -> {
                String zoneId = requireId(ToolKit.reqStr(in, "zoneId"), "zoneId");
                String token = requireToken(ev);
                JsonNode arr = cfJson("GET", "/zones/" + zoneId + "/workers/routes", token, null).path("result");
                res.put("zoneId", zoneId);
                res.set("routes", arr);
                yield res;
            }
            case "list" -> {
                String acct = resolveAccountId(in);
                String token = requireToken(ev);
                JsonNode arr = cfJson("GET", "/accounts/" + acct + "/workers/scripts", token, null).path("result");
                res.put("accountId", acct);
                ArrayNode scripts = res.putArray("scripts");
                for (JsonNode s : arr) {
                    ObjectNode row = scripts.addObject();
                    row.put("id", s.path("id").asText(""));
                    row.put("modifiedOn", s.path("modified_on").asText(""));
                    if (scripts.size() >= limit) break;
                }
                yield res;
            }
            case "kv_namespaces" -> {
                String acct = resolveAccountId(in);
                String token = requireToken(ev);
                JsonNode arr = cfJson("GET", "/accounts/" + acct + "/storage/kv/namespaces?per_page=" + limit, token, null).path("result");
                res.put("accountId", acct);
                res.set("namespaces", arr);
                yield res;
            }
            case "kv_keys" -> {
                String acct = resolveAccountId(in);
                String nsId = requireId(ToolKit.reqStr(in, "namespaceId"), "namespaceId");
                String token = requireToken(ev);
                JsonNode arr = cfJson("GET", "/accounts/" + acct + "/storage/kv/namespaces/" + nsId + "/keys?limit=" + limit, token, null).path("result");
                res.put("namespaceId", nsId);
                res.set("keys", arr);
                yield res;
            }
            case "kv_get" -> {
                String acct = resolveAccountId(in);
                String nsId = requireId(ToolKit.reqStr(in, "namespaceId"), "namespaceId");
                String key = ToolKit.reqStr(in, "key");
                String token = requireToken(ev);
                String url = baseUrl() + "/accounts/" + acct + "/storage/kv/namespaces/" + nsId + "/values/" + ToolKit.urlEnc(key);
                ApiClient.HttpResult r = sendRaw("GET", url, token, null);
                if (r.status() < 200 || r.status() >= 300) throw ApiClient.httpFailure(r, "Cloudflare", SECRET_KEY, 400);
                res.put("namespaceId", nsId);
                res.put("key", key);
                res.put("value", ToolKit.cut(r.text(), ToolKit.cfgInt(config, "maxBodyChars", 15000, 500, 100_000)));
                yield res;
            }
            default -> throw new IllegalArgumentException("unsupported workers op: " + op);
        };
    }

    static Object dnsWrite(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String zoneId = requireId(ToolKit.reqStr(in, "zoneId"), "zoneId");
        String base = "/zones/" + zoneId + "/dns_records";

        return switch (op) {
            case "create", "update" -> {
                String recordId = "update".equals(op) ? requireId(ToolKit.reqStr(in, "recordId"), "recordId") : "";
                String type = ToolKit.reqStr(in, "type").toUpperCase(Locale.ROOT);
                String name = ToolKit.reqStr(in, "name");
                String content = ToolKit.reqStr(in, "content");
                int ttl = ToolKit.optInt(in, "ttl", 1, 1, 86400);
                boolean proxied = ToolKit.optBool(in, "proxied", false);
                String token = requireToken(ev);

                ObjectNode body = KernelEvent.MAPPER.createObjectNode()
                        .put("type", type).put("name", name).put("content", content)
                        .put("ttl", ttl).put("proxied", proxied);
                JsonNode resNode = "create".equals(op)
                        ? cfJson("POST", base, token, body).path("result")
                        : cfJson("PUT", base + "/" + recordId, token, body).path("result");
                yield Map.of("op", op, "id", resNode.path("id").asText(""),
                        "name", resNode.path("name").asText(name), "type", resNode.path("type").asText(type));
            }
            case "delete" -> {
                String recordId = requireId(ToolKit.reqStr(in, "recordId"), "recordId");
                String token = requireToken(ev);
                JsonNode resNode = cfJson("DELETE", base + "/" + recordId, token, null).path("result");
                yield Map.of("op", op, "deletedId", resNode.path("id").asText(recordId));
            }
            default -> throw new IllegalArgumentException("unsupported dns_write op: " + op);
        };
    }

    static Object cachePurge(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String zoneId = requireId(ToolKit.reqStr(in, "zoneId"), "zoneId");
        boolean purgeEverything = ToolKit.optBool(in, "purgeEverything", false);
        List<String> files = ToolKit.optStrList(in, "files");
        List<String> tags = ToolKit.optStrList(in, "tags");
        List<String> hosts = ToolKit.optStrList(in, "hosts");
        if (!purgeEverything && files.isEmpty() && tags.isEmpty() && hosts.isEmpty()) {
            throw new IllegalArgumentException("provide purgeEverything=true or at least one of files, tags, hosts");
        }
        String token = requireToken(ev);
        ObjectNode body = KernelEvent.MAPPER.createObjectNode();
        if (purgeEverything) body.put("purge_everything", true);
        if (!files.isEmpty()) body.set("files", KernelEvent.MAPPER.valueToTree(files));
        if (!tags.isEmpty()) body.set("tags", KernelEvent.MAPPER.valueToTree(tags));
        if (!hosts.isEmpty()) body.set("hosts", KernelEvent.MAPPER.valueToTree(hosts));
        JsonNode resNode = cfJson("POST", "/zones/" + zoneId + "/purge_cache", token, body).path("result");
        return Map.of("zoneId", zoneId, "id", resNode.path("id").asText(""));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static ObjectNode summarizeZone(JsonNode z) {
        ObjectNode o = KernelEvent.MAPPER.createObjectNode();
        o.put("id", z.path("id").asText(""));
        o.put("name", z.path("name").asText(""));
        o.put("status", z.path("status").asText(""));
        o.put("paused", z.path("paused").asBoolean(false));
        o.put("plan", z.path("plan").path("name").asText(""));
        return o;
    }

    static String requireToken(KernelEvent ev) {
        return ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
    }

    static String resolveAccountId(JsonNode in) {
        String id = ToolKit.optStr(in, "accountId", ToolKit.cfgStr(config, "defaultAccountId", "CLOUDFLARE_ACCOUNT_ID", ""));
        if (id.isEmpty()) throw new IllegalArgumentException("accountId is required (or set CLOUDFLARE_ACCOUNT_ID)");
        return requireId(id, "accountId");
    }

    static String requireId(String v, String label) {
        if (!CF_ID.matcher(v).matches()) throw new IllegalArgumentException("invalid " + label + ": " + v);
        return v;
    }

    static String baseUrl() throws Exception {
        return ApiClient.resolveBaseUrl(config, "apiBaseUrl", "CLOUDFLARE_API_URL", "https://api.cloudflare.com/client/v4");
    }

    static int limitOf(JsonNode in) {
        int max = ToolKit.cfgInt(config, "maxPerPage", 100, 1, 500);
        int def = ToolKit.cfgInt(config, "defaultPerPage", 20, 1, max);
        return ToolKit.optInt(in, "limit", def, 1, max);
    }

    static JsonNode cfJson(String method, String path, String token, Object body) throws Exception {
        String jsonBody = body == null ? null : KernelEvent.MAPPER.writeValueAsString(body);
        ApiClient.HttpResult r = sendRaw(method, baseUrl() + path, token, jsonBody);
        JsonNode j = ApiClient.parseJsonOrError(r, "Cloudflare", SECRET_KEY, 400);
        if (j.has("success") && !j.path("success").asBoolean(true)) {
            throw new IllegalStateException("Cloudflare API error: " + j.path("errors").toString());
        }
        return j;
    }

    static ApiClient.HttpResult sendRaw(String method, String url, String token, String jsonBody) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + token);
        headers.put("Accept", "application/json");
        if (jsonBody != null) headers.put("Content-Type", "application/json");
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 20, 5, 120);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 65_536L, 10_485_760L);
        return ApiClient.request(method, URI.create(url), headers, jsonBody, timeout, maxBytes);
    }
}
