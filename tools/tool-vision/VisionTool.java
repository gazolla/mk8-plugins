///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/Net.java
//SOURCES ../../helpers/ToolKit.java
//SOURCES ../../helpers/ApiClient.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * VisionTool — native OpenRouter vision reader & structured multi-image extractor.
 *
 * Keeps tool.vision.describe {file, question?} returning a String for full compatibility with
 * Channel/ChatRender, while adding tool.vision.extract {files[], prompt?, schemaJson?, model?,
 * maxTokens?} for multi-page invoices, receipts, and forms rendered from tool-pdf.
 */
public class VisionTool {

    static final String PREFIX = "capability.tool.vision.";
    static final String SECRET_KEY = "OPENROUTER_API_KEY";
    static final String TOKEN_HINT = "create a key at https://openrouter.ai/keys and store it in the vault";
    static final String MODEL = "openai/gpt-6-luna";
    static final String DEFAULT_PROMPT = "Describe the image concisely. If groceries, pantry items, or household supplies appear, "
            + "list each item on its own line starting with \"- \" and approximate quantities. "
            + "If text (receipt, invoice, handwritten note, label) appears, transcribe it accurately without inventing unreadable parts.";
    static volatile PluginConfig config;

    /** Model call hook preserved for unit tests; null uses ApiClient directly. */
    @FunctionalInterface
    interface Http { JsonNode post(ObjectNode request) throws Exception; }
    static volatile Http http = null;

    static final Map<String, ToolKit.CapHandler> ROUTES = Map.of(
            PREFIX + "describe", VisionTool::handleDescribe,
            PREFIX + "extract",  VisionTool::handleExtract
    );

