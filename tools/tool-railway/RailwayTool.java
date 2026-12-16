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
 * RailwayTool — native Railway GraphQL v2 API client (zero external CLI).
 *
 * Uses fixed parameterized GraphQL operations with JSON variables (no string interpolation).
 * Masks variable values by default (config.maskVariableValues) so production secrets never enter
 * LLM chat history. RAILWAY_TOKEN comes from the Vault.
 */
public class RailwayTool {

    static final String PREFIX = "capability.tool.railway.";
    static final String SECRET_KEY = "RAILWAY_TOKEN";
    static final String TOKEN_HINT = "create a token at https://railway.com/account/tokens and store it in the vault";
    static volatile PluginConfig config;

    static final String Q_PROJECTS_LIST = """
            query($first: Int!) {
              projects(first: $first) {
                edges { node { id name description updatedAt } }
              }
            }""";

    static final String Q_PROJECT_GET = """
            query($id: String!) {
              project(id: $id) {
                id name description updatedAt
                environments { edges { node { id name } } }
                services { edges { node { id name } } }
              }
            }""";

    static final String Q_DEPLOYMENTS_LIST = """
            query($input: DeploymentListInput!, $first: Int!) {
              deployments(input: $input, first: $first) {
                edges { node { id status createdAt staticUrl url } }
              }
            }""";

    static final String Q_DEPLOYMENT_GET = """
            query($id: String!) {
              deployment(id: $id) { id status createdAt staticUrl url meta }
            }""";

    static final String Q_DEPLOYMENT_LOGS = """
            query($deploymentId: String!, $limit: Int!) {
              deploymentLogs(deploymentId: $deploymentId, limit: $limit) {
                timestamp severity message
              }
            }""";

    static final String Q_VARIABLES = """
            query($projectId: String!, $environmentId: String!, $serviceId: String) {
              variables(projectId: $projectId, environmentId: $environmentId, serviceId: $serviceId)
            }""";

