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
 * NotionTool — native Notion REST API client (zero Node/MCP server required).
 *
 * Defaults to Notion-Version 2025-09-03 (data_source model) while remaining compatible with
 * legacy 2022-06-28 via config.notionVersion / NOTION_VERSION. Converts blocks to compact Markdown
 * for token-efficient agent reading.
 */
public class NotionTool {

    static final String PREFIX = "capability.tool.notion.";
    static final String SECRET_KEY = "NOTION_TOKEN";
    static final String TOKEN_HINT = "create an internal integration at https://www.notion.so/profile/integrations and store its secret in the vault";
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "search",     NotionTool::search,
            PREFIX + "pages",      NotionTool::pages,
            PREFIX + "page_write", NotionTool::pageWrite
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, NotionTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object search(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String query = ToolKit.optStr(in, "query", "");
        String objectType = ToolKit.optStr(in, "objectType", "");
        String cursor = ToolKit.optStr(in, "startCursor", "");
        int limit = limitOf(in);

        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        Map<String, Object> body = new LinkedHashMap<>();
        if (!query.isEmpty()) body.put("query", query);
        body.put("page_size", limit);
        if (!cursor.isEmpty()) body.put("start_cursor", cursor);
        if (!objectType.isEmpty()) {
            String mapped = "2022-06-28".equals(notionVersion()) && "data_source".equals(objectType)
                    ? "database" : objectType;
            body.put("filter", Map.of("property", "object", "value", mapped));
        }

        JsonNode root = callJson("POST", "/search", body, token);
        ObjectNode res = ToolKit.resultEnvelope("tool-notion", ToolKit.UNTRUSTED_DATA_NOTE);
        ArrayNode items = res.putArray("results");
        for (JsonNode r : root.path("results")) items.add(summarizeObject(r));
        res.put("count", items.size());
        putCursor(res, root);
        return res;
    }

    static Object pages(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("read", "blocks", "query_data_source").contains(op)) {
            throw new IllegalArgumentException("unsupported pages op: " + op);
        }
        int limit = limitOf(in);
        int maxChars = ToolKit.cfgInt(config, "maxChars", 12000, 500, 100_000);
        String cursor = ToolKit.optStr(in, "startCursor", "");

