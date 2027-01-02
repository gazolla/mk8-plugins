///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/discord/DiscordPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * DiscordTests — the Discord channel (system/discord, optional: in no recipe) against a fake Discord:
 * a local HTTP server stands in for the REST API and a minimal WebSocket server for the gateway, so
 * the handshake, heartbeats, reconnect + resume, the animated status → answer, reactions, pairing,
 * interactions and rate limits run for real, offline. Run by scripts/Test.java.
 */
public class DiscordTests {

    static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        test("text: tables become aligned code blocks",                DiscordTests::tables);
        test("text: split at 2000 keeps code blocks closed and reopened", DiscordTests::splitting);
        test("text: status line, bar, colors, mention removed",         DiscordTests::littleThings);
        test("gateway: hello → identify, READY, seq, heartbeat, ack",  DiscordTests::gatewayProtocol);
        test("gateway: zombie, reconnect op 7, invalid session op 9",  DiscordTests::gatewayRecovery);
        test("gateway: close codes (fatal, session-ending, resumable)", DiscordTests::closeCodes);
        test("gateway: presence throttled, kept for identify",         DiscordTests::presence);
        test("pairing: right code once, wrong codes lock it, expiry",  DiscordTests::pairing);
        test("interactions: user, options, modal value, secret modal", DiscordTests::interactions);
        test("commands: names, descriptions and contexts are valid",   DiscordTests::commandShapes);
        test("rest: 429 waits retry_after, multipart upload, buckets", DiscordTests::restRateLimit);
        test("flow: DM → 👀 + live status → answer edits it → ✅",      DiscordTests::conversationFlow);
        test("flow: strangers, pairing over DM, server mentions",      DiscordTests::accessFlow);
        test("flow: its own lines: symbols, plugin.json, the assistant", DiscordTests::ownLines);
        test("transport: real WebSocket identify, beat, resume",       DiscordTests::websocketTransport);
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ── Text ──────────────────────────────────────────────────────────────────

    static void tables() {
        String md = "Antes\n| Nome | Idade |\n|---|---|\n| Ana | 31 |\n| Bob **x** | 4 |\nDepois";
        String out = DiscordText.forDiscord(md);
        check(out.contains("```\nNome  │ Idade\n───── │ ─────\nAna   │ 31   \nBob x │ 4    \n```"), "aligned: " + out);
        check(out.startsWith("Antes\n```") && out.endsWith("```\nDepois") && !out.contains("|---"), "wrapped: " + out);
        check(DiscordText.forDiscord("```\n| a | b |\n|---|---|\n```").contains("|---|"), "a table inside code is left alone");
    }

    static void splitting() {
        StringBuilder sb = new StringBuilder("Intro\n```java\n");
        for (int i = 0; i < 300; i++) sb.append("int x").append(i).append(" = ").append(i).append(";\n");
        sb.append("```\nFim");
        List<String> parts = DiscordText.split(sb.toString(), 2000);
        check(parts.size() >= 3, "split into " + parts.size());
        for (String p : parts) {
            check(p.length() <= 2000, "part too long: " + p.length());
            check(DiscordText.openFence(p) == null, "every part has balanced fences: " + p.substring(0, 40));
        }
        check(parts.get(1).startsWith("```java\n"), "reopened with the language: " + parts.get(1).substring(0, 20));
        check(parts.get(parts.size() - 1).endsWith("Fim"), "ends with the tail");
        check(DiscordText.split("curto", 2000).equals(List.of("curto")) && DiscordText.split("  ", 2000).isEmpty(), "short and blank");
        String words = "palavra ".repeat(600);
        for (String p : DiscordText.split(words, 2000)) check(p.length() <= 2000 && !p.endsWith("palavr"), "cut at a space");
    }

    static void littleThings() {
        String s = DiscordText.statusLine("⏳ Pesquisando a web", 65_000, 3);
        check(s.startsWith("⠸ *Pesquisando a web*") && s.endsWith("-# 1m05s"), s);
        check(DiscordText.statusLine(null, 2_500, 0).startsWith("⠋"), "default status");
        check(DiscordText.colorOf("⚠️ x") == DiscordText.ORANGE && DiscordText.colorOf("📧 mail") == DiscordText.BLUE
                && DiscordText.colorOf("✅ ok") == DiscordText.GREEN && DiscordText.colorOf("hi") == DiscordText.BLURPLE, "colors");
        check(DiscordText.withoutMention("<@123> oi <@!123>", "123").equals("oi"), "mention removed");
    }

