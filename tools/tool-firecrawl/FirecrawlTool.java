///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Net.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/ToolKit.java
//SOURCES ../../helpers/ApiClient.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/**
 * FirecrawlTool — native Firecrawl REST API v1 client (zero external CLI).
 *
 * Every target URL is validated via Net.requirePublic before calling the API.
 * All URLs, timeouts, polling bounds and truncation caps come from plugin.json "config"
 * and optional FIRECRAWL_API_URL; FIRECRAWL_API_KEY comes from the Vault.
 */
public class FirecrawlTool {

    static final String PREFIX = "capability.tool.firecrawl.";
    static final String SECRET_KEY = "FIRECRAWL_API_KEY";
    static final String TOKEN_HINT = "get a key at https://firecrawl.dev/app/api-keys and store it in the vault";
    static final Pattern JOB_ID = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "scrape",  FirecrawlTool::scrape,
            PREFIX + "map",     FirecrawlTool::map,
            PREFIX + "crawl",   FirecrawlTool::crawl,
            PREFIX + "extract", FirecrawlTool::extract
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, FirecrawlTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object scrape(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String url = requirePublicUrl(ToolKit.reqStr(in, "url"));
        String key = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);

        List<String> formats = ToolKit.optStrList(in, "formats");
        if (formats.isEmpty()) formats = List.of("markdown");
        boolean onlyMainContent = ToolKit.optBool(in, "onlyMainContent", true);
        int waitForMs = ToolKit.optInt(in, "waitForMs", 0, 0, 30_000);
        int maxChars = ToolKit.optInt(in, "maxChars", maxChars(), 200, 100_000);

        ObjectNode req = KernelEvent.MAPPER.createObjectNode().put("url", url).put("onlyMainContent", onlyMainContent);
        req.set("formats", KernelEvent.MAPPER.valueToTree(formats));
        if (waitForMs > 0) req.put("waitFor", waitForMs);

        JsonNode resp = postJson("/scrape", key, req);
        JsonNode data = resp.path("data");
        ObjectNode res = ToolKit.resultEnvelope("tool-firecrawl", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("url", data.path("metadata").path("sourceURL").asText(url));
        res.put("title", data.path("metadata").path("title").asText(""));
        res.put("statusCode", data.path("metadata").path("statusCode").asInt(0));
        if (data.hasNonNull("markdown")) res.put("markdown", ToolKit.cut(data.path("markdown").asText(""), maxChars));
        if (data.hasNonNull("html")) res.put("html", ToolKit.cut(data.path("html").asText(""), maxChars));
        if (data.has("links") && data.path("links").isArray()) res.set("links", data.path("links"));
        return res;
    }

