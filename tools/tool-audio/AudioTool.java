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
import java.util.*;

/**
 * AudioTool — speech to text and text to speech, through OpenRouter's audio API and the owner's
 * OPENROUTER_API_KEY (environment, else the vault).
 *
 * tool.audio.transcribe {file, language?} → {result: the text}
 *   /api/v1/audio/transcriptions, base64 JSON; default openai/whisper-large-v3-turbo (MK8_TRANSCRIBE_MODEL).
 *   ogg/opus (Telegram's voice notes, as they are), mp3, wav, m4a, flac, webm; at most 25 MB.
 * tool.audio.speak {text, output, language?, voice?, preview?} → an MP3 in the workspace
 *   /api/v1/audio/speech; default microsoft/mai-voice-2.1-flash (MK8_SPEECH_MODEL). The voice is the
 *   given one, else MK8_SPEECH_VOICE, else the model's first voice of the language (pt-BR by default).
 *   The file is announced (the chat sends it) unless preview.
 * language is a code like "pt", "pt-BR" or Telegram's "pt-br".
 */
public class AudioTool {

    static final String API = env("MK8_AUDIO_API", "https://openrouter.ai/api/v1/audio");
    static final String STT_MODEL = env("MK8_TRANSCRIBE_MODEL", "openai/whisper-large-v3-turbo");
    static final String TTS_MODEL = env("MK8_SPEECH_MODEL", "microsoft/mai-voice-2.1-flash");
    static final String DEFAULT_LANGUAGE = "pt-BR";
    static final long MAX_BYTES = 25L * 1024 * 1024;
    static final int MAX_SPEECH_CHARS = 4000;
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public static void main(String[] args) throws Exception {
        System.out.println("[TOOL-AUDIO] Starting. Transcribe: " + STT_MODEL + " · speak: " + TTS_MODEL + " · workspace: " + Workspace.ROOT);
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, AudioTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        boolean listen = "capability.tool.audio.transcribe".equals(event.type());
        if (!listen && !"capability.tool.audio.speak".equals(event.type())) return;
        String type, body;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            REQUEST.set(payload);                                          // its area: whose workspace (Workspace.locate)
            JsonNode in = payload.has("input") ? payload.get("input") : payload;
            String result;
            if (listen) result = transcribe(existing(in.path("file").asText("")), in.path("language").asText(""));
            else {
                Path f = speak(in.path("text").asText(""), target(in.path("output").asText("")),
                        in.path("language").asText(""), in.path("voice").asText(""));
                if (!in.path("preview").asBoolean(false)) Workspace.announce(f, event, "tool-audio", out);
                result = "saved " + Workspace.root(payload).relativize(f).toString().replace('\\', '/') + " (" + Files.size(f) / 1024 + " KB)";
            }
            type = "capability.result";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("result", result));
        } catch (Exception e) {
            type = "capability.error";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage())));
            System.out.println("[TOOL-AUDIO] ERROR: " + e.getMessage());
        } finally {
            REQUEST.remove();
        }
        PluginBase.publish(KernelEvent.withCorrelation(type, body, "tool-audio",
                event.correlationId(), event.sessionId()), out);
    }

    // ── Paths ─────────────────────────────────────────────────────────────────

    /** The payload of the request being handled (null: none — the workspace itself). */
    static final ThreadLocal<JsonNode> REQUEST = new ThreadLocal<>();

    /** A path inside the workspace (relative; "workspace/" in front is accepted) — the request's area's. */
    static Path within(String file, String what) {
        Workspace.Where w = Workspace.locate(REQUEST.get(), file);
        Path root = w.root().toAbsolutePath().normalize();
        String rel = w.path().replace('\\', '/').strip();
        if (rel.startsWith("workspace/")) rel = rel.substring("workspace/".length());
        if (rel.isEmpty()) throw new IllegalArgumentException(what + " is required: a path in the workspace");
        if (Path.of(rel).isAbsolute() || rel.startsWith("/")) throw new SecurityException("use a path relative to the workspace: " + file);
        Path p = root.resolve(rel).normalize();
        if (!p.startsWith(root) || p.equals(root)) throw new SecurityException("outside the workspace: " + file);
        return p;
    }

    static Path existing(String file) {
        Path p = within(file, "file");
        if (!Files.isRegularFile(p)) throw new IllegalArgumentException("audio file not found in the workspace: " + file);
        return p;
    }

    static Path target(String output) {
        Path p = within(output, "output");
        if (!p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp3"))
            throw new IllegalArgumentException("output must be an .mp3 file: " + output);
        return p;
    }

    // ── Speech to text ────────────────────────────────────────────────────────

    /** The format name the endpoint expects, from the file's extension. */
    static String format(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        String ext = n.contains(".") ? n.substring(n.lastIndexOf('.') + 1) : "";
        return switch (ext) {
            case "ogg", "oga", "opus" -> "ogg";
            case "mp3", "mpga", "mpeg" -> "mp3";
            case "m4a", "mp4", "aac" -> "m4a";
            case "wav", "flac", "webm" -> ext;
            default -> throw new IllegalArgumentException("not an audio file this tool reads (ogg, mp3, wav, m4a, flac, webm): " + p.getFileName());
        };
    }

    /** "pt-br", "pt_BR", "PT" → "pt" (ISO-639-1, what transcription takes); "" when not a language. */
    static String iso639(String language) {
        String l = language == null ? "" : language.strip().toLowerCase(Locale.ROOT).split("[-_]")[0];
        return l.matches("[a-z]{2}") ? l : "";
    }

    static String transcribe(Path p, String language) throws Exception {
        String format = format(p);
        long size = Files.size(p);
        if (size == 0) throw new IllegalArgumentException("the audio file is empty: " + p.getFileName());
        if (size > MAX_BYTES) throw new IllegalArgumentException("audio too large: " + size / (1024 * 1024) + " MB (at most 25 MB)");
        ObjectNode req = KernelEvent.MAPPER.createObjectNode().put("model", STT_MODEL);
        req.putObject("input_audio").put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(p))).put("format", format);
        if (!iso639(language).isEmpty()) req.put("language", iso639(language));
        HttpResponse<byte[]> r = post("/transcriptions", req);
        JsonNode body = KernelEvent.MAPPER.readTree(r.body());
        String text = body.path("text").asText("").strip();
        System.out.println("[TOOL-AUDIO] heard " + p.getFileName() + " (" + size / 1024 + " KB, " + iso639(language) + ") → "
                + text.length() + " chars" + cost(body.path("usage")));
        return text;
    }

    // ── Text to speech ────────────────────────────────────────────────────────

    static Path speak(String text, Path out, String language, String voice) throws Exception {
        text = text.strip();
        if (text.isEmpty()) throw new IllegalArgumentException("text is required: what to say");
        if (text.length() > MAX_SPEECH_CHARS)
            throw new IllegalArgumentException("text too long to speak: " + text.length() + " characters (at most " + MAX_SPEECH_CHARS + ")");
        String v = !voice.isBlank() ? voice.strip() : !env("MK8_SPEECH_VOICE", "").isEmpty() ? env("MK8_SPEECH_VOICE", "")
                : voiceFor(language.isBlank() ? DEFAULT_LANGUAGE : language);
        ObjectNode req = KernelEvent.MAPPER.createObjectNode().put("model", TTS_MODEL).put("input", text).put("response_format", "mp3");
        if (v != null) req.put("voice", v);
        HttpResponse<byte[]> r = post("/speech", req);
        Files.createDirectories(out.getParent());
        Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
        Files.write(tmp, r.body());
        Files.move(tmp, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        System.out.println("[TOOL-AUDIO] said " + text.length() + " chars as " + v + " → " + out.getFileName() + " (" + r.body().length / 1024 + " KB)");
        return out;
    }

    static volatile List<String> voices = null;

    /**
     * The model's voices (asked once): the first whose name starts with the language and region
     * ("pt-BR-…"), else with the language ("pt-…"), else the model's default (null).
     */
    static String voiceFor(String language) {
        try {
            if (voices == null) voices = fetchVoices();
        } catch (Exception e) {
            System.out.println("[TOOL-AUDIO] voice list unavailable: " + e.getMessage());
            return null;
        }
        String full = language.strip().replace('_', '-').toLowerCase(Locale.ROOT), lang = iso639(language);
        for (String v : voices) if (v.toLowerCase(Locale.ROOT).startsWith(full + "-")) return v;
        if (!lang.isEmpty()) for (String v : voices) if (v.toLowerCase(Locale.ROOT).startsWith(lang + "-")) return v;
        return null;
    }

    static List<String> fetchVoices() throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(API + "/speech/models"))
                .header("Authorization", "Bearer " + key()).timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("HTTP " + r.statusCode());
        JsonNode all = KernelEvent.MAPPER.readTree(r.body());
        for (JsonNode m : all.has("data") ? all.get("data") : all)
            if (TTS_MODEL.equals(m.path("id").asText()))
                for (JsonNode o : m.path("output_modalities")) {
                    List<String> vs = new ArrayList<>();
                    o.path("supported_parameters").path("voice").path("values").forEach(v -> vs.add(v.asText()));
                    if (!vs.isEmpty()) return vs;
                }
        return List.of();
    }

    // ── HTTP ──────────────────────────────────────────────────────────────────

    static HttpResponse<byte[]> post(String path, ObjectNode req) throws Exception {
        HttpResponse<byte[]> r = HTTP.send(HttpRequest.newBuilder(URI.create(API + path))
                .header("Authorization", "Bearer " + key())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMinutes(3))
                .POST(HttpRequest.BodyPublishers.ofString(KernelEvent.MAPPER.writeValueAsString(req)))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() != 200) {
            String msg = "";
            try { msg = KernelEvent.MAPPER.readTree(r.body()).path("error").path("message").asText(""); } catch (Exception ignored) {}
            throw new RuntimeException("audio service returned HTTP " + r.statusCode() + (msg.isBlank() ? "" : ": " + msg));
        }
        return r;
    }

    static String key() {
        String k = System.getenv("OPENROUTER_API_KEY");
        if (k == null || k.isBlank()) k = SecretClient.get("OPENROUTER_API_KEY");
        if (k == null || k.isBlank())
            throw new IllegalStateException("OPENROUTER_API_KEY is not set: ask the owner to provide it (it is kept in the vault)");
        return k;
    }

    static String cost(JsonNode usage) {
        return usage.isObject() && usage.has("cost") ? " · US$ " + usage.path("cost").asText() : "";
    }

    static String env(String name, String fallback) {
        return Optional.ofNullable(System.getenv(name)).filter(v -> !v.isBlank()).orElse(fallback);
    }
}
