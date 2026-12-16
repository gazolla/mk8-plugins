///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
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
 * TodoistTool — native Todoist Unified API v1 REST client (zero Node/npx server required).
 *
 * Reads paginated API v1 {results, next_cursor} responses cleanly (with array fallback) using
 * TODOIST_API_TOKEN from the MK8 Vault (or env fallback).
 */
public class TodoistTool {

    static final String PREFIX = "capability.tool.todoist.";
    static final String SECRET_KEY = "TODOIST_API_TOKEN";
    static final String TOKEN_HINT = "copy your API token from Todoist Settings -> Integrations -> Developer and store it in the vault";
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "projects",   TodoistTool::projects,
            PREFIX + "tasks",      TodoistTool::tasks,
            PREFIX + "task_write", TodoistTool::taskWrite
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, TodoistTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object projects(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("list", "get", "sections", "labels").contains(op)) {
            throw new IllegalArgumentException("unsupported projects op: " + op);
        }
        String projectId = resolveProjectId(in);
        if ("get".equals(op) && projectId.isEmpty()) {
            throw new IllegalArgumentException("projectId is required for get");
        }

        int limit = limitOf(in);
        String cursor = ToolKit.optStr(in, "cursor", "");
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        ObjectNode res = ToolKit.resultEnvelope("tool-todoist", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("get".equals(op)) {
            res.set("project", callJson("GET", "/projects/" + ToolKit.urlEnc(projectId), null, token));
            return res;
        }
        String path = switch (op) {
            case "sections" -> "/sections?limit=" + limit
                    + (projectId.isEmpty() ? "" : "&project_id=" + ToolKit.urlEnc(projectId))
                    + cursorParam(cursor);
            case "labels" -> "/labels?limit=" + limit + cursorParam(cursor);
            default -> "/projects?limit=" + limit + cursorParam(cursor);
        };
        JsonNode root = callJson("GET", path, null, token);
        ArrayNode items = extractResults(root, limit);
        res.set("items", items);
        res.put("count", items.size());
        putCursor(res, root);
        return res;
    }

    static Object tasks(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("list", "get", "comments").contains(op)) {
            throw new IllegalArgumentException("unsupported tasks op: " + op);
        }
        String taskId = ToolKit.optStr(in, "taskId", "");
        String projectId = resolveProjectId(in);
        if ("get".equals(op) && taskId.isEmpty()) throw new IllegalArgumentException("taskId is required for get");
        if ("comments".equals(op) && taskId.isEmpty() && projectId.isEmpty()) {
            throw new IllegalArgumentException("taskId or projectId is required for comments");
        }

        int limit = limitOf(in);
        String cursor = ToolKit.optStr(in, "cursor", "");
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        ObjectNode res = ToolKit.resultEnvelope("tool-todoist", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("get".equals(op)) {
            res.set("task", callJson("GET", "/tasks/" + ToolKit.urlEnc(taskId), null, token));
            return res;
        }
        if ("comments".equals(op)) {
            String path = "/comments?limit=" + limit
                    + (!taskId.isEmpty() ? "&task_id=" + ToolKit.urlEnc(taskId) : "&project_id=" + ToolKit.urlEnc(projectId))
                    + cursorParam(cursor);
            JsonNode root = callJson("GET", path, null, token);
            ArrayNode items = extractResults(root, limit);
            res.set("comments", items);
            res.put("count", items.size());
            putCursor(res, root);
            return res;
        }

        String sectionId = ToolKit.optStr(in, "sectionId", "");
        String label = ToolKit.optStr(in, "label", "");
        String path = "/tasks?limit=" + limit
                + (projectId.isEmpty() ? "" : "&project_id=" + ToolKit.urlEnc(projectId))
                + (sectionId.isEmpty() ? "" : "&section_id=" + ToolKit.urlEnc(sectionId))
                + (label.isEmpty() ? "" : "&label=" + ToolKit.urlEnc(label))
                + cursorParam(cursor);
        JsonNode root = callJson("GET", path, null, token);
        ArrayNode items = extractResults(root, limit);
        res.set("tasks", items);
        res.put("count", items.size());
        putCursor(res, root);
        return res;
    }