    public static void main(String[] args) throws Exception {
        config = PluginConfig.load("plugin.json");
        System.out.println("[TOOL-VISION] Starting. Model: " + effectiveModel("") + " · workspace: " + Workspace.ROOT);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, VisionTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        config = ToolKit.ensureConfig(config);
        ToolKit.dispatch(json, out, config, ROUTES);
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    /** Backward-compatible capability returning a plain String description. */
    static Object handleDescribe(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        String file = ToolKit.reqStr(in, "file");
        String question = ToolKit.optStr(in, "question", "");
        Path img = image(ToolKit.CURRENT_PAYLOAD.get(), file);
        return describeInternal(List.of(img), question, "", "", 0, ev).path("text").asText();
    }

    /** Multi-image structured extraction returning ToolKit envelope (+ optional parsed JSON data). */
    static Object handleExtract(JsonNode in, KernelEvent ev, OutputStream out) throws Exception {
        List<String> rawFiles = new ArrayList<>(ToolKit.optStrList(in, "files"));
        String singleFile = ToolKit.optStr(in, "file", "");
        if (rawFiles.isEmpty() && !singleFile.isEmpty()) rawFiles.add(singleFile);
        if (rawFiles.isEmpty()) throw new IllegalArgumentException("files array (or file) is required");

        int maxFiles = ToolKit.cfgInt(config, "maxFilesPerCall", 6, 1, 20);
        if (rawFiles.size() > maxFiles) {
            throw new IllegalArgumentException("too many images (" + rawFiles.size() + " > maxFilesPerCall " + maxFiles + ")");
        }

        JsonNode payload = ToolKit.CURRENT_PAYLOAD.get();
        List<Path> paths = new ArrayList<>(rawFiles.size());
        for (String f : rawFiles) paths.add(image(payload, f));

        String prompt = ToolKit.optStr(in, "prompt", "");
        String schemaJson = "";
        if (in.hasNonNull("schemaJson")) {
            JsonNode sn = in.get("schemaJson");
            schemaJson = sn.isTextual() ? sn.asText("").strip() : sn.toString();
        }
        String model = ToolKit.optStr(in, "model", "");
        int maxTokCap = ToolKit.cfgInt(config, "maxTokensLimit", 4096, 100, 16_384);
        int defMaxTok = ToolKit.cfgInt(config, "defaultMaxTokens", 2048, 100, maxTokCap);
        int maxTokens = in.hasNonNull("maxTokens") ? ToolKit.optInt(in, "maxTokens", defMaxTok, 100, maxTokCap) : defMaxTok;

        ObjectNode rawRes = describeInternal(paths, prompt, schemaJson, model, maxTokens, ev);
        ObjectNode outRes = ToolKit.resultEnvelope("tool-vision", ToolKit.UNTRUSTED_DATA_NOTE);
        outRes.put("filesProcessed", paths.size());
        ArrayNode fileNames = outRes.putArray("files");
        for (String f : rawFiles) fileNames.add(f);
        outRes.put("model", rawRes.path("model").asText(""));
        String txt = rawRes.path("text").asText("");
        outRes.put("text", txt);
        if (rawRes.has("costUsd")) outRes.put("costUsd", rawRes.path("costUsd").asText());

        if (!schemaJson.isEmpty()) {
            JsonNode parsed = tryParseJsonText(txt);
            if (parsed != null) outRes.set("data", parsed);
        }
        return outRes;
    }

    // ── Legacy-compatible static helpers ──────────────────────────────────────

    /** Resolves one workspace image path within the caller's authorized area. */
    static Path image(JsonNode payload, String file) {
        if (file == null || file.isBlank()) throw new IllegalArgumentException("file is required: a picture in the workspace");
        if (Path.of(file).isAbsolute()) throw new SecurityException("use a path relative to the workspace: " + file);
        Path p = Workspace.resolve(payload, file);
        if (!Files.isRegularFile(p)) throw new IllegalArgumentException("picture not found in the workspace: " + file);
        return p;
    }

    static String describe(Path p, String question) throws Exception {
        return describeInternal(List.of(p), question, "", "", 0, null).path("text").asText();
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

    // ── Core vision request ───────────────────────────────────────────────────

    static ObjectNode describeInternal(List<Path> images, String prompt, String schemaJson,
                                       String modelOverride, int maxTokensOverride, KernelEvent ev) throws Exception {
        config = ToolKit.ensureConfig(config);
        long maxFileBytes = ToolKit.cfgLong(config, "maxFileBytes", 20L * 1024 * 1024, 1024L, 50L * 1024 * 1024);
        String chosenModel = effectiveModel(modelOverride);
        int maxTokCap = ToolKit.cfgInt(config, "maxTokensLimit", 4096, 100, 16_384);
        int defTokens = ToolKit.cfgInt(config, "defaultMaxTokens", 1200, 100, maxTokCap);
        int maxTokens = maxTokensOverride > 0 ? Math.clamp(maxTokensOverride, 100, maxTokCap) : defTokens;

        String defPrompt = ToolKit.cfgStr(config, "defaultPrompt", null, DEFAULT_PROMPT);
        StringBuilder userText = new StringBuilder(prompt == null || prompt.isBlank() ? defPrompt : prompt.strip());
        if (schemaJson != null && !schemaJson.isBlank()) {
            userText.append("\n\nRespond ONLY with valid JSON matching this schema/fields specification (no extra prose):\n")
                    .append(schemaJson);
        }

        ObjectNode req = KernelEvent.MAPPER.createObjectNode()
                .put("model", chosenModel)
                .put("max_tokens", maxTokens);
        if (schemaJson != null && !schemaJson.isBlank()) {
            req.putObject("response_format").put("type", "json_object");
        }
        ObjectNode msg = req.putArray("messages").addObject().put("role", "user");
        ArrayNode content = msg.putArray("content");
        content.addObject().put("type", "text").put("text", userText.toString());

        long totalBytes = 0;
        for (Path p : images) {
            String mime = mime(p);
            long size = Files.size(p);
            if (size == 0) throw new IllegalArgumentException("the picture is empty: " + p.getFileName());
            if (size > maxFileBytes) {
                throw new IllegalArgumentException("picture too large: " + size + " bytes (limit " + maxFileBytes + ")");
            }
            totalBytes += size;
            content.addObject().put("type", "image_url").putObject("image_url")
                    .put("url", "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(p)));
        }

        JsonNode body = http != null ? http.post(req) : sendViaApiClient(req, ev);
        String text = body.path("choices").path(0).path("message").path("content").asText("").strip();
        if (text.isEmpty()) throw new IllegalStateException("the vision model returned an empty response");

        ObjectNode out = KernelEvent.MAPPER.createObjectNode();
        out.put("model", chosenModel);
        out.put("text", text);
        if (body.path("usage").has("cost")) out.put("costUsd", body.path("usage").path("cost").asText());
        System.out.println("[TOOL-VISION] processed " + images.size() + " image(s) (" + totalBytes / 1024 + " KB) -> " + text.length() + " chars");
        return out;
    }

    static JsonNode sendViaApiClient(ObjectNode req, KernelEvent ev) throws Exception {
        String apiUrl = ApiClient.resolveBaseUrl(config, "apiBaseUrl", "MK8_VISION_API",
                "https://openrouter.ai/api/v1/chat/completions");
        String sessionId = ev != null ? ev.sessionId() : null;
        String token = ApiClient.requireSecret(SECRET_KEY, sessionId, TOKEN_HINT);
        Map<String, String> headers = Map.of(
                "Authorization", "Bearer " + token,
                "Content-Type", "application/json",
                "Accept", "application/json",
                "User-Agent", ToolKit.cfgStr(config, "userAgent", null, "MK8-VisionTool"));
        int timeout = ToolKit.cfgInt(config, "timeoutSeconds", 120, 5, 300);
        long maxResp = ToolKit.cfgLong(config, "maxResponseBytes", 2_097_152L, 4096L, 20_971_520L);
        ApiClient.HttpResult r = ApiClient.request("POST", URI.create(apiUrl), headers,
                KernelEvent.MAPPER.writeValueAsString(req), timeout, maxResp);
        return ApiClient.parseJsonOrError(r, "OpenRouter Vision", SECRET_KEY, 400);
    }

    static String effectiveModel(String override) {
        if (override != null && !override.isBlank()) return override.strip();
        return ToolKit.cfgStr(config, "defaultModel", "MK8_VISION_MODEL", MODEL);
    }

    static JsonNode tryParseJsonText(String txt) {
        String s = txt.strip();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl >= 0) s = s.substring(nl + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
            s = s.strip();
        }
        try { return KernelEvent.MAPPER.readTree(s); } catch (Exception e) { return null; }
    }
}