    // ── Gateway protocol (pure) ───────────────────────────────────────────────

    static DiscordGateway gw(List<String> seen) {
        return new DiscordGateway(() -> "TOKEN", DiscordGateway.DEFAULT_INTENTS, new DiscordGateway.Listener() {
            public void dispatch(String type, JsonNode data) { seen.add(type); }
            public void fatal(int code, String reason) { seen.add("fatal " + code); }
        });
    }

    static void gatewayProtocol() throws Exception {
        List<String> seen = new ArrayList<>();
        DiscordGateway g = gw(seen);
        var a = g.onFrame("{\"op\":10,\"d\":{\"heartbeat_interval\":45000}}");
        JsonNode id = KernelEvent.MAPPER.readTree(a.send().get(0));
        check(id.path("op").asInt() == 2 && id.path("d").path("token").asText().equals("TOKEN")
                && id.path("d").path("intents").asInt() == 13825 && g.heartbeatInterval == 45000, "identify: " + id);
        g.onFrame("{\"op\":0,\"s\":1,\"t\":\"READY\",\"d\":{\"session_id\":\"S1\",\"resume_gateway_url\":\"wss://r\"}}");
        g.onFrame("{\"op\":0,\"s\":2,\"t\":\"MESSAGE_CREATE\",\"d\":{}}");
        check(g.sessionId.equals("S1") && g.resumeUrl.equals("wss://r") && g.seq == 2 && seen.equals(List.of("READY", "MESSAGE_CREATE")), "ready: " + seen);
        var beat = g.beat();
        check(beat.send().get(0).equals("{\"op\":1,\"d\":2}") && !g.acked, "beat: " + beat);
        g.onFrame("{\"op\":11}");
        check(g.acked && g.latencyMs >= 0, "ack");
        check(g.onFrame("{\"op\":1,\"d\":null}").send().get(0).startsWith("{\"op\":1"), "a requested beat is sent at once");
        JsonNode resume = KernelEvent.MAPPER.readTree(g.onFrame("{\"op\":10,\"d\":{\"heartbeat_interval\":45000}}").send().get(0));
        check(resume.path("op").asInt() == 6 && resume.path("d").path("session_id").asText().equals("S1") && resume.path("d").path("seq").asInt() == 2, "resume: " + resume);
        check(gw(new ArrayList<>()).heartbeat().equals("{\"op\":1,\"d\":null}"), "first beat carries null");
    }

    static void gatewayRecovery() throws Exception {
        DiscordGateway g = gw(new ArrayList<>());
        g.onFrame("{\"op\":0,\"s\":5,\"t\":\"READY\",\"d\":{\"session_id\":\"S\",\"resume_gateway_url\":\"wss://r\"}}");
        g.beat();
        check(g.beat().reconnect(), "no ACK since the last beat → zombie → reconnect");
        check(g.onFrame("{\"op\":7,\"d\":null}").reconnect() && g.sessionId != null, "op 7 keeps the session (resume)");
        var keep = g.onFrame("{\"op\":9,\"d\":true}");
        check(keep.reconnect() && !keep.waitBeforeIdentify() && g.sessionId != null, "op 9 true resumes");
        var lose = g.onFrame("{\"op\":9,\"d\":false}");
        check(lose.reconnect() && lose.waitBeforeIdentify() && g.sessionId == null && g.seq == null, "op 9 false identifies again after a pause");
    }

    static void closeCodes() {
        for (int c : new int[]{4004, 4010, 4011, 4012, 4013, 4014}) check(DiscordGateway.fatal(c), "fatal " + c);
        for (int c : new int[]{1000, 1001, 4000, 4001, 4002, 4003, 4005, 4007, 4008, 4009}) check(!DiscordGateway.fatal(c), "not fatal " + c);
        DiscordGateway g = gw(new ArrayList<>());
        g.sessionId = "S"; g.seq = 3L;
        g.closed(4000);
        check(g.sessionId != null, "4000 resumes");
        g.closed(1001);
        check(g.sessionId == null, "1001 ends the session");
        check(DiscordGateway.closeReason(4004).contains("Reset Token") && DiscordGateway.closeReason(4014).contains("Message Content"), "reasons explain the fix");
    }

