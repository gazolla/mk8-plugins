// Part of the Discord channel plugin — no JBang header (included via //SOURCES by DiscordPlugin).
//
// Discord's REST API (v10) over java.net.http: JSON calls and multipart uploads, with the rate limits
// Discord asks every client to respect — a 429 waits its retry_after (seconds) and retries, a bucket
// whose X-RateLimit-Remaining hit 0 waits its X-RateLimit-Reset-After before the next call, and a
// 502/503 is retried once. The token is read on every call (a corrected vault secret counts at once).

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class DiscordRest {

    static final String USER_AGENT = "DiscordBot (https://github.com/gazolla/MK8, 1.0.0) Kiwi";
    static final int MAX_RETRIES = 4;

    record Resp(int status, String body) {
        boolean ok() { return status >= 200 && status < 300; }
        JsonNode json() {
            try { return body == null || body.isBlank() ? KernelEvent.MAPPER.createObjectNode() : KernelEvent.MAPPER.readTree(body); }
            catch (Exception e) { return KernelEvent.MAPPER.createObjectNode(); }
        }
        /** Discord's JSON error code (e.g. 50007 cannot DM this user), 0 when none. */
        int code() { return json().path("code").asInt(0); }
        String describe() { return "HTTP " + status + (body == null || body.isBlank() ? "" : " " + DiscordText.truncate(body, 300)); }
    }

    final String base;
    final Supplier<String> token;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    /** Bucket key → when it may be called again (epoch ms). */
    final Map<String, Long> blockedUntil = new ConcurrentHashMap<>();
    volatile long globalUntil = 0;

    DiscordRest(String base, Supplier<String> token) {
        this.base = base.replaceAll("/+$", "");
        this.token = token;
    }

    Resp get(String path) throws Exception { return call("GET", path, null); }
    Resp post(String path, Object body) throws Exception { return call("POST", path, body); }
    Resp patch(String path, Object body) throws Exception { return call("PATCH", path, body); }
    Resp put(String path, Object body) throws Exception { return call("PUT", path, body); }
    Resp delete(String path) throws Exception { return call("DELETE", path, null); }

    Resp call(String method, String path, Object body) throws Exception {
        byte[] bytes = body == null ? null : KernelEvent.MAPPER.writeValueAsBytes(body);
        return send(method, path, bytes, bytes == null ? null : "application/json");
    }

    /** A message with files: payload_json plus files[n], each listed in attachments[{id: n, filename}]. */
    Resp upload(String method, String path, Map<String, Object> payload, List<Path> files) throws Exception {
        String boundary = "kiwi" + UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> p = new LinkedHashMap<>(payload);
        List<Map<String, Object>> atts = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) atts.add(Map.of("id", i, "filename", files.get(i).getFileName().toString()));
        p.put("attachments", atts);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        part(out, boundary, "payload_json", null, "application/json", KernelEvent.MAPPER.writeValueAsBytes(p));
        for (int i = 0; i < files.size(); i++)
            part(out, boundary, "files[" + i + "]", files.get(i).getFileName().toString(), "application/octet-stream", Files.readAllBytes(files.get(i)));
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return send(method, path, out.toByteArray(), "multipart/form-data; boundary=" + boundary);
    }

    static void part(ByteArrayOutputStream out, String boundary, String name, String filename, String type, byte[] data) throws Exception {
        String safeName = filename == null ? null : filename.replaceAll("[\"\\r\\n]", "_");
        String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\""
                + (safeName == null ? "" : "; filename=\"" + safeName + "\"") + "\r\nContent-Type: " + type + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    Resp send(String method, String path, byte[] body, String contentType) throws Exception {
        String bucket = bucketOf(method, path);
        for (int attempt = 0; ; attempt++) {
            waitFor(bucket);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(60))
                    .header("User-Agent", USER_AGENT)
                    .header("Authorization", "Bot " + Objects.requireNonNullElse(token.get(), ""));
            if (body != null) b.header("Content-Type", contentType).method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            else b.method(method, HttpRequest.BodyPublishers.noBody());
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            remember(bucket, r);
            if (r.statusCode() == 429 && attempt < MAX_RETRIES) {
                double after = retryAfter(r);
                long until = System.currentTimeMillis() + (long) Math.ceil(after * 1000) + 50;
                if (isGlobal(r)) globalUntil = until; else blockedUntil.put(bucket, until);
                continue;
            }
            if ((r.statusCode() == 502 || r.statusCode() == 503) && attempt == 0) { Thread.sleep(1000); continue; }
            return new Resp(r.statusCode(), r.body());
        }
    }

    void waitFor(String bucket) throws InterruptedException {
        long until = Math.max(globalUntil, blockedUntil.getOrDefault(bucket, 0L));
        long wait = until - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(Math.min(wait, 60_000));
    }

    void remember(String bucket, HttpResponse<?> r) {
        var h = r.headers();
        if (h.firstValue("X-RateLimit-Remaining").map(String::strip).orElse("1").equals("0")) {
            double after = h.firstValue("X-RateLimit-Reset-After").map(DiscordRest::parse).orElse(1.0);
            blockedUntil.put(bucket, System.currentTimeMillis() + (long) Math.ceil(after * 1000));
        }
    }

    /** retry_after from the body (seconds, a float), else the Retry-After header, else 1 s. */
    static double retryAfter(HttpResponse<String> r) {
        try {
            JsonNode j = KernelEvent.MAPPER.readTree(r.body());
            if (j.has("retry_after")) return Math.max(0, j.path("retry_after").asDouble(1));
        } catch (Exception ignored) { }
        return r.headers().firstValue("Retry-After").map(DiscordRest::parse).orElse(1.0);
    }

    static boolean isGlobal(HttpResponse<String> r) {
        if (r.headers().firstValue("X-RateLimit-Global").map("true"::equalsIgnoreCase).orElse(false)) return true;
        try { return KernelEvent.MAPPER.readTree(r.body()).path("global").asBoolean(false); } catch (Exception e) { return false; }
    }

    static double parse(String s) {
        try { return Double.parseDouble(s.strip()); } catch (Exception e) { return 1.0; }
    }

    /** Routes share a bucket per method, route shape and major parameter (the channel id is kept). */
    static String bucketOf(String method, String path) {
        String p = path.split("\\?", 2)[0]
                .replaceAll("(/messages)/\\d+", "$1/:id")
                .replaceAll("(/reactions)/[^/]+", "$1/:emoji")
                .replaceAll("(/interactions)/\\d+/[^/]+", "$1/:id/:token")
                .replaceAll("(/webhooks/\\d+)/[^/]+", "$1/:token");
        return method + " " + p;
    }

    static String enc(String s) { return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }
}
