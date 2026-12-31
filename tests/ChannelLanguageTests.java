///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/console/ConsolePlugin.java
//SOURCES ../system/telegram/TelegramPlugin.java
//SOURCES ../system/discord/DiscordPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.*;

/**
 * ChannelLanguageTests — the channels' own lines come in English and in Portuguese: each situation
 * is shown once in each language, and the two lists are compared line by line. Runs inside an MK8
 * staging app (scripts/Test.java), with no kernel and no network.
 */
public class ChannelLanguageTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object got) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + got); }
    }

    /** Portuguese in a line: its accents, or a common word. */
    static final java.util.regex.Pattern PORTUGUESE = java.util.regex.Pattern.compile(
            "[ãõçáéíóúâêô]|\\b(segredo|sessão|para|você|foto|uso|agente|comandos|lista|mostra|limpa|visto|nada|encerra|cancela|inicia|modo|tema)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    static void speak(boolean pt) {
        TelegramPlugin.pt = pt;
        DiscordText.language = pt ? "pt" : "en";
        try { Channel.class.getField("pt").setBoolean(null, pt); } catch (ReflectiveOperationException none) { /* the lines have one language */ }
    }

    static KernelEvent event(String type, String payload, String session) { return KernelEvent.withSession(type, payload, "test", session); }

    /** What a person sees, situation by situation. */
    static Map<String, String> shown(boolean pt) throws Exception {
        speak(pt);
        Map<String, String> seen = new LinkedHashMap<>();
        String[] now = {""};
        Channel.Surface screen = (c, text) -> seen.merge(now[0], text, (a, b) -> a + " | " + b);
        Channel ch = new Channel("telegram", "tg", "7", screen, ByteArrayOutputStream::new);
        for (String[] m : new String[][]{{"help", "/help"}, {"reset", "/reset"}, {"nothing to cancel", "/cancel"}, {"seen, no code", "/visto"},
                {"seen", "/visto r1"}, {"space outside a group", "/espaco casa"}}) { now[0] = m[0]; ch.inbound("7", "7", m[1], null); }
        now[0] = "stranger"; ch.inbound("8", "8", "oi", null);
        now[0] = "photo, no reader"; ch.photo("7", "7", "", () -> null);
        now[0] = "voice, no reader"; ch.voice("7", "7", "", 3, () -> null);
        ch.describeWith((f, q) -> ""); ch.transcribeWith((f, l) -> "");
        now[0] = "photo, nothing seen"; ch.photo("7", "7", "", () -> null);
        now[0] = "voice, nothing heard"; ch.voice("7", "7", "", 3, () -> null);
        now[0] = "voice, too long"; ch.voice("7", "7", "", 7200, () -> null);
        now[0] = "photo failed"; ch.photo("7", "7", "", () -> { throw new IllegalStateException("x"); });
        now[0] = "voice failed"; ch.voice("7", "7", "", 3, () -> { throw new IllegalStateException("x"); });
        now[0] = "document failed"; ch.document("7", "7", "", "application/pdf", null, () -> { throw new IllegalStateException("x"); });
        String ask = "{\"key\":\"K\",\"sessionId\":\"tg-7\"}";
        ch.session("7");
        now[0] = "secret asked"; ch.handle(event("secret.elicit", ask, "tg-7"));
        now[0] = "secret by photo"; ch.photo("7", "7", "", () -> null);
        now[0] = "secret by voice"; ch.voice("7", "7", "", 3, () -> null);
        now[0] = "secret by document"; ch.document("7", "7", "", "application/pdf", null, () -> null);
        now[0] = "secret cancelled"; ch.inbound("7", "7", "/cancel", null);
        ch.handle(event("secret.elicit", ask, "tg-7"));
        now[0] = "secret saved"; ch.inbound("7", "7", "v", null);
        now[0] = "notice to acknowledge"; screen.notice("7", "x", "r1");
        now[0] = "working"; ch.handle(event("chat.thinking", "{}", "tg-7"));
        ch.policy(KernelEvent.MAPPER.readTree("{\"principals\":[{\"id\":\"bia\",\"name\":\"Bia\",\"accounts\":[\"telegram:9\"],\"sessions\":[\"tg-9\"],\"quiet\":\"21:00-07:00\"}]}"));
        Channel.clock = () -> java.time.LocalTime.of(23, 0);
        now[0] = "quiet hours"; ch.inbound("9", "9", "oi", null);
        String spoken = Channel.speakable("Uma frase comprida. ".repeat(100));
        seen.put("spoken answer cut", spoken.substring(spoken.lastIndexOf('\n') + 1));
        seen.put("telegram: working", TelegramPlugin.toThinkingHtml(""));
        for (String key : List.of("badCode", "locked", "secretSaved", "helpTitle", "welcome")) seen.put("discord: " + key, DiscordText.phrase(key));
        return seen;
    }

    public static void main(String[] args) throws Exception {
        speak(false);                                                          // before the console's list is built
        for (var c : ConsolePlugin.COMMANDS) check("console " + c.name() + " in English", !PORTUGUESE.matcher(c.usage() + " " + c.desc()).find(), c.desc());
        Map<String, String> en = shown(false), pt = shown(true);
        for (var e : en.entrySet()) {
            String other = pt.get(e.getKey());
            check(e.getKey() + ": English", !PORTUGUESE.matcher(e.getValue()).find(), e.getValue());
            check(e.getKey() + ": Portuguese", other != null && !other.equals(e.getValue()), other);
        }
        check("the answer cut is known in both languages", Channel.needsWrittenCopy("x", en.get("spoken answer cut")) && Channel.needsWrittenCopy("x", pt.get("spoken answer cut")), en.get("spoken answer cut"));
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