    static Object map(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String url = requirePublicUrl(ToolKit.reqStr(in, "url"));
        String key = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        String search = ToolKit.optStr(in, "search", "");
        int limit = limitOf(in);
        boolean includeSubdomains = ToolKit.optBool(in, "includeSubdomains", false);

        ObjectNode req = KernelEvent.MAPPER.createObjectNode()
                .put("url", url)
                .put("limit", limit)
                .put("includeSubdomains", includeSubdomains);
        if (!search.isEmpty()) req.put("search", search);

        JsonNode resp = postJson("/map", key, req);
        ObjectNode res = ToolKit.resultEnvelope("tool-firecrawl", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("url", url);
        ArrayNode links = res.putArray("links");
        for (JsonNode l : resp.path("links")) {
            links.add(l.asText(""));
            if (links.size() >= limit) break;
        }
        res.put("count", links.size());
        return res;
    }

    static Object crawl(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("start", "status", "wait").contains(op)) {
            throw new IllegalArgumentException("unsupported crawl op: " + op);
        }
        if ("status".equals(op)) {
            String jobId = requireJobId(ToolKit.reqStr(in, "jobId"));
            String key = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            JsonNode status = getJson("/crawl/" + jobId, key);
            return formatCrawlResult(status, ToolKit.optStr(in, "saveDir", ""), ToolKit.optBool(in, "preview", false), ev, out);
        }

        String url = requirePublicUrl(ToolKit.reqStr(in, "url"));
        String key = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        int limit = limitOf(in);
        int maxDepth = ToolKit.optInt(in, "maxDepth", 3, 1, 10);
        List<String> includePaths = ToolKit.optStrList(in, "includePaths");
        List<String> excludePaths = ToolKit.optStrList(in, "excludePaths");
        String saveDir = ToolKit.optStr(in, "saveDir", "");
        boolean preview = ToolKit.optBool(in, "preview", false);

        ObjectNode req = KernelEvent.MAPPER.createObjectNode().put("url", url).put("limit", limit).put("maxDepth", maxDepth);
        if (!includePaths.isEmpty()) req.set("includePaths", KernelEvent.MAPPER.valueToTree(includePaths));
        if (!excludePaths.isEmpty()) req.set("excludePaths", KernelEvent.MAPPER.valueToTree(excludePaths));
        ObjectNode scrapeOpts = req.putObject("scrapeOptions");
        scrapeOpts.putArray("formats").add("markdown");
        scrapeOpts.put("onlyMainContent", true);

        JsonNode started = postJson("/crawl", key, req);
        String jobId = started.path("id").asText("");
        if ("start".equals(op) || jobId.isEmpty()) {
            ObjectNode res = ToolKit.resultEnvelope("tool-firecrawl", ToolKit.UNTRUSTED_DATA_NOTE);
            res.put("jobId", jobId);
            res.put("status", "started");
            res.put("url", url);
            return res;
        }
        requireJobId(jobId);
        JsonNode finalResp = pollUntilDone("/crawl/" + jobId, key, Set.of("completed", "failed", "cancelled"));
        return formatCrawlResult(finalResp, saveDir, preview, ev, out);
    }

    static Object extract(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        JsonNode urlsNode = in.path("urls");
        if (!urlsNode.isArray() || urlsNode.isEmpty()) throw new IllegalArgumentException("urls array is required");
        List<String> urls = new ArrayList<>();
        for (JsonNode u : urlsNode) urls.add(requirePublicUrlPattern(u.asText("")));

        String prompt = ToolKit.optStr(in, "prompt", "");
        JsonNode schema = in.path("schema");
        if (prompt.isEmpty() && (!schema.isObject() || schema.isEmpty())) {
            throw new IllegalArgumentException("provide prompt and/or schema");
        }
        boolean enableWebSearch = ToolKit.optBool(in, "enableWebSearch", false);
        String key = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);

        ObjectNode req = KernelEvent.MAPPER.createObjectNode().put("enableWebSearch", enableWebSearch);
        req.set("urls", KernelEvent.MAPPER.valueToTree(urls));
        if (!prompt.isEmpty()) req.put("prompt", prompt);
        if (schema.isObject() && !schema.isEmpty()) req.set("schema", schema);

