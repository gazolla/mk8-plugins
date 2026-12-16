// Shared helper — included via //SOURCES by Kiwi channel plugins whose chat shows images and PDFs
// (Telegram). No JBang header (not an entry point). Depends on Channel, KernelClient and KernelEvent.
//
// A channel's Channel.Renderer backed by tool.render: the rendered file is written to the
// workspace's .chat/ folder (never over an owner's file), with preview=true so it is not announced
// again — the channel sends it itself. Also a channel's Channel.Transcriber and Channel.Speaker backed by
// tool.audio.transcribe / tool.audio.speak (the audio kept under .chat/voice/ until sent or read).

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class ChatRender {

    /** Where rendered copies for the chat go, inside the workspace. */
    public static final String DIR = ".chat";
    /** The first render may start the render plugin and its browser. */
    static final long TIMEOUT_MS = 120_000;

    private ChatRender() {}

    /** Renders files of {@code workspace} with tool.render; null (send the original) when it cannot. */
    public static Channel.Renderer viaTool(Path workspace) {
        return (source, format) -> {
            Path root = workspace.toAbsolutePath().normalize(), src = source.toAbsolutePath().normalize();
            if (!src.startsWith(root)) return null;
            String rel = root.relativize(src).toString().replace('\\', '/');
            String parent = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/') + 1) : "";
            String output = DIR + "/" + parent + Channel.baseName(src.getFileName().toString()) + "." + format;
            try {
                var reply = KernelClient.invoke("tool.render",
                        Map.of("source", rel, "format", format, "output", output, "preview", true), TIMEOUT_MS);
                if (reply == null || !reply.ok()) {
                    System.err.println("[CHAT-RENDER] " + rel + " → " + format + ": "
                            + (reply == null ? "no answer in " + TIMEOUT_MS / 1000 + " s" : reply.payload()));
                    return null;
                }
            } catch (Exception e) {
                System.err.println("[CHAT-RENDER] " + rel + ": " + e.getMessage());
                return null;
            }
            Path out = root.resolve(output).normalize();
            return out.startsWith(root) && Files.isRegularFile(out) ? out : null;
        };
    }

    /** A voice message's audio is saved here (inside the workspace) until it is transcribed. */
    public static final String VOICE_DIR = DIR + "/voice";
    /** A long voice message takes a while to transcribe. */
    static final long TRANSCRIBE_TIMEOUT_MS = 180_000;

    /** Transcribes audio files of {@code workspace} with tool.audio.transcribe; throws with the tool's reason. */
    public static Channel.Transcriber transcribeViaTool(Path workspace) {
        return (audio, language) -> {
            Path root = workspace.toAbsolutePath().normalize(), src = audio.toAbsolutePath().normalize();
            if (!src.startsWith(root)) throw new SecurityException("audio outside the workspace");
            String rel = root.relativize(src).toString().replace('\\', '/');
            return audioTool("tool.audio.transcribe", Map.of("file", rel, "language", language));
        };
    }

    /** Says an answer with tool.audio.speak into .chat/voice/ (not announced: the channel sends it as voice). */
    public static Channel.Speaker speakViaTool(Path workspace) {
        return (text, language) -> {
            String rel = VOICE_DIR + "/resposta-" + java.util.UUID.randomUUID().toString().substring(0, 8) + ".mp3";
            audioTool("tool.audio.speak", Map.of("text", text, "language", language, "output", rel, "preview", true));
            Path out = workspace.toAbsolutePath().normalize().resolve(rel);
            return Files.isRegularFile(out) ? out : null;
        };
    }

    /** A received photo is saved here (inside the workspace) until it is described. */
    public static final String PHOTO_DIR = DIR + "/photos";

    /** Describes pictures of {@code workspace} with tool.vision.describe; throws with the tool's reason. */
    public static Channel.Describer describeViaTool(Path workspace) {
        return (picture, question) -> {
            Path root = workspace.toAbsolutePath().normalize(), src = picture.toAbsolutePath().normalize();
            if (!src.startsWith(root)) throw new SecurityException("picture outside the workspace");
            String rel = root.relativize(src).toString().replace('\\', '/');
            return audioTool("tool.vision.describe", Map.of("file", rel, "question", question));
        };
    }

    static String audioTool(String capability, Map<String, ?> input) throws Exception {
        var reply = KernelClient.invoke(capability, input, TRANSCRIBE_TIMEOUT_MS);
        if (reply == null) throw new IllegalStateException("sem resposta em " + TRANSCRIBE_TIMEOUT_MS / 1000 + " s");
        var p = KernelEvent.MAPPER.readTree(reply.payload());
        if (!reply.ok()) throw new IllegalStateException(p.path("reason").asText(p.path("error").asText(reply.payload())));
        return p.path("result").asText("");
    }
}