    static final String M_REDEPLOY = "mutation($id: String!) { deploymentRedeploy(id: $id) { id status } }";
    static final String M_RESTART  = "mutation($id: String!) { deploymentRestart(id: $id) }";
    static final String M_ROLLBACK = "mutation($id: String!) { deploymentRollback(id: $id) }";

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "projects",       RailwayTool::projects,
            PREFIX + "deployments",    RailwayTool::deployments,
            PREFIX + "variables",      RailwayTool::variables,
            PREFIX + "deploy_control", RailwayTool::deployControl
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, RailwayTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    static Object projects(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!op.equals("list") && !op.equals("get")) throw new IllegalArgumentException("unsupported projects op: " + op);
        if ("get".equals(op)) {
            String pid = resolveProjectId(in);
            String token = requireToken(ev);
            JsonNode data = gql(Q_PROJECT_GET, Map.of("id", pid), token);
            ObjectNode res = ToolKit.resultEnvelope("tool-railway", ToolKit.UNTRUSTED_DATA_NOTE);
            res.set("project", data.path("project"));
            return res;
        }
        int limit = limitOf(in);
        String token = requireToken(ev);
        JsonNode data = gql(Q_PROJECTS_LIST, Map.of("first", limit), token);
        ObjectNode res = ToolKit.resultEnvelope("tool-railway", ToolKit.UNTRUSTED_DATA_NOTE);
        ArrayNode items = res.putArray("projects");
        for (JsonNode edge : data.path("projects").path("edges")) items.add(edge.path("node"));
        res.put("count", items.size());
        return res;
    }

    static Object deployments(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        if (!Set.of("list", "get", "logs").contains(op)) {
            throw new IllegalArgumentException("unsupported deployments op: " + op);
        }
        return switch (op) {
            case "list" -> {
                String pid = resolveProjectId(in);
                String sid = ToolKit.optStr(in, "serviceId", "");
                String eid = ToolKit.optStr(in, "environmentId", "");
                int limit = limitOf(in);
                String token = requireToken(ev);
                Map<String, Object> inputObj = new LinkedHashMap<>();
                inputObj.put("projectId", pid);
                if (!sid.isEmpty()) inputObj.put("serviceId", sid);
                if (!eid.isEmpty()) inputObj.put("environmentId", eid);
                JsonNode data = gql(Q_DEPLOYMENTS_LIST, Map.of("input", inputObj, "first", limit), token);
                ObjectNode res = ToolKit.resultEnvelope("tool-railway", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("projectId", pid);
                ArrayNode items = res.putArray("deployments");
                for (JsonNode edge : data.path("deployments").path("edges")) items.add(edge.path("node"));
                res.put("count", items.size());
                yield res;
            }
            case "get" -> {
                String did = ToolKit.reqStr(in, "deploymentId");
                String token = requireToken(ev);
                JsonNode data = gql(Q_DEPLOYMENT_GET, Map.of("id", did), token);
                ObjectNode res = ToolKit.resultEnvelope("tool-railway", ToolKit.UNTRUSTED_DATA_NOTE);
                res.set("deployment", data.path("deployment"));
                yield res;
            }
            default -> {
                String did = ToolKit.reqStr(in, "deploymentId");
                int maxLog = ToolKit.cfgInt(config, "maxLogsLines", 200, 1, 1000);
                int limit = ToolKit.optInt(in, "limit", maxLog, 1, maxLog);
                String token = requireToken(ev);
                JsonNode data = gql(Q_DEPLOYMENT_LOGS, Map.of("deploymentId", did, "limit", limit), token);
                ObjectNode res = ToolKit.resultEnvelope("tool-railway", ToolKit.UNTRUSTED_DATA_NOTE);
                res.put("deploymentId", did);
                ArrayNode lines = res.putArray("logs");
                int maxChars = ToolKit.cfgInt(config, "maxChars", 15000, 500, 100_000);
                int totalChars = 0;
                for (JsonNode entry : data.path("deploymentLogs")) {
                    String msg = entry.path("message").asText("");
                    if (totalChars + msg.length() > maxChars) break;
                    totalChars += msg.length();
                    lines.add(entry);
                }
                res.put("count", lines.size());
                yield res;
            }
        };
    }

    static Object variables(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String pid = resolveProjectId(in);
        String eid = ToolKit.reqStr(in, "environmentId");
        String sid = ToolKit.optStr(in, "serviceId", "");
        String token = requireToken(ev);

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("projectId", pid);
        vars.put("environmentId", eid);
        if (!sid.isEmpty()) vars.put("serviceId", sid);

        JsonNode data = gql(Q_VARIABLES, vars, token);
        boolean mask = ToolKit.cfgBool(config, "maskVariableValues", true);
        ObjectNode res = ToolKit.resultEnvelope("tool-railway", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("projectId", pid);
        res.put("environmentId", eid);
        if (!sid.isEmpty()) res.put("serviceId", sid);
        res.put("masked", mask);
        ObjectNode outVars = res.putObject("variables");
        data.path("variables").fields().forEachRemaining(e -> {
            if (mask) outVars.put(e.getKey(), "***");
            else outVars.set(e.getKey(), e.getValue());
        });
        return res;
    }

    static Object deployControl(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String op = ToolKit.reqStr(in, "op").toLowerCase(Locale.ROOT);
        String did = ToolKit.reqStr(in, "deploymentId");
        String sid = ToolKit.optStr(in, "serviceId", "");
        String eid = ToolKit.optStr(in, "environmentId", "");
        String query = switch (op) {
            case "redeploy" -> M_REDEPLOY;
            case "restart"  -> M_RESTART;
            case "rollback" -> M_ROLLBACK;
            default -> throw new IllegalArgumentException("unsupported deploy_control op: " + op);
        };
        String token = requireToken(ev);
        JsonNode data = gql(query, Map.of("id", did), token);
        ObjectNode res = ToolKit.resultEnvelope("tool-railway", ToolKit.UNTRUSTED_DATA_NOTE);
        res.put("op", op);
        res.put("deploymentId", did);
        if (!sid.isEmpty()) res.put("serviceId", sid);
        if (!eid.isEmpty()) res.put("environmentId", eid);
        res.set("data", data);
        return res;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static String requireToken(KernelEvent ev) {
        return ApiClient.requireSecret(SECRET_KEY, ev.sessionId(), TOKEN_HINT);
    }

    static String resolveProjectId(JsonNode in) {
        String id = ToolKit.optStr(in, "projectId", ToolKit.cfgStr(config, "defaultProjectId", "RAILWAY_PROJECT_ID", ""));
        if (id.isEmpty()) throw new IllegalArgumentException("projectId is required (or set RAILWAY_PROJECT_ID)");
        return id;
    }

    static int limitOf(JsonNode in) {
        int max = ToolKit.cfgInt(config, "maxLimit", 50, 1, 200);
        int def = ToolKit.cfgInt(config, "defaultLimit", 20, 1, max);
        return ToolKit.optInt(in, "limit", def, 1, max);
    }

    static JsonNode gql(String query, Map<String, Object> variables, String token) throws Exception {
        String url = ApiClient.resolveBaseUrl(config, "apiBaseUrl", "RAILWAY_API_URL", "https://backboard.railway.app/graphql/v2");
        String payload = KernelEvent.MAPPER.writeValueAsString(Map.of("query", query, "variables", variables));
        Map<String, String> headers = Map.of(
                "Authorization", "Bearer " + token,
                "Content-Type", "application/json",
                "Accept", "application/json");
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 25, 5, 120);
        long maxBytes = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 65_536L, 10_485_760L);
        JsonNode root = ApiClient.parseJsonOrError(
                ApiClient.request("POST", URI.create(url), headers, payload, timeout, maxBytes),
                "Railway", SECRET_KEY, 400);
        if (root.has("errors") && root.path("errors").isArray() && !root.path("errors").isEmpty()) {
            throw new IllegalStateException("Railway GraphQL error: " + ToolKit.cut(root.path("errors").toString(), 400));
        }
        return root.path("data");
    }
}
