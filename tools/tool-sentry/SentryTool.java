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
 * SentryTool — native Sentry REST API /api/0 client (zero external CLI).
 *
 * Inspects organizations, projects, issues, and summarized latest-event exception stacktraces,
 * plus guarded issue resolution/ignore/reopen. Works with both sentry.io and self-hosted Sentry
 * via config.apiBaseUrl / SENTRY_API_URL.
 */
public class SentryTool {

    static final String PREFIX = "capability.tool.sentry.";
    static final String SECRET_KEY = "SENTRY_AUTH_TOKEN";
    static final String TOKEN_HINT = "create a Sentry Auth Token with project:read, event:read, event:write and store it in the vault";
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "projects",    SentryTool::projects,
            PREFIX + "issues",      SentryTool::issues,
            PREFIX + "issue_write", SentryTool::issueWrite
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, SentryTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object projects(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("organizations", "list").contains(op)) {
            throw new IllegalArgumentException("unsupported projects op: " + op);
        }
        int limit = limitOf(in);
        String org = resolveOrg(in);
        if ("list".equals(op) && org.isEmpty()) {
            throw new IllegalArgumentException("org is required for list (or configure SENTRY_ORG)");
        }
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        ObjectNode res = ToolKit.resultEnvelope("tool-sentry", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("organizations".equals(op)) {
            JsonNode arr = callJson("GET", "/organizations/", null, token);
            ArrayNode outArr = res.putArray("organizations");
            for (JsonNode o : arr) {
                if (outArr.size() >= limit) break;
                ObjectNode row = outArr.addObject();
                row.put("slug", o.path("slug").asText(""));
                row.put("name", o.path("name").asText(""));
                row.put("status", o.path("status").path("id").asText(""));
            }
            res.put("count", outArr.size());
            return res;
        }

        JsonNode arr = callJson("GET", "/organizations/" + ToolKit.urlEnc(org) + "/projects/", null, token);
        ArrayNode outArr = res.putArray("projects");
        for (JsonNode p : arr) {
            if (outArr.size() >= limit) break;
            ObjectNode row = outArr.addObject();
            row.put("id", p.path("id").asText(""));
            row.put("slug", p.path("slug").asText(""));
            row.put("name", p.path("name").asText(""));
            row.put("platform", p.path("platform").asText(""));
        }
        res.put("org", org);
        res.put("count", outArr.size());
        return res;
    }

    static Object issues(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("list", "get", "latest_event").contains(op)) {
            throw new IllegalArgumentException("unsupported issues op: " + op);
        }
        String org = resolveOrg(in);
        int limit = limitOf(in);
        int maxBody = ToolKit.cfgInt(config, "maxBodyChars", 8000, 300, 50_000);
        int maxFrames = ToolKit.cfgInt(config, "maxFrames", 15, 1, 50);

        if ("get".equals(op) || "latest_event".equals(op)) {
            String issueId = ToolKit.reqStr(in, "issueId");
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            ObjectNode res = ToolKit.resultEnvelope("tool-sentry", ToolKit.UNTRUSTED_DATA_NOTE);
            res.put("op", op);

            if ("get".equals(op)) {
                String path = org.isEmpty()
                        ? "/issues/" + ToolKit.urlEnc(issueId) + "/"
                        : "/organizations/" + ToolKit.urlEnc(org) + "/issues/" + ToolKit.urlEnc(issueId) + "/";
                JsonNode issue = callJson("GET", path, null, token);
                res.set("issue", compactIssue(issue, true));
                return res;
            }

            String path = org.isEmpty()
                    ? "/issues/" + ToolKit.urlEnc(issueId) + "/events/latest/"
                    : "/organizations/" + ToolKit.urlEnc(org) + "/issues/" + ToolKit.urlEnc(issueId) + "/events/latest/";
            JsonNode evJson = callJson("GET", path, null, token);
            res.set("event", compactEvent(evJson, maxFrames, maxBody));
            return res;
        }

        if (org.isEmpty()) throw new IllegalArgumentException("org is required for issues list (or configure SENTRY_ORG)");
        String project = ToolKit.optStr(in, "project", "");
        String query = ToolKit.optStr(in, "query", "is:unresolved");
        String sort = ToolKit.optStr(in, "sort", "date");
        String period = ToolKit.optStr(in, "statsPeriod", ToolKit.cfgStr(config, "defaultStatsPeriod", null, "24h"));

