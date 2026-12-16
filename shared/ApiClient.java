// Shared helper — HTTPS JSON/REST/GraphQL client with Vault secret lookup and SSRF guard.
// No JBang header (not an entry point). Included via //SOURCES ../../helpers/ApiClient.java.
//SOURCES Net.java
//SOURCES SecretClient.java
//SOURCES ToolKit.java

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public final class ApiClient {

    public record HttpResult(int status, Map<String, List<String>> headers, byte[] body) {
        public String text() {
            return new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8);
        }
        public String header(String name) {
            if (headers == null) return "";
            for (var e : headers.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
                    return e.getValue().get(0);
                }
            }
            return "";
        }
    }

    @FunctionalInterface
    public interface Transport {
        HttpResult send(String method, URI uri, Map<String, String> headers, byte[] body, int timeoutSeconds, long maxBytes) throws Exception;
    }

    @FunctionalInterface
    public interface SecretLookup {
        String get(String key, String sessionId);
    }

    public static volatile Transport transport = ApiClient::sendPublic;
    public static volatile SecretLookup secretLookup = SecretClient::get;

    private ApiClient() {}

    /** Resolve secret from Vault first (per conversation session), then environment variable fallback. */
    public static String resolveSecret(String key, String sessionId) {
        String v = secretLookup.get(key, sessionId);
        if (v != null && !v.isBlank() && !"-".equals(v.strip())) return v.strip();
        String env = System.getenv(key);
        return (env != null && !env.isBlank()) ? env.strip() : null;
    }

    public static String requireSecret(String key, String sessionId, String hint) {
        String v = resolveSecret(key, sessionId);
        if (v == null) {
            throw new IllegalStateException(key + " is not set" + (hint != null && !hint.isBlank() ? ": " + hint : ""));
        }
        return v;
    }

    /** Resolve base URL from env override -> config -> default, stripped of trailing slash and SSRF-checked. */
    public static String resolveBaseUrl(PluginConfig cfg, String configKey, String envVar, String def) throws Exception {
        String base = ToolKit.cfgStr(cfg, configKey, envVar, def).replaceAll("/+$", "");
        Net.requirePublic(URI.create(base));
        return base;
    }

    public static HttpResult request(String method, URI uri, Map<String, String> headers,
                                     String jsonBody, int timeoutSeconds, long maxBytes) throws Exception {
        byte[] bytes = jsonBody == null ? null : jsonBody.getBytes(StandardCharsets.UTF_8);
        return transport.send(method, uri, headers, bytes, timeoutSeconds, maxBytes);
    }

    public static HttpResult sendPublic(String method, URI uri, Map<String, String> headers,
                                        byte[] body, int timeoutSeconds, long maxBytes) throws Exception {
        Net.requirePublic(uri);
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(timeoutSeconds));
        if (headers != null) headers.forEach(b::header);
        HttpRequest.BodyPublisher pub = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body);
        switch (method.toUpperCase()) {
            case "GET"    -> b.GET();
            case "DELETE" -> b.DELETE();
            case "POST"   -> b.POST(pub);
            case "PUT"    -> b.PUT(pub);
            case "PATCH"  -> b.method("PATCH", pub);
            default       -> throw new IllegalArgumentException("Unsupported HTTP method: " + method);
        }
        HttpResponse<byte[]> resp = Net.CLIENT.send(b.build(), Net.limitedBytes(maxBytes));
        return new HttpResult(resp.statusCode(), resp.headers().map(), resp.body());
    }

    /** Send a parameterized GraphQL POST request and unwrap "data", failing cleanly on HTTP or GraphQL errors. */
    public static JsonNode postGraphql(URI uri, Map<String, String> headers, String query,
                                       Map<String, ?> variables, String serviceName,
                                       String secretKey, int timeoutSeconds, long maxBytes,
                                       int maxErrChars) throws Exception {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("query", query);
        if (variables != null && !variables.isEmpty()) body.put("variables", variables);
        Map<String, String> allHeaders = new java.util.LinkedHashMap<>();
        if (headers != null) allHeaders.putAll(headers);
        allHeaders.putIfAbsent("Content-Type", "application/json");
        allHeaders.putIfAbsent("Accept", "application/json");
        HttpResult r = request("POST", uri, allHeaders,
                KernelEvent.MAPPER.writeValueAsString(body), timeoutSeconds, maxBytes);
        JsonNode root = parseJsonOrError(r, serviceName, secretKey, maxErrChars);
        JsonNode errs = root.path("errors");
        if (errs.isArray() && !errs.isEmpty()) {
            List<String> msgs = new java.util.ArrayList<>();
            for (JsonNode e : errs) msgs.add(e.path("message").asText(e.toString()));
            throw new IllegalStateException(serviceName + " GraphQL error: "
                    + ToolKit.cut(String.join("; ", msgs), maxErrChars));
        }
        return root.path("data");
    }

    public static JsonNode parseJsonOrError(HttpResult r, String serviceName, String secretKey, int maxErrChars) throws Exception {
        String body = r.text();
        if (r.status() >= 200 && r.status() < 300) {
            if (body.isBlank()) return KernelEvent.MAPPER.createObjectNode();
            return KernelEvent.MAPPER.readTree(body);
        }
        throw httpFailure(r, serviceName, secretKey, maxErrChars);
    }

    public static IllegalStateException httpFailure(HttpResult r, String serviceName, String secretKey, int maxErrChars) {
        String detail = extractErrorMessage(r.text());
        String cutDetail = ToolKit.cut(detail, maxErrChars);
        if (r.status() == 401 || r.status() == 403) {
            String secretHint = secretKey != null && !secretKey.isBlank()
                    ? " (check " + secretKey + " in the vault or rate limits)" : "";
            return new IllegalStateException(serviceName + " authentication/permission failed (HTTP "
                    + r.status() + ")" + secretHint + (cutDetail.isEmpty() ? "" : ": " + cutDetail));
        }
        if (r.status() == 429) {
            String retry = r.header("Retry-After");
            return new IllegalStateException(serviceName + " rate limit exceeded (HTTP 429"
                    + (retry.isEmpty() ? "" : ", retry after " + retry + "s") + "): " + cutDetail);
        }
        return new IllegalStateException(serviceName + " HTTP " + r.status()
                + (cutDetail.isEmpty() ? "" : ": " + cutDetail));
    }

    static String extractErrorMessage(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            JsonNode j = KernelEvent.MAPPER.readTree(body);
            if (j.has("message") && j.get("message").isTextual()) return j.get("message").asText();
            if (j.has("error")) {
                JsonNode e = j.get("error");
                if (e.isTextual()) return e.asText();
                if (e.has("message")) return e.get("message").asText();
            }
            if (j.has("errors") && j.get("errors").isArray() && !j.get("errors").isEmpty()) {
                JsonNode first = j.get("errors").get(0);
                return first.has("message") ? first.get("message").asText() : first.toString();
            }
        } catch (Exception ignored) {}
        return body.strip();
    }
}
