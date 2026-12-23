///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//SOURCES ../../../../helpers/BootHelper.java
//SOURCES ../../helpers/PqTls.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/**
 * TelegramSetup — the Telegram gateway's setup step (plugin.json "setup", asks TELEGRAM_BOT_TOKEN and
 * TELEGRAM_ALLOWED_USERS), run by the platform's Onboard before the kernel starts:
 *
 *   --check   the bot (token checked with getMe) and how many accounts may talk to it; exit 1 when
 *             there is no token (the gateway stays idle) or nobody is allowed (the bot answers no one)
 *   (none)    the bot token from @BotFather (tested), then who may talk to it: the owner sends /start
 *             to the bot and the id of that first message is captured (or typed). '-' clears both.
 *
 * Saves into $MK8_APP_DIR/.env (BootHelper.updateDotEnv: other lines kept, owner-only). The token is
 * never printed. Pairing from the chat (system.telegram.setup) still works later.
 */
public class TelegramSetup {

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final HttpClient HTTP = PqTls.http().connectTimeout(Duration.ofSeconds(8)).build();
    static final String TOKEN = "TELEGRAM_BOT_TOKEN", USERS = "TELEGRAM_ALLOWED_USERS";
    /** Telegram's address. Not configurable from outside: the token goes nowhere else (tests set it in-process). */
    static String api = "https://api.telegram.org";
    static final int CAPTURE_SECONDS = 60;

    public static void main(String[] args) throws Exception {
        String app = System.getenv("MK8_APP_DIR");
        if (app == null || app.isBlank()) { System.out.println("run through the Onboard (jbang mk8 onboard <app>): MK8_APP_DIR is not set"); System.exit(2); }
        Path envFile = Path.of(app).resolve(".env");
        String token = value(TOKEN), users = value(USERS);

        if (Arrays.asList(args).contains("--check")) {
            if (token == null) { System.out.println("not set up — the Telegram gateway stays idle"); System.exit(1); }
            String bot = botName(token);
            String who = bot == null ? "the token was refused (or Telegram unreachable)" : "@" + bot;
            if (users == null) { System.out.println(who + "; nobody allowed yet — the bot answers no one"); System.exit(1); }
            System.out.println(who + "; " + users.split(",").length + " account(s) allowed");
            System.exit(bot == null ? 1 : 0);
        }
        System.exit(ask(envFile, token, users));
    }

    /** The effective value: the process environment (the Onboard passes the .env in it). */
    static String value(String key) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? null : v.strip();
    }

    static int ask(Path envFile, String token, String users) throws Exception {
        String raw = readLine(token != null ? "    Bot token [Enter keeps " + mask(token) + ", '-' clears]: "
                : "    Bot token from @BotFather [Enter skips]: ", true).strip();
        if (raw.equals("-")) {
            BootHelper.updateDotEnv(envFile, mapOf(TOKEN, null, USERS, null));
            System.out.println("    Telegram cleared — the gateway stays idle.");
            return 0;
        }
        if (!raw.isEmpty()) token = raw;
        if (token == null) { System.out.println("    Telegram skipped — the gateway stays idle."); return 0; }
        if (!raw.isEmpty()) BootHelper.updateDotEnv(envFile, mapOf(TOKEN, raw));

        String bot = botName(token);
        System.out.println(bot == null ? "    Telegram refused the token (or was unreachable) — kept anyway." : "    ✓ Token OK: @" + bot);

        if (users != null) {
            String change = readLine("    Allowed user ids [Enter keeps " + users + "]: ", false).strip();
            if (!change.isEmpty()) BootHelper.updateDotEnv(envFile, mapOf(USERS, change));
            return 0;
        }
        if (bot != null && confirm("    Find your Telegram id: send /start to @" + bot + " now?")) {
            System.out.println("    Open Telegram and message @" + bot + " (e.g. /start). Waiting up to " + CAPTURE_SECONDS + " s...");
            String id = captureChatId(token, CAPTURE_SECONDS);
            if (id != null) {
                BootHelper.updateDotEnv(envFile, mapOf(USERS, id));
                System.out.println("    ✓ Allowed: " + id);
                return 0;
            }
            System.out.println("    No message arrived — type the id, or leave it for later.");
        }
        String manual = readLine("    Allowed user ids [Enter skips]: ", false).strip();
        if (!manual.isEmpty()) BootHelper.updateDotEnv(envFile, mapOf(USERS, manual));
        return 0;
    }

    /** The bot's @username, or null when Telegram refuses the token or cannot be reached. */
    static String botName(String token) {
        try {
            HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(URI.create(api + "/bot" + token + "/getMe"))
                    .timeout(Duration.ofSeconds(8)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) return null;
            JsonNode j = MAPPER.readTree(res.body());
            return j.path("ok").asBoolean(false) ? j.path("result").path("username").asText("bot") : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The chat id of the first message sent after now (older updates are skipped), or null. */
    static String captureChatId(String token, int waitSeconds) {
        long deadline = System.currentTimeMillis() + waitSeconds * 1000L, offset = 0;
        try {
            JsonNode old = get(token, "getUpdates?limit=100&timeout=0");
            if (old != null && old.isArray() && !old.isEmpty()) offset = old.get(old.size() - 1).path("update_id").asLong(0) + 1;
        } catch (Exception ignored) {}
        while (System.currentTimeMillis() < deadline) {
            JsonNode arr;
            try { arr = get(token, "getUpdates?timeout=5&offset=" + offset); } catch (Exception e) { return null; }
            if (arr == null) return null;
            for (JsonNode u : arr) {
                offset = Math.max(offset, u.path("update_id").asLong(0) + 1);
                long chat = u.path("message").path("chat").path("id").asLong(0);
                if (chat != 0) return Long.toString(chat);
            }
        }
        return null;
    }

    static JsonNode get(String token, String method) throws Exception {
        HttpResponse<String> res = HTTP.send(HttpRequest.newBuilder(URI.create(api + "/bot" + token + "/" + method))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        return res.statusCode() == 200 ? MAPPER.readTree(res.body()).path("result") : null;
    }

    static Map<String, String> mapOf(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static String mask(String s) { return s.length() <= 8 ? "****" : s.substring(0, 4) + "..." + s.substring(s.length() - 4); }

    // ── Terminal: masked at a console; unbuffered stdin otherwise ────────────

    static String readLine(String prompt, boolean secret) {
        Console c = System.console();
        if (c != null) {
            if (secret) { char[] v = c.readPassword("%s", prompt); return v == null ? "" : new String(v); }
            return Objects.requireNonNullElse(c.readLine("%s", prompt), "");
        }
        System.out.print(prompt);
        System.out.flush();
        var line = new ByteArrayOutputStream();
        try {
            InputStream in = new FileInputStream(FileDescriptor.in);
            for (int b; (b = in.read()) != -1 && b != '\n'; ) if (b != '\r') line.write(b);
        } catch (IOException e) { /* nothing more to read */ }
        return line.toString(StandardCharsets.UTF_8);
    }

    static boolean confirm(String q) {
        String a = readLine(q + " [Y/n]: ", false).strip().toLowerCase(Locale.ROOT);
        return a.isEmpty() || a.startsWith("y") || a.startsWith("s");
    }
}