    static Object taskWrite(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("create", "update", "close", "reopen", "comment").contains(op)) {
            throw new IllegalArgumentException("unsupported task_write op: " + op);
        }
        ObjectNode res = ToolKit.resultEnvelope("tool-todoist", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("create".equals(op)) {
            String content = ToolKit.reqStr(in, "content");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("content", content);
            putOpt(in, "description", body, "description");
            String pid = resolveProjectId(in);
            if (!pid.isEmpty()) body.put("project_id", pid);
            putOpt(in, "sectionId", body, "section_id");
            putOpt(in, "dueString", body, "due_string");
            putOpt(in, "dueDate", body, "due_date");
            if (in.hasNonNull("priority")) body.put("priority", ToolKit.optInt(in, "priority", 1, 1, 4));
            List<String> labels = ToolKit.optStrList(in, "labels");
            if (!labels.isEmpty()) body.put("labels", labels);

            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            res.set("task", callJson("POST", "/tasks", body, token));
            return res;
        }

        String taskId = ToolKit.reqStr(in, "taskId");
        if ("close".equals(op) || "reopen".equals(op)) {
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            callJson("POST", "/tasks/" + ToolKit.urlEnc(taskId) + "/" + op, Map.of(), token);
            res.put("taskId", taskId);
            res.put("status", "close".equals(op) ? "completed" : "reopened");
            return res;
        }
        if ("comment".equals(op)) {
            String bodyText = ToolKit.reqStr(in, "body");
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            res.set("comment", callJson("POST", "/comments", Map.of("task_id", taskId, "content", bodyText), token));
            return res;
        }

        Map<String, Object> body = new LinkedHashMap<>();
        putOpt(in, "content", body, "content");
        putOpt(in, "description", body, "description");
        putOpt(in, "dueString", body, "due_string");
        putOpt(in, "dueDate", body, "due_date");
        if (in.hasNonNull("priority")) body.put("priority", ToolKit.optInt(in, "priority", 1, 1, 4));
        if (in.has("labels")) body.put("labels", ToolKit.optStrList(in, "labels"));
        if (body.isEmpty()) throw new IllegalArgumentException("provide at least one field to update");

        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        res.set("task", callJson("POST", "/tasks/" + ToolKit.urlEnc(taskId), body, token));
        return res;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static JsonNode callJson(String method, String pathAndQuery, Object jsonBody, String token) throws Exception {
        String base = ApiClient.resolveBaseUrl(config, "apiBaseUrl", "TODOIST_API_URL", "https://api.todoist.com/api/v1");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Accept", "application/json");
        h.put("User-Agent", ToolKit.cfgStr(config, "userAgent", null, "MK8-TodoistTool"));
        String bodyStr = null;
        if (jsonBody != null) {
            h.put("Content-Type", "application/json");
            bodyStr = KernelEvent.MAPPER.writeValueAsString(jsonBody);
        }
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 20, 1, 120);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 4096L, 20_971_520L);
        ApiClient.HttpResult r = ApiClient.request(method, URI.create(base + pathAndQuery), h, bodyStr, timeout, maxBytes);
        return ApiClient.parseJsonOrError(r, "Todoist", SECRET_KEY, 400);
    }

    static ArrayNode extractResults(JsonNode root, int limit) {
        ArrayNode out = KernelEvent.MAPPER.createArrayNode();
        JsonNode arr = root.isArray() ? root : root.path("results");
        for (JsonNode n : arr) {
            if (out.size() >= limit) break;
            out.add(n);
        }
        return out;
    }

    static void putCursor(ObjectNode res, JsonNode root) {
        String next = root.path("next_cursor").asText("");
        if (!next.isEmpty() && !"null".equals(next)) res.put("nextCursor", next);
    }

    static String cursorParam(String cursor) {
        return cursor.isEmpty() ? "" : "&cursor=" + ToolKit.urlEnc(cursor);
    }

    static String resolveProjectId(JsonNode in) {
        return ToolKit.optStr(in, "projectId", ToolKit.cfgStr(config, "defaultProjectId", "TODOIST_PROJECT_ID", ""));
    }

    static int limitOf(JsonNode in) {
        int maxCap = ToolKit.cfgInt(config, "maxLimit", 100, 1, 200);
        int defLim = ToolKit.cfgInt(config, "defaultLimit", 50, 1, maxCap);
        return ToolKit.optInt(in, "limit", defLim, 1, maxCap);
    }

    static void putOpt(JsonNode in, String inField, Map<String, Object> out, String outField) {
        String v = ToolKit.optStr(in, inField, "");
        if (!v.isEmpty()) out.put(outField, v);
    }
}