        if ("query_data_source".equals(op)) {
            String dataSourceId = ToolKit.optStr(in, "dataSourceId", "");
            String databaseId = ToolKit.optStr(in, "databaseId", "");
            if (dataSourceId.isEmpty() && databaseId.isEmpty()) {
                throw new IllegalArgumentException("dataSourceId or databaseId is required for query_data_source");
            }
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            boolean legacy = "2022-06-28".equals(notionVersion());
            String path;
            if (legacy) {
                String dbId = !databaseId.isEmpty() ? databaseId : dataSourceId;
                path = "/databases/" + ToolKit.urlEnc(dbId) + "/query";
            } else {
                if (dataSourceId.isEmpty()) {
                    JsonNode db = callJson("GET", "/databases/" + ToolKit.urlEnc(databaseId), null, token);
                    JsonNode sources = db.path("data_sources");
                    if (!sources.isArray() || sources.isEmpty()) {
                        throw new IllegalStateException("database " + databaseId + " exposes no data_sources");
                    }
                    dataSourceId = sources.get(0).path("id").asText("");
                }
                path = "/data_sources/" + ToolKit.urlEnc(dataSourceId) + "/query";
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("page_size", limit);
            if (!cursor.isEmpty()) body.put("start_cursor", cursor);
            String filterJson = ToolKit.optStr(in, "filterJson", "");
            if (!filterJson.isEmpty()) body.put("filter", KernelEvent.MAPPER.readTree(filterJson));

            JsonNode root = callJson("POST", path, body, token);
            ObjectNode res = ToolKit.resultEnvelope("tool-notion", ToolKit.UNTRUSTED_DATA_NOTE);
            ArrayNode rows = res.putArray("results");
            for (JsonNode r : root.path("results")) rows.add(summarizeObject(r));
            res.put("count", rows.size());
            putCursor(res, root);
            return res;
        }

        String pageId = ToolKit.reqStr(in, "pageId");
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        ObjectNode res = ToolKit.resultEnvelope("tool-notion", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("read".equals(op)) {
            JsonNode page = callJson("GET", "/pages/" + ToolKit.urlEnc(pageId), null, token);
            res.set("page", summarizeObject(page));
        }

        String blocksPath = "/blocks/" + ToolKit.urlEnc(pageId) + "/children?page_size=" + limit
                + (cursor.isEmpty() ? "" : "&start_cursor=" + ToolKit.urlEnc(cursor));
        JsonNode children = callJson("GET", blocksPath, null, token);
        StringBuilder md = new StringBuilder();
        for (JsonNode b : children.path("results")) appendBlockMarkdown(md, b);
        res.put("markdown", ToolKit.cut(md.toString().strip(), maxChars));
        res.put("blockCount", children.path("results").size());
        putCursor(res, children);
        return res;
    }

    static Object pageWrite(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("create", "append").contains(op)) {
            throw new IllegalArgumentException("unsupported page_write op: " + op);
        }
        ObjectNode res = ToolKit.resultEnvelope("tool-notion", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("append".equals(op)) {
            String pageId = ToolKit.reqStr(in, "pageId");
            String content = ToolKit.reqStr(in, "content");
            List<Map<String, Object>> children = markdownToBlocks(content);
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            JsonNode root = callJson("PATCH", "/blocks/" + ToolKit.urlEnc(pageId) + "/children",
                    Map.of("children", children), token);
            res.put("pageId", pageId);
            res.put("appendedBlocks", root.path("results").size());
            return res;
        }

        String parentPageId = ToolKit.optStr(in, "parentPageId", "");
        String dataSourceId = ToolKit.optStr(in, "dataSourceId", "");
        if (parentPageId.isEmpty() && dataSourceId.isEmpty()) {
            throw new IllegalArgumentException("parentPageId or dataSourceId is required for create");
        }
        String title = ToolKit.reqStr(in, "title");
        String content = ToolKit.optStr(in, "content", "");
        String propsJson = ToolKit.optStr(in, "propertiesJson", "");

        Map<String, Object> body = new LinkedHashMap<>();
        if (!dataSourceId.isEmpty()) {
            if ("2022-06-28".equals(notionVersion())) {
                body.put("parent", Map.of("type", "database_id", "database_id", dataSourceId));
            } else {
                body.put("parent", Map.of("type", "data_source_id", "data_source_id", dataSourceId));
            }
        } else {
            body.put("parent", Map.of("type", "page_id", "page_id", parentPageId));
        }

        ObjectNode props = propsJson.isEmpty()
                ? KernelEvent.MAPPER.createObjectNode()
                : (ObjectNode) KernelEvent.MAPPER.readTree(propsJson);
        if (!props.has("title") && !props.has("Name") && parentPageId.length() > 0) {
            props.set("title", titleProperty(title));
        } else if (props.isEmpty()) {
            props.set("Name", titleProperty(title));
        }
        body.put("properties", props);
        if (!content.isEmpty()) body.put("children", markdownToBlocks(content));

        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        JsonNode created = callJson("POST", "/pages", body, token);
        res.set("page", summarizeObject(created));
        return res;
    }

    // ── Notion JSON / Markdown helpers ────────────────────────────────────────

    static ObjectNode summarizeObject(JsonNode n) {
        ObjectNode o = KernelEvent.MAPPER.createObjectNode();
        o.put("id", n.path("id").asText(""));
        o.put("object", n.path("object").asText(""));
        o.put("url", n.path("url").asText(""));
        o.put("lastEditedTime", n.path("last_edited_time").asText(""));
        String title = extractTitle(n);
        if (!title.isEmpty()) o.put("title", title);
        return o;
    }

    static String extractTitle(JsonNode n) {
        if (n.has("title") && n.get("title").isArray()) return plainText(n.get("title"));
        JsonNode props = n.path("properties");
        if (props.isObject()) {
            for (var it = props.fields(); it.hasNext(); ) {
                JsonNode p = it.next().getValue();
                if ("title".equals(p.path("type").asText(""))) return plainText(p.path("title"));
            }
        }
        return "";
    }

    static String plainText(JsonNode richTextArr) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode rt : richTextArr) sb.append(rt.path("plain_text").asText(""));
        return sb.toString();
    }

    static void appendBlockMarkdown(StringBuilder sb, JsonNode b) {
        String type = b.path("type").asText("");
        JsonNode data = b.path(type);
        String text = plainText(data.path("rich_text"));
        switch (type) {
            case "heading_1" -> sb.append("# ").append(text).append("\n");
            case "heading_2" -> sb.append("## ").append(text).append("\n");
            case "heading_3" -> sb.append("### ").append(text).append("\n");
            case "bulleted_list_item" -> sb.append("- ").append(text).append("\n");
            case "numbered_list_item" -> sb.append("1. ").append(text).append("\n");
            case "to_do" -> sb.append(data.path("checked").asBoolean(false) ? "- [x] " : "- [ ] ").append(text).append("\n");
            case "quote", "callout" -> sb.append("> ").append(text).append("\n");
            case "code" -> sb.append("```").append(data.path("language").asText("")).append("\n")
                    .append(text).append("\n```\n");
            case "divider" -> sb.append("---\n");
            default -> { if (!text.isEmpty()) sb.append(text).append("\n"); }
        }
    }

    static List<Map<String, Object>> markdownToBlocks(String content) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String raw : content.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty()) continue;
            if (line.startsWith("### ")) out.add(textBlock("heading_3", line.substring(4).strip()));
            else if (line.startsWith("## ")) out.add(textBlock("heading_2", line.substring(3).strip()));
            else if (line.startsWith("# ")) out.add(textBlock("heading_1", line.substring(2).strip()));
            else if (line.startsWith("- [ ] ") || line.startsWith("- [x] ")) {
                Map<String, Object> inner = new LinkedHashMap<>(richTextMap(line.substring(6).strip()));
                inner.put("checked", line.startsWith("- [x] "));
                out.add(Map.of("object", "block", "type", "to_do", "to_do", inner));
            } else if (line.startsWith("- ") || line.startsWith("* ")) {
                out.add(textBlock("bulleted_list_item", line.substring(2).strip()));
            } else if (line.startsWith("> ")) {
                out.add(textBlock("quote", line.substring(2).strip()));
            } else {
                out.add(textBlock("paragraph", ToolKit.cut(line, 1900)));
            }
            if (out.size() >= 100) break;
        }
        return out;
    }

    static Map<String, Object> textBlock(String type, String text) {
        return Map.of("object", "block", "type", type, type, richTextMap(text));
    }

    static Map<String, Object> richTextMap(String text) {
        return Map.of("rich_text", List.of(Map.of("type", "text", "text", Map.of("content", text))));
    }

    static ArrayNode titleProperty(String title) {
        ArrayNode arr = KernelEvent.MAPPER.createArrayNode();
        ObjectNode item = arr.addObject();
        item.put("type", "text");
        item.putObject("text").put("content", title);
        return arr;
    }

    // ── HTTP helpers ──────────────────────────────────────────────────────────

    static JsonNode callJson(String method, String pathAndQuery, Object jsonBody, String token) throws Exception {
        String base = ApiClient.resolveBaseUrl(config, "apiBaseUrl", "NOTION_API_URL", "https://api.notion.com/v1");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Notion-Version", notionVersion());
        h.put("Accept", "application/json");
        h.put("User-Agent", ToolKit.cfgStr(config, "userAgent", null, "MK8-NotionTool"));
        String bodyStr = null;
        if (jsonBody != null) {
            h.put("Content-Type", "application/json");
            bodyStr = KernelEvent.MAPPER.writeValueAsString(jsonBody);
        }
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 20, 1, 120);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 4096L, 20_971_520L);
        ApiClient.HttpResult r = ApiClient.request(method, URI.create(base + pathAndQuery), h, bodyStr, timeout, maxBytes);
        return ApiClient.parseJsonOrError(r, "Notion", SECRET_KEY, 400);
    }

    static String notionVersion() {
        return ToolKit.cfgStr(config, "notionVersion", "NOTION_VERSION", "2025-09-03");
    }

    static int limitOf(JsonNode in) {
        int maxCap = ToolKit.cfgInt(config, "maxLimit", 100, 1, 100);
        int defLim = ToolKit.cfgInt(config, "defaultLimit", 25, 1, maxCap);
        return ToolKit.optInt(in, "limit", defLim, 1, maxCap);
    }

    static void putCursor(ObjectNode res, JsonNode root) {
        if (root.path("has_more").asBoolean(false)) {
            String next = root.path("next_cursor").asText("");
            if (!next.isEmpty() && !"null".equals(next)) res.put("nextCursor", next);
        }
    }
}