        JsonNode resp = postJson("/extract", key, req);
        String jobId = resp.path("id").asText("");
        String status = resp.path("status").asText("");
        if (!jobId.isEmpty() && !resp.hasNonNull("data") && !"completed".equalsIgnoreCase(status)) {
            requireJobId(jobId);
            resp = pollUntilDone("/extract/" + jobId, key, Set.of("completed", "failed", "cancelled"));
        }
        ObjectNode res = ToolKit.resultEnvelope("tool-firecrawl", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("status", resp.path("status").asText("completed"));
        res.set("data", resp.path("data"));
        return res;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static ObjectNode formatCrawlResult(JsonNode crawlResp, String saveDir, boolean preview,
                                      KernelEvent ev, OutputStream out) throws Exception {
        ObjectNode res = ToolKit.resultEnvelope("tool-firecrawl", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("jobId", crawlResp.path("id").asText(""));
        res.put("status", crawlResp.path("status").asText(""));
        res.put("total", crawlResp.path("total").asInt(0));
        res.put("completed", crawlResp.path("completed").asInt(0));
        ArrayNode pages = res.putArray("pages");
        int perPageCap = Math.max(500, maxChars() / 4);
        int idx = 1;
        Path targetDir = null;
        if (!saveDir.isEmpty()) {
            JsonNode payload = ToolKit.CURRENT_PAYLOAD.get();
            targetDir = Workspace.resolve(payload, saveDir);
        }
        for (JsonNode d : crawlResp.path("data")) {
            String pageUrl = d.path("metadata").path("sourceURL").asText("");
            String title = d.path("metadata").path("title").asText("");
            String md = d.path("markdown").asText("");
            ObjectNode p = pages.addObject();
            p.put("url", pageUrl);
            p.put("title", title);
            if (targetDir != null) {
                String fname = String.format("%03d-%s.md", idx++, safeSlug(title.isEmpty() ? pageUrl : title));
                Path dest = targetDir.resolve(fname).normalize();
                if (!dest.startsWith(targetDir)) throw new SecurityException("outside saveDir: " + fname);
                Workspace.writeAtomic(dest, "# " + title + "\nSource: " + pageUrl + "\n\n" + md);
                if (!preview) Workspace.announce(dest, ev, "tool-firecrawl", out);
                p.put("savedPath", saveDir + "/" + fname);
            } else {
                p.put("markdown", ToolKit.cut(md, perPageCap));
            }
        }
        return res;
    }

    static JsonNode pollUntilDone(String path, String key, Set<String> terminal) throws Exception {
        long intervalMs = ToolKit.cfgLong(config, "pollIntervalMs", 2000L, 250L, 15_000L);
        long timeoutMs = ToolKit.cfgLong(config, "pollTimeoutSeconds", 120L, 5L, 600L) * 1000L;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            JsonNode cur = getJson(path, key);
            String st = cur.path("status").asText("").toLowerCase(Locale.ROOT);
            if (terminal.contains(st) || System.currentTimeMillis() >= deadline) return cur;
            Thread.sleep(intervalMs);
        }
    }

    static String requirePublicUrl(String raw) throws Exception {
        URI uri = URI.create(raw.strip());
        Net.requirePublic(uri);
        return uri.toString();
    }

    static String requirePublicUrlPattern(String raw) throws Exception {
        String s = raw.strip();
        if (s.isEmpty()) throw new IllegalArgumentException("url must not be empty");
        String probe = s.endsWith("/*") ? s.substring(0, s.length() - 1) : s.replace("*", "");
        Net.requirePublic(URI.create(probe));
        return s;
    }

    static String requireJobId(String id) {
        if (!JOB_ID.matcher(id).matches()) throw new IllegalArgumentException("invalid jobId: " + id);
        return id;
    }

    static String safeSlug(String s) {
        String clean = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (clean.isEmpty()) clean = "page";
        return clean.length() > 50 ? clean.substring(0, 50) : clean;
    }

    static String baseUrl() throws Exception {
        return ApiClient.resolveBaseUrl(config, "apiBaseUrl", "FIRECRAWL_API_URL", "https://api.firecrawl.dev/v1");
    }

    static int limitOf(JsonNode in) {
        int max = ToolKit.cfgInt(config, "maxLimit", 100, 1, 500);
        int def = ToolKit.cfgInt(config, "defaultLimit", 10, 1, max);
        return ToolKit.optInt(in, "limit", def, 1, max);
    }

    static int maxChars() { return ToolKit.cfgInt(config, "maxChars", 20000, 500, 200_000); }

    static JsonNode postJson(String path, String key, Object body) throws Exception {
        String url = baseUrl() + path;
        String json = KernelEvent.MAPPER.writeValueAsString(body);
        Map<String, String> headers = Map.of(
                "Authorization", "Bearer " + key,
                "Content-Type", "application/json",
                "Accept", "application/json");
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 45, 5, 180);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 5_242_880L, 65_536L, 20_971_520L);
        return ApiClient.parseJsonOrError(ApiClient.request("POST", URI.create(url), headers, json, timeout, maxBytes),
                "Firecrawl", SECRET_KEY, 400);
    }

    static JsonNode getJson(String path, String key) throws Exception {
        String url = baseUrl() + path;
        Map<String, String> headers = Map.of("Authorization", "Bearer " + key, "Accept", "application/json");
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 45, 5, 180);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 5_242_880L, 65_536L, 20_971_520L);
        return ApiClient.parseJsonOrError(ApiClient.request("GET", URI.create(url), headers, null, timeout, maxBytes),
                "Firecrawl", SECRET_KEY, 400);
    }
}
