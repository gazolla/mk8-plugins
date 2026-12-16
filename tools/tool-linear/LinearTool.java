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
 * LinearTool — native Linear GraphQL API client (zero external CLI).
 *
 * Uses parameterized GraphQL queries/mutations via ApiClient.postGraphql with LINEAR_API_KEY
 * from the MK8 Vault (or env fallback). All endpoints, team defaults and limits come dynamically
 * from plugin.json "config" + envFrom.
 */
public class LinearTool {

    static final String PREFIX = "capability.tool.linear.";
    static final String SECRET_KEY = "LINEAR_API_KEY";
    static final String TOKEN_HINT = "create a Personal API Key in Linear Settings -> API and store it in the vault";
    static volatile PluginConfig config;

    static final String Q_TEAMS = """
            query($first: Int!) {
              teams(first: $first) { nodes { id key name } }
            }""";

    static final String Q_TEAM_STATES = """
            query($id: String!, $first: Int!) {
              team(id: $id) {
                id key name
                states(first: $first) { nodes { id name type position } }
              }
            }""";

    static final String Q_TEAM_CYCLES = """
            query($id: String!, $first: Int!) {
              team(id: $id) {
                id key name
                cycles(first: $first) { nodes { id number name startsAt endsAt progress } }
              }
            }""";

    static final String Q_ISSUES_LIST = """
            query($first: Int!, $filter: IssueFilter) {
              issues(first: $first, filter: $filter) {
                nodes {
                  id identifier title priority priorityLabel url updatedAt
                  state { id name type }
                  team { id key name }
                  assignee { id name }
                }
              }
            }""";

    static final String Q_ISSUE_SEARCH = """
            query($term: String!, $first: Int!) {
              searchIssues(term: $term, first: $first) {
                nodes {
                  id identifier title priority priorityLabel url updatedAt
                  state { id name type }
                  team { id key name }
                  assignee { id name }
                }
              }
            }""";

    static final String Q_ISSUE_GET = """
            query($id: String!) {
              issue(id: $id) {
                id identifier title description priority priorityLabel url createdAt updatedAt
                state { id name type }
                team { id key name }
                assignee { id name }
                labels { nodes { id name } }
                comments(first: 20) { nodes { id body createdAt user { name } } }
              }
            }""";

    static final String M_ISSUE_CREATE = """
            mutation($input: IssueCreateInput!) {
              issueCreate(input: $input) {
                success
                issue { id identifier title url state { id name } team { id key } }
              }
            }""";

    static final String M_ISSUE_UPDATE = """
            mutation($id: String!, $input: IssueUpdateInput!) {
              issueUpdate(id: $id, input: $input) {
                success
                issue { id identifier title url state { id name } }
              }
            }""";

    static final String M_COMMENT_CREATE = """
            mutation($input: CommentCreateInput!) {
              commentCreate(input: $input) {
                success
                comment { id createdAt url }
              }
            }""";

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "teams",       LinearTool::teams,
            PREFIX + "issues",      LinearTool::issues,
            PREFIX + "issue_write", LinearTool::issueWrite
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, LinearTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object teams(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("list", "states", "cycles").contains(op)) {
            throw new IllegalArgumentException("unsupported teams op: " + op);
        }
        int limit = limitOf(in);
        String teamId = resolveTeamId(in);
        if (!"list".equals(op) && teamId.isEmpty()) {
            throw new IllegalArgumentException("teamId is required for " + op + " (or configure LINEAR_TEAM_ID)");
        }
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        ObjectNode res = ToolKit.resultEnvelope("tool-linear", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("list".equals(op)) {
            JsonNode data = gql(Q_TEAMS, Map.of("first", limit), token);
            JsonNode nodes = data.path("teams").path("nodes");
            res.set("teams", nodes);
            res.put("count", nodes.size());
        } else if ("states".equals(op)) {
            JsonNode data = gql(Q_TEAM_STATES, Map.of("id", teamId, "first", limit), token);
            JsonNode team = data.path("team");
            res.put("teamId", team.path("id").asText(teamId));
            res.set("states", team.path("states").path("nodes"));
            res.put("count", team.path("states").path("nodes").size());
        } else {
            JsonNode data = gql(Q_TEAM_CYCLES, Map.of("id", teamId, "first", limit), token);
            JsonNode team = data.path("team");
            res.put("teamId", team.path("id").asText(teamId));
            res.set("cycles", team.path("cycles").path("nodes"));
            res.put("count", team.path("cycles").path("nodes").size());
        }
        return res;
    }

    static Object issues(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("list", "search", "get").contains(op)) {
            throw new IllegalArgumentException("unsupported issues op: " + op);
        }
        int limit = limitOf(in);
        int maxBody = ToolKit.cfgInt(config, "maxBodyChars", 8000, 200, 50_000);

        if ("get".equals(op)) {
            String issueId = ToolKit.reqStr(in, "issueId");
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            JsonNode data = gql(Q_ISSUE_GET, Map.of("id", issueId), token);
            JsonNode issue = data.path("issue");
            if (issue.isMissingNode() || issue.isNull()) throw new IllegalArgumentException("issue not found: " + issueId);
            ObjectNode outIssue = issue.deepCopy();
            if (outIssue.has("description")) {
                outIssue.put("description", ToolKit.cut(outIssue.path("description").asText(""), maxBody));
            }
            ObjectNode res = ToolKit.resultEnvelope("tool-linear", ToolKit.UNTRUSTED_DATA_NOTE);
            res.set("issue", outIssue);
            return res;
        }

