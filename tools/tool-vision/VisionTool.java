///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/Workspace.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * VisionTool — what is in a picture, through an OpenRouter model that reads images and the owner's
 * OPENROUTER_API_KEY (environment, else the vault).
 *
 * tool.vision.describe {file, question?} → {result: the description}
 *   file: jpg, png, webp or gif in the workspace (the request's area), at most 20 MB; question: what
 *   to look for (default: describe it, and list the groceries one sees, one per line, with amounts).
 *   Model: MK8_VISION_MODEL, default openai/gpt-6-luna.
 */
public class VisionTool {

    static final String API = env("MK8_VISION_API", "https://openrouter.ai/api/v1/chat/completions");
    static final String MODEL = env("MK8_VISION_MODEL", "openai/gpt-6-luna");
    static final long MAX_BYTES = 20L * 1024 * 1024;
    static final String DEFAULT_QUESTION = "Descreva a imagem em poucas frases, em português. Se houver alimentos, "
            + "produtos de limpeza ou itens de despensa/geladeira, liste cada item numa linha começando com \"- \", "
            + "com a quantidade aproximada (ex.: \"- leite: 2 caixas\"). Se houver texto (nota fiscal, bilhete, "
            + "lista escrita à mão), transcreva-o. Não invente o que não dá para ver.";
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    /** The model call: a chat-completions request → the response body (tests replace it). */
    interface Http { JsonNode post(ObjectNode request) throws Exception; }
    static Http http = VisionTool::send;

    public static void main(String[] args) throws Exception {
        System.out.println("[TOOL-VISION] Starting. Model: " + MODEL + " · workspace: " + Workspace.ROOT);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, VisionTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!"capability.tool.vision.describe".equals(event.type())) return;
        String type, body;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode in = payload.has("input") ? payload.get("input") : payload;
            String result = describe(image(payload, in.path("file").asText("")), in.path("question").asText(""));
            type = "capability.result";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("result", result));
        } catch (Exception e) {
            type = "capability.error";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage())));
            System.out.println("[TOOL-VISION] ERROR: " + e.getMessage());
        }
        PluginBase.publish(KernelEvent.withCorrelation(type, body, "tool-vision", event.correlationId(), event.sessionId()), out);
    }

    /** The picture {@code file} names, inside the request's area (Workspace.resolve). */
    static Path image(JsonNode payload, String file) {
        if (file.isBlank()) throw new IllegalArgumentException("file is required: a picture in the workspace");
        if (Path.of(file).isAbsolute()) throw new SecurityException("use a path relative to the workspace: " + file);
        Path p = Workspace.resolve(payload, file);
        if (!Files.isRegularFile(p)) throw new IllegalArgumentException("picture not found in the workspace: " + file);
        return p;
    }

    static String mime(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        String ext = n.contains(".") ? n.substring(n.lastIndexOf('.') + 1) : "";
        return switch (ext) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            default -> throw new IllegalArgumentException("not a picture this tool reads (jpg, png, webp, gif): " + p.getFileName());
        };
    }

    static String describe(Path p, String question) throws Exception {
        String mime = mime(p);
        long size = Files.size(p);
        if (size == 0) throw new IllegalArgumentException("the picture is empty: " + p.getFileName());
        if (size > MAX_BYTES) throw new IllegalArgumentException("picture too large: " + size / (1024 * 1024) + " MB (at most 20 MB)");
        ObjectNode req = KernelEvent.MAPPER.createObjectNode().put("model", MODEL).put("max_tokens", 1200);
        ObjectNode msg = req.putArray("messages").addObject().put("role", "user");
        var content = msg.putArray("content");
        content.addObject().put("type", "text").put("text", question.isBlank() ? DEFAULT_QUESTION : question.strip());
        content.addObject().put("type", "image_url").putObject("image_url")
                .put("url", "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(p)));
        JsonNode body = http.post(req);
        String text = body.path("choices").path(0).path("message").path("content").asText("").strip();
        if (text.isEmpty()) throw new IllegalStateException("the model gave no description");
        System.out.println("[TOOL-VISION] saw " + p.getFileName() + " (" + size / 1024 + " KB) → " + text.length() + " chars"
                + (body.path("usage").has("cost") ? " · US$ " + body.path("usage").path("cost").asText() : ""));
        return text;
    }

    static JsonNode send(ObjectNode req) throws Exception {
        HttpResponse<byte[]> r = HTTP.send(HttpRequest.newBuilder(URI.create(API))
                .header("Authorization", "Bearer " + key())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMinutes(2))
                .POST(HttpRequest.BodyPublishers.ofString(KernelEvent.MAPPER.writeValueAsString(req)))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
        JsonNode body;
        try { body = KernelEvent.MAPPER.readTree(r.body()); } catch (Exception e) { body = KernelEvent.MAPPER.createObjectNode(); }
        if (r.statusCode() != 200)
            throw new RuntimeException("vision service returned HTTP " + r.statusCode()
                    + (body.path("error").path("message").asText("").isBlank() ? "" : ": " + body.path("error").path("message").asText()));
        return body;
    }

    static String key() {
        String k = System.getenv("OPENROUTER_API_KEY");
        if (k == null || k.isBlank()) k = SecretClient.get("OPENROUTER_API_KEY");
        if (k == null || k.isBlank())
            throw new IllegalStateException("OPENROUTER_API_KEY is not set: ask the owner to provide it (it is kept in the vault)");
        return k;
    }

    static String env(String name, String fallback) {
        return Optional.ofNullable(System.getenv(name)).filter(v -> !v.isBlank()).orElse(fallback);
    }
}