        String basePath = project.isEmpty()
                ? "/organizations/" + ToolKit.urlEnc(org) + "/issues/"
                : "/projects/" + ToolKit.urlEnc(org) + "/" + ToolKit.urlEnc(project) + "/issues/";
        String path = basePath + "?query=" + ToolKit.urlEnc(query)
                + "&sort=" + ToolKit.urlEnc(sort)
                + "&statsPeriod=" + ToolKit.urlEnc(period);

        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        JsonNode arr = callJson("GET", path, null, token);
        ObjectNode res = ToolKit.resultEnvelope("tool-sentry", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);
        res.put("org", org);
        ArrayNode items = res.putArray("issues");
        for (JsonNode iss : arr) {
            if (items.size() >= limit) break;
            items.add(compactIssue(iss, false));
        }
        res.put("count", items.size());
        return res;
    }

    static Object issueWrite(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String targetStatus = switch (op) {
            case "resolve" -> "resolved";
            case "ignore"  -> "ignored";
            case "reopen"  -> "unresolved";
            default        -> throw new IllegalArgumentException("unsupported issue_write op: " + op);
        };
        String issueId = ToolKit.reqStr(in, "issueId");
        String org = resolveOrg(in);
        String path = org.isEmpty()
                ? "/issues/" + ToolKit.urlEnc(issueId) + "/"
                : "/organizations/" + ToolKit.urlEnc(org) + "/issues/" + ToolKit.urlEnc(issueId) + "/";

        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        JsonNode updated = callJson("PUT", path, Map.of("status", targetStatus), token);
        ObjectNode res = ToolKit.resultEnvelope("tool-sentry", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);
        res.put("issueId", issueId);
        res.put("status", updated.path("status").asText(targetStatus));
        if (updated.has("permalink")) res.put("permalink", updated.path("permalink").asText(""));
        return res;
    }

    // ── Formatting & HTTP helpers ─────────────────────────────────────────────

    static ObjectNode compactIssue(JsonNode i, boolean detail) {
        ObjectNode o = KernelEvent.MAPPER.createObjectNode();
        o.put("id", i.path("id").asText(""));
        o.put("shortId", i.path("shortId").asText(""));
        o.put("title", i.path("title").asText(""));
        o.put("culprit", i.path("culprit").asText(""));
        o.put("level", i.path("level").asText(""));
        o.put("status", i.path("status").asText(""));
        o.put("count", i.path("count").asText(""));
        o.put("userCount", i.path("userCount").asInt(0));
        o.put("firstSeen", i.path("firstSeen").asText(""));
        o.put("lastSeen", i.path("lastSeen").asText(""));
        o.put("permalink", i.path("permalink").asText(""));
        if (detail && i.has("project")) o.put("project", i.path("project").path("slug").asText(""));
        if (detail && i.has("metadata")) o.set("metadata", i.path("metadata"));
        return o;
    }

    static ObjectNode compactEvent(JsonNode e, int maxFrames, int maxBody) {
        ObjectNode o = KernelEvent.MAPPER.createObjectNode();
        o.put("eventID", e.path("eventID").asText(e.path("id").asText("")));
        o.put("title", e.path("title").asText(""));
        o.put("dateCreated", e.path("dateCreated").asText(""));
        o.put("platform", e.path("platform").asText(""));
        if (!e.path("message").asText("").isEmpty()) o.put("message", ToolKit.cut(e.path("message").asText(""), maxBody));

        ArrayNode exceptions = o.putArray("exceptions");
        for (JsonNode entry : e.path("entries")) {
            String type = entry.path("type").asText("");
            if ("exception".equals(type)) {
                for (JsonNode val : entry.path("data").path("values")) {
                    ObjectNode ex = exceptions.addObject();
                    ex.put("type", val.path("type").asText(""));
                    ex.put("value", ToolKit.cut(val.path("value").asText(""), 1000));
                    ArrayNode framesOut = ex.putArray("frames");
                    JsonNode allFrames = val.path("stacktrace").path("frames");
                    int start = Math.max(0, allFrames.size() - maxFrames);
                    for (int idx = start; idx < allFrames.size(); idx++) {
                        JsonNode f = allFrames.get(idx);
                        ObjectNode fr = framesOut.addObject();
                        fr.put("filename", f.path("filename").asText(""));
                        fr.put("function", f.path("function").asText(""));
                        fr.put("lineNo", f.path("lineNo").asInt(0));
                        fr.put("inApp", f.path("inApp").asBoolean(false));
                    }
                }
            } else if ("request".equals(type)) {
                ObjectNode req = o.putObject("request");
                req.put("method", entry.path("data").path("method").asText(""));
                req.put("url", entry.path("data").path("url").asText(""));
            }
        }
        return o;
    }

    static JsonNode callJson(String method, String pathAndQuery, Object jsonBody, String token) throws Exception {
        String base = ApiClient.resolveBaseUrl(config, "apiBaseUrl", "SENTRY_API_URL", "https://sentry.io/api/0");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Accept", "application/json");
        h.put("User-Agent", ToolKit.cfgStr(config, "userAgent", null, "MK8-SentryTool"));
        String bodyStr = null;
        if (jsonBody != null) {
            h.put("Content-Type", "application/json");
            bodyStr = KernelEvent.MAPPER.writeValueAsString(jsonBody);
        }
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 20, 1, 120);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 4096L, 20_971_520L);
        ApiClient.HttpResult r = ApiClient.request(method, URI.create(base + pathAndQuery), h, bodyStr, timeout, maxBytes);
        return ApiClient.parseJsonOrError(r, "Sentry", SECRET_KEY, 400);
    }

    static String resolveOrg(JsonNode in) {
        return ToolKit.optStr(in, "org", ToolKit.cfgStr(config, "defaultOrg", "SENTRY_ORG", ""));
    }

    static int limitOf(JsonNode in) {
        int maxCap = ToolKit.cfgInt(config, "maxLimit", 100, 1, 200);
        int defLim = ToolKit.cfgInt(config, "defaultLimit", 25, 1, maxCap);
        return ToolKit.optInt(in, "limit", defLim, 1, maxCap);
    }
}