    static void presence() throws Exception {
        DiscordGateway g = gw(new ArrayList<>());
        String first = g.presence("✨ Pronto", "online");
        JsonNode p = KernelEvent.MAPPER.readTree(first);
        check(p.path("op").asInt() == 3 && p.path("d").path("activities").get(0).path("type").asInt() == 4
                && p.path("d").path("activities").get(0).path("state").asText().equals("✨ Pronto"), "custom status: " + first);
        check(g.presence("🧠 Pensando", "online") == null, "throttled");
        JsonNode id = KernelEvent.MAPPER.readTree(g.identify());
        check(id.path("d").path("presence").path("activities").get(0).path("state").asText().equals("🧠 Pensando"), "identify carries the latest presence");
    }

    // ── Pairing, interactions, commands ───────────────────────────────────────

    static void pairing() {
        var p = new Pairing();
        long now = 1_000_000;
        check(p.check("123456", now) == Pairing.Result.NONE, "no code yet");
        String code = p.fresh(now, 60_000);
        check(code.matches("\\d{6}"), code);
        check(p.check(code, now + 1) == Pairing.Result.OK && p.check(code, now + 2) == Pairing.Result.NONE, "used once");
        p.fresh(now, 60_000);
        for (int i = 0; i < 4; i++) check(p.check("000000x", now) == Pairing.Result.BAD, "bad " + i);
        check(p.check("nope", now) == Pairing.Result.LOCKED && !p.valid(now), "5th wrong locks");
        code = p.fresh(now, 60_000);
        check(p.check(code, now + 60_001) == Pairing.Result.NONE, "expired");
        check("123456".equals(Pairing.codeIn("/pair 123456")) && "654321".equals(Pairing.codeIn("parear 654321"))
                && "111222".equals(Pairing.codeIn("/start 111222")) && "333444".equals(Pairing.codeIn("/pair@KiwiBot 333444"))
                && Pairing.codeIn("/pair 12345") == null && Pairing.codeIn("oi") == null, "pair syntax");
    }

    static void interactions() throws Exception {
        JsonNode guild = json("{\"member\":{\"user\":{\"id\":\"7\",\"username\":\"ana\"}},\"data\":{\"options\":[{\"name\":\"text\",\"value\":\"oi\"}]}}");
        JsonNode dm = json("{\"user\":{\"id\":\"8\",\"username\":\"bob\"}}");
        check(DiscordPlugin.userOf(guild).equals("7") && DiscordPlugin.userOf(dm).equals("8") && DiscordPlugin.userNameOf(guild).equals("ana"), "user");
        check(DiscordPlugin.option(guild, "text").equals("oi") && DiscordPlugin.option(guild, "x").isEmpty(), "option");
        JsonNode label = json("{\"data\":{\"custom_id\":\"secret\",\"components\":[{\"type\":18,\"component\":{\"type\":4,\"custom_id\":\"value\",\"value\":\"s3cr3t\"}}]}}");
        JsonNode legacy = json("{\"data\":{\"components\":[{\"type\":1,\"components\":[{\"type\":4,\"custom_id\":\"value\",\"value\":\"old\"}]}]}}");
        check(DiscordPlugin.modalValue(label, "value").equals("s3cr3t") && DiscordPlugin.modalValue(legacy, "value").equals("old"), "modal value");
        JsonNode modal = KernelEvent.MAPPER.valueToTree(DiscordPlugin.secretModal("A_VERY_LONG_SECRET_KEY_NAME_THAT_GOES_PAST_FORTY_FIVE", "the prompt"));
        JsonNode l = modal.path("components").get(0);
        check(l.path("type").asInt() == 18 && l.path("label").asText().length() <= 45 && l.path("component").path("type").asInt() == 4
                && modal.path("title").asText().length() <= 45, "modal: " + modal);
    }