        if ("search".equals(op)) {
            String query = ToolKit.reqStr(in, "query");
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            JsonNode data = gql(Q_ISSUE_SEARCH, Map.of("term", query, "first", limit), token);
            JsonNode nodes = data.path("searchIssues").path("nodes");
            ObjectNode res = ToolKit.resultEnvelope("tool-linear", ToolKit.UNTRUSTED_DATA_NOTE);
            res.put("query", query);
            res.set("issues", nodes);
            res.put("count", nodes.size());
            return res;
        }

        String teamId = resolveTeamId(in);
        String state = ToolKit.optStr(in, "state", "");
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        Map<String, Object> filter = new LinkedHashMap<>();
        if (!teamId.isEmpty()) filter.put("team", Map.of("id", Map.of("eq", teamId)));
        if (!state.isEmpty()) filter.put("state", Map.of("name", Map.of("eqIgnoreCase", state)));
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("first", limit);
        if (!filter.isEmpty()) vars.put("filter", filter);

        JsonNode data = gql(Q_ISSUES_LIST, vars, token);
        JsonNode nodes = data.path("issues").path("nodes");
        ObjectNode res = ToolKit.resultEnvelope("tool-linear", ToolKit.UNTRUSTED_DATA_NOTE);
        res.set("issues", nodes);
        res.put("count", nodes.size());
        return res;
    }

    static Object issueWrite(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("create", "update", "comment").contains(op)) {
            throw new IllegalArgumentException("unsupported issue_write op: " + op);
        }
        ObjectNode res = ToolKit.resultEnvelope("tool-linear", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);

        if ("create".equals(op)) {
            String title = ToolKit.reqStr(in, "title");
            String teamId = resolveTeamId(in);
            if (teamId.isEmpty()) throw new IllegalArgumentException("teamId is required for create (or set LINEAR_TEAM_ID)");
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("teamId", teamId);
            input.put("title", title);
            putOpt(in, "description", input, "description");
            putOpt(in, "stateId", input, "stateId");
            putOpt(in, "assigneeId", input, "assigneeId");
            if (in.hasNonNull("priority")) input.put("priority", ToolKit.optInt(in, "priority", 0, 0, 4));
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            JsonNode data = gql(M_ISSUE_CREATE, Map.of("input", input), token);
            res.set("result", data.path("issueCreate"));
            return res;
        }

        if ("update".equals(op)) {
            String issueId = ToolKit.reqStr(in, "issueId");
            Map<String, Object> input = new LinkedHashMap<>();
            putOpt(in, "title", input, "title");
            putOpt(in, "description", input, "description");
            putOpt(in, "stateId", input, "stateId");
            putOpt(in, "assigneeId", input, "assigneeId");
            if (in.hasNonNull("priority")) input.put("priority", ToolKit.optInt(in, "priority", 0, 0, 4));
            if (input.isEmpty()) throw new IllegalArgumentException("provide at least one field to update");
            String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
            JsonNode data = gql(M_ISSUE_UPDATE, Map.of("id", issueId, "input", input), token);
            res.set("result", data.path("issueUpdate"));
            return res;
        }

        String issueId = ToolKit.reqStr(in, "issueId");
        String body = ToolKit.reqStr(in, "body");
        String token = ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
        JsonNode data = gql(M_COMMENT_CREATE, Map.of("input", Map.of("issueId", issueId, "body", body)), token);
        res.set("result", data.path("commentCreate"));
        return res;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static JsonNode gql(String query, Map<String, Object> vars, String token) throws Exception {
        URI uri = URI.create(ApiClient.resolveBaseUrl(config, "apiBaseUrl", "LINEAR_API_URL", "https://api.linear.app/graphql"));
        String auth = token.regionMatches(true, 0, "Bearer ", 0, 7) ? token : authPrefix() + token;
        Map<String, String> h = Map.of(
                "Authorization", auth,
                "User-Agent", ToolKit.cfgStr(config, "userAgent", null, "MK8-LinearTool"));
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 20, 1, 120);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 4096L, 20_971_520L);
        return ApiClient.postGraphql(uri, h, query, vars, "Linear", SECRET_KEY, timeout, maxBytes, 400);
    }

    static String authPrefix() {
        String p = ToolKit.cfgStr(config, "authHeaderPrefix", null, "");
        return p.isEmpty() ? "" : p + " ";
    }

    static String resolveTeamId(JsonNode in) {
        return ToolKit.optStr(in, "teamId", ToolKit.cfgStr(config, "defaultTeamId", "LINEAR_TEAM_ID", ""));
    }

    static int limitOf(JsonNode in) {
        int maxCap = ToolKit.cfgInt(config, "maxLimit", 50, 1, 100);
        int defLim = ToolKit.cfgInt(config, "defaultLimit", 20, 1, maxCap);
        return ToolKit.optInt(in, "limit", defLim, 1, maxCap);
    }

    static void putOpt(JsonNode in, String inField, Map<String, Object> out, String outField) {
        String v = ToolKit.optStr(in, inField, "");
        if (!v.isEmpty()) out.put(outField, v);
    }
}
