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

/**
 * Context7Tool — native Upstash Context7 REST API client for up-to-date library documentation
 * and code snippets (zero Node/npx CLI required).
 */
public class Context7Tool {

    static final String PREFIX = "capability.tool.context7.";
    static final String SECRET_KEY = "CONTEXT7_API_KEY";
    static final String TOKEN_HINT = "create a key at https://context7.com/dashboard and store it in the vault (optional for low-rate public calls)";
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "resolve", Context7Tool::resolve,
            PREFIX + "docs",    Context7Tool::docs
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, Context7Tool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object resolve(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String libraryName = ToolKit.reqStr(in, "libraryName");
        String query = ToolKit.reqStr(in, "query");
        int maxCap = ToolKit.cfgInt(config, "maxLimit", 25, 1, 100);
        int defLim = ToolKit.cfgInt(config, "defaultLimit", 10, 1, maxCap);
        int limit = ToolKit.optInt(in, "limit", defLim, 1, maxCap);

        URI uri = URI.create(baseUrl() + "/api/v2/libs/search?libraryName=" + ToolKit.urlEnc(libraryName)
                + "&query=" + ToolKit.urlEnc(query));
        ApiClient.HttpResult r = ApiClient.request("GET", uri, headers(ev), null, timeoutSec(), maxBytes());
        JsonNode root = ApiClient.parseJsonOrError(r, "Context7", SECRET_KEY, 400);

        ObjectNode res = ToolKit.resultEnvelope("tool-context7", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("libraryName", libraryName);
        ArrayNode items = res.putArray("libraries");
        JsonNode list = root.isArray() ? root : root.path("results");
        for (JsonNode lib : list) {
            if (items.size() >= limit) break;
            ObjectNode row = items.addObject();
            row.put("id", lib.path("id").asText(""));
            row.put("title", lib.path("title").asText(""));
            row.put("description", ToolKit.cut(lib.path("description").asText(""), 300));
            row.put("totalSnippets", lib.path("totalSnippets").asInt(0));
            if (lib.has("trustScore")) row.put("trustScore", lib.path("trustScore").asDouble(0));
            if (lib.has("versions")) row.set("versions", lib.path("versions"));
        }
        res.put("count", items.size());
        return res;
    }

    static Object docs(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("search", "context", "fetch").contains(op)) {
            throw new IllegalArgumentException("unsupported docs op: " + op);
        }
        int maxCap = ToolKit.cfgInt(config, "maxLimit", 25, 1, 100);
        int defLim = ToolKit.cfgInt(config, "defaultLimit", 10, 1, maxCap);
        int limit = ToolKit.optInt(in, "limit", defLim, 1, maxCap);
        int maxCharsCap = ToolKit.cfgInt(config, "maxChars", 16000, 500, 100_000);
        int maxChars = ToolKit.optInt(in, "maxChars", maxCharsCap, 200, maxCharsCap);

        URI uri;
        if ("fetch".equals(op)) {
            String targetUrl = ToolKit.reqStr(in, "url");
            Net.requirePublic(URI.create(targetUrl));
            String q = ToolKit.optStr(in, "query", "");
            uri = URI.create(baseUrl() + "/api/v3/fetch?url=" + ToolKit.urlEnc(targetUrl)
                    + (q.isEmpty() ? "" : "&query=" + ToolKit.urlEnc(q)));
        } else if ("context".equals(op)) {
            String libraryId = ToolKit.reqStr(in, "libraryId");
            String query = ToolKit.reqStr(in, "query");
            uri = URI.create(baseUrl() + "/api/v2/context?libraryId=" + ToolKit.urlEnc(libraryId)
                    + "&query=" + ToolKit.urlEnc(query) + "&type=json");
        } else {
            String query = ToolKit.reqStr(in, "query");
            String libName = ToolKit.optStr(in, "libraryName", "");
            uri = URI.create(baseUrl() + "/api/v3/search?query=" + ToolKit.urlEnc(query)
                    + "&type=json"
                    + (libName.isEmpty() ? "" : "&libraryName=" + ToolKit.urlEnc(libName)));
        }

        ApiClient.HttpResult r = ApiClient.request("GET", uri, headers(ev), null, timeoutSec(), maxBytes());
        if (r.status() == 404) {
            ObjectNode empty = ToolKit.resultEnvelope("tool-context7", ToolKit.UNTRUSTED_DATA_NOTE);
            empty.put("op", op);
            empty.put("found", false);
            empty.put("message", "no matching official documentation found");
            return empty;
        }
        if (r.status() < 200 || r.status() >= 300) {
            throw ApiClient.httpFailure(r, "Context7", SECRET_KEY, 400);
        }

        ObjectNode res = ToolKit.resultEnvelope("tool-context7", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);
        res.put("found", true);
        String body = r.text();
        String trimmed = body.stripLeading();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            JsonNode root = KernelEvent.MAPPER.readTree(body);
            ArrayNode codeOut = res.putArray("codeSnippets");
            for (JsonNode s : root.path("codeSnippets")) {
                if (codeOut.size() >= limit) break;
                ObjectNode row = codeOut.addObject();
                if (s.has("libraryId")) row.put("libraryId", s.path("libraryId").asText(""));
                row.put("title", s.path("codeTitle").asText(s.path("title").asText("")));
                row.put("sourceUrl", s.path("sourceUrl").asText(""));
                StringBuilder code = new StringBuilder();
                for (JsonNode c : s.path("codeList")) {
                    if (!code.isEmpty()) code.append("\n---\n");
                    code.append(c.path("code").asText(""));
                }
                row.put("code", ToolKit.cut(code.toString(), Math.max(400, maxChars / Math.max(1, limit))));
            }
            ArrayNode infoOut = res.putArray("infoSnippets");
            for (JsonNode s : root.path("infoSnippets")) {
                if (infoOut.size() >= limit) break;
                ObjectNode row = infoOut.addObject();
                if (s.has("libraryId")) row.put("libraryId", s.path("libraryId").asText(""));
                row.put("content", ToolKit.cut(s.path("content").asText(""), Math.max(400, maxChars / Math.max(1, limit))));
            }
            if (codeOut.isEmpty() && infoOut.isEmpty()) {
                if (root.has("content")) res.put("content", ToolKit.cut(root.path("content").asText(""), maxChars));
                else res.put("content", ToolKit.cut(root.toString(), maxChars));
            }
        } else {
            res.put("content", ToolKit.cut(body, maxChars));
        }
        return res;
    }

    // ── Config & HTTP helpers ─────────────────────────────────────────────────

    static String baseUrl() throws Exception {
        return ApiClient.resolveBaseUrl(config, "apiBaseUrl", "CONTEXT7_API_URL", "https://context7.com");
    }

    static int timeoutSec() { return ToolKit.cfgInt(config, "timeoutSeconds", 20, 1, 120); }
    static long maxBytes() { return ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 4096L, 20_971_520L); }

    static Map<String, String> headers(KernelEvent ev) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "application/json, text/plain;q=0.9");
        h.put("User-Agent", ToolKit.cfgStr(config, "userAgent", null, "MK8-Context7Tool"));
        String token = ApiClient.resolveSecret(SECRET_KEY, ev.sessionId());
        if (token != null) h.put("Authorization", "Bearer " + token);
        else if (ToolKit.cfgBool(config, "requireApiKey", false)) {
            throw new IllegalStateException(SECRET_KEY + " is not set: " + TOKEN_HINT);
        }
        return h;
    }
}