    static void commandShapes() {
        var name = java.util.regex.Pattern.compile("^[-_\\p{L}\\p{N}]{1,32}$");
        for (Map<String, Object> c : DiscordPlugin.commands()) {
            check(name.matcher((String) c.get("name")).matches() && ((String) c.get("description")).length() <= 100, "command " + c.get("name"));
            check(c.get("contexts").equals(List.of(0, 1)), "contexts");
            @SuppressWarnings("unchecked") var opts = (List<Map<String, Object>>) c.getOrDefault("options", List.of());
            for (var o : opts) check(name.matcher((String) o.get("name")).matches() && ((String) o.get("description")).length() <= 100, "option " + o);
        }
        DiscordPlugin.appId = "999";
        check(DiscordPlugin.inviteUrl().startsWith("https://discord.com/oauth2/authorize?client_id=999&scope=bot%20applications.commands&permissions="), DiscordPlugin.inviteUrl());
        check((DiscordPlugin.PERMISSIONS & (1L << 11)) != 0 && (DiscordPlugin.PERMISSIONS & 8) == 0, "send messages, never administrator");
    }

    // ── REST against a fake Discord ───────────────────────────────────────────

    record Call(String method, String path, String contentType, String body) {}

    static final class FakeDiscord implements AutoCloseable {
        final HttpServer server;
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final Deque<Integer> statuses = new ConcurrentLinkedDeque<>();   // forced statuses, in order
        int nextId = 1000;

        FakeDiscord() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                calls.add(new Call(ex.getRequestMethod(), ex.getRequestURI().getPath(), ex.getRequestHeaders().getFirst("Content-Type"), body));
                Integer forced = statuses.poll();
                String reply;
                int status;
                if (forced != null && forced == 429) { status = 429; reply = "{\"message\":\"slow\",\"retry_after\":0.2,\"global\":false}"; }
                else if (ex.getRequestURI().getPath().equals("/users/@me/channels")) { status = 200; reply = "{\"id\":\"DM42\"}"; }
                else { status = forced != null ? forced : 200; reply = "{\"id\":\"" + (nextId++) + "\"}"; }
                byte[] b = reply.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(status, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            server.start();
        }

        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        List<Call> named(String method, String pathPart) {
            return calls.stream().filter(c -> c.method().equals(method) && c.path().contains(pathPart)).toList();
        }

        public void close() { server.stop(0); }
    }

    static void restRateLimit() throws Exception {
        try (FakeDiscord fake = new FakeDiscord()) {
            DiscordRest rest = new DiscordRest(fake.base(), () -> "T");
            fake.statuses.add(429);
            long t0 = System.currentTimeMillis();
            var r = rest.post("/channels/1/messages", Map.of("content", "oi"));
            check(r.ok() && System.currentTimeMillis() - t0 >= 200 && fake.calls.size() == 2, "retried after retry_after: " + fake.calls.size());
            Path f = Files.createTempFile("disc", ".txt");
            Files.writeString(f, "conteúdo");
            rest.upload("POST", "/channels/1/messages", Map.of("content", "📎"), List.of(f));
            Call up = fake.calls.get(fake.calls.size() - 1);
            check(up.contentType().startsWith("multipart/form-data; boundary=") && up.body().contains("name=\"payload_json\"")
                    && up.body().contains("name=\"files[0]\"; filename=\"" + f.getFileName() + "\"") && up.body().contains("\"attachments\":[{") && up.body().contains("\"id\":0") && up.body().contains("conteúdo"), "multipart: " + up.body());
            check(DiscordRest.bucketOf("PATCH", "/channels/1/messages/99").equals("PATCH /channels/1/messages/:id")
                    && DiscordRest.bucketOf("PUT", "/channels/1/messages/9/reactions/%F0%9F%91%80/@me").equals("PUT /channels/1/messages/:id/reactions/:emoji/@me"), "buckets");
        }
    }

    // ── The conversation, end to end (fake REST, bus captured) ────────────────

    static ByteArrayOutputStream busOut;

