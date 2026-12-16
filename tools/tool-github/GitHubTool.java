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
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * GitHubTool — native GitHub REST API v3 client (zero external CLI).
 *
 * All parameters (base URL, API version, timeouts, pagination and truncation caps) come from
 * plugin.json "config" and optional environment overrides (GITHUB_API_URL, GITHUB_DEFAULT_OWNER).
 * GITHUB_TOKEN comes from the Vault (or environment) and is optional for public read-only calls.
 */
public class GitHubTool {

    static final String PREFIX = "capability.tool.github.";
    static final String SECRET_KEY = "GITHUB_TOKEN";
    static final String TOKEN_HINT = "set GITHUB_TOKEN in the vault (https://github.com/settings/tokens)";
    static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_.-]{1,100}");
    static volatile PluginConfig config;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "search",      GitHubTool::search,
            PREFIX + "repo",        GitHubTool::repo,
            PREFIX + "issues",      GitHubTool::issues,
            PREFIX + "pulls",       GitHubTool::pulls,
            PREFIX + "actions",     GitHubTool::actions,
            PREFIX + "issue_write", GitHubTool::issueWrite,
            PREFIX + "pull_write",  GitHubTool::pullWrite
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, GitHubTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object search(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String kind = ToolKit.reqStr(in, "kind").toLowerCase(Locale.ROOT);
        if (!Set.of("repositories", "code", "issues", "users").contains(kind)) {
            throw new IllegalArgumentException("unsupported search kind: " + kind);
        }
        String query = ToolKit.reqStr(in, "query");
        String sort = ToolKit.optStr(in, "sort", "");
        String order = ToolKit.optStr(in, "order", "desc").toLowerCase(Locale.ROOT);
        if (!order.equals("desc") && !order.equals("asc")) throw new IllegalArgumentException("order must be desc or asc");
        int limit = limitOf(in);

        StringBuilder url = new StringBuilder(baseUrl()).append("/search/").append(kind)
                .append("?q=").append(ToolKit.urlEnc(query))
                .append("&order=").append(order)
                .append("&per_page=").append(limit);
        if (!sort.isEmpty()) url.append("&sort=").append(ToolKit.urlEnc(sort));

        JsonNode data = getJson(url.toString(), ev.sessionId(), "application/vnd.github+json");
        ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("kind", kind);
        res.put("totalCount", data.path("total_count").asInt(0));
        ArrayNode items = res.putArray("items");
        for (JsonNode it : data.path("items")) {
            ObjectNode row = items.addObject();
            switch (kind) {
                case "repositories" -> {
                    row.put("fullName", it.path("full_name").asText(""));
                    row.put("description", ToolKit.cut(it.path("description").asText(""), 300));
                    row.put("language", it.path("language").asText(""));
                    row.put("stars", it.path("stargazers_count").asInt(0));
                    row.put("updatedAt", it.path("updated_at").asText(""));
                    row.put("url", it.path("html_url").asText(""));
                }
                case "code" -> {
                    row.put("repo", it.path("repository").path("full_name").asText(""));
                    row.put("path", it.path("path").asText(""));
                    row.put("url", it.path("html_url").asText(""));
                }
                case "issues" -> {
                    row.put("number", it.path("number").asInt(0));
                    row.put("title", it.path("title").asText(""));
                    row.put("state", it.path("state").asText(""));
                    row.put("isPullRequest", it.has("pull_request"));
                    row.put("user", it.path("user").path("login").asText(""));
                    row.put("url", it.path("html_url").asText(""));
                }
                default -> {
                    row.put("login", it.path("login").asText(""));
                    row.put("type", it.path("type").asText(""));
                    row.put("url", it.path("html_url").asText(""));
                }
            }
            if (items.size() >= limit) break;
        }
        return res;
    }

    static Object repo(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String slug = resolveRepo(ToolKit.reqStr(in, "repo"));
        String path = normalizePath(ToolKit.optStr(in, "path", ""));
        String ref = ToolKit.optStr(in, "ref", "");
        int limit = limitOf(in);
        String base = baseUrl() + "/repos/" + slug;

        return switch (op) {
            case "get" -> {
                JsonNode r = getJson(base, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("fullName", r.path("full_name").asText(""));
                res.put("description", r.path("description").asText(""));
                res.put("private", r.path("private").asBoolean(false));
                res.put("defaultBranch", r.path("default_branch").asText(""));
                res.put("language", r.path("language").asText(""));
                res.put("stars", r.path("stargazers_count").asInt(0));
                res.put("forks", r.path("forks_count").asInt(0));
                res.put("openIssues", r.path("open_issues_count").asInt(0));
                res.put("pushedAt", r.path("pushed_at").asText(""));
                res.put("url", r.path("html_url").asText(""));
                yield res;
            }
            case "tree", "file" -> {
                StringBuilder u = new StringBuilder(base).append("/contents");
                if (!path.isEmpty()) {
                    for (String seg : path.split("/")) u.append("/").append(ToolKit.urlEnc(seg));
                }
                if (!ref.isEmpty()) u.append("?ref=").append(ToolKit.urlEnc(ref));
                JsonNode node = getJson(u.toString(), ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("path", path);
                if (node.isArray()) {
                    ArrayNode entries = res.putArray("entries");
                    for (JsonNode e : node) {
                        ObjectNode item = entries.addObject();
                        item.put("name", e.path("name").asText(""));
                        item.put("path", e.path("path").asText(""));
                        item.put("type", e.path("type").asText(""));
                        item.put("size", e.path("size").asLong(0));
                        if (entries.size() >= limit) break;
                    }
                    res.put("totalReturned", entries.size());
                } else {
                    res.put("name", node.path("name").asText(""));
                    res.put("sha", node.path("sha").asText(""));
                    res.put("size", node.path("size").asLong(0));
                    res.put("url", node.path("html_url").asText(""));
                    if ("file".equals(op)) {
                        String rawB64 = node.path("content").asText("").replaceAll("\\s+", "");
                        String decoded = rawB64.isEmpty() ? ""
                                : new String(Base64.getDecoder().decode(rawB64), StandardCharsets.UTF_8);
                        res.put("content", ToolKit.cut(decoded, maxBodyChars()));
                    }
                }
                yield res;
            }
            case "releases" -> {
                JsonNode arr = getJson(base + "/releases?per_page=" + limit, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                ArrayNode list = res.putArray("releases");
                for (JsonNode rel : arr) {
                    ObjectNode item = list.addObject();
                    item.put("tag", rel.path("tag_name").asText(""));
                    item.put("name", rel.path("name").asText(""));
                    item.put("prerelease", rel.path("prerelease").asBoolean(false));
                    item.put("publishedAt", rel.path("published_at").asText(""));
                    item.put("body", ToolKit.cut(rel.path("body").asText(""), 1500));
                    item.put("url", rel.path("html_url").asText(""));
                }
                yield res;
            }
            default -> throw new IllegalArgumentException("unsupported repo op: " + op);
        };
    }

    static Object issues(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String slug = resolveRepo(ToolKit.reqStr(in, "repo"));
        int limit = limitOf(in);
        String base = baseUrl() + "/repos/" + slug + "/issues";

        return switch (op) {
            case "list" -> {
                String state = ToolKit.optStr(in, "state", "open").toLowerCase(Locale.ROOT);
                if (!Set.of("open", "closed", "all").contains(state)) throw new IllegalArgumentException("invalid state: " + state);
                String labels = ToolKit.optStr(in, "labels", "");
                StringBuilder u = new StringBuilder(base).append("?state=").append(state).append("&per_page=").append(limit);
                if (!labels.isEmpty()) u.append("&labels=").append(ToolKit.urlEnc(labels));
                JsonNode arr = getJson(u.toString(), ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                ArrayNode items = res.putArray("issues");
                for (JsonNode it : arr) {
                    if (it.has("pull_request")) continue;
                    ObjectNode row = items.addObject();
                    row.put("number", it.path("number").asInt(0));
                    row.put("title", it.path("title").asText(""));
                    row.put("state", it.path("state").asText(""));
                    row.put("user", it.path("user").path("login").asText(""));
                    row.put("comments", it.path("comments").asInt(0));
                    row.put("updatedAt", it.path("updated_at").asText(""));
                    row.put("url", it.path("html_url").asText(""));
                }
                yield res;
            }
            case "get" -> {
                long num = ToolKit.reqPosLong(in, "number");
                JsonNode it = getJson(base + "/" + num, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("number", it.path("number").asInt(0));
                res.put("title", it.path("title").asText(""));
                res.put("state", it.path("state").asText(""));
                res.put("user", it.path("user").path("login").asText(""));
                res.put("body", ToolKit.cut(it.path("body").asText(""), maxBodyChars()));
                res.put("url", it.path("html_url").asText(""));
                yield res;
            }
            case "comments" -> {
                long num = ToolKit.reqPosLong(in, "number");
                JsonNode arr = getJson(base + "/" + num + "/comments?per_page=" + limit, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("number", num);
                ArrayNode items = res.putArray("comments");
                for (JsonNode c : arr) {
                    ObjectNode row = items.addObject();
                    row.put("id", c.path("id").asLong(0));
                    row.put("user", c.path("user").path("login").asText(""));
                    row.put("createdAt", c.path("created_at").asText(""));
                    row.put("body", ToolKit.cut(c.path("body").asText(""), 2000));
                }
                yield res;
            }
            default -> throw new IllegalArgumentException("unsupported issues op: " + op);
        };
    }

    static Object pulls(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String slug = resolveRepo(ToolKit.reqStr(in, "repo"));
        int limit = limitOf(in);
        String base = baseUrl() + "/repos/" + slug + "/pulls";

        return switch (op) {
            case "list" -> {
                String state = ToolKit.optStr(in, "state", "open").toLowerCase(Locale.ROOT);
                if (!Set.of("open", "closed", "all").contains(state)) throw new IllegalArgumentException("invalid state: " + state);
                JsonNode arr = getJson(base + "?state=" + state + "&per_page=" + limit, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                ArrayNode items = res.putArray("pulls");
                for (JsonNode pr : arr) {
                    ObjectNode row = items.addObject();
                    row.put("number", pr.path("number").asInt(0));
                    row.put("title", pr.path("title").asText(""));
                    row.put("state", pr.path("state").asText(""));
                    row.put("draft", pr.path("draft").asBoolean(false));
                    row.put("user", pr.path("user").path("login").asText(""));
                    row.put("head", pr.path("head").path("ref").asText(""));
                    row.put("base", pr.path("base").path("ref").asText(""));
                    row.put("url", pr.path("html_url").asText(""));
                }
                yield res;
            }
            case "get" -> {
                long num = ToolKit.reqPosLong(in, "number");
                JsonNode pr = getJson(base + "/" + num, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("number", pr.path("number").asInt(0));
                res.put("title", pr.path("title").asText(""));
                res.put("state", pr.path("state").asText(""));
                res.put("merged", pr.path("merged").asBoolean(false));
                res.put("mergeableState", pr.path("mergeable_state").asText(""));
                res.put("head", pr.path("head").path("ref").asText(""));
                res.put("base", pr.path("base").path("ref").asText(""));
                res.put("changedFiles", pr.path("changed_files").asInt(0));
                res.put("additions", pr.path("additions").asInt(0));
                res.put("deletions", pr.path("deletions").asInt(0));
                res.put("body", ToolKit.cut(pr.path("body").asText(""), maxBodyChars()));
                res.put("url", pr.path("html_url").asText(""));
                yield res;
            }
            case "files" -> {
                long num = ToolKit.reqPosLong(in, "number");
                JsonNode arr = getJson(base + "/" + num + "/files?per_page=" + limit, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("number", num);
                ArrayNode items = res.putArray("files");
                for (JsonNode f : arr) {
                    ObjectNode row = items.addObject();
                    row.put("filename", f.path("filename").asText(""));
                    row.put("status", f.path("status").asText(""));
                    row.put("additions", f.path("additions").asInt(0));
                    row.put("deletions", f.path("deletions").asInt(0));
                    row.put("patch", ToolKit.cut(f.path("patch").asText(""), 2500));
                }
                yield res;
            }
            case "diff" -> {
                long num = ToolKit.reqPosLong(in, "number");
                ApiClient.HttpResult r = send("GET", base + "/" + num, ev.sessionId(), "application/vnd.github.v3.diff", null);
                if (r.status() < 200 || r.status() >= 300) throw ApiClient.httpFailure(r, "GitHub", SECRET_KEY, 400);
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("number", num);
                res.put("diff", ToolKit.cut(r.text(), maxDiffChars()));
                yield res;
            }
            case "reviews" -> {
                long num = ToolKit.reqPosLong(in, "number");
                JsonNode arr = getJson(base + "/" + num + "/reviews?per_page=" + limit, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("number", num);
                ArrayNode items = res.putArray("reviews");
                for (JsonNode rv : arr) {
                    ObjectNode row = items.addObject();
                    row.put("user", rv.path("user").path("login").asText(""));
                    row.put("state", rv.path("state").asText(""));
                    row.put("submittedAt", rv.path("submitted_at").asText(""));
                    row.put("body", ToolKit.cut(rv.path("body").asText(""), 2000));
                }
                yield res;
            }
            default -> throw new IllegalArgumentException("unsupported pulls op: " + op);
        };
    }

    static Object actions(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String slug = resolveRepo(ToolKit.reqStr(in, "repo"));
        int limit = limitOf(in);
        String base = baseUrl() + "/repos/" + slug + "/actions";

        return switch (op) {
            case "workflows" -> {
                JsonNode data = getJson(base + "/workflows?per_page=" + limit, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                ArrayNode items = res.putArray("workflows");
                for (JsonNode wf : data.path("workflows")) {
                    ObjectNode row = items.addObject();
                    row.put("id", wf.path("id").asLong(0));
                    row.put("name", wf.path("name").asText(""));
                    row.put("path", wf.path("path").asText(""));
                    row.put("state", wf.path("state").asText(""));
                }
                yield res;
            }
            case "runs" -> {
                String branch = ToolKit.optStr(in, "branch", "");
                String status = ToolKit.optStr(in, "status", "");
                StringBuilder u = new StringBuilder(base).append("/runs?per_page=").append(limit);
                if (!branch.isEmpty()) u.append("&branch=").append(ToolKit.urlEnc(branch));
                if (!status.isEmpty()) u.append("&status=").append(ToolKit.urlEnc(status));
                JsonNode data = getJson(u.toString(), ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                ArrayNode items = res.putArray("runs");
                for (JsonNode run : data.path("workflow_runs")) {
                    ObjectNode row = items.addObject();
                    row.put("id", run.path("id").asLong(0));
                    row.put("name", run.path("name").asText(""));
                    row.put("status", run.path("status").asText(""));
                    row.put("conclusion", run.path("conclusion").asText(""));
                    row.put("branch", run.path("head_branch").asText(""));
                    row.put("event", run.path("event").asText(""));
                    row.put("createdAt", run.path("created_at").asText(""));
                    row.put("url", run.path("html_url").asText(""));
                }
                yield res;
            }
            case "jobs" -> {
                long runId = ToolKit.reqPosLong(in, "runId");
                JsonNode data = getJson(base + "/runs/" + runId + "/jobs?per_page=" + limit, ev.sessionId(), "application/vnd.github+json");
                ObjectNode res = ToolKit.resultEnvelope("tool-github", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("repo", slug);
                res.put("runId", runId);
                ArrayNode items = res.putArray("jobs");
                for (JsonNode job : data.path("jobs")) {
                    ObjectNode row = items.addObject();
                    row.put("id", job.path("id").asLong(0));
                    row.put("name", job.path("name").asText(""));
                    row.put("status", job.path("status").asText(""));
                    row.put("conclusion", job.path("conclusion").asText(""));
                    ArrayNode steps = row.putArray("steps");
                    for (JsonNode st : job.path("steps")) {
                        ObjectNode s = steps.addObject();
                        s.put("name", st.path("name").asText(""));
                        s.put("status", st.path("status").asText(""));
                        s.put("conclusion", st.path("conclusion").asText(""));
                    }
                }
                yield res;
            }
            default -> throw new IllegalArgumentException("unsupported actions op: " + op);
        };
    }

    static Object issueWrite(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String slug = resolveRepo(ToolKit.reqStr(in, "repo"));
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        String base = baseUrl() + "/repos/" + slug + "/issues";

        return switch (op) {
            case "create" -> {
                String title = ToolKit.reqStr(in, "title");
                ObjectNode body = KernelEvent.MAPPER.createObjectNode().put("title", title);
                String text = ToolKit.optStr(in, "body", "");
                if (!text.isEmpty()) body.put("body", text);
                List<String> labels = ToolKit.optStrList(in, "labels");
                if (!labels.isEmpty()) body.set("labels", KernelEvent.MAPPER.valueToTree(labels));
                JsonNode created = sendJson("POST", base, token, body);
                yield Map.of("op", op, "number", created.path("number").asInt(0), "url", created.path("html_url").asText(""));
            }
            case "comment" -> {
                long num = ToolKit.reqPosLong(in, "number");
                String text = ToolKit.reqStr(in, "body");
                JsonNode created = sendJson("POST", base + "/" + num + "/comments", token, Map.of("body", text));
                yield Map.of("op", op, "id", created.path("id").asLong(0), "url", created.path("html_url").asText(""));
            }
            case "close", "reopen" -> {
                long num = ToolKit.reqPosLong(in, "number");
                String state = "close".equals(op) ? "closed" : "open";
                JsonNode updated = sendJson("PATCH", base + "/" + num, token, Map.of("state", state));
                yield Map.of("op", op, "number", updated.path("number").asInt(0), "state", updated.path("state").asText(""));
            }
            case "add_labels" -> {
                long num = ToolKit.reqPosLong(in, "number");
                List<String> labels = ToolKit.optStrList(in, "labels");
                if (labels.isEmpty()) throw new IllegalArgumentException("labels must not be empty");
                JsonNode res = sendJson("POST", base + "/" + num + "/labels", token, Map.of("labels", labels));
                List<String> applied = new ArrayList<>();
                res.forEach(l -> applied.add(l.path("name").asText("")));
                yield Map.of("op", op, "number", num, "labels", applied);
            }
            default -> throw new IllegalArgumentException("unsupported issue_write op: " + op);
        };
    }

    static Object pullWrite(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String slug = resolveRepo(ToolKit.reqStr(in, "repo"));
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        String base = baseUrl() + "/repos/" + slug + "/pulls";

        return switch (op) {
            case "create" -> {
                ObjectNode body = KernelEvent.MAPPER.createObjectNode()
                        .put("title", ToolKit.reqStr(in, "title"))
                        .put("head", ToolKit.reqStr(in, "head"))
                        .put("base", ToolKit.reqStr(in, "base"));
                String text = ToolKit.optStr(in, "body", "");
                if (!text.isEmpty()) body.put("body", text);
                JsonNode created = sendJson("POST", base, token, body);
                yield Map.of("op", op, "number", created.path("number").asInt(0), "url", created.path("html_url").asText(""));
            }
            case "comment" -> {
                long num = ToolKit.reqPosLong(in, "number");
                String text = ToolKit.reqStr(in, "body");
                String commentsUrl = baseUrl() + "/repos/" + slug + "/issues/" + num + "/comments";
                JsonNode created = sendJson("POST", commentsUrl, token, Map.of("body", text));
                yield Map.of("op", op, "id", created.path("id").asLong(0), "url", created.path("html_url").asText(""));
            }
            case "review" -> {
                long num = ToolKit.reqPosLong(in, "number");
                String event = ToolKit.optStr(in, "event", "COMMENT").toUpperCase(Locale.ROOT);
                if (!Set.of("APPROVE", "REQUEST_CHANGES", "COMMENT").contains(event)) {
                    throw new IllegalArgumentException("review event must be APPROVE, REQUEST_CHANGES or COMMENT");
                }
                ObjectNode body = KernelEvent.MAPPER.createObjectNode().put("event", event);
                String text = ToolKit.optStr(in, "body", "");
                if (!text.isEmpty()) body.put("body", text);
                JsonNode created = sendJson("POST", base + "/" + num + "/reviews", token, body);
                yield Map.of("op", op, "id", created.path("id").asLong(0), "state", created.path("state").asText(""));
            }
            case "merge" -> {
                long num = ToolKit.reqPosLong(in, "number");
                String method = ToolKit.optStr(in, "mergeMethod", "merge").toLowerCase(Locale.ROOT);
                if (!Set.of("merge", "squash", "rebase").contains(method)) {
                    throw new IllegalArgumentException("mergeMethod must be merge, squash or rebase");
                }
                ObjectNode body = KernelEvent.MAPPER.createObjectNode().put("merge_method", method);
                String title = ToolKit.optStr(in, "title", "");
                if (!title.isEmpty()) body.put("commit_title", title);
                JsonNode merged = sendJson("PUT", base + "/" + num + "/merge", token, body);
                yield Map.of("op", op, "merged", merged.path("merged").asBoolean(false), "sha", merged.path("sha").asText(""));
            }
            default -> throw new IllegalArgumentException("unsupported pull_write op: " + op);
        };
    }

    // ── Helpers & dynamic configuration ───────────────────────────────────────

    static String baseUrl() throws Exception {
        return ApiClient.resolveBaseUrl(config, "apiBaseUrl", "GITHUB_API_URL", "https://api.github.com");
    }

    static int limitOf(JsonNode in) {
        int max = ToolKit.cfgInt(config, "maxPerPage", 50, 1, 100);
        int def = ToolKit.cfgInt(config, "defaultPerPage", 15, 1, max);
        return ToolKit.optInt(in, "limit", def, 1, max);
    }

    static int maxBodyChars() { return ToolKit.cfgInt(config, "maxBodyChars", 12000, 500, 100000); }
    static int maxDiffChars() { return ToolKit.cfgInt(config, "maxDiffChars", 20000, 500, 100000); }

    static String resolveRepo(String raw) {
        String s = raw.strip();
        if (!s.contains("/")) {
            String defOwner = ToolKit.cfgStr(config, "defaultOwner", "GITHUB_DEFAULT_OWNER", "");
            if (defOwner.isEmpty()) {
                throw new IllegalArgumentException("repo must be 'owner/name' (or set GITHUB_DEFAULT_OWNER)");
            }
            s = defOwner + "/" + s;
        }
        String[] parts = s.split("/", -1);
        if (parts.length != 2 || !validSegment(parts[0]) || !validSegment(parts[1])) {
            throw new IllegalArgumentException("invalid repository slug: '" + raw + "'");
        }
        return parts[0] + "/" + parts[1];
    }

    static boolean validSegment(String s) {
        return !s.equals(".") && !s.equals("..") && SEGMENT.matcher(s).matches();
    }

    static String normalizePath(String raw) {
        String p = raw.replace('\\', '/').replaceAll("^/+", "").replaceAll("/+$", "");
        if (p.isEmpty()) return "";
        for (String seg : p.split("/")) {
            if (seg.equals("..") || seg.equals(".")) throw new IllegalArgumentException("invalid repository path: " + raw);
        }
        return p;
    }

    static JsonNode getJson(String url, String sessionId, String accept) throws Exception {
        return ApiClient.parseJsonOrError(send("GET", url, sessionId, accept, null), "GitHub", SECRET_KEY, 400);
    }

    static JsonNode sendJson(String method, String url, String token, Object payload) throws Exception {
        String json = KernelEvent.MAPPER.writeValueAsString(payload);
        ApiClient.HttpResult r = sendWithToken(method, url, token, "application/vnd.github+json", json);
        return ApiClient.parseJsonOrError(r, "GitHub", SECRET_KEY, 400);
    }

    static ApiClient.HttpResult send(String method, String url, String sessionId, String accept, String jsonBody) throws Exception {
        return sendWithToken(method, url, ApiClient.resolveSecret(SECRET_KEY, sessionId), accept, jsonBody);
    }

    static ApiClient.HttpResult sendWithToken(String method, String url, String token, String accept, String jsonBody) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", accept);
        headers.put("X-GitHub-Api-Version", ToolKit.cfgStr(config, "apiVersion", null, "2022-11-28"));
        headers.put("User-Agent", ToolKit.cfgStr(config, "userAgent", null, "MK8-Kiwi-GitHubTool/1.0"));
        if (token != null && !token.isBlank()) headers.put("Authorization", "Bearer " + token);
        if (jsonBody != null) headers.put("Content-Type", "application/json");
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 20, 5, 120);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 65_536L, 10_485_760L);
        return ApiClient.request(method, URI.create(url), headers, jsonBody, timeout, maxBytes);
    }
}