    static void setUpPlugin(FakeDiscord fake) throws Exception {
        DiscordPlugin.statePath = Files.createTempDirectory("discstate").resolve("discord.json");
        DiscordPlugin.st.paired.clear();
        DiscordPlugin.st.dm.clear();
        DiscordPlugin.st.paired.add("42");
        DiscordPlugin.token = "T";
        DiscordPlugin.botId = "BOT";
        DiscordPlugin.botName = "Kiwi";
        DiscordPlugin.appId = "APP";
        DiscordPlugin.rest = new DiscordRest(fake.base(), () -> "T");
        DiscordPlugin.configure(json(Files.readString(Path.of(System.getProperty("user.dir")).resolve("system/discord/plugin.json"))).path("config"));
        DiscordPlugin.spinnerMs = 1000;
        busOut = new ByteArrayOutputStream();
        DiscordPlugin.bus = busOut;
        DiscordPlugin.channel = DiscordPlugin.newChannel();
    }

    /** The JSON frames written to the bus (4-byte length + KernelEvent). */
    static List<JsonNode> busEvents() throws Exception {
        List<JsonNode> events = new ArrayList<>();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(busOut.toByteArray()));
        while (in.available() > 4) {
            byte[] b = new byte[in.readInt()];
            in.readFully(b);
            events.add(KernelEvent.MAPPER.readTree(b));
        }
        return events;
    }

    static void conversationFlow() throws Exception {
        try (FakeDiscord fake = new FakeDiscord()) {
            setUpPlugin(fake);
            DiscordPlugin.onMessage(json("{\"id\":\"M1\",\"channel_id\":\"DM42\",\"author\":{\"id\":\"42\",\"username\":\"dono\"},\"content\":\"qual a previsão?\"}"));
            awaitTrue(() -> busEvents().stream().anyMatch(e -> e.path("type").asText().equals("chat.prompt")), "prompt on the bus");
            JsonNode prompt = busEvents().stream().filter(e -> e.path("type").asText().equals("chat.prompt")).findFirst().get();
            check(prompt.path("sessionId").asText().equals("dc-42") && prompt.path("payload").asText().contains("qual a previs"), "prompt: " + prompt);
            awaitTrue(() -> !fake.named("PUT", "/reactions/").isEmpty() && !fake.named("POST", "/channels/DM42/messages").isEmpty(), "👀 and the status message");
            Thread.sleep(2300);
            check(fake.named("PATCH", "/channels/DM42/messages/").size() >= 1, "the status line animates");
            String statusId = DiscordPlugin.live.get("42").messageId;
            DiscordPlugin.SURFACE.response("42", "🎉 Sol o dia todo!\n| dia | máx |\n|---|---|\n| sex | 31 |");
            List<Call> edits = fake.named("PATCH", "/channels/DM42/messages/" + statusId);
            Call last = edits.get(edits.size() - 1);
            check(last.body().contains("Sol o dia todo") && last.body().contains("```") && !DiscordPlugin.live.containsKey("42"), "the status message became the answer: " + last.body());
            awaitTrue(() -> fake.named("PUT", "/✅/").size() == 1 && fake.named("DELETE", "/👀/").size() == 1
                    && fake.named("PUT", "/🎉/").size() == 1, "✅ replaces 👀, 🎉 on a celebration");
            int patches = fake.named("PATCH", "/").size();
            Thread.sleep(2200);
            check(fake.named("PATCH", "/").size() == patches, "no spinner edit after the answer");
        }
    }

    static void accessFlow() throws Exception {
        try (FakeDiscord fake = new FakeDiscord()) {
            setUpPlugin(fake);
            DiscordPlugin.onMessage(json("{\"id\":\"S1\",\"channel_id\":\"DM7\",\"author\":{\"id\":\"7\",\"username\":\"estranho\"},\"content\":\"oi\"}"));
            DiscordPlugin.onMessage(json("{\"id\":\"S2\",\"channel_id\":\"DM7\",\"author\":{\"id\":\"7\",\"username\":\"estranho\"},\"content\":\"oi de novo\"}"));
            awaitTrue(() -> fake.named("POST", "/channels/DM7/messages").size() == 1, "a stranger hears one polite line, once");
            check(busEvents().stream().noneMatch(e -> e.path("type").asText().equals("chat.prompt")), "nothing reaches the assistant");
            String code = DiscordPlugin.ensureCode(true);
            DiscordPlugin.onMessage(json("{\"id\":\"S3\",\"channel_id\":\"DM7\",\"author\":{\"id\":\"7\",\"username\":\"estranho\"},\"content\":\"/pair " + code + "\"}"));
            awaitTrue(() -> DiscordPlugin.st.paired.contains("7") && DiscordPlugin.channel.allowed("7"), "paired with the code");
            awaitTrue(() -> busEvents().stream().anyMatch(e -> e.path("type").asText().equals("chat.prompt") && e.path("sessionId").asText().equals("dc-7")), "the assistant is asked to welcome");
            check(Files.readString(DiscordPlugin.statePath).contains("\"7\""), "linked account saved");
            awaitTrue(() -> busEvents().stream().anyMatch(e -> e.path("type").asText().equals("owner.notify") && e.path("payload").asText().contains("estranho")), "the owner is told");
            check(!DiscordPlugin.addressedToBot(json("{\"guild_id\":\"G\",\"content\":\"oi\",\"mentions\":[]}"), "BOT"), "a server message not for the bot is ignored");
            check(DiscordPlugin.addressedToBot(json("{\"guild_id\":\"G\",\"mentions\":[{\"id\":\"BOT\"}]}"), "BOT")
                    && DiscordPlugin.addressedToBot(json("{\"guild_id\":\"G\",\"mentions\":[],\"referenced_message\":{\"author\":{\"id\":\"BOT\"}}}"), "BOT"), "mention or reply");
            check(DiscordPlugin.conversationOf(json("{\"guild_id\":\"G\",\"channel_id\":\"C9\",\"author\":{\"id\":\"42\"}}")).equals("cC9")
                    && DiscordPlugin.conversationOf(json("{\"channel_id\":\"D\",\"author\":{\"id\":\"42\"}}")).equals("42"), "conversations");
            check(DiscordPlugin.channelOf("99").equals("DM42") && fake.named("POST", "/users/@me/channels").size() == 1, "a DM is opened once");
        }
    }

    /** Buttons, commands and files: a symbol, a text of plugin.json, or a note to the assistant. */
    static void ownLines() throws Exception {
        try (FakeDiscord fake = new FakeDiscord()) {
            setUpPlugin(fake);
            DiscordPlugin.onInteraction(json("{\"id\":\"I1\",\"token\":\"t\",\"type\":2,\"channel_id\":\"DM7\",\"user\":{\"id\":\"7\",\"username\":\"estranho\"},\"data\":{\"name\":\"ask\"}}"));
            awaitTrue(() -> fake.named("POST", "/interactions/I1/").stream().anyMatch(c -> c.body().contains("/pair")), "a stranger's command: the stranger's line");
            DiscordPlugin.onInteraction(json("{\"id\":\"I2\",\"token\":\"t\",\"type\":2,\"channel_id\":\"DM42\",\"user\":{\"id\":\"42\",\"username\":\"dono\"},\"data\":{\"name\":\"reset\"}}"));
            awaitTrue(() -> !fake.named("POST", "/interactions/I2/").isEmpty(), "answered");
            String done = json(fake.named("POST", "/interactions/I2/").getFirst().body()).path("data").path("content").asText();
            check(done.equals("👍"), "a new conversation: 👍, not " + done);
            String lost = "{\"id\":\"M9\",\"channel_id\":\"DM42\",\"author\":{\"id\":\"42\",\"username\":\"dono\"},\"content\":\"%s\",\"attachments\":[{\"filename\":\"a.pdf\",\"content_type\":\"application/pdf\",\"size\":9,\"url\":\"https://elsewhere.example/a.pdf?sig=TOKEN\"}]}";
            DiscordPlugin.onMessage(json(lost.formatted("")));
            awaitTrue(() -> busEvents().stream().anyMatch(e -> e.path("payload").asText().contains("a.pdf")), "a file that did not arrive: the assistant is told, never silence");
            DiscordPlugin.onMessage(json(lost.formatted("leia isto")));
            awaitTrue(() -> busEvents().stream().anyMatch(e -> e.path("payload").asText().contains("a.pdf") && e.path("payload").asText().contains("leia isto")), "  … with what was written");
            check(busEvents().stream().noneMatch(e -> e.path("payload").asText().contains("TOKEN")), "  … and no address");
        }
    }

    // ── A real WebSocket: the transport identifies, beats and resumes ─────────

    static void websocketTransport() throws Exception {
        try (MiniGateway server = new MiniGateway()) {
            List<String> seen = new CopyOnWriteArrayList<>();
            DiscordGateway g = new DiscordGateway(() -> "TOKEN", DiscordGateway.DEFAULT_INTENTS, new DiscordGateway.Listener() {
                public void dispatch(String type, JsonNode data) { seen.add(type); }
                public void fatal(int code, String reason) { seen.add("fatal " + code); }
            });
            Thread t = Thread.ofVirtual().start(() -> g.runForever(() -> "ws://127.0.0.1:" + server.port()));
            awaitTrue(() -> seen.contains("READY"), "connected and READY");
            awaitTrue(() -> server.received.stream().anyMatch(f -> f.contains("\"op\":1")), "heartbeats sent");
            server.sendToClient("{\"op\":7,\"d\":null}");                     // Discord asks to reconnect
            awaitTrue(() -> server.received.stream().anyMatch(f -> f.contains("\"op\":6") && f.contains("\"session_id\":\"SESS\"")), "resumed the session");
            g.stop();
            t.join(5000);
            check(server.received.stream().filter(f -> f.contains("\"op\":2")).count() == 1, "identified only once");
        }
    }

    /** A minimal WebSocket server speaking the gateway's opening (Hello, READY, ACKs). */
    static final class MiniGateway implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        final List<String> received = new CopyOnWriteArrayList<>();
        volatile OutputStream current;

        MiniGateway() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try { Socket s = server.accept(); Thread.ofVirtual().start(() -> serve(s)); } catch (IOException e) { return; }
                }
            });
        }

        int port() { return server.getLocalPort(); }

        void serve(Socket s) {
            try (s) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                String key = null;
                BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.ISO_8859_1));
                for (String line; (line = r.readLine()) != null && !line.isEmpty(); )
                    if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) key = line.substring(18).strip();
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                        + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                current = out;
                write(out, "{\"op\":10,\"d\":{\"heartbeat_interval\":300}}");
                while (true) {
                    String frame = read(in);
                    if (frame == null) return;
                    received.add(frame);
                    if (frame.contains("\"op\":2"))
                        write(out, "{\"op\":0,\"s\":1,\"t\":\"READY\",\"d\":{\"session_id\":\"SESS\",\"resume_gateway_url\":\"ws://127.0.0.1:" + port() + "\"}}");
                    else if (frame.contains("\"op\":6")) write(out, "{\"op\":0,\"s\":2,\"t\":\"RESUMED\",\"d\":{}}");
                    else if (frame.contains("\"op\":1")) write(out, "{\"op\":11}");
                }
            } catch (Exception ignored) { }
        }

        void sendToClient(String text) throws IOException { write(current, text); }

        static synchronized void write(OutputStream out, String text) throws IOException {
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            out.write(0x81);
            if (b.length < 126) out.write(b.length);
            else { out.write(126); out.write(b.length >> 8); out.write(b.length & 0xff); }
            out.write(b);
            out.flush();
        }

        /** One client frame (masked); null on close. */
        static String read(InputStream in) throws IOException {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0 || (b0 & 0x0f) == 8) return null;
            long len = b1 & 0x7f;
            if (len == 126) len = (in.read() << 8) | in.read();
            else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | in.read(); }
            byte[] mask = in.readNBytes(4), data = in.readNBytes((int) len);
            for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
            return new String(data, StandardCharsets.UTF_8);
        }

        public void close() throws IOException { server.close(); }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static JsonNode json(String s) throws Exception { return KernelEvent.MAPPER.readTree(s); }

    interface Cond { boolean ok() throws Exception; }

    static void awaitTrue(Cond c, String what) throws Exception {
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) { if (c.ok()) return; Thread.sleep(50); }
        throw new AssertionError("timed out: " + what);
    }

    interface Body { void run() throws Exception; }

    static void test(String name, Body body) {
        try { body.run(); passed++; System.out.println("  PASS  " + name); }
        catch (Throwable t) { failed++; System.out.println("  FAIL  " + name + " → " + t); }
    }

    static void check(boolean cond, String what) { if (!cond) throw new AssertionError(what); }
}
